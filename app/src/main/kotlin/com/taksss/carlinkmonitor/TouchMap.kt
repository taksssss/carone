package com.taksss.carlinkmonitor

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 触摸坐标换算：屏幕像素 → CarLife 视频像素。纯逻辑，可单测。
 *
 * 两个容易搞错的点：
 * 1. CarLife 的 `f6.a(action, x, y)` 校验的是 `0 <= x < width`、`0 <= y < height`，
 *    用的是**视频像素**（不是 0..1 归一化，也不是 0..8191）；
 * 2. 画面层可能不是整屏（留黑边时更小），所以必须按「画面层」的实时矩形换算，
 *    拿整个屏幕换算会在黑边上整体偏移。
 *
 * 适配方式只有两种，而两种都只需要同一份换算公式 —— 换算永远是「按画面层矩形线性映射」：
 * ```
 * 适应  等比内接，画面完整，比例不一致时留黑边（层比屏幕小）
 * 拉伸  直接把画面拉成屏幕大小，比例不一致时画面变形（层 = 屏幕）
 * ```
 */
object TouchMap {

    /** 适应：等比内接。 */
    const val MODE_FIT = 0

    /** 拉伸：铺满全屏（不保持比例）。 */
    const val MODE_STRETCH = 1

    /**
     * 画面层该多大。
     *
     * @param mode [MODE_FIT] 等比内接；[MODE_STRETCH] 直接等于父容器
     */
    @JvmStatic
    fun layerSize(parentW: Int, parentH: Int, videoW: Int, videoH: Int, mode: Int): IntArray {
        if (parentW <= 0 || parentH <= 0) {
            return intArrayOf(1, 1)
        }
        // 拉伸根本不需要知道视频尺寸：横竖各拉各的
        if (mode == MODE_STRETCH || videoW <= 0 || videoH <= 0) {
            return intArrayOf(parentW, parentH)
        }
        val s = min(parentW.toDouble() / videoW, parentH.toDouble() / videoH)
        return intArrayOf((videoW * s).roundToInt(), (videoH * s).roundToInt())
    }

    /**
     * 视图坐标 → 视频坐标（越界按边钳住）。
     *
     * @param vx,vy      触点（父容器坐标系）
     * @param left,top   画面层的左上角（父容器坐标系，填充模式下可能是负值）
     */
    @JvmStatic
    fun toVideo(
        vx: Float, vy: Float, left: Int, top: Int,
        layerW: Int, layerH: Int, videoW: Int, videoH: Int
    ): IntArray {
        val maxX = (videoW - 1).coerceAtLeast(0)
        val maxY = (videoH - 1).coerceAtLeast(0)
        if (layerW <= 0 || layerH <= 0) {
            return intArrayOf(0, 0)
        }
        val x = ((vx - left) * videoW.toDouble() / layerW).roundToInt()
        val y = ((vy - top) * videoH.toDouble() / layerH).roundToInt()
        return intArrayOf(clamp(x, 0, maxX), clamp(y, 0, maxY))
    }

    /** 触点是否落在画面内（落在黑边上就不该发 DOWN，否则车机侧会收到莫名其妙的点击）。 */
    @JvmStatic
    fun inside(vx: Float, vy: Float, left: Int, top: Int, w: Int, h: Int): Boolean =
        vx >= left && vx < left + w && vy >= top && vy < top + h

    @JvmStatic
    fun clamp(v: Int, lo: Int, hi: Int): Int = if (v < lo) lo else if (v > hi) hi else v
}
