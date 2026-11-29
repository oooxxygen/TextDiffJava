package com.textdiff.controller;

import com.textdiff.config.AppConfig;
import com.textdiff.config.AppPaths;
import com.textdiff.store.KnowledgeEntry;
import com.textdiff.store.KnowledgeStore;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 知识库管理端点（知识关联分析的人工登记知识）：CRUD + 注入状态回显。
 * 写操作纳入配置锁闭强校验（ConfigWriteGuard 423）；校验失败 400，未知 ID 404，统一 {"detail":...}。
 */
@RestController
@RequestMapping("/api")
public class KnowledgeController {
    private final AppPaths paths;
    private final AppConfig appConfig;

    public KnowledgeController(AppPaths paths, AppConfig appConfig) {
        this.paths = paths;
        this.appConfig = appConfig;
    }

    /** 条目全量 + 注入开关状态：{enabled, nicks, entries}（管理页状态卡与结果页按钮共用）。 */
    @GetMapping("/knowledge")
    public Map<String, Object> knowledge() {
        KnowledgeStore.Data d = KnowledgeStore.load(paths.configsDir());
        return Map.of("enabled", appConfig.ai().knowledgeEnabled(),
                "nicks", appConfig.ai().knowledgeNicks(),
                "entries", d.entries());
    }

    @PostMapping("/knowledge")
    public KnowledgeEntry create(@RequestBody KnowledgeEntry body) {
        return KnowledgeStore.create(paths.configsDir(), body);
    }

    @PutMapping("/knowledge/{id}")
    public KnowledgeEntry update(@PathVariable String id, @RequestBody KnowledgeEntry body) {
        KnowledgeEntry e = KnowledgeStore.update(paths.configsDir(), id, body);
        if (e == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识条目不存在: " + id);
        return e;
    }

    @DeleteMapping("/knowledge/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        if (!KnowledgeStore.delete(paths.configsDir(), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识条目不存在: " + id);
        }
        return Map.of("ok", true);
    }
}
