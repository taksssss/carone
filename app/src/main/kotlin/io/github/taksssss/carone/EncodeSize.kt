package io.github.taksssss.carone

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * 写入 0x18007 的编码尺寸：按 2 对齐（YUV 4:2:0 要求），方向由调用方按「宽, 高」传入，兜底 1920×1080。
 */
object EncodeSize {

    /** 屏幕尺寸下限：比这还小就当「拿不到屏幕」。 */
    const val MIN_W = 320
    const val MIN_H = 240

    /** 拿不到屏幕尺寸时的兜底 —— CarLife 的默认分辨率。 */
    const val FALLBACK_W = 1920
    const val FALLBACK_H = 1080

    /** 画面尺寸档：未选择 / 屏幕原生不限制 / 缩放最长边 1920。 */
    const val SIZE_UNSET = -1
    const val SIZE_SCREEN = 0
    const val SIZE_SCALED = 1

    /** 「缩放分辨率」那一档的长边上限（CarLife 的经典档位）。 */
    const val SCALE_LONG_EDGE = 1920

    /** 对齐粒度 2：YUV 4:2:0 色度要求；16 对齐靠 SPS frame_crop 裁掉。 */
    const val ALIGN = 2

    /** 单边上限，超出按比例缩回以免破坏宽高比。 */
    const val MAX_EDGE = 4096

    /**
     * 把车机屏幕尺寸换算成编码尺寸；入参须已按目标方向排好（宽在前）。
     * @return `intArrayOf(宽, 高)`，过小则返回 1920×1080
     */
    @JvmStatic
    fun snap(sw: Int, sh: Int): IntArray {
        if (sw < MIN_W || sh < MIN_H) {
            return intArrayOf(FALLBACK_W, FALLBACK_H)
        }
        return fit(sw, sh)
    }

    /**
     * 向下取偶数 + 上下限保护，不改宽高比与方向。
     * @return `intArrayOf(宽, 高)`
     */
    @JvmStatic
    fun fit(w: Int, h: Int): IntArray {
        var ww = max(w, MIN_W)
        var hh = max(h, MIN_H)
        val edge = max(ww, hh)
        if (edge > MAX_EDGE) {
            ww = (ww.toLong() * MAX_EDGE / edge).toInt()
            hh = (hh.toLong() * MAX_EDGE / edge).toInt()
        }
        ww = ww / ALIGN * ALIGN
        hh = hh / ALIGN * ALIGN
        return intArrayOf(max(ww, MIN_W), max(hh, MIN_H))
    }

    /**
     * 保持宽高比把最长边压到 [cap] 内（手动连接场景），缩放后仍走 [fit]。
     * @param cap 最长边上限，`<= 0` 表示不限制
     * @return `intArrayOf(宽, 高)`
     */
    @JvmStatic
    fun scaleToLongEdge(w: Int, h: Int, cap: Int): IntArray {
        if (w < MIN_W || h < MIN_H) {
            return intArrayOf(FALLBACK_W, FALLBACK_H)
        }
        if (cap <= 0) {
            return fit(w, h)
        }
        val edge = max(w, h)
        if (edge <= cap) {
            return fit(w, h)
        }
        val ww = (w.toLong() * cap / edge).toInt()
        val hh = (h.toLong() * cap / edge).toInt()
        return fit(ww, hh)
    }

    /** 日志用的一句话：`2772×1272（2.18:1）`。 */
    @JvmStatic
    fun label(w: Int, h: Int): String {
        val ratio = if (h > 0) {
            String.format(Locale.ROOT, "%.2f", w.toDouble() / h)
        } else {
            "?"
        }
        return w.toString() + "×" + h + "（" + ratio + ":1）"
    }

    /** 这组尺寸是不是横的（宽 ≥ 高）。 */
    @JvmStatic
    fun isLandscape(w: Int, h: Int): Boolean = w >= h

    /** 长边 / 短边（日志打 aspect 用，不参与换算）。 */
    @JvmStatic
    fun longShort(w: Int, h: Int): IntArray = intArrayOf(max(w, h), min(w, h))
}
