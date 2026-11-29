package com.textdiff.config;

import java.io.BufferedReader;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

/** config.ini 加载 + 环境变量覆盖；优先级 env > ini > default。对等 Python config.py。
 *  首次启动（ini 不存在）自动生成带注释的默认配置文件。
 *  可热更新：界面保存（AI 接入 / 并发度）直接改内存值并写回 ini（保留注释），无需重启。 */
public final class AppConfig {
    private volatile ServerConfig server;
    private volatile EngineConfig engine;
    private volatile StoreConfig store;
    private volatile AiConfig ai;
    /** JVM 运行参数（config.ini [jvm] jvm_opts）：启动脚本读取注入，保存后重启生效。 */
    private volatile String jvmOpts = "";
    private final Path iniPath;

    public AppConfig(ServerConfig server, EngineConfig engine, StoreConfig store, AiConfig ai) {
        this(server, engine, store, ai, null);
    }

    public AppConfig(ServerConfig server, EngineConfig engine, StoreConfig store, AiConfig ai, Path iniPath) {
        this.server = server;
        this.engine = engine;
        this.store = store;
        this.ai = ai;
        this.iniPath = iniPath;
    }

    public ServerConfig server() { return server; }
    public EngineConfig engine() { return engine; }
    public StoreConfig store()   { return store; }
    public AiConfig ai()         { return ai; }
    public String jvmOpts()      { return jvmOpts; }

    /** JVM 运行参数写入 config.ini [jvm] jvm_opts（启动脚本重启时读取注入；运行中 JVM 不可变更）。 */
    public void updateJvmOpts(String opts) {
        this.jvmOpts = opts == null ? "" : opts.strip();
        if (iniPath != null) {
            setIniValue(iniPath, "jvm", "jvm_opts", jvmOpts);
        }
    }

    /** AI 配置热更新：改内存值（此后 AiClient/AiAnalyzer 立即按新值调用）并写回 ini [ai] 段。 */
    public void updateAi(AiConfig next) {
        this.ai = next;
        if (iniPath != null) {
            setIniValue(iniPath, "ai", "enabled", String.valueOf(next.enabled()));
            setIniValue(iniPath, "ai", "base_url", next.baseUrl() == null ? "" : next.baseUrl());
            setIniValue(iniPath, "ai", "api_key", next.apiKey() == null ? "" : next.apiKey());
            setIniValue(iniPath, "ai", "model", next.model() == null ? "" : next.model());
            setIniValue(iniPath, "ai", "protocol", next.protocol() == null ? "openai" : next.protocol());
            setIniValue(iniPath, "ai", "timeout", String.valueOf(next.timeoutSeconds()));
            setIniValue(iniPath, "ai", "max-concurrency", String.valueOf(next.maxConcurrency()));
        }
    }

    /** 对比线程池上限热更新：改内存值并写回 ini [engine] 段（各线程池由调用方同步 resize）。 */
    public void updateEngineMaxThreads(int maxThreads) {
        this.engine = new EngineConfig(maxThreads, engine.maxInMemoryBytes(),
                engine.extractDir(), engine.preExtractCount());
        if (iniPath != null) {
            setIniValue(iniPath, "engine", "max-threads", String.valueOf(maxThreads));
        }
    }

    /** 预解压设置热更新：改内存值并写回 ini [engine] 段（ExtractService 下一轮调度即按新值运行）。 */
    public void updateExtractSettings(String extractDir, int preExtractCount) {
        this.engine = new EngineConfig(engine.maxThreads(), engine.maxInMemoryBytes(),
                extractDir, preExtractCount);
        if (iniPath != null) {
            setIniValue(iniPath, "engine", "extract-dir", engine.extractDir());
            setIniValue(iniPath, "engine", "pre-extract-count", String.valueOf(engine.preExtractCount()));
        }
    }

