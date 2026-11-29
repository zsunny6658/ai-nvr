package com.ainvr.hls;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_open2;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_packet;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_frame;
import static org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_alloc;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_free;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_make_writable;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * v2.3.1 第三十八轮根因回归：<b>连续帧不得重复重建 H.264 编码器</b>。
 *
 * <p>真机事故：{@code ensureEncoder} 旧写法拿缩放后的 enc.width(854) 比源宽(864)，
 * 永远不等 → 每帧 free+realloc 编码器，30 秒重建 32 次，CPU 打满、HlsSink 队列丢包、
 * 直播延迟累积到数百秒。此测试现场合成 864×480 HEVC 帧（宽度刻意 >854 触发缩放路径），
 * 连续喂 30 帧，通过反射断言编码器上下文对象 {@code enc} 全程是同一个实例——
 * 旧代码每帧都会 avcodec_free_context + 重新分配，实例必变，测试必挂。</p>
 */
class H264TranscoderRebuildTest {

    private static final int W = 864;   // > MAX_WIDTH(854)，确保走缩放路径（bug 触发条件）
    private static final int H = 480;
    private static final int FRAMES = 30;

    @BeforeAll
    static void requireNative() {
        boolean ok;
        try {
            ok = org.bytedeco.ffmpeg.global.avcodec.avcodec_version() > 0
                    && avcodec_find_encoder(AV_CODEC_ID_HEVC) != null;
        } catch (LinkageError | Exception e) {
            ok = false;
        }
        assumeTrue(ok, "本机无 HEVC 编码器，跳过合成帧端到端测试");
    }

    /**
     * v2.3.1 第三十九轮根因回归：<b>转码后 IDR 必须足够密</b>，否则上游重连后
     * HlsSink.waitKey=true 等稀疏 IDR 会让分片停滞 → liveChunk 超时 → live:false → 兼容画面。
     * 源 HEVC 每约 1.2s 一个 IDR；libx264 默认 keyint=250 只有约 6s 一个。
     * 断言转码输出 IDR 数 ≥ 源的一半（修复前 2/16 必挂，修复后 13/16 通过）。
     */
    @Test
    void transcodedIdrFrequencyTracksSource() throws Throwable {
        byte[][] hevcFrames = synthesizeHevcFrames(200);
        int srcIdr = 0;
        for (byte[] f : hevcFrames) {
            if (com.ainvr.miss.NalUnits.containsIdr(true, f)) srcIdr++;
        }
        assertTrue(srcIdr >= 8, "源流应有足够 IDR 供对比，实际 " + srcIdr);

        H264Transcoder t = new H264Transcoder("idr-test");
        int outIdr = 0;
        try {
            long pts = 0;
            for (byte[] frame : hevcFrames) {
                byte[] h264 = t.transcode(frame, pts);
                pts += 100;
                if (h264 != null && com.ainvr.miss.NalUnits.containsIdr(false, h264)) {
                    outIdr++;
                }
            }
        } finally {
            t.close();
        }
        assertTrue(outIdr >= srcIdr / 2,
                "转码后 IDR(" + outIdr + ") 应 ≥ 源(" + srcIdr + ")的一半；"
                        + "过稀会导致重连后 waitKey 卡死、分片停滞（keyint 未设小？）");
    }

