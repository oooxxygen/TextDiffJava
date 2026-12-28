package com.textdiff.export;

import com.textdiff.engine.CompareConfig;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Rules;
import com.textdiff.store.JobMeta;
import org.junit.jupiter.api.Test;

import java.io.BufferedWriter;
import java.io.StringWriter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 导出层：补充列作为原生尾部列输出、外联差异仅提示；BUG1 跳过栏位展示两侧真实原值。 */
class CsvExporterJoinTest {

    private static final List<String> NAMES = List.of("主键", "金额");

    private static JobMeta.Join join() {
        JobMeta.Join j = new JobMeta.Join();
        j.mode = "standard";
        j.label = "补充";
        j.filePattern = "ref.txt";
        j.fetchColumns = List.of(2, 3);
        j.fetchNames = List.of("等级", "");
        return j;
    }

    @Test
    void 全量导出含原生追加补充列且状态不受外联差异影响() throws Exception {
        StringWriter sw = new StringWriter();
        try (BufferedWriter w = new BufferedWriter(sw)) {
            CsvExporter.writeFullHeader(w, NAMES, 4, null, join());
            RowDiff r = new RowDiff("k1", "equal", "data",
                    new String[]{"k1", "10", "goldA", "100"},
                    new String[]{"k1", "10", "goldB", "100"}, new int[0])
                    .withLinkCols(new String[]{"k1", "10", "goldA", "100"},
                            new String[]{"k1", "10", "goldB", "100"},
                            new RowDiff.Link("hit", "hit", 0, 0, new int[]{2}, null));
            CsvExporter.writeFullRow(w, r, NAMES, 4, null, "旧", "新", null, join());
        }
        String[] lines = sw.toString().split("\r\n");
        assertTrue(lines[0].endsWith("关联·等级,关联·栏位3"), lines[0]);
        assertEquals(3, lines.length, "表头 + 两行（两侧补充原值分行展示）");
        assertTrue(lines[1].contains("完全匹配·旧") && lines[1].endsWith(",goldA,100"), lines[1]);
        assertTrue(lines[2].contains("完全匹配·新") && lines[2].endsWith(",goldB,100"), lines[2]);
        assertFalse(lines[1].contains("有差异"), "状态保持完全匹配不改成有差异");
    }

    @Test
    void 跳过栏位两侧不同时全量CSV分行写真实原值() throws Exception {
        CompareConfig cfg = Rules.parseLegacy("S:*:KEYSEQ=1:OMITSEQ=2:DELIM= | ", " | ", "|||||");
        RowDiff r = RowDiff.equal("k1", "data", new String[]{"k1", "keepA"}, new String[]{"k1", "keepB"});
        StringWriter sw = new StringWriter();
        try (BufferedWriter w = new BufferedWriter(sw)) {
            CsvExporter.writeFullRow(w, r, NAMES, 2, null, "A侧", "B侧", cfg, null);
        }
        String[] lines = sw.toString().split("\r\n");
        assertEquals(2, lines.length);
        assertTrue(lines[0].contains("完全匹配·A侧") && lines[0].endsWith(",k1,keepA"), lines[0]);
        assertTrue(lines[1].contains("完全匹配·B侧") && lines[1].endsWith(",k1,keepB"), lines[1]);
    }

    @Test
    void 差异导出外联差异列仅展示性() throws Exception {
        JobMeta.Join j = new JobMeta.Join();
        j.fetchColumns = List.of(2);
        j.fetchNames = List.of("等级");
        RowDiff r = new RowDiff("k1", "equal", "data",
                new String[]{"k1", "10", "goldA"}, new String[]{"k1", "10", "goldB"}, new int[0])
                .withLinkCols(new String[]{"k1", "10", "goldA"},
                        new String[]{"k1", "10", "goldB"},
                        new RowDiff.Link("hit", "hit", 0, 0, new int[]{2}, null));
        String txt = CsvExporter.linkDiffDetail(r, j);
        assertTrue(txt.contains("等级") && txt.contains("goldA") && txt.contains("goldB"), txt);
        assertEquals("", CsvExporter.linkDiffDetail(RowDiff.onlyA("x", "data", new String[]{"x"}), j));
    }
}
