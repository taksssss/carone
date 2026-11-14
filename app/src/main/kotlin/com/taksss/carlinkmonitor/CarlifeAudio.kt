package com.taksss.carlinkmonitor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * CarLife MEDIA 通道 → 扬声器。
 *
 * **抓包结论**（19:26 那次会话的真实字节）：
 * ```
 *   MEDIA id=0x30001 len=16  body=717d88ba78b3b217ec4eb57546c72ac2   ← AES 密文，解出来是参数
 *   MEDIA id=0x30006 len=4096 body=0000000000000000…                 ← 静音 PCM
 *   MEDIA id=0x30006 len=4096 body=1b00afff1400a8ff1000a6ff…         ← 真 PCM（S16LE）
 * ```
 * `0x30001` 解密后是 `08 c4 d8 02 10 02 18 10` + 8 字节 PKCS5 填充：
 * ```
 *   1: 44100   采样率
 *   2: 2       声道
 *   3: 16      位深
 * ```
 * 而 `0x30006` 是**明文** PCM —— 那串 `1b00 afff 1400 a8ff` 就是连续的小幅度
 * 采样（27, -81, 20, -88…），密文不会长这样。所以音频只需要「解 0x30001，0x30006 直接播」。
 *
 * 两条纪律：
 *  1. **写不能挡住读线程**：MEDIA 通道每秒近 180KB，读线程一停，七条通道都会被拖；
 *     所以只入队，另开一条线程 `AudioTrack.write(..., WRITE_BLOCKING)`；
 *  2. **参数变了就重建**：对端可能中途改采样率（比如切到通话），
 *     此时必须 release 再按新参数建，否则会一直「嘀嘀」响。
 */
internal class CarlifeAudio(ctx: Context?) {

    private val queue = ArrayDeque<ByteArray>()
    private val lock = ReentrantLock()
    private val arrival = lock.newCondition()

    /**
     * 导航播报的混音源。
     *
     * **为什么播报要和音乐并进这一条轨**：反复调过「第二条 AudioTrack
     * 怎么开」，表现一直是「开始导航后音乐异常，暂停重新播放才恢复」，而数据侧
     * 完全健康（写入量在涨、播放头在走、欠载 0）。多一条流就多一次系统路由/音量策略的
     * 重算，那份策略是车机 ROM 管的 —— 所以干脆不让系统看见第二条流：
     * 播报在应用层叠加到这条 PCM 上，声卡上永远只有一条流。
     */
    @Volatile
    private var navMix: NavMix? = null

    /** 已经叠进主轨的播报字节数（给 HUD 看「有没有真的混进去」）。 */
    @Volatile
    private var navMixed = 0L

    /** 被软限幅压过的样本数（涨 = 混音在削峰；破音如果还在，看这个数就知道是不是削波）。 */
    @Volatile
    private var navClip = 0L

    /** 整场会话的 PCM 体检（静音 / 正常 / 密文），不保留样本、只累加统计量。 */
    private val probe = PcmProbe.Accum()

    /**
     * 最近一个体检窗口（5 秒）的统计量。
     *
     * 为什么要它：累计值只会显示「整场里最响的那一下」，一旦某个瞬间响过一次，
     * 之后哪怕一直静音，那一行也会永远写着「峰 5410 正常」—— 完全看不出**现在**
     * 到底有没有声音。分开记，下一次日志就能回答「是数据没声，还是播不出去」。
     */
    private val window = PcmProbe.Accum()

    /** 焦点被抢后重试的次数（防止和别的应用来回抢）。 */
    private var focusRetries = 0
    private var lastRefocusAt = 0L

    /** 焦点是不是在我们手上（只有拿到才在丢的时候让出去，避免误判）。 */
    @Volatile
    private var focusHeld = false

    /** 播放头看门狗的现场（写进去了但声卡不消费）。 */
    private var lastOutAtDiag = 0L
    private var lastHeadAtDiag = 0L

    /** 已经走过的帧数（跨轨累计，见 [headFrames]）。 */
    private var headBase = 0L

    /** 播放头最后一次**真的往前走了**的时刻（0 = 这条轨还没走起来）。 */
    private var lastHeadAliveAt = 0L

    /** 上一次看到的播放头值（判断「有没有前进」）。 */
    private var lastHeadSeen = 0L

    /** 通话中：停止喂 PCM（通话期间系统把媒体流衰减并重路由）。 */
    private var inCall = false

    /**
     * 系统最后一次报「在通话」的时刻 —— **包括一闪而过的那种**。
     *
     * 为什么要单独记：系统的通话策略会把这条媒体流按住（现场实测只按 61% 的速率放），
     * 而「闪一下又恢复 NORMAL」**不会**把那个策略解掉。真正解除的只有重建一条新轨。
     * 所以只要最近 15 秒里系统说过「在通话」，出现「播放头跟不上」就直接重建，
     * 不再等第二个窗口 —— 多等 2 秒就是多 2 秒的卡顿。
     */
    private var lastCallModeAt = 0L

    /** 已经察觉到「系统说在通话」的时刻（0 = 没在观察）。见 [CALL_GHOST_MS]。 */
    private var callPendingAt = 0L

    /** 通话结束的时刻（日志里算「声音走了多久」）。 */
    private var callEndedAt = 0L

    /** 上一次「通话结束 → 重建轨」的时刻（防抖）。 */
    private var lastCallRebuildAt = 0L

    /** 挂断后的静默期截止时刻：到了才允许建新轨（见 [CALL_SETTLE_MS]）。 */
    private var settleUntil = 0L

    /** 通话/静默期里丢掉的块数。 */
    private var callSkipped = 0L

    /** 「通话后放弃劝它、老实留着这条轨」这条日志的节流时刻。 */
    private var lastPostCallGiveUpAt = 0L

    /** 静默期满之后又发现「消化不了」的次数（最多 [CALL_SETTLE_RETRIES] 次）。 */
    private var settleAttempt = 0

    /** 上一次轮询 `AudioManager.mode` 的时刻。 */
    private var lastModePollAt = 0L

    /** [outputHealthTick] 的采样窗口起点与当时的累计值。 */
    private var healthAt = 0L
    private var healthIn = 0L
    private var healthHead = 0L
    private var healthDrop = 0L
    private var healthUnder = 0

    /**
     * 「这一条 AudioTrack」的编号，每 [open]/[releaseTrack] 各加一。
     *
     * ★ 这是上一版最贵的那个 bug 的修法。`headFrames()` 靠 [headBase] 做成单调递增，
     * 所以**换轨那一刻 `dHead` 恒为 0** —— 一个跨越了「拆轨 + 静默 5 秒 + 建轨」的
     * 采样窗口算出来必然是 `consumed 0%`，于是判「这条轨被按住了」→ 再拆 → 再静默更久。
     * 现场（20:38:20~20:38:37）就这么空转了 18 秒：5.4 秒静默、重建、10.4 秒静默、重建。
     * 窗口一旦跨过一条轨，它测的就不是任何一条轨，**必须整段作废**。
     */
    private var trackGen = 0

    /** 当前采样窗口属于哪条轨（和 [trackGen] 不一致 = 跨轨了，作废重来）。 */
    private var healthGen = 0
    private var lastHealthRebuildAt = 0L

    /**
     * 「真的挂了一通电话」的时刻 —— 只由 [leaveCall] / [abandonForCall] 写。
     *
     * 和 [lastCallModeAt] 的区别：那个连「闪一下 IN_CALL 又回 NORMAL」也记（因为那种
     * 闪烁说明系统在借用通话通路，值钱）。但**通话后的那套「输出被按住」政策不能跟着闪
     * 一下就走** —— 现场 20:38:19.6 只闪了 1.3 秒，接着就按通话后待遇判了两次，两次都是
     * 假阳性，代价是 16 秒没声音。闪一下的结论本来就是「轨留着、只重钉路由」，它不该
     * 触发任何重建。
     */
    private var postCallAt = 0L

    /** 连续多少个窗口「播放头没跟上」（见 [outputHealthTick] 的去抖）。 */
    private var slowWindows = 0

    /**
     * 设备缓冲倍数（× `getMinBufferSize`）。默认 2（约 240ms）。
     *
     * 一旦真的观测到欠载就**永久**提到 3：欠载的听感是「一顿一顿」，比多 120ms 延迟糟得多。
     * 通话刚结束新建的那条轨天生更容易欠载（写线程正忙着重建、解码器还在追时间轴），
     * 所以那条路上直接按 3 倍建，见 [open]。
     */
    private var bufMul = 2

    /** 见过几次欠载（只用来「见过就加深、日志只打一次」）。 */
    private var underrunsSeen = 0

    /**
     * 这个时刻之前**不许改播放速度**。
     *
     * 刚建好的轨还在预热（我们自己也会先灌 120ms 再 play），这时候动
     * `setPlaybackParams` 等于在 Sonic 还没跑起来时重配一次 —— 现场听感就是「刚挂完电话
     * 音乐一顿一顿」。每条新建的轨给 3 秒静默期，之后再让它参与排水。
     */
    private var tempoFreezeUntil = 0L

    /**
     * 观察线程最后一次看到「系统说在通话」的时刻。
     *
     * **为什么不能只靠写线程里的 [modeTick]**：通话期间声卡会被系统暂停，
     * 我们的 `write()` 就直接**阻塞**在那里不动 —— 现场（19:29:07~09）就是这样：
     * 写线程卡了 2.9 秒，`modeTick` 一次都没跑到，于是既没进 `enterCall`，
     * 也没停止入队，队列在 3 秒里堆到上限（`queued 3072ms`），挂断后只能丢掉 135 块。
     *
     * 观察线程只做一件事：看到通话就记时间戳，**不碰任何轨道状态**。写线程解阻塞后
     * 一读就知道「刚才有过通话」，再自己去收拾。分工明确，不会有并发改状态的问题。
     */
    @Volatile
    private var callSeenAt = 0L

    /** 观察线程（每 [MODE_POLL_MS] 读一次 `AudioManager.mode`，只记时间戳）。 */
    private var callWatch: Thread? = null

    /** 「轨明明在写却没在播、我补了一次 play()」只提示一次，免得刷屏。 */
    private var saidPlayNudge = false

    /**
     * 队列里现在压着多少字节（近似「声音比画面晚多少」）。
     *
     * 入队加、出队减、丢块减 —— 用来把延迟压在一个固定目标附近，见 [tuneTempo]。
     */
    private var queuedBytes = 0L

