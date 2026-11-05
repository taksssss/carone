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

    @Synchronized
    fun pending(): Int = queued

    /** 队列里还剩多少毫秒的播报（HUD 用：这个数一直很大 = 混音被卡住了）。 */
    @Synchronized
    fun pendingMs(): Int = queued / (48000 * 4 / 1000)

    @Synchronized
    fun clear() {
        queue.clear()
        queued = 0
    }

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
        if (queued <= 0) {
            // 播报说完了（或还没来）：把音乐的音量平滑放回去。
            // 不能直接 level=0 —— 音乐从 0.30 跳回 1.00 是 10dB 的台阶，听感是「咚」一下。
            return release(dst, dstRate, dstCh, frame)
        }
        val dstFrames = dst.size / frame
        if (dstFrames <= 0) {
            return 0
        }
        // 按「帧数」取量，不按毫秒凑字节：凑字节会算出 4 的非整数倍，
        // 一旦取走奇数字节，队列里剩下的数据就整体错开一个字节 ——
        // 之后每个 16bit 样本的高低字节互换，听感就是一片噪声。
        val needFrames48 = (dstFrames * 48000.0 / dstRate).roundToInt()
        var take = min(needFrames48 * 4, queued)
        take = take and 3.inv()
        if (take <= 0) {
            return 0
        }
        var nav: ByteArray? = ByteArray(take)
        var off = 0
        while (off < take && queue.isNotEmpty()) {
            val b = queue.peekFirst()
            val n = min(b.size, take - off)
            System.arraycopy(b, 0, nav!!, off, n)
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
        if (dstRate != 48000 || dstCh != 2) {
            nav = Resample.convert(nav, 48000, 2, dstRate, dstCh)
        }
        val navArr = nav ?: return 0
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
            if (silentFrames > maxOf(1, dstRate * HOLD_MS / 1000).toLong()) {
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
        private const val CAP_BYTES = 48000 * 2 * 2 * 400 / 1000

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
