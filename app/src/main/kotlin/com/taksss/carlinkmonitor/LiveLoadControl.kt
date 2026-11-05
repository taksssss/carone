package com.taksss.carlinkmonitor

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
 * 给「socket 直推的直播流」用的 `LoadControl` —— 不攒缓冲，来一帧播一帧。
 *
 * media3 默认的 [DefaultLoadControl] 是给点播设计的：`bufferForPlaybackMs = 2500`，
 * 起播前必须先攒满 2.5 秒。对本地文件无所谓，对投屏就是「手指划过去，两秒半后车机才动」，
 * 而且这份积压会永久留在那里 —— 播放位置按 PTS 走、PTS 按帧到达时刻走，攒多少就晚多少。
 *
 * 三个值决定延迟：
 * - `startBufferUs`：起播门槛。点播 2500ms，这里 **0** —— 队列里有第一帧就起播。
 * - `maxBufferUs`：内存里最多压多久的帧。点播 50s，这里 **300ms**。
 * - `getBackBufferDurationUs()`：固定 0，让 ExoPlayer 每次脏检查都把「PTS 已早于
 *   播放位置」的未读样本丢掉（`MediaPeriod.discardBuffer`）—— 这是不自己动队列
 *   就能追上实时的唯一通路。
 *
 * 之所以**继承** DefaultLoadControl 而不是 implements LoadControl：那个接口的
 * default 实现不是兜底而是陷阱，未覆盖的方法一律 `throw IllegalStateException
 * ("xxx not implemented")`，而 ExoPlayer 内部调用哪几条重载取决于 media3 版本：
 *
 * ```
 * 1.5.1   IllegalStateException: getBackBufferDurationUs not implemented（播放器建不起来）
 * 1.11.1  IllegalStateException: onTracksSelected not implemented
 *         at ExoPlayerImplInternal.updateLoadControlTrackSelection（一出画就崩）
 * ```
 *
 * `onTracksSelected` 有 4 个重载，且要到 period prepared、选完轨才被调用 ——
 * 前面全绿、出画即崩，逐个实现永远猜不完。所以这里只覆写四个决定延迟的取值方法，
 * 生命周期钩子与内存池全部沿用官方实现，media3 之后再加重载也无需改动。
 *
 * @param maxBufferMs   队列里最多压多少毫秒的帧（建议 200~400）
 * @param startBufferMs 起播门槛，0 = 有数据就播
 */
class LiveLoadControl(maxBufferMs: Int, startBufferMs: Int) : DefaultLoadControl(
    // 这里只能直接调父类构造器 —— super(...) 必须是一次构造器调用，
    // 没法把一个已经 build 好的 DefaultLoadControl 塞进去（那样是包装不是继承）。
    // 所以用官方的 protected 14 参版本，参数含义见 DefaultLoadControl 字段顺序。
    //
    // 这些数字在我们覆写了 shouldStartPlayback / shouldContinueLoading 之后
    // 其实读不到了，但仍然填成自洽的值：一是父类构造器会校验
    // （minBuffer >= bufferForPlayback、maxBuffer >= minBuffer），
    // 二是万一哪天某个覆写被删掉，行为也该是我们想要的，而不是点播的 2500ms。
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

    // ---------------------------------------------------------------- 什么时候开播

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

    // ---------------------------------------------------------------- 要不要继续读

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        parameters.bufferedDurationUs < maxBufferUs

    override fun shouldContinueLoading(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        playbackSpeed: Float
    ): Boolean =
        // 数据是外部 socket 推进来的，ExoPlayer 自己没什么可加载的；
        // 这里只回答「还想不想要更多」—— 压够 maxBufferMs 就说不要了。
        bufferedDurationUs < maxBufferUs

    // ---------------------------------------------------------------- 回溯缓冲
    // 官方实现返回的是 Builder.setBackBuffer(0, false) 配的值，这里显式写死 0：
    // 直播没有回看，留着未读的过期样本只会让队列越堆越长、延迟越来越高。

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = 0

    override fun getBackBufferDurationUs(): Long = 0

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = false

    override fun retainBackBufferFromKeyframe(): Boolean = false

    // ---------------------------------------------------------------- 旧签名的空钩子
    //
    // 下面是接口里的**无参或旧签名版本**，media3 1.11 的 ExoPlayer 内部**不会**调用
    // （它只走带 PlayerId / Parameters 的那几条，父类 DefaultLoadControl 已经实现好了）。
    // 留在这里的唯一理由是：它们的 default 实现也是
    // `throw new IllegalStateException("xxx not implemented")`，
    // 只要有一个还解析到接口上，「这条路一定安全」就不成立 —— 而被第三方包装、
    // 或者未来某个版本改回调用旧签名，都是有过先例的事。
    // 现在这个类里**没有任何一个方法**落在会抛异常的 default 上，自测 [10] 就是钉这个的。

    override fun onPrepared() {
        // 状态维护在 onPrepared(PlayerId) 里，由父类完成。
    }

    override fun onStopped() {
        // 同上。
    }

    override fun onReleased() {
        // 同上：MediaPeriod 的释放和分配器回收在 onReleased(PlayerId) 那条路径上。
    }

    override fun onTracksSelected(
        renderers: Array<Renderer>,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) {
        // 这三个旧签名重载只做转发/空实现；真正记账的是父类的
        // onTracksSelected(Parameters, …)，它会在 period 就绪、选轨完成时被调用。
    }

    override fun onTracksSelected(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        renderers: Array<Renderer>,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) {
        // 同上。
    }

    override fun onTracksSelected(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        renderers: Array<Renderer>,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) {
        // 同上。
    }
}
