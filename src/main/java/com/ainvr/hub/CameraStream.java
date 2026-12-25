package com.ainvr.hub;

import com.ainvr.miss.MissClient;
import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;
import com.ainvr.miss.NalUnits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * 单台摄像头的唯一上游取流会话（单通道复用的核心）。
 *
 * <p>对同一台设备，全局只允许存在一个 {@code CameraStream}，也就只占用一条 CS2/MISS 上游连接；
 * 录像、RTSP、CLI 落盘等都作为 {@link StreamSink} 订阅到这里，由唯一的上游取流线程扇出。</p>
 *
 * <p>职责：</p>
 * <ul>
 *   <li><b>引用计数</b>：第一个订阅者到来时拉起上游，最后一个离开时停止（VideoStop/断连），不空占通道。</li>
 *   <li><b>自动重连</b>：读包异常 / 15s 无媒体包即判定断流，重新 miss_get_vendor→握手→登录→VideoStart，
 *       退避 1/2/4/8/16/30s 封顶，期间无限重试。</li>
 *   <li><b>GOP 缓存</b>：缓存最近一个关键帧（含 VPS/SPS/PPS/IDR）以来的视频包，新订阅者立即回放，做到秒开。</li>
 *   <li><b>隔离慢消费者</b>：每个订阅者独立有界队列 + 独立派发线程，任何消费者阻塞都不会拖垮上游取流。</li>
 * </ul>
 */
public final class CameraStream {

    private static final Logger log = LoggerFactory.getLogger(CameraStream.class);

    /** 单个订阅者的有界队列容量（包）。录像写盘很快，正常不会触顶；满则丢该包并计数告警。 */
    private static final int SUBSCRIBER_QUEUE_CAPACITY = 1000;
    /**
     * 单个订阅者队列的字节硬上限（v2.3.1 内存治理）：队列按「包数」限界时，一个 3.5K 关键帧
     * 可达数百 KB，1000 包足以在堆内囤积数百 MB 并在老年代堆积；增加字节维度背压，慢消费者
     * 一旦积压到该上限即丢弃最旧趋势的新包并计数，把单订阅者囤积内存锁死在 32MB 以内。
     */
    private static final long SUBSCRIBER_QUEUE_MAX_BYTES = 32L * 1024 * 1024;
    /** GOP 缓存硬上限，防止极端情况下内存膨胀（3.5K 一个 GOP 通常远小于此）。 */
    private static final int GOP_MAX_BYTES = 16 * 1024 * 1024;
    /**
     * 重连退避：首跳 200ms（对齐 go2rtc——CS2 上游约每 110s 固有断一次，设备接受立即重连），
     * 仅在连续失败时才翻倍退避并封顶 30s。
     */
    private static final long[] BACKOFF_MS = {200, 500, 1_000, 2_000, 4_000, 8_000, 16_000, 30_000};

    private final String did;
    private final String model;
    private final MissOpener opener;

    private final Object lifecycleLock = new Object();
    /** 上游分发锁：串行化"取流广播 / 重连 reset / 新订阅回放 GOP"，保证不重不漏。 */
    private final Object deliverLock = new Object();

    private final CopyOnWriteArrayList<Subscription> subscriptions = new CopyOnWriteArrayList<>();
    private final List<MissPacket> gop = new ArrayList<>();
    private long gopBytes;

    private volatile boolean running;
    private Thread upstreamThread;
    private volatile MissClient current;
    private volatile int generation;

    /** 退避等待锁：设备重新上线 / 清晰度变更时可立即打断长达 5 分钟的熔断等待。 */
    private final Object backoffLock = new Object();
    /** 由 {@link #wakeup} 置位，runUpstream 读到后清零退避并立即重连。 */
    private volatile boolean wakeupRequested;
    /** 当前上游是否收到过媒体包（云台控制要求会话可用）。 */
    private volatile boolean healthy;
    private volatile long lastFrameAt;
    private volatile long lastErrorAt;
    /** 连续「一个媒体包都没收到」的连接次数，用于重连熔断。 */
    private volatile int consecutiveNoFrame;

