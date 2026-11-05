package com.taksss.carlinkmonitor

/**
 * 「帧率不足」提示的判据 —— 纯逻辑，自测见 `[28]`。
 *
 * 判据只回答一个问题：这条链路**实际**够不够 60 帧档。协商值不可信 ——
 * 对端可能没报（`parseVideoFormat` 会用 `max(1, …)` 兜成 1）、可能虚报，
 * 也可能报了 30 而实际按 60 在发。
 *
 * 所以以**观察窗口内的实测峰值**为准：出画面后一小段时间里出现过 31 帧以上的画面，
 * 就认定对端配的是 60 帧档，不提示；峰值没超才回头看协商值。
 *
 * 判据是单向的：峰值为高 → 一定不提示；峰值为低 → 不能反证卡顿，因为静止画面下
 * 编码端本来就不发帧，只作参考。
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
     * 实测超过这个帧率就认为对端配的是 60 帧档。
     *
     * 出画面后一小段时间内，只要出现过超过 30 帧的画面，就认为对端配的是 60 帧档。
     * 用 31 及以上（严格大于 30），因为「30 帧档」正常跑起来也可能偶尔抖到 30。
     */
    const val MEASURED_ENOUGH = 30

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
     * @param negotiated   握手协商出来的编码帧率（`0x10008` 的 field 3）。
     * @param measuredPeak 出画面后观察窗口内实测到的**最高**帧率（0 = 一帧都没测到）。
     */
    @JvmStatic
    fun decision(negotiated: Int, measuredPeak: Int): Int {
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
        return WARN
    }

    /**
     * 「实际是哪个档位」—— 提示文案里那个数字，也写进设置页的「上次帧率」。
     *
     * **实测优先，协商值只在完全测不到时兜底**：协商值只说明「对端说它配了多少」，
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
        SKIP_UNKNOWN -> "对端没报帧率，不提示"
        SKIP_ENOUGH -> "帧率够用，不提示"
        SKIP_MEASURED -> "实测画面超过 30 帧，按 60 帧档处理，不提示"
        else -> "帧率不足，提示用户去 Car+ 改"
    }
}
