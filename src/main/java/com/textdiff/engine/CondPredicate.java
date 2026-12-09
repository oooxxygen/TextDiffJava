package com.textdiff.engine;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 条件对比谓词：栏位号（1-based）+ 算子 + 值。解析即编译（通配/正则预编译，热路径零正则编译）。
 *
 * <p>算子（多值用 '/' 或 ',' 分隔，任一命中即命中，OR）：
 * <ul>
 *   <li>{@code 栏位=值1/值2,值3} —— strip 后精确相等，任一命中；值含 {@code *} {@code ?} 按通配解释；
 *       值整体以 {@code /…/} 包裹时按正则整匹配；</li>
 *   <li>{@code 栏位!=值1,值2}（{@code <>} 等价 {@code !=}）—— 不在值列表中（值语法同上）；</li>
 *   <li>{@code 栏位<3,8}（{@code <=} {@code >} {@code >=}）—— 两侧均可转数字时按数值比较，
 *       否则按字符串字面量（字典序）比较；多值任一命中即命中（OR）。</li>
 * </ul>
 * 行取值 strip 后参与判定；短行缺栏（栏位号越界）判不命中（该行落后续组/兜底组）。
 * 值不支持 {@code @ ; |} 字符；方括号须成对（正则字符类 {@code [0-9]} 合法）；'/' 与 ',' 为分隔符。
 */
public final class CondPredicate {
    /** 算子。 */
    public enum Op { EQ, NE, LT, LE, GT, GE }

    private static final Pattern OPS = Pattern.compile("^(\\d+)\\s*(!=|<>|<=|>=|=|<|>)\\s*(.+)$");

    private final int fieldNo;                   // 1-based
    private final Op op;
    private final List<ValueMatcher> values;     // EQ/NE 用
    private final List<String> bounds;           // LT/LE/GT/GE 用（多值任一命中）
    private final String text;                   // 原文（规范化回写用）

    private CondPredicate(int fieldNo, Op op, List<ValueMatcher> values, List<String> bounds, String text) {
        this.fieldNo = fieldNo;
        this.op = op;
        this.values = values;
        this.bounds = bounds;
        this.text = text;
    }

    /** 解析谓词文本（如 {@code 5=1/2/3}、{@code 5<3,8}、{@code 7=A*}、{@code 5=/^AB[0-9]+/}）。 */
    public static CondPredicate parse(String raw) {
        String s = raw.strip();
        java.util.regex.Matcher m = OPS.matcher(s);
        if (!m.matches()) {
            throw new IllegalArgumentException(
                    "条件谓词格式错误（应为 栏位号算子值，如 5=1/2/3、5<3,8、7=A*、5=/^AB/）: " + raw);
        }
        int fieldNo = Integer.parseInt(m.group(1));
        if (fieldNo < 1) throw new IllegalArgumentException("条件栏位号必须 >= 1: " + raw);
        Op op = switch (m.group(2)) {
            case "!=", "<>" -> Op.NE;
            case "<=" -> Op.LE;
            case ">=" -> Op.GE;
            case "=" -> Op.EQ;
            case "<" -> Op.LT;
            case ">" -> Op.GT;
            default -> throw new IllegalArgumentException("未知条件算子: " + raw);
        };
        String val = m.group(3).strip();
        // 方括号须成对（允许正则字符类 [0-9] 等）；@ ; 为段/令牌分隔符不可出现在值中
        if (unbalancedBrackets(val)) {
            throw new IllegalArgumentException("条件值方括号须成对（如正则字符类 [0-9]）: " + raw);
        }
        if (val.indexOf('@') >= 0 || val.indexOf(';') >= 0) {
            throw new IllegalArgumentException("条件值不支持 @ ; 字符: " + raw);
        }
        if (op == Op.EQ || op == Op.NE) {
            List<ValueMatcher> vals = new ArrayList<>();
            if (val.length() > 1 && val.startsWith("/") && val.endsWith("/")) {
                String inner = val.substring(1, val.length() - 1);
                if (inner.isEmpty()) throw new IllegalArgumentException("条件正则为空: " + raw);
                try {
                    vals.add(new ValueMatcher(Pattern.compile(inner), null));
                } catch (java.util.regex.PatternSyntaxException e) {
                    throw new IllegalArgumentException("条件正则非法: " + raw + "（" + e.getDescription() + "）");
                }
            } else {
                for (String v : val.split("[/,]", -1)) {
                    v = v.strip();
                    if (v.isEmpty()) throw new IllegalArgumentException("条件值列表含空值: " + raw);
                    vals.add(ValueMatcher.of(v));
                }
            }
            return new CondPredicate(fieldNo, op, List.copyOf(vals), null, s);
        }
        // 比较算子：',' 分隔多值，任一命中即命中（OR）；单值时行为与单 bound 一致
        List<String> bounds = new ArrayList<>();
        for (String b : val.split(",", -1)) {
            b = b.strip();
            if (b.isEmpty()) throw new IllegalArgumentException("条件值列表含空值: " + raw);
            bounds.add(b);
        }
        return new CondPredicate(fieldNo, op, null, List.copyOf(bounds), s);
    }

