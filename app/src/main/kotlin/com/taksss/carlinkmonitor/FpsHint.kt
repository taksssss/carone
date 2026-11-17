package com.taksss.carlinkmonitor

/**
 * 「帧率」提示的判据 —— 纯逻辑，自测见 `[28]`。
 *
 * 判据回答两个问题，答案不同、建议也不同：
 *
 * ```
 *   协商 20 / 30，实测也是这个档        → 「帧率不足」：去手机端往上调
 *   协商 60，实测峰值连 31 都到不了      → 「60 帧撑不住」：建议调回 30（见 [ADVISE_30]）
 * ```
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
 * 所以判据分三步走：
 *
 * ```
 *   第一步：先证明「画面真的在动」—— 累计足够多次采样落在 [ACTIVE_MIN, 30] 区间；
 *           画面不动（fps < ACTIVE_MIN）的那些采样不算证据，只是等下去
 *   第二步：动起来之后，整段观察里**峰值**超过 30 → 60 帧档跑得动，不提示；
 *           峰值始终没超 30 → 再看协商值：报 60 的是「撑不住」，报 20/30 的是「档位低」
 *   第三步：什么时候下结论 —— **只认「看满 20 秒 + 峰值始终没超过 30」**：
 *           等满 [OBSERVE_MIN_MS] 且攒够 [ACTIVE_SAMPLES] → 才判（V106）
 *           [quickVerdict] 那条「连续低 5 秒就出声」（V138）**212 起停用**：
 *           误判太多（换分辨率等 IDR、首页刚起来、用户停在静止画面上都能凑够样本），
 *           函数留着是因为它有自测，将来若要恢复快判可以直接接回去
 * ```
 *
 * 判据是单向的：峰值为高 → 一定不提示；峰值为低且没动过 / 没看够时间 → **不下结论**
 * （[SKIP_STILL] / [SKIP_EARLY]），继续等 —— 静止画面本来就没什么可抱怨的。
 */
object FpsHint {

    /** 对端没报帧率（`parseVideoFormat` 的 `max(1, …)` 兜底值）—— 不知道，别提示。 */
    const val SKIP_UNKNOWN = 0

    /** 实测峰值超过 30 帧 —— 按 60 帧档算，不提示。 */
    const val SKIP_MEASURED = 1

    /**
     * 证据还不够：画面基本没动过，现在下结论必然误报 —— 再等等，别当成「已判完」。
     *
     * 这是本判据唯一一个**可以反悔**的结论：调用方看到它要继续观察，不能置
     * `saidFpsWarn`。刚连上时画面是定住的（VFR 下帧率天然是 0~3），把这当成
     * 「只有 20/30 帧」就是历次误报的根源。
     */
    const val SKIP_STILL = 2

    /** 20/30 这类不足 60 的帧率 —— 「档位太低」，往上调就行。 */
    const val WARN = 3

    /**
     * 手机端**已经**设成 60 帧，但这台设备实测峰值连 31 都到不了。
     *
     * 低端机型上很常见：调了 60 帧也还是卡，实际跑不到 30。这时候正确的建议不是
     * 「再往上调」（已经到顶了），而是**调回 30** —— 稳在 30 帧比「标称 60、实际 20 几」
     * 顺得多，解码与渲染的负担也小一半。和 [WARN] 分开，是因为两句提示的动作相反：
     * 一个让用户调高，一个让用户调低，混在一起必然有人照着做反。
     */
    const val ADVISE_30 = 4

