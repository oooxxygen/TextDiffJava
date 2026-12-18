package com.textdiff.custom;

import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import com.textdiff.custom.SegmentParser.Parsed;
import com.textdiff.custom.SegmentParser.Segment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 双侧文本段对比：
 *  - 段按主键配对（免疫段序差异；同主键多段按出现顺序逐一配对）——同键段逐行对照
 *    （行数不同的尾部记单侧缺失行），差异行号进 diffCols；
 *  - 主键未命中的段按段全文精确多重集匹配，余量记单侧；
 *  - 首段之前 / 末段之后的残行按「文件头 / 文件尾」逐行对照。
 * 行展示保持段内原始行（RowDiff.aCols/bCols = 段行数组）。
 */
public final class CustomCompareEngine {
    private CustomCompareEngine() {}

    /** 结果行分区标识（区别于 header/footer/data）。 */
    public static final String SECTION = "segment";

    /** 跨段 :61 流水核对结果分区（独立于整段比较；需主键式 + 场次排序键双配置）。 */
    public static final String SECTION61 = "scene61";

    /** 仅用于「检测到 :61 数据」提示判断；块边界拆分仍由 {@link SceneSorter#split} 统一。 */
    private static final Pattern TAG61 = Pattern.compile("^:61:");

    public record Result(List<RowDiff> rows, CustomSummary summary) {}

