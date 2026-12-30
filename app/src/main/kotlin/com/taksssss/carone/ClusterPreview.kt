package com.taksssss.carone

/**
 * 仪表预览框/画面尺寸的纯逻辑（不碰 UI），便于自测。
 * 普通态宽度撑满框、高度按画面比例；竖屏画面加 [MAX_BOX_HEIGHT_RATIO] 上限，
 * 防止挤掉下方设备列表与连接按钮。Surface 在框内按画面比例 FIT 内接。
 */
internal object ClusterPreview {

    /** 普通态预览框高度最多占屏高的比例，超过会挤掉下面的设备列表。 */
    const val MAX_BOX_HEIGHT_RATIO = 0.42f

    /**
     * 普通态预览框高度。
     * @param boxW 预览框宽度（通常撑满）
     * @param vw,vh 画面像素尺寸
     * @param screenH 屏幕高度（px）
     */
    @JvmStatic
    fun boxHeight(boxW: Int, vw: Int, vh: Int, screenH: Int): Int {
        if (boxW <= 0 || vw <= 0 || vh <= 0) {
            return 1
        }
        val byRatio = boxW.toLong() * vh / vw
        // 只对竖屏画面（高>宽）设上限：横屏画面按比例算出的高度本来就小，夹了反而压扁。
        val result = if (vh > vw) {
            val cap = (screenH * MAX_BOX_HEIGHT_RATIO).toLong().coerceAtLeast(1L)
            byRatio.coerceAtMost(cap)
        } else {
            byRatio
        }
        return result.coerceAtLeast(1L).toInt()
    }

    /**
     * Surface 在预览框里的像素尺寸：按画面比例 FIT 内接，宽高都不超过框。
     * 横屏画面会 width=boxW、height 按比例；竖屏画面受框高限制、宽度收缩居中。
     */
    @JvmStatic
    fun layerSize(boxW: Int, boxH: Int, vw: Int, vh: Int): IntArray {
        if (boxW <= 0 || boxH <= 0 || vw <= 0 || vh <= 0) {
            return intArrayOf(1, 1)
        }
        val s = minOf(boxW.toDouble() / vw, boxH.toDouble() / vh)
        return intArrayOf(
            (vw * s).toLong().coerceAtLeast(1L).toInt(),
            (vh * s).toLong().coerceAtLeast(1L).toInt()
        )
    }
}
