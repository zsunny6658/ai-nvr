package com.ainvr.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v2.3.3 米家联动契约：设置清洗（无效规则丢弃 / 超量截断 / id 与冷却钳制）、
 * 规则匹配纯函数（事件类型 + sourceDid / 双摄基础 did）、冷却判定。
 * 涉及米家云的执行路径不在单测范围（真机验证覆盖）。
 */
class MiLinkEvaluateTest {

    @TempDir
    Path dir;

    private static Map<String, Object> rule(String eventType, String sourceDid, String targetDid) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", "r-" + eventType + "-" + (sourceDid == null ? "" : sourceDid));
        r.put("eventType", eventType);
        r.put("sourceDid", sourceDid == null ? "" : sourceDid);
        r.put("targetDid", targetDid);
        r.put("targetName", "客厅灯");
        r.put("siid", 2);
        r.put("piid", 1);
        r.put("value", Boolean.TRUE);
        r.put("cooldownSec", 60);
        return r;
    }

    private static Map<String, Object> cfg(boolean enabled, List<?> rules) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("enabled", enabled);
        c.put("rules", rules);
        return c;
    }

    // ===================== 规则匹配纯函数 =====================

    @Test
    void matchingRequiresEnabledAndExactEventType() {
        Map<String, Object> c = cfg(true, new ArrayList<>(List.of(rule("person", "", "100"))));
        assertEquals(1, com.ainvr.web.service.MiLinkService.matching(c, "person", "100").size());
        // 全局未启用 → 不命中
        Map<String, Object> off = cfg(false, new ArrayList<>(List.of(rule("person", "", "100"))));
        assertTrue(com.ainvr.web.service.MiLinkService.matching(off, "person", "100").isEmpty());
        // 事件类型不匹配 → 不命中
        assertTrue(com.ainvr.web.service.MiLinkService.matching(c, "vehicle", "100").isEmpty());
        // 事件类型为 null（理论不出现）→ 不命中
        assertTrue(com.ainvr.web.service.MiLinkService.matching(c, null, "100").isEmpty());
    }

    @Test
    void matchingSourceDidEmptyMeansAllCameras() {
        Map<String, Object> c = cfg(true, new ArrayList<>(List.of(rule("person", "", "100"))));
        assertEquals(1, com.ainvr.web.service.MiLinkService.matching(c, "person", "any-cam").size());
        // 指定摄像头 → 只有该摄像头命中
        Map<String, Object> c2 = cfg(true, new ArrayList<>(List.of(rule("person", "100", "200"))));
        assertEquals(1, com.ainvr.web.service.MiLinkService.matching(c2, "person", "100").size());
        assertTrue(com.ainvr.web.service.MiLinkService.matching(c2, "person", "999").isEmpty());
    }

    @Test
    void matchingReturnsRulesInOrderAndSkipsGarbage() {
        List<Object> rules = new ArrayList<>();
        rules.add(rule("person", "", "100"));
        rules.add(rule("person", "100", "200"));
        rules.add(Map.of("eventType", "person", "value", true)); // 缺 targetDid，存储层会清掉；此处防御性跳过
        rules.add("garbage");
        Map<String, Object> c = cfg(true, rules);
        List<Map<String, Object>> hit = com.ainvr.web.service.MiLinkService.matching(c, "person", "100");
        assertEquals(2, hit.size());
        assertEquals("100", hit.get(0).get("targetDid"));
        assertEquals("200", hit.get(1).get("targetDid"));
    }

    // ===================== 冷却判定 =====================

    @Test
    void cooldownBlocksRepeatWithinWindow() {
        ConcurrentHashMap<String, Long> fired = new ConcurrentHashMap<>();
        String id = "r1";
        assertTrue(com.ainvr.web.service.MiLinkService.cooldownPassed(fired, id, 1000, 60));
        fired.put(id, 1000L);
        assertFalse(com.ainvr.web.service.MiLinkService.cooldownPassed(fired, id, 1000 + 59_999, 60));
        assertTrue(com.ainvr.web.service.MiLinkService.cooldownPassed(fired, id, 1000 + 60_000, 60));
        // 冷却<=0 视为无冷却
        assertTrue(com.ainvr.web.service.MiLinkService.cooldownPassed(fired, id, 1001, 0));
        // 规则不在表中 → 首次必过
        assertTrue(com.ainvr.web.service.MiLinkService.cooldownPassed(fired, "r2", 1000, 60));
    }

    // ===================== 设置清洗与持久化回环 =====================

    @Test
    void normalizeDropsInvalidRulesAndClamps() {
        Map<String, Object> bad1 = new LinkedHashMap<>(rule("person", "", "100"));
        bad1.remove("targetDid"); // 缺目标设备 → 丢弃
        Map<String, Object> bad2 = new LinkedHashMap<>(rule("person", "", "100"));
        bad2.put("eventType", "earthquake"); // 类型非法 → 丢弃
        Map<String, Object> bad3 = new LinkedHashMap<>(rule("person", "", "100"));
        bad3.put("value", "开灯"); // value 非布尔/数值 → 丢弃
        Map<String, Object> good = new LinkedHashMap<>(rule("person", "", "100"));
        good.remove("id"); // 缺 id → 自动生成
        good.remove("cooldownSec"); // 缺冷却 → 默认 60
        good.put("siid", 999999); // 越界 → 钳制到 65535
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("enabled", "true");
        in.put("rules", List.of(bad1, bad2, bad3, good, "garbage"));
        Map<String, Object> out = AppSettingsStore.normalizeMiLink(in);
        assertTrue((Boolean) out.get("enabled"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) out.get("rules");
        assertEquals(1, rules.size());
        assertEquals("100", rules.get(0).get("targetDid"));
        assertFalse(rules.get(0).get("id").toString().isBlank(), "缺 id 的规则应自动补 id");
        assertEquals(60, rules.get(0).get("cooldownSec"));
        assertEquals(65535, rules.get(0).get("siid"));
    }

    @Test
    void normalizeTruncatesToMaxRules() {
        List<Map<String, Object>> rules = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            rules.add(rule("person", "", "did-" + i));
        }
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("enabled", true);
        in.put("rules", rules);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> out = (List<Map<String, Object>>) AppSettingsStore.normalizeMiLink(in).get("rules");
        assertEquals(AppSettingsStore.MI_LINK_MAX_RULES, out.size());
    }

    @Test
    void settingsRoundTripPersistsRules() {
        AppSettingsStore store = new AppSettingsStore(dir);
        Map<String, Object> in = cfg(true, new ArrayList<>(List.of(rule("vehicle", "cam-1", "200"))));
        store.saveMiLink(in);
        Map<String, Object> read = store.miLink();
        assertTrue((Boolean) read.get("enabled"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) read.get("rules");
        assertEquals(1, rules.size());
        assertEquals("vehicle", rules.get(0).get("eventType"));
        assertEquals("cam-1", rules.get(0).get("sourceDid"));
        assertEquals("200", rules.get(0).get("targetDid"));
        assertEquals(Boolean.TRUE, rules.get(0).get("value"));
        // 未配置过 → 默认关闭 + 空规则
        AppSettingsStore fresh = new AppSettingsStore(dir.resolve("empty"));
        Map<String, Object> d = fresh.miLink();
        assertFalse((Boolean) d.get("enabled"));
        assertTrue(((List<?>) d.get("rules")).isEmpty());
        assertNull(d.get("password"));
    }
}
