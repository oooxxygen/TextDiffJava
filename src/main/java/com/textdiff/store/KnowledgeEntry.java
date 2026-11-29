package com.textdiff.store;

/**
 * 知识库条目（知识关联分析的人工登记知识）：id 唯一不复用（K-xxx）。
 * scopeNick：空 = 全局（所有开启知识关联分析的对比生效）；否则精确匹配对比配置裸昵称（忽略大小写）。
 * pattern（特征）：值形态描述；预留字段，后续升级为正则可做引擎预打标。
 * registeredAt：登记日期（创建时为空自动填当天）。
 */
public record KnowledgeEntry(String id, String title, String scopeNick, String pattern,
                             String verdict, String action, String basis, String registeredAt) {

    public boolean global() {
        return scopeNick == null || scopeNick.isBlank();
    }

    public KnowledgeEntry withId(String id) {
        return new KnowledgeEntry(id, title, scopeNick, pattern, verdict, action, basis, registeredAt);
    }

    public KnowledgeEntry withRegisteredAt(String at) {
        return new KnowledgeEntry(id, title, scopeNick, pattern, verdict, action, basis, at);
    }
}
