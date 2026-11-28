package io.github.taksssss.carone

/**
 * 首帧到了界面该不该自动进投屏页（纯逻辑可自测）。
 * SurfaceView 重建会重放缓存 IDR 产生假首帧；用链路是否真的连着（channelsLive）而非 linkWanted 判断。
 * 正在退出（leaving）时也不进。
 */
object CastGate {

    /**
     * 首帧回调是否触发自动进投屏页。
     * @param channelsLive 七条链路至少一条连着（castingLive）
     */
    @JvmStatic
    fun enterOnFirstFrame(channelsLive: Boolean, leaving: Boolean): Boolean {
        if (leaving) return false
        return channelsLive
    }
}
