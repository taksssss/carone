package com.taksss.carlinkmonitor

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * CarLife **TTS 通道（9241）** → 导航播报。
 *
 * ### 通道事实
 * ```
 * 0x40001  16B   参数帧：AES 解出 16000Hz / 1声道 / 16bit
 * 0x40003  1040B 数据帧：12B 帧头 + 1024B AES 密文 → 明文 1024B PCM（正好 32ms）
 * ```
 * 即：**AES 加密的 16kHz 单声道 S16LE**，没有额外帧头、不是容器。
 *
 * ### 为什么不再自己开一条 AudioTrack
 * 反复试过「第二条轨怎么开」的几种写法（换 usage、换采样率、空闲暂停），表现始终
 * 是「开始导航后音乐异常，暂停重新播放才恢复」，而数据侧一直健康（写入量在涨、
 * 播放头在走、欠载 0）。
 *
 * 结论：坏的不是数据，是**系统里多出来的那条流**。多一条流就多一次路由/音量策略的
 * 重算，那份策略归车机 ROM 管，我们改不动。所以这里只做「格式转换 + 排队」，
 * 真正的发声交给主轨 —— 由 [NavMix] 在应用层混进音乐那一条 PCM 流里。
 * 声卡上永远只有一条流。
 */
internal class NavAudio(private val mix: NavMix?) {

    /** 见过参数帧没有 —— 没见过就只能靠字节速率推断源格式。 */
    @Volatile
    private var configured = false

    @Volatile
    private var running = false

    @Volatile
    private var bytesIn = 0L

    @Volatile
    private var blocks = 0L

    /** HUD 上的状态字（界面文案，保持中文；不进日志）。 */
    @Volatile
    private var status = "待播报"

    private var lastProbeLogAt = 0L

    /** 源格式（TTS 通道送来的），默认按取证结果 16k 单声道。 */
    @Volatile
    private var rate = 16000

    @Volatile
    private var channels = 1

    @Volatile
    private var bits = 16

    private val probe = PcmProbe.Accum()

    /** 速率自适应现场（只在「参数帧一直没出现」时才用得上）。 */
    private var fitFrom = 0L
    private var fitBytes = 0L

    /** 兼容旧调用：不启线程、不建轨（发声已经并进主轨）。 */
    fun start() {
        running = true
        status = "待播报"
    }

    fun stop() {
        running = false
        mix?.clear()
        status = "已停止"
    }

    fun configured(): Boolean = configured

    fun blocks(): Long = blocks

    /** 已经混进主轨的字节数（≈「真的放出去了多少」）。 */
    fun bytesOut(): Long = mix?.mixed() ?: 0L

    fun bytesIn(): Long = bytesIn

    /** 因为积压被丢掉的字节数 —— 这个数在涨，卡顿就不是格式问题而是喂得太慢。 */
    fun dropped(): Long = mix?.dropped() ?: 0L

    fun status(): String = status

    fun format(): String = "$rate" + "x" + channels + " -> mixed into the main track"

    fun heard(): Boolean = bytesOut() > 0 && probe.audibleBlocks() > 0

    fun probeText(): String = probe.summary().toString()

    fun resetProbe() {
        probe.reset()
        lastProbeLogAt = 0
    }

    /** 兼容旧 HUD：现在播报不存在独立轨，也就没有自己的欠载。 */
    fun underrunsText(): String = "—"

    /**
     * 设置播报源参数（来自 TTS 的 `0x40001` 参数帧）。
     *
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
            // 转换器也要换：带着旧采样率的相位去算新数据，出来就是变调
            converter = if (bits == 16) Resample.Stream(rate, channels, 48000, 2) else null
            mix?.clear()       // 格式变了，积压的旧数据按新格式播就是噪声
            AppLog.i(
                TAG, "Navigation audio format $rate" + "Hz " + channels + "ch " + bits + "bit" +
                    " (TTS config frame) -> resampled to 48000x2 and mixed into the main track"
            )
        }
        return changed
    }

    /** 源格式 → 48000/双声道 的有状态转换器（格式变了就重建）。 */
    private var converter: Resample.Stream? = null

    /** 入队一段源格式 PCM。不阻塞、不抛异常（跑在 TTS 读线程上）。 */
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
        // 源格式 → 主轨格式（48000/双声道）。
        //
        // ★ 必须用**有状态的**转换器：播报是按 32ms 一块送来的，每块各自 convert 等于
        //   每秒把时间轴掰正 31 次 —— 听感就是「音质比手机自己混的差很多」（发闷、沙沙）。
        //   见 [Resample.Stream]。
        val cv = converter ?: if (bits == 16) {
            // 参数帧还没到就先按当前（默认）格式开一个，别退回「原样灌进去」那条错路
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

    /**
     * 用「实际字节速率」校对源格式 —— 只在参数帧从没出现过时才动。
     *
     * 实机日志里参数帧是在的（`0x40001`），所以这条路基本不会触发；
     * 留着是为了个别车型只发数据帧的情况。
     */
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
