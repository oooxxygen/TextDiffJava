package com.textdiff.export;

import com.textdiff.custom.CustomCompareEngine;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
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
}
