package com.ainvr.web.service;

import com.ainvr.hub.StreamHub;
import com.ainvr.miss.DualLens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 预览直播 WebSocket 推流（{@code /ws/live/{did}}）——v2.3.1 第二十六轮成熟方案。
 *
 * <p>背景：iPhone 局域网 HTTP WKWebView 里，{@code ManagedMediaSource}（iOS 17.1+ 的
 * 唯一 MediaSource API）<strong>不要求 secure context</strong>（W3C Media Source 规范无
 * {@code [SecureContext]} 标记），但必须用 {@code video.srcObject = ms} 挂接并设
 * {@code disableRemotePlayback=true} 才会激活。此前 live.mp4 用 {@code video.src=blob:}
 * 属 URL 资源加载路径 → AVPlayer 接管 → 系统全屏（go2rtc 源码注释、WebKit 博客、
 * openHAB #1157 均可佐证），这正是「预览自动进系统全屏」的根因。</p>
 *
 * <p>协议（go2rtc mse 模式同款）：</p>
 * <ol>
 *   <li>浏览器建连后服务端推送第一帧二进制 = {@code init.mp4 + 起播窗口分片}；</li>
 *   <li>随后每个二进制帧 = 新完成的 fMP4 分片（<strong>不含 init</strong>，
 *       同一 SourceBuffer 重复 append init 会直接 MediaError）；</li>
 *   <li>直播中断/设备离线时发文本 {@code {"live":false}} 并关闭；</li>
 *   <li>断开后服务端停止推流线程；设备无订阅时由 HLS 空闲回收机制退订上游。</li>
 * </ol>
 *
 * <p>同一设备允许多路并发观看（浏览器各自独立 append，互不影响）。</p>
 */
