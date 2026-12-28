package com.textdiff.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * 核心对比引擎（M1a：内存 HashMap 索引）。对等 Python comparator.py。
 *
 * 算法（时间 O(nA+nB)，空间 O(键数)）：
 *   1. 流式读 A，按主键建索引。
 *   2. 流式读 B，按主键查 A：命中则列级比对（equal/diff），未命中为 only_b。
 *   3. 遍历 A 中未被命中的键 → only_a。
 *   4. trailer 记录按元数据键对齐独立比对。
 * 字符级高亮在前端按 a/b 列实时计算，后端只输出差异列索引 + Summary。
 * M1b 将以 mmap 行存储 + MemorySegment 堆外哈希表替换内存索引。
 */
public final class Comparator {
    private Comparator() {}

    static final List<String> KEY_TRAILER_FIELDS = List.of(
            "RecNum", "SysID", "TabName", "Version", "GenTime",
            "CycFlag", "DataStartDate", "DataEndDate");

    private static void addDupSample(Summary summary, String key) {
        if (summary.dupKeySamples.size() < Summary.DUP_SAMPLE_CAP && !summary.dupKeySamples.contains(key)) {
            summary.dupKeySamples.add(key);
        }
    }

    /** 重复键 TOP 统计：仅记录先出现的 10 个键，其后继续累计这些键的次数。 */
    private static void trackDup(LinkedHashMap<String, Long> dup, String key) {
        if (dup.size() < Summary.DUP_TOP_CAP || dup.containsKey(key)) {
            dup.merge(key, 1L, Long::sum);
        }
    }

    private static List<Summary.KeyCount> toDupTop(LinkedHashMap<String, Long> dup) {
        List<Summary.KeyCount> out = new ArrayList<>();
        for (Map.Entry<String, Long> e : dup.entrySet()) out.add(new Summary.KeyCount(e.getKey(), e.getValue()));
        return out;
    }

