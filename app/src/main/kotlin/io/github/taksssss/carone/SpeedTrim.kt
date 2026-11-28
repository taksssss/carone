package io.github.taksssss.carone

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 用播放速度追赶实时：延迟补偿里唯一不丢帧的办法（纯逻辑可自测）。
 * 改 PTS 会让渲染器按 earlyUs < -30ms 判过期丢帧；调速只动媒体时钟走速，PTS 间距不变。
 * 输入 overMs = 实测延迟 − 物理下限：≤25ms 回 1.0x，25~60ms 保持（滞回），>60ms 加到 1.05~2.0x。
 */
internal class SpeedTrim {

    private var speed = 1f
    private var trims = 0L

    /**
     * 按超出物理下限的量给出播放速度。
     * @param overMs 实测延迟 − 物理下限（ms），负数表示无需补偿
     * @return 当前速度；变化太小则返回旧值，便于调用方避免重复下发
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

    fun trimming(): Boolean = speed > 1.001f

    fun trims(): Long = trims

    companion object {
        /** 落回此范围内恢复正常速度。 */
        const val STOP_MS = 25L

        /** 超过才算真偏了，否则是抖动。 */
        const val DEADBAND_MS = 60L

        /** 最快 2.0x，仅积压大时短暂出现。 */
        const val MAX_SPEED = 2.00f

        const val MIN_ADD = 0.05f

        /** 变化小于此值不下发（每次下发要动 codec operating rate）。 */
        const val MIN_CHANGE = 0.03f

        const val CATCH_UP_MS = 700L
    }
}
