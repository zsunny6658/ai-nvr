package com.ainvr.web.service;

import com.ainvr.cloud.MiCloudApi;
import com.ainvr.cloud.MiCloudException;
import com.ainvr.cloud.MiCloudUnauthorizedException;
import com.ainvr.miss.DualLens;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.EventStore.AlarmEvent;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * v2.3.3 米家联动：AI 事件触发米家设备动作（如深夜人形 → 开灯）。
 *
 * <p>通道：{@code /miotspec/prop/set}（复用米家登录会话签名层），与预置位
 * （{@link MiotPresetService}）/ 休眠探测（{@link MiotSleepService}）/ 通用属性
 * （{@link MiotPropsService}）同一通道；会话过期自动用 passToken 续期重试一次。
 * 差异化定位：HA 直连摄像头只能消费传感器信号，本联动把 AI 识别结果直接变成
 * 米家全屋设备的动作，无需 HA / Frigate 中转。</p>
 *
 * <p>设计要点（对齐 {@link SnapshotArchiveService} 的旁路模式）：</p>
 * <ul>
 *   <li><strong>双监听单入口</strong>：motion 在事件 add 时类型即定（注册
 *       {@link EventStore#addListener}），person/vehicle/pet 由 AI 精化原位更新后触发
 *       （注册 {@link EventStore#addRefineListener}）；两路统一进 {@link #handle}，
 *       按 eventType 精确匹配规则，同一条事件两路类型不同不会重复触发；</li>
 *   <li><strong>异步单线程</strong>：联动在工作线程执行，米家云调用失败只记日志，
 *       绝不影响事件主链路；队列有界（128），满了丢弃本条并告警；</li>
 *   <li><strong>规则冷却</strong>：每条规则默认 60s 冷却（5~3600 可配），持续变动
 *       合并事件 / 连续人形不重复执行；</li>
 *   <li><strong>双摄归一</strong>：事件 did 可能是副镜头虚拟 did，匹配前用
 *       {@link DualLens#baseDid} 归一到基础设备，与规则 sourceDid（空 = 全部摄像头）比较。</li>
 * </ul>
 *
 * <p>纯函数部分（规则匹配 / 冷却判定）为 static，供契约测试直接覆盖；涉及米家云的
 * 执行部分不做单测（真机验证覆盖）。</p>
 */
@Service
public class MiLinkService {

    private static final Logger log = LoggerFactory.getLogger(MiLinkService.class);

    private static final String API_PROP_SET = "/miotspec/prop/set";
    private static final String API_DEVICE_LIST = "/v2/home/device_list_page";
    private static final int QUEUE_CAP = 128;

    private final AppSettingsStore settingsStore;
    private final EventStore events;
    private final com.ainvr.web.service.SessionHolder sessionHolder;

    /** 单线程异步执行；米家云 IO 全部隔离在该线程，事件主链路零等待。 */
    private final ExecutorService worker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAP),
            r -> {
                Thread t = new Thread(r, "mi-link");
                t.setDaemon(true);
                return t;
            },
            (r, executor) -> log.warn("米家联动队列已满（{}），丢弃本条", QUEUE_CAP));

    /** 规则冷却表：ruleId → 上次执行时间戳（毫秒）。 */
    private final ConcurrentHashMap<String, Long> lastFired = new ConcurrentHashMap<>();

    public MiLinkService(AppSettingsStore settingsStore, EventStore events,
                         com.ainvr.web.service.SessionHolder sessionHolder) {
        this.settingsStore = settingsStore;
        this.events = events;
        this.sessionHolder = sessionHolder;
        events.addRefineListener(this::onRefined);
        events.addListener(this::onAdded);
    }

    private void onRefined(AlarmEvent e) {
        handle(e);
    }

    private void onAdded(AlarmEvent e) {
        handle(e);
    }

    /** 事件回调（EventStore 锁内调用）：只做入队，执行在工作线程。 */
    private void handle(AlarmEvent e) {
        if (e == null || e.did() == null || e.did().isBlank()) {
            return;
        }
        try {
            worker.execute(() -> fire(e));
        } catch (RejectedExecutionException ex) {
            log.warn("米家联动入队失败（队列满），丢弃事件 id={}", e.id());
        }
    }

    /** 工作线程：读当前设置 → 匹配规则 → 冷却判定 → 执行。任何异常吞掉只记日志。 */
    private void fire(AlarmEvent e) {
        try {
            Map<String, Object> cfg = settingsStore.miLink();
            if (!Boolean.TRUE.equals(cfg.get("enabled"))) {
                return;
            }
            String baseDid = DualLens.baseDid(e.did());
            for (Map<String, Object> rule : matching(cfg, e.type(), baseDid)) {
                String id = String.valueOf(rule.get("id"));
                int cooldownSec = rule.get("cooldownSec") instanceof Number n ? n.intValue() : 60;
                if (!cooldownPassed(lastFired, id, System.currentTimeMillis(), cooldownSec)) {
                    log.debug("米家联动规则 {} 冷却中，跳过", id);
                    continue;
                }
                lastFired.put(id, System.currentTimeMillis());
                execute(rule);
            }
        } catch (Exception ex) {
            log.warn("米家联动处理事件 id={} 异常：{}", e == null ? null : e.id(), ex.toString());
        }
    }

    /**
     * 纯函数：从设置中取出当前命中的规则（eventType 精确匹配 + sourceDid 为空或等于
     * 事件基础 did）。cfg 形态见 {@link AppSettingsStore#miLink()}。
     */
    public static List<Map<String, Object>> matching(Map<String, Object> cfg, String eventType, String baseDid) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (cfg == null || !Boolean.TRUE.equals(cfg.get("enabled")) || eventType == null) {
            return out;
        }
        if (!(cfg.get("rules") instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> raw)) {
                continue;
            }
            Map<String, Object> r = asStringMap(raw);
            // 防御：绕过存储层清洗进来的规则缺 targetDid / eventType 时一律跳过
            if (r.get("targetDid") == null || String.valueOf(r.get("targetDid")).trim().isEmpty()) {
                continue;
            }
            if (!eventType.equals(r.get("eventType"))) {
                continue;
            }
            String src = r.get("sourceDid") == null ? "" : String.valueOf(r.get("sourceDid")).trim();
            if (!src.isEmpty() && !src.equals(baseDid)) {
                continue;
            }
            out.add(r);
        }
        return out;
    }

    /**
     * 纯函数：规则冷却判定（迟滞窗口，now 距上次执行不足 cooldownSec 秒则跳过）。
     * 判定通过时不写入时间戳（由调用方在真正执行前写），保证测试与执行语义一致。
     */
    public static boolean cooldownPassed(Map<String, Long> lastFired, String ruleId, long nowMs, int cooldownSec) {
        if (lastFired == null || ruleId == null || cooldownSec <= 0) {
            return true;
        }
        Long last = lastFired.get(ruleId);
        return last == null || nowMs - last >= cooldownSec * 1000L;
    }

    /** 执行一条规则（联动主路径与「执行一次」共用）。siid/piid/value 见规则结构。 */
    public void execute(Map<String, Object> rule) {
        if (rule == null) {
            throw new IllegalArgumentException("联动规则为空");
        }
        String targetDid = String.valueOf(rule.getOrDefault("targetDid", "")).trim();
        if (targetDid.isEmpty()) {
            throw new IllegalArgumentException("联动规则缺少目标设备");
        }
        int siid = rule.get("siid") instanceof Number n ? n.intValue() : 2;
        int piid = rule.get("piid") instanceof Number n ? n.intValue() : 1;
        Object value = rule.get("value");
        if (!(value instanceof Boolean) && !(value instanceof Number)) {
            throw new IllegalArgumentException("联动规则 value 仅支持布尔或数值");
        }
        setProp(targetDid, siid, piid, value);
    }

    /** 写米家设备属性；会话过期续期后重试一次。设备级业务错误码抛 {@link MiCloudException}。 */
    public void setProp(String did, int siid, int piid, Object value) {
        Map<String, Object> param = Map.of(
                "did", did, "siid", siid, "piid", piid, "value", value);
        JsonNode result;
        try {
            result = call(API_PROP_SET, Map.of("params", List.of(param)));
        } catch (MiCloudUnauthorizedException e) {
            log.info("米家联动目标设备 {} 会话过期，续期后重试", did);
            result = new MiCloudApi(sessionHolder.renew()).call(API_PROP_SET, Map.of("params", List.of(param)));
        }
        // 设备级错误码在 result 条目里（顶层 code=0 由 MiCloudApi 校验过）：
        // 典型 -4006 = 固件无此属性，必须暴露给「执行一次」而不能静默吞掉
        int code = MiotSleepService.extractPropItem(result).path("code").asInt(0);
        if (code != 0) {
            throw new MiCloudException("米家设备返回错误 code=" + code
                    + "（did=" + did + " siid=" + siid + "." + piid + "，机型可能不支持该属性）");
        }
        log.info("米家联动已执行：{} siid{}.{} = {}", did, siid, piid, value);
    }

    /** 米家账号下全部设备（联动目标选择器；含非摄像头设备）。 */
    public List<Map<String, Object>> listDevices() {
        JsonNode result;
        try {
            result = call(API_DEVICE_LIST, Map.of());
        } catch (MiCloudUnauthorizedException e) {
            result = new MiCloudApi(sessionHolder.renew()).call(API_DEVICE_LIST, Map.of());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode d : result.path("list")) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("did", d.path("did").asText(""));
            m.put("name", d.path("name").asText(""));
            m.put("model", d.path("model").asText(""));
            m.put("online", d.path("isOnline").asBoolean(false));
            out.add(m);
        }
        out.sort(java.util.Comparator.comparing(x -> String.valueOf(x.get("name"))));
        return out;
    }

    private JsonNode call(String api, Object params) {
        return new MiCloudApi(sessionHolder.require()).call(api, params);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }
}