    /** 比对两条记录各列，返回差异列索引（0-based）。一律比原值；omit/ignore 列跳过；长度不齐按空串补。 */
    public static int[] compareCols(String[] aCols, String[] bCols, Rules.RuleEngine engine) {
        int la = aCols.length, lb = bCols.length;
        int n = Math.max(la, lb);
        List<Integer> diff = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (engine.skip.contains(i)) continue;
            String a = i < la ? aCols[i] : "";
            String b = i < lb ? bCols[i] : "";
            if (!a.equals(b)) diff.add(i);
        }
        int[] out = new int[diff.size()];
        for (int i = 0; i < out.length; i++) out[i] = diff.get(i);
        return out;
    }

    private static void compareTrailer(Parser.TrailerData ta, Parser.TrailerData tb,
                                       ResultSink sink, Summary summary) {
        Map<String, String> a = new LinkedHashMap<>();
        for (Parser.Rec r : ta.records) a.put(r.key(), r.value());  // 重复键后者覆盖
        Map<String, String> b = new LinkedHashMap<>();
        for (Parser.Rec r : tb.records) b.put(r.key(), r.value());

        TreeSet<String> keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (String key : keys) {
            boolean inA = a.containsKey(key), inB = b.containsKey(key);
            String av = a.getOrDefault(key, ""), bv = b.getOrDefault(key, "");
            if (inA && inB) {
                if (!av.equals(bv)) {
                    sink.addRow(RowDiff.diff(key, Status.SECTION_TRAILER,
                            new String[]{av}, new String[]{bv}, new int[]{0}));
                } else {
                    sink.addRow(RowDiff.equal(key, Status.SECTION_TRAILER, new String[]{av}, new String[]{bv}));
                }
            } else if (inA) {
                sink.addRow(RowDiff.onlyA(key, Status.SECTION_TRAILER, new String[]{av}));
            } else {
                sink.addRow(RowDiff.onlyB(key, Status.SECTION_TRAILER, new String[]{bv}));
            }
        }

        for (String field : KEY_TRAILER_FIELDS) {
            if (ta.meta.containsKey(field) || tb.meta.containsKey(field)) {
                String av = ta.meta.get(field), bv = tb.meta.get(field);
                summary.trailerFields.put(field, new Summary.TrailerField(av, bv, Objects.equals(av, bv)));
            }
        }
    }

    /** 默认堆外预算：环境 TEXTDIFF_MAX_IN_MEMORY_BYTES，否则 1 GiB（对等 Python）。 */
    public static long defaultMaxInMemoryBytes() {
        String e = System.getenv("TEXTDIFF_MAX_IN_MEMORY_BYTES");
        if (e != null && !e.isBlank()) {
            try { return Long.parseLong(e.trim()); } catch (NumberFormatException ignored) {}
        }
        return 1024L * 1024 * 1024;
    }

    public static CompareOutcome compareFiles(Path pathA, Path pathB, CompareConfig config,
                                              ResultSink sink) throws IOException {
        return compareFiles(pathA, pathB, config, sink,
                defaultMaxInMemoryBytes(), Path.of(System.getProperty("java.io.tmpdir")));
    }

    public static CompareOutcome compareFiles(Path pathA, Path pathB, CompareConfig config,
                                              ResultSink sink, long maxInMemoryBytes, Path tmpDir)
            throws IOException {
        return compareFiles(pathA, pathB, config, sink, maxInMemoryBytes, tmpDir, null, null);
    }

    /**
     * 混合编码转码版：tA/tB 非空时对应侧先做特殊编码字段转码（如 EBCDIC 内嵌 UTF-16 栏位），
     * 再切主键、比对——主键与差异判定均基于转码后的可读文本。
     */
    public static CompareOutcome compareFiles(Path pathA, Path pathB, CompareConfig config,
                                              ResultSink sink, long maxInMemoryBytes, Path tmpDir,
                                              FieldTranscoder transA, FieldTranscoder transB)
            throws IOException {
        return compareFiles(pathA, pathB, config, sink, maxInMemoryBytes, tmpDir, transA, transB, null);
    }

    /**
     * CTIS 动态栏位版：dynSpecs 非空时，配置的父栏位在比对阶段按 '~~' 编号展开为虚拟子列
     * （子栏位差异即栏位差异，diff_cols/频次/导出均按虚拟子列；编号配对与出现顺序无关）。
     */
    public static CompareOutcome compareFiles(Path pathA, Path pathB, CompareConfig config,
                                              ResultSink sink, long maxInMemoryBytes, Path tmpDir,
                                              FieldTranscoder transA, FieldTranscoder transB,
                                              List<DynExpand.Spec> dynSpecs)
            throws IOException {
        return compareFiles(pathA, pathB, config, sink, maxInMemoryBytes, tmpDir, transA, transB,
                dynSpecs, null);
    }

    /**
     * 带子字段跳过版：omitSubLabels（如 "107-1B"，匹配忽略大小写）命中的子字段在对比中被屏蔽——
     * 不比较、不进 diff、不注册虚拟列；父栏位其余子字段正常比对。null/空 = 无跳过。
     *
     * <p>条件对比路由（config.condGroups 非空时启用）：解析转码后的行按条件谓词求值分桶
     * （组 0..G-1 按配置顺序首中生效，桶 G = 顶层默认规则兜底），各桶独立主键与跳过集、
     * 独立 KeyIndex 配对；跨桶不配对即各报单方存在。未开启时行为与既有完全一致（单桶）。
     */
    public static CompareOutcome compareFiles(Path pathA, Path pathB, CompareConfig config,
                                              ResultSink sink, long maxInMemoryBytes, Path tmpDir,
                                              FieldTranscoder transA, FieldTranscoder transB,
                                              List<DynExpand.Spec> dynSpecs, Set<String> omitSubLabels)
            throws IOException {
        Rules.RuleEngine engine = new Rules.RuleEngine(config);
        List<CondGroup> groups = config.condGroups == null ? List.of() : config.condGroups;
        int nBuckets = groups.size() + 1;
        boolean routed = !groups.isEmpty();
        // 每个桶（组）内的每条子规则独立引擎（覆盖令牌可按子规则不同）；兜底桶 = 顶层引擎
        Rules.RuleEngine[][] engines = new Rules.RuleEngine[groups.size()][];
        for (int g = 0; g < groups.size(); g++) {
            List<CondGroup.SubRule> subs = groups.get(g).subRules();
            engines[g] = new Rules.RuleEngine[subs.size()];
            for (int s = 0; s < subs.size(); s++) {
                engines[g][s] = new Rules.RuleEngine(bucketConfig(config, subs.get(s)));
            }
        }
        java.util.function.Function<String[], Route> route = routed ? routeOf(groups) : null;

        String delim = config.delimiter;
        String tp = config.trailerPrefix;
        String encA = Encoding.resolveEncoding(pathA, config.encodingA, delim);
        String encB = Encoding.resolveEncoding(pathB, config.encodingB, delim);
        DynExpand dyn = DynExpand.of(dynSpecs, omitSubLabels);

        Summary summary = new Summary();
        Parser.TrailerData trailerA = new Parser.TrailerData();
        Parser.TrailerData trailerB = new Parser.TrailerData();
        long[] statARows = routed ? new long[nBuckets] : null;
        long[] statBRows = routed ? new long[nBuckets] : null;
        long[] statEqual = routed ? new long[nBuckets] : null;
        long[] statDiff = routed ? new long[nBuckets] : null;
        long[] statOnlyA = routed ? new long[nBuckets] : null;
        long[] statOnlyB = routed ? new long[nBuckets] : null;
        boolean spilled = false;
        boolean trimSpace = config.trimSpace;

        // 每桶独立合并索引（A 侧行 + B 键标志位）；堆外预算均摊（64 MiB 下限），超大文件按桶各自溢出
        KeyIndex[] indexes = new KeyIndex[nBuckets];
        long perBudget = routed ? Math.max(64L * 1024 * 1024, maxInMemoryBytes / nBuckets) : maxInMemoryBytes;
        try {
            for (int b = 0; b < nBuckets; b++) indexes[b] = new AutoKeyIndex(tmpDir, perBudget);
            LinkedHashMap<String, Long> dupA = new LinkedHashMap<>();
            LinkedHashMap<String, Long> dupB = new LinkedHashMap<>();
            // 阶段 1：建 A 索引；put 前探查以捕获重复键（主键唯一性检测，需求：键应唯一定位一条记录）
            // 惰性行流：行不整表驻留（parseData 的 List 版本曾是大文件 OOM 总根因）
            try (Stream<String> la = Encoding.iterLines(pathA, encA, delim);
                 Stream<String[]> rowsA = Parser.dataRows(la, delim, tp, trailerA)) {
                for (java.util.Iterator<String[]> it = rowsA.iterator(); it.hasNext(); ) {
                    String[] cols = it.next();
                    if (transA != null) cols = transA.apply(cols);
                    String[] cmp = trimSpace ? trimCols(cols) : cols;
                    Route r = route == null ? null : route.apply(cmp);
                    int g = r == null ? -1 : r.group();
                    int b = r == null ? groups.size() : r.group();
                    Rules.RuleEngine rowEngine = r == null ? engine : engines[r.group()][r.sub()];
                    String key = keyOf(rowEngine, cmp);
                    if (key == null) { summary.malformedA++; continue; }
                    KeyIndex index = indexes[b];
                    if (index.get(key) != null) {
                        summary.keyDupA++;
                        addDupSample(summary, key);
                        trackDup(dupA, key);
                    }
                    index.put(key, cols);
                    if (routed) statARows[b]++;
                }
            }

            // 阶段 2：流式比对 B；bKeys 仅存键集，检测 B 侧重复键
            try (Stream<String> lb = Encoding.iterLines(pathB, encB, delim);
                 Stream<String[]> rowsB = Parser.dataRows(lb, delim, tp, trailerB)) {
                for (java.util.Iterator<String[]> it = rowsB.iterator(); it.hasNext(); ) {
                    String[] cols = it.next();
                    if (transB != null) cols = transB.apply(cols);
                    String[] cmp = trimSpace ? trimCols(cols) : cols;
                    Route r = route == null ? null : route.apply(cmp);
                    int g = r == null ? -1 : r.group();
                    int b = r == null ? groups.size() : r.group();
                    Rules.RuleEngine rowEngine = r == null ? engine : engines[r.group()][r.sub()];
                    String key = keyOf(rowEngine, cmp);
                    if (key == null) { summary.malformedB++; continue; }
                    if (routed) statBRows[b]++;
                    KeyIndex index = indexes[b];
                    boolean bDup = index.markB(key);
                    if (bDup) {
                        summary.keyDupB++;
                        addDupSample(summary, key);
                        trackDup(dupB, key);
                    }
                    String[] aCols = index.get(key);
                    if (aCols == null) {
                        sink.addRow(condWrap(dynAttach(RowDiff.onlyB(key, Status.SECTION_DATA, cols),
                                        dyn != null ? dyn.expandSingle(cmp, rowEngine.skip, false) : null),
                                routed, g));
                        summary.onlyB++;
                        if (routed) statOnlyB[b]++;
                    } else {
                        index.markSeen(key);
                        String[] cmpA = trimSpace ? trimCols(aCols) : aCols;
                        int[] diffCols;
                        List<DynExpand.Val> vals = null;
                        if (dyn != null) {
                            DynExpand.RowResult rr = dyn.compareRow(cmpA, cmp, rowEngine.skip);
                            diffCols = rr.diffCols();
                            vals = rr.vals();
                        } else {
                            diffCols = compareCols(cmpA, cmp, rowEngine);
                        }
                        if (diffCols.length > 0) {
                            sink.addRow(condWrap(dynAttach(
                                    RowDiff.diff(key, Status.SECTION_DATA, aCols, cols, diffCols), vals), routed, g));
                            summary.diff++;
                            if (routed) statDiff[b]++;
                            for (int ci : diffCols) summary.diffColFreq.merge(ci, 1L, Long::sum);
                        } else {
                            // equal：保留 B 侧真实列数组，确保跳过栏位 A/B 各自展示真实原始值
                            sink.addRow(condWrap(dynAttach(
                                    RowDiff.equal(key, Status.SECTION_DATA, aCols, cols), vals), routed, g));
                            summary.equal++;
                            if (routed) statEqual[b]++;
                        }
                    }
                }
            }

            // 阶段 3：仅 A 存在（按桶归并输出，桶序 = 条件组配置顺序，默认桶在末尾）
            for (int b = 0; b < nBuckets; b++) {
                int g = b == groups.size() ? -1 : b; // 默认桶行标注 -1（兜底组）
                for (Map.Entry<String, String[]> e : indexes[b].unseen()) {
                    // 重路由取行子规则引擎（skip 集按子规则覆盖可能不同；与索引期路由同源确定）
                    Route rr2 = route == null ? null : route.apply(e.getValue());
                    Rules.RuleEngine rowEngine = rr2 == null ? engine : engines[rr2.group()][rr2.sub()];
                    sink.addRow(condWrap(dynAttach(
                                    RowDiff.onlyA(e.getKey(), Status.SECTION_DATA, e.getValue()),
                                    dyn != null ? dyn.expandSingle(e.getValue(), rowEngine.skip, true) : null),
                            routed, g));
                    summary.onlyA++;
                    if (routed) statOnlyA[b]++;
                }
            }
            for (KeyIndex ix : indexes) {
                if (ix.spilled()) spilled = true;
            }
            summary.dupTopA = toDupTop(dupA);
            summary.dupTopB = toDupTop(dupB);
        } finally {
            for (KeyIndex ix : indexes) {
                if (ix != null) {
                    try {
                        ix.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (routed) {
            for (int b = 0; b < nBuckets; b++) {
                summary.condStats.add(new Summary.CondStat(
                        b == groups.size() ? "默认" : groups.get(b).name(),
                        statARows[b], statBRows[b], statEqual[b], statDiff[b], statOnlyA[b], statOnlyB[b]));
            }
        }
        if (dyn != null && !dyn.descs().isEmpty()) summary.dynCols = dyn.descs();

        // 阶段 4：trailer 对比
        compareTrailer(trailerA, trailerB, sink, summary);

        // 汇总
        summary.dataRowsA = trailerA.dataCount;
        summary.dataRowsB = trailerB.dataCount;
        summary.trailerRowsA = trailerA.records.size();
        summary.trailerRowsB = trailerB.records.size();
        summary.totalA = summary.dataRowsA + summary.trailerRowsA;
        summary.totalB = summary.dataRowsB + summary.trailerRowsB;
        summary.recnumCheckA = Parser.recnumCheck(trailerA);
        summary.recnumCheckB = Parser.recnumCheck(trailerB);

        return new CompareOutcome(summary, encA, encB, spilled);
    }

    /**
     * 取记录主键：配置了 KEYSEQ 用主键列；未配置任何主键时整行作键（等价「整行对比」模式）；
     * 仅当主键列越界（列不足/格式异常）返回 null 计入 malformed。
     */
    /** 去首尾空格（半角空格、制表符、全角空格 U+3000）；栏位内部空格保留，原串为 null 返回空串。 */
    public static String stripEdges(String s) {
        if (s == null || s.isEmpty()) return "";
        int a = 0, b = s.length();
        while (a < b && isEdgeSpace(s.charAt(a))) a++;
        while (b > a && isEdgeSpace(s.charAt(b - 1))) b--;
        return a == 0 && b == s.length() ? s : s.substring(a, b);
    }

    private static boolean isEdgeSpace(char c) {
        return c == ' ' || c == '\t' || c == '　';
    }

    /** 栏位去首尾空格副本（供去空格前处理模式的建键/比较使用，不改动原始数组）。 */
    public static String[] trimCols(String[] cols) {
        if (cols == null || cols.length == 0) return cols == null ? new String[0] : cols;
        String[] out = new String[cols.length];
        for (int i = 0; i < cols.length; i++) out[i] = stripEdges(cols[i]);
        return out;
    }

    private static String keyOf(Rules.RuleEngine engine, String[] cols) {
        if (engine.keyColumns.isEmpty()) return String.join(Rules.KEY_SEP, cols);
        return engine.keyOf(cols);
    }

    /** 行路由命中：组序号（0..G-1，桶下标）+ 组内子规则序号（行引擎选择）。 */
    private record Route(int group, int sub) {}

    /** 条件组桶配置：子规则覆盖令牌缺省继承顶层；REPLACE 等解析层规则随作业统一。 */
    private static CompareConfig bucketConfig(CompareConfig base, CondGroup.SubRule s) {
        CompareConfig c = new CompareConfig();
        c.keyColumns = s.keyColumns() != null ? s.keyColumns() : base.keyColumns;
        c.omitColumns = s.omitColumns() != null ? s.omitColumns() : base.omitColumns;
        c.ignoreColumns = s.ignoreColumns() != null ? s.ignoreColumns() : base.ignoreColumns;
        c.replaceRules = base.replaceRules;
        return c;
    }

    /**
     * 行路由：外层组顺序、内层组内子规则顺序，首个全部谓词命中的子规则生效；全不命中返回 null
     * （默认兜底桶，桶下标 = 组数）。group 直接作为结果行 cond 标注（null 行 = 默认组）。
     */
    private static java.util.function.Function<String[], Route> routeOf(List<CondGroup> groups) {
        return cols -> {
            for (int g = 0; g < groups.size(); g++) {
                List<CondGroup.SubRule> subs = groups.get(g).subRules();
                for (int s = 0; s < subs.size(); s++) {
                    boolean all = true;
                    for (CondPredicate p : subs.get(s).predicates()) {
                        if (!p.test(cols)) {
                            all = false;
                            break;
                        }
                    }
                    if (all) return new Route(g, s);
                }
            }
            return null;
        };
    }

    /** 开启条件对比时给结果行标注组序号（默认组 -1）；未开启零变更（cond 保持 -1）。 */
    private static RowDiff condWrap(RowDiff row, boolean routed, int group) {
        return routed ? row.withCond(group) : row;
    }

    /** 子值列表非空才附加（保持非 CTIS 行为零变更）。 */
    private static RowDiff dynAttach(RowDiff row, List<DynExpand.Val> vals) {
        return vals == null || vals.isEmpty() ? row : row.withDyn(vals);
    }
}
