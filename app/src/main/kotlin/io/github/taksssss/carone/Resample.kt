package io.github.taksssss.carone

import kotlin.math.roundToInt

/**
 * PCM16 重采样 + 声道变换（纯逻辑可测）。
 * MEDIA 是 48000Hz 双声道、TTS 是 16000Hz 单声道；统一搬到 48000/2 再进声卡，
 * 避免 AudioFlinger 混音重采样触发部分车机 HAL 重配输出流（统计正常但音乐听感异常）。
 */
internal object Resample {

    /**
     * 16bit PCM 转目标采样率/声道；采样率线性插值，单→双复制、双→单取平均。
     * @return 格式已一致时原样返回入参（不拷贝）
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
     * 有状态的流式重采样器：块间保留小数相位与最后 3 帧，避免逐块重算导致周期性沙沙声。
     * 插值用 Catmull-Rom 三次，升采样质量优于线性。
     */
    class Stream(inRate0: Int, inCh0: Int, outRate0: Int, outCh0: Int) {
        private val inRate = if (inRate0 > 0) inRate0 else outRate0
        private val outRate = if (outRate0 > 0) outRate0 else inRate
        private val inCh = inCh0.coerceIn(1, 2)
        private val outCh = outCh0.coerceIn(1, 2)

        /** 一个输出帧跨过多少个输入帧。 */
        private val step = inRate.toDouble() / outRate

        private var buf = FloatArray(8192)

        /** buf 里有多少帧。 */
        private var frames = 0

        /** 下一个输出帧的读位置（相对 buf 第 0 帧，带小数）。 */
        private var pos = 1.0

        /** 已交付过输出（第一块跳过起点的历史帧）。 */
        private var started = false

        fun convert(src: ByteArray?): ByteArray {
            if (src == null || src.size < 2) {
                return ByteArray(0)
            }
            append(src)
            // 只用 frames-3 之前的读位置；上限估少了会越界，循环里再兜一次。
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
