package com.textdiff.export;

import com.textdiff.custom.CustomCompareEngine;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import com.textdiff.store.JobMeta;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 自定义格式对比差异 CSV（【自定义格式对比】结果页导出）：
 * 同时导出「原段」（section=segment）与「跨段:61」（section=scene61）两类结果的
 * 「有差异」与「单侧不匹配」行；差异行一条差异行一行，单侧整块/整段一条（换行保留）。
 * 表头第 2 列「对比范围」区分来源（原段 / 跨段:61）。UTF-8 带 BOM。
 */
public final class CustomDiffCsv {
    private CustomDiffCsv() {}

    public static void write(Path file, List<RowDiff> rows) {
        write(file, rows, null);
    }

    /** join 参数保留兼容；补充内容已作为段尾新行包含在 aCols/bCols 内，单列拼接「关联补充」已移除。 */
    public static void write(Path file, List<RowDiff> rows, JobMeta.Join join) {
        try (BufferedWriter w = newBomWriter(file)) {
            w.write("状态,对比范围,主键,段内行号,A内容,B内容\r\n");
            for (RowDiff r : rows) {
                boolean seg = CustomCompareEngine.SECTION.equals(r.section);
                if (!seg && !CustomCompareEngine.SECTION61.equals(r.section)) continue;
                String scope = seg ? "原段" : "跨段:61";
                if (Status.UNMATCHED_A.equals(r.status)) {
                    w.write("unmatched_a,");
                    w.write(scope);
                    w.write(',');
                    w.write(escape(r.key));
                    w.write(",,");
                    w.write(escape(join(r.aCols)));
                    w.write(",\r\n");
                } else if (Status.UNMATCHED_B.equals(r.status)) {
                    w.write("unmatched_b,");
                    w.write(scope);
                    w.write(',');
                    w.write(escape(r.key));
                    w.write(",,,");
                    w.write(escape(join(r.bCols)));
                    w.write("\r\n");
                } else if (Status.DIFF.equals(r.status)) {
                    for (int col : r.diffCols) {
                        w.write("diff,");
                        w.write(scope);
                        w.write(',');
                        w.write(escape(r.key));
                        w.write(',');
                        w.write(String.valueOf(col + 1));
                        w.write(',');
                        w.write(escape(colAt(r.aCols, col)));
                        w.write(',');
                        w.write(escape(colAt(r.bCols, col)));
                        w.write("\r\n");
                    }
                }
                // 外联补充差异：独立标注「外联差异」（不影响原行状态与差异计数），写两侧补充原值
                if (r.link != null && r.link.diffCols().length > 0) {
                    for (int col : r.link.diffCols()) {
                        w.write("外联差异,");
                        w.write(scope);
                        w.write(',');
                        w.write(escape(r.key));
                        w.write(',');
                        w.write(String.valueOf(col + 1));
                        w.write(',');
                        w.write(escape(colAt(r.aCols, col)));
                        w.write(',');
                        w.write(escape(colAt(r.bCols, col)));
                        w.write("\r\n");
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("自定义格式差异 CSV 导出失败: " + file, e);
        }
    }

    private static String colAt(String[] cols, int col) {
        return cols != null && col < cols.length ? cols[col] : "";
    }

    private static String join(String[] cols) {
        return cols == null ? "" : String.join("\n", cols);
    }

    private static String escape(String v) {
        if (v == null) return "";
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return '"' + v.replace("\"", "\"\"") + '"';
        }
        return v;
    }

    private static BufferedWriter newBomWriter(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        out.write('\ufeff');
        return out;
    }
}
