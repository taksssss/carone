package io.github.taksssss.carone

/**
 * 音频轨「系统捕获策略」判据（纯逻辑可自测）。
 * 本机外放的媒体轨设 ALLOW_CAPTURE_BY_NONE，避免系统录屏重构混音链路引起卡顿。
 */
object CapturePolicyGate {

    /** `AudioAttributes.ALLOW_CAPTURE_BY_NONE` 的常量值（API 29+）。 */
    const val ALLOW_NONE = 3

    /**
     * 媒体主轨是否禁止被捕获。
     * @param isLocalPlayback 本机外放（浏览器投屏那条轨不适用）
     */
    @JvmStatic
    fun shouldForbidCapture(isLocalPlayback: Boolean): Boolean = isLocalPlayback

    /** 常量自检：NONE=3，勿改成 ALL(=1) / SYSTEM_ONLY(=2)。 */
    @JvmStatic
    fun isForbidValue(value: Int): Boolean = value == ALLOW_NONE
}
