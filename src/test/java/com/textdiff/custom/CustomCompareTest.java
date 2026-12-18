package com.textdiff.custom;

import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import com.textdiff.custom.SegmentParser.Parsed;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 自定义格式对比：段起止/主键正则的段解析与匹配。
 * 真实样本 MT950FILE.txt（MT950 报文：起始 {@code \{1:}、结束 {@code ^-\}}、主键 {@code :20:(\S+)}）。
 */
class CustomCompareTest {

    private static final Path SAMPLES = Path.of("O:/CodeRepos/NonStructuralData");

    private static final CustomFormat MT950 = CustomFormat.of("^\\{1:", "^-\\}", ":20:(\\S+)");

    private static List<String> lines(String name) throws Exception {
        return Files.readAllLines(SAMPLES.resolve(name), StandardCharsets.UTF_8);
    }

    // ---- 段解析 ----

    @Test
    void 格式配置编解码与校验() {
        CustomFormat f = CustomFormat.of(" ^\\{1: ", "", ":20:(\\S+)");
        CustomFormat g = CustomFormat.fromConfigLine(f.toConfigLine());
        assertEquals("^\\{1:", g.startPattern());
        assertEquals("", g.endPattern());
        assertEquals(":20:(\\S+)", g.keyPattern());
        assertThrows(IllegalArgumentException.class, () -> CustomFormat.of("[", null, null));
        assertNull(CustomFormat.fromConfigLine(null));
        assertNull(CustomFormat.fromConfigLine("not json"));
    }

    @Test
    void 合成段解析_起止式与主键() {
        List<String> txt = List.of(
                "HEAD INFO",
                "<REC ID=A1>",
                "name=alice",
                "</REC>",
                "<REC ID=B2>",
                "name=bob",
                "</REC>");
        CustomFormat f = CustomFormat.of("^<REC", "^</REC>", "ID=(\\w+)");
        Parsed p = SegmentParser.parse(txt, f);
        assertEquals(2, p.segments().size());
        assertEquals("A1", p.segments().get(0).key());
        assertEquals("B2", p.segments().get(1).key());
        assertEquals(List.of("HEAD INFO"), p.head());
        assertTrue(p.tail().isEmpty());
        assertEquals("<REC ID=A1>", p.segments().get(0).lines().get(0));
        assertEquals("</REC>", p.segments().get(0).lines().get(2));
        assertEquals(0, p.keyMiss());
    }

    @Test
    void 无结束式_段到下一段起始前() {
        List<String> txt = List.of(
                "##A", "x=1", "y=2", "##B", "x=3", "##C");
        CustomFormat f = CustomFormat.of("^##", "", "^##(\\w)");
        Parsed p = SegmentParser.parse(txt, f);
        assertEquals(3, p.segments().size());
        assertEquals(List.of("##A", "x=1", "y=2"), p.segments().get(0).lines()); // 段含起始行
        assertEquals(List.of("##B", "x=3"), p.segments().get(1).lines());
        assertEquals(List.of("##C"), p.segments().get(2).lines()); // 末段 = 起始行到文件尾
    }

    @Test
    void 主键未命中_计入keyMiss() {
        List<String> txt = List.of("<REC>", "no id here", "</REC>");
        CustomFormat f = CustomFormat.of("^<REC", "^</REC>", "ID=(\\w+)");
        Parsed p = SegmentParser.parse(txt, f);
        assertEquals(1, p.segments().size());
        assertNull(p.segments().get(0).key());
        assertEquals(1, p.keyMiss());
    }

    @Test
    void 结束式缺失_按文件尾截断并告警() {
        List<String> txt = List.of("<REC ID=X>", "a=1", "b=2");
        CustomFormat f = CustomFormat.of("^<REC", "^</REC>", "ID=(\\w+)");
        Parsed p = SegmentParser.parse(txt, f);
        assertEquals(1, p.segments().size());
        assertEquals(3, p.segments().get(0).lines().size());
        assertTrue(p.warnings().stream().anyMatch(w -> w.contains("未匹配到结束式")));
    }

    // ---- MT950 真实样本 ----

    @Test
    void MT950样本_3段带主键() throws Exception {
        assumeTrue(Files.isDirectory(SAMPLES), "样本目录不存在");
        Parsed p = SegmentParser.parse(lines("MT950FILE.txt"), MT950);
        assertEquals(3, p.segments().size());
        assertEquals("SM26080100000001", p.segments().get(0).key());
        assertEquals("SM26080100000002", p.segments().get(1).key());
        assertEquals("SM26080100000003", p.segments().get(2).key());
        assertTrue(p.head().isEmpty());
        assertTrue(p.tail().isEmpty());
        assertEquals(0, p.keyMiss());
        // 段首行 = {1:...，段含 4: 块体与 -} 结束行
        assertTrue(p.segments().get(0).lines().get(0).startsWith("{1:"));
        assertEquals("-}", p.segments().get(0).lines().get(p.segments().get(0).lines().size() - 1));
    }

