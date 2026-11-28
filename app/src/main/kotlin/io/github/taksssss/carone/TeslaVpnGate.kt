package io.github.taksssss.carone

/**
 * Tesla VPN 该不该建（纯逻辑可自测）：开关只是「允许」，连上车联才是「触发」。
 * 只有开关开 + 浏览器模式 + 车联已连上 + 已有授权时才建；已运行不重复 start。
 */
object TeslaVpnGate {

    /**
     * 这次连接要不要建 VPN。
     * @param compatOn Tesla 兼容开关
     * @param browserMode 浏览器模式（本地投屏不需要 6.6.6.6）
     * @param carLinked 车联通道已连上（连接发起时端口还没 bind，太早建没有意义）
     */
    @JvmStatic
    fun wanted(
        compatOn: Boolean,
        browserMode: Boolean,
        carLinked: Boolean,
        authorized: Boolean,
        running: Boolean
    ): Boolean {
        if (running) return false        // 已起来，别重复 start
        if (!carLinked) return false     // 没连上车联：光开开关 / 光开 App / 发起连接都太早
        if (!compatOn) return false       // 开关是「允许」
        if (!browserMode) return false    // 本地投屏不需要 6.6.6.6
        return authorized                 // 没授权也建不了
    }
}
