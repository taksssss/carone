package io.github.taksssss.carone

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * CarLife TTS 通道（9241）→ 导航播报。
 * 载荷为 AES 加密的 16kHz 单声道 16bit PCM：0x40001 参数帧（16B）、
 * 0x40003 数据帧（12B 帧头 + 1024B 密文 = 32ms PCM）。
 * 只做格式转换 + 排队，发声交给 [NavMix] 混进主轨 PCM；声卡上只有一条流。
 */
internal class NavAudio(private val mix: NavMix?) {

    @Volatile
    private var configured = false

    @Volatile
    private var running = false

    @Volatile
    private var bytesIn = 0L

    @Volatile
    private var blocks = 0L

    /** HUD 状态字（中文文案，不进日志）。 */
    @Volatile
    private var status = "待播报"

    private var lastProbeLogAt = 0L

    /** 源格式，默认按取证结果 16k 单声道。 */
    @Volatile
    private var rate = 16000

    @Volatile
    private var channels = 1

    @Volatile
    private var bits = 16

    private val probe = PcmProbe.Accum()

    /** 速率自适应：仅参数帧一直没出现时启用。 */
    private var fitFrom = 0L
    private var fitBytes = 0L

    /** 兼容旧调用：不启线程、不建轨。 */
    fun start() {
        running = true
        status = "待播报"
    }

    fun stop() {
        running = false
        mix?.clear()
        status = "已停止"
    }

    fun isRunning(): Boolean = running

    fun configured(): Boolean = configured

    fun blocks(): Long = blocks

    /** 已混进主轨的字节数。 */
    fun bytesOut(): Long = mix?.mixed() ?: 0L

    fun bytesIn(): Long = bytesIn

    /** 因积压被丢弃的字节数；上涨说明是喂得太慢而非格式问题。 */
    fun dropped(): Long = mix?.dropped() ?: 0L

    fun status(): String = status

    fun format(): String = "$rate" + "x" + channels + " -> mixed into the main track"

    fun heard(): Boolean = bytesOut() > 0 && probe.audibleBlocks() > 0

    fun probeText(): String = probe.summary().toString()

    fun resetProbe() {
        probe.reset()
        lastProbeLogAt = 0
    }

    /** 兼容旧 HUD：播报没有独立轨，也就没有自己的欠载。 */
    fun underrunsText(): String = "—"

    /**
     * 设置播报源参数（TTS 的 0x40001 参数帧）。
     * @return 是否真的改了
     */
    fun configure(r0: Int, ch0: Int, b0: Int): Boolean {
        if (r0 == 0 && ch0 == 0 && b0 == 0) {
            return false
        }
        var r = r0
        var ch = ch0
        var b = b0
        if (r <= 0) {
            r = rate
        }
        if (ch <= 0) {
            ch = channels
        }
        if (b <= 0) {
            b = bits
        }
        if (r < 8000 || r > 192_000 || ch < 1 || ch > 2 || (b != 8 && b != 16)) {
            AppLog.w(TAG, "Unreasonable navigation audio format, ignored: " + r + "x" + ch + "x" + b)
            return false
        }
        val changed = !configured || r != rate || ch != channels || b != bits
        rate = r
        channels = ch
        bits = b
        configured = true
        if (changed) {
            // 格式变了：带着旧采样率的相位算新数据会变调。
            converter = if (bits == 16) Resample.Stream(rate, channels, 48000, 2) else null
            mix?.clear()       // 格式变了，积压的旧数据按新格式播就是噪声
            AppLog.i(
                TAG, "Navigation audio format $rate" + "Hz " + channels + "ch " + bits + "bit" +
                    " (TTS config frame) -> resampled to 48000x2 and mixed into the main track"
            )
        }
        return changed
    }

    /** 源格式 → 48000/双声道的有状态转换器，格式变了就重建。 */
    private var converter: Resample.Stream? = null

    /** 入队一段源格式 PCM；不阻塞、不抛异常（跑在 TTS 读线程）。 */
    fun feed(pcm: ByteArray?) {
        if (!running || pcm == null || pcm.isEmpty()) {
            return
        }
        blocks++
        bytesIn += pcm.size
        probe.add(pcm, pcm.size)
        val now = System.currentTimeMillis()
        if (now - lastProbeLogAt >= 4000) {
            lastProbeLogAt = now
            AppLog.i(
                TAG, "Navigation health: " + probeText() + " | blocks " + blocks +
                    " | mixed " + CarlifeAudio.human(bytesOut()) +
                    " | pending " + (mix?.pending() ?: 0L) + "B"
            )
        }
        autoFit(now, pcm.size)
        val m = mix ?: return
        // 播报每 32ms 一块，逐块独立 convert 会每秒掰正 31 次时间轴，须用有状态转换器。
        val cv = converter ?: if (bits == 16) {
            Resample.Stream(rate, channels, 48000, 2).also { converter = it }
        } else {
            null
        }
        val out: ByteArray? = if (bits == 16 && cv != null) cv.convert(pcm) else pcm
        if (out != null && out.isNotEmpty()) {
            m.push(out)
            status = "播报中（混入主轨）"
        }
    }

    /** 参数帧从没出现时，用实测字节速率推断源格式（个别车型只发数据帧）。 */
    private fun autoFit(now: Long, n: Int) {
        if (configured) {
            return
        }
        if (fitFrom == 0L) {
            fitFrom = now
            fitBytes = 0
            return
        }
        fitBytes += n
        val window = now - fitFrom
        if (window < 3000) {
            return
        }
        val bps = fitBytes * 1000.0 / window
        fitFrom = now
        fitBytes = 0
        if (blocks < 8 || bps < 3000) {
            return
        }
        var best: IntArray? = null
        var bestErr = Double.MAX_VALUE
        for (c in CANDS) {
            val exp = c[0] * c[1] * 2.0
            val err = abs(exp - bps) / exp
            if (err < bestErr) {
                bestErr = err
                best = c
            }
        }
        if (best == null || bestErr > 0.35) {
            return
        }
        AppLog.w(
            TAG, "No config frame, inferring the source format from the measured " +
                (bps / 1024).roundToLong() + "KB/s: " + best[0] + "Hz " + best[1] + "ch"
        )
        configure(best[0], best[1], 16)
    }

    companion object {
        private const val TAG = "NAV"

        private val CANDS = arrayOf(
            intArrayOf(48000, 2), intArrayOf(44100, 2), intArrayOf(48000, 1), intArrayOf(32000, 1),
            intArrayOf(24000, 1), intArrayOf(16000, 1), intArrayOf(16000, 2), intArrayOf(8000, 1)
        )
    }
}
