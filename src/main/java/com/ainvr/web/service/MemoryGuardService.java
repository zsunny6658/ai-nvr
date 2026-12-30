package com.ainvr.web.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * v2.3.3 B3 内存自保：周期采样 JVM 堆与进程 RSS，进入高水位「自保模式」时暂停
 * 快照预热/保鲜等可降级负载，避免内存压力下的恶性循环（GC 抖动 → 快照继续拉起
 * 解码订阅 → 堆外/堆进一步承压）。带迟滞回环：恢复阈值低于触发阈值，防止临界震荡。
 *
 * <p>附带轻量看门狗：独立线程周期刷新心跳，监测线程发现心跳停滞（JVM 长时间冻结 /
 * 极端 STW）即高噪告警。默认只告警不退出——进程重启交给飞牛应用托管，避免误杀。
 * 可通过 {@code ainvr.watchdog.exit-on-freeze=true}（系统属性）开启冻结自退出。
 */
@Service
public class MemoryGuardService {

    private static final Logger log = LoggerFactory.getLogger(MemoryGuardService.class);

    /** 堆使用比例 ≥ 该值进入自保（0-1）。 */
    static final double HEAP_PRESSURE_HIGH = 0.85;
    /** 堆使用比例 ≤ 该值持续退出自保（迟滞回环）。 */
    static final double HEAP_PRESSURE_LOW = 0.70;
    /** RSS 超过该值（MB）也进入自保；≤0 表示不启用 RSS 判据（非 Linux 平台自动为 -1）。 */
    static final long RSS_PRESSURE_MB = Long.getLong("ainvr.guard.rss-mb", 1400);
    /** 采样周期。 */
    private static final long CHECK_PERIOD_MS = 30_000;
    /** 心跳刷新间隔与冻结判定阈值。 */
    private static final long HEARTBEAT_MS = 5_000;
    private static final long FREEZE_THRESHOLD_MS = 120_000;

    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private final SnapshotService snapshotService;
    private final ScheduledExecutorService checker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "memory-guard");
        t.setDaemon(true);
        return t;
    });
    /** 心跳时间戳（纳秒）；监测线程读、看门狗线程写。 */
    private volatile long heartbeatNanos = System.nanoTime();
    private volatile boolean pressure;
    private volatile long lastRssKb = -1;

    public MemoryGuardService(SnapshotService snapshotService) {
        this.snapshotService = snapshotService;
        checker.scheduleWithFixedDelay(this::checkOnce, CHECK_PERIOD_MS, CHECK_PERIOD_MS, TimeUnit.MILLISECONDS);
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "memory-heartbeat");
            t.setDaemon(true);
            return t;
        }).execute(() -> {
            while (true) {
                heartbeatNanos = System.nanoTime();
                try {
                    Thread.sleep(HEARTBEAT_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        // 冻结监测复用 checker 线程（30s 周期足够发现 120s 冻结）
        checker.scheduleWithFixedDelay(this::checkFreeze, CHECK_PERIOD_MS, CHECK_PERIOD_MS, TimeUnit.MILLISECONDS);
        log.info("内存自保已启动：堆高压 {}% / 恢复 {}%，RSS 判据 {}MB",
                (int) (HEAP_PRESSURE_HIGH * 100), (int) (HEAP_PRESSURE_LOW * 100), RSS_PRESSURE_MB);
    }

    /** 是否处于内存自保模式（供诊断接口与可降级组件查询）。 */
    public boolean isPressure() {
        return pressure;
    }

    /** 最近一次采样的进程 RSS（KB）；非 Linux 或读取失败返回 -1。 */
    public long lastRssKb() {
        return lastRssKb;
    }

    /** 当前堆使用比例（used/max）；max 未知时返回 -1。 */
    public double heapUsedRatio() {
        MemoryUsage heap = memory.getHeapMemoryUsage();
        long max = heap.getMax();
        if (max <= 0) {
            return -1;
        }
        return (double) heap.getUsed() / max;
    }

    /** 纯函数化的迟滞判定，便于单测：当前状态 + 本轮指标 → 下一状态。 */
    static boolean evaluate(boolean current, double heapRatio, long rssBytes, long rssThresholdBytes) {
        boolean high;
        if (heapRatio >= HEAP_PRESSURE_HIGH) {
            high = true;
        } else if (current) {
            // 已在自保中：必须降到恢复阈值以下才退出（RSS 判据同样迟滞）
            high = heapRatio > HEAP_PRESSURE_LOW
                    || (rssThresholdBytes > 0 && rssBytes > rssThresholdBytes);
        } else {
            high = rssThresholdBytes > 0 && rssBytes > rssThresholdBytes;
        }
        return high;
    }

    private static String pct(double ratio) {
        return String.format("%.0f", ratio * 100);
    }

    private void checkOnce() {
        try {
            double ratio = heapUsedRatio();
            lastRssKb = readRssKb();
            long rssBytes = lastRssKb > 0 ? lastRssKb * 1024 : -1;
            long rssThreshold = RSS_PRESSURE_MB > 0 ? RSS_PRESSURE_MB * 1024 * 1024 : -1;
            boolean next = evaluate(pressure, ratio, rssBytes, rssThreshold);
            if (next != pressure) {
                pressure = next;
                snapshotService.setWarmThrottled(next);
                if (next) {
                    log.warn("进入内存自保：堆 {}%（阈值 {}%），RSS {}KB —— 暂停快照预热/保鲜直至水位回落",
                            pct(ratio), pct(HEAP_PRESSURE_HIGH), lastRssKb);
                } else {
                    log.info("退出内存自保：堆 {}%（恢复阈值 {}%），RSS {}KB —— 恢复快照预热/保鲜",
                            pct(ratio), pct(HEAP_PRESSURE_LOW), lastRssKb);
                }
            }
        } catch (Throwable t) {
            log.warn("内存自保采样异常：{}", t.toString());
        }
    }

    private void checkFreeze() {
        long staleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - heartbeatNanos);
        if (staleMs > FREEZE_THRESHOLD_MS) {
            log.error("看门狗：心跳停滞 {}ms（阈值 {}ms），JVM 疑似长时间冻结/极端 GC，请检查 gc.log", staleMs, FREEZE_THRESHOLD_MS);
            if (Boolean.getBoolean("ainvr.watchdog.exit-on-freeze")) {
                log.error("ainvr.watchdog.exit-on-freeze=true，执行自退出，交由平台托管重启");
                Runtime.getRuntime().halt(75);
            }
        }
    }

    /** 读取进程 RSS（Linux /proc/self/status VmRSS，单位 kB）；其他平台返回 -1。 */
    private static long readRssKb() {
        try {
            Path status = Path.of("/proc/self/status");
            if (!Files.isReadable(status)) {
                return -1;
            }
            for (String line : Files.readAllLines(status)) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]);
                }
            }
        } catch (Throwable ignored) {
            // 平台不支持或权限不足：仅放弃 RSS 判据
        }
        return -1;
    }

    @PreDestroy
    public void shutdown() {
        checker.shutdownNow();
        if (pressure) {
            snapshotService.setWarmThrottled(false);
        }
    }
}
