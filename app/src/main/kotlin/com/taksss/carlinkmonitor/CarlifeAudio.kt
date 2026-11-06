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
        val t = track ?: return 0
        return try {
            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (e: Throwable) {
            0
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
        }, "cldbg-tone-check")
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
        }, "cldbg-tone")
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

    fun start() {
        if (running) {
            return
        }
        running = true
        rebuild = true
        refreshDiagnostics()
        val t = Thread({ loop() }, "carlife-audio")
        t.isDaemon = true
        t.start()
        thread = t
        AppLog.i("AUD", "Audio output thread started (the track opens with the first PCM block, "
                + "not before: an empty playing track makes the head end start with underruns; "
                + "media volume " + volumeText + ", output " + routeText + ")")
    }

    fun stop() {
        running = false
        lock.withLock {
            queue.clear()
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
        lock.withLock {
            queue.clear()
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
        bytesIn += pcm.size.toLong()
        lastPcmAt = System.currentTimeMillis()
        // 体检只累加统计量（零值占比 / 峰值 / rms），不保留样本：
        // 「有数据、没声音」时，这一行就能把「静音 / 正常 / 密文」分开。
        probe.add(pcm, pcm.size)
        window.add(pcm, pcm.size)
        lock.withLock {
            if (queue.size >= MAX_QUEUE) {
                // 丢最旧的一段：音频宁可断一下也不能越积越延迟
                queue.pollFirst()
                dropped++
            }
            queue.addLast(pcm)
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
            val r = m.requestAudioFocus(
                focusListener!!, AudioManager.STREAM_MUSIC,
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
                        pcm = queue.pollFirst()
                    }
                    needBuild = rebuild
                    // **没有数据就先别把轨道建起来**。
                    //
                    // 以前这里是无条件建：Activity 一起来就 open()+play()，而 MEDIA 通道可能
                    // 一百多毫秒之后才有第一块 PCM，换分辨率重连时更久。一条空轨一直 play()
                    // 会让 HAL 立刻进入 standby，等真有音频写进去时先欠载一阵 ——
                    // 听感就是「刚开始连接时音频一顿一顿」，把音乐暂停再播放（源端重新出流）
                    // 反而正常。标志留着，等有数据了同一次循环里就建。
                    if (needBuild && pcm != null) {
                        rebuild = false
                    }
                }
                if (needBuild && pcm != null) {
                    releaseTrack()
                    if (!open()) {
                        // 建不起来（比如音频设备被独占）：过一会儿再试，别把线程跑死
                        status = "open failed, will retry"
                        Thread.sleep(800)
                        rebuild = true
                        continue
                    }
                }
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
                var off = 0
                val buf = pcm!!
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
            // 两倍最小缓冲：太小会卡顿，太大延迟高（对着车机操作时延迟很要命）
            val bufBytes = max(mn * 2, 4096)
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
            track = tk
            try {
                // 以防上一次重建时被谁设过 0（AudioTrack 的音量是每实例的）
                tk.setVolume(1f)
            } catch (ignored: Throwable) {
            }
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
        // 预热状态属于「这一条轨」：换轨就要重新攒，不能带着上一轮的进度往下写
        started = false
        primeLeft = 0
        if (t == null) {
            return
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

        /** 队列上限：约 4 秒的音频。堆太多只会让声音越来越延迟。 */
        private const val MAX_QUEUE = 96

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
