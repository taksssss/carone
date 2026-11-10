package com.taksss.carlinkmonitor

import android.content.Context
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * media3 默认视频渲染器的「车联版」—— 补上它没设、而本地解码器设了的那几个参数。
 *
 * **为什么需要这个类**：1.9 之后时间轴已经对齐（[PtsClock]），可是拿它跟本地
 * 解码（[H264Decoder]）一比，手感还是慢半拍。差别不在算法，在 **MediaFormat**：
 *
 * ```
 * 本地解码：KEY_LOW_LATENCY=1 + KEY_PRIORITY=0   → c2 解码器走低延迟通路
 * media3  ：什么都不设                              → 解码器按默认「攒够再出」
 * ```
 *
 * `KEY_LOW_LATENCY` 是 API 30 才有的（`MediaFormat#KEY_LOW_LATENCY`），
 * Qualcomm 的 c2 实现读到它会把输出缓冲深度压到最小、不等整帧队列排满 —— 在手机上体感
 * 通常就是三五十毫秒。media3 不会主动设，因为它要兼顾点播的吞吐；车联要的恰恰相反。
 *
 * 顺带把主循环的唤醒间隔从默认 10ms 收到 5ms：`MediaCodecVideoRenderer`
 * 每次 `doSomeWork` 才检查一次「有没有帧该上屏」，10ms 的粒度叠在 30fps 的
 * 33ms 节拍上，平均会白等半格。
 *
 * **这两个参数都放在 try 里**：个别 ColorOS 版本的 codec 见到不认识的 key 会在
 * `configure()` 里抛 `IllegalArgumentException`。低延迟是锦上添花，
 * 出画面才是底线 —— 设不上就退回默认，不能在 configure 阶段把整条通路打死。
 */
internal class LowLatencyVideoRenderer(
    context: Context,
    selector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFrames: Int
) : MediaCodecVideoRenderer(
    context, selector, /* allowedJoiningTimeMs= */ 0L, enableDecoderFallback,
    eventHandler, eventListener, maxDroppedFrames
) {

    /**
     * 真正把低延迟参数塞给解码器的地方。
     *
     * `super` 返回的 MediaFormat 里已经放好了 mime/宽高/csd/frame-rate 等必需项，
     * 我们只在末尾追加，绝不重建 —— 少一个 csd 就是「解码器建起来但一帧都出不来」。
     */
    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxValues: CodecMaxValues,
        assumedMinimumCodecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean,
        tunnelingAudioSessionId: Int
    ): MediaFormat {
        val fmt = super.getMediaFormat(
            format, codecMimeType, codecMaxValues,
            assumedMinimumCodecOperatingRate, deviceNeedsNoPostProcessWorkaround,
            tunnelingAudioSessionId
        )
        var lowLatency = false
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                lowLatency = true
            }
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)   // 0 = 实时，别让 c2 降频排队
        } catch (e: Throwable) {
            AppLog.w("M3", "Decoder rejected the low-latency keys (falling back to defaults, only slower): $e")
        }
        // 主循环节奏跟着**这条流真实的帧率**走（见 [PROGRESS_LOW_FPS_US]）：
        // 30 帧档没必要按 60 帧的密度空转，60 帧档也不能按 30 帧的节奏采样。
        progressUs = if (format.frameRate > HIGH_FPS) PROGRESS_HIGH_FPS_US else PROGRESS_LOW_FPS_US
        AppLog.i(
            "M3", "Decoder options: LOW_LATENCY=" + (if (lowLatency) 1 else -1) +
                " PRIORITY=0 wakeup=" + (progressUs / 1000) + "ms" +
                " (stream " + format.frameRate + "fps)"
        )
        return fmt
    }

    /**
     * 主循环的回访节奏。
     *
     * 渲染器报得越勤，「有帧该上屏」被发现得越早 —— 但也越费电。这个值在
     * [getMediaFormat] 里按帧率定好（一帧探三次），默认用省电的那一档。
     */
    private var progressUs = PROGRESS_LOW_FPS_US

    override fun getDurationToProgressUs(
        positionUs: Long, elapsedRealtimeUs: Long, isRealtimeUs: Boolean
    ): Long = progressUs

    /**
     * 只放一个视频渲染器入列，不再让工厂去建默认的那个。
     *
     * 默认实现会把 `MediaCodecVideoRenderer` 按扩展模式逐个 add，还可能在后面挂
     * 软解兜底。这里硬解由 [M3Decoder.HW_FIRST] 排序保证，软解兜底交给整个 media3
     * 引擎的降级（`fallbackToLocal`）—— 比在同一帧里悄悄换软解更好排查。
     */
    class Factory(ctx: Context) : DefaultRenderersFactory(ctx) {

        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedJoiningTimeMs: Long,
            out: ArrayList<Renderer>
        ) {
            out.add(
                LowLatencyVideoRenderer(
                    context, mediaCodecSelector,
                    enableDecoderFallback, eventHandler, eventListener,
                    /* maxDroppedFrames= */ 0
                )
            )
        }
    }

    private companion object {
        /**
         * 主循环唤醒间隔（us）—— **按帧率分两档**，不再一律 5ms。
         *
         * `MediaCodecVideoRenderer` 每 `getDurationToProgressUs()` 才回访一次「有没有帧该
         * 上屏」，这个间隔是**空转**：没帧该出也照样把播放线程叫醒。原来写死 5000（200Hz），
         * 而 30 帧档一帧 33ms —— 相当于每帧白白空转 6 次，播放线程的 CPU 时间与唤醒次数
         * 都翻了几倍，车机上就是「什么都没干，机器一直温温的」。
         *
         * 现在的口径是「一帧探三次」：30 帧 → 10ms（默认值，省一半唤醒）、
         * 60 帧 → 5ms（跟原来一样，高帧率本来就需要更密的采样）。最坏只多等 5ms 上屏，
         * 人眼分不出来。
         */
        const val PROGRESS_LOW_FPS_US = 10_000L

        const val PROGRESS_HIGH_FPS_US = 5_000L

        /** 高于这个帧率才用 5ms 的节奏。Car+ 的三档是 20/30/60，分界放 50 不会误伤。 */
        const val HIGH_FPS = 50f
    }
}
