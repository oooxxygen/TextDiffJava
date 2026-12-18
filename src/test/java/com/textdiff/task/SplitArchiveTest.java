package com.textdiff.task;

import com.textdiff.config.AppPaths;
import com.textdiff.store.SplitConfig;
import com.textdiff.store.SplitJob;
import com.textdiff.store.SplitJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 拆分输入增强：目录批量拆分 + 压缩文件探测解压（.gz / .gz.九位日期 / .zip、zip 内嵌 gzip 条目）
 * + 拆分产物按原压缩格式与命名重生成（{A|B}/{组名}/{原压缩文件名}）。
 */
class SplitArchiveTest {

    @TempDir Path dir;

    private static SplitConfig config() {
        return new SplitConfig("测试拆分", " | ", "auto", "|||||",
                List.of(new SplitConfig.Rule("养老", "all",
                        List.of(new SplitConfig.Cond(2, "eq", "养老")))), "test", 0);
    }

    private SplitJob runSplit(SplitConfig cfg, String a, String b) throws Exception {
        try (SplitJobStore store = new SplitJobStore(dir.resolve("store"));
             SplitManager mgr = new SplitManager(store, new AppPaths(dir, dir))) {
            SplitJob job = mgr.submit("t", cfg, a, b);
            for (int i = 0; i < 100; i++) {
                SplitJob cur = store.get(job.jobId());
                if (cur != null && (SplitJob.DONE.equals(cur.status()) || SplitJob.ERROR.equals(cur.status()))) {
                    return cur;
                }
                Thread.sleep(100);
            }
            return store.get(job.jobId());
        }
    }