    @Test
    void MT950对比_全等_乱序_差异_单侧() throws Exception {
        assumeTrue(Files.isDirectory(SAMPLES), "样本目录不存在");
        List<String> a = lines("MT950FILE.txt");

        // 1) B = A 原样 → 全部等
        CustomCompareEngine.Result r0 = CustomCompareEngine.compare(a, a, MT950);
        assertEquals(3, r0.summary().equal);
        assertEquals(0, r0.summary().diff);
        assertEquals(0, r0.summary().onlyA);
        assertEquals(0, r0.summary().onlyB);

        // 2) B = 段序对调 + 段2 金额行改动 → 乱序仍配对；段2 diff
        List<String> b = new java.util.ArrayList<>();
        b.addAll(segment(a, 2));
        b.addAll(mutated(segment(a, 1), ":61:", "NMSCPP1005686353", "NMSCPP9999999999"));
        b.addAll(segment(a, 0));
        CustomCompareEngine.Result r1 = CustomCompareEngine.compare(a, b, MT950);
        assertEquals(3, r1.summary().segmentsB);
        assertEquals(2, r1.summary().equal);
        assertEquals(1, r1.summary().diff);
        assertEquals(0, r1.summary().onlyA);
        assertEquals(0, r1.summary().onlyB);
        // 差异段保持原始行展示，差异定位在改动的行
        RowDiff d = r1.rows().stream().filter(x -> Status.DIFF.equals(x.status)).findFirst().orElseThrow();
        assertEquals("SM26080100000002", d.key);
        assertTrue(d.aCols[0].startsWith("{1:"));
        assertEquals(d.aCols.length, d.bCols.length);
        int moneyRow = indexOfContaining(d.aCols, ":61:2608010801RD224,NMSCPP1005686353");
        assertTrue(moneyRow >= 0);
        assertEquals(1, d.diffCols.length);
        assertEquals(moneyRow, d.diffCols[0]);
        assertTrue(d.bCols[moneyRow].contains("NMSCPP9999999999"));

        // 3) B 删除段1 → onlyA；B 换主键为新增段 → onlyB
        List<String> c = new java.util.ArrayList<>();
        c.addAll(segment(a, 1));
        c.addAll(segment(a, 2));
        c.add("{1:F01BKCHJPJTAXXX0001000001}{2:I950BKCHJPJTAXXXN}{3:{108:BOCIPAY-RT}}{4:");
        c.add(":20:SM26080100000099");
        c.add("-}");
        CustomCompareEngine.Result r2 = CustomCompareEngine.compare(a, c, MT950);
        assertEquals(3, r2.summary().segmentsA);
        assertEquals(3, r2.summary().segmentsB);
        assertEquals(2, r2.summary().equal);
        assertEquals(1, r2.summary().onlyA);
        assertEquals(1, r2.summary().onlyB);
        assertTrue(r2.rows().stream().anyMatch(x -> Status.UNMATCHED_A.equals(x.status)
                && "SM26080100000001".equals(x.key)));
        assertTrue(r2.rows().stream().anyMatch(x -> Status.UNMATCHED_B.equals(x.status)
                && "SM26080100000099".equals(x.key)));
    }

    @Test
    void 无主键模式_段全文精确匹配() {
        List<String> a = List.of("<S>", "x=1", "</S>", "<S>", "y=2", "</S>");
        List<String> b = List.of("<S>", "y=2", "</S>", "<S>", "z=9", "</S>");
        CustomFormat f = CustomFormat.of("^<S", "^</S>", null);
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        assertEquals(1, r.summary().equal); // y=2 段全文相等（乱序）
        assertEquals(1, r.summary().onlyA); // x=1 段
        assertEquals(1, r.summary().onlyB); // z=9 段
        assertTrue(r.summary().warnings.stream().anyMatch(w -> w.contains("未配置主键")));
    }

    @Test
    void 文件头尾残行对照() {
        List<String> a = List.of("HDR-A", "<S>", "x=1", "</S>", "TAIL-A");
        List<String> b = List.of("HDR-A", "<S>", "x=1", "</S>", "TAIL-B");
        CustomFormat f = CustomFormat.of("^<S", "^</S>", "(\\w+)");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        assertEquals(1, r.summary().equal);
        assertEquals(r.summary().headLinesA, r.summary().headLinesB);
        assertEquals(1, r.summary().tailLinesA);
        // 尾残行不同 → 一条 diff（key=文件尾#1）
        assertTrue(r.rows().stream().anyMatch(x -> Status.DIFF.equals(x.status)
                && x.key.startsWith("文件尾")));
        assertEquals(0, r.summary().diff); // 段本身全部相等
    }

