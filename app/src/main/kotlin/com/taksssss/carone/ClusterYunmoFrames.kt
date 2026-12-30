package com.taksssss.carone

/**
 * 云摩协议的封包纯逻辑（凯越 625X / 摩托莫里尼），移植自 CarWithin 的 YunmoConnection。
 * 不碰 Android/socket，PC 自测可直接验证字节布局与校验。
 */
internal object ClusterYunmoFrames {
    /** FE FE FE FE 后跟非 FE 的类型字节即为帧头。 */
    fun magic(h: ByteArray): Boolean = h.size >= 5 &&
        h[0] == (-2).toByte() && h[1] == (-2).toByte() &&
        h[2] == (-2).toByte() && h[3] == (-2).toByte() && h[4] != (-2).toByte()

    /** 8 字节头：4×FE + type + 长度高/低 + 长度异或。 */
    fun header(tag: Int, size: Int, bytes: Int): ByteArray {
        val result = ByteArray(bytes)
        for (i in 0 until 4) result[i] = (-2).toByte()
        result[4] = tag.toByte()
        result[5] = (size shr 8).toByte()
        result[6] = size.toByte()
        result[7] = (result[5].toInt() + result[6].toInt()).toByte()
        return result
    }

    /** 短命令：头 + payload + 从 type 起到末尾的字节和作为尾校验。 */
    fun simple(tag: Int, vararg payload: Int): ByteArray {
        val result = header(tag, payload.size, 9 + payload.size)
        for (i in payload.indices) result[8 + i] = payload[i].toByte()
        for (i in 4 until result.size - 1) result[result.size - 1] =
            (result[result.size - 1].toInt() + result[i].toInt()).toByte()
        return result
    }

    /** 小端写入整数字段。 */
    fun little(bytes: ByteArray, offset: Int, value: Long, count: Int) {
        for (i in 0 until count) bytes[offset + i] = (value shr (8 * i)).toByte()
    }

    /** 32 字节对齐后的帧总长度（含 40 字节头）。 */
    fun jpegFrameBytes(jpegLength: Int): Int {
        val padded = (jpegLength + 31) / 32 * 32
        return 40 + padded
    }
}
