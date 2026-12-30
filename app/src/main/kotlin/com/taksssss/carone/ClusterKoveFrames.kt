package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 凯越 450RR / 800X 的 H.264 封包纯逻辑，移植自 CarWithin android-v1.0.10。
 * SPDX AGPL-3.0-only，基于 CarWithin iOS v1.0.8 Kove450RRProtocol。
 * 不碰 socket / Android，PC 自测可直接验证字节布局。
 */
internal object ClusterKoveFrames {
    private const val MAX_PAYLOAD = 2 * 1024 * 1024
    private const val MAX_NALS = 256

    /** 12 字节头：AA BB CC command + 0 + 长度（小端）。 */
    fun packet(command: Int, length: Int): ByteBuffer = ByteBuffer.allocate(12 + length)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put(0xaa.toByte()).put(0xbb.toByte()).put(0xcc.toByte()).put(command.toByte())
        .putInt(0).putInt(length)

    /** 尺寸/保活命令：packet(command,4) + 两个 short。 */
    fun dimensions(command: Int, first: Int, second: Int): ByteArray =
        packet(command, 4).putShort(first.toShort()).putShort(second.toShort()).array()

    /** 800X 硬汉：整帧 Annex-B 直接带时间戳发送。 */
    fun hardVideoPacket(annexB: ByteArray, milliseconds: Long): ByteArray {
        if (annexB.size > 512 * 1024 || startLength(annexB, 0) == 0) {
            throw IllegalArgumentException("凯越 800X H.264 帧格式或长度无效")
        }
        return packet(0, 4 + annexB.size).putInt(milliseconds.toInt()).put(annexB).array()
    }

    /** 曼岛Ⅱ：按 NAL 切片，每片独立封包（带 0x01000000 分隔）。 */
    fun packetize(annexB: ByteArray, milliseconds: Long): ByteArray {
        if (annexB.isEmpty() || annexB.size > MAX_PAYLOAD - 4) {
            throw IllegalArgumentException("凯越 H.264 帧长度无效")
        }
        val wire = ByteArrayOutputStream(annexB.size)
        var cursor = 0
        var count = 0
        while (cursor < annexB.size) {
            val prefix = startLength(annexB, cursor)
            if (prefix == 0 || ++count > MAX_NALS) {
                throw IllegalArgumentException("凯越 H.264 NAL 格式无效")
            }
            val start = cursor + prefix
            var end = start
            while (end < annexB.size && startLength(annexB, end) == 0) end++
            val length = end - start
            if (length <= 0 || length > MAX_PAYLOAD - 8) {
                throw IllegalArgumentException("凯越 H.264 NAL 长度无效")
            }
            val header = annexB[start].toInt() and 0xff
            val type = header and 0x1f
            if ((header and 0x80) != 0 || type == 0 || type > 12 || (length == 1 && type != 10 && type != 11)) {
                throw IllegalArgumentException("凯越 H.264 NAL 类型无效")
            }
            wire.write(packet(0, length + 8).putInt(milliseconds.toInt())
                .putInt(0x01000000).put(annexB, start, length).array())
            cursor = end
        }
        return wire.toByteArray()
    }

    /** Annex-B 起始码长度（3 / 4 / 0）。 */
    fun startLength(b: ByteArray, i: Int): Int {
        if (i + 2 < b.size && b[i] == 0.toByte() && b[i + 1] == 0.toByte()) {
            if (b[i + 2] == 1.toByte()) return 3
            if (i + 3 < b.size && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) return 4
        }
        return 0
    }
}