    // ---- 跨段 :61 流水核对（section="scene61"）----

    /** 同一 :25 归属下三条流水跨段重分散/换序，B 仅改动 000009623 的交易内容。 */
    @Test
    void 跨段61_重分散换序_原段仍整段差异_scene61配对() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)", "/\\/(\\d{9})\\//");
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":28C:00003/1",
                ":61:2608010801C224,NM9434", "/000009434/", ":62F:C260801CNY1,", "-}",
                "{1:F01...}{4:", ":20:SM2", ":25:ACCT1", ":28C:00003/1",
                ":61:2608010801C224,NM9623", "/000009623/", ":62F:C260801CNY1,", "-}",
                "{1:F01...}{4:", ":20:SM3", ":25:ACCT1", ":28C:00003/1",
                ":61:2608010801C224,NM9811", "/000009811/", ":62F:C260801CNY1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM9", ":25:ACCT1", ":28C:00003/1",
                ":61:2608010801C224,NM9811", "/000009811/", ":62F:C260801CNY1,", "-}",
                // 000009623 内容改动
                "{1:F01...}{4:", ":20:SM8", ":25:ACCT1", ":28C:00003/1",
                ":61:2608010801C224,NM0000", "/000009623/", ":62F:C260801CNY1,", "-}",
                "{1:F01...}{4:", ":20:SM7", ":25:ACCT1", ":28C:00003/1",
                ":61:2608010801C224,NM9434", "/000009434/", ":62F:C260801CNY1,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);

        // 原段 section：同主键三段按出现顺序逐一配对，全部整段差异（行为不变）
        assertEquals(3, r.summary().diff);
        assertEquals(0, r.summary().equal);
        assertEquals(3, r.summary().segmentsA);
        assertEquals(3, r.summary().segmentsB);

        // 跨段 :61：两条一致、一条差异，无单侧
        CustomSummary.Scene61 s = r.summary().scene61;
        assertNotNull(s);
        assertEquals(3, s.blocksA);
        assertEquals(3, s.blocksB);
        assertEquals(2, s.equal);
        assertEquals(1, s.diff);
        assertEquals(0, s.onlyA);
        assertEquals(0, s.onlyB);
        assertEquals(0, s.ambiguousA);
        assertEquals(0, s.keyMissingA);

        List<RowDiff> r61 = r.rows().stream().filter(x -> "scene61".equals(x.section)).toList();
        assertEquals(3, r61.size());
        // 差异行：归属主键 · 流水号；内容仅含该 :61 块（:61 行 + 续行；其后的 :62F: 是独立标签块，
        // 不并入 61 块），差异定位在 :61 行
        RowDiff d = r61.stream().filter(x -> Status.DIFF.equals(x.status)).findFirst().orElseThrow();
        assertEquals("ACCT1 · 000009623", d.key);
        assertEquals(List.of(":61:2608010801C224,NM9623", "/000009623/"), List.of(d.aCols));
        assertEquals(List.of(":61:2608010801C224,NM0000", "/000009623/"), List.of(d.bCols));
        assertEquals(1, d.diffCols.length);
        assertEquals(0, d.diffCols[0]);
        // 两条一致
        assertEquals(2, r61.stream().filter(x -> Status.EQUAL.equals(x.status)).count());
        assertTrue(r61.stream().anyMatch(x -> Status.EQUAL.equals(x.status) && "ACCT1 · 000009434".equals(x.key)));
        assertTrue(r61.stream().anyMatch(x -> Status.EQUAL.equals(x.status) && "ACCT1 · 000009811".equals(x.key)));
    }

    /** 不同 :25 归属复用同一流水号：身份严格两级，不跨归属配对。 */
    @Test
    void 跨段61_不同归属复用同一流水号_隔离() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)", "/\\/(\\d{9})\\//");
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X", "/111111111/", ":62F:D1,", "-}",
                "{1:F01...}{4:", ":20:SM2", ":25:ACCT2", ":61:C224,X", "/111111111/", ":62F:D1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X", "/111111111/", ":62F:D1,", "-}",
                // ACCT2 的同名流水内容被改动
                "{1:F01...}{4:", ":20:SM2", ":25:ACCT2", ":61:C224,Y", "/111111111/", ":62F:D1,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        CustomSummary.Scene61 s = r.summary().scene61;
        assertNotNull(s);
        assertEquals(1, s.equal);
        assertEquals(1, s.diff);
        assertEquals(0, s.onlyA);
        assertEquals(0, s.onlyB);
        // 差异归属在 ACCT2（若跨归属猜配则 ACCT1 会误报差异）
        RowDiff d = r.rows().stream().filter(x -> "scene61".equals(x.section) && Status.DIFF.equals(x.status))
                .findFirst().orElseThrow();
        assertEquals("ACCT2 · 111111111", d.key);
    }

    /** 同一归属重复流水号（A 两条、B 一条）：先消去完全相同的块，余量单侧不匹配。 */
    @Test
    void 跨段61_重复流水号_先消去相同余量单侧() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)", "/\\/(\\d{9})\\//");
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X", "/111111111/", ":62F:D1,", "-}",
                "{1:F01...}{4:", ":20:SM2", ":25:ACCT1", ":61:C224,Z", "/111111111/", ":62F:D1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM9", ":25:ACCT1", ":61:C224,X", "/111111111/", ":62F:D1,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        CustomSummary.Scene61 s = r.summary().scene61;
        assertNotNull(s);
        assertEquals(1, s.equal);
        assertEquals(0, s.diff);
        assertEquals(1, s.onlyA);
        assertEquals(0, s.onlyB);
        assertEquals(2, s.ambiguousA);
        assertEquals(1, s.ambiguousB);
        List<RowDiff> r61 = r.rows().stream().filter(x -> "scene61".equals(x.section)).toList();
        assertEquals(2, r61.size());
        assertTrue(r61.stream().anyMatch(x -> Status.EQUAL.equals(x.status)
                && "ACCT1 · 111111111 · A#1/B#1".equals(x.key)));
        assertTrue(r61.stream().anyMatch(x -> Status.UNMATCHED_A.equals(x.status)
                && "ACCT1 · 111111111 · A#2".equals(x.key)));
        // 歧义/缺失告警可见
        assertTrue(r.summary().warnings.stream().anyMatch(w -> w.contains("重复流水号身份")));
    }

    /** 同一归属重复流水号且两侧顺序互换、内容各有一处不同：余量按差异行数最少配对（不按出现顺序硬配）。 */
    @Test
    void 跨段61_重复流水号换序_余量按差异最少配对() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)", "/\\/(\\d{9})\\//");
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X1", "/111111111/", "NARRATIVE-X", ":62F:D1,", "-}",
                "{1:F01...}{4:", ":20:SM2", ":25:ACCT1", ":61:C224,Y1", "/111111111/", "NARRATIVE-Y", ":62F:D1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM9", ":25:ACCT1", ":61:C224,Y2", "/111111111/", "NARRATIVE-Y", ":62F:D1,", "-}",
                "{1:F01...}{4:", ":20:SM8", ":25:ACCT1", ":61:C224,X2", "/111111111/", "NARRATIVE-X", ":62F:D1,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        CustomSummary.Scene61 s = r.summary().scene61;
        assertNotNull(s);
        assertEquals(0, s.equal);
        assertEquals(2, s.diff);
        assertEquals(0, s.onlyA);
        assertEquals(0, s.onlyB);
        List<RowDiff> r61 = r.rows().stream().filter(x -> "scene61".equals(x.section)).toList();
        assertEquals(2, r61.size());
        // A#1（X1）配 B#2（X2）、A#2（Y1）配 B#1（Y2）：各自仅 :61 行 1 处不同
        RowDiff d1 = r61.stream().filter(x -> "ACCT1 · 111111111 · A#1/B#2".equals(x.key)).findFirst().orElseThrow();
        assertEquals(List.of(":61:C224,X1", "/111111111/", "NARRATIVE-X"), List.of(d1.aCols));
        assertEquals(List.of(":61:C224,X2", "/111111111/", "NARRATIVE-X"), List.of(d1.bCols));
        assertEquals(1, d1.diffCols.length);
        assertEquals(0, d1.diffCols[0]);
        RowDiff d2 = r61.stream().filter(x -> "ACCT1 · 111111111 · A#2/B#1".equals(x.key)).findFirst().orElseThrow();
        assertEquals(List.of(":61:C224,Y1", "/111111111/", "NARRATIVE-Y"), List.of(d2.aCols));
        assertEquals(List.of(":61:C224,Y2", "/111111111/", "NARRATIVE-Y"), List.of(d2.bCols));
    }

    /** :62F: 不并入 :61 块：块内容仅 :61 行 + 续行；两侧 :62F: 不同只落在原段层。 */
    @Test
    void 跨段61_62F不并入61块() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)", "/\\/(\\d{9})\\//");
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":28C:00359/1", ":60F:D260702CNY1,",
                ":61:2608010801C224,NM1", "/000009434/", ":62F:C260801CNY1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":28C:00359/1", ":60F:D260702CNY1,",
                ":61:2608010801C224,NM1", "/000009434/", ":62F:C260801CNY999,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        CustomSummary.Scene61 s = r.summary().scene61;
        assertNotNull(s);
        assertEquals(1, s.blocksA);
        assertEquals(1, s.blocksB);
        assertEquals(1, s.equal);
        RowDiff e = r.rows().stream().filter(x -> "scene61".equals(x.section)).findFirst().orElseThrow();
        assertEquals("ACCT1 · 000009434", e.key);
        assertEquals(List.of(":61:2608010801C224,NM1", "/000009434/"), List.of(e.aCols));
        assertTrue(r.rows().stream().filter(x -> "scene61".equals(x.section))
                .noneMatch(x -> List.of(x.aCols).stream().anyMatch(l -> l.startsWith(":62"))));
        // 原段层仍整段差异（:62F: 行不同）
        assertEquals(1, r.summary().diff);
    }

    /** 场次排序键未命中 → 流水号未提取；归属主键未命中 → 归属缺失：均单侧输出并告警。 */
    @Test
    void 跨段61_流水号与归属未提取_单侧输出并告警() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)", "/\\/(\\d{9})\\//");
        // A：流水号未提取（续行无 9 位数字）；B：归属主键未提取（段内无 :25: 行）
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X", "/无流水/", ":62F:D1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM9", ":61:C224,X", "/000009434/", ":62F:D1,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        CustomSummary.Scene61 s = r.summary().scene61;
        assertNotNull(s);
        assertEquals(1, s.blocksA);
        assertEquals(1, s.blocksB);
        assertEquals(1, s.keyMissingA);
        assertEquals(0, s.keyMissingB);
        assertEquals(1, s.ownerMissingB);
        assertEquals(0, s.ownerMissingA);
        assertEquals(1, s.onlyA);
        assertEquals(1, s.onlyB);
        assertEquals(0, s.equal);
        assertEquals(0, s.diff);
        // 未提取块不跨侧配对：各自单侧 unmatched
        assertTrue(r.rows().stream().anyMatch(x -> "scene61".equals(x.section)
                && Status.UNMATCHED_A.equals(x.status) && x.key.contains("流水号未提取")));
        assertTrue(r.rows().stream().anyMatch(x -> "scene61".equals(x.section)
                && Status.UNMATCHED_B.equals(x.status) && x.key.contains("归属主键未提取")));
        assertTrue(r.summary().warnings.stream().anyMatch(w -> w.contains("未提取到流水号")));
        assertTrue(r.summary().warnings.stream().anyMatch(w -> w.contains("主键未命中")));
    }

    /** 未配置 scene_sort：不生成跨段 :61 结果（含 :61 数据时告警提示缺哪类配置）。 */
    @Test
    void 跨段61_未配置场次排序键_不生成并告警() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":25:(\\S+)");
        List<String> a = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X", "/000009434/", ":62F:D1,", "-}");
        List<String> b = List.of(
                "{1:F01...}{4:", ":20:SM1", ":25:ACCT1", ":61:C224,X", "/000009434/", ":62F:D1,", "-}");
        CustomCompareEngine.Result r = CustomCompareEngine.compare(a, b, f);
        assertNull(r.summary().scene61);
        assertTrue(r.rows().stream().noneMatch(x -> "scene61".equals(x.section)));
        // 原段对比不受影响
        assertEquals(1, r.summary().equal);
        assertTrue(r.summary().warnings.stream().anyMatch(w -> w.contains("未生成跨段 :61 流水核对")));
    }

    // ---- helpers ----

    /** 取第 seg 段（0-based，按 MT950 分段）的原始行列表。 */
    private static List<String> segment(List<String> txt, int seg) {
        Parsed p = SegmentParser.parse(txt, MT950);
        return p.segments().get(seg).lines();
    }

    /** 段内文本替换（模拟对抗差异）。 */
    private static List<String> mutated(List<String> seg, String marker, String from, String to) {
        List<String> out = new java.util.ArrayList<>();
        boolean done = false;
        for (String l : seg) {
            if (!done && l.contains(marker) && l.contains(from)) {
                out.add(l.replace(from, to));
                done = true;
            } else {
                out.add(l);
            }
        }
        return out;
    }

    private static int indexOfContaining(String[] lines, String needle) {
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(needle)) return i;
        }
        return -1;
    }
}
