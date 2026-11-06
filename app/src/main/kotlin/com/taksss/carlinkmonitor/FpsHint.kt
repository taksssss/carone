package com.taksss.carlinkmonitor

/**
 * 「帧率不足」提示的判据 —— 纯逻辑，自测见 `[28]`。
 *
 * 判据只回答一个问题：手机端发过来的这条流**实际**够不够 60 帧档。
 *
 * 三件事决定了不能简单「看秒表数帧」：
 *
 * 1. **帧率由手机端决定**，本机（车机端）只是解码播放。协商值也不可信：
 *    手机端可能没报（`parseVideoFormat` 用 `max(1, …)` 兜成 1）、可能虚报 30 而实际按 60 在发。
 * 2. **手机端发的是变率（VFR）**：画面不动就不发帧。于是「一秒只有 2 帧」既可能是
 *    30 帧档在卡，也可能是 60 帧档对着一个静止画面 —— 同一个数字，两种结论。
 * 3. 刚连上那几秒画面本来就是**定住的**（车联首页刷出来之后没人动它），
 *    这一段测到的帧率没有任何意义，旧版把它算进观察窗口就是误报的来源。
 *
 * 所以判据分两步走：
 *
 * ```
 *   第一步：先证明「画面真的在动」—— 累计足够多次采样落在 [ACTIVE_MIN, 30] 区间；
 *           画面不动（fps < ACTIVE_MIN）的那些采样不算证据，只是等下去
 *   第二步：动起来之后，整段观察里**峰值**超过 30 → 60 帧档，不提示；
 *           峰值始终没超 30 → 手机端就是压在这个档位上，提示
 * ```
 *
 * 判据是单向的：峰值为高 → 一定不提示；峰值为低且没动过 → **不下结论**（[SKIP_STILL]），
 * 继续等，等到画面动过为止 —— 静止画面本来就没什么可抱怨的。
 */
object FpsHint {

    /** 对端没报帧率（`parseVideoFormat` 的 `max(1, …)` 兜底值）—— 不知道，别提示。 */
    const val SKIP_UNKNOWN = 0

    /** 协商值就是 60 帧或更高 —— 没有可建议的。 */
    const val SKIP_ENOUGH = 1

    /** 实测峰值超过 30 帧 —— 按 60 帧档算，不提示。 */
    const val SKIP_MEASURED = 2

    /** 20/30 这类不足 60 的帧率 —— 这才叫「检测到了」。 */
    const val WARN = 3

    /**
     * 证据还不够：画面基本没动过，现在下结论必然误报 —— 再等等，别当成「已判完」。
     *
     * 这是本判据唯一一个**可以反悔**的结论：调用方看到它要继续观察，不能置
     * `saidFpsWarn`。刚连上时画面是定住的（VFR 下帧率天然是 0~3），把这当成
     * 「只有 20/30 帧」就是历次误报的根源。
     */
    const val SKIP_STILL = 4

    /**
     * 实测超过这个帧率就认为手机端配的是 60 帧档。
     *
     * 用 31 及以上（严格大于 30），因为「30 帧档」正常跑起来也可能偶尔抖到 30。
     */
    const val MEASURED_ENOUGH = 30

    /**
     * 「画面在动」的最低实测帧率。
     *
     * 低于它只说明这一秒画面是静态的（VFR 下 0~5 帧很正常），不能当「卡」的证据。
     * 8 取的是「肉眼能看出在动」的下限：20 帧档跑起来也在 18~20，离得很远。
     */
    const val ACTIVE_MIN = 8

    /**
     * 要攒够多少个「画面在动」的采样点，才承认「确实见过这条流按这个帧率在跑」。
     *
     * 采样间隔 500ms，8 个 ≈ 4 秒的动画面。少于此数时一次短促的滑动就能把
     * 60 帧档误判成 30 —— 而 4 秒里只要有一下拖动，60 帧档必然有窗口超过 30 帧。
     */
    const val ACTIVE_SAMPLES = 8

