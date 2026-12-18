package com.textdiff.report;

import com.textdiff.engine.RowDiff;
import com.textdiff.report.ReportParser.ParsedReport;
import com.textdiff.report.ReportParser.Row;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 还原视图（ReportRestore）：按段重建报表原貌 = 报表头块 + 段内全部记录（格式化文本记录，折行已消除）
 * + 报表尾块；控制行版式按段签名配对、模板版式按段序号配对，记录保持原报表顺序；记录差异标记与对比结果一致。
 */
class ReportRestoreTest {

    /** 折行报表（记录 = 主行 + 续行，2 行一条）：还原后每条记录一行，段内头/尾原样保留。 */
    @Test
    void 折行记录还原为单行_段头尾保留() {
        List<String> rpt = List.of(
                "1@OD@|@T@|BANK-CODE:102|ORG-ID:51365|RPT-ID:X1000|DAT:2026/08/01|PRODUCT:50150206|",
                "1                                                    ( 51365-X1000 )",
                "                            Demo Journal(Branch)",
                "                            ===================",
                " ",
                "  BRCH : Demo Branch                Date : 2026/08/01             Page :     1",
                " ",
                "  A/C Type: 50150206",
                "  A/C          CCY        AMT",
                "  TX Time",
                "  00100000001  USD   100.00",
                "   00:06:04",
                "  00100000002  JPY   200.00",
                "   00:06:05",
                "",
                "   CUR PG QTY:              2",
                "");
        ReportRestore.View v = ReportRestore.build(
                ReportParser.parseControlFormat(rpt), ReportParser.parseControlFormat(rpt));

        assertTrue(v.controlFormat());
        assertEquals(2, v.foldLines());
        assertEquals(1, v.segments().size());
        ReportRestore.Segment sg = v.segments().get(0);
        assertEquals(1, sg.index());
        assertEquals("50150206", sg.sig()); // 段签名缩写取 PRODUCT 值

        ReportRestore.Side a = sg.a();
        assertTrue(a.present());
        assertEquals(rpt.get(0), a.header().get(0), "报表头首行 = 控制行");
        assertTrue(a.header().contains("  A/C          CCY        AMT"), "报表头含列名行");
        assertEquals(List.of(
                        "00100000001  USD  100.00  00:06:04",
                        "00100000002  JPY  200.00  00:06:05"),
                texts(a), "折行记录按字段拼接为单行（字段间两空格）");
        assertTrue(texts(a).stream().noneMatch(t -> t.contains("\n")), "还原记录不含换行");
        assertTrue(a.records().stream().allMatch(r -> r.mark() == null), "未提供对比结果时不带标记");
        assertTrue(a.footer().stream().anyMatch(l -> l.contains("CUR PG QTY")), "报表尾保留");
        assertEquals(a.header(), sg.b().header());
        assertEquals(texts(a), texts(sg.b()));
    }

    /** 控制行版式：双侧段序不同按签名配对；未配对段整体单侧（B 侧多出的段追加在末尾）。 */
    @Test
    void 控制行版式按段签名配对_未配对段单侧() {
        ParsedReport a = new ParsedReport(0,
                List.of(new String[]{"hA1"}, new String[]{"hB1"}),
                List.of(new String[]{"fA1"}, new String[]{"fB1"}),
                List.of(row(0, "A1"), row(1, "B1")),
                List.of(), true, List.of("sigA", "sigB"), List.of());
        ParsedReport b = new ParsedReport(0,
                List.of(new String[]{"hB2"}, new String[]{"hC2"}),
                List.of(new String[]{"fB2"}, new String[]{"fC2"}),
                List.of(row(0, "B2"), row(1, "C2")),
                List.of(), true, List.of("sigB", "sigC"), List.of());

        ReportRestore.View v = ReportRestore.build(a, b);
        assertEquals(3, v.segments().size());

        ReportRestore.Segment s1 = v.segments().get(0);
        assertEquals("sigA", s1.sig());
        assertTrue(s1.a().present());
        assertFalse(s1.b().present(), "B 侧无 sigA 段");
        assertEquals(List.of("A1"), texts(s1.a()));

        ReportRestore.Segment s2 = v.segments().get(1);
        assertEquals("sigB", s2.sig());
        assertEquals(List.of("hB1"), s2.a().header());
        assertEquals(List.of("hB2"), s2.b().header(), "段序不同也按签名配对");
        assertEquals(List.of("B2"), texts(s2.b()));

        ReportRestore.Segment s3 = v.segments().get(2);
        assertEquals("sigC", s3.sig());
        assertFalse(s3.a().present());
        assertEquals(List.of("C2"), texts(s3.b()));
        assertEquals(1, v.foldLines());
    }

