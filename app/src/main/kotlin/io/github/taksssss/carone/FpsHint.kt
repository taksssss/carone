package io.github.taksssss.carone

/**
 * 帧率提示判据：只回答「这条流是不是真的慢」（[WARN]），不做方向判断。
 * 应用读不到 Car+ 真实档位，提示文案是固定的两面建议，由使用方按情况选。
 * 只看实测帧率：协商值（0x10008 field 3）恒报 60，不可信；VFR 静止画面帧率低也不算证据。
 */
object FpsHint {

    /** 对端没报帧率（协商值 ≤1），不提示。 */
    const val SKIP_UNKNOWN = 0

    /** 实测峰值超过 30，按 60 帧档，不提示。 */
    const val SKIP_MEASURED = 1

    /** 证据不足：画面没动过，可反悔，继续观察（别置 saidFpsWarn）。 */
    const val SKIP_STILL = 2

    /** 确实慢；提示文案固定，不做方向判断。 */
    const val WARN = 3

    /** 历史常量，判据不再产出，仅为自测保留。 */
    const val ADVISE_30 = 4

    /** 观测时间不满 [OBSERVE_MIN_MS]，可反悔，继续等。 */
    const val SKIP_EARLY = 5

    /** 实测超过 30 即按 60 帧档（30 档偶尔会抖到 30）。 */
    const val MEASURED_ENOUGH = 30

    /** 「画面在动」的最低帧率，8 是肉眼可见下限。 */
    const val ACTIVE_MIN = 8

    /** 最短观测 20 秒，兜底断断续续的画面；连续低走 [quickVerdict]。 */
    const val OBSERVE_MIN_MS = 20000L

    /** 快判：连续 5 个采样低才算证据（一冲高即清零）。 */
    const val QUICK_SAMPLES = 5

    /** 快判窗口里至少 4/5 个采样画面在动。 */
    const val QUICK_ACTIVE = 4

    /** 判定「见过此帧率」所需的动画采样数（采样 1 秒一次，10 ≈ 10 秒）。 */
    const val ACTIVE_SAMPLES = 10

    /** 20/30 帧分界：实测峰值 >24 算 30 档，留 4 帧抖动余量。 */
    const val TIER_SPLIT = 24

    /** 档位：20 帧。 */
    const val TIER_20 = 20

    /** 档位：30 帧。 */
    const val TIER_30 = 30

    /** 档位：60 帧（或更高）。 */
    const val TIER_60 = 60

    /** 档位：不知道（既没测到、协商也没报）。 */
    const val TIER_UNKNOWN = 0

    /** 采样是否算「画面在动」：动起来但没到 60。 */
    @JvmStatic
    fun isActive(fps: Int): Boolean = fps >= ACTIVE_MIN && fps <= MEASURED_ENOUGH

    /** 只判证据与档位、不看时长（自测及调用方自行把关时长用）。 */
    @JvmStatic
    fun decision(negotiated: Int, measuredPeak: Int, activeSamples: Int): Int =
            decision(negotiated, measuredPeak, activeSamples, OBSERVE_MIN_MS)

    /**
     * 快判：连续低且多数采样在动，立刻判 [WARN]，不等 [OBSERVE_MIN_MS]。
     * @param negotiated 协商帧率（0x10008 field 3），0/1 = 没报
     * @param lowSamples 连续低于 30 的采样数（一冲高清零）
     * @param lowActive  窗口内画面在动的采样数
     */
    @JvmStatic
    fun quickVerdict(negotiated: Int, lowSamples: Int, lowActive: Int): Int {
        if (negotiated <= 1) {
            return SKIP_UNKNOWN               // 手机端没报帧率，拿它劝人改设置没有说服力
        }
        if (lowSamples < QUICK_SAMPLES) {
            return SKIP_EARLY
        }
        if (lowActive < QUICK_ACTIVE) {
            return SKIP_STILL
        }
        return WARN   // 只判「确实慢」，方向交给 [direction]
    }

    /**
     * 按证据与时长下结论。
     * @param negotiated 握手协商帧率（0x10008 field 3）
     * @param measuredPeak 实测最高帧率（0 = 没测到）
     * @param activeSamples 画面在动的采样数
     * @param observedMs 预热后观测时长（ms）
     */
    @JvmStatic
    fun decision(negotiated: Int, measuredPeak: Int, activeSamples: Int, observedMs: Long): Int {
        if (measuredPeak > MEASURED_ENOUGH) {
            return SKIP_MEASURED
        }
        if (negotiated <= 1) {
            return SKIP_UNKNOWN
        }
        if (observedMs < OBSERVE_MIN_MS) {
            return SKIP_EARLY
        }
        if (activeSamples < ACTIVE_SAMPLES) {
            return SKIP_STILL
        }
        if (measuredPeak <= 0) {
            return SKIP_UNKNOWN
        }
        return WARN
    }

    /** 实际档位：实测优先，完全测不到时才用协商值兜底。 */
    @JvmStatic
    fun tier(negotiated: Int, measuredPeak: Int): Int {
        if (measuredPeak > MEASURED_ENOUGH) {
            return TIER_60
        }
        if (measuredPeak > 0) {
            return if (measuredPeak > TIER_SPLIT) TIER_30 else TIER_20
        }
        return when {
            negotiated >= 60 -> TIER_60
            negotiated > TIER_SPLIT -> TIER_30
            negotiated > 1 -> TIER_20
            else -> TIER_UNKNOWN
        }
    }

    /** 结论是否「还不是结论，继续观察」（调用方别置 saidFpsWarn）。 */
    @JvmStatic
    fun isPending(decision: Int): Boolean =
            decision == SKIP_STILL || decision == SKIP_EARLY

    /** 日志/界面用的一句话说明。 */
    @JvmStatic
    fun describe(decision: Int): String = when (decision) {
        SKIP_UNKNOWN -> "手机端没报帧率，不提示"
        SKIP_MEASURED -> "实测画面超过 30 帧，按 60 帧档处理，不提示"
        SKIP_EARLY -> "观测时间还不够，证据不足，继续等"
        SKIP_STILL -> "画面还没动起来，证据不足，继续等"
        ADVISE_30 -> "（历史常量，不再产出）调回 30 帧"
        WARN -> "实测帧率确实偏低，提示改到 60；已是 60 仍卡则建议改回 30"
        else -> "证据不足，继续观察"
    }
}
