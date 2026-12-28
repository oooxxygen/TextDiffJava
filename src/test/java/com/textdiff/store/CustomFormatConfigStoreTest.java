package com.textdiff.store;

import com.textdiff.engine.JoinConfig;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义格式命名配置存储与结果 JSONL link 往返持久化。 */
class CustomFormatConfigStoreTest {

    @Test
    void 保存覆盖删除与重开持久化(@TempDir Path dir) {
        JoinConfig join = JoinConfig.custom(":20:(\\S+)", "", List.of(0), List.of(1),
                "", "", "ref_{key}.txt", "", "", "", "");
        try (CustomFormatConfigStore s = new CustomFormatConfigStore(dir)) {
            CustomFormatSavedConfig saved = s.save(new CustomFormatSavedConfig("MT950", "^\\{1:", "^-\\}", ":20:(\\S+)",
                    "/[0-9]{9}/", "A", "B", "lbl", join, 0));
            assertTrue(saved.updatedAt() > 0);
            assertEquals(1, s.all().size());
            s.save(new CustomFormatSavedConfig("MT950", "^\\{1:", "", "", "", "", "", "", null, 0));
            assertEquals(1, s.all().size(), "同名覆盖");
            assertNull(s.get("MT950").join());
        }
        try (CustomFormatConfigStore s2 = new CustomFormatConfigStore(dir)) {
            assertTrue(s2.delete("MT950"));
            assertEquals(0, s2.all().size());
        }
    }

    @Test
    void 关联配置随配置持久化(@TempDir Path dir) {
        JoinConfig join = JoinConfig.custom(":20:(\\S+)", "NTRF([0-9]+)", List.of(0), List.of(1, 2),
                "/dirA", "/dirB", "REF_{key}.txt", "客户信息", " | ", "gb18030", "#####");
        try (CustomFormatConfigStore s = new CustomFormatConfigStore(dir)) {
            s.save(new CustomFormatSavedConfig("带关联", "^\\{1:", "^-\\}", ":20:(\\S+)", "",
                    "", "", "", join, 0));
        }
        try (CustomFormatConfigStore s2 = new CustomFormatConfigStore(dir)) {
            JoinConfig back = s2.get("带关联").join();
            assertNotNull(back);
            assertTrue(back.custom());
            assertEquals(List.of(1, 2), back.fetchColumns());
            assertEquals("/dirA", back.dirA());
            assertEquals("/dirB", back.dirB());
            assertEquals("REF_{key}.txt", back.filePattern());
            assertEquals("客户信息", back.label());
        }
    }

    @Test
    void 坏行跳过不抛(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("custom_format_configs.jsonl"),
                "not json\n\n{\"nickname\":  \n", StandardCharsets.UTF_8);
        try (CustomFormatConfigStore s = new CustomFormatConfigStore(dir)) {
            assertEquals(0, s.all().size());
        }
    }

    @Test
    void 结果JSONL往返保留link与真值bCols(@TempDir Path dir) throws Exception {
        Path f = dir.resolve(ResultFiles.RESULT_JSONL);
        RowDiff orig = new RowDiff("k1", Status.EQUAL, Status.SECTION_DATA,
                new String[]{"k1", "orig"}, new String[]{"k1", "origB"}, new int[0]);
        RowDiff linked = orig.withLinkCols(
                new String[]{"k1", "orig", "extA"},
                new String[]{"k1", "origB", "extB"},
                new RowDiff.Link("hit", "hit", 0, 0, new int[]{2}, null));
        try (ResultFiles.JsonlSink sink = ResultFiles.JsonlSink.create(f)) {
            sink.addRow(linked);
            sink.addRow(orig);
        }
        List<RowDiff> back = ResultFiles.stream(f).toList();
        assertEquals(2, back.size());
        assertNotNull(back.get(0).link);
        assertArrayEquals(new int[]{2}, back.get(0).link.diffCols());
        assertEquals("extB", back.get(0).bCols[2]);
        assertArrayEquals(new String[]{"k1", "origB"}, back.get(1).bCols, "equal 行真实 bCols 落盘往返保留");
        assertNull(back.get(1).link);
    }
}
