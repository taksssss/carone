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
        AppLog.i(
            "M3", "Decoder options: LOW_LATENCY=" + (if (lowLatency) 1 else -1) +
                " PRIORITY=0 wakeup=" + (PROGRESS_US / 1000) + "ms"
        )
        return fmt
    }

    /** 主循环的回访节奏。渲染器报得越勤，「有帧该上屏」被发现得越早。 */
    override fun getDurationToProgressUs(
        positionUs: Long, elapsedRealtimeUs: Long, isRealtimeUs: Boolean
    ): Long = PROGRESS_US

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
        /** 主循环唤醒间隔（us）：默认 `DEFAULT_DURATION_TO_PROGRESS_US` 是 10000。 */
        const val PROGRESS_US = 5_000L
    }
}
