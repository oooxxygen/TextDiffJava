package com.textdiff.report;

import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import com.textdiff.report.ReportParser.ParsedReport;
import com.textdiff.report.ReportParser.Row;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 还原视图：按段重建两侧报表原貌——每段 = 报表头块 + 段内全部记录（格式化文本记录：折行已消除，一条一行）
 * + 报表尾块，A/B 两侧分列供联动对照；记录可带差异标记（与本次对比结果同一分类）供界面高亮。
 *
 * <p>段配对：控制行版式按段签名（控制行原文）配对，免疫段序差异，未配对段整体记单侧；模板版式按段序号配对。
 * 记录保持报表内原始出现顺序（不排序、不去重、不按主键归并），与对比结果（排序归并后）不同：
 * 还原以「原报表同样尺寸的段」为目标，段内记录条数、顺序与源文件一致。
 *
 * <p>差异标记：默认 equal；部分匹配（diff）与单侧不匹配（only_a / only_b）逐条标注。
 * 同一原文在多段重复出现时，diff 配对优先落在「两侧同段都含配对原文」的还原段内（两侧展示对齐、同号），
 * 其余重复出现保持 equal；同段找不到的跨段配对按原文全局出现顺序兜底，两侧同号。
 */
public final class ReportRestore {
    private ReportRestore() {}

    /** 差异标记：与对比结果分类一一对应。 */
    public static final String MARK_EQUAL = "equal";
    public static final String MARK_DIFF = "diff";
    public static final String MARK_ONLY_A = "only_a";
    public static final String MARK_ONLY_B = "only_b";

    /**
     * 还原记录：text = 格式化文本记录（折行已消除）；mark = 差异标记
     * （{@link #MARK_EQUAL} / {@link #MARK_DIFF} / {@link #MARK_ONLY_A} / {@link #MARK_ONLY_B}，
     * 未提供对比结果时为 null）；pair = 部分匹配（diff）配对号（A/B 两侧同号，供前端算字符级差异；其余为 null）。
     */
    public record Rec(String text, String mark, Integer pair) {}

    /** 单侧单段：present=false 表示该侧无此段（另一侧多出的段）；头/尾为原报表物理行。 */
    public record Side(boolean present, List<String> header, List<Rec> records, List<String> footer) {
        static final Side ABSENT = new Side(false, List.of(), List.of(), List.of());
    }

    /** 一个还原段：展示序号（1-based）、段标识（控制行版式 = 签名缩写，模板版式 = 「段 N」）、两侧内容。 */
    public record Segment(int index, String sig, Side a, Side b) {}

    /** 还原视图：控制行版式标识 + 折行行数（1 = 无折行）+ 全部段。 */
    public record View(boolean controlFormat, int foldLines, List<Segment> segments) {}

    /** 两侧解析结果 → 还原视图（不带差异标记）。 */
    public static View build(ParsedReport a, ParsedReport b) {
        return build(a, b, null);
    }

    /**
     * 两侧解析结果 + 本次对比的业务行结果 → 带差异标记的还原视图。
     * dataRows 为 null 时记录不带标记；标记与结果页分类一致（完全匹配 / 部分匹配 / 单侧不匹配）。
     */
    public static View build(ParsedReport a, ParsedReport b, List<RowDiff> dataRows) {
        boolean control = a.controlFormat() || b.controlFormat();
        Map<Integer, List<Row>> rowsA = bySection(a.rows());
        Map<Integer, List<Row>> rowsB = bySection(b.rows());
        int countA = a.headerBlocks().size();
        int countB = b.headerBlocks().size();
        List<SegPlan> plans = new ArrayList<>();
        if (countA == 0 && countB == 0) {
            // 无分区（整文件按业务内容处理）：单段承载全部记录
            plans.add(new SegPlan("整文件",
                    sidePlan(rowsA.get(0), null, null), sidePlan(rowsB.get(0), null, null)));
        } else if (control) {
            // 段签名配对：以 A 侧顺序为主，同签名 B 段按出现顺序逐一配对；未配对 B 段追加在末尾
            Map<String, ArrayDeque<Integer>> idxB = new HashMap<>();
            for (int j = 0; j < countB; j++) {
                idxB.computeIfAbsent(b.sectionKeys().get(j), k -> new ArrayDeque<>()).add(j);
            }
            boolean[] usedB = new boolean[countB];
            for (int i = 0; i < countA; i++) {
                String key = a.sectionKeys().get(i);
                ArrayDeque<Integer> q = idxB.get(key);
                Integer j = q == null ? null : q.poll();
                if (j != null) usedB[j] = true;
                plans.add(new SegPlan(ReportParser.sigShort(key),
                        sectionPlan(a, i, rowsA),
                        j == null ? null : sectionPlan(b, j, rowsB)));
            }
            for (int j = 0; j < countB; j++) {
                if (usedB[j]) continue;
                plans.add(new SegPlan(ReportParser.sigShort(b.sectionKeys().get(j)),
                        null, sectionPlan(b, j, rowsB)));
            }
        } else {
            int n = Math.max(countA, countB);
            for (int i = 0; i < n; i++) {
                plans.add(new SegPlan("段 " + (i + 1),
                        i < countA ? sectionPlan(a, i, rowsA) : null,
                        i < countB ? sectionPlan(b, i, rowsB) : null));
            }
        }
        if (dataRows != null) assignMarks(plans, dataRows);
        List<Segment> segments = new ArrayList<>(plans.size());
        for (int k = 0; k < plans.size(); k++) {
            SegPlan p = plans.get(k);
            segments.add(new Segment(k + 1, p.sig(), materialize(p.a()), materialize(p.b())));
        }
        return new View(control, Math.max(ReportComparator.foldOf(a.rows()), ReportComparator.foldOf(b.rows())),
                segments);
    }