    /**
     * 「20 帧档」与「30 帧档」的分界：实测峰值超过 24 就算 30 帧档。
     *
     * Car+ 的帧率设置里 20 / 30 / 60 是三档（用户 10-30 提醒：「还有可能是 20 帧，
     * 区分 20/30」）。实测峰值 20 上下 = 20 帧档、30 上下 = 30 帧档，中间留 4 帧
     * 抖动余量 —— 20 帧档跑不到 25，30 帧档偶尔掉到 25 也不会被误归到 20。
     */
    const val TIER_SPLIT = 24

    /** 档位：20 帧。 */
    const val TIER_20 = 20

    /** 档位：30 帧。 */
    const val TIER_30 = 30

    /** 档位：60 帧（或更高）。 */
    const val TIER_60 = 60

    /** 档位：不知道（既没测到、协商也没报）。 */
    const val TIER_UNKNOWN = 0

    /**
     * 这个采样点算不算「画面在动」的证据。
     *
     * 只认「动起来了但没到 60」这一区间：太高（> 30）本来就该直接判 60 帧档，
     * 太低（静止）什么都不说明。
     */
    @JvmStatic
    fun isActive(fps: Int): Boolean = fps >= ACTIVE_MIN && fps <= MEASURED_ENOUGH

    /**
     * @param negotiated    握手协商出来的编码帧率（`0x10008` 的 field 3）。
     * @param measuredPeak  实测到的**最高**帧率（0 = 一帧都没测到）。
     * @param activeSamples 累计「画面在动」的采样点数（见 [isActive]）。
     */
    @JvmStatic
    fun decision(negotiated: Int, measuredPeak: Int, activeSamples: Int): Int {
        // 前三条都是「不必提示」，不需要任何证据，也别让调用方白等。
        // 第一条优先：实测跑得动 60 帧档，协商值怎么报都不必提示。
        if (measuredPeak > MEASURED_ENOUGH) {
            return SKIP_MEASURED
        }
        // <= 1 是「没报」：0 表示还没有值，1 是 max(1, …) 的兜底。
        // 拿它当「只有 1 帧」去提示，只会让提示显得不可信。
        if (negotiated <= 1) {
            return SKIP_UNKNOWN
        }
        if (negotiated >= 60) {
            return SKIP_ENOUGH
        }
        // 只有「要提示」这一条需要证据：刚连上那几秒画面是定住的，这段的帧率既可能是
        // 「30 帧档在卡」也可能是「60 帧档对着静态画面」，分不出来 —— 只能等它动。
        if (activeSamples < ACTIVE_SAMPLES) {
            return SKIP_STILL
        }
        return WARN
    }

    /**
     * 「实际是哪个档位」—— 提示文案里那个数字，也写进设置页的「上次帧率」。
     *
     * **实测优先，协商值只在完全测不到时兜底**：协商值只说明「手机端说它配了多少」，
     * 见过「协商报 30、画面其实按 60 在跑」；反过来也同样可能报 30
     * 而实际是 20 帧档。画面真跑了多少帧，只有实测峰值能回答。
     */
    @JvmStatic
    fun tier(negotiated: Int, measuredPeak: Int): Int {
        if (measuredPeak > MEASURED_ENOUGH) {
            return TIER_60
        }
        if (measuredPeak > 0) {
            return if (measuredPeak > TIER_SPLIT) TIER_30 else TIER_20
        }
        // 一帧都没测到（纯静止画面）：只能信协商值，分档口径和实测一致。
        return when {
            negotiated >= 60 -> TIER_60
            negotiated > TIER_SPLIT -> TIER_30
            negotiated > 1 -> TIER_20
            else -> TIER_UNKNOWN
        }
    }

    /** 日志/界面用的一句话说明，省得三处各写一遍。 */
    @JvmStatic
    fun describe(decision: Int): String = when (decision) {
        SKIP_UNKNOWN -> "手机端没报帧率，不提示"
        SKIP_ENOUGH -> "帧率够用，不提示"
        SKIP_MEASURED -> "实测画面超过 30 帧，按 60 帧档处理，不提示"
        SKIP_STILL -> "画面还没动起来，证据不足，继续等"
        else -> "帧率不足，提示用户去手机端改"
    }
}
