package com.ainvr.web.service;

import com.ainvr.hub.StreamHub;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 智能画质建议：型号硬约束优先，弱机/多路/弱网降标清，其余给约 1k 的高清。 */
class QualityAdvisorTest {

    private static final String DID = "1058566341";
    private static final String NORMAL_MODEL = "chuangmi.camera.079ac1";

    private QualityAdvisor advisor(Boolean lanReachable, int streamCount) {
        DeviceProbe probe = Mockito.mock(DeviceProbe.class);
        Mockito.when(probe.reachable(DID)).thenReturn(lanReachable);
        StreamHub hub = Mockito.mock(StreamHub.class);
        Mockito.when(hub.activeDids()).thenReturn(
                java.util.stream.IntStream.range(0, streamCount)
                        .mapToObj(i -> "did-" + i).toList());
        return new QualityAdvisor(probe, hub);
    }

    @Test
    void 型号硬约束优先于性能建议() {
        // 046c04 必须超清才出画面——即使多路并发也不能降档
        QualityAdvisor.Advice a = advisor(false, 5).advise(DID, "chuangmi.camera.046c04");
        assertEquals("3", a.quality());
        assertTrue(a.hardwareRequired());

        // hlc8 高清档零媒体包——固定标清
        QualityAdvisor.Advice b = advisor(true, 1).advise(DID, "isa.camera.hlc8");
        assertEquals("1", b.quality());
        assertTrue(b.hardwareRequired());
    }

    @Test
    void 多路并发降标清() {
        // 3 路（真机正是 3 路 2K/4K 丢包场景）→ SD
        QualityAdvisor.Advice a = advisor(true, 3).advise(DID, NORMAL_MODEL);
        assertEquals(QualityAdvisor.SD, a.quality());
        assertFalse(a.hardwareRequired());
        assertTrue(a.reason().contains("3 路"));
    }

    @Test
    void 局域网不可达降标清() {
        QualityAdvisor.Advice a = advisor(false, 1).advise(DID, NORMAL_MODEL);
        assertEquals(QualityAdvisor.SD, a.quality());
        assertTrue(a.reason().contains("云端"));
    }

    @Test
    void 探测中按可达处理不被误降() {
        // 探测中（null）不应因为「!TRUE」被误判为云端，单路仍给 HD
        QualityAdvisor.Advice a = advisor(null, 1).advise(DID, NORMAL_MODEL);
        assertEquals(QualityAdvisor.HD, a.quality());
    }

    @Test
    void 良好环境给约1k高清() {
        QualityAdvisor.Advice a = advisor(true, 1).advise(DID, NORMAL_MODEL);
        assertEquals(QualityAdvisor.HD, a.quality());
        assertTrue(a.reason().contains("1k") || a.reason().contains("核"));
    }

    @Test
    void 空依赖安全() {
        // 无 StreamHub / DeviceProbe 时不应 NPE
        QualityAdvisor qa = new QualityAdvisor(null, null);
        String q = qa.recommend(DID, NORMAL_MODEL);
        assertTrue(List.of("1", "2", "3").contains(q));
    }
}
