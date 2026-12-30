package com.ainvr.hls;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.ffmpeg.swscale.SwsContext;
import org.bytedeco.javacpp.BytePointer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC;
import static org.bytedeco.ffmpeg.global.avcodec.av_new_packet;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_flush_buffers;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_open2;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_frame;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_packet;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_frame;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_packet;
import static org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_alloc;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_free;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_make_writable;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_unref;
import static org.bytedeco.ffmpeg.global.avutil.av_mallocz;
import static org.bytedeco.ffmpeg.global.avutil.av_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_set;
import static org.bytedeco.ffmpeg.global.swscale.SWS_BILINEAR;
import static org.bytedeco.ffmpeg.global.swscale.sws_freeContext;
import static org.bytedeco.ffmpeg.global.swscale.sws_getContext;
import static org.bytedeco.ffmpeg.global.swscale.sws_scale_frame;

/**
 * H.265(HEVC) → H.264(AVC) 实时转码器，专供 HLS 预览使用。
 *
 * <p>背景：手机上的飞牛 App WebView（以及未装 HEVC 扩展的 Windows Chrome/Edge）无法解码
 * HEVC，服务端 HlsSink 原先只透传 H.265（hvc1），播放器报
 * {@code MANIFEST_INCOMPATIBLE_CODECS_ERROR} 后前端只能降级到 2fps 无声音的兼容画面。
 * 把视频在服务端转成 H.264(avc1) 后，所有主流 WebView 都能原生播 HLS，无需兼容画面。</p>
 *
 * <p>为控制 NAS CPU 开销：输出等比缩放到 {@value #MAX_WIDTH} 宽以内、限制到
 * {@value #FPS}fps、libx264 用 ultrafast+zerolatency 预设。3 路并发解码+编码
 * 在低配 NAS 上仍可接受（相比此前每路 2K/4K 透传后的播放器端卡顿，整体资源更省）。</p>
 *
 * <p>输出为 Annex-B H.264 访问单元（IDR 帧自带 SPS/PPS），直接复用 HlsSink 现有的
 * movenc BSF 路径生成 avcC / init.mp4，不改动 muxer 结构。</p>
 */
