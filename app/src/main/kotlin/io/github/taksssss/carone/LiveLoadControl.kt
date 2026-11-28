package io.github.taksssss.carone

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import kotlin.math.max

/**
 * 直播流用 LoadControl：起播门槛与最大缓冲均可配，回溯缓冲固定 0，不攒缓冲。
 * 继承 DefaultLoadControl 只覆写四个取值方法，生命周期钩子沿用官方实现。
 * @param maxBufferMs 队列里最多压多少毫秒的帧（建议 200~400）
 * @param startBufferMs 起播门槛，0 = 有数据就播
 */
class LiveLoadControl(maxBufferMs: Int, startBufferMs: Int) : DefaultLoadControl(
    // 只能调父类 14 参构造器；参数虽被覆写读不到，仍填自洽值以通过父类校验。
    DefaultAllocator(/* trimOnReset= */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    /* minBufferMs= */ startBufferMs,
    /* minBufferForLocalPlaybackMs= */ startBufferMs,
    /* maxBufferMs= */ max(maxBufferMs, startBufferMs),
    /* maxBufferForLocalPlaybackMs= */ max(maxBufferMs, startBufferMs),
    /* bufferForPlaybackMs= */ startBufferMs,
    /* bufferForPlaybackForLocalPlaybackMs= */ startBufferMs,
    /* bufferForPlaybackAfterRebufferMs= */ startBufferMs,
    /* bufferForPlaybackAfterRebufferForLocalPlaybackMs= */ startBufferMs,
    /* targetBufferBytes= */ C.LENGTH_UNSET,
    /* prioritizeTimeOverSizeThresholds= */ true,
    /* prioritizeTimeOverSizeThresholdsForLocalPlayback= */ true,
    /* backBufferDurationMs= */ 0,
    /* retainBackBufferFromKeyframe= */ false
) {

    private val maxBufferUs: Long = C.msToUs(maxBufferMs.toLong())
    private val startBufferUs: Long = C.msToUs(startBufferMs.toLong())

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        parameters.bufferedDurationUs >= startBufferUs

    override fun shouldStartPlayback(
        bufferedDurationUs: Long,
        playbackSpeed: Float,
        rebuffering: Boolean,
        targetLiveOffsetUs: Long
    ): Boolean = bufferedDurationUs >= startBufferUs

    override fun shouldStartPlayback(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
        playbackSpeed: Float,
        rebuffering: Boolean,
        targetLiveOffsetUs: Long
    ): Boolean = bufferedDurationUs >= startBufferUs

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        parameters.bufferedDurationUs < maxBufferUs

    override fun shouldContinueLoading(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        playbackSpeed: Float
    ): Boolean =
        // 数据由外部 socket 推进，这里只回答「还想不想要更多」。
        bufferedDurationUs < maxBufferUs

    // 回溯缓冲固定 0：直播无回看，留过期样本只会堆高延迟。

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = 0

    override fun getBackBufferDurationUs(): Long = 0

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = false

    override fun retainBackBufferFromKeyframe(): Boolean = false

    // 旧签名重载的 default 会抛异常，全部覆盖以防第三方包装或版本回退触发。

    override fun onPrepared() {
    }

    override fun onStopped() {
    }

    override fun onReleased() {
    }

    override fun onTracksSelected(
        renderers: Array<Renderer>,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) {
    }

    override fun onTracksSelected(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        renderers: Array<Renderer>,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) {
    }

    override fun onTracksSelected(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        renderers: Array<Renderer>,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) {
    }
}
