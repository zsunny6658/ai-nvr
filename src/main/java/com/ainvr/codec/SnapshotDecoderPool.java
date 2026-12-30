package com.ainvr.codec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 按 DID 池化复用 {@link SnapshotDecoder}，消除后台预热/缓存刷新周期（每 25~30 秒 × 每路）
 * 反复创建/销毁 native 解码上下文造成的堆外内存碎片与 malloc 抖动。
 *
 * <p>复用安全性：{@link SnapshotDecoder#reset()} 为 avcodec_flush_buffers 语义，
 * 借出时调用即可清空上一轮 GOP 解码状态；编解码器参数（H.264/H.265/分辨率）变化时
 * {@link SnapshotDecoder} 内部 ensureOpen 会自动重开上下文。所有状态访问均 synchronized，
 * 归还/借出与在途解码回调不会并发操作 native 资源。
 *
 * <p>空闲解码器由后台 reaper 定期回收（默认空闲 60 秒后 close），避免池长期占内存。
 */
public final class SnapshotDecoderPool implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SnapshotDecoderPool.class);

    /** 每个 DID 最多池化保留的解码器数（并发预热 + 用户请求同 DID 时的上限）。 */
    private static final int MAX_PER_DID = 2;

    /** 空闲超过该时长的池化解码器直接释放。 */
    private static final long IDLE_TIMEOUT_MS = 60_000L;

    private static final class Entry {
        final SnapshotDecoder decoder;
        volatile long lastUsed;

        Entry(SnapshotDecoder decoder) {
            this.decoder = decoder;
            this.lastUsed = System.currentTimeMillis();
        }
    }

    private final Map<String, ConcurrentLinkedDeque<Entry>> pools = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "snapshot-decoder-reaper");
        t.setDaemon(true);
        return t;
    });

    public SnapshotDecoderPool() {
        reaper.scheduleWithFixedDelay(this::sweep, IDLE_TIMEOUT_MS, IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * 借出一个解码器：优先取池内空闲实例（flush 后复用），否则新建。
     * 借出的实例若已损坏（reset 失败）会被立即替换为新建实例。
     */
    public SnapshotDecoder borrow(String did) {
        ConcurrentLinkedDeque<Entry> q = pools.get(did);
        if (q != null) {
            Entry e;
            while ((e = q.pollFirst()) != null) {
                try {
                    e.decoder.reset();
                    log.debug("[{}] 复用池化截帧解码器", did);
                    return e.decoder;
                } catch (Throwable t) {
                    log.warn("[{}] 池化截帧解码器复位失败，释放并新建：{}", did, t.toString());
                    quietClose(e.decoder);
                }
            }
        }
        return new SnapshotDecoder();
    }

    /** 归还解码器：池未满则入池，否则立即释放。 */
    public void release(String did, SnapshotDecoder decoder) {
        if (decoder == null) {
            return;
        }
        ConcurrentLinkedDeque<Entry> q = pools.computeIfAbsent(did, k -> new ConcurrentLinkedDeque<>());
        if (q.size() < MAX_PER_DID) {
            q.offerFirst(new Entry(decoder));
        } else {
            quietClose(decoder);
        }
    }

    /** 回收所有 DID 下空闲超时的解码器。 */
    private synchronized void sweep() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ConcurrentLinkedDeque<Entry>> kv : pools.entrySet()) {
            ConcurrentLinkedDeque<Entry> q = kv.getValue();
            Iterator<Entry> it = q.iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (now - e.lastUsed > IDLE_TIMEOUT_MS) {
                    it.remove();
                    quietClose(e.decoder);
                    log.debug("[{}] 回收空闲截帧解码器", kv.getKey());
                }
            }
            if (q.isEmpty()) {
                pools.remove(kv.getKey(), q);
            }
        }
    }

    private static void quietClose(SnapshotDecoder d) {
        try {
            d.close();
        } catch (Throwable ignored) {
            // 释放失败不影响主流程；native 泄漏由进程生命周期兜底
        }
    }

    @Override
    public synchronized void close() {
        reaper.shutdownNow();
        for (ConcurrentLinkedDeque<Entry> q : pools.values()) {
            Entry e;
            while ((e = q.pollFirst()) != null) {
                quietClose(e.decoder);
            }
        }
        pools.clear();
    }
}
