package com.textdiff.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 知识库存取（configs/ai-knowledge.json，{"next_id":N,"entries":[...]}）。
 * 无状态读改写（仿 ConfigController 的 .conf 文件操作模式）：每次方法调用重读文件，
 * 手工编辑与页面 CRUD 即时互通；写走 tmp + ATOMIC_MOVE（回退 REPLACE_EXISTING）。
 * 文件缺失/损坏按空库容错（仿 ConfigLockService 状态文件损坏按未锁闭处理），
 * 下一次写入即以内存态重建文件。ID 从 next_id 自增（K-%03d），删除不复用。
 */
public final class KnowledgeStore {
    public static final String FILE_NAME = "ai-knowledge.json";

    /** 文件外层结构（next_id 保证 ID 永不复用，含手工加条目撞号时跳号）。 */
    public record Data(int nextId, List<KnowledgeEntry> entries) {
        public Data {
            entries = entries == null ? new ArrayList<>() : new ArrayList<>(entries);
        }
    }

    private KnowledgeStore() {}

    public static Path file(Path configsDir) {
        return configsDir.resolve(FILE_NAME);
    }

    public static Data load(Path configsDir) {
        Path f = file(configsDir);
        if (!Files.isRegularFile(f)) return new Data(1, new ArrayList<>());
        try {
            Data d = Json.read(Files.readString(f, StandardCharsets.UTF_8), Data.class);
            return d == null ? new Data(1, new ArrayList<>())
                    : new Data(Math.max(1, d.nextId()), d.entries());
        } catch (RuntimeException | IOException e) {
            // 单文件损坏按空库处理，不阻塞页面与渲染（仿 ConfigLockService 容错惯例）
            return new Data(1, new ArrayList<>());
        }
    }

    /** 新增条目：分配 ID、补登记日期；返回含最终字段值的条目。 */
    public static synchronized KnowledgeEntry create(Path configsDir, KnowledgeEntry draft) {
        Data d = load(configsDir);
        KnowledgeEntry base = normalize(draft);
        int n = nextId(d);
        KnowledgeEntry e = base.withId(String.format("K-%03d", n))
                .withRegisteredAt(blank(draft.registeredAt()) ? LocalDate.now().toString()
                        : draft.registeredAt().strip());
        List<KnowledgeEntry> list = new ArrayList<>(d.entries());
        list.add(e);
        save(configsDir, new Data(Math.max(d.nextId(), n + 1), list));
        return e;
    }

    /** 更新条目（ID 不变，登记日期空则保留原值）；未知 ID 返回 null。 */
    public static synchronized KnowledgeEntry update(Path configsDir, String id, KnowledgeEntry draft) {
        Data d = load(configsDir);
        List<KnowledgeEntry> out = new ArrayList<>();
        KnowledgeEntry updated = null;
        for (KnowledgeEntry e : d.entries()) {
            if (e.id().equals(id)) {
                updated = normalize(draft).withId(id)
                        .withRegisteredAt(blank(draft.registeredAt()) ? e.registeredAt()
                                : draft.registeredAt().strip());
                out.add(updated);
            } else {
                out.add(e);
            }
        }
        if (updated == null) return null;
        save(configsDir, new Data(d.nextId(), out));
        return updated;
    }

    /** 删除条目；未知 ID 返回 false。 */
    public static synchronized boolean delete(Path configsDir, String id) {
        Data d = load(configsDir);
        List<KnowledgeEntry> out = d.entries().stream().filter(e -> !e.id().equals(id)).toList();
        if (out.size() == d.entries().size()) return false;
        save(configsDir, new Data(d.nextId(), new ArrayList<>(out)));
        return true;
    }

    /** 适用范围过滤：全局条目（scopeNick 空）+ scopeNick 忽略大小写等于裸昵称的条目，保持登记顺序。 */
    public static List<KnowledgeEntry> entriesFor(List<KnowledgeEntry> entries, String bareNick) {
        String nick = bareNick == null ? "" : bareNick.strip();
        List<KnowledgeEntry> out = new ArrayList<>();
        for (KnowledgeEntry e : entries) {
            if (e.global() || e.scopeNick().equalsIgnoreCase(nick)) out.add(e);
        }
        return out;
    }

    /** 校验 + 规范化（去空白、scopeNick 空→""、id 置空由调用方分配）。非法昵称抛 IllegalArgumentException（控制器转 400）。 */
    private static KnowledgeEntry normalize(KnowledgeEntry draft) {
        if (draft == null || blank(draft.title())) {
            throw new IllegalArgumentException("条目标题不能为空");
        }
        String scope = draft.scopeNick() == null ? "" : draft.scopeNick().strip();
        if (!scope.isEmpty() && !scope.matches("[\\w.\\-\\u4e00-\\u9fff]+")) {
            throw new IllegalArgumentException("非法适用范围昵称: " + scope);
        }
        return new KnowledgeEntry("", draft.title().strip(), scope,
                nvl(draft.pattern()), nvl(draft.verdict()), nvl(draft.action()),
                nvl(draft.basis()), draft.registeredAt() == null ? "" : draft.registeredAt().strip());
    }

    private static int nextId(Data d) {
        Set<String> used = new HashSet<>();
        for (KnowledgeEntry e : d.entries()) used.add(e.id());
        int n = Math.max(1, d.nextId());
        while (used.contains(String.format("K-%03d", n))) n++;
        return n;
    }

    private static void save(Path configsDir, Data d) {
        try {
            Files.createDirectories(configsDir);
            Path f = file(configsDir);
            Path tmp = f.resolveSibling(FILE_NAME + ".tmp");
            Files.writeString(tmp, Json.write(d), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("知识库写入失败", e);
        }
    }

    private static String nvl(String s) {
        return s == null ? "" : s.strip();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
