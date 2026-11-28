package io.github.taksssss.carone

import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * PCM 体检：判断 0x30006 是能播的声音、静音，还是忘了解密的密文。
 * 真音频 rms ≈ 500~8000、静音 zeroRatio ≈ 1、密文均匀 rms ≈ 18918（满量程 32767）。
 * 纯逻辑、无 Android 依赖，可独立自测。
 */
internal object PcmProbe {

    /** 一次体检的结果，全为不可变值。 */
    class Stats(
        /** 参与统计的字节数。 */
        @JvmField val bytes: Int,
        /** 采样数（16bit = bytes / 2）。 */
        @JvmField val samples: Int,
        /** 零采样个数。 */
        @JvmField val zeros: Int,
        /** 绝对峰值（0~32768）。 */
        @JvmField val peak: Int,
        /** 均方根（0~32768）。 */
        @JvmField val rms: Double
    ) {
        /** 零采样占比（0~1）。 */
        fun zeroRatio(): Double = if (samples == 0) 1.0 else zeros.toDouble() / samples

        /** 是否有像样的声音：不静音、也不像密文。 */
        fun audible(): Boolean = samples > 0 && zeroRatio() < 0.999 && rms < 12000 && peak > 200

        /** 一句话诊断，供日志使用。 */
        fun verdict(): String {
            if (samples == 0) {
                return "no samples"
            }
            if (zeroRatio() >= 0.999) {
                return "all silent (the peer sends zeroes, playback is fine)"
            }
            if (rms >= 12000) {
                return "looks encrypted (uniform distribution, rms about 18918 is the AES signature)"
            }
            if (peak <= 200) {
                return "very quiet (peak " + peak + " of 32768, " + (peak * 100 / 32768) + "%)"
            }
            if (zeroRatio() > 0.9) {
                return "mostly silent (only sparse sound)"
            }
            return "normal"
        }

        override fun toString(): String =
            "peak " + peak + " rms " + rms.roundToLong() +
                " silent " + (zeroRatio() * 100).roundToLong() + "% -> " + verdict()
    }

    /** 扫一段小端 S16LE；奇数长度丢掉最后半个采样。 */
    @JvmStatic
    fun scan(pcm: ByteArray?, len: Int): Stats {
        if (pcm == null || len <= 0) {
            return Stats(0, 0, 0, 0, 0.0)
        }
        val n = min(len, pcm.size)
        val samples = n / 2
        var zeros = 0
        var peak = 0
        var sum2 = 0.0
        for (i in 0 until samples) {
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            val v = (hi shl 8) or lo           // 有符号 16bit
            if (v == 0) {
                zeros++
            }
            val a = if (v < 0) -v else v
            if (a > peak) {
                peak = a
            }
            sum2 += v.toDouble() * v.toDouble()
        }
        val rms = if (samples == 0) 0.0 else sqrt(sum2 / samples)
        // bytes 记实际参与统计的字节，奇数长度丢弃的半个不算。
        return Stats(samples * 2, samples, zeros, peak, rms)
    }

    /**
     * 是否像噪声：用相邻样本相关性区分，人声 E|Δ|/rms ≈ 0.1~0.4，白噪声 ≈ 1.13，阈值 0.9。
     */
    @JvmStatic
    fun noiseLike(pcm: ByteArray?, len: Int): Boolean {
        if (pcm == null || len <= 0) {
            return false
        }
        val n = min(len, pcm.size) / 2
        if (n < 8) {
            return false
        }
        var prev = 0
        var sum2 = 0.0
        var diff = 0.0
        for (i in 0 until n) {
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            val v = (hi shl 8) or lo
            if (i > 0) {
                val d = v - prev
                diff += if (d < 0) -d.toDouble() else d.toDouble()
            }
            prev = v
            sum2 += v.toDouble() * v.toDouble()
        }
        val rms = sqrt(sum2 / n)
        if (rms <= 0.0) {
            return false
        }
        return diff / (n - 1) / rms > 0.9
    }

    /** 跨多块累计的体检器，只存统计量不存样本，几十兆音频也不占内存。 */
    class Accum {

        private var bytes = 0L
        private var samples = 0L
        private var zeros = 0L
        private var peak = 0
        private var sum2 = 0.0

        /** 出现过像样声音的块数。 */
        private var audibleBlocks = 0L
        private var blocks = 0L

        /** 全零块数（对端在发静音）。 */
        private var silentBlocks = 0L

        fun add(pcm: ByteArray?, len: Int) {
            val s = scan(pcm, len)
            if (s.samples == 0) {
                return
            }
            blocks++
            bytes += s.bytes
            samples += s.samples
            zeros += s.zeros
            if (s.peak > peak) {
                peak = s.peak
            }
            // 逐块 sum2 换成总能量：rms² × samples。
            sum2 += s.rms * s.rms * s.samples
            if (s.audible()) {
                audibleBlocks++
            }
            if (s.zeroRatio() >= 0.999) {
                silentBlocks++
            }
        }

        /** 清零重新统计（重连时用）。 */
        fun reset() {
            bytes = 0
            samples = 0
            zeros = 0
            peak = 0
            sum2 = 0.0
            audibleBlocks = 0
            blocks = 0
            silentBlocks = 0
        }

        fun blocks(): Long = blocks

        fun audibleBlocks(): Long = audibleBlocks

        fun silentBlocks(): Long = silentBlocks

        fun bytes(): Long = bytes

        /** 整场累计后的 rms。 */
        fun rms(): Double = if (samples == 0L) 0.0 else sqrt(sum2 / samples)

        fun peak(): Int = peak

        fun zeroRatio(): Double = if (samples == 0L) 1.0 else zeros.toDouble() / samples

        /** 整场的结论。 */
        fun summary(): Stats = Stats(
            min(Int.MAX_VALUE.toLong(), bytes).toInt(),
            min(Int.MAX_VALUE.toLong(), samples).toInt(),
            min(Int.MAX_VALUE.toLong(), zeros).toInt(), peak, rms()
        )
    }
}
