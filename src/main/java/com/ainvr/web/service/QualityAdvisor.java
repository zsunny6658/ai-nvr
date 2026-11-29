package com.ainvr.web.service;

import com.ainvr.hub.StreamHub;
import com.ainvr.miss.MissCommands;
import org.springframework.stereotype.Component;

/**
 * 预览取流清晰度「智能建议」：按机器性能 + 网络能力给出保守档位，兼顾流畅与清晰。
 *
 * <p><b>背景（v2.3.1 第三十四轮）：</b>此前 Web 设置页的档位 0 标注为「自适应」，
 * 用户普遍以为是最省资源的档位，实际米家协议 {@code videoquality:0} 是
 *「由设备决定」→ 取最高码流（2K/4K）。本项目 3 路 2K/4K 同时做 HLS fMP4 mux
 * + 录像 mux 时，订阅队列持续打满（真机丢包 268 万），媒体时间轴为消 gap 反复冻结，
 * 播放器看到 100-200s 的墙钟延迟。降档是根治该过载的关键。</p>
 *
 * <p><b>建议规则（目标：默认约 1k，够用且不拖垮 NAS）：</b>
 * <ol>
 *   <li>型号兼容硬约束优先：046c04/72ac1 需 3、hlc8 需 1（见 {@link MissCommands#defaultQuality}），
 *       这些是「能出画面」的前提，不因性能建议而改写；</li>
 *   <li>机器性能弱（CPU 逻辑核 ≤ 2）→ SD(1)；</li>
 *   <li>当前并发取流路数多（≥ 3，含 HLS/录像/RTSP 订阅）→ SD(1)，避免多路叠加压垮 mux；</li>
 *   <li>局域网不可达（走云端 P2P/中继，带宽与抖动更差）→ SD(1)；</li>
 *   <li>其余情况 → HD(2，约 720p/1k)。</li>
 * </ol>
 * 建议值只用于「未显式设置」的设备与设置页提示；用户显式选定的档位始终优先。</p>
 */
@Component
public class QualityAdvisor {

    /** 建议档位：0=设备自适应(最高码流,不推荐) 1=SD 2=HD(约1k) 3=超清。 */
    public static final String SD = "1";
    public static final String HD = "2";

    private final DeviceProbe deviceProbe;
    private final StreamHub streamHub;

    public QualityAdvisor(DeviceProbe deviceProbe, StreamHub streamHub) {
        this.deviceProbe = deviceProbe;
        this.streamHub = streamHub;
    }

    /**
     * 给出该设备当前环境下的建议档位与人类可读理由。
     *
     * @param did   设备 DID（用于局域网可达性探测）
     * @param model 设备型号
     */
    public Advice advise(String did, String model) {
        // 1) 型号硬约束：这些档位是「能出画面」的前提，优先于性能建议
        String modelDefault = MissCommands.defaultQuality(model);
        if (!HD.equals(modelDefault)) {
            String why = "3".equals(modelDefault)
                    ? "该型号需超清档才能正常出画面"
                    : "该型号在高清档取不到画面，需固定标清";
            return new Advice(modelDefault, why, true);
        }

        int cores = Runtime.getRuntime().availableProcessors();
        int streams = streamHub == null ? 0 : streamHub.activeDids().size();
        Boolean lan = deviceProbe == null ? null : deviceProbe.reachable(did);
        boolean lanOk = Boolean.TRUE.equals(lan);

        if (cores <= 2) {
            return new Advice(SD, "CPU 仅 " + cores + " 核，建议标清以保流畅", false);
        }
        if (streams >= 3) {
            return new Advice(SD, "当前 " + streams + " 路并发取流，建议标清减轻负载", false);
        }
        if (lan != null && !lanOk) {
            return new Advice(SD, "局域网不可达（走云端中继），建议标清省带宽", false);
        }
        String net = lan == null ? "网络探测中" : "局域网可达";
        return new Advice(HD, cores + " 核 · " + net + " · " + streams + " 路并发，高清约 1k 够用", false);
    }

    /** 只要档位字符串（供取流路径使用）。 */
    public String recommend(String did, String model) {
        return advise(did, model).quality();
    }

    public record Advice(String quality, String reason, boolean hardwareRequired) {
    }
}