    private static void gzipText(Path target, List<String> lines) throws Exception {
        try (GZIPOutputStream gz = new GZIPOutputStream(Files.newOutputStream(target))) {
            gz.write(String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
            gz.write('\n');
        }
    }

    /** 目录批量：plain + gz + gz.九位日期 混合；合并产物 = 各文件命中行之和；压缩源按组重生成原格式。 */
    @Test
    void 目录批量含gz与日期后缀gz() throws Exception {
        Path in = dir.resolve("in");
        Files.createDirectories(in);
        List<String> dataA = List.of("1 | 养老 | x", "2 | 医疗 | y", "3 | 养老 | z", "||||| 尾部");
        List<String> dataB = List.of("10 | 养老 | p", "11 | 医疗 | q");
        Files.writeString(in.resolve("plain.txt"), String.join("\n", dataA) + "\n");
        gzipText(in.resolve("data.gz"), dataB);
        gzipText(in.resolve("01A1010D.ew1.gz.202601011"), dataA); // 系统 9 位日期命名

        SplitJob job = runSplit(config(), in.toString(), "");
        assertEquals(SplitJob.DONE, job.status(), job.error());
        Path out = Path.of(job.resultDir());

        // 合并产物（全目录命中行合并；trailer 每文件各自生效）：文件按名排序
        // 01A1010D.ew1.gz.202601011(3数据+1trailer) → data.gz(2数据) → plain.txt(3数据+1trailer)
        assertEquals(8, job.summary().a().total());
        assertEquals(2, job.summary().a().trailer());
        assertEquals(5, count(job, "a", "养老"));
        assertEquals(3, count(job, "a", "其他"));
        assertEquals(List.of("1 | 养老 | x", "3 | 养老 | z", "10 | 养老 | p",
                        "1 | 养老 | x", "3 | 养老 | z"),
                Files.readAllLines(out.resolve("a_养老.txt")));

        // 重生成：gz 源 → {A}/养老/{原文件名}，gunzip 后 = 该文件命中行
        Path regenGz = out.resolve("A").resolve("养老").resolve("data.gz");
        assertTrue(Files.isRegularFile(regenGz), "gz 源未重生成");
        assertEquals(List.of("10 | 养老 | p"), gunzipLines(regenGz));
        Path regenDated = out.resolve("A").resolve("养老").resolve("01A1010D.ew1.gz.202601011");
        assertTrue(Files.isRegularFile(regenDated), "gz.日期 源未重生成");
        assertEquals(List.of("1 | 养老 | x", "3 | 养老 | z"), gunzipLines(regenDated));
        assertFalse(Files.isRegularFile(out.resolve("A").resolve("养老").resolve("plain.txt")),
                "普通文本源不重生成");
    }

    /** zip 源：逐条目拆分（内嵌 gzip 条目再解一层），重生成 zip 条目名与原一致、gzip 条目按 gzip 回写。 */
    @Test
    void zip源条目拆分与重生成() throws Exception {
        Path in = dir.resolve("in");
        Files.createDirectories(in);
        Path zip = in.resolve("batch.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            z.putNextEntry(new ZipEntry("part1.txt"));
            z.write(("1 | 养老 | a\n2 | 医疗 | b\n").getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("part2.txt.gz")); // 内嵌 gzip 条目
            GZIPOutputStream gz = new GZIPOutputStream(z);
            gz.write(("3 | 养老 | c\n").getBytes(StandardCharsets.UTF_8));
            gz.finish(); // 只写 gzip 尾，不关底层 zip 流
            z.closeEntry();
        }

        SplitJob job = runSplit(config(), zip.toString(), "");
        assertEquals(SplitJob.DONE, job.status(), job.error());
        Path out = Path.of(job.resultDir());
        assertEquals(2, count(job, "a", "养老"));
        assertEquals(1, count(job, "a", "其他"));

        Path regenZip = out.resolve("A").resolve("养老").resolve("batch.zip");
        assertTrue(Files.isRegularFile(regenZip), "zip 源未重生成");
        try (ZipFile zf = new ZipFile(regenZip.toFile(), StandardCharsets.UTF_8)) {
            List<String> names = new java.util.ArrayList<>();
            for (var en = zf.entries(); en.hasMoreElements(); ) names.add(en.nextElement().getName());
            assertEquals(2, zf.size(), "entries=" + names);
            assertEquals(List.of("1 | 养老 | a"), Files.readAllLines(
                    extractToTemp(zf, "part1.txt")));
            Path p2 = extractToTemp(zf, "part2.txt.gz");
            assertEquals(List.of("3 | 养老 | c"), gunzipLines(p2)); // 原条目是 gzip，重生成仍是 gzip
        }
    }

    /** tar 归档明确拒绝：作业 ERROR 且错误信息含文件名。 */
    @Test
    void tarGz明确不支持() throws Exception {
        Path in = dir.resolve("in");
        Files.createDirectories(in);
        gzipText(in.resolve("x.tar.gz"), List.of("1 | 养老 | x"));
        SplitJob job = runSplit(config(), in.resolve("x.tar.gz").toString(), "");
        assertEquals(SplitJob.ERROR, job.status());
        assertTrue(String.valueOf(job.error()).contains("tar"), job.error());
    }

    // ---- helpers ----

    private static long count(SplitJob job, String side, String group) {
        SplitJob.Side s = job.summary() == null ? null : ("a".equals(side) ? job.summary().a() : job.summary().b());
        if (s == null) return -1;
        return s.groups().stream().filter(g -> g.name().equals(group)).mapToLong(SplitJob.GroupCount::count).sum();
    }

    private static List<String> gunzipLines(Path gz) throws Exception {
        try (var in = new java.util.zip.GZIPInputStream(Files.newInputStream(gz))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r", "").lines().toList();
        }
    }

    private static Path extractToTemp(ZipFile zf, String entryName) throws Exception {
        Path p = Files.createTempFile("zr", ".tmp");
        try (var in = zf.getInputStream(zf.getEntry(entryName)); var out = Files.newOutputStream(p)) {
            in.transferTo(out);
        }
        return p;
    }
}
