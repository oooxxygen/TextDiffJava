package com.textdiff.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.textdiff.engine.CompareConfig;
import com.textdiff.engine.CondGroup;
import com.textdiff.engine.CondPredicate;
import com.textdiff.engine.Rules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 前端提交载荷 → legacy 配置行 / 配置展示对象 的公共转换。 */
final class ApiPayloads {
    private ApiPayloads() {}

    /** /api/compare 与 /api/jobs/{id}/rerun 的请求体（snake_case，缺省字段为 null）。 */
    record ComparePayload(
            String config_text, String nickname, String file_glob,
            String delimiter, String trailer_prefix,
            String encoding_a, String encoding_b, String source_a, String source_b,
            String key_seq, String omit_seq, String pri_seq, String addmod, List<String> column_names,
            JsonNode replace_rules, String label, String group, String kind,
            List<Pair> pairs, List<List<String>> incr_conds, List<String> incr_cond,
            List<Map<String, Object>> cond_groups) {
        record Pair(String a, String b) {}
    }

    /** 拼装 legacy 行（1-based 序列），再经 parseLegacy+toLegacyLine 规范化。 */
    static String buildLegacyLine(ComparePayload p) {
        if (p.config_text() != null && !p.config_text().isBlank()) {
            return Rules.toLegacyLine(Rules.parseLegacy(p.config_text(),
                    JobDefaults.DELIM, JobDefaults.TRAILER), true);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(p.nickname() == null || p.nickname().isBlank() ? "JOB" : p.nickname().strip());
        sb.append(':');
        sb.append(p.file_glob() == null || p.file_glob().isBlank() ? "*" : p.file_glob().strip());
        if (p.key_seq() != null && !p.key_seq().isBlank()) sb.append(":KEYSEQ=").append(p.key_seq().strip());
        if (p.omit_seq() != null && !p.omit_seq().isBlank()) sb.append(":OMITSEQ=").append(p.omit_seq().strip());
        if (p.pri_seq() != null && !p.pri_seq().isBlank()) sb.append(":PRISEQ=").append(p.pri_seq().strip());
        if (p.addmod() != null && !p.addmod().isBlank()) sb.append(":ADDMOD=").append(p.addmod().strip());
        if (p.column_names() != null && !p.column_names().isEmpty()) {
            sb.append(":COLS=").append(Rules.encodeStringList(p.column_names()));
        }
        appendCondSegments(sb, p.cond_groups());
        sb.append(":DELIM=").append(p.delimiter());
        sb.append(":ENCA=").append(p.encoding_a() == null || p.encoding_a().isBlank() ? "auto" : p.encoding_a().strip());
        sb.append(":ENCB=").append(p.encoding_b() == null || p.encoding_b().isBlank() ? "auto" : p.encoding_b().strip());
        sb.append(":SRCA=").append(p.source_a() == null || p.source_a().isBlank() ? "A" : p.source_a().strip());
        sb.append(":SRCB=").append(p.source_b() == null || p.source_b().isBlank() ? "B" : p.source_b().strip());
        sb.append(":TRAILER=").append(p.trailer_prefix() == null ? "" : p.trailer_prefix());
        return Rules.toLegacyLine(Rules.parseLegacy(sb.toString(),
                JobDefaults.DELIM, JobDefaults.TRAILER), true);
    }

    /**
     * 条件组定义（[] 段）→ 编辑器行列表：name/cond/key_seq/omit_seq/ignore_seq。
     * key/omit/ignore 为 null = 继承顶层令牌（与引擎继承语义一致）。
     */
    static List<Map<String, Object>> condDefsOf(CompareConfig cfg) {
        List<Map<String, Object>> defs = new ArrayList<>();
        for (CondGroup g : cfg.condGroups) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", g.name() == null || g.name().isEmpty() ? null : g.name());
            List<String> preds = new ArrayList<>();
            for (CondPredicate p : g.predicates()) preds.add(p.toText());
            d.put("cond", String.join(",", preds));
            d.put("key_seq", g.keyColumns() != null ? seq1based(g.keyColumns()) : null);
            d.put("omit_seq", g.omitColumns() != null ? seq1based(g.omitColumns()) : null);
            d.put("ignore_seq", g.ignoreColumns() != null ? seq1based(g.ignoreColumns()) : null);
            defs.add(d);
        }
        return defs;
    }