    public static Result compare(List<String> linesA, List<String> linesB, CustomFormat cfg) {
        Parsed pa = SegmentParser.parse(linesA, cfg);
        Parsed pb = SegmentParser.parse(linesB, cfg);

        List<RowDiff> rows = new ArrayList<>();
        rows.addAll(compareLooseLines(pa.head(), pb.head(), "文件头"));
        rows.addAll(compareLooseLines(pa.tail(), pb.tail(), "文件尾"));

        LinkedHashMap<String, List<Segment>> keyedA = new LinkedHashMap<>();
        LinkedHashMap<String, List<Segment>> keyedB = new LinkedHashMap<>();
        List<Segment> nullA = splitByKey(pa.segments(), keyedA);
        List<Segment> nullB = splitByKey(pb.segments(), keyedB);

        LinkedHashSet<String> keys = new LinkedHashSet<>(keyedA.keySet());
        keys.addAll(keyedB.keySet());

        long equal = 0, diff = 0, onlyA = 0, onlyB = 0;
        for (String k : keys) {
            List<Segment> da = keyedA.getOrDefault(k, List.of());
            List<Segment> db = keyedB.getOrDefault(k, List.of());
            int m = Math.min(da.size(), db.size());
            for (int t = 0; t < m; t++) {
                Segment x = da.get(t), y = db.get(t);
                if (x.text().equals(y.text())) {
                    rows.add(RowDiff.equal(k, SECTION, toArray(x.lines())));
                    equal++;
                } else {
                    rows.add(RowDiff.diff(k, SECTION, toArray(x.lines()), toArray(y.lines()),
                            diffLines(x.lines(), y.lines())));
                    diff++;
                }
            }
            for (int t = m; t < da.size(); t++) {
                rows.add(RowDiff.onlyA(k, SECTION, toArray(da.get(t).lines())));
                onlyA++;
            }
            for (int t = m; t < db.size(); t++) {
                rows.add(RowDiff.onlyB(k, SECTION, toArray(db.get(t).lines())));
                onlyB++;
            }
        }

        // 无主键段：段全文精确多重集匹配，余量单侧
        Map<String, Integer> textB = new HashMap<>();
        for (Segment s : nullB) textB.merge(s.text(), 1, Integer::sum);
        List<Segment> leftA = new ArrayList<>();
        for (Segment s : nullA) {
            Integer c = textB.get(s.text());
            if (c != null && c > 0) {
                if (c == 1) textB.remove(s.text());
                else textB.put(s.text(), c - 1);
                rows.add(RowDiff.equal(displayKey(s), SECTION, toArray(s.lines())));
                equal++;
            } else {
                leftA.add(s);
            }
        }
        Map<String, Integer> usedB = new HashMap<>();
        for (Segment s : leftA) {
            rows.add(RowDiff.onlyA(displayKey(s), SECTION, toArray(s.lines())));
            onlyA++;
        }
        for (Segment s : nullB) {
            int used = usedB.getOrDefault(s.text(), 0);
            if (used < textB.getOrDefault(s.text(), 0)) {
                usedB.put(s.text(), used + 1);
                continue; // 已与 A 侧对上
            }
            rows.add(RowDiff.onlyB(displayKey(s), SECTION, toArray(s.lines())));
            onlyB++;
        }

        // 跨段 :61 流水核对（独立结果层；需主键式 + 场次排序键双配置才生成）
        List<String> extraWarnings = new ArrayList<>();
        Scene61Result s61 = null;
        boolean scene61On = cfg.compiledSceneSort() != null && cfg.compiledKey() != null;
        if (scene61On) {
            s61 = compare61(pa, pb, cfg);
            rows.addAll(s61.rows());
            CustomSummary.Scene61 t = s61.stats();
            if (t.keyMissingA > 0) {
                extraWarnings.add("A 侧 " + t.keyMissingA + " 个 :61: 块未提取到流水号（场次排序键未命中），按单侧不匹配输出");
            }
            if (t.keyMissingB > 0) {
                extraWarnings.add("B 侧 " + t.keyMissingB + " 个 :61: 块未提取到流水号（场次排序键未命中），按单侧不匹配输出");
            }
            if (t.ownerMissingA > 0) {
                extraWarnings.add("A 侧 " + t.ownerMissingA + " 个 :61: 块所在段主键未命中，无归属主键，按单侧不匹配输出");
            }
            if (t.ownerMissingB > 0) {
                extraWarnings.add("B 侧 " + t.ownerMissingB + " 个 :61: 块所在段主键未命中，无归属主键，按单侧不匹配输出");
            }
            if (t.ambiguousA + t.ambiguousB > 0) {
                extraWarnings.add("跨段 :61 核对存在重复流水号身份（A 侧 " + t.ambiguousA + " 块、B 侧 "
                        + t.ambiguousB + " 块）：先消去完全相同的块，余量按差异行数最少优先配对，无法配对的记单侧不匹配");
            }
        } else if (has61(pa) || has61(pb)) {
            List<String> missing = new ArrayList<>();
            if (cfg.compiledKey() == null) missing.add("主键提取式");
            if (cfg.compiledSceneSort() == null) missing.add("场次排序键");
            extraWarnings.add("检测到 :61: 场次块，但未配置 " + String.join("、", missing)
                    + "，未生成跨段 :61 流水核对");
        }

        CustomSummary sum = new CustomSummary();
        sum.segmentsA = pa.segments().size();
        sum.segmentsB = pb.segments().size();
        sum.equal = equal;
        sum.diff = diff;
        sum.onlyA = onlyA;
        sum.onlyB = onlyB;
        sum.keyMissA = pa.keyMiss();
        sum.keyMissB = pb.keyMiss();
        sum.headLinesA = pa.head().size();
        sum.headLinesB = pb.head().size();
        sum.tailLinesA = pa.tail().size();
        sum.tailLinesB = pb.tail().size();
        sum.startPattern = cfg.startPattern();
        sum.endPattern = cfg.endPattern();
        sum.keyPattern = cfg.keyPattern();
        sum.sceneSort = cfg.sceneSort();
        sum.scene61 = s61 == null ? null : s61.stats();
        sum.warnings.addAll(pa.warnings());
        sum.warnings.addAll(pb.warnings());
        if (cfg.compiledKey() == null && !pa.segments().isEmpty()) {
            sum.warnings.add("未配置主键提取式：按段全文精确匹配，段内任意差异将记为两侧各一段不匹配");
        }
        sum.warnings.addAll(extraWarnings);
        return new Result(rows, sum);
    }

    /** 无主键段的行标识：段首行截断。 */
    private static String displayKey(Segment s) {
        String head = s.lines().isEmpty() ? "" : s.lines().get(0).strip();
        return (head.isEmpty() ? "段@" + s.startLineNo() : head.length() > 60 ? head.substring(0, 60) : head)
                + " @" + s.startLineNo();
    }

    private static List<Segment> splitByKey(List<Segment> segments, Map<String, List<Segment>> keyed) {
        List<Segment> nullKey = new ArrayList<>();
        for (Segment s : segments) {
            if (s.key() == null) nullKey.add(s);
            else keyed.computeIfAbsent(s.key(), k -> new ArrayList<>()).add(s);
        }
        return nullKey;
    }

    /** 头/尾残行逐行对照（行数不同的尾部记单侧缺失）。 */
    private static List<RowDiff> compareLooseLines(List<String> la, List<String> lb, String label) {
        List<RowDiff> out = new ArrayList<>();
        int lines = Math.max(la.size(), lb.size());
        for (int j = 0; j < lines; j++) {
            String va = j < la.size() ? la.get(j) : null;
            String vb = j < lb.size() ? lb.get(j) : null;
            String k = label + "#" + (j + 1);
            if (va == null) {
                out.add(new RowDiff(k, Status.UNMATCHED_B, SECTION, null, new String[]{vb}, new int[0]));
            } else if (vb == null) {
                out.add(new RowDiff(k, Status.UNMATCHED_A, SECTION, new String[]{va}, null, new int[0]));
            } else if (va.equals(vb)) {
                out.add(RowDiff.equal(k, SECTION, new String[]{va}));
            } else {
                out.add(RowDiff.diff(k, SECTION, new String[]{va}, new String[]{vb}, new int[]{0}));
            }
        }
        return out;
    }

