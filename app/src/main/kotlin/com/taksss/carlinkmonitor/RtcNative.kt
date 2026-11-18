package com.taksss.carlinkmonitor

/**
 * WebRTC 直通轨道的 JNI 入口。
 *
 * ## 为什么要有这一层
 *
 * 浏览器页面要的是 WebRTC，而我们要把对端的 **H.264 原样塞进 RTP** —— 不重编码。
 * libwebrtc 的 Java 层不给这个入口（`VideoEncoder` 是 native 接口），所以这条轨道
 * 用 libdatachannel + mbedTLS + libSRTP 自己做，源码在 `native/rtc/`，
 * 来自 wheelplay（GPLv3），本项目同样以 GPLv3 发布。
 *
 * ## 约定
 *
 * - **所有方法都在同一条媒体线程上调用**（`RtcStream` 的 worker），native 侧不是线程安全的。
 * - native 回调只做「把事件丢进队列」，不会在回调线程里做删除动作 —— 见 `rtc_bridge.cpp`
 *   里 `dispose()` 的注释：`rtcDelete*` 会等回调返回，在回调线程里删自己会死锁。
 * - 类名和包名必须与 `rtc_bridge.cpp` 里的 `Java_com_taksss_carlinkmonitor_RtcNative_*`
 *   一致，**混淆时不能改名**（见 proguard-rules.pro）。
 */
internal class RtcNative(private val event: (String, String) -> Unit) {

    /** 建一条轨道。[profile] 对 H.264 是 `profile-level-id=…;packetization-mode=1;…`。 */
    external fun create(profile: String, hevc: Boolean = false): Long

    /** 开始收集本地候选；offer 会通过 `onEvent("offer", sdp)` 回来。 */
    external fun begin(handle: Long)

    /** 喂浏览器发来的 answer。 */
    external fun answer(handle: Long, sdp: String)

    /**
     * 送一帧 Annex-B。
     *
     * @param parameters 关键帧要带上 SPS/PPS（Annex-B 形式），其余帧传 null。
     * @param timestamp  90kHz 时间戳，从第一条帧的 0 开始。
     * @return 是否被接收；false 表示拥塞，调用方必须丢掉参考链、等下一个 IDR。
     */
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
