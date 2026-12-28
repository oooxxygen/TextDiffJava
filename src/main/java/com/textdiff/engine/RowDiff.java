package com.textdiff.engine;

import java.util.List;

/**
 * 一条记录（数据行或 trailer 项）的对比结果。对等 Python models.RowDiff。
 * 字符级高亮不在后端：前端按 aCols/bCols 实时计算，后端只给 diffCols + Summary。
 */
public final class RowDiff {
    public final String key;
    public final String status;     // Status.EQUAL/DIFF/UNMATCHED_A/UNMATCHED_B
    public final String section;    // Status.SECTION_DATA / SECTION_TRAILER
    public final String[] aCols;    // 可空
    public final String[] bCols;    // 可空
    public final int[] diffCols;    // 原文差异列索引（决定行状态/统计的唯一依据；外联补充差异绝不写入此处）
    public final String aRaw;       // 可空：整行原貌（报表模块界面整行展示用；折行记录含 \n）
    public final String bRaw;       // 可空：同上 B 侧
    public final List<DynExpand.Val> dyn;
    /** 条件对比组序号（0-based，对应 configLine 第 N 个 [] 段）；-1 = 兜底默认组或未开启条件对比。 */
    public final int cond;
    /** 旧版关联补充字段（仅用于读取旧 result.jsonl；新关联模式一律使用 link，不再写入 sup）。 */
    public final Sup sup;
    /** 文本连接对比（外联补充）结果：追加在 aCols/bCols 原文之后的槽位及其高亮索引；null = 该行无关联补充。 */
    public final Link link;

    /** 旧版行级关联补充（兼容反序列化保留，新逻辑不再生成）。 */
    public record Sup(String[] values, String status) {
        public Sup {
            values = values == null ? new String[0] : values;
        }
    }

    /**
     * 文本连接对比行结果（差异只高亮、不计入对比结论）：
     * <ul>
     *   <li>aState/bState：hit（外联命中）| miss（外联未命中）| none（该侧不参与关联，如单侧行对侧）。</li>
     *   <li>aDup/bDup：该侧同键多余匹配记录条数（多行告警；已只取第一条值）。</li>
     *   <li>diffCols：外联补充槽位中的差异索引（0-based，位于 aCols/bCols 末尾追加段内），仅前端高亮与导出提示用，
     *       永不合并进 {@link RowDiff#diffCols}，不影响 status/Summary/分区计数。</li>
     *   <li>error：该行关联异常说明（可空，仅提示用）。</li>
     * </ul>
     */
    public record Link(String aState, String bState, long aDup, long bDup, int[] diffCols, String error) {
        public Link {
            aState = aState == null ? "none" : aState;
            bState = bState == null ? "none" : bState;
            diffCols = diffCols == null ? NO_DIFF : diffCols;
        }
    }

    private static final int[] NO_DIFF = new int[0];

    public RowDiff(String key, String status, String section,
                   String[] aCols, String[] bCols, int[] diffCols) {
        this(key, status, section, aCols, bCols, diffCols, null, null, null, -1, null, null);
    }

    public RowDiff(String key, String status, String section,
                   String[] aCols, String[] bCols, int[] diffCols, String aRaw, String bRaw) {
        this(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, null, -1, null, null);
    }

    public RowDiff(String key, String status, String section, String[] aCols, String[] bCols,
                   int[] diffCols, String aRaw, String bRaw, List<DynExpand.Val> dyn) {
        this(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, -1, null, null);
    }

    public RowDiff(String key, String status, String section, String[] aCols, String[] bCols,
                   int[] diffCols, String aRaw, String bRaw, List<DynExpand.Val> dyn, int cond) {
        this(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, cond, null, null);
    }

    public RowDiff(String key, String status, String section, String[] aCols, String[] bCols,
                   int[] diffCols, String aRaw, String bRaw, List<DynExpand.Val> dyn, int cond, Sup sup) {
        this(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, cond, sup, null);
    }

    public RowDiff(String key, String status, String section, String[] aCols, String[] bCols,
                   int[] diffCols, String aRaw, String bRaw, List<DynExpand.Val> dyn, int cond, Sup sup, Link link) {
        this.key = key;
        this.status = status;
        this.section = section;
        this.aCols = aCols;
        this.bCols = bCols;
        this.diffCols = diffCols == null ? NO_DIFF : diffCols;
        this.aRaw = aRaw;
        this.bRaw = bRaw;
        this.dyn = dyn;
        this.cond = cond;
        this.sup = sup;
        this.link = link;
    }

    /** 派生副本：附加整行原貌（其余字段不变）。 */
    public RowDiff withRaw(String aRaw, String bRaw) {
        return new RowDiff(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, cond, sup, link);
    }

    /** 派生副本：附加 CTIS 动态栏位子值（其余字段不变）。 */
    public RowDiff withDyn(List<DynExpand.Val> dyn) {
        return new RowDiff(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, cond, sup, link);
    }

    /** 派生副本：标注条件对比组序号（其余字段不变）。 */
    public RowDiff withCond(int cond) {
        return new RowDiff(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, cond, sup, link);
    }

    /** 派生副本：附加旧版关联补充（兼容保留）。 */
    public RowDiff withSup(Sup s) {
        return new RowDiff(key, status, section, aCols, bCols, diffCols, aRaw, bRaw, dyn, cond, s, link);
    }

    /**
     * 派生副本：在外联补充模式下把补充槽位追加到各侧列末尾并挂 link；
     * 原 status / diffCols / dyn / cond 全部原样保留（只高亮，不改原始文本对比结论）。
     */
    public RowDiff withLinkCols(String[] newACols, String[] newBCols, Link newLink) {
        return new RowDiff(key, status, section, newACols, newBCols, diffCols, aRaw, bRaw, dyn, cond, null, newLink);
    }

    /** 相等行（bCols 非空时保留 B 侧真实原值，供跳过栏位展示真值；旧调用可传 null）。 */
    public static RowDiff equal(String key, String section, String[] aCols) {
        return new RowDiff(key, Status.EQUAL, section, aCols, null, NO_DIFF);
    }

    public static RowDiff equal(String key, String section, String[] aCols, String[] bCols) {
        return new RowDiff(key, Status.EQUAL, section, aCols, bCols, NO_DIFF);
    }

    public static RowDiff diff(String key, String section, String[] aCols, String[] bCols, int[] diffCols) {
        return new RowDiff(key, Status.DIFF, section, aCols, bCols, diffCols);
    }

    public static RowDiff onlyA(String key, String section, String[] aCols) {
        return new RowDiff(key, Status.UNMATCHED_A, section, aCols, null, NO_DIFF);
    }

    public static RowDiff onlyB(String key, String section, String[] bCols) {
        return new RowDiff(key, Status.UNMATCHED_B, section, null, bCols, NO_DIFF);
    }
}
