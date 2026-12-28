package com.textdiff.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 对比规则：解析既有 .txt 配置格式，并提供运行期规则引擎。对等 Python rules.py。
 *
 * 文本格式（以 ':' 分割，序列以 '/' 分割，1-based）：
 *   NICK:GLOB:KEYSEQ=3/4/5:OMITSEQ=1/2:IGNORESEQ=..:DELIM=..:ENCA=..:...:REPLACE=&lt;b64&gt;
 * OMITSEQ 令牌支持两种形态：纯数字 = 整列跳过（1-based 列号）；「数字-子编号」（如 107-1B）=
 * CTIS 动态栏位父栏位 107 的 1B 子字段跳过（不比对、不进 diff、不注册虚拟子列），可与数字混用。
 */
public final class Rules {
    private Rules() {}

    /** 组合主键内部连接符（unit separator 0x1F，数据中几乎不可能出现）。对等 Python rules.KEY_SEP。 */
    public static final String KEY_SEP = String.valueOf((char) 0x1F);

    private static final String[] EXT_KEYS = {
            "KEYSEQ", "OMITSEQ", "IGNORESEQ", "DELIM", "ENCA", "ENCB",
            "SRCA", "SRCB", "TRAILER", "REPLACE", "COLS", "MTIME", "PRISEQ", "ADDMOD",
            "JOINKEY", "JOINKEYPAT", "JOINKEYPAT61", "JOINCOL", "JOINFETCH", "JOINFILE",
            "JOINLABEL", "JOINDELIM", "JOINENC", "JOINTRAILER", "JOINDIRA", "JOINDIRB", "TRIMSPACE"
    };
    private static final Pattern TOKEN_SPLIT =
            Pattern.compile(":(?=(?:" + String.join("|", EXT_KEYS) + ")=)");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** "3/4/5" -> [2,3,4]（1-based 转 0-based，去重排序）。 */
    public static List<Integer> parseSeq(String seq) {
        TreeSet<Integer> out = new TreeSet<>();
        for (String tok : seq.split("/")) {
            tok = tok.strip();
            if (tok.isEmpty()) continue;
            int n = Integer.parseInt(tok);
            if (n < 1) throw new IllegalArgumentException("列序号必须 >= 1: " + tok);
            out.add(n - 1);
        }
        return new ArrayList<>(out);
    }

