package io.github.taksssss.carone

/**
 * CarLife+ 本机七通道（127.0.0.1 监听，CarLife+ 私有封装）。
 * 端口：CMD 0x1c48 / VIDEO 0x2030 / MEDIA 0x2418 / TTS 0x2419 / VR 0x241a / TOUCH 0x247c / DATA 0x24e0。
 * 8 字节头 = 长度(u16) + 保留(u16) + 消息号(u32)；12 字节头 = 长度(u32) + 时间戳(u32) + 消息号(u32)。
 */
enum class CarlifeChannel(
    @JvmField val port: Int,
    @JvmField val headerSize: Int,
    @JvmField val maxBody: Int
) {
    CMD(7240, 8, 0x7fff),

    /** 视频：H.264（Annex-B / AVCC chunk）。 */
    VIDEO(8240, 12, 0x200000),

    MEDIA(9240, 12, 0x200000),

    TTS(9241, 12, 0x200000),

    VR(9242, 12, 0x200000),

    /** 触摸回传：车机 → 手机。 */
    TOUCH(9340, 8, 0x7fff),

    DATA(9440, 8, 0x7fff);

    fun isEightByteHeader(): Boolean = headerSize == 8

    companion object {
        /** 视频通道里有效视频块的固定消息号。 */
        const val MSG_VIDEO_CHUNK = 0x20001

        @JvmStatic
        fun ofPort(port: Int): CarlifeChannel? = entries.firstOrNull { it.port == port }
    }
}
