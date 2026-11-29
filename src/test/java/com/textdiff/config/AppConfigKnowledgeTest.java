package com.textdiff.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** 知识关联分析开关/白名单：ini 键位解析、env 覆盖、门禁判定（knowledgeApplies）。 */
class AppConfigKnowledgeTest {

    private static final Function<String, String> NO_ENV = k -> null;

    @Test
    void defaultIniContainsKnowledgeKeys(@TempDir Path dir) throws Exception {
        Path ini = dir.resolve("config.ini");
        AppConfig cfg = AppConfig.load(ini, NO_ENV);
        String text = Files.readString(ini);
        assertTrue(text.contains("knowledge-enabled = false"), "默认关闭");
        assertTrue(text.contains("knowledge-nicks ="), "白名单默认空");
        assertFalse(cfg.ai().knowledgeEnabled());
        assertTrue(cfg.ai().knowledgeNicks().isEmpty());
    }

    @Test
    void iniKeysParsedWithMixedCommas(@TempDir Path dir) throws Exception {
        Path ini = dir.resolve("config.ini");
        Files.writeString(ini, """
                [ai]
                knowledge-enabled = true
                knowledge-nicks = 客户信息表, INVM ，库存表
                """);
        AppConfig cfg = AppConfig.load(ini, NO_ENV);
        assertTrue(cfg.ai().knowledgeEnabled());
        assertEquals(List.of("客户信息表", "INVM", "库存表"), cfg.ai().knowledgeNicks(),
                "中英文逗号混用 + 去空白");
        assertTrue(cfg.ai().knowledgeApplies("INVM"));
        assertTrue(cfg.ai().knowledgeApplies("客户信息表"));
        assertFalse(cfg.ai().knowledgeApplies("其他表"));
    }

    @Test
    void envOverridesIni(@TempDir Path dir) throws Exception {
        Path ini = dir.resolve("config.ini");
        Files.writeString(ini, "[ai]\nknowledge-enabled = false\nknowledge-nicks = NICK\n");
        AppConfig cfg = AppConfig.load(ini,
                k -> "TEXTDIFF_AI_KNOWLEDGE_ENABLED".equals(k) ? "true" : null);
        assertTrue(cfg.ai().knowledgeEnabled(), "env 优先于 ini");
        assertEquals(List.of("NICK"), cfg.ai().knowledgeNicks(), "ini 白名单保留");
    }

    @Test
    void gateRequiresSwitchAndWhitelist() {
        // 开关关闭（旧 10 参兼容构造默认 false）
        var off = new AppConfig.AiConfig(true, "http://x", "k", "m", 60);
        assertFalse(off.knowledgeApplies("NICK"), "总开关关闭一律拒绝");
        var on = new AppConfig.AiConfig(true, "openai", "http://x", "k", "m", 60, 120000, 3, 2000, 2,
                true, List.of("NICK"));
        assertTrue(on.knowledgeApplies("nick"), "裸昵称忽略大小写");
        assertTrue(on.knowledgeApplies("NICK "));
        assertFalse(on.knowledgeApplies("其他"));
        assertFalse(on.knowledgeApplies(null));
    }
}
