package io.github.taksssss.carone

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
 * media3 视频渲染器：在 MediaFormat 上补 KEY_LOW_LATENCY=1（API 30+）与 KEY_PRIORITY=0，
 * 降低 c2 解码延迟；设置失败则退回默认，不影响出画。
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

    /** 在 super 返回的 MediaFormat 末尾追加低延迟参数，绝不重建（会丢 csd）。 */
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
        // 主循环节奏按这条流的真实帧率调整。
        progressUs = if (format.frameRate > HIGH_FPS) PROGRESS_HIGH_FPS_US else PROGRESS_LOW_FPS_US
        AppLog.i(
            "M3", "Decoder options: LOW_LATENCY=" + (if (lowLatency) 1 else -1) +
                " PRIORITY=0 wakeup=" + (progressUs / 1000) + "ms" +
                " (stream " + format.frameRate + "fps)"
        )
        return fmt
    }

    /** 主循环回访间隔（us），在 [getMediaFormat] 里按帧率定；默认省电档。 */
    private var progressUs = PROGRESS_LOW_FPS_US

    override fun getDurationToProgressUs(
        positionUs: Long, elapsedRealtimeUs: Long, isRealtimeUs: Boolean
    ): Long = progressUs

    /** 只入列一个本渲染器，硬解排序与软解降级交给引擎。 */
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
         * 主循环唤醒间隔（us），按帧率分两档：30 帧 10ms、60 帧 5ms（一帧探三次）。
         */
        const val PROGRESS_LOW_FPS_US = 10_000L

        const val PROGRESS_HIGH_FPS_US = 5_000L

        /** 高于这个帧率才用 5ms 的节奏。Car+ 的三档是 20/30/60，分界放 50 不会误伤。 */
        const val HIGH_FPS = 50f
    }
}
