package com.ainvr.hls;

import com.ainvr.miss.MissPacket;
import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static com.ainvr.miss.MissCommands.CODEC_H265;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * v2.3.1 第四十轮根因回归：<b>转码链路必须真正产出 fMP4 分片</b>。
 *
 * <p>真机事故：HlsSink muxer 已启动（日志「muxer 已启动（H.264 640x360）」），
 * 但 18s 内 index.m3u8 始终列不出 .m4s 分片 → liveChunk 超时 → live:false → 兼容画面。
 * 旧测试只验证 m3u8 解析逻辑，从不实例化真实 sink，覆盖不到「合成 HEVC→转码→muxer→分片」全链路。
 * 本测试用真实 libx265 合成 640×360 HEVC 帧流（与真机一致），以 15fps 设备时间戳喂给
 * 转码模式的 HlsSink，断言 videoPackets 持续增长且 index.m3u8 产出至少一个 .m4s 分片。</p>
 */
class HlsSinkTranscodeSegmentTest {

    private static final int W = 640;
    private static final int H = 360;
    private static final int FRAMES = 75;   // 5s @15fps，覆盖 targetSec=3 的分片周期

    @TempDir
    File tmp;

    @BeforeAll
    static void requireNative() {
        boolean ok;
        try {
            ok = org.bytedeco.ffmpeg.global.avcodec.avcodec_version() > 0
                    && avcodec_find_encoder(AV_CODEC_ID_HEVC) != null
                    && org.bytedeco.ffmpeg.global.avformat.avformat_version() > 0;
        } catch (LinkageError | Exception e) {
            ok = false;
        }
        assumeTrue(ok, "本机无 HEVC/muxer native，跳过端到端分片测试");
    }

    @Test
    void transcodeChainWithAudioProducesRealSegments() throws Throwable {
        // 真机差异：HLS 音频转码开启（Opus→AAC）。验证音视频交织时分片仍能产出。
        byte[][] hevc = synthesizeHevcFrames(FRAMES);
        byte[][] opus = synthesizeOpusPackets(FRAMES, 48000, 2);
        HlsSink sink = new HlsSink("1058566341", tmp, 6, 3, true, true);
        try {
            sink.onReset(1);
            int seq = 0;
            for (int i = 0; i < hevc.length; i++) {
                long tsMs = i * (1000L / 15);
                sink.onPacket(new MissPacket(CODEC_H265, seq++, 0, tsMs, hevc[i]), 1);
                if (i < opus.length) {
                    sink.onPacket(new MissPacket(com.ainvr.miss.MissCommands.CODEC_OPUS,
                            seq++, 0, tsMs, opus[i]), 1);
                }
            }
            System.out.println("SEGDIAG-AUDIO videoPackets=" + sink.videoPackets()
                    + " segments=" + sink.playlistSegmentNumbers()
                    + " files=" + java.util.Arrays.toString(tmp.list()));
            assertTrue(sink.videoPackets() > 0, "带音频时也应写入视频帧");
            assertTrue(!sink.playlistSegmentNumbers().isEmpty(),
                    "带音频时 index.m3u8 也应产出分片（真机首片超时若由此引起，此处复现）");
        } finally {
            sink.shutdown();
        }
    }

    /** 合成 48kHz/2ch Opus 包（20ms/包），与 HlsSink.AudioPipe 解码器配置一致。 */
    private static byte[][] synthesizeOpusPackets(int count, int rate, int ch) throws Throwable {
        AVCodec codec = avcodec_find_encoder(org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_OPUS);
        if (codec == null) {
            return new byte[0][];
        }
        AVCodecContext enc = avcodec_alloc_context3(codec);
        org.bytedeco.ffmpeg.avutil.AVChannelLayout layout = new org.bytedeco.ffmpeg.avutil.AVChannelLayout();
        org.bytedeco.ffmpeg.global.avutil.av_channel_layout_default(layout, ch);
        enc.ch_layout(layout);
        enc.sample_rate(rate);
        enc.sample_fmt(org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16);
        enc.bit_rate(48000);
        assertTrue(avcodec_open2(enc, codec, (AVDictionary) null) >= 0);
        int fs = enc.frame_size();
        AVFrame frame = av_frame_alloc();
        frame.format(org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16);
        frame.ch_layout(layout);
        frame.sample_rate(rate);
        frame.nb_samples(fs);
        assertTrue(av_frame_get_buffer(frame, 0) >= 0);
        AVPacket pkt = av_packet_alloc();
        List<byte[]> out = new ArrayList<>();
        for (int n = 0; n < count && out.size() < count; n++) {
            for (int i = 0; i < fs; i++) {
                short s = (short) (Math.sin(2 * Math.PI * 440 * i / rate) * 6000);
                for (int c = 0; c < ch; c++) {
                    frame.data(0).getPointer((long) (i * ch + c) * 2).putShort(s);
                }
            }
            frame.pts(n * fs);
            assertEquals0(avcodec_send_frame(enc, frame));
            int rc;
            while ((rc = avcodec_receive_packet(enc, pkt)) == 0) {
                byte[] b = new byte[(int) pkt.size()];
                pkt.data().get(b, 0, b.length);
                out.add(b);
                av_packet_unref(pkt);
            }
        }
        av_frame_free(frame);
        av_packet_free(pkt);
        avcodec_free_context(enc);
        return out.toArray(new byte[0][]);
    }

