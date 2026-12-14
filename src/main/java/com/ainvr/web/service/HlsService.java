package com.ainvr.web.service;

import com.ainvr.hls.HlsSink;
import com.ainvr.hub.CameraConnector;
import com.ainvr.hub.StreamHub;
import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.web.api.ApiException;
import com.ainvr.web.config.NvrProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网页 HLS 预览：每个摄像头维护一个 {@link HlsSink}（fMP4/CMAF），作为独立消费者订阅
 * {@link StreamHub}。
 *
 * <p>所有参数支持在“设置”页运行时修改并持久化（settings.json，优先级高于 application.yml）：</p>
 * <ul>
 *   <li>{@code prewarm=true}：后台对在线摄像头提前建连并保持常驻，点击即播、首帧快；设备离线
 *       自动回收，重新上线自动预热；</li>
 *   <li>{@code prewarm=false}：按需订阅，空闲（无 HTTP 请求）超过阈值自动退订清理；</li>
 *   <li>分片时长/窗口/音频开关变更后，重建现有 sink 立即生效（预览会短暂中断）。</li>
 * </ul>
 * 同一摄像头多标签预览仍只占一条上游。
 */
@Service
public class HlsService {

    private static final Logger log = LoggerFactory.getLogger(HlsService.class);

    /** 首片就绪等待上限：覆盖冷启动（建连+等 IDR+攒片），超时给 503 让播放器重试，绝不返回空 m3u8。 */
    private static final long FIRST_SEGMENT_TIMEOUT_MS = 20_000;

    /**
     * v2.3.1 第三十七轮：H.265→H.264 转码默认开启（手机 WebView 解不了 HEVC）。
     * 可用 -Dinvr.hls.transcode264=false 一键回退到旧的 H.265 透传行为。
     */
    private static final boolean TRANSCODE_H264 =
            !"false".equalsIgnoreCase(System.getProperty("invr.hls.transcode264", "true"));

    private final StreamHub hub;
    private final CameraConnector connector;
    private final DeviceCatalog catalog;
    private final NvrProperties props;
    private final AppSettingsStore settingsStore;
    private final Path hlsRoot;

    private final ConcurrentHashMap<String, HlsSink> sinks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastAccess = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> janitorSeen = new ConcurrentHashMap<>();