    /** 一条记录槽位：raw = 定位用原始行文本；mark/pair 由 {@link #assignMarks} 填充。 */
    private static final class Slot {
        final String raw;
        String mark;
        Integer pair;

        Slot(String raw) {
            this.raw = raw;
        }
    }

    /** 单侧单段规划：原始行 + 槽位（与 rows 一一对应）+ 段头/尾。 */
    private record SidePlan(List<Row> rows, Slot[] slots, String[] header, String[] footer) {}

    /** 一个还原段的配对规划（a/b 为 null = 该侧无此段）。 */
    private record SegPlan(String sig, SidePlan a, SidePlan b) {}

    /** 部分匹配配对项：aRaw/bRaw 为两侧原始行文本，pair 为字符级差异配对号（两侧同号）。 */
    private static final class DiffItem {
        final String aRaw;
        final String bRaw;
        final int pair;
        boolean done;

        DiffItem(String aRaw, String bRaw, int pair) {
            this.aRaw = aRaw;
            this.bRaw = bRaw;
            this.pair = pair;
        }
    }

    private static SidePlan sectionPlan(ParsedReport p, int i, Map<Integer, List<Row>> rows) {
        return sidePlan(rows.get(i), p.headerBlocks().get(i),
                i < p.footerBlocks().size() ? p.footerBlocks().get(i) : null);
    }

    private static SidePlan sidePlan(List<Row> rows, String[] header, String[] footer) {
        Slot[] slots = new Slot[rows == null ? 0 : rows.size()];
        for (int k = 0; k < slots.length; k++) slots[k] = new Slot(rows.get(k).raw());
        return new SidePlan(rows, slots, header, footer);
    }

