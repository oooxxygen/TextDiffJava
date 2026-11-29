package com.textdiff.engine;

import java.util.*;

/** 对比简要概括，前端置顶展示。对等 Python models.Summary。 */
public final class Summary {
    public long totalA, totalB;
    public long dataRowsA, dataRowsB;
    public long trailerRowsA, trailerRowsB;
    public long equal, diff, onlyA, onlyB;
    public long malformedA, malformedB;
    /** 主键唯一性检测：A/B 侧重复键出现次数（第二次及以后每次出现计 1）。 */
    public long keyDupA, keyDupB;
    /** 重复键样例（两侧合并，封顶 {@link #DUP_SAMPLE_CAP} 条），供前端告警与 AI 分析。 */
    public List<String> dupKeySamples = new ArrayList<>();
    public static final int DUP_SAMPLE_CAP = 20;
    /** 重复键 TOP10（分侧，键值 + 重复次数），结果页主键告警排查用。 */
    public List<KeyCount> dupTopA = new ArrayList<>();
    public List<KeyCount> dupTopB = new ArrayList<>();
    public static final int DUP_TOP_CAP = 10;

    /** 重复键条目：键值 + 该键第 2 次及以后出现的次数。 */
    public record KeyCount(String key, long count) {}
    /** 差异列频次：{列号(0-based) -> 作为差异列出现的 diff 行数}；CTIS 虚拟子列键为 DynExpand.VBASE+n。 */
    public Map<Integer, Long> diffColFreq = new LinkedHashMap<>();
    /** CTIS 动态栏位虚拟子列注册表（首见顺序；可空 = 非 CTIS 展开作业）。 */
    public List<DynExpand.Desc> dynCols;
    /**
     * 条件对比分组统计（仅开启条件对比的作业非空；顺序 = 条件组配置顺序，末项为默认兜底组）。
     * aRows = 路由进组的 A 侧行数；bRows = 路由进组的 B 侧行数（含仅 B）。
     */
    public List<CondStat> condStats = new ArrayList<>();

    /** 条件组统计条目：组名（可空，展示层回退 CONDn）+ 行数/结果分布。 */
    public record CondStat(String name, long aRows, long bRows, long equal, long diff,
                           long onlyA, long onlyB) {}
    /** trailer 关键字段一致性: {key -> TrailerField}。 */
    public Map<String, TrailerField> trailerFields = new LinkedHashMap<>();
    public Boolean recnumCheckA;  // null = 无 RecNum
    public Boolean recnumCheckB;

    /** trailer 关键字段的 A/B 值与一致性。a/b 可空（仅一侧存在该字段时）。 */
    public record TrailerField(String a, String b, boolean equal) {}
}
