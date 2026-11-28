package io.github.taksssss.carone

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
 * 把 CarLife 的裸 H.264 推入 media3 的 [MediaSource]：VIDEO 读线程推帧到 staging，播放线程搬入 [SampleQueue] 供渲染器拉取。
 * 约束：SampleQueue 只由播放线程访问；Format 必须先于样本；PTS 用单调时钟、首帧归零并抹平停顿（见 [PtsClock]）。
 */
class M3VideoSource : BaseMediaSource() {

    private val lock = Any()

    private val staging = ArrayDeque<Au>()

    private var queue: SampleQueue? = null
    private var period: Period? = null
    private var format: Format? = null
    private var playbackThread: Thread? = null

    /** 队列是否已 format()；为 true 才允许灌样本。 */
    private var queueFormatted = false

    private var startMs = -1L

    private val clock = PtsClock()

    @Volatile
    private var pushed = 0L

    @Volatile
    private var dropped = 0L

    /** 已有搬运 staging 的 Runnable 排在播放线程上（合并连发）。 */
    private val pumpPosted = AtomicBoolean(false)

    @Volatile
    private var queuedBytes = 0L

    private var feedFails = 0L
    private var readFails = 0L

    /** 丢过一段后只收 IDR，避免参考链断裂导致花屏。 */
    @Volatile
    private var needKey = false

    private var gapLogs = 0

    // 出画延迟：按渲染器回调的 PTS 回查到达时刻，环形表记录；读写都在播放线程。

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

    // 速度追赶：时间轴整体超前时用 SpeedTrim 提速吃掉积压，物理下限从观测延迟学习。

    private val speedTrim = SpeedTrim()
    private val latWin = LongArray(LAT_WIN)
    private var latWinAt = 0
    private var latWinN = 0
    private var floorMs = PHYS_FLOOR_MS
    private var floorAt = 0L
    private var speedLogAt = 0L
    private var appliedSpeed = 1f

    /** 播放速度落点，由 [M3Decoder] 接到 ExoPlayer。 */
    fun interface SpeedSink {
        fun setSpeed(speed: Float)
    }

    @Volatile
    private var speedSink: SpeedSink? = null

    private class Au(@JvmField val data: ByteArray, @JvmField val arrivalMs: Long)

    override fun getMediaItem(): MediaItem = ITEM


    /** 设置画面尺寸与 SPS/PPS；任意线程可调，只认第一次。 */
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
            // fps 决定渲染器回访节奏，≤0 时退回 30。
            .setFrameRate(if (fps > 0) fps.toFloat() else 30f)
            // 显式给 1，避免个别 media3 版本按 0 处理导致画面压成一条线。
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