    /**
     * 结构化条件组（编辑器行：name/cond/key_seq/omit_seq/ignore_seq）→ 追加 {@code [组名@条件:KEY=..;…]}
     * 段；空条件行跳过。随后的 parseLegacy 统一解析校验（非法即 400）。
     */
    static void appendCondSegments(StringBuilder sb, List<Map<String, Object>> groups) {
        if (groups == null) return;
        for (Map<String, Object> g : groups) {
            if (g == null) continue;
            String cond = str(g.get("cond"));
            if (cond == null || cond.isBlank()) continue;
            String name = str(g.get("name"));
            sb.append('[').append(name == null ? "" : name.strip()).append('@').append(cond.strip()).append(':');
            List<String> ovr = new ArrayList<>();
            String k = str(g.get("key_seq"));
            String om = str(g.get("omit_seq"));
            String ig = str(g.get("ignore_seq"));
            if (k != null && !k.isBlank()) ovr.add("KEY=" + k.strip());
            if (om != null && !om.isBlank()) ovr.add("OMITSEQ=" + om.strip());
            if (ig != null && !ig.isBlank()) ovr.add("IGNORESEQ=" + ig.strip());
            sb.append(String.join(";", ovr)).append(']');
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().strip();
    }

    /** 配置对象 → 前端展示形态（meta.config / configs 列表项）。0-based 数组 + 1-based 序列串。 */
    static Map<String, Object> configMap(CompareConfig cfg, String source) {
        return configMap(cfg, source, null);
    }

    /** 归属组换源版（需求③）：ownershipGroup 非空时 group 取 type_parm 的归属组，否则回退昵称（旧行为）。 */
    static Map<String, Object> configMap(CompareConfig cfg, String source, String ownershipGroup) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nickname", cfg.nickname);
        m.put("file_glob", cfg.fileGlob);
        m.put("delimiter", cfg.delimiter);
        m.put("trailer_prefix", cfg.trailerPrefix);
        m.put("encoding_a", cfg.encodingA);
        m.put("encoding_b", cfg.encodingB);
        m.put("source_a", cfg.sourceA);
        m.put("source_b", cfg.sourceB);
        m.put("key_columns", cfg.keyColumns);
        m.put("omit_columns", cfg.omitColumns);
        m.put("ignore_columns", cfg.ignoreColumns);
        m.put("key_seq", seq1based(cfg.keyColumns));
        m.put("omit_seq", seq1based(cfg.omitColumns));
        // OMITSEQ 复合令牌（107-1B 子字段跳过）不属于数字列序列，单独透传给前端展示/编辑
        m.put("omit_sub_labels", cfg.omitSubLabels().isEmpty() ? null : List.copyOf(cfg.omitSubLabels()));
        m.put("pri_seq", cfg.priSeqSet ? String.valueOf(cfg.priSeq) : null);
        m.put("addmod", cfg.incrFields.isEmpty() ? null : Rules.addmod1based(cfg.incrFields));
        m.put("column_names", cfg.columnNames);
        m.put("replace_rules", replaceRulesMap(cfg.replaceRules));
        // 条件对比组定义（[] 段；key/omit/ignore 为 null = 继承顶层令牌）：配置编辑与徽章悬浮的规则文本来源
        m.put("cond_enabled", cfg.condEnabled());
        if (cfg.condEnabled()) m.put("cond_defs", condDefsOf(cfg));
        m.put("group", ownershipGroup != null && !ownershipGroup.isEmpty()
                ? ownershipGroup
                : (cfg.group == null || cfg.group.isEmpty() ? cfg.nickname : cfg.group));
        m.put("_source", source);
        return m;
    }

    static String seq1based(List<Integer> cols) {
        if (cols == null || cols.isEmpty()) return null;
        List<String> out = new ArrayList<>();
        for (int c : cols) out.add(String.valueOf(c + 1));
        return String.join("/", out);
    }

    /** {列号 -> [[pattern, repl], ...]}（0-based 键字符串）。 */
    static Map<String, Object> replaceRulesMap(Map<Integer, List<String[]>> rr) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<String[]>> e : rr.entrySet()) {
            List<List<String>> rules = new ArrayList<>();
            for (String[] pair : e.getValue()) rules.add(List.of(pair[0], pair[1]));
            out.put(String.valueOf(e.getKey()), rules);
        }
        return out;
    }

    /** JobManager 与控制器共享的默认值。 */
    static final class JobDefaults {
        static final String DELIM = " | ";
        static final String TRAILER = "|||||";
        private JobDefaults() {}
    }
}
