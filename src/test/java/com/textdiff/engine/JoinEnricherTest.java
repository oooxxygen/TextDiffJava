package com.textdiff.engine;

import com.textdiff.custom.CustomCompareEngine;
import com.textdiff.custom.CustomFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 文本连接对比引擎：双向按侧命名规则链接、只高亮不计差异、BUG1 真值、BUG2 魔数、去空格。 */
class JoinEnricherTest {

    @Test
    void 双向按侧外联_差异只高亮不改状态计数_单侧只补本侧(@TempDir Path root) throws Exception {
        Path dirA = Files.createDirectories(root.resolve("A"));
        Path dirB = Files.createDirectories(root.resolve("B"));
        Path ea = Files.createDirectories(root.resolve("extA"));
        Path eb = Files.createDirectories(root.resolve("extB"));
        Files.writeString(dirA.resolve("a.txt"), "k1 | 10\nk2 | 20\nk3 | 30\nk4 | 40\n");
        Files.writeString(dirB.resolve("b.txt"), "k1 | 10\nk2 | 25\nk3 | 30\nk5 | 50\n");
        // A 侧外联：k1 与 B 不同值（仅补充差异 → 行状态仍 equal），k2 相同
        Files.writeString(ea.resolve("ext_k1.txt"), "k1 | goldA | 10\n");
        Files.writeString(ea.resolve("ext_k2.txt"), "k2 | dup | 2\nk2 | second | 99\n"); // 多行 → 只取首条
        Files.writeString(ea.resolve("ext_k4.txt"), "k4 | onlyAext | 4\n");
        // B 侧外联：k1 不同值，k2 与 A 不同值（原行本来就 diff）
        Files.writeString(eb.resolve("ext_k1.txt"), "k1 | goldB | 10\n");
        Files.writeString(eb.resolve("ext_k2.txt"), "k2 | otherB | 22\n");
        Files.writeString(eb.resolve("ext_k5.txt"), "k5 | onlyBext | 5\n");

        CompareConfig cfg = Rules.parseLegacy("J:*:KEYSEQ=1:OMITSEQ=3:DELIM= | :ENCA=auto", " | ", "|||||");
        cfg.join = JoinConfig.standard(List.of(), List.of(0), List.of(1, 2),
                ea.toString(), eb.toString(), "ext_{key}.txt", "客户", " | ", "", "");

        ResultSink.ListSink raw = new ResultSink.ListSink();
        CompareOutcome oc;
        try (JoinEnricher.LinkSession ls = JoinEnricher.openStandard(raw, cfg.join, cfg,
                dirA.resolve("a.txt"), dirB.resolve("b.txt"), root.resolve("tmp"), List.of())) {
            oc = Comparator.compareFiles(dirA.resolve("a.txt"), dirB.resolve("b.txt"), cfg, ls,
                    64L << 20, root.resolve("cmp"), null, null, null, Set.of());
        }
        List<RowDiff> rows = raw.rows;

        // 原对比结论完全不变：k1 equal、k2 diff、k3 equal、k4 onlyA、k5 onlyB
        assertEquals(2, oc.summary().equal);
        assertEquals(1, oc.summary().diff);
        assertEquals(1, oc.summary().onlyA);
        assertEquals(1, oc.summary().onlyB);

        RowDiff k1 = rows.stream().filter(r -> r.key.equals("k1")).findFirst().orElseThrow();
        assertEquals(Status.EQUAL, k1.status);
        assertEquals(0, k1.diffCols.length, "外联差异绝不进 diffCols");
        assertNotNull(k1.link);
        assertEquals("hit", k1.link.aState());
        assertEquals("hit", k1.link.bState());
        assertArrayEquals(new String[]{"k1", "10", "goldA", "10"}, k1.aCols);
        assertArrayEquals(new String[]{"k1", "10", "goldB", "10"}, k1.bCols);
        assertArrayEquals(new int[]{2}, k1.link.diffCols(), "第 3 槽（下标 2）外联值 goldA!=goldB 高亮");

        RowDiff k2 = rows.stream().filter(r -> r.key.equals("k2")).findFirst().orElseThrow();
        assertEquals(Status.DIFF, k2.status);
        assertArrayEquals(new int[]{1}, k2.diffCols, "原文差异列索引不变");
        assertEquals(1L, k2.link.aDup(), "k2 A 侧外联有两条匹配 → 多行 1 条");

        RowDiff k3 = rows.stream().filter(r -> r.key.equals("k3")).findFirst().orElseThrow();
        assertEquals(Status.EQUAL, k3.status);
        assertEquals("miss", k3.link.aState());
        assertEquals("miss", k3.link.bState());
        assertEquals("", k3.aCols[2]);
        assertEquals(0, k3.link.diffCols().length);

        RowDiff k4 = rows.stream().filter(r -> r.key.equals("k4")).findFirst().orElseThrow();
        assertEquals(Status.UNMATCHED_A, k4.status);
        assertNull(k4.bCols, "单侧 A 行 bCols 保持 null，不强行补值");
        assertEquals("onlyAext", k4.aCols[2]);
        assertEquals("none", k4.link.bState());

        RowDiff k5 = rows.stream().filter(r -> r.key.equals("k5")).findFirst().orElseThrow();
        assertEquals(Status.UNMATCHED_B, k5.status);
        assertNull(k5.aCols);
        assertEquals("onlyBext", k5.bCols[2]);

        // BUG1：k3 equal 行 bCols 真实保留；构造跳过列不同场景验证真值
        CompareConfig skipCfg = Rules.parseLegacy("S:*:KEYSEQ=1:OMITSEQ=2:DELIM= | :ENCA=auto", " | ", "|||||");
        Path sa = dirA.resolve("skip.txt"), sb = dirB.resolve("skip.txt");
        Files.writeString(sa, "k1 | keepA\n");
        Files.writeString(sb, "k1 | keepB\n");
        ResultSink.ListSink ls2 = new ResultSink.ListSink();
        Comparator.compareFiles(sa, sb, skipCfg, ls2, 16L << 20, root.resolve("cmp2"),
                null, null, null, Set.of());
        RowDiff sk = ls2.rows.get(0);
        assertEquals(Status.EQUAL, sk.status);
        assertArrayEquals(new String[]{"k1", "keepB"}, sk.bCols, "跳过栏位 B 侧必须为真实原值而非 A 值");
    }