    public static AppConfig load(Path iniPath, Function<String, String> env) {
        ensureDefaultIni(iniPath);
        Map<String, Map<String, String>> ini = parseIni(iniPath);
        Map<String, String> srv = ini.getOrDefault("server", Map.of());
        Map<String, String> eng = ini.getOrDefault("engine", Map.of());
        Map<String, String> sto = ini.getOrDefault("store", Map.of());

        String host = pick(env.apply("TEXTDIFF_HOST"), srv.get("host"), "0.0.0.0");
        int port = Integer.parseInt(pick(env.apply("TEXTDIFF_PORT"), srv.get("port"), "8080"));

        EngineConfig defEng = EngineConfig.defaults();
        int maxThreads = Integer.parseInt(
                pick(env.apply("TEXTDIFF_MAX_THREADS"), eng.get("max-threads"),
                        String.valueOf(defEng.maxThreads())));
        long maxInMemoryBytes = Long.parseLong(
                pick(env.apply("TEXTDIFF_MAX_IN_MEMORY_BYTES"), eng.get("in-memory-bytes"),
                        String.valueOf(defEng.maxInMemoryBytes())));
        String extractDir = pick(env.apply("TEXTDIFF_EXTRACT_DIR"), eng.get("extract-dir"),
                defEng.extractDir());
        int preExtractCount = parseIntOrDefault(pick(env.apply("TEXTDIFF_PRE_EXTRACT_COUNT"),
                eng.get("pre-extract-count"), String.valueOf(defEng.preExtractCount())),
                defEng.preExtractCount());

        boolean storeEnabled = Boolean.parseBoolean(
                pick(env.apply("TEXTDIFF_STORE_ENABLED"), sto.get("enabled"), "true"));

        Map<String, String> aiSec = ini.getOrDefault("ai", Map.of());
        Map<String, String> jvmSec = ini.getOrDefault("jvm", Map.of());
        AiConfig ai = new AiConfig(
                Boolean.parseBoolean(pick(env.apply("TEXTDIFF_AI_ENABLED"), aiSec.get("enabled"), "false")),
                pick(env.apply("TEXTDIFF_AI_PROTOCOL"), aiSec.get("protocol"), "openai"),
                pick(env.apply("TEXTDIFF_AI_BASE_URL"), aiSec.get("base_url"), ""),
                pick(env.apply("TEXTDIFF_AI_API_KEY"), aiSec.get("api_key"), ""),
                pick(env.apply("TEXTDIFF_AI_MODEL"), aiSec.get("model"), ""),
                Integer.parseInt(pick(env.apply("TEXTDIFF_AI_TIMEOUT"), aiSec.get("timeout"), "60")),
                Long.parseLong(pick(env.apply("TEXTDIFF_AI_MAX_PROMPT_CHARS"), aiSec.get("max-prompt-chars"),
                        "120000")),
                Integer.parseInt(pick(env.apply("TEXTDIFF_AI_RETRIES"), aiSec.get("retries"), "3")),
                Long.parseLong(pick(env.apply("TEXTDIFF_AI_RETRY_BACKOFF_MS"), aiSec.get("retry-backoff-ms"),
                        "2000")),
                Integer.parseInt(pick(env.apply("TEXTDIFF_AI_MAX_CONCURRENCY"), aiSec.get("max-concurrency"),
                        "2")),
                Boolean.parseBoolean(pick(env.apply("TEXTDIFF_AI_KNOWLEDGE_ENABLED"),
                        aiSec.get("knowledge-enabled"), "false")),
                parseKnowledgeNicks(pick(env.apply("TEXTDIFF_AI_KNOWLEDGE_NICKS"),
                        aiSec.get("knowledge-nicks"), "")));

        AppConfig cfg = new AppConfig(new ServerConfig(host, port),
                new EngineConfig(maxThreads, maxInMemoryBytes, extractDir, preExtractCount),
                new StoreConfig(storeEnabled), ai, iniPath);
        cfg.jvmOpts = pick(null, jvmSec.get("jvm_opts"), "");
        return cfg;
    }

    private static int parseIntOrDefault(String v, int def) {
        try {
            return Integer.parseInt(v.strip());
        } catch (RuntimeException e) {
            return def;
        }
    }

