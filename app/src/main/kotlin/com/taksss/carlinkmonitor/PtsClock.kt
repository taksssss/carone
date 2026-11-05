package com.taksss.carlinkmonitor

/**
 * 把「帧到达时刻」翻译成 media3 的时间轴（PTS）—— 车联延迟里最容易被忽略的一段。
 *
 * **为什么不能直接用到达时刻当 PTS**（1.9 之前就是这么写的，表现是「划一下等一秒」）：
 *
 * ```
 * 1. 车联画面静止时对端根本不发帧（日志里 1.3 秒只来了 16KB）；画面一动就是 30fps 连发。
 * 2. 队列被读空 → 渲染器没输入 → ExoPlayer 判定 BUFFERING → 调 mediaClock.stop()，
 *    播放位置就此冻结；等下一帧到了再 mediaClock.start()，位置从冻结处接着走。
 * 3. 我们的 PTS 是按「墙钟 - 第一帧到达时刻」算的，也就是按墙钟涨的 ——
 *    冻结那 1.3 秒里墙钟照走、时间轴没走，于是下一帧的 PTS 天然比播放位置超前 1.3 秒，
 *    渲染器就老老实实等满 1.3 秒。更糟的是这个偏移**不会自己消失**：
 *    位置按 1x 走、PTS 也按 1x 走，差值恒定 —— 从此每一帧都晚 1.3 秒。
 * ```
 *
 * 所以规则是：**相邻两帧的 PTS 间距不能大过一个阈值**。间距正常（≤ [STALL_GAP_US]）
 * 就照墙钟走，保证 30fps 时不快不慢；间距异常（说明中间停过）就把这段「停着的时间」
 * 从时间轴上抹掉，让新帧紧接上一帧 —— 画面立刻动，而不是等够那段空白。抹掉的量累积在
 * [skewUs] 里，对之后所有帧一致生效，所以不会再漂。
 *
 * **这里只做「间距」这一维。** 还有一种偏移它管不着：整条时间轴一起比媒体时钟超前
 * （起播时解码器初始化 + 首帧上屏要三四百毫秒，这期间队列压了一堆历史帧，播放位置还停在
 * 0）。那种差异不能靠改 PTS 来补 —— 把 PTS 往回砍会让帧变成「过期帧」，被渲染器按
 * `earlyUs < -30ms` 整批丢掉。正确做法是让播放器稍快一点走（speed 追赶），见 [SpeedTrim]。
 *
 * 纯逻辑、无 Android 依赖，PC 自测直接盖（见 [SelfTest] 第 [11] 组）。
 */
internal class PtsClock {

    /** 起点（第一帧到达时刻），之后所有 PTS 都相对它。 */
    private var baseUs = 0L

    /** 累计从时间轴上抹掉的「静止时间」。 */
    private var skewUs = 0L

    /** 上一次给出的 PTS；-1 表示还没出过第一帧。 */
    private var lastPtsUs = -1L

    private var stalls = 0L
    private var cutUs = 0L

    /**
     * 算下一帧的 PTS。
     *
     * @param arrivalMs 这一帧在本机的到达时刻（[System.currentTimeMillis]）
     * @param startMs   流的起点（第一帧 push 的时刻）
     * @return PTS，单位 us，严格单调；第一帧恒为 0
     */
    fun ptsUs(arrivalMs: Long, startMs: Long): Long {
        val wallUs = (arrivalMs - startMs) * 1000L
        if (lastPtsUs < 0) {
            // 第一帧就是时间原点：staging 里攒了几帧都不会变成「起播先黑几帧」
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

    /** 一共抹掉过几次停顿（诊断用）。 */
    fun stalls(): Long = stalls

    /** 一共抹掉了多少毫秒（诊断用：这个数就是「不复原的话会永久晚多少」）。 */
    fun cutMs(): Long = cutUs / 1000L

    fun lastPtsUs(): Long = lastPtsUs

    companion object {
        /** 相邻帧到达间隔超过这个值，就认为中间「停过」（画面静止 / 对端没发帧）。 */
        const val STALL_GAP_US = 150_000L

        /**
         * 抹掉停顿后，新帧相对上一帧的提前量。
         *
         * 不能是 0：`SampleQueue` 要求 PTS 严格单调，相等会被当成同一帧；
         * 也不该太大，否则每一帧都白等这么久。8ms 小于一个 vsync 周期，肉眼看不出。
         */
        const val RESUME_STEP_US = 8_000L
    }
}