    @Test
    void 内键为空取首条_固定文件全行补充(@TempDir Path root) throws Exception {
        Path dirA = Files.createDirectories(root.resolve("A")), dirB = Files.createDirectories(root.resolve("B"));
        Files.writeString(dirA.resolve("a.txt"), "1 | x\n");
        Files.writeString(dirB.resolve("b.txt"), "1 | y\n");
        Path refA = root.resolve("refA.txt"), refB = root.resolve("refB.txt");
        Files.writeString(refA, "code1 | firstA | 1\ncode1 | secondA | 2\n");
        Files.writeString(refB, "code1 | firstB | 3\n");
        JoinConfig j = JoinConfig.standard(List.of(), List.of(), List.of(1, 2),
                "", "", refA.getFileName().toString(), "", " | ", "", "");
        // 用 dirA/dirB 分目录同名 ref.txt
        Files.writeString(dirA.resolve("ref.txt"), Files.readString(refA));
        Files.writeString(dirB.resolve("ref.txt"), Files.readString(refB));
        JoinConfig join = JoinConfig.standard(List.of(), List.of(), List.of(1, 2),
                dirA.toString(), dirB.toString(), "ref.txt", "", " | ", "", "");
        CompareConfig cfg = Rules.parseLegacy("F:*:KEYSEQ=1:DELIM= | :ENCA=auto", " | ", "|||||");
        ResultSink.ListSink raw = new ResultSink.ListSink();
        try (JoinEnricher.LinkSession ls = JoinEnricher.openStandard(raw, join, cfg,
                dirA.resolve("a.txt"), dirB.resolve("b.txt"), root.resolve("tmp2"), List.of())) {
            Comparator.compareFiles(dirA.resolve("a.txt"), dirB.resolve("b.txt"), cfg, ls,
                    16L << 20, root.resolve("cmp3"), null, null, null, Set.of());
        }
        RowDiff r = raw.rows.get(0);
        assertArrayEquals(new String[]{"1", "x", "firstA", "1"}, r.aCols);
        assertEquals(1L, r.link.aDup(), "内键为空取首条并告警多余行");
    }