    /** 推入一帧 Annex-B AU（已解密、已拆好）；只进 staging，不碰 [SampleQueue]。 */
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
                // 整段丢弃并关闸等 IDR：P 图参考链不能抽帧，抽了会花屏。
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
        // 合并连发：pump 会把 staging 搬空，一个在飞的 post 就够。
        if (pumpPosted.compareAndSet(false, true)) {
            PLAYBACK.post {
                pumpPosted.set(false)
                pump()
            }
        }
    }

    fun pushed(): Long = pushed

    fun dropped(): Long = dropped

    /** 是否正关闸等关键帧（丢过一段后）。 */
    fun awaitingKey(): Boolean = needKey

    fun queuedBytes(): Long = queuedBytes

    /** 队列里未被取走的帧数。 */
    fun backlog(): Int {
        synchronized(lock) {
            if (!onPlaybackThread()) {
                return 0                     // 别人不许问队列，宁可不显示也不制造竞争
            }
            val q = queue ?: return 0
            return backlogLocked(q)
        }
    }

    /** 已出画帧数。 */
    fun rendered(): Long = rendered

    /** 最近一帧从收到到上屏的延迟，单位 ms。 */
    fun latencyMs(): Long = latencyMs

    /** 累计抹掉的停顿时间，单位 ms。 */
    fun cutMs(): Long = clock.cutMs()

    /** 播放速度：1.00 正常，>1 正在追赶积压。 */
    fun speed(): Float = appliedSpeed

    fun trimming(): Boolean = speedTrim.trimming()

    /** 追上过几次（一直涨说明物理下限估高了）。 */
    fun trims(): Long = speedTrim.trims()

    fun setSpeedSink(sink: SpeedSink?) {
        speedSink = sink
    }

    fun stalls(): Long = clock.stalls()

    /** 渲染器报告该帧即将上屏；只在播放线程调用，据此测端到端延迟。 */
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

    // 按时间轴落后量调速度以吃掉积压；物理下限只用于日志。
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

        // 追平量 = 时间轴落后量 - 抖动余量。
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
     * 端到端滞后（ms）：墙钟减队列最老帧的 PTS；真实延迟看 [latencyMs]。
     * 空队列时 media3 抛异常，按 0 处理。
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


    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        // 直播：时长未知、不可 seek、动态时间线。
        refreshSourceInfo(
            SinglePeriodTimeline(
                C.TIME_UNSET, /* isSeekable= */ false, /* isDynamic= */ true,
                /* isLive= */ true, PERIOD_UID, ITEM
            )
        )
    }

    override fun maybeThrowSourceInfoRefreshError() {
        // 无网络加载器，时间线不会失效。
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


    /** 当前线程是否为播放线程（[SampleQueue] 的主人）。 */
    private fun onPlaybackThread(): Boolean {
        val t = playbackThread
        return t != null && Thread.currentThread() === t
    }

    /** 把 staging 搬进 [SampleQueue]；只在播放线程，由读数据路径触发。 */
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

    /** 在播放线程上先 format，再灌攒帧，最后 onPrepared；三步须同一把锁。 */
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

    /** 入队一帧；调用方须持 [lock] 且在播放线程。 */
    private fun feed(q: SampleQueue, au: Au) {
        val cutBefore = clock.cutMs()
        val pts = clock.ptsUs(au.arrivalMs, startMs)
        val cut = clock.cutMs() - cutBefore
        if (cut > 0 && clock.stalls() <= 5) {
            // 只记前几次：静止时每秒都会停一次，全打出来会刷屏。
            AppLog.i(
                "M3", "Timeline aligned: cut " + cut + "ms of idle time (total " + clock.cutMs() +
                    "ms over " + clock.stalls() + " stalls)"
            )
        }
        val idr = isIdr(au.data)
        if (needKey && !idr) {
            // 参考链已断，P 图不进，等下一个 IDR（喂进去会花屏）。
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
        // 记录到达时刻，供渲染器回调按 PTS 回查延迟。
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
                // prepare() 在播放线程跑，记下它作为后续队列操作的线程基准。
                playbackThread = Thread.currentThread()
                queue = q
                if (startMs < 0) {
                    startMs = System.currentTimeMillis()
                }
            }
            // 不能同步 requestReady()：onPrepared 会在 prepare() 调用栈里重入半初始化的 MediaPeriodHolder。
            PLAYBACK.post { this@M3VideoSource.requestReady() }
        }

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
                // 队列空时 discardTo 抛 IllegalState 属正常；有样本时抛才记一笔。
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
            C.TIME_END_OF_SOURCE

        override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
            pump()
            return false
        }

        override fun isLoading(): Boolean = false

        override fun reevaluateBuffer(positionUs: Long) {
        }
    }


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
                // 先记完整栈再原样抛：ExoPlayer 会包成「Unexpected runtime error」丢失原因。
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

        /** Period 建好前最多攒的帧数；须盖住首帧 IDR，太早滚动会把 IDR 丢掉。 */
        private const val STAGING_BEFORE_READY = 40

        /** 就绪后 staging 的帧数，用于吸收 Wi-Fi 突发；不等于延迟。 */
        private const val STAGING_READY = 30

        /** 队列最多压的帧数（4 帧 ≈ 133ms），直接决定画面落后实时多久。 */
        private const val MAX_BACKLOG = 8

    /** ExoPlayer 播放线程 = 主线程，所有回调从这里发出。 */
        private val PLAYBACK = Handler(Looper.getMainLooper())

        private const val RING = 128

    /** 硬解 + 合成的物理下限起手值，只往下校准。 */
        private const val PHYS_FLOOR_MS = 60L

    /** 下限老化间隔（ms），避免被异常低样本钉死。 */
        private const val FLOOR_DECAY_MS = 4000L

    /** 速度日志最小间隔（ms）。 */
        private const val SPEED_LOG_MS = 1500L

        /** 队列保留的滞后余量（ms），用于吸收抖动；追太紧会频繁 BUFFERING。 */
        private const val KEEP_LAG_MS = 40L

    /** 延迟滑动窗口（帧）：单帧抖动不触发时间轴操作。 */
        private const val LAT_WIN = 6

        @JvmStatic
        fun fmtSpeed(s: Float): String = String.format(Locale.US, "%.2f", s)

        private fun backlogLocked(q: SampleQueue): Int = try {
            q.writeIndex - q.readIndex
        } catch (e: Throwable) {
            0
        }

    /** 是否 IDR（nal_unit_type = 5），同 [AvcStream.isIdr]。 */
        @JvmStatic
        fun isIdr(au: ByteArray?): Boolean = AvcStream.isIdr(au)
    }
}
