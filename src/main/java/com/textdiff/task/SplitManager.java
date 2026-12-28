package com.textdiff.task;

import com.textdiff.config.AppPaths;
import com.textdiff.engine.Encoding;
import com.textdiff.engine.Parser;
import com.textdiff.store.SplitConfig;
import com.textdiff.store.SplitJob;
import com.textdiff.store.SplitJobStore;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 文本拆分执行器：A 侧必填、B 侧可选，A、B 按同一规则配置流式拆分。
 * 输入可为<b>文件或目录</b>：目录模式取顶层普通文件（按名升序，跳过 {@code .} 开头隐藏文件）逐个拆分，
 * 各文件记录合并进 {@code {side}_{组名}.txt}（行浏览/导出 API 语义不变）。
 *
 * <p>压缩文件（拆分前探测，探测名 + 魔数兜底）：
 * <ul>
 *   <li>{@code *.gz} 或 {@code *.gz.九位数字}（8 位日期 + 1 位增全量标识，系统命名约定
 *       {@link ExtractService#isGzipName}）→ gunzip 后拆分；扩展名未声明但魔数为 {@code 1F 8B} 的同样按 gzip 处理；</li>
 *   <li>{@code *.zip}（魔数 {@code PK\3\4}）→ 逐条目解包拆分（条目自身为 gzip 再解一层）；
 *       {@code .tar.gz/.tgz} 明确报不支持（tar 内容不可按行拆分）。</li>
 * </ul>
 * 压缩源的拆分产物按<b>原压缩格式与命名</b>重生成到 {@code {resultDir}/{A|B}/{组名}/{原压缩文件名}}
 * （gz → gzip；zip → 同条目名回打包，条目原本是 gzip 的按 gzip 回写），未命中记录的组不生成文件；
 * 明细可用 {@code GET /api/split-jobs/{id}/regen} 查询、{@code /regen.zip} 打包下载。
 *
 * <p>模型（对齐前端拆分页）：规则 = 分组，按序求值、<b>首条命中即归属</b>，全部未命中归「其他」组；
 * 规则内多条件支持 且（all，默认）/ 或（any）。trailer 语义与 {@link Parser} 一致：
 * 命中尾部前缀后其余行全部计入 trailer，不参与分组（按文件各自生效）；空行跳过。
 *
 * <p>输出：{@code results_split/{jobId}/{side}_{组名}.txt}（UTF-8，原始行原样保留）；
 * 输入经 {@link Encoding#iterLines} 按配置/自动检测编码读入——即统一转码为 UTF-8 落盘。
 */
public final class SplitManager implements AutoCloseable {
    public static final String OTHER_GROUP = "其他";

    private final SplitJobStore store;
    private final AppPaths paths;
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "split-worker");
        t.setDaemon(true);
        return t;
    });

    public SplitManager(SplitJobStore store, AppPaths paths) {
        this.store = store;
        this.paths = paths;
    }

    /** 提交拆分：校验 A 必填、B 可选、规则非空可编译、输入存在（文件或目录）；落 PENDING 记录后排队执行。 */
    public SplitJob submit(String label, SplitConfig config, String pathA, String pathB) {
        List<CompiledRule> rules = compile(config == null ? null : config.rules()); // 提交即编译，坏正则/坏区间快速失败
        if (pathA == null || pathA.isBlank()) {
            throw new IllegalArgumentException("A 区输入必填（B 区可选；支持文件或目录）");
        }
        if (!Files.isRegularFile(Path.of(pathA)) && !Files.isDirectory(Path.of(pathA))) {
            throw new IllegalArgumentException("A 区输入不存在: " + pathA);
        }
        String b = pathB == null ? "" : pathB.strip();
        if (!b.isEmpty() && !Files.isRegularFile(Path.of(b)) && !Files.isDirectory(Path.of(b))) {
            throw new IllegalArgumentException("B 区输入不存在: " + b);
        }
        String id = UUID.randomUUID().toString().substring(0, 8);
        SplitJob job = new SplitJob(id, label == null ? "" : label.strip(), SplitJob.PENDING, null,
                config, new SplitJob.Inputs(Path.of(pathA).toAbsolutePath().toString(),
                        b.isEmpty() ? "" : Path.of(b).toAbsolutePath().toString()),
                null, paths.resultsSplitDir().resolve(id).toString(),
                System.currentTimeMillis() / 1000, 0);
        store.save(job);
        final List<CompiledRule> compiled = rules;
        pool.execute(() -> run(store.get(id), compiled));
        return job;
    }

    void run(SplitJob job, List<CompiledRule> rules) {
        if (job == null || !SplitJob.PENDING.equals(job.status())) return;
        save(job, SplitJob.RUNNING, null, null);
        try {
            Path dir = Path.of(job.resultDir());
            Files.createDirectories(dir);
            SplitJob.Summary s = split(job, dir, rules);
            save(job, SplitJob.DONE, null, s);
        } catch (Exception e) {
            save(job, SplitJob.ERROR, e.getMessage() == null ? e.toString() : e.getMessage(), null);
        }
    }

    private void save(SplitJob job, String status, String error, SplitJob.Summary summary) {
        store.save(new SplitJob(job.jobId(), job.label(), status, error, job.config(), job.inputs(),
                summary != null ? summary : job.summary(), job.resultDir(), job.createdAt(),
                SplitJob.DONE.equals(status) || SplitJob.ERROR.equals(status)
                        ? System.currentTimeMillis() / 1000 : job.finishedAt()));
    }

    private SplitJob.Summary split(SplitJob job, Path dir, List<CompiledRule> rules) throws IOException {
        SplitJob.Side a = splitSide("a", job.inputs().a(), job.config(), rules, dir);
        SplitJob.Side b = job.inputs().b() == null || job.inputs().b().isEmpty()
                ? null
                : splitSide("b", job.inputs().b(), job.config(), rules, dir);
        return new SplitJob.Summary(a, b);
    }

    /**
     * 单侧拆分：输入可为文件或目录（目录取顶层普通文件，按名升序逐个处理）。
     * 各文件记录合并写 {@code {side}_{组名}.txt}；压缩源的分组记录另按原压缩格式/命名
     * 重生成到 {@code {A|B}/{组名}/{原压缩文件名}}（见 {@link RegenSink}）。
     */
    private SplitJob.Side splitSide(String side, String inputPath, SplitConfig cfg,
                                    List<CompiledRule> rules, Path dir) throws IOException {
        Path input = Path.of(inputPath);
        List<Path> sources = Files.isDirectory(input) ? listSources(input) : List.of(input);
        String trailerPrefix = cfg.trailerPrefix();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (CompiledRule r : rules) counts.put(r.name(), 0L);
        counts.put(OTHER_GROUP, 0L);
        Map<String, BufferedWriter> merged = new LinkedHashMap<>();
        long total = 0;
        long trailer = 0;
        try {
            int seq = 0;
            for (Path src : sources) {
                Path stage = dir.resolve("_stage_" + side + "_" + seq);
                try {
                    Files.createDirectories(stage);
                    SourcePlan plan = planSource(src, stage, seq);
                    RegenSink regen = plan.kind() == Kind.PLAIN
                            ? null : new RegenSink(dir, side, plan.kind(), src.getFileName().toString());
                    try {
                        for (Sub sub : plan.subs()) {
                            long[] t = splitSub(sub, regen, merged, counts, trailerPrefix, cfg, rules, dir, side);
                            total += t[0];
                            trailer += t[1];
                        }
                    } finally {
                        if (regen != null) regen.close();
                    }
                } finally {
                    deleteDir(stage);
                }
                seq++;
            }
        } finally {
            for (BufferedWriter w : merged.values()) {
                try {
                    w.close();
                } catch (IOException ignored) {
                }
            }
        }
        List<SplitJob.GroupCount> groups = new ArrayList<>();
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            groups.add(new SplitJob.GroupCount(e.getKey(), e.getValue()));
        }
        return new SplitJob.Side(total, trailer, groups);
    }

    /** 目录输入的顶层普通文件（按名升序；跳过 {@code .} 开头隐藏文件）。 */
    private static List<Path> listSources(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }

    /** 单个子源的流式拆分：判组计数 + 合并写出 + 重生成写出；返回 [数据行数, trailer行数]。 */
    private long[] splitSub(Sub sub, RegenSink regen, Map<String, BufferedWriter> merged,
                            Map<String, Long> counts, String trailerPrefix, SplitConfig cfg,
                            List<CompiledRule> rules, Path dir, String side) throws IOException {
        long total = 0;
        long trailer = 0;
        if (regen != null) regen.beginSub(sub.entryName(), sub.entryWasGz());
        try (var lines = Encoding.iterLines(sub.text(), cfg.encoding(), cfg.delimiter())) {
            boolean trailerStarted = false;
            for (String line : (Iterable<String>) lines::iterator) {
                if (trailerStarted) {
                    trailer++;
                    continue;
                }
                if (trailerPrefix != null && !trailerPrefix.isEmpty() && line.startsWith(trailerPrefix)) {
                    trailerStarted = true;
                    trailer++;
                    continue;
                }
                String data = blankToNull(line);
                if (data == null) continue; // 空行/纯空白/NUL 填充行（定宽提取空槽）跳过——写出后即「空行」
                String[] cols = Parser.splitColumns(data, cfg.delimiter());
                String group = OTHER_GROUP;
                for (CompiledRule r : rules) {
                    if (r.match(cols)) {
                        group = r.name();
                        break;
                    }
                }
                counts.merge(group, 1L, Long::sum);
                total++;
                BufferedWriter w = merged.computeIfAbsent(group,
                        g -> openWriter(dir, side + "_" + sanitize(g) + ".txt"));
                w.write(data);
                w.write("\n");
                if (regen != null) regen.write(group, data);
            }
        }
        if (regen != null) regen.endSub();
        return new long[]{total, trailer};
    }

    private static BufferedWriter openWriter(Path dir, String fileName) {
        try {
            return Files.newBufferedWriter(dir.resolve(fileName), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("拆分输出创建失败: " + fileName, e);
        }
    }

    /** 删除目录/文件（递归；IO 异常忽略——staging 清理尽力而为，产物目录由作业删除兜底）。 */
    static void deleteDir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            if (dir != null) {
                try {
                    Files.deleteIfExists(dir);
                } catch (IOException ignored) {
                }
            }
            return;
        }
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    // ---- 输入源探测与解压 ----

    /** 输入源类型：PLAIN 文本 / GZ gzip / ZIP zip 归档。 */
    private enum Kind { PLAIN, GZ, ZIP }

    /** 探测结果：子源 = 待拆分文本（压缩源先解压/解包到 staging）+ 重生成参数。 */
    private record SourcePlan(Kind kind, List<Sub> subs) { }

    /**
     * 拆分子源：text 为普通文本文件路径（PLAIN 即原文件；压缩源为 staging 解压产物）；
     * entryName zip 条目名（gz/plain 为 null）；regen = 是否按原压缩格式重生成；
     * entryWasGz = zip 条目自身为 gzip（重生成时按 gzip 回写条目内容）。
     */
    private record Sub(Path text, String entryName, boolean regen, boolean entryWasGz) { }

    /**
     * 探测输入文件类型并产出子源：
     * <ul>
     *   <li>{@code *.gz} / {@code *.gz.九位数字}（{@link ExtractService#isGzipName}，即 xxx.gz.YYYYMMDD+1位标识）
     *       → GZ：gunzip 到 staging；名称未声明但魔数为 {@code 1F 8B} 的同样按 gzip；</li>
     *   <li>{@code *.zip}（魔数 {@code PK\3\4}）→ ZIP：每个非目录条目解包（条目魔数为 gzip 再解一层）；</li>
     *   <li>其余 → PLAIN：原文件直接拆分，不重生成。</li>
     * </ul>
     * stage 目录由调用方负责删除。gz 内容非 gzip 格式时抛 IOException（附文件名，作业记 ERROR）。
     */
    private SourcePlan planSource(Path src, Path stage, int seq) throws IOException {
        String name = src.getFileName().toString();
        String lower = name.toLowerCase();
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            throw new IOException("暂不支持 tar 归档拆分: " + name);
        }
        // 仅以标准魔数 1F 8B 确认压缩文件（文件名带 .gz 但内容实为普通文本时走下方普通文本分支）
        if (magicGz(src)) {
            Path staged = stage.resolve("gz_" + seq + "_" + sanitize(ExtractService.logicalName(name)) + ".txt");
            gunzip(src, staged);
            return new SourcePlan(Kind.GZ, List.of(new Sub(staged, null, true, false)));
        }
        if (lower.endsWith(".zip") || magicZip(src)) {
            List<Sub> subs = new ArrayList<>();
            try (ZipFile zf = new ZipFile(src.toFile(), StandardCharsets.UTF_8)) {
                int i = 0;
                for (java.util.Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                    ZipEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    Path staged = stage.resolve("zip_" + seq + "_" + i + ".txt");
                    boolean entryWasGz = unpackEntry(zf, e, staged);
                    subs.add(new Sub(staged, e.getName(), true, entryWasGz));
                    i++;
                }
            }
            return new SourcePlan(Kind.ZIP, subs);
        }
        return new SourcePlan(Kind.PLAIN, List.of(new Sub(src, null, false, false)));
    }

    /** 解包 zip 条目到 staged；返回条目内容是否为 gzip（魔数 1F 8B，是则解压后落盘）。头部字节总是回灌，防丢失。 */
    private static boolean unpackEntry(ZipFile zf, ZipEntry e, Path staged) throws IOException {
        try (InputStream raw = zf.getInputStream(e)) {
            byte[] head = raw.readNBytes(2);
            boolean gz = head.length == 2 && head[0] == 0x1f && head[1] == (byte) 0x8b;
            // 前两字节（无论 gzip 魔数还是正文）回灌进流，保证解包内容与原条目逐字节一致
            InputStream body = new java.io.SequenceInputStream(new ByteArrayInputStream(head), raw);
            if (gz) body = new GZIPInputStream(body);
            InputStream src2 = body;
            try (src2) {
                Files.copy(src2, staged, StandardCopyOption.REPLACE_EXISTING);
            }
            return gz;
        }
    }

    /** gunzip 到目标文件（内容非 gzip 格式由 GZIPInputStream 抛出，消息含 source）。 */
    private static void gunzip(Path src, Path target) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(Files.newInputStream(src));
             var out = Files.newOutputStream(target)) {
            in.transferTo(out);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
            throw new IOException("解压失败: " + src.getFileName() + "（" + e.getMessage() + "）", e);
        }
    }

    /** 魔数嗅探：文件头 1F 8B = gzip。 */
    private static boolean magicGz(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            byte[] b = in.readNBytes(2);
            return b.length == 2 && b[0] == 0x1f && b[1] == (byte) 0x8b;
        }
    }

    /** 魔数嗅探：文件头 PK\3\4 = zip。 */
    private static boolean magicZip(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            byte[] b = in.readNBytes(4);
            return b.length == 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4;
        }
    }

    /**
     * 重生成写出器：压缩源的分组记录按<b>原压缩格式与命名</b>写出。
     * 目录布局 {@code {resultDir}/{A|B}/{组名}/{原压缩文件名}}：
     * GZ → 每组一个 gzip 文件；ZIP → 每组一个 zip（条目名与原 zip 一致，条目原本为 gzip 的按 gzip 回写）。
     * 组流懒开（首条命中才建文件）；条目按子源顺序推进（{@link #beginSub} 换条目、{@link #endSub} 收束条目）。
     */
    private final class RegenSink implements AutoCloseable {
        private final Path root;            // {resultDir}/{A|B}
        private final Kind kind;
        private final String fileName;      // 原压缩文件名
        private final Map<String, GZIPOutputStream> gzStreams = new LinkedHashMap<>();
        private final Map<String, ZipOutputStream> zipStreams = new LinkedHashMap<>();
        private final Map<String, GZIPOutputStream> entryGz = new LinkedHashMap<>(); // zip 条目 gzip 包装（嵌套 gz）
        private final Set<String> entryOpen = new LinkedHashSet<>();                 // 当前条目已开的组
        private String currentEntry;        // 当前 zip 条目名
        private boolean entryWasGz;

        RegenSink(Path jobDir, String side, Kind kind, String fileName) throws IOException {
            this.root = jobDir.resolve("a".equals(side) ? "A" : "B");
            this.kind = kind;
            this.fileName = fileName;
            Files.createDirectories(root);
        }

        /** 进入下一个子源（zip 条目）：收束上一条目、记录新条目名与是否 gzip。 */
        void beginSub(String entryName, boolean wasGz) {
            currentEntry = entryName;
            entryWasGz = wasGz;
        }

        /** 子源结束：zip 模式收束当前条目（懒开的条目逐一 closeEntry，gzip 包装先收口）。 */
        void endSub() throws IOException {
            for (String g : entryOpen) {
                GZIPOutputStream w = entryGz.remove(g);
                if (w != null) w.finish(); // gzip 尾部落进条目后才能 closeEntry；finish 不关底层 zip 流
                zipStreams.get(g).closeEntry();
            }
            entryOpen.clear();
        }

        /** 写一条记录到该组的重生成流（组流懒开）。 */
        void write(String group, String data) throws IOException {
            byte[] b = (data + "\n").getBytes(StandardCharsets.UTF_8);
            if (kind == Kind.GZ) {
                GZIPOutputStream g = gzStreams.get(group);
                if (g == null) {
                    g = openGz(group);
                    gzStreams.put(group, g);
                }
                g.write(b);
                return;
            }
            ZipOutputStream z = zipStreams.get(group);
            if (z == null) {
                z = openZip(group);
                zipStreams.put(group, z);
            }
            if (!entryOpen.contains(group)) {
                z.putNextEntry(new ZipEntry(currentEntry));
                if (entryWasGz) entryGz.put(group, new GZIPOutputStream(z));
                entryOpen.add(group);
            }
            GZIPOutputStream w = entryGz.get(group);
            if (w != null) w.write(b);
            else z.write(b);
        }

        private GZIPOutputStream openGz(String group) throws IOException {
            Path f = root.resolve(sanitize(group)).resolve(fileName);
            Files.createDirectories(f.getParent());
            return new GZIPOutputStream(Files.newOutputStream(f));
        }

        private ZipOutputStream openZip(String group) throws IOException {
            Path f = root.resolve(sanitize(group)).resolve(fileName);
            Files.createDirectories(f.getParent());
            return new ZipOutputStream(Files.newOutputStream(f), StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            for (GZIPOutputStream g : gzStreams.values()) {
                try {
                    g.close();
                } catch (IOException ignored) {
                }
            }
            for (ZipOutputStream z : zipStreams.values()) {
                try {
                    z.finish();
                    z.close();
                } catch (IOException ignored) {
                }
            }
            gzStreams.clear();
            zipStreams.clear();
        }
    }

    /** 组名 → 安全文件名段（非法字符替换 _，空名回退 未命名）。 */
    public static String sanitize(String name) {
        String n = name == null || name.isBlank() ? "未命名" : name.strip();
        return n.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /**
     * 数据行清洗：剥离行尾 \r（防御性）后判空。
     * 返回 null = 空行/纯空白行/NUL 填充行（定宽提取文件的空槽、UTF-16 填充残留）——
     * 这些行写出后在编辑器里渲染为「空行」，一律不计组、不产出。
     * 非 null = 去尾 \r 的原行（内容不做其他改写，保持拆分产物与原文一致）。
     */
    static String blankToNull(String line) {
        if (line == null) return null;
        String s = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch != '\u0000' && ch != '\u3000' && !Character.isWhitespace(ch)) return s;
        }
        return null;
    }

    // ---- 条件编译与求值 ----

    /** 已编译规则：组内条件合成一个谓词（any=任一满足，否则全部满足）。 */
    private record CompiledRule(String name, boolean any, List<Predicate<String[]>> conds) {
        boolean match(String[] cols) {
            for (Predicate<String[]> c : conds) {
                boolean hit = c.test(cols);
                if (any && hit) return true;
                if (!any && !hit) return false;
            }
            return !any;
        }
    }

    /** 条件编译：op 分派为谓词；regex/range 在此预解析（坏正则/坏区间抛出，提交时即报错）。 */
    private static List<CompiledRule> compile(List<SplitConfig.Rule> rules) {
        if (rules == null || rules.isEmpty()) {
            throw new IllegalArgumentException("请至少配置一条拆分规则");
        }
        List<CompiledRule> out = new ArrayList<>();
        for (SplitConfig.Rule r : rules) {
            if (r.conditions() == null || r.conditions().isEmpty()) {
                throw new IllegalArgumentException("规则「" + r.name() + "」至少需要一个条件");
            }
            List<Predicate<String[]>> preds = new ArrayList<>();
            for (SplitConfig.Cond c : r.conditions()) {
                preds.add(compileCond(c));
            }
            String name = r.name() == null || r.name().isBlank() ? "组" + (out.size() + 1) : r.name().strip();
            out.add(new CompiledRule(name, r.any(), preds));
        }
        return out;
    }

    private static Predicate<String[]> compileCond(SplitConfig.Cond c) {
        if (c.col() < 1) throw new IllegalArgumentException("条件栏位序号须 ≥1（收到 " + c.col() + "）");
        int idx = c.col() - 1;
        String op = c.op() == null ? "" : c.op().strip().toLowerCase();
        String val = c.value() == null ? "" : c.value();
        return switch (op) {
            case "eq" -> {
                if (val.isEmpty()) throw new IllegalArgumentException("定值条件不能为空值");
                yield cols -> colAt(cols, idx).equals(val);
            }
            case "contains" -> {
                if (val.isEmpty()) throw new IllegalArgumentException("包含条件不能为空值");
                yield cols -> colAt(cols, idx).contains(val);
            }
            case "prefix" -> {
                if (val.isEmpty()) throw new IllegalArgumentException("前缀条件不能为空值");
                yield cols -> colAt(cols, idx).startsWith(val);
            }
            case "suffix" -> {
                if (val.isEmpty()) throw new IllegalArgumentException("后缀条件不能为空值");
                yield cols -> colAt(cols, idx).endsWith(val);
            }
            case "regex" -> {
                if (val.isEmpty()) throw new IllegalArgumentException("正则条件不能为空值");
                Pattern p;
                try {
                    p = Pattern.compile(val);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("正则无效: " + val + "（" + e.getDescription() + "）");
                }
                yield cols -> p.matcher(colAt(cols, idx)).find(); // search 语义（对齐 re.search）
            }
            case "range" -> {
                BigDecimal[] bounds = parseRange(val);
                BigDecimal lo = bounds[0];
                BigDecimal hi = bounds[1];
                yield cols -> inRange(colAt(cols, idx), lo, hi);
            }
            default -> throw new IllegalArgumentException("未知条件类型: " + op);
        };
    }

    /** 栏位取值：缺列/超界视为空串。 */
    private static String colAt(String[] cols, int idx) {
        return idx < cols.length && cols[idx] != null ? cols[idx] : "";
    }

    /** 范围解析：「起~止」（两侧可留空表示开区间）；两侧全空视为无效条件。 */
    private static BigDecimal[] parseRange(String val) {
        if (val == null || val.isBlank()) throw new IllegalArgumentException("范围条件不能为空值");
        String[] parts = val.split("~", -1);
        if (parts.length > 2) throw new IllegalArgumentException("范围条件格式应为 起~止: " + val);
        BigDecimal lo = parts[0].isBlank() ? null : num(parts[0], val);
        BigDecimal hi = parts.length < 2 || parts[1].isBlank() ? null : num(parts[1], val);
        if (lo == null && hi == null) throw new IllegalArgumentException("范围条件两侧不能同时为空: " + val);
        if (lo != null && hi != null && lo.compareTo(hi) > 0) {
            throw new IllegalArgumentException("范围条件起点不能大于止点: " + val);
        }
        return new BigDecimal[]{lo, hi};
    }

    private static BigDecimal num(String s, String raw) {
        try {
            return new BigDecimal(s.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("范围条件需为数字: " + raw);
        }
    }

    /** 数值范围判定：值非数字 → 不命中；开区间只约束有界一侧。 */
    private static boolean inRange(String v, BigDecimal lo, BigDecimal hi) {
        if (v == null || v.isBlank()) return false;
        BigDecimal n;
        try {
            n = new BigDecimal(v.strip());
        } catch (NumberFormatException e) {
            return false;
        }
        return (lo == null || n.compareTo(lo) >= 0) && (hi == null || n.compareTo(hi) <= 0);
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
