package io.github.taksssss.carone

/**
 * 主轨输出路由判据（纯逻辑可自测）：OPPO/vivo/小米/荣耀（除 PEER 外）跟随系统媒体输出，不硬钉设备。
 * 只做判断，setPreferredDevice 由 CarlifeAudio 执行。
 */
object AudioRouteGate {

    /** 这一档是否跟随系统媒体输出。@param mode VendorDetect.MODE_* */
    @JvmStatic
    fun followSystem(mode: Int): Boolean = mode != VendorDetect.MODE_PEER

    /**
     * 是否清掉 preferredDevice 改跟随系统。
     * @param systemHasOutput 系统是否已选到媒体输出（getRoutedDevice != null）
     */
    @JvmStatic
    fun shouldFollowSystem(followSystem: Boolean, systemHasOutput: Boolean): Boolean =
        followSystem && systemHasOutput

    /** 跟随系统失败（无路由 / 清 preference 被拒）才回退钉内置扬声器。 */
    @JvmStatic
    fun shouldPinSpeaker(followSystem: Boolean, systemHasOutput: Boolean): Boolean =
        !followSystem || !systemHasOutput

    /** 设备列表变化时是否重评路由：首帧（force=true）必评，否则只在 generation 变化时评。 */
    @JvmStatic
    fun shouldReevaluate(force: Boolean, generationChanged: Boolean): Boolean =
        force || generationChanged
}
