package com.textdiff.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 条件对比 API 集成测试：config_text 直传 [] 段 → 作业运行 → rows cond 标注 / meta 条件组统计与定义 /
 * 导出 CSV 条件列（开启才加列）/ 配置保存 cond_groups 回写。
 */
@SpringBootTest
@AutoConfigureMockMvc
class CondCompareApiTest {

    @Autowired
    private MockMvc mvc;

    private static String q(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** 直连对比（config_text 携带条件段）并等待批次完成，返回 {batchId, jobId}。pairs 传文件路径。 */
    private String[] runCompare(String configText, Path fileA, Path fileB, String nick) throws Exception {
        String resp = mvc.perform(post("/api/compare").contentType("application/json")
                        .content("{\"config_text\":" + q(configText) + ",\"label\":\"" + nick + "\",\"pairs\":[{"
                                + "\"a\":" + q(fileA.toString()) + ",\"b\":" + q(fileB.toString()) + "}]}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String batchId = resp.replaceAll(".*\"batch_id\":\"([^\"]+)\".*", "$1");
        String jobId = resp.replaceAll(".*\"job_ids\":\\[\"([^\"]+)\"\\].*", "$1");
        for (int i = 0; i < 150; i++) {
            String meta = mvc.perform(get("/api/batches/" + batchId))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (meta.contains("\"status\":\"done\"") || meta.contains("\"status\":\"error\"")) break;
            Thread.sleep(200);
        }
        String meta = mvc.perform(get("/api/batches/" + batchId))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(meta.contains("\"status\":\"done\""), meta);
        return new String[]{batchId, jobId};
    }

    @Test
    void 条件对比全链路_行标注_统计_导出条件列() throws Exception {
        Path root = Path.of(System.getProperty("textdiff.base.dir"))
                .resolve("cond-api-" + System.nanoTime());
        Path dirA = Files.createDirectories(root.resolve("a"));
        Path dirB = Files.createDirectories(root.resolve("b"));
        // 列：1=id 2=type 3=val 4=extra（B k1 val 与 A 相同，KEY=1/3 才能配对）
        Files.writeString(dirA.resolve("f1.txt"), String.join("\n",
                "k1 | 1 | va | A1", "k2 | 9 | va | A2") + "\n", StandardCharsets.UTF_8);
        Files.writeString(dirB.resolve("f1.txt"), String.join("\n",
                "k1 | 1 | va | B1", "k2 | 9 | vb | B2") + "\n", StandardCharsets.UTF_8);
        String[] ids = null;
        String[] plainIds = null;
        try {
            // ---- 条件作业：COND1@2<3 → KEY=1/3（k1 落 COND1，k2 落默认）----
            ids = runCompare("CNK:*:KEYSEQ=1:OMITSEQ=4[COND1@2<3:KEY=1/3]",
                    dirA.resolve("f1.txt"), dirB.resolve("f1.txt"), "CONDRT" + System.nanoTime());
            String jobId = ids[1];

            // meta：config.cond_defs + meta.cond_groups 统计
            String meta = mvc.perform(get("/api/jobs/" + jobId + "/meta"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(meta.contains("\"cond_defs\":[{"), meta);
            assertTrue(meta.contains("\"cond\":\"2<3\""), meta);
            assertTrue(meta.contains("\"key_seq\":\"1/3\""), meta);
            assertTrue(meta.contains("\"cond_groups\":[{"), meta);
            assertTrue(meta.contains("\"name\":\"COND1\""), meta);
            assertTrue(meta.contains("\"a_rows\":1"), meta);
            assertTrue(meta.contains("\"name\":\"默认\""), meta);

            // rows：k1（type=1 → COND1）带 cond=0；k2（type=9 → 默认）不带 cond 字段
            MvcResult rows = mvc.perform(get("/api/jobs/" + jobId + "/result")
                            .param("zone", "all").param("offset", "0").param("limit", "20"))
                    .andExpect(status().isOk())
                    .andReturn();
            String body = rows.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(body.contains("\"key\":\"k1") && body.contains("\"cond\":0"), body);
            assertTrue(body.contains("\"key\":\"k2\""), body);
            // k2 的行对象内不得出现 cond（默认组行不带该字段）
            String afterK2 = body.split("\"key\":\"k2\"")[1];
            String k2Obj = afterK2.substring(0, afterK2.indexOf('}'));
            assertFalse(k2Obj.contains("\"cond\":"), "默认组行不应带 cond 字段: " + k2Obj);

            // 导出仅差异栏位 CSV：开启条件对比 → 表头含「对比规则」列
            byte[] csv = mvc.perform(get("/api/jobs/" + jobId + "/export")
                            .param("mode", "fields"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            String head = new String(csv, StandardCharsets.UTF_8).replace("\uFEFF", "");
            assertTrue(head.lines().findFirst().orElse("").contains("键值,对比规则,栏位号,栏位名"), head);

            // ---- 对照：未开启条件对比的作业 → 导出表头无「对比规则」列 ----
            plainIds = runCompare("PLN:*:KEYSEQ=1", dirA.resolve("f1.txt"),
                    dirB.resolve("f1.txt"), "PLAINRT" + System.nanoTime());
            byte[] csv2 = mvc.perform(get("/api/jobs/" + plainIds[1] + "/export")
                            .param("mode", "fields"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            String head2 = new String(csv2, StandardCharsets.UTF_8).replace("\uFEFF", "");
            assertFalse(head2.lines().findFirst().orElse("").contains("对比规则"), head2);
        } finally {
            if (ids != null) mvc.perform(delete("/api/batches/" + ids[0]));
            if (plainIds != null) mvc.perform(delete("/api/batches/" + plainIds[0]));
        }
    }

    @Test
    void 配置保存_条件组回写与读取() throws Exception {
        String nick = "CONDCFG" + System.nanoTime();
        String body = "{\"nickname\":\"" + nick + "\",\"file_glob\":\"*\",\"key_seq\":\"1\","
                + "\"delimiter\":\" | \",\"trailer_prefix\":\"|||||\","
                + "\"cond_groups\":[{\"name\":\"G1\",\"cond\":\"5<3\",\"key_seq\":\"3/5\","
                + "\"omit_seq\":null,\"ignore_seq\":null},"
                + "{\"name\":\"\",\"cond\":\"5>=3\",\"key_seq\":null,\"omit_seq\":\"8\",\"ignore_seq\":null}]}";
        try {
            mvc.perform(post("/api/configs").contentType("application/json").content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.target").value("current.conf"));
            // 列表读回：cond_defs 逐组带条件与覆盖序列
            String list = mvc.perform(get("/api/configs/manage").param("q", nick))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(list.contains("\"cond\":\"5<3\""), list);
            assertTrue(list.contains("\"key_seq\":\"3/5\""), list);
            assertTrue(list.contains("\"cond\":\"5>=3\""), list);
            assertTrue(list.contains("\"omit_seq\":\"8\""), list);
            assertTrue(list.contains("\"name\":\"G1\""), list);
        } finally {
            // 清理：精准删行（source + line_no）
            try {
                String list = mvc.perform(get("/api/configs/manage").param("q", nick))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                String file = list.replaceAll(".*\"_source\":\"([^\"]+)\".*", "$1");
                long line = Long.parseLong(list.replaceAll(".*\"line_no\":(\\d+).*", "$1"));
                mvc.perform(delete("/api/configs")
                                .param("nickname", nick).param("source", file)
                                .param("line_no", String.valueOf(line)))
                        .andExpect(status().isOk());
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    void 配置保存_rules子规则_读取与Excel条件规则列回导() throws Exception {
        String nick = "CONDSUB" + System.nanoTime();
        // 新前端形状：每组 rules 子规则数组（两条子规则）
        String body = "{\"nickname\":\"" + nick + "\",\"file_glob\":\"*\",\"key_seq\":\"1\","
                + "\"delimiter\":\" | \",\"trailer_prefix\":\"|||||\","
                + "\"cond_groups\":[{\"name\":\"G1\",\"rules\":["
                + "{\"cond\":\"5=1\",\"key_seq\":\"2\",\"omit_seq\":null,\"ignore_seq\":null},"
                + "{\"cond\":\"5>=3\",\"key_seq\":null,\"omit_seq\":\"3\",\"ignore_seq\":\"4\"}]}]}";
        String seg = "[G1@5=1:KEY=2||5>=3:OMITSEQ=3;IGNORESEQ=4]";
        try {
            mvc.perform(post("/api/configs").contentType("application/json").content(body))
                    .andExpect(status().isOk());
            // manage 读回：rules 子规则形状 + 平铺镜像首子规则
            String list = mvc.perform(get("/api/configs/manage").param("q", nick))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(list.contains("\"rules\":[{"), list);
            assertTrue(list.contains("\"cond\":\"5=1\""), list);
            assertTrue(list.contains("\"key_seq\":\"2\""), list);
            assertTrue(list.contains("\"cond\":\"5>=3\""), list);
            assertTrue(list.contains("\"omit_seq\":\"3\""), list);
            assertTrue(list.contains("\"ignore_seq\":\"4\""), list);

            // Excel 导出：生效配置 Sheet「条件规则」列含子规则段（|| 分隔）
            byte[] xlsx = mvc.perform(get("/api/configs/export").param("fmt", "xlsx"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            String condCell = null;
            try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(xlsx))) {
                var sh = wb.getSheet("生效配置");
                java.util.Map<String, Integer> col = new java.util.LinkedHashMap<>();
                var head = sh.getRow(0);
                for (int c = 0; c < head.getLastCellNum(); c++) {
                    col.put(head.getCell(c).getStringCellValue().strip(), c);
                }
                assertTrue(col.containsKey("条件规则"), col.keySet().toString());
                for (int r = 1; r <= sh.getLastRowNum(); r++) {
                    var row = sh.getRow(r);
                    if (row == null) continue;
                    var nickCell = row.getCell(col.get("昵称"));
                    if (nickCell != null && nick.equals(nickCell.getStringCellValue())) {
                        condCell = row.getCell(col.get("条件规则")).getStringCellValue();
                    }
                }
            }
            assertNotNull(condCell, "导出中未找到昵称行");
            assertTrue(condCell.contains("G1@5=1:KEY=2||5>=3:OMITSEQ=3;IGNORESEQ=4"), condCell);

            // 回导：条件规则列重建 [] 段（current.conf 行含同段）
            var importFile = new org.springframework.mock.web.MockMultipartFile(
                    "file", "configs.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx);
            mvc.perform(multipart("/api/configs/import-excel").file(importFile))
                    .andExpect(status().isOk());
            String raw = mvc.perform(get("/api/configs/raw").param("file", "current.conf"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertTrue(raw.contains(seg), raw);
        } finally {
            try {
                String list = mvc.perform(get("/api/configs/manage").param("q", nick))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                String file = list.replaceAll(".*\"_source\":\"([^\"]+)\".*", "$1");
                long line = Long.parseLong(list.replaceAll(".*\"line_no\":(\\d+).*", "$1"));
                mvc.perform(delete("/api/configs")
                                .param("nickname", nick).param("source", file)
                                .param("line_no", String.valueOf(line)))
                        .andExpect(status().isOk());
            } catch (Exception ignored) {
            }
        }
    }
}
