package io.github.taksssss.carone

/**
 * 媒体轨 AudioAttributes.usage 判据（纯逻辑可自测）。
 * OPPO/vivo 档用 USAGE_UNKNOWN（0），不进标准媒体混音组，避开双路同音源叠加；capture policy=3 仍保留。
 */
object AudioUsageGate {

    /** AudioAttributes.USAGE_UNKNOWN 的常量值。 */
    const val USAGE_UNKNOWN = 0

    /**
     * 这一档是否用 USAGE_UNKNOWN。
     * @param mode 连接档位（VendorDetect.MODE_*）
     */
    @JvmStatic
    fun useUnknownUsage(mode: Int): Boolean =
        mode == VendorDetect.MODE_OPLUS || mode == VendorDetect.MODE_VIVO
}
