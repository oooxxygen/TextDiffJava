package com.textdiff.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 条件对比引擎单测：[] 段解析/回写往返、谓词求值语义（精确多值/通配/正则/数值优先字典序兜底/strip/
 * 短行缺栏）、校验（组数上限/组内禁改令牌/非法正则/缺覆盖令牌/glob 字符类不受影响）、
 * 路由分桶（组内跳过继承、跨桶单方、兜底默认、重叠首中）。
 */
class CondEngineTest {

    private static CompareConfig parse(String line) {
        return Rules.parseLegacy(line, " | ", "|||||");
    }

    @Test
    void 条件段解析与回写往返() {
        String line = "NICK:*:KEYSEQ=3/4/5:OMITSEQ=7"
                + "[COND1@5<3:KEY=3/5/7;OMITSEQ=8][B组@5>=3,7=A*:KEYSEQ=2/3;IGNORESEQ=11]";
        CompareConfig cfg = parse(line);
        assertTrue(cfg.condEnabled());
        assertEquals(2, cfg.condGroups.size());
        CondGroup g1 = cfg.condGroups.get(0);
        assertEquals("COND1", g1.name());
        assertEquals(1, g1.predicates().size());
        assertEquals(List.of(2, 4, 6), g1.subRules().get(0).keyColumns());
        assertEquals(List.of(7), g1.subRules().get(0).omitColumns());
        assertNull(g1.subRules().get(0).ignoreColumns());
        CondGroup g2 = cfg.condGroups.get(1);
        assertEquals("B组", g2.name());
        assertEquals(2, g2.predicates().size());
        assertEquals("5>=3", g2.predicates().get(0).toText());
        assertEquals("7=A*", g2.predicates().get(1).toText());
        assertEquals(List.of(1, 2), g2.subRules().get(0).keyColumns());
        assertNull(g2.subRules().get(0).omitColumns());

        // 回写：[] 段再现且再解析等价（往返无损；覆盖令牌规范化为 KEY=/OMITSEQ=/IGNORESEQ=）
        String out = Rules.toLegacyLine(cfg, true);
        assertTrue(out.contains("[COND1@5<3:KEY=3/5/7;OMITSEQ=8]"), out);
        assertTrue(out.contains("[B组@5>=3,7=A*:KEY=2/3;IGNORESEQ=11]"), out);
        CompareConfig rep = parse(out);
        assertEquals(cfg.condGroups.size(), rep.condGroups.size());
        for (int i = 0; i < cfg.condGroups.size(); i++) {
            assertEquals(cfg.condGroups.get(i).name(), rep.condGroups.get(i).name());
            assertEquals(cfg.condGroups.get(i).subRules().get(0).keyColumns(),
                    rep.condGroups.get(i).subRules().get(0).keyColumns());
            assertEquals(cfg.condGroups.get(i).predicates().size(), rep.condGroups.get(i).predicates().size());
        }
    }

    @Test
    void 无条件段_行为不变() {
        CompareConfig cfg = parse("NICK:*:KEYSEQ=1/2");
        assertFalse(cfg.condEnabled());
        assertTrue(cfg.condGroups.isEmpty());
        assertTrue(Rules.toLegacyLine(cfg, true).startsWith("NICK:*:KEYSEQ=1/2"));
    }

