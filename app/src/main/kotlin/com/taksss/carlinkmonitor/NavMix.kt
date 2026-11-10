package com.taksss.carlinkmonitor

import java.util.ArrayDeque
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 导航播报 → 音乐主轨的**混音缓冲**（纯逻辑，不碰 Android，可自测）。
 *
 * **为什么要合并成一条轨**：反复试过「第二条 AudioTrack 怎么开」的几种写法
 * （换 usage、换采样率、空闲暂停、加密钥兜底），表现始终是「开始导航后音乐异常，
 * 暂停重新播放才恢复」。而数据侧一直健康（写入量在涨、播放头在走、欠载 0），
 * 说明坏的不是数据，是
 * **系统里多出来的那条流本身** —— 多一条流就多一次路由/音量策略的重算，
 * 而那份策略是车机 ROM 管的，我们改不动。
 *
 * 所以不再让系统看见第二条流：播报在应用层混进音乐那一条 PCM 流里，
 * 声卡上永远只有**一条**流、一个采样率、一个 usage。
 *
 * ### 破音与杂声是怎么来的
 * 最初的做法是**直接相加** `music + nav`，而且两边都是满幅增益：
 * ```
 * 音乐 rms≈6500（峰值按 12dB 峰均比算 ≈26000）
 * 播报人声峰值也常在 15000~25000
 * 相加 → 经常越过 32767 → 硬钳位削波 → 听感正是「破音 + 沙沙的杂声」
 * ```
 * 另一处更隐蔽：**块与块之间没有过渡**。播报从「没有」突然变成满幅，
 * 波形在 0 到 20000 之间瞬跳一次，那一帧在喇叭上就是「咔」的一声 —— 每句播报
 * 开头、结尾各一次，用户会一起描述成「破音」。
 *
 * 现在的做法是三件事：**音乐让路（duck）+ 软限幅 + 6ms 淡入淡出**。
 * 这也是车机原厂的做法：播报优先，音乐压 -10dB，谁也不削波。
 */
internal class NavMix {

    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0

    /** 当前「播报存在度」0..1：让音乐的音量跟着播报平滑过渡，不是突降突升。 */
    private var level = 0.0

    /** 播报开始之后，连续静音了多少帧（超过 [HOLD_MS] 就认为说完了）。 */
    private var silentFrames = 0L

    /**
     * 48000 → 主轨采样率换算时**留给下一块的小数相位**（0 ~ 一步长）。
     *
     * 主轨常常是 44100Hz（对端谈下来多少就是多少），而播报统一是 48000。
     * 以前每块各自调一次 `Resample.convert`：每块都从相位 0 开始，
     * 于是块与块之间的时间轴被反复掰正 —— 每秒四十几次、每次最多一个采样（22µs）的跳变，
     * 听感是播报上蒙了一层细碎的「沙沙」，夹杂着「一顿一顿」。
     * 把这个小数位留着，下一块接着走，波形就是连续的。
     */
    private var rsPos = 0.0

    /**
     * 起播前先攒多少字节才开口（**抖动缓冲**）。
     *
     * 对端按 32ms 一块送播报，而混音是「要一块、从队列里取一块」——
     * 队列深度是 0 的时候，只要对端晚到几毫秒，这一块就取不到，
     * 播报里立刻多出一段静音，听感正是「一顿一顿」。
     *
     * 攒两块的量（约 64ms）再开口：之后消费速度和到达速度相等，这点余量会一直留着，
     * 挡掉网络的抖动。代价是播报晚 64ms 出声，听不出来。
     */
    private var prefillBytes = 0

    /** 设置起播前的抖动缓冲（毫秒，按 48k 双声道折算）。0 = 来一块就播。 */
    @Synchronized
    fun setPrefillMs(ms: Int) {
        prefillBytes = maxOf(0, ms) * 48000 * 4 / 1000
    }

    @Volatile
    private var pushed = 0L

    @Volatile
    private var dropped = 0L

    @Volatile
    private var mixed = 0L

    /** 被软限幅压过的样本数 —— 这个数在涨说明混音真的在削峰。 */
    @Volatile
    private var clipped = 0L

