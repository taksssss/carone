package com.taksss.carlinkmonitor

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
 * media3（ExoPlayer）硬解引擎 —— 与 [H264Decoder] 同级，二选一。
 *
 * 用法上它比手写 MediaCodec 简单：只要把 AU 推给 [M3VideoSource]，
 * 后面的解码、渲染、掉帧、解码器异常恢复都由 ExoPlayer 管。
 *
 * **为什么要自定义 [MediaCodecSelector]**：media3 默认的
 * `MediaCodecSelector.DEFAULT` 已经把硬件排前面，但它仍会把
 * `OMX.google.h264.decoder`（纯软解）留在候选里兜底 —— 一旦某种 Format 让硬解
 * 「看起来不支持」，它会悄悄退到软解，用户只看到「发热 + 掉帧」而不知道为什么。
 * 这里把硬件挑出来放最前、软件压到最后，并在 `onVideoDecoderInitialized` 里
 * 把真正选中的解码器名字打进日志 —— 一眼就能看出是硬解还是软解。
 */
class M3Decoder(ctx: Context, private val listener: Listener?) {

    interface Listener {
        fun onFirstFrame()

        fun onError(why: String)

        /**
         * 解码器报出来的真实画面尺寸。
         *
         * 为什么需要它：SPS 只在**每条码流的开头**带参数集，之后每个 IDR 都是裸的
         * type 5。所以「切后台回来 / 重连」之后，上层那个「从 SPS 里读尺寸」的通道
         * 可能要等到下一次会话才有值 —— 而 ExoPlayer 这边**已经开始出画了**。
         * 结果就是日志里「画面已经在渲染」和「Video size unknown」同时存在，
         * 触摸因此被一直挡着。把它回传上去，尺寸就不再依赖 SPS 什么时候再来。
         */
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

    /**
     * 本次会话 start() 的时刻（毫秒）。外面用它区分「新起的 ExoPlayer」和「上一次的那个」。
     *
     * 为什么要这个：判断「3 秒没出画就退回本地」时，计时器和计数都属于上一次会话。
     * 日志里 `02:04:29.759 解码引擎 → media3` 之后 205ms 就出现
     * `02:04:29.964 media3 失败，自动退回本地（推入 2，出画 0）` —— 计时起点
     * 还停在两次切换之前的 02:04:12，一进判断就直接超时。用户看到的就是「切到 M3
     * 立刻被弹回本地」。
     */
    @Volatile
    private var startedAt = 0L

    @Volatile
    private var lastError: String? = null

    /**
     * 上一次拿到的 Format（尺寸 + SPS/PPS），**必须记在引擎上而不是 source 上**。
     *
     * 黑屏就是这条：`start()` 里 `source = new M3VideoSource()` 一换，
     * 之前调过的 `setVideoFormat()` 全落在那只被扔掉的对象上。于是新 source 的
     * `format` 一直是 null → `queueFormatted` 永远不打开 → 所有帧被挡在 staging
     * （日志里一帧都没有「入队失败」，只是一片安静）→ 屏幕全黑。
     *
     * 触发条件正好是「切个引擎」「切出去再回来」这两种 Surface 重建的场景。
     */
    private var fmtW = 0
    private var fmtH = 0
    private var fmtSps: ByteArray? = null
    private var fmtPps: ByteArray? = null

    /**
     * 协商出来的编码帧率（`0x10008` 的 field 3）。
     *
     * 只用来填 [Format.frameRate]：渲染器靠它决定主循环的回访节奏，
     * 填 30 而实际跑 60 会让 60 帧档也按 30 的节奏采样（见 LowLatencyVideoRenderer）。
     */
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

    /**
     * 时间轴上的积压（ms）：队列里压了多少毫秒的帧。
     *
     * 1.9 之前这里叫「端到端滞后」，其实它只反映我们自己的队列 —— 真实延迟看
     * [latencyMs]。它一直涨说明解码跟不上在攒帧；它很小而 `latencyMs`
     * 很大，问题就在编码端或网络（我们这边没得修）。
     */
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

    /**
     * 建播放器并挂到 SurfaceView 上。**必须在有 Looper 的线程（主线程）调用。**
     */
    fun start(view: SurfaceView) {
        stop()
        startedAt = System.currentTimeMillis()
        try {
            val src = M3VideoSource()
            source = src
            // 工厂换成自己的：默认 RenderersFactory 建出来的视频渲染器既不设
            // KEY_LOW_LATENCY，主循环也是 10ms 才回访一次 —— 那是给点播省电用的，
            // 车联要的是「帧到了就上屏」。见 LowLatencyVideoRenderer。
            val rf = LowLatencyVideoRenderer.Factory(ctx)
            rf.setEnableDecoderFallback(true).setMediaCodecSelector(HW_FIRST)
            // 缓冲策略：起播不等（0ms），队列上限 300ms。
            // ExoPlayer 默认是「攒 2500ms 才开播、最多压 50s」—— 那是点播的参数，
            // 用在车联上就是「手划过去两秒半，车机才动」。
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
            // 这一行是「切引擎 / 切后台回来黑屏」的修复：新 source 必须当场拿到 Format。
            // 以前靠调用方在 start() 之前调 setVideoFormat，可那时 source 还是上一只对象
            // （甚至已被 stop() 置空），格式根本没传下来。
            applySavedFormat()
            // 每帧上屏前 media3 会报一次「这个 PTS 要出画了」。PTS 是我们自己发的，
            // 凭它回查这帧的到达时刻，就能量出真实的「socket → 屏幕」延迟 ——
            // 这是唯一能区分「我们的队列在攒帧」和「编码端/网络本来就慢」的口子。
            p.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
                source?.onFrameAboutToBeRendered(presentationTimeUs)
            }
            // 延迟补偿的落点：实测延迟高出物理下限时，让播放器稍快一点把积压吃掉。
            // 这事只能由播放速度来做 —— 改 PTS 会把帧变成「过期帧」被整批丢掉。
            //
            // 线程很关键：这个回调跑在 ExoPlayer 的播放线程上（onFrameAboutToBeRendered），
            // 而 Player 只允许在创建它的线程（主线程）上访问。日志里满屏都是
            //   W/M3: 设置播放速度 1.24 失败：Player is accessed on the wrong thread.
            //   Current thread: 'ExoPlayer:Playback'  Expected thread: 'main'
            // 也就是说调速一次都没生效过 —— m3 一直比本地慢的那几十毫秒，根子在这儿。
            // 现在投到 player 的 application looper 上执行，并合并连发（每帧都可能变）。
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

    /**
     * 新会话复位：上一轮记着的 Format（SPS/PPS）属于旧的码流，不能带给新一轮的 source。
     *
     * 和 [H264Decoder.resetSession] 是同一件事的两种引擎版本 ——
     * 断开再连时必须两边都清，否则新一轮会用旧参数集描述新码流。
     */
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
        /** 硬件优先的选码器（media3 的 MediaCodecSelector 就是一个三参数函数式接口）。 */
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

        /** 需要主线程 Handler 时给调用方用（ExoPlayer 的所有调用都必须在它的 Looper 上）。 */
        @JvmStatic
        fun mainHandler(): Handler = Handler(Looper.getMainLooper())
    }
}
