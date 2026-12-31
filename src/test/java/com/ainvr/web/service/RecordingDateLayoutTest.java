package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.web.config.NvrProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v2.3.3 录像日期分层契约：新分段落 {@code {根目录}/{yyyy-MM-dd}/}、旧平铺文件全兼容、
 * 由文件名统一解析路径、过期清理整目录删除。锁四条关键行为：
 * ① 两层扫描都能进索引且 path 指向真实位置；② 按文件名即可解析新布局路径；
 * ③ 整目录过期的日期目录一次性删除；④ 边界日/旧平铺仍按 mtime 逐文件清理。
 */
class RecordingDateLayoutTest {

    /** 新布局：今天日期目录里的分段。 */
    private String todaySeg;
    /** 旧布局：根目录平铺的历史分段。 */
    private static final String LEGACY = "rec-1072813513-001-20261111-120000.mp4";

    @TempDir
    Path dir;

    private RecordingService service;

    @BeforeEach
    void setUp() throws Exception {
        String today = LocalDate.now().toString(); // yyyy-MM-dd
        todaySeg = "rec-1072813513-002-" + LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"))
                + "-090000.mp4";
        Path dayDir = dir.resolve(today);
        Files.createDirectories(dayDir);
        Files.write(dayDir.resolve(todaySeg), "TODAY".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve(LEGACY), "LEGACY".getBytes(StandardCharsets.UTF_8));
        NvrProperties props = new NvrProperties();
        props.setRecordingDir(dir.toString());
        props.setRecordRetentionDays(7); // 默认 0=永久不清理，显式开 7 天供过期用例使用
        AppSettingsStore settings = Mockito.mock(AppSettingsStore.class);
        Mockito.when(settings.recordingDir()).thenReturn(dir.toString());
        service = new RecordingService(props, null, null, null, settings);
        awaitIndex();
    }

    private void awaitIndex() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!service.isIndexReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(service.isIndexReady(), "录像索引应在 5s 内构建完成");
    }

    @Test
    void dayOfSegment从文件名解析日期目录() {
        assertEquals(LocalDate.of(2026, 11, 11).toString(),
                RecordingService.dayOfSegment(LEGACY));
        assertEquals(LocalDate.now().toString(), RecordingService.dayOfSegment(todaySeg));
        // 手工放进去的非法名：返回 null，交由平铺/目录兜底
        org.junit.jupiter.api.Assertions.assertNull(
                RecordingService.dayOfSegment("rec-x-001-notadate-090000.mp4"));
    }

    @Test
    void 两层扫描都进索引且path指向真实位置() throws IOException {
        List<Map<String, Object>> items = service.list(null);
        assertEquals(2, items.size());
        Map<String, Object> today = items.stream()
                .filter(m -> todaySeg.equals(m.get("name"))).findFirst().orElseThrow();
        Map<String, Object> legacy = items.stream()
                .filter(m -> LEGACY.equals(m.get("name"))).findFirst().orElseThrow();
        // 新布局 path 必须落在日期子目录里
        assertTrue(String.valueOf(today.get("path")).contains(LocalDate.now().toString()),
                "新分段 path 应包含日期目录：" + today.get("path"));
        assertTrue(Files.isRegularFile(Path.of(String.valueOf(today.get("path")))),
                "path 必须是真实存在的文件");
        // 旧平铺 path 仍在根目录
        assertEquals(dir.resolve(LEGACY).toString(), String.valueOf(legacy.get("path")));
    }

    @Test
    void 按文件名可解析新布局分段且穿越仍被拒() throws IOException {
        java.io.File f = service.resolveFile(todaySeg);
        assertTrue(f.isFile(), "resolveFile 应通过日期目录定位新分段");
        assertEquals(dir.resolve(LocalDate.now().toString()).resolve(todaySeg).toString(),
                f.getAbsolutePath());
        // 旧平铺同样可解析
        assertTrue(service.resolveFile(LEGACY).isFile());
        // 路径穿越保护不因新布局放松
        com.ainvr.web.api.ApiException e = org.junit.jupiter.api.Assertions.assertThrows(
                com.ainvr.web.api.ApiException.class,
                () -> service.resolveFile("../" + todaySeg));
        assertTrue(e.getMessage().contains("非法文件名"));
    }

    @Test
    void 过期清理整目录删除且边界日逐文件保留() throws Exception {
        // 保留 7 天：10 天前的日期目录应整目录删除；今天的目录（即使 mtime 老）保留
        LocalDate old = LocalDate.now().minusDays(10);
        String oldDay = old.toString();
        String oldSeg = "rec-1072813513-009-"
                + old.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")) + "-080000.mp4";
        Files.createDirectories(dir.resolve(oldDay));
        Files.write(dir.resolve(oldDay).resolve(oldSeg), "OLD".getBytes(StandardCharsets.UTF_8));

        int removed = service.cleanupExpired();

        assertEquals(1, removed, "只应整目录删除 10 天前的 1 个分段；旧平铺刚写入 mtime 很新不应误删");
        assertFalse(Files.exists(dir.resolve(oldDay)), "过期日期目录应整目录删除");
        assertTrue(Files.exists(dir.resolve(LEGACY)), "旧平铺刚写入不应误删");
        assertTrue(Files.exists(dir.resolve(LocalDate.now().toString()).resolve(todaySeg)),
                "今天的分段必须保留");
        // 索引同步移除
        List<Map<String, Object>> items = service.list(null);
        assertTrue(items.stream().noneMatch(m -> oldSeg.equals(m.get("name"))));
        assertEquals(2, items.size());
    }

    @Test
    void 边界日按mtime逐文件清理并清空目录() throws Exception {
        // 边界日 = 今天 - 7 天：目录不应整删，内部按 mtime 判断
        LocalDate edge = LocalDate.now().minusDays(7);
        Path edgeDir = dir.resolve(edge.toString());
        String expiredSeg = "rec-1072813513-008-"
                + edge.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")) + "-070000.mp4";
        String freshSeg = "rec-1072813513-010-"
                + edge.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")) + "-070500.mp4";
        Files.createDirectories(edgeDir);
        Files.write(edgeDir.resolve(expiredSeg), "EXP".getBytes(StandardCharsets.UTF_8));
        Files.write(edgeDir.resolve(freshSeg), "FRS".getBytes(StandardCharsets.UTF_8));
        awaitIndex();
        // 一条早于 cutoff（7 天前 00:00 附近），一条 mtime 拉到现在
        long cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000;
        Files.setLastModifiedTime(edgeDir.resolve(expiredSeg),
                FileTime.from(cutoff - 60_000, TimeUnit.MILLISECONDS));
        Files.setLastModifiedTime(edgeDir.resolve(freshSeg),
                FileTime.from(System.currentTimeMillis(), TimeUnit.MILLISECONDS));

        service.cleanupExpired();

        assertFalse(Files.exists(edgeDir.resolve(expiredSeg)), "边界日过期分段应被删除");
        assertTrue(Files.exists(edgeDir.resolve(freshSeg)), "边界日新分段应保留");
        assertTrue(Files.isDirectory(edgeDir), "边界日目录仍有文件，不应删除目录");
    }
}