    /** 入队一段 **48000Hz 双声道 16bit** 的 PCM（超容量就丢最旧的）。 */
    @Synchronized
    fun push(pcm0: ByteArray?) {
        if (pcm0 == null || pcm0.isEmpty()) {
            return
        }
        var pcm = pcm0
        pushed += pcm.size
        if (pcm.size > CAP_BYTES) {
            // 单块就超过上限（对端偶尔会一次送一大段）：只留最后 CAP_BYTES 字节，
            // 前面的丢掉 —— 播报听的是「现在在说什么」，旧的那段已经没意义了。
            val keep = CAP_BYTES and 3.inv()
            val cut = pcm.size - keep
            dropped += cut
            val tail = ByteArray(keep)
            System.arraycopy(pcm, cut, tail, 0, keep)
            pcm = tail
        }
        while (queue.isNotEmpty() && queued + pcm.size > CAP_BYTES) {
            val old = queue.pollFirst()
            if (old != null) {
                queued -= old.size
                dropped += old.size
            }
        }
        queue.addLast(pcm)
        queued += pcm.size
    }

    /**
     * 播报这一刻在不在说话。
     *
     * 「说话」包含句间那几百毫秒的停顿（[level] 还没放回去）—— 这正是主轨**不能变速**的
     * 那些时刻：播报数据按实时 32ms 一块送过来，主轨一旦用 1.1 倍速往外放，
     * 播报就会被吃掉 10%，队列一会儿就空，句子里被挖出一道道静音（听感正是「卡顿」）。
     */
    @Synchronized
    fun speaking(): Boolean = level > 0.001

    @Synchronized
    fun pending(): Int = queued

    /** 队列里还剩多少毫秒的播报（HUD 用：这个数一直很大 = 混音被卡住了）。 */
    @Synchronized
    fun pendingMs(): Int = queued / (48000 * 4 / 1000)

    @Synchronized
    fun clear() {
        queue.clear()
        queued = 0
        rsPos = 0.0
        level = 0.0
        silentFrames = 0
    }

    /**
     * 从队列里取够 [dstFrames] 帧播报，并转成主轨的采样率/声道。
     *
     * 两条路：
     * ```
     *   主轨就是 48000/立体声   → 原样搬（绝大多数情况）
     *   主轨是别的采样率       → 按 [rsPos] 接着上一块的小数相位做线性插值
     * ```
     * 数据不够（播报刚起头、或者被对端断了一下）时退回「从相位 0 重来」——
     * 那一段本来就听不出连续性，别再留着半块相位去凑。
     */
    private fun pull(dstFrames: Int, dstRate: Int, dstCh: Int): ByteArray {
        val fast = dstRate == 48000 && dstCh == 2
        val step = if (fast) 1.0 else 48000.0 / dstRate
        // 按「帧数」取量，不按毫秒凑字节：凑字节会算出 4 的非整数倍，
        // 一旦取走奇数字节，队列里剩下的数据就整体错开一个字节 ——
        // 之后每个 16bit 样本的高低字节互换，听感就是一片噪声。
        val needFrames = if (fast) {
            dstFrames
        } else {
            // 多要两帧：插值要用到 i0 与 i0+1，而且块尾要留一帧给下一块的相位
            (rsPos + (dstFrames - 1) * step).toInt() + 2
        }
        var want = min(needFrames * 4, queued)
        want = want and 3.inv()
        if (want < 8) {
            rsPos = 0.0
            return ByteArray(0)
        }
        val src = ByteArray(want)
        var off = 0
        while (off < want && queue.isNotEmpty()) {
            val b = queue.peekFirst()
            val n = min(b.size, want - off)
            System.arraycopy(b, 0, src, off, n)
            off += n
            queued -= n
            queue.pollFirst()
            if (n < b.size) {
                // 只取走一部分：剩下的挪到新数组里留在队头
                val rest = ByteArray(b.size - n)
                System.arraycopy(b, n, rest, 0, rest.size)
                queue.addFirst(rest)
            }
        }
        val frames = want / 4
        if (fast) {
            rsPos = 0.0
            return src
        }
        // 够不够插出这么多帧？不够就退回「从 0 相位重来」的老路
        val maxOut = ((frames - 2 - rsPos) / step).toInt() + 1
        if (maxOut < dstFrames) {
            rsPos = 0.0
            return Resample.convert(src, 48000, 2, dstRate, dstCh) ?: ByteArray(0)
        }
        val out = ByteArray(dstFrames * dstCh * 2)
        for (j in 0 until dstFrames) {
            val pos = rsPos + j * step
            val i0 = pos.toInt()
            val f = pos - i0
            val l = lerp(at48(src, i0, 0), at48(src, i0 + 1, 0), f)
            val r = lerp(at48(src, i0, 1), at48(src, i0 + 1, 1), f)
            val base = j * dstCh * 2
            if (dstCh == 1) {
                put16(out, base, (l + r) / 2)
            } else {
                put16(out, base, l)
                put16(out, base + 2, r)
            }
        }
        // 记下这一块走到的位置：整数帧算「已消费」，小数留给下一块
        val next = rsPos + dstFrames * step
        val consumed = next.toInt()
        rsPos = next - consumed
        if (consumed < frames) {
            val rest = ByteArray((frames - consumed) * 4)
            System.arraycopy(src, consumed * 4, rest, 0, rest.size)
            queue.addFirst(rest)
            queued += rest.size
        }
        return out
    }

