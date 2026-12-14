package com.ainvr.web.api;

import com.ainvr.model.ShareBoard;
import com.ainvr.web.service.LiveFrameService;
import com.ainvr.web.service.SessionHolder;
import com.ainvr.web.service.ShareBoardService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 兼容画面帧端点：以 {@code image/jpeg} 返回当前一帧，供前端按间隔轮询组成动态画面。
 *
 * <ul>
 *   <li>{@code GET /api/frame/{did}}：登录态页面使用，受 {@code /api/**} 门禁保护；</li>
 *   <li>{@code GET /share/{token}/frame/{did}}：免鉴权共享页使用，令牌有效且 did 属于该看板
 *       才放行，与 {@link ShareHlsController} 同一授权口径。</li>
 *   <li>{@code GET /api/frame-stream/{did}} 与 {@code GET /share/{token}/frame-stream/{did}}：
 *       第四十八轮新增的 MJPEG 流（multipart/x-mixed-replace），单连接持续推帧。</li>
 * </ul>
 *
 * <p>两者共用 {@link LiveFrameService} 的常驻帧源，不会因轮询反复重连摄像头。响应头显式
 * 禁用缓存（部分移动 WebView 会对同 URL 图片强缓存，导致画面停在第一帧）。</p>
 *
 * <p><b>第四十八轮（MJPEG 流）</b>：真机取证（client-diag breadcrumb + 服务端零错误日志）
 * 表明，逐帧 {@code <img>} 轮询在手机网络路径（飞牛网关/中继往返）上是脆弱的——每 180ms
 * 一次独立请求，任何一次抖动都是一次 onerror，4 次即触发「取帧失败」，且同一时刻同设备
 * 其它摄像头可正常轮询、服务端返回的 JPEG 完全健康（200 / ~45KB / 标准 baseline）。
 * 改为业界通行的 MJPEG 流：一个持久连接由服务端按节流节奏推帧，浏览器原生渲染
 * multipart 图像，彻底消灭逐帧请求；单帧轮询端点保留作为兜底。流式响应在客户端
 * 断开（模态关闭 / 页面离开）时经 IOException 自然终止。</p>
 */
@RestController
public class LiveFrameController {

    private static final Logger log = LoggerFactory.getLogger(LiveFrameController.class);

    /** MJPEG 流边界标记（multipart/x-mixed-replace）。 */
    private static final String MJPEG_BOUNDARY = "ainvrframe";
    /** 单条流最长持续时间：超时后正常收尾，前端经 onerror 自动重建（防僵尸连接）。 */
    private static final long STREAM_MAX_MS = 30 * 60_000L;
    /** 推帧节奏（与 LiveFrameService 节流一致，5fps）。 */
    private static final long STREAM_INTERVAL_MS = 200L;

    private final LiveFrameService frames;
    private final SessionHolder session;
    private final ShareBoardService boards;

    public LiveFrameController(LiveFrameService frames, SessionHolder session,
                               ShareBoardService boards) {
        this.frames = frames;
        this.session = session;
        this.boards = boards;
    }

    @GetMapping("/api/frame/{did}")
    public void frame(@PathVariable String did, HttpServletResponse resp) throws Exception {
        if (!session.isLoggedIn()) {
            resp.sendError(HttpServletResponse.SC_GONE, "米家账号未登录");
            return;
        }
        writeJpeg(frames.frame(did), resp);
    }

    @GetMapping("/share/{token}/frame/{did}")
    public void sharedFrame(@PathVariable String token, @PathVariable String did,
                            HttpServletResponse resp) throws Exception {
        ShareBoard b = boards.resolveByToken(token);
        if (b == null || b.cameras == null || !b.cameras.contains(did)) {
            resp.sendError(HttpServletResponse.SC_GONE);
            return;
        }
        writeJpeg(frames.frame(did), resp);
    }

    /** 登录态页面使用的 MJPEG 流（第四十八轮）。 */
    @GetMapping("/api/frame-stream/{did}")
    public ResponseEntity<StreamingResponseBody> frameStream(@PathVariable String did) {
        if (!session.isLoggedIn()) {
            throw new ApiException(410, "米家账号未登录");
        }
        return mjpegStream(did, "api");
    }

    /** 免鉴权共享页使用的 MJPEG 流（第四十八轮），授权口径与单帧端点一致。 */
    @GetMapping("/share/{token}/frame-stream/{did}")
    public ResponseEntity<StreamingResponseBody> sharedFrameStream(
            @PathVariable String token, @PathVariable String did) {
        ShareBoard b = boards.resolveByToken(token);
        if (b == null || b.cameras == null || !b.cameras.contains(did)) {
            resp404();
            return null;
        }
        return mjpegStream(did, "share");
    }

    private void resp404() {
        throw new ApiException(404, "共享看板不存在或未包含该摄像头");
    }

    private ResponseEntity<StreamingResponseBody> mjpegStream(String did, String channel) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        "multipart/x-mixed-replace; boundary=" + MJPEG_BOUNDARY))
                .header("Cache-Control", "no-store")
                .body(streamBody(did, channel));
    }

    /**
     * MJPEG 流主体：按 {@link LiveFrameService} 的节流节奏持续推帧。
     *
     * <p>仅当帧引用变化（服务端编码出新帧）时写一个 part；摄像头离线、首帧超时等业务
     * 异常直接结束流（前端 onerror → 回退单帧轮询）；客户端断开（模态关闭 / 页面离开）
     * 时写出抛 {@link ClientAbortException}，同样正常收尾并记录会话统计。</p>
     */
    private StreamingResponseBody streamBody(String did, String channel) {
        long startAt = System.currentTimeMillis();
        AtomicLong sent = new AtomicLong();
        log.info("兼容画面流开始 did={} channel={}", did, channel);
        return out -> {
            String endReason = "max-duration";
            byte[] last = null;
            try {
                long deadline = startAt + STREAM_MAX_MS;
                long lastStatAt = startAt;
                int statIters = 0;
                int statParts = 0;
                long statMaxGapMs = 0;
                long statMaxWriteMs = 0;
                while (System.currentTimeMillis() < deadline) {
                    long t0 = System.currentTimeMillis();
                    byte[] jpeg = frames.frame(did);
                    long t1 = System.currentTimeMillis();
                    if (jpeg != null && jpeg != last) {
                        writePart(out, jpeg);
                        out.flush();
                        last = jpeg;
                        sent.incrementAndGet();
                        statParts++;
                        long t2 = System.currentTimeMillis();
                        statMaxWriteMs = Math.max(statMaxWriteMs, t2 - t1);
                        // 出新帧后按节流节奏间隔（≈编码出帧周期）；固定 sleep 会与编码出帧相位锁步
                        Thread.sleep(STREAM_INTERVAL_MS - 80);
                    } else {
                        Thread.sleep(20); // 未出新帧，短轮询紧跟编码器节奏
                    }
                    statIters++;
                    long now = System.currentTimeMillis();
                    if (now - lastStatAt >= 5000) {
                        log.info("兼容画面流统计 did={} channel={} 近{}s: 迭代={} 出帧={} 最大取帧耗时={}ms 最大写出耗时={}ms",
                                did, channel, (now - lastStatAt) / 1000, statIters, statParts,
                                t1 - t0, statMaxWriteMs);
                        lastStatAt = now;
                        statIters = 0;
                        statParts = 0;
                        statMaxGapMs = 0;
                        statMaxWriteMs = 0;
                    }
                }
            } catch (IOException e) {
                // 含 ClientAbortException（其子类）：客户端断开
                endReason = "client-disconnect";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                endReason = "interrupted";
            } catch (Exception e) {
                // 摄像头离线 / 首帧超时等业务异常：结束流，前端回退轮询
                endReason = "upstream:" + e.getMessage();
            } finally {
                long seconds = (System.currentTimeMillis() - startAt) / 1000;
                log.info("兼容画面流结束 did={} channel={} 帧数={} 时长={}s 原因={}",
                        did, channel, sent.get(), seconds, endReason);
            }
        };
    }

    /** 写一个 multipart JPEG part。 */
    private static void writePart(OutputStream out, byte[] jpeg) throws IOException {
        String head = "--" + MJPEG_BOUNDARY + "\r\n"
                + "Content-Type: image/jpeg\r\n"
                + "Content-Length: " + jpeg.length + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(jpeg);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
    }

    private void writeJpeg(byte[] jpeg, HttpServletResponse resp) throws Exception {
        resp.setContentType("image/jpeg");
        resp.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        resp.setHeader("Pragma", "no-cache");
        resp.setContentLength(jpeg.length);
        resp.getOutputStream().write(jpeg);
    }
}
