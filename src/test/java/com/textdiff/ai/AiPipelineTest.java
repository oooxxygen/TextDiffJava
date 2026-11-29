package com.textdiff.ai;

import com.sun.net.httpserver.HttpServer;
import com.textdiff.engine.CompareConfig;
import com.textdiff.engine.RowDiff;
import com.textdiff.engine.Rules;
import com.textdiff.engine.Status;
import com.textdiff.engine.Summary;
import com.textdiff.store.JobMeta;
import com.textdiff.store.JobRecord;
import com.textdiff.store.KnowledgeEntry;
import com.textdiff.store.KnowledgeStore;
import com.textdiff.store.ResultFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiPipelineTest {

    private static void writeResult(Path dir) throws Exception {
        try (var sink = ResultFiles.JsonlSink.create(dir.resolve(ResultFiles.RESULT_JSONL))) {
            sink.addRow(RowDiff.equal("k1", Status.SECTION_DATA, new String[]{"k1", "2024-01-01", "x"}));
            sink.addRow(RowDiff.diff("k2", Status.SECTION_DATA,
                    new String[]{"k2", "2024-01-01", "100"},
                    new String[]{"k2", "2024-02-01", "101"}, new int[]{1, 2}));
            sink.addRow(RowDiff.diff("k3", Status.SECTION_DATA,
                    new String[]{"k3", "2024-01-02", "100"},
                    new String[]{"k3", "2024-02-02", "101"}, new int[]{1, 2}));
        }
    }

    @Test
    void extractorFindsPatterns(@TempDir Path dir) throws Exception {
        writeResult(dir);
        var f = DiffFeatureExtractor.extract(dir.resolve(ResultFiles.RESULT_JSONL));
        assertEquals(2, f.columns.size());
        var c1 = f.columns.get(1); // 日期列
        assertEquals(2, c1.count);
        assertEquals(2, c1.dateShaped);
        assertTrue(c1.commonPrefix.startsWith("2024-0"));
        var c2 = f.columns.get(2); // 数值 +1
        assertEquals(2, c2.numericPairs);
        assertEquals("+1", c2.numericDeltaMode);
    }

    @Test
    void promptRenderingFillsAllPlaceholders(@TempDir Path dir) throws Exception {
        writeResult(dir);
        Summary s = new Summary();
        s.totalA = 3;
        s.diff = 2;
        s.diffColFreq.put(1, 2L);
        s.diffColFreq.put(2, 2L);
        JobRecord job = new JobRecord("j1", "b1", "样例", "NICK:*.txt:KEYSEQ=1", "a.txt", "b.txt",
                dir.toString());
        JobMeta meta = ResultFiles.buildMeta(job, "utf-8", "utf-8", s);
        ResultFiles.writeMeta(dir, meta);
        Path prompt = PromptRenderer.render(dir, job, meta, s, null, null);
        String text = Files.readString(prompt, StandardCharsets.UTF_8);
        assertFalse(text.contains("{{")); // 占位符全部填充
        assertTrue(text.contains("2024-01-01")); // 采样值对
        assertTrue(text.contains("+1")); // 数值差规律
        assertTrue(text.contains("KEYSEQ=1"));
        assertTrue(text.contains("主键均能唯一定位记录"));
        assertTrue(text.contains("| 主键 | A 值 | B 值 |"), "差异明细表头");
        assertTrue(text.contains("模板版本：v3"), "v3 模板版本号");
        assertTrue(text.contains("默认值/占位值差异"), "v3 分类规程存在");
        assertTrue(text.contains("A→B 模式分布（**全量统计**"), "全量模式统计段");
        assertTrue(text.contains("### 第2列"), "采样节列号 1-based");
    }

    @Test
    void noDiffOmitsDynamicSection(@TempDir Path dir) throws Exception {
        try (var sink = ResultFiles.JsonlSink.create(dir.resolve(ResultFiles.RESULT_JSONL))) {
            sink.addRow(RowDiff.equal("k1", Status.SECTION_DATA, new String[]{"k1", "1"}));
        }
        Summary s = new Summary();
        s.totalA = 1;
        s.equal = 1;
        JobRecord job = new JobRecord("j2", "b1", "n", "NICK:*.txt:KEYSEQ=1", "a", "b", dir.toString());
        Path prompt = PromptRenderer.render(dir, job, null, s, null, null);
        String text = Files.readString(prompt, StandardCharsets.UTF_8);
        assertTrue(text.contains("无差异列") || text.contains("动态分析部分省略"));
    }

    @Test
    void aiCallProducesMarkdownAnalysis(@TempDir Path dir) throws Exception {
        writeResult(dir);
        Summary s = new Summary();
        s.diff = 2;
        s.diffColFreq.put(1, 2L);
        JobRecord job = new JobRecord("jAI", "b1", "昵称A", "NICK:*.txt:KEYSEQ=1",
                dir.resolve("01A3020D.v01").toString(), "b", dir.toString());
        job.status = JobRecord.DONE;
        ResultFiles.writeSummary(dir, s);

        String reply = """
                ## 整体结论
                日期列整体后移一个月，金额 +1。
                ```json
                {"overall":"日期位移+数值递增","columns":[{"col":1,"name":"日期","pattern":"整体 +1 月",
                "cause":"账期重算","confidence":"high"}],"causes":["账期切换"],
                "suggestions":["用 REPLACE 规范化日期"],"candidate_replace":[]}
                ```""";
        // 假 OpenAI 兼容服务
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String body = "{\"choices\":[{\"message\":{\"content\":"
                    + com.textdiff.store.Json.MAPPER.writeValueAsString(reply) + "}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        int port = server.getAddress().getPort();

        // 通过环境变量模拟 [ai] 配置
        var cfg = AppConfigFake.ai(true, "http://127.0.0.1:" + port + "/v1", "sk-test",
                "test-model", 5);

        var store = new com.textdiff.store.FileJobStore(dir.resolve("store"));
        store.saveJob(job);
        // 字段映射：归属组 + 栏位属性（字段名/类型/长度）
        var maps = new com.textdiff.store.FieldMapStore(dir.resolve("fmaps"), false);
        maps.importAll(
                java.util.List.of(new com.textdiff.store.FieldMaps.ReportType(
                        "R1", "01A3020D.v01", "T0-222", "bocs_cif", "t.csv", 1L)),
                java.util.List.of(new com.textdiff.store.FieldMaps.ReportField(
                        "R1", 0, "字段甲", "LCHAR,0", "1")),
                java.util.List.of("f.csv"));
        try {
            var analyzer = new AiAnalyzer(store, cfg, new com.textdiff.config.AppPaths(dir, dir), null, maps);
            analyzer.analyze("jAI");

            assertEquals("done", store.getJob("jAI").aiStatus);
            Path md = dir.resolve("ai_analysis.md");
            assertTrue(Files.exists(md), "应产出 ai_analysis.md");
            assertFalse(Files.exists(dir.resolve("ai_analysis.json")), "不再产出 JSON 产物");
            String text = Files.readString(md, StandardCharsets.UTF_8);
            // 开头 AI 生成提示
            assertTrue(text.startsWith("> 🤖 本文件由 AI 自动生成"), text.substring(0, 60));
            assertTrue(text.contains("模型：test-model"));
            // 一级标题：[归属组]文件昵称_实际文件名（* 为文件名非法字符，标题保留原文）
            assertTrue(text.contains("\n# [bocs_cif]昵称A_01A3020D.v01\n"));
            assertTrue(text.contains("整体后移"));
            // 栏位属性附录
            assertTrue(text.contains("## 附：栏位属性（源系统字段配置）"));
            assertTrue(text.contains("字段甲"));
            assertTrue(Files.exists(dir.resolve("prompt.md")));
            String prompt = Files.readString(dir.resolve("prompt.md"), StandardCharsets.UTF_8);
            assertTrue(prompt.contains("栏位属性（源系统字段配置）"), "提示词应含栏位属性段");
            assertTrue(prompt.contains("LCHAR,0"));
        } finally {
            maps.close();
        }
        server.stop(0);
    }

    /** 测试辅助：手动构造 AppConfig（避免依赖 ini 文件）。 */
    static final class AppConfigFake {
        static com.textdiff.config.AppConfig ai(boolean enabled, String baseUrl, String key,
                                                String model, int timeout) {
            return new com.textdiff.config.AppConfig(
                    new com.textdiff.config.ServerConfig("127.0.0.1", 0),
                    com.textdiff.config.EngineConfig.defaults(),
                    new com.textdiff.config.StoreConfig(false),
                    new com.textdiff.config.AppConfig.AiConfig(enabled, baseUrl, key, model, timeout));
        }
    }

    // ---- 知识关联分析（独立链路）：新模板渲染 + 原链路零侵入 ----

    @Test
    void knowledgeRenderingInjectsEntriesAndLeavesOriginalUntouched(@TempDir Path dir) throws Exception {
        writeResult(dir);
        Summary s = new Summary();
        s.totalA = 3;
        s.diff = 2;
        s.diffColFreq.put(1, 2L);
        JobRecord job = new JobRecord("jK", "b1", "样例", "NICK:*.txt:KEYSEQ=1", "a.txt", "b.txt",
                dir.toString());
        JobMeta meta = ResultFiles.buildMeta(job, "utf-8", "utf-8", s);
        ResultFiles.writeMeta(dir, meta);
        Path configs = dir.resolve("configs");
        KnowledgeStore.create(configs, new KnowledgeEntry("", "时间戳平移", "", "yyyyMMddHHmmss 形态",
                "已知表示差异", "归入已知项", "复核确认", ""));
        KnowledgeStore.create(configs, new KnowledgeEntry("", "专属规则", "NICK", "值形态",
                "已知默认值差异", "归入已知项", "依据", ""));

        Path kp = PromptRenderer.renderKnowledge(dir, job, meta, s, configs, null, PromptRenderer.Budget.FULL);
        assertEquals(dir.resolve("knowledge-prompt.md"), kp);
        String text = Files.readString(kp, StandardCharsets.UTF_8);
        assertFalse(text.contains("{{"), "占位符全部填充");
        assertTrue(text.contains("知识关联分析提示词模板 v1.0"), "知识模板标识");
        assertTrue(text.contains("已知项与背景知识（人工登记知识库）"));
        assertTrue(text.contains("【全局知识】"));
        assertTrue(text.contains("【昵称 NICK 专属知识】"));
        assertTrue(text.contains("K-001"));
        assertTrue(text.contains("K-002"));
        assertTrue(text.contains("五、已知项命中汇总"), "报告第五节格式");
        assertTrue(text.contains("宁可新报，不可漏报"), "使用规则块");

        // 原链路零侵入：render 产物 prompt.md 无知识节、模板版本仍是 v3.1
        Path p = PromptRenderer.render(dir, job, meta, s, configs, null);
        String original = Files.readString(p, StandardCharsets.UTF_8);
        assertFalse(original.contains("已知项与背景知识"), "原链路不注入知识库");
        assertFalse(original.contains("知识库使用规则"));
        assertTrue(original.contains("模板版本：v3.1"));
    }

    @Test
    void knowledgeEmptyShowsNote(@TempDir Path dir) throws Exception {
        writeResult(dir);
        Summary s = new Summary();
        s.totalA = 1;
        s.equal = 1;
        JobRecord job = new JobRecord("jK2", "b1", "n", "NICK:*.txt:KEYSEQ=1", "a", "b", dir.toString());
        Path configs = dir.resolve("configs");
        Path kp = PromptRenderer.renderKnowledge(dir, job, null, s, configs, null, PromptRenderer.Budget.FULL);
        String text = Files.readString(kp, StandardCharsets.UTF_8);
        assertTrue(text.contains("尚无适用条目"), "空库占位说明");
        assertTrue(text.contains("（知识库无命中）"), "报告第五节空命中约定");
    }

    @Test
    void bareNicknameFallsBackThroughComposite(@TempDir Path dir) {
        JobRecord withLine = new JobRecord("j1", "b1", "样例", "NICK:*.txt:KEYSEQ=1", "a", "b", dir.toString());
        assertEquals("NICK", PromptRenderer.bareNickname(withLine));
        JobRecord composite = new JobRecord("j2", "b1", "NICK · a.txt", "", "a", "b", dir.toString());
        assertEquals("NICK", PromptRenderer.bareNickname(composite), "复合昵称（昵称 · 文件名）取首段");
        assertEquals("", PromptRenderer.bareNickname(null));
    }

    @Test
    void analyzeKnowledgeProducesParallelArtifacts(@TempDir Path dir) throws Exception {
        writeResult(dir);
        Summary s = new Summary();
        s.diff = 2;
        s.diffColFreq.put(1, 2L);
        JobRecord job = new JobRecord("jKB", "b1", "昵称A", "NICK:*.txt:KEYSEQ=1",
                dir.resolve("01A3020D.v01").toString(), "b", dir.toString());
        job.status = JobRecord.DONE;
        job.aiStatus = "done"; // 模拟原链路已有产物：新链路不得触碰
        ResultFiles.writeSummary(dir, s);

        String reply = "## 五、已知项命中汇总\n\n| 条目ID | 命中栏位 | 命中次数 | 命中说明 |\n|---|---|---|---|\n"
                + "| K-001 | 第2列 | 2 | 日期平移 |";
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            String body = "{\"choices\":[{\"message\":{\"content\":"
                    + com.textdiff.store.Json.MAPPER.writeValueAsString(reply) + "}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        int port = server.getAddress().getPort();

        var aiCfg = new com.textdiff.config.AppConfig.AiConfig(true, "openai",
                "http://127.0.0.1:" + port + "/v1", "sk-test", "test-model", 5, 120000L, 3, 2000L, 2,
                true, java.util.List.of("NICK"));
        var cfg = new com.textdiff.config.AppConfig(
                new com.textdiff.config.ServerConfig("127.0.0.1", 0),
                com.textdiff.config.EngineConfig.defaults(),
                new com.textdiff.config.StoreConfig(false), aiCfg);

        var store = new com.textdiff.store.FileJobStore(dir.resolve("store"));
        store.saveJob(job);
        var maps = new com.textdiff.store.FieldMapStore(dir.resolve("fmaps"), false);
        try {
            KnowledgeStore.create(dir.resolve("configs"),
                    new KnowledgeEntry("", "全局条目", "", "形态", "已知表示差异", "归入已知项", "依据", ""));
            var analyzer = new AiAnalyzer(store, cfg, new com.textdiff.config.AppPaths(dir, dir), null, maps);
            String content = analyzer.analyzeKnowledge("jKB");

            assertTrue(content.contains("已知项命中汇总"));
            assertTrue(Files.exists(dir.resolve(AiAnalyzer.KNOWLEDGE_ANALYSIS_FILE)), "知识关联分析产物落盘");
            String kp = Files.readString(dir.resolve("knowledge-prompt.md"), StandardCharsets.UTF_8);
            assertTrue(kp.contains("K-001"), "知识库条目注入");
            assertTrue(kp.contains("知识关联分析提示词模板 v1.0"));
            assertFalse(kp.contains("{{"));
            assertFalse(Files.exists(dir.resolve("ai_analysis.md")), "原链路产物不受影响");
            assertEquals("done", store.getJob("jKB").aiStatus, "新链路不触碰 aiStatus");
        } finally {
            maps.close();
        }
        server.stop(0);
    }
}
