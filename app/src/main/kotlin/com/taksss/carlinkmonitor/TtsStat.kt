package com.taksss.carlinkmonitor

import java.util.LinkedHashMap
import kotlin.math.roundToLong

/**
 * TTS 通道载荷的**取证统计** —— 不改播放，只回答「这块数据到底长什么样」。
 *
 * **为什么需要它**：导航播报的参数帧（采样率/声道/位深）在真机日志里从来没出现过，
 * 于是第二条 AudioTrack 一直是「按猜的格式往里灌」。猜错的后果分得清、但现象难分：
 * ```
 * 采样率猜大 → 声卡喝水比数据快 → 周期性欠载 → 一抽一抽的卡顿
 * 载荷带帧头 → 每块的头被当成音频样本 → 咔哒声、音量忽大忽小
 * 载荷根本不是 PCM（文本/编码流） → 一片噪声，rms 也不正常
 * ```
 *
 * 这三件事用**块长度与间隔**就能分开，不需要听：
 * ```
 * 定长块 + 间隔稳定 + 首 2 字节不恒定   → 裸 PCM 按固定大小分包（1024/2048…）
 * 定长块 + 首 2~4 字节恒定              → 有帧头（magic），要剥
 * 变长块                                 → 容器/编码流（AAC/Opus/protobuf），压根不该按 PCM 播
 * ```
 *
 * 纯逻辑、不依赖 Android —— 自测能直接喂数据验证判定。
 */
internal class TtsStat {

    /** 长度只记前 8 种，剩下的记成「其它」—— 直方图够看就行，不做无限表。 */
    private val lenHist = LinkedHashMap<Int, Int>()
    private var otherKind = 0

    private var blocks = 0L
    private var bytes = 0L
    private var minLen = Int.MAX_VALUE
    private var maxLen = 0

    private var firstAt = 0L
    private var lastAt = 0L
    private var gapSum = 0L
    private var gapMax = 0L
    private var gapN = 0

    /** 首 2 字节是否恒定（有帧头的最强信号）。 */
    private var first2 = -1
    private var first2Stable = true

    /** 首 4 字节是否恒定（8/16 字节头常见的 magic + 长度 = 前 4 字节里有一段固定）。 */
    private var first4 = -1
    private var first4Stable = true

    private var rmsSum = 0L
    private var rmsMax = 0L

    fun add(len: Int, body: ByteArray, rms: Double, now: Long) {
        if (len <= 0) {
            return
        }
        blocks++
        bytes += len
        if (len < minLen) {
            minLen = len
        }
        if (len > maxLen) {
            maxLen = len
        }
        // 一次取值再判断：`containsKey` + `get` 是两次查找，而且第二次为了过类型检查
        // 还得写 `!!`。
        val seen = lenHist[len]
        if (seen != null) {
            lenHist[len] = seen + 1
        } else if (lenHist.size < MAX_LEN_KINDS) {
            lenHist[len] = 1
        } else {
            otherKind++
        }
        if (firstAt == 0L) {
            firstAt = now
        } else {
            val g = now - lastAt
            if (g > 0) {
                gapSum += g
                gapN++
                if (g > gapMax) {
                    gapMax = g
                }
            }
        }
        lastAt = now
        rmsSum += rms.toLong()
        if (rms > rmsMax) {
            rmsMax = rms.toLong()
        }
        // 首 2 / 首 4 字节的稳定性：先记第一块，之后只要有一块不同就判「不恒定」。
        // 有帧头的载荷（magic + 长度）在这里必然露馅。
        val f2 = if (body.size >= 2) (((body[0].toInt() and 0xff) shl 8) or (body[1].toInt() and 0xff)) else -1
        val f4 = if (body.size >= 4) CarlifeFrame.u32(body, 0).toInt() else -1
        if (first2 == -1) {
            first2 = f2
            first4 = f4
        } else {
            if (f2 != first2) {
                first2Stable = false
            }
            if (f4 != first4) {
                first4Stable = false
            }
        }
    }