public final class H264Transcoder implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(H264Transcoder.class);

    /** 输出最大宽度（等比缩放，省编码开销；手机预览足够）。 */
    private static final int MAX_WIDTH = 854;
    /** 输出帧率上限。 */
    private static final int FPS = 15;

    private final String did;
    private AVCodecContext dec;
    private AVCodecContext enc;
    private AVPacket inPkt;
    private AVPacket outPkt;
    private AVFrame decFrame;
    private AVFrame encFrame;
    private SwsContext sws;
    private int lastW;
    private int lastH;
    private int lastFmt;
    private long lastOutMs = -1;
    /** 已配置的解码源分辨率：用于判断是否需要重建编码器（不能拿 enc.width 比，那是缩放后的输出宽度）。 */
    private int configuredSrcW = -1;
    private int configuredSrcH = -1;

    public H264Transcoder(String did) {
        this.did = did;
    }

    /**
     * 把一个 H.265 Annex-B 访问单元转成 H.264 Annex-B 访问单元。
     *
     * @return 转换后的 H.264 访问单元；解码/编码失败或无输出帧时返回 null
     */
    public synchronized byte[] transcode(byte[] hevcAu, long ptsMs) {
        if (hevcAu == null || hevcAu.length == 0 || ptsMs <= lastOutMs) {
            return null;
        }
        try {
            ensureOpen();
            // 帧率限制：不足一帧间隔直接丢弃，避免把设备 20-30fps 全量转码吃满 CPU。
            // 仍送解码器维持参考链，只是不取帧、不编码。
            if (lastOutMs > 0 && ptsMs - lastOutMs < 1000L / FPS) {
                feedDecoder(hevcAu);
                drainDecoder(null, ptsMs);
                return null;
            }
            feedDecoder(hevcAu);
            ByteArrayOutputStream out = new ByteArrayOutputStream(hevcAu.length / 2);
            drainDecoder(out, ptsMs);
            return out.size() > 0 ? out.toByteArray() : null;
        } catch (Throwable t) {
            // 单包异常只跳过该帧，不 flush 解码器（坏包在真机上偶发，flush 会丢整段 GOP）
            log.debug("[{}] H.264 转码跳过异常包：{}", did, t.toString());
            return null;
        }
    }

    private void ensureOpen() {
        if (dec != null && enc != null) {
            return;
        }
        AVCodec decCodec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
        AVCodec encCodec = avcodec_find_encoder(AV_CODEC_ID_H264);
        if (decCodec == null || encCodec == null) {
            throw new IllegalStateException("HEVC 解码器或 H.264 编码器不可用");
        }
        dec = avcodec_alloc_context3(decCodec);
        enc = avcodec_alloc_context3(encCodec);
        if (dec == null || enc == null) {
            throw new IllegalStateException("分配转码上下文失败");
        }
        // v2.3.3 内存治理：解码统一单线程，避免多线程解码上下文的线程池与堆栈开销累积
        dec.thread_count(1);
        if (avcodec_open2(dec, decCodec, (AVDictionary) null) < 0) {
            throw new IllegalStateException("打开 HEVC 解码器失败");
        }
        // 编码器参数先用解码端拿到的实际分辨率在 ensureEncoder 里设置（首帧后）
        inPkt = av_packet_alloc();
        outPkt = av_packet_alloc();
        decFrame = av_frame_alloc();
        encFrame = av_frame_alloc();
        if (inPkt == null || outPkt == null || decFrame == null || encFrame == null) {
            throw new IllegalStateException("分配转码 packet/frame 失败");
        }
    }

    private void ensureEncoder(int width, int height) {
        // 用解码源分辨率做幂等判断：enc.width() 是缩放后的输出宽度（854），
        // 与源宽度（如 864）永远不等，旧写法导致每帧 free+重建编码器，
        // CPU 打满、HlsSink 队列丢包、直播延迟累积到数百秒。
        if (enc != null && configuredSrcW == width && configuredSrcH == height
                && encFrame != null && encFrame.width() > 0) {
            return;
        }
        configuredSrcW = width;
        configuredSrcH = height;
        if (encFrame.width() > 0) {
            // 重建前先释放旧帧缓冲，避免 av_frame_get_buffer 在已分配帧上重复申请
            av_frame_unref(encFrame);
            avcodec_free_context(enc);
            enc = avcodec_alloc_context3(avcodec_find_encoder(AV_CODEC_ID_H264));
        }
        int outW = width;
        int outH = height;
        if (outW > MAX_WIDTH) {
            outH = Math.max(2, Math.round(outH * (float) MAX_WIDTH / outW));
            outH -= outH % 2;
            outW = MAX_WIDTH;
        }
        outH -= outH % 2;

        enc.width(outW);
        enc.height(outH);
        enc.pix_fmt(AV_PIX_FMT_YUV420P);
        enc.time_base(new AVRational().num(1).den(1000));
        enc.framerate(new AVRational().num(FPS).den(1));
        // 刻意不设 AV_CODEC_FLAG_GLOBAL_HEADER：libx264 默认输出 Annex-B，
        // IDR 帧自带 SPS/PPS（起始码开头），正好匹配 HlsSink muxer 的
        // movenc BSF 路径（从 AU 提取参数集生成 avcC，帧转 AVCC）。
        AVDictionary opt = new AVDictionary();
        av_dict_set(opt, "preset", "ultrafast", 0);
        av_dict_set(opt, "tune", "zerolatency", 0);
        // v2.3.1 第三十九轮根治「预览一直兼容画面」：libx264 默认 keyint=250（@15fps≈16s），
        // IDR 极稀疏。上游重连后 HlsSink.waitKey=true 要等 IDR 续接 fMP4 时间轴，等一个
        // 稀疏 IDR 会让分片停滞 → liveChunk 超时 → live:false → 降级兼容画面。
        // 源 HEVC 实测约每 1.2s 一个 IDR；这里把 g 设到 1s（15 帧），让转码后 IDR 频率
        // 与源接近，waitKey 最多等 1s。sc_threshold=0 禁场景切换乱插/漏插关键帧。
        // gop 变密的码率代价由 ultrafast+640x360 的小分辨率吸收，NAS CPU 仍可控。
        av_dict_set(opt, "g", "15", 0);
        av_dict_set(opt, "keyint_min", "15", 0);
        av_dict_set(opt, "sc_threshold", "0", 0);
        // libx264 默认按核数开线程；转码常驻每路一个上下文，统一单线程防线程膨胀
        enc.thread_count(1);
        int rc = avcodec_open2(enc, avcodec_find_encoder(AV_CODEC_ID_H264), opt);
        av_dict_free(opt);
        if (rc < 0) {
            throw new IllegalStateException("打开 H.264 编码器失败 rc=" + rc);
        }
        encFrame.width(outW);
        encFrame.height(outH);
        encFrame.format(AV_PIX_FMT_YUV420P);
        if (av_frame_get_buffer(encFrame, 32) < 0) {
            throw new IllegalStateException("分配 H.264 编码帧缓冲失败");
        }
        log.info("[{}] H.264 转码器就绪：{}x{} → {}x{} @{}fps（avc1）",
                did, width, height, outW, outH, FPS);
    }

    private void feedDecoder(byte[] au) {
        int rc = av_new_packet(inPkt, au.length);
        if (rc < 0) {
            throw new IllegalStateException("转码分配输入包失败 rc=" + rc);
        }
        try {
            inPkt.data().put(au, 0, au.length);
            int sent = avcodec_send_packet(dec, inPkt);
            if (sent < 0 && sent != -11 /* EAGAIN */) {
                throw new IllegalStateException("HEVC 送包失败 rc=" + sent);
            }
        } finally {
            av_packet_unref(inPkt);
        }
    }

    private void drainDecoder(ByteArrayOutputStream out, long ptsMs) {
        int rc;
        while ((rc = avcodec_receive_frame(dec, decFrame)) >= 0) {
            try {
                if (decFrame.width() <= 0 || decFrame.height() <= 0) {
                    continue;
                }
                ensureEncoder(decFrame.width(), decFrame.height());
                prepareFrame(decFrame);
                int sent = avcodec_send_frame(enc, encFrame);
                if (sent < 0) {
                    throw new IllegalStateException("H.264 送帧失败 rc=" + sent);
                }
                int prc;
                while ((prc = avcodec_receive_packet(enc, outPkt)) >= 0) {
                    try {
                        if (out != null && outPkt.size() > 0) {
                            byte[] data = new byte[outPkt.size()];
                            outPkt.data().get(data, 0, data.length);
                            out.write(data, 0, data.length);
                        }
                    } finally {
                        av_packet_unref(outPkt);
                    }
                }
                if (out != null && out.size() > 0) {
                    lastOutMs = ptsMs;
                }
            } finally {
                av_frame_unref(decFrame);
            }
        }
        if (rc != -11 /* EAGAIN */ && rc != -541478725 /* EOF */) {
            log.debug("[{}] HEVC 收帧返回 {}", did, rc);
        }
    }

    private void prepareFrame(AVFrame src) {
        int rc = av_frame_make_writable(encFrame);
        if (rc < 0) {
            throw new IllegalStateException("编码帧不可写 rc=" + rc);
        }
        if (sws == null || lastW != src.width() || lastH != src.height() || lastFmt != src.format()) {
            if (sws != null) {
                sws_freeContext(sws);
            }
            sws = sws_getContext(src.width(), src.height(), src.format(),
                    encFrame.width(), encFrame.height(), AV_PIX_FMT_YUV420P,
                    SWS_BILINEAR, null, null, (double[]) null);
            if (sws == null) {
                throw new IllegalStateException("创建缩放上下文失败");
            }
            lastW = src.width();
            lastH = src.height();
            lastFmt = src.format();
        }
        sws_scale_frame(sws, encFrame, src);
        encFrame.pts(lastOutMs + 1);
    }

    /** 转码输出分辨率（首帧就绪后可用），[width, height]；未就绪返回 null。 */
    public synchronized int[] outputDim() {
        if (enc == null || enc.width() <= 0) {
            return null;
        }
        return new int[]{enc.width(), enc.height()};
    }

    /** 上游重连 / IDR 重置：清空解码参考链，避免花屏。 */
    public synchronized void reset() {
        if (dec != null) {
            avcodec_flush_buffers(dec);
        }
        lastOutMs = -1;
    }

    @Override
    public synchronized void close() {
        if (sws != null) {
            sws_freeContext(sws);
            sws = null;
        }
        if (inPkt != null) { av_packet_free(inPkt); inPkt = null; }
        if (outPkt != null) { av_packet_free(outPkt); outPkt = null; }
        if (decFrame != null) { av_frame_free(decFrame); decFrame = null; }
        if (encFrame != null) { av_frame_free(encFrame); encFrame = null; }
        if (dec != null) { avcodec_free_context(dec); dec = null; }
        if (enc != null) { avcodec_free_context(enc); enc = null; }
        configuredSrcW = -1;
        configuredSrcH = -1;
        lastW = -1;
        lastH = -1;
        lastFmt = -1;
    }
}
