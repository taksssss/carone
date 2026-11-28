package io.github.taksssss.carone

/**
 * 首页「投屏画面」分辨率行显示值的判据（纯逻辑可自测）。
 * 没连着时绝不回头看上一轮的实测/协商值，一律用当前档位的计划值。
 */
object ResDisplay {

    /** 显示值的来源。 */
    const val SRC_PLANNED = 0     // 按当前档位 + 屏幕 + 方向算出来的计划值
    const val SRC_MEASURED = 1    // 上一轮真正解出来的流尺寸
    const val SRC_NEGOTIATED = 2  // 上一轮 0x10008 回报的协商尺寸

    /**
     * 显示值来源。
     * @param pending 刚改过档、还在等新尺寸到位
     * @param browser 浏览器模式（不认投屏的实测/协商）
     */
    @JvmStatic
    fun source(
        connected: Boolean,
        pending: Boolean,
        browser: Boolean,
        measured: Boolean,
        negotiated: Boolean
    ): Int {
        if (pending) {
            return SRC_PLANNED
        }
        if (!connected) {
            return SRC_PLANNED
        }
        if (browser) {
            return SRC_PLANNED
        }
        if (measured) {
            return SRC_MEASURED
        }
        if (negotiated) {
            return SRC_NEGOTIATED
        }
        return SRC_PLANNED
    }
}
