package com.taksss.carlinkmonitor

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.TransferListener
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleQueue
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
import kotlin.math.max

/**
 * 把 CarLife 的裸 H.264 送进 media3（ExoPlayer）—— 一个「TCP 即视频源」的
 * [MediaSource]。
 *
 * **为什么需要这个类**：media3 的硬解通路是
 * `ExoPlayer → MediaCodecVideoRenderer → MediaCodec`，而 Renderer 只能从
 * [MediaPeriod] 里「拉」样本；我们的 H.264 是从 socket 里「推」进来的。
 * 中间必须有一个 [SampleQueue] 当缓冲，这就是本类唯一的职责。
 *
 * ```
 * VIDEO 读线程 ──push(au)──► staging ──pump(播放线程)──► SampleQueue ──read──► 渲染器
 * （解密 + 拆 AU）           （最多 8 帧）                 （只由播放线程碰）
 * ```
 *
 * **四条硬约束**（都是踩过的坑，不是「最佳实践」）：
 * 1. **`SampleQueue` 只能由一个线程碰**。它不是线程安全的：内部有
 *    `Allocator` 分配块、`sampleExtrasHolders`、读写索引，多个线程同时动
 *    就是数据竞争 —— 表现是 ExoPlayer 在播放线程里抛 `Unexpected runtime error`
 *    （`ERROR_CODE_FAILED_RUNTIME_CHECK`），我们却拿不到任何现场。1.7 之前
 *    VIDEO 读线程直接 `sampleData/sampleMetadata`，正好踩在这上面。
 * 2. **`onPrepared` 不能在 `prepare()` 里同步回调**。那是 ExoPlayer
 *    的内部调用栈，回调会重入 `MediaPeriodHolder` 的半初始化状态；统一 post 到
 *    播放线程的下一个消息去回调。
 * 3. **Format 必须先于样本**。[SampleQueue] 在没设 Format 时提交样本，
 *    轻则读不出来，重则直接抛 —— 所以 Format 没到之前帧只进 staging。
 * 4. **PTS 必须从 0 开始且严格单调**。CarLife 的 `ts` 是 Unix 秒（同一帧的几块
 *    全一样），拿来当 PTS 一定会卡；这里用本机单调时钟，并在第一帧入队时归零。
 * 5. **PTS 的间距不能是「到达间隔」**。画面静止时对端不发帧，队列读空 → ExoPlayer
 *    进 BUFFERING → 播放位置冻结，而墙钟照走；等下一帧来时它的 PTS 已经比位置超前
 *    「刚才停了多久」，渲染器就等满这么久，而且这个偏移永久存在。1.9 的黑屏之后
 *    就是「划一下等一秒」，根在这里。抹平逻辑全在 [PtsClock]。
 */
class M3VideoSource : BaseMediaSource() {

    /** 直播源没有播放列表，整条流就是一个 period。 */
    private val lock = Any()

    /** 待入队的帧。只在这里暂存，真正写 [SampleQueue] 一律走播放线程。 */
    private val staging = ArrayDeque<Au>()

    private var queue: SampleQueue? = null
    private var period: Period? = null
    private var format: Format? = null
    private var playbackThread: Thread? = null

    /**
     * 队列里是否已经 `format()` 过 —— 只有它为 true 才允许往队列里灌。
     *
     * 这是 1.4-0020 修的致命顺序问题：`setVideoFormat()` 只是把 Format 存到本对象，
     * 真正写进 [SampleQueue] 要等播放线程跑 [requestReady]。这中间的几毫秒里
     * VIDEO 读线程已经在推帧了，于是 `SampleQueue.commitSample()` 里
     * `checkNotNull(upstreamFormat)` 抛 NPE，帧全被丢掉 —— 解码器建起来了、没有输入，
     * 屏幕就是黑的（日志里那两行「入队失败(…) (NullPointerException)」）。
     */
    private var queueFormatted = false

    private var startMs = -1L

    /** 到达时刻 → PTS 的唯一权威（含「停顿抹平」，见类注释第 5 条）。 */
    private val clock = PtsClock()

    @Volatile
    private var pushed = 0L

    @Volatile
    private var dropped = 0L

