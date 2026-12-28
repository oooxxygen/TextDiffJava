package com.textdiff.controller;

import com.textdiff.config.AppPaths;
import com.textdiff.custom.CustomCompareService;
import com.textdiff.custom.CustomFormat;
import com.textdiff.custom.CustomFormatPayloads;
import com.textdiff.engine.JoinConfig;
import com.textdiff.engine.RowDiff;
import com.textdiff.export.CustomDiffCsv;
import com.textdiff.store.CustomFormatConfigStore;
import com.textdiff.store.CustomFormatSavedConfig;
import com.textdiff.store.JobMeta;
import com.textdiff.store.JobRecord;
import com.textdiff.store.JobStore;
import com.textdiff.store.Json;
import com.textdiff.store.ResultFiles;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * 【自定义格式对比】端点：非传统结构化文本（一段段报文，如 MT950）按用户指定的
 * 段起止匹配式 + 主键提取式做段解析与匹配的对比批次。
 * 提交 / 单作业摘要 / 段结果分页（section=segment，zone=all|equal|diff|unmatched_a|unmatched_b）/ 差异CSV。
 */
@RestController
@RequestMapping("/api")
public class CustomCompareController {
    private final JobStore store;
    private final CustomCompareService service;
    private final AppPaths paths;
    private final CustomFormatConfigStore configStore;

    public CustomCompareController(JobStore store, CustomCompareService service, AppPaths paths,
                                   CustomFormatConfigStore configStore) {
        this.store = store;
        this.service = service;
        this.paths = paths;
        this.configStore = configStore;
    }

    /**
     * 提交自定义格式对比批次：文本路径 A/B（目录按文件名配对，或单文件）
     * + 段起始/结束匹配式 + 主键提取式（均为正则；结束式与主键式可空）
     * + 可选 scene_sort 段内场次块排序配置（语法见 {@link com.textdiff.custom.SceneSorter}）。
     */
    @PostMapping("/custom-compare")
    public Map<String, Object> submit(@RequestBody Map<String, Object> body) throws Exception {
        String pa = str(body.get("dir_a"));
        String pb = str(body.get("dir_b"));
        if (pa == null || pa.isBlank() || pb == null || pb.isBlank()) {
            throw new IllegalArgumentException("缺少 dir_a / dir_b");
        }
        boolean joinKeysInBody = CustomFormatPayloads.JOIN_BODY_KEYS.stream().anyMatch(body::containsKey);
        JoinConfig join = CustomFormatPayloads.joinFromBody(body, joinKeysInBody);
        CustomFormat cfg = CustomFormat.of(str(body.get("start_pattern")),
                str(body.get("end_pattern")), str(body.get("key_pattern")),
                str(body.get("scene_sort")), join, str(body.get("conf_name")));
        var batch = service.submit(Path.of(pa), Path.of(pb), str(body.get("label")), cfg,
                str(body.get("source_a")), str(body.get("source_b")));
        List<String> ids = store.listJobs(batch.id).stream().map(j -> j.id).toList();
        return Map.of("batch_id", batch.id, "job_ids", ids);
    }

