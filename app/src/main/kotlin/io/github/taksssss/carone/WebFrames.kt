package io.github.taksssss.carone

/**
 * 浏览器 WebSocket 二进制帧格式：
 * 音频 [0][pad] + PCM(S16LE)；参数集 [1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]；
 * 视频 [2][flags] + Annex-B AU（flags bit0 = 关键帧）。
 * 纯字节拼接，错一个字节可能静默不出帧；独立成文件以便 build-test 逐字节断言。
 */
object WebFrames {

    /** 类型字节，对应页面的 `bytes[0]`。 */
    const val TYPE_AUDIO = 0
    const val TYPE_CONFIG = 1
    const val TYPE_VIDEO = 2

    /** 参数集帧固定开销：类型 1 + 宽高 4 + spsLen 2 + ppsLen 2。 */
    const val CONFIG_OVERHEAD = 9

    /** 视频帧固定开销：类型 1 + 标志 1。 */
    const val VIDEO_OVERHEAD = 2

    /**
     * 拼视频参数集帧，供页面建 fMP4 init segment（avcC 的 SPS/PPS）。
     * @return `[1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]`
     */
    @JvmStatic
    fun videoConfig(w: Int, h: Int, sps: ByteArray?, pps: ByteArray?): ByteArray? {
        if (w <= 0 || h <= 0 || sps == null || sps.isEmpty() || pps == null || pps.isEmpty()) {
            return null
        }
        val b = ByteArray(CONFIG_OVERHEAD + sps.size + pps.size)
        b[0] = TYPE_CONFIG.toByte()
        b[1] = (w ushr 8).toByte()
        b[2] = w.toByte()
        b[3] = (h ushr 8).toByte()
        b[4] = h.toByte()
        b[5] = (sps.size ushr 8).toByte()
        b[6] = sps.size.toByte()
        System.arraycopy(sps, 0, b, 7, sps.size)
        var at = 7 + sps.size
        b[at++] = (pps.size ushr 8).toByte()
        b[at++] = pps.size.toByte()
        System.arraycopy(pps, 0, b, at, pps.size)
        return b
    }

    /** 拼视频帧（Annex-B 原样）；@param key 关键帧标志，页面 init 后只认关键帧起步。 */
    @JvmStatic
    fun videoFrame(au: ByteArray?, key: Boolean): ByteArray? {
        if (au == null || au.size < 5) {
            return null
        }
        val b = ByteArray(VIDEO_OVERHEAD + au.size)
        b[0] = TYPE_VIDEO.toByte()
        b[1] = if (key) 1 else 0
        System.arraycopy(au, 0, b, VIDEO_OVERHEAD, au.size)
        return b
    }
}
