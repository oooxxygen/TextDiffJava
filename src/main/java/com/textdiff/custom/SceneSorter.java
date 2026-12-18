package com.textdiff.custom;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 段内「场次块」重排：同一批次 A/B 两侧段内多个场次（如 MT950 的 {@code :61:} 块）
 * 先后顺序可能不同，先按排序键重排再对比，使等值场次可匹配。
 *
 * <p>标签行 = {@code ^:\d{2,}[A-Z]?:}（SWIFT 场次标签：纯数字如 {@code :61:}、{@code :20:}，
 * 或数字后带字母选项如 {@code :62F:}、{@code :28C:}、{@code :60F:}）。
 * 场次块 = 标签行 + 其后续非标签行（续行），直到下一标签行 / 段尾——任意标签行都结束当前块，
 * 故 {@code :62F:} 等结余场次自成一块，不会并入前一个 {@code :61:} 块。
 * 段首未进入任何块前的散行（如 MT950 的 {@code {4:} 行）与匹配段结束式的尾行（如 {@code -}}）
 * 固定在原端部不参与重排；若调用方未提供段结束式（两参 {@link #reorder(List, String)}），尾部散行随最后一块。
 *
 * <p>重排只在「标签相同的连续块」之间进行（如各 {@code :61:} 块之间），其他标签的块相对顺序不变；
 * 同一标签段内：无键块固定在原位，有键块在无键块之间的空位上按键升序稳定重排。
 *
 * <p>排序配置（sceneSort）语法，多组条件用 {@code ;} 分隔，各组键依次拼接比较：
 * <ul>
 * <li>行区间：{@code 行号,起~止}（如 {@code 1,21~36}）——取块内相对行（1-based）
 *     的第 起~止 字符（1-based 闭区间，越界截到行尾，整行越界 = 无键）；
 *     起止分隔符 {@code ~} 与 {@code -} 均可；行号、起、止均 ≥1 且 起≤止。</li>
 * <li>正则：{@code /正则/}（整串以 {@code /} 包裹，如 {@code /[0-9]{9}/}）——在块内各行
 *     顺序查找，首个命中取捕获组 1（无捕获组取整体命中）；未命中 = 无键。</li>
 * </ul>
 * 任一组条件取不到值 → 该块无键（不参与按键重排，固定原位）。
 */
public final class SceneSorter {
    private SceneSorter() {}

    /** 标签行：{@code :NN:} / {@code :NNN:} / {@code :NNa:}（如 {@code :61:}、{@code :62F:}、{@code :28C:}）。 */
    private static final Pattern SCENE_LINE = Pattern.compile("^:(\\d{2,}[A-Z]?):");
    /** 行区间条件：{@code 行号,起~止}（起止分隔符 ~ 或 -）。 */
    private static final Pattern RANGE = Pattern.compile("^(\\d+),(\\d+)[~-](\\d+)$");

    /** 场次块：标签（如 {@code :61:}，含冒号）+ 块内原始行 + 提取键（null = 无键）。重排与跨段 :61 核对共用。 */
    record SceneBlock(String tag, List<String> lines, String key) {}

    /** 段内场次块拆分结果：段首散行 + 场次块（原顺序）+ 结束式尾行，拼接 = 原行序列。 */
    record SceneParts(List<String> prefix, List<SceneBlock> blocks, List<String> suffix) {}

    /** 编译后的排序配置：一组键提取规则，依次取值拼接为排序键。 */
    public record Spec(List<Rule> rules) {}

    /** 单条键提取规则。 */
    public interface Rule {}

    /** 模式①：块内相对行 lineNo（1-based）的 [from, to] 字符（1-based 闭区间）。 */
    public record RangeRule(int lineNo, int from, int to) implements Rule {}

    /** 模式②：块内顺序查找首个命中，取捕获组 1（无捕获组取整体命中）。 */
    public record RegexRule(Pattern pattern) implements Rule {}

    /** 解析并校验排序配置；非法（含空白）抛 IllegalArgumentException。调用方以空白 = 不排序先行短路。 */
    public static Spec compile(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException("场次排序配置不能为空");
        }
        List<Rule> rules = new ArrayList<>();
        for (String raw : spec.split(";", -1)) { // limit -1：保留尾随空条件，如 "1,7~14;" 判非法
            String g = raw.strip();
            if (g.isEmpty()) {
                throw new IllegalArgumentException("场次排序配置含空条件：" + spec);
            }
            if (g.startsWith("/")) {
                if (g.length() < 2 || !g.endsWith("/")) {
                    throw new IllegalArgumentException("场次排序正则条件须以 / 包裹：" + g);
                }
                try {
                    rules.add(new RegexRule(Pattern.compile(g.substring(1, g.length() - 1))));
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("场次排序正则无效：" + e.getDescription());
                }
            } else {
                Matcher m = RANGE.matcher(g);
                if (!m.matches()) {
                    throw new IllegalArgumentException(
                            "场次排序行区间条件格式应为 行号,起~止（如 1,21~36；起止分隔亦可用 -）：" + g);
                }
                int lineNo = Integer.parseInt(m.group(1));
                int from = Integer.parseInt(m.group(2));
                int to = Integer.parseInt(m.group(3));
                if (lineNo < 1 || from < 1) {
                    throw new IllegalArgumentException("场次排序行号与字符位均须 ≥1：" + g);
                }
                if (from > to) {
                    throw new IllegalArgumentException("场次排序字符区间起须 ≤ 止：" + g);
                }
                rules.add(new RangeRule(lineNo, from, to));
            }
        }
        return new Spec(List.copyOf(rules));
    }

    /** 段内场次块重排；spec 空白（= 不排序）原样返回。无段结束式信息，尾部散行随最后一块。 */
    public static List<String> reorder(List<String> segLines, String spec) {
        if (spec == null || spec.isBlank()) return segLines;
        return reorder(segLines, compile(spec), null);
    }

    /**
     * 段内场次块重排（已编译配置）；无场次块原样返回。
     * endTrailer 非空时：首个匹配段结束式的行及其后的行固定在段尾，不归入场次块。
     * 仅「标签相同的连续块」之间重排（{@link #sortRun}），其他标签的块相对顺序不变。
     */
    static List<String> reorder(List<String> segLines, Spec spec, Pattern endTrailer) {
        if (spec == null) return segLines;
        SceneParts p = split(segLines, spec, endTrailer);
        if (p.blocks().isEmpty()) return segLines; // 段内无场次块，原样

        List<SceneBlock> blocks = new ArrayList<>(p.blocks());
        int i = 0;
        while (i < blocks.size()) {
            int j = i + 1;
            while (j < blocks.size() && blocks.get(j).tag().equals(blocks.get(i).tag())) j++;
            sortRun(blocks, i, j);
            i = j;
        }

        List<String> out = new ArrayList<>(p.prefix());
        for (SceneBlock b : blocks) out.addAll(b.lines());
        out.addAll(p.suffix());
        return out;
    }

    /**
     * 同一标签的连续块 [from, to)：无键块固定在原位，有键块在无键块之间的空位上按键升序稳定重排。
     * 不跨标签比较（避免「不同标签视为相等」的比较器破坏传递性——块数 ≥32 时 TimSort 会抛
     * {@code Comparison method violates its general contract}）。
     */
    private static void sortRun(List<SceneBlock> blocks, int from, int to) {
        List<SceneBlock> keyed = new ArrayList<>();
        for (int k = from; k < to; k++) {
            if (blocks.get(k).key() != null) keyed.add(blocks.get(k));
        }
        if (keyed.size() < 2) return;
        keyed.sort(Comparator.comparing(SceneBlock::key));
        int t = 0;
        for (int k = from; k < to; k++) {
            if (blocks.get(k).key() != null) blocks.set(k, keyed.get(t++));
        }
    }

    /**
     * 段内「场次块」拆分（包可见 API，供跨段 :61 流水核对复用，边界规则与重排完全同源）：
     * 块 = 标签行（{@code ^:\d{2,}[A-Z]?:}，含带字母选项的标签如 {@code :62F:}）+ 其后续非标签行，
     * 直到下一标签行 / 段结束式。段首未进入任何块前的散行进 prefix（保持原序）；endTrailer 非空时，
     * 首个匹配段结束式的行及其后的行进 suffix（保持原序）；无场次块时全部行进 prefix、blocks 为空。
     * 每块 key = {@link #blockKey}（任一规则取不到 → null）。
     */
    static SceneParts split(List<String> lines, Spec spec, Pattern endTrailer) {
        int n = lines.size();
        List<String> prefix = new ArrayList<>();
        int i = 0;
        while (i < n && !SCENE_LINE.matcher(lines.get(i)).find()) {
            prefix.add(lines.get(i));
            i++;
        }
        if (i == n) return new SceneParts(List.copyOf(prefix), List.of(), List.of());

        List<SceneBlock> blocks = new ArrayList<>();
        List<String> suffix = new ArrayList<>();
        String tag = null;
        List<String> cur = null;
        while (i < n) {
            String line = lines.get(i);
            Matcher m = SCENE_LINE.matcher(line);
            if (m.find()) {
                if (cur != null) blocks.add(new SceneBlock(tag, List.copyOf(cur), blockKey(cur, spec)));
                tag = line.substring(0, m.end()); // 含冒号，如 ":61:"
                cur = new ArrayList<>();
                cur.add(line); // 场次行与其后续非场次行（直到下一场次行/尾行）同块
            } else if (endTrailer != null && endTrailer.matcher(line).find()) {
                if (cur != null) blocks.add(new SceneBlock(tag, List.copyOf(cur), blockKey(cur, spec)));
                cur = null;
                for (int k = i; k < n; k++) suffix.add(lines.get(k)); // 尾行固定在段尾
                break;
            } else if (cur != null) {
                cur.add(line);
            }
            i++;
        }
        if (cur != null) blocks.add(new SceneBlock(tag, List.copyOf(cur), blockKey(cur, spec)));
        return new SceneParts(prefix, blocks, suffix);
    }

    /** 块排序键：各规则依次取值拼接；任一规则取不到 → null（无键）。 */
    static String blockKey(List<String> blockLines, Spec spec) {
        StringBuilder sb = new StringBuilder();
        for (Rule r : spec.rules()) {
            String part;
            if (r instanceof RangeRule) {
                RangeRule rr = (RangeRule) r;
                if (rr.lineNo() > blockLines.size()) return null;
                String line = blockLines.get(rr.lineNo() - 1);
                if (rr.from() > line.length()) return null; // 整行越界 = 无键
                part = line.substring(rr.from() - 1, Math.min(rr.to(), line.length()));
            } else if (r instanceof RegexRule) {
                Pattern p = ((RegexRule) r).pattern();
                part = null;
                for (String line : blockLines) {
                    Matcher m = p.matcher(line);
                    if (m.find()) {
                        part = m.groupCount() >= 1 ? m.group(1) : m.group();
                        break;
                    }
                }
                if (part == null) return null;
            } else {
                return null;
            }
            sb.append(part);
        }
        return sb.toString();
    }
}
