package com.textdiff.store;

import com.textdiff.engine.JoinConfig;

/**
 * 自定义格式对比命名配置（store/custom_format_configs.jsonl 一行一条）：
 * 段起始/结束/主键正则 + 场次排序 + 默认来源 A/B + 批次标签 + 可选关联补充配置。
 */
public record CustomFormatSavedConfig(String nickname, String startPattern, String endPattern,
                                      String keyPattern, String sceneSort, String sourceA, String sourceB,
                                      String label, JoinConfig join, long updatedAt) {
    public CustomFormatSavedConfig {
        nickname = nickname == null ? "" : nickname.strip();
        startPattern = startPattern == null ? "" : startPattern;
        endPattern = endPattern == null ? "" : endPattern;
        keyPattern = keyPattern == null ? "" : keyPattern;
        sceneSort = sceneSort == null ? "" : sceneSort;
        sourceA = sourceA == null ? "" : sourceA;
        sourceB = sourceB == null ? "" : sourceB;
        label = label == null ? "" : label;
    }
}
