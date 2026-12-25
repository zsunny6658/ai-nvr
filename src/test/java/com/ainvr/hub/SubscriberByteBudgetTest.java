package com.ainvr.hub;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内存治理契约测试：订阅者队列除包数上限外，还必须有字节硬上限，防止
 * 慢消费者把大量视频帧囤在堆内老年代（v2.3.1 卡顿根因之一）。
 */
class SubscriberByteBudgetTest {

    @Test
    void byteBudgetBoundsLargeFrames() {
        // 单个 3.5K 关键帧可达数百 KB；少量大帧就应触顶，而不是等 1000 包
        assertFalse(CameraStream.exceedsByteBudget(0, 256 * 1024));
        assertFalse(CameraStream.exceedsByteBudget(16L * 1024 * 1024, 1024 * 1024));
        assertTrue(CameraStream.exceedsByteBudget(31L * 1024 * 1024, 2 * 1024 * 1024));
        // 32MB 边界：恰好等于上限允许，超过即丢弃
        assertFalse(CameraStream.exceedsByteBudget(32L * 1024 * 1024 - 1024, 1024));
        assertTrue(CameraStream.exceedsByteBudget(32L * 1024 * 1024, 1));
    }

    @Test
    void nullOrEmptyPayloadCountsZero() {
        assertFalse(CameraStream.exceedsByteBudget(0, 0));
        assertFalse(CameraStream.exceedsByteBudget(0, -1));
    }
}
