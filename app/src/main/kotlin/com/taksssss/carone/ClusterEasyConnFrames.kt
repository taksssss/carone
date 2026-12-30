package com.taksssss.carone

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * 通用 EasyConn（春风/贝纳利/无极/升仕/钱江/本田/赛科龙）的媒体协商与会话判定纯逻辑，
 * 移植自 CarWithin android-v1.1.5 的 TailingConnection.easyConn* 分支。
 * SPDX AGPL-3.0-only。不碰 Android，PC 自测可直接验证。
 */
internal object ClusterEasyConnFrames {
    /**
     * 媒体尺寸协商：从 payload 取宽高，返回 9 字节回复（编码器/宽/高/保留字节）。
     * align16=false（默认）：240..1920 / 240..1080，宽向下偶、高向上偶（v1.0.10 原行为）。
     * align16=true（MTX 握手族：800MT-X / SR250GT）：240..1920 / 240..1920 且总像素≤1920×1080，
     *   宽高都向下取 16 的倍数（v1.1.5 新增）。
     */
    @JvmOverloads
    fun captureReply(payload: ByteArray, align16: Boolean = false): ByteArray? {
        if (payload.size < 4) return null
        val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val width = java.lang.Short.toUnsignedInt(data.short)
        val height = java.lang.Short.toUnsignedInt(data.short)
        val valid = if (align16) {
            width in 240..1920 && height in 240..1920 && width.toLong() * height <= 1920L * 1080L
        } else {
            width in 240..1920 && height in 240..1080
        }
        if (!valid) return null
        val alignedWidth = if (align16) width and 15.inv() else width and 1.inv()
        val alignedHeight = if (align16) height and 15.inv() else (height + 1) and 1.inv()
        val encoder = if (payload.size >= 12) data.getInt(8) else 2
        return ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(if (encoder == 0) 2 else encoder)
            .putShort(alignedWidth.toShort())
            .putShort(alignedHeight.toShort())
            .put(if (payload.size >= 30) payload[29] else 0).array()
    }

    /**
     * 凯越 800X 23 旅行版：媒体协商回复截成 8 字节，尺寸段写回按 16 对齐的原始宽高，
     * 首 4 字节编码器位置清零。移植自 v1.1.5 travel23CaptureReply。
     */
    fun travel23CaptureReply(payload: ByteArray): ByteArray? {
        val reply = captureReply(payload) ?: return null
        val out = reply.copyOf(8)
        val sizes = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val request = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        sizes.putInt(0, 0)
        sizes.putShort(4, (java.lang.Short.toUnsignedInt(request.getShort(0)) and 15.inv()).toShort())
        sizes.putShort(6, (java.lang.Short.toUnsignedInt(request.getShort(2)) and 15.inv()).toShort())
        return out
    }

    /** NWT150 Pro 在控制通道收到 0x10040 时需要补一个 command+1 的 ACK。 */
    fun isNwtClientInfoAck(nwt150Pro: Boolean, command: Int): Boolean =
        nwt150Pro && command == 0x10040

    /**
     * 时间同步回复（800MT-X 0x10600）：原样回显 payload 至少 45 字节；
     * 若其中的时间戳年份不在 1969~1971（说明不是固定测试值），用本地当前时间覆盖 16..44 段。
     * clockMs 由外部注入便于自测；echo 分支不依赖 clock。
     */
    fun timeSyncReply(payload: ByteArray?, clockMs: Long, formatLocal: (Long) -> String): ByteArray {
        val length = maxOf(45, payload?.size ?: 0)
        val out = ByteArray(length)
        if (payload != null && payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, 0, minOf(payload.size, length))
        }
        if (payload == null || payload.size < 16) {
            val head = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            head.putInt(-2).putInt(0).putInt(1).putInt(0)
        }
        var stamp = ""
        if (payload != null && payload.size >= 16) {
            val end = minOf(payload.size, 45)
            stamp = String(payload, 16, end - 16, Charsets.UTF_8).replace("\u0000", "").trim()
        }
        var year = 0
        if (stamp.length >= 4) {
            year = stamp.substring(0, 4).toIntOrNull() ?: 0
        }
        val echo = payload != null && payload.size >= 16 && stamp.isNotEmpty() && (year < 1969 || year > 1971)
        if (!echo) {
            val bytes = (formatLocal(clockMs) + "000000").toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, out, 16, minOf(29, bytes.size))
        }
        return out
    }

    /**
     * SR250GT 断线重连判定：只有已送过帧、且原始失败是 EOF/超时/Socket 异常时才允许原路由重连。
     * 上游注释：worker 关闭视频 socket 会掩盖原始 control/media 错误，所以要取 failure 优先。
     */
    fun shouldReopen(vogeSr250Gt: Boolean, framesSent: Int, failureNetwork: Boolean): Boolean =
        vogeSr250Gt && framesSent > 0 && failureNetwork

    /** 命令码去重汇总的 key，避免控制/媒体日志刷屏。 */
    fun commandKey(command: Int): String = String.format(Locale.ROOT, "0x%x", command)
}
