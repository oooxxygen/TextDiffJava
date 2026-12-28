package com.textdiff.engine;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 文本连接对比（双向关联外联文本）配置：
 * 主键关联后，A 侧按 dirA + 命名模板、B 侧按 dirB + 命名模板分别匹配各侧外联文本并取补充栏位。
 *
 * <ul>
 *   <li>关联键：标准模式取 {@link #keyColumns}（空 = 用主键列）按 KEY_SEP 拼接；自定义模式段行取
 *       {@link #keyPattern}（空 = 段主键），跨段 :61 行取 {@link #scene61KeyPattern}（空 = 场次键）。</li>
 *   <li>外联定位：filePattern 支持 {@code {key}} 占位、{@code *}/{@code ?} 通配与相对/绝对路径（支持 gzip 魔数解压）。
 *       targetKeyColumns 非空时按该栏位值等于关联键过滤候选记录；为空且模板无 {@code {key}} 时同样不过滤、
 *       直接取排序后首个文件的第 1 条记录（同侧匹配多条只取第一条，多余条数记多行告警）。</li>
 * </ul>
 * 所有列表均 0-based；非法配置抛 {@link IllegalArgumentException}（接口转 400）。
 */
public record JoinConfig(
        boolean custom,
        List<Integer> keyColumns,
        String keyPattern,
        String scene61KeyPattern,
        String dirA,
        String dirB,
        String filePattern,
        List<Integer> targetKeyColumns,
        List<Integer> fetchColumns,
        String label,
        String delimiter,
        String encoding,
        String trailerPrefix) {

    public JoinConfig {
        keyColumns = normCols(keyColumns);
        targetKeyColumns = normCols(targetKeyColumns);
        fetchColumns = normCols(fetchColumns);
        keyPattern = keyPattern == null ? "" : keyPattern.strip();
        scene61KeyPattern = scene61KeyPattern == null ? "" : scene61KeyPattern.strip();
        dirA = dirA == null ? "" : dirA.strip();
        dirB = dirB == null ? "" : dirB.strip();
        filePattern = filePattern == null ? "" : filePattern.strip();
        label = label == null ? "" : label.strip();
        delimiter = delimiter == null ? "" : delimiter; // 分隔符保留空格不 strip
        encoding = encoding == null ? "" : encoding.strip();
        trailerPrefix = trailerPrefix == null ? "" : trailerPrefix.strip();

        if (filePattern.isEmpty()) throw new IllegalArgumentException("关联文本命名规则不能为空");
        if (fetchColumns.isEmpty()) throw new IllegalArgumentException("关联取数列不能为空");
        if (custom) {
            if (!keyColumns.isEmpty()) throw new IllegalArgumentException("自定义格式对比的关联键栏位必须为空（用关联键提取式或段主键）");
            if (targetKeyColumns.size() > 1) {
                throw new IllegalArgumentException("自定义格式对比的外联内键栏位至多 1 列: " + seq1based(targetKeyColumns));
            }
            compileIfPresent(keyPattern, "关联键提取式");
            compileIfPresent(scene61KeyPattern, "61 场次关联键提取式");
        } else if (!keyPattern.isEmpty() || !scene61KeyPattern.isEmpty()) {
            throw new IllegalArgumentException("标准对比不支持关联键提取式（仅自定义格式对比可用）");
        }
    }

    /** 标准结构化对比模式（源文件为分隔符结构化行；keyColumns 空 = 用主键栏位）。 */
    public static JoinConfig standard(List<Integer> keyColumns, List<Integer> targetKeyColumns,
                                      List<Integer> fetchColumns, String dirA, String dirB,
                                      String filePattern, String label, String delimiter,
                                      String encoding, String trailerPrefix) {
        return new JoinConfig(false, keyColumns, "", "", dirA, dirB, filePattern,
                targetKeyColumns, fetchColumns, label, delimiter, encoding, trailerPrefix);
    }

    /** 自定义格式对比模式（段报文；关联键用提取式或段主键，:61 用 scene61KeyPattern 或场次键）。 */
    public static JoinConfig custom(String keyPattern, String scene61KeyPattern,
                                    List<Integer> targetKeyColumns, List<Integer> fetchColumns,
                                    String dirA, String dirB, String filePattern,
                                    String label, String delimiter, String encoding, String trailerPrefix) {
        return new JoinConfig(true, List.of(), keyPattern, scene61KeyPattern, dirA, dirB, filePattern,
                targetKeyColumns, fetchColumns, label, delimiter, encoding, trailerPrefix);
    }

    /** 关联是否实际生效。 */
    public boolean enabled() {
        return !filePattern.isEmpty() && !fetchColumns.isEmpty();
    }

    /** 展示名：label 非空取 label，否则命名规则本身。 */
    public String displayName() {
        return !label.isEmpty() ? label : filePattern;
    }

    /** 0-based 列号 → 1-based "/" 序列（空 = 空串）。 */
    public static String seq1based(List<Integer> cols) {
        if (cols == null || cols.isEmpty()) return "";
        List<String> out = new ArrayList<>(cols.size());
        for (int c : cols) out.add(String.valueOf(c + 1));
        return String.join("/", out);
    }

    private static List<Integer> normCols(List<Integer> cols) {
        if (cols == null || cols.isEmpty()) return List.of();
        LinkedHashSet<Integer> seen = new LinkedHashSet<>();
        for (Integer c : cols) {
            if (c == null) throw new IllegalArgumentException("列序号不能为空");
            if (c < 0) throw new IllegalArgumentException("列序号必须 >= 0: " + c);
            if (!seen.add(c)) throw new IllegalArgumentException("列序号重复: " + (c + 1));
        }
        return List.copyOf(seen);
    }

    private static void compileIfPresent(String expr, String what) {
        if (expr.isEmpty()) return;
        try {
            Pattern.compile(expr);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(what + "无效: " + e.getDescription());
        }
    }
}
