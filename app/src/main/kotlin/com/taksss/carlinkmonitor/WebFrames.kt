package com.taksss.carlinkmonitor

/**
 * 浏览器那条 WebSocket 上的二进制帧格式。
 *
 * ```
 *   音频   [0][pad] + PCM(S16LE)                     —— pad 让页面能用 Int16Array(buf,2)
 *   参数集 [1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]
 *   视频帧 [2][flags] + Annex-B 的 AU                 —— flags bit0 = 关键帧
 * ```
 *
 * **为什么单独抽一个文件**：这几段是纯字节拼接，错一个字节的后果是「页面一帧都不出、
 * 而且不报错」—— 第 160 章就栽在这里：`ByteArray(8 + sps + pps)` 少算了一个字节，
 * `System.arraycopy` 抛 `ArrayIndexOutOfBoundsException`，被外层的
 * 「处理一帧失败」catch 吞掉，于是每一张关键帧都丢、页面永远拿不到参数集。
 * 抽出来就能在 `build-test` 里对着字节断言，不用整机去试。
 */
object WebFrames {

    /** 类型字节（与页面的 `bytes[0]` 一一对应）。 */
    const val TYPE_AUDIO = 0
    const val TYPE_CONFIG = 1
    const val TYPE_VIDEO = 2

    /** 参数集帧的固定开销：类型 1 + 宽高 4 + sps 长度 2 + pps 长度 2。 */
    const val CONFIG_OVERHEAD = 9

    /** 视频帧的固定开销：类型 1 + 标志 1。 */
    const val VIDEO_OVERHEAD = 2

    /**
     * 拼一帧「视频参数集 + 尺寸」。
     *
     * 页面靠它建 fMP4 的 init segment（`avcC` 里的 SPS/PPS 就是这两段）。
     *
     * @return `[1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]`，长度 = [CONFIG_OVERHEAD] + sps + pps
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

    /**
     * 拼一帧视频（Annex-B 原样，页面自己转 AVCC）。
     *
     * @param key 这一帧是不是关键帧 —— 页面在 init 之后只认关键帧起步
     */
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
