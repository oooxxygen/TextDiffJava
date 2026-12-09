package com.textdiff.controller;

import com.textdiff.config.ConfigLockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 配置锁闭后台强校验（防前端绕过）：锁闭开启时，无论前端是否拦截，
 * 后端对所有会写本地配置的接口一律 423；查询类接口与锁闭开关本身不受影响。
 */
@SpringBootTest
@AutoConfigureMockMvc
class ConfigLockGuardTest {

    @Autowired MockMvc mvc;
    @Autowired ConfigLockService lock;

    private static Boolean originalLocked;

    @AfterEach
    void restore() throws Exception {
        if (originalLocked != null) lock.setLocked(originalLocked);
        originalLocked = null;
    }

    @Test
    void lockedWritesRejectedQueriesPass() throws Exception {
        originalLocked = lock.isLocked();
        lock.setLocked(true);
        try {
            // 配置写：全部 423（绕过前端直接打接口同样被拒）
            mvc.perform(post("/api/configs").contentType("application/json")
                            .content("{\"nickname\":\"guardtest\"}"))
                    .andExpect(status().is(423));
            mvc.perform(delete("/api/configs?nickname=全等场景"))
                    .andExpect(status().is(423));
            mvc.perform(post("/api/config-files").contentType("application/json")
                            .content("{\"name\":\"guardtest\"}"))
                    .andExpect(status().is(423));
            mvc.perform(post("/api/compare-groups").contentType("application/json")
                            .content("{\"name\":\"guardtest\"}"))
                    .andExpect(status().is(423));
            mvc.perform(post("/api/settings/ai").contentType("application/json").content("{}"))
                    .andExpect(status().is(423));
            mvc.perform(post("/api/textline-configs").contentType("application/json").content("{}"))
                    .andExpect(status().is(423));
            // 查询与锁闭开关不受影响
            mvc.perform(get("/api/configs/manage")).andExpect(status().isOk());
            mvc.perform(get("/api/config-files")).andExpect(status().isOk());
            mvc.perform(get("/api/config-lock")).andExpect(status().isOk());
            // 解除锁闭需要正确密钥；随后写恢复 200 级（非 423）
            mvc.perform(post("/api/config-lock").contentType("application/json")
                            .content("{\"action\":\"unlock\",\"key\":\"wrong\"}"))
                    .andExpect(status().isBadRequest());
            mvc.perform(post("/api/config-lock").contentType("application/json")
                            .content("{\"action\":\"unlock\",\"key\":\"330e2dcc7cce4a3da57d7295fb189daf\"}"))
                    .andExpect(status().isOk());
            originalLocked = false;
            mvc.perform(get("/api/config-lock")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.locked").value(false));
        } finally {
            // 测试退出前复位为未锁闭（避免影响其他用例）
            lock.setLocked(false);
            originalLocked = false;
        }
    }
}
