package io.github.taksssss.carone

import java.util.ArrayDeque
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 导航播报混进音乐主轨（纯逻辑，不碰 Android）：应用层合并为一条 PCM 流，避免多流触发 ROM 路由重算。
 * 音乐让路（MUSIC_DUCK）+ 软限幅 + 6ms 淡入淡出，避免相加削波与块边界「咔」声。
 */
internal class NavMix {

    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0

    /** 播报存在度 0..1，驱动音乐音量平滑过渡。 */
    private var level = 0.0

    /** 播报开始后连续静音的帧数（超过 [HOLD_MS] 就认为说完了）。 */
    private var silentFrames = 0L

    /** 48000 → 主轨采样率换算时留给下一块的小数相位（0~一步长），保证块间波形连续。 */
    private var rsPos = 0.0

    /** 起播前攒的抖动缓冲字节数（约 64ms），挡住对端 32ms 的网络抖动。 */
    private var prefillBytes = 0

    /** 设置起播前的抖动缓冲（毫秒，按 48k 双声道折算）。0 = 来一块就播。 */
    @Synchronized
    fun setPrefillMs(ms: Int) {
        prefillBytes = maxOf(0, ms) * 48000 * 4 / 1000
    }

    @Volatile
    private var pushed = 0L

    @Volatile
    private var dropped = 0L

    @Volatile
    private var mixed = 0L

    /** 被软限幅压过的样本数（涨 = 混音在削峰）。 */
    @Volatile
    private var clipped = 0L

    /** 入队 48000Hz 双声道 16bit PCM，超容量丢最旧。 */
    @Synchronized
    fun push(pcm0: ByteArray?) {
        if (pcm0 == null || pcm0.isEmpty()) {
            return
        }
        var pcm = pcm0
        pushed += pcm.size
        if (pcm.size > CAP_BYTES) {
            // 单块超上限：只留最后 CAP_BYTES 字节（播报听的是「现在说什么」）。
            val keep = CAP_BYTES and 3.inv()
            val cut = pcm.size - keep
            dropped += cut
            val tail = ByteArray(keep)
            System.arraycopy(pcm, cut, tail, 0, keep)
            pcm = tail
        }
        while (queue.isNotEmpty() && queued + pcm.size > CAP_BYTES) {
            val old = queue.pollFirst()
            if (old != null) {
                queued -= old.size
                dropped += old.size
            }
        }
        queue.addLast(pcm)
        queued += pcm.size
    }

    /** 播报是否在说话；含句间停顿（[level] 未归零），此时主轨不能变速。 */
    @Synchronized
    fun speaking(): Boolean = level > 0.001

    @Synchronized
    fun pending(): Int = queued

    /** 队列里还剩多少毫秒的播报（HUD 用：这个数一直很大 = 混音被卡住了）。 */
    @Synchronized
    fun pendingMs(): Int = queued / (48000 * 4 / 1000)

    @Synchronized
    fun clear() {
        queue.clear()
        queued = 0
        rsPos = 0.0
        level = 0.0
        silentFrames = 0
    }

    /**
     * 取够 [dstFrames] 帧并转到主轨采样率/声道。
     * 48000/立体声原样搬；其余按 [rsPos] 续接小数相位做线性插值，数据不足时退回相位 0。
     */
    private fun pull(dstFrames: Int, dstRate: Int, dstCh: Int): ByteArray {
        val fast = dstRate == 48000 && dstCh == 2
        val step = if (fast) 1.0 else 48000.0 / dstRate
        // 按帧取量而非毫秒凑字节：奇数字节会让后续样本高低字节错位，变成一片噪声。
        val needFrames = if (fast) {
            dstFrames
        } else {
            // 多要两帧：插值要用到 i0 与 i0+1，而且块尾要留一帧给下一块的相位
            (rsPos + (dstFrames - 1) * step).toInt() + 2
        }
        var want = min(needFrames * 4, queued)
        want = want and 3.inv()
        if (want < 8) {
            rsPos = 0.0
            return ByteArray(0)
        }
        val src = ByteArray(want)
        var off = 0
        while (off < want && queue.isNotEmpty()) {
            val b = queue.peekFirst()
            val n = min(b.size, want - off)
            System.arraycopy(b, 0, src, off, n)
            off += n
            queued -= n
            queue.pollFirst()
            if (n < b.size) {
                // 只取走一部分：剩下的挪到新数组里留在队头
                val rest = ByteArray(b.size - n)
                System.arraycopy(b, n, rest, 0, rest.size)
                queue.addFirst(rest)
            }
        }
        val frames = want / 4
        if (fast) {
            rsPos = 0.0
            return src
        }
        // 够不够插出这么多帧？不够就退回「从 0 相位重来」的老路
        val maxOut = ((frames - 2 - rsPos) / step).toInt() + 1
        if (maxOut < dstFrames) {
            rsPos = 0.0
            return Resample.convert(src, 48000, 2, dstRate, dstCh) ?: ByteArray(0)
        }
        val out = ByteArray(dstFrames * dstCh * 2)
        for (j in 0 until dstFrames) {
            val pos = rsPos + j * step
            val i0 = pos.toInt()
            val f = pos - i0
            val l = lerp(at48(src, i0, 0), at48(src, i0 + 1, 0), f)
            val r = lerp(at48(src, i0, 1), at48(src, i0 + 1, 1), f)
            val base = j * dstCh * 2
            if (dstCh == 1) {
                put16(out, base, (l + r) / 2)
            } else {
                put16(out, base, l)
                put16(out, base + 2, r)
            }
        }
        // 记下这一块走到的位置：整数帧算「已消费」，小数留给下一块
        val next = rsPos + dstFrames * step
        val consumed = next.toInt()
        rsPos = next - consumed
        if (consumed < frames) {
            val rest = ByteArray((frames - consumed) * 4)
            System.arraycopy(src, consumed * 4, rest, 0, rest.size)
            queue.addFirst(rest)
            queued += rest.size
        }
        return out
    }