    /** 当前播放速度倍率（1.0 = 原速）。见 [tuneTempo]。 */
    private var tempo = 1f
    private var lastTempoAt = 0L

    /** 这台机器的 AudioTrack 认不认变速（试过失败就不再试）。 */
    private var tempoBroken = false

    /** 上一次打「路由跑偏」日志的时刻（节流）。 */
    private var reassertLoggedAt = 0L
    private var stuckTicks = 0

    private val appCtx: Context? = ctx?.applicationContext
    private val am: AudioManager? = try {
        appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    } catch (e: Throwable) {
        null
    }

    private var focusListener: AudioManager.OnAudioFocusChangeListener? = null

    @Volatile
    private var rate = 44100

    @Volatile
    private var channels = 2

    @Volatile
    private var bits = 16

    @Volatile
    private var running = false

    @Volatile
    private var bytesIn = 0L

    /** 最后一块 PCM 到达的时刻（用来分开「对端停了」和「我们放不出」）。 */
    @Volatile
    private var lastPcmAt = 0L
    private var lastStallNoteAt = 0L

    @Volatile
    private var bytesOut = 0L

    @Volatile
    private var dropped = 0L

    @Volatile
    private var status = "idle"

    /** 系统媒体音量（0 表示按键静音 —— 这条比任何代码问题都常见）。 */
    @Volatile
    private var volumeText = "?"

    /** 当前音频输出设备（蓝牙/USB/扬声器）。路由错了就是「播了但听不见」。 */
    @Volatile
    private var routeText = "?"

    /** [AudioManager.getMode]：车载把系统切进通话模式时，媒体流会被按通话处理。 */
    @Volatile
    private var modeText = "?"
    private var lastMode: String? = null

    /** 音频焦点是否拿到（OEM 有时会把非焦点应用压成静音）。 */
    @Volatile
    private var focusText = "not requested"

    /** 系统媒体音量百分比（-1 = 读不到）。CarLife 送的是「音量之后」的音频，它直接决定音量大小。 */
    @Volatile
    private var volumePercent = -1
    private var volumeWarned = false

    @Volatile
    private var lastDiagAt = 0L

    @Volatile
    private var lastProbeLogAt = 0L

    private var track: AudioTrack? = null
    private var thread: Thread? = null
    private var rebuild = true

    /** 刚换过格式：下一次建轨失败只等 150ms（见循环里那段 sleep）。 */
    private var quickRetry = false

    /** 这条轨已经 play() 过没有（false = 还在预热，见 [primeLeft]）。 */
    private var started = false

    /** 预热还要写多少字节才 play()；0 = 不用预热。 */
    private var primeLeft = 0

    /** 预热总量（只用于日志）。 */
    private var primeBytes = 0

    fun bytesOut(): Long = bytesOut

    fun bytesIn(): Long = bytesIn

    fun dropped(): Long = dropped

    fun status(): String = status

    /** PCM 体检的人类可读版（HUD 与日志共用）。 */
    fun probeText(): String = probe.summary().toString()

    /** 有没有真的播出去过声音（字节 + 数据本身都算）。 */
    fun heardSomething(): Boolean = bytesOut > 0 && probe.audibleBlocks() > 0

    /** 重新开始统计（重连时用：新一轮的体检不该混进上一轮的峰值）。 */
    fun resetProbe() {
        probe.reset()
        window.reset()
        lastProbeLogAt = 0
    }

    /** 最近 5 秒窗口的体检（「现在有没有声音」看这个，别看累计值）。 */
    fun windowText(): String = window.summary().toString()

    /** 系统媒体音量，形如 `9/15`；`0/15` 就是「按了静音」。 */
    fun volumeText(): String = volumeText

    /** 当前音频输出设备，形如 `扬声器` / `蓝牙A2DP`。 */
    fun routeText(): String = routeText

    fun focusText(): String = focusText

    fun probe(): PcmProbe.Accum = probe

    /**
     * AudioTrack 的播放头（已消费的帧数）。
     *
     * **为什么必须看这个**：[bytesOut] 是我们「写进去多少」，
     * 它涨了只说明 memcpy 成功；播放头才说明声卡真的在消费。两者长期不动或差距
     * 一直在扩大，就是「写进去了、没被播」—— 设备独占、路由错误、AudioTrack 卡死
     * 都属于这一类，而这些情况 `write()` 不会报错。
     */
    fun headFrames(): Long {
        val t = track ?: return headBase
        return try {
            headBase + (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL)
        } catch (e: Throwable) {
            headBase
        }
    }