    @Test
    void 谓词求值语义() {
        // 精确多值（任一命中）+ strip
        assertTrue(CondPredicate.parse("5=1/2/3").test(at(5, " 2 ")));
        assertFalse(CondPredicate.parse("5=1/2/3").test(at(5, "4")));
        // 大小写敏感
        assertFalse(CondPredicate.parse("5=AB").test(at(5, "ab")));
        // 通配（* ? 整匹配）
        assertTrue(CondPredicate.parse("5=A*").test(at(5, "ABCD")));
        assertTrue(CondPredicate.parse("5=A?C").test(at(5, "ABC")));
        assertFalse(CondPredicate.parse("5=A?C").test(at(5, "ABCD")));
        // 正则（/…/ 包裹，整匹配）
        assertTrue(CondPredicate.parse("5=/^AB[0-9]+/").test(at(5, "AB12")));
        assertFalse(CondPredicate.parse("5=/^AB[0-9]+/").test(at(5, "XAB12")));
        // != 不在列表
        assertTrue(CondPredicate.parse("5!=9/10").test(at(5, "1")));
        assertFalse(CondPredicate.parse("5!=9/10").test(at(5, "9")));
        // 数值优先：10<3 数值不成立（字典序反而成立——此断言锁定数值优先语义）
        assertFalse(CondPredicate.parse("5<3").test(at(5, "10")));
        assertTrue(CondPredicate.parse("5<3").test(at(5, "2")));
        assertTrue(CondPredicate.parse("5<=3").test(at(5, "3")));
        // 非数字按字符串字面量（字典序）："1A" < "3"、"9A" > "3"
        assertTrue(CondPredicate.parse("5<3").test(at(5, "1A")));
        assertFalse(CondPredicate.parse("5<3").test(at(5, "9A")));
        // 负数与小数
        assertTrue(CondPredicate.parse("5>=1.5").test(at(5, "2")));
        assertTrue(CondPredicate.parse("5>=-3").test(at(5, "-1")));
        // 短行缺栏不命中
        assertFalse(CondPredicate.parse("9=1").test(mk("x")));
        assertFalse(CondPredicate.parse("2=1").test(mk()));
        // 多值通配混排
        assertTrue(CondPredicate.parse("5=9/A*/B?").test(at(5, "AX")));
        assertFalse(CondPredicate.parse("5=9/A*/B?").test(at(5, "C")));
    }

    private static String[] mk(String... cols) {
        return cols;
    }

    /** 恰好 fieldNo 列的行，值落在第 fieldNo 栏（其余空串）。 */
    private static String[] at(int fieldNo, String v) {
        String[] cols = new String[fieldNo];
        cols[fieldNo - 1] = v;
        return cols;
    }