    /** 读 48000 双声道缓冲里的一个样本（有符号 16bit）。 */
    private fun at48(src: ByteArray, frame: Int, ch: Int): Int {
        val off = (frame * 2 + ch) * 2
        if (off < 0 || off + 1 >= src.size) {
            return 0
        }
        return (((src[off + 1].toInt() and 0xff) shl 8) or (src[off].toInt() and 0xff)).toShort().toInt()
    }

    private fun lerp(a: Int, b: Int, f: Double): Int = (a + (b - a) * f).roundToInt()

    @Synchronized
    fun resetStats() {
        pushed = 0
        dropped = 0
        mixed = 0
        clipped = 0
    }

    /** 已经混进主轨的字节数（≈「真的放出去了多少」）。 */
    fun mixed(): Long = mixed

    fun dropped(): Long = dropped

    fun pushed(): Long = pushed

    /** 软限幅压过的样本数。涨 = 混音在削峰，但已被平滑压缩，不会硬削波破音。 */
    fun clipped(): Long = clipped

    /**
     * 把导航数据（音乐让路+软限幅+淡入淡出）叠加进 `dst`，就地改写。
     * @param dst 主轨 PCM（会被改写）
     * @param dstRate 主轨采样率
     * @param dstCh 主轨声道数
     * @return 实际叠加的字节数（0 = 无播报）
     */
    @Synchronized
    fun mixInto(dst: ByteArray?, dstRate: Int, dstCh: Int): Int {
        if (dstRate <= 0 || (dstCh != 1 && dstCh != 2)) {
            return 0
        }
        val frame = dstCh * 2                       // 一个采样帧的字节数
        if (dst == null || dst.size < frame) {
            return 0
        }
        val dstFrames = dst.size / frame
        if (dstFrames <= 0) {
            return 0
        }
        if (level <= 0 && queued < prefillBytes) {
            // 起播前先攒够抖动缓冲：见 [prefillBytes]
            return 0
        }
        if (queued <= 0) {
            // 队列瞬时为空不等于播报结束：按 HOLD_MS 保持让路，避免音量每 32ms 起伏。
            if (level <= 0) {
                return 0
            }
            silentFrames += dstFrames
            if (silentFrames > holdFrames(dstRate)) {
                return release(dst, dstRate, dstCh, frame)
            }
            applyGain(dst, 0, dstFrames, frame, dstCh, level)
            return 0
        }
        val navArr = pull(dstFrames, dstRate, dstCh)
        if (navArr.isEmpty()) {
            return 0
        }
        val nFrames = min(dstFrames, navArr.size / frame)
        // 静音块也要继续让路（但不加播报），否则音乐音量每 32ms 在 100%↔30% 间跳。
        val voice = nFrames > 0 && audible(navArr, nFrames, frame)
        if (!voice) {
            silentFrames += dstFrames
            if (level <= 0) {
                return 0                      // 从来没开始播，主轨一个字节都不碰
            }
            if (silentFrames > holdFrames(dstRate)) {
                // 连续静音超过 HOLD：这段播报结束了，把音乐慢慢放回去
                return release(dst, dstRate, dstCh, frame)
            }
            // 还在播报里的一段停顿：保持让路，不加播报
            applyGain(dst, 0, dstFrames, frame, dstCh, level)
            return 0
        }
        silentFrames = 0
        val fadeFrames = maxOf(1, dstRate * FADE_MS / 1000)
        val step = 1.0 / fadeFrames
        val duckSpan = 1.0 - MUSIC_DUCK
        var clip = 0L
        for (j in 0 until nFrames) {
            // 只做淡入；淡出交给 release()，否则每 32ms 淡出一次会变 187Hz 颤音。
            if (level < 1.0) {
                level = min(1.0, level + step)
            }
            val lv = level
            val mg = 1.0 - lv * duckSpan          // 音乐：1 → MUSIC_DUCK
            val ng = NAV_GAIN * lv                // 播报：0 → NAV_GAIN
            val base = j * frame
            for (c in 0 until dstCh) {
                val p = base + c * 2
                val a = s16(dst, p)
                val b = s16(navArr, p)
                val v = (a * mg + b * ng).roundToInt()
                val lim = softLimit(v)
                if (lim != v) {
                    clip++
                }
                put16(dst, p, lim)
            }
        }
        if (clip > 0) {
            clipped += clip
        }
        // 块尾音乐比播报长时也要保持让路，避免同一块内音量跳变。
        applyGain(dst, nFrames, dstFrames, frame, dstCh, level)
        mixed += nFrames * frame
        return nFrames * frame
    }