    /**
     * 观测期还没满 [OBSERVE_MIN_MS]：**这不是结论**，继续等。
     *
     * 和 [SKIP_STILL] 一样是「可以反悔」的中间状态；分开只是因为日志要能看出
     * 到底是「时间没到」还是「画面没动」。
     */
    const val SKIP_EARLY = 5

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
     * **最短观测时间**：第一帧上屏、预热结束之后，至少要看这么久才允许下结论。
     *
     * 这曾经是压误报的主要闸门（V106 从 4 秒放宽到 20 秒）：4 秒窗口里用户随手上下划两下
     * 就凑够证据，而 60 帧档起步那一两拍（解码器追时间轴、对端刚补完丢包）峰值只有 20 几。
     * 但 20 秒的代价太大 —— 真的卡的时候，用户已经滑腻了才弹窗，上下文早就断了。
     *
     * V138 起改用 [quickVerdict] 的「连续低」快判（[QUICK_SAMPLES] 秒，约 7 秒出声），
     * 这里的 20 秒退回成**兜底路径**：只在「画面断断续续地动」这种快判攒不出连续窗口的
     * 情况下才用到（动一秒停一秒，20 秒里凑够 [ACTIVE_SAMPLES] 秒）。
     */
    const val OBSERVE_MIN_MS = 20000L

    /**
     * 快判窗口：**连续**这么多个采样都跑不到 60 帧档，才算证据（每秒一个采样）。
     *
     * 和 [OBSERVE_MIN_MS] 的区别是「连续」二字：60 帧档起步那几拍会自己冲高清零，
     * 只有一直低才留得下这个计数。所以 5 秒的连续窗口比 20 秒的松散窗口更不容易误报，
     * 而且快得多（实测 7 秒左右出提示，原来要 21 秒）。
     */
    const val QUICK_SAMPLES = 5

    /**
     * 这 [QUICK_SAMPLES] 个采样里，至少要几个是「画面在动」（[isActive]）。
     *
     * 4/5 —— 允许中间夹一个静止采样（滑动中途松手、动画停一拍），但**不允许**
     * 「画面一直定住」：VFR 下静止画面帧率天然是 0~3，那不能当成「卡」的证据。
     */
    const val QUICK_ACTIVE = 4

    /**
     * 要攒够多少个「画面在动」的采样点，才承认「确实见过这条流按这个帧率在跑」。
     *
     * 采样间隔 1 秒（[FpsHint] 的调用方按 [FpsHint.OBSERVE_MIN_MS] 的一半左右取值），
     * 所以 10 个 ≈ 10 秒的动画面 —— 也就是「20 秒观测里，得有 10 秒是真的在动」。
     * 少于此数时一次短促的滑动就能把 60 帧档误判成 30，这正是历次误报的来源。
     */
    const val ACTIVE_SAMPLES = 10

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
     * 「时间已经看够了」的重载：只判证据与档位，不看观测时长。
     *
     * 给自测和「时间由调用方另行把关」的场景用；真正的运行路径走带 [observedMs] 的那一个。
     */
    @JvmStatic
    fun decision(negotiated: Int, measuredPeak: Int, activeSamples: Int): Int =
            decision(negotiated, measuredPeak, activeSamples, OBSERVE_MIN_MS)

