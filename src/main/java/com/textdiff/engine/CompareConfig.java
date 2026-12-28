package com.textdiff.engine;

import java.util.*;

/**
 * 一次对比所用的全部规则配置。列索引统一为 0-based。对等 Python models.CompareConfig。
 * 可变类：规则解析（Rules.parseLegacy）需逐字段填充。
 */
public final class CompareConfig {
    public String nickname = "";
    public String fileGlob = "*";
    public String delimiter = " | ";
    public String encodingA = "auto";
    public String encodingB = "auto";
    public List<Integer> keyColumns = new ArrayList<>();      // 主键列（0-based）
    public List<Integer> omitColumns = new ArrayList<>();     // 整列跳过：不比对
    public List<Integer> ignoreColumns = new ArrayList<>();   // 不作主键也不标差异
    /** 按列正则替换：{col -> [ {pattern, repl}, ... ]}，文件级预变换时应用。 */
    public Map<Integer, List<String[]>> replaceRules = new LinkedHashMap<>();
    public String trailerPrefix = "|||||";
    public List<String> columnNames = new ArrayList<>();      // 0-based 列 -> 列名
    public String group = "";
    public String sourceA = "A";
    public String sourceB = "B";
    /** 对比优先级 1~5（1 最高）；未显式配置 = 5，全局作业队列按 (PRISEQ 升序, FIFO) 出队。 */
    public int priSeq = 5;
    /** PRISEQ 是否显式配置（仅显式时写回配置行并在界面展示）。 */
    public boolean priSeqSet = false;
    /** 增量过滤栏位（0-based，按配置顺序）：非空时作业按提交条件值过滤行后重组源文本再对比。 */
    public List<Integer> incrFields = new ArrayList<>();
    /** 子字段跳过标签（如 "107-1B"：父栏位 colSeq=107 的 1B 子字段不比对；存原样大小写，匹配时忽略大小写）。 */
    public Set<String> omitSubLabels = new LinkedHashSet<>();
    /** 条件对比组（配置行尾部 [] 段；空 = 未开启条件对比，行为与既有完全一致）。 */
    public List<CondGroup> condGroups = new ArrayList<>();
    /** 去空格前处理开关（默认关）：开启后比较/建键前去除栏位首尾半/全角空格与制表符，展示仍用原值。 */
    public boolean trimSpace = false;
    /** 关联文本补充取数配置（null = 未配置关联）。 */
    public JoinConfig join;

    /** 是否开启条件对比（存在至少一个条件组）。 */
    public boolean condEnabled() {
        return condGroups != null && !condGroups.isEmpty();
    }

    /** 比对时需要跳过的列集合（omit ∪ ignore）。子字段跳过单独由 {@link #omitSubLabels()} 携带，不并入列级跳过。 */
    public Set<Integer> skipSet() {
        Set<Integer> s = new HashSet<>(omitColumns);
        s.addAll(ignoreColumns);
        return s;
    }

    /** 子字段跳过标签（不可变集合；空 = 无）。 */
    public Set<String> omitSubLabels() {
        return Set.copyOf(omitSubLabels);
    }
}
