package io.github.taksssss.carone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import kotlin.math.max

/**
 * media3（ExoPlayer）硬解引擎 —— 与 [H264Decoder] 同级，二选一；AU 推给 [M3VideoSource]，其余由 ExoPlayer 管。
 * 自定义 MediaCodecSelector 把硬解排前、软解压后，并在初始化日志里打出实际解码器名。
 */
class M3Decoder(ctx: Context, private val listener: Listener?) {

    interface Listener {
        fun onFirstFrame()

        fun onError(why: String)

        /** 解码器报出的真实尺寸：SPS 只在码流开头带，重连/切后台后不能等它再读尺寸。 */
        fun onVideoSize(w: Int, h: Int)
    }

    private val ctx: Context = ctx.applicationContext

    private var player: ExoPlayer? = null
    private var source: M3VideoSource? = null

    /** 播放速度的「投递合并」：播放线程每帧都可能改一次，只有最新值有意义。 */
    private val speedLock = Any()
    private var pendingSpeed = 1f
    private var speedQueued = false
    private var decoderName: String? = "未创建"

    @Volatile
    private var firstFrame = false

    /** 本次 start() 的毫秒时刻；区分新旧会话，避免用旧起点误判 3 秒超时。 */
    @Volatile
    private var startedAt = 0L

    @Volatile
    private var lastError: String? = null

    /** 上一次的 Format（尺寸 + SPS/PPS）：记在引擎上，换 source 后重新灌回，否则黑屏。 */
    private var fmtW = 0
    private var fmtH = 0
    private var fmtSps: ByteArray? = null
    private var fmtPps: ByteArray? = null

    /** 协商帧率（`0x10008` field 3），填 [Format.frameRate] 决定渲染回访节奏。 */
    private var fmtFps = 0

    fun isRunning(): Boolean = player != null

    /** 本次 start() 的时刻（毫秒）；0 表示还没起过。见 [startedAt]。 */
    fun startedAt(): Long = startedAt

    fun decoderName(): String? = decoderName

    fun lastError(): String? = lastError

    fun positionMs(): Long {
        val p = player ?: return 0
        return try {
            max(0L, p.currentPosition)
        } catch (e: Throwable) {
            0
        }
    }

    /** 已成功塞进 SampleQueue 的帧数（HUD 用：0 就说明解码器根本没收到输入）。 */
    fun pushed(): Long = source?.pushed() ?: 0

    /** 队列里还没被解码器取走的帧数。 */
    fun backlog(): Int = source?.backlog() ?: 0

    fun dropped(): Long = source?.dropped() ?: 0

    /** 正关着闸等关键帧（丢了参考链之后）。 */
    fun awaitingKey(): Boolean = source?.awaitingKey() ?: false

    /** 已经画到屏幕上的帧数（HUD 的 fps 用它；[pushed] 是「进了队列」，会掺假）。 */
    fun rendered(): Long = source?.rendered() ?: 0

    /** 真实端到端延迟：一帧从 socket 收到到画到屏幕上，单位 ms。 */
    fun latencyMs(): Long = source?.latencyMs() ?: 0

    /** 累计从时间轴上抹掉的「静止空白」（ms）：不抹就会变成永久延迟。 */
    fun cutMs(): Long = source?.cutMs() ?: 0

    /** 当前播放速度：1.00 = 正常；>1 表示正在追积压（不丢帧的延迟补偿）。 */
    fun speed(): Float = source?.speed() ?: 1f

    /** 是否正在追赶积压。 */
    fun trimming(): Boolean = source?.trimming() ?: false

    /** 追上过几次（一直在涨说明追不上：物理下限估高了）。 */
    fun trims(): Long = source?.trims() ?: 0

    /** 本端队列积压（ms）；真实延迟看 [latencyMs]。 */
    fun lagMs(): Long = source?.lagMs() ?: 0