    /** 只调音量（不加播报）：把 `[from, to)` 这段音乐乘上 `mg`。 */
    private fun applyGain(dst: ByteArray, from: Int, to: Int, frame: Int, dstCh: Int, level: Double) {
        val mg = 1.0 - level * (1.0 - MUSIC_DUCK)
        if (mg >= 0.9999) {
            return
        }
        for (j in from until to) {
            val base = j * frame
            for (c in 0 until dstCh) {
                val p = base + c * 2
                put16(dst, p, (s16(dst, p) * mg).roundToInt())
            }
        }
    }

    /**
     * 播报结束：把音乐音量从 duck 平滑放回 1.0；level<=0 时不动 dst。
     * @return 恒为 0（没有叠加数据，调用方无需记账）
     */
    /** 「多久没有新数据就算这段播报说完了」。 */
    private fun holdFrames(rate: Int): Long = maxOf(1, rate * HOLD_MS / 1000).toLong()

    private fun release(dst: ByteArray, dstRate: Int, dstCh: Int, frame: Int): Int {
        if (level <= 0) {
            return 0
        }
        val frames = dst.size / frame
        val rampFrames = maxOf(1, dstRate * RELEASE_MS / 1000)
        val step = 1.0 / rampFrames
        val duckSpan = 1.0 - MUSIC_DUCK
        for (j in 0 until frames) {
            level = maxOf(0.0, level - step)
            if (level <= 0) {
                break                                // 已经满幅，后面不用再算
            }
            val mg = 1.0 - level * duckSpan
            val base = j * frame
            for (c in 0 until dstCh) {
                val p = base + c * 2
                put16(dst, p, (s16(dst, p) * mg).roundToInt())
            }
        }
        return 0
    }

    companion object {
        /** 播报时音乐压到 0.30（约 -10.5dB）。 */
        const val MUSIC_DUCK = 0.30

        /** 播报自身增益：留约 1dB 余量，别顶到 0dBFS。 */
        const val NAV_GAIN = 0.90

        /** 淡入时长（ms），避免 0→满幅瞬跳的「咔」声。 */
        const val FADE_MS = 6

        /** 静音多久算播报结束（ms）：导航约一半块是静音，不能遇到静音就恢复音量。 */
        const val HOLD_MS = 600

        /** 播报结束后音乐恢复满幅的时长（ms）。 */
        const val RELEASE_MS = 250

        /** 软限幅起点：正常电平（< -2dBFS）完全不动，只有峰值才被压。 */
        const val KNEE = 26000

        /** 播报队列上限 1200ms，兜住主轨换格式/重建时约 1 秒的混音停顿。 */
        private const val CAP_BYTES = 48000 * 2 * 2 * 1200 / 1000

        /** 这段里有没有人声：每 8 帧抽一个样本看峰值，阈值 256（约 -42dBFS）以下视为静音。 */
        private fun audible(nav: ByteArray, nFrames: Int, frame: Int): Boolean {
            var j = 0
            while (j < nFrames) {
                val p = j * frame
                val v = s16(nav, p)
                if (v > 256 || v < -256) {
                    return true
                }
                j += 8
            }
            return false
        }

        /** 软限幅：KNEE 以下原样通过，以上按 y=x/(1+x) 平滑压到 32767（硬钳位会引入高频谐波）。 */
        private fun softLimit(v: Int): Int {
            if (v > KNEE) {
                val over = v - KNEE
                val room = 32767 - KNEE
                return KNEE + ((room.toLong() * over) / (over + room)).toInt()
            }
            if (v < -KNEE) {
                val over = -v - KNEE
                val room = 32767 - KNEE
                return -(KNEE + ((room.toLong() * over) / (over + room)).toInt())
            }
            return v
        }

        private fun s16(b: ByteArray, off: Int): Int =
            (((b[off + 1].toInt() and 0xff) shl 8) or (b[off].toInt() and 0xff)).toShort().toInt()

        private fun put16(b: ByteArray, off: Int, v: Int) {
            val s = v.coerceIn(-32768, 32767).toShort()
            b[off] = (s.toInt() and 0xff).toByte()
            b[off + 1] = ((s.toInt() shr 8) and 0xff).toByte()
        }
    }
}