    /** 读 48000 双声道缓冲里的一个样本（有符号 16bit）。 */
    private fun at48(src: ByteArray, frame: Int, ch: Int): Int {
        val off = (frame * 2 + ch) * 2
        if (off < 0 || off + 1 >= src.size) {
            return 0
        }
        return (((src[off + 1].toInt() and 0xff) shl 8) or (src[off].toInt() and 0xff)).toShort().toInt()
    }

    private fun lerp(a: Int, b: Int, f: Double): Int = (a + (b - a) * f).roundToInt()

    @Synchronized
    fun resetStats() {
        pushed = 0
        dropped = 0
        mixed = 0
        clipped = 0
    }

    /** 已经混进主轨的字节数（≈「真的放出去了多少」）。 */
    fun mixed(): Long = mixed

    fun dropped(): Long = dropped

    fun pushed(): Long = pushed

    /** 软限幅压过的样本数。涨 = 混音在削峰（这一版已经压过，不再有硬削波的破音）。 */
    fun clipped(): Long = clipped

    /**
     * 把导航数据按「音乐让路 + 软限幅 + 淡入淡出」叠加进 `dst`（就地改写）。
     *
     * @param dst     主轨的一块 PCM（16bit）；**会被改写**
     * @param dstRate 主轨采样率
     * @param dstCh   主轨声道数
     * @return 实际叠加了多少字节的导航数据（0 = 这段没有播报，主轨原样）
     */
    @Synchronized
    fun mixInto(dst: ByteArray?, dstRate: Int, dstCh: Int): Int {
        if (dstRate <= 0 || (dstCh != 1 && dstCh != 2)) {
            return 0
        }
        val frame = dstCh * 2                       // 一个采样帧的字节数
        if (dst == null || dst.size < frame) {
            return 0
        }
        val dstFrames = dst.size / frame
        if (dstFrames <= 0) {
            return 0
        }
        if (level <= 0 && queued < prefillBytes) {
            // 起播前先攒够抖动缓冲：见 [prefillBytes]
            return 0
        }
        if (queued <= 0) {
            // ★ 队列这一刻空了**不等于播报结束**。
            //
            // 对端每 32ms 送一块，主轨一块可能只有 20ms ——「这块取完、下一块还没到」
            // 是常态。以前这里直接 release()：让路幅度按 [RELEASE_MS] 往回放，
            // 下一块来了再花 [FADE_MS] 淡回来。于是播报期间音频幅度每隔几十毫秒起伏一次，
            // 听感就是「一顿一顿、比之前更卡」。
            // 现在和「句间停顿」走同一条路：先保持让路，连续 [HOLD_MS] 没有新数据
            // 才算这段播报说完。
            if (level <= 0) {
                return 0
            }
            silentFrames += dstFrames
            if (silentFrames > holdFrames(dstRate)) {
                return release(dst, dstRate, dstCh, frame)
            }
            applyGain(dst, 0, dstFrames, frame, dstCh, level)
            return 0
        }
        val navArr = pull(dstFrames, dstRate, dstCh)
        if (navArr.isEmpty()) {
            return 0
        }
        val nFrames = min(dstFrames, navArr.size / frame)
        // 播报块本身可能是「静音」（对端在句间停顿、词间停顿都按定长 32ms 送）。
        // ★ 静音块**也必须让音乐继续让路**，只是不往里加播报样本。
        //   若按「静音就不混」处理，「不混」= 音乐原样满音量写出去，
        //   于是 47% 的块把音乐抬回 100%、53% 的块压到 30%，32ms 一跳 ——
        //   用户听到的就是「播报时音乐断断续续」。
        val voice = nFrames > 0 && audible(navArr, nFrames, frame)
        if (!voice) {
            silentFrames += dstFrames
            if (level <= 0) {
                return 0                      // 从来没开始播，主轨一个字节都不碰
            }
            if (silentFrames > holdFrames(dstRate)) {
                // 连续静音超过 HOLD：这段播报结束了，把音乐慢慢放回去
                return release(dst, dstRate, dstCh, frame)
            }
            // 还在播报里的一段停顿：保持让路，不加播报
            applyGain(dst, 0, dstFrames, frame, dstCh, level)
            return 0
        }
        silentFrames = 0
        val fadeFrames = maxOf(1, dstRate * FADE_MS / 1000)
        val step = 1.0 / fadeFrames
        val duckSpan = 1.0 - MUSIC_DUCK
        var clip = 0L
        for (j in 0 until nFrames) {
            // 只有「淡入」：0 → 1。淡出交给 release() —— 按「队列空了」就淡出是错的：
            // 播报数据每 32ms 才来一块，写入比它快，几乎每块都会「取完就空」，
            // 那样每 32ms 就淡出一次，语音会变成 187Hz 的颤音。
            if (level < 1.0) {
                level = min(1.0, level + step)
            }
            val lv = level
            val mg = 1.0 - lv * duckSpan          // 音乐：1 → MUSIC_DUCK
            val ng = NAV_GAIN * lv                // 播报：0 → NAV_GAIN
            val base = j * frame
            for (c in 0 until dstCh) {
                val p = base + c * 2
                val a = s16(dst, p)
                val b = s16(navArr, p)
                val v = (a * mg + b * ng).roundToInt()
                val lim = softLimit(v)
                if (lim != v) {
                    clip++
                }
                put16(dst, p, lim)
            }
        }
        if (clip > 0) {
            clipped += clip
        }
        // 这一块的音乐比播报数据长（播报数据还没到齐）：尾巴也必须保持让路，
        // 否则同一块里前半段 30%、后半段 100%，又是一次「跳音量」。
        applyGain(dst, nFrames, dstFrames, frame, dstCh, level)
        mixed += nFrames * frame
        return nFrames * frame
    }