    /** 段内差异行号（0-based；一侧缺失的行也计差异）。 */
    static int[] diffLines(List<String> la, List<String> lb) {
        List<Integer> cols = new ArrayList<>();
        int width = Math.max(la.size(), lb.size());
        for (int c = 0; c < width; c++) {
            String va = c < la.size() ? la.get(c) : null;
            String vb = c < lb.size() ? lb.get(c) : null;
            if (va == null || vb == null || !va.equals(vb)) cols.add(c);
        }
        int[] out = new int[cols.size()];
        for (int k = 0; k < out.length; k++) out[k] = cols.get(k);
        return out;
    }

    private static String[] toArray(List<String> lines) {
        return lines.toArray(new String[0]);
    }

    // ---- 跨段 :61 流水核对（section="scene61"）----

    /** 一条 :61 流水块：归属主键（段键，null = 未提取）+ 流水号（场次键，null = 未提取）+ 块行 + 段/块序号（1-based）。 */
    private record T61(String owner, String flow, List<String> lines, int segNo, int blkNo) {}

    private record Scene61Result(List<RowDiff> rows, CustomSummary.Scene61 stats) {}

    /** 是否存在 :61 场次块（提示用，与块拆分边界无关）。 */
    private static boolean has61(Parsed p) {
        return p.segments().stream().flatMap(s -> s.lines().stream()).anyMatch(l -> TAG61.matcher(l).find());
    }

    /**
     * 跨段 :61 流水核对：以 {@code (配置主键捕获值, 场次排序键提取值)} 精确字符串二元组为流水身份
     * （保留前导零/原字符串，不归一化），跨段跨侧配对。
     * <ul>
     *   <li>两侧各恰一次 → 配对（整块行相等 = equal，否则 diff，diffLines 定位块内差异行）；</li>
     *   <li>仅一侧恰一次 → 单侧不匹配；</li>
     *   <li>重复身份（任一侧出现多次）→ 见 {@link #emitGroup}：先消去完全相同的块，余量按差异最少优先配对；</li>
     *   <li>流水号或归属主键未提取的块不跨侧配对，单侧输出并在键中标明。</li>
     * </ul>
     * 输出顺序：A 侧首次出现顺序在前，随后 B 侧未输出身份，结果稳定。
     */
    private static Scene61Result compare61(Parsed pa, Parsed pb, CustomFormat cfg) {
        SceneSorter.Spec spec = cfg.compiledSceneSort();
        Pattern end = cfg.compiledEnd();
        List<T61> ea = collect61(pa, spec, end);
        List<T61> eb = collect61(pb, spec, end);
        CustomSummary.Scene61 st = new CustomSummary.Scene61();
        st.blocksA = ea.size();
        st.blocksB = eb.size();

        // 身份（owner+\0+flow）→ 该侧条目，保序；未提取键的块不进身份组（永不配对）
        Map<String, List<T61>> ga = new LinkedHashMap<>();
        for (T61 e : ea) if (e.owner() != null && e.flow() != null) ga.computeIfAbsent(id(e), k -> new ArrayList<>()).add(e);
        Map<String, List<T61>> gb = new LinkedHashMap<>();
        for (T61 e : eb) if (e.owner() != null && e.flow() != null) gb.computeIfAbsent(id(e), k -> new ArrayList<>()).add(e);

        List<RowDiff> rows = new ArrayList<>();
        java.util.Set<String> emitted = new java.util.HashSet<>();

        // A 侧扫一遍：未提取键块就地输出；身份首次出现即产出该身份的全部结果行
        for (T61 e : ea) {
            if (e.owner() == null || e.flow() == null) {
                rows.add(unmatched61(e, true, st));
                continue;
            }
            String id = id(e);
            if (!emitted.add(id)) continue;
            emitGroup(ga.get(id), gb.getOrDefault(id, List.of()), rows, st);
        }
        // B 侧扫一遍：补 B 侧独有身份与未提取键块
        for (T61 e : eb) {
            if (e.owner() == null || e.flow() == null) {
                rows.add(unmatched61(e, false, st));
                continue;
            }
            String id = id(e);
            if (!emitted.add(id)) continue;
            emitGroup(List.of(), gb.get(id), rows, st);
        }
        return new Scene61Result(rows, st);
    }

