package com.textdiff.textline;

import com.textdiff.custom.CustomFormatPayloads;
import com.textdiff.engine.JoinConfig;
import com.textdiff.store.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 普通文本比对配置：主键 = 每行指定字符位置区间（1-based，行首为 1）提取的字符串，
 * 未配置区间时整行作主键；配对后对整行数据逐字核对。
 *
 * 可选 {@code join}（文本连接对比）：以行主键 key 分别在 A/B 侧外联目录按命名规则匹配外联文本，
 * 把补充栏位作为原文行下方的新行追加展示（差异只高亮，不改行状态与统计）。
 */
public record TextLineFormat(String keyPositions, String encodingA, String encodingB,
                             JoinConfig join) {

    /** 3 参兼容构造（不启用关联）。 */
    public TextLineFormat(String keyPositions, String encodingA, String encodingB) {
        this(keyPositions, encodingA, encodingB, null);
    }

    public TextLineFormat {
        keyPositions = keyPositions == null ? "" : keyPositions.strip();
        encodingA = enc(encodingA);
        encodingB = enc(encodingB);
        if (join != null && join.custom()) {
            throw new IllegalArgumentException("普通文本比对的关联配置模式无效（不应包含段提取式）");
        }
    }

    private static String enc(String v) {
        return v == null || v.isBlank() ? "auto" : v.strip();
    }

    /** 主键区间（按需解析）：每项 {start, end}（1-based 含端点）；空数组 = 整行作键。 */
    public int[][] ranges() {
        return parseRanges(keyPositions);
    }

    static int[][] parseRanges(String spec) {
        if (spec == null || spec.isBlank()) return new int[0][];
        List<int[]> out = new java.util.ArrayList<>();
        for (String part : spec.split("[,，]")) {
            String t = part.strip();
            if (t.isEmpty()) continue;
            String[] se = t.split("[-~]");
            try {
                int start = Integer.parseInt(se[0].strip());
                int end = se.length > 1 ? Integer.parseInt(se[1].strip()) : start;
                if (start < 1) throw new IllegalArgumentException("主键区间起始位须 ≥ 1：" + t);
                if (end < start) throw new IllegalArgumentException("主键区间止位须 ≥ 起始位：" + t);
                out.add(new int[]{start, end});
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("主键区间格式无效（应为 1-based 位置，如 3-5）：" + t);
            }
        }
        return out.toArray(new int[0][]);
    }

    /** 编译并校验（非法区间抛出）；返回自身便于链式构造。 */
    public TextLineFormat validated() {
        ranges();
        return this;
    }

    public static TextLineFormat of(String keyPositions, String encodingA, String encodingB) {
        return of(keyPositions, encodingA, encodingB, null);
    }

    public static TextLineFormat of(String keyPositions, String encodingA, String encodingB, JoinConfig join) {
        return new TextLineFormat(keyPositions, encodingA, encodingB, join).validated();
    }

    public boolean wholeLineKey() {
        return ranges().length == 0;
    }

    /** 行主键：按区间提取（区间越界部分截断、行过短时该段为空串）；未配置区间取整行。 */
    public String keyOf(String line) {
        int[][] ranges = ranges();
        if (ranges.length == 0) return line;
        StringBuilder sb = new StringBuilder();
        for (int[] r : ranges) {
            if (sb.length() > 0) sb.append(com.textdiff.engine.Rules.KEY_SEP);
            int from = Math.min(r[0] - 1, line.length());
            int to = Math.min(r[1], line.length());
            if (from < to) sb.append(line, from, to);
        }
        return sb.toString();
    }

    /** configLine 编解码（JSON，键 keypos/enca/encb + 可选扁平 join_*；fromConfigLine 忽略 srca/srcb 等附加键）。 */
    public String toConfigLine() {
        return toConfigLine(null, null);
    }

    public String toConfigLine(String srca, String srcb) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("keypos", keyPositions);
        m.put("enca", encodingA);
        m.put("encb", encodingB);
        if (srca != null && !srca.isBlank() && !srca.strip().equals("A")) m.put("srca", srca.strip());
        if (srcb != null && !srcb.isBlank() && !srcb.strip().equals("B")) m.put("srcb", srcb.strip());
        CustomFormatPayloads.appendJoinJson(m, join);
        return Json.write(m);
    }

    public static TextLineFormat fromConfigLine(String line) {
        if (line == null || line.isBlank()) return null;
        try {
            Map<String, Object> m = Json.read(line, Map.class);
            return new TextLineFormat(str(m, "keypos"), str(m, "enca"), str(m, "encb"),
                    CustomFormatPayloads.joinCommonFromBody(m, false));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : v.toString();
    }
}
