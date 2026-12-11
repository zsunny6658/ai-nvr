package com.ainvr.hls;

import com.ainvr.miss.MissPacket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static com.ainvr.hls.HlsSinkTranscodeSegmentTestAccess.synthesizeHevcFrames;
import static com.ainvr.miss.MissCommands.CODEC_H265;
import static org.bytedeco.ffmpeg.global.avutil.av_log_set_level;
import static org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * v2.3.1 第四十三轮自适应 HEVC 透传的负向用例：证明「透传真的产出 hvc1、转码真的产出 avc1」。
 *
 * <p>负向（mutation）：若 HlsSink 构造时忽略 transcodeH264 参数、永远转码，
 * {@code passthroughInitIsHvc1} 会因 init.mp4 是 avc1 而失败；反之若永远透传，
 * {@code transcodeInitIsAvc1} 会失败。以此证明开关不是摆设。</p>
 */
class NativeHevcPassthroughTest {

    private static final int FRAMES = 90; // 6s @15fps，够产出首片

    @BeforeAll
    static void requireNative() {
        boolean ok;
        try {
            ok = org.bytedeco.ffmpeg.global.avcodec.avcodec_version() > 0
                    && org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder(
                            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC) != null;
        } catch (LinkageError | Exception e) {
            ok = false;
        }
        assumeTrue(ok, "本机无 HEVC native，跳过透传测试");
        av_log_set_level(AV_LOG_ERROR);
    }

    /** 跑一条流，返回 init.mp4 字节与 sink 是否处于转码模式。 */
    private record Result(byte[] init, boolean transcoding, long videoPackets) { }

    private Result run(boolean transcodeH264) throws Throwable {
        byte[][] hevc = synthesizeHevcFrames(FRAMES);
        File dir = Files.createTempDirectory("native-hevc-" + transcodeH264).toFile();
        HlsSink sink = new HlsSink("bench", dir, 6, 1, false, transcodeH264);
        try {
            sink.onReset(1);
            int seq = 0;
            for (int i = 0; i < hevc.length; i++) {
                sink.onPacket(new MissPacket(CODEC_H265, seq++, 0, i * (1000L / 15), hevc[i]), 1);
            }
            File init = new File(dir, "init.mp4");
            byte[] bytes = init.isFile() ? Files.readAllBytes(init.toPath()) : new byte[0];
            return new Result(bytes, sink.isTranscoding(), sink.videoPackets());
        } finally {
            sink.shutdown();
        }
    }

    /** 在 fMP4 init 里找 fourcc（hvc1/hev1/avc1）——stsd sample entry type。 */
    private static boolean containsFourCC(byte[] data, String fourcc) {
        if (data.length < 12) {
            return false;
        }
        String s = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
        return s.contains(fourcc);
    }

    @Test
    void passthroughInitIsHvc1() throws Throwable {
        Result r = run(false); // transcodeH264=false → HEVC 透传
        assertFalse(r.transcoding(), "透传模式 isTranscoding 必须为 false");
        assertTrue(r.videoPackets() > 0, "透传模式也应写入视频帧");
        assertTrue(r.init.length > 0, "透传模式应产出 init.mp4");
        assertTrue(containsFourCC(r.init, "hvc1") || containsFourCC(r.init, "hev1"),
                "透传 init.mp4 应含 hvc1/hev1 fourcc，实际前 64 字节="
                        + hex(java.util.Arrays.copyOf(r.init, Math.min(64, r.init.length))));
        assertFalse(containsFourCC(r.init, "avc1"), "透传 init.mp4 不应含 avc1");
    }

    @Test
    void transcodeInitIsAvc1() throws Throwable {
        Result r = run(true); // transcodeH264=true → H.264 转码
        assertTrue(r.transcoding(), "转码模式 isTranscoding 必须为 true");
        assertTrue(r.videoPackets() > 0, "转码模式应写入视频帧");
        assertTrue(r.init.length > 0, "转码模式应产出 init.mp4");
        assertTrue(containsFourCC(r.init, "avc1"),
                "转码 init.mp4 应含 avc1 fourcc，实际前 64 字节="
                        + hex(java.util.Arrays.copyOf(r.init, Math.min(64, r.init.length))));
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