    /**
     * 休眠闸门（v2.3.1）：入参 did，返回 true=摄像头休眠中不应拨流。
     * 由 {@code StreamHub.setSleepGate} 注入（实现在 web.service.MiotSleepService，
     * hub 层不直接依赖，避免包间环）。
     */
    private volatile java.util.function.Predicate<String> sleepGate;
    /** 休眠挂起日志去重：同一轮休眠只打一次。 */
    private volatile boolean sleepHoldLogged;

    public CameraStream(String did, String model, MissOpener opener) {
        this.did = did;
        this.model = model;
        this.opener = opener;
    }

    /** 注入休眠闸门（应用装配时调用一次）。 */
    public void setSleepGate(java.util.function.Predicate<String> gate) {
        this.sleepGate = gate;
    }

    /** 该摄像头当前是否处于休眠（闸门未注入或探测未知时视为不休眠，不拦截）。
     *  v2.3.1 热修复：sleeping() 返回可空 Boolean，经 Predicate 方法引用拆箱时
     *  探测未知（null）会 NPE 把取流线程打死（快照/多宫格全部失效的根因）——
     *  闸门任何异常一律降级为「不拦截」，绝不阻断正常取流。 */
    private boolean isSleeping() {
        java.util.function.Predicate<String> g = sleepGate;
        if (g == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(g.test(did));
        } catch (RuntimeException e) {
            log.debug("[{}] 休眠闸门调用异常（按不休眠处理）：{}", did, e.toString());
            return false;
        }
    }

    /** 该设备当前是否被休眠闸门挂起（活跃取流统计剔除之，真实反映占用上游通道的设备数）。 */
    public boolean sleepHeld() {
        return isSleeping();
    }

    public String did() {
        return did;
    }

    public String model() {
        return model;
    }

    public int generation() {
        return generation;
    }

    public int subscriberCount() {
        return subscriptions.size();
    }

    /**
     * 订阅该摄像头。首个订阅会启动唯一上游；新订阅立即获得当前 GOP 回放。
     */
    public void subscribe(StreamSink sink) {
        if (sink == null) {
            throw new IllegalArgumentException("sink 不能为空");
        }
        boolean needStart;
        Subscription sub = new Subscription(sink);
        synchronized (lifecycleLock) {
            needStart = !running;
            if (needStart) {
                running = true;
                startUpstream();
            }
            subscriptions.add(sub);
            synchronized (deliverLock) {
                sub.start();
                // 先告知当前代数（未连接时为 0，连接成功后会再 reset 一次），再回放当前 GOP
                sub.dispatchReset(generation);
                for (MissPacket p : gop) {
                    sub.offerPacket(new PacketEvent(generation, p));
                }
            }
        }
        log.info("摄像头 {} 新增订阅者（当前 {} 个，{}）", did, subscriptions.size(),
                needStart ? "已请求启动唯一上游" : "复用现有上游");
    }

