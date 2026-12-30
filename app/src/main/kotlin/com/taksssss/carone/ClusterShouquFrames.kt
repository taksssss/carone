package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 首驱（Shouqu）协议的封包纯逻辑，移植自 CarWithin android-v1.0.10 的
 * ShouquConnection.writeControl / pushMediaReply / readControl。
 * 不碰 socket / Android，PC 自测可直接验证字节布局。
 */
internal object ClusterShouquFrames {
    /** SQ 特殊命令的 tag 是固定值（不是 command^size）。 */
    fun sqTag(command: Int, size: Int): Int = when (command) {
        0x10011 -> 0x10516
        0x10451 -> 0x104ce
        0x103e1 -> 0x103e0
        0x204c0 -> 0x204ef
        0x20490 -> 0x204b2
        0x20020 -> 0x2007c
        0x20210 -> 0x2023d
        0x201e0 -> 0x201c5
        0x200e0 -> 0x200c0
        else -> command xor size
    }

    /** 这些命令的 id 恒为 0。 */
    fun forceZeroId(command: Int): Boolean = command == 0x10011 || command == 0x10451 ||
        command == 0x10001 || command == 0x70000020 || command == 0x10041 || command == 0x20001

    /** 控制帧：16 字节小端头（command/size/tag/id）+ UTF-8 body。 */
    fun control(command: Int, id: Int, body: String?, sq: Boolean): ByteArray {
        val payload = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val size = 16 + payload.size
        val tag = if (sq) sqTag(command, size) else command xor size
        val realId = if (sq && forceZeroId(command)) 0 else id
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(command).putInt(size).putInt(tag).putInt(realId).put(payload)
        return buffer.array()
    }

    /**
     * 首驱 6.2 寸媒体尺寸协商：宽高来自 payload，宽必须是 1024、高 480..576，
     * 回应 9 字节（编码器/宽/高/保留字节）。返回 null 表示尺寸无效。
     */
    fun pushMediaReply(payload: ByteArray): ByteArray? {
        if (payload.size < 4) return null
        val input = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val width = (java.lang.Short.toUnsignedInt(input.short)) and 1.inv()
        val height = (java.lang.Short.toUnsignedInt(input.short) + 1) and 1.inv()
        if (width != 1024 || height < 480 || height > 576) return null
        val encoder = if (payload.size >= 12) input.getInt(8) else 0
        return ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(if (encoder == 0) 2 else encoder)
            .putShort(width.toShort()).putShort(height.toShort())
            .put(if (payload.size >= 30) payload[29] else 0).array()
    }
}
