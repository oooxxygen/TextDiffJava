package com.textdiff.export;

import com.textdiff.engine.CompareConfig;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Rules;
import com.textdiff.engine.Status;
import com.textdiff.store.JobRecord;
import com.textdiff.store.ResultFiles;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 导出装配：从 result.jsonl 装载行 → CSV/ZIP 输出（端点与任务完成自动导出共用）。 */
public final class ExportAssembler {
    private ExportAssembler() {}

    /** 作业对比配置统一解析（列名 COLS + 来源名 SRCA/SRCB）；解析失败返回缺省配置。 */
    public static CompareConfig compareConfig(JobRecord job) {
        try {
            return Rules.parseLegacy(job.configLine, " | ", "|||||");
        } catch (RuntimeException e) {
            return new CompareConfig();
        }
    }

    public static List<String> columnNames(JobRecord job) {
        return compareConfig(job).columnNames;
    }

    /** 关联补充信息（meta.join；未配置/无 meta 返回 null）。 */
    public static com.textdiff.store.JobMeta.Join joinOf(JobRecord job) {
        if (job.resultDir == null || job.resultDir.isBlank()) return null;
        try {
            com.textdiff.store.JobMeta meta = ResultFiles.readMeta(Path.of(job.resultDir));
            return meta == null ? null : meta.join;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** CTIS 虚拟子列描述（meta.dyn_cols；无则为 null——非展开作业零开销）。 */
    public static List<com.textdiff.store.JobMeta.DynCol> dynCols(JobRecord job) {
        if (job.resultDir == null || job.resultDir.isBlank()) return null;
        try {
            com.textdiff.store.JobMeta meta = ResultFiles.readMeta(Path.of(job.resultDir));
            return meta == null || meta.dynCols == null || meta.dynCols.isEmpty() ? null : meta.dynCols;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static List<RowDiff> loadRows(JobRecord job, Predicate<RowDiff> filter) {
        try (var stream = ResultFiles.stream(Path.of(job.resultDir).resolve(ResultFiles.RESULT_JSONL))) {
            List<RowDiff> rows = new ArrayList<>();
            stream.filter(filter).forEach(rows::add);
            return rows;
        }
    }

    public static final Predicate<RowDiff> ALL = r -> true;

    public static final Predicate<RowDiff> DATA = r -> Status.SECTION_DATA.equals(r.section);

    /** CSV 分片阈值：每 2 万条数据切一个文件（防止 Excel 打开大文件卡死）。 */
    public static final int SPLIT_ROWS = 20000;

    /**
     * 全量 CSV 导出（分片，<b>流式</b>）：≤2 万条单文件 {base}_全量.csv；超出按序切 {base}_全量_001.csv、_002…。
     * 行直接从 result.jsonl 流入 CSV，不在堆上驻留列表——大作业（数百万行）的全量导出曾是
     * 自动生成任务的主要 OOM 源。各分片表头列宽按整批统一（先流式扫一遍取最大栏位数）。
     */
    public static List<Path> writeFullCsv(Path dir, JobRecord job, Predicate<RowDiff> filter) {
        return writeFullCsv(dir, base(job), job, filter);
    }

    /** 显式基名版（后台导出：文件名附带归属组）。 */
    public static List<Path> writeFullCsv(Path dir, String baseName, JobRecord job, Predicate<RowDiff> filter) {
        CompareConfig cfg = compareConfig(job);
        List<com.textdiff.store.JobMeta.DynCol> dyn = dynCols(job);
        com.textdiff.store.JobMeta.Join join = joinOf(job);
        int width = scanFullWidth(job, filter, join);
        return streamCsv(dir, baseName, "_全量.csv", job, filter,
                new PartedRowWriter() {
                    @Override public void header(java.io.BufferedWriter w) throws java.io.IOException {
                        CsvExporter.writeFullHeader(w, cfg.columnNames, width, dyn, join);
                    }
                    @Override public boolean row(java.io.BufferedWriter w, RowDiff r) throws java.io.IOException {
                        CsvExporter.writeFullRow(w, r, cfg.columnNames, width, dyn, cfg.sourceA, cfg.sourceB, cfg, join);
                        return true;
                    }
                });
    }

    /**
     * 差异 CSV 导出（分片，流式，<b>整合格式</b>）：一条差异记录一行，全部差异栏位合并进
     * 「差异明细」单元格（{@code [栏位不一致 @N] A:'..' B:'..'} / 关注栏位 {@code [X-YYYY @N] …}；
     * 单方存在写存在侧主键、另一侧留空）。monitor 可空（未导入监测配置）。
     * ≤2 万行单文件，超出切 {base}_差异_001.csv…。
     */
    public static List<Path> writeDiffCsv(Path dir, JobRecord job, Predicate<RowDiff> filter,
                                          java.util.Map<Integer, com.textdiff.store.DiscardField> monitor) {
        CompareConfig cfg = compareConfig(job);
        List<com.textdiff.store.JobMeta.DynCol> dyn = dynCols(job);
        com.textdiff.store.JobMeta.Join join = joinOf(job);
        return streamCsv(dir, base(job), "_差异.csv", job, filter,
                new PartedRowWriter() {
                    @Override public void header(java.io.BufferedWriter w) throws java.io.IOException {
                        CsvExporter.writeDiffRecHeader(w, cfg.condEnabled(), join);
                    }
                    @Override public boolean row(java.io.BufferedWriter w, RowDiff r) throws java.io.IOException {
                        return CsvExporter.writeDiffRecRow(w, r, cfg.columnNames, dyn, monitor,
                                cfg.sourceA, cfg.sourceB, cfg, join);
                    }
                });
    }

    /** 兼容入口：无监测前缀的差异 CSV（整合格式，全部 [栏位不一致 @N]）。 */
    public static List<Path> writeDiffCsv(Path dir, JobRecord job, Predicate<RowDiff> filter) {
        return writeDiffCsv(dir, job, filter, null);
    }

    /**
     * 差异对比 Excel（v0.9.17 验收需求②）：{base}_差异对比.xlsx——Sheet1「总览」（配置/时间/数量对比/
     * 头部字段对照/差异栏位分布）+ Sheet2「差异记录详情」（差异CSV整合格式同构内容）。
     * 单文件不切片（SXSSF 流式，差异行上限为 Excel 单表 104 万行）。
     */
    public static Path writeDiffExcel(Path dir, JobRecord job, Predicate<RowDiff> filter,
                                      java.util.Map<Integer, com.textdiff.store.DiscardField> monitor) {
        return writeDiffExcel(dir, base(job), job, filter, monitor);
    }

    /** 显式基名版（后台导出：文件名附带归属组）。 */
    public static Path writeDiffExcel(Path dir, String baseName, JobRecord job, Predicate<RowDiff> filter,
                                      java.util.Map<Integer, com.textdiff.store.DiscardField> monitor) {
        Path out = dir.resolve(baseName + "_差异对比.xlsx");
        return DiffDetailExcel.write(out, job, filter, monitor);
    }

    /**
     * 仅差异栏位 CSV 导出（分片，流式）：一条字段差异一行（键值/栏位号/栏位名/{srcA}值/{srcB}值）。
     * ≤2 万行单文件，超出切 {base}_仅差异栏位_001.csv…。
     */
    public static List<Path> writeDiffFieldsCsv(Path dir, JobRecord job, Predicate<RowDiff> filter) {
        CompareConfig cfg = compareConfig(job);
        List<String> names = cfg.columnNames;
        List<com.textdiff.store.JobMeta.DynCol> dyn = dynCols(job);
        com.textdiff.store.JobMeta.Join join = joinOf(job);
        return streamCsv(dir, base(job), "_仅差异栏位.csv", job, filter,
                new PartedRowWriter() {
                    @Override public void header(java.io.BufferedWriter w) throws java.io.IOException {
                        CsvExporter.writeDiffHeader(w, cfg.sourceA, cfg.sourceB, cfg.condEnabled(), join);
                    }
                    @Override public boolean row(java.io.BufferedWriter w, RowDiff r) throws java.io.IOException {
                        return CsvExporter.writeDiffRow(w, r, names, dyn, cfg, join);
                    }
                });
    }

    /** 全量 CSV 列宽 = 各行 A/B 栏位数的最大值（流式扫描，仅取长度不驻留行）。 */
    private static int scanFullWidth(JobRecord job, Predicate<RowDiff> filter,
                                     com.textdiff.store.JobMeta.Join join) {
        int k = join != null && join.fetchColumns != null ? join.fetchColumns.size() : 0;
        try (var stream = ResultFiles.stream(Path.of(job.resultDir).resolve(ResultFiles.RESULT_JSONL))) {
            int[] width = {0};
            stream.filter(filter).forEach(r -> {
                int extra = r.link != null ? k : 0;
                int la = r.aCols != null ? Math.max(0, r.aCols.length - extra) : 0;
                int lb = r.bCols != null ? Math.max(0, r.bCols.length - extra) : 0;
                width[0] = Math.max(width[0], Math.max(la, lb));
            });
            return k > 0 ? width[0] + k : width[0];
        }
    }

    private interface PartedRowWriter {
        void header(java.io.BufferedWriter w) throws java.io.IOException;

        /** 写一条记录；返回是否产出内容（决定空结果是否仍落仅表头文件）。 */
        boolean row(java.io.BufferedWriter w, RowDiff r) throws java.io.IOException;
    }

    /**
     * 流式分片写：逐条从 result.jsonl 读取直接写当前分片，满 {@link #SPLIT_ROWS} 条关闭并开下一片。
     * 首片先按无序号命名（{base}{suffix}），出现第二片时改名 {base}{stem}_001 保持既有命名契约。
     * 一条记录都不产出时仍落一个仅表头的文件（与旧实现一致）。
     */
    private static List<Path> streamCsv(Path dir, String base, String suffix, JobRecord job,
                                        Predicate<RowDiff> filter, PartedRowWriter writer) {
        try {
            List<Path> out = new ArrayList<>();
            String stem = suffix.substring(0, suffix.length() - ".csv".length());
            java.io.BufferedWriter w = null;
            Path cur = null;
            int inPart = 0, partIdx = 0;
            boolean anyContent = false;
            try (var stream = ResultFiles.stream(Path.of(job.resultDir).resolve(ResultFiles.RESULT_JSONL))) {
                for (RowDiff r : (Iterable<RowDiff>) stream.filter(filter)::iterator) {
                    if (w == null) {
                        if (partIdx == 0) {
                            cur = dir.resolve(base + suffix);
                        } else {
                            if (partIdx == 1) { // 首片升级为序号命名
                                Path renamed = dir.resolve(base + stem + String.format("_%03d.csv", 1));
                                Files.move(cur, renamed, StandardCopyOption.REPLACE_EXISTING);
                                out.set(0, renamed);
                                cur = renamed;
                            }
                            cur = dir.resolve(base + stem + String.format("_%03d.csv", partIdx + 1));
                        }
                        w = CsvExporter.newBomWriter(cur);
                        writer.header(w);
                        out.add(cur);
                    }
                    anyContent |= writer.row(w, r);
                    if (++inPart >= SPLIT_ROWS) {
                        w.close();
                        w = null;
                        inPart = 0;
                        partIdx++;
                    }
                }
            }
            if (w != null) w.close();
            if (out.isEmpty()) { // 空结果：仍落仅表头的单文件
                Path f = dir.resolve(base + suffix);
                try (java.io.BufferedWriter bw = CsvExporter.newBomWriter(f)) {
                    writer.header(bw);
                }
                out.add(f);
            }
            return out;
        } catch (java.io.IOException e) {
            throw new UncheckedIOException("CSV 分片导出失败: " + base + suffix, e);
        }
    }

    /** 下载文件名基名：优先用户标签，其次昵称；非法文件名字符替换为 _。 */
    public static String base(JobRecord job) {
        String name = job.label != null && !job.label.isEmpty() ? job.label : job.nickname;
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /** 基名 + 归属组后缀（type_parm.ownership_group）：后台导出文件名附带，便于分辨同名作业；空组/已含组名原样返回。 */
    public static String base(JobRecord job, String ownershipGroup) {
        String b = base(job);
        String g = ownershipGroup == null ? "" : ownershipGroup.strip();
        if (g.isEmpty() || b.contains(g)) return b;
        return b + "_归属组" + g.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /** 多个 CSV 打包 ZIP（条目名 UTF-8）。 */
    public static void zip(Path zipFile, List<Path> files) {
        try {
            Files.createDirectories(zipFile.getParent());
            try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zipFile),
                    java.nio.charset.Charset.forName("UTF-8"))) {
                for (Path f : files) {
                    z.putNextEntry(new ZipEntry(f.getFileName().toString()));
                    z.write(Files.readAllBytes(f));
                    z.closeEntry();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("ZIP 打包失败: " + zipFile, e);
        }
    }
}
