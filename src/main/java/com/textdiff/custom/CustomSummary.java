package com.textdiff.custom;

import java.util.ArrayList;
import java.util.List;

/** 自定义格式对比摘要（custom_summary.json + /api/custom-jobs/{id}/summary 返回体）。 */
public final class CustomSummary {
    public long segmentsA, segmentsB;
    /** 段匹配统计：完全一致 / 有差异（主键相同内容不同）/ 单侧不匹配。 */
    public long equal, diff, onlyA, onlyB;
    /** 主键式未命中的段数（按侧）。 */
    public long keyMissA, keyMissB;
    /** 首段之前 / 末段之后的残行数（按侧）。 */
    public long headLinesA, headLinesB, tailLinesA, tailLinesB;
    /** 本次对比使用的格式配置回显（scene_sort 同时是跨段 :61 流水号的提取键来源）。 */
    public String startPattern, endPattern, keyPattern, sceneSort;
    /** 跨段 :61 流水核对统计；未配置主键式或场次排序键时为 null（不生成跨段结果）。 */
    public Scene61 scene61;
    public List<String> warnings = new ArrayList<>();

    /** 跨段 :61 流水核对统计（section="scene61" 结果区）。全部为块数/结果行数。 */
    public static final class Scene61 {
        /** 解析到的 :61 块数（按侧）。 */
        public long blocksA, blocksB;
        /** 配对结果：完全一致 / 有差异 / 单侧不匹配（单侧含流水号未提取、归属主键未提取与重复身份余量）。 */
        public long equal, diff, onlyA, onlyB;
        /** 流水号未提取的 :61 块数（场次排序键未命中，按侧）。 */
        public long keyMissingA, keyMissingB;
        /** 归属主键未提取段内的 :61 块数（主键式未命中，按侧）。 */
        public long ownerMissingA, ownerMissingB;
        /**
         * 重复身份组（同一归属主键 + 流水号在任一侧出现多次）内的块数（按侧）。
         * 组内先消去完全相同的块，余量按差异行数最少优先配对，仍余下的才记单侧不匹配。
         */
        public long ambiguousA, ambiguousB;
    }
}
