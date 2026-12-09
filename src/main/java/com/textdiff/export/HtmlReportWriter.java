package com.textdiff.export;

import com.textdiff.store.JobMeta;
import org.commonmark.Extension;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.commonmark.ext.gfm.tables.TablesExtension;

import java.util.List;

/**
 * AI 对比分析报告 HTML 渲染（默认导出产物，随 ai_analysis.md 同目录同名 .html）。
 *
 * 自包含单文件：内联样式、无外部资源、可离线打开与直接打印（@media print 适配）。
 * 版式「账页墨蓝」：冷白纸面 + 墨蓝正文 + 账目细线，宋体系标题对齐银行核对报告语境；
 * 报头为视觉重心——报告名、两侧文件、数据事实条（总数/匹配/差异/单侧）与总体评判；
 * 正文为 AI 分析 Markdown（结论事实清单、主键异常、差异栏位分析、尾部事实表）。
 */
public final class HtmlReportWriter {
    private HtmlReportWriter() {}

    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(TablesExtension.create()))
            .build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder()
            .extensions(List.of(TablesExtension.create()))
            .build();

    public static String render(String title, JobMeta meta, String markdown) {
        return render(title, meta, markdown, "A", "B");
    }

    /** 来源名替换版（需求①别名）：报头两侧文件标签与事实条标签改用分区别名，缺省 A/B。 */
    public static String render(String title, JobMeta meta, String markdown, String srcA, String srcB) {
        String md = markdown == null ? "" : markdown;
        String[] lead = extractVerdict(md); // 【总体结论】/【最终评判】两行 → 报头；其余进正文
        Node doc = PARSER.parse(lead[2]);
        String body = RENDERER.render(doc);
        DiffGrade.Grade grade = meta == null ? null : DiffGrade.of(meta.totalA, meta.totalB);
        return template(title, meta, grade, lead[0], lead[1], body,
                srcA == null || srcA.isBlank() ? "A" : srcA.strip(),
                srcB == null || srcB.isBlank() ? "B" : srcB.strip());
    }

    /**
     * 提取正文中的结论行：【总体结论】一段话依据 与 【最终评判】等级（模板 v3.1 约定，位于 AI 生成提示/标题之后）。
     * 返回 {结论依据, 最终评判, 去除后的正文}；缺失时前两项为空串。
     */
    private static String[] extractVerdict(String md) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("(?m)^【(总体结论|最终评判)】(.*)$");
        String basis = "", verdict = "";
        java.util.List<String> drop = new java.util.ArrayList<>();
        java.util.regex.Matcher m = p.matcher(md);
        while (m.find()) {
            if (m.group(1).equals("总体结论") && basis.isEmpty()) {
                basis = m.group(2).strip();
                drop.add(java.util.regex.Matcher.quoteReplacement(m.group(0)));
            } else if (m.group(1).equals("最终评判") && verdict.isEmpty()) {
                verdict = m.group(2).strip();
                drop.add(java.util.regex.Matcher.quoteReplacement(m.group(0)));
            }
        }
        for (String d : drop) md = md.replace(d + "\n", "").replace(d, "");
        return new String[]{basis, verdict, md};
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String template(String title, JobMeta meta, DiffGrade.Grade grade,
                                   String basis, String verdict, String body, String srcA, String srcB) {
        String ta = meta == null ? "—" : String.valueOf(meta.totalA);
        String tb = meta == null ? "—" : String.valueOf(meta.totalB);
        String eq = meta == null ? "—" : String.valueOf(meta.equal);
        String df = meta == null ? "—" : String.valueOf(meta.diff);
        String oa = meta == null ? "—" : String.valueOf(meta.onlyA);
        String ob = meta == null ? "—" : String.valueOf(meta.onlyB);
        // 最终评判：优先 AI 判词（【最终评判】），与数值分级（DiffGrade）取更严重者，避免判词弱化真实差异规模
        String gradeLabel = grade == null ? "—" : grade.label();
        String finalLabel = pickSevere(gradeLabel, verdict.isEmpty() ? gradeLabel : verdict);
        String gradeCls = switch (finalLabel) {
            case "严重问题" -> "severe";
            case "差异明显" -> "mark";
            case "保持关注" -> "watch";
            default -> "ok";
        };
        String basisHtml = basis.isEmpty()
                ? ""
                : "<div class=\"basis\"><div class=\"basis-lbl\">结论依据</div><p>" + esc(basis) + "</p></div>";
        String condHtml = condGroupsHtml(meta);
        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>%s</title>
<style>
:root {
  --paper: #FBFBF9;      /* 冷白纸面 */
  --ink: #16324F;        /* 墨蓝正文 */
  --ink-soft: #5B6B7C;
  --ledger: #2456A6;     /* 账目蓝 */
  --rule: #E3E1DA;       /* 账线 */
  --bad: #B42318;
  --warn: #B54708;
  --ok: #067647;
  --panel: #F3F2ED;
}
* { box-sizing: border-box; }
body {
  margin: 0; background: var(--paper); color: var(--ink);
  font: 15px/1.85 "Source Han Sans SC", "PingFang SC", "Microsoft YaHei", system-ui, sans-serif;
}
.sheet { max-width: 78ch; margin: 0 auto; padding: 48px 32px 72px; }

/* 报头：报告的视觉重心——左侧账栏竖线 + 大号宋体报告名 */
header.masthead { border-left: 4px solid var(--ledger); padding-left: 22px; margin-bottom: 8px; }
header.masthead h1 {
  font-family: "Source Han Serif SC", "Noto Serif SC", "SimSun", serif;
  font-size: 27px; font-weight: 700; letter-spacing: .02em; margin: 0 0 8px;
}
header.masthead .files { color: var(--ink-soft); font-size: 13px; line-height: 1.7; }
header.masthead .files b { color: var(--ink); font-weight: 600; }

/* 数据事实条：六项事实固定一行（紧凑格，不换行） */
section.facts {
  display: flex; flex-wrap: nowrap; align-items: stretch; gap: 0;
  border-top: 1px solid var(--rule); border-bottom: 1px solid var(--rule);
  margin: 26px 0 0;
}
.facts .cell { flex: 1 1 0; min-width: 0; padding: 10px 8px 10px 0; text-align: center; }
.facts .num {
  font-size: 21px; font-weight: 700; font-variant-numeric: tabular-nums; line-height: 1.3;
}
.facts .lbl { font-size: 11.5px; color: var(--ink-soft); white-space: nowrap; }
.facts .sep { border-left: 1px solid var(--rule); }

/* 条件对比分组条：徽章 + 条件表达式 + 行数分布（仅开启条件对比的作业渲染） */
section.condrules {
  display: flex; gap: 10px; align-items: flex-start;
  border-bottom: 1px solid var(--rule); padding: 10px 0 12px;
}
.condrules .cr-lbl { flex: none; font-size: 12px; font-weight: 700; color: var(--ledger); padding-top: 4px; }
.condrules .cr-items { display: flex; flex-wrap: wrap; gap: 6px; }
.condrules .cr-item {
  font-size: 12px; color: var(--ink-soft); background: var(--panel);
  border: 1px solid var(--rule); border-radius: 3px; padding: 3px 9px; line-height: 1.7;
}
.condrules .cr-item b { color: var(--ink); }

/* 结论条：左侧结论依据（蓝框一段话），右侧最终评判（绿框） */
section.verdict {
  display: flex; flex-wrap: wrap; align-items: stretch; gap: 14px;
  border-bottom: 1px solid var(--rule);
  margin: 0 0 30px; padding: 14px 0 16px;
}
.verdict .basis {
  flex: 1 1 260px; min-width: 0; display: flex; gap: 10px; align-items: flex-start;
  border: 1px solid #C7D6EC; border-left: 4px solid var(--ledger);
  background: #F4F7FB; border-radius: 3px; padding: 9px 14px;
}
.verdict .basis-lbl { flex: none; font-size: 12px; font-weight: 700; color: var(--ledger); padding-top: 2px; }
.verdict .basis p { margin: 0; font-size: 13.5px; line-height: 1.75; }
.verdict .grade {
  flex: none; align-self: center; text-align: center;
  border: 1px solid #BFE3CC; border-radius: 3px; background: #F2FAF5;
  padding: 8px 18px; min-width: 132px;
}
.verdict .grade .lbl { font-size: 12px; color: var(--ink-soft); margin-bottom: 3px; }

.grade-badge { display: inline-block; font-size: 14px; font-weight: 700; padding: 3px 14px; border-radius: 3px; }
.grade-badge.ok { color: var(--ok); background: #EDF7F0; }
.grade-badge.watch { color: var(--warn); background: #FBF3E6; }
.grade-badge.mark { color: #932F10; background: #FAEBE0; }
.grade-badge.severe { color: var(--bad); background: #FBEAE8; }

/* 正文（AI Markdown 渲染）：结论清单 / 主键异常 / 表格 */
article h1, article h2, article h3 {
  font-family: "Source Han Serif SC", "Noto Serif SC", "SimSun", serif;
  font-weight: 700; line-height: 1.5; margin: 1.9em 0 .7em;
}
article h1 { font-size: 21px; }
article h2 { font-size: 19px; }
article h3 { font-size: 16.5px; }
article h1:first-child, article h2:first-child, article h3:first-child { margin-top: 0; }
article p, article li { max-width: 72ch; }
article ul, article ol { padding-left: 1.6em; margin: .8em 0; }
article li { margin: .3em 0; }
article li::marker { color: var(--ledger); }
article strong { font-weight: 700; }
article code {
  font-family: Consolas, "Courier New", monospace; font-size: .92em;
  background: var(--panel); padding: 1px 5px; border-radius: 3px;
}
article blockquote {
  margin: 1em 0; padding: 2px 0 2px 16px; border-left: 3px solid var(--rule);
  color: var(--ink-soft);
}
article hr { border: 0; border-top: 1px solid var(--rule); margin: 2.2em 0; }

/* 尾部事实表：账页表格（细线、隔行底、数位右对齐由内容自然呈现） */
article table { border-collapse: collapse; width: 100%%; margin: 1.2em 0; font-size: 13.5px; }
article th, article td { border: 1px solid var(--rule); padding: 7px 11px; text-align: left; vertical-align: top; }
article th { background: var(--panel); font-weight: 700; white-space: nowrap; }
article tbody tr:nth-child(even) { background: #F6F5F1; }

footer { margin-top: 48px; padding-top: 14px; border-top: 1px solid var(--rule);
         color: var(--ink-soft); font-size: 12px; }

@media print {
  body { background: #fff; font-size: 12.5px; }
  .sheet { max-width: none; padding: 0; }
  section.facts { break-inside: avoid; }
  article table { break-inside: auto; }
  article th, article td { border-color: #ccc; }
}
</style>
</head>
<body>
<div class="sheet">
  <header class="masthead">
    <h1>%s</h1>
    <div class="files">
      <div><b>%s</b>：%s</div>
      <div><b>%s</b>：%s</div>
    </div>
  </header>

  <section class="facts">
    <div class="cell"><div class="num">%s</div><div class="lbl">%s 侧记录</div></div>
    <div class="cell sep"><div class="num">%s</div><div class="lbl">%s 侧记录</div></div>
    <div class="cell sep"><div class="num">%s</div><div class="lbl">完全匹配</div></div>
    <div class="cell sep"><div class="num">%s</div><div class="lbl">有差异</div></div>
    <div class="cell sep"><div class="num">%s</div><div class="lbl">仅 %s 存在</div></div>
    <div class="cell sep"><div class="num">%s</div><div class="lbl">仅 %s 存在</div></div>
  </section>

%s
  <section class="verdict">
    %s
    <div class="grade"><div class="lbl">最终评判</div><span class="grade-badge %s">%s</span></div>
  </section>

  <article>
%s
  </article>

  <footer>TextDiffJava 对比分析报告 · 由 AI 生成的差异归纳，字段取值以对比结果为准</footer>
</div>
</body>
</html>
"""
                .formatted(esc(title), esc(title),
                        esc(srcA), esc(meta == null ? "" : meta.fileA),
                        esc(srcB), esc(meta == null ? "" : meta.fileB),
                        ta, esc(srcA), tb, esc(srcB), eq, df, oa, esc(srcA), ob, esc(srcB),
                        condHtml, basisHtml, gradeCls, esc(finalLabel),
                        body);
    }

    /** 条件对比分组条 HTML（仅开启条件对比的作业渲染）：徽章 + 条件表达式（合并覆盖规则）+ 行数/差异分布。 */
    private static String condGroupsHtml(JobMeta meta) {
        if (meta == null || meta.condGroups == null || meta.condGroups.isEmpty()) return "";
        com.textdiff.engine.CompareConfig cfg;
        try {
            cfg = com.textdiff.engine.Rules.parseLegacy(meta.configLine == null ? "" : meta.configLine,
                    " | ", "|||||");
        } catch (RuntimeException e) {
            return "";
        }
        if (!cfg.condEnabled()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("<section class=\"condrules\"><div class=\"cr-lbl\">条件对比</div><div class=\"cr-items\">");
        for (int gi = 0; gi < cfg.condGroups.size() && gi < meta.condGroups.size() - 1; gi++) {
            com.textdiff.engine.CondGroup g = cfg.condGroups.get(gi);
            JobMeta.CondStat st = meta.condGroups.get(gi);
            StringBuilder d = new StringBuilder();
            for (int si = 0; si < g.subRules().size(); si++) {
                com.textdiff.engine.CondGroup.SubRule sub = g.subRules().get(si);
                if (si > 0) d.append("；子规则 ");
                for (int pi = 0; pi < sub.predicates().size(); pi++) {
                    if (pi > 0) d.append("，");
                    d.append(sub.predicates().get(pi).toText());
                }
                d.append("；KEY=").append(seq1b(sub.keyColumns() != null ? sub.keyColumns() : cfg.keyColumns));
                var omit = sub.omitColumns() != null ? sub.omitColumns() : cfg.omitColumns;
                var ign = sub.ignoreColumns() != null ? sub.ignoreColumns() : cfg.ignoreColumns;
                if (omit != null && !omit.isEmpty()) d.append("；OMIT=").append(seq1b(omit));
                if (ign != null && !ign.isEmpty()) d.append("；IGN=").append(seq1b(ign));
            }
            sb.append("<span class=\"cr-item\"><b>COND").append(gi + 1).append("</b>");
            if (g.name() != null && !g.name().isEmpty()) sb.append("（").append(esc(g.name())).append("）");
            sb.append(' ').append(esc(d.toString()))
                    .append(" ｜ A侧行 ").append(st.aRows).append(" · 差异 ").append(st.diff)
                    .append("</span>");
        }
        JobMeta.CondStat def = meta.condGroups.get(meta.condGroups.size() - 1);
        sb.append("<span class=\"cr-item\"><b>默认</b> 顶层规则兜底 ｜ A侧行 ").append(def.aRows)
                .append(" · 差异 ").append(def.diff).append("</span>");
        sb.append("</div></section>");
        return sb.toString();
    }

    /** 0-based 列号 → 1-based "/" 序列。 */
    private static String seq1b(java.util.List<Integer> cols) {
        if (cols == null || cols.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int c : cols) {
            if (sb.length() > 0) sb.append('/');
            sb.append(c + 1);
        }
        return sb.toString();
    }

    /** 最终评判取 AI 判词与数值分级中更严重的一档（序越大越严重），避免 AI 判词弱化真实差异规模。 */
    private static String pickSevere(String a, String b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static int rank(String label) {
        return switch (label) {
            case "正常" -> 0;
            case "保持关注" -> 1;
            case "差异明显" -> 2;
            case "严重问题" -> 3;
            default -> -1;
        };
    }
}
