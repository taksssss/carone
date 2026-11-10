package com.taksss.carlinkmonitor

import kotlin.math.roundToInt

/**
 * PCM16 重采样 + 声道变换（纯逻辑，可测）。
 *
 * **为什么非做不可**：CarLife 的两路音频格式天生不一样 ——
 * MEDIA（音乐）是 **48000Hz 双声道**，TTS（导航播报）是 **16000Hz 单声道**。
 * 如果两条轨各按各的采样率开，AudioFlinger 就得在混音时替其中一条重采样，
 * 有些车机 HAL 在这时会重配输出流，主轨（音乐）听起来就「不对劲」——
 * 而我们的数据统计一切正常（写入量在涨、欠载 0）。
 *
 * 所以在应用层把播报统一搬成 **48000Hz 双声道**再进声卡：两条轨采样率一致，
 * 混音器不需要做任何额外的事。
 */
internal object Resample {

    /**
     * 把 16bit PCM 转成目标采样率/声道数。
     *
     * 采样率用线性插值（语音完全够用，且比「重复样本」少一层金属感），
     * 声道：单→双复制、双→单取平均。
     *
     * @return 格式已一致时**原样返回入参**（不做拷贝）
     */
    @JvmStatic
    fun convert(src: ByteArray?, inRate0: Int, inCh0: Int, outRate: Int, outCh0: Int): ByteArray? {
        if (src == null || src.size < 2) {
            return src
        }
        var inRate = inRate0
        var inCh = inCh0
        var outCh = outCh0
        if (inRate <= 0) {
            inRate = outRate
        }
        if (inCh < 1 || inCh > 2) {
            inCh = 1
        }
        if (outCh < 1 || outCh > 2) {
            outCh = 2
        }
        val inFrames = src.size / (2 * inCh)
        if (inFrames <= 0) {
            return ByteArray(0)
        }
        if (inRate == outRate && inCh == outCh) {
            return src
        }
        var outFrames = (inFrames.toLong() * outRate / inRate).toInt()
        if (outFrames <= 0) {
            outFrames = 1
        }
        val dst = ByteArray(outFrames * outCh * 2)
        for (j in 0 until outFrames) {
            val pos = j.toDouble() * inRate / outRate
            var i0 = pos.toInt()
            if (i0 >= inFrames) {
                i0 = inFrames - 1
            }
            val i1 = if (i0 + 1 < inFrames) i0 + 1 else i0
            val f = pos - i0
            for (oc in 0 until outCh) {
                val v: Int = if (inCh == 1) {
                    lerp(at(src, i0, 0, 1), at(src, i1, 0, 1), f)
                } else if (outCh == 1) {
                    val a = lerp(at(src, i0, 0, 2), at(src, i1, 0, 2), f)
                    val b = lerp(at(src, i0, 1, 2), at(src, i1, 1, 2), f)
                    (a + b) / 2
                } else {
                    lerp(at(src, i0, oc, 2), at(src, i1, oc, 2), f)
                }
                val s = v.coerceIn(-32768, 32767).toShort()
                val off = (j * outCh + oc) * 2
                dst[off] = (s.toInt() and 0xff).toByte()
                dst[off + 1] = ((s.toInt() shr 8) and 0xff).toByte()
            }
        }
        return dst
    }

    /**
     * **有状态的**流式重采样器（连续的一块块 PCM 送进来，输出也是连续的）。
     *
     * 为什么需要它：播报是 16kHz 单声道、主轨是 48kHz 双声道，`convert()` 一次只处理一块
     * （对端每 32ms 送 1024B）。每块都从头开始算，等于每秒把时间轴**掰正 31 次**：
     * 每次差不到一个采样（16k 下 62µs），但它是**周期性**的，听感是播报上蒙着一层
     * 细碎的沙沙、发闷 —— 用户的原话是「分开后由车联小屏处理音质就差很多」。
     *
     * 除了相位连续，插值也从线性升到 **Catmull-Rom 三次**（用前后各一个采样做斜率），
     * 3 倍升采样时高频损失和镜像都明显小一档。
     *
     * 内部维护：交织的输入样本缓冲 + 小数读位置。块与块之间保留最后 3 帧做插值历史，
     * 所以输出跟「一次性把整段转完」几乎一样。
     */
    class Stream(inRate0: Int, inCh0: Int, outRate0: Int, outCh0: Int) {
        private val inRate = if (inRate0 > 0) inRate0 else outRate0
        private val outRate = if (outRate0 > 0) outRate0 else inRate
        private val inCh = inCh0.coerceIn(1, 2)
        private val outCh = outCh0.coerceIn(1, 2)

