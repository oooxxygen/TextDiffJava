package com.textdiff.export;

import com.textdiff.custom.CustomCompareEngine;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import com.textdiff.store.JobMeta;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义格式差异 CSV：两类 section（原段 / 跨段:61）的 diff/unmatched 导出、新六列表头与转义。 */
class CustomDiffCsvTest {

    private static final String CRLF = "\r\n";

    @Test
    void 两类section导出_范围标签与表头() throws Exception {
        List<RowDiff> rows = List.of(
                // 原段：diff（两处差异列）+ 单侧两条
                RowDiff.diff("SM001", CustomCompareEngine.SECTION,
                        new String[]{":20:SM001", ":61:A1", ":61:A2"},
                        new String[]{":20:SM001", ":61:B1", ":61:B2"}, new int[]{1, 2}),
                RowDiff.onlyA("SM002", CustomCompareEngine.SECTION, new String[]{":20:SM002 -}"}),
                RowDiff.onlyB("SM003", CustomCompareEngine.SECTION, new String[]{":20:SM003"}),
                // 跨段:61：diff + 单侧一条（多行块：join 后含换行 → 引号包裹）
                RowDiff.diff("9513710147051082 · 000009623", CustomCompareEngine.SECTION61,
                        new String[]{":61:C224 OLD"}, new String[]{":61:C224 NEW"}, new int[]{0}),
                RowDiff.onlyB("9513710147051082 · 000009811 · B#1", CustomCompareEngine.SECTION61,
                        new String[]{":61:C500", "/000009834/"}),
                // equal 与非本模块 section 均不导出
                RowDiff.equal("SM001", CustomCompareEngine.SECTION, new String[]{":20:SM001"}),
                new RowDiff("k", Status.EQUAL, "other", new String[]{"x"}, null, new int[0]));
        Path out = Path.of("build", "tmp-test", "customdiff.csv");
        Files.deleteIfExists(out);
        CustomDiffCsv.write(out, rows);

        String body = Files.readString(out, StandardCharsets.UTF_8);
        assertEquals('\ufeff', body.charAt(0));
        String expected = String.join(CRLF,
                "状态,对比范围,主键,段内行号,A内容,B内容",
                "diff,原段,SM001,2,:61:A1,:61:B1",
                "diff,原段,SM001,3,:61:A2,:61:B2",
                "unmatched_a,原段,SM002,,:20:SM002 -},",
                "unmatched_b,原段,SM003,,,:20:SM003",
                "diff,跨段:61,9513710147051082 · 000009623,1,:61:C224 OLD,:61:C224 NEW",
                // 多行块内容：换行 → 引号包裹（引号内按原样保留换行）
                "unmatched_b,跨段:61,9513710147051082 · 000009811 · B#1,,,\":61:C500\n/000009834/\"")
                + CRLF;
        assertEquals(expected, body.substring(1));
    }

    @Test
    void 内容含逗号引号换行_转义() throws Exception {
        List<RowDiff> rows = List.of(
                RowDiff.onlyA("K, \"x\"", CustomCompareEngine.SECTION61, new String[]{"a,\"b\"\nc"}));
        Path out = Path.of("build", "tmp-test", "customdiff-esc.csv");
        Files.deleteIfExists(out);
        CustomDiffCsv.write(out, rows);
        String body = Files.readString(out, StandardCharsets.UTF_8).substring(1);
        assertTrue(body.contains("\"K, \"\"x\"\"\",,"));
        assertTrue(body.contains("\"a,\"\"b\"\"\nc\""));
    }

    @Test
    void 关联补充已原生在段尾内容中_外联差异独立行标注() throws Exception {
        JobMeta.Join join = new JobMeta.Join();
        join.mode = "custom";
        join.fetchColumns = List.of(2);
        RowDiff diffSeg = new RowDiff("SM001", Status.DIFF, CustomCompareEngine.SECTION,
                new String[]{":20:SM001", "goldA"}, new String[]{":20:SM001x", "goldB"}, new int[]{0})
                .withLinkCols(new String[]{":20:SM001", "goldA"}, new String[]{":20:SM001x", "goldB"},
                        new RowDiff.Link("hit", "hit", 0, 0, new int[]{1}, null));
        RowDiff onlyA = new RowDiff("SM002", Status.UNMATCHED_A, CustomCompareEngine.SECTION,
                new String[]{":20:SM002", "extOnlyA"}, null, new int[0])
                .withLinkCols(new String[]{":20:SM002", "extOnlyA"}, null,
                        new RowDiff.Link("hit", "none", 0, 0, new int[0], null));
        List<RowDiff> rows = List.of(diffSeg, onlyA);
        Path out = Path.of("build", "tmp-test", "customdiff-join.csv");
        Files.deleteIfExists(out);
        CustomDiffCsv.write(out, rows, join);
        String[] lines = Files.readString(out, StandardCharsets.UTF_8).substring(1).split(CRLF);
        assertEquals("状态,对比范围,主键,段内行号,A内容,B内容", lines[0], "不再追加单列拼接的关联补充列");
        assertTrue(lines[1].startsWith("diff,原段,SM001,1,"));
        assertTrue(lines[2].startsWith("外联差异,原段,SM001,2,goldA,goldB"), lines[2]);
        assertTrue(lines[3].contains("extOnlyA"), "单侧行的补充段尾行包含在 A内容 内");
    }
}
