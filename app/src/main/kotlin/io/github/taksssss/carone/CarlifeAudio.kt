package io.github.taksssss.carone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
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
 * 0x30001 解密后是 `{1:44100 采样率, 2:2 声道, 3:16 位深}`；0x30006 是明文 S16LE PCM，直接播。
 * 写只入队、另开线程 `AudioTrack.write`，避免挡住读线程；源参数变了就重建轨。
 */
internal class CarlifeAudio(ctx: Context?) {

    private val queue = ArrayDeque<ByteArray>()
    private val lock = ReentrantLock()
    private val arrival = lock.newCondition()

    /** 导航播报的混音源；播报在应用层叠进这条 PCM，声卡上只保留一条流。 */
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

    /** 最近 5 秒的体检窗口；「现在有没有声音」看它，累计值只显示整场峰值。 */
    private val window = PcmProbe.Accum()

    /** 焦点被抢后重试的次数（防止和别的应用来回抢）。 */
    private var focusRetries = 0
    private var lastRefocusAt = 0L

    /** 焦点是不是在我们手上（只有拿到才在丢的时候让出去，避免误判）。 */
    @Volatile
    private var focusHeld = false

    /** 播放头看门狗：写进去了但声卡不消费。 */
    private var lastOutAtDiag = 0L
    private var lastHeadAtDiag = 0L

    /** 已经走过的帧数（跨轨累计，见 [headFrames]）。 */
    private var headBase = 0L

    /** 播放头最后一次真的往前走了的时刻（0 = 这条轨还没走起来）。 */
    private var lastHeadAliveAt = 0L

    /** 上一次看到的播放头值（判断「有没有前进」）。 */
    private var lastHeadSeen = 0L

    /** 通话中：停止喂 PCM（通话期间系统把媒体流衰减并重路由）。 */
    private var inCall = false

    /** 系统最后一次报「在通话」的时刻，包括一闪而过的那种；策略解除需重建轨。 */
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

    /** [outputHealthTick] 的采样窗口起点与对应的累计值。 */
    private var healthAt = 0L
    private var healthIn = 0L
    private var healthHead = 0L
    private var healthDrop = 0L
    private var healthUnder = 0

    /** AudioTrack 编号，每次开/关轨 +1；跨轨的采样窗口必须整段作废。 */
    private var trackGen = 0

    /** 当前采样窗口属于哪条轨（和 [trackGen] 不一致 = 跨轨了，作废重来）。 */
    private var healthGen = 0
    private var lastHealthRebuildAt = 0L

    /** 真正挂了一通电话的时刻（只由 [leaveCall]/[abandonForCall] 写）；闪烁不算。 */
    private var postCallAt = 0L

    /** 连续多少个窗口「播放头没跟上」（见 [outputHealthTick] 的去抖）。 */
    private var slowWindows = 0

    /** 设备缓冲倍数（× getMinBufferSize），默认 2；见过欠载就永久提到 3。 */
    private var bufMul = 2

    /** 见过几次欠载（只用来「见过就加深、日志只打一次」）。 */
    private var underrunsSeen = 0

    /** 这个时刻之前不许改播放速度（新轨预热期 3 秒）。 */
    private var tempoFreezeUntil = 0L

    /** 观察线程看到通话的时刻；写线程可能阻塞在 write() 里，只能靠它补记。 */
    @Volatile
    private var callSeenAt = 0L

    /** 观察线程（每 [MODE_POLL_MS] 读一次 `AudioManager.mode`，只记时间戳）。 */
    private var callWatch: Thread? = null

    /** 队列积压的字节数，近似「声音比画面晚多少」，见 [tuneTempo]。 */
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

    /** 源格式 → 固定输出格式的状态重采样器：配置横跳只换它，不清队列、不重建轨。 */
    private var outRs: Resample.Stream? = null
    private var outRsKey = ""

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

    /** 主轨的 AudioAttributes.usage；OPPO/vivo 档用 USAGE_UNKNOWN 避免录屏混音叠加。 */
    @Volatile
    private var routeUsage = AudioAttributes.USAGE_MEDIA

    /** 主轨是否跟随系统媒体输出；true 时清掉 preferredDevice。默认 false。 */
    @Volatile
    private var followSystem = false

