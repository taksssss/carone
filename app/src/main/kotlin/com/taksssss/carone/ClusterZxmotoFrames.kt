package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object ClusterZxmotoFrames {
    const val MIRROR_PORT = 11111
    const val MESSAGE_PORT = 11113

    /** 11 字节小端画面参数：竖屏宽高 + 横屏宽高 + fps + bitrate(Kbps)。 */
    data class Geometry(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int
    )

    fun parseGeometry(body: ByteArray, fallbackFps: Int, fallbackBitrate: Int): Geometry {
        if (body.size != 11) throw IOException("EYLink 画面参数长度无效")
        val input = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val portraitWidth = java.lang.Short.toUnsignedInt(input.short)
        val portraitHeight = java.lang.Short.toUnsignedInt(input.short)
        val landscapeWidth = java.lang.Short.toUnsignedInt(input.short)
        val landscapeHeight = java.lang.Short.toUnsignedInt(input.short)
        val hasLandscape = landscapeWidth > 0 && landscapeHeight > 0
        var width = if (hasLandscape) landscapeWidth else portraitWidth
        var height = if (hasLandscape) landscapeHeight else portraitHeight
        val fps = java.lang.Byte.toUnsignedInt(input.get())
        val bitrate = java.lang.Short.toUnsignedInt(input.short) * 1000
        width += width % 2
        height += height % 2
        if (width < 160 || height < 160 || width > 1920 || height > 1920 ||
            width.toLong() * height > 1920L * 1080 || fps == 0
        ) {
            throw IOException("EYLink 画面参数超出支持范围")
        }
        val outBitrate = if (bitrate == 0) fallbackBitrate else
            Math.max(250_000, Math.min(bitrate, 8_000_000))
        return Geometry(width, height, Math.min(fallbackFps, fps), outBitrate)
    }

    /** 尺寸/保活命令：packet(command,4) + 两个 short。 */
    fun dimensions(command: Int, width: Int, height: Int): ByteArray =
        ClusterKoveFrames.packet(command, 4)
            .putShort(width.toShort()).putShort(height.toShort()).array()

    /** EY 消息帧：0x4559 + UTF-8 长度(大端) + 保留 0 + JSON。 */
    fun messageFrame(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(10 + body.size)
            .putShort(0x4559.toShort()).putInt(body.size).putInt(0).put(body).array()
    }

    /** 对时 JSON：按仪表本地时区报 UNIX 秒。 */
    fun timeJson(nowMillis: Long, zoneOffsetHours: Int): String =
        "{\"fun\":\"time\",\"data\":{\"timeZone\":\"" + zoneOffsetHours +
            "\",\"timestamp\":\"" + nowMillis / 1000 + "\"}}"

    const val ACTIVATE_JSON = "{\"type\":\"1\",\"fun\":\"activate\"}"

    /** 心跳里带 "ver" 字段即视为一次 500RR 心跳。 */
    fun isHeartbeat(payload: ByteArray): Boolean =
        String(payload, Charsets.UTF_8).contains("\"ver\"")

    /** 500RR 视频：普通帧整帧带时间戳；含 SPS/PPS 时把参数集与图像分开封包。 */
    fun video(frame: ByteArray, milliseconds: Long): ByteArray {
        if (frame.isEmpty() || frame.size > 2 * 1024 * 1024) {
            throw IOException("张雪 500RR 视频长度无效")
        }
        if (!hasNal(frame, 7) && !hasNal(frame, 8)) {
            val prefix = startLength(frame, 0)
            if (prefix == 0 || prefix >= frame.size) throw IOException("张雪 500RR 帧格式无效")
            return ClusterKoveFrames.packet(0, frame.size + 4)
                .putInt(milliseconds.toInt()).put(frame).array()
        }
        val result = ByteArrayOutputStream()
        val picture = ByteArrayOutputStream()
        var count = 0
        var cursor = 0
        while (cursor < frame.size) {
            val prefix = startLength(frame, cursor)
            val start = cursor + prefix
            if (prefix == 0 || start >= frame.size || ++count > 256) {
                throw IOException("张雪 500RR NAL 格式无效")
            }
            var end = start + 1
            while (end < frame.size && startLength(frame, end) == 0) end++
            val type = frame[start].toInt() and 0x1f
            if (type == 7 || type == 8) {
                result.write(ClusterKoveFrames.packet(0, 4 + end - cursor)
                    .putInt(milliseconds.toInt())
                    .put(frame, cursor, end - cursor).array())
            } else {
                picture.write(frame, cursor, end - cursor)
            }
            cursor = end
        }
        if (picture.size() > 0) {
            val head = ClusterKoveFrames.packet(0, 4 + picture.size())
                .putInt(milliseconds.toInt()).array()
            result.write(head, 0, head.size)
            picture.writeTo(result)
        }
        return result.toByteArray()
    }

    private fun hasNal(frame: ByteArray, type: Int): Boolean {
        var cursor = 0
        var count = 0
        while (cursor < frame.size && count++ < 256) {
            val prefix = startLength(frame, cursor)
            if (prefix == 0) return false
            val start = cursor + prefix
            if (start >= frame.size) return false
            if ((frame[start].toInt() and 0x1f) == type) return true
            var end = start + 1
            while (end < frame.size && startLength(frame, end) == 0) end++
            cursor = end
        }
        return false
    }

    private fun startLength(b: ByteArray, i: Int): Int {
        if (i + 2 < b.size && b[i] == 0.toByte() && b[i + 1] == 0.toByte()) {
            if (b[i + 2] == 1.toByte()) return 3
            if (i + 3 < b.size && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) return 4
        }
        return 0
    }
}
