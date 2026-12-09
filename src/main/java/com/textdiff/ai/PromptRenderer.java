package com.textdiff.ai;

import com.textdiff.engine.CompareConfig;
import com.textdiff.engine.Rules;
import com.textdiff.engine.Summary;
import com.textdiff.store.JobMeta;
import com.textdiff.store.JobRecord;
import com.textdiff.store.ResultFiles;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 提示词渲染：内置模板 resources/prompts/analysis-template.md（configs/analysis-template.md 可覆盖）
 * + 差异特征 + 栏位属性（源系统字段配置的字段名/类型/长度）→ results/{jobId}/prompt.md 落盘
 * （审计与跨环境移植载体）。
 */
public final class PromptRenderer {
    public static final String TEMPLATE_NAME = "analysis-template.md";
    public static final String TEMPLATE_VERSION = "v3.1";

    /** 知识关联分析独立链路：新模板 + 知识库条目注入，产物 knowledge-prompt.md（不覆盖 prompt.md）。 */
    public static final String KNOWLEDGE_TEMPLATE_NAME = "knowledge-analysis-template.md";
    public static final String KNOWLEDGE_TEMPLATE_VERSION = "v1.0";
    public static final String KNOWLEDGE_PROMPT_FILE = "knowledge-prompt.md";

    /**
     * 提示词预算：适配小上下文窗口（≤256K）。
     * FULL 适合大窗口；COMPACT 压缩采样、聚焦 top 差异列、裁剪栏位属性表。
     */
    public record Budget(int maxSamplesPerColumn, int maxColumns, int maxAttrRows, String note) {
        public static final Budget FULL = new Budget(10, Integer.MAX_VALUE, 4096, "");
        public static final Budget COMPACT = new Budget(3, 20, 64,
                "\n> ⚠ 上下文预算压缩模式：仅保留差异行数最多的前 20 个差异列、每列 3 组采样与有限栏位属性；"
                        + "完整特征可查看作业结果目录下的 result.jsonl 与 prompt 原件。\n");
    }

    private PromptRenderer() {}

    /**
     * 作业栏位映射匹配（v0.9.17 验收需求⑥）：对比配置昵称（configLine 首段）精确命中 type_parm 优先，
     * 其次文件名通配宽匹配（含 #占位符 回退）——映射按昵称/文件名通配/配置文件关联，
     * 不要求映射的 report_file_name 与实际对比文件名完全一致。maps 可空；文件名为空时仅按昵称。
     */
    public static String reportIdForJob(JobRecord job, com.textdiff.store.FieldMapStore maps) {
        if (maps == null || job == null) return null;
        String nick = null;
        try {
            nick = com.textdiff.engine.Rules.parseLegacy(job.configLine == null ? "" : job.configLine,
                    " | ", "|||||").nickname;
        } catch (RuntimeException ignored) {
        }
        if (nick == null || nick.isBlank()) nick = job.nickname;
        if (nick != null && !nick.isBlank() && maps.typeByReport(nick.strip()) != null) return nick.strip();
        return job.fileA == null || job.fileA.isBlank() ? null : maps.reportIdForFileWide(job.fileA);
    }


    /** 渲染并写入 prompt.md（全量预算），返回文件路径。fieldMaps 可空（无栏位属性段）。 */
    public static Path render(Path resultDir, JobRecord job, JobMeta meta, Summary summary,
                              Path overrideTemplateDir, com.textdiff.store.FieldMapStore fieldMaps) {
        return render(resultDir, job, meta, summary, overrideTemplateDir, fieldMaps, Budget.FULL);
    }

