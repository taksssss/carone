package io.github.taksssss.carone

/**
 * WebRTC 直通轨道的 JNI 入口（H.264 原样入 RTP，不重编码）。
 * 所有方法必须在同一条媒体线程调用，native 侧非线程安全。
 * 类名/包名与 rtc_bridge.cpp 的 JNI 符号一致，混淆时不能改名。
 */
internal class RtcNative(private val event: (String, String) -> Unit) {

    /** 建一条轨道。[profile] 对 H.264 是 `profile-level-id=…;packetization-mode=1;…`。 */
    external fun create(profile: String, hevc: Boolean = false): Long

    /** 开始收集本地候选；offer 会通过 `onEvent("offer", sdp)` 回来。 */
    external fun begin(handle: Long)

    /** 喂浏览器发来的 answer。 */
    external fun answer(handle: Long, sdp: String)

    /** 送一帧 Annex-B；parameters 为关键帧的 SPS/PPS，timestamp 为 90kHz（首帧 0）；false = 拥塞，须等下一个 IDR。 */
    external fun send(
        handle: Long, annexB: ByteArray, parameters: ByteArray?, timestamp90Khz: Long
    ): Boolean

    /** SRTP 统计（诊断用）：[加密包数, 重传数, 加密耗时ns, 发送耗时ns, 明文字节, 失败数]。 */
    external fun srtpStats(handle: Long): LongArray?

    external fun destroy(handle: Long)

    /** native 侧回调（`rtc_bridge.cpp` 里的 `emit`）。 */
    @Suppress("unused")
    private fun onEvent(kind: String, value: String) {
        event(kind, value)
    }

    companion object {
        init {
            System.loadLibrary("wheelplay-rtc")
        }
    }
}