    /** 模板版式：按段序号配对；记录保持原报表顺序（不排序）；表尾块缺失的段不报错。 */
    @Test
    void 模板版式按序号配对_记录保持原顺序() {
        ParsedReport a = new ParsedReport(2,
                List.of(new String[]{"h1a", "h1b"}, new String[]{"h2a", "h2b"}),
                List.<String[]>of(new String[]{"f1"}), // 第 2 段未匹配表尾骨架：footerBlocks 比 headerBlocks 短
                List.of(row(1, "zzz"), row(0, "aaa"), row(1, "mmm")),
                List.<String>of());
        ParsedReport b = new ParsedReport(2,
                List.<String[]>of(new String[]{"h1a", "h1b"}),
                List.<String[]>of(new String[]{"f1"}),
                List.of(row(0, "aaa")),
                List.<String>of());

        ReportRestore.View v = ReportRestore.build(a, b);
        assertFalse(v.controlFormat());
        assertEquals(2, v.segments().size());

        ReportRestore.Segment s1 = v.segments().get(0);
        assertEquals("段 1", s1.sig());
        assertEquals(List.of("h1a", "h1b"), s1.a().header());
        assertEquals(List.of("f1"), s1.a().footer());
        assertEquals(List.of("aaa"), texts(s1.a()));

        ReportRestore.Segment s2 = v.segments().get(1);
        assertEquals(List.of("zzz", "mmm"), texts(s2.a()), "段内记录保持源文件顺序");
        assertEquals(List.of(), s2.a().footer(), "未匹配表尾骨架的段表尾为空");
        assertFalse(s2.b().present(), "B 侧只有 1 段");
    }

    /**
     * 差异标记与对比结果一致：完全匹配 equal / 部分匹配 diff / 单侧 only_a·only_b，且两侧都标到
     * （整行归并相等的行不带 bRaw，B 侧靠 sortKey 反查）。
     */
    @Test
    void 差异标记与对比结果一致() {
        ParsedReport a = report(List.of("100  AAA", "200  BBB", "300  CCC", "500  EEE"));
        ParsedReport b = report(List.of("100  AAA", "200  BBX", "400  DDD", "500  EEX"));
        List<RowDiff> dataRows = ReportComparator.compare(a, b, List.of(), List.of(), Set.of()).dataRows();

        ReportRestore.View v = ReportRestore.build(a, b, dataRows);
        assertEquals(1, v.segments().size());
        ReportRestore.Segment sg = v.segments().get(0);
        assertEquals(List.of("equal", "diff", "only_a", "diff"), marks(sg.a()));
        assertEquals(List.of("equal", "diff", "only_b", "diff"), marks(sg.b()));
        assertEquals(List.of("100  AAA", "200  BBB", "300  CCC", "500  EEE"), texts(sg.a()), "记录保持源文件顺序");
        assertEquals(List.of("100  AAA", "200  BBX", "400  DDD", "500  EEX"), texts(sg.b()));
        // 配对号：仅部分匹配记录带号，A/B 两侧同一对同号、不同对各号
        assertEquals(java.util.Arrays.asList(null, 1, null, 2), pairs(sg.a()));
        assertEquals(java.util.Arrays.asList(null, 1, null, 2), pairs(sg.b()));
        assertEquals(2, sg.a().records().stream().filter(r -> r.pair() != null).map(ReportRestore.Rec::pair).distinct().count());
    }


