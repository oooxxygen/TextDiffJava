package com.textdiff.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 知识库存取：ID 自增不复用、更新保留登记日期、损坏容错、适用范围过滤与校验。 */
class KnowledgeStoreTest {

    private static KnowledgeEntry draft(String title, String scopeNick) {
        return new KnowledgeEntry("", title, scopeNick, "特征", "已知表示差异", "归入已知项", "依据", "");
    }

    @Test
    void createAssignsIncrementingIdsAndDate(@TempDir Path dir) {
        KnowledgeEntry e1 = KnowledgeStore.create(dir, draft("甲", ""));
        KnowledgeEntry e2 = KnowledgeStore.create(dir, draft("乙", "客户信息表"));
        assertEquals("K-001", e1.id());
        assertEquals("K-002", e2.id());
        assertFalse(e1.registeredAt().isBlank(), "登记日期自动填当天");
        KnowledgeStore.Data d = KnowledgeStore.load(dir);
        assertEquals(2, d.entries().size());
        assertEquals(3, d.nextId());
    }

    @Test
    void deletedIdsAreNeverReused(@TempDir Path dir) {
        KnowledgeStore.create(dir, draft("甲", ""));
        KnowledgeStore.create(dir, draft("乙", ""));
        assertTrue(KnowledgeStore.delete(dir, "K-002"));
        assertFalse(KnowledgeStore.delete(dir, "K-002"), "重复删除返回 false");
        KnowledgeEntry e = KnowledgeStore.create(dir, draft("丙", ""));
        assertEquals("K-003", e.id(), "删除不复用 ID（报告可长期引用）");
    }

    @Test
    void updateKeepsIdAndRegistrationDate(@TempDir Path dir) {
        KnowledgeEntry e = KnowledgeStore.create(dir, draft("甲", ""));
        KnowledgeEntry u = KnowledgeStore.update(dir, e.id(),
                new KnowledgeEntry("", "甲改", "", "新特征", "新判定", "仅供参考", "新依据", ""));
        assertNotNull(u);
        assertEquals(e.id(), u.id(), "ID 不变");
        assertEquals("甲改", u.title());
        assertEquals(e.registeredAt(), u.registeredAt(), "登记日期空则保留原值");
        assertNull(KnowledgeStore.update(dir, "K-999", draft("无", "")), "未知 ID 返回 null");
    }

    @Test
    void corruptFileTreatedAsEmptyThenRebuilt(@TempDir Path dir) throws Exception {
        Files.writeString(KnowledgeStore.file(dir), "not json {");
        KnowledgeStore.Data d = KnowledgeStore.load(dir);
        assertTrue(d.entries().isEmpty(), "损坏按空库容错");
        assertEquals(1, d.nextId());
        KnowledgeEntry e = KnowledgeStore.create(dir, draft("重建", ""));
        assertEquals("K-001", e.id());
        assertEquals(1, KnowledgeStore.load(dir).entries().size());
    }

    @Test
    void missingFileIsEmpty(@TempDir Path dir) {
        assertFalse(Files.exists(KnowledgeStore.file(dir)));
        assertTrue(KnowledgeStore.load(dir).entries().isEmpty());
    }

    @Test
    void entriesForFiltersGlobalAndScope(@TempDir Path dir) {
        KnowledgeStore.create(dir, draft("全局", ""));
        KnowledgeStore.create(dir, draft("专属", "客户信息表"));
        KnowledgeStore.create(dir, draft("别家", "其他表"));
        KnowledgeStore.create(dir, draft("英文昵称", "ABC"));
        List<KnowledgeEntry> hit = KnowledgeStore.entriesFor(
                KnowledgeStore.load(dir).entries(), "客户信息表");
        assertEquals(2, hit.size());
        assertEquals("全局", hit.get(0).title());
        assertEquals("专属", hit.get(1).title());
        // 裸昵称匹配忽略大小写
        assertEquals(2, KnowledgeStore.entriesFor(
                KnowledgeStore.load(dir).entries(), "abc").size(), "ABC 以小写查询仍命中");
    }

    @Test
    void illegalScopeAndBlankTitleRejected(@TempDir Path dir) {
        assertThrows(IllegalArgumentException.class, () -> KnowledgeStore.create(dir, draft("坏", "坏/名")));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeStore.create(dir, draft("坏", "a b")));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeStore.create(dir, draft("", "")));
        assertTrue(KnowledgeStore.load(dir).entries().isEmpty(), "校验失败不落盘");
    }
}