    @Test
    void segmentsResumeAfterReconnectMidStream() throws Throwable {
        // 真机时序：上游建连→首帧→muxer 启动，随后又重连一次（onReset→waitKey=true+
        // transcoder.reset()）。验证重连后仍能等新 IDR 续接、继续产出分片。
        byte[][] hevc = synthesizeHevcFrames(FRAMES * 2);
        HlsSink sink = new HlsSink("1058566341", tmp, 6, 3, false, true);
        try {
            sink.onReset(1);
            int seq = 0;
            for (int i = 0; i < hevc.length; i++) {
                // 第 20 帧模拟上游重连（generation 递增）
                int gen = i >= 20 ? 2 : 1;
                if (i == 20) {
                    sink.onReset(2);
                }
                long tsMs = i * (1000L / 15);
                sink.onPacket(new MissPacket(CODEC_H265, seq++, 0, tsMs, hevc[i]), gen);
            }
            System.out.println("SEGDIAG-RECONNECT videoPackets=" + sink.videoPackets()
                    + " segments=" + sink.playlistSegmentNumbers());
            assertTrue(sink.videoPackets() > 0, "重连后应继续写入视频帧");
            assertTrue(!sink.playlistSegmentNumbers().isEmpty(),
                    "重连后应等新 IDR 续接并继续产出分片");
        } finally {
            sink.shutdown();
        }
    }

    @Test
    void transcodeChainProducesRealSegments() throws Throwable {
        byte[][] hevc = synthesizeHevcFrames(FRAMES);
        HlsSink sink = new HlsSink("1058566341", tmp, 6, 3, false, true);
        try {
            sink.onReset(1);
            int seq = 0;
            for (int i = 0; i < hevc.length; i++) {
                long tsMs = i * (1000L / 15);
                sink.onPacket(new MissPacket(CODEC_H265, seq++, 0, tsMs, hevc[i]), 1);
            }
            System.out.println("SEGDIAG videoPackets=" + sink.videoPackets()
                    + " segments=" + sink.playlistSegmentNumbers()
                    + " files=" + java.util.Arrays.toString(tmp.list()));
            assertTrue(sink.videoPackets() > 0,
                    "转码链路应写入视频帧（videoPackets>0），实际 " + sink.videoPackets());
            assertTrue(!sink.playlistSegmentNumbers().isEmpty(),
                    "index.m3u8 应产出至少一个已完成分片（真机首片超时即此处为空）");
        } finally {
            sink.shutdown();
        }
    }

    private static byte[][] synthesizeHevcFrames(int frames) throws Throwable {
        AVCodec codec = avcodec_find_encoder(AV_CODEC_ID_HEVC);
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(
                org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);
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
            assertEquals0(av_frame_make_writable(frame));
            fill(frame.data(0), W * H, (byte) (100 + (i % 4)));
            fill(frame.data(1), (W / 2) * (H / 2), (byte) 128);
            fill(frame.data(2), (W / 2) * (H / 2), (byte) 128);
            frame.pts(i);
            assertEquals0(avcodec_send_frame(enc, frame));
            drain(enc, pkt, out);
        }
        avcodec_send_frame(enc, null);
        drain(enc, pkt, out);

        av_frame_free(frame);
        av_packet_free(pkt);
        avcodec_free_context(enc);

        assertTrue(out.size() >= frames, "合成帧数应 ≥" + frames + "，实际 " + out.size());
        return out.subList(0, frames).toArray(new byte[0][]);
    }

    private static void assertEquals0(int rc) {
        assertTrue(rc == 0, "ffmpeg 调用应返回 0，实际 " + rc);
    }

    private static void fill(org.bytedeco.javacpp.BytePointer p, int len, byte v) {
        p.position(0);
        byte[] block = new byte[len];
        java.util.Arrays.fill(block, v);
        p.put(block, 0, len);
        p.position(0);
    }

    private static void drain(AVCodecContext enc, AVPacket pkt, List<byte[]> out) {
        int rc;
        while ((rc = avcodec_receive_packet(enc, pkt)) == 0) {
            byte[] b = new byte[(int) pkt.size()];
            pkt.data().get(b, 0, b.length);
            out.add(b);
            av_packet_unref(pkt);
        }
    }
}