@Component
public class LiveWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(LiveWebSocketHandler.class);

    private static final Pattern DID_PATTERN = Pattern.compile("/ws/live/([^/?]+)");

    private final HlsService hls;
    private final StreamHub hub;

    /** did → 活跃推送会话数（诊断用）。 */
    private final Map<String, AtomicBoolean> activeByDid = new ConcurrentHashMap<>();

    public LiveWebSocketHandler(HlsService hls, StreamHub hub) {
        this.hls = hls;
        this.hub = hub;
    }
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String did = extractDid(session);
        if (did == null || did.isBlank()) {
            reject(session, "URL 中缺少设备 DID");
            return;
        }
        String baseDid = DualLens.baseDid(did);
        session.getAttributes().put("did", baseDid);
        // 第四十三轮：客户端声明能原生解 HEVC 时（?hevc=1），走 H.265 透传 sink 省 321× CPU。
        // 服务端还有全局开关 NATIVE_HEVC_ENABLED 兜底（默认关闭，真机验证后再开）。
        boolean nativeHevc = "1".equals(session.getUri() != null
                ? queryParam(session.getUri().getQuery(), "hevc") : null);
        session.getAttributes().put("nativeHevc", nativeHevc);
        activeByDid.computeIfAbsent(baseDid, k -> new AtomicBoolean()).set(true);
        PushLoop loop = new PushLoop(session, baseDid, nativeHevc);
        session.getAttributes().put("loop", loop);
        Thread t = new Thread(loop, "ws-live-" + baseDid);
        t.setDaemon(true);
        t.start();
        log.info("[{}] 预览 WS 推流已开启", baseDid);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String did = (String) session.getAttributes().get("did");
        PushLoop loop = (PushLoop) session.getAttributes().get("loop");
        if (loop != null) {
            loop.stop();
        }
        if (did != null) {
            AtomicBoolean flag = activeByDid.get(did);
            if (flag != null) {
                flag.set(false);
            }
            log.info("[{}] 预览 WS 推流已结束（status={}）", did, status);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        PushLoop loop = (PushLoop) session.getAttributes().get("loop");
        if (loop != null) {
            loop.stop();
        }
        closeQuietly(session, CloseStatus.SERVER_ERROR);
    }

    /**
     * 单连接推流循环：首包 init+窗口，此后只推新分片；设备离线或写失败即终止。
     * {@link HlsService#liveChunk} 的长轮询等待天然形成 6s 节奏，无需额外限速。
     */
    private class PushLoop implements Runnable {
        private final WebSocketSession session;
        private final String did;
        private final boolean nativeHevc;
        private final AtomicBoolean running = new AtomicBoolean(true);

        PushLoop(WebSocketSession session, String did, boolean nativeHevc) {
            this.session = session;
            this.did = did;
            this.nativeHevc = nativeHevc;
        }

        void stop() {
            running.set(false);
        }

        @Override
        public void run() {
            Integer from = null;
            int emptyRounds = 0;
            try {
                while (running.get() && session.isOpen()) {
                    // 第四十四轮根因修复：此前 from = chunk.to()+1，而 tryBuildChunk 内部又
                    // 用 start = from+1 取下一片——双重 +1 跳过一片。窗口里明明有 seg[0,1]，
                    // 首包取走 seg-1 后 from=2，续片要 seg-3 起，窗口没有 → 6s 超时 →
                    // 误判「直播中断」→ 前端 canvasFail → 降级 2fps 兼容画面。真机日志
                    // （14:15:52 videoPackets=53 segs=[0,1] 上游健康）实锤此误判。
                    // 现在 from 直接表示「已发的最后一片」，续片取 from+1，与 tryBuildChunk 对齐。
                    // 续片窗口放宽到 4 片 / 8s，且上游健康时偶发空窗不再判中断。
                    HlsService.LiveChunk chunk = from == null
                            ? hls.liveChunk(did, null, 1, 18000, nativeHevc)
                            : hls.liveSegments(did, from, 4, 6000, nativeHevc);
                    if (chunk == null && from == null) {
                        // v2.3.1 第三十二轮：区分「建连慢」与「真没流」。冷启动全链路
                        // （云端协商+CS2 握手+VideoStart）真机实测 1.8~5.6s，叠加 HlsSink
                        // 首片对齐 GOP 再等 3s，网络抖动/设备响应慢时 18s 截止会被冲破——
                        // 而此时上游可能马上就要出片。若上游尚无首帧（建连中/拨流中），
                        // 再给一轮 12s；上游已健康却仍无分片说明 HlsSink 侧异常，立即终止。
                        if (!hub.isHealthy(did)) {
                            chunk = hls.liveChunk(did, null, 1, 12000, nativeHevc);
                        }
                    }
                    if (chunk == null) {
                        // 第四十四轮：上游仍健康（正在喂帧、只是这一刻窗口暂无新片，例如
                        // 重连后等 IDR / 攒片间隙）时，绝不误判为「直播中断」。短暂等待后
                        // 继续轮询；约 30s（5 轮 × 6s）仍无片或上游真不健康才降级。
                        if (hub.isHealthy(did) && emptyRounds < 5) {
                            emptyRounds++;
                            Thread.sleep(500);
                            continue;
                        }
                        // 设备离线/直播真的中断：通知前端走降级链路
                        if (session.isOpen()) {
                            try {
                                session.sendMessage(new TextMessage("{\"live\":false}"));
                            } catch (IOException ignored) {
                                // 连接已断
                            }
                        }
                        return;
                    }
                    emptyRounds = 0;
                    // from 语义 = 已发的最后一片；tryBuildChunk 会取 from+1 起的片，恰好续上
                    from = chunk.to();
                    session.sendMessage(new BinaryMessage(chunk.data()));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // 客户端断开：静默结束
            } catch (IllegalStateException e) {
                // 第四十六轮：isOpen() 检查后 session 被并发关闭（客户端 WebContent 崩溃时
                // 常见），sendMessage 抛 IllegalStateException。属正常断连竞态，静默结束，
                // 避免异常堆栈刷屏。
            } finally {
                stop();
            }
        }
    }

    /** 从 URL query 取单个参数值（不引入 servlet 依赖）。 */
    private static String queryParam(String query, String name) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private String extractDid(WebSocketSession session) {
        java.net.URI uri = session.getUri();
        if (uri == null) {
            return null;
        }
        Matcher m = DID_PATTERN.matcher(uri.getPath());
        return m.find() ? m.group(1) : null;
    }

    private void reject(WebSocketSession session, String reason) {
        try {
            session.sendMessage(new TextMessage(
                    ("{\"live\":false,\"error\":\"" + reason + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ignored) {
            // 连接可能已关闭
        }
        closeQuietly(session, CloseStatus.POLICY_VIOLATION.withReason(reason));
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (Exception ignored) {
            // 忽略关闭异常
        }
    }
}
