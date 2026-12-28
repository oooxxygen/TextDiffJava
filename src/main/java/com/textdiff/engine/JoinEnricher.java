package com.textdiff.engine;

import com.textdiff.custom.CustomCompareEngine;
import com.textdiff.store.FieldMapStore;
import com.textdiff.store.JobMeta;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * 双向「文本连接对比」引擎：主键关联后，A 侧与 B 侧各自按目录 + 命名规则匹配外联结构化文本，
 * 取补充栏位追加到原文之后（原生栏位/行展示），其差异只记 {@link RowDiff.Link#diffCols()} 供高亮，
 * <b>绝不改动 RowDiff.status / diffCols / Summary / 分区计数</b>。
 *
 * <ul>
 *   <li>命名模板支持 {@code {key}} 占位（按行关联键替换）与 {@code * ?} 通配；匹配多文件按文件名升序，
 *       同侧匹配多条记录只取第一条，多余条数记入多行告警。</li>
 *   <li>targetKeyColumns 非空时按目标内键栏位过滤等于关联键的记录；为空时直接取候选文件第 1 条数据行。</li>
 *   <li>目标文件按魔数 1F 8B（{@link Encoding#isGzip(Path)}）确认真 gzip 后才解压；文件名带 .gz 但内容为
 *       普通文本时直接按普通文本读取。</li>
 *   <li>目录不存在、文件读取失败等不阻断对比：仅记入行级 {@link RowDiff.Link#error()} 与汇总 meta.error。</li>
 * </ul>
 */
public final class JoinEnricher {
    private JoinEnricher() {}

    private static final String DEFAULT_EXT_DELIM = " | ";
    private static final String DEFAULT_EXT_TRAILER = "|||||";

    /** 批量模式的返回值：补充后行列表 + 关联汇总 meta（不改动原行状态与计数）。 */
    public record BatchResult(List<RowDiff> rows, JobMeta.Join meta) {}

    /** 命中的单侧外联结果。 */
    private record Match(String state, String[] values, long dup, String error) {
        static Match miss() { return new Match("miss", null, 0, null); }
        static Match error(String msg) { return new Match("miss", null, 0, msg); }
    }

    /** 标准结构化对比流式会话：包裹原 ResultSink，close 清理外联缓存与临时解压目录。 */
    public static final class LinkSession implements ResultSink, AutoCloseable {
        private final ResultSink downstream;
        private final Core core;

        LinkSession(ResultSink downstream, Core core) {
            this.downstream = downstream;
            this.core = core;
        }

        @Override
        public void addRow(RowDiff r) {
            downstream.addRow(core.applyStandard(r));
        }

        public JobMeta.Join meta() {
            return core.meta;
        }

        @Override
        public void close() {
            core.close();
        }
    }

    /** 开启标准结构化对比的双向链接会话（mode = standard）。 */
    public static LinkSession openStandard(ResultSink downstream, JoinConfig join, CompareConfig cfg,
                                           Path baseFileA, Path baseFileB, Path tmpDir,
                                           List<String> fetchNames) {
        JobMeta.Join meta = newMeta(join, "standard", fetchNames);
        String delim = join.delimiter().isEmpty()
                ? (cfg != null && cfg.delimiter != null ? cfg.delimiter : DEFAULT_EXT_DELIM) : join.delimiter();
        String trailer = join.trailerPrefix().isEmpty()
                ? (cfg != null && cfg.trailerPrefix != null ? cfg.trailerPrefix : DEFAULT_EXT_TRAILER)
                : join.trailerPrefix();
        Core core = new Core(join, baseFileA, baseFileB, tmpDir, meta, delim, trailer);
        return new LinkSession(downstream, core);
    }

    /** 自定义格式对比双向链接：段行（keyPattern 空回退段主键）与跨段 :61 行（scene61KeyFn 键）分别按侧链接。 */
    public static BatchResult runCustom(List<RowDiff> rows, JoinConfig join,
                                        Path baseFileA, Path baseFileB, Path tmpDir,
                                        List<String> fetchNames, Function<RowDiff, String> scene61KeyFn) {
        JobMeta.Join meta = newMeta(join, "custom", fetchNames);
        String delim = join.delimiter().isEmpty() ? DEFAULT_EXT_DELIM : join.delimiter();
        String trailer = join.trailerPrefix().isEmpty() ? DEFAULT_EXT_TRAILER : join.trailerPrefix();
        Core core = new Core(join, baseFileA, baseFileB, tmpDir, meta, delim, trailer);
        try {
            List<RowDiff> out = new ArrayList<>(rows.size());
            for (RowDiff r : rows) {
                out.add(core.applyCustom(r, scene61KeyFn));
            }
            return new BatchResult(out, meta);
        } finally {
            core.close();
        }
    }

    /** 普通文本比对双向链接：关联键 = 行主键 key（TextLineFormat.keyOf 结果），补充项作为原文下方的新行。 */
    public static BatchResult runTextLine(List<RowDiff> rows, JoinConfig join,
                                          Path baseFileA, Path baseFileB, Path tmpDir,
                                          List<String> fetchNames) {
        JobMeta.Join meta = newMeta(join, "textline", fetchNames);
        String delim = join.delimiter().isEmpty() ? DEFAULT_EXT_DELIM : join.delimiter();
        String trailer = join.trailerPrefix().isEmpty() ? DEFAULT_EXT_TRAILER : join.trailerPrefix();
        Core core = new Core(join, baseFileA, baseFileB, tmpDir, meta, delim, trailer);
        try {
            List<RowDiff> out = new ArrayList<>(rows.size());
            for (RowDiff r : rows) {
                out.add(core.applyGeneric(r, r.key, r.key, true));
            }
            return new BatchResult(out, meta);
        } finally {
            core.close();
        }
    }

    /** 关联取数列名提示（经字段映射查询；查不到时由展示层回退“栏位N”）。 */
    public static List<String> fetchNames(FieldMapStore fieldMaps, String filePattern, int count) {
        if (fieldMaps == null || filePattern == null) return List.of();
        try {
            String base = filePattern.replace("{key}", "*");
            String reportId = fieldMaps.reportIdForFileWide(base);
            if (reportId == null) reportId = fieldMaps.reportIdForFileWide(filePattern);
            if (reportId == null) return List.of();
            List<String> names = fieldMaps.fieldNamesFor(reportId);
            if (names == null || names.isEmpty()) return List.of();
            return new ArrayList<>(names);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static JobMeta.Join newMeta(JoinConfig j, String mode, List<String> fetchNames) {
        JobMeta.Join m = new JobMeta.Join();
        m.mode = mode;
        m.dirA = j.dirA();
        m.dirB = j.dirB();
        m.filePattern = j.filePattern();
        m.label = j.label();
        m.keyPattern = j.keyPattern();
        m.scene61KeyPattern = j.scene61KeyPattern();
        m.keyColumns = j.keyColumns().stream().map(c -> c + 1).toList();
        m.targetKeyColumns = j.targetKeyColumns().stream().map(c -> c + 1).toList();
        m.fetchColumns = j.fetchColumns().stream().map(c -> c + 1).toList();
        m.fetchNames = fetchNames == null ? List.of() : List.copyOf(fetchNames);
        return m;
    }

    /** 单次作业的双向链接执行核（含按文件路径缓存的外联行表与目标键索引）。 */
    private static final class Core {
        private final JoinConfig join;
        private final Path tmpDir;
        private final Path extractDir;
        private final JobMeta.Join meta;
        private final Pattern keyPat, keyPat61;
        private final Side sideA, sideB;

        Core(JoinConfig join, Path baseFileA, Path baseFileB, Path tmpDir,
             JobMeta.Join meta, String delim, String trailer) {
            this.join = join;
            this.tmpDir = tmpDir;
            this.extractDir = tmpDir.resolve("join-ext-" + UUID.randomUUID().toString().substring(0, 8));
            this.meta = meta;
            this.keyPat = compileOrNull(join.keyPattern());
            this.keyPat61 = compileOrNull(join.scene61KeyPattern());
            String enc = join.encoding().isEmpty() ? "auto" : join.encoding();
            this.sideA = new Side(join.dirA(), baseFileA, delim, enc, trailer);
            this.sideB = new Side(join.dirB(), baseFileB, delim, enc, trailer);
        }

        RowDiff applyStandard(RowDiff r) {
            if (!Status.SECTION_DATA.equals(r.section)) return r;
            List<Integer> keyCols = join.keyColumns();
            String ka = r.aCols != null && !keyCols.isEmpty() ? colsKey(r.aCols, keyCols) : r.key;
            String kb = r.bCols != null && !keyCols.isEmpty() ? colsKey(r.bCols, keyCols) : r.key;
            return applyGeneric(r, ka, kb, true);
        }

        RowDiff applyCustom(RowDiff r, Function<RowDiff, String> scene61KeyFn) {
            if (CustomCompareEngine.SECTION61.equals(r.section)) {
                if (keyPat61 != null) {
                    String ka = keyByPattern(r.aCols != null ? r.aCols : r.bCols, keyPat61);
                    String kb = keyByPattern(r.bCols != null ? r.bCols : r.aCols, keyPat61);
                    return applyGeneric(r, ka == null ? "" : ka, kb == null ? "" : kb, true);
                }
                String k = scene61KeyFn != null ? scene61KeyFn.apply(r) : r.key;
                return applyGeneric(r, k, k, true);
            }
            if (!CustomCompareEngine.SECTION.equals(r.section)) return r;
            if (keyPat != null) {
                // 段行关联键提取式可分别作用于 A 段与 B 段（两侧段内容可能不同）
                String ka = keyByPattern(r.aCols, keyPat);
                String kb = keyByPattern(r.bCols != null ? r.bCols : r.aCols, keyPat);
                return applyGeneric(r, ka == null ? "" : ka, kb == null ? "" : kb, true);
            }
            return applyGeneric(r, r.key, r.key, true);
        }

        /**
         * 把两侧外联补充槽位追加到原文之后；仅当配对行且两侧均 hit 时计算 link.diffCols（高亮专用），
         * 原 status/diffCols 一律不变。
         */
        RowDiff applyGeneric(RowDiff r, String keyA, String keyB, boolean participate) {
            // UNMATCHED_A = 仅 A 存在（B 缺失）；UNMATCHED_B = 仅 B 存在（A 缺失）
            boolean bAbsent = Status.UNMATCHED_A.equals(r.status);
            boolean aAbsent = Status.UNMATCHED_B.equals(r.status);
            String[] a0 = aAbsent ? null : (r.aCols != null ? r.aCols : r.bCols);
            String[] b0 = bAbsent ? null : (r.bCols != null ? r.bCols : r.aCols);
            if (a0 == null && b0 == null) return r;

            int k = join.fetchColumns().size();
            Match ma = aAbsent ? null : sideA.lookup(keyA, k);
            Match mb = bAbsent ? null : sideB.lookup(keyB, k);

            String stateA = aAbsent ? "none" : ma.state;
            String stateB = bAbsent ? "none" : mb.state;
            String[] va = ma != null && ma.values != null ? ma.values : blanks(k);
            String[] vb = mb != null && mb.values != null ? mb.values : blanks(k);

            int baseLen = a0 != null && b0 != null ? Math.max(a0.length, b0.length)
                    : a0 != null ? a0.length : b0.length;
            String[] newA = a0 != null ? concat(a0, baseLen, va) : null;
            String[] newB = b0 != null ? concat(b0, baseLen, vb) : null;

            List<Integer> ld = new ArrayList<>();
            if (!aAbsent && !bAbsent && "hit".equals(stateA) && "hit".equals(stateB)) {
                for (int j = 0; j < k; j++) {
                    if (!Objects.equals(va[j], vb[j])) ld.add(baseLen + j);
                }
            }
            int[] ldiff = ld.stream().mapToInt(Integer::intValue).toArray();
            long dupA = ma != null ? ma.dup : 0, dupB = mb != null ? mb.dup : 0;
            String err = ma != null && ma.error != null ? ma.error : (mb != null ? mb.error : null);

            meta.total++;
            if ("hit".equals(stateA)) meta.aHit++;
            else if ("miss".equals(stateA)) meta.aMiss++;
            if ("hit".equals(stateB)) meta.bHit++;
            else if ("miss".equals(stateB)) meta.bMiss++;
            if (dupA > 0 || dupB > 0) meta.multiRows++;
            if (ldiff.length > 0) meta.diffHighlightRows++;
            if (meta.error == null && err != null) meta.error = err;

            return r.withLinkCols(newA, newB, new RowDiff.Link(stateA, stateB, dupA, dupB, ldiff, err));
        }

        void close() {
            sideA.cache.clear();
            sideB.cache.clear();
            deleteQuietly(extractDir);
        }

        private Path gunzipToTemp(Path src) throws IOException {
            Files.createDirectories(extractDir);
            Path dst = extractDir.resolve(src.getFileName().toString().replaceAll("(?i)\\.gz.*$", "")
                    + "-" + UUID.randomUUID().toString().substring(0, 8) + ".dat");
            try (InputStream in = new GZIPInputStream(Files.newInputStream(src));
                 OutputStream out = Files.newOutputStream(dst)) {
                in.transferTo(out);
            }
            return dst;
        }

        private final class Side {
            private final String dirRaw;
            private final Path baseDir;
            private final String delim, enc, trailer;
            private final Map<Path, FileTable> cache = new LinkedHashMap<>(64, 0.75f, true);

            Side(String dirRaw, Path baseFile, String delim, String enc, String trailer) {
                this.dirRaw = dirRaw;
                Path b = baseFile == null ? Path.of("").toAbsolutePath() : baseFile.toAbsolutePath().normalize();
                if (Files.isDirectory(b)) this.baseDir = b;
                else this.baseDir = b.getParent() != null ? b.getParent() : Path.of("").toAbsolutePath();
                this.delim = delim;
                this.enc = enc;
                this.trailer = trailer;
            }

            Match lookup(String key, int k) {
                if (key == null) return Match.miss();
                try {
                    ResolvedPattern rp = resolvePattern(key);
                    List<Path> files = findFiles(rp);
                    if (files.isEmpty()) return Match.miss();
                    boolean byTarget = !join.targetKeyColumns().isEmpty();
                    List<String[]> matched = null;
                    long totalRows = 0;
                    String[] firstVals = null;
                    for (Path f : files) {
                        FileTable ft = load(f);
                        totalRows += ft.rows.size();
                        if (byTarget) {
                            List<String[]> hits = ft.byKey.get(key);
                            if (hits != null && !hits.isEmpty()) {
                                if (matched == null) matched = new ArrayList<>();
                                matched.addAll(hits);
                            }
                        } else if (firstVals == null && !ft.rows.isEmpty()) {
                            firstVals = extract(ft.rows.get(0), k);
                        }
                    }
                    if (byTarget) {
                        if (matched == null || matched.isEmpty()) return Match.miss();
                        return new Match("hit", extract(matched.get(0), k), matched.size() - 1L, null);
                    }
                    if (firstVals == null) return Match.miss();
                    return new Match("hit", firstVals, Math.max(0, totalRows - 1L), null);
                } catch (IOException | RuntimeException e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    return Match.error("外联读取失败(" + key + "): " + msg);
                }
            }

            /** 解析命名模板（{key} 替换 + 目录拆分），支持模板中写显式子目录。 */
            private ResolvedPattern resolvePattern(String key) {
                String p = join.filePattern().replace("{key}", key);
                int cut = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
                String dirPart = cut >= 0 ? p.substring(0, cut) : "";
                String namePart = cut >= 0 ? p.substring(cut + 1) : p;
                Path dir;
                if (dirRaw != null && !dirRaw.isEmpty()) {
                    Path d = Path.of(dirRaw);
                    dir = d.isAbsolute() ? d.normalize() : baseDir.resolve(d).normalize();
                } else if (!dirPart.isEmpty()) {
                    Path d = Path.of(dirPart);
                    dir = d.isAbsolute() ? d.normalize() : baseDir.resolve(d).normalize();
                } else {
                    dir = baseDir;
                }
                PathMatcher glob = null;
                if (namePart.contains("*") || namePart.contains("?")) {
                    glob = FileSystems.getDefault().getPathMatcher("glob:" + namePart);
                }
                return new ResolvedPattern(dir, namePart, glob);
            }

            private record ResolvedPattern(Path dir, String namePart, PathMatcher glob) {}

            private List<Path> findFiles(ResolvedPattern rp) throws IOException {
                if (rp.glob() == null) {
                    Path p = rp.dir().resolve(rp.namePart());
                    return Files.isRegularFile(p) ? List.of(p) : List.of();
                }
                List<Path> out = new ArrayList<>();
                if (!Files.isDirectory(rp.dir())) return out;
                try (Stream<Path> s = Files.list(rp.dir())) {
                    for (Path p : s.toList()) {
                        if (Files.isRegularFile(p) && rp.glob().matches(p.getFileName())) out.add(p);
                    }
                }
                out.sort(Comparator.comparing(p -> p.getFileName().toString()));
                return out;
            }

            private FileTable load(Path file) throws IOException {
                Path keyPath = file.toAbsolutePath().normalize();
                FileTable ft = cache.get(keyPath);
                if (ft != null) return ft;
                Path readPath = Encoding.isGzip(keyPath) ? gunzipToTemp(keyPath) : keyPath;
                TrailerAndRows parsed;
                try (Stream<String> lines = Encoding.iterLines(readPath, enc, delim)) {
                    Parser.TrailerData td = new Parser.TrailerData();
                    List<String[]> rows = Parser.parseData(lines, delim, trailer, td);
                    parsed = new TrailerAndRows(rows);
                }
                ft = new FileTable(parsed.rows, join.targetKeyColumns());
                if (cache.size() >= 256) {
                    var it = cache.entrySet().iterator();
                    if (it.hasNext()) { it.next(); it.remove(); }
                }
                cache.put(keyPath, ft);
                return ft;
            }

            private String[] extract(String[] row, int k) {
                String[] out = new String[k];
                List<Integer> fc = join.fetchColumns();
                for (int j = 0; j < k; j++) {
                    int c = fc.get(j);
                    out[j] = row != null && c < row.length && row[c] != null ? row[c] : "";
                }
                return out;
            }
        }

        private record TrailerAndRows(List<String[]> rows) {}

        private static final class FileTable {
            final List<String[]> rows;
            final Map<String, List<String[]>> byKey = new HashMap<>();

            FileTable(List<String[]> rows, List<Integer> targetCols) {
                this.rows = rows;
                if (targetCols != null && !targetCols.isEmpty()) {
                    for (String[] r : rows) {
                        String tk = colsKey(r, targetCols);
                        byKey.computeIfAbsent(tk, x -> new ArrayList<>()).add(r);
                    }
                }
            }
        }

        private static Pattern compileOrNull(String expr) {
            return expr == null || expr.isEmpty() ? null : Pattern.compile(expr, Pattern.MULTILINE);
        }

        private static String keyByPattern(String[] cols, Pattern p) {
            if (p == null || cols == null) return null;
            var m = p.matcher(String.join("\n", cols));
            if (!m.find()) return null;
            String v = m.groupCount() >= 1 && m.group(1) != null ? m.group(1) : m.group();
            return v.strip();
        }

        private static String colsKey(String[] cols, List<Integer> idxs) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < idxs.size(); i++) {
                if (i > 0) sb.append(Rules.KEY_SEP);
                int c = idxs.get(i);
                if (cols != null && c < cols.length && cols[c] != null) sb.append(cols[c]);
            }
            return sb.toString();
        }

        private static String[] concat(String[] raw, int baseLen, String[] extra) {
            String[] out = new String[baseLen + extra.length];
            for (int i = 0; i < baseLen; i++) out[i] = i < raw.length && raw[i] != null ? raw[i] : "";
            System.arraycopy(extra, 0, out, baseLen, extra.length);
            return out;
        }

        private static String[] blanks(int n) {
            String[] a = new String[n];
            java.util.Arrays.fill(a, "");
            return a;
        }

        private static void deleteQuietly(Path dir) {
            if (dir == null || !Files.exists(dir)) return;
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
        }
    }
}