    /**
     * 按对比结果给两侧记录分配标记（默认 equal）：
     * 1) 部分匹配（diff）成对编号；同一原文在多段重复时优先落在两侧同段的还原段内（两侧展示对齐），
     *    每段内按原文多重集各取一条；同段找不到的剩余配对按原文全局出现顺序兜底；
     * 2) 单侧不匹配（only_a/only_b）按原文出现顺序标注到未占用记录；
     * 3) 其余记录保持 equal（含整行归并相等、按栏位相等但两侧原文不同的记录）。
     */
    private static void assignMarks(List<SegPlan> plans, List<RowDiff> dataRows) {
        List<DiffItem> diffs = new ArrayList<>();
        List<String> onlyA = new ArrayList<>();
        List<String> onlyB = new ArrayList<>();
        int pairSeq = 0;
        for (RowDiff d : dataRows) {
            if (Status.DIFF.equals(d.status)) {
                if (d.aRaw != null && d.bRaw != null) diffs.add(new DiffItem(d.aRaw, d.bRaw, ++pairSeq));
            } else if (Status.UNMATCHED_A.equals(d.status) && d.aRaw != null) {
                onlyA.add(d.aRaw);
            } else if (Status.UNMATCHED_B.equals(d.status) && d.bRaw != null) {
                onlyB.add(d.bRaw);
            }
        }
        Map<String, List<DiffItem>> diffsByA = new HashMap<>();
        for (DiffItem it : diffs) diffsByA.computeIfAbsent(it.aRaw, k -> new ArrayList<>()).add(it);

        // 第 1 步：同段优先——两侧还原段都含配对原文时在该段内标记（两侧同段对齐、同号配对）
        for (SegPlan p : plans) {
            if (p.a() == null || p.b() == null) continue;
            Map<String, ArrayDeque<Slot>> localB = slotsByRaw(p.b().slots());
            for (Map.Entry<String, ArrayDeque<Slot>> e : slotsByRaw(p.a().slots()).entrySet()) {
                List<DiffItem> cands = diffsByA.get(e.getKey());
                if (cands == null) continue;
                ArrayDeque<Slot> qa = e.getValue();
                for (DiffItem it : cands) {
                    if (qa.isEmpty()) break;
                    if (it.done) continue;
                    ArrayDeque<Slot> qb = localB.get(it.bRaw);
                    if (qb == null || qb.isEmpty()) continue;
                    markDiff(qa.poll(), it.pair);
                    markDiff(qb.poll(), it.pair);
                    it.done = true;
                }
            }
        }

        // 第 2 步：兜底——同段找不到的配对（跨段部分匹配）按原文全局出现顺序各取一条
        Map<String, ArrayDeque<Slot>> poolA = new HashMap<>();
        Map<String, ArrayDeque<Slot>> poolB = new HashMap<>();
        for (SegPlan p : plans) {
            if (p.a() != null) for (Slot s : p.a().slots()) poolA.computeIfAbsent(s.raw, k -> new ArrayDeque<>()).add(s);
            if (p.b() != null) for (Slot s : p.b().slots()) poolB.computeIfAbsent(s.raw, k -> new ArrayDeque<>()).add(s);
        }
        for (DiffItem it : diffs) {
            if (it.done) continue;
            Slot sa = pollUnassigned(poolA, it.aRaw);
            Slot sb = pollUnassigned(poolB, it.bRaw);
            if (sa != null) markDiff(sa, it.pair);
            if (sb != null) markDiff(sb, it.pair);
            it.done = true;
        }

        // 第 3 步：单侧不匹配（对比结果中未配对的记录）
        for (String raw : onlyA) {
            Slot s = pollUnassigned(poolA, raw);
            if (s != null) s.mark = MARK_ONLY_A;
        }
        for (String raw : onlyB) {
            Slot s = pollUnassigned(poolB, raw);
            if (s != null) s.mark = MARK_ONLY_B;
        }

        // 第 4 步：其余记录默认 equal
        for (SegPlan p : plans) {
            for (SidePlan sp : new SidePlan[]{p.a(), p.b()}) {
                if (sp == null) continue;
                for (Slot s : sp.slots()) if (s.mark == null) s.mark = MARK_EQUAL;
            }
        }
    }

    private static Map<String, ArrayDeque<Slot>> slotsByRaw(Slot[] slots) {
        Map<String, ArrayDeque<Slot>> out = new HashMap<>();
        for (Slot s : slots) out.computeIfAbsent(s.raw, k -> new ArrayDeque<>()).add(s);
        return out;
    }

    private static void markDiff(Slot s, int pair) {
        s.mark = MARK_DIFF;
        s.pair = pair;
    }

    /** 取该原文下一条未分配槽位（已分配的跳过）。 */
    private static Slot pollUnassigned(Map<String, ArrayDeque<Slot>> pool, String raw) {
        ArrayDeque<Slot> q = pool.get(raw);
        if (q == null) return null;
        while (!q.isEmpty()) {
            Slot s = q.poll();
            if (s.mark == null) return s;
        }
        return null;
    }

    private static Side materialize(SidePlan p) {
        if (p == null) return Side.ABSENT;
        List<Rec> records = new ArrayList<>(p.slots().length);
        if (p.rows() != null) {
            for (int k = 0; k < p.slots().length; k++) {
                Slot s = p.slots()[k];
                records.add(new Rec(formatRecord(p.rows().get(k)), s.mark, s.pair));
            }
        }
        return new Side(true,
                p.header() == null ? List.of() : List.copyOf(Arrays.asList(p.header())),
                records,
                p.footer() == null ? List.of() : List.copyOf(Arrays.asList(p.footer())));
    }

    private static Map<Integer, List<Row>> bySection(List<Row> rows) {
        Map<Integer, List<Row>> out = new HashMap<>();
        for (Row r : rows) out.computeIfAbsent(r.section(), k -> new ArrayList<>()).add(r);
        return out;
    }

    /**
     * 格式化文本记录：折行记录（一条记录占多条物理行）按切分字段拼接为单行（字段间两空格），消除折行；
     * 单行记录保持原行。返回内容不含换行符。
     */
    static String formatRecord(Row r) {
        if (r.display() != null && r.display().length > 1) {
            return String.join("  ", r.fields());
        }
        String raw = r.raw();
        int nl = raw.indexOf('\n');
        return nl < 0 ? raw : raw.substring(0, nl);
    }
}
