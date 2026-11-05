package com.taksss.carlinkmonitor

/**
 * CarLife+ 本机七通道（Car+ 侧作为服务端监听 127.0.0.1）。
 *
 * 端口与头长来自 CarPlus-CarPlay 0.8.2 的实测常量：
 * - CMD 0x1c48 / VIDEO 0x2030 / MEDIA 0x2418 / TTS 0x2419
 * - VR 0x241a / TOUCH 0x247c / DATA 0x24e0
 *
 * 8 字节头 = 长度(u16) + 保留(u16) + 消息号(u32)；
 * 12 字节头 = 长度(u32) + 时间戳(u32) + 消息号(u32) —— 消息号是 u32，别当 u16 读。
 *
 * 注意这套封装是 **CarLife+** 的私有约定，和 ICCOA（CarStub 那套 57219 端口）
 * 以及 UCar 的 20 字节头都不是一回事。
 *
 * ### 关于 9440（DATA）
 *
 * 公开资料有时只提到六条（不含 9440），但**它不影响正常运行**，所以保留：
 * 连上就多一条通道；连不上只打一条 warn 继续往下走（只有 CMD 失败会重试/中止），
 * 主流程不受影响。删掉它没有收益 —— 枚举、自测、一堆计数文案都要跟着改。
 */
enum class CarlifeChannel(
    @JvmField val port: Int,
    @JvmField val headerSize: Int,
    @JvmField val maxBody: Int
) {
    /** 控制通道：能力上报、会话指令。 */
    CMD(7240, 8, 0x7fff),

    /** 视频通道：H.264（Annex-B / AVCC chunk）。 */
    VIDEO(8240, 12, 0x200000),

    /** 主音频通道：PCM。 */
    MEDIA(9240, 12, 0x200000),

    /** TTS 通道。 */
    TTS(9241, 12, 0x200000),

    /** 语音识别通道。 */
    VR(9242, 12, 0x200000),

    /** 触摸回传通道（车机 → 手机）。 */
    TOUCH(9340, 8, 0x7fff),

    /** 数据通道。 */
    DATA(9440, 8, 0x7fff);

    fun isEightByteHeader(): Boolean = headerSize == 8

    companion object {
        /** 视频通道里有效视频块的固定消息号（0.8.2 只认这一个）。 */
        const val MSG_VIDEO_CHUNK = 0x20001

        @JvmStatic
        fun ofPort(port: Int): CarlifeChannel? = entries.firstOrNull { it.port == port }
    }
}
