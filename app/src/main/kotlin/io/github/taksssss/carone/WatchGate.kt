package io.github.taksssss.carone

/**
 * 判断解码器重启后一直没出画是否该救（纯逻辑可自测）。
 * 流没开始 / 没有 IDR 时只推迟复查；字节在流、IDR 来过、仍零帧才上自救阶梯。
 */
internal object WatchGate {

    /** 最多推迟复查的次数，× 1.5s = 30 秒。 */
    const val DEFER_MAX = 20

    /** 一次看门狗窗口的结论。 */
    enum class Verdict {
        RENDERED,

        WAIT_MORE,

        GIVE_UP,

        ESCALATE
    }

    /**
     * @param chunks 本轮 VIDEO 块数（0 = 流还没开始）
     * @param lastIdrAt 上一个 IDR 时刻（0 = 没收到）
     */
    @JvmStatic
    fun decide(renderedDelta: Long, chunks: Long, lastIdrAt: Long, deferred: Int): Verdict = when {
        renderedDelta > 0 -> Verdict.RENDERED
        chunks == 0L || lastIdrAt == 0L ->
            if (deferred >= DEFER_MAX) Verdict.GIVE_UP else Verdict.WAIT_MORE
        else -> Verdict.ESCALATE
    }

    /** 「为什么没出画」的人话版（日志与提示栏共用）。 */
    @JvmStatic
    fun why(chunks: Long, lastIdrAt: Long): String = when {
        chunks == 0L ->
            "the VIDEO channel has not sent a single byte (the stream never started)"
        lastIdrAt == 0L ->
            "no IDR received yet (the encoder never ignited)"
        else ->
            "bytes are flowing and IDRs arrived, but nothing was rendered"
    }
}
