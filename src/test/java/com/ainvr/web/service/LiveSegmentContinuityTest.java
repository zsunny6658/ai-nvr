package com.ainvr.web.service;

import org.junit.jupiter.api.Test;

import static com.ainvr.web.service.HlsService.nextSegmentStart;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v2.3.1 第四十四轮根因回归：<b>续片序号必须连续，绝不跳片</b>。
 *
 * <p>真机事故（NAS app.log 14:15:52）：{@code segs=[0,1] videoPackets=53 上游健康}，
 * 但首包取走 seg-1 后 PushLoop 传 {@code from = to+1 = 2}，而 {@link HlsService#nextSegmentStart}
 * 内部又 {@code from+1} → 要 seg-3 起，窗口只有 [0,1] → 6s 超时 → 发 {@code {"live":false}}
 * → 前端 canvasFail → 降级 2fps 兼容画面。用户看到的一直是兼容画面、误以为网速慢，实为此
 * off-by-one 把健康直播误判成中断。本测试锁定正确语义：调用方传「已发最后一片 to」，
 * 下一片恰为 to+1；并给出旧逻辑（传 to+1）会跳过一片的负向证明。</p>
 */
class LiveSegmentContinuityTest {

    /** 首包：from=null，取窗口最新 maxSegs 片。 */
    @Test
    void firstChunkTakesLatestWindow() {
        // 窗口 [0,1]，首包只要 1 片 → 取 seg-1
        assertEquals(1, nextSegmentStart(null, 0, 1, 1));
        // 窗口 [0,1,2,3,4]，首包要 2 片 → 从 seg-3 起（3,4）
        assertEquals(3, nextSegmentStart(null, 0, 4, 2));
    }

    /**
     * 正向：调用方传 chunk.to()（=已发最后一片），下一片 = to+1，连续无跳。
     * 这正是修复后 WS PushLoop / 前端 live.mp4 的传法。
     */
    @Test
    void continuationWithToIsContiguous() {
        int lastTo = 1;                       // 首包返回 [1,1]
        int from = lastTo;                    // 修复后：from = chunk.to()
        int start = nextSegmentStart(from, 0, 3, 4);
        assertEquals(2, start, "下一片必须是 to+1=2，紧接首包 seg-1");
        // 模拟持续推进，序列必须逐片连续
        int hi = 5;
        int expect = 2;
        for (int to = 1; to < hi; to++) {
            int s = nextSegmentStart(to, 0, hi, 4);
            assertEquals(expect++, s, "from=to 时续片应逐片连续");
        }
    }

    /**
     * 负向用例：旧逻辑传 from = to+1，会跳过 to+1 这一片。
     * 在只有 seg[0,1] 的冷启动窗口里，旧逻辑要 seg-3（start=3 > hi=1）→ 返回 null
     * → 误判「直播中断」。本用例证明该传法错误，锁死不再回退。
     */
    @Test
    void negativeOldOffByOneSkipsSegmentAndStarvesWindow() {
        int lastTo = 1;
        int oldFrom = lastTo + 1;             // 旧逻辑错误传法
        int oldStart = nextSegmentStart(oldFrom, 0, 1, 2);
        assertEquals(3, oldStart, "旧逻辑会求 seg-3");
        assertTrue(oldStart > 1, "旧逻辑 start 超过窗口上界 hi=1 → 取不到片 → 误判中断");

        // 对照：修复后 from=to 在同一窗口虽也暂时无新片（seg-2 尚未生成），
        // 但配合「上游健康则继续轮询」的容错，不会立即判中断；且一旦 seg-2 生成即可续上。
        int fixedFrom = lastTo;
        int fixedStart = nextSegmentStart(fixedFrom, 0, 2, 2);
        assertEquals(2, fixedStart, "修复后 seg-2 生成即取到，链路连续");
    }

    /** 滑动窗口起点 clamp：from 小于窗口下界时不取已删除的旧片。 */
    @Test
    void clampsToWindowStart() {
        // 窗口已滑到 [10,15]，客户端 from=3（很久以前的片）→ 从 lo=10 起，不取旧片
        assertEquals(10, nextSegmentStart(3, 10, 15, 4));
    }
}
