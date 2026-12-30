package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Arrays

/**
 * 仪表投屏的线上封包，纯字节运算、不碰 Android，PC 自测可直接跑。
 * 格式来自 CarWithin 的实机抓包：私有 RTP 头 20B，分片 1380B；台铃 PXC 控制帧 16B。
 */
internal object ClusterProtocol {

    /** 私有 RTP 封包出口；抛异常由发送线程兜住并记日志。 */
    fun interface Sink {
        fun send(packet: ByteArray)
    }

    // ---------------------------------------------------------------- 九号 H.264

    const val VIDEO_PORT = 5012
    const val CONTROL_PORT = 5013
    const val RTP_HEADER = 20
    const val RTP_CHUNK = 1380

    @JvmStatic
    fun put16(p: ByteArray, i: Int, n: Int) {
        p[i] = (n ushr 8).toByte()
        p[i + 1] = n.toByte()
    }

    @JvmStatic
    fun put32(p: ByteArray, i: Int, n: Long) {
        for (k in 0..3) {
            p[i + k] = (n ushr (24 - k * 8)).toByte()
        }
    }

    /** 心跳 counter 用小端，和 get32 配套；RTP 头仍用上面的大端 put32。 */
    @JvmStatic
    fun put32Le(p: ByteArray, i: Int, n: Long) {
        for (k in 0..3) {
            p[i + k] = (n ushr (k * 8)).toByte()
        }
    }

    /** 心跳里的 counter / conv 是小端读；RTP 时间戳另用 put32 的大端写。 */
    @JvmStatic
    fun get32(p: ByteArray, i: Int): Long =
        (p[i].toLong() and 0xff) or ((p[i + 1].toLong() and 0xff) shl 8) or
            ((p[i + 2].toLong() and 0xff) shl 16) or ((p[i + 3].toLong() and 0xff) shl 24)

    /** 一帧 Annex-B H.264 → 若干私有 RTP 包。关键帧可选重发一遍（仪表丢包兜底）。 */
    @JvmStatic
    fun sendH264(
        annexB: ByteArray,
        timestampMs: Long,
        key: Boolean,
        repeatKey: Boolean,
        sequence: IntArray,
        sink: Sink
    ) {
        if (annexB.isEmpty()) {
            return
        }
        val copies = if (key && repeatKey) 2 else 1
        for (copy in 0 until copies) {
            var off = 0
            while (off < annexB.size) {
                val size = Math.min(RTP_CHUNK, annexB.size - off)
                val first = off == 0
                val last = off + size == annexB.size
                val p = ByteArray(RTP_HEADER + size)
                p[0] = 0x90.toByte()
                p[1] = (0x20 or (if (last) 0x80 else 0)).toByte()
                put16(p, 2, sequence[0]++ and 0xffff)
                put32(p, 4, timestampMs)
                p[15] = 1
                p[17] = ((if (key) 1 else 2) or (if (first) 0x10 else 0) or (if (last) 8 else 0)).toByte()
                val ext = (timestampMs.toInt() and 0x3ff) or 0x400
                put16(p, 18, ext)
                System.arraycopy(annexB, off, p, RTP_HEADER, size)
                sink.send(p)
                off += size
            }
        }
    }

    /** 心跳：0x85 0xcc，counter 写在 12..15，类型 2。 */
    @JvmStatic
    fun heartbeat(counter: Int): ByteArray {
        val p = ByteArray(20)
        p[0] = 0x85.toByte()
        p[1] = 0xcc.toByte()
        p[3] = 4
        put32Le(p, 12, counter.toLong())
        p[16] = 2
        return p
    }

    @JvmStatic
    fun bye(): ByteArray = byteArrayOf(0x80.toByte(), 0xcb.toByte(), 0, 0)

    /** 回包识别：必须是 subtype-5 的完整心跳，不以任意 UDP 流量冒充。 */
    @JvmStatic
    fun heartbeatReply(p: ByteArray): Int {
        if ((p.size != 20 && p.size != 24) ||
            (p[0].toInt() and 0xff) != 0x85 ||
            (p[1].toInt() and 0xff) != 0xcc ||
            p[2] != 0.toByte() ||
            p[3] != (if (p.size == 24) 5 else 4).toByte() ||
            p[4] != 0.toByte() || p[5] != 0.toByte() || p[6] != 0.toByte() || p[7] != 1.toByte() ||
            p[8] != 0.toByte() || p[9] != 0.toByte() || p[10] != 0.toByte() || p[11] != 0.toByte() ||
            p[16] != 2.toByte() || p[17] != 0.toByte() || p[18] != 0.toByte() || p[19] != 0.toByte()
        ) {
            return -1
        }
        return get32(p, 12).toInt()
    }

