package com.textdiff.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置锁闭（🔒）测试：不启动 Spring，@TempDir + 直接 new。
 * <p>覆盖三层契约：
 * <ul>
 *   <li>{@link ConfigWriteGuard#isBlocked} 路径矩阵——锁闭下拦截一切配置写（settings/configs/config-files/
 *       charset-map/ctis-dyn/discard/compare-groups/split/textline-configs），而<b>作业重跑类端点
 *       （jobs/report-jobs/custom-jobs/textline-jobs 的 rerun·rerun-nicknames）与发起对比必须放行</b>
 *       （需求：无论是否锁闭都支持结果页当前页重跑，仅持久化保存受限）；</li>
 *   <li>{@link ConfigWriteGuard#preHandle}——未锁闭全放行；锁闭中命中前缀回 423 JSON，豁免（config-lock /
 *       settings/ai/test）与重跑放行；</li>
 *   <li>{@link ConfigLockService}——首启生成 base64 密钥文件、verifyKey 字面量比对、锁闭状态原子落盘且
 *       重启（重新 init）保持。</li>
 * </ul>
 */
class ConfigLockGuardTest {

    @TempDir
    Path tempDir;

    private Path keyFile;
    private Path stateFile;
    private ConfigLockService lock;

    @BeforeEach
    void setUp() {
        keyFile = tempDir.resolve("configs").resolve(".admin_key");
        stateFile = tempDir.resolve("configs").resolve(".lock_state.json");
        lock = new ConfigLockService(keyFile, stateFile);
        lock.init();
    }

    // ---- isBlocked：路径矩阵 ----

    @Test
    void getNeverBlocked() {
        for (String p : new String[]{"/api/configs", "/api/config-files", "/api/settings/ai",
                "/api/textline-configs", "/api/config-lock"}) {
            assertFalse(ConfigWriteGuard.isBlocked("GET", p), "查询不应拦截: " + p);
        }
    }

    @Test
    void lockedPrefixesBlockedForAllWriteMethods() {
        for (String p : new String[]{"/api/configs", "/api/configs/import-excel", "/api/config-files",
                "/api/config-files/foo.conf", "/api/settings/ai", "/api/settings/runtime",
                "/api/settings/jvm", "/api/settings/extract", "/api/settings/tasks",
                "/api/charset-map/import", "/api/ctis-dyn/import", "/api/discard-fields",
                "/api/compare-groups", "/api/split-configs", "/api/textline-configs"}) {
            for (String m : new String[]{"POST", "PUT", "DELETE", "PATCH"}) {
                assertTrue(ConfigWriteGuard.isBlocked(m, p), m + " " + p + " 锁闭下应拦截");
            }
        }
    }

    /** 需求核心：锁闭只拦配置持久化写，不拦作业重跑/发起对比（结果页当前页重跑始终可用）。 */
    @Test
    void rerunAndCompareAlwaysAllowed() {
        for (String p : new String[]{"/api/jobs/j1/rerun", "/api/jobs/j1/rerun-nicknames",
                "/api/report-jobs/j1/rerun", "/api/custom-jobs/j1/rerun-nicknames",
                "/api/textline-jobs/j1/rerun-nicknames", "/api/compare", "/api/batch-compare"}) {
            assertFalse(ConfigWriteGuard.isBlocked("POST", p), "重跑/发起对比不应拦截: " + p);
        }
    }

    @Test
    void exemptPathsAllowed() {
        assertFalse(ConfigWriteGuard.isBlocked("POST", "/api/config-lock"), "锁闭开关本身必须放行（否则无法解锁）");
        assertFalse(ConfigWriteGuard.isBlocked("POST", "/api/settings/ai/test"), "连接测试不落盘应放行");
    }

    @Test
    void nonApiOrUnknownPathsAllowed() {
        assertFalse(ConfigWriteGuard.isBlocked("POST", "/api/jobs/j1/label"));
        assertFalse(ConfigWriteGuard.isBlocked("POST", null));
        assertFalse(ConfigWriteGuard.isBlocked(null, "/api/configs"));
    }

    // ---- preHandle：拦截器行为 ----

    private static MockHttpServletRequest req(String method, String uri) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setMethod(method);
        r.setRequestURI(uri);
        return r;
    }

    @Test
    void preHandlePassesEverythingWhenUnlocked() throws Exception {
        ConfigWriteGuard guard = new ConfigWriteGuard(lock);
        assertTrue(guard.preHandle(req("POST", "/api/configs"), new MockHttpServletResponse(), null));
        assertTrue(guard.preHandle(req("POST", "/api/jobs/j1/rerun"), new MockHttpServletResponse(), null));
    }

    @Test
    void preHandleBlocksConfigWritesWith423WhenLocked() throws Exception {
        lock.setLocked(true);
        ConfigWriteGuard guard = new ConfigWriteGuard(lock);
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertFalse(guard.preHandle(req("POST", "/api/configs"), res, null));
        assertEquals(423, res.getStatus());
        assertTrue(res.getContentAsString(StandardCharsets.UTF_8).contains("配置已锁闭"), "423 响应体应带提示");
    }

    @Test
    void preHandleStillPassesRerunAndExemptWhenLocked() throws Exception {
        lock.setLocked(true);
        ConfigWriteGuard guard = new ConfigWriteGuard(lock);
        assertTrue(guard.preHandle(req("POST", "/api/jobs/j1/rerun"), new MockHttpServletResponse(), null),
                "锁闭下重跑必须放行（结果页重跑不受锁闭限制）");
        assertTrue(guard.preHandle(req("POST", "/api/config-lock"), new MockHttpServletResponse(), null),
                "锁闭下解锁开关必须放行");
    }

    // ---- ConfigLockService：密钥与状态持久化 ----

    @Test
    void initWritesDefaultKeyAndVerifyKeyMatchesLiteral() throws IOException {
        String stored = Files.readString(keyFile, StandardCharsets.UTF_8).strip();
        assertEquals(ConfigLockService.DEFAULT_ADMIN_KEY,
                new String(Base64.getDecoder().decode(stored), StandardCharsets.UTF_8),
                "首启密钥文件 = 出厂默认密钥的 base64");
        assertTrue(lock.verifyKey(ConfigLockService.DEFAULT_ADMIN_KEY));
        assertFalse(lock.verifyKey("wrong-key"));
        assertFalse(lock.verifyKey("  "));
    }

    @Test
    void lockedStatePersistsAcrossRestart() throws IOException {
        assertFalse(lock.isLocked());
        lock.setLocked(true);
        assertTrue(Files.readString(stateFile, StandardCharsets.UTF_8).contains("\"locked\" : true"));
        // 模拟重启：新实例重新 init，状态保持锁闭
        ConfigLockService restarted = new ConfigLockService(keyFile, stateFile);
        restarted.init();
        assertTrue(restarted.isLocked(), "锁闭状态应持久化（重启保持）");
        restarted.setLocked(false);
        assertFalse(restarted.isLocked());
    }
}