    fun reset() {
        lenHist.clear()
        otherKind = 0
        blocks = 0
        bytes = 0
        minLen = Int.MAX_VALUE
        maxLen = 0
        firstAt = 0
        lastAt = 0
        gapSum = 0
        gapMax = 0
        gapN = 0
        first2 = -1
        first2Stable = true
        first4 = -1
        first4Stable = true
        rmsSum = 0
        rmsMax = 0
    }

    fun blocks(): Long = blocks

    /** 最常见的那种长度（样本 1 块时就是它自己）。 */
    fun commonLen(): Int {
        var best = 0
        var bestN = -1
        for ((k, v) in lenHist) {
            if (v > bestN) {
                bestN = v
                best = k
            }
        }
        return best
    }

    /** 最常见长度占全部块的比例。≈1 就是「定长分包」。 */
    fun fixedRatio(): Double {
        if (blocks < 4) {
            return 0.0
        }
        var bestN = 0
        for (v in lenHist.values) {
            if (v > bestN) {
                bestN = v
            }
        }
        return bestN.toDouble() / blocks
    }

    /** 首 2 字节在块间恒定（magic / 固定头）。 */
    fun headStable(): Boolean = blocks >= 4 && first2Stable && first2 >= 0

    /** 前 2 字节的十六进制，例如 `3c00`；没样本返回 `?`。 */
    fun first2Hex(): String {
        if (first2 < 0) {
            return "?"
        }
        return String.format("%02x%02x", (first2 shr 8) and 0xff, first2 and 0xff)
    }

    /** 实测字节速率（按首末块时间跨），KB/s。 */
    fun kbPerSec(): Double {
        if (blocks < 2 || firstAt == 0L || lastAt <= firstAt) {
            return 0.0
        }
        // 用「块数 × 长度 / 时间跨」会漏掉最后一块的时长，但趋势足够判断格式
        return bytes * 1000.0 / (lastAt - firstAt) / 1024.0
    }

    /** 平均块间隔，ms。 */
    fun gapMs(): Double = if (gapN == 0) 0.0 else gapSum.toDouble() / gapN

    /**
     * 判定：这块数据像什么。
     *
     * @return 一句给人看的话，直接进日志/HUD
     */
    fun verdict(): String {
        if (blocks == 0L) {
            return "no data yet"
        }
        if (blocks < 4) {
            return "too few samples (" + blocks + " blocks)"
        }
        val fixed = fixedRatio() >= 0.8
        val sb = StringBuilder()
        if (fixed) {
            sb.append("fixed length ").append(commonLen()).append("B")
            if (headStable()) {
                sb.append(", first 2 bytes always 0x").append(first2Hex())
                    .append(" -> framed, the header has to be stripped")
            } else {
                sb.append(", first 2 bytes vary -> looks like raw PCM packets")
            }
        } else {
            sb.append("variable length ").append(minLen).append('~').append(maxLen).append("B")
                .append(" -> looks like a container/coded stream, not raw PCM")
        }
        sb.append("; ").append(kbPerSec().roundToLong()).append("KB/s")
        if (gapN > 0) {
            sb.append(", interval about ").append(gapMs().roundToLong()).append("ms")
        }
        return sb.toString()
    }

    /** 一行紧凑摘要（HUD 用）。 */
    fun summary(): String {
        if (blocks == 0L) {
            return "no data"
        }
        return "$blocks blocks / ${bytes}B | " + verdict()
    }

    /** 平均 rms。 */
    fun rmsAvg(): Long = if (blocks == 0L) 0 else rmsSum / blocks

    fun rmsMax(): Long = rmsMax

    /** 长度直方图（日志用，最多 8 项 + 其它）。 */
    fun histText(): String {
        if (lenHist.isEmpty()) {
            return "none"
        }
        val sb = StringBuilder()
        for ((k, v) in lenHist) {
            if (sb.isNotEmpty()) {
                sb.append(' ')
            }
            sb.append(k).append('B').append('x').append(v)
        }
        if (otherKind > 0) {
            sb.append(" other x").append(otherKind)
        }
        return sb.toString()
    }

    companion object {
        private const val MAX_LEN_KINDS = 8
    }
}