    @Test
    void 校验_组数上限与非法令牌与glob字符类() {
        String many = "N:*:KEYSEQ=1" + "[C@5=1:KEY=1]".repeat(21);
        assertThrows(IllegalArgumentException.class, () -> parse(many));
        // 组内禁改解析层令牌（OMITSEQ 合法覆盖在前，DELIM 在后 → 明确报「不允许令牌」）
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[组@5=1:KEY=1;DELIM=|]"));
        // 非法正则
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[组@5=/(/:KEY=1]"));
        // 缺覆盖令牌
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[组@5=1]"));
        // 缺 @
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[组:KEY=1]"));
        // 20 组恰好在限内
        CompareConfig ok = parse("N:*:KEYSEQ=1" + "[C@5=1:KEY=1]".repeat(20));
        assertEquals(20, ok.condGroups.size());
        // glob 字符类 []（不含 @）不受条件段剥离影响
        CompareConfig glob = parse("NICK:f[0-9].txt:KEYSEQ=1/2");
        assertEquals("f[0-9].txt", glob.fileGlob);
        assertFalse(glob.condEnabled());
    }

    @TempDir
    Path tmp;

    @Test
    void 路由分桶_组内跳过继承_跨桶单方_兜底默认() throws IOException {
        // 列：1=id 2=type 3=val 4=extra（base OMITSEQ=4 两桶共用；COND1 覆盖 KEY=1/3）
        CompareConfig cfg = parse("CN:*:KEYSEQ=1:OMITSEQ=4[COND1@2<3:KEY=1/3]");
        Path a = tmp.resolve("a.txt");
        Path b = tmp.resolve("b.txt");
        Files.writeString(a, String.join("\n",
                "k1 | 1 | va | A1",   // COND1（type=1<3），键 k1␟va
                "k2 | 9 | va | A2",   // 默认（type=9），键 k2
                "k3 | 1 | va | A3",   // COND1，键 k3␟va —— B 侧同名行 type=9 落默认桶 → 跨桶单方
                "k4 | 5 | va | A4") + "\n", StandardCharsets.UTF_8); // type=5 不命中 → 默认兜底
        Files.writeString(b, String.join("\n",
                "k1 | 1 | va | B1",   // COND1 与 A 配对；col4 不同但被跳过 → equal（组内跳过继承）
                "k2 | 9 | vb | B2",   // 默认与 A 配对，col3 va≠vb → diff
                "k5 | 9 | vb | B5",   // 默认，A 无 k5 → 仅B
                "k3 | 9 | va | B3") + "\n", StandardCharsets.UTF_8); // 默认，键 k3 —— A 侧 k3 在 COND1 → 跨桶单方

        ResultSink.ListSink sink = new ResultSink.ListSink();
        CompareOutcome out = Comparator.compareFiles(a, b, cfg, sink,
                Comparator.defaultMaxInMemoryBytes(), tmp);
        Summary s = out.summary();

        assertEquals(1, s.equal);   // k1（COND1，组内跳过 col4）
        assertEquals(1, s.diff);    // k2（默认桶）
        assertEquals(2, s.onlyA);   // k3（COND1）+ k4（默认兜底）
        assertEquals(2, s.onlyB);   // k5 + k3（均默认桶）
        assertEquals(2, s.condStats.size());
        assertEquals("COND1", s.condStats.get(0).name());
        assertEquals(2, s.condStats.get(0).aRows());
        assertEquals(1, s.condStats.get(0).bRows());
        assertEquals(1, s.condStats.get(0).equal());
        assertEquals(1, s.condStats.get(0).onlyA());
        assertEquals("默认", s.condStats.get(1).name());
        assertEquals(2, s.condStats.get(1).aRows());
        assertEquals(3, s.condStats.get(1).bRows());
        assertEquals(1, s.condStats.get(1).diff());
        assertEquals(1, s.condStats.get(1).onlyA());
        assertEquals(2, s.condStats.get(1).onlyB());

        // 行级组标注：COND1 行 cond=0；默认组行 cond=-1
        for (RowDiff r : sink.rows) {
            if (Status.EQUAL.equals(r.status)) assertEquals(0, r.cond);
            if (Status.DIFF.equals(r.status)) assertEquals(-1, r.cond);
            if (Status.UNMATCHED_A.equals(r.status)) {
                assertEquals(r.key.startsWith("k3") ? 0 : -1, r.cond);
            }
        }
        // 跨桶单方成对出现：A k3（COND1）与 B k3（默认）各自报单方
        assertEquals(1, sink.rows.stream().filter(r -> Status.UNMATCHED_A.equals(r.status)
                && r.key.startsWith("k3")).count());
        assertEquals(1, sink.rows.stream().filter(r -> Status.UNMATCHED_B.equals(r.status)
                && r.key.startsWith("k3")).count());
    }

    @Test
    void 条件重叠_顺序首中生效() throws IOException {
        // 两组成员重叠（值 2 同时命中 C1/C2）→ 按配置顺序 C1 生效（KEY=1 同键隔离路由差异）
        CompareConfig cfg = parse("N:*:KEYSEQ=1[C1@2=1/2/3:KEY=1][C2@2=2/4/5:KEY=1]");
        Path a = tmp.resolve("a.txt");
        Path b = tmp.resolve("b.txt");
        Files.writeString(a, "k | 2 | va | e\n", StandardCharsets.UTF_8);
        Files.writeString(b, "k | 2 | vb | e\n", StandardCharsets.UTF_8);
        ResultSink.ListSink sink = new ResultSink.ListSink();
        Comparator.compareFiles(a, b, cfg, sink, Comparator.defaultMaxInMemoryBytes(), tmp);
        assertEquals(1, sink.rows.size());
        assertEquals(Status.DIFF, sink.rows.get(0).status);
        assertEquals(0, sink.rows.get(0).cond, "重叠值 2 应按顺序落 C1（cond=0）而非 C2");
    }

    @Test
    void 组内多子规则_解析回写往返() {
        String line = "N:*:KEYSEQ=1[G@5=1:KEY=2||5>=3:OMITSEQ=3;IGNORESEQ=4]";
        CompareConfig cfg = parse(line);
        assertEquals(1, cfg.condGroups.size());
        CondGroup g = cfg.condGroups.get(0);
        assertEquals("G", g.name());
        assertEquals(2, g.subRules().size());
        assertEquals(1, g.subRules().get(0).predicates().size());
        assertEquals(List.of(1), g.subRules().get(0).keyColumns());
        assertNull(g.subRules().get(0).omitColumns());
        assertNull(g.subRules().get(0).ignoreColumns());
        assertEquals("5>=3", g.subRules().get(1).predicates().get(0).toText());
        assertEquals(List.of(2), g.subRules().get(1).omitColumns());
        assertEquals(List.of(3), g.subRules().get(1).ignoreColumns());

        // 回写：|| 分隔再现且再解析等价（往返无损）
        String out = Rules.toLegacyLine(cfg, true);
        assertTrue(out.contains("[G@5=1:KEY=2||5>=3:OMITSEQ=3;IGNORESEQ=4]"), out);
        CompareConfig rep = parse(out);
        assertEquals(g.name(), rep.condGroups.get(0).name());
        assertEquals(g.subRules().size(), rep.condGroups.get(0).subRules().size());
        assertEquals(g.subRules().get(1).omitColumns(), rep.condGroups.get(0).subRules().get(1).omitColumns());
        assertEquals(g.subRules().get(1).ignoreColumns(), rep.condGroups.get(0).subRules().get(1).ignoreColumns());

        // 单子规则组输出与旧格式逐字符一致（不破坏既有配置）
        CompareConfig single = parse("N:*:KEYSEQ=1[C@5<3:KEY=3/5/7;OMITSEQ=8]");
        assertTrue(Rules.toLegacyLine(single, true).contains("[C@5<3:KEY=3/5/7;OMITSEQ=8]"),
                Rules.toLegacyLine(single, true));
    }

    @Test
    void 组内子规则_顺序首中生效() throws IOException {
        // 列：1=id 2=type 3=val。子规则 1（2=1）KEY=1；子规则 2（2=2）KEY=2 —— 同组内首中生效
        CompareConfig cfg = parse("N:*:KEYSEQ=1[G1@2=1:KEY=1||2=2:KEY=2]");
        Path a = tmp.resolve("a.txt");
        Path b = tmp.resolve("b.txt");
        Files.writeString(a, String.join("\n",
                "k1 | 1 | va",   // 子规则 1：键 k1
                "k2 | 2 | va") + "\n", StandardCharsets.UTF_8); // 子规则 2：键 = col2 "2"
        Files.writeString(b, String.join("\n",
                "X9 | 1 | va",   // 子规则 1：键 X9 → 仅 B 存在（若误用子规则 2 键 = col2，会与 A 配对）
                "k2 | 2 | va") + "\n", StandardCharsets.UTF_8); // 子规则 2：键 "2" → 与 A k2 行配对

        ResultSink.ListSink sink = new ResultSink.ListSink();
        CompareOutcome out = Comparator.compareFiles(a, b, cfg, sink,
                Comparator.defaultMaxInMemoryBytes(), tmp);
        Summary s = out.summary();
        assertEquals(1, s.equal, "k2/type=2 行应经子规则 2（KEY=col2）配对"); // 键 "2"
        assertEquals(0, s.diff);
        assertEquals(1, s.onlyA, "A k1（子规则 1 键 k1）");
        assertEquals(1, s.onlyB, "B X9（子规则 1 键 X9）");
        // 全部行均落组 G1（cond=0；子规则选择不改变组标注）
        for (RowDiff r : sink.rows) assertEquals(0, r.cond);
    }

    @Test
    void 不等算子_尖括号等价与多值() {
        // <> 等价 !=
        assertTrue(CondPredicate.parse("5<>1/2").test(at(5, "3")));
        assertFalse(CondPredicate.parse("5<>1/2").test(at(5, "1")));
        assertFalse(CondPredicate.parse("5<>1/2").test(at(5, " 2 ")));
        assertTrue(CondPredicate.parse("5<>1").test(at(5, "3")));
        assertFalse(CondPredicate.parse("5<>1").test(at(5, "1")));
        for (String v : new String[]{"1", "2", "9", "AB", ""}) {
            assertEquals(CondPredicate.parse("5!=2").test(at(5, v)),
                    CondPredicate.parse("5<>2").test(at(5, v)), "值 " + v + " 上 <> 与 != 不等价");
        }
        // 逗号多值（任一命中）
        assertFalse(CondPredicate.parse("5<>1,2").test(at(5, "2")));
        assertTrue(CondPredicate.parse("5<>1,2").test(at(5, "3")));
        // 回写保留原文
        assertEquals("5<>1/2", CondPredicate.parse("5<>1/2").toText());
    }

    @Test
    void 范围算子_逗号多值任一命中() {
        // GT：> 3 或 > 10 任一命中（数值语义）
        assertTrue(CondPredicate.parse("5>3,10").test(at(5, "5")));
        assertTrue(CondPredicate.parse("5>3,10").test(at(5, "11")));
        assertFalse(CondPredicate.parse("5>3,10").test(at(5, "2")));
        assertTrue(CondPredicate.parse("5>3,10").test(at(5, "9")));
        // LT：< 3 或 < 8 任一命中
        assertTrue(CondPredicate.parse("5<3,8").test(at(5, "5")));
        assertTrue(CondPredicate.parse("5<3,8").test(at(5, "1")));
        assertFalse(CondPredicate.parse("5<3,8").test(at(5, "9")));
        // 单值行为与现状一致
        assertTrue(CondPredicate.parse("5<3").test(at(5, "2")));
        assertFalse(CondPredicate.parse("5<3").test(at(5, "4")));
        // GE 多值
        assertTrue(CondPredicate.parse("5>=3,10").test(at(5, "4")));
        assertTrue(CondPredicate.parse("5>=3,10").test(at(5, "10")));
        assertFalse(CondPredicate.parse("5>=3,10").test(at(5, "2")));
        // 回写保留原文
        assertEquals("5<3,8", CondPredicate.parse("5<3,8").toText());
        // 条件文本解析：5<3,8 单谓词两 bound；后续可解析片段保持独立谓词
        CompareConfig cfg = parse("N:*:KEYSEQ=1[G@5<3,8,7=A*:KEY=1]");
        assertEquals(2, cfg.condGroups.get(0).subRules().get(0).predicates().size());
        assertEquals("5<3,8", cfg.condGroups.get(0).subRules().get(0).predicates().get(0).toText());
        assertEquals("7=A*", cfg.condGroups.get(0).subRules().get(0).predicates().get(1).toText());
    }

    @Test
    void 校验_子规则数上限与缺覆盖令牌与竖线() {
        // 子规则数超上限（21 条）
        assertThrows(IllegalArgumentException.class,
                () -> parse("N:*:KEYSEQ=1[G@5=1:KEY=1" + "||5=1:KEY=1".repeat(20) + "]"));
        // 恰好 20 条在限内
        CompareConfig ok = parse("N:*:KEYSEQ=1[G@5=1:KEY=1" + "||5=1:KEY=1".repeat(19) + "]");
        assertEquals(20, ok.condGroups.get(0).subRules().size());
        // 空子规则段（|| 后缺内容）
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[G@5=1:KEY=1||]"));
        // 子规则缺覆盖令牌
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[G@5=1:KEY=1||5=2]"));
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[G@5=1||:KEY=1]"));
        // 条件值含 | 字符（|| 为组内子规则分隔符，显式报错而非静默兼容）
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[G@5=/A|B/:KEY=1]"));
        assertThrows(IllegalArgumentException.class, () -> parse("N:*:KEYSEQ=1[G@5=1/2|3:KEY=1]"));
    }
}