    /**
     * 取消订阅；最后一个取消时停止并断开唯一上游，释放通道。
     */
    public void unsubscribe(StreamSink sink) {
        boolean needStop = false;
        Thread toJoin = null;
        Subscription removed = null;
        synchronized (lifecycleLock) {
            Subscription found = null;
            for (Subscription s : subscriptions) {
                if (s.sink == sink) {
                    found = s;
                    break;
                }
            }
            if (found == null) {
                return;
            }
            subscriptions.remove(found);
            found.close();
            removed = found;
            log.info("摄像头 {} 移除订阅者（剩余 {} 个）", did, subscriptions.size());
            if (subscriptions.isEmpty() && running) {
                running = false;
                needStop = true;
                toJoin = upstreamThread;
                if (upstreamThread != null) {
                    upstreamThread.interrupt();
                }
                MissClient c = current;
                current = null;
                closeQuietly(c);
            }
        }
        if (needStop && toJoin != null) {
            try {
                toJoin.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            log.info("摄像头 {} 已无订阅者，唯一上游通道已释放", did);
        }
        // v1.2.15：退订后等分发线程退出再让调用方 purge()，避免与在途回调并发释放原生资源
        if (removed != null) {
            removed.awaitStop();
        }
    }

    /** 彻底停止（服务关闭时调用）。 */
    public void shutdown() {
        List<Subscription> closing;
        synchronized (lifecycleLock) {
            closing = new ArrayList<>(subscriptions);
            for (Subscription s : closing) {
                s.close();
            }
            subscriptions.clear();
            if (running) {
                running = false;
                if (upstreamThread != null) {
                    upstreamThread.interrupt();
                }
                MissClient c = current;
                current = null;
                closeQuietly(c);
            }
        }
        for (Subscription s : closing) {
            s.awaitStop();
        }
    }

    // ------------------------------------------------------------------
    // 唯一上游取流线程
    // ------------------------------------------------------------------

    private void startUpstream() {
        generation = 0;
        upstreamThread = new Thread(this::runUpstream, "cs2-upstream-" + did);
        upstreamThread.setDaemon(true);
        upstreamThread.start();
    }

    private void runUpstream() {
        int backoffIndex = 0;
        while (running) {
            // v2.3.1 休眠闸门：摄像头休眠时上游不出流，持续拨流只会每次「15s 无媒体包」
            // 失败再重拨——且退避会被局域网可达性探测的 wakeup 不断清零（休眠设备的
            // 唤醒监听仍应答 CS2 探测，被误判「恢复可达」），形成 15 秒一轮的重连风暴。
            // 休眠期间挂起：每 60s 自查一次，或被 wakeup 打断（真正唤醒时
            // MiotSleepService 探测到休眠解除会触发 wakeup，立即恢复拨流）。
            if (isSleeping()) {
                if (!sleepHoldLogged) {
                    sleepHoldLogged = true;
                    log.info("[{}] 摄像头休眠中，暂停上游取流（唤醒后自动恢复）", did);
                }
                synchronized (backoffLock) {
                    if (!wakeupRequested) {
                        try {
                            backoffLock.wait(60_000);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            if (!running) {
                                break;
                            }
                        }
                    }
                    wakeupRequested = false; // 休眠期间即使被唤醒也不拨流，闸门说了算
                }
                continue;
            }
            sleepHoldLogged = false;
            MissClient client = null;
            int gen = 0;
            boolean gotFrame = false;
            // v2.3.1 第三十一轮：建连/首帧耗时观测——预览慢的量化依据（P2P 建连慢 or 摄像头出流慢）
            long openStartMs = System.currentTimeMillis();
            try {
                log.info("[{}] 正在建立上游取流连接（重新协商+CS2+MISS+VideoStart）...", did);
                client = opener.open();
                long openMs = System.currentTimeMillis() - openStartMs;
                current = client;
                synchronized (deliverLock) {
                    gen = ++generation;
                    gop.clear();
                    gopBytes = 0;
                    for (Subscription s : subscriptions) {
                        s.dispatchReset(gen);
                    }
                }
                log.info("[{}] 上游已连接并开始推流（generation={}，{}，建连耗时 {}ms）",
                        did, gen, client.protocol(), openMs);
                // v2.3.1 第三十六轮：退避不再因「建连成功」清零。休眠/被占用设备会接受
                // CS2 会话却不吐媒体，若此处清零，每轮都从最低退避重试 → 15s 重连风暴。
                // 改为收到真正的视频首帧才清零（见下方 pkt.isVideo() 分支）。
                healthy = false;

                while (running) {
                    MissPacket pkt = client.readPacket();
                    if (pkt == null) {
                        continue;
                    }
                    lastFrameAt = System.currentTimeMillis();
                    // v2.3.1 第三十六轮：只有「视频包」才算真正出流。休眠设备偶尔吐的
                    // 保活/音频包不能算首帧，否则 gotFrame=true 会把连续无帧计数清零、
                    // 退避永远归零，形成 15 秒一轮的重连风暴并拖垮整机预览。
                    if (pkt.isVideo() && !gotFrame) {
                        healthy = true;
                        backoffIndex = 0;
                        opener.noteFrame();
                        log.info("[{}] 首帧已到达，上游链路健康（generation={}，建连到首帧 {}ms）",
                                did, gen, System.currentTimeMillis() - openStartMs);
                        gotFrame = true;
                    }
                    synchronized (deliverLock) {
                        if (pkt.isVideo()) {
                            cacheGop(pkt);
                        }
                        PacketEvent ev = new PacketEvent(gen, pkt);
                        for (Subscription s : subscriptions) {
                            s.offerPacket(ev);
                        }
                    }
                }
            } catch (Exception e) {
                if (!running) {
                    break;
                }
                healthy = false;
                lastErrorAt = System.currentTimeMillis();
                // 设备重新上线、局域网 IP 变化、清晰度被修改时，不再继续等待熔断退避。
                boolean woke;
                synchronized (backoffLock) {
                    woke = wakeupRequested;
                    wakeupRequested = false;
                }
                long wait;
                if (woke) {
                    backoffIndex = 0;
                    consecutiveNoFrame = 0;
                    opener.resetFailures();
                    wait = 0;
                    log.info("[{}] 检测到设备状态变化，跳过熔断退避并立即重连（generation={}）", did, gen);
                } else {
                    wait = BACKOFF_MS[backoffIndex];
                    if (gotFrame) {
                        // 曾经出过帧，说明链路可用，按常规退避尽快恢复
                        consecutiveNoFrame = 0;
                        opener.noteFrame();
                    } else {
                        consecutiveNoFrame++;
                        opener.noteNoFrame();
                    }
                    // 连续「设备接受会话却一个媒体包都不给」时，立刻重连只会不停新建
                    // 上游会话。摄像头并发取流通道有限，必须逐步降频，等旧会话释放。
                    if (consecutiveNoFrame >= 12) {
                        wait = Math.max(wait, 300_000L);
                    } else if (consecutiveNoFrame >= 6) {
                        wait = Math.max(wait, 60_000L);
                    } else if (consecutiveNoFrame >= 3) {
                        wait = Math.max(wait, 10_000L);
                    }
                    log.warn("[{}] 上游取流中断（generation={}，连续无帧 {} 次）：{}；{}s 后自动重连（将重新协商）",
                            did, gen, consecutiveNoFrame, e.toString(), wait / 1000);
                }
                closeQuietly(client);
                client = null;
                current = null;
                if (wait > 0) {
                    synchronized (backoffLock) {
                        try {
                            if (!wakeupRequested) {
                                backoffLock.wait(wait);
                            }
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            if (!running) {
                                break;
                            }
                        }
                        // 无论是等待超时还是被 wakeup 唤醒，本次唤醒都已在重连中兑现
                        wakeupRequested = false;
                    }
                }
                if (backoffIndex < BACKOFF_MS.length - 1) {
                    backoffIndex++;
                }
            } finally {
                if (client != null) {
                    closeQuietly(client);
                    if (current == client) {
                        current = null;
                    }
                }
            }
        }
        log.info("[{}] 上游取流线程退出", did);
    }

    /**
     * 外部事件（设备上线、局域网可达性恢复、局域网 IP 变化、清晰度变更）触发的立即重连。
     *
     * <p>v1.1.8 引入的熔断退避最长 5 分钟，若设备在此期间恢复上线，预览窗口会一直黑屏到
     * 退避结束。这里打断等待、清零计数，并在需要时断开当前会话，让取流线程立刻重新协商。</p>
     *
     * @param reason          触发原因（写日志）
     * @param forceReconnect  true=连当前的会话也一并断开（设备刚上线 / IP 变了 / 档位改了时必须）
     */
    public void wakeup(String reason, boolean forceReconnect) {
        if (!running) {
            // 没有订阅者时无需唤醒：下次打开预览本来就是全新连接
            return;
        }
        log.info("[{}] 触发立即重连：{}（force={}）", did, reason, forceReconnect);
        synchronized (backoffLock) {
            wakeupRequested = true;
            backoffLock.notifyAll();
        }
        if (forceReconnect) {
            MissClient c = current;
            if (c != null) {
                // 断开会让 readPacket 抛错，取流线程随即走「立即重连」分支
                closeQuietly(c);
            }
        }
    }

    /**
     * 在现有上游会话上发送云台控制命令（不新建取流连接，不额外占用摄像头通道）。
     *
     * @return false 表示当前没有可用会话，调用方应提示先打开预览
     */
    public MotorResult motor(String direction, int speed, String mode) {
        MissClient c = current;
        if (c == null || !healthy) {
            return MotorResult.noSession(mode);
        }
        try {
            String reply = c.motor(direction, speed, mode);
            return new MotorResult(true, reply, mode);
        } catch (Exception e) {
            log.warn("[{}] 云台命令发送失败（{}）：{}", did, direction, e.toString());
            return MotorResult.noSession(mode);
        }
    }

    /** 云台命令/应答的异步快照；当前会话不存在时返回空快照。 */
    public MotorReply motorReply() {
        MissClient c = current;
        if (c == null) {
            return MotorReply.none();
        }
        return new MotorReply(c.motorReply(), c.motorReplyAt(), c.motorCommandAt());
    }

    // ===================== 对讲喊话（SpeakerStart 0x106 / 音频上行 / SpeakerStop 0x108） =====================

    /**
     * 对讲会话句柄：持有发起时的 {@link MissClient} 与上行编码。
     * 会话重建（重连）后旧句柄写入会抛 IOException，调用方据此结束本次喊话。
     */
    public record SpeakerSession(MissClient client, int codec, boolean linearPcm) {
    }

    /**
     * 开启对讲上行：在当前取流会话上发 0x106。无健康会话返回 null。
     * 设备应答 0x107 由命令排空线程异步记录，调用方可延迟后通过 {@link #speakerReply()} 读取。
     */
    public SpeakerSession speakerStart() {
        MissClient c = current;
        if (c == null || !healthy) {
            return null;
        }
        try {
            c.startSpeaker();
            return new SpeakerSession(c, MissCommands.speakerCodecFor(model, did),
                    MissCommands.speakerLinearPcm(model, did));
        } catch (Exception e) {
            log.warn("[{}] 对讲开启失败（0x106 发送异常）：{}", did, e.toString());
            return null;
        }
    }

    /** 上行一个音频块（通常 40ms：A-law 320B / 线性 PCM 640B）。会话已重建/关闭时抛 IOException。 */
    public void speakerWrite(SpeakerSession s, byte[] payload) throws IOException {
        if (s == null || s.client() != current) {
            throw new IOException("对讲会话已失效（上游已重建）");
        }
        s.client().writeAudio(s.codec(), payload);
    }

    /** 结束对讲（0x108）。尽力而为：会话已关闭时静默忽略。 */
    public void speakerStop(SpeakerSession s) {
        if (s == null) {
            return;
        }
        try {
            s.client().stopSpeaker();
        } catch (Exception e) {
            log.debug("[{}] 对讲停止发送失败（忽略）：{}", did, e.toString());
        }
    }

    /** 对讲开启/应答快照：{@code replyAt==0} 表示设备未应答。 */
    public record SpeakerReply(String reply, long replyAt, long commandAt) {
        public static SpeakerReply none() {
            return new SpeakerReply(null, 0L, 0L);
        }
    }

    public SpeakerReply speakerReply() {
        MissClient c = current;
        if (c == null) {
            return SpeakerReply.none();
        }
        return new SpeakerReply(c.lastSpeakerReply(), c.lastSpeakerReplyAt(), c.lastSpeakerCommandAt());
    }

    /** 当前上游是否可用（有订阅者且已收到媒体包）。 */
    public boolean isHealthy() {
        return healthy && !subscriptions.isEmpty();
    }

    public long lastFrameAt() {
        return lastFrameAt;
    }

    public long lastErrorAt() {
        return lastErrorAt;
    }

    public int noFrameStreak() {
        return consecutiveNoFrame;
    }

    private void cacheGop(MissPacket p) {
        if (NalUnits.containsIdr(p.isH265(), p.payload())) {
            gop.clear();
            gopBytes = 0;
        }
        if (gopBytes < GOP_MAX_BYTES) {
            gop.add(p);
            gopBytes += p.payload().length;
        }
    }

    private static void closeQuietly(MissClient c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception e) {
            log.debug("关闭上游连接异常（忽略）：{}", e.toString());
        }
    }

