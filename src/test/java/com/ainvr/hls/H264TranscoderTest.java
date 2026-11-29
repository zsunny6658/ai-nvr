package com.ainvr.hls;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * v2.3.1 第三十七轮：H.265→H.264 转码器的健壮性测试。
 *
 * <p>本机 FFmpeg 构建通常无 HEVC 编码器（libx265），无法现场合成 HEVC 帧做端到端转码验证；
 * 端到端正确性依赖真机验收。这里保证：原生库缺失/垃圾输入时不崩溃、资源释放幂等，
 * 避免转码器把 HLS 预览链路拖崩。</p>
 */
class H264TranscoderTest {

    @BeforeAll
    static void requireNative() {
        boolean ok;
        try {
            ok = org.bytedeco.ffmpeg.global.avcodec.avcodec_version() > 0;
        } catch (LinkageError | Exception e) {
            ok = false;
        }
        assumeTrue(ok, "本机未加载 FFmpeg 原生库，跳过转码器原生测试");
    }

    @Test
    void nativeCodecsAvailableOnServerBuild() {
        // 服务端 Linux native 带 libx264 + HEVC 解码器，两缺一则转码不可用
        assertTrue(avcodec_find_encoder(AV_CODEC_ID_H264) != null,
                "H.264 编码器不可用，服务端无法转码成手机可播的 avc1");
        assertTrue(avcodec_find_decoder(AV_CODEC_ID_HEVC) != null,
                "HEVC 解码器不可用，服务端无法解码摄像头 H.265 流");
    }

    @Test
    void garbageInputIsSkippedWithoutCrash() {
        H264Transcoder t = new H264Transcoder("test-did");
        try {
            assertNull(t.transcode(null, 100));
            assertNull(t.transcode(new byte[0], 200));
            assertNull(t.transcode(new byte[]{1, 2, 3, 4, 5}, 300));
            // 时间戳非递增也应安全跳过
            assertNull(t.transcode(new byte[]{0, 0, 0, 1}, 300));
        } finally {
            assertDoesNotThrow(t::close);
        }
    }

    @Test
    void closeIsIdempotent() {
        H264Transcoder t = new H264Transcoder("test-did");
        assertDoesNotThrow(t::close);
        assertDoesNotThrow(t::close);
    }

    @Test
    void resetBeforeOpenIsSafe() {
        H264Transcoder t = new H264Transcoder("test-did");
        assertDoesNotThrow(t::reset);
        assertNull(t.outputDim());
        assertDoesNotThrow(t::close);
    }
}
