package com.ainvr.web.service;

import com.ainvr.hub.StreamHub;
import com.ainvr.hub.CameraConnector;
import com.ainvr.model.CameraDevice;
import com.ainvr.record.RecordingSink;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.DataDir;
import com.ainvr.store.RecordingStateStore;
import com.ainvr.web.api.ApiException;
import com.ainvr.web.config.NvrProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MP4 分段录像管理：按 DID 启停 {@link RecordingSink}（订阅全局 StreamHub，与预览/RTSP 共享单通道），
 * 枚举 / 下载 / 删除录像文件。
 */
@Service
public class RecordingService {

    private static final Logger log = LoggerFactory.getLogger(RecordingService.class);
    /**
     * rec-&lt;did&gt;-&lt;序号&gt;-&lt;时间&gt;.mp4。
     * 序号用 {@code %03d} 生成（至少 3 位、不足补零），超过 999 后自然变 4 位（1000、1001…），
     * 故此处按“3 位及以上”匹配，避免长期录像序号超过 999 后无法识别。
     */
    private static final Pattern FILE_PATTERN =
            Pattern.compile("rec-(.+?)-\\d{3,}-\\d{8}-\\d{6}\\.mp4");
    /** 时间轴用：捕获 did、序号、日期(yyyyMMdd)、时间(HHmmss)。 */
    private static final Pattern TIMELINE_PATTERN =
            Pattern.compile("rec-(.+?)-(\\d{3,})-(\\d{8})-(\\d{6})\\.mp4");
    private static final DateTimeFormatter NAME_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter NAME_TIME = DateTimeFormatter.ofPattern("HHmmss");
    /**
     * v2.3.3 日期分层目录名：{@code yyyy-MM-dd}。新写入的分段落
     * {@code {录像根目录}/{yyyy-MM-dd}/rec-*.mp4}（日期与文件名内嵌的 yyyyMMdd 一致）；
     * 旧版平铺在根目录的历史文件保持原位、全链路兼容读取。
     */
    private static final Pattern DAY_DIR_PATTERN = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    /** 相邻分段起点间隔不超过该值（毫秒）视为同一次连续录像，用于推断中间段时长。 */
    private static final long MERGE_GAP_MS = 300_000L;
    /** v2.3.1 列表缓存 TTL：弹层反复开关 / 批量操作后刷新等短间隔重复请求不再重扫磁盘。 */
    private static final long LIST_CACHE_MS = 3_000L;
    /** 索引后台刷新周期（秒）：捕捉正在写入分段的 size 增长（目录 mtime 不变）。 */
    private static final int INDEX_REFRESH_SEC = 30;
    /** 列表缓存：key=didFilter（"*" 表示全部）。删除 / 目录切换时立即失效。 */
    private volatile List<Map<String, Object>> listCache;
    private volatile String listCacheKey;

    /**
     * v2.3.1 第三十一轮：录像分段内存索引（文件名 → size/lastModified）。
     *
     * <p>24/7 连续录像下目录会积累上万分段，原实现 list/timeline/dashboard 每次全目录
     * listFiles + 每文件 2 次 stat，NAS 磁盘上秒级阻塞——概览每 30s 扫一遍、回放页每次
     * 打开都扫。索引化后 API 只读内存；目录 mtime 变化（增删文件）才同步重扫一次，
     * 另有后台定时刷新捕捉正在写入分段的 size 增长。</p>
     */
    private record SegMeta(long size, long lastModified) {}

