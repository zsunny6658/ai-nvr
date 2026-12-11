package com.ainvr.hls;

import com.ainvr.miss.MissPacket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;

import static com.ainvr.miss.MissCommands.CODEC_H265;
import static com.ainvr.hls.HlsSinkTranscodeSegmentTestAccess.synthesizeHevcFrames;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * v2.3.1 第四十三轮性能工程：证明「分片时长 hls_time 直接决定首片延迟」这一机制真实有效。
 *
 * <p>负向用例（mutation）：若把 HlsSink 的 hls_time 恒定为 3（忽略构造参数 targetSec），
 * 本测试的 {@code shortTargetProducesFirstSegmentSooner} 必然失败——因为 hls_time=1 的首片帧数
 * 会退回到 3s 的水平。以此证明该优化不是"看起来改了"而是真的生效。</p>
 */
class FirstSegmentLatencyTest {

    private static final int FRAMES = 180; // 12s @15fps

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
        assumeTrue(ok, "本机无 HEVC native，跳过首片延迟测试");
    }

    /** 首片在第几帧出现（喂入合成 HEVC 帧，返回 1-based 帧号；-1 表示 12s 内未出片）。 */
    private int firstSegmentFrame(long targetSec) throws Throwable {
        byte[][] hevc = synthesizeHevcFrames(FRAMES);
        File dir = Files.createTempDirectory("firstseg-" + targetSec).toFile();
        HlsSink sink = new HlsSink("bench", dir, 6, targetSec, false, true);
        try {
            sink.onReset(1);
            int seq = 0;
            for (int i = 0; i < hevc.length; i++) {
                sink.onPacket(new MissPacket(CODEC_H265, seq++, 0, i * (1000L / 15), hevc[i]), 1);
                if (!sink.playlistSegmentNumbers().isEmpty()) {
                    return i + 1;
                }
            }
            return -1;
        } finally {
            sink.shutdown();
        }
    }

    @Test
    void shortTargetProducesFirstSegmentSooner() throws Throwable {
        int f3 = firstSegmentFrame(3);
        int f1 = firstSegmentFrame(1);
        assertTrue(f3 > 0, "hls_time=3 应产出首片");
        assertTrue(f1 > 0, "hls_time=1 应产出首片");
        // 抖音/微基准实测：3s≈61帧、1s≈31帧。留足余量：1s 必须比 3s 至少早 12 帧（0.8s）。
        assertTrue(f3 - f1 >= 12,
                "首片快切必须真实生效：hls_time=1 应比 3 至少早 12 帧，实际 f3=" + f3 + " f1=" + f1
                        + "（若此断言失败，检查 HlsSink.Muxer.open 是否把 hls_time 写死为 3）");
    }

    @Test
    void shortTargetStillProducesPlayableSegment() throws Throwable {
        int f1 = firstSegmentFrame(1);
        assertTrue(f1 > 0 && f1 <= FRAMES, "hls_time=1 首片应在测试窗口内出现，实际帧号 " + f1);
    }
}