    /** 只调音量（不加播报）：把 `[from, to)` 这段音乐乘上 `mg`。 */
    private fun applyGain(dst: ByteArray, from: Int, to: Int, frame: Int, dstCh: Int, level: Double) {
        val mg = 1.0 - level * (1.0 - MUSIC_DUCK)
        if (mg >= 0.9999) {
            return
        }
        for (j in from until to) {
            val base = j * frame
            for (c in 0 until dstCh) {
                val p = base + c * 2
                put16(dst, p, (s16(dst, p) * mg).roundToInt())
            }
        }
    }

    /**
     * 播报结束：把音乐的音量从 duck 状态平滑放回 1.0。
     *
     * 只在 `level > 0` 时动 dst，其余情况一个字节都不碰
     * （没有播报的场景下主轨必须原样写进声卡）。
     *
     * @return 0 —— 没有叠加任何播报数据，调用方不必记账
     */
    /** 「多久没有新数据就算这段播报说完了」。 */
    private fun holdFrames(rate: Int): Long = maxOf(1, rate * HOLD_MS / 1000).toLong()

    private fun release(dst: ByteArray, dstRate: Int, dstCh: Int, frame: Int): Int {
        if (level <= 0) {
            return 0
        }
        val frames = dst.size / frame
        val rampFrames = maxOf(1, dstRate * RELEASE_MS / 1000)
        val step = 1.0 / rampFrames
        val duckSpan = 1.0 - MUSIC_DUCK
        for (j in 0 until frames) {
            level = maxOf(0.0, level - step)
            if (level <= 0) {
                break                                // 已经满幅，后面不用再算
            }
            val mg = 1.0 - level * duckSpan
            val base = j * frame
            for (c in 0 until dstCh) {
                val p = base + c * 2
                put16(dst, p, (s16(dst, p) * mg).roundToInt())
            }
        }
        return 0
    }

