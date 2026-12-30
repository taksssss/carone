package com.taksssss.carone

/**
 * CarLife 0x10035 / 0x10036 媒体信息纯逻辑解析（不碰网络、不碰 Activity）。
 *
 * 字段定义见官方接入指南 13.2 / 13.3 与 carlife_pc_tool/protocol/proto_codec.py：
 *   CarlifeMediaInfo { source=1, song=2, artist=3, album=4, albumArt=5(bytes),
 *                      duration=6(秒), playlistNum=7, songId=8, mode=9 }
 *   CarlifeMediaProgressBar { progressBar=1(毫秒) }
 *
 * CMD body 到这儿之前已经被 [CarlifePlusLink] 用内容密钥解成明文。
 */
data class CarlifeMediaInfo(
    val source: String = "",
    val song: String = "",
    val artist: String = "",
    val album: String = "",
    val art: ByteArray? = null,
    val durationSec: Int = 0,
    val playlistNum: Int = 0,
    val songId: String = "",
    val mode: Int = -1
) {
    companion object {

        /** 解析 0x10035；截断/非法包返回 null，不让半包污染媒体面板。 */
        @JvmStatic
        fun parse(body: ByteArray?): CarlifeMediaInfo? {
            if (body == null || body.isEmpty()) {
                return null
            }
            var source = ""
            var song = ""
            var artist = ""
            var album = ""
            var art: ByteArray? = null
            var duration = 0
            var playlist = 0
            var songId = ""
            var mode = -1
            var seen = false
            var i = 0
            while (i < body.size) {
                val tag = varint(body, i) ?: break
                i = tag.second
                val field = (tag.first ushr 3).toInt()
                val wire = (tag.first and 7).toInt()
                if (field <= 0) {
                    break
                }
                if (wire == 0) {
                    val v = varint(body, i) ?: break
                    i = v.second
                    when (field) {
                        6 -> duration = v.first.toInt()
                        7 -> playlist = v.first.toInt()
                        9 -> mode = v.first.toInt()
                        else -> Unit
                    }
                    seen = true
                    continue
                }
                if (wire != 2) {
                    break
                }
                val len = varint(body, i) ?: break
                i = len.second
                val n = len.first.toInt()
                if (n < 0 || i + n > body.size) {
                    break
                }
                val bytes = body.copyOfRange(i, i + n)
                i += n
                when (field) {
                    1 -> source = utf8(bytes)
                    2 -> song = utf8(bytes)
                    3 -> artist = utf8(bytes)
                    4 -> album = utf8(bytes)
                    5 -> art = bytes
                    8 -> songId = utf8(bytes)
                    else -> Unit
                }
                seen = true
            }
            if (!seen || (song.isEmpty() && artist.isEmpty() && album.isEmpty() && art == null)) {
                return null
            }
            return CarlifeMediaInfo(source, song, artist, album, art,
                    duration, playlist, songId, mode)
        }

        /** 解析 0x10036 播放进度（毫秒）；非法包返回 -1。 */
        @JvmStatic
        fun parseProgress(body: ByteArray?): Int {
            if (body == null || body.isEmpty()) {
                return -1
            }
            var i = 0
            while (i < body.size) {
                val tag = varint(body, i) ?: return -1
                i = tag.second
                val field = (tag.first ushr 3).toInt()
                val wire = (tag.first and 7).toInt()
                if (wire == 0) {
                    val v = varint(body, i) ?: return -1
                    i = v.second
                    if (field == 1) {
                        return v.first.toInt()
                    }
                } else if (wire == 2) {
                    val len = varint(body, i) ?: return -1
                    i = len.second
                    val n = len.first.toInt()
                    if (n < 0 || i + n > body.size) {
                        return -1
                    }
                    i += n
                } else {
                    return -1
                }
            }
            return -1
        }

        /** 返回 [值, 下一个下标]；超过 5 字节或半截 varint 一律失败。 */
        private fun varint(b: ByteArray, from: Int): Pair<Long, Int>? {
            var value = 0L
            var shift = 0
            var i = from
            while (i < b.size && shift < 35) {
                val c = b[i].toInt() and 0xff
                i++
                value = value or (((c and 0x7f).toLong()) shl shift)
                if (c and 0x80 == 0) {
                    return value to i
                }
                shift += 7
            }
            return null
        }

        private fun utf8(b: ByteArray): String = try {
            String(b, Charsets.UTF_8)
        } catch (e: Throwable) {
            ""
        }
    }
}
