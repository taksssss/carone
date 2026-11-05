package com.taksss.carlinkmonitor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 用「播放速度」追赶实时 —— 延迟补偿里唯一不会丢帧的办法。
 *
 * **为什么不能直接改 PTS**：把 PTS 往回砍确实能让渲染器立刻出画，但渲染器判「过期」
 * 的判据是 `earlyUs < -30ms`（`MediaCodecVideoRenderer#shouldDropOutputBuffer`
 * 的字节码里就是 `-30000`）—— 砍过头的那几帧会被 `skipOutputBuffer` 整批丢掉。
 * 直播里丢帧比慢半拍难受得多：画面会出现明显的「跳一下」。
 *
 * **为什么速度可以**：[androidx.media3.common.PlaybackParameters] 的 speed 改变的是
 * 媒体时钟的走速。position 走快 20%，队列就被抽干得快 20%，而 PTS 间距一点没动 ——
 * 于是「积压的那 300ms」在一秒半内被吃掉，全程每一帧都按时上屏，没有一帧被丢。
 * 代价只是画面短暂快 5%~30%，在 30fps 的车机画面上几乎看不出来。
 *
 * 输入是「实测延迟比物理下限高多少」（`overMs`）。物理下限是这台机器解码 + 合成的
 * 固有开销，追不掉也不该追；只有超出它的那部分才是「时间轴偏了」。三段式：
 *
 * ```
 * over ≤ 25ms             → 1.00x（追上就松油门）
 * 25ms < over ≤ 60ms      → 保持（滞回，别让速度来回跳，每次变化都要动 codec 参数）
 * over > 60ms             → 1.05x ~ 2.00x（0.7 秒内追完一截大的）
 * ```
 *
 * **为什么上限取 2.0x**：只在 1.2x 以内慢慢追的话，追上三百毫秒的起播积压要一秒半，
 * 观感就是「m3 永远比本地慢」。而 2.0x 只在**积压超过 0.7 秒**
 * 时才会出现，持续时间不到半秒；30fps 的车联画面里，这段时间是「轻微快一点」，
 * 换来的是延迟立刻回到几十毫秒。宁可短暂快放，也不要一直慢半拍。
 *
 * 纯逻辑、无 Android 依赖，PC 自测盖（见 [SelfTest] 第 [12] 组）。
 */
internal class SpeedTrim {

    /** 落回这个范围内就恢复正常速度。 */
    private var speed = 1f
    private var trims = 0L

    /**
     * 按实测的「超出物理下限的量」给出播放速度。
     *
     * @param overMs 实测延迟 − 物理下限（ms）；负数表示比下限还快，无需补偿
     * @return 当前应当使用的速度；跟上次一样就返回旧值（调用方据此避免重复下发）
     */
    fun update(overMs: Long): Float {
        val want: Float = if (overMs <= STOP_MS) {
            1f
        } else if (overMs <= DEADBAND_MS) {
            speed                     // 滞回：不上不下的时候别动
        } else {
            val add = min(MAX_SPEED - 1f, overMs.toFloat() / CATCH_UP_MS)
            1f + max(MIN_ADD, add)
        }
        if (abs(want - speed) < MIN_CHANGE) {
            return speed
        }
        if (want > 1.001f && speed <= 1.001f) {
            trims++
        }
        speed = want
        return speed
    }

    fun speed(): Float = speed

    /** 是否正在追赶（HUD 用）。 */
    fun trimming(): Boolean = speed > 1.001f

    /** 开始追过几次（诊断用：一直涨说明追不上，得看是不是物理下限估低了）。 */
    fun trims(): Long = trims

    companion object {
        /** 落回这个范围内就恢复正常速度。 */
        const val STOP_MS = 25L

        /** 超出这么多才算「真的偏了」，否则只是抖动。 */
        const val DEADBAND_MS = 60L

        /** 最快开到 2.0x：只在积压很大时短暂出现，眼睛来不及察觉。 */
        const val MAX_SPEED = 2.00f

        /** 慢于这个的加速没有意义（不到 5% 追起来要十几秒）。 */
        const val MIN_ADD = 0.05f

        /** 速度变化小于这个就不下发 —— 每次下发都要动 codec 的 operating rate。 */
        const val MIN_CHANGE = 0.03f

        /** 期望在这些毫秒内把当前超出的那截追完（闭环里是个时间常数，不是硬时限）。 */
        const val CATCH_UP_MS = 700L
    }
}