    /** 播放状态：idle/buffering/ready/ended（HUD 用）。 */
    fun stateText(): String {
        val p = player ?: return "未启动"
        return try {
            when (p.playbackState) {
                Player.STATE_IDLE -> "idle"
                Player.STATE_BUFFERING -> "缓冲"
                Player.STATE_READY -> if (firstFrame) "播放中" else "就绪(等首帧)"
                Player.STATE_ENDED -> "结束"
                else -> "?"
            }
        } catch (e: Throwable) {
            "异常"
        }
    }

    /** 建播放器并挂到 SurfaceView；必须在有 Looper 的线程（主线程）调用。 */
    fun start(view: SurfaceView) {
        stop()
        startedAt = System.currentTimeMillis()
        try {
            val src = M3VideoSource()
            source = src
            // 自定义低延迟渲染器：帧到了就上屏（默认 10ms 回访是点播参数）。
            val rf = LowLatencyVideoRenderer.Factory(ctx)
            rf.setEnableDecoderFallback(true).setMediaCodecSelector(HW_FIRST)
            // 缓冲策略：起播不等（0ms），队列上限 300ms（点播默认 2500ms/50s 太迟钝）。
            val p = ExoPlayer.Builder(ctx)
                .setRenderersFactory(rf)
                .setLoadControl(LiveLoadControl(300, 0))
                .build()
            player = p
            AppLog.i("M3", "Buffer policy: start at 0ms / cap 300ms (VOD defaults are 2500ms / 50s)")
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    lastError = error.errorCodeName
                    AppLog.e(
                        "M3", "Player error " + error.errorCodeName + ": " + error.message, error
                    )
                    listener?.onError("media3 error " + error.errorCodeName)
                }

                override fun onVideoSizeChanged(size: VideoSize) {
                    AppLog.i(
                        "M3", "Rendered size " + size.width + "x" + size.height +
                            " (pixel ratio " + size.pixelWidthHeightRatio + ")"
                    )
                    if (size.width > 0 && size.height > 0) {
                        listener?.onVideoSize(size.width, size.height)
                    }
                }
            })
            p.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime, name: String,
                    initializedTimestampMs: Long, initializationDurationMs: Long
                ) {
                    decoderName = name
                    AppLog.i(
                        "M3", "★ media3 selected decoder: $name" +
                            " (init " + initializationDurationMs + "ms)"
                    )
                }

                override fun onRenderedFirstFrame(
                    eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long
                ) {
                    if (!firstFrame) {
                        firstFrame = true
                        AppLog.i("M3", "★ media3 rendered the first frame")
                        listener?.onFirstFrame()
                    }
                }

                override fun onVideoInputFormatChanged(
                    eventTime: AnalyticsListener.EventTime, format: Format,
                    evaluation: DecoderReuseEvaluation?
                ) {
                    AppLog.i(
                        "M3", "Input format " + format.width + "x" + format.height +
                            " " + format.sampleMimeType
                    )
                }
            })
            p.setVideoSurfaceView(view)
            p.setMediaSource(src)
            // 新 source 必须当场灌入已存 Format，否则切引擎/切回前台会黑屏。
            applySavedFormat()
            // 用 PTS 回查帧到达时刻，测真实 socket→屏幕延迟。
            p.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
                source?.onFrameAboutToBeRendered(presentationTimeUs)
            }
            // 延迟补偿靠播放速度（改 PTS 会让帧过期被丢）。
            // 回调在播放线程，Player 只能在创建线程访问：投到 application looper 并合并连发。
            val speedHandler = Handler(p.applicationLooper)
            src.setSpeedSink { speed ->
                if (player != null) {
                    val shouldPost = synchronized(speedLock) {
                        pendingSpeed = speed
                        if (speedQueued) {
                            false                       // 已经有一个在排队，它取走的会是最新值
                        } else {
                            speedQueued = true
                            true
                        }
                    }
                    if (shouldPost) {
                        speedHandler.post {
                            val s: Float
                            synchronized(speedLock) {
                                speedQueued = false
                                s = pendingSpeed
                            }
                            player?.let { q ->
                                try {
                                    q.playbackParameters = PlaybackParameters(s)
                                } catch (e: Throwable) {
                                    AppLog.w("M3", "Failed to set playback speed $s: $e")
                                }
                            }
                        }
                    }
                }
            }
            p.playWhenReady = true
            p.prepare()
            firstFrame = false
            AppLog.i("M3", "ExoPlayer created, waiting for SPS to fix the format")
        } catch (e: Throwable) {
            AppLog.e("M3", "Could not create ExoPlayer", e)
            lastError = e.javaClass.simpleName
            stop()
            listener?.onError("cannot create ExoPlayer: " + e.javaClass.simpleName)
        }
    }

    /** 新会话复位：清掉属于旧码流的 Format（SPS/PPS），与 [H264Decoder.resetSession] 同理。 */
    fun resetSession() {
        stop()
        synchronized(this) {
            fmtW = 0
            fmtH = 0
            fmtSps = null
            fmtPps = null
            fmtFps = 0
        }
        firstFrame = false
        decoderName = null
        lastError = null
    }

    /** SPS 解出来的真实尺寸 + 参数集，交给 media3 建 Format。 */
    fun setVideoFormat(w: Int, h: Int, sps: ByteArray?, pps: ByteArray?, fps: Int = 0) {
        val fpsNow: Int
        synchronized(this) {
            if (fps > 0) {
                fmtFps = fps
            }
            if (w > 0 && h > 0) {
                fmtW = w
                fmtH = h
            }
            if (sps != null && sps.isNotEmpty()) {
                fmtSps = sps
            }
            if (pps != null && pps.isNotEmpty()) {
                fmtPps = pps
            }
            // 锁里取一次：调用方可能是 VIDEO 读线程，而格式也可能被别的线程设过
            fpsNow = fmtFps
        }
        source?.setVideoFormat(w, h, sps, pps, fpsNow)
    }

    /** 把这台引擎记着的 Format 交给当前 source（新建 source 之后必须立刻做）。 */
    private fun applySavedFormat() {
        val w: Int
        val h: Int
        val sps: ByteArray?
        val pps: ByteArray?
        val fps: Int
        synchronized(this) {
            w = fmtW
            h = fmtH
            sps = fmtSps
            pps = fmtPps
            fps = fmtFps
        }
        val s = source ?: return
        if (w <= 0 || h <= 0) {
            AppLog.i("M3", "No SPS yet - the format is fixed once an AU with parameter sets arrives")
            return
        }
        s.setVideoFormat(w, h, sps, pps, fps)
        AppLog.i(
            "M3", "Reusing the previous Format: " + w + "x" + h +
                " (no need to wait for SPS again after an engine switch or a return to foreground)"
        )
    }

    /** 推一帧（VIDEO 读线程调用，内部线程安全）。 */
    fun feed(au: ByteArray?) {
        source?.push(au)
    }

    fun stop() {
        val p = player
        player = null
        source = null
        if (p != null) {
            try {
                p.stop()
            } catch (ignored: Throwable) {
            }
            try {
                p.release()
            } catch (ignored: Throwable) {
            }
            AppLog.i("M3", "ExoPlayer released")
        }
    }

    companion object {
        /** 硬件优先的选码器，软解压后兜底。 */
        @JvmStatic
        val HW_FIRST = MediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
            val hw = ArrayList<MediaCodecInfo>()
            val sw = ArrayList<MediaCodecInfo>()
            for (i in all) {
                if (i.hardwareAccelerated && !i.softwareOnly) {
                    hw.add(i)
                } else {
                    sw.add(i)
                }
            }
            hw.addAll(sw)
            hw
        }

        /** 主线程 Handler（ExoPlayer 调用必须在其 Looper 上）。 */
        @JvmStatic
        fun mainHandler(): Handler = Handler(Looper.getMainLooper())
    }
}
