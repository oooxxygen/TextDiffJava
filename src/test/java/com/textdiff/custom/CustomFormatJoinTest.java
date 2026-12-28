package com.textdiff.custom;

import com.textdiff.engine.JoinConfig;
import com.textdiff.engine.JoinEnricher;
import com.textdiff.engine.RowDiff;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义格式：新双向关联字段 configLine 编解码往返 + 配置保存载荷解析。 */
class CustomFormatJoinTest {

    @Test
    void 配置行往返含双向关联与配置名() {
        JoinConfig join = JoinConfig.custom(":20:(\\S+)", "NTRF([0-9]{10})", List.of(0), List.of(1, 2),
                "O:\\extA", "O:\\extB", "REF_{key}.txt", "客户信息", " | ", "gb18030", "#####");
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":20:(\\S+)", "/[0-9]{9}/", join, "MT950 对账");
        String line = f.toConfigLine();
        CustomFormat back = CustomFormat.fromConfigLine(line);

        assertNotNull(back);
        assertEquals("MT950 对账", back.confName());
        assertNotNull(back.join());
        assertTrue(back.join().custom());
        assertEquals(":20:(\\S+)", back.join().keyPattern());
        assertEquals("NTRF([0-9]{10})", back.join().scene61KeyPattern());
        assertEquals(List.of(0), back.join().targetKeyColumns());
        assertEquals(List.of(1, 2), back.join().fetchColumns());
        assertEquals("O:\\extA", back.join().dirA());
        assertEquals("O:\\extB", back.join().dirB());
        assertEquals("REF_{key}.txt", back.join().filePattern());
        assertEquals("客户信息", back.join().label());
        assertEquals(" | ", back.join().delimiter());
        assertEquals("gb18030", back.join().encoding());
        assertEquals("#####", back.join().trailerPrefix());
        assertEquals(line, back.toConfigLine(), "往返幂等");
    }

    @Test
    void 无关联字段则join为null() {
        CustomFormat f = CustomFormat.of("^\\{1:", "^-\\}", ":20:(\\S+)");
        CustomFormat back = CustomFormat.fromConfigLine(f.toConfigLine());
        assertNotNull(back);
        assertNull(back.join());
        assertEquals("", back.confName());
    }

    @Test
    void 标准模式关联用于自定义格式_抛IAE() {
        JoinConfig std = JoinConfig.standard(List.of(0), List.of(), List.of(1), "", "", "r.txt", "", "", "", "");
        assertThrows(IllegalArgumentException.class,
                () -> CustomFormat.of("^\\{1:", "^-\\}", null, null, std, null));
    }

    @Test
    void 配置行缺命名规则则整体无效() {
        String line = "{\"start\":\"^\\\\{1:\",\"end\":\"^-\\\\}\",\"key\":\"\","
                + "\"join_key_pattern\":\":20:(\\\\S+)\",\"join_fetch_seq\":\"2\"}";
        assertNull(CustomFormat.fromConfigLine(line));
    }

    @Test
    void joinFromBody解析11键并回显() {
        var body = new java.util.HashMap<String, Object>();
        body.put("join_key_pattern", ":20:(\\S+)");
        body.put("join_scene61_key_pattern", "");
        body.put("join_file_pattern", "E_{key}.txt");
        body.put("join_fetch_seq", "2/3");
        body.put("join_target_key_seq", "1");
        body.put("join_dir_a", "/a");
        body.put("join_dir_b", "/b");
        body.put("join_label", "客户");
        body.put("join_delimiter", " | ");
        body.put("join_encoding", "utf-8");
        body.put("join_trailer_prefix", "|||");
        JoinConfig j = CustomFormatPayloads.joinFromBody(body, true);
        assertNotNull(j);
        assertEquals("E_{key}.txt", j.filePattern());
        var echo = CustomFormatPayloads.joinEcho(j);
        assertEquals("E_{key}.txt", echo.get("join_file_pattern"));
        assertEquals("2/3", echo.get("join_fetch_seq"));
        assertEquals("1", echo.get("join_target_key_seq"));
    }
}