    /** 上传模式：A/B 两侧文本文件落盘 {@code uploads/customcmp/{id}/A|B}（保留原文件名配对）。 */
    @PostMapping("/custom-compare/upload")
    public Map<String, Object> upload(@RequestParam(value = "files_a", required = false) List<MultipartFile> filesA,
                                      @RequestParam(value = "files_b", required = false) List<MultipartFile> filesB)
            throws IOException {
        if (filesA == null || filesA.isEmpty() || filesB == null || filesB.isEmpty()) {
            throw new IllegalArgumentException("请上传 A / B 两侧文本文件");
        }
        String id = UUID.randomUUID().toString().substring(0, 8);
        Path root = paths.baseDir().resolve("uploads").resolve("customcmp").resolve(id);
        Path dirA = save(filesA, root.resolve("A"));
        Path dirB = save(filesB, root.resolve("B"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dir_a", dirA.toString());
        out.put("dir_b", dirB.toString());
        return out;
    }

    private static Path save(List<MultipartFile> files, Path dir) throws IOException {
        Files.createDirectories(dir);
        for (MultipartFile f : files) {
            String safe = Path.of(f.getOriginalFilename() == null ? "file" : f.getOriginalFilename())
                    .getFileName().toString();
            if (safe.isBlank()) safe = "file";
            try (var in = f.getInputStream()) {
                Files.copy(in, dir.resolve(safe), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return dir;
    }

    /** 单作业摘要（含 CustomSummary：段数/匹配统计/主键未命中/残行/配置回显）。 */
    @GetMapping("/custom-jobs/{id}/summary")
    public Map<String, Object> summary(@PathVariable String id) {
        Map<String, Object> out = service.summaryView(require(id).id);
        if (out == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "作业不存在: " + id);
        return out;
    }

    /** 段结果分页：zone=all|equal|diff|unmatched_a|unmatched_b；q 按主键模糊过滤。 */
    @GetMapping("/custom-jobs/{id}/result")
    public Map<String, Object> result(@PathVariable String id,
                                      @RequestParam(required = false) String section,
                                      @RequestParam(required = false) String zone,
                                      @RequestParam(defaultValue = "0") long offset,
                                      @RequestParam(defaultValue = "50") long limit,
                                      @RequestParam(required = false) String q) {
        JobRecord job = require(id);
        if (limit > 500) limit = 500;
        Path file = Path.of(job.resultDir).resolve(ResultFiles.RESULT_JSONL);
        Predicate<RowDiff> filter = ResultFiles.NO_FILTER;
        if ((section != null && !section.isBlank()) || (q != null && !q.isBlank())) {
            filter = r -> {
                if (section != null && !section.isBlank() && !section.equals(r.section)) return false;
                if (q != null && !q.isBlank() && !r.key.contains(q)) return false;
                return true;
            };
        }
        ResultFiles.Page page = ResultFiles.readPage(file, zone, offset, limit, filter);
        return Map.of("rows", ApiViews.rowViews(page.rows()), "total", page.total());
    }

    /** 差异 CSV：仅有差异段（一条差异行一行）与单侧段（整段一条）。 */
    @GetMapping("/custom-jobs/{id}/export")
    public ResponseEntity<byte[]> exportJob(@PathVariable String id) {
        JobRecord job = require(id);
        Path dir = tmpDir().resolve("customjob_" + id + "_" + System.nanoTime());
        Path out = dir.resolve(exportBase(job) + "_段差异.csv");
        List<RowDiff> rows = new ArrayList<>();
        try (var stream = ResultFiles.stream(Path.of(job.resultDir).resolve(ResultFiles.RESULT_JSONL))) {
            stream.forEach(rows::add);
        }
        JobMeta meta = null;
        try {
            meta = ResultFiles.readMeta(Path.of(job.resultDir));
        } catch (RuntimeException ignored) {
            // 无 meta.json 时按无关联导出
        }
        CustomDiffCsv.write(out, rows, meta == null ? null : meta.join);
        return download(out, "text/csv;charset=UTF-8");
    }

    // ---- 自定义格式对比命名配置（独立存储 custom_format_configs.jsonl） ----

    /** 全部命名配置（扁平 join_* 字段，便于前端载入/编辑）。 */
    @GetMapping("/custom-configs")
    public Map<String, Object> listConfigs() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CustomFormatSavedConfig c : configStore.all()) out.add(savedView(c));
        return Map.of("configs", out);
    }

    @GetMapping("/custom-configs/get")
    public Map<String, Object> getConfig(@RequestParam String nickname) {
        CustomFormatSavedConfig c = configStore.get(nickname);
        if (c == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "配置不存在: " + nickname);
        return Map.of("config", savedView(c));
    }

    @PostMapping("/custom-configs")
    public Map<String, Object> saveConfig(@RequestBody Map<String, Object> body) {
        CustomFormatSavedConfig c = parseSavedConfig(body);
        CustomFormatSavedConfig saved = configStore.save(c);
        return Map.of("config", savedView(saved));
    }

    @DeleteMapping("/custom-configs")
    public Map<String, Object> deleteConfig(@RequestParam String nickname) {
        return Map.of("deleted", configStore.delete(nickname));
    }

    /** 导出命名配置 JSON（{"configs":[...]}）。 */
    @GetMapping("/custom-configs/export")
    public ResponseEntity<byte[]> exportConfigs() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (CustomFormatSavedConfig c : configStore.all()) list.add(savedView(c));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configs", list);
        byte[] bytes = Json.write(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"custom_format_configs.json\"")
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(bytes);
    }

    /** 导入命名配置（全部校验通过后按 nickname 合并覆盖；任何校验失败不落盘）。 */
    @SuppressWarnings("unchecked")
    @PostMapping("/custom-configs/import")
    public Map<String, Object> importConfigs(@RequestBody Map<String, Object> body) {
        Object raw = body.get("configs");
        if (!(raw instanceof List<?> list)) throw new IllegalArgumentException("导入失败: 缺少 configs 列表");
        List<CustomFormatSavedConfig> parsed = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> mm)) throw new IllegalArgumentException("导入失败: configs 项不是对象");
            Map<String, Object> m = (Map<String, Object>) mm;
            String nick = str(m.get("nickname"));
            try {
                parsed.add(parseSavedConfig(m));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("导入失败: " + (nick == null ? "" : nick) + ": "
                        + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        for (CustomFormatSavedConfig c : parsed) configStore.save(c);
        return Map.of("imported", parsed.size(), "total", configStore.all().size());
    }

    /** 请求体/导入项 → 已校验的命名配置（nickname 必填；正则/关联配置非法抛 IAE）。 */
    private static CustomFormatSavedConfig parseSavedConfig(Map<String, Object> body) {
        String nickname = str(body.get("nickname"));
        if (nickname == null || nickname.isBlank()) throw new IllegalArgumentException("配置名称不能为空");
        String nick = nickname.strip();
        boolean joinKeysInBody = CustomFormatPayloads.JOIN_BODY_KEYS.stream().anyMatch(body::containsKey);
        JoinConfig join = CustomFormatPayloads.joinFromBody(body, joinKeysInBody);
        CustomFormat f = CustomFormat.of(str(body.get("start_pattern")), str(body.get("end_pattern")),
                str(body.get("key_pattern")), str(body.get("scene_sort")), join, nick);
        return new CustomFormatSavedConfig(nick, f.startPattern(), f.endPattern(), f.keyPattern(),
                f.sceneSort(), nz(str(body.get("source_a"))), nz(str(body.get("source_b"))),
                nz(str(body.get("label"))), f.join(), 0);
    }

    /** 命名配置 → 扁平视图（含 join echo 字段）。 */
    private static Map<String, Object> savedView(CustomFormatSavedConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nickname", c.nickname());
        m.put("start_pattern", c.startPattern());
        m.put("end_pattern", c.endPattern());
        m.put("key_pattern", c.keyPattern());
        m.put("scene_sort", c.sceneSort());
        m.put("source_a", c.sourceA());
        m.put("source_b", c.sourceB());
        m.put("label", c.label());
        m.putAll(CustomFormatPayloads.joinEcho(c.join()));
        m.put("updated_at", c.updatedAt());
        return m;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // ---- helpers ----

    private static String exportBase(JobRecord job) {
        String name = job.label != null && !job.label.isEmpty() ? job.label : job.nickname;
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private ResponseEntity<byte[]> download(Path file, String mediaType) {
        try {
            byte[] body = Files.readAllBytes(file);
            delete(file.getParent());
            return ResponseEntity.ok()
                    .header("Content-Disposition", "attachment; filename*=UTF-8''"
                            + urlEncode(file.getFileName().toString()))
                    .contentType(MediaType.parseMediaType(mediaType))
                    .body(body);
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "导出读取失败");
        }
    }

    private Path tmpDir() {
        try {
            return Files.createDirectories(paths.baseDir().resolve("tmp-export"));
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "临时目录创建失败");
        }
    }

    private static void delete(Path dir) {
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (java.io.IOException ignored) {
                }
            });
        } catch (java.io.IOException ignored) {
        }
    }

    private static String urlEncode(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }

    private JobRecord require(String id) {
        JobRecord job = store.getJob(id);
        if (job == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "作业不存在: " + id);
        if (!CustomCompareService.JOB_TYPE.equals(job.jobType)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "非自定义格式对比作业: " + id);
        }
        return job;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