    /**
     * 已经有一个「搬运 staging」的 Runnable 排在播放线程上（见 [push]）。
     *
     * 高帧率下帧来得比播放线程处理得快，不合并的话每一帧都 post 一次 ——
     * 一秒几十次跨线程唤醒，每次只是重复一遍「队列已经空了」。
     */
    private val pumpPosted = AtomicBoolean(false)

    @Volatile
    private var queuedBytes = 0L

    private var feedFails = 0L
    private var readFails = 0L

    /**
     * 「丢了中间一段，接下来只收 IDR 起步」。
     *
     * 和本地解码器那条闸门同一个道理：参考链一断，后面的 P 图喂进去只会让画面更花。
     * 关闸之后写入 [SampleQueue] 的下一帧一定是关键帧，渲染器从那里重新起步。
     */
    @Volatile
    private var needKey = false

    private var gapLogs = 0

    // ---------------------------------------------------- 出画延迟（到达 → 上屏）实测
    //
    // 「滞后」= 队列里压了多久，是我们能控的部分；「出画延迟」= 一帧从 socket 到屏幕
    // 真正花了多久，是用户能感知的部分。后者只能靠渲染器的回调量：它给出正要出画的
    // PTS，我们凭 PTS 回查这帧是何时到的。环形表 128 格，够盖住任何一次积压。
    //
    // 读写都在播放线程（feed 由 pump 调、回调由渲染器调），不需要加锁。

    private val ringPts = LongArray(RING)
    private val ringArrivalMs = LongArray(RING)

    @Volatile
    private var rendered = 0L

    @Volatile
    private var latencyMs = 0L

    private var latSumMs = 0L
    private var latCount = 0L
    private var latLogAt = 0L
    private var offThreadNoted = 0

    // ---------------------------------------------------- 速度追赶
    //
    // 抹平（PtsClock）只管「相邻帧间距」；还有一种是整条时间轴比媒体时钟超前 ——
    // 起播最明显：第一帧 PTS=0，而解码器初始化 + 首帧上屏能花三四百毫秒，这期间队列里
    // 压了十几帧，播放位置还停在 0。之后每一帧都得等「超前量」才轮到，跟帧间距无关。
    //
    // 这一截不能靠改 PTS 来补（砍过头就成了过期帧，会被渲染器整批丢掉），只能让播放器
    // 走快一点把积压吃掉 —— 见 SpeedTrim。物理下限（解码 + 合成）追不掉也不该追，
    // 所以这里要先用「观测到的最小延迟」把下限学出来。

    private val speedTrim = SpeedTrim()
    private val latWin = LongArray(LAT_WIN)
    private var latWinAt = 0
    private var latWinN = 0
    private var floorMs = PHYS_FLOOR_MS
    private var floorAt = 0L
    private var speedLogAt = 0L
    private var appliedSpeed = 1f

    /** 播放速度的落点（由 [M3Decoder] 接到 ExoPlayer 上）。 */
    fun interface SpeedSink {
        fun setSpeed(speed: Float)
    }

    @Volatile
    private var speedSink: SpeedSink? = null

    /** 一帧 AU + 到达时刻（用来算 PTS）。 */
    private class Au(@JvmField val data: ByteArray, @JvmField val arrivalMs: Long)

    override fun getMediaItem(): MediaItem = ITEM

    // ------------------------------------------------------------ 给外面用的入口

    /**
     * 设置画面尺寸与 SPS/PPS。可以从任意线程调（内部 post 到播放线程）。
     * 只认第一次：跑起来之后再变分辨率也不重建 Format —— 直播换格式要重新 prepare，
     * 代价比「尺寸标错一点」大得多。
     */
    fun setVideoFormat(w: Int, h: Int, sps: ByteArray?, pps: ByteArray?, fps: Int = 0) {
        if (w <= 0 || h <= 0) {
            return
        }
        val init = ArrayList<ByteArray>(2)
        if (sps != null && sps.isNotEmpty()) {
            init.add(sps)
        }
        if (pps != null && pps.isNotEmpty()) {
            init.add(pps)
        }
        val f = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(w)
            .setHeight(h)
            // 帧率**照协商值填**，不再写死 30：
            //   - 渲染器拿它决定「主循环多久回访一次」（见 LowLatencyVideoRenderer）；
            //     写死 30 的话 60 帧档也只能按 30 的节奏采样，白白多等半格。
            //   - 对端没报（0 / 负数）时才退回 30，那是个安全的中间值。
            .setFrameRate(if (fps > 0) fps.toFloat() else 30f)
            // 不显式给像素比时，个别 media3 版本会按 0 处理 → 画面被压成一条线
            .setPixelWidthHeightRatio(1f)
            .setInitializationData(if (init.isEmpty()) null else init)
            .build()
        synchronized(lock) {
            if (format != null) {
                return
            }
            format = f
        }
        AppLog.i(
            "M3", "Format ready: " + w + "x" + h + " | csd " +
                (sps?.size ?: 0) + "B/" + (pps?.size ?: 0) + "B"
        )
        PLAYBACK.post { requestReady() }
    }