    /** 七寸心跳的 24B 回包尾部带 KCP conv。 */
    @JvmStatic
    fun kcpConversation(reply: ByteArray): Long {
        if (reply.size != 24 || heartbeatReply(reply) < 0) {
            throw IllegalArgumentException("七寸心跳格式无效")
        }
        return get32(reply, 20)
    }

    // ---------------------------------------------------------------- 九号 JPEG

    /** 4.3 寸：整张 JPEG 按 1400B 切片塞进 RTP，p[8..11] 是 ssrc、p[17]=1。 */
    class JpegRtp(private val ssrc: Int) {
        private var sequence = 0
        var packets = 0L
            private set
        var octets = 0L
            private set

        fun sendFrame(jpeg: ByteArray, timestamp: Long, sink: Sink) {
            if (jpeg.size < 4 || (jpeg[0].toInt() and 0xff) != 0xff ||
                (jpeg[1].toInt() and 0xff) != 0xd8 ||
                (jpeg[jpeg.size - 2].toInt() and 0xff) != 0xff ||
                (jpeg[jpeg.size - 1].toInt() and 0xff) != 0xd9
            ) {
                throw IllegalArgumentException("JPEG 首尾标记不完整")
            }
            var off = 0
            while (off < jpeg.size) {
                val n = Math.min(RTP_CHUNK, jpeg.size - off)
                val p = ByteArray(RTP_HEADER + n)
                p[0] = 0x90.toByte()
                p[1] = (0x20 or (if (off + n == jpeg.size) 0x80 else 0)).toByte()
                put16(p, 2, sequence++ and 0xffff)
                put32(p, 4, timestamp)
                put32(p, 8, ssrc.toLong())
                p[15] = 1
                p[17] = 1
                System.arraycopy(jpeg, off, p, RTP_HEADER, n)
                sink.send(p)
                packets++
                octets += n.toLong()
                off += n
            }
        }

        fun heartbeat(counter: Int): ByteArray {
            val p = ByteArray(16)
            p[0] = 0x85.toByte()
            p[1] = 0xcc.toByte()
            p[3] = 3
            p[7] = 1
            p[8] = 'm'.code.toByte()
            p[9] = 'p'.code.toByte()
            p[10] = 'v'.code.toByte()
            put32Le(p, 12, counter.toLong())
            return p
        }

        /** SR + BYE 复合包，保留抓包里 jlibrtp 的 BYE 文案。 */
        fun bye(timestamp: Long, unixMillis: Long): ByteArray {
            val reason = "jlibrtp says bye bye!".toByteArray(StandardCharsets.US_ASCII)
            val byeLength = 44
            val p = ByteArray(28 + byeLength)
            p[0] = 0x80.toByte()
            p[1] = 200.toByte()
            p[3] = 6
            put32(p, 4, ssrc.toLong())
            put32(p, 8, unixMillis / 1000 + 2208988800L)
            put32(p, 12, (unixMillis % 1000) * 0x100000000L / 1000)
            put32(p, 16, timestamp)
            put32(p, 20, packets)
            put32(p, 24, octets)
            p[28] = 0x81.toByte()
            p[29] = 203.toByte()
            put16(p, 30, byeLength / 4 - 1)
            put32(p, 32, ssrc.toLong())
            p[36] = reason.size.toByte()
            System.arraycopy(reason, 0, p, 37, reason.size)
            return p
        }
    }

    // ---------------------------------------------------------------- H.264 工具

