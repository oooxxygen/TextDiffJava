package com.textdiff.custom;

import com.textdiff.engine.JoinConfig;
import com.textdiff.engine.Rules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义格式 / 普通文本比对的关联配置提交/回显/序列化公共 helper（CustomCompareController、
 * TextLineCompareController 与 JobController 共用）。
 */
public final class CustomFormatPayloads {
    private CustomFormatPayloads() {}

    /** 三类模块共用的 9 个外联文件与取数键（普通文本比对的关联配置只含这 9 个键）。 */
    public static final List<String> COMMON_JOIN_KEYS = List.of(
            "join_file_pattern", "join_fetch_seq", "join_target_key_seq", "join_dir_a", "join_dir_b",
            "join_label", "join_delimiter", "join_encoding", "join_trailer_prefix");

    /** 自定义格式对比关联配置在请求体/摘要中的扁平 snake_case 键（11 个 = 共用 9 + 两个提取式）。 */
    public static final List<String> JOIN_BODY_KEYS = List.of(
            "join_key_pattern", "join_scene61_key_pattern",
            "join_file_pattern", "join_fetch_seq", "join_target_key_seq", "join_dir_a", "join_dir_b",
            "join_label", "join_delimiter", "join_encoding", "join_trailer_prefix");

    /** 自定义模式关联解析（2 参兼容入口）。 */
    public static JoinConfig joinFromBody(Map<String, Object> body, boolean joinKeysPresent) {
        return joinFromBody(body, joinKeysPresent, true, null);
    }

    /** 非自定义模式（普通文本对比等）关联解析：仅读取 COMMON_JOIN_KEYS，不取提取式。 */
    public static JoinConfig joinCommonFromBody(Map<String, Object> body, boolean joinKeysPresent) {
        return joinFromBody(body, joinKeysPresent, false, null);
    }

    /** 标准结构化关联解析：可带 join_key_seq（源关联键栏位，空 = 默认主键）。 */
    public static JoinConfig joinStandardFromBody(Map<String, Object> body, boolean joinKeysPresent) {
        return joinFromBody(body, joinKeysPresent, false, str(body != null ? body.get("join_key_seq") : null));
    }

    private static JoinConfig joinFromBody(Map<String, Object> body, boolean joinKeysPresent,
                                           boolean custom, String keySeq) {
        Map<String, Object> b = body == null ? Map.of() : body;
        List<String> keys = custom ? JOIN_BODY_KEYS : COMMON_JOIN_KEYS;
        boolean present = joinKeysPresent || keys.stream().anyMatch(b::containsKey)
                || (keySeq != null && !keySeq.isBlank());
        if (!present) return null;

        String kp = custom ? str(b.get("join_key_pattern")) : "";
        String k61 = custom ? str(b.get("join_scene61_key_pattern")) : "";
        String target = str(b.get("join_target_key_seq"));
        String fetch = str(b.get("join_fetch_seq"));
        String filePat = str(b.get("join_file_pattern"));
        String dirA = str(b.get("join_dir_a"));
        String dirB = str(b.get("join_dir_b"));
        String label = str(b.get("join_label"));
        String delim = raw(b.get("join_delimiter"));
        String enc = str(b.get("join_encoding"));
        String trailer = str(b.get("join_trailer_prefix"));
        boolean allEmpty = kp.isBlank() && k61.isBlank() && target.isBlank() && fetch.isBlank()
                && filePat.isBlank() && dirA.isBlank() && dirB.isBlank() && label.isBlank()
                && (delim == null || delim.isBlank()) && enc.isBlank() && trailer.isBlank()
                && (keySeq == null || keySeq.isBlank());
        if (allEmpty) return null;

        List<Integer> targetCols = parseSeq(target);
        List<Integer> fetchCols = parseSeq(fetch);
        if (custom) {
            return JoinConfig.custom(kp, k61, targetCols, fetchCols, dirA, dirB, filePat,
                    label, delim, enc, trailer);
        }
        List<Integer> kCols = keySeq == null || keySeq.isBlank() ? List.of() : parseSeq(keySeq);
        return JoinConfig.standard(kCols, targetCols, fetchCols, dirA, dirB, filePat,
                label, delim, enc, trailer);
    }

    /** 关联配置回显（summary / 命名配置视图 join echo；join=null 时 join_enabled=false 其余 null）。 */
    public static Map<String, Object> joinEcho(JoinConfig join) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("join_enabled", join != null && join.enabled());
        m.put("join_key_pattern", join != null ? join.keyPattern() : null);
        m.put("join_scene61_key_pattern", join != null ? join.scene61KeyPattern() : null);
        m.put("join_file_pattern", join != null ? join.filePattern() : null);
        m.put("join_fetch_seq", join != null ? JoinConfig.seq1based(join.fetchColumns()) : null);
        m.put("join_target_key_seq", join != null ? JoinConfig.seq1based(join.targetKeyColumns()) : null);
        m.put("join_dir_a", join != null ? join.dirA() : null);
        m.put("join_dir_b", join != null ? join.dirB() : null);
        m.put("join_label", join != null ? join.label() : null);
        m.put("join_delimiter", join != null ? join.delimiter() : null);
        m.put("join_encoding", join != null ? join.encoding() : null);
        m.put("join_trailer_prefix", join != null ? join.trailerPrefix() : null);
        return m;
    }

    /** 把 join 写入扁平 configLine JSON map（先清全部 join_* 键；join=null 只清不写）。 */
    public static void appendJoinJson(Map<String, Object> m, JoinConfig join) {
        for (String k : JOIN_BODY_KEYS) m.remove(k);
        if (join == null || !join.enabled()) return;
        if (join.custom() && !join.keyPattern().isEmpty()) m.put("join_key_pattern", join.keyPattern());
        if (join.custom() && !join.scene61KeyPattern().isEmpty()) {
            m.put("join_scene61_key_pattern", join.scene61KeyPattern());
        }
        if (!join.filePattern().isEmpty()) m.put("join_file_pattern", join.filePattern());
        m.put("join_fetch_seq", JoinConfig.seq1based(join.fetchColumns()));
        if (!join.targetKeyColumns().isEmpty()) {
            m.put("join_target_key_seq", JoinConfig.seq1based(join.targetKeyColumns()));
        }
        if (!join.dirA().isEmpty()) m.put("join_dir_a", join.dirA());
        if (!join.dirB().isEmpty()) m.put("join_dir_b", join.dirB());
        if (!join.label().isEmpty()) m.put("join_label", join.label());
        if (!join.delimiter().isEmpty()) m.put("join_delimiter", join.delimiter());
        if (!join.encoding().isEmpty()) m.put("join_encoding", join.encoding());
        if (!join.trailerPrefix().isEmpty()) m.put("join_trailer_prefix", join.trailerPrefix());
    }

    public static List<Integer> parseSeq(String s) {
        if (s == null || s.isBlank()) return List.of();
        return Rules.parseSeq(s.strip());
    }

    public static String raw(Object o) {
        return o == null ? null : o.toString();
    }

    public static String str(Object o) {
        return o == null ? "" : o.toString().strip();
    }
}
