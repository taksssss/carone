package io.github.taksssss.carone

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 触摸坐标换算：屏幕像素 → CarLife 视频像素（纯逻辑可单测）。
 * `f6.a(action,x,y)` 用视频像素（0..width/height），不是归一化值。
 * 按画面层矩形换算；留黑边时不能用整屏，否则整体偏移。
 */
object TouchMap {

    /** 适应：等比内接。 */
    const val MODE_FIT = 0

    /** 拉伸：铺满父容器（不保持比例）。 */
    const val MODE_STRETCH = 1

    /** 画面层尺寸：FIT 等比内接，STRETCH 直接等于父容器。 */
    @JvmStatic
    fun layerSize(parentW: Int, parentH: Int, videoW: Int, videoH: Int, mode: Int): IntArray {
        if (parentW <= 0 || parentH <= 0) {
            return intArrayOf(1, 1)
        }
        if (mode == MODE_STRETCH || videoW <= 0 || videoH <= 0) {
            return intArrayOf(parentW, parentH)
        }
        val s = min(parentW.toDouble() / videoW, parentH.toDouble() / videoH)
        return intArrayOf((videoW * s).roundToInt(), (videoH * s).roundToInt())
    }

    /**
     * 视图坐标 → 视频坐标（越界按边钳住）。
     * @param vx,vy 触点（父容器坐标系）
     * @param left,top 画面层左上角（填充模式下可能为负）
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

    /** 触点是否落在画面内（落在黑边上就不该发 DOWN，否则手机端会收到莫名其妙的点击）。 */
    @JvmStatic
    fun inside(vx: Float, vy: Float, left: Int, top: Int, w: Int, h: Int): Boolean =
        vx >= left && vx < left + w && vy >= top && vy < top + h

    @JvmStatic
    fun clamp(v: Int, lo: Int, hi: Int): Int = if (v < lo) lo else if (v > hi) hi else v
}