        /** 一个输出帧跨过多少个输入帧。 */
        private val step = inRate.toDouble() / outRate

        /** 交织的输入样本（float）。 */
        private var buf = FloatArray(8192)

        /** `buf` 里有多少**帧**。 */
        private var frames = 0

        /** 下一个输出帧的读位置（相对 `buf` 第 0 帧，带小数）。 */
        private var pos = 1.0

        /** 已经交付过输出（第一块要跳过起点的历史帧）。 */
        private var started = false

        fun convert(src: ByteArray?): ByteArray {
            if (src == null || src.size < 2) {
                return ByteArray(0)
            }
            append(src)
            // Catmull-Rom 需要 i-1 .. i+2 四个点，所以只用 frames-3 之前的读位置。
            // 上限按「最多放得下多少帧」估，循环里再兜一次 —— 估少了会越界（真越界过）。
            val upper = ((frames - 3) * outRate / inRate) + 8
            if (upper <= 0) {
                return ByteArray(0)
            }
            val out = FloatArray(upper * outCh)
            var n = 0
            while (true) {
                val i = pos.toInt()
                if (i > frames - 3 || n + outCh > out.size) {
                    break
                }
                val f = pos - i
                for (oc in 0 until outCh) {
                    // 单声道 → 双声道是复制；双声道 → 单声道取平均
                    val v: Float = if (inCh == 1) {
                        hermite(sample(i - 1, 0), sample(i, 0), sample(i + 1, 0), sample(i + 2, 0), f)
                    } else if (outCh == 1) {
                        val a = hermite(sample(i - 1, 0), sample(i, 0), sample(i + 1, 0), sample(i + 2, 0), f)
                        val b = hermite(sample(i - 1, 1), sample(i, 1), sample(i + 1, 1), sample(i + 2, 1), f)
                        (a + b) / 2f
                    } else {
                        hermite(sample(i - 1, oc), sample(i, oc), sample(i + 1, oc), sample(i + 2, oc), f)
                    }
                    out[n++] = v
                }
                pos += step
            }
            if (n == 0) {
                return ByteArray(0)
            }
            // 只留最后 3 帧做下一块的插值历史
            val consumed = maxOf(0, frames - 3)
            if (consumed > 0) {
                val keep = frames - consumed
                System.arraycopy(buf, consumed * inCh, buf, 0, keep * inCh)
                frames = keep
                pos -= consumed
            }
            started = true
            val bytes = ByteArray(n * 2)
            for (k in 0 until n) {
                val v = out[k].toInt().coerceIn(-32768, 32767)
                bytes[k * 2] = (v and 0xff).toByte()
                bytes[k * 2 + 1] = ((v shr 8) and 0xff).toByte()
            }
            return bytes
        }

        private fun append(src: ByteArray) {
            val add = src.size / 2 / inCh
            if (add <= 0) {
                return
            }
            val need = (frames + add) * inCh
            if (need > buf.size) {
                var cap = buf.size
                while (cap < need) {
                    cap *= 2
                }
                buf = buf.copyOf(cap)
            }
            var off = 0
            for (k in 0 until add * inCh) {
                val lo = src[off].toInt() and 0xff
                val hi = src[off + 1].toInt()
                buf[frames * inCh + k] = (((hi shl 8) or lo).toShort()).toFloat()
                off += 2
            }
            frames += add
        }

        private fun sample(frame: Int, ch: Int): Float {
            val f = frame.coerceIn(0, frames - 1)
            return buf[f * inCh + ch]
        }

        /** Catmull-Rom：经过 p1、p2，用 p0/p3 定斜率。 */
        private fun hermite(p0: Float, p1: Float, p2: Float, p3: Float, t: Double): Float {
            val t2 = t * t
            val t3 = t2 * t
            val a = -0.5 * p0 + 1.5 * p1 - 1.5 * p2 + 0.5 * p3
            val b = p0 - 2.5 * p1 + 2.0 * p2 - 0.5 * p3
            val c = -0.5 * p0 + 0.5 * p2
            return (a * t3 + b * t2 + c * t + p1).toFloat()
        }
    }

    private fun at(src: ByteArray, frame: Int, ch: Int, inCh: Int): Int {
        val off = (frame * inCh + ch) * 2
        return (((src[off + 1].toInt() and 0xff) shl 8) or (src[off].toInt() and 0xff)).toShort().toInt()
    }

    private fun lerp(a: Int, b: Int, f: Double): Int = (a + (b - a) * f).roundToInt()
}