    /**
     * 同一原文在多段重复出现：部分匹配（diff）配对优先落在两侧同段的还原段内（A/B 两侧对齐同号），
     * 其余重复出现保持 equal；同段找不到的跨段配对按原文出现顺序兜底、两侧同号。
     */
    @Test
    void 重复原文跨段_部分匹配优先落在同段两侧() {
        List<String[]> headers = List.of(new String[]{"h1"}, new String[]{"h2"}, new String[]{"h3"});
        List<String[]> footers = List.of(new String[]{"f1"}, new String[]{"f2"}, new String[]{"f3"});
        List<String> keys = List.of("sig1", "sig2", "sig3");
        ParsedReport a = new ParsedReport(1, headers, footers,
                List.of(parsedRow(0, "001  AAA"), parsedRow(0, "002  BBB"),
                        parsedRow(1, "001  AAA"), parsedRow(1, "002  BBB"), parsedRow(1, "009  ZZZ"),
                        parsedRow(2, "001  AAA"), parsedRow(2, "002  BBB")),
                List.of(), true, keys, List.of());
        ParsedReport b = new ParsedReport(1, headers, footers,
                List.of(parsedRow(0, "001  AAA"), parsedRow(0, "002  BBX"),
                        parsedRow(1, "001  AAA"), parsedRow(1, "002  BBB"),
                        parsedRow(2, "001  AAA"), parsedRow(2, "002  BBB"), parsedRow(2, "009  ZZX")),
                List.of(), true, keys, List.of());
        List<RowDiff> dataRows = ReportComparator.compare(a, b, List.of(), List.of(), Set.of()).dataRows();

        ReportRestore.View v = ReportRestore.build(a, b, dataRows);
        assertEquals(3, v.segments().size());
        ReportRestore.Segment s1 = v.segments().get(0);
        // 002 BBB↔002 BBX 落在同段第 1 段的两侧（A 侧其余两段同原文保持 equal）
        assertEquals(List.of("equal", "diff"), marks(s1.a()));
        assertEquals(List.of("equal", "diff"), marks(s1.b()));
        assertEquals(java.util.Arrays.asList(null, 1), pairs(s1.a()));
        assertEquals(java.util.Arrays.asList(null, 1), pairs(s1.b()));
        ReportRestore.Segment s2 = v.segments().get(1);
        assertEquals(List.of("equal", "equal", "diff"), marks(s2.a()), "009 ZZZ 与 B 侧 009 ZZX 不同段：兜底标注在各自所在段");
        assertEquals(List.of("equal", "equal"), marks(s2.b()));
        ReportRestore.Segment s3 = v.segments().get(2);
        assertEquals(List.of("equal", "equal"), marks(s3.a()));
        assertEquals(List.of("equal", "equal", "diff"), marks(s3.b()));
        // 跨段兜底配对两侧同号
        ReportRestore.Rec aPair = s2.a().records().get(2);
        ReportRestore.Rec bPair = s3.b().records().get(2);
        assertEquals(ReportRestore.MARK_DIFF, aPair.mark());
        assertEquals(ReportRestore.MARK_DIFF, bPair.mark());
        assertEquals(aPair.pair(), bPair.pair());
        assertNotNull(aPair.pair());
        assertEquals(2, aPair.pair());
    }
    /** 无分区报表（整文件按业务内容）：全部记录归入单段。 */
    private static ParsedReport report(List<String> lines) {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String[] f = ReportParser.splitFields(lines.get(i));
            rows.add(new Row(0, i + 1, lines.get(i), f, ReportParser.sortKey(f)));
        }
        return new ParsedReport(0, List.of(), List.of(), rows, List.of());
    }

    private static Row row(int section, String text) {
        return new Row(section, 1, text, new String[]{text}, text);
    }

    /** 按真实解析口径切分字段（多栏位，供相似度部分匹配）。 */
    private static Row parsedRow(int section, String text) {
        String[] f = ReportParser.splitFields(text);
        return new Row(section, 1, text, f, ReportParser.sortKey(f));
    }

    private static List<String> texts(ReportRestore.Side side) {
        return side.records().stream().map(ReportRestore.Rec::text).toList();
    }

    private static List<String> marks(ReportRestore.Side side) {
        return side.records().stream().map(ReportRestore.Rec::mark).toList();
    }

    private static List<Integer> pairs(ReportRestore.Side side) {
        return side.records().stream().map(ReportRestore.Rec::pair).toList();
    }
}
