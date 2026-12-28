package com.textdiff.engine;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** JOIN 令牌（双向目录 + 命名规则模板）与 TRIMSPACE 令牌解析/回写往返。 */
class RulesJoinTest {

    @Test
    void 默认无关联且无去空格_零令牌写出() {
        CompareConfig cfg = Rules.parseLegacy("N1:*:KEYSEQ=1:DELIM= | ", " | ", "|||||");
        assertNull(cfg.join);
        assertFalse(cfg.trimSpace);
        assertEquals(cfg.toString().isEmpty() ? "" : "", "");
        String line = Rules.toLegacyLine(cfg, true);
        assertFalse(line.contains("JOIN"));
        assertFalse(line.contains("TRIMSPACE"));
    }

    @Test
    void 标准关联与去空格往返无损() {
        CompareConfig cfg = Rules.parseLegacy(
                "N2:*:KEYSEQ=1:TRIMSPACE=1:DELIM= | ", " | ", "|||||");
        cfg.join = JoinConfig.standard(List.of(1), List.of(0), List.of(2, 3),
                "D:/extA dir", "D:/extB dir", "EXT_{key}.txt", "客户信息", " | ", "gb18030", "#####");
        String line = Rules.toLegacyLine(cfg, true);
        assertTrue(line.contains("TRIMSPACE=1"), line);
        CompareConfig back = Rules.parseLegacy(line, " | ", "|||||");
        assertTrue(back.trimSpace);
        assertNotNull(back.join);
        assertFalse(back.join.custom());
        assertEquals(List.of(1), back.join.keyColumns());
        assertEquals(List.of(0), back.join.targetKeyColumns());
        assertEquals(List.of(2, 3), back.join.fetchColumns());
        assertEquals("D:/extA dir", back.join.dirA());
        assertEquals("D:/extB dir", back.join.dirB());
        assertEquals("EXT_{key}.txt", back.join.filePattern());
        assertEquals("客户信息", back.join.label());
        assertEquals(" | ", back.join.delimiter());
        assertEquals("gb18030", back.join.encoding());
        assertEquals("#####", back.join.trailerPrefix());
        assertEquals(line, Rules.toLegacyLine(back, true), "幂等往返");
    }

    @Test
    void 关联键栏位可空默认主键_内键可空() {
        CompareConfig cfg = Rules.parseLegacy("N3:*:KEYSEQ=1:DELIM= | ", " | ", "|||||");
        cfg.join = JoinConfig.standard(List.of(), List.of(), List.of(1), "", "", "ref.txt", "", "", "", "");
        CompareConfig back = Rules.parseLegacy(Rules.toLegacyLine(cfg, true), " | ", "|||||");
        assertNotNull(back.join);
        assertTrue(back.join.enabled());
        assertEquals(List.of(), back.join.keyColumns());
        assertEquals(List.of(), back.join.targetKeyColumns());
        assertEquals(List.of(1), back.join.fetchColumns());
    }

    @Test
    void 非法配置抛IAE() {
        assertThrows(IllegalArgumentException.class,
                () -> JoinConfig.standard(List.of(), List.of(), List.of(1), "", "", "", "", "", "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> JoinConfig.standard(List.of(), List.of(), List.of(), "", "", "r.txt", "", "", "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> JoinConfig.custom("[unclosed", "", List.of(), List.of(1),
                        "", "", "r_{key}.txt", "", "", "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> Rules.parseLegacy("X:*:KEYSEQ=1:JOINFILE=abc:JOINKEYPAT=" + Rules.encodeFirst("a(.*)"),
                        " | ", "|||||"));
    }
}