    /**
     * AI 归纳分析（OpenAI 兼容 /chat/completions 或 Anthropic 原生 /v1/messages）。
     * maxPromptChars：提示词字符预算（超限自动压缩重渲，适配 ≤256K 小上下文窗口）；
     * retries / retryBackoffMs：弱网容错重试次数与退避基数（指数退避）；
     * maxConcurrency：批量任务并行时同时调用 AI 的最大并发数（保护调用方服务）。
     */
    public record AiConfig(boolean enabled, String protocol, String baseUrl, String apiKey, String model,
                           int timeoutSeconds, long maxPromptChars, int retries, long retryBackoffMs,
                           int maxConcurrency, boolean knowledgeEnabled, List<String> knowledgeNicks) {
        /** 兼容旧 5 参构造（测试/外部调用）。 */
        public AiConfig(boolean enabled, String baseUrl, String apiKey, String model, int timeoutSeconds) {
            this(enabled, "openai", baseUrl, apiKey, model, timeoutSeconds, 120000, 3, 2000, 2);
        }

        /** 兼容旧 8 参构造（未引入并发度前的全参形式）。 */
        public AiConfig(boolean enabled, String baseUrl, String apiKey, String model, int timeoutSeconds,
                        long maxPromptChars, int retries, long retryBackoffMs) {
            this(enabled, "openai", baseUrl, apiKey, model, timeoutSeconds, maxPromptChars,
                    retries, retryBackoffMs, 2);
        }

        /** 兼容旧 9 参构造（未引入 protocol 前的全参形式）。 */
        public AiConfig(boolean enabled, String baseUrl, String apiKey, String model, int timeoutSeconds,
                        long maxPromptChars, int retries, long retryBackoffMs, int maxConcurrency) {
            this(enabled, "openai", baseUrl, apiKey, model, timeoutSeconds, maxPromptChars,
                    retries, retryBackoffMs, maxConcurrency, false, List.of());
        }

        /** 兼容旧 10 参构造（未引入知识关联分析开关前的全参形式）。 */
        public AiConfig(boolean enabled, String protocol, String baseUrl, String apiKey, String model,
                        int timeoutSeconds, long maxPromptChars, int retries, long retryBackoffMs,
                        int maxConcurrency) {
            this(enabled, protocol, baseUrl, apiKey, model, timeoutSeconds, maxPromptChars,
                    retries, retryBackoffMs, maxConcurrency, false, List.of());
        }

        public boolean usable() {
            return enabled && baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank();
        }

        /** 知识关联分析门禁：总开关开启且裸昵称命中白名单（忽略大小写）。 */
        public boolean knowledgeApplies(String bareNick) {
            if (!knowledgeEnabled || bareNick == null) return false;
            String n = bareNick.strip();
            return knowledgeNicks.stream().anyMatch(s -> s.equalsIgnoreCase(n));
        }
    }

