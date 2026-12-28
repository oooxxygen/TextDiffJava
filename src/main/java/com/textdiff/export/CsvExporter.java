package com.textdiff.export;

import com.textdiff.engine.CompareConfig;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import com.textdiff.store.JobMeta;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4180 CSV 导出（零依赖，自实现转义）。
 * ① 全量导出：单栏位表头（field 表字段名+列序号，如 DATA(28)，不区分 A/B）；主键匹配有差异的记录
 *    按 A/B 分区各写一行（栏位取本侧文本原值，状态标注侧别），其余记录一行（存在侧值）；
 *    状态列为前端分区文案（完全匹配/有差异·来源/仅来源存在）。
 * ② 差异导出：仅差异记录，一条字段差异一行。
 * UTF-8 带 BOM（Excel 直接打开中文不乱码）。
 * 展示友好：组合主键内部连接符（0x1F 不可见）在导出层显示为 ':'；超过 15 位的纯数字值
 * 包裹为 ="…" 文本公式，避免 Excel 按数值渲染丢失精度（如 30 位长号变科学计数法）。
 */
public final class CsvExporter {
    private CsvExporter() {}

    /** ≥16 位的纯数字在 Excel 中超出 double 精度（15 位），按文本公式存储以保真展示。 */
    private static final java.util.regex.Pattern LONG_DIGITS = java.util.regex.Pattern.compile("\\d{16,}");

    /** 导出层键值展示：组合主键分隔符 0x1F → ':'。 */
    public static String displayKey(String key) {
        return key == null ? "" : key.replace(com.textdiff.engine.Rules.KEY_SEP, ":");
    }

    /** 行的条件对比徽章文案：cond>=0 → COND{n}（n=组序号 1-based）；-1 → 默认（顶层规则兜底组）。 */
    public static String condBadge(int cond) {
        return cond >= 0 ? "COND" + (cond + 1) : "默认";
    }

    /** 行的条件对比徽章（条件详情版）：{@code COND1（组名：条件文本）}；-1 → {@code 默认（顶层规则兜底）}。 */
    public static String condBadge(int cond, CompareConfig cfg) {
        if (cfg == null || !cfg.condEnabled()) return condBadge(cond);
        return condBadge(cond) + "（" + condText(cond, cfg) + "）";
    }

    /** 条件组描述：组名 + 各子规则条件文本（多字段 AND 用逗号连接，子规则用 || 连接）；cond 越界 = 顶层兜底。 */
    private static String condText(int cond, CompareConfig cfg) {
        if (cond < 0 || cond >= cfg.condGroups.size()) return "顶层规则兜底";
        com.textdiff.engine.CondGroup g = cfg.condGroups.get(cond);
        StringBuilder sb = new StringBuilder();
        if (g.name() != null && !g.name().isEmpty()) sb.append(g.name()).append("：");
        List<String> subs = new ArrayList<>();
        for (com.textdiff.engine.CondGroup.SubRule s : g.subRules()) {
            subs.add(String.join(",", s.predicates().stream().map(p -> p.toText()).toList()));
        }
        sb.append(String.join("||", subs));
        return sb.toString();
    }

    /** 长数字 → ="…" 文本公式（Excel 渲染为文本）；其余原样（escape 转义在拼接时统一处理）。 */
    static String excelSafe(String v) {
        if (v == null || v.isEmpty() || !LONG_DIGITS.matcher(v).matches()) return v;
        return "=\"" + v + "\"";
    }

    /** 全量 CSV 写入（rows 由调用方流式提供）。colNames 可空。 */
    public static void writeFull(Path file, List<RowDiff> rows, List<String> colNames) {
        writeFull(file, rows, colNames, -1);
    }

