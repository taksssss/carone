package io.github.taksssss.carone

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

/**
 * CarLife+ 帧读写：8 字节头（CMD/TOUCH/DATA，body u16 + 保留位 u16 + messageId u32）与
 * 12 字节头（VIDEO/MEDIA/TTS/VR，body u32 + timestamp u32 + messageId u32），均大端。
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

    /** 整帧写入 out 并 flush；@Throws 便于 Java 侧 catch IOException。 */
    @Throws(IOException::class)
    fun write(out: OutputStream, reserved: Long) {
        out.write(toBytes(reserved))
        out.flush()
    }

    /** 编码为字节但不碰 I/O：主线程只入队字节，由发送线程 write()。 */
    fun toBytes(reserved: Long): ByteArray {
        val buf = ByteArray(channel.headerSize + body.size)
        if (channel.isEightByteHeader()) {
            if (body.size > 0xffff) {
                // u16 塞不下是编码 bug，直接抛异常而非当网络错误吞掉。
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

    /** 帧读到一半停住（长度字段与字节不符），须关闭该通道。 */
    class StalledException(msg: String) : IOException(msg)

    companion object {
        /** 帧内停顿上限（ms），超过则认定解析错位。 */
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
                    // 超时不能重来（已吃字节接不回帧头），但超过 stallMs 即判解析错位。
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
