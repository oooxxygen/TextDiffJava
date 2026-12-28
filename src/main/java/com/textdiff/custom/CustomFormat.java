package com.textdiff.custom;

import com.textdiff.engine.JoinConfig;
import com.textdiff.engine.Rules;
import com.textdiff.store.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 自定义格式对比的用户配置：段的起止匹配式 + 主键提取式 + 可选关联文本补充配置。
 *
 * 三个均为正则（对单行 find 匹配，可自行加 ^ 锚定行首）：
 *  - startPattern 段起始（如 MT950 报文 {@code ^\{1:}）；
 *  - endPattern 段结束（如 {@code ^-}}，含该行；留空 = 到下一段起始前）；
 *  - keyPattern 主键提取（取捕获组 1，如 {@code :20:(\S+)}）；
 *  - sceneSort 段内场次块排序配置（可空 = 不排序），语法见 {@link SceneSorter}：
 *    行区间 {@code 行号,起~止}（如 {@code 1,21~36}，起止分隔符 ~ 或 - 均可）
 *    或正则 {@code /正则/}，多组条件用 {@code ;} 分隔。
 *  - join 关联文本补充取数（null = 不关联；自定义格式对比模式，键用段内正则提取）；
 *  - confName 命名配置（保存/载入时的配置名称，可空）。
 * 配置以 JSON 存于作业 configLine，跨重启可解析。
 */
public record CustomFormat(String startPattern, String endPattern, String keyPattern, String sceneSort,
                           JoinConfig join, String confName) {

    /** 兼容构造：无场次排序配置（= 段内不重排）。 */
    public CustomFormat(String startPattern, String endPattern, String keyPattern) {
        this(startPattern, endPattern, keyPattern, "", null, "");
    }

    public CustomFormat {
        if (startPattern == null || startPattern.isBlank()) {
            throw new IllegalArgumentException("段起始匹配式不能为空");
        }
        sceneSort = sceneSort == null ? "" : sceneSort.strip();
        confName = confName == null ? "" : confName.strip();
    }

    public static CustomFormat of(String start, String end, String key) {
        return of(start, end, key, null, null, null);
    }

    /** 带场次排序配置的构造（sceneSort 空白 = 不排序）；各模式即时校验，非法抛 IAE。 */
    public static CustomFormat of(String start, String end, String key, String sceneSort) {
        return of(start, end, key, sceneSort, null, null);
    }

    /** 带关联配置与配置名称的构造；各模式即时校验，非法抛 IAE。 */
    public static CustomFormat of(String start, String end, String key, String sceneSort,
                                  JoinConfig join, String confName) {
        CustomFormat f = new CustomFormat(start == null ? "" : start.strip(),
                end == null || end.isBlank() ? "" : end.strip(),
                key == null || key.isBlank() ? "" : key.strip(),
                sceneSort == null || sceneSort.isBlank() ? "" : sceneSort.strip(),
                join, confName);
        f.compiledStart();
        f.compiledEnd();
        f.compiledKey();
        f.compiledSceneSort();
        if (join != null) {
            if (!join.custom()) {
                throw new IllegalArgumentException("自定义格式对比的关联配置必须为自定义模式");
            }
            if (!join.keyPattern().isEmpty()) compileOrThrow(join.keyPattern(), "关联键提取式");
            if (!join.scene61KeyPattern().isEmpty()) compileOrThrow(join.scene61KeyPattern(), "61 场次关联键提取式");
        }
        return f;
    }

    /** configLine 编解码（JSON，键 start/end/key/scene_sort + 可选 join_* 与 conf）。 */
    public String toConfigLine() {
        return toConfigLine(null, null);
    }

    /** 带 A/B 来源命名的 configLine：值非空且非默认侧名才写入（供批次总结/监测表头沿用启动时命名）。 */
    public String toConfigLine(String srca, String srcb) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("start", startPattern);
        m.put("end", endPattern == null ? "" : endPattern);
        m.put("key", keyPattern == null ? "" : keyPattern);
        if (sceneSort != null && !sceneSort.isBlank()) m.put("scene_sort", sceneSort);
        CustomFormatPayloads.appendJoinJson(m, join);
        if (confName != null && !confName.isBlank()) m.put("conf", confName);
        if (srca != null && !srca.isBlank() && !srca.strip().equals("A")) m.put("srca", srca.strip());
        if (srcb != null && !srcb.isBlank() && !srcb.strip().equals("B")) m.put("srcb", srcb.strip());
        return Json.write(m);
    }

    public static CustomFormat fromConfigLine(String line) {
        if (line == null || line.isBlank()) return null;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = Json.read(line, Map.class);
            JoinConfig join = CustomFormatPayloads.joinFromBody(m, false);
            return CustomFormat.of(str(m, "start"), str(m, "end"), str(m, "key"), str(m, "scene_sort"),
                    join, str(m, "conf"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : v.toString();
    }

    public Pattern compiledStart() {
        return compileOrThrow(startPattern, "段起始匹配式");
    }

    /** 段结束式可空（空 = 段到下一段起始行之前）。 */
    public Pattern compiledEnd() {
        return endPattern == null || endPattern.isBlank() ? null : compileOrThrow(endPattern, "段结束匹配式");
    }

    /** 主键式可空（空 = 不提主键，按段全文精确多重集匹配）。 */
    public Pattern compiledKey() {
        return keyPattern == null || keyPattern.isBlank() ? null : compileOrThrow(keyPattern, "主键提取式");
    }

    /** 场次排序配置可空（空 = 段内不重排）；非空时编译校验，非法抛 IAE。 */
    public SceneSorter.Spec compiledSceneSort() {
        return sceneSort == null || sceneSort.isBlank() ? null : SceneSorter.compile(sceneSort);
    }

    private static Pattern compileOrThrow(String expr, String what) {
        try {
            return Pattern.compile(expr);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(what + "正则无效：" + e.getDescription());
        }
    }
}
