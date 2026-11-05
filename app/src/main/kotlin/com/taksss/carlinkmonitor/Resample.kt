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

    private fun at(src: ByteArray, frame: Int, ch: Int, inCh: Int): Int {
        val off = (frame * inCh + ch) * 2
        return (((src[off + 1].toInt() and 0xff) shl 8) or (src[off].toInt() and 0xff)).toShort().toInt()
    }

    private fun lerp(a: Int, b: Int, f: Double): Int = (a + (b - a) * f).roundToInt()
}
