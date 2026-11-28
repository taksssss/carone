package io.github.taksssss.carone

/**
 * 把帧到达时刻翻译成 media3 时间轴（PTS），纯逻辑可自测。
 * 相邻帧间距超过 [STALL_GAP_US] 就抹掉中间的静止时间，累积在 skewUs 里对后续帧一致生效。
 * 整条时间轴超前的问题不在这里处理，交给 [SpeedTrim] 调速追赶。
 */
internal class PtsClock {

    private var baseUs = 0L

    private var skewUs = 0L

    /** 上一次给出的 PTS；-1 表示还没出过第一帧。 */
    private var lastPtsUs = -1L

    private var stalls = 0L
    private var cutUs = 0L

    /**
     * 算下一帧 PTS（us，严格单调，首帧为 0）。
     * @param arrivalMs 本机到达时刻（currentTimeMillis）
     * @param startMs 流起点（首帧 push 时刻）
     */
    fun ptsUs(arrivalMs: Long, startMs: Long): Long {
        val wallUs = (arrivalMs - startMs) * 1000L
        if (lastPtsUs < 0) {
            baseUs = wallUs.coerceAtLeast(0)
            skewUs = 0
            lastPtsUs = 0
            return 0
        }
        var raw = wallUs - baseUs - skewUs
        val gap = raw - lastPtsUs
        if (gap > STALL_GAP_US) {
            val cut = gap - RESUME_STEP_US
            skewUs += cut
            cutUs += cut
            stalls++
            raw = lastPtsUs + RESUME_STEP_US
        }
        if (raw <= lastPtsUs) {
            raw = lastPtsUs + 1              // 同一毫秒里来两帧也要严格单调
        }
        lastPtsUs = raw
        return raw
    }

    fun baseUs(): Long = baseUs

    fun skewUs(): Long = skewUs

    fun stalls(): Long = stalls

    fun cutMs(): Long = cutUs / 1000L

    fun lastPtsUs(): Long = lastPtsUs

    companion object {
        /** 相邻帧间隔超过此值即视为中间停过（画面静止 / 对端没发帧）。 */
        const val STALL_GAP_US = 150_000L

        /** 抹掉停顿后新帧相对上一帧的提前量：须 >0（SampleQueue 要求严格单调），8ms 小于一个 vsync。 */
        const val RESUME_STEP_US = 8_000L
    }
}
