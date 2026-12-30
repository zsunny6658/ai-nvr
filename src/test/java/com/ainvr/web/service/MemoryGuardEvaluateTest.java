package com.ainvr.web.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.3.3 B3：内存自保迟滞回环判定。 */
class MemoryGuardEvaluateTest {

    private static final long RSS_1G = 1024L * 1024 * 1024;
    private static final long RSS_1400M = 1400L * 1024 * 1024;

    @Test
    void heapAtOrAboveHighTriggersPressure() {
        assertTrue(MemoryGuardService.evaluate(false, 0.85, -1, -1));
        assertTrue(MemoryGuardService.evaluate(false, 0.95, -1, -1));
    }

    @Test
    void heapBelowLowNeverTriggersFresh() {
        assertFalse(MemoryGuardService.evaluate(false, 0.70, -1, -1));
        assertFalse(MemoryGuardService.evaluate(false, 0.5, -1, -1));
    }

    @Test
    void hysteresisStaysInPressureUntilLow() {
        // 已在自保中：0.70~0.85 区间不退出
        assertTrue(MemoryGuardService.evaluate(true, 0.75, -1, -1));
        assertTrue(MemoryGuardService.evaluate(true, 0.71, -1, -1));
        // 降到恢复阈值及以下才退出
        assertFalse(MemoryGuardService.evaluate(true, 0.70, -1, -1));
        assertFalse(MemoryGuardService.evaluate(true, 0.3, -1, -1));
    }

    @Test
    void rssThresholdTriggersAndRecoversWithHysteresis() {
        long threshold = RSS_1400M;
        // 未在自保：RSS 超阈值即触发（即使堆不高）
        assertTrue(MemoryGuardService.evaluate(false, 0.3, RSS_1400M + 1, threshold));
        assertFalse(MemoryGuardService.evaluate(false, 0.3, RSS_1G, threshold));
        // 已在自保：RSS 仍超阈值则保持
        assertTrue(MemoryGuardService.evaluate(true, 0.3, RSS_1400M + 1, threshold));
        // 已在自保：堆已回落但 RSS 仍超阈值，保持自保
        assertTrue(MemoryGuardService.evaluate(true, 0.3, RSS_1400M + 1, threshold));
        // 堆回落到低位且 RSS 回落 → 退出
        assertFalse(MemoryGuardService.evaluate(true, 0.3, RSS_1G, threshold));
    }

    @Test
    void rssJudgeDisabledWhenThresholdNonPositive() {
        assertFalse(MemoryGuardService.evaluate(false, 0.3, RSS_1G, -1));
        assertFalse(MemoryGuardService.evaluate(true, 0.3, RSS_1400M, -1));
    }
}