    // ------------------------------------------------------------------
    // 订阅者：独立有界队列 + 独立派发线程，隔离慢消费者
    // ------------------------------------------------------------------

    /** 上游事件（代数重置 or 媒体包）。 */
    private sealed interface HubEvent permits ResetEvent, PacketEvent {
        int generation();
    }

    private record ResetEvent(int generation) implements HubEvent {
    }

    private record PacketEvent(int generation, MissPacket packet) implements HubEvent {
    }

    /** 背压字节判断（供契约测试直接验证）：当前已排队字节 + 新包字节是否超过上限。 */
    static boolean exceedsByteBudget(long queuedBytes, int incomingBytes) {
        return queuedBytes + Math.max(0, incomingBytes) > SUBSCRIBER_QUEUE_MAX_BYTES;
    }

    private static final Object POISON = new Object();

    private final class Subscription {
        final StreamSink sink;
        @SuppressWarnings("unchecked")
        final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(SUBSCRIBER_QUEUE_CAPACITY);
        /** 队列内待分发媒体包的累计字节（背压第二维度，防止大帧按包数囤积）。 */
        final java.util.concurrent.atomic.AtomicLong queuedBytes = new java.util.concurrent.atomic.AtomicLong();
        Thread dispatcher;
        volatile boolean open = true;
        long dropped;

