package com.textdiff.engine;

import java.util.List;

/**
 * 条件对比组（配置行尾部 {@code [组名@条件:覆盖令牌;…]} 段）。
 * 行按谓词顺序首中路由进组，使用组内覆盖令牌（KEY/KEYSEQ、OMITSEQ、IGNORESEQ）对比；
 * 某令牌为 null = 未覆盖，继承作业顶层同名令牌。全不命中落顶层默认规则（兜底组）。
 *
 * @param name         组名（仅展示；可空）
 * @param predicates   条件谓词（全部命中才路由进组，AND）
 * @param keyColumns   覆盖主键（0-based；null = 继承顶层 KEYSEQ）
 * @param omitColumns  覆盖整列跳过（0-based；null = 继承顶层 OMITSEQ）
 * @param ignoreColumns 覆盖不作主键也不标差异列（0-based；null = 继承顶层 IGNORESEQ）
 */
public record CondGroup(String name,
                        List<CondPredicate> predicates,
                        List<Integer> keyColumns,
                        List<Integer> omitColumns,
                        List<Integer> ignoreColumns) {
}
