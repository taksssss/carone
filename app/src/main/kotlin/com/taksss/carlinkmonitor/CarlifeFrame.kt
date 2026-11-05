package com.taksss.carlinkmonitor

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

/**
 * CarLife+ 帧：两种头长的统一读写。
 *
 * ```
 * 8 字节头（CMD / TOUCH / DATA）
 *   [0..1] bodyLength  u16  大端
 *   [2..3] reserved    u16  大端（写 0）
 *   [4..7] messageId   u32  大端
 *
 * 12 字节头（VIDEO / MEDIA / TTS / VR）
 *   [0..3]  bodyLength u32  大端
 *   [4..7]  timestamp  u32  大端
 *   [8..11] messageId  u32  大端
 * ```
 *
 * 注意 8 字节头的消息号是 **u32**（例如 CMD 的能力上报 0x18052），
 * 不是 u16 —— 这一点很容易看错，看错就发不出控制消息。
 *
 * 读帧顺序固定为「整头 → 校验长度 → 整 body」，与 Car+ 的封装一致；
 * 长度越界一律拒绝，避免把异常流读成巨块内存。
 */
class CarlifeFrame(
    @JvmField val channel: CarlifeChannel,
    @JvmField val messageId: Int,
    @JvmField val timestamp: Long,
    @JvmField val sequence: Long,
    body: ByteArray?
) {

    @JvmField
    val body: ByteArray = body ?: ByteArray(0)

    /**
     * 整帧写进 `out` 并 flush。
     *
     * `@Throws` 是给 **Java 调用点**看的那种注解：Kotlin 本身没有受检异常，
     * 不标的话 Java 侧的 `catch (IOException)` 会变成「try 里没东西抛它」而编译失败，
     * 更要紧的是 Java 读者会以为这里不会失败。
     */
    @Throws(IOException::class)
    fun write(out: OutputStream, reserved: Long) {
        out.write(toBytes(reserved))
        out.flush()
    }

    /**
     * 把一帧编码成字节，**不碰 I/O**。
     *
     * 存在的理由：Android 会把「主线程写 socket」直接判成
     * `NetworkOnMainThreadException` 杀掉进程。所以主线程（触摸事件）只能拿到
     * 编好的字节、扔进队列，真正的 `write()` 由发送线程去做。
     */
    fun toBytes(reserved: Long): ByteArray {
        val buf = ByteArray(channel.headerSize + body.size)
        if (channel.isEightByteHeader()) {
            if (body.size > 0xffff) {
                // 8 字节头的长度字段是 u16，塞不下就是编码错误 —— 这种属于代码 bug，
                // 不能当成网络错误悄悄吞掉，所以用运行时异常炸在调用点。
                throw IllegalArgumentException("8-byte header body too large: " + body.size)
            }
            putU16(buf, 0, body.size)
            putU16(buf, 2, (reserved and 0xffff).toInt())
            putU32(buf, 4, messageId.toLong() and 0xffffffffL)
        } else {
            putU32(buf, 0, body.size.toLong())
            putU32(buf, 4, if (timestamp == 0L) nowSeconds() else timestamp)
            putU32(buf, 8, messageId.toLong() and 0xffffffffL)
        }
        System.arraycopy(body, 0, buf, channel.headerSize, body.size)
        return buf
    }

    fun describe(): String =
        "$channel id=0x" + Integer.toHexString(messageId) +
            " len=" + body.size +
            (if (timestamp != 0L) " ts=$timestamp" else "") +
            (if (sequence != 0L) " seq=$sequence" else "")

    /**
     * 帧读到一半就停住了 —— 长度字段和真实字节对不上。
     *
     * 它和 [SocketTimeoutException] 必须分开：后者是「这条通道很安静」
     * （TOUCH/DATA 常年没人说话），前者是「已经吃掉半个帧，剩下的永远不会来」。
     * 后者的处理只有一个：关掉这条通道，否则它从此「字节在涨、一帧不出」。
     */
    class StalledException(msg: String) : IOException(msg)

    companion object {
        /** 帧内允许的停顿：超过这个时长还是半个帧，就认定解析错位。（自测会临时调小它） */
        @JvmField
        @Volatile
        var stallMs: Long = 20_000L

        @JvmStatic
        fun of(ch: CarlifeChannel, msgId: Int, body: ByteArray?): CarlifeFrame =
            CarlifeFrame(ch, msgId, 0L, 0L, body)

        /** @return 读到流末尾返回 null。 */
        @JvmStatic
        @Throws(IOException::class)
        fun read(input: InputStream, ch: CarlifeChannel): CarlifeFrame? {
            val head = ByteArray(ch.headerSize)
            val first = input.read()
            if (first < 0) {
                return null
            }
            head[0] = first.toByte()
            readFully(input, head, 1, head.size - 1)

            val len: Long
            val msgId: Int
            var ts = 0L
            var seq = 0L
            if (ch.isEightByteHeader()) {
                len = u16(head, 0).toLong()
                msgId = u32(head, 4).toInt()
                seq = u16(head, 2).toLong()   // 保留位，原样带回便于日志
            } else {
                len = u32(head, 0)
                ts = u32(head, 4)
                msgId = u32(head, 8).toInt()
            }
            if (len < 0 || len > ch.maxBody) {
                throw IOException(
                    "body length exceeds channel limit: " + len +
                        " > " + ch.maxBody + " on " + ch
                )
            }
            val body = ByteArray(len.toInt())
            readFully(input, body, 0, body.size)
            return CarlifeFrame(ch, msgId, ts, seq, body)
        }

        private fun nowSeconds(): Long = (System.currentTimeMillis() / 1000L) and 0xffffffffL

        @JvmStatic
        @Throws(IOException::class)
        fun readFully(input: InputStream, dst: ByteArray, off: Int, len: Int) {
            var done = 0
            var lastProgress = System.currentTimeMillis()
            while (done < len) {
                try {
                    val n = input.read(dst, off + done, len - done)
                    if (n < 0) {
                        throw EOFException("truncated CarLife frame")
                    }
                    done += n
                    lastProgress = System.currentTimeMillis()
                } catch (te: SocketTimeoutException) {
                    // 帧内不能「重来」：已经吃掉的字节接不回帧头，只能接着等。
                    // 但也不能无限等 —— 超过 stallMs 就说明长度字段是假的。
                    val stalled = System.currentTimeMillis() - lastProgress
                    if (stalled < stallMs) {
                        continue
                    }
                    throw StalledException(
                        "frame stalled for " + stalled + "ms (got " + done + "/" + len + "B)"
                    )
                }
            }
        }

        @JvmStatic
        fun u16(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

        @JvmStatic
        fun u32(b: ByteArray, off: Int): Long =
            ((b[off].toLong() and 0xff) shl 24) or
                ((b[off + 1].toLong() and 0xff) shl 16) or
                ((b[off + 2].toLong() and 0xff) shl 8) or
                (b[off + 3].toLong() and 0xff)

        @JvmStatic
        fun putU16(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 8).toByte()
            b[off + 1] = v.toByte()
        }

        @JvmStatic
        fun putU32(b: ByteArray, off: Int, v: Long) {
            b[off] = (v ushr 24).toByte()
            b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte()
            b[off + 3] = v.toByte()
        }
    }
}