    /** 全量列宽：各行 A/B 栏位数的最大值（分片切割时按整批统一，保证各分片表头一致）。 */
    public static int fullWidth(List<RowDiff> rows) {
        int width = 0;
        for (RowDiff r : rows) {
            width = Math.max(width, r.aCols == null ? 0 : r.aCols.length);
            width = Math.max(width, r.bCols == null ? 0 : r.bCols.length);
        }
        return width;
    }

    /** 差异栏位摘要：状态为 diff 的记录按「列号-栏位名称；」拼接（其他状态为空串）。 */
    public static String diffLabel(RowDiff r, List<String> colNames) {
        return diffLabel(r, colNames, null);
    }

    /** 差异栏位摘要（CTIS 版）：虚拟子列直接用完整列名（107-1B（数据项名称））。 */
    public static String diffLabel(RowDiff r, List<String> colNames,
                                   List<com.textdiff.store.JobMeta.DynCol> dyn) {
        if (!Status.DIFF.equals(r.status) || r.diffCols == null || r.diffCols.length == 0) return "";
        List<String> names = colNames == null ? List.of() : colNames;
        StringBuilder sb = new StringBuilder();
        for (int col : r.diffCols) {
            if (col >= VBASE) {
                com.textdiff.store.JobMeta.DynCol d = dynOf(dyn, col);
                sb.append(d == null ? String.valueOf(col) : d.name).append('；');
                continue;
            }
            String name = col < names.size() && !names.get(col).isBlank() ? names.get(col) : "栏位" + (col + 1);
            sb.append(col + 1).append('-').append(name).append('；');
        }
        return sb.toString();
    }

    /** CTIS 虚拟子列索引基址（与引擎约定一致）。 */
    static final int VBASE = com.textdiff.engine.DynExpand.VBASE;

    static com.textdiff.store.JobMeta.DynCol dynOf(List<com.textdiff.store.JobMeta.DynCol> dyn, int col) {
        if (dyn == null) return null;
        for (com.textdiff.store.JobMeta.DynCol d : dyn) {
            if (d.index == col) return d;
        }
        return null;
    }

    /** 行级 CTIS 子值（虚拟索引定位；无该子项/该侧缺失返回 ""）。 */
    static String dynVal(RowDiff r, int idx, boolean sideA) {
        if (r.dyn == null) return "";
        for (com.textdiff.engine.DynExpand.Val v : r.dyn) {
            if (v.idx == idx) {
                String s = sideA ? v.a : v.b;
                return s == null ? "" : s;
            }
        }
        return "";
    }

    /** 全量 CSV 写入；width < 0 时按本批行扫描（分片调用方传整批宽度保持表头一致）。 */
    public static void writeFull(Path file, List<RowDiff> rows, List<String> colNames, int width) {
        try (BufferedWriter w = newBomWriter(file)) {
            if (width < 0) width = fullWidth(rows);
            writeFullHeader(w, colNames, width);
            for (RowDiff r : rows) writeFullRow(w, r, colNames, width);
        } catch (IOException e) {
            throw new UncheckedIOException("全量 CSV 导出失败: " + file + " (" + e + ")", e);
        }
    }

    /** 全量 CSV 表头（流式导出按整批宽度统一各分片表头）。 */
    public static void writeFullHeader(BufferedWriter w, List<String> colNames, int width) throws IOException {
        writeFullHeader(w, colNames, width, null);
    }

    /** 全量 CSV 表头（CTIS 版）：真实列后追加虚拟子列（完整列名，单栏位不再区分 A/B）。 */
    public static void writeFullHeader(BufferedWriter w, List<String> colNames, int width,
                                       List<com.textdiff.store.JobMeta.DynCol> dyn) throws IOException {
        writeFullHeader(w, colNames, width, dyn, null);
    }

