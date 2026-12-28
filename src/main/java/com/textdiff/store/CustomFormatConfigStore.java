package com.textdiff.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * 自定义格式对比命名配置存储：{@code store/custom_format_configs.jsonl} 事实来源。
 * 配置量小（手工维护），纯 JSONL 每次全量原子重写（与 TextLineConfigStore 同构）。
 */
public final class CustomFormatConfigStore implements AutoCloseable {
    private final Path file;
    private final LinkedHashMap<String, CustomFormatSavedConfig> byNick = new LinkedHashMap<>();

    public CustomFormatConfigStore(Path storeDir) {
        this.file = storeDir.resolve("custom_format_configs.jsonl");
        load();
    }

    private void load() {
        if (!Files.isRegularFile(file)) return;
        try (var br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    CustomFormatSavedConfig c = Json.read(line, CustomFormatSavedConfig.class);
                    if (!c.nickname().isEmpty()) byNick.put(c.nickname(), c);
                } catch (RuntimeException e) {
                    System.err.println("[custom-format-config] 坏行跳过: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            System.err.println("[custom-format-config] 读取失败: " + e);
        }
    }

    /** 全部配置（落库顺序）。 */
    public synchronized ArrayList<CustomFormatSavedConfig> all() {
        return new ArrayList<>(byNick.values());
    }

    public synchronized CustomFormatSavedConfig get(String nickname) {
        return nickname == null ? null : byNick.get(nickname.strip());
    }

    public synchronized CustomFormatSavedConfig save(CustomFormatSavedConfig c) {
        CustomFormatSavedConfig fixed = new CustomFormatSavedConfig(c.nickname(), c.startPattern(),
                c.endPattern(), c.keyPattern(), c.sceneSort(), c.sourceA(), c.sourceB(), c.label(),
                c.join(), System.currentTimeMillis() / 1000);
        byNick.put(fixed.nickname(), fixed);
        persist();
        return fixed;
    }

    public synchronized boolean delete(String nickname) {
        boolean removed = byNick.remove(nickname == null ? "" : nickname.strip()) != null;
        if (removed) persist();
        return removed;
    }

    /** 原子重写：临时文件 + ATOMIC_MOVE。 */
    private void persist() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (var bw = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                for (CustomFormatSavedConfig c : byNick.values()) {
                    bw.write(Json.write(c));
                    bw.write("\n");
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("自定义格式对比配置持久化失败: " + file, e);
        }
    }

    @Override
    public synchronized void close() {
        // JSONL 即时落盘，无后台资源
    }
}