    /**
     * 输出一组同身份（归属主键 + 流水号）的结果行；da / db 为该身份在 A / B 侧的块
     * （各自保持出现顺序，可为空）。
     * <ul>
     *   <li>两侧各恰一次 → 配对：整块行相等 = equal，否则 diff（diffLines 定位块内差异行）；</li>
     *   <li>仅一侧恰一次 → 单侧不匹配（键 = 身份本身，唯一无需序号）；</li>
     *   <li>重复身份（任一侧多块）→ ① 块全文精确多重集消去（equal）；② 余量按差异行数最少优先配对
     *       （并列取出现顺序；候选规模超阈值时按出现顺序配对），配对即 diff；③ 仍余下的记单侧不匹配。
     *       重复身份的结果键附 A#i / B#j / A#i/B#j 序号（i、j = 该身份在各自侧的出现序号），保证唯一。</li>
     * </ul>
     */
    private static void emitGroup(List<T61> da, List<T61> db, List<RowDiff> rows, CustomSummary.Scene61 st) {
        int ca = da.size(), cb = db.size();
        String base = rowKey(ca > 0 ? da.get(0) : db.get(0));
        if (ca == 1 && cb == 1) {
            T61 x = da.get(0), y = db.get(0);
            if (x.lines().equals(y.lines())) {
                rows.add(RowDiff.equal(base, SECTION61, toArray(x.lines())));
                st.equal++;
            } else {
                rows.add(RowDiff.diff(base, SECTION61, toArray(x.lines()), toArray(y.lines()),
                        diffLines(x.lines(), y.lines())));
                st.diff++;
            }
            return;
        }
        if (ca + cb == 1) {
            if (ca == 1) {
                rows.add(RowDiff.onlyA(base, SECTION61, toArray(da.get(0).lines())));
                st.onlyA++;
            } else {
                rows.add(RowDiff.onlyB(base, SECTION61, toArray(db.get(0).lines())));
                st.onlyB++;
            }
            return;
        }

        // 重复身份：结果按 A 侧出现顺序输出（A 侧每块至多一行），其后接 B 侧余量
        st.ambiguousA += ca;
        st.ambiguousB += cb;
        boolean[] usedA = new boolean[ca], usedB = new boolean[cb];
        RowDiff[] rowOfA = new RowDiff[ca];
        // ① 块全文精确多重集消去
        for (int i = 0; i < ca; i++) {
            for (int j = 0; j < cb; j++) {
                if (!usedB[j] && da.get(i).lines().equals(db.get(j).lines())) {
                    usedA[i] = usedB[j] = true;
                    rowOfA[i] = RowDiff.equal(dupKey(base, i, j), SECTION61, toArray(da.get(i).lines()));
                    st.equal++;
                    break;
                }
            }
        }
        // ② 余量配对（配对块必不相同 → diff）
        int[] pairOfA = pairRemaining(da, db, usedA, usedB);
        for (int i = 0; i < ca; i++) {
            int j = pairOfA[i];
            if (j < 0) continue;
            T61 x = da.get(i), y = db.get(j);
            rowOfA[i] = RowDiff.diff(dupKey(base, i, j), SECTION61, toArray(x.lines()), toArray(y.lines()),
                    diffLines(x.lines(), y.lines()));
            st.diff++;
        }
        // ③ 仍余下的记单侧
        for (int i = 0; i < ca; i++) {
            if (usedA[i]) continue;
            rowOfA[i] = RowDiff.onlyA(base + " · A#" + (i + 1), SECTION61, toArray(da.get(i).lines()));
            st.onlyA++;
        }
        for (RowDiff r : rowOfA) {
            if (r != null) rows.add(r);
        }
        for (int j = 0; j < cb; j++) {
            if (usedB[j]) continue;
            rows.add(RowDiff.onlyB(base + " · B#" + (j + 1), SECTION61, toArray(db.get(j).lines())));
            st.onlyB++;
        }
    }

    /** 余量配对的候选边上限；超出退化为按出现顺序配对（避免粗粒度流水号下的平方级开销）。 */
    private static final int PAIR_EDGE_CAP = 40_000;