    /** 输出设备变化时递增，播放线程据此重评路由。 */
    @Volatile
    private var outputGeneration = 0L
    private var appliedOutputGeneration = -1L

    /** 系统输出设备变化回调（对齐 CarMode 的 AudioDeviceCallback）。 */
    private var deviceCallback: AudioDeviceCallback? = null
    private var deviceCallbackRegistered = false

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

    /** AudioTrack 播放头（已消费帧数）；bytesOut 只说明写入，播放头才说明声卡真的在消费。 */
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
     * 播 300ms 1kHz 测音，绕开 CarLife 数据单独验输出链路：主轨可用时插队头。
     * 有声 → 问题在 PCM 数据；没声 → 先查音量、路由、车机音频通道。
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
        // 队列里是固定 48k/2ch 的 PCM，测试音也按输出格式生成
        val r = AudioOutFormat.RATE
        val ch = AudioOutFormat.CH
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
                    + (AudioOutFormat.RATE * 3 / 10) + " frames)"
                    + (if (delta > AudioOutFormat.RATE / 10)
                " -> it played, so no sound means volume/routing/car audio channel"
            else " -> the device consumed nothing, the problem is on the output side (exclusive "
                    + "access or routed to a dead device)"))
        }, "carone-tone-check")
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
        }, "carone-tone")
        t.isDaemon = true
        t.start()
    }

    /** 对外声明的输出格式，恒为 `48000x2x16`（写线程已统一，避免页面二次重采样）。 */
    fun format(): String = AudioOutFormat.RATE.toString() + "x" + AudioOutFormat.CH + "x" + AudioOutFormat.BITS

    fun isRunning(): Boolean = running

    /** 挂上导航混音缓冲：之后写进声卡的每一块都会先把播报叠进去。 */
    fun setNavMix(m: NavMix?) {
        navMix = m
    }

    /**
     * 按连接档位设主轨 usage 与输出路由策略，只在建轨前调才生效。
     * @param mode VendorDetect.MODE_*
     */
    fun setRouteUsageForMode(mode: Int) {
        routeUsage = if (AudioUsageGate.useUnknownUsage(mode)) {
            AudioUsageGate.USAGE_UNKNOWN
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        followSystem = AudioRouteGate.followSystem(mode)
        AppLog.i("AUD", "Route policy for mode " + mode + ": "
                + (if (followSystem) "follow system media output" else "pin built-in speaker"))
    }

    /** 已经叠进主轨的播报字节数（0 = 播报没混进来）。 */
    fun navMixed(): Long = navMixed

    /** 把最终混好的 PCM 复制一份出去（浏览器模式用它送车机）；在写线程上调用，必须立刻返回。 */
    @Volatile
    var tap: ((ByteArray, Int, Int) -> Unit)? = null

    /** 浏览器模式：PCM 只送 [tap]，不进声卡（不排队、不建轨、不 write）。 */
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
        registerDeviceCallback()
        refreshDiagnostics()
        val t = Thread({
            // AUDIO 优先级（-16），避免切回前台时被解码器/UI 抢 CPU 导致欠载。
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
        unregisterDeviceCallback()
        abandonFocus()
    }

    /** 监听输出设备 add/remove，让播放线程重评路由。 */
    private fun registerDeviceCallback() {
        val m = am ?: return
        if (deviceCallbackRegistered) {
            return
        }
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
                outputGeneration++
                AppLog.i("AUD", "Output devices added (" + addedDevices.size + "): "
                        + "re-evaluating the media route")
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
                outputGeneration++
                AppLog.i("AUD", "Output devices removed (" + removedDevices.size + "): "
                        + "re-evaluating the media route")
            }
        }
        deviceCallback = cb
        try {
            m.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
            deviceCallbackRegistered = true
        } catch (e: Throwable) {
            deviceCallback = null
            AppLog.w("AUD", "Could not register the output device callback (route will "
                    + "still be set at track open): " + e.javaClass.simpleName)
        }
    }

    private fun unregisterDeviceCallback() {
        if (!deviceCallbackRegistered) {
            return
        }
        val cb = deviceCallback ?: return
        try {
            am?.unregisterAudioDeviceCallback(cb)
        } catch (ignored: Throwable) {
        }
        deviceCallback = null
        deviceCallbackRegistered = false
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
     * 设音频参数（来自 0x30001）；采样率/声道横跳只换重采样器，不重建轨。
     * 只有位深变化（8↔16）才重建。
     * @return 是否真的改了什么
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
        val bitDepthChanged = bits != this.bits
        this.rate = rate
        this.channels = channels
        this.bits = bits
        if (bitDepthChanged) {
            // 罕见：8bit↔16bit，输出轨编码要跟着变，只能重建
            outRs = null
            outRsKey = ""
            lock.withLock {
                queue.clear()
                queuedBytes = 0
                rebuild = true
                arrival.signalAll()
            }
            AppLog.i("AUD", "Audio bit depth changed -> " + bits + "bit, rebuilding track")
        } else {
            // 常见：44.1k↔48k、单↔双声道。轨不动、队列不清，只换重采样器。
            AppLog.i("AUD", "Audio source format -> " + rate + "Hz " + channels + "ch "
                    + bits + "bit; output track stays at fixed "
                    + AudioOutFormat.RATE + "Hz/" + AudioOutFormat.CH + "ch (no rebuild)")
        }
        return true
    }

    /** 源 PCM 归一到 48k/2ch/16：格式一致时原样返回；8bit 源先转 16bit。 */
    private fun toOutputFormat(pcm: ByteArray): ByteArray {
        // 8bit 无符号（静音 128）先转成 16bit 有符号，再按采样率/声道重采样。
        val pcm16: ByteArray
        val inRate: Int
        val inCh: Int
        if (bits == 8) {
            pcm16 = ByteArray(pcm.size * 2)
            var i = 0
            while (i < pcm.size) {
                val s = ((pcm[i].toInt() and 0xff) - 128) shl 8
                pcm16[i * 2] = (s and 0xff).toByte()
                pcm16[i * 2 + 1] = ((s shr 8) and 0xff).toByte()
                i++
            }
            inRate = rate
            inCh = channels
        } else {
            pcm16 = pcm
            inRate = rate
            inCh = channels
        }
        if (!AudioOutFormat.needsResample(inRate, inCh)) {
            return pcm16                    // 48k/2ch：最常见，直接透传
        }
        val key = AudioOutFormat.resamplerKey(inRate, inCh)
        var rs = outRs
        if (rs == null || outRsKey != key) {
            rs = Resample.Stream(inRate, inCh, AudioOutFormat.RATE, AudioOutFormat.CH)
            outRs = rs
            outRsKey = key
            AppLog.i("AUD", "Audio resampler: " + inRate + "Hz/" + inCh + "ch -> "
                    + AudioOutFormat.RATE + "Hz/" + AudioOutFormat.CH + "ch (track untouched)")
        }
        return rs?.convert(pcm16) ?: pcm16
    }

    /** 入队一段 PCM。不阻塞、不抛异常。 */
    fun feed(pcm: ByteArray?) {
        if (!running || pcm == null || pcm.isEmpty()) {
            return
        }
        val nowFeed = System.currentTimeMillis()
        // 通话期间一块都不入队，避免队列几秒内堆满、挂断后整段丢弃。
        if (callNowFresh(nowFeed)) {
            bytesIn += pcm.size.toLong()
            lastPcmAt = nowFeed
            callSkipped++
            return
        }
        bytesIn += pcm.size.toLong()
        lastPcmAt = nowFeed
        // 体检只累加统计量、不保留样本；用源 PCM（重采样会改样本值）。
        probe.add(pcm, pcm.size)
        window.add(pcm, pcm.size)
        // 统一成 48k/2ch 再往下走，两个消费者都按这个格式解读。
        val out = toOutputFormat(pcm)
        // 浏览器模式声音只走 [tap]：直接从 feed 送，节拍跟网络到达，抖动交给页面缓冲。
        if (tapOnly) {
            var send = out
            val nm = navMix
            if (nm != null && nm.pending() > 0) {
                // 播报必须混进来；在转换后的 48k 缓冲上混，避免页面再次重采样。
                send = out.copyOf()
                val mx = nm.mixInto(send, AudioOutFormat.RATE, AudioOutFormat.CH)
                if (mx > 0) {
                    navMixed += mx
                    navClip = nm.clipped()
                }
            }
            tap?.invoke(send, 0, send.size)
            return
        }
        lock.withLock {
            if (queue.size >= MAX_QUEUE) {
                // 丢最旧的一段：音频宁可断一下也不能越积越延迟
                queue.pollFirst()?.let { queuedBytes -= it.size }
                dropped++
            }
            queue.addLast(out)
            queuedBytes += out.size
            arrival.signalAll()
        }
    }


    /** 定期把系统音量、输出路由、PCM 体检打成一行；这三者是「有数据没声音」的常见外因。 */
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
                // 静音状态每秒都打，清日志后也能核对。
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
        // 分开「对端不发了」和「我们放不出」。
        if (bytesIn > 0 && now - lastPcmAt > 8000 && now - lastStallNoteAt > 10000) {
            lastStallNoteAt = now
            AppLog.w("AUD", "No new PCM on the MEDIA channel for " + ((now - lastPcmAt) / 1000)
                    + "s (written total stuck at " + human(bytesOut) + "): the peer stopped sending, "
                    + "this is not a playback failure on our side")
        }
    }

    /** 通话观察线程：只记时间戳、不改状态；写线程可能阻塞在 write() 里看不到通话。 */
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
        }, "carone-callwatch")
        t.isDaemon = true
        t.start()
        callWatch = t
    }

    /** 这刻是不是在通话里：用观察线程的时间戳判断，阈值 400ms 覆盖轮询间隙。 */
    private fun callNowFresh(now: Long): Boolean =
        callSeenAt != 0L && now - callSeenAt <= 400L

    /** 写线程从 write() 阻塞中出来后补一次「当通话处理」：清队列、还轨、静默后再建。 */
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

    /** 每 120ms 看 `AudioManager.mode`，尽早发现通话起止，不等 3 秒体检。 */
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
            // 轨道留着，但路由和音量要重新钉一遍（通话可能把它弄到听筒/无输出通路）。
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

    /** 通话结束：等系统拆完链路（[CALL_SETTLE_MS]）后整条轨重建，早建会继承通话策略。 */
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
     * 自适应排水：队列压得越深，播放速度提得越多（1.03/1.06/1.10x，不变调）。
     * 超过 2.5 秒则硬丢到目标深度；变速不被支持时也靠这个兜底。
     * 播报期间禁止变速（播报按实时送入，提速会把它吃掉）。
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
                while (queue.isNotEmpty() && queuedBytes * 1000L
                    / max(1, AudioOutFormat.RATE * bytesPerFrame()) > TARGET_MS) {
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
        // 播报期间主轨不许变速：播报按实时送入，提速会让队列见底、句子里出现静音。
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
        // 分档相对目标深度定速，留 20ms 回差避免阈值上反复切。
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
        // 队列里已是固定 48k/2ch 的 PCM，按输出格式算时长
        return b * 1000L / max(1, AudioOutFormat.RATE * AudioOutFormat.BYTES_PER_FRAME)
    }

    private fun bytesPerFrame(): Int = AudioOutFormat.BYTES_PER_FRAME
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

    /** 输出消化速度看门狗：分母用墙钟（对端可能补发一阵突发）。 */
    private fun outputHealthTick(now: Long) {
        // 通话未落定期间输出变慢是正常的，等落定再判。
        if (inCall || callPendingAt != 0L || settleUntil != 0L && now < settleUntil || track == null) {
            resetHealthWindow(now)
            return
        }
        if (healthAt == 0L) {
            resetHealthWindow(now)
            return
        }
        // 窗口跨过一条轨时 dHead 恒为 0，测不出东西，作废重来（见 [trackGen]）。
        if (healthGen != trackGen) {
            resetHealthWindow(now)
            return
        }
        // 通话刚擦过的几秒用半长窗口，早一点发现问题。
        val freshCall = postCallAt != 0L && now - postCallAt < 15000
        val window = if (freshCall) HEALTH_WINDOW_MS / 2 else HEALTH_WINDOW_MS
        // 新轨预热期播放头走得慢是我们自己造的，没有诊断价值。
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
        // 播放头按输出采样率（48k）算时长，用源 rate 会误判。
        val headSec = dHead.toDouble() / AudioOutFormat.RATE
        // 欠载说明缓冲被吃空，下一把建轨加深一档。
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
        // 只有播放头真的没跟上才重建；丢块只是缓冲策略的结果，不能当触发条件。
        if (!slow) {
            slowWindows = 0
            return
        }
        // 这个窗口欠载过 = 我们自己没喂上，轨是好的，别拆。
        if (dUnder > 0) {
            slowWindows = 0
            AppLog.i("AUD", "This window looks slow but the device ran dry " + dUnder
                    + " time(s) in it: we were the ones not feeding fast enough (surface/decoder "
                    + "rebuild), so the track is fine and is left alone")
            return
        }
        // 真通话后的窗口不等第二个：策略不会自己解除。
        val postCall = postCallAt != 0L && now - postCallAt < 15000
        // 其余情况连续两个窗口慢才算轨被按住。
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
            // 通话后观察期立刻重建，不再递增静默时长：十几秒静默比卡顿更糟。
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
            // 试够了：系统就是不放这条流，留着轨慢慢放比一直重建强。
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

    /** 把「我们要的输出状态」重新写一遍：音量归位、路由按当前策略重评估。 */
    private fun reassertOutput(now: Long) {
        val tk = track ?: return
        try {
            // 不能用 1f：浏览器模式要保持静音。
            tk.setVolume(if (muted) 0f else 1f)
        } catch (ignored: Throwable) {
        }
        // 跟随系统档只在系统没选到输出时才回退钉扬声器，不跟系统重路由对抗。
        val cur = try {
            tk.routedDevice
        } catch (ignored: Throwable) {
            null
        }
        if (AudioRouteGate.shouldFollowSystem(followSystem, cur != null)) {
            // 有系统输出：确保 preference 是清的（跟着系统走）。若之前钉过，这里撤销。
            try {
                if (tk.preferredDevice != null) {
                    tk.setPreferredDevice(null)
                    if (now - reassertLoggedAt > 2500) {
                        reassertLoggedAt = now
                        AppLog.i("AUD", "Route: cleared the pinned device, following the "
                                + "system's media output selection again")
                    }
                }
            } catch (ignored: Throwable) {
            }
        } else if (AudioRouteGate.shouldPinSpeaker(followSystem, cur != null)) {
            // PEER 档或系统没输出：钉内建扬声器（老行为，作为兜底）。
            val spk = builtinSpeaker() ?: return
            try {
                if (tk.preferredDevice?.id != spk.id) {
                    tk.setPreferredDevice(spk)
                    if (now - reassertLoggedAt > 2500) {
                        reassertLoggedAt = now
                        AppLog.w("AUD", "Route: pinned output to the built-in speaker "
                                + "(system had no media output to follow)")
                    }
                }
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * 建轨/设备变化后评估一次路由（对齐 CarMode `Lane.updateOutput`）。
     *
     * @param force 建轨后首次调用，必评。
     */
    private fun applyRoute(tk: AudioTrack, force: Boolean) {
        val gen = outputGeneration
        if (!AudioRouteGate.shouldReevaluate(force, gen != appliedOutputGeneration)) {
            return
        }
        appliedOutputGeneration = gen
        val routed = try {
            tk.routedDevice
        } catch (ignored: Throwable) {
            null
        }
        if (AudioRouteGate.shouldFollowSystem(followSystem, routed != null)) {
            // 有系统选中的媒体输出：清掉物理偏好，跟随系统（CarMode 的 AUDIO_ROUTE_SYSTEM）。
            try {
                if (tk.preferredDevice != null) {
                    tk.setPreferredDevice(null)
                }
                AppLog.i("AUD", "Route: following system media output ("
                        + (routed?.let { typeName(it.type) } ?: "?") + "), no pinned device")
            } catch (e: Throwable) {
                AppLog.w("AUD", "Could not clear preferred device (following system): "
                        + e.javaClass.simpleName)
            }
            return
        }
        // PEER 档 / 系统没输出：钉内建扬声器（CarMode 的 AUDIO_ROUTE_PREFERENCE 回退）。
        val spk = builtinSpeaker()
        if (spk != null) {
            try {
                val ok = tk.setPreferredDevice(spk)
                AppLog.i("AUD", "Route: pinned to built-in speaker (id " + spk.id + "): "
                        + (if (ok) "applied" else "ignored, keeping default route"))
            } catch (e: Throwable) {
                AppLog.w("AUD", "Could not set the preferred output device: "
                        + e.javaClass.simpleName)
            }
        } else {
            AppLog.i("AUD", "Route: no built-in speaker and no system output; "
                    + "leaving the default route to the system")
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

    /** 从后台回来、Surface 重挂时调用：播放头还在走就只重钉路由，不重建轨。 */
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
                        // 丢焦点时抢回会和车机音乐打架，默认不申请焦点。
                        AppLog.i("AUD", "Focus taken by someone else: giving it up so other music apps can play")
                    }
                    // LOSS_TRANSIENT / CAN_DUCK：短暂的，系统会自动把焦点还回来，不用管。
                }
            }
            // 用局部变量承接监听器，避免对成员 var 的非空断言。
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
     * 手动申请音频焦点（HUD 按钮）；默认不抢焦点，否则会把车机正在播的音乐按停，
     * 反过来导致 MEDIA 通道不再有数据。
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
                        // 队列空时等 120ms，容忍调度抖动。
                        try {
                            arrival.await(120L, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                        pcm = null
                    } else {
                        pcm = queue.pollFirst()?.also { queuedBytes -= it.size }
                    }
                    needBuild = rebuild
                    // 没有数据就先别建轨：空轨一直 play() 会让 HAL 进 standby，开头一顿一顿。
                }
                val nowLoop = System.currentTimeMillis()
                modeTick(nowLoop)
                headTick(nowLoop)
                // 通话中/静默期一块都不送声卡，避免堆队列、挂断后听到旧音频。
                if (inCall || callNowFresh(nowLoop) || nowLoop < settleUntil) {
                    if (pcm != null) {
                        callSkipped++
                    }
                    // 静默期不计入健康窗口，否则会算出 0%。
                    resetHealthWindow(nowLoop)
                    continue
                }
                // 写线程解阻后若真挂过电话且队列积压，换干净轨；闪烁不算。
                if (postCallAt != 0L && nowLoop - postCallAt < 6000 && queuedMs() > 1200) {
                    abandonForCall(nowLoop, "the queue had grown to " + queuedMs() + "ms")
                    continue
                }
                // 建轨放在静默期之后，否则新轨落在系统还没松手的那段里，会被按到 0% 消费。
                if (needBuild && pcm != null) {
                    lock.withLock { rebuild = false }
                    releaseTrack()
                    if (!open()) {
                        // 建不起来就稍后重试；换格式后的首次只等 150ms。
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
                // 设备列表变了就按当前策略重评路由（跟随系统档清掉钉死的 preference）。
                if (outputGeneration != appliedOutputGeneration) {
                    applyRoute(t, false)
                }
                val nm = navMix
                if (pcm == null) {
                    // 音乐没数据时，只有导航确实要播才造一块纯播报 PCM。
                    val pend = nm?.pending() ?: 0
                    if (pend <= 0) {
                        continue
                    }
                    // 空缓冲按帧对齐；半帧会被 AudioTrack 整块丢掉。
                    val fsz = AudioOutFormat.BYTES_PER_FRAME
                    val ms = pend * 1000L / (AudioOutFormat.RATE.toLong() * fsz)
                    var b = max(fsz.toLong(), ms * AudioOutFormat.RATE * fsz / 1000L).toInt()
                    b = (b / fsz) * fsz
                    pcm = ByteArray(max(fsz, min(b, 8192)))
                }
                if (nm != null) {
                    val mx = nm.mixInto(pcm, AudioOutFormat.RATE, AudioOutFormat.CH)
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
                // 写成 `?: continue` 让编译器也确认 pcm 非空。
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
                    // 先攒半个缓冲再 play()：建好就放会让声卡空等，开头几秒断续。
                    if (!started && primeLeft > 0) {
                        primeLeft -= n
                        if (primeLeft <= 0) {
                            primeLeft = 0
                            try {
                                t.play()
                                started = true
                                status = "playing"
                                AppLog.i("AUD", "Pre-filled " + human(primeBytes.toLong())
                                        + " (~" + (primeBytes * 1000L / max(1,
                                            AudioOutFormat.RATE * AudioOutFormat.BYTES_PER_FRAME))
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
        // 恒定 48k/2ch/16：换格式只换重采样器，绝不因为采样率横跳重建这条轨。
        val r = AudioOutFormat.RATE
        val ch = AudioOutFormat.CH
        val b = AudioOutFormat.BITS
        try {
            val channelMask = if (ch == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val encoding = if (b == 8) AudioFormat.ENCODING_PCM_8BIT else AudioFormat.ENCODING_PCM_16BIT
            var mn = AudioTrack.getMinBufferSize(r, channelMask, encoding)
            if (mn <= 0) {
                mn = r / 10 * ch * (b / 8)          // 兜底：约 100ms
            }
            // 设备缓冲 = 2×min，见过欠载就永久提到 3；通话刚结束建的轨直接按 3。
            val postCall = postCallAt != 0L && System.currentTimeMillis() - postCallAt < 15000
            val mul = if (postCall) maxOf(3, bufMul) else bufMul
            val bufBytes = max(mn * mul, 8192)
            val bb = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // OPPO/vivo 档用 USAGE_UNKNOWN，避免录屏把两路流混音叠加。
                        .setUsage(routeUsage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        // 禁止录屏捕获这条轨，开关录屏时重构链路会造成卡顿。
                        .setAllowedCapturePolicy(CapturePolicyGate.ALLOW_NONE)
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
            // 不设 LOW_LATENCY：部分 ROM 会切到 MMAP 通路，播放头走但没声音。
            val tk = bb.build()
            // 只按 muted 设一次音量，绝不无条件 setVolume(1f)（会覆盖静音）。
            track = tk
            if (muted) {
                tk.setVolume(0f)
            }
            // 新的一条轨：编号 +1，健康窗口里的播放头基准从这里重新起算（见 [trackGen]）
            trackGen++
            // 输出路由：跟随系统档先清 preferredDevice，系统没选到输出才钉扬声器。
            applyRoute(tk, true)
            // 不抢音频焦点：抢了会把车机音乐按停。
            if (!focusHeld) {
                focusText = "not requested (would interrupt the head unit)"
            }
            // 不在这里 play()：先写半个缓冲再放，避免开头断续。
            started = false
            primeBytes = max(bufBytes / 2, 2048)
            primeLeft = primeBytes
            status = "priming"
            stuckTicks = 0
            lastOutAtDiag = bytesOut
            lastHeadAtDiag = 0
            // 新轨从原速起步，前 3 秒不许变速（Sonic 还没起振）。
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
                    + " | usage " + (if (routeUsage == AudioUsageGate.USAGE_UNKNOWN) "unknown" else "media")
                    + " | capture " + (if (CapturePolicyGate.isForbidValue(CapturePolicyGate.ALLOW_NONE)) "none" else "all")
                    + " | underruns " + underruns())
            // PCM 是「音量之后」的音频，手机媒体音量低听起来就像没声音。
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

        /** 队列上限（块数）：一块约 21ms，144 块 ≈ 3 秒。 */
        private const val MAX_QUEUE = 144

        /** 轮询 `AudioManager.mode` 的间隔（通话边沿的发现延迟就是它）。 */
        private const val MODE_POLL_MS = 120L

        /** 判定真通话前按住多久：通知音/后台切回会让 mode 短暂变 IN_CALL。 */
        private const val CALL_GHOST_MS = 1800L

        /** 挂断后先安静这么久，等系统把通话链路拆完再建新轨。 */
        private const val CALL_SETTLE_MS = 400L

        /** 通话后最多再重试几次（0 = 不重试），每次立刻重建，不递增静默时长。 */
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

        /** 目标缓冲深度（毫秒）：声卡固定 240ms 加上它就是总延迟，200ms 是折中。 */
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
         * 解析 0x30001 解密后的 protobuf `{1:rate,2:channels,3:bits}`。
         * @return `{rate,channels,bits}`；解析不出来返回 null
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
