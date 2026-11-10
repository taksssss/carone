package com.taksss.carlinkmonitor

import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * PCM 体检：判断对端发来的 `0x30006` 到底是**能播的声音**、**静音**，还是
 * **忘了解密的密文**。
 *
 * 为什么需要它：音频链路一旦「有数据、没声音」，可能性太多 —— 音量、路由、焦点、
 * AudioTrack 没写成、数据本身是静音、数据其实是密文。前几种都能从系统状态读出来，
 * 唯独「数据本身」必须看字节。而这个判断只要两个统计量就够：
 *
 * | 信号 | 16bit 采样的样子 |
 * | --- | --- |
 * | 真音频 | [Stats.rms] 通常在 500~8000（满量程 32767），峰值贴着波形包络，静音段有但不会是全部 |
 * | 静音 | 几乎全是 0（[Stats.zeroRatio] ≈ 1） |
 * | 密文 | 字节均匀分布 → rms ≈ 18918（均匀分布的标准差），而且峰值几乎一定是满量程 |
 *
 * 密文与「响亮的音乐」的区别在 rms：音乐再怎么压限，rms 也很难超过 10000；
 * 而 AES 输出的每个字节都均匀，rms 稳定落在 18000 上下。这条判据比看峰值可靠得多
 * （**纯逻辑、无 Android 依赖，PC 自测第 [13] 组钉着**）。
 */
internal object PcmProbe {

    /** 一次体检的结果。全部是不可变值，可以随手传出去打日志。 */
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

        /** 有没有「像样的声音」：不静音、也不像密文。 */
        fun audible(): Boolean = samples > 0 && zeroRatio() < 0.999 && rms < 12000 && peak > 200

        /** 一句话诊断（就是日志里那半行）。 */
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

    /**
     * 扫一段 S16LE。小端：`1b 00` = 27，`afff` = -81。
     *
     * 字节数为奇数时丢掉最后半个采样（对端分块偶尔会切在采样中间）。
     */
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
        // bytes 报「真正参与统计的字节数」：奇数长度丢掉的那半个采样不算，
        // 否则调用方按 bytes/2 反推采样数会对不上。
        return Stats(samples * 2, samples, zeros, peak, rms)
    }

    /**
     * 这一段到底像不像**噪声**（密文解出来就是噪声，人声不是）。
     *
     * 只看 rms 分不开「密文」和「很响的人声」：AES 输出的 rms 稳定在 18918 附近，
     * 而一句重音播报的 rms 也能到 16000~18500 —— 现场日志里就是这样，
     * 于是 32ms 一块的播报被当成密文丢掉，一丢一串，听感就是「播报一顿一顿」。
     *
     * 真正能分开两者的是**相邻样本的相关性**：
     *
     * ```
     *   人声 / 音乐   相邻样本几乎连续   E|s[n]-s[n-1]| / rms ≈ 0.1 ~ 0.4
     *   白噪声 / 密文 相邻样本互不相关   E|s[n]-s[n-1]| / √2·rms ≈ 1.13
     * ```
     *
     * 取阈值 0.9：正常音频离它很远，均匀噪声也离它很远。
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
        // 用 (n-1) 个差做分母，再和 rms 比
        return diff / (n - 1) / rms > 0.9
    }

    /**
     * 累积器：跨多块累计的版本，用于「整场会话到底有没有声音」。
     *
     * 只累加统计量、不保留样本，所以几十兆音频也不会占内存。
     */
    class Accum {

        private var bytes = 0L
        private var samples = 0L
        private var zeros = 0L
        private var peak = 0
        private var sum2 = 0.0

        /** 出现过「像样声音」的块数。 */
        private var audibleBlocks = 0L
        private var blocks = 0L

        /** 全零块数（对端在发静音，常见于无媒体播放时）。 */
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
            // 逐块 sum2 转成「总能量」：rms² × samples
            sum2 += s.rms * s.rms * s.samples
            if (s.audible()) {
                audibleBlocks++
            }
            if (s.zeroRatio() >= 0.999) {
                silentBlocks++
            }
        }

        /** 清零，重新统计（重连时用：新一串数字只讲这一轮）。 */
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