    /** 全量 CSV 表头：补充列已原生追加在 aCols/bCols 末尾（width 含这 K 个槽位），表头直接对应渲染。 */
    public static void writeFullHeader(BufferedWriter w, List<String> colNames, int width,
                                       List<com.textdiff.store.JobMeta.DynCol> dyn, JobMeta.Join join)
            throws IOException {
        List<String> names = colNames == null ? List.of() : colNames;
        List<String> lh = joinHeaders(join);
        int k = lh.size();
        int linkStart = k > 0 ? Math.max(0, width - k) : width;
        w.write("键值,状态,差异栏位");
        for (int i = 0; i < width; i++) {
            String h = i >= linkStart ? lh.get(i - linkStart) : colHeader(names, i);
            w.write("," + escape(h));
        }
        if (dyn != null) {
            for (com.textdiff.store.JobMeta.DynCol d : dyn) {
                w.write("," + escape(d.name));
            }
        }
        w.write("\r\n");
    }

    /** 关联取数列的表头名：关联·fetchNames[i]（空/缺省回退 栏位<1-based 列号>）。 */
    public static List<String> joinHeaders(JobMeta.Join join) {
        if (join == null) return List.of();
        int n = join.fetchColumns == null ? 0 : join.fetchColumns.size();
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String name = join.fetchNames != null && i < join.fetchNames.size() && join.fetchNames.get(i) != null
                    && !join.fetchNames.get(i).isBlank() ? join.fetchNames.get(i) : null;
            if (name == null) {
                int col = i < (join.fetchColumns == null ? 0 : join.fetchColumns.size()) ? join.fetchColumns.get(i) : i + 1;
                name = "栏位" + col;
            }
            out.add("关联·" + name);
        }
        return out;
    }

    /**
     * 外联补充差异明细（只读提示，不改变原差异明细/状态/计数）：
     * 对 link.diffCols 中的位置列出补充栏位名与两侧值。
     */
    public static String linkDiffDetail(RowDiff r, JobMeta.Join join) {
        if (r == null || r.link == null || r.link.diffCols().length == 0) return "";
        int k = join != null && join.fetchColumns != null ? join.fetchColumns.size() : 0;
        int aLen = r.aCols != null ? r.aCols.length : 0;
        int bLen = r.bCols != null ? r.bCols.length : 0;
        int base = k > 0 ? Math.max(0, Math.max(aLen, bLen) - k) : 0;
        List<String> names = joinHeaders(join);
        List<String> parts = new ArrayList<>();
        for (int idx : r.link.diffCols()) {
            int local = idx - base;
            String name;
            if (local >= 0 && local < names.size()) name = names.get(local).substring("关联·".length());
            else name = "补充列" + (local + 1);
            String av = r.aCols != null && idx < r.aCols.length ? r.aCols[idx] : "";
            String bv = r.bCols != null && idx < r.bCols.length ? r.bCols[idx] : "";
            parts.add(name + " [A=" + av + ", B=" + bv + "]");
        }
        return String.join("; ", parts);
    }

    /** 全量导出单栏位表头：field 表字段名 + 1-based 列序号（DATA(28)）；无名回退 栏位N。 */
    static String colHeader(List<String> names, int i) {
        if (names != null && i < names.size() && !names.get(i).isBlank()) return names.get(i) + "(" + (i + 1) + ")";
        return "栏位" + (i + 1);
    }

    /** 记录状态导出名（与前端分区文案一致）：A/B 侧用配置的来源名（SRCA/SRCB）替换，缺省回退 A/B。 */
    public static String statusText(String status, String srcA, String srcB) {
        if (Status.EQUAL.equals(status)) return "完全匹配";
        if (Status.DIFF.equals(status)) return "有差异";
        if (Status.UNMATCHED_A.equals(status)) return "仅" + blankTo(srcA, "A") + "存在";
        if (Status.UNMATCHED_B.equals(status)) return "仅" + blankTo(srcB, "B") + "存在";
        return status;
    }

    private static String blankTo(String s, String def) {
        return s == null || s.isBlank() ? def : s;
    }

    /** 全量 CSV 单行（流式导出逐行调用，不驻留列表）。 */
    public static void writeFullRow(BufferedWriter w, RowDiff r, List<String> colNames, int width) throws IOException {
        writeFullRow(w, r, colNames, width, null);
    }

    /** 全量 CSV 单行（CTIS 版，来源名缺省 A/B）。 */
    public static void writeFullRow(BufferedWriter w, RowDiff r, List<String> colNames, int width,
                                    List<com.textdiff.store.JobMeta.DynCol> dyn) throws IOException {
        writeFullRow(w, r, colNames, width, dyn, "A", "B");
    }

    /**
     * 全量 CSV 单行（CTIS 版，来源名替换版）：
     * <ul>
     *   <li>完全匹配 / 单方存在 → 一行，单元格取存在侧值（A 空回退 B）。</li>
     *   <li>主键匹配但有差异 → A/B 分区各写一行：栏位取本侧文本原值，状态标注侧别
     *       （{@code 有差异·旧线} / {@code 有差异·新线}），差异栏位仅写列序号及栏位名。</li>
     * </ul>
     */
    public static void writeFullRow(BufferedWriter w, RowDiff r, List<String> colNames, int width,
                                    List<com.textdiff.store.JobMeta.DynCol> dyn, String srcA, String srcB)
            throws IOException {
        writeFullRow(w, r, colNames, width, dyn, srcA, srcB, null);
    }

    /** 全量 CSV 单行（条件对比详情版）：开启时状态列附带命中的条件组与具体条件（状态｜CONDn（组名：条件））。 */
    public static void writeFullRow(BufferedWriter w, RowDiff r, List<String> colNames, int width,
                                    List<com.textdiff.store.JobMeta.DynCol> dyn, String srcA, String srcB,
                                    CompareConfig cfg) throws IOException {
        writeFullRow(w, r, colNames, width, dyn, srcA, srcB, cfg, null);
    }

    /** 全量 CSV 单行（关联补充版）：末尾追加每取数列一格；仅 merged 或 A 侧行取数，B 侧差异行留空。 */
    public static void writeFullRow(BufferedWriter w, RowDiff r, List<String> colNames, int width,
                                    List<com.textdiff.store.JobMeta.DynCol> dyn, String srcA, String srcB,
                                    CompareConfig cfg, JobMeta.Join join) throws IOException {
        boolean cond = cfg != null && cfg.condEnabled();
        List<String> names = colNames == null ? List.of() : colNames;
        boolean origDiff = Status.DIFF.equals(r.status) && r.diffCols != null && r.diffCols.length > 0;
        // BUG1 修正：equal 行若两侧在跳过栏位（非比较列）取值不同，不能再合并成一行取 A 值，
        // 必须输出 A/B 两行各自真实值（状态仍写「完全匹配·来源A/B」，不改写结论）。
        boolean equalSideDiff = !origDiff && Status.EQUAL.equals(r.status) && hasRawSideDiff(r);
        boolean linkOnlyDiff = r.link != null && r.link.diffCols().length > 0
                && r.aCols != null && r.bCols != null;
        if (!origDiff && !equalSideDiff && !linkOnlyDiff) {
            writeFullSideRow(w, r, names, width, dyn, withCond(r.status, "", srcA, srcB, cond, cfg, r), true, true);
            return;
        }
        writeFullSideRow(w, r, names, width, dyn, withCond(r.status, "·" + blankTo(srcA, "A"), srcA, srcB, cond, cfg, r), true, false);
        writeFullSideRow(w, r, names, width, dyn, withCond(r.status, "·" + blankTo(srcB, "B"), srcA, srcB, cond, cfg, r), false, false);
    }

    /** 状态导出名（条件对比详情版）：开启时追加 ｜CONDn（组名：条件），侧别后缀紧随状态词。 */
    private static String withCond(String status, String side, String srcA, String srcB,
                                   boolean cond, CompareConfig cfg, RowDiff r) {
        String base = statusText(status, srcA, srcB) + side;
        return cond ? base + "｜" + condBadge(r.cond, cfg) : base;
    }

    /** equal 行两侧真实列值是否存在差异（跳过栏位差异即为 true）。 */
    private static boolean hasRawSideDiff(RowDiff r) {
        if (r.aCols == null || r.bCols == null) return false;
        int n = Math.max(r.aCols.length, r.bCols.length);
        for (int i = 0; i < n; i++) {
            String a = i < r.aCols.length && r.aCols[i] != null ? r.aCols[i] : "";
            String b = i < r.bCols.length && r.bCols[i] != null ? r.bCols[i] : "";
            if (!a.equals(b)) return true;
        }
        return false;
    }

    /** 全量 CSV 单侧行：merged=非差异行（A 空回退 B，单方存在即存在侧值）；否则严格取 sideA 侧原值。 */
    private static void writeFullSideRow(BufferedWriter w, RowDiff r, List<String> names, int width,
                                         List<com.textdiff.store.JobMeta.DynCol> dyn,
                                         String statusLabel, boolean sideA, boolean merged)
            throws IOException {
        w.write(escape(displayKey(r.key)));
        w.write(',');
        w.write(escape(statusLabel));
        w.write(',');
        w.write(escape(diffLabel(r, names, dyn)));
        for (int i = 0; i < width; i++) {
            String a = r.aCols != null && i < r.aCols.length && r.aCols[i] != null ? r.aCols[i] : "";
            String b = r.bCols != null && i < r.bCols.length && r.bCols[i] != null ? r.bCols[i] : "";
            String v = merged ? (a.isBlank() ? b : a) : (sideA ? a : b);
            w.write(',');
            w.write(escape(excelSafe(v)));
        }
        if (dyn != null) {
            for (com.textdiff.store.JobMeta.DynCol d : dyn) {
                String a = dynVal(r, d.index, true);
                String b = dynVal(r, d.index, false);
                String v = merged ? (a.isBlank() ? b : a) : (sideA ? a : b);
                w.write(',');
                w.write(escape(excelSafe(v)));
            }
        }
        w.write("\r\n");
    }

    /** 差异 CSV：仅 diff 记录，一条字段差异一行（键值/栏位号/栏位名/{srcA}值/{srcB}值）。 */
    public static void writeDiffFields(Path file, List<RowDiff> rows, List<String> colNames,
                                       String srcA, String srcB) {
        try (BufferedWriter w = newBomWriter(file)) {
            writeDiffHeader(w, srcA, srcB);
            for (RowDiff r : rows) writeDiffRow(w, r, colNames);
        } catch (IOException e) {
            throw new UncheckedIOException("差异 CSV 导出失败: " + file + " (" + e + ")", e);
        }
    }

    /** 差异 CSV 表头（来源名替换版）：键值,栏位号,栏位名,{srcA}值,{srcB}值。 */
    public static void writeDiffHeader(BufferedWriter w, String srcA, String srcB) throws IOException {
        writeDiffHeader(w, srcA, srcB, false);
    }

    /** 差异 CSV 表头（条件对比版）：开启时在差异栏位列前插入「对比规则」列（仅开启条件对比的作业）。 */
    public static void writeDiffHeader(BufferedWriter w, String srcA, String srcB, boolean condEnabled)
            throws IOException {
        writeDiffHeader(w, srcA, srcB, condEnabled, null);
    }

    /** 差异 CSV 表头：末尾「外联差异」为仅展示性提示（不计入差异栏位与行状态）。 */
    public static void writeDiffHeader(BufferedWriter w, String srcA, String srcB, boolean condEnabled,
                                       JobMeta.Join join) throws IOException {
        w.write("键值" + (condEnabled ? ",对比规则" : "") + ",栏位号,栏位名,"
                + blankTo(srcA, "A") + "值," + blankTo(srcB, "B") + "值"
                + (join != null ? ",外联差异" : "") + "\r\n");
    }

    // ---- 差异 CSV（整合格式）：一条差异记录一行，全部差异栏位合并进差异明细 ----

    /** 差异 CSV（整合版）表头：键值,状态,差异明细。 */
    public static void writeDiffRecHeader(BufferedWriter w) throws IOException {
        writeDiffRecHeader(w, false);
    }

    /** 差异 CSV（整合版）表头（条件对比版）：开启时状态与差异明细间插入「对比规则」列。 */
    public static void writeDiffRecHeader(BufferedWriter w, boolean condEnabled) throws IOException {
        writeDiffRecHeader(w, condEnabled, null);
    }

    /** 差异 CSV（整合版）表头：末尾「外联差异」为仅展示性提示。 */
    public static void writeDiffRecHeader(BufferedWriter w, boolean condEnabled, JobMeta.Join join)
            throws IOException {
        w.write("键值,状态" + (condEnabled ? ",对比规则" : "") + ",差异明细"
                + (join != null ? ",外联差异" : "") + "\r\n");
    }

    /**
     * 差异 CSV（整合版）单行：一条差异记录一行。
     * <ul>
     *   <li>主键匹配但有差异 → 全部差异栏位整合进一条记录，逐栏位一行拼接进「差异明细」单元格：
     *       {@code [栏位不一致 @3] A:'x' B:'y'}；关注栏位（monitor 命中且类型 1~4）前缀
     *       {@code [X-YYYY @3]}（X=类型序号，如 [1-废弃字段 @3]），非关注栏位默认 [栏位不一致 @3]。</li>
     *   <li>单方存在（仅 A/仅 B）→ 差异明细写存在侧主键、另一侧留空：{@code [仅A存在] A:'k' B:''}。</li>
     * </ul>
     * monitor 可空（未导入监测配置 → 全部 [栏位不一致 @N]）；非差异记录不产出，返回是否写出了内容。
     */
    public static boolean writeDiffRecRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                          List<com.textdiff.store.JobMeta.DynCol> dyn,
                                          java.util.Map<Integer, com.textdiff.store.DiscardField> monitor)
            throws IOException {
        return writeDiffRecRow(w, r, colNames, dyn, monitor, "A", "B");
    }

    /** 来源名替换版：状态列与前端分区文案一致（有差异 / 仅{来源}存在）；差异明细格式不变。 */
    public static boolean writeDiffRecRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                          List<com.textdiff.store.JobMeta.DynCol> dyn,
                                          java.util.Map<Integer, com.textdiff.store.DiscardField> monitor,
                                          String srcA, String srcB) throws IOException {
        return writeDiffRecRow(w, r, colNames, dyn, monitor, srcA, srcB, (CompareConfig) null);
    }

    /** 条件对比版：开启时在状态与差异明细间写「对比规则」徽章（CONDn / 默认）。 */
    public static boolean writeDiffRecRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                          List<com.textdiff.store.JobMeta.DynCol> dyn,
                                          java.util.Map<Integer, com.textdiff.store.DiscardField> monitor,
                                          String srcA, String srcB, CompareConfig cfg) throws IOException {
        return writeDiffRecRow(w, r, colNames, dyn, monitor, srcA, srcB, cfg, null);
    }

    /** 关联补充版：末尾追加 r.sup 的关联补充单元格（无 sup 写空串）。 */
    public static boolean writeDiffRecRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                          List<com.textdiff.store.JobMeta.DynCol> dyn,
                                          java.util.Map<Integer, com.textdiff.store.DiscardField> monitor,
                                          String srcA, String srcB, CompareConfig cfg, JobMeta.Join join)
            throws IOException {
        boolean condEnabled = cfg != null && cfg.condEnabled();
        String[] parts = diffRecParts(r, colNames, dyn, monitor, srcA, srcB);
        if (parts == null) return false;
        w.write(escape(parts[0]));
        w.write(",");
        w.write(parts[1]);
        w.write(",");
        if (condEnabled) {
            w.write(escape(condBadge(r.cond, cfg)));
            w.write(",");
        }
        w.write(escape(parts[2]));
        if (join != null) {
            w.write(",");
            w.write(escape(linkDiffDetail(r, join)));
        }
        w.write("\r\n");
        return true;
    }

    /**
     * 差异记录内容（CSV/Excel 导出共用）：{@code [键值, 状态, 差异明细]}，非差异记录返回 null。
     * 差异明细格式与 writeDiffRecRow 一致：{@code [栏位不一致 @N] A:'x' B:'y'}（关注栏位 [X-YYYY @N] 前缀）。
     */
    public static String[] diffRecParts(RowDiff r, List<String> colNames,
                                        List<com.textdiff.store.JobMeta.DynCol> dyn,
                                        java.util.Map<Integer, com.textdiff.store.DiscardField> monitor,
                                        String srcA, String srcB) {
        if (Status.SECTION_TRAILER.equals(r.section)) return null;
        List<String> names = colNames == null ? List.of() : colNames;
        String key = displayKey(r.key);
        if (Status.DIFF.equals(r.status)) {
            StringBuilder sb = new StringBuilder();
            for (int col : r.diffCols) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(recPrefix(monitor, col)).append(" @").append(col + 1).append("] ")
                        .append(blankTo(srcA, "A")).append(":'")
                        .append(recVal(r, col, names, dyn, true)).append("' ")
                        .append(blankTo(srcB, "B")).append(":'")
                        .append(recVal(r, col, names, dyn, false)).append("'");
            }
            if (sb.length() == 0) return null;
            return new String[]{key, statusText(r.status, srcA, srcB), sb.toString()};
        }
        if (Status.UNMATCHED_A.equals(r.status) || Status.UNMATCHED_B.equals(r.status)) {
            boolean sideA = Status.UNMATCHED_A.equals(r.status);
            String pk = pkOf(r, sideA);
            return new String[]{key.isEmpty() ? pk : key, statusText(r.status, srcA, srcB),
                    sideA ? "[仅" + blankTo(srcA, "A") + "存在] " + blankTo(srcA, "A") + ":'" + pk
                             + "' " + blankTo(srcB, "B") + ":''"
                          : "[仅" + blankTo(srcB, "B") + "存在] " + blankTo(srcA, "A") + ":'' "
                              + blankTo(srcB, "B") + ":'" + pk + "'"};
        }
        return null;
    }

    /** 差异明细行前缀：关注栏位（类型 1~4）→ [X-YYYY，否则 [栏位不一致（与 @N 在调用处拼接）。 */
    private static String recPrefix(java.util.Map<Integer, com.textdiff.store.DiscardField> monitor, int col) {
        if (monitor != null) {
            com.textdiff.store.DiscardField f = monitor.get(col + 1);
            if (f != null) {
                String p = com.textdiff.store.DiscardField.prefix(f.fieldType());
                if (!p.isEmpty()) return p.substring(0, p.length() - 1); // [1-废弃字段 → 拼 " @N]"
            }
        }
        return "[栏位不一致";
    }

    /** 差异明细行的 A/B 值：虚拟子列取行级 dyn 子值；真实列取 aCols/bCols（缺列空串）。 */
    private static String recVal(RowDiff r, int col, List<String> names,
                                 List<com.textdiff.store.JobMeta.DynCol> dyn, boolean sideA) {
        if (col >= VBASE) return dynVal(r, col, sideA);
        String[] cols = sideA ? r.aCols : r.bCols;
        return cols != null && col < cols.length && cols[col] != null ? cols[col] : "";
    }

    /** 单方存在行的主键：优先引擎解析键（仅 A 侧取 key/aCols，仅 B 侧取 key/bCols），缺省回退整行原貌。 */
    private static String pkOf(RowDiff r, boolean sideA) {
        if (r.key != null && !r.key.isBlank()) return displayKey(r.key);
        String[] cols = sideA ? r.aCols : r.bCols;
        if (cols != null && cols.length > 0 && cols[0] != null && !cols[0].isBlank()) return cols[0];
        String raw = sideA ? r.aRaw : r.bRaw;
        return raw == null ? "" : raw.replace("\n", "\\n");
    }

    /** 差异 CSV 单行：非 diff 记录不产出；返回是否写出了内容（空批判断用）。 */
    public static boolean writeDiffRow(BufferedWriter w, RowDiff r, List<String> colNames) throws IOException {
        return writeDiffRow(w, r, colNames, null);
    }

    /** 差异 CSV 单行（条件对比版）：开启时键值后写「对比规则」徽章列。 */
    public static boolean writeDiffRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                       List<com.textdiff.store.JobMeta.DynCol> dyn, boolean condEnabled)
            throws IOException {
        return writeDiffRow(w, r, colNames, dyn, condEnabled ? new CompareConfig() : null);
    }

    /** 差异 CSV 单行（条件对比详情版）：对比规则列写 {@code CONDn（组名：条件）}。 */
    public static boolean writeDiffRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                       List<com.textdiff.store.JobMeta.DynCol> dyn, CompareConfig cfg)
            throws IOException {
        return writeDiffRow(w, r, colNames, dyn, cfg, null);
    }

    /** 差异 CSV 单行（关联补充版）：行尾追加「关联补充」单元格。 */
    public static boolean writeDiffRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                       List<com.textdiff.store.JobMeta.DynCol> dyn, CompareConfig cfg,
                                       JobMeta.Join join)
            throws IOException {
        boolean condEnabled = cfg != null && cfg.condEnabled();
        if (!Status.DIFF.equals(r.status) || r.diffCols == null || r.diffCols.length == 0) return false;
        List<String> names = colNames == null ? List.of() : colNames;
        for (int col : r.diffCols) {
            String no;
            String name;
            String a;
            String b;
            if (col >= VBASE) {
                com.textdiff.store.JobMeta.DynCol d = dynOf(dyn, col);
                no = d == null ? String.valueOf(col) : d.label();
                name = d == null ? "虚拟列" : d.name;
                a = dynVal(r, col, true);
                b = dynVal(r, col, false);
            } else {
                no = String.valueOf(col + 1);
                name = col < names.size() && !names.get(col).isBlank() ? names.get(col) : "栏位" + (col + 1);
                a = r.aCols != null && col < r.aCols.length ? r.aCols[col] : "";
                b = r.bCols != null && col < r.bCols.length ? r.bCols[col] : "";
            }
            w.write(escape(displayKey(r.key)));
            w.write(',');
            if (condEnabled) {
                w.write(escape(condBadge(r.cond, cfg)));
                w.write(',');
            }
            w.write(escape(no));
            w.write(',');
            w.write(escape(name));
            w.write(',');
            w.write(escape(excelSafe(a)));
            w.write(',');
            w.write(escape(excelSafe(b)));
            if (join != null) {
                w.write(',');
                w.write(escape(linkDiffDetail(r, join)));
            }
            w.write("\r\n");
        }
        return true;
    }

    /** 差异 CSV 单行（CTIS 版）：虚拟子列 栏位号=短标签（107-1B）、栏位名=完整列名、值取自行级 dyn。 */
    public static boolean writeDiffRow(BufferedWriter w, RowDiff r, List<String> colNames,
                                       List<com.textdiff.store.JobMeta.DynCol> dyn) throws IOException {
        return writeDiffRow(w, r, colNames, dyn, false);
    }

    public static String escape(String v) {
        if (v == null) return "";
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return '"' + v.replace("\"", "\"\"") + '"';
        }
        return v;
    }

    /** UTF-8 BOM 写入器（导出装配流式分片共用）。 */
    static BufferedWriter newBomWriter(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        out.write('\ufeff');
        return out;
    }
}