    /** "2,5" -> [1,4]（1-based 转 0-based，保持配置顺序、去重）。增量过滤栏位 ADDMOD=。 */
    public static List<Integer> parseAddmod(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("ADDMOD 不能为空: " + value);
        List<Integer> out = new ArrayList<>();
        for (String tok : value.split(",")) {
            tok = tok.strip();
            if (tok.isEmpty()) continue;
            int n = Integer.parseInt(tok);
            if (n < 1) throw new IllegalArgumentException("ADDMOD 栏位号必须 >= 1: " + tok);
            if (!out.contains(n - 1)) out.add(n - 1);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("ADDMOD 不能为空: " + value);
        return out;
    }

    /** [1,4] -> "2,5"（0-based 转 1-based 逗号串）。 */
    public static String addmod1based(List<Integer> fields) {
        List<String> out = new ArrayList<>();
        for (int f : fields) out.add(String.valueOf(f + 1));
        return String.join(",", out);
    }

    /** OMITSEQ 逐令牌分流：纯数字走 parseSeq（整列跳过）；「数字-子编号」入 omitSubLabels（忽略大小写匹配）；其余报错。 */
    private static void parseOmitSeq(String value, CompareConfig cfg) {
        List<String> numeric = new ArrayList<>();
        for (String tok : value.split("/")) {
            tok = tok.strip();
            if (tok.isEmpty()) continue;
            if (tok.matches("\\d+")) {
                numeric.add(tok);
            } else if (tok.matches("\\d+-[0-9A-Za-z]+")) {
                cfg.omitSubLabels.add(tok);
            } else {
                throw new IllegalArgumentException("无法识别的跳过栏位: " + tok);
            }
        }
        if (!numeric.isEmpty()) {
            List<Integer> cols = parseSeq(String.join("/", numeric));
            for (int c : cols) if (!cfg.omitColumns.contains(c)) cfg.omitColumns.add(c);
        }
    }

    /** 解析单行配置为 CompareConfig（兼容最小基线与扩展全字段两种文本）。 */
    public static CompareConfig parseLegacy(String text, String delimiter, String trailerPrefix) {
        text = text.strip();
        if (text.startsWith("=>")) text = text.substring(2).strip();

        // 先剥尾部 [] 条件对比段（组内含 @ 区别于 glob 字符类 []），再按既有令牌语法解析基线行
        CondSplit cond = splitCondSegments(text);
        text = cond.base();

        String[] pieces = TOKEN_SPLIT.split(text, -1);
        String[] head = pieces[0].split(":", -1);
        if (head.length < 2) throw new IllegalArgumentException("配置至少需包含 昵称:通配名: " + text);

        CompareConfig cfg = new CompareConfig();
        // 关联文本补充取数令牌原始值（循环后统一按模式组装并校验）
        String jKey = null, jKeyPat = null, jKeyPat61 = null, jCol = null, jFetch = null,
                jFile = null, jLabel = null, jDelim = null, jEnc = null, jTrailer = null,
                jDirA = null, jDirB = null;
        boolean anyJoin = false;
        cfg.delimiter = delimiter;
        cfg.trailerPrefix = trailerPrefix;
        cfg.nickname = head[0].strip();
        cfg.fileGlob = head[1].strip();

        for (int i = 1; i < pieces.length; i++) {
            String token = pieces[i];
            int eq = token.indexOf('=');
            if (eq < 0) continue;
            String key = token.substring(0, eq).strip().toUpperCase();
            String value = token.substring(eq + 1);
            switch (key) {
                case "KEYSEQ" -> cfg.keyColumns = parseSeq(value.strip());
                case "OMITSEQ" -> parseOmitSeq(value.strip(), cfg);
                case "IGNORESEQ" -> cfg.ignoreColumns = parseSeq(value.strip());
                case "DELIM" -> { if (!value.isEmpty()) cfg.delimiter = value; } // 保留内部空格，不 strip
                case "ENCA" -> cfg.encodingA = blankTo(value.strip(), "auto");
                case "ENCB" -> cfg.encodingB = blankTo(value.strip(), "auto");
                case "SRCA" -> cfg.sourceA = blankTo(value.strip(), "A");
                case "SRCB" -> cfg.sourceB = blankTo(value.strip(), "B");
                case "TRAILER" -> { if (!value.strip().isEmpty()) cfg.trailerPrefix = value.strip(); }
                case "REPLACE" -> cfg.replaceRules = decodeReplace(value.strip());
                case "COLS" -> cfg.columnNames = decodeStringList(value.strip());
                case "PRISEQ" -> {
                    int n = Integer.parseInt(value.strip());
                    if (n < 1 || n > 5) throw new IllegalArgumentException("PRISEQ 取值 1~5: " + value);
                    cfg.priSeq = n;
                    cfg.priSeqSet = true;
                }
                case "ADDMOD" -> cfg.incrFields = parseAddmod(value.strip());
                case "TRIMSPACE" -> cfg.trimSpace = "1".equals(value.strip()) || "true".equalsIgnoreCase(value.strip());
                case "JOINDIRA" -> { jDirA = decodeFirst(value.strip()); anyJoin = true; }
                case "JOINDIRB" -> { jDirB = decodeFirst(value.strip()); anyJoin = true; }
                case "JOINKEY" -> { jKey = value.strip(); anyJoin = true; }
                case "JOINKEYPAT" -> { jKeyPat = value.strip(); anyJoin = true; }
                case "JOINKEYPAT61" -> { jKeyPat61 = value.strip(); anyJoin = true; }
                case "JOINCOL" -> { jCol = value.strip(); anyJoin = true; }
                case "JOINFETCH" -> { jFetch = value.strip(); anyJoin = true; }
                case "JOINFILE" -> { jFile = value.strip(); anyJoin = true; }
                case "JOINLABEL" -> { jLabel = value.strip(); anyJoin = true; }
                case "JOINDELIM" -> { jDelim = value.strip(); anyJoin = true; }
                case "JOINENC" -> { jEnc = value.strip(); anyJoin = true; }
                case "JOINTRAILER" -> { jTrailer = value.strip(); anyJoin = true; }
                default -> { /* MTIME 等忽略 */ }
            }
        }
        if (anyJoin) {
            if (jKeyPat != null || jKeyPat61 != null) {
                if (jKey != null && !jKey.isEmpty()) {
                    throw new IllegalArgumentException("关联配置不支持同时配置 JOINKEY 与 JOINKEYPAT/JOINKEYPAT61");
                }
                cfg.join = JoinConfig.custom(decodeFirst(jKeyPat), decodeFirst(jKeyPat61),
                        parseSeqOrEmpty(jCol), parseSeqOrEmpty(jFetch), jDirA == null ? "" : jDirA,
                        jDirB == null ? "" : jDirB, decodeFirst(jFile), decodeFirst(jLabel),
                        decodeFirst(jDelim), jEnc == null ? "" : jEnc, decodeFirst(jTrailer));
            } else {
                cfg.join = JoinConfig.standard(parseSeqOrEmpty(jKey), parseSeqOrEmpty(jCol),
                        parseSeqOrEmpty(jFetch), jDirA == null ? "" : jDirA, jDirB == null ? "" : jDirB,
                        decodeFirst(jFile), decodeFirst(jLabel), decodeFirst(jDelim),
                        jEnc == null ? "" : jEnc, decodeFirst(jTrailer));
            }
        }
        for (String seg : cond.groups()) cfg.condGroups.add(parseCondGroup(seg));
        if (cfg.condGroups.size() > COND_GROUP_CAP) {
            throw new IllegalArgumentException("条件对比组数量超上限 " + COND_GROUP_CAP + ": " + cfg.condGroups.size());
        }
        return cfg;
    }

    /** 条件对比组数软上限（每桶独立 KeyIndex，过多组放大内存/对比开销）。 */
    public static final int COND_GROUP_CAP = 20;

    /** 条件组内子规则数软上限（组内顺序首中路由；过深组放大逐行求值开销）。 */
    public static final int COND_SUBRULE_CAP = 20;

    /** 组内子规则分隔符（条件值不支持 '|'，见 parseCondGroup 校验）。 */
    private static final String SUBRULE_SEP = "||";

    private record CondSplit(String base, List<String> groups) {}

    /**
     * 剥离顶层 {@code [组名@条件:覆盖令牌;…]} 条件段：括号深度计数定位成对顶层组（组值可含
     * 平衡的方括号，如正则字符类 {@code [0-9]}）；成对括号组内容含 @ 才视为条件段，其余
     * （glob 字符类、未闭合括号）原样保留进基线行。
     */
    private static CondSplit splitCondSegments(String text) {
        List<String> groups = new ArrayList<>();
        StringBuilder base = new StringBuilder(text.length());
        int depth = 0, start = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '[') {
                if (depth == 0) start = i;
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth < 0) { // 基线中的孤立 ']'（如 glob a]b）按字面量保留
                    depth = 0;
                    start = -1;
                    base.append(c);
                    continue;
                }
                if (depth == 0 && start >= 0) {
                    String seg = text.substring(start + 1, i);
                    if (seg.indexOf('@') >= 0) {
                        groups.add(seg);
                    } else {
                        base.append(text, start, i + 1);
                    }
                    start = -1;
                    continue;
                }
            }
            if (depth == 0) base.append(c);
        }
        if (depth > 0 && start >= 0) base.append(text, start, text.length()); // 未闭合 '[' 原样保留
        return new CondSplit(base.toString(), groups);
    }

    /** 覆盖段起点：组内「条件:覆盖令牌」的切分锚（KEYSEQ/KEY/OMITSEQ/IGNORESEQ 首现处，正则体内冒号不受影响）。 */
    private static final Pattern COND_OVERRIDE_ANCHOR =
            Pattern.compile(":(KEYSEQ|KEY|OMITSEQ|IGNORESEQ)=");

    /**
     * 解析单条件段：{@code 组名@条件1,条件2:KEY=..;OMITSEQ=..;IGNORESEQ=..}，组内可用
     * {@code ||} 分隔多条「条件 → 覆盖」子规则（顺序首中生效）。
     */
    private static CondGroup parseCondGroup(String seg) {
        int at = seg.indexOf('@');
        if (at < 0) {
            throw new IllegalArgumentException("条件段缺少 @（应为 组名@条件:覆盖令牌）: [" + seg + "]");
        }
        String name = seg.substring(0, at).strip();
        String rest = seg.substring(at + 1);
        String[] parts = rest.split("\\|\\|", -1); // 保留空段以报错
        if (parts.length > COND_SUBRULE_CAP) {
            throw new IllegalArgumentException(
                    "条件组子规则数量超上限 " + COND_SUBRULE_CAP + ": " + parts.length + "（[" + seg + "]）");
        }
        List<CondGroup.SubRule> subs = new ArrayList<>();
        for (String part : parts) {
            if (part.indexOf('|') >= 0) {
                throw new IllegalArgumentException("条件值不支持 | 字符（|| 为组内子规则分隔符）: [" + seg + "]");
            }
            subs.add(parseSubRule(part, seg));
        }
        return new CondGroup(name, List.copyOf(subs));
    }

    /** 解析单条子规则：{@code 条件1,条件2:KEY=..;OMITSEQ=..;IGNORESEQ=..}。 */
    private static CondGroup.SubRule parseSubRule(String part, String seg) {
        java.util.regex.Matcher m = COND_OVERRIDE_ANCHOR.matcher(part);
        if (!m.find()) {
            throw new IllegalArgumentException(
                    "条件段子规则缺少覆盖令牌（应为 条件:KEY=..或:OMITSEQ=..或:IGNORESEQ=..）: [" + seg + "]");
        }
        String condPart = part.substring(0, m.start());
        String overridePart = part.substring(m.start() + 1); // 越过 ':'——首个覆盖令牌带键名（KEY=..）
        List<CondPredicate> preds = parseCondPredicates(condPart, seg);
        if (preds.isEmpty()) {
            throw new IllegalArgumentException("条件段子规则无条件谓词: [" + seg + "]");
        }
        List<Integer> key = null, omit = null, ign = null;
        for (String tok : overridePart.split(";")) {
            tok = tok.strip();
            if (tok.isEmpty()) continue;
            int eq = tok.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("条件组覆盖令牌格式错误（应为 KEY=..）: " + tok);
            }
            String k = tok.substring(0, eq).strip().toUpperCase();
            String v = tok.substring(eq + 1).strip();
            try {
                switch (k) {
                    case "KEYSEQ", "KEY" -> key = parseSeq(v);
                    case "OMITSEQ" -> omit = parseSeq(v); // 组内仅数字列；CTIS 子字段标签不支持
                    case "IGNORESEQ" -> ign = parseSeq(v);
                    default -> throw new IllegalArgumentException(
                            "条件组内不允许令牌: " + k + "（仅 KEY/KEYSEQ/OMITSEQ/IGNORESEQ）");
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("条件组令牌值非法（组内不支持 CTIS 子字段标签）: " + tok);
            }
        }
        return new CondGroup.SubRule(List.copyOf(preds), key, omit, ign);
    }

    /**
     * 条件文本 → 谓词列表。',' 既是谓词分隔符又是算子值的多值分隔符：切分后不可独立解析为谓词的
     * 片段（如 {@code 5<3,8} 的 {@code 8}、{@code 5=1,2} 的 {@code 2}）并入前一谓词作多值；
     * 可独立解析的片段（如 {@code 7=A*}）保持独立谓词。空片段跳过（与既有语义一致）。
     */
    private static List<CondPredicate> parseCondPredicates(String condPart, String seg) {
        List<String> raws = new ArrayList<>();
        for (String frag : condPart.split(",", -1)) {
            String tok = frag.strip();
            if (tok.isEmpty()) continue;
            if (!raws.isEmpty() && !CondPredicate.isPredicate(tok)) {
                raws.set(raws.size() - 1, raws.get(raws.size() - 1) + "," + tok);
            } else {
                raws.add(tok);
            }
        }
        List<CondPredicate> preds = new ArrayList<>();
        for (String raw : raws) {
            try {
                preds.add(CondPredicate.parse(raw));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("条件段 [" + seg + "] " + e.getMessage());
            }
        }
        return preds;
    }

    /**
     * 条件组 → 配置行 {@code [组名@条件:覆盖令牌;…||条件:覆盖令牌;…]} 段（parseLegacy 往返无损；
     * 单子规则输出与旧格式逐字符一致）。
     */
    public static String condGroupText(CondGroup g) {
        StringBuilder sb = new StringBuilder("[");
        sb.append(g.name() == null ? "" : g.name()).append('@');
        List<String> subs = new ArrayList<>();
        for (CondGroup.SubRule s : g.subRules()) {
            List<String> preds = new ArrayList<>();
            for (CondPredicate p : s.predicates()) preds.add(p.toText());
            StringBuilder sub = new StringBuilder(String.join(",", preds)).append(':');
            List<String> ovr = new ArrayList<>();
            if (s.keyColumns() != null) ovr.add("KEY=" + seq1based(s.keyColumns()));
            if (s.omitColumns() != null) ovr.add("OMITSEQ=" + seq1based(s.omitColumns()));
            if (s.ignoreColumns() != null) ovr.add("IGNORESEQ=" + seq1based(s.ignoreColumns()));
            sub.append(String.join(";", ovr));
            subs.add(sub.toString());
        }
        sb.append(String.join(SUBRULE_SEP, subs)).append(']');
        return sb.toString();
    }

    /** CompareConfig -> 文本行（1-based 序列）。full=true 追加扩展全字段。 */
    public static String toLegacyLine(CompareConfig cfg, boolean full) {
        List<String> parts = new ArrayList<>();
        parts.add(cfg.nickname == null ? "" : cfg.nickname);
        parts.add(cfg.fileGlob == null || cfg.fileGlob.isEmpty() ? "*" : cfg.fileGlob);
        if (!cfg.keyColumns.isEmpty()) parts.add("KEYSEQ=" + seq1based(cfg.keyColumns));
        if (!cfg.omitColumns.isEmpty() || !cfg.omitSubLabels.isEmpty()) {
            // OMITSEQ= 数字列在前，复合令牌（107-1B 子字段跳过）按加入顺序随后，parse→toLegacy 往返不丢失
            List<String> omitToks = new ArrayList<>();
            if (!cfg.omitColumns.isEmpty()) omitToks.add(seq1based(cfg.omitColumns));
            omitToks.addAll(cfg.omitSubLabels);
            parts.add("OMITSEQ=" + String.join("/", omitToks));
        }
        if (!cfg.ignoreColumns.isEmpty()) parts.add("IGNORESEQ=" + seq1based(cfg.ignoreColumns));
        if (full) {
            parts.add("DELIM=" + (cfg.delimiter == null ? "" : cfg.delimiter));
            parts.add("ENCA=" + blankTo(cfg.encodingA, "auto"));
            parts.add("ENCB=" + blankTo(cfg.encodingB, "auto"));
            parts.add("SRCA=" + blankTo(cfg.sourceA, "A"));
            parts.add("SRCB=" + blankTo(cfg.sourceB, "B"));
            parts.add("TRAILER=" + (cfg.trailerPrefix == null ? "" : cfg.trailerPrefix));
            if (!cfg.replaceRules.isEmpty()) parts.add("REPLACE=" + encodeReplace(cfg.replaceRules));
            if (!cfg.columnNames.isEmpty()) parts.add("COLS=" + encodeStringList(cfg.columnNames));
            if (cfg.priSeqSet) parts.add("PRISEQ=" + cfg.priSeq); // 仅显式配置写回（缺省 5 不落行）
            if (!cfg.incrFields.isEmpty()) parts.add("ADDMOD=" + addmod1based(cfg.incrFields));
            if (cfg.trimSpace) parts.add("TRIMSPACE=1");
            JoinConfig j = cfg.join;
            if (j != null && j.enabled()) {
                if (!j.custom()) {
                    if (!j.keyColumns().isEmpty()) parts.add("JOINKEY=" + seq1based(j.keyColumns()));
                } else {
                    if (!j.keyPattern().isEmpty()) parts.add("JOINKEYPAT=" + encodeFirst(j.keyPattern()));
                    if (!j.scene61KeyPattern().isEmpty()) {
                        parts.add("JOINKEYPAT61=" + encodeFirst(j.scene61KeyPattern()));
                    }
                }
                if (!j.dirA().isEmpty()) parts.add("JOINDIRA=" + encodeFirst(j.dirA()));
                if (!j.dirB().isEmpty()) parts.add("JOINDIRB=" + encodeFirst(j.dirB()));
                if (!j.targetKeyColumns().isEmpty()) parts.add("JOINCOL=" + seq1based(j.targetKeyColumns()));
                if (!j.fetchColumns().isEmpty()) parts.add("JOINFETCH=" + seq1based(j.fetchColumns()));
                if (!j.filePattern().isEmpty()) parts.add("JOINFILE=" + encodeFirst(j.filePattern()));
                if (!j.label().isEmpty()) parts.add("JOINLABEL=" + encodeFirst(j.label()));
                if (!j.delimiter().isEmpty()) parts.add("JOINDELIM=" + encodeFirst(j.delimiter()));
                if (!j.encoding().isEmpty()) parts.add("JOINENC=" + j.encoding());
                if (!j.trailerPrefix().isEmpty()) parts.add("JOINTRAILER=" + encodeFirst(j.trailerPrefix()));
            }
        }
        String line = String.join(":", parts);
        // 条件对比段随规则身份回写（不受 full 开关裁剪，配置行往返无损）
        if (cfg.condGroups != null && !cfg.condGroups.isEmpty()) {
            StringBuilder sb = new StringBuilder(line);
            for (CondGroup g : cfg.condGroups) sb.append(condGroupText(g));
            line = sb.toString();
        }
        return line;
    }

    public static CompareConfig parseConfigFile(Path path, String delimiter, String trailerPrefix)
            throws java.io.IOException {
        for (String line : Files.readAllLines(path)) {
            line = line.strip();
            if (!line.isEmpty() && !line.startsWith("#")) {
                return parseLegacy(line, delimiter, trailerPrefix);
            }
        }
        throw new IllegalArgumentException("配置文件为空: " + path);
    }

    // ---- REPLACE base64(JSON) 编解码 ----

    /** 列名列表 base64(JSON) 编解码（COLS= 令牌）。 */
    public static String encodeStringList(List<String> list) {
        try {
            return Base64.getEncoder().encodeToString(MAPPER.writeValueAsBytes(list));
        } catch (Exception e) {
            return "";
        }
    }

    public static List<String> decodeStringList(String token) {
        if (token == null || token.isEmpty()) return new ArrayList<>();
        try {
            JsonNode root = MAPPER.readTree(Base64.getDecoder().decode(token));
            List<String> out = new ArrayList<>();
            root.forEach(n -> out.add(n.asText()));
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    static String encodeReplace(Map<Integer, List<String[]>> rr) {
        ObjectNode obj = MAPPER.createObjectNode();
        for (Map.Entry<Integer, List<String[]>> e : rr.entrySet()) {
            ArrayNode arr = MAPPER.createArrayNode();
            for (String[] pair : e.getValue()) {
                ArrayNode p = MAPPER.createArrayNode();
                p.add(pair[0]);
                p.add(pair[1]);
                arr.add(p);
            }
            obj.set(String.valueOf(e.getKey()), arr);
        }
        try {
            byte[] raw = MAPPER.writeValueAsBytes(obj);
            return Base64.getEncoder().encodeToString(raw);
        } catch (Exception e) {
            return "";
        }
    }

    static Map<Integer, List<String[]>> decodeReplace(String token) {
        Map<Integer, List<String[]>> out = new LinkedHashMap<>();
        if (token == null || token.isEmpty()) return out;
        try {
            byte[] raw = Base64.getDecoder().decode(token);
            JsonNode root = MAPPER.readTree(raw);
            root.fields().forEachRemaining(e -> {
                int col = Integer.parseInt(e.getKey());
                List<String[]> rules = new ArrayList<>();
                for (JsonNode pair : e.getValue()) {
                    rules.add(new String[]{pair.get(0).asText(), pair.get(1).asText()});
                }
                out.put(col, rules);
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
        return out;
    }

    private static String seq1based(List<Integer> cols) {
        return cols.stream().map(c -> String.valueOf(c + 1)).collect(Collectors.joining("/"));
    }

    /** 空串 → 空列表；否则 parseSeq（1-based → 0-based）。 */
    private static List<Integer> parseSeqOrEmpty(String seq) {
        if (seq == null || seq.isBlank()) return List.of();
        return parseSeq(seq);
    }

    /** 单元素字符串列表 base64(JSON) 编码（JOIN* 文本令牌，规避 ':' 与空格）。 */
    public static String encodeFirst(String s) {
        return encodeStringList(List.of(s == null ? "" : s));
    }

    /** 单元素字符串列表 base64(JSON) 解码（空/坏值 → 空串）。 */
    public static String decodeFirst(String token) {
        if (token == null || token.isEmpty()) return "";
        List<String> list = decodeStringList(token);
        return list.isEmpty() ? "" : list.get(0);
    }

    private static String blankTo(String v, String def) {
        return (v == null || v.isEmpty()) ? def : v;
    }

    // ---- 运行期引擎 ----

    public record Compiled(Pattern pattern, String repl) {}

    /** 预编译规则，供 comparator 高频调用。 */
    public static final class RuleEngine {
        public final List<Integer> keyColumns;
        public final Set<Integer> skip;
        private final Map<Integer, List<Compiled>> compiled = new HashMap<>();

        public RuleEngine(CompareConfig config) {
            this.keyColumns = new ArrayList<>(config.keyColumns);
            this.skip = config.skipSet();
            for (Map.Entry<Integer, List<String[]>> e : config.replaceRules.entrySet()) {
                List<Compiled> list = new ArrayList<>();
                for (String[] pr : e.getValue()) {
                    list.add(new Compiled(Pattern.compile(pr[0]), pr[1]));
                }
                compiled.put(e.getKey(), list);
            }
        }

        /** 组合主键（用原值拼接）；列不足以取键时返回 null（malformed）。 */
        public String keyOf(String[] cols) {
            if (keyColumns.isEmpty()) return null;
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < keyColumns.size(); j++) {
                int i = keyColumns.get(j);
                if (i < 0 || i >= cols.length) return null;
                if (j > 0) sb.append(KEY_SEP);
                sb.append(cols[i]);
            }
            return sb.toString();
        }

        public String normalize(int colIdx, String value) {
            List<Compiled> rules = compiled.get(colIdx);
            if (rules == null) return value;
            for (Compiled c : rules) {
                value = c.pattern().matcher(value).replaceAll(c.repl());
            }
            return value;
        }

        public boolean isSkipped(int colIdx) {
            return skip.contains(colIdx);
        }
    }

    // ---- 文件配对（目录批量对比用） ----

    public static boolean matchGlob(String filename, String glob) {
        String name = Path.of(filename).getFileName().toString();
        return FileSystems.getDefault().getPathMatcher("glob:" + glob).matches(Path.of(name));
    }

    public static List<String> listMatching(Path directory, String glob) throws java.io.IOException {
        List<String> out = new ArrayList<>();
        try (var ds = Files.newDirectoryStream(directory)) {
            for (Path p : ds) {
                if (Files.isRegularFile(p) && matchGlob(p.getFileName().toString(), glob)) {
                    out.add(p.toAbsolutePath().toString());
                }
            }
        }
        out.sort(java.util.Comparator.comparing(s -> Path.of(s).getFileName().toString()));
        return out;
    }

    public static List<String[]> pairFiles(Path dirA, Path dirB, String glob) throws java.io.IOException {
        Map<String, String> a = new LinkedHashMap<>();
        for (String p : listMatching(dirA, glob)) a.put(Path.of(p).getFileName().toString(), p);
        Map<String, String> b = new LinkedHashMap<>();
        for (String p : listMatching(dirB, glob)) b.put(Path.of(p).getFileName().toString(), p);
        List<String> names = new ArrayList<>(a.keySet());
        names.retainAll(b.keySet());
        Collections.sort(names);
        List<String[]> pairs = new ArrayList<>();
        for (String n : names) pairs.add(new String[]{a.get(n), b.get(n)});
        return pairs;
    }
}