        Subscription(StreamSink sink) {
            this.sink = sink;
        }

        void start() {
            dispatcher = new Thread(this::runDispatch, "sink-dispatch-" + did + "-" + Integer.toHexString(hashCode()));
            dispatcher.setDaemon(true);
            dispatcher.start();
        }

        /** 新代数：旧积压包已无意义，清空后必达一个 reset。 */
        void dispatchReset(int gen) {
            queue.clear();
            queuedBytes.set(0);
            queue.offer(new ResetEvent(gen));
        }

        void offerPacket(PacketEvent ev) {
            byte[] payload = ev.packet().payload();
            int size = payload == null ? 0 : payload.length;
            // 字节硬上限优先于包数上限：满则丢包并计数，避免慢消费者把数百 MB 视频包压进老年代
            if (exceedsByteBudget(queuedBytes.get(), size)) {
                dropped++;
                if (dropped == 1 || dropped % 200 == 0) {
                    log.warn("[{}] 订阅者 {} 队列字节已达上限，丢弃 {} 包（消费者过慢）",
                            did, sink.getClass().getSimpleName(), dropped);
                }
                return;
            }
            if (!queue.offer(ev)) {
                dropped++;
                if (dropped == 1 || dropped % 200 == 0) {
                    log.warn("[{}] 订阅者 {} 队列已满，丢弃 {} 包（消费者过慢）",
                            did, sink.getClass().getSimpleName(), dropped);
                }
                return;
            }
            queuedBytes.addAndGet(size);
        }