    private final ConcurrentHashMap<String, SegMeta> segIndex = new ConcurrentHashMap<>();
    /**
     * 上次索引刷新时观察到的目录 mtime（高精度 FileTime，保留纳秒——{@link File#lastModified}
     * 只有毫秒精度，分段写入间隔几毫秒会落在同一毫秒而漏检）。null 表示不可探测。
     */
    private volatile java.nio.file.attribute.FileTime indexDirMtime;
    /**
     * 首次索引构建是否完成。v2.3.1 第三十三轮：构造器改为<b>异步</b>构建索引——录像目录积累
     * 上万分段时，同步扫盘会阻塞 Spring bean 初始化，导致端口延迟监听（nginx 502）与启动慢；
     * 构建完成前 {@link #list}/{@link #timeline} 返回空（不缓存），完成后切回内存索引。
     */
    private volatile boolean indexReady;
    private final ScheduledExecutorService indexRefresher = Executors
            .newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "recording-index");
                t.setDaemon(true);
                return t;
            });

    private final NvrProperties props;
    private final StreamHub hub;
    private final CameraConnector connector;
    private final RecordingStateStore stateStore;
    private final AppSettingsStore settingsStore;
    /**
     * 录像根目录，运行时可在“设置”页切换（见 {@link #updateRecordingDir}），故用 volatile 而非 final；
     * 初始值优先取 Web 设置（settings.json），缺省回落到配置文件 {@code invr.recording-dir}。
     */
    private volatile File rootDir;
    /**
     * 生效的录像分段秒数，运行时可在“设置”页修改（见 {@link #updateSegmentSec}），volatile；
     * 初始值优先取 Web 设置（settings.json），缺省回落到配置文件 {@code invr.record-segment-sec}。
     */
    private volatile long segmentSec;
    /**
     * 生效的录像保留天数：0 表示永久保留（不自动清理），>0 时超出该天数的分段自动删除；
     * 运行时可在“设置”页修改，初始值优先取 Web 设置。
     */
    private volatile int retentionDays;
    /** v1.2.21 录像目录容量水位（占该卷总容量百分比，0=关闭循环覆盖），volatile；设置页可改。 */
    private volatile int waterPercent;
    private final Map<String, RecordingSink> active = new ConcurrentHashMap<>();
    /**
     * v2.3.1 热修：因摄像头休眠而<b>暂停</b>持续录像的 DID 集合。
     * 休眠停录像只解除订阅、保留「期望持续录像」标记；本集合防止 reconcile
     * 在休眠期间把订阅拉起来（否则会打断休眠取流闸门）。唤醒时移除并恢复。
     */
    private final Set<String> sleepPaused = ConcurrentHashMap.newKeySet();

    public RecordingService(NvrProperties props, StreamHub hub, CameraConnector connector,
                            RecordingStateStore stateStore, AppSettingsStore settingsStore) {
        this.props = props;
        this.hub = hub;
        this.connector = connector;
        this.stateStore = stateStore;
        this.settingsStore = settingsStore;
        this.rootDir = resolveInitialRootDir();
        this.segmentSec = effectiveSegmentSec();
        this.retentionDays = effectiveRetentionDays();
        Integer wp = settingsStore.recordMaxPercent();
        this.waterPercent = (wp != null && wp > 0) ? Math.min(wp, 95) : 0;
        ensureDir(rootDir);
        // v2.3.1 索引化（第三十三轮修正）：启动<b>不阻塞</b>地异步构建索引——24/7 录像目录
        // 积累上万分段时，同步扫盘（listFiles+逐文件 stat）会阻塞 Spring bean 初始化，
        // 导致端口延迟监听（nginx 502）与启动慢（实测上万分段 60~120s）。改由后台单线程
        // executor 构建，完成前 indexReady=false，list/timeline 返回空；完成后自动生效。
        indexRefresher.execute(this::refreshIndexSafe);
        indexRefresher.scheduleWithFixedDelay(this::refreshIndexSafe,
                INDEX_REFRESH_SEC, INDEX_REFRESH_SEC, TimeUnit.SECONDS);
    }

    /** 后台线程用的全量刷新：异常吞掉记日志，绝不让定时任务静默死亡。 */
    private void refreshIndexSafe() {
        try {
            refreshIndex();
        } catch (Throwable t) {
            log.warn("录像索引后台刷新失败：{}", t.toString());
        }
    }

    /** 全量扫描录像目录并重建内存索引（同时清理已不存在的条目）。 */
    private void refreshIndex() {
        File dir = rootDir;
        ConcurrentHashMap<String, SegMeta> fresh = new ConcurrentHashMap<>();
        for (File f : scanSegmentFiles(dir)) {
            fresh.put(f.getName(), new SegMeta(f.length(), f.lastModified()));
        }
        segIndex.clear();
        segIndex.putAll(fresh);
        // v2.3.3 日期分层：目录变化检测覆盖根目录 + 全部日期子目录（文件落在子目录内，
        // 只看根 mtime 会漏检子目录内的增删；日期目录数有限，逐个 stat 代价可忽略）
        indexDirMtime = layoutMtime(dir);
        // 首次构建完成：list/timeline 从「未就绪返回空」切换到内存索引（缓存同步失效）。
        if (!indexReady) {
            indexReady = true;
            invalidateListCache();
        }
    }

    /**
     * v2.3.3 两层扫描：根目录下的日期子目录（{@code yyyy-MM-dd}，新布局）+ 根目录平铺
     * （旧布局兼容）。只认符合分段命名规则的 mp4；HLS 缓存等无关子目录天然被日期名
     * 正则排除。日期目录按名升序，保证扫描顺序稳定。
     */
    private static List<File> scanSegmentFiles(File root) {
        List<File> out = new ArrayList<>();
        File[] flat = root.listFiles((d, name) ->
                name.endsWith(".mp4") && FILE_PATTERN.matcher(name).matches());
        if (flat != null) {
            out.addAll(java.util.Arrays.asList(flat));
        }
        File[] days = dayDirs(root);
        if (days != null) {
            for (File d : days) {
                File[] fs = d.listFiles((dir, name) ->
                        name.endsWith(".mp4") && FILE_PATTERN.matcher(name).matches());
                if (fs != null) {
                    out.addAll(java.util.Arrays.asList(fs));
                }
            }
        }
        return out;
    }

    /** 根目录下的日期子目录（按目录名升序）；无则返回空数组。 */
    private static File[] dayDirs(File root) {
        File[] days = root.listFiles(f -> f.isDirectory() && DAY_DIR_PATTERN.matcher(f.getName()).matches());
        if (days == null) {
            return new File[0];
        }
        java.util.Arrays.sort(days, Comparator.comparing(File::getName));
        return days;
    }

    /** 布局最大 mtime：根目录 + 全部日期子目录的最新修改时间（用于增量变化检测）。 */
    private java.nio.file.attribute.FileTime layoutMtime(File root) {
        java.nio.file.attribute.FileTime max = dirMtime(root);
        for (File d : dayDirs(root)) {
            java.nio.file.attribute.FileTime t = dirMtime(d);
            if (t != null && (max == null || t.compareTo(max) > 0)) {
                max = t;
            }
        }
        return max;
    }

    /**
     * v2.3.3 由文件名推导分段路径（统一解析器，delete / zip / 播放寻址共用）：
     * 文件名内嵌 {@code yyyyMMdd}（{@link #TIMELINE_PATTERN} group 3），优先取
     * {@code {root}/{yyyy-MM-dd}/name}（新布局）；不存在回落根目录平铺（旧布局）；
     * 再兜底逐日期目录查找（用户手动移动过）。全 miss 时返回推导路径（调用方按
     * 「文件不存在」报错）。
     */
    private File fileFor(String name) {
        File root = rootDir;
        String day = dayOfSegment(name);
        if (day != null) {
            File f = new File(new File(root, day), name);
            if (f.isFile()) {
                return f;
            }
        }
        File flat = new File(root, name);
        if (flat.isFile()) {
            return flat;
        }
        for (File d : dayDirs(root)) {
            File f = new File(d, name);
            if (f.isFile()) {
                return f;
            }
        }
        return day != null ? new File(new File(root, day), name) : flat;
    }

    /** 从分段文件名解析所属日期目录名（yyyy-MM-dd）；不符合命名规则返回 null。 */
    static String dayOfSegment(String name) {
        Matcher m = TIMELINE_PATTERN.matcher(name);
        if (!m.matches()) {
            return null;
        }
        try {
            return LocalDate.parse(m.group(3), NAME_DATE).toString();
        } catch (RuntimeException e) {
            return null; // 文件名日期非法（手工放进去的文件）：交由平铺/目录兜底
        }
    }

    /** 索引是否已构建完成（供测试与状态查询）。 */
    boolean isIndexReady() {
        return indexReady;
    }

    /** 目录 mtime（高精度）；不可读返回 null。 */
    private static java.nio.file.attribute.FileTime dirMtime(File dir) {
        try {
            return java.nio.file.Files.getLastModifiedTime(dir.toPath());
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 目录 mtime 变化检测：录像目录有文件增删（新分段封段 / 用户手动放删文件）时
     * 同步重扫一次索引；未变化则纯内存读。单次 stat 目录，代价可忽略。
     * 另有分段事件回调（SEGMENT_INDEXER）与后台 30s 刷新双保险。
     */
    private void ensureIndexFresh() {
        java.nio.file.attribute.FileTime mtime = layoutMtime(rootDir);
        if (mtime == null || indexDirMtime == null) {
            return; // 探测不到 mtime：依赖事件回调与后台刷新兜底
        }
        if (!mtime.equals(indexDirMtime)) {
            indexDirMtime = mtime;
            refreshIndex();
            invalidateListCache(); // 索引已变，列表缓存同步失效（缓存本身无 TTL）
        }
    }

    /** 启动时录像目录：Web 自定义设置优先，否则用配置文件默认值（相对路径相对运行目录）。 */
    private File resolveInitialRootDir() {
        String custom = settingsStore.recordingDir();
        String base = (custom != null && !custom.isBlank()) ? custom : props.getRecordingDir();
        return new File(base).getAbsoluteFile();
    }

    /** 生效的分段秒数：Web 自定义设置优先，否则用配置文件默认值。 */
    private long effectiveSegmentSec() {
        Integer custom = settingsStore.recordSegmentSec();
        return (custom != null && custom > 0) ? custom : props.getRecordSegmentSec();
    }

    /** 生效的保留天数：Web 自定义设置优先，否则配置文件默认（0=永久）。 */
    private int effectiveRetentionDays() {
        Integer custom = settingsStore.recordRetentionDays();
        return (custom != null && custom > 0) ? custom : props.getRecordRetentionDays();
    }

    /** 确保目录存在（启动期失败仅告警，不阻断启动；运行时切换的严格校验见 {@link #validateWritable}）。 */
    private void ensureDir(File dir) {
        if (!dir.exists() && !dir.mkdirs()) {
            log.warn("录像目录创建失败：{}", dir.getAbsolutePath());
        }
    }

    public File rootDir() {
        return rootDir;
    }

    public boolean isRecording(String did) {
        return active.containsKey(did);
    }

    /** 该分段是否正在写入（尚未封段）：供回放 compat 层跳过对半成品 fMP4 的无效 remux。 */
    public boolean isSegmentWriting(String name) {
        if (name == null) {
            return false;
        }
        for (RecordingSink sink : active.values()) {
            if (name.equals(sink.currentSegmentName())) {
                return true;
            }
        }
        return false;
    }

    public Map<String, Object> start(String did, Long segmentSec) {
        if (active.containsKey(did)) {
            throw ApiException.conflict("该摄像头已在录像中");
        }
        CameraDevice device = connector.findDevice(did);
        if (device == null) {
            throw ApiException.notFound("设备列表中未找到 did=" + did);
        }
        long seg = segmentSec == null || segmentSec <= 0 ? this.segmentSec : segmentSec;
        attach(did, device, seg);
        // 记录“期望持续录像”：此后即便服务重启 / 崩溃，也会在启动后自动恢复（显式停止才移除）。
        stateStore.enable(did, seg);
        log.info("[{}] Web 触发录像开始（{}s/段，目录 {}）", did, seg, rootDir.getAbsolutePath());
        return Map.of("did", did, "recording", true, "segmentSec", seg);
    }

    /**
     * v1.2.8 运动侦测触发的<b>临时</b>录像：只建立订阅，<b>不写</b>"期望持续录像"状态。
     *
     * <p>与 {@link #start} 的区别是关键点：若复用 start，{@code recordings.json} 会留下一个
     * 永久标记，服务重启后 {@link #reconcile()} 会把它当作用户手动开启的录像无限续录下去。
     * 临时录像的生命周期完全由 {@code MotionRecordingService} 在内存中管理，重启后按尾延时
     * 窗口恢复一次即自动收敛（见该类的持久化说明），不会变成常开录像。</p>
     */
    public synchronized Map<String, Object> startTransient(String did, Long segmentSec) {
        if (active.containsKey(did)) {
            throw ApiException.conflict("该摄像头已在录像中");
        }
        CameraDevice device = connector.findDevice(did);
        if (device == null) {
            throw ApiException.notFound("设备列表中未找到 did=" + did);
        }
        long seg = segmentSec == null || segmentSec <= 0 ? this.segmentSec : segmentSec;
        attach(did, device, seg);
        log.info("[{}] 运动侦测触发临时录像（{}s/段，目录 {}）", did, seg, rootDir.getAbsolutePath());
        return Map.of("did", did, "recording", true, "segmentSec", seg, "transient", true);
    }

    /** 停止临时录像并正常封段；与 {@link #stop} 不同，<b>不改动</b>持续录像状态。 */
    public synchronized Map<String, Object> stopTransient(String did) {
        RecordingSink sink = detach(did);
        if (sink == null) {
            throw ApiException.badRequest("该摄像头当前未在录像");
        }
        log.info("[{}] 运动侦测临时录像结束（视频包={} 分段={}）",
                did, sink.videoPackets(), sink.segmentCount());
        return Map.of("did", did, "recording", false,
                "videoPackets", sink.videoPackets(), "segments", sink.segmentCount());
    }

    /**
     * v2.3.1 热修：摄像头休眠时自动暂停录像——只解除订阅并封段，<b>保留</b>「期望持续录像」
     * 标记，并记入 {@code sleepPaused}（reconcile 休眠期间跳过，避免打断休眠取流闸门）。
     * 唤醒后由 {@link #resumeAfterSleep(String)} 恢复；用户显式停止仍走 {@link #stop}。
     */
    public synchronized void stopForSleep(String did) {
        RecordingSink sink = detach(did);
        if (sink == null) {
            return;
        }
        if (isPersistentRecording(did)) {
            sleepPaused.add(did);
            log.info("[{}] 摄像头休眠，暂停持续录像（保留期望标记，唤醒后自动恢复）", did);
        } else {
            log.info("[{}] 摄像头休眠，已停止录像", did);
        }
    }

    /**
     * v2.3.1 热修：摄像头唤醒后恢复因休眠暂停的持续录像。
     * 仅当该设备确实处于「休眠暂停」且期望状态仍在时介入；失败不抛错（reconcile 下一轮重试）。
     */
    public synchronized void resumeAfterSleep(String did) {
        if (!sleepPaused.remove(did)) {
            return;
        }
        Long seg = null;
        try {
            seg = stateStore.cameras().get(did);
        } catch (Exception e) {
            log.debug("[{}] 唤醒恢复录像：读取期望状态失败（{}），交由对账重试", did, e.toString());
        }
        if (seg == null || active.containsKey(did)) {
            return;
        }
        try {
            start(did, seg);
            log.info("[{}] 摄像头唤醒，已自动恢复持续录像", did);
        } catch (Exception e) {
            log.debug("[{}] 唤醒恢复录像暂未成功，交由对账重试：{}", did, e.toString());
        }
    }

    /** 该 DID 是否被用户显式设为"持续录像"（自动录像状态机不应介入或停止它）。 */
    public boolean isPersistentRecording(String did) {
        try {
            return stateStore.cameras().containsKey(did);
        } catch (Exception e) {
            return false;
        }
    }

    /** 用当前 {@link #rootDir} 为摄像头建立录像订阅（不碰持续录像状态），供 start 与切目录重连复用。 */
    private void attach(String did, CameraDevice device, long seg) {
        RecordingSink sink = new RecordingSink(did, rootDir, seg, SEGMENT_INDEXER);
        hub.subscribe(did, device.model(), connector.openerFor(device), sink);
        active.put(did, sink);
    }

    /**
     * 分段事件驱动的索引维护（回调在录像线程内触发，必须轻量：纯内存操作）。
     * 目录 mtime 轮询在粗粒度文件系统上不可靠（1~2s 延迟/粒度），封段必须立即对录像页可见，
     * 事件回调是唯一可靠渠道。
     */
    private final com.ainvr.record.Mp4SegmentRecorder.SegmentListener SEGMENT_INDEXER =
            new com.ainvr.record.Mp4SegmentRecorder.SegmentListener() {
                @Override
                public void onSegmentOpen(String name, File file) {
                    // 文件尚在写入：登记占位（size 取当前值，30s 后台刷新与封段回调会更新）
                    segIndex.putIfAbsent(name, new SegMeta(file.length(), file.lastModified()));
                    invalidateListCache();
                }

                @Override
                public void onSegmentClose(String name, File file, long size, long lastModified) {
                    segIndex.put(name, new SegMeta(size, lastModified));
                    invalidateListCache();
                }
            };

    public Map<String, Object> stop(String did) {
        RecordingSink sink = detach(did);
        if (sink == null) {
            throw ApiException.badRequest("该摄像头当前未在录像");
        }
        // 仅“显式停止”才取消持续录像标记；进程关闭 / 崩溃 / 切换目录不走这里，重启后仍会恢复。
        stateStore.disable(did);
        log.info("[{}] Web 停止录像（视频包={} 分段={}）", did, sink.videoPackets(), sink.segmentCount());
        return Map.of("did", did, "recording", false,
                "videoPackets", sink.videoPackets(), "segments", sink.segmentCount());
    }

    /** 解除某摄像头的录像订阅并正常封段（不碰持续录像状态），返回被移除的 sink；未在录返回 null。 */
    private RecordingSink detach(String did) {
        RecordingSink sink = active.remove(did);
        if (sink == null) {
            return null;
        }
        hub.unsubscribe(did, sink);
        sink.close();
        return sink;
    }

    /**
     * 对账：把持久化的“期望持续录像”状态收敛到实际订阅。
     *
     * <p>服务启动后、以及登录成功后由 {@code RecordingRecovery} 周期调用。对“标记需要录像、
     * 当前却没在录”的摄像头尝试恢复订阅；设备暂不可达 / 未登录等失败不抛错，留待下一轮重试
     * （StreamHub 本身也会对已建立的订阅自动重连）。已在录的跳过，保证幂等。</p>
     *
     * @return 本轮新恢复的摄像头数量
     */
    public int reconcile() {
        Map<String, Long> wanted;
        try {
            wanted = stateStore.cameras();
        } catch (Exception e) {
            log.warn("读取持续录像状态失败，跳过本轮对账：{}", e.getMessage());
            return 0;
        }
        int restored = 0;
        for (Map.Entry<String, Long> e : wanted.entrySet()) {
            String did = e.getKey();
            if (active.containsKey(did)) {
                continue;
            }
            // v2.3.1 热修：休眠暂停中的设备不拉起订阅（否则会打断休眠取流闸门），
            // 唤醒时由 resumeAfterSleep 恢复
            if (sleepPaused.contains(did)) {
                continue;
            }
            try {
                start(did, e.getValue());
                restored++;
                log.info("[{}] 检测到持续录像标记，已自动恢复录像", did);
            } catch (Exception ex) {
                log.debug("[{}] 持续录像暂未恢复，下轮重试：{}", did, ex.toString());
            }
        }
        return restored;
    }

    @PreDestroy
    public void stopAll() {
        indexRefresher.shutdownNow();
        active.forEach((did, sink) -> {
            try {
                hub.unsubscribe(did, sink);
                sink.close();
            } catch (Exception e) {
                log.warn("[{}] 关闭录像失败：{}", did, e.toString());
            }
        });
        active.clear();
    }

    /** 枚举录像分段文件（仅根目录下的 mp4，HLS 缓存子目录不计）。结果缓存 {@value #LIST_CACHE_MS}ms。 */
    public List<Map<String, Object>> list(String didFilter) throws IOException {
        ensureIndexFresh();
        if (!indexReady) {
            // 索引构建中（启动后短暂窗口）：返回空且不缓存，避免把空结果写进 listCache
            // 导致就绪后仍需等 TTL；前端显示空态，索引就绪后下一次请求自动可见。
            return List.of();
        }
        String key = (didFilter == null || didFilter.isBlank()) ? "*" : didFilter;
        List<Map<String, Object>> cached = listCache;
        if (cached != null && key.equals(listCacheKey)) {
            return cached;
        }
        List<Map<String, Object>> out = scanList(didFilter);
        listCache = out;
        listCacheKey = key;
        return out;
    }

    private void invalidateListCache() {
        listCache = null;
        listCacheKey = null;
    }

    private List<Map<String, Object>> scanList(String didFilter) {
        // v2.3.1 索引化：读内存索引，不再 listFiles + 逐文件 stat（万级分段在 NAS 上秒级阻塞）。
        // 正在写入的当前分段可能尚未进索引（30s 后台刷新窗口内）：对 active 的 currentSegmentName
        // 现场补一次 stat，保证「录制中」列表立即完整可见。
        for (RecordingSink sink : active.values()) {
            String cur = sink.currentSegmentName();
            if (cur != null && !cur.isBlank() && !segIndex.containsKey(cur)) {
                File f = fileFor(cur); // v2.3.3 日期分层：当前分段在今天的日期目录里
                if (f.isFile()) {
                    segIndex.put(cur, new SegMeta(f.length(), f.lastModified()));
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, SegMeta> e : segIndex.entrySet()) {
            String name = e.getKey();
            Matcher m = FILE_PATTERN.matcher(name);
            if (!m.matches()) {
                continue;
            }
            String did = m.group(1);
            if (didFilter != null && !didFilter.isBlank() && !didFilter.equals(did)) {
                continue;
            }
            // 只有“当前正在写入、尚未封段”的那一个文件标记为录制中；
            // 已切完的历史分段即使该设备仍在录像，也不再显示录制中。
            RecordingSink sink = active.get(did);
            boolean recording = sink != null && name.equals(sink.currentSegmentName());
            SegMeta meta = e.getValue();
            out.add(Map.of(
                    "did", did,
                    "name", name,
                    "size", meta.size(),
                    "lastModified", meta.lastModified(),
                    // v2.3.1 绝对路径：飞牛桌面内供「在文件管理中打开」（openFile）；
                    // v2.3.3 日期分层：路径由统一解析器给出（新布局在日期子目录内）
                    "path", fileFor(name).toPath().toAbsolutePath().toString(),
                    "recording", recording));
        }
        out.sort(Comparator.comparingLong((Map<String, Object> x) -> (long) x.get("lastModified")).reversed());
        return out;
    }

    /**
     * 时间轴数据：某摄像头在指定日期（本地时区，{@code yyyy-MM-dd}，为空取今天）的全部分段，
     * 按开始时间升序，每段含 {@code startMs/durMs/size/recording}。
     *
     * <p>段开始时间取自文件名中的墙钟时间；段时长估算规则：连续会话内（相邻段起点间隔
     * ≤{@link #MERGE_GAP_MS}）取与下一段起点的间隔，末段 / 孤立段取“文件最后修改时间−起点”，
     * 正在写入的段则随当前时间增长。时间轴用于导航，段内精确定位以播放器真实 metadata 为准。</p>
     */
    public Map<String, Object> timeline(String did, String date) throws IOException {
        LocalDate day;
        if (date == null || date.isBlank()) {
            day = LocalDate.now();
        } else {
            try {
                day = LocalDate.parse(date);
            } catch (RuntimeException e) {
                throw ApiException.badRequest("日期格式应为 yyyy-MM-dd：" + date);
            }
        }
        String dayPart = day.format(NAME_DATE);
        long nominalMs = props.getRecordSegmentSec() * 1000L;

        // v2.3.1 索引化：回放页每次打开都全目录 listFiles 是「加载回放慢」的元凶之一，改读内存索引
        ensureIndexFresh();
        if (!indexReady) {
            Map<String, Object> pending = new HashMap<>();
            pending.put("did", did);
            pending.put("date", day.toString());
            pending.put("segments", List.of());
            return pending; // 索引构建中：返回空段列表，就绪后重试自动可见
        }
        List<Map<String, Object>> segs = new ArrayList<>();
        for (Map.Entry<String, SegMeta> e : segIndex.entrySet()) {
            String fname = e.getKey();
            Matcher m = TIMELINE_PATTERN.matcher(fname);
            if (!m.matches() || !did.equals(m.group(1)) || !dayPart.equals(m.group(3))) {
                continue;
            }
            LocalDateTime ldt = LocalDateTime.of(
                    LocalDate.parse(m.group(3), NAME_DATE),
                    LocalTime.parse(m.group(4), NAME_TIME));
            long startMs = ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            RecordingSink sink = active.get(did);
            boolean recording = sink != null && fname.equals(sink.currentSegmentName());
            SegMeta meta = e.getValue();
            Map<String, Object> seg = new HashMap<>();
            seg.put("name", fname);
            seg.put("idx", Integer.parseInt(m.group(2)));
            seg.put("startMs", startMs);
            seg.put("size", meta.size());
            seg.put("lastModified", meta.lastModified());
            seg.put("recording", recording);
            segs.add(seg);
        }
        segs.sort(Comparator.comparingLong(s -> (long) s.get("startMs")));

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < segs.size(); i++) {
            Map<String, Object> s = segs.get(i);
            long start = (long) s.get("startMs");
            long dur;
            if (i + 1 < segs.size()) {
                long gap = (long) segs.get(i + 1).get("startMs") - start;
                dur = (gap > 0 && gap <= MERGE_GAP_MS) ? gap : tailDuration(s, start, nominalMs, nowMs);
            } else {
                dur = tailDuration(s, start, nominalMs, nowMs);
            }
            s.put("durMs", dur);
        }

        Map<String, Object> out = new HashMap<>();
        out.put("did", did);
        out.put("date", day.toString());
        out.put("segments", segs);
        return out;
    }

    /** 末段 / 孤立段（含正在写入段）的时长估算。 */
    private long tailDuration(Map<String, Object> seg, long startMs, long nominalMs, long nowMs) {
        boolean recording = (boolean) seg.get("recording");
        long ref = recording ? nowMs : (long) seg.get("lastModified");
        long dur = Math.max(1000L, ref - startMs);
        return Math.min(dur, nominalMs + 60_000L);
    }

    /** 安全解析录像文件（禁止路径穿越）。v2.3.3 日期分层：按文件名推导日期子目录 + 旧平铺兼容。 */
    public File resolveFile(String name) {
        if (name == null || name.contains("/") || name.contains("\\") || name.contains("..")
                || !name.endsWith(".mp4")) {
            throw ApiException.badRequest("非法文件名");
        }
        File f = fileFor(name);
        if (!f.isFile()) {
            throw ApiException.notFound("录像文件不存在：" + name);
        }
        return f;
    }

    public void delete(String name) {
        File f = resolveFile(name);
        // 正在写入的分段由 Mp4SegmentRecorder 持有 FFmpeg 句柄：Linux 上 unlink 后录制线程
        // 仍会往已无目录项的 inode 写，数据静默丢失且空间要等封段才释放；Windows 上则直接失败。
        if (writingSegments().contains(name)) {
            throw ApiException.conflict("该分段正在录制中，请等待封段后再删除");
        }
        try {
            Files.deleteIfExists(f.toPath());
        } catch (IOException e) {
            throw ApiException.badRequest("删除失败：" + e.getMessage());
        }
        segIndex.remove(name);
        invalidateListCache();
    }

    // ===================== 批量操作（v1.2.2） =====================

    /** 单次批量删除上限，避免一个请求长时间占用线程。前端按该大小自动分批。 */
    public static final int MAX_BATCH_DELETE = 500;
    /** 单次批量打包上限（zip 为流式写出，不占内存；主要防止 URL/请求体过大）。 */
    public static final int MAX_BATCH_DOWNLOAD = 1000;

    /**
     * 批量打包预检结果：真正会被写进 zip 的文件，以及被跳过的原因计数。
     * 预检在响应头写出前完成，前端据此显示「已打包 N 个、跳过 M 个」。
     */
    public record BatchPlan(List<File> files, int skippedWriting, int skippedUnavailable) {
        public int size() {
            return files.size();
        }
    }

    /** 所有正在写入、尚未封段的分段名（与 {@link #cleanupExpired} 的保护口径一致）。 */
    protected Set<String> writingSegments() {
        Set<String> writing = new HashSet<>();
        active.forEach((did, sink) -> {
            String n = sink.currentSegmentName();
            if (n != null && !n.isBlank()) {
                writing.add(n);
            }
        });
        return writing;
    }

    private void validateBatch(List<String> names, int max) {
        if (names == null || names.isEmpty()) {
            throw ApiException.badRequest("请先勾选要操作的录像文件");
        }
        if (names.size() > max) {
            throw ApiException.badRequest("单次最多处理 " + max + " 个文件，请分批操作（本次 "
                    + names.size() + " 个）");
        }
    }

    private static Map<String, String> failure(String name, String reason) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("name", name == null ? "" : name);
        m.put("reason", reason);
        return m;
    }

    /**
     * 批量删除：逐条独立校验、去重，任何一条失败都不影响其他文件；
     * 正在录制中的分段跳过（不删），路径穿越 / 文件不存在 / IO 失败计入 failed 返回给前端。
     */
    public Map<String, Object> deleteBatch(List<String> names) {
        validateBatch(names, MAX_BATCH_DELETE);
        Set<String> writing = writingSegments();
        List<String> deleted = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String name : names) {
            if (name == null || name.isBlank() || !seen.add(name)) {
                continue;
            }
            try {
                if (!FILE_PATTERN.matcher(name).matches()) {
                    throw ApiException.badRequest("非法文件名");
                }
                File f = resolveFile(name);
                if (writing.contains(name)) {
                    skipped.add(name);
                    continue;
                }
                if (Files.deleteIfExists(f.toPath())) {
                    segIndex.remove(name);
                    deleted.add(name);
                } else {
                    failed.add(failure(name, "文件已不存在"));
                }
            } catch (ApiException e) {
                failed.add(failure(name, e.getMessage()));
            } catch (IOException e) {
                failed.add(failure(name, "删除失败：" + e.getMessage()));
            }
        }
        log.info("批量删除录像：成功 {} 个、跳过录制中 {} 个、失败 {} 个",
                deleted.size(), skipped.size(), failed.size());
        invalidateListCache();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", deleted);
        out.put("skipped", skipped);
        out.put("failed", failed);
        out.put("deletedCount", deleted.size());
        out.put("skippedCount", skipped.size());
        out.put("failedCount", failed.size());
        return out;
    }

    /** 批量打包预检：过滤非法名、路径穿越、已不存在文件与正在写入的分段。 */
    public BatchPlan planZip(List<String> names) {
        validateBatch(names, MAX_BATCH_DOWNLOAD);
        Set<String> writing = writingSegments();
        List<File> files = new ArrayList<>();
        int skipWriting = 0;
        int skipUnavailable = 0;
        Set<String> seen = new HashSet<>();
        for (String name : names) {
            if (name == null || name.isBlank() || !seen.add(name)) {
                continue;
            }
            if (!FILE_PATTERN.matcher(name).matches()) {
                skipUnavailable++;
                continue;
            }
            if (writing.contains(name)) {
                skipWriting++;
                continue;
            }
            try {
                files.add(resolveFile(name));
            } catch (ApiException e) {
                skipUnavailable++;
            }
        }
        if (files.isEmpty()) {
            throw ApiException.badRequest("所选文件均不可打包（正在录制中或已不存在），请等待封段后重试");
        }
        return new BatchPlan(files, skipWriting, skipUnavailable);
    }

    /**
     * 把预检通过的文件流式写入 zip 输出流，返回实际写入条目数。
     * MP4 已是压缩格式，用 NO_COMPRESSION 避免二次 deflate 白耗 CPU；不关闭底层响应流。
     */
    public int writeZip(BatchPlan plan, OutputStream out) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(out));
        zip.setLevel(Deflater.NO_COMPRESSION);
        int written = 0;
        for (File f : plan.files()) {
            if (!f.isFile()) {
                continue;
            }
            try {
                zip.putNextEntry(new ZipEntry(f.getName()));
                Files.copy(f.toPath(), zip);
                zip.closeEntry();
                written++;
            } catch (IOException e) {
                log.warn("批量打包跳过 {}：{}", f.getName(), e.getMessage());
                try {
                    zip.closeEntry();
                } catch (IOException ignored) {
                    // 条目已损坏时保持流可用，继续下一个文件
                }
            }
        }
        zip.finish();
        zip.flush();
        return written;
    }

    // ===================== 存储目录 / 分段设置（Web 设置栏） =====================

    /**
     * 当前录像相关设置信息，供“设置”页展示（RTSP 端口由 Controller 结合 {@code RtspServer} 补充）。
     */
    public Map<String, Object> settingsInfo() {
        File dir = rootDir;
        // v2.3.3 日期分层：索引就绪直接读内存条数；否则两层扫描（旧实现只数根目录平铺，
        // 新布局下会永远显示 0）
        long count = indexReady ? segIndex.size() : scanSegmentFiles(dir).size();
        Integer segCustom = settingsStore.recordSegmentSec();
        String dirCustom = settingsStore.recordingDir();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("recordingDir", dir.getAbsolutePath());
        m.put("dirCustomized", dirCustom != null && !dirCustom.isBlank());
        m.put("defaultDir", new File(props.getRecordingDir()).getAbsolutePath());
        m.put("segmentSec", segmentSec);
        m.put("defaultSegmentSec", props.getRecordSegmentSec());
        m.put("segmentCustomized", segCustom != null && segCustom > 0);
        Integer retCustom = settingsStore.recordRetentionDays();
        m.put("retentionDays", retentionDays);
        m.put("defaultRetentionDays", props.getRecordRetentionDays());
        m.put("retentionCustomized", retCustom != null && retCustom > 0);
        m.put("waterPercent", waterPercent);
        m.put("recordingCount", count);
        m.put("activeCount", active.size());
        m.put("freeSpace", dir.exists() ? dir.getFreeSpace() : 0L);
        m.put("totalSpace", dir.exists() ? dir.getTotalSpace() : 0L);
        m.put("dataDir", DataDir.get().toString());
        return m;
    }

    /**
     * 运行时切换录像存储目录。
     *
     * <p>rawPath 为 null / 空白表示恢复配置文件默认目录；否则为目录选择器选定的绝对路径（相对路径
     * 相对程序启动目录，与默认 {@code recordings} 行为一致），统一规范化为绝对路径。目录必须可创建、
     * 可写。切换时正在录像的摄像头会先在旧目录正常封段（持续录像标记保留），随后在新目录重新订阅
     * 继续录像；历史文件不会被移动。设置持久化到 settings.json，重启后仍然生效。</p>
     */
    public synchronized Map<String, Object> updateRecordingDir(String rawPath) {
        boolean reset = rawPath == null || rawPath.trim().isEmpty();
        File target = reset ? new File(props.getRecordingDir()) : new File(rawPath.trim());
        File abs;
        try {
            abs = target.getAbsoluteFile().getCanonicalFile();
        } catch (IOException e) {
            throw ApiException.badRequest("路径无效：" + e.getMessage());
        }
        validateWritable(abs);

        File current;
        try {
            current = rootDir.getCanonicalFile();
        } catch (IOException e) {
            current = rootDir.getAbsoluteFile();
        }
        if (abs.equals(current)) {
            // 目录相同：仍把偏好落盘（例如把相对路径确认为当前绝对路径），但不重接录像订阅
            settingsStore.saveRecordingDir(reset ? null : abs.getAbsolutePath());
            return settingsInfo();
        }

        // 先在旧目录对所有正在录像的路正常封段并解除订阅（不取消持续录像标记）
        List<String> running = detachAll();
        // 切换根目录并持久化（先确保目录可用，再落盘，避免保存一个不可用路径）
        this.rootDir = abs;
        segIndex.clear();
        indexDirMtime = null; // 强制下次 list/timeline 同步重建新目录的索引
        invalidateListCache();
        ensureDir(abs);
        settingsStore.saveRecordingDir(reset ? null : abs.getAbsolutePath());
        log.info("录像存储目录已切换为：{}（{} 路录像将在新目录继续）", abs.getAbsolutePath(), running.size());
        // 用当前目录与分段重建订阅；设备暂不可达不阻断，交由 reconcile 下一轮用新目录补录
        reattachAll(running);
        return settingsInfo();
    }

    /**
     * 运行时修改录像分段时长（秒）。
     *
     * <p>校验范围后持久化，并让正在录像的路在当前段封段后按新时长续录；同时更新每一路持续录像
     * 状态中记录的段时长，保证重启恢复也使用新值。设置持久化，重启后生效。</p>
     */
    public synchronized Map<String, Object> updateSegmentSec(long sec) {
        if (sec < 10 || sec > 3600) {
            throw ApiException.badRequest("分段时长需在 10～3600 秒之间");
        }
        // 等于配置文件默认值时清除自定义标记（恢复默认）
        Integer saved = (sec == props.getRecordSegmentSec()) ? null : Integer.valueOf((int) sec);
        if (sec == this.segmentSec) {
            settingsStore.saveRecordSegmentSec(saved);
            return settingsInfo();
        }
        // 同步更新每一路持久化期望状态里的段时长，否则重建 / 重启恢复仍会取旧值
        for (String did : stateStore.cameras().keySet()) {
            stateStore.enable(did, sec);
        }
        List<String> running = detachAll();
        this.segmentSec = sec;
        settingsStore.saveRecordSegmentSec(saved);
        log.info("录像分段时长已改为 {}s（{} 路录像将按新时长续录）", sec, running.size());
        reattachAll(running);
        return settingsInfo();
    }

    /**
     * 修改录像保留天数（0=永久保留）。持久化后立即按新策略清理一次。
     *
     * <p>保留天数不需要重建录像通道，仅更新策略并触发一次清理。</p>
     */
    public synchronized Map<String, Object> updateRetentionDays(int days) {
        if (days < 0 || days > 3650) {
            throw ApiException.badRequest("保留天数需在 0～3650 之间（0 表示永久保留）");
        }
        this.retentionDays = days;
        settingsStore.saveRecordRetentionDays(days > 0 ? days : null);
        int removed = cleanupExpired();
        log.info("录像保留天数已设为 {}（{}），本次清理过期分段 {} 个",
                days, days > 0 ? "保留最近 " + days + " 天" : "永久保留", removed);
        return settingsInfo();
    }

    /**
     * 删除超出保留天数的录像分段。
     *
     * <p>v2.3.3 日期分层优化：日期目录整体过期的（目录名日期早于「今天 − 保留天数」的
     * 完整天）直接<b>整目录删除</b>——此前逐文件判断 + 逐个删除，上万文件要逐个 stat/unlink；
     * 现在一个 rm 等价的目录树删除即完成一天，清理耗时从分钟级降到秒级。边界日（恰好等于
     * cutoff 当天）与旧平铺文件仍按文件最后修改时间逐个判断。任何正在写入的分段都不删除。
     * 删除后同步维护内存索引，并清理清空的日期目录。</p>
     *
     * @return 删除的文件数量
     */
    public int cleanupExpired() {
        int days = retentionDays;
        if (days <= 0) {
            return 0;
        }
        File dir = rootDir;
        Set<String> writing = writingSegments();
        long cutoff = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000;
        // 整目录删除边界：目录日期早于该日期的全部内容必然早于 cutoff（文件时间 ≤ 当日末尾）
        LocalDate wholeDayCutoff = LocalDate.now().minusDays(days);
        int removed = 0;
        for (File d : dayDirs(dir)) {
            LocalDate day;
            try {
                day = LocalDate.parse(d.getName());
            } catch (RuntimeException e) {
                continue; // 目录名非法（不该发生）：不碰
            }
            if (day.isBefore(wholeDayCutoff)) {
                removed += deleteTreeIfFreeOfWriting(d, writing);
                continue;
            }
            // 边界日 / 今天：逐文件判断（与旧逻辑一致）
            File[] files = d.listFiles((x, name) ->
                    name.endsWith(".mp4") && FILE_PATTERN.matcher(name).matches());
            if (files != null) {
                removed += deleteExpiredFiles(files, writing, cutoff);
            }
            pruneIfEmpty(d);
        }
        // 旧布局兼容：根目录平铺的历史分段照旧逐文件清理
        File[] flat = dir.listFiles((d, name) ->
                name.endsWith(".mp4") && FILE_PATTERN.matcher(name).matches());
        if (flat != null) {
            removed += deleteExpiredFiles(flat, writing, cutoff);
        }
        if (removed > 0) {
            log.info("录像保留清理完成：共删除 {} 个过期分段（保留 {} 天）", removed, days);
        }
        return removed;
    }

    /** 逐文件按 cutoff 删除过期分段（边界日与旧平铺路径共用），同步维护内存索引。 */
    private int deleteExpiredFiles(File[] files, Set<String> writing, long cutoff) {
        int removed = 0;
        for (File f : files) {
            try {
                if (writing.contains(f.getName()) || f.lastModified() >= cutoff) {
                    continue;
                }
                if (Files.deleteIfExists(f.toPath())) {
                    segIndex.remove(f.getName());
                    removed++;
                    log.info("清理过期录像：{}", f.getName());
                }
            } catch (IOException e) {
                log.warn("清理录像失败 {}：{}", f.getName(), e.getMessage());
            }
        }
        if (removed > 0) {
            invalidateListCache();
        }
        return removed;
    }

    /** 整目录删除一个日期目录；目录内含正在写入的分段时跳过保护。返回删除的文件数。 */
    private int deleteTreeIfFreeOfWriting(File dir, Set<String> writing) {
        File[] kids = dir.listFiles();
        if (kids == null) {
            return 0;
        }
        for (File k : kids) {
            if (writing.contains(k.getName())) {
                log.warn("日期目录 {} 含正在写入的分段，本轮跳过整目录清理", dir.getName());
                return 0;
            }
        }
        int removed = 0;
        boolean allGone = true;
        for (File k : kids) {
            try {
                if (Files.deleteIfExists(k.toPath())) {
                    segIndex.remove(k.getName());
                    removed++;
                }
            } catch (IOException e) {
                log.warn("清理过期录像失败 {}：{}", k.getName(), e.getMessage());
                allGone = false;
            }
        }
        if (allGone && !dir.delete()) {
            log.warn("过期日期目录删除失败：{}", dir.getAbsolutePath());
        }
        if (removed > 0) {
            log.info("清理过期录像：整目录删除 {}（{} 个分段）", dir.getName(), removed);
            invalidateListCache();
        }
        return removed;
    }

    /** 目录内已无任何条目时删除该日期目录（保留天数逐文件清理后的收尾）。 */
    private void pruneIfEmpty(File dir) {
        File[] kids = dir.listFiles();
        if (kids != null && kids.length == 0 && !dir.delete()) {
            log.debug("空日期目录删除失败（下轮重试）：{}", dir.getAbsolutePath());
        }
    }

    /**
     * 修改录像目录容量水位（0=关闭；1~95 表示「分段总大小不超过该卷总容量的百分比」）。
     * 持久化后立即按新水位清理一次。
     */
    public synchronized Map<String, Object> updateWaterPercent(int pct) {
        if (pct < 0 || pct > 95) {
            throw ApiException.badRequest("容量水位需在 0～95 之间（0 表示关闭循环覆盖）");
        }
        this.waterPercent = pct;
        settingsStore.saveRecordMaxPercent(pct > 0 ? pct : null);
        int removed = cleanupByWaterLevel();
        log.info("录像容量水位已设为 {}%（{}），本次清理 {} 个最旧分段",
                pct, pct > 0 ? "超限时从最旧开始覆盖" : "关闭", removed);
        return settingsInfo();
    }

    /** 水位上限字节数；protected 以便测试注入小上限。 */
    protected long waterLimitBytes(long volumeTotal) {
        return volumeTotal * waterPercent / 100;
    }

    /** 仅供测试：直接设置水位百分比，绕过持久化与「立即清理一次」。 */
    void setWaterPercentForTest(int pct) {
        this.waterPercent = pct;
    }

    /**
     * 容量水位循环覆盖：分段文件总大小超过「所在卷总容量 × 水位百分比」时，按最后修改时间
     * 从最旧开始删除（跳过正在写入的分段），直至回落到水位以内。水位为 0 时不清理。
     *
     * <p>与保留天数策略（按时间）互补：天数保证"最多留多久"，水位保证"最多占多少"。
     * v2.3.3 日期分层：扫描覆盖日期子目录 + 旧平铺；删除后清理空的日期目录。</p>
     */
    public int cleanupByWaterLevel() {
        int pct = waterPercent;
        if (pct <= 0) {
            return 0;
        }
        File dir = rootDir;
        long total = dir.getTotalSpace();
        if (total <= 0) {
            return 0; // 无法取得卷容量（网络盘等），跳过，避免误删
        }
        long allowed = waterLimitBytes(total);
        List<File> files = scanSegmentFiles(dir);
        if (files.isEmpty()) {
            return 0;
        }
        Set<String> writing = writingSegments();
        files.sort(Comparator.comparingLong(File::lastModified));
        long used = 0;
        for (File f : files) {
            used += f.length();
        }
        int removed = 0;
        for (File f : files) {
            if (used <= allowed) {
                break;
            }
            if (writing.contains(f.getName())) {
                continue;
            }
            long len = f.length();
            try {
                if (Files.deleteIfExists(f.toPath())) {
                    segIndex.remove(f.getName());
                    used -= len;
                    removed++;
                    log.info("容量水位覆盖（水位 {}%）：删除最旧分段 {}", pct, f.getName());
                }
            } catch (IOException e) {
                log.warn("容量水位清理失败 {}：{}", f.getName(), e.getMessage());
                break; // 删除失败（占用中）则本轮停止，避免反复报错
            }
        }
        if (removed > 0) {
            for (File d : dayDirs(dir)) {
                pruneIfEmpty(d);
            }
            invalidateListCache();
            log.info("容量水位清理完成：共删除 {} 个分段（当前占用已回落）", removed);
        }
        return removed;
    }

    /** 解除全部活动录像订阅（在旧目录 / 旧参数下正常封段），返回被拆除的 did 快照。 */
    private List<String> detachAll() {
        List<String> dids = new ArrayList<>(active.keySet());
        for (String did : dids) {
            if (detach(did) != null) {
                log.info("[{}] 设置变更：当前段已正常封段", did);
            }
        }
        return dids;
    }

    /** 用当前 {@link #rootDir} 与各路段时长（持久化期望状态，缺省取生效值）重建订阅。 */
    private void reattachAll(List<String> dids) {
        Map<String, Long> segMap = stateStore.cameras();
        for (String did : dids) {
            try {
                // 极罕见竞态：detach 后 reconcile 已抢先重建该路，则不重复订阅
                if (active.containsKey(did)) {
                    continue;
                }
                CameraDevice device = connector.findDevice(did);
                if (device == null) {
                    log.warn("[{}] 设置变更后未在设备列表找到，等待对账恢复录像", did);
                    continue;
                }
                long seg = segMap.getOrDefault(did, segmentSec);
                attach(did, device, seg);
                log.info("[{}] 已按新设置继续录像", did);
            } catch (Exception ex) {
                log.warn("[{}] 设置变更后重接录像失败，等待对账恢复：{}", did, ex.toString());
            }
        }
    }

    /** 校验目标目录存在且可写（创建 + 临时探测文件），不可用则抛 400 并带可读原因。 */
    private void validateWritable(File dir) {
        try {
            Files.createDirectories(dir.toPath());
        } catch (IOException e) {
            throw ApiException.badRequest("无法创建目录 " + dir.getAbsolutePath() + "：" + e.getMessage());
        }
        if (!dir.isDirectory()) {
            throw ApiException.badRequest("路径不是目录：" + dir.getAbsolutePath());
        }
        File probe = null;
        try {
            probe = File.createTempFile("invr-wtest-", ".tmp", dir);
        } catch (IOException e) {
            throw ApiException.badRequest("目录不可写 " + dir.getAbsolutePath() + "：" + e.getMessage());
        } finally {
            if (probe != null && !probe.delete()) {
                probe.deleteOnExit();
            }
        }
    }
}