    companion object {
        /** 播报在的时候音乐压到多少（0.30 ≈ -10.5dB）。车机原厂也这么干：播报优先。 */
        const val MUSIC_DUCK = 0.30

        /** 播报自身增益：留约 1dB 余量，别顶到 0dBFS。 */
        const val NAV_GAIN = 0.90

        /** 淡入时长。0 → 满幅的瞬跳就是「咔」，6ms 足够听不出来。 */
        const val FADE_MS = 6

        /**
         * 播报没声音了之后，音乐继续让路多久。
         *
         * **关键改动**：日志里 `播报体检 静音 47%` —— 导航语音有一半的块
         * 是静音（句间停顿、词间停顿都按定长 32ms 送）。遇到静音块就直接「不混」，
         * 而「不混」意味着音乐**原样**写进声卡 = 满音量。于是音乐在 0.30 ↔ 1.00 之间
         * 每 32ms 跳一次，用户听到的就是「播报时音乐断断续续」。
         *
         * 所以：一旦开始播报，音乐就保持让路，静音块也不再抬回来；只有连续静音超过
         * 这个时长，才认为这段播报真的结束了。
         */
        const val HOLD_MS = 600

        /** 播报结束后音乐恢复满幅的时长。太快就是「咚」一下，250ms 听着自然。 */
        const val RELEASE_MS = 250

        /** 软限幅起点：正常电平（< -2dBFS）完全不动，只有峰值才被压。 */
        const val KNEE = 26000

        /** 约 400ms（48k 双声道 16bit = 192KB/s）。播报晚 400ms 就错过路口了，宁可丢旧的。 */
        /**
         * 播报队列上限（**1200ms**）。
         *
         * 原来 400ms：主轨换格式 / 重建那一下混音会停一秒左右，播报还在按 32ms 一块进来，
         * 400ms 的容量立刻顶满 → 丢最旧 → 现场日志里就是 `dropped 109KB`（≈0.57 秒的播报被扔掉）。
         * 抬到 1200ms 让这种瞬时停顿能兜住；真要是长时间不混音，丢的也是整整一大段，
         * 不会像 400ms 那样「每满一次切掉一截」。
         */
        private const val CAP_BYTES = 48000 * 2 * 2 * 1200 / 1000

        /**
         * 这一段里到底有没有「人声」。
         *
         * 每 8 帧抽一个有符号样本，只找峰值 —— 判断「有没有声音」不需要精确的 rms，
         * 而且每 32ms 一块、48k 采样下这点开销可以忽略。
         *
         * 阈值取 256（≈ -42dBFS）：低于它的一定是数字静音或极低的底噪，
         * 这时候压音乐没有任何意义。
         */
        private fun audible(nav: ByteArray, nFrames: Int, frame: Int): Boolean {
            var j = 0
            while (j < nFrames) {
                val p = j * frame
                val v = s16(nav, p)
                if (v > 256 || v < -256) {
                    return true
                }
                j += 8
            }
            return false
        }

        /**
         * 软限幅：`KNEE` 以下原样通过；以上按 `y = x/(1+x)` 平滑压到 32767。
         *
         * 为什么不用硬钳位：硬钳位把波形顶端切平，等于给信号叠了一堆高频谐波，
         * 听感就是「破」。软限幅在拐点处导数为 1，连续、不产生新的跳变。
         */
        private fun softLimit(v: Int): Int {
            if (v > KNEE) {
                val over = v - KNEE
                val room = 32767 - KNEE
                return KNEE + ((room.toLong() * over) / (over + room)).toInt()
            }
            if (v < -KNEE) {
                val over = -v - KNEE
                val room = 32767 - KNEE
                return -(KNEE + ((room.toLong() * over) / (over + room)).toInt())
            }
            return v
        }

        private fun s16(b: ByteArray, off: Int): Int =
            (((b[off + 1].toInt() and 0xff) shl 8) or (b[off].toInt() and 0xff)).toShort().toInt()

        private fun put16(b: ByteArray, off: Int, v: Int) {
            val s = v.coerceIn(-32768, 32767).toShort()
            b[off] = (s.toInt() and 0xff).toByte()
            b[off + 1] = ((s.toInt() shr 8) and 0xff).toByte()
        }
    }
}
