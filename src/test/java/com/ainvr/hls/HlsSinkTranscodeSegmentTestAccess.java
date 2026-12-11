package com.ainvr.hls;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVRational;

import java.util.ArrayList;
import java.util.List;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avutil.*;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 测试用 HEVC 合成帧工厂（供多个首片/分片测试复用）。 */
final class HlsSinkTranscodeSegmentTestAccess {
    static final int W = 640;
    static final int H = 360;

    private HlsSinkTranscodeSegmentTestAccess() {
    }

    /** 合成 count 帧 640x360 HEVC Annex-B 访问单元（ultrafast+zerolatency，g=15 贴近真机）。 */
    static byte[][] synthesizeHevcFrames(int count) throws Throwable {
        AVCodec codec = avcodec_find_encoder(AV_CODEC_ID_HEVC);
        av_log_set_level(AV_LOG_ERROR);
        AVCodecContext enc = avcodec_alloc_context3(codec);
        enc.width(W);
        enc.height(H);
        enc.pix_fmt(AV_PIX_FMT_YUV420P);
        enc.time_base(new AVRational().num(1).den(15));
        enc.framerate(new AVRational().num(15).den(1));
        AVDictionary opt = new AVDictionary();
        av_dict_set(opt, "preset", "ultrafast", 0);
        av_dict_set(opt, "tune", "zerolatency", 0);
        av_dict_set(opt, "g", "15", 0);
        assertTrue(avcodec_open2(enc, codec, opt) >= 0, "HEVC 编码器应能打开");
        av_dict_free(opt);

        AVFrame frame = av_frame_alloc();
        frame.format(AV_PIX_FMT_YUV420P);
        frame.width(W);
        frame.height(H);
        assertTrue(av_frame_get_buffer(frame, 32) >= 0);

        List<byte[]> out = new ArrayList<>();
        AVPacket pkt = av_packet_alloc();
        for (int i = 0; i < count; i++) {
            assertTrue(av_frame_make_writable(frame) == 0);
            fill(frame.data(0), W * H, (byte) (100 + (i % 4)));
            fill(frame.data(1), (W / 2) * (H / 2), (byte) 128);
            fill(frame.data(2), (W / 2) * (H / 2), (byte) 128);
            frame.pts(i);
            assertTrue(avcodec_send_frame(enc, frame) == 0);
            drain(enc, pkt, out);
        }
        avcodec_send_frame(enc, null);
        drain(enc, pkt, out);

        av_frame_free(frame);
        av_packet_free(pkt);
        avcodec_free_context(enc);
        assertTrue(out.size() >= count, "合成帧数应 ≥" + count + "，实际 " + out.size());
        return out.subList(0, count).toArray(new byte[0][]);
    }

    private static void fill(org.bytedeco.javacpp.BytePointer p, int len, byte v) {
        p.position(0);
        byte[] b = new byte[len];
        java.util.Arrays.fill(b, v);
        p.put(b, 0, len);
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