        void close() {
            open = false;
            // v1.2.15：积压包在退订时已无意义，清空后直接投递 POISON，让分发线程立即收尾；
            // 否则它还要排空最多 1000 个包，调用方 purge() 会与在途原生写帧长时间重叠。
            queue.clear();
            queuedBytes.set(0);
            queue.offer(POISON);
        }

        /** 等待分发线程退出（有界，不阻塞上游）；退订后不再有该 sink 的在途回调。 */
        void awaitStop() {
            Thread t = dispatcher;
            if (t == null || t == Thread.currentThread()) {
                return;
            }
            try {
                t.join(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (t.isAlive()) {
                log.warn("[{}] 订阅分发线程 {} 未能在 3s 内退出，已降级由 sink 自身互斥保护",
                        did, t.getName());
            }
        }

        private void runDispatch() {
            try {
                while (open || !queue.isEmpty()) {
                    Object e = queue.poll(200, TimeUnit.MILLISECONDS);
                    if (e == null) {
                        continue;
                    }
                    if (e == POISON) {
                        break;
                    }
                    if (e instanceof ResetEvent r) {
                        sink.onReset(r.generation());
                    } else if (e instanceof PacketEvent p) {
                        byte[] payload = p.packet().payload();
                        if (payload != null) {
                            // clamp 到 0：dispatchReset/close 会 clear 队列并置零，与在途 poll 存在竞态
                            queuedBytes.updateAndGet(v -> Math.max(0L, v - payload.length));
                        }
                        sink.onPacket(p.packet(), p.generation());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                log.error("[{}] 订阅者 {} 回调异常：{}", did, sink.getClass().getSimpleName(), t.toString(), t);
            }
        }
    }
}