    /**
     * 余量配对：差异行数最少优先（并列取出现顺序），返回 A 侧每块配到的 B 侧序号（-1 = 未配对）；
     * 已配对的块在 usedA / usedB 中置位（调用方据此输出剩余单侧）。
     */
    private static int[] pairRemaining(List<T61> da, List<T61> db, boolean[] usedA, boolean[] usedB) {
        int ca = da.size(), cb = db.size();
        int[] pair = new int[ca];
        java.util.Arrays.fill(pair, -1);
        List<Integer> ra = new ArrayList<>(), rb = new ArrayList<>();
        for (int i = 0; i < ca; i++) if (!usedA[i]) ra.add(i);
        for (int j = 0; j < cb; j++) if (!usedB[j]) rb.add(j);
        if ((long) ra.size() * rb.size() > PAIR_EDGE_CAP) {
            int m = Math.min(ra.size(), rb.size());
            for (int k = 0; k < m; k++) {
                pair[ra.get(k)] = rb.get(k);
                usedA[ra.get(k)] = true;
                usedB[rb.get(k)] = true;
            }
            return pair;
        }
        List<int[]> edges = new ArrayList<>(ra.size() * rb.size()); // {差异行数, A 序, B 序}
        for (int i : ra) {
            for (int j : rb) {
                edges.add(new int[]{diffCount(da.get(i).lines(), db.get(j).lines()), i, j});
            }
        }
        edges.sort((p, q) -> p[0] != q[0] ? Integer.compare(p[0], q[0])
                : p[1] != q[1] ? Integer.compare(p[1], q[1]) : Integer.compare(p[2], q[2]));
        for (int[] e : edges) {
            if (pair[e[1]] >= 0 || usedB[e[2]]) continue;
            pair[e[1]] = e[2];
            usedA[e[1]] = true;
            usedB[e[2]] = true;
        }
        return pair;
    }

    /** 块内差异行数（行数不同的尾部计差异；仅计数，不分配）。 */
    private static int diffCount(List<String> la, List<String> lb) {
        int n = Math.max(la.size(), lb.size()), c = 0;
        for (int k = 0; k < n; k++) {
            String va = k < la.size() ? la.get(k) : null;
            String vb = k < lb.size() ? lb.get(k) : null;
            if (va == null || vb == null || !va.equals(vb)) c++;
        }
        return c;
    }

    /** 重复身份组的配对键：身份 + A#i/B#j（i、j 为 1-based 出现序号）。 */
    private static String dupKey(String base, int i, int j) {
        return base + " · A#" + (i + 1) + "/B#" + (j + 1);
    }

    /**
     * 未提取键（流水号/归属主键 null）的块：单侧输出。
     * 结果键含缺失说明与 侧别#段序.块序（如 {@code A#2.1}），确保同侧多条不重键。
     */
    private static RowDiff unmatched61(T61 e, boolean sideA, CustomSummary.Scene61 st) {
        String owner = e.owner() == null ? "归属主键未提取" : e.owner();
        String flow = e.flow() == null ? "流水号未提取" : e.flow();
        String k = owner + " · " + flow + (e.owner() == null || e.flow() == null
                ? " · " + (sideA ? "A" : "B") + "#" + e.segNo() + "." + e.blkNo() : "");
        if (sideA) {
            if (e.flow() == null) st.keyMissingA++;
            if (e.owner() == null) st.ownerMissingA++;
            st.onlyA++;
            return RowDiff.onlyA(k, SECTION61, toArray(e.lines()));
        }
        if (e.flow() == null) st.keyMissingB++;
        if (e.owner() == null) st.ownerMissingB++;
        st.onlyB++;
        return RowDiff.onlyB(k, SECTION61, toArray(e.lines()));
    }

    /** 收集一侧全部段内 tag==":61:" 的场次块（复用 SceneSorter.split 的统一边界规则）。 */
    private static List<T61> collect61(Parsed p, SceneSorter.Spec spec, Pattern end) {
        List<T61> out = new ArrayList<>();
        List<Segment> segs = p.segments();
        for (int i = 0; i < segs.size(); i++) {
            Segment s = segs.get(i);
            SceneSorter.SceneParts parts = SceneSorter.split(s.lines(), spec, end);
            int blk = 0;
            for (SceneSorter.SceneBlock b : parts.blocks()) {
                if (!":61:".equals(b.tag())) continue;
                blk++;
                out.add(new T61(s.key(), b.key(), b.lines(), i + 1, blk));
            }
        }
        return out;
    }

    /** 流水身份：归属主键 + \0 + 流水号（内部键，避免拼接歧义）。 */
    private static String id(T61 e) {
        return e.owner() + "\0" + e.flow();
    }

    /** 结果键：归属主键 · 流水号（精确原字符串）。 */
    private static String rowKey(T61 e) {
        return e.owner() + " · " + e.flow();
    }
}
