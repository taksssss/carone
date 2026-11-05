package com.taksss.carlinkmonitor

/**
 * 判断「解码器重启之后一直没出画」该不该救 —— 纯逻辑，自测见 `[17]`。
 *
 * 黑屏的前提是「流在跑、解码器却不吐帧」。下面两种都不是：
 *
 * ```
 * VIDEO 通道一个块都没来   → 流还没开始，换引擎不可能有画面
 * 视频块来了但没有 IDR     → 编码器还没点火，硬解只认 IDR 起步
 * ```
 *
 * 这两种只该「再等一轮」，不碰引擎。只有第三种 —— 字节在流、IDR 来过、屏幕仍是
 * 零帧 —— 才值得上自救阶梯：扔关键帧 → 换 SurfaceView → 换 media3。
 */
internal object WatchGate {

    /** 看门狗最多「再等一轮」的次数：[DEFER_MAX] × 1.5s = 30 秒。 */
    const val DEFER_MAX = 20

    /** 一次看门狗窗口的结论。 */
    enum class Verdict {
        /** 已经有新帧上屏：自救阶梯归零。 */
        RENDERED,

        /** 流还没开始：推迟复查，不换引擎。 */
        WAIT_MORE,

        /** 等了足够久还是没有流：停止判黑屏，也别动引擎。 */
        GIVE_UP,

        /** 流在跑、IDR 也来过，就是不出画：可以上自救阶梯。 */
        ESCALATE
    }

    /**
     * @param renderedDelta 这个窗口里新上屏的帧数（>0 就是好了）
     * @param chunks        本轮的 VIDEO 块数（0 = 连流都还没开始）
     * @param lastIdrAt     上一个 IDR 的时刻（0 = 一个都没收到）
     * @param deferred      因为「流还没开始」而推迟过几轮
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
