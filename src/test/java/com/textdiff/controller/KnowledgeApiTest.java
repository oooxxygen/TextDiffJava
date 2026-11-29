package com.textdiff.controller;

import com.textdiff.store.JobRecord;
import com.textdiff.store.JobStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 知识库管理端点（/api/knowledge CRUD + 锁闭 423）与知识关联分析触发门禁：
 * CRUD 全流程、标题/适用范围校验 400、未知 ID 404、锁闭 423 写拦截（GET 放行）、
 * AI 未启用时 analyze-knowledge 门禁 503（先于白名单判断）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class KnowledgeApiTest {

    /** 出厂默认管理密钥（ConfigLockService.DEFAULT_ADMIN_KEY，包私有此处字面量对齐）。 */
    private static final String DEFAULT_KEY = "330e2dcc7cce4a3da57d7295fb189daf";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JobStore store;

    private static String utf8(String body) {
        return body;
    }

    private byte[] json(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void crudFlow() throws Exception {
        // 新增（自动 ID + 登记日期）：全局 + 昵称专属各一条
        mvc.perform(post("/api/knowledge").contentType("application/json;charset=UTF-8")
                        .content(json(utf8("{\"title\":\"时间戳平移\",\"scope_nick\":\"\",\"pattern\":\"yyyyMMddHHmmss 形态\","
                                + "\"verdict\":\"已知表示差异\",\"action\":\"归入已知项\",\"basis\":\"复核确认\"}"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("K-001"))
                .andExpect(jsonPath("$.registered_at").isNotEmpty())
                .andExpect(jsonPath("$.scope_nick").value(""));
        mvc.perform(post("/api/knowledge").contentType("application/json;charset=UTF-8")
                        .content(json(utf8("{\"title\":\"专属规则\",\"scope_nick\":\"客户信息表\"}"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("K-002"))
                .andExpect(jsonPath("$.scope_nick").value("客户信息表"));
        // 更新：ID 不变、字段生效
        mvc.perform(put("/api/knowledge/K-001").contentType("application/json;charset=UTF-8")
                        .content(json(utf8("{\"title\":\"时间戳平移（改）\",\"scope_nick\":\"\",\"pattern\":\"p2\","
                                + "\"verdict\":\"已知表示差异\",\"action\":\"仅供参考\",\"basis\":\"b\"}"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("K-001"))
                .andExpect(jsonPath("$.title").value("时间戳平移（改）"))
                .andExpect(jsonPath("$.action").value("仅供参考"));
        // 列表回显（含开关状态）
        String list = mvc.perform(get("/api/knowledge"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").exists())
                .andExpect(jsonPath("$.nicks").isArray())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(list.contains("时间戳平移（改）") && list.contains("专属规则"), list);
        // 删除 + 未知 ID 404
        mvc.perform(delete("/api/knowledge/K-002"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
        mvc.perform(delete("/api/knowledge/K-002")).andExpect(status().isNotFound());
        mvc.perform(put("/api/knowledge/K-002").contentType("application/json;charset=UTF-8")
                        .content(json("{\"title\":\"x\"}")))
                .andExpect(status().isNotFound());
    }

    @Test
    void validationRejectsBadInput() throws Exception {
        mvc.perform(post("/api/knowledge").contentType("application/json;charset=UTF-8")
                        .content(json(utf8("{\"title\":\"\"}"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/knowledge").contentType("application/json;charset=UTF-8")
                        .content(json(utf8("{\"title\":\"坏\",\"scope_nick\":\"a/b\"}"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void lockedWriteRejected423() throws Exception {
        try {
            mvc.perform(post("/api/config-lock").contentType("application/json")
                            .content(json("{\"action\":\"lock\",\"key\":\"" + DEFAULT_KEY + "\"}")))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/knowledge").contentType("application/json;charset=UTF-8")
                            .content(json(utf8("{\"title\":\"锁闭中\"}"))))
                    .andExpect(status().isLocked())
                    .andExpect(jsonPath("$.detail").exists());
            mvc.perform(get("/api/knowledge")).andExpect(status().isOk()); // 查询不受限
        } finally {
            mvc.perform(post("/api/config-lock").contentType("application/json")
                            .content(json("{\"action\":\"unlock\",\"key\":\"" + DEFAULT_KEY + "\"}")))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void analyzeKnowledgeGatesAndEcho() throws Exception {
        JobRecord job = new JobRecord("jKBGate", "bKB", "KB昵称", "KB昵称:*.txt:KEYSEQ=1", "a.txt", "b.txt",
                baseDir().resolve("results").resolve("jKBGate-fake").toString());
        job.status = JobRecord.DONE;
        store.saveJob(job);
        try {
            // 测试环境 config.ini 默认 AI 未启用 → 门禁 503（先于白名单判断）
            mvc.perform(post("/api/jobs/jKBGate/analyze-knowledge"))
                    .andExpect(status().isServiceUnavailable());
            // 未知作业 404
            mvc.perform(post("/api/jobs/no-such-job/analyze-knowledge"))
                    .andExpect(status().isNotFound());
            // 已有报告回显（未分析过 → exists=false）
            mvc.perform(get("/api/jobs/jKBGate/knowledge-analysis"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.exists").value(false));
        } finally {
            store.deleteJob("jKBGate");
        }
    }

    private Path baseDir() throws Exception {
        return Path.of(System.getProperty("textdiff.base.dir"));
    }
}
