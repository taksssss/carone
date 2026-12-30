package com.taksssss.carone

/**
 * 下拉菜单的高度/滚动/翻转纯逻辑（不碰 UI），便于自测。
 * 内容超过可用高度时限制 popup 高度、包进 ScrollView 提供滚动，并选空间大的一侧弹出。
 */
internal object DropdownLayout {

    /** popup 高度最多占屏幕的比例，留出锚点上下文。 */
    const val MAX_SCREEN_RATIO = 0.62f

    /**
     * popup 实际高度。内容实测高度超过上限时截断（由 ScrollView 提供滚动）。
     * @param measured 内容实测高度（px）
     * @param screenH 屏幕高度（px）
     */
    @JvmStatic
    fun resolveHeight(measured: Int, screenH: Int): Int {
        if (measured <= 0 || screenH <= 0) {
            return 1
        }
        val cap = (screenH * MAX_SCREEN_RATIO).toLong().coerceAtLeast(1L)
        return minOf(measured.toLong(), cap).toInt()
    }

    /** 内容是否需要滚动（实测高度被截断）。 */
    @JvmStatic
    fun needsScroll(measured: Int, screenH: Int): Boolean {
        if (measured <= 0 || screenH <= 0) {
            return false
        }
        return measured.toLong() > (screenH * MAX_SCREEN_RATIO).toLong()
    }

    /**
     * 是否翻到锚点上方：下方放不下、且上方空间更大。
     * @param below 锚点下方可用高度（px）
     * @param above 锚点上方可用高度（px）
     */
    @JvmStatic
    fun showAbove(height: Int, below: Int, above: Int): Boolean {
        return height > below && above > below
    }
}