    @Test
    void 去空格前处理开关_比对忽略首尾空格且展示原值(@TempDir Path root) throws Exception {
        Path a = root.resolve("a.txt"), b = root.resolve("b.txt");
        Files.writeString(a, "k1 |  foo  | x\nk2 | bar | x\n");
        Files.writeString(b, " k1 | foo | x\nk2 | bar  | x\n");
        Path tmp = root.resolve("tmp");

        CompareConfig off = Rules.parseLegacy("T:*:KEYSEQ=1:DELIM= | :ENCA=auto", " | ", "|||||");
        ResultSink.ListSink rawOff = new ResultSink.ListSink();
        CompareOutcome ocOff = Comparator.compareFiles(a, b, off, rawOff, 16L << 20, tmp, null, null, null, Set.of());
        assertEquals(1, ocOff.summary().diff, "关闭时 k2 的 bar vs bar  产生 1 条内容差异");
        assertEquals(1, ocOff.summary().onlyA);
        assertEquals(1, ocOff.summary().onlyB);

        CompareConfig on = Rules.parseLegacy("T:*:KEYSEQ=1:TRIMSPACE=1:DELIM= | :ENCA=auto", " | ", "|||||");
        assertTrue(on.trimSpace);
        ResultSink.ListSink rawOn = new ResultSink.ListSink();
        CompareOutcome ocOn = Comparator.compareFiles(a, b, on, rawOn, 16L << 20, tmp, null, null, null, Set.of());
        assertEquals(2, ocOn.summary().equal, "开启后 k1 键与栏位首尾空格均被忽略而完全匹配");
        assertEquals(0, ocOn.summary().diff);
        RowDiff r = rawOn.rows.stream().filter(x -> x.key.equals("k1")).findFirst().orElseThrow();
        assertArrayEquals(new String[]{"k1", " foo ", "x"}, r.aCols, "展示仍为未去空格的原值");
        assertArrayEquals(new String[]{" k1", "foo", "x"}, r.bCols);
    }

