package com.textdiff.store;

import java.util.List;
import java.util.Map;

/** 作业结果元数据（meta.json）：/api/jobs/{id}/meta 的返回体来源，含 Summary 快照。 */
public final class JobMeta {
    public String jobId, batchId, nickname, configLine, fileA, fileB;
    public String encodingA, encodingB;
    public String status, error;
    public boolean keyWarning;
    public String aiStatus;
    public long createdAt, startedAt, finishedAt;

    public long totalA, totalB;
    public long equal, diff, onlyA, onlyB;
    public long keyDupA, keyDupB;
    public List<String> dupKeySamples;
    /** 重复键 TOP10（分侧）。 */
    public List<DupKey> dupTopA, dupTopB;
    /** 增量过滤信息（ADDMOD 启用时非空）。 */
    public Incr incr;
    /** CTIS 动态栏位虚拟子列注册表（可空 = 非展开作业）：前端渲染与导出列名的依据。 */
    public List<DynCol> dynCols;
    /** 条件对比分组统计（仅开启条件对比的作业非空；顺序 = 条件组配置顺序，末项为默认兜底组）。 */
    public List<CondStat> condGroups;
    /** CTIS 动态栏位解析告警（栏位定位失败等；不阻断比对）。 */
    public List<String> dynWarnings;
    public Map<Integer, Long> diffColFreq;
    public Map<String, SummaryTrailerField> trailerFields;
    public Boolean recnumCheckA, recnumCheckB;

    /** 三分区 + trailer 行数计数（result.jsonl 写入时统计）。 */
    public long zoneEqual, zoneDiff, zoneUnmatched, zoneTrailer;

    /** 关联文本补充取数信息（未配置关联为 null）。 */
    public Join join;

    /** 双向文本连接对比配置回显与两侧关联统计（mode=standard|custom|textline；差异只高亮不计数）。 */
    public static final class Join {
        public String mode, dirA, dirB, filePattern, label, error;
        public List<Integer> keyColumns, targetKeyColumns, fetchColumns;
        public String keyPattern, scene61KeyPattern;
        public List<String> fetchNames;
        public long total, aHit, aMiss, bHit, bMiss, multiRows, diffHighlightRows;
    }

    /** 重复键条目（键值 + 第 2 次及以后出现次数）。 */
    public static final class DupKey {
        public String key;
        public long count;

        public DupKey() {}

        public DupKey(String key, long count) {
            this.key = key;
            this.count = count;
        }
    }

    /** 条件组统计条目：组名（空 = 展示层回退 CONDn）+ 行数/结果分布（Summary.CondStat 镜像）。 */
    public static final class CondStat {
        public String name;
        public long aRows, bRows, equal, diff, onlyA, onlyB;

        public CondStat() {}

        public CondStat(String name, long aRows, long bRows, long equal, long diff, long onlyA, long onlyB) {
            this.name = name;
            this.aRows = aRows;
            this.bRows = bRows;
            this.equal = equal;
            this.diff = diff;
            this.onlyA = onlyA;
            this.onlyB = onlyB;
        }
    }

    /** 增量过滤统计：栏位（1-based）、条件值、两侧过滤前/后数据行数。 */
    public static final class Incr {
        public List<Integer> fields;
        public List<String> values;
        public long aBefore, aAfter, bBefore, bAfter;

        public Incr() {}

        public Incr(List<Integer> fields, List<String> values,
                    long aBefore, long aAfter, long bBefore, long bAfter) {
            this.fields = fields;
            this.values = values;
            this.aBefore = aBefore;
            this.aAfter = aAfter;
            this.bBefore = bBefore;
            this.bAfter = bAfter;
        }
    }

    /** Summary.TrailerField 的镜像（engine 类型不进 store 层 API 契约）。 */
    public static final class SummaryTrailerField {
        public String a, b;
        public boolean equal;

        public SummaryTrailerField() {}

        public SummaryTrailerField(String a, String b, boolean equal) {
            this.a = a;
            this.b = b;
            this.equal = equal;
        }
    }

    /** engine DynExpand.Desc 的镜像（前端 dyn_cols 契约：index/parent_col/parent_label/sub/name/dyn_name/item_name）。 */
    public static final class DynCol {
        public int index;
        public int parentCol;
        public String parentLabel;
        public String sub;
        public String name;
        public String dynName;
        public String itemName;

        public DynCol() {}

        public DynCol(com.textdiff.engine.DynExpand.Desc d) {
            this.index = d.index();
            this.parentCol = d.parentCol();
            this.parentLabel = d.parentLabel();
            this.sub = d.sub();
            this.name = d.name();
            this.dynName = d.dynName();
            this.itemName = d.itemName();
        }

        /** 短标签（差异列 chips / 导出栏位号）："107-1B"。 */
        public String label() {
            return (parentLabel == null ? "" : parentLabel) + "-" + (sub == null ? "" : sub);
        }
    }
}