    /** 渲染并写入 prompt.md，返回文件路径。fieldMaps 可空（无栏位属性段）。 */
    public static Path render(Path resultDir, JobRecord job, JobMeta meta, Summary summary,
                              Path overrideTemplateDir, com.textdiff.store.FieldMapStore fieldMaps,
                              Budget budget) {
        String template = loadTemplate(overrideTemplateDir);
        DiffFeatureExtractor.Features features = DiffFeatureExtractor.extract(
                resultDir.resolve(ResultFiles.RESULT_JSONL));
        String text = fill(template, placeholders(resultDir, job, meta, summary, features, fieldMaps, budget));
        Path out = resultDir.resolve("prompt.md");
        try {
            Files.writeString(out, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("prompt.md 写入失败", e);
        }
        return out;
    }

    static String loadTemplate(Path overrideDir) {
        if (overrideDir != null) {
            Path p = overrideDir.resolve(TEMPLATE_NAME);
            if (Files.isRegularFile(p)) {
                try {
                    return Files.readString(p, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
            }
        }
        try (InputStream in = PromptRenderer.class.getResourceAsStream("/prompts/" + TEMPLATE_NAME)) {
            if (in == null) throw new IllegalStateException("内置提示词模板缺失");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("内置提示词模板读取失败", e);
        }
    }

    static String loadKnowledgeTemplate(Path overrideDir) {
        if (overrideDir != null) {
            Path p = overrideDir.resolve(KNOWLEDGE_TEMPLATE_NAME);
            if (Files.isRegularFile(p)) {
                try {
                    return Files.readString(p, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
            }
        }
        try (InputStream in = PromptRenderer.class.getResourceAsStream("/prompts/" + KNOWLEDGE_TEMPLATE_NAME)) {
            if (in == null) throw new IllegalStateException("内置知识关联分析模板缺失");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("内置知识关联分析模板读取失败", e);
        }
    }

    /**
     * 对比配置裸昵称：configLine 首段（Rules.parseLegacy，异常吞掉）→ 兜底 JobRecord.nickname；
     * 复合昵称（"昵称 · 文件名"，批次/报表作业）取首段。供知识库条目适用范围匹配与白名单门禁。
     */
    public static String bareNickname(JobRecord job) {
        if (job == null) return "";
        String nick = null;
        try {
            nick = com.textdiff.engine.Rules.parseLegacy(job.configLine == null ? "" : job.configLine,
                    " | ", "|||||").nickname;
        } catch (RuntimeException ignored) {
        }
        if (nick == null || nick.isBlank()) nick = job.nickname;
        if (nick != null && nick.contains(" · ")) nick = nick.split(" · ", 2)[0];
        return nick == null ? "" : nick.strip();
    }

    /**
     * 知识库注入段（知识关联分析模板专用 {{aiKnowledge}} 占位符）：分组渲染适用条目
     * （全局 + 昵称专属）+ 使用规则块。仅在 renderKnowledge 链路调用——原 render/prompt.md 不受影响。
     */
    static String loadKnowledge(Path configsDir, JobRecord job) {
        String nick = bareNickname(job);
        StringBuilder sb = new StringBuilder("### 已知项与背景知识（人工登记知识库）\n\n");
        java.util.List<com.textdiff.store.KnowledgeEntry> es = configsDir == null ? java.util.List.of()
                : com.textdiff.store.KnowledgeStore.entriesFor(
                        com.textdiff.store.KnowledgeStore.load(configsDir).entries(), nick);
        if (es.isEmpty()) {
            sb.append("（知识库中尚无适用条目：既无全局条目，也无适用范围为本对比裸昵称「").append(nick)
                    .append("」的条目。以下规则仍然生效——所有差异按常规规程分析，报告第五节写「知识库无命中」。）\n\n");
        } else {
            java.util.List<com.textdiff.store.KnowledgeEntry> global =
                    es.stream().filter(com.textdiff.store.KnowledgeEntry::global).toList();
            java.util.List<com.textdiff.store.KnowledgeEntry> scoped =
                    es.stream().filter(e -> !e.global()).toList();
            if (!global.isEmpty()) {
                sb.append("【全局知识】\n\n").append(renderKnowledgeEntries(global));
            }
            if (!scoped.isEmpty()) {
                sb.append("【昵称 ").append(nick).append(" 专属知识】\n\n").append(renderKnowledgeEntries(scoped));
            }
        }
        sb.append(KNOWLEDGE_RULES);
        return sb.toString();
    }

    private static String renderKnowledgeEntries(java.util.List<com.textdiff.store.KnowledgeEntry> es) {
        StringBuilder sb = new StringBuilder();
        for (com.textdiff.store.KnowledgeEntry e : es) {
            sb.append("#### ").append(e.id()).append(" ").append(e.title()).append("\n");
            sb.append("- 适用范围：").append(e.global() ? "全局" : e.scopeNick()).append("\n");
            if (!e.pattern().isEmpty()) sb.append("- 特征：").append(e.pattern()).append("\n");
            sb.append("- 判定：").append(e.verdict().isEmpty() ? "（未填）" : e.verdict()).append("\n");
            sb.append("- 处理：").append(e.action().isEmpty() ? "归入已知项" : e.action()).append("\n");
            if (!e.basis().isEmpty()) sb.append("- 依据：").append(e.basis()).append("\n");
            if (e.registeredAt() != null && !e.registeredAt().isEmpty()) {
                sb.append("- 登记：").append(e.registeredAt()).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static final String KNOWLEDGE_RULES =
            "> 知识库使用规则：本次差异若命中上述条目（按条目「特征」与「适用范围」判断），按条目「处理」归类，"
                    + "不列入报告第二/三/四节正文，改记入报告「五、已知项命中汇总」（条目ID 照抄 K-xxx 编号）；"
                    + "背景知识条目仅用于理解字段含义与表示形态，禁止据此做业务归因；"
                    + "清单未覆盖的差异不得臆测为已知——宁可新报，不可漏报。\n";

    /**
     * 知识关联分析渲染：知识模板（KNOWLEDGE_TEMPLATE_NAME，configs/ 可覆盖）+ 复用差异特征占位符
     * + {{aiKnowledge}} 知识库注入段 → results/{jobId}/knowledge-prompt.md 落盘。
     * 与原 render() 完全并行：不改 prompt.md、不动 analysis-template.md。
     */
    public static Path renderKnowledge(Path resultDir, JobRecord job, JobMeta meta, Summary summary,
                                       Path overrideTemplateDir,
                                       com.textdiff.store.FieldMapStore fieldMaps, Budget budget) {
        String template = loadKnowledgeTemplate(overrideTemplateDir);
        DiffFeatureExtractor.Features features = DiffFeatureExtractor.extract(
                resultDir.resolve(ResultFiles.RESULT_JSONL));
        Map<String, String> ph = placeholders(resultDir, job, meta, summary, features, fieldMaps, budget);
        ph.put("templateVersion", KNOWLEDGE_TEMPLATE_VERSION);
        ph.put("aiKnowledge", loadKnowledge(overrideTemplateDir, job));
        String text = fill(template, ph);
        Path out = resultDir.resolve(KNOWLEDGE_PROMPT_FILE);
        try {
            Files.writeString(out, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("knowledge-prompt.md 写入失败", e);
        }
        return out;
    }

    static Map<String, String> placeholders(Path resultDir, JobRecord job, JobMeta meta, Summary summary,
                                            DiffFeatureExtractor.Features features,
                                            com.textdiff.store.FieldMapStore fieldMaps, Budget budget) {
        CompareConfig cfg = Rules.parseLegacy(job.configLine, " | ", "|||||");
        Map<String, String> ph = new LinkedHashMap<>();
        ph.put("generatedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        ph.put("templateVersion", TEMPLATE_VERSION);
        ph.put("nickname", job.nickname);
        ph.put("fileA", job.fileA);
        ph.put("fileB", job.fileB);
        // 需求①别名：提示词与 AI 输出中的两侧称呼改用分区别名（SRCA/SRCB，缺省 A/B）
        String srcA = cfg.sourceA == null || cfg.sourceA.isBlank() ? "A" : cfg.sourceA.strip();
        String srcB = cfg.sourceB == null || cfg.sourceB.isBlank() ? "B" : cfg.sourceB.strip();
        ph.put("srcA", srcA);
        ph.put("srcB", srcB);
        ph.put("encodingA", meta != null ? nvl(meta.encodingA) : "未知");
        ph.put("encodingB", meta != null ? nvl(meta.encodingB) : "未知");
        ph.put("keySeq", ApiSeq.seq1based(cfg.keyColumns));
        ph.put("keyColumns", intList(cfg.keyColumns));
        ph.put("omitSeq", ApiSeq.seq1based(cfg.omitColumns));
        ph.put("omitColumns", intList(cfg.omitColumns));
        java.util.Map<Integer, String> names = colNames(job, cfg, fieldMaps);
        ph.put("keyColumnsDesc", describeCols(cfg.keyColumns, names));
        ph.put("omitColumnsDesc", describeCols(cfg.omitColumns, names));
        ph.put("delimiter", cfg.delimiter);
        ph.put("condGroupsDesc", condGroupsDesc(cfg, summary));
        ph.put("fieldAttributes", fieldAttributeTable(job, fieldMaps, budget));

        StringBuilder tt = new StringBuilder();
        if (summary != null && summary.trailerFields != null && !summary.trailerFields.isEmpty()) {
            tt.append("| 字段 | ").append(srcA).append(" 值 | ").append(srcB)
                    .append(" 值 | 一致 |\n|---|---|---|---|\n");
            summary.trailerFields.forEach((k, v) -> tt.append("| ").append(k).append(" | ")
                    .append(nvl(v.a())).append(" | ").append(nvl(v.b())).append(" | ")
                    .append(v.equal() ? "✓" : "✗").append(" |\n"));
            tt.append("\nRecNum 校验：").append(srcA).append("=").append(summary.recnumCheckA)
                    .append("，").append(srcB).append("=").append(summary.recnumCheckB);
        } else {
            tt.append("（无 trailer 数据）");
        }
        ph.put("trailerTable", tt.toString());

        StringBuilder ku = new StringBuilder();
        if (summary != null) {
            if (summary.keyDupA == 0 && summary.keyDupB == 0) {
                ku.append("A/B 两侧主键均能唯一定位记录，无需重检。");
            } else {
                ku.append("<span style=\"color:red\">**🔴 主键存在重复，无法唯一定位记录：").append(srcA)
                        .append(" 侧重复 ").append(summary.keyDupA).append(" 次，").append(srcB)
                        .append(" 侧重复 ").append(summary.keyDupB)
                        .append(" 次（样例：").append(String.join("、", summary.dupKeySamples))
                        .append("），该对比配置需重检**</span>");
            }
            if (summary.malformedA > 0 || summary.malformedB > 0) {
                ku.append("（空键/解析异常行：A=").append(summary.malformedA).append("，B=").append(summary.malformedB).append("）");
            }
        }
        ph.put("keyUniqueness", ku.toString());

        StringBuilder ov = new StringBuilder();
        if (summary != null) {
            long dev = summary.totalB - summary.totalA;
            double devPct = summary.totalA == 0 ? 0 : Math.abs(dev) * 100.0 / summary.totalA;
            ov.append("- ").append(srcA).append(" 总条数 ").append(summary.totalA).append("，")
                    .append(srcB).append(" 总条数 ").append(summary.totalB)
                    .append("；").append(srcB).append(" 相对 ").append(srcA).append(" 偏离 ")
                    .append(dev >= 0 ? "+" : "").append(dev).append(" 条（")
                    .append(String.format("%.2f", devPct)).append("%）\n");
            ov.append("- 完全一致 ").append(summary.equal).append(" 条，有差异 ").append(summary.diff)
                    .append(" 条，仅 ").append(srcA).append("（").append(srcB).append(" 中缺失）")
                    .append(summary.onlyA).append(" 条，仅 ").append(srcB).append("（新增）")
                    .append(summary.onlyB).append(" 条\n");
            if (summary.diffColFreq != null && !summary.diffColFreq.isEmpty()) {
                ov.append("\n| 差异栏位 | 差异条数 | 占 ").append(srcB).append("总条数比 |\n|---|---|---|\n");
                summary.diffColFreq.forEach((c, n) -> {
                    String name = names.getOrDefault(c, "栏位" + (c + 1));
                    double pct = summary.totalB == 0 ? 0 : n * 100.0 / summary.totalB;
                    ov.append("| ").append(colPrefix(c)).append(name)
                            .append(" | ").append(n)
                            .append(" | ").append(String.format("%.2f", pct)).append("% |\n");
                });
            } else {
                ov.append("\n本次对比无任何差异列——动态分析部分省略。");
            }
        }
        ph.put("diffColOverview", ov.toString());

        StringBuilder cf = new StringBuilder();
        // 预算：紧凑模式按差异行数取 top N 列
        java.util.List<DiffFeatureExtractor.ColumnFeature> cols =
                new java.util.ArrayList<>(features.columns.values());
        if (cols.size() > budget.maxColumns()) {
            cols.sort(java.util.Comparator.comparingLong((DiffFeatureExtractor.ColumnFeature f) -> f.count)
                    .reversed());
            cols = cols.subList(0, budget.maxColumns());
        }
        for (DiffFeatureExtractor.ColumnFeature f : cols) {
            String name = names.getOrDefault(f.col, "栏位" + (f.col + 1));
            // 模板 v3 第八节：字段编号一律 1-based；CTIS 虚拟子列已是完整名（107-1B（…））
            cf.append("### ").append(colPrefix(f.col)).append(name).append("，差异 ").append(f.count).append(" 行\n");
            if (!f.commonPrefix.isEmpty() || !f.commonSuffix.isEmpty()) {
                cf.append("- 公共前缀：`").append(f.commonPrefix).append("`；公共后缀：`").append(f.commonSuffix).append("`\n");
            }
            if (f.numericDeltaMode != null) {
                cf.append("- 数值差恒定：B − A ≈ `").append(f.numericDeltaMode).append("`（覆盖 ").append(f.equalNumericDiff)
                        .append("/").append(f.numericPairs).append(" 个数值样本）\n");
            }
            if (f.dateShaped > 0) {
                cf.append("- 日期形态样本 ").append(f.dateShaped).append(" 个\n");
            }
            if (f.emptyA + f.emptyB > 0) {
                cf.append("- 空值样本（全量统计）：A ").append(f.emptyA).append("，B ").append(f.emptyB).append("\n");
            }
            if (f.lengthGrows + f.lengthShrinks > 0) {
                cf.append("- 长度变化：变长 ").append(f.lengthGrows).append("，变短 ").append(f.lengthShrinks).append("\n");
            }
            if (!f.topPatterns.isEmpty()) {
                cf.append("- ").append(srcA).append("→").append(srcB)
                        .append(" 模式分布（**全量统计**，").append(f.patternKinds).append(" 种模式 / 共 ")
                        .append(f.count).append(" 行差异；覆盖率为 模式次数÷该列差异行数）：\n");
                long shown = 0;
                for (String[] p : f.topPatterns) {
                    long c = Long.parseLong(p[2]);
                    shown += c;
                    cf.append("    - `").append(valCell(p[0])).append(" → ").append(valCell(p[1])).append("`：")
                            .append(c).append(" 次（")
                            .append(String.format("%.1f", c * 100.0 / f.count)).append("%）\n");
                }
                if (shown < f.count) {
                    cf.append("    - （其余 ").append(f.count - shown).append(" 行为长尾模式，见明细采样）\n");
                }
            }
            cf.append("- 差异数据明细（TOP ").append(Math.min(budget.maxSamplesPerColumn(), f.samples.size()))
                    .append("，共 ").append(f.count).append(" 行差异）：\n\n");
            cf.append("| 主键 | ").append(srcA).append(" 值 | ").append(srcB).append(" 值 |\n|---|---|---|\n");
            int shown = 0;
            for (String[] s : f.samples) {
                if (shown++ >= budget.maxSamplesPerColumn()) {
                    cf.append("\n（其余 ").append(f.samples.size() - shown + 1).append(" 组明细省略）\n");
                    break;
                }
                cf.append("| ").append(keyCell(s.length > 2 ? s[2] : ""))
                        .append(" | ").append(valCell(s[0]))
                        .append(" | ").append(valCell(s[1])).append(" |\n");
            }
        }
        if (cf.isEmpty()) cf.append("（无差异列——动态分析部分省略）");
        ph.put("columnFeatures", cf.toString());

        StringBuilder hints = new StringBuilder();
        for (com.textdiff.engine.RowDiff ignored : features.unmatchedSamples) {
            hints.append("（仅 A 或仅 B 的记录样例已计入差异概况，注意两侧文件完整性分析）\n");
            break;
        }
        ph.put("aiHints", hints.toString());
        return ph;
    }

    static String fill(String template, Map<String, String> placeholders) {
        String out = template;
        for (Map.Entry<String, String> e : placeholders.entrySet()) {
            out = out.replace("{{" + e.getKey() + "}}", e.getValue());
        }
        return out;
    }

    /**
     * 条件对比说明段（prompt 占位符）：开启时列出各组条件 + 覆盖规则（继承合并后 1-based）+ 行数/差异分布，
     * 并说明跨组单方差异语义——AI 才能正确解读「同一作业内主键随组变化」与「条件字段值漂移导致的单方记录」。
     * 未开启返回空串（模板占位处零占位）。
     */
    static String condGroupsDesc(CompareConfig cfg, Summary summary) {
        if (cfg == null || !cfg.condEnabled()) return "";
        StringBuilder sb = new StringBuilder("\n### 条件对比说明\n\n")
                .append("本作业开启了条件对比：数据行按条件谓词路由到不同对比规则（组内主键/跳过栏位不同），")
                .append("未命中任何条件的行走顶层默认规则——同一作业内不同行的主键可能不同，属预期行为。\n")
                .append("条件谓词按各自侧的值独立求值：同一记录若两侧条件字段值不同会落入不同组、无法配对，")
                .append("各自计入「仅本侧存在」——分析此类单方记录时注意条件字段值漂移的可能。\n\n");
        for (int g = 0; g < cfg.condGroups.size(); g++) {
            com.textdiff.engine.CondGroup grp = cfg.condGroups.get(g);
            sb.append("- **COND").append(g + 1).append("**");
            if (grp.name() != null && !grp.name().isEmpty()) sb.append("（").append(grp.name()).append("）");
            sb.append("：条件 ");
            for (int s = 0; s < grp.subRules().size(); s++) {
                com.textdiff.engine.CondGroup.SubRule sub = grp.subRules().get(s);
                if (s > 0) sb.append("；子规则 ");
                for (int i = 0; i < sub.predicates().size(); i++) {
                    if (i > 0) sb.append(" 且 ");
                    sb.append('`').append(sub.predicates().get(i).toText()).append('`');
                }
                sb.append("；KEYSEQ=").append(ApiSeq.seq1based(
                        sub.keyColumns() != null ? sub.keyColumns() : cfg.keyColumns));
                java.util.List<Integer> omit = sub.omitColumns() != null ? sub.omitColumns() : cfg.omitColumns;
                java.util.List<Integer> ign = sub.ignoreColumns() != null ? sub.ignoreColumns() : cfg.ignoreColumns;
                if (omit != null && !omit.isEmpty()) sb.append("；OMITSEQ=").append(ApiSeq.seq1based(omit));
                if (ign != null && !ign.isEmpty()) sb.append("；IGNORESEQ=").append(ApiSeq.seq1based(ign));
            }
            if (summary != null && g < summary.condStats.size()) {
                Summary.CondStat st = summary.condStats.get(g);
                sb.append("（").append("A侧行 ").append(st.aRows()).append("，差异 ").append(st.diff())
                        .append("，仅A ").append(st.onlyA()).append("，仅B ").append(st.onlyB()).append("）");
            }
            sb.append('\n');
        }
        if (summary != null && !summary.condStats.isEmpty()) {
            Summary.CondStat def = summary.condStats.get(summary.condStats.size() - 1);
            sb.append("- **默认**（顶层规则兜底）：KEYSEQ=").append(ApiSeq.seq1based(cfg.keyColumns))
                    .append("（A侧行 ").append(def.aRows()).append("，差异 ").append(def.diff()).append("）\n");
        }
        return sb.toString();
    }

    /**
     * 栏位属性表（源系统字段配置 bat_report_conf_field：字段名/field_format 类型/field_length 长度），
     * 注入提示词辅助 AI 归纳分析；无映射时给出说明占位。行数按预算裁剪（compact 优先保留差异列）。
     */
    public static String fieldAttributeTable(JobRecord job, com.textdiff.store.FieldMapStore maps) {
        return fieldAttributeTable(job, maps, Budget.FULL);
    }

    public static String fieldAttributeTable(JobRecord job, com.textdiff.store.FieldMapStore maps, Budget budget) {
        if (maps == null) {
            return "（未导入源系统字段配置，无栏位属性）";
        }
        String reportId = reportIdForJob(job, maps);
        java.util.List<com.textdiff.store.FieldMaps.ReportField> fs =
                reportId == null ? java.util.List.of() : maps.fieldsFor(reportId);
        if (fs.isEmpty()) return "（该文件未匹配到源系统字段配置，无栏位属性）";
        java.util.Set<Integer> diffCols = summaryDiffCols(job);
        boolean filter = fs.size() > budget.maxAttrRows();
        if (filter) {
            java.util.List<com.textdiff.store.FieldMaps.ReportField> picked = new java.util.ArrayList<>();
            for (com.textdiff.store.FieldMaps.ReportField f : fs) {
                if (diffCols.contains(f.colIndex())) picked.add(f);
            }
            if (picked.isEmpty()) picked = fs.subList(0, budget.maxAttrRows());
            fs = picked.size() > budget.maxAttrRows()
                    ? picked.subList(0, budget.maxAttrRows()) : picked;
        }
        StringBuilder sb = new StringBuilder();
        if (filter) {
            sb.append("> 报表共 ").append(maps.fieldsFor(reportId).size())
                    .append(" 个字段，此处仅保留与差异列相关的栏位属性。\n\n");
        }
        sb.append("| 列(1-based) | 字段名 | 类型 field_format | 长度 field_length |\n");
        sb.append("|---|---|---|---|\n");
        for (com.textdiff.store.FieldMaps.ReportField f : fs) {
            sb.append("| ").append(f.colIndex() + 1)
                    .append(" | ").append(f.fieldName())
                    .append(" | ").append(f.fieldFormat().isEmpty() ? "—" : f.fieldFormat())
                    .append(" | ").append(f.fieldLength() == null || f.fieldLength().isEmpty()
                            ? "—" : f.fieldLength())
                    .append(" |\n");
        }
        return sb.toString().stripTrailing();
    }

    /** 从 summary 提取差异列集合（0-based），供属性表裁剪时优先保留。读取失败返回空集。 */
    private static java.util.Set<Integer> summaryDiffCols(JobRecord job) {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        try {
            Summary s = ResultFiles.readSummary(Path.of(job.resultDir));
            if (s != null && s.diffColFreq != null) out.addAll(s.diffColFreq.keySet());
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace("\n", "\\n").replace("\r", "\\r");
    }

    /** 空格可见符（␣）：原值的前导/尾随空格在 Markdown/HTML 中会被折叠，AI 采样值统一可视化为 ␣。 */
    static final String SPACE_MARK = "\u2423";

    /** Markdown 表格单元格：压平换行并转义竖线。 */
    private static String cell(String s) {
        return oneLine(s).replace("|", "\\|");
    }

    /** 主键展示：组合主键内部连接符（0x1F 不可见）→ " : "，便于识别各栏位边界。 */
    private static String keyCell(String key) {
        return cell(key == null ? "" : key.replace(com.textdiff.engine.Rules.KEY_SEP, " : "));
    }

    /** 原值展示：包「」并空格可视化（␣），空值显式标注（空）——保证补零/补空格差异在采样与报告中不被折叠。 */
    private static String valCell(String v) {
        if (v == null || v.isEmpty()) return "（空）";
        return "「" + cell(v).replace(" ", SPACE_MARK) + "」";
    }

    /**
     * 0-based 列号 → 字段名。优先源系统字段配置（bat_report_conf_field），次选规则解析到的表头，
     * 均无时回落"栏位N"。CTIS 虚拟子列（VBASE+）附 meta.dyn_cols 的完整列名（107-1B（数据项名称））。
     * 供主键/跳过栏位"列数+字段名"描述与差异栏位表使用。
     */
    public static java.util.Map<Integer, String> colNames(JobRecord job, CompareConfig cfg,
                                                           com.textdiff.store.FieldMapStore maps) {
        java.util.Map<Integer, String> out = new java.util.HashMap<>();
        for (int i = 0; i < cfg.columnNames.size(); i++) out.put(i, cfg.columnNames.get(i));
        if (maps != null) {
            String reportId = reportIdForJob(job, maps);
            if (reportId != null) {
                for (com.textdiff.store.FieldMaps.ReportField f : maps.fieldsFor(reportId)) {
                    out.putIfAbsent(f.colIndex(), f.fieldName());
                }
            }
        }
        if (job.resultDir != null && !job.resultDir.isBlank()) {
            try {
                com.textdiff.store.JobMeta meta =
                        com.textdiff.store.ResultFiles.readMeta(java.nio.file.Path.of(job.resultDir));
                if (meta != null && meta.dynCols != null) {
                    for (var d : meta.dynCols) out.put(d.index, d.name);
                }
            } catch (RuntimeException ignored) {
                // meta 缺失/损坏按无虚拟列处理
            }
        }
        return out;
    }

    /** 栏位展示前缀：真实列 "第N列 "；CTIS 虚拟子列已是完整名（107-1B（…））不加前缀。 */
    static String colPrefix(int col) {
        return col >= com.textdiff.engine.DynExpand.VBASE ? "" : "第" + (col + 1) + "列 ";
    }

    /** "共 N 列（第X列 字段A、第Y列 字段B…）"描述；空序列返回"无"。 */
    public static String describeCols(java.util.List<Integer> cols, java.util.Map<Integer, String> names) {
        if (cols == null || cols.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder("共 ").append(cols.size()).append(" 列（");
        for (int i = 0; i < cols.size(); i++) {
            int c = cols.get(i);
            if (i > 0) sb.append("、");
            sb.append("第").append(c + 1).append("列 ").append(names.getOrDefault(c, "栏位" + (c + 1)));
        }
        return sb.append("）").toString();
    }

    private static String intList(java.util.List<Integer> list) {
        if (list == null || list.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder();
        for (int c : list) sb.append(c).append(" ");
        return sb.toString().trim();
    }

    private static String nvl(String s) {
        return s == null || s.isBlank() ? "未知" : s;
    }

    /** 1-based 序列串工具（供模板占位符）。 */
    static final class ApiSeq {
        static String seq1based(java.util.List<Integer> cols) {
            if (cols == null || cols.isEmpty()) return "无";
            StringBuilder sb = new StringBuilder();
            for (int c : cols) sb.append(c + 1).append("/");
            return sb.substring(0, sb.length() - 1);
        }
    }
}