    @Test
    void 魔数探测_gz后缀普通文本直读_真gzip解压(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("01A1040D.sz1.gz.202609291");
        Files.writeString(fake, "plain content");
        assertFalse(Encoding.isGzip(fake), "伪 gz 后缀普通文本魔数不为 1F 8B");

        Path real = dir.resolve("real.txt.gz");
        try (OutputStream fos = Files.newOutputStream(real);
             GZIPOutputStream gz = new GZIPOutputStream(fos)) {
            gz.write("gz content".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(Encoding.isGzip(real));

        // 外联目标文件：一侧为伪 .gz.9位数字 普通文本，另一侧为真 .gz 压缩包，均能正常链接
        Path ea = Files.createDirectories(dir.resolve("ea")), eb = Files.createDirectories(dir.resolve("eb"));
        Files.writeString(ea.resolve("ref_k1.txt.gz.202609291"), "k1 | fromPlain\n");
        try (OutputStream fos = Files.newOutputStream(eb.resolve("ref_k1.txt.gz"));
             GZIPOutputStream gz = new GZIPOutputStream(fos)) {
            gz.write("k1 | fromGzip\n".getBytes(StandardCharsets.UTF_8));
        }
        JoinConfig join = JoinConfig.standard(List.of(), List.of(0), List.of(1),
                ea.toString(), eb.toString(), "ref_{key}.txt.gz*", "", " | ", "", "");
        ResultSink.ListSink raw = new ResultSink.ListSink();
        CompareConfig cfg = Rules.parseLegacy("G:*:KEYSEQ=1:DELIM= | :ENCA=auto", " | ", "|||||");
        JoinConfig j2 = JoinConfig.standard(List.of(), List.of(0), List.of(1),
                ea.toString(), eb.toString(), "ref_{key}.txt*", "", " | ", "", "");
        cfg.join = j2;
        Path a = dir.resolve("a.txt"), b = dir.resolve("b.txt");
        Files.writeString(a, "k1 | 1\n");
        Files.writeString(b, "k1 | 1\n");
        try (JoinEnricher.LinkSession ls = JoinEnricher.openStandard(raw, j2, cfg, a, b, dir.resolve("jt"), List.of())) {
            Comparator.compareFiles(a, b, cfg, ls, 16L << 20, dir.resolve("cmp"), null, null, null, Set.of());
        }
        RowDiff r = raw.rows.get(0);
        assertEquals("fromPlain", r.aCols[2]);
        assertEquals("fromGzip", r.bCols[2]);
        assertEquals(Status.EQUAL, r.status);
        assertArrayEquals(new int[]{2}, r.link.diffCols());
    }

    @Test
    void 自定义段与跨段61补充追加在原文之后_文本行补充追加在下方(@TempDir Path dir) throws Exception {
        Path da = Files.createDirectories(dir.resolve("cA")), db = Files.createDirectories(dir.resolve("cB"));
        Path extA = Files.createDirectories(dir.resolve("ea")), extB = Files.createDirectories(dir.resolve("eb"));
        Files.writeString(extA.resolve("ref.txt"), "REF1 | custA\nF001 | flowA\n");
        Files.writeString(extB.resolve("ref.txt"), "REF1 | custB\nF001 | flowA\n");
        List<String> a = List.of("{1:F01}", ":20:REF1", ":61:2612210001D10,00NTRFF001//X", ":86:A", "-}");
        List<String> b = List.of("{1:F01}", ":20:REF1", ":61:2612210001D20,00NTRFF001//X", ":86:B", "-}");
        CustomFormat fmt = CustomFormat.of("^\\{1:", "^-\\}", ":20:(\\S+)", "/[0-9]{10}/");
        var res = CustomCompareEngine.compare(a, b, fmt);
        JoinConfig join = JoinConfig.custom(":20:(\\S+)", ":20:F([0-9]{3})|.*NTRF(F[0-9]+).*", List.of(0), List.of(1),
                extA.toString(), extB.toString(), "ref.txt", "", " | ", "", "");
        // scene61 用场次键：ref 内键 F001 是另一行——将 61 场次关联键提取式指向 F 编号
        join = JoinConfig.custom(":20:(\\S+)", "NTRF(F[0-9]+)", List.of(0), List.of(1),
                extA.toString(), extB.toString(), "ref.txt", "", " | ", "", "");
        var br = JoinEnricher.runCustom(res.rows(), join, dir.resolve("mA"), dir.resolve("mB"),
                dir.resolve("tmpc"), List.of(), r -> null);
        RowDiff seg = br.rows().stream().filter(r -> CustomCompareEngine.SECTION.equals(r.section)).findFirst().orElseThrow();
        assertEquals(a.size() + 1, seg.aCols.length, "补充栏位作为段尾 1 行追加在原文后");
        assertEquals("custA", seg.aCols[seg.aCols.length - 1]);
        assertEquals("custB", seg.bCols[seg.bCols.length - 1]);
        assertArrayEquals(new int[]{seg.aCols.length - 1}, seg.link.diffCols(), "外联差异只记 link.diffCols");
        RowDiff origSeg = res.rows().stream().filter(r -> CustomCompareEngine.SECTION.equals(r.section)).findFirst().orElseThrow();
        assertEquals(origSeg.status, seg.status);
        assertArrayEquals(origSeg.diffCols, seg.diffCols, "原段 diffCols 保持不变");

        // 普通文本对比
        List<RowDiff> tlRows = List.of(RowDiff.equal("L001", "line", new String[]{"L001hello"}),
                RowDiff.diff("L002", "line", new String[]{"L002aaa"}, new String[]{"L002bbb"}, new int[]{0}));
        Files.writeString(extA.resolve("tl.txt"), "L001 | extA1\nL002 | extA2\n");
        Files.writeString(extB.resolve("tl.txt"), "L001 | extA1\nL002 | extB2\n");
        JoinConfig tj = JoinConfig.standard(List.of(), List.of(0), List.of(1),
                extA.toString(), extB.toString(), "tl.txt", "", " | ", "", "");
        var br2 = JoinEnricher.runTextLine(tlRows, tj, dir.resolve("tA"), dir.resolve("tB"),
                dir.resolve("tmpt"), List.of());
        RowDiff l1 = br2.rows().get(0);
        assertEquals("equal", l1.status);
        assertEquals(2, l1.aCols.length);
        assertEquals("L001hello", l1.aCols[0]);
        assertEquals("extA1", l1.aCols[1], "普通文本第 2 项 = 原文下方补充行");
        RowDiff l2 = br2.rows().get(1);
        assertEquals("diff", l2.status);
        assertArrayEquals(new int[]{0}, l2.diffCols);
        assertArrayEquals(new int[]{1}, l2.link.diffCols());
    }
}