    /** 片段是否可独立解析为谓词（条件文本 ',' 切分归并用：不可独立解析的片段并入前一谓词的值）。 */
    static boolean isPredicate(String s) {
        return OPS.matcher(s.strip()).matches();
    }

    /** 行级判定：短行缺栏判 false。 */
    public boolean test(String[] cols) {
        int i = fieldNo - 1;
        if (cols == null || i < 0 || i >= cols.length) return false;
        String v = cols[i] == null ? "" : cols[i].strip();
        return switch (op) {
            case EQ -> anyMatch(v);
            case NE -> !anyMatch(v);
            case LT, LE, GT, GE -> anyBoundHit(v);
        };
    }

    public int fieldNo() {
        return fieldNo;
    }

    public Op op() {
        return op;
    }

    /** 规范化原文（toLegacyLine 回写用）。 */
    public String toText() {
        return text;
    }

    private boolean anyMatch(String v) {
        for (ValueMatcher m : values) {
            if (m.matches(v)) return true;
        }
        return false;
    }

    /** 范围算子多值 OR：任一 bound 按算子方向命中即 true。 */
    private boolean anyBoundHit(String v) {
        for (String b : bounds) {
            int c = cmp(v, b);
            boolean hit = switch (op) {
                case LT -> c < 0;
                case LE -> c <= 0;
                case GT -> c > 0;
                default -> c >= 0;
            };
            if (hit) return true;
        }
        return false;
    }

    /** 数值优先、字典序兜底的比较（两侧均可转数字 → 数值；否则字符串字面量）。 */
    private int cmp(String v, String bound) {
        String b = bound.strip();
        BigDecimal a1 = tryNum(v), a2 = tryNum(b);
        if (a1 != null && a2 != null) return a1.compareTo(a2);
        return v.compareTo(b);
    }

    private static BigDecimal tryNum(String s) {
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 方括号是否不成对（有先 ']' 后 '[' 的错位或未闭合）。 */
    private static boolean unbalancedBrackets(String s) {
        int d = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '[') {
                d++;
            } else if (c == ']') {
                d--;
                if (d < 0) return true;
            }
        }
        return d != 0;
    }

    /** 单值匹配器：字面量（含 * ? 时预编译为通配正则）或显式正则。整匹配。 */
    private record ValueMatcher(Pattern pattern, String literal) {
        static ValueMatcher of(String v) {
            if (v.indexOf('*') >= 0 || v.indexOf('?') >= 0) {
                return new ValueMatcher(compileGlob(v), null);
            }
            return new ValueMatcher(null, v);
        }

        boolean matches(String v) {
            return pattern != null ? pattern.matcher(v).matches() : v.equals(literal);
        }

        /** glob 通配 → 整匹配正则（* → .*，? → .，其余字面量转义）。 */
        private static Pattern compileGlob(String glob) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < glob.length(); i++) {
                char c = glob.charAt(i);
                if (c == '*') {
                    sb.append(".*");
                } else if (c == '?') {
                    sb.append('.');
                } else {
                    sb.append(Pattern.quote(String.valueOf(c)));
                }
            }
            return Pattern.compile(sb.toString());
        }
    }
}