    /**
     * 第四十三轮自适应 HEVC 透传：同一 did 可按客户端解码能力建两种 sink——
     * key=did（H.264 转码，兼容所有 WebView）/ key=did + "|native"（H.265 透传，省 321× CPU）。
     * 两种 sink 共享同一条 StreamHub 上游（仅多一个 subscriber），写入不同目录避免分片文件冲突。
     * 默认关闭（{@link #NATIVE_HEVC_ENABLED}=false）：真机 WebView 的 VideoDecoder 是否支持 hvc1
     * 需实测确认后才开启，避免不支持的客户端拿到 HEVC 流黑屏。
     */
    private static final boolean NATIVE_HEVC_ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("invr.hls.nativeHevc", "false"));
    private Thread janitor;
    private volatile boolean running;

    public HlsService(StreamHub hub, CameraConnector connector, DeviceCatalog catalog,
                      NvrProperties props, AppSettingsStore settingsStore) {
        this.hub = hub;
        this.connector = connector;
        this.catalog = catalog;
        this.props = props;
        this.settingsStore = settingsStore;
        this.hlsRoot = new File(props.getRecordingDir()).toPath().resolve("_hls");
        this.hlsRoot.toFile().mkdirs();
        startJanitor();
        log.info("HLS(fMP4) 预览服务就绪（预热常驻={}，空闲 {}s 停止预览上游，H.264转码={}）",
                effectivePrewarm(), effectiveIdleSec(), TRANSCODE_H264);
    }

    // ===================== 生效参数（Web 设置优先，否则配置默认） =====================

    private int effectiveTargetSec() {
        Integer c = settingsStore.hlsTargetSec();
        return c != null ? c : props.getHls().getTargetSec();
    }

    private int effectiveWindow() {
        Integer c = settingsStore.hlsWindow();
        return c != null ? c : props.getHls().getWindow();
    }

    private int effectiveIdleSec() {
        Integer c = settingsStore.hlsIdleSec();
        return c != null ? c : props.getHls().getIdleSec();
    }

    private boolean effectiveAudio() {
        Boolean c = settingsStore.hlsAudio();
        return c != null ? c : props.getHls().isAudio();
    }

    private boolean effectivePrewarm() {
        Boolean c = settingsStore.hlsPrewarm();
        return c != null ? c : props.getHls().isPrewarm();
    }

    private void startJanitor() {
        running = true;
        janitor = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(3000);
                    long idleMs = effectiveIdleSec() * 1000L;
                    long now = System.currentTimeMillis();
                    boolean prewarm = effectivePrewarm();

                    // 预热：对在线且尚未订阅的设备提前建连（ensure 仅触发异步订阅，不阻塞）
                    if (prewarm) {
                        for (CameraDevice device : catalog.all()) {
                            if (device.online() && !sinks.containsKey(device.did())) {
                                try {
                                    ensure(device.did());
                                } catch (Throwable t) {
                                    log.debug("摄像头 {} 预热失败，下轮重试：{}", device.did(), t.toString());
                                }
                            }
                        }
                    }

                    // 回收：预热模式下仅回收离线设备（在线常驻）；非预热模式按空闲超时回收
                    for (String key : sinks.keySet()) {
                        String did = key.endsWith("|native") ? key.substring(0, key.length() - 7) : key;
                        boolean shouldRemove;
                        if (prewarm) {
                            shouldRemove = !isOnline(did);
                        } else {
                            // 无访问记录（预热建立或重建后从未播放）时不能默认成 now，
                            // 否则每轮都被判定为「刚刚访问」，sink 永远无法空闲回收，
                            // 上游连接会一直占着摄像头，挤掉米家 App 等其它终端的观看。
                            // 用 0 表示「从未访问」，交由 janitorSeen 的宽限期决定回收时机。
                            long last = lastAccess.getOrDefault(key, 0L);
                            long seen = janitorSeen.getOrDefault(key, now);
                            if (now - last < idleMs) {
                                janitorSeen.put(key, now);
                                shouldRemove = false;
                            } else if (now - seen < idleMs) {
                                shouldRemove = false;
                            } else {
                                shouldRemove = true;
                            }
                        }
                        if (!shouldRemove) {
                            continue;
                        }
                        HlsSink sink = sinks.remove(key);
                        lastAccess.remove(key);
                        janitorSeen.remove(key);
                        if (sink != null) {
                            hub.unsubscribe(did, sink);
                            sink.purge();
                            log.info("摄像头 {} 已停止 HLS 预览（{}），清理 fMP4 分片",
                                    did, prewarm ? "设备离线" : "空闲超时");
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Throwable t) {
                    log.debug("HLS janitor 异常：{}", t.toString());
                }
            }
        }, "hls-janitor");
        janitor.setDaemon(true);
        janitor.start();
    }

    /** 设备在当前目录中且上报在线。 */
    private boolean isOnline(String did) {
        for (CameraDevice d : catalog.all()) {
            if (d.did().equals(did) && d.online()) {
                return true;
            }
        }
        return false;
    }

    private HlsSink ensure(String did) {
        return ensure(did, false);
    }

    /**
     * @param nativeHevc true=请求 HEVC 透传（客户端 VideoDecoder 支持 hvc1）；须同时满足全局开关
     */
    private HlsSink ensure(String did, boolean nativeHevc) {
        boolean useNative = nativeHevc && NATIVE_HEVC_ENABLED;
        String key = useNative ? did + "|native" : did;
        HlsSink existing = sinks.get(key);
        if (existing != null) {
            return existing;
        }
        CameraDevice device = connector.findDevice(did);
        if (device == null) {
            throw ApiException.notFound("设备列表中未找到 did=" + did);
        }
        return sinks.computeIfAbsent(key, k -> {
            // 透传 sink 用独立目录，避免与转码 sink 的 init.mp4/seg-N.m4s 互相覆盖
            File dir = hlsRoot.resolve(useNative ? did + "_native" : did).toFile();
            dir.mkdirs();
            boolean transcode = useNative ? false : TRANSCODE_H264;
            HlsSink sink = new HlsSink(did, dir, effectiveWindow(), effectiveTargetSec(),
                    effectiveAudio(), transcode);
            hub.subscribe(did, device.model(), connector.openerFor(device), sink);
            log.info("摄像头 {} 开始 HLS(fMP4) 预览订阅（{}）", did,
                    useNative ? "H.265 透传·省 CPU" : transcode ? "H.264 转码" : "H.265 透传");
            return sink;
        });
    }

    /** 供诊断/测试：当前是否启用了自适应 HEVC 透传开关。 */
    public boolean nativeHevcEnabled() {
        return NATIVE_HEVC_ENABLED;
    }

    /**
     * 取播放列表（首次调用触发订阅）。等待首片就绪：冷启动最长等 {@value #FIRST_SEGMENT_TIMEOUT_MS}ms；
     * 超时仍未就绪则抛 503 让播放器重试，避免把无分片的空 m3u8 交给原生播放器导致 error4。
     */
    public byte[] playlist(String did) throws InterruptedException {
        HlsSink sink = ensure(did);
        if (!sink.awaitFirstSegment(FIRST_SEGMENT_TIMEOUT_MS)) {
            throw new ApiException(503, "首片尚未就绪，请稍后重试");
        }
        touch(did);
        return sink.playlistBytes();
    }

    /**
     * 取 init.mp4 / seg-N.m4s 文件；仅在预览进行中可用，否则返回 null（调用方给 404，
     * 播放器随后重新拉 m3u8 会重新触发订阅）。
     */
    public File mediaFile(String did, String name) {
        HlsSink sink = sinks.get(did);
        if (sink == null) {
            return null;
        }
        touch(did);
        return sink.mediaFile(name);
    }

    // ===================== v2.3.1 第二十五轮：live.mp4 滚动拼接 =====================

    /** live.mp4 滚动拼接结果：data = init.mp4 + [from..to] 分片的完整独立 fMP4 文件。 */
    public record LiveChunk(byte[] data, int from, int to) {
    }

    /**
     * 拼一个「回放同款」的渐进式 fMP4 直播文件（无 MSE 环境的内联播放路径）：
     * <ul>
     *   <li>{@code from == null}：取最新 {@code maxSegs} 片（起播窗口，首画延迟≈片数×片时长）；</li>
     *   <li>{@code from != null}：取 {@code (from, 窗口末尾]} 最多 {@code maxSegs} 片——
     *       客户端播完上一段后携带上次响应的 {@code to} 续取，实现连续直播。</li>
     * </ul>
     * 分片就绪以 m3u8 播放列表为准（muxer 关片后才列出，规避半成品）。窗口内暂无新分片时在
     * {@code waitMs} 内轮询等待；超时仍无则返回 null，调用方给 503 让客户端稍后重试。
     * 分片序号早于滑动窗口起点时 clamp 到窗口起点（旧片已被 muxer 删除，取不到属正常）。
     */
    public LiveChunk liveChunk(String did, Integer from, int maxSegs, long waitMs) throws InterruptedException {
        return liveChunk(did, from, maxSegs, waitMs, false);
    }

    /** 第四十三轮：nativeHevc=true 时走 H.265 透传 sink（客户端能解 HEVC 才传 true）。 */
    public LiveChunk liveChunk(String did, Integer from, int maxSegs, long waitMs, boolean nativeHevc)
            throws InterruptedException {
        return livePush(did, from, maxSegs, waitMs, true, nativeHevc);
    }

    /**
     * v2.3.1 第二十六轮：WS 直播推流（iOS ManagedMediaSource via srcObject，go2rtc mse
     * 模式同款）专用——与 {@link #liveChunk} 同窗口逻辑，但 {@code from != null} 时
     * <strong>不含 init.mp4</strong>（同一 SourceBuffer 只能收一次 init，重复 append 会
     * 直接 MediaError）。首包仍由调用方用 {@code from=null} 取「init + 起播窗口」。
     */
    public LiveChunk liveSegments(String did, Integer from, int maxSegs, long waitMs) throws InterruptedException {
        return liveSegments(did, from, maxSegs, waitMs, false);
    }

    /** 第四十三轮：nativeHevc=true 时走 H.265 透传 sink。 */
    public LiveChunk liveSegments(String did, Integer from, int maxSegs, long waitMs, boolean nativeHevc)
            throws InterruptedException {
        return livePush(did, from, maxSegs, waitMs, false, nativeHevc);
    }

    private LiveChunk livePush(String did, Integer from, int maxSegs, long waitMs, boolean includeInit)
            throws InterruptedException {
        return livePush(did, from, maxSegs, waitMs, includeInit, false);
    }

    private LiveChunk livePush(String did, Integer from, int maxSegs, long waitMs,
                               boolean includeInit, boolean nativeHevc) throws InterruptedException {
        HlsSink sink = ensure(did, nativeHevc);
        String cacheKey = sinkKey(did, nativeHevc);
        long deadline = System.currentTimeMillis() + Math.max(1000, Math.min(waitMs, FIRST_SEGMENT_TIMEOUT_MS));
        while (true) {
            LiveChunk chunk = tryBuildChunk(sink, from, maxSegs, includeInit);
            if (chunk != null) {
                touch(cacheKey);
                return chunk;
            }
            if (System.currentTimeMillis() >= deadline) {
                touch(cacheKey);
                // 第四十轮诊断：首片超时时打印 sink 内部状态，一锤定音定位真机根因
                log.warn("[{}] HLS 首片超时诊断（{}）：{}", did,
                        from == null ? "首包" : "续片", sink == null ? "无 sink" : sink.diagState());
                return null;
            }
            Thread.sleep(400);
        }
    }

    private static String sinkKey(String did, boolean nativeHevc) {
        return nativeHevc ? did + "|native" : did;
    }

    /**
     * 续片起点计算（包级可见供回归测试）：{@code from} 的语义是「已发出的最后一片序号」，
     * 下一片必须是 {@code from+1}。调用方（WS PushLoop / 前端 live.mp4 滚动）传 {@code chunk.to()}
     * 即可；若误传 {@code chunk.to()+1} 会跳过一片，造成窗口空窗→误判「直播中断」。
     */
    static int nextSegmentStart(Integer from, int lo, int hi, int maxSegs) {
        return from == null ? Math.max(lo, hi - maxSegs + 1) : Math.max(from + 1, lo);
    }

    /** 单次尝试拼接；窗口内没有可用分片（或 init 未就绪）返回 null。 */
    private LiveChunk tryBuildChunk(HlsSink sink, Integer from, int maxSegs, boolean includeInit) {
        if (sink == null) {
            return null;
        }
        List<Integer> segs = sink.playlistSegmentNumbers();
        if (segs.isEmpty()) {
            return null;
        }
        int lo = segs.get(0);
        int hi = segs.get(segs.size() - 1);
        int start = nextSegmentStart(from, lo, hi, maxSegs);
        if (start <= hi) {
            return buildChunkFrom(sink, start, hi, includeInit);
        }
        return null;
    }

    private LiveChunk buildChunkFrom(HlsSink sink, int start, int hi, boolean includeInit) {
        File init = includeInit ? sink.mediaFile("init.mp4") : null;
        if (includeInit && init == null) {
            return null;
        }
        // 滑动窗口可能已删掉 m3u8 尾部仍列着的旧分片文件（罕见竞态）：向内收缩到文件齐全区间
        int end = hi;
        while (end >= start && sink.mediaFile("seg-" + end + ".m4s") == null) {
            end--;
        }
        int begin = start;
        while (begin <= end && sink.mediaFile("seg-" + begin + ".m4s") == null) {
            begin++;
        }
        if (begin > end) {
            return null;
        }
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(2 << 20);
            if (init != null) {
                buf.write(Files.readAllBytes(init.toPath()));
            }
            for (int n = begin; n <= end; n++) {
                buf.write(Files.readAllBytes(sink.mediaFile("seg-" + n + ".m4s").toPath()));
            }
            return new LiveChunk(buf.toByteArray(), begin, end);
        } catch (Exception e) {
            // 读分片过程中文件被删（窗口滑动）：下一轮重试
            return null;
        }
    }

    private void touch(String did) {
        long now = System.currentTimeMillis();
        lastAccess.put(did, now);
        janitorSeen.put(did, now);
    }

    public boolean isPreviewing(String did) {
        return sinks.containsKey(did);
    }

    // ===================== 设置页：读取 / 更新 =====================

    /** 当前 HLS 生效参数与配置默认值（供设置页展示）。 */
    public Map<String, Object> hlsSettingsInfo() {
        NvrProperties.Hls d = props.getHls();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("targetSec", effectiveTargetSec());
        m.put("defaultTargetSec", d.getTargetSec());
        m.put("window", effectiveWindow());
        m.put("defaultWindow", d.getWindow());
        m.put("idleSec", effectiveIdleSec());
        m.put("defaultIdleSec", d.getIdleSec());
        m.put("audio", effectiveAudio());
        m.put("defaultAudio", d.isAudio());
        m.put("prewarm", effectivePrewarm());
        m.put("defaultPrewarm", d.isPrewarm());
        return m;
    }

    /**
     * 运行时更新 HLS 参数并持久化。校验后落盘，再重建所有现有 sink，使分片时长/窗口/音频立即生效
     * （正在进行的预览会短暂中断后自动恢复）；空闲/预热开关下一轮 janitor 即生效。
     */
    public synchronized Map<String, Object> updateHls(int targetSec, int window, int idleSec,
                                                      boolean audio, boolean prewarm) {
        if (targetSec < 1 || targetSec > 10) {
            throw ApiException.badRequest("HLS 分片时长需在 1～10 秒之间");
        }
        if (window < 3 || window > 20) {
            throw ApiException.badRequest("HLS 窗口分片数需在 3～20 之间");
        }
        if (idleSec < 10 || idleSec > 3600) {
            throw ApiException.badRequest("HLS 空闲回收秒数需在 10～3600 之间");
        }
        NvrProperties.Hls d = props.getHls();
        settingsStore.saveHls(
                targetSec == d.getTargetSec() ? null : targetSec,
                window == d.getWindow() ? null : window,
                idleSec == d.getIdleSec() ? null : idleSec,
                audio == d.isAudio() ? null : audio,
                prewarm == d.isPrewarm() ? null : prewarm);
        rebuildAllSinks();
        log.info("HLS 预览参数已更新：分片 {}s、窗口 {}、空闲 {}s、音频 {}、预热 {}",
                targetSec, window, idleSec, audio, prewarm);
        return hlsSettingsInfo();
    }

    /** 用当前生效参数重建所有 sink（先退订清理旧 sink，再 ensure 新建）。 */
    private void rebuildAllSinks() {
        List<String> keys = new ArrayList<>(sinks.keySet());
        for (String key : keys) {
            boolean nativeKey = key.endsWith("|native");
            String did = nativeKey ? key.substring(0, key.length() - 7) : key;
            HlsSink old = sinks.remove(key);
            lastAccess.remove(key);
            janitorSeen.remove(key);
            if (old != null) {
                hub.unsubscribe(did, old);
                old.purge();
            }
            try {
                ensure(did, nativeKey);
            } catch (Throwable t) {
                log.debug("摄像头 {} 重建 HLS sink 失败，下轮预热重试：{}", did, t.toString());
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        if (janitor != null) {
            janitor.interrupt();
        }
        for (var e : sinks.entrySet()) {
            String key = e.getKey();
            String did = key.endsWith("|native") ? key.substring(0, key.length() - 7) : key;
            hub.unsubscribe(did, e.getValue());
            e.getValue().purge();
        }
        sinks.clear();
    }
}