    /** 编码器输出可能是 Annex-B 或 4 字节长度前缀，统一成 Annex-B。 */
    @JvmStatic
    fun annexB(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) {
            return bytes
        }
        if (startLength(bytes, 0) > 0) {
            return bytes.clone()
        }
        val out = ByteArrayOutputStream()
        var at = 0
        while (at < bytes.size) {
            if (bytes.size - at < 4) {
                throw IllegalArgumentException("H.264 长度前缀不完整")
            }
            val size = ((bytes[at].toLong() and 0xff) shl 24) or
                ((bytes[at + 1].toLong() and 0xff) shl 16) or
                ((bytes[at + 2].toLong() and 0xff) shl 8) or (bytes[at + 3].toLong() and 0xff)
            at += 4
            if (size <= 0 || size > bytes.size - at) {
                throw IllegalArgumentException("未知 H.264 封装")
            }
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(bytes, at, size.toInt())
            at += size.toInt()
        }
        return out.toByteArray()
    }

    @JvmStatic
    fun hasNal(b: ByteArray, type: Int): Boolean {
        var i = 0
        while (i < b.size - 3) {
            val prefix = startLength(b, i)
            if (prefix > 0 && i + prefix < b.size && (b[i + prefix].toInt() and 0x1f) == type) {
                return true
            }
            i++
        }
        return false
    }

    @JvmStatic
    fun join(a: ByteArray, b: ByteArray): ByteArray {
        val c = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, c, 0, a.size)
        System.arraycopy(b, 0, c, a.size, b.size)
        return c
    }

    private fun startLength(b: ByteArray, i: Int): Int {
        if (i + 2 < b.size && b[i] == 0.toByte() && b[i + 1] == 0.toByte()) {
            if (b[i + 2] == 1.toByte()) {
                return 3
            }
            if (i + 3 < b.size && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) {
                return 4
            }
        }
        return 0
    }

    // ---------------------------------------------------------------- 台铃 / 极核 PXC

    data class PxcMessage(val command: Int, val payload: ByteArray)
    data class PxcAux(val command: Int, val token: Int, val payload: ByteArray)

    @JvmStatic
    fun readExact(input: java.io.InputStream, size: Int): ByteArray {
        val b = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = input.read(b, off, size - off)
            if (n < 0) {
                throw java.io.EOFException("仪表连接已关闭")
            }
            off += n
        }
        return b
    }

    @JvmStatic
    fun pxcRead(input: java.io.InputStream): PxcMessage {
        val h = ByteBuffer.wrap(readExact(input, 16)).order(ByteOrder.LITTLE_ENDIAN)
        val command = h.int
        val size = h.int
        val check = h.int
        val reserved = h.int
        if (size < 16 || size > 65536 || check != (command xor size) || reserved != 0) {
            throw java.io.IOException("PXC 控制帧格式不匹配，命令 0x" + Integer.toHexString(command))
        }
        return PxcMessage(command, readExact(input, size - 16))
    }

    @JvmStatic
    fun pxcMessage(command: Int, json: String?): ByteArray {
        val payload = json?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
        val size = 16 + payload.size
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(command).putInt(size).putInt(command xor size).putInt(0).put(payload)
        return b.array()
    }

    @JvmStatic
    fun aux(command: Int, token: Int, payload: ByteArray?): ByteArray {
        val size = payload?.size ?: 0
        val b = ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(command.toShort()).putShort(size.toShort()).putInt(token)
        if (size > 0) {
            b.put(payload!!)
        }
        return b.array()
    }

    @JvmStatic
    fun readAux(input: java.io.InputStream): PxcAux {
        val b = ByteBuffer.wrap(readExact(input, 8)).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.short.toInt() and 0xffff
        val size = b.short.toInt() and 0xffff
        val token = b.int
        if (size > 8192) {
            throw java.io.IOException("仪表配套帧超出支持长度")
        }
        return PxcAux(command, token, readExact(input, size))
    }

    @JvmStatic
    fun writeJpeg(output: java.io.OutputStream, jpeg: ByteArray) {
        if (jpeg.size < 4 || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte() ||
            jpeg[jpeg.size - 2] != 0xff.toByte() || jpeg[jpeg.size - 1] != 0xd9.toByte()
        ) {
            throw java.io.IOException("JPEG 帧不完整")
        }
        output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(jpeg.size).array())
        output.write(jpeg)
        output.flush()
    }

    @JvmStatic
    fun pxcFeedback(b: ByteArray): Boolean =
        b.size == 8 && ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).long == 0x72L

    @JvmStatic
    fun auxSize(head: ByteArray): Int {
        if (head.size != 8) {
            throw java.io.IOException("仪表配套通道头部长度不符")
        }
        val h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val packed = h.int
        val reserved = h.int
        val size = packed ushr 16
        if ((packed and 0xffff) != 16 || reserved != 0 || size < 32 || size > 4096) {
            throw java.io.IOException("仪表配套通道头部与协议不符")
        }
        return size
    }

    @JvmStatic
    fun hex(p: ByteArray, max: Int): String {
        val b = StringBuilder()
        for (x in Arrays.copyOf(p, Math.min(max, p.size))) {
            b.append(String.format("%02x ", x.toInt() and 0xff))
        }
        return b.toString().trim()
    }
}