    /** 内建扬声器（没有就返回 null，交给系统按默认路由）。 */
    private fun builtinSpeaker(): AudioDeviceInfo? {
        val m = am ?: return null
        try {
            for (d in m.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    return d
                }
            }
        } catch (ignored: Throwable) {
        }
        return null
    }

    /** 系统是否认为「有音乐在播」：false 而我们在写，说明我们的轨没被算成媒体流。 */
    private fun musicActive(): Boolean {
        val m = am ?: return false
        return try {
            m.isMusicActive
        } catch (e: Throwable) {
            false
        }
    }

    /** 欠载次数：一直在涨说明我们喂得比声卡慢（听到的是断断续续的）。 */
    private fun underruns(): String {
        val t = track ?: return "?"
        return try {
            t.underrunCount.toString()
        } catch (e: Throwable) {
            "?"
        }
    }

    /** AudioTrack 状态：1=停止 2=暂停 3=播放。 */
    fun playStateText(): String {
        val t = track ?: return "idle"
        return try {
            when (t.playState) {
                AudioTrack.PLAYSTATE_PLAYING -> "playing"
                AudioTrack.PLAYSTATE_PAUSED -> "paused"
                AudioTrack.PLAYSTATE_STOPPED -> "stopped"
                else -> "?"
            }
        } catch (e: Throwable) {
            "error"
        }
    }

    /**
     * 播一段 300ms 的 1kHz 正弦 —— 绕开 CarLife 数据，单独验「输出链路」。
     *
     * 诊断价值在于它把「没声音」劈成两半：
     * ```
     *   测音有声音 → AudioTrack / 音量 / 路由都没问题，问题在 PCM 数据（多半是静音）
     *   测音也没声 → 别再看数据了，先解决输出：音量、蓝牙占用、车机音频通道
     * ```
     *
     * **走主轨**（排队头，下一块就播）：另建一条 AudioTrack 的旧做法，
     * 验的是「系统输出通不通」，验不到**我们这条轨**是不是被静音/挂错设备 ——
     * 而那才是「写了几兆字节、声卡也在走、就是没声音」时要查的东西。
     * 只有主轨还没建起来（音频参数帧还没到）时才退回独立轨。
     */
    fun playTestTone() {
        val t = track
        if (t != null && running && bits == 16) {
            injectTone()
            return
        }
        standaloneTone()
    }

    /** 把 300ms 正弦插到主轨队列的最前面（下一块就播），并回报声卡走了多少帧。 */
    private fun injectTone() {
        val r = rate
        val ch = channels
        val frames = max(1, r * 300 / 1000)
        val pcm = ByteArray(frames * ch * 2)
        for (i in 0 until frames) {
            val v = (sin(2 * PI * 1000.0 * i / r) * 12000).toInt().toShort()
            for (c in 0 until ch) {
                val p = (i * ch + c) * 2
                pcm[p] = (v.toInt() and 0xff).toByte()
                pcm[p + 1] = ((v.toInt() shr 8) and 0xff).toByte()
            }
        }
        val frameBytes = ch * 2
        val piece = 4096 - (4096 % frameBytes)
        lock.withLock {
            var end = pcm.size
            while (end > 0) {
                val start = max(0, end - piece)
                val part = ByteArray(end - start)
                System.arraycopy(pcm, start, part, 0, part.size)
                queue.addFirst(part)          // 队头：不被已经积压的 PCM 挡在后面
                end = start
            }
            arrival.signalAll()
        }
        val head0 = headFrames()
        AppLog.i("AUD", "Tone test: 300ms 1kHz (amplitude 12000) queued on the main track | volume "
                + volumeText + " | output " + routeText + " | " + playStateText()
                + " | head position " + head0 + " frames")
        val t = Thread({
            try {
                Thread.sleep(700)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Thread
            }
            val head1 = headFrames()
            val delta = head1 - head0
            AppLog.i("AUD", "Tone test result: the device consumed " + delta + " frames (300ms is about "
                    + (rate * 3 / 10) + " frames)" + (if (delta > rate / 10)
                " -> it played, so no sound means volume/routing/car audio channel"
            else " -> the device consumed nothing, the problem is on the output side (exclusive "
                    + "access or routed to a dead device)"))
        }, "carlinkmonitor-tone-check")
        t.isDaemon = true
        t.start()
    }

    /** 主轨还没建起来时的兜底：临时建一条独立轨，只验「系统输出通不通」。 */
    private fun standaloneTone() {
        val t = Thread({
            var tt: AudioTrack? = null
            try {
                val r = 44100
                val mn = AudioTrack.getMinBufferSize(r, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                val buf = max(if (mn > 0) mn else 16384, 16384)
                tt = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(r)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(buf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                tt.play()
                val frames = r * 400 / 1000
                val pcm = ShortArray(frames * 2)
                for (i in 0 until frames) {
                    val v = (sin(2 * PI * 1000.0 * i / r) * 9000).toInt().toShort()
                    pcm[i * 2] = v
                    pcm[i * 2 + 1] = v
                }
                val n = tt.write(pcm, 0, pcm.size)
                Thread.sleep(120)
                val head = tt.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                AppLog.i("AUD", "Tone test (main track not built yet, using a temporary one): wrote "
                        + n + " frames, head moved " + head + " frames (0 means nothing reached the device)"
                        + " | volume " + volumeText + " | output " + routeText
                        + " | main AudioTrack " + playStateText())
            } catch (e: Throwable) {
                AppLog.e("AUD", "Tone test failed (output path is broken)", e)
            } finally {
                if (tt != null) {
                    try {
                        tt.stop()
                    } catch (ignored: Throwable) {
                    }
                    try {
                        tt.release()
                    } catch (ignored: Throwable) {
                    }
                }
            }
        }, "carlinkmonitor-tone")
        t.isDaemon = true
        t.start()
    }

    /** 形如 `44100x2x16`。 */
    fun format(): String = rate.toString() + "x" + channels + "x" + bits

    fun isRunning(): Boolean = running

    /** 挂上导航混音缓冲：之后写进声卡的每一块都会先把播报叠进去。 */
    fun setNavMix(m: NavMix?) {
        navMix = m
    }

    /** 已经叠进主轨的播报字节数（0 = 播报没混进来）。 */
    fun navMixed(): Long = navMixed

    /**
     * 把**最终混好的** PCM 复制一份出去（浏览器模式用它送车机）。
     *
     * 为什么在混音之后取：导航播报是通过 [NavMix] 混进这条轨的，如果在 `feed()`
     * 那一端取，播报就丢了 —— 而「浏览器模式下车机听不到导航」比没有声音更糟。
     *
     * 在写线程上调用，**实现方必须立刻返回**（[WebBridge.pushAudio] 只做入队）。
     */
    @Volatile
    var tap: ((ByteArray, Int, Int) -> Unit)? = null

    /**
     * 浏览器模式：PCM 只送 [tap]，不进声卡（不排队、不建轨、不 write）。
     *
     * 判据由界面层给（浏览器模式且本机没开「本机音频」）。这时声卡那一路本来
     * 就是静音的，留着它只会给音频引入一串与声音无关的断点：换格式重建轨、
     * 欠载加深缓冲、队列满丢块 —— 每一个都会让浏览器听到「卡一下」。
     */
    @Volatile
    var tapOnly = false

    /** 本机声卡静音（不出声）但照常跑 — 浏览器模式下声音归车机，手机上不用再响一遍。 */
    @Volatile
    private var muted = false

    fun setMuted(m: Boolean) {
        if (muted == m) {
            return
        }
        muted = m
        try {
            track?.setVolume(if (m) 0f else 1f)
        } catch (ignored: Throwable) {
            // 音量设置失败不影响音频数据本身
        }
        AppLog.i("AUD", "Local output " + (if (m) "muted" else "unmuted")
                + " (browser mode plays on the car side)")
    }

    fun start() {
        if (running) {
            return
        }
        running = true
        rebuild = true
        refreshDiagnostics()
        val t = Thread({
            // 这条线程的全部工作就是「按时把 PCM 交给声卡」。默认优先级（0）下它要和
            // 解码器、UI、链路读线程一起排队 —— 切回前台那一瞬间解码器正在追时间轴
            // （日志里成串的 `Playback speed 1.3x`），音频线程一旦抢不到 CPU，声卡就欠载，
            // 听感就是「偶现卡顿」。AUDIO 档（-16）比默认高一大截，成本可以忽略。
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            } catch (ignored: Throwable) {
            }
            loop()
        }, "carlife-audio")
        t.isDaemon = true
        t.start()
        thread = t
        startCallWatch()
        AppLog.i("AUD", "Audio output thread started (the track opens with the first PCM block, "
                + "not before: an empty playing track makes the head end start with underruns; "
                + "media volume " + volumeText + ", output " + routeText + ")")
    }

    fun stop() {
        running = false
        lock.withLock {
            queue.clear()
            queuedBytes = 0
            arrival.signalAll()
        }
        val t = thread
        thread = null
        if (t != null) {
            try {
                t.join(600)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseTrack()
        abandonFocus()
    }

    private fun abandonFocus() {
        val m = am
        val l = focusListener
        if (m == null || l == null) {
            return
        }
        try {
            m.abandonAudioFocus(l)
            focusText = "released"
        } catch (ignored: Throwable) {
        }
    }

    /**
     * 设置音频参数（来自 0x30001）。参数与当前不同才重建 [AudioTrack]。
     *
     * @return 是否真的改了什么（调用方据此决定要不要打日志）
     */
    fun configure(rate: Int, channels: Int, bits: Int): Boolean {
        if (rate < 8000 || rate > 192_000 || channels < 1 || channels > 2
            || (bits != 8 && bits != 16)
        ) {
            AppLog.w("AUD", "Unreasonable audio format, ignored: " + rate + "x" + channels + "x" + bits)
            return false
        }
        if (rate == this.rate && channels == this.channels && bits == this.bits) {
            return false
        }
        this.rate = rate
        this.channels = channels
        this.bits = bits
        quickRetry = true
        lock.withLock {
            queue.clear()
            queuedBytes = 0
            rebuild = true
            arrival.signalAll()
        }
        AppLog.i("AUD", "Audio format " + rate + "Hz " + channels + "ch " + bits + "bit")
        return true
    }

    /** 入队一段 PCM。不阻塞、不抛异常。 */
    fun feed(pcm: ByteArray?) {
        if (!running || pcm == null || pcm.isEmpty()) {
            return
        }
        val nowFeed = System.currentTimeMillis()
        // 通话期间**一块都不入队**：写线程这时多半正卡在 `write()` 里，不拦的话
        // 队列会在几秒内堆满，挂断后只能整段丢掉（现场丢了 3 秒）。
        if (callNowFresh(nowFeed)) {
            bytesIn += pcm.size.toLong()
            lastPcmAt = nowFeed
            callSkipped++
            return
        }
        bytesIn += pcm.size.toLong()
        lastPcmAt = nowFeed
        // 体检只累加统计量（零值占比 / 峰值 / rms），不保留样本：
        // 「有数据、没声音」时，这一行就能把「静音 / 正常 / 密文」分开。
        probe.add(pcm, pcm.size)
        window.add(pcm, pcm.size)
        // **浏览器模式：声音只走浏览器，一个字节都不进声卡。**
        //
        // 为什么不再从播放循环里 tap：那样音频的节拍由声卡决定 —— 换采样率重建
        // AudioTrack、欠载加深缓冲、队列清空，每一次都会让 tap 断一下，页面那边就是
        // 「断音 + 之后几秒不自然」。网络到达才是音频真正的节拍；从这里直接送出去，
        // 抖动交给页面的环形缓冲吸收。顺带也不用 write 了（那条路本来就静音）。
        if (tapOnly) {
            var out = pcm
            val nm = navMix
            if (nm != null && nm.pending() > 0) {
                // 播报得混进来：浏览器模式下没有第二条路能放它
                out = pcm.copyOf()
                val mx = nm.mixInto(out, rate, channels)
                if (mx > 0) {
                    navMixed += mx
                    navClip = nm.clipped()
                }
            }
            tap?.invoke(out, 0, out.size)
            return
        }
        lock.withLock {
            if (queue.size >= MAX_QUEUE) {
                // 丢最旧的一段：音频宁可断一下也不能越积越延迟
                queue.pollFirst()?.let { queuedBytes -= it.size }
                dropped++
            }
            queue.addLast(pcm)
            queuedBytes += pcm.size
            arrival.signalAll()
        }
    }

    // ------------------------------------------------------------ 内部

    /**
     * 定期把「系统音量 / 输出路由 / PCM 体检」打成一行。
     *
     * 这三样是「有数据、没声音」的全部常见原因，而且都在我们代码之外：
     * ```
     *   音量 0/15         → 按音量键就好
     *   输出 = 蓝牙A2DP   → 车机没连，声音跑到蓝牙去了
     *   体检 → 全静音      → 对端压根没发声音
     *   体检 → 疑似密文    → 我们漏了一处解密
     * ```
     */
    private fun diagTick() {
        val now = System.currentTimeMillis()
        if (now - lastDiagAt >= 3000) {
            lastDiagAt = now
            refreshDiagnostics()
            checkHead(now)
        }
        if (probe.blocks() == 0L || now - lastProbeLogAt < 5000) {
            return
        }
        lastProbeLogAt = now
        val s = probe.summary()
        val w = window.summary()
        window.reset()
        AppLog.i("AUD", "Audio health: " + s + " | written " + human(bytesOut)
                + " | device " + headFrames() + " frames | " + playStateText()
                + " | blocks " + probe.blocks() + " (audible " + probe.audibleBlocks()
                + ", silent " + probe.silentBlocks() + ")"
                + " | volume " + volumeText + " | underruns " + underruns()
                // **静音状态要每秒出现一次**：只靠 setMuted() 那一行的话，
                // 用户中途清一次日志就再也证明不了它到底有没有静音
                // （现场为这个来回排查了两轮）
                + " | local output " + (if (muted) "MUTED" else "on")
                + " | output " + routeText
                + " | mode " + modeText
                + " | system thinks music is playing " + (if (musicActive()) "yes" else "no")
                + (if (navMixed > 0) " | nav mixed " + human(navMixed) else "")
                + (if (navClip > 0) " (soft limited " + navClip + " samples)" else "")
                + (if (dropped > 0) " | dropped " + dropped else ""))
        // 「现在有没有声音」只能看窗口，累计值一旦响过一次就永远是响的
        AppLog.i("AUD", "Last 5 seconds: $w")
        if (s.rms >= 12000) {
            AppLog.w("AUD", "PCM looks like ciphertext (rms about 18918 is the signature of a uniform "
                    + "distribution): 0x30006 may need decryption instead of direct playback")
        } else if (s.zeroRatio() >= 0.999) {
            AppLog.w("AUD", "PCM is all zeroes: the peer sent " + probe.blocks()
                    + " silent blocks. The player is not the suspect here, make the car head unit play something")
        } else if (volumeText.startsWith("0/")) {
            AppLog.w("AUD", "System media volume is 0 (" + volumeText + "): the audio is played, "
                    + "it is simply muted. Press a volume key")
        }
        // 「对端不发了」和「我们放不出」是两件事，这一条专门分开它们：
        // 日志里「写 616KB / 声卡 157696 帧」从头到尾一动不动 —— 那是车机那边
        // 的播放器被按停（我们抢音频焦点把它打断了），跟 AudioTrack 一点关系都没有。
        if (bytesIn > 0 && now - lastPcmAt > 8000 && now - lastStallNoteAt > 10000) {
            lastStallNoteAt = now
            AppLog.w("AUD", "No new PCM on the MEDIA channel for " + ((now - lastPcmAt) / 1000)
                    + "s (written total stuck at " + human(bytesOut) + "): the peer stopped sending, "
                    + "this is not a playback failure on our side")
        }
    }

    /**
     * 播放头看门狗：**写进去了，声卡不走**。
     *
     * 这是「数据正常、音量正常、播放状态是播放中，但一点声音都没有」的最后一种可能：
     * AudioTrack 卡死（设备被独占、HAL 挂住）。`write()` 在这种状态下**照样成功**，
     * 所以只能靠播放头判断 —— 连续三个周期不前进就重建一条轨。
     */
    /**
     * 通话观察线程：**只记时间戳，不改状态**。
     *
     * 存在的理由见 [callSeenAt]：通话期间 `write()` 会阻塞，写线程里那套 120ms 轮询
     * 会整段失效。这条线程和声卡无关，永远走得动。
     */
    private fun startCallWatch() {
        if (callWatch != null) {
            return
        }
        val t = Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            } catch (ignored: Throwable) {
            }
            while (running) {
                try {
                    val m = am?.mode ?: -1
                    if (isCallMode(m)) {
                        callSeenAt = System.currentTimeMillis()
                    }
                } catch (ignored: Throwable) {
                }
                try {
                    Thread.sleep(MODE_POLL_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "carlinkmonitor-callwatch")
        t.isDaemon = true
        t.start()
        callWatch = t
    }

    /**
     * 「这一刻是不是在通话里」——用观察线程的时间戳判断。
     *
     * 阈值 400ms 是观察周期的三倍多：既能盖住轮询间隙，又不会在通话结束后还当自己在通话。
     */
    private fun callNowFresh(now: Long): Boolean =
        callSeenAt != 0L && now - callSeenAt <= 400L

    /**
     * 写线程被 `write()` 卡住之后补一次「当通话处理」：清队列、还轨、静默后再建。
     *
     * 不补这一下会发生什么（现场）：队列堆到 3 秒上限 → 挂断后一口气丢 135 块
     * （`Queued audio was 3072ms behind the picture`）—— 用户听到的就是「挂断之后
     * 声音卡顿、还跳了一大段」。
     */
    private fun abandonForCall(now: Long, why: String) {
        var flushed = 0
        lock.withLock {
            flushed = queue.size
            queue.clear()
            queuedBytes = 0
            rebuild = true
            arrival.signalAll()
        }
        releaseTrack()
        callSkipped = 0
        settleAttempt = 0
        lastCallModeAt = now
        postCallAt = now
        settleUntil = now + CALL_SETTLE_MS
        resetHealthWindow(now)
        AppLog.w("AUD", "A call came and went while the writer was blocked (" + why + "): dropped "
                + flushed + " queued blocks and handed the AudioTrack back, staying silent for "
                + CALL_SETTLE_MS + "ms before opening a fresh one - draining that backlog would "
                + "have been several seconds of stale audio")
    }

    /**
     * 每 120ms 看一眼 `AudioManager.mode`，只为了**尽早**发现通话的开始与结束。
     *
     * 这件事不能挂在 3 秒一次的体检里：挂断那一刻要等到下一次体检才被看见，平均晚 1.5 秒、
     * 最坏 3 秒 —— 用户听到的就是「挂断之后还要哑好几秒」。
     */
    private fun modeTick(now: Long) {
        if (now - lastModePollAt < MODE_POLL_MS) {
            return
        }
        lastModePollAt = now
        val m = am ?: return
        val mode = try {
            m.mode
        } catch (e: Throwable) {
            return
        }
        val name = modeName(mode)
        if (name != modeText) {
            modeText = name
            AppLog.w("AUD", "Audio mode changed: " + name
                    + " (in call mode media streams are attenuated and rerouted by the system, "
                    + "nothing to do with our data)")
        }
        val callNow = isCallMode(mode)
        if (callNow) {
            if (inCall) {
                return
            }
            if (callPendingAt == 0L) {
                callPendingAt = now
                lastCallModeAt = now
                AppLog.w("AUD", "Audio mode says in call (" + modeText + "): holding the output for "
                        + CALL_GHOST_MS + "ms before tearing it down - a notification, a voice "
                        + "prompt or coming back from the background does this for a second too")
                return
            }
            if (now - callPendingAt < CALL_GHOST_MS) {
                return
            }
            callPendingAt = 0L
            enterCall(now)
            return
        }
        if (inCall) {
            leaveCall(now)
            return
        }
        if (callPendingAt != 0L) {
            // 抖动：不拆轨、不丢队列、不静默。系统只是借用了一下通话通路，松开就恢复。
            val held = now - callPendingAt
            callPendingAt = 0L
            lastCallModeAt = now
            resetHealthWindow(now)
            // 轨道留着，但**路由和音量要重新钉一遍**：通话那一小会儿系统可能已经把这条流
            // 弄到听筒/一条没有输出的通路上（播放头照走、没人听得见）。这一步没有间隙。
            reassertOutput(now)
            AppLog.i("AUD", "Call flicker (" + held + "ms, now " + modeText + "): the output was "
                    + "left alone - this was not a call, so there is nothing to tear down, "
                    + "only the route and volume are re-pinned")
        }
    }

    /** 真通话开始：停喂 + 把轨交还给系统（见 [enterCall] 里的两段理由）。 */
    private fun enterCall(now: Long) {
        inCall = true
        callSkipped = 0
        settleUntil = 0L
        settleAttempt = 0
        var flushed = 0
        lock.withLock {
            flushed = queue.size
            queue.clear()
            queuedBytes = 0
            rebuild = true
            arrival.signalAll()
        }
        val had = track != null
        releaseTrack()
        AppLog.w("AUD", "Call started (" + modeText + "): stop feeding PCM, drop the "
                + flushed + " queued blocks and hand the AudioTrack back to the system"
                + (if (had) "" else " (there was none open)")
                + " - during a call the system throttles and reroutes media streams, so there "
                + "is nothing to hear and nothing worth keeping")
    }

    /**
     * 通话结束：**整条轨重建**，而且要等系统把通话链路拆完（[CALL_SETTLE_MS]）。
     *
     * 早建一条轨的代价是真机上验过的：它继承了通话那份「只按 43% 消费」的策略，
     * 头在走、`write()` 全成功、路由写着 speaker，就是没声音 / 一直卡。
     */
    private fun leaveCall(now: Long) {
        inCall = false
        callEndedAt = now
        postCallAt = now
        // 防抖：铃声 -> 通话 -> 正常 这种抖动不要在 1 秒内反复 release/build
        if (now - lastCallRebuildAt < 1000) {
            AppLog.w("AUD", "Call ended (" + modeText + "): ignoring, the mode flipped less than "
                    + "1s ago (ringtone/answer jitter) - the existing output is left alone")
            return
        }
        lastCallRebuildAt = now
        settleAttempt = 0
        settleUntil = now + CALL_SETTLE_MS
        resetHealthWindow(now)
        lock.withLock {
            queue.clear()
            queuedBytes = 0
            rebuild = true
            arrival.signalAll()
        }
        AppLog.w("AUD", "Call ended (" + modeText + "): staying silent for " + CALL_SETTLE_MS
                + "ms so the phone framework can finish tearing the call path down, then opening a "
                + "brand new AudioTrack (skipped " + callSkipped + " blocks while the call was up)")
    }

    /**
     * **自适应排水**：队列压了多少毫秒，就用一点点变速把它放到目标附近。
     *
     * 现场（14:09~14:11 的日志）是这个样子：`dropped` 以每秒 2~3 块的速度一直涨 ——
     * 说明队列**长期顶在上限**上，也就是声音比画面晚了整整一个队列（144 块 ≈ 2.9 秒）。
     * 对端送音频的速率比这条 44.1k 的轨快 5% 左右，差出来的部分以前只会「堆到顶再丢一块」，
     * 于是延迟恒等于队列上限、还每隔一会儿咔一下。
     *
     * 正确做法不是把队列做小（突发又会丢），而是**让它自己排出去**：
     *
     * ```
     * 队列 > 目标+100ms  → 1.03x      （目标 200ms，也就是超过 300ms 才开始追）
     * 队列 > 目标+250ms  → 1.06x
     * 队列 > 目标+500ms  → 1.10x
     * 队列 < 目标-20ms   → 回到 1.00x （留 20ms 回差，免得在阈值上反复切）
     * 队列 > 2.5s        → 硬丢到 ~目标（兜底：变速不被支持时也不会一直延迟）
     * ```
     *
     * 变速走 `AudioTrack.setPlaybackParams`（Sonic 时间伸缩，**不变调**），5~10% 听不出来；
     * 只是把「多出来的那几秒」慢慢吃掉。它不可用时（个别 ROM）`tempoBroken` 置位，
     * 退回原来的「到上限丢一块」，延迟由那条 2.5s 的硬阈值兜住。
     */
    private fun tuneTempo(now: Long) {
        if (now - lastTempoAt < TEMPO_TICK_MS) {
            return
        }
        lastTempoAt = now
        val tk = track ?: return
        if (!started || inCall || (settleUntil != 0L && now < settleUntil)) {
            return
        }
        // 刚建好的轨先让它安静跑一段（见 [tempoFreezeUntil]）
        if (now < tempoFreezeUntil) {
            return
        }
        val ms = queuedMs()
        // 兜底：不管变速能不能用，延迟都不许长期挂在两三秒上
        if (ms > LATENCY_HARD_MS) {
            var droppedNow = 0
            lock.withLock {
                while (queue.isNotEmpty() && queuedBytes * 1000L / max(1, rate * bytesPerFrame()) > TARGET_MS) {
                    queue.pollFirst()?.let { queuedBytes -= it.size }
                    dropped++
                    droppedNow++
                }
            }
            if (droppedNow > 0) {
                AppLog.w("AUD", "Queued audio was " + ms + "ms behind the picture: dropped "
                        + droppedNow + " blocks to get back to about " + TARGET_MS
                        + "ms (a source that sends slightly faster than real time would otherwise "
                        + "keep the delay pinned at the queue limit)")
            }
            return
        }
        // ★ 正在播报时主轨**一格都不许变速**。
        //
        // 播报是混在音乐这条轨里的（见 NavMix），而播报数据由对端按实时速度送来
        // （16k 单声道每 32ms 一块）。主轨一旦用 1.06~1.10 倍速往外写，
        // 播报就被多消费 6%~10% —— 队列几秒内见底，句子里被挖出一道道静音，
        // 这就是现场听到的「播报卡顿」。音乐那点延迟晚几秒再追不吃亏。
        if (navMix?.speaking() == true) {
            if (tempo != 1f) {
                try {
                    tk.playbackParams = android.media.PlaybackParams().setSpeed(1f)
                    AppLog.i("AUD", "Playback tempo " + tempo + "x -> 1.0x: a navigation prompt "
                            + "is being mixed into this track and it is fed in real time, so "
                            + "speeding the track up would eat the prompt")
                    tempo = 1f
                } catch (t: Throwable) {
                    tempoBroken = true
                }
            }
            return
        }
        // 分档相对目标深度来定：超过目标 100ms 就开始轻微加速，超得越多加得越快；
        // 回到目标以下才回原速。留出 20ms 的回差，免得在阈值上反复切。
        val want = when {
            ms > TARGET_MS + 500 -> 1.10f
            ms > TARGET_MS + 250 -> 1.06f
            ms > TARGET_MS + 100 -> 1.03f
            ms < TARGET_MS - 20 -> 1.00f
            else -> tempo
        }
        if (want == tempo || tempoBroken) {
            return
        }
        try {
            tk.playbackParams = android.media.PlaybackParams().setSpeed(want)
            AppLog.i("AUD", "Playback tempo " + tempo + "x -> " + want + "x (queued " + ms
                    + "ms, pausing is not an option so the extra is played out slightly faster)")
            tempo = want
        } catch (t: Throwable) {
            tempoBroken = true
            AppLog.w("AUD", "This device refuses playback speed changes (" + t.javaClass.simpleName
                    + "): the delay will be trimmed by dropping instead")
        }
    }

    /** 队列里压着的音频大约有多少毫秒。 */
    private fun queuedMs(): Long {
        val b = lock.withLock { queuedBytes }
        return b * 1000L / max(1, rate * bytesPerFrame())
    }

    private fun bytesPerFrame(): Int = max(1, channels * (bits / 8))
    /** 记下「播放头刚刚前进过」—— 切回前台时靠它判断这条轨还活着没有。 */
    private fun headTick(now: Long) {
        if (track == null) {
            return
        }
        val h = headFrames()
        if (h != lastHeadSeen) {
            lastHeadSeen = h
            lastHeadAliveAt = now
        }
    }

    private fun resetHealthWindow(now: Long) {
        healthAt = now
        healthIn = bytesIn
        healthHead = headFrames()
        healthDrop = dropped
        healthUnder = track?.underrunCount ?: 0
        healthGen = trackGen
    }

    /**
     * 输出消化速度看门狗：**源端按实时送，声卡却只按一半速度放**。
     *
     * 分母必须用**墙钟**而不是 `dIn`：对端在 Wi-Fi 抖动后往往补发一串（一波 1.5 倍实时的
     * 突发），拿它当分母会把健康的轨算成 0.67，平白重建一次、多一次咔哒。
     */
    private fun outputHealthTick(now: Long) {
        // `callPendingAt != 0` = 看见 IN_CALL 但还没落定（见 CALL_GHOST_MS）。
        // 这一段里输出变慢是**正常**的，重建等于白拆一条；等它落定再说。
        if (inCall || callPendingAt != 0L || settleUntil != 0L && now < settleUntil || track == null) {
            resetHealthWindow(now)
            return
        }
        if (healthAt == 0L) {
            resetHealthWindow(now)
            return
        }
        // ★ 窗口跨过了一条轨（拆过 / 重建过）：这段里 `dHead` 恒为 0，测不出任何东西。
        //   以前就是这一条让「重建 → 判 0% → 再重建、静默翻倍」变成死循环（见 [trackGen]）。
        if (healthGen != trackGen) {
            resetHealthWindow(now)
            return
        }
        // 通话刚擦过去的那几秒，系统的通话策略把这条流按住（现场实测 37%~61%），
        // 用 2 秒的窗口要等两轮才看得出来 —— 这段改用 1 秒窗口，早一点动手。
        val freshCall = postCallAt != 0L && now - postCallAt < 15000
        val window = if (freshCall) HEALTH_WINDOW_MS / 2 else HEALTH_WINDOW_MS
        // 新建的轨前 [TEMPO_FREEZE_MS] 还在预热（灌 180ms + Sonic 起振），这期间播放头
        // 走得慢是**我们自己造的**，没有诊断价值。
        if (now < tempoFreezeUntil) {
            resetHealthWindow(now)
            return
        }
        val dtMs = now - healthAt
        if (dtMs < window) {
            return
        }
        val frameBytes = max(1, channels * (bits / 8))
        val dIn = bytesIn - healthIn
        val dHead = headFrames() - healthHead
        val dDrop = dropped - healthDrop
        val dUnder = (track?.underrunCount ?: 0) - healthUnder
        resetHealthWindow(now)
        val winSec = dtMs / 1000.0
        val inSec = dIn.toDouble() / (rate.toDouble() * frameBytes)
        if (inSec < winSec * 0.6) {
            return                            // 源端自己没在实时送：没有信息量
        }
        val headSec = dHead.toDouble() / rate
        // ★ 轨建好了、数据也在写，但它**没在播**（`playState != PLAYSTATE_PLAYING`）。
        //   通话之后系统会把这条流暂停，我们 play() 过一次就以为它一直在播 —— 现场
        //   （20:11）连着三条轨都是 `stopped`、播放头一动不动，媒体照常放、就是没声音。
        //   这里每轮补一次 play()：对已经播着的轨是空操作，对停住的轨就是救它一把。
        val tkNow = track
        if (tkNow != null && started) {
            // 用 `playState`（老 API，一直可用；本项目的 android.jar 里没有 getPlaybackState）
            val st = try {
                tkNow.playState
            } catch (e: Throwable) {
                AudioTrack.PLAYSTATE_PLAYING
            }
            if (st != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    tkNow.play()
                    if (!saidPlayNudge) {
                        saidPlayNudge = true
                        AppLog.w("AUD", "The AudioTrack was not playing any more (state " + st
                                + ") although we are writing to it: asked it to play again - after a "
                                + "call the system pauses our stream and nothing else un-pauses it")
                    }
                } catch (e: Throwable) {
                    AppLog.w("AUD", "Could not restart the AudioTrack (state " + st + "): " + e.message)
                }
            }
        }
        // 欠载：声卡把缓冲吃空了。这条轨的缓冲太浅（写线程被打断、解码器抢 CPU），
        // 下一把建轨就加深一档 —— 「一顿一顿」比多 120ms 延迟糟得多。
        val ur = track?.underrunCount ?: 0
        if (ur > 0 && underrunsSeen < ur) {
            val wasNew = underrunsSeen == 0
            underrunsSeen = ur
            if (bufMul < 3) {
                bufMul = 3
                AppLog.w("AUD", "The device ran dry " + ur + " time(s): raising the output buffer to "
                        + "3x the minimum for the next AudioTrack (a deeper buffer costs latency but "
                        + "a dry buffer is heard as a stutter)")
            } else if (wasNew) {
                AppLog.w("AUD", "The device ran dry " + ur + " time(s) even with a 3x buffer: the "
                        + "writer is being starved, look at the thread priorities")
            }
        }
        val slow = headSec < winSec * SLOW_RATIO
        // **只有「播放头真的没跟上」才重建**。
        //
        // 以前「一个窗口里丢掉 ≥8 块」也算触发条件，那是把「Wi-Fi 突发把队列顶满」
        // 当成了「这条轨坏了」：现场日志里两次重建（`only consumed 67%` /
        // `it fell behind, dropped 48`）之后都是一次可听见的空白 + 跳一段。
        // 丢块本身就是我们自己的缓冲策略，它不说明轨有病。
        if (!slow) {
            slowWindows = 0
            return
        }
        // ★ 这个窗口里声卡被吃干过（欠载）→ **播放头慢是有解释的**：我们的写线程那时候
        //   没喂上（切后台回来要重建 Surface、重建解码器，CPU 被抢）。欠载恰恰证明系统
        //   没在压这条流；把它当成「轨被按住了」去拆，等于把一条还在正常工作的轨扔掉。
        //   现场 20:38:20.79 就是这么判错的，代价 5.4 秒静默。
        if (dUnder > 0) {
            slowWindows = 0
            AppLog.i("AUD", "This window looks slow but the device ran dry " + dUnder
                    + " time(s) in it: we were the ones not feeding fast enough (surface/decoder "
                    + "rebuild), so the track is fine and is left alone")
            return
        }
        // 「真的挂了一通电话」之后的那段窗口**不等第二个**：系统的通话策略不会自己解除，
        // 多等 2 秒就是多 2 秒「一顿一顿」。
        val postCall = postCallAt != 0L && now - postCallAt < 15000
        // 其余情况一个窗口慢不算数：写线程偶尔被打断一下（系统忙、调度抖动）也会让播放头
        // 在一个 2 秒窗口里少走一截。连续两个窗口都慢才当成「这条轨真的被按住了」。
        if (!postCall && ++slowWindows < 2) {
            val shortPct = (headSec * 100 / max(0.001, winSec)).toInt()
            AppLog.i("AUD", "Output looks slow in this window (the head advanced only "
                    + shortPct + "% of real time), waiting for one more window before rebuilding")
            return
        }
        slowWindows = 0
        if (!postCall && now - lastHealthRebuildAt < HEALTH_COOLDOWN_MS) {
            return
        }
        lastHealthRebuildAt = now
        val pct = (headSec * 100 / max(0.001, winSec)).toInt()
        var why = if (slow) "it only consumed $pct% of real time" else "it fell behind"
        why = if (dDrop > 0) why + ", dropped " + dDrop + " queued blocks" else why + ", nothing dropped"
        if (postCall && settleAttempt < CALL_SETTLE_RETRIES) {
            // 通话后的观察期里出现这种症状 = 上一把还是建早了（还在拆链路窗口里）。
            //
            // ★ 但**绝不靠「越不行就静默越久」来解决**。上一版每次多等 5 秒
            //   （5400ms、10400ms、15400ms），现场 20:38:26 那一下就静默了 10.4 秒 ——
            //   用户听到的是「挂断之后十几秒没声音」，比原来的卡顿糟得多。
            //   重建本来就只要 200ms（建轨 + 灌 180ms），等这么久毫无道理。
            settleAttempt++
            AppLog.w("AUD", "Post-call output still cannot keep up (" + why + "): building the "
                    + "AudioTrack again right away (attempt " + (settleAttempt + 1) + " of "
                    + (CALL_SETTLE_RETRIES + 1) + ") - going quiet for seconds would only turn a "
                    + "stutter into silence")
            settleUntil = now + CALL_SETTLE_MS
            resetHealthWindow(now)
            lock.withLock {
                queue.clear()
                queuedBytes = 0
                rebuild = true
                arrival.signalAll()
            }
            return
        }
        if (postCall) {
            // 试够了：系统就是不放这条流（车载 ROM 的策略），再拆也没用。
            // 留着这条轨慢慢放，总比「永远在重建、一直在静默」强。
            if (now - lastPostCallGiveUpAt > 20000) {
                lastPostCallGiveUpAt = now
                AppLog.w("AUD", "Post-call output is still slow (" + why + ") after "
                        + settleAttempt + " rebuild(s): leaving the track alone - rebuilding again "
                        + "would not help, only add another gap")
            }
            return
        }
        AppLog.w("AUD", "The output cannot keep up with real time (" + why + "): rebuilding the "
                + "AudioTrack - a healthy one consumes what the peer sends")
        lock.withLock {
            queue.clear()
            queuedBytes = 0
            rebuild = true
            arrival.signalAll()
        }
    }

    /** 把「我们要的输出状态」重新写一遍：音量归位、路由跑偏就钉回扬声器。 */
    private fun reassertOutput(now: Long) {
        val tk = track ?: return
        try {
            // **不能用 1f**：浏览器模式下这条轨要静音（声音归车机），
            // 归位成满音量会把静音悄悄撤掉 —— 用户听到的就是「手机还在响」。
            tk.setVolume(if (muted) 0f else 1f)
        } catch (ignored: Throwable) {
        }
        try {
            val cur = tk.routedDevice
            if (cur == null || cur.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                val spk = builtinSpeaker() ?: return
                tk.setPreferredDevice(spk)
                if (now - reassertLoggedAt > 2500) {
                    reassertLoggedAt = now
                    AppLog.w("AUD", "The output drifted off the built-in speaker (now "
                            + (if (cur == null) "not routed yet" else (typeName(cur.type) ?: ("type " + cur.type)))
                            + "): pinning it back to the speaker")
                }
            }
        } catch (ignored: Throwable) {
        }
    }

    /** 让输出链路重新来一遍（换新轨 + 重新钉设备 + 重新预热）。 */
    fun reopen(reason: String) {
        if (!running) {
            return
        }
        lock.withLock {
            queue.clear()
            queuedBytes = 0
            rebuild = true
            arrival.signalAll()
        }
        AppLog.i("AUD", "Re-opening the audio output: " + reason)
    }

    /**
     * 从后台回来、`Surface` 重新挂上时调一次：**先看证据再动手**。
     *
     * 以前这里无条件 [reopen]，等于把还在正常播放的那条轨当面掐断（丢半个缓冲 +
     * 跳过队列里那截）—— 用户听到的就是「切回来音乐卡一下、还跳了一小段」。
     * 播放头最近 [HEAD_ALIVE_MS] 内还在走，就只重钉设备 + 重置健康窗口，一个字节都不动。
     */
    fun onSurfaceBack(reason: String) {
        if (!running) {
            return
        }
        val now = System.currentTimeMillis()
        val alive = track != null && started && lastHeadAliveAt != 0L &&
            now - lastHeadAliveAt <= HEAD_ALIVE_MS
        if (alive) {
            resetHealthWindow(now)
            reassertOutput(now)
            AppLog.i("AUD", "Back in the foreground (" + reason + "): the output is still "
                    + "running (its head moved " + (now - lastHeadAliveAt) + "ms ago), so the "
                    + "AudioTrack is left alone - tearing it down here is exactly what made the "
                    + "music skip on the way back")
            return
        }
        reopen(reason + "; the output had stopped (head " +
                (if (lastHeadAliveAt == 0L) "never moved" else "idle for " + (now - lastHeadAliveAt) + "ms") +
                "), so a fresh AudioTrack is the only way back")
    }

    private fun checkHead(now: Long) {
        val out = bytesOut
        val head = headFrames()
        if (out == lastOutAtDiag && head == lastHeadAtDiag) {
            return                        // 没在写，也没在播：没有信息量
        }
        val written = out > lastOutAtDiag
        val played = head > lastHeadAtDiag
        lastOutAtDiag = out
        lastHeadAtDiag = head
        if (written && !played) {
            if (++stuckTicks >= 3) {
                stuckTicks = 0
                AppLog.w("AUD", "Bytes keep increasing but the head does not move (" + out + "B / "
                        + head + " frames) - recreating the AudioTrack (device may be exclusive)")
                lock.withLock {
                    rebuild = true
                    arrival.signalAll()
                }
            }
        } else if (played) {
            stuckTicks = 0
        }
    }

    /** 读系统状态（音量 / 路由 / 当前 AudioTrack 实际输出设备）。 */
    private fun refreshDiagnostics() {
        val m = am
        if (m == null) {
            volumeText = "no AudioManager"
            routeText = "unknown"
            return
        }
        try {
            val v = m.getStreamVolume(AudioManager.STREAM_MUSIC)
            val mx = m.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val mute = m.isStreamMute(AudioManager.STREAM_MUSIC)
            volumeText = v.toString() + "/" + mx + (if (mute) " (muted)" else "")
            volumePercent = if (mx > 0) v * 100 / mx else -1
        } catch (e: Throwable) {
            volumeText = "read failed"
            volumePercent = -1
        }
        try {
            val t = track
            val active = t?.routedDevice
            val used = active?.let { typeName(it.type) }
            val all = describeDevices(m)
            routeText = (used ?: "?") + " (available " + all + ")"
        } catch (e: Throwable) {
            routeText = "read failed"
        }
        try {
            modeText = modeName(m.mode)
            val last = lastMode
            if (last == null) {
                lastMode = modeText
            } else if (last != modeText) {
                // 模式一跳，往往就是「音乐突然不对劲」的那一下 —— 必须留痕
                AppLog.w("AUD", "Audio mode changed: " + last + " -> " + modeText
                        + " (in call mode media streams are attenuated and rerouted by the system, "
                        + "nothing to do with our data)")
                lastMode = modeText
            }
        } catch (e: Throwable) {
            modeText = "?"
        }
    }

    /** 申请音频焦点：OEM 有时会把「没申请焦点」的媒体当后台噪音压掉。 */
    private fun requestFocus() {
        val m = am
        if (m == null) {
            focusText = "no AudioManager"
            return
        }
        try {
            if (focusListener == null) {
                focusListener = AudioManager.OnAudioFocusChangeListener { change ->
                    focusText = focusName(change)
                    AppLog.i("AUD", "Audio focus change: $focusText")
                    if (change == AudioManager.AUDIOFOCUS_GAIN) {
                        focusHeld = true
                    } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
                        focusHeld = false
                        // 早先的写法是「一丢就抢回去，1.2 秒一次、最多 5 次」。真机上它和
                        // 车机那边的音乐来回打架：音乐自动播 → 我们抢回焦点 → 音乐被暂停
                        // → 用户以为「自动播放失效」，手动点一下才正常。
                        // 后来改成「收到有声 PCM 就温和地要一次」，而且 8 秒后无条件要 ——
                        // 正好把车机的自动播放按停（见 requestFocusNow 的注释）。
                        // 现在彻底不管：在我们主动点「要焦点」之前，一个焦点都不申请。
                        AppLog.i("AUD", "Focus taken by someone else: giving it up so other music apps can play")
                    }
                    // LOSS_TRANSIENT / CAN_DUCK：短暂的，系统会自动把焦点还回来，不用管。
                }
            }
            // 上面 if 里建好的监听器取出来用：`focusListener` 是成员 var，
            // 直接 `focusListener!!` 是在赌「刚才那行一定执行过」—— 用局部变量
            // 把这个前提变成类型系统能看见的东西。
            val listener = focusListener ?: return
            val r = m.requestAudioFocus(
                listener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
            focusHeld = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            focusText = if (focusHeld) "granted" else "denied($r)"
        } catch (e: Throwable) {
            focusText = "request failed: " + e.javaClass.simpleName
        }
        if (focusText != "granted") {
            AppLog.w("AUD", "Audio focus not granted (" + focusText
                    + ") - playing anyway, but some OEMs mute us in that case")
        }
    }

    /**
     * 手动申请音频焦点（HUD 上的「要焦点」按钮）。
     *
     * 为什么默认**一个焦点都不申请**：车联场景下声音的主体是车机那边自己的播放器
     * （CarLife 把「音量之后」的混音送过来，我们只负责转放）。谁拿到
     * `AUDIOFOCUS_GAIN`，谁就有权把别人按停。曾经试过「收到有声 PCM 才申请」，
     * 结果恰好落在音乐刚播起来的那一刻：
     *
     * ```
     *   车机自动播放 → 我们收到有声 PCM → 申请焦点 → 对方收到 AUDIOFOCUS_LOSS → 暂停
     *   → MEDIA 通道不再有数据
     *     （日志：写 616KB / 声卡 157696 帧 从此一动不动，最近 5 秒 100% 无采样）
     * ```
     *
     * 这就是「播了一下就停了」。所以默认谁都不抢，只要求自己放得出声。
     * 真碰上「没焦点就把我们压静音」的 ROM，才点按钮试一次 —— 那种机器上焦点在手上更稳。
     */
    fun requestFocusNow() {
        if (focusHeld) {
            AppLog.i("AUD", "Already holding audio focus (" + focusText + "), not requesting again")
            return
        }
        focusRetries++
        lastRefocusAt = System.currentTimeMillis()
        AppLog.i("AUD", "Requesting audio focus manually (attempt " + focusRetries + ") - only useful "
                + "when the data is good but nothing is audible; it interrupts the car head unit music")
        requestFocus()
    }

    private fun loop() {
        try {
            while (running) {
                var pcm: ByteArray? = null
                var needBuild = false
                lock.withLock {
                    if (queue.isEmpty()) {
                        try {
                            arrival.await(120, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                        pcm = null
                    } else {
                        pcm = queue.pollFirst()?.also { queuedBytes -= it.size }
                    }
                    needBuild = rebuild
                    // **没有数据就先别把轨道建起来**。
                    //
                    // 以前这里是无条件建：Activity 一起来就 open()+play()，而 MEDIA 通道可能
                    // 一百多毫秒之后才有第一块 PCM，换分辨率重连时更久。一条空轨一直 play()
                    // 会让 HAL 立刻进入 standby，等真有音频写进去时先欠载一阵 ——
                    // 听感就是「刚开始连接时音频一顿一顿」，把音乐暂停再播放（源端重新出流）
                    // 反而正常。标志留着，等有数据了同一次循环里就建。
                }
                val nowLoop = System.currentTimeMillis()
                modeTick(nowLoop)
                headTick(nowLoop)
                // 通话中 / 挂断后的静默期：**一块都不往声卡里送**。
                // 通话期间系统把媒体流衰减并重路由（真机 5 秒只走 43% 的帧），继续喂只会
                // 把队列堆满、一块块丢掉，挂断后听到「半截旧音频 + 一个空洞」。
                if (inCall || callNowFresh(nowLoop) || nowLoop < settleUntil) {
                    if (pcm != null) {
                        callSkipped++
                    }
                    // 静默期不计入健康窗口：这段时间播放头本来就不许动，
                    // 让它进窗口只会算出「consumed 0%」（见 [trackGen] 那段）
                    resetHealthWindow(nowLoop)
                    continue
                }
                // 写线程刚从「阻塞在 write() 里」的状态出来，而这段时间里确实有过通话：
                // 队列可能已经被堆到上限（feed 拦截是这一版才有的，老数据也可能还在），
                // 与其慢慢排掉几秒旧音频，不如换一条干净的轨。
                // ★ 只认「真的挂了一通电话」（[postCallAt]）。只看 [callSeenAt] 的话，
                //   一次 1.3 秒的 IN_CALL 闪烁 + 一次 Wi-Fi 突发（队列过 1.2 秒）就会把
                //   一条健康的轨拆掉，白搭一次 400ms 静默。
                if (postCallAt != 0L && nowLoop - postCallAt < 6000 && queuedMs() > 1200) {
                    abandonForCall(nowLoop, "the queue had grown to " + queuedMs() + "ms")
                    continue
                }
                // ★ 建轨放在**静默期之后**。
                //
                // 以前这里在静默期之前：`leaveCall` 说「安静 400ms 再建」，可循环下一轮
                // 拿到一块 PCM 就立刻建了一条 —— 静默期形同虚设，新轨又落在系统还没松手的
                // 那段时间里，被按到 0% 消费，然后我们判它坏、再建，一路空转。
                // 现场（20:11）就是这么过的：连续 4 次重建全是 0%，直到 14 秒后系统松开才恢复。
                if (needBuild && pcm != null) {
                    lock.withLock { rebuild = false }
                    releaseTrack()
                    if (!open()) {
                        // 建不起来（比如音频设备被独占）：过一会儿再试，别把线程跑死。
                        // **换格式后的第一次重试只等 150ms**：那条路上这一下本来就只是
                        // 设备还没松手，等 800ms 只会让浏览器那边听出一个明显的断音。
                        status = "open failed, will retry"
                        Thread.sleep(if (quickRetry) 150L else 800L)
                        quickRetry = false
                        rebuild = true
                        continue
                    }
                }
                outputHealthTick(nowLoop)
                tuneTempo(nowLoop)
                diagTick()
                val t = track
                if (t == null) {
                    continue
                }
                val nm = navMix
                if (pcm == null) {
                    // 音乐这一刻没数据、但导航要播：自己造一块「只有播报」的 PCM。
                    // 不这么做的话，导航就只在音乐正放着的时候才响得出来。
                    val pend = nm?.pending() ?: 0
                    if (pend <= 0) {
                        continue
                    }
                    // 造一块和主轨格式一致的空缓冲（播报进来是 48k/双声道，主轨不一定）。
                    // 长度按帧对齐 —— 半帧会被 AudioTrack 当成坏帧整块丢掉。
                    val fsz = channels * 2
                    val ms = pend * 1000L / (48000L * 4)
                    var bytes = max(fsz.toLong(), ms * rate * fsz / 1000L).toInt()
                    bytes = (bytes / fsz) * fsz
                    pcm = ByteArray(max(fsz, min(bytes, 8192)))
                }
                if (nm != null) {
                    val mx = nm.mixInto(pcm, rate, channels)
                    if (mx > 0) {
                        navMixed += mx
                        navClip = nm.clipped()
                    }
                }
                // 混好的这一块顺便复制给浏览器（不用就什么都不做）
                tap?.let { fn ->
                    val b = pcm
                    if (b != null) {
                        try {
                            fn(b, 0, b.size)
                        } catch (t: Throwable) {
                            AppLog.w("AUD", "Audio tap failed: " + t.javaClass.simpleName)
                        }
                    }
                }
                var off = 0
                // 前面每一条路径都保证了 pcm 非空（`pcm == null` 且没有播报数据时已 continue），
                // 但那是以后的推理，不是类型。写成 `?: continue` 让编译器也认这件事。
                val buf = pcm ?: continue
                while (off < buf.size && running) {
                    // WRITE_BLOCKING：写满为止。这里在专属线程里，阻塞是设计意图。
                    val n = t.write(buf, off, buf.size - off, AudioTrack.WRITE_BLOCKING)
                    if (n < 0) {
                        status = "write failed($n)"
                        rebuild = true
                        break
                    }
                    off += n
                    bytesOut += n
                    // 预热：先攒够「半个缓冲」再 play()。
                    //
                    // 一建好就 play()、然后等下一块 PCM 才写第一笔，声卡在这段时间是空的
                    // （HAL 一次干跑就得等它重新起振），听感就是开头几秒的断续。
                    // 现在改为「先写、后放」：写完半个缓冲立刻 play()，声卡一起来就有货。
                    if (!started && primeLeft > 0) {
                        primeLeft -= n
                        if (primeLeft <= 0) {
                            primeLeft = 0
                            try {
                                t.play()
                                started = true
                                status = "playing"
                                AppLog.i("AUD", "Pre-filled " + human(primeBytes.toLong())
                                        + " (~" + (primeBytes * 1000L / max(1, rate * channels * (bits / 8)))
                                        + "ms) before starting, so the device does not begin empty")
                            } catch (e: Throwable) {
                                status = "play failed: " + e.javaClass.simpleName
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            // 这是后台线程：未捕获异常会杀掉整个进程（= 闪退），必须全兜住
            AppLog.e("AUD", "Audio thread exited unexpectedly (video is unaffected, only sound is lost)", e)
            status = "exited with " + e.javaClass.simpleName
        } finally {
            releaseTrack()
        }
    }

    private fun open(): Boolean {
        val r = rate
        val ch = channels
        val b = bits
        try {
            val channelMask = if (ch == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val encoding = if (b == 8) AudioFormat.ENCODING_PCM_8BIT else AudioFormat.ENCODING_PCM_16BIT
            var mn = AudioTrack.getMinBufferSize(r, channelMask, encoding)
            if (mn <= 0) {
                mn = r / 10 * ch * (b / 8)          // 兜底：约 100ms
            }
            // 设备缓冲 = 2 × min（44.1k/立体声约 240ms），见过欠载就永久提到 3。
            //
            // 3×（360ms）那 120ms 是**实打实的延迟**，所以默认仍是 2×，靠队列那边的
            // 自适应排水（见 [tuneTempo]）压延迟。但**通话刚结束建的那条轨例外**：
            // 那时写线程正忙着重建、解码器还在追时间轴，欠载的现场表现就是
            // 「挂断之后音乐一顿一顿」（用户反馈过的正是这一段）。
            val postCall = postCallAt != 0L && System.currentTimeMillis() - postCallAt < 15000
            val mul = if (postCall) maxOf(3, bufMul) else bufMul
            val bufBytes = max(mn * mul, 8192)
            val bb = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(r)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            // 故意**不设** PERFORMANCE_MODE_LOW_LATENCY。
            // 它在部分 ROM 上会把这条轨切到 MMAP/无中断通路，第三方应用走那条路出现过
            // 「播放头在走、一点声音都没有」，而 write() 一切正常 —— 正是要避开的现场。
            // 46ms 的缓冲对讲一句话完全够用，先保证「有声音」，低延迟以后单独做开关。
            val tk = bb.build()
            // ★ 只按 muted 设一次，**绝不无条件 setVolume(1f)**。
            //
            // 这里原本有一句「以防上一次重建时被谁设过 0」的 `tk.setVolume(1f)`，
            // 而 AudioTrack 的音量是**每实例**的，新实例本来就是 1.0 —— 那句话唯一的
            // 作用是把上面按 `muted` 设的 0f 又覆盖回满音量。于是：
            // 日志里 `local output MUTED` 一直在，声音也一直在（浏览器模式静音失效的
            // 真正原因，现场排查了两轮）。每次重建轨（通话后、换格式）都会再中一次。
            track = tk
            if (muted) {
                tk.setVolume(0f)
            }
            // 新的一条轨：编号 +1，健康窗口里的播放头基准从这里重新起算（见 [trackGen]）
            trackGen++
            // 把输出**明确**钉到内建扬声器。
            // CarLife 这类车联组件常把手机切进「通话/车载」模式，媒体流被系统重路由到听筒
            // （或者路由到一条没有实际输出的通路）—— 这时播放头照样在走、write() 照样成功，
            // 只是没人能听见。真机上 routeText 一直显示「输出 ?」就是路由不明的样子。
            val spk = builtinSpeaker()
            if (spk != null) {
                try {
                    val ok = tk.setPreferredDevice(spk)
                    AppLog.i("AUD", "Output pinned to the built-in speaker (id " + spk.id + "): "
                            + (if (ok) "applied" else "ignored by the system, keeping the default route"))
                } catch (e: Throwable) {
                    AppLog.w("AUD", "Could not set the preferred output device (playback unaffected): $e")
                }
            }
            // 焦点：开轨时不抢，收到声音时也**不**抢（见 requestFocusNow）。
            // 我们只是把车机送来的混音转放出去，抢 AUDIOFOCUS_GAIN 就等于把车机那边
            // 正在播的音乐按停 —— 用户看到的「连上自动播了一下就停」正是这么来的。
            if (!focusHeld) {
                focusText = "not requested (would interrupt the head unit)"
            }
            // **不在这里 play()**：先写半个缓冲再放，见 [primeLeft] 和 loop 里那段注释。
            // 一建好就 play()，声卡在等到第一块 PCM 之前一直是空的，HAL 干跑一阵，
            // 开头几秒就是断续的 —— 用户听到的是「刚连上时音频卡顿」。
            started = false
            primeBytes = max(bufBytes / 2, 2048)
            primeLeft = primeBytes
            status = "priming"
            stuckTicks = 0
            lastOutAtDiag = bytesOut
            lastHeadAtDiag = 0
            // 新轨一律从原速起步（上一轮可能正以 1.06x 排水），而且前 3 秒**不许再动速度**：
            // 这条轨还在预热（先灌半个缓冲再 play），这时候调 setPlaybackParams 相当于
            // 在 Sonic 还没跑起来时重配一次 —— 现场听感就是「刚挂完电话音乐一顿一顿」。
            tempo = 1f
            lastTempoAt = 0L
            tempoFreezeUntil = System.currentTimeMillis() + TEMPO_FREEZE_MS
            // 新轨的播放头从 0 开始：跨轨基准记在这里，「活着」的时间戳等它真的走起来再记
            lastHeadSeen = headFrames()
            lastHeadAliveAt = 0L
            refreshDiagnostics()
            try {
                val now = tk.routedDevice
                AppLog.i("AUD", "Actual output device: " + (if (now == null) "not routed yet (the system has not decided)"
                else typeName(now.type) + " id " + now.id))
            } catch (ignored: Throwable) {
            }
            AppLog.i("AUD", "AudioTrack opened: " + r + "Hz " + ch + "ch " + b + "bit, buffer "
                    + bufBytes + "B (min " + mn + "B) | volume " + volumeText
                    + " | output " + routeText + " | focus " + focusText
                    + " | underruns " + underruns())
            // 关键认知：对端送来的 PCM 是「音量之后」的音频（CarLife 抓的是混音输出），
            // 所以手机媒体音量 30% ≈ 波形只有满量程的三成。车上听着像没声音，往往就是这个。
            if (!volumeWarned && volumePercent in 0..59) {
                volumeWarned = true
                AppLog.w("AUD", "Media volume is only " + volumePercent + "% (" + volumeText
                        + ") - the peer already scaled the PCM by that volume, so it will sound quiet; "
                        + "set the phone media volume to maximum before judging whether there is sound")
            }
            return true
        } catch (e: Throwable) {
            AppLog.e("AUD", "Could not create the AudioTrack", e)
            releaseTrack()
            return false
        }
    }

    private fun releaseTrack() {
        val t = track
        track = null
        // 换轨了：健康窗口里那些累计值从此属于「另一条轨」，见 [trackGen]
        trackGen++
        // 预热状态属于「这一条轨」：换轨就要重新攒，不能带着上一轮的进度往下写
        started = false
        primeLeft = 0
        if (t == null) {
            return
        }
        // 把这条轨走过的帧数记进基数：headFrames() 之后仍然单调递增
        try {
            headBase += t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (ignored: Throwable) {
        }
        try {
            t.pause()
        } catch (ignored: Throwable) {
        }
        try {
            t.flush()
        } catch (ignored: Throwable) {
        }
        try {
            t.stop()
        } catch (ignored: Throwable) {
        }
        try {
            t.release()
        } catch (ignored: Throwable) {
        }
    }

    companion object {
        /** 音频参数帧（MEDIA 通道）。 */
        const val MSG_FORMAT = 0x30001

        /** PCM 数据帧（MEDIA 通道）。 */
        const val MSG_PCM = 0x30006

        /**
         * 队列上限（块数）。
         *
         * 一块约 21ms（4096B @48k/2ch/16bit），144 块 ≈ **3 秒**。
         *
         * 原来只有 96 块（2 秒），现场日志里一次 Wi-Fi 突发就灌进来 50 多块把队列顶满，
         * 然后「丢最旧」一次丢掉一秒的音频 —— 听感就是定期卡一下。抖动的对手是缓冲深度，
         * 不是更勤快的丢弃。
         */
        private const val MAX_QUEUE = 144

        /** 轮询 `AudioManager.mode` 的间隔（通话边沿的发现延迟就是它）。 */
        private const val MODE_POLL_MS = 120L

        /**
         * 看到「系统说在通话」之后先按住多久，才认定这是一通真电话。
         *
         * 通知音、语音提示、**从后台切回来的那一下**，都会让 `mode` 短暂变成 `IN_CALL`。
         * 现场实测这种闪烁有 1322ms —— 原来 1200ms 的阈值只差 122ms 就误拆了一条健康的轨。
         * 真通话以秒计，1.8 秒足够把两者分开；误判一次的代价是「拆轨 + 静默 400ms + 重建」。
         */
        private const val CALL_GHOST_MS = 1800L

        /** 挂断后先安静这么久，等系统把通话链路拆完再建新轨。 */
        private const val CALL_SETTLE_MS = 400L

        /**
         * 通话后最多再重试几次（0 = 不重试）。
         *
         * ★ 每次重试都是**立刻**重建（只等 [CALL_SETTLE_MS]），**不再递增静默时长**。
         * 上一版是 400 + 5000×n，第三次就是静默 10.4 秒 —— 用户听到的是「挂断之后十几秒
         * 没声音」，把人逼得去重启 APP。超过这个次数就老实留着这条轨。
         */
        private const val CALL_SETTLE_RETRIES = 2

        /** 输出消化速度的采样窗口。 */
        private const val HEALTH_WINDOW_MS = 2000L

        /** 一个窗口里播放头走过的时间不到窗口的 70%，就算「被按住了」。 */
        private const val SLOW_RATIO = 0.70

        /** 一个窗口里丢掉这么多块，也算被按住。 */
        private const val HEALTH_DROP_BLOCKS = 8L

        /** 两次「按消化速度重建」之间的冷却。 */
        private const val HEALTH_COOLDOWN_MS = 10_000L

        /** 多久评估一次「要不要变速」。 */
        private const val TEMPO_TICK_MS = 500L

        /** 新建的轨在多长时间内不参与变速排水（预热期）。 */
        private const val TEMPO_FREEZE_MS = 3000L

        /**
         * 目标缓冲深度（毫秒）。
         *
         * 这是「声音比画面晚多久」的主要成分：声卡那 240ms 是固定的，加上这里就是总延迟。
         * 太小扛不住抖动，太大就是「口型对不上」。200ms 是个折中。
         */
        private const val TARGET_MS = 200L

        /** 超过这个延迟就硬丢，不管变速能不能用（延迟不能无限涨）。 */
        private const val LATENCY_HARD_MS = 2500L

        /** 播放头多久没动就算这条轨已经死了（切回前台时判断用）。 */
        private const val HEAD_ALIVE_MS = 1500L

        /** 这几种 mode 都是「通话通路」：媒体流会被系统衰减并重路由。 */
        private fun isCallMode(mode: Int): Boolean =
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE || mode == 4

        private fun modeName(mode: Int): String = when (mode) {
            AudioManager.MODE_NORMAL -> "NORMAL"
            AudioManager.MODE_RINGTONE -> "RINGTONE"
            AudioManager.MODE_IN_CALL -> "IN_CALL"
            AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
            4 -> "IN_CALL_SCREENING"
            else -> "MODE_$mode"
        }

        private fun focusName(change: Int): String = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> "granted"
            AudioManager.AUDIOFOCUS_LOSS -> "lost (taken by another app)"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "lost transiently"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "lost transiently (may duck)"
            else -> "unknown($change)"
        }

        private fun describeDevices(m: AudioManager): String {
            return try {
                val ds = m.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val sb = StringBuilder()
                for (d in ds) {
                    val n = typeName(d.type) ?: continue
                    if (sb.isNotEmpty()) {
                        sb.append('/')
                    }
                    sb.append(n)
                }
                if (sb.isEmpty()) "none" else sb.toString()
            } catch (e: Throwable) {
                "unknown"
            }
        }

        private fun typeName(type: Int): String? = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"

            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth a2dp"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth sco"
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET -> "usb audio"

            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble audio"

            else -> null
        }

        /**
         * 解析 `0x30001` 解密后的 protobuf：`{1: rate, 2: channels, 3: bits}`。
         *
         * @return `{rate, channels, bits}`；解析不出来返回 null（调用方保持默认）
         */
        @JvmStatic
        fun parseConfig(body: ByteArray?): IntArray? {
            if (body == null || body.isEmpty()) {
                return null
            }
            var rate = 0
            var ch = 0
            var bits = 0
            var p = 0
            while (p < body.size) {
                var tag = 0L
                var shift = 0
                while (p < body.size) {
                    val x = body[p++].toInt() and 0xff
                    tag = tag or ((x and 0x7f).toLong() shl shift)
                    if (x and 0x80 == 0) {
                        break
                    }
                    shift += 7
                    if (shift > 35) {
                        return null
                    }
                }
                val field = (tag ushr 3).toInt()
                val wire = (tag and 7L).toInt()
                if (wire == 0) {
                    var v = 0L
                    var s2 = 0
                    while (p < body.size) {
                        val x = body[p++].toInt() and 0xff
                        v = v or ((x and 0x7f).toLong() shl s2)
                        if (x and 0x80 == 0) {
                            break
                        }
                        s2 += 7
                    }
                    if (field == 1) {
                        rate = v.toInt()
                    } else if (field == 2) {
                        ch = v.toInt()
                    } else if (field == 3) {
                        bits = v.toInt()
                    }
                } else if (wire == 2) {
                    var len = 0L
                    var s3 = 0
                    while (p < body.size) {
                        val x = body[p++].toInt() and 0xff
                        len = len or ((x and 0x7f).toLong() shl s3)
                        if (x and 0x80 == 0) {
                            break
                        }
                        s3 += 7
                    }
                    p += len.toInt()                     // 跳过未知的嵌套字段
                } else if (wire == 5) {
                    p += 4
                } else if (wire == 1) {
                    p += 8
                } else {
                    return null
                }
                if (p > body.size) {
                    return null
                }
            }
            if (rate <= 0 && ch <= 0 && bits <= 0) {
                return null
            }
            return intArrayOf(rate, ch, bits)
        }

        /** 给 HUD 用：把字节数说成人话。 */
        @JvmStatic
        fun human(n: Long): String {
            if (n < 1024) {
                return n.toString() + "B"
            }
            if (n < 1024 * 1024) {
                return (n / 1024).toString() + "KB"
            }
            return String.format(Locale.ROOT, "%.1fMB", n / 1048576.0)
        }

        /** 这个类不自己注册音频焦点，但调试时知道系统音量有用。 */
        @JvmStatic
        fun describeRoute(): String = "USAGE_MEDIA / " + AudioManager.STREAM_MUSIC
    }
}
