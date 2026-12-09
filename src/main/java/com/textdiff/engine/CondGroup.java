package com.textdiff.engine;

import java.util.List;

/**
 * 条件对比组（配置行尾部 {@code [组名@条件:覆盖令牌;…||条件:覆盖令牌;…]} 段）。
 * 行按组顺序、组内子规则顺序首中路由进子规则，使用该子规则的覆盖令牌（KEY/KEYSEQ、OMITSEQ、
 * IGNORESEQ）对比；某令牌为 null = 未覆盖，继承作业顶层同名令牌。全不命中落顶层默认规则（兜底组）。
 *
 * @param name     组名（仅展示；可空）
 * @param subRules 组内子规则（条件 → 覆盖），按顺序首中生效
 */
public record CondGroup(String name, List<SubRule> subRules) {

    /** 单条子规则：条件谓词（全部命中才路由，AND）+ 覆盖令牌。 */
    public record SubRule(List<CondPredicate> predicates,
                          List<Integer> keyColumns,     // 覆盖主键（0-based；null = 继承顶层 KEYSEQ）
                          List<Integer> omitColumns,    // 覆盖整列跳过（0-based；null = 继承顶层 OMITSEQ）
                          List<Integer> ignoreColumns) { // 覆盖不作主键也不标差异列（0-based；null = 继承顶层）
    }

    /** 便捷视图：首个子规则的谓词（旧测试/展示用；路由请遍历 {@link #subRules()}）。 */
    public List<CondPredicate> predicates() {
        return subRules.get(0).predicates();
    }
}