    /**
     * **快判**：连续 [QUICK_SAMPLES] 个采样都跑不到 60 帧档，且其中 [QUICK_ACTIVE] 个
     * 是「画面在动」→ 立刻下结论，不等 [OBSERVE_MIN_MS]。
     *
     * 为什么「连续」比「看够 20 秒」更可靠：60 帧档起步那一两拍确实低，但它**会爬上去**，
     * 一冲高调用方就把连续计数清零了（见 `maybeWarnFps`）；剩下的可能性只有
     * 「一直在低」和「对着静止画面」（后者被 [QUICK_ACTIVE] 挡掉）。
     *
     * 返回 [WARN] / [ADVISE_30] 才是结论；返回 [SKIP_EARLY]（连续窗口还没攒满）或
     * [SKIP_STILL]（动得不够）时调用方应退回 [decision] 继续等 —— 那条老路兜住
     * 「断断续续地动」的情形。
     *
     * @param negotiated  协商帧率（`0x10008` 的 field 3），0/1 = 没报。
     * @param lowSamples  连续「≤ [MEASURED_ENOUGH] 帧」的采样数（一冲高就清零）。
     * @param lowActive   这段连续窗口里「画面在动」的采样数。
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
        return if (negotiated >= 60) ADVISE_30 else WARN
    }

    /**
     * @param negotiated    握手协商出来的编码帧率（`0x10008` 的 field 3）。
     * @param measuredPeak  实测到的**最高**帧率（0 = 一帧都没测到）。
     * @param activeSamples 累计「画面在动」的采样点数（见 [isActive]）。
     * @param observedMs    预热结束后已经观测了多久（毫秒）。
     */
    @JvmStatic
    fun decision(negotiated: Int, measuredPeak: Int, activeSamples: Int, observedMs: Long): Int {
        // 实测跑得动 60 帧档：协商值怎么报都不必提示（这一条不需要证据，也不用等满时间）。
        if (measuredPeak > MEASURED_ENOUGH) {
            return SKIP_MEASURED
        }
        // <= 1 是「没报」：0 表示还没有值，1 是 max(1, …) 的兜底。
        // 拿它当「只有 1 帧」去提示，只会让提示显得不可信。
        if (negotiated <= 1) {
            return SKIP_UNKNOWN
        }
        // 时间没看够：60 帧档是「一阵一阵」发的，4 秒窗口里很可能只截到低的那几拍。
        // 先攒时间，这一条比下面「画面在动」更靠前 —— 画面动得再勤也不提前下结论。
        if (observedMs < OBSERVE_MIN_MS) {
            return SKIP_EARLY
        }
        // 两个「要提示」的结论都要证据：刚连上那几秒画面是定住的，这段的帧率既可能是
        // 「30 帧档在卡」也可能是「60 帧档对着静态画面」，分不出来 —— 只能等它动。
        if (activeSamples < ACTIVE_SAMPLES) {
            return SKIP_STILL
        }
        // 「攒够了在动的采样」却「一帧都没测到」是自相矛盾的输入（真动过，峰值不可能为 0）。
        // 不当成结论 —— 宁可不说，也不要凭一个说不通的数字去劝用户改设置。
        if (measuredPeak <= 0) {
            return SKIP_UNKNOWN
        }
        // 动过、而且峰值始终没超过 30 —— 这台设备跑不出 60 帧档。
        //
        // 协商值在这里才起作用，而且**方向相反**：
        //   协商 60/120 → 手机端已经调到顶了，该劝的是「降回 30」（[ADVISE_30]）
        //   协商 20/30  → 档位本来就低，该劝的是「往上调」（[WARN]）
        // 低端机型上「调了 60 还是很卡」正是前者：标称 60、实际只有 20 几，
        // 比老老实实跑 30 帧更费电也更不跟手。
        return if (negotiated >= 60) ADVISE_30 else WARN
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

    /**
     * 这个结论是不是「还不是结论，继续观察」。
     *
     * 调用方看到它**不能**置 `saidFpsWarn`（置了就再也不会判了），要继续采样。
     * 两个中间状态放一起，是为了让调用方只有一处需要记住这件事。
     */
    @JvmStatic
    fun isPending(decision: Int): Boolean =
            decision == SKIP_STILL || decision == SKIP_EARLY

    /** 日志/界面用的一句话说明，省得三处各写一遍。 */
    @JvmStatic
    fun describe(decision: Int): String = when (decision) {
        SKIP_UNKNOWN -> "手机端没报帧率，不提示"
        SKIP_MEASURED -> "实测画面超过 30 帧，按 60 帧档处理，不提示"
        SKIP_EARLY -> "观测时间还不够，证据不足，继续等"
        SKIP_STILL -> "画面还没动起来，证据不足，继续等"
        ADVISE_30 -> "协商的是 60 帧档，但实测跑不到 30 帧以上，建议调回 30 帧"
        else -> "帧率不足，提示用户去手机端往上调"
    }
}
