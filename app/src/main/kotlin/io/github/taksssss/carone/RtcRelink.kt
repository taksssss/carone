package io.github.taksssss.carone

/**
 * 链路重连后这条 WebRTC 轨该不该拆的判据（纯逻辑可自测）。
 * 重连前就存在的旧轨、或参数集真变了才拆；页面自建且参数未变的活轨要保留。
 */
object RtcRelink {

    /**
     * 是否保留现有轨（不 stopRtc、不发 RTW，让页面继续收帧）。
     * @param createdAfterArm 轨在本轮重连开始后由页面自建
     * @param paramsSame 建轨用的 SPS/PPS 与刚到达的参数集一致
     */
    @JvmStatic
    fun keepFreshTrack(trackAlive: Boolean, createdAfterArm: Boolean, paramsSame: Boolean): Boolean {
        return trackAlive && createdAfterArm && paramsSame
    }

    /** Annex-B 参数集逐字节比较；任一侧缺失判不同（宁可拆了重建，不拿旧 offer 冒险）。 */
    @JvmStatic
    fun sameParams(built: ByteArray?, incoming: ByteArray?): Boolean {
        if (built == null || incoming == null) {
            return false
        }
        return built.contentEquals(incoming)
    }
}