    @Test
    void encoderInstanceStableAcrossManyFrames() throws Throwable {
        byte[][] hevcFrames = synthesizeHevcFrames(FRAMES);
        assertEquals(FRAMES, hevcFrames.length, "应合成 " + FRAMES + " 帧 HEVC");
        for (byte[] f : hevcFrames) {
            assertNotNull(f);
            assertTrue(f.length > 10, "每帧应是非空 HEVC AU");
        }

        Field encField = H264Transcoder.class.getDeclaredField("enc");
        encField.setAccessible(true);

        H264Transcoder t = new H264Transcoder("rebuild-test");
        AVCodecContext firstEnc = null;
        int outputs = 0;
        try {
            long pts = 0;
            for (byte[] frame : hevcFrames) {
                if (t.transcode(frame, pts) != null) {
                    outputs++;
                }
                pts += 100; // 100ms 步进 > 1000/15，确保每帧都真正编码输出

                AVCodecContext cur = (AVCodecContext) encField.get(t);
                assertNotNull(cur, "编码至少一帧后 enc 应已创建");
                if (firstEnc == null) {
                    firstEnc = cur;
                } else {
                    assertSame(firstEnc, cur,
                            "编码器上下文不应在连续帧间被重建（每帧 free+realloc bug 复发）");
                }
            }
            assertTrue(outputs > 0, "应至少产出 1 帧 H.264（转码链路真的跑通）");

            int[] dim = t.outputDim();
            assertNotNull(dim, "转码器应已就绪并报告输出尺寸");
            assertEquals(854, dim[0], "输出宽度应缩到 MAX_WIDTH=854");
            assertTrue(dim[1] % 2 == 0, "输出高度应为偶数");
        } finally {
            t.close();
        }
    }

    /** 用 libx265 合成指定帧数的 HEVC Annex-B AU（ultrafast+zerolatency）。 */
    private static byte[][] synthesizeHevcFrames(int frames) throws Throwable {
        AVCodec codec = avcodec_find_encoder(AV_CODEC_ID_HEVC);
        AVCodecContext enc = avcodec_alloc_context3(codec);
        enc.width(W);
        enc.height(H);
        enc.pix_fmt(AV_PIX_FMT_YUV420P);
        enc.time_base(new AVRational().num(1).den(15));
        enc.framerate(new AVRational().num(15).den(1));
        AVDictionary opt = new AVDictionary();
        av_dict_set(opt, "preset", "ultrafast", 0);
        av_dict_set(opt, "tune", "zerolatency", 0);
        assertTrue(avcodec_open2(enc, codec, opt) >= 0, "HEVC 编码器应能打开");
        av_dict_free(opt);

        AVFrame frame = av_frame_alloc();
        frame.format(AV_PIX_FMT_YUV420P);
        frame.width(W);
        frame.height(H);
        assertTrue(av_frame_get_buffer(frame, 32) >= 0);

        List<byte[]> out = new ArrayList<>();
        AVPacket pkt = av_packet_alloc();
        for (int i = 0; i < frames; i++) {
            assertEquals(0, av_frame_make_writable(frame));
            // 低运动画面：相邻帧仅差 1（模拟真机静止监控场景）。
            // 关键：不能用大幅变化灰度，否则 libx264 场景切换检测(sc_threshold)会频繁插 IDR，
            // 掩盖 keyint=250 稀疏问题——真机正是静止画面下 IDR 稀疏导致 waitKey 卡死。
            fill(frame.data(0), W * H, (byte) (100 + (i % 4)));
            fill(frame.data(1), (W / 2) * (H / 2), (byte) 128);
            fill(frame.data(2), (W / 2) * (H / 2), (byte) 128);
            frame.pts(i);
            assertEquals(0, avcodec_send_frame(enc, frame));
            drainPackets(enc, pkt, out);
        }
        avcodec_send_frame(enc, null);
        drainPackets(enc, pkt, out);

        av_frame_free(frame);
        av_packet_free(pkt);
        avcodec_free_context(enc);

        assertTrue(out.size() >= frames, "合成帧数应 ≥" + frames + "，实际 " + out.size());
        return out.subList(0, frames).toArray(new byte[0][]);
    }

    private static void fill(org.bytedeco.javacpp.BytePointer p, int len, byte v) {
        p.position(0);
        byte[] block = new byte[len];
        java.util.Arrays.fill(block, v);
        p.put(block, 0, len);
        p.position(0);
    }

    private static void drainPackets(AVCodecContext enc, AVPacket pkt, List<byte[]> out) {
        int rc;
        while ((rc = avcodec_receive_packet(enc, pkt)) == 0) {
            byte[] b = new byte[(int) pkt.size()];
            pkt.data().get(b, 0, b.length);
            out.add(b);
            av_packet_unref(pkt);
        }
    }
}