    /**
     * 推入一帧 Annex-B AU（VIDEO 读线程，已解密、已拆好）。
     *
     * 这里**只**往 staging 里放，不碰 [SampleQueue] —— 队列只属于播放线程
     * （见类注释第 1 条）。
     */
    fun push(au: ByteArray?) {
        if (au == null || au.size < 5) {
            return
        }
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (startMs < 0) {
                startMs = now
            }
            val limit = if (queueFormatted) STAGING_READY else STAGING_BEFORE_READY
            if (staging.size >= limit) {
                // **不再「丢最老的那一帧」。**
                //
                // 直播要的是「现在」没错，但 H.264 的 P 图只描述和上一张的差别：
                // 抽掉中间一张，后面每一张都少一个参考，硬解不会报错 ——
                // 它把残差贴到错的地方，屏幕上是花屏，一直到下一个 IDR 才自愈
                // （对端 IDR 间隔 3~5 秒，最坏见过 25 秒）。
                //
                // 所以改成「整段丢掉 + 关闸等 IDR」：画面定格一下，但不会花。
                // 排进去的那 8 帧（MAX_BACKLOG）还会照常播完，最多脏 0.3 秒。
                val n = staging.size
                staging.clear()
                needKey = true
                dropped += n + 1
                if (gapLogs++ < 5) {
                    AppLog.w("M3", "Staging full (" + n + " frames): dropped the rest of this GOP and "
                            + "waiting for the next IDR - never drop a single P-frame (it corrupts "
                            + "the picture until the next key frame)")
                }
            }
            staging.addLast(Au(au, now))
        }
        // 立刻叫醒播放线程搬帧。不 post 的话只能等 ExoPlayer 自己来问 —— 它在
        // BUFFERING 里的唤醒间隔最长 1s（RendererHolder 的 10ms 只覆盖一部分状态），
        // 而「画面刚静止过又动起来」恰好就是 BUFFERING。这一行把这段等待直接砍掉。
        //
        // ★ 但**合并连发**：这一帧的 post 还没轮到执行，下一帧就到了 —— 60fps 下
        //   就是一秒 60 次跨线程唤醒。而 [pump] 的语义本来就是「把 staging 搬空」，
        //   多叫几次只是重复劳动（还多一次锁）。一个在飞的就够。
        if (pumpPosted.compareAndSet(false, true)) {
            PLAYBACK.post {
                pumpPosted.set(false)
                pump()
            }
        }
    }

    fun pushed(): Long = pushed

    fun dropped(): Long = dropped

    /** 是不是正「关着闸等关键帧」（丢过一段之后）。界面层用它避免误判成卡死。 */
    fun awaitingKey(): Boolean = needKey

    fun queuedBytes(): Long = queuedBytes

    /** 队列里还有多少帧没被解码器取走（HUD 用来看「是不是在堆帧」）。 */
    fun backlog(): Int {
        synchronized(lock) {
            if (!onPlaybackThread()) {
                return 0                     // 别人不许问队列，宁可不显示也不制造竞争
            }
            val q = queue ?: return 0
            return backlogLocked(q)
        }
    }

    /** 已经出画的帧数（HUD 的 fps / 是否真的在动，比「入队数」可信）。 */
    fun rendered(): Long = rendered

    /** 最近一帧的出画延迟：从 socket 收到 → 真正画到屏幕上，单位 ms。 */
    fun latencyMs(): Long = latencyMs

    /** 累计抹掉的停顿时间（ms）—— 不复原的话，这就是「永久晚多少」。 */
    fun cutMs(): Long = clock.cutMs()

    /** 当前播放速度：1.00 = 正常；>1 表示正在追赶积压（见 [SpeedTrim]）。 */
    fun speed(): Float = appliedSpeed

    /** 是否正在追赶。 */
    fun trimming(): Boolean = speedTrim.trimming()

    /** 追上过几次（一直涨说明追不上：物理下限估高了）。 */
    fun trims(): Long = speedTrim.trims()

    /** 播放速度的落点。由 [M3Decoder] 在播放线程接上 ExoPlayer。 */
    fun setSpeedSink(sink: SpeedSink?) {
        speedSink = sink
    }

    fun stalls(): Long = clock.stalls()

    /**
     * 渲染器报「这一帧马上要上屏了」。**只在播放线程调用**（media3 保证）。
     *
     * 这是唯一能拿到真实端到端延迟的口子：PTS 是我们自己发的，用它回查这帧的到达
     * 时刻，差值就是「到达 → 上屏」。它把「我们这边的解码/排队」和「编码端 + 网络」切开：
     * 前者我们能修，后者只能靠端上。
     */
    fun onFrameAboutToBeRendered(presentationTimeUs: Long) {
        if (!onPlaybackThread()) {
            if (offThreadNoted++ == 0) {
                AppLog.w(
                    "M3", "Frame callback runs on " + Thread.currentThread().name +
                        " (not the playback thread), render latency is not measurable"
                )
            }
            return
        }
        var arrived = 0L
        for (i in 0 until RING) {
            if (ringPts[i] == presentationTimeUs && ringArrivalMs[i] > 0) {
                arrived = ringArrivalMs[i]
                break
            }
        }
        if (arrived <= 0) {
            return                           // 不是我们发的 PTS（或已被挤出环），不猜
        }
        val now = System.currentTimeMillis()
        val d = now - arrived
        if (d < 0 || d > 60_000) {
            return                           // 时间戳对上了但数不合理，宁可不记
        }
        rendered++
        latencyMs = d
        latSumMs += d
        latCount++
        maybeAdjustSpeed(d, now)
        // 30 帧一次（约 1 秒），或者静止画面下 2 秒兜底 —— 静止时也要能看出延迟
        if (latCount >= 30 || now - latLogAt >= 2000) {
            latLogAt = now
            AppLog.i(
                "M3", "Render latency " + d + "ms (arrival to screen)" +
                    " | last " + latCount + " frames avg " + (latSumMs / max(1, latCount)) + "ms" +
                    " | backlog " + backlog() + " frames" +
                    (if (dropped > 0) " | dropped $dropped" else "") +
                    (if (clock.stalls() > 0)
                        " | cut " + clock.cutMs() + "ms over " + clock.stalls() + " stalls"
                    else "") +
                    (if (speedTrim.trimming()) " | catching up " + fmtSpeed(appliedSpeed) + "x" else "")
            )
            latSumMs = 0
            latCount = 0
        }
    }

    /**
     * 按「时间轴上落后了多少」调播放速度 —— 这是 m3 比本地解码慢半拍的那个差距。
     *
     * **这里曾经判错了量**：用的是「实测延迟 − 自学的物理下限」。下限是
     * 「观测到的最小延迟」，起手值 60ms；实测 120ms 时 `over = 60`，正好落在
     * [SpeedTrim.DEADBAND_MS]（70）的死区里 —— 于是**从来没追过**。日志一直很安静，
     * 延迟也就一直稳稳比本地高一百多毫秒。
     *
     * 正确判据是 [lagMs]：墙钟时间轴减「队列里最老一帧的 PTS」，
     * 也就是**播放位置落后实时多少**。队列里压着多少、时间轴偏了多少，它一个数就说清，
     * 不需要先猜「这台机器的物理下限是多少」（那个量本来就测不准，且随分辨率/温度变）。
     *
     * 物理下限只留给日志 —— 用户需要知道「剩下这一截是解码器固有开销」。
     */
    private fun maybeAdjustSpeed(d: Long, now: Long) {
        if (d < floorMs) {
            floorMs = d
        } else if (now - floorAt >= FLOOR_DECAY_MS) {
            floorAt = now
            if (floorMs < 250) {
                floorMs += 4                 // 下限老化：别被某次好运钉死
            }
        }
        latWin[latWinAt] = d
        latWinAt = (latWinAt + 1) % LAT_WIN
        if (latWinN < LAT_WIN) {
            latWinN++
            return
        }
        var sum = 0L
        for (v in latWin) {
            sum += v
        }
        val avg = sum / LAT_WIN

        // 追平量 = 时间轴落后量 - 留给抖动的余量（不是「延迟 - 下限」）
        val lag = lagMs()
        val over = max(0L, lag - KEEP_LAG_MS)
        val want = speedTrim.update(over)
        if (want == appliedSpeed) {
            return
        }
        appliedSpeed = want
        speedSink?.setSpeed(want)
        if (now - speedLogAt >= SPEED_LOG_MS) {
            speedLogAt = now
            AppLog.i(
                "M3", "Playback speed " + fmtSpeed(want) + "x (timeline behind by " + lag +
                    "ms, average render latency " + avg + "ms, physical floor " + floorMs + "ms)"
            )
        }
    }

    /**
     * 端到端滞后（ms）：此刻墙钟减「队列里最老一帧的 PTS」（两者都先减掉抹掉的 skew）。
     *
     * 它约等于「队列里压了多少毫秒」—— 这是 PTS 时间轴上的积压，不是真实延迟；
     * 真实延迟看 [latencyMs]。
     *
     * 队列被读空时 `getFirstTimestampUs()` 会抛 [IllegalStateException]
     * （media3 的约定：没有样本就没有时间戳），这里当成 0 —— 空队列本来也不该算延迟。
     */
    fun lagMs(): Long {
        synchronized(lock) {
            if (!onPlaybackThread()) {
                return 0
            }
            val q = queue
            val start = startMs
            val base = clock.baseUs()
            val skew = clock.skewUs()
            if (q == null || start < 0) {
                return 0
            }
            return try {
                val first = q.firstTimestampUs
                if (first == C.TIME_UNSET) {
                    return 0
                }
                val wallUs = (System.currentTimeMillis() - start) * 1000L
                max(0L, (wallUs - base - skew - first) / 1000)
            } catch (e: Throwable) {
                0
            }
        }
    }

    // ------------------------------------------------------------ MediaSource

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        // 直播：时长未知、不可 seek、动态时间线
        refreshSourceInfo(
            SinglePeriodTimeline(
                C.TIME_UNSET, /* isSeekable= */ false, /* isDynamic= */ true,
                /* isLive= */ true, PERIOD_UID, ITEM
            )
        )
    }

    override fun maybeThrowSourceInfoRefreshError() {
        // 时间线不会失效（没有网络加载器），没有错误可抛
    }

    override fun releaseSourceInternal() {
        synchronized(lock) {
            staging.clear()
            queue = null
            period = null
            queueFormatted = false
        }
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long
    ): MediaPeriod {
        val p = Period(allocator)
        synchronized(lock) {
            period = p
        }
        return p
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        synchronized(lock) {
            if (mediaPeriod === period) {
                period = null
                queue = null
                queueFormatted = false
                staging.clear()
            }
        }
    }

    // ------------------------------------------------------------ 内部

    /** 当前线程是不是 ExoPlayer 的播放线程（也就是 [SampleQueue] 的主人）。 */
    private fun onPlaybackThread(): Boolean {
        val t = playbackThread
        return t != null && Thread.currentThread() === t
    }

    /**
     * 把 staging 里的帧搬进 [SampleQueue]。**只能在播放线程调用。**
     *
     * 由 [Stream.isReady] / [Stream.readData] / [Period.getBufferedPositionUs]
     * 触发 —— 这些本来就是播放线程在「要数据」，顺手把 staging 灌进去，
     * 既保证了单线程访问，也不需要额外的定时器。
     */
    private fun pump() {
        if (!onPlaybackThread()) {
            return
        }
        synchronized(lock) {
            val q = queue
            if (q == null || !queueFormatted) {
                return
            }
            while (staging.isNotEmpty()) {
                if (backlogLocked(q) >= MAX_BACKLOG) {
                    break                    // 队列已经够长，剩下的等下一轮
                }
                feed(q, staging.pollFirst())
            }
        }
    }

    /**
     * 在播放线程上把「Format + 攒着的帧 + onPrepared」一次做掉。
     *
     * 顺序很讲究：先 `format()`，再灌 staging，最后才 `onPrepared` ——
     * 这样渲染器被创建时队列里已经有可读的帧，第一帧立刻就能出。
     *
     * **而且这几步必须在同一把锁里**（1.4-0020 的教训）：闸门 `queueFormatted`
     * 一旦提前打开，别的线程就会抢在 `q.format()` 之前把帧塞进队列，
     * 队列没有 upstreamFormat → commitSample 抛 NPE → 整条流一帧都没进去，屏幕全黑。
     */
    private fun requestReady() {
        var flushed = 0
        synchronized(lock) {
            val q = queue
            val f = format
            if (q == null || f == null) {
                return                       // Period 还没建好，等它 prepare 时再来
            }
            if (queueFormatted) {
                return                       // 已经就绪，重复进来只补灌就行，下面 pump 会做
            }
            try {
                q.format(f)
            } catch (e: Throwable) {
                AppLog.e("M3", "Failed to set the Format", e)
                return
            }
            // 到这里队列才有 upstreamFormat，可以放行
            queueFormatted = true
            while (staging.isNotEmpty() && backlogLocked(q) < MAX_BACKLOG) {
                feed(q, staging.pollFirst())
                flushed++
            }
        }
        synchronized(lock) {
            period?.markPrepared()
        }
        if (flushed > 0) {
            AppLog.i("M3", "Flushed the $flushed early frames into the queue (PTS origin reset to zero)")
        }
    }

    /** 入队一帧。调用方必须持有 [lock]，且在播放线程上。 */
    private fun feed(q: SampleQueue, au: Au) {
        val cutBefore = clock.cutMs()
        val pts = clock.ptsUs(au.arrivalMs, startMs)
        val cut = clock.cutMs() - cutBefore
        if (cut > 0 && clock.stalls() <= 5) {
            // 只记前几次：静止画面下每秒都会停一次，全打出来就是刷屏。
            // 「停」本身是正常的（对端没发帧），值得记的是我们把它从时间轴上抹掉了 ——
            // 不抹的话，这里累加的每一次停都会变成永久延迟。
            AppLog.i(
                "M3", "Timeline aligned: cut " + cut + "ms of idle time (total " + clock.cutMs() +
                    "ms over " + clock.stalls() + " stalls)"
            )
        }
        val idr = isIdr(au.data)
        if (needKey && !idr) {
            // 丢过一段，参考链断了：P 图一律不进，等下一个关键帧。
            // 喂进去不会报错，只会让渲染器把残差贴在错的参考上（花屏）。
            dropped++
            return
        }
        if (idr) {
            needKey = false
        }
        try {
            q.sampleData(ParsableByteArray(au.data), au.data.size, 0)
            q.sampleMetadata(
                pts, if (idr) C.BUFFER_FLAG_KEY_FRAME else 0, au.data.size, 0, null
            )
        } catch (e: Throwable) {
            dropped++
            if (feedFails++ < 3) {
                AppLog.e(
                    "M3", "Enqueue failed (" + au.data.size + "B, " + pushed + " frames pushed so far)", e
                )
            }
            return                           // 失败就不推进 PTS：这帧确实没进去
        }
        // 记下「这帧是何时到的」：渲染器回调只给 PTS，靠它回查才能算出真实延迟
        val slot = (pushed and (RING - 1).toLong()).toInt()
        ringPts[slot] = pts
        ringArrivalMs[slot] = au.arrivalMs

        pushed++
        queuedBytes += au.data.size
        if (pushed == 1L) {
            AppLog.i(
                "M3", "★ First frame queued (" + au.data.size + "B, IDR=" + idr +
                    ", PTS=" + pts + ")"
            )
        }
    }

    // ------------------------------------------------------------ MediaPeriod

    private inner class Period(private val allocator: Allocator) : MediaPeriod {

        private val stream: SampleStream = Stream()
        private var callback: MediaPeriod.Callback? = null
        private var prepared = false
        private var tracks: TrackGroupArray = TrackGroupArray.EMPTY

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            this.callback = callback
            val q = SampleQueue.createWithoutDrm(allocator)
            q.setStartTimeUs(0L)
            synchronized(lock) {
                // prepare() 就是在播放线程上跑的 —— 记下来，后面所有队列操作都要对得上它
                playbackThread = Thread.currentThread()
                queue = q
                if (startMs < 0) {
                    startMs = System.currentTimeMillis()
                }
            }
            // 这里**不能**直接 requestReady()：它最后会回调 onPrepared，
            // 而此刻我们正站在 ExoPlayerImplInternal 调 prepare() 的栈里，
            // 同步回调等于让 MediaPeriodHolder 在自己的半初始化状态里重入。
            // post 一个消息，等这轮做完再说。
            PLAYBACK.post { this@M3VideoSource.requestReady() }
        }

        /** 由 [requestReady] 在播放线程调用。 */
        fun markPrepared() {
            val cb: MediaPeriod.Callback?
            val q: SampleQueue?
            val f: Format?
            synchronized(lock) {
                if (prepared) {
                    return
                }
                prepared = true
                cb = callback
                q = queue
                f = format
            }
            if (f == null || q == null) {
                return
            }
            tracks = TrackGroupArray(TrackGroup(f))
            if (cb != null) {
                AppLog.i("M3", "MediaPeriod ready -> handing over to ExoPlayer")
                cb.onPrepared(this)
            }
        }

        override fun maybeThrowPrepareError() {
        }

        override fun getTrackGroups(): TrackGroupArray = tracks

        override fun selectTracks(
            selections: Array<ExoTrackSelection>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long
        ): Long {
            for (i in selections.indices) {
                if (streams[i] != null && (selections[i] == null || !mayRetainStreamFlags[i])) {
                    streams[i] = null
                }
                if (streams[i] == null && selections[i] != null) {
                    streams[i] = stream
                    streamResetFlags[i] = true
                }
            }
            return positionUs
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            val q: SampleQueue?
            synchronized(lock) {
                if (!onPlaybackThread()) {
                    return
                }
                q = queue
            }
            if (q == null) {
                return
            }
            try {
                q.discardTo(positionUs, toKeyframe, true)
            } catch (e: Throwable) {
                // 队列空时 discardTo 会抛 IllegalState，属正常；但只在队列确实有样本时
                // 才值得记一笔 —— 那说明 discard 语义没对齐，是延迟/丢帧的隐形来源。
                synchronized(lock) {
                    val cur = queue
                    if (cur != null && backlogLocked(cur) > 0 && readFails++ < 3) {
                        AppLog.w(
                            "M3", "discardBuffer(" + positionUs + ") threw " +
                                e.javaClass.simpleName + ": " + e.message
                        )
                    }
                }
            }
        }

        override fun readDiscontinuity(): Long = C.TIME_UNSET

        override fun seekToUs(positionUs: Long): Long = positionUs      // 直播不可 seek

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
            positionUs

        override fun getBufferedPositionUs(): Long {
            pump()
            val q: SampleQueue?
            synchronized(lock) {
                if (!onPlaybackThread()) {
                    return 0
                }
                q = queue
            }
            if (q == null) {
                return 0
            }
            return try {
                val ts = q.largestQueuedTimestampUs
                if (ts == C.TIME_UNSET) 0 else max(0L, ts)
            } catch (e: Throwable) {
                0
            }
        }

        override fun getNextLoadPositionUs(): Long =
            // 数据是外面推进来的，不需要 ExoPlayer 自己去加载
            C.TIME_END_OF_SOURCE

        override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
            pump()
            return false
        }

        override fun isLoading(): Boolean = false

        override fun reevaluateBuffer(positionUs: Long) {
        }
    }

    // ------------------------------------------------------------ SampleStream

    private inner class Stream : SampleStream {

        override fun isReady(): Boolean {
            pump()
            val q: SampleQueue?
            synchronized(lock) {
                if (!onPlaybackThread()) {
                    return false
                }
                q = queue
            }
            return try {
                q != null && q.isReady(false)
            } catch (e: Throwable) {
                false
            }
        }

        override fun maybeThrowError() {
        }

        override fun readData(
            formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int
        ): Int {
            pump()
            val q: SampleQueue?
            synchronized(lock) {
                if (!onPlaybackThread()) {
                    return C.RESULT_NOTHING_READ
                }
                q = queue
            }
            if (q == null) {
                return C.RESULT_NOTHING_READ
            }
            return try {
                q.read(formatHolder, buffer, readFlags, false)
            } catch (e: Throwable) {
                // 这里抛出去 ExoPlayer 只会把它包成「Unexpected runtime error」，
                // 现场就没了。先自己记下来（带完整栈），再原样抛回去让上层降级。
                if (readFails++ < 3) {
                    AppLog.e("M3", "readData threw (occurrence $readFails)", e)
                }
                throw e
            }
        }

        override fun skipData(positionUs: Long): Int =
            0                                // 不跳样本：直播里跳过就是丢画面
    }

    companion object {
        private val PERIOD_UID = Any()

        private val ITEM: MediaItem =
            MediaItem.Builder().setUri("carlife://live").setMediaId("carlife").build()

        /**
         * Period 还没建好时最多先攒这么多帧（约 1.3 秒）。
         *
         * 这里不能太小：流的第一帧是 SPS/PPS + IDR，攒帧时如果按 8 帧滚动，起步那几秒正好
         * 把 IDR 丢掉、只留下 P 帧，解码器会一直等到下一个 IDR 才有画面。
         */
        private const val STAGING_BEFORE_READY = 40

        /**
         * 队列已经能收帧之后，staging 留多少帧。
         *
         * **这不是延迟**：pump 只往 [SampleQueue] 里搬到 [MAX_BACKLOG] 为止，staging 里多出来的
         * 部分只是「还没轮到搬」。它唯一的用途是吸收 Wi-Fi 突发。
         *
         * 原来是 8 帧（≈270ms @30fps），现场日志里 `dropped` 以每 20 秒 25 帧的速度往上爬 ——
         * 每丢一帧 P 帧，解码器的参考链就断一次，而 IDR 是 4 秒一张，于是**花屏一挂就是几秒**。
         * 抖动的对手是缓冲深度，这里也一样。
         */
        private const val STAGING_READY = 30

        /**
         * 队列里最多压这么多帧（4 帧 ≈ 133ms）。
         *
         * 这个数字直接等于「画面最多能落后实时多久」：PTS 按帧到达时刻算，队列里压着多少帧，
         * 播放位置就比实时晚多少。最早这里是 90 帧（3 秒），加上 LoadControl 起播要攒
         * 2.5 秒，手感就是「划一下要等四五秒」。收到 8 帧仍然偏慢，收到 4 帧才够 ——
         * 车联的帧是「到了就该看」，队列的作用只是把读线程和播放线程解耦，不需要囤。
         *
         * 超了就在 staging 里丢**最老**的帧（不反压 socket），队列被解码器自然抽干，
         * 延迟马上回落 —— 代价是解码跟不上时画面跳帧，直播本来就该这么处理。
         */
        private const val MAX_BACKLOG = 8

        /** ExoPlayer 的播放线程 = 主线程；所有回调都从这里发出去。 */
        private val PLAYBACK = Handler(Looper.getMainLooper())

        private const val RING = 128

        /** 手机硬解 + Surface 合成的物理下限（起手值，之后只会往下校准）。 */
        private const val PHYS_FLOOR_MS = 60L

        /** 下限会缓慢上浮，避免某次异常低的样本把基准永久钉死。 */
        private const val FLOOR_DECAY_MS = 4000L

        /** 速度日志的最小间隔（ms）：速度一天变几十次，全打出来就是刷屏。 */
        private const val SPEED_LOG_MS = 1500L

        /**
         * 队列里留这么多毫秒的余量。
         *
         * 追到 0 不是最优：解码抖动全靠这点余量吸收，追得太紧会频繁 BUFFERING，
         * 而 BUFFERING 会让播放位置冻结 —— 那正是 1.9 那个「永久晚一秒」的起点。
         */
        private const val KEEP_LAG_MS = 40L

        /** 最近若干帧延迟的滑动窗口：单帧抖动不该触发动时间轴的操作。 */
        private const val LAT_WIN = 6

        @JvmStatic
        fun fmtSpeed(s: Float): String = String.format(Locale.US, "%.2f", s)

        private fun backlogLocked(q: SampleQueue): Int = try {
            q.writeIndex - q.readIndex
        } catch (e: Throwable) {
            0
        }

        /** 粗略判断是否为 IDR（nal_unit_type = 5）。实现与 [AvcStream.isIdr] 同源。 */
        @JvmStatic
        fun isIdr(au: ByteArray?): Boolean = AvcStream.isIdr(au)
    }
}
