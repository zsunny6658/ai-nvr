package com.ainvr.web;

import com.ainvr.codec.FfmpegLogConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * iNvr Web 服务入口。
 *
 * <p>启动后同时提供：
 * <ul>
 *   <li>HTTP Web 控制台 + REST API（默认 8080）：登录/设备/预览/录像全流程；</li>
 *   <li>内嵌 RTSP 下行服务（默认 8554）：{@code rtsp://主机:8554/<did>}。</li>
 * </ul>
 * RTSP、网页 HLS 预览、MP4 录像三类下行共享同一个 {@code StreamHub} 单例，
 * 同一摄像头无论被多少消费者使用都只占一条小米 CS2 上游连接。
 */
@SpringBootApplication(scanBasePackages = "com.ainvr")
@ConfigurationPropertiesScan("com.ainvr.web")
public class NvrWebApplication {

    public static void main(String[] args) {
        long t0 = System.currentTimeMillis();
        // v2.3.1 第四十三轮性能工程：分段计时日志，用于定位冷启动耗时（真机曾 122s）。
        // 在任何 ffmpeg native 调用之前熄灭逐帧日志洪水。
        // 放在 Spring 启动前，避免早于本类的静态初始化（如 SnapshotDecoder）重新打开告警。
        FfmpegLogConfig.install();
        long t1 = System.currentTimeMillis();
        System.out.println("[boot-perf] FfmpegLogConfig.install=" + (t1 - t0) + "ms");
        var ctx = SpringApplication.run(NvrWebApplication.class, args);
        long t2 = System.currentTimeMillis();
        System.out.println("[boot-perf] SpringApplication.run=" + (t2 - t1) + "ms, total=" + (t2 - t0) + "ms");
        // 主动触发 FFmpeg native 加载计时（首帧解码时才加载会让首次预览更慢）
        long t3 = System.currentTimeMillis();
        try {
            org.bytedeco.ffmpeg.global.avcodec.avcodec_version();
        } catch (Throwable ignore) {
        }
        System.out.println("[boot-perf] ffmpeg native first-touch(after context)="
                + (System.currentTimeMillis() - t3) + "ms");
    }
}
