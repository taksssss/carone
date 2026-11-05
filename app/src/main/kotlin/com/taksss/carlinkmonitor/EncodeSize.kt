package com.taksss.carlinkmonitor

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * 写进 `0x18007`（`VIDEO_ENCODER_INIT`）的编码分辨率。
 *
 * ## 口径：屏幕原生尺寸，方向由调用方决定
 *
 * 尺寸本身不是闸门。真正的开关在握手时那条 `0x18052`（手机侧 98386，
 * `HU_FEATURE_CONFIG`）特征配置里：`DISABLE_RESOLUTION_OPTION` 不开，引擎
 * `useVehicleResolution = false`，会把报上去的宽按档位表往下压（2768 → 1920，
 * 比例一起丢）；开成 `1` 之后引擎直接用报的宽×高编码。
 *
 * 参考实现 `CarPToCarL` 的实测也印证这一点：开了这一项，报 `2760×1256` 被原样采纳。
 * 两个数都不是 16 的倍数 —— 所以「非宏块尺寸手机端不采纳」这个旧结论不成立，
 * 16 对齐从来不是协议要求。
 *
 * ## 对齐：2（偶数）
 *
 * 依据只有一条：YUV 4:2:0 的色度下采样要求宽高能被 2 整除。16 是 H.264 宏块边界，
 * 边缘靠 padding + SPS 的 `frame_crop` 裁掉，不需要我们凑（反例：`1920×1080`
 * 的 1080 就不是 16 的倍数）。8 对齐没有规范依据，只会白丢最多 6 个像素。
 *
 * 若出现「显示不全」，先看日志里 `0x18007` 报出去的值与对端 SPS 回的尺寸是否一致，
 * 再决定要不要改对齐粒度 —— 不要凭猜测在两档之间来回切。
 *
 * ## 方向
 *
 * 不强制「长边当宽」。Car+ 的「屏幕方向」选竖屏时投屏页就是竖的（1272×2772），
 * 编码也该是竖的；硬把长边当宽会让手机按横屏编，竖着看时画面被裁或变形。
 * 方向由调用方按设置算好、按「宽, 高」顺序传入，这里只做上下限与偶数对齐。
 *
 * 拿不到屏幕尺寸时退回 `1920×1080`（CarLife 的默认档）。
 */
object EncodeSize {

    /** 屏幕尺寸下限：比这还小就当「拿不到屏幕」。 */
    const val MIN_W = 320
    const val MIN_H = 240

    /** 拿不到屏幕尺寸时的兜底 —— CarLife 的默认分辨率。 */
    const val FALLBACK_W = 1920
    const val FALLBACK_H = 1080

    /**
     * 对齐粒度：**2**（偶数）。
     *
     * 只做 YUV 4:2:0 要求的色度对齐 —— 这是唯一有规范依据的下限。8 对齐会白丢
     * 最多 6 个像素，而「8 才不缺列」只有推断、没有独立证据（详见类注释里那张表）。
     */
    const val ALIGN = 2

    /**
     * 单边上限，只用来挡异常入参（手机屏不可能到 4096）。
     * 超过时**按比例缩回**而不是硬切，免得把宽高比改坏。
     */
    const val MAX_EDGE = 4096

    /**
     * 把「车机屏幕尺寸」换算成要声明的编码尺寸。
     *
     * 入参**必须已经按目标方向排好**（宽在前）；屏幕尺寸拿不到（过小）时退回
     * [FALLBACK_W]×[FALLBACK_H]。方向判断在调用方，这里刻意不做「长边当宽」
     * —— 那会让竖屏方向永远报成横屏。
     *
     * ```
     * snap(2772, 1272)  → 2772×1272   横屏方向（本来就是偶数，原样保留）
     * snap(1272, 2772)  → 1272×2772   竖屏方向
     * snap(2773, 1273)  → 2772×1272   奇数一律向下收到偶数
     * snap(0, 0)        → 1920×1080   兜底
     * ```
     *
     * @return `intArrayOf(宽, 高)`
     */
    @JvmStatic
    fun snap(sw: Int, sh: Int): IntArray {
        if (sw < MIN_W || sh < MIN_H) {
            return intArrayOf(FALLBACK_W, FALLBACK_H)
        }
        return fit(sw, sh)
    }

    /**
     * 向 [ALIGN]（=2）取整（向下）+ 上下限保护。
     *
     * 只做「宽高各自向下取偶数」，**不改宽高比、不换方向**：本机屏幕本来就是偶数，
     * 一个像素都不丢；只有奇数才会少 1 列。详见类注释。
     *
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