    /** 白名单解析：逗号/中文逗号分隔，去空白去空段。 */
    static List<String> parseKnowledgeNicks(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return java.util.Arrays.stream(raw.split("[,，]"))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** 就地更新 ini 键值（保留注释与键序；键不存在时插入到所在段末尾）。 */
    static void setIniValue(Path path, String section, String key, String value) {
        try {
            List<String> lines = Files.isRegularFile(path)
                    ? Files.readAllLines(path) : new ArrayList<>(List.of("[" + section + "]"));
            String cur = "";
            int secStart = -1, keyLine = -1, secEnd = lines.size();
            for (int i = 0; i < lines.size(); i++) {
                String t = lines.get(i).trim();
                if (t.startsWith("[") && t.endsWith("]")) {
                    if (cur.equals(section)) { secEnd = i; break; }
                    cur = t.substring(1, t.length() - 1).trim();
                    if (cur.equals(section)) { secStart = i; secEnd = lines.size(); }
                } else if (cur.equals(section) && secStart >= 0) {
                    int eq = t.indexOf('=');
                    if (eq > 0 && t.substring(0, eq).trim().equals(key)) { keyLine = i; break; }
                }
            }
            if (secStart < 0) { // 段不存在：追加到文件尾
                lines.add("");
                lines.add("[" + section + "]");
                lines.add(key + " = " + value);
            } else if (keyLine >= 0) {
                lines.set(keyLine, key + " = " + value);
            } else {
                lines.add(secEnd, key + " = " + value);
            }
            Files.createDirectories(path.getParent() == null ? Path.of(".") : path.getParent());
            Files.write(path, lines);
        } catch (Exception e) {
            System.err.println("[config] 写回配置失败（内存值已更新）: " + e.getMessage());
        }
    }

    private static String pick(String env, String ini, String def) {
        if (env != null && !env.isBlank()) return env.trim();
        if (ini != null && !ini.isBlank()) return ini.trim();
        return def;
    }

    /** 首次启动生成默认 ini（填充内置默认值与注释，供用户自行修改）；已有文件绝不覆盖。 */
    private static void ensureDefaultIni(Path path) {
        if (path == null || Files.isRegularFile(path)) return;
        EngineConfig defEng = EngineConfig.defaults();
        String tpl = """
                # TextDiff 配置文件（界面「设置」页保存即改这里并即时生效；也可直接编辑本文件，保存后重启生效）

                [server]
                # 监听地址与端口
                host = 0.0.0.0
                port = 8080

                [engine]
                # 后台对比线程池上限 / 单作业内存态最大字节数（超出自动落盘）
                max-threads = %d
                in-memory-bytes = %d

                [store]
                # H2 双写镜像开关（false = 纯文件模式，查询仍可用但无数据库表）
                enabled = true

                [jvm]
                # JVM 运行参数：启动脚本在进程启动时读取本键注入（修改保存后需重启服务生效）；
                # 空 = 仅使用内置缺省（-XX:MaxRAMPercentage=50.0 -XX:+HeapDumpOnOutOfMemoryError）。
                # 示例：jvm_opts = -Xmx4g
                jvm_opts =

                [ai]
                # AI 归纳分析（协议：openai = OpenAI 兼容 /chat/completions；anthropic = Anthropic 原生 /v1/messages）
                enabled = false
                protocol = openai
                base_url =
                api_key =
                model =
                # 单次请求超时（秒）；生成完整分析报告需 ≥300（Flash 级模型对大文件也要 1–4 分钟）
                timeout = 300
                # 提示词字符预算：超限自动压缩重渲，适配小上下文窗口（建议 ≤ 上下文窗口 token 数 × 2）
                max-prompt-chars = 120000
                # 弱网容错：瞬时错误（超时/5xx/429）重试次数与退避基数（指数退避）
                retries = 3
                retry-backoff-ms = 2000
                # AI 任务并发上限：批量作业并行完成时同时调用 AI 的最大并发数（个人 API 额度建议 1，防止触发账户限流）
                max-concurrency = 1
                # 知识关联分析：总开关开启且裸昵称命中白名单时，该对比的结果页出现「关联知识分析」
                # （独立知识模板 + 知识库条目注入，不影响原 AI 归纳分析链路；修改后重启生效）
                knowledge-enabled = false
                # 白名单：对比配置裸昵称，逗号分隔（空 = 不对任何对比开启）
                knowledge-nicks =
                """.formatted(defEng.maxThreads(), defEng.maxInMemoryBytes());
        try {
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(path, tpl);
            System.out.println("[config] 已生成默认配置文件: " + path.toAbsolutePath()
                    + "（请按需修改后重启生效）");
        } catch (Exception e) {
            System.err.println("[config] 默认配置文件生成失败（按内置默认值继续运行）: " + e.getMessage());
        }
    }

    private static Map<String, Map<String, String>> parseIni(Path path) {
        Map<String, Map<String, String>> out = new HashMap<>();
        if (path == null || !Files.isRegularFile(path)) return out;
        String section = "";
        try (BufferedReader r = Files.newBufferedReader(path)) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length() - 1).trim();
                    out.computeIfAbsent(section, k -> new HashMap<>());
                } else {
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        out.computeIfAbsent(section, k -> new HashMap<>())
                           .put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                    }
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("读取配置失败: " + path, e);
        }
        return out;
    }
}
