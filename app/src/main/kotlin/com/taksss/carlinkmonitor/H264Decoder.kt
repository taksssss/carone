package com.taksss.carlinkmonitor

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.max

/**
 * H.264 硬解码到 [Surface]（给 CarLife 通道调试器用）。
 *
 * 三个必须做的事：
 *  1. **喂帧不能阻塞读线程**：chunk 是在 VIDEO 通道的 socket 读线程里来的，
 *     在那里直接 `dequeueInputBuffer` 会拖慢取流；所以只入队，另开一条线程喂；
 *  2. **解码器要按 SPS 的真实尺寸配置**：配错尺寸在多数机器上仍能出画面，
 *     但个别 SoC 会直接吐黑帧 —— 尺寸用 [H264Sps] 从码流里读；
 *  3. **输出缓冲必须还**（`releaseOutputBuffer(index, true)`），
 *     不还就会卡在第三帧（解码器缓冲池耗尽），表现是「画面停在开场那一下」。
 *
 * ### 解码器不会报错，只会安静地不吐帧
 * 真机上出现过「切后台回来 / 切引擎之后一帧都不再出，日志里没有任何异常」——
 * 硬解进了错误态、或者它挂在一块已经作废的 Surface 上，两种都不会抛异常，
 * 只会安静地不吐帧。所以这里加了三条：
 *  - **自己记最近的关键帧**：任何一次重建解码器（起播、卡死重启、尺寸变化）都先喂它，
 *    保证新解码器起步就有 IDR，不必干等对端下一个；
 *  - **卡死看门狗**：有输入超过 [STALL_MS] 没输出，就地重建解码器并重放关键帧；
 *  - **升级上报**：连续重启还是不出画，说明不是解码器的问题（Surface 作废），
 *    通过 [Listener.onStall] 让界面层换一块新的 SurfaceView。
 */
class H264Decoder(private val listener: Listener?) {

    interface Listener {
        /** 解码器报出的真实画面尺寸。 */
        fun onVideoSize(w: Int, h: Int)

        fun onFirstFrame()

        fun onError(why: String)

        /**
         * 解码器自己救不回来了（连续重建仍无输出）。
         *
         * @param restarts 已经重启过几次
         * @param why      最后一次卡死的现场描述
         */
        fun onStall(restarts: Int, why: String) {
        }
    }

    private val queue = ArrayDeque<ByteArray>()
    private val lock = ReentrantLock()
    private val arrival = lock.newCondition()

    @Volatile
    private var running = false

    @Volatile
    private var wantW = 1280

    @Volatile
    private var wantH = 720

    @Volatile
    private var sps: ByteArray? = null

    @Volatile
    private var pps: ByteArray? = null

    @Volatile
    private var surface: Surface? = null

    /**
     * 最近一个完整 IDR（由解码线程自己在 [submit] 里记）。
     *
     * 界面层也会喂一次（`startDecoder` 里的重放），但那只在切换时发生；
     * 卡死重启是瞬间发生的，必须由解码器自己带着关键帧，否则每次重启都要等对端下一个 IDR。
     */
    @Volatile
    private var wakeAu: ByteArray? = null

    /** 当前实例的引用。只给 [stop] 在超时后兜底强杀用，正常由解码线程持有。 */
    @Volatile
    private var active: MediaCodec? = null

    /**
     * Surface 没了（切后台 / 布局变化）时置位：这期间解出来的帧直接丢掉，不交给
     * 已经作废的 BufferQueue（往上面渲染只会报错，还会把解码器带进错误态）。
     */
    @Volatile
    private var surfaceLost = false

    /**
     * 线程代际。每次 start/stop 都 +1，解码线程只认自己那一代 —— 否则
     * 「stop 没 join 掉、start 又起了新线程」就会有两根线程同时喂同一个解码器队列，
     * 一个释放、另一个还在 dequeue（日志里的 `Released state` 就是这么来的）。
     */
    @Volatile
    private var gen = 0

    /**
     * 新解码器还没吃到关键帧。
     *
     * 硬解只认 IDR 起步：先喂 P 图，它不会报错，只会从此一帧都不吐。
     * 打开这个闸门后，P 帧在解码器层面就直接丢掉，不给它「吃坏」的机会。
     */
    @Volatile
    private var needKey = false

    /** 已经画到过屏幕（attach 之后会重新置 false，好在日志里再报一次「第一帧」）。 */
    @Volatile
    private var shown = false

    @Volatile
    private var noKeySkipped = 0

    /** 重建太频繁时压一压：在此之前不去建解码器。 */
    @Volatile
    private var openPauseUntil = 0L

    private var thread: Thread? = null

    /** 需要（重新）建解码器。解码线程读、界面线程写。 */
    @Volatile
    private var needOpen = false

    private var reported = false
    private var ptsUs = 0L

    /** 最后一次真正**喂进解码器**的时刻。 */
    @Volatile
    private var lastFedAt = 0L

    /** 计数器：解码线程写、界面线程读，volatile 保证 HUD 不会显示成 0。 */
    @Volatile
    private var fed = 0L

    @Volatile
    private var rendered = 0L

    @Volatile
    private var dropped = 0L

    private var opens = 0L
    private var restarts = 0L

    /**
     * 卡死看门狗开关。浏览器模式下必须关掉。
     *
     * 那条判据是「最近还在喂帧，却 [STALL_MS] 一帧都没出」—— 前提是**输出面随时能吃**。
     * 浏览器模式解到 WebRTC 的纹理上：编码器一慢，`releaseOutputBuffer(render)` 就被
     * BufferQueue 顶住，解码线程跟着停 —— 看门狗把这判成「解码器坏了」去重建，
     * 重建又得等新 IDR，于是「一卡就黑、黑了再等」的死循环
     * （现场 01:22 连续重建到第 10 次）。
     *
     * 真正的瓶颈在编码器，重建解码器只会让它更糟。
     */
    @Volatile
    var stallWatch = true
    private var oversizeLogs = 0
    private var tryAgainLogs = 0
    private var openFailLogs = 0

    fun fed(): Long = fed

    fun rendered(): Long = rendered

    fun dropped(): Long = dropped

    /** 已经重建过几次解码器（> 0 说明这条链路抖过）。 */
    fun opens(): Long = opens

    fun isRunning(): Boolean = running && surface != null && !surfaceLost

    /**
     * Surface 没了：解码器**就地收尾**，回来后重建。
     *
     * 试过另一条路 —— 让解码器带着参考帧活着、回来 `setOutputSurface`
     * 改接。理论上更省，实测在这台机器上根本不成立：
     * ```
     *   01:37:45.332 I/DEC: Surface 没了：解码器保持运行（不重建）…
     *   01:37:45.400 E/DEC: 取输出缓冲失败 (IllegalStateException: Invalid to call at
     *                        Released state; only valid in executing state)
     * ```
     * Surface 一销毁，Codec2 组件本身就进了终态，改接无从谈起。而随后的重建风暴
     * （15 秒里建了 12 次）每次都喂同一段裸 IDR，于是次次都黑。
     * 现在老实停掉，重建时喂**自带 SPS/PPS** 的关键帧（见 [AvcStream.prependParams]）。
     */
    fun onSurfaceGone() {
        if (!running) {
            return
        }
        surfaceLost = true
        stop()
        AppLog.i("DEC", "Surface is gone: decoder shut down, will be recreated on return (key frames carry SPS/PPS)")
    }

    /** 用这个 Surface 开始解码（surfaceCreated / 切换引擎后重新来一次）。 */
    fun start(s: Surface?) {
        stop()
        if (s == null) {
            return
        }
        surface = s
        surfaceLost = false
        shown = false
        needKey = true
        running = true
        needOpen = true
        openPauseUntil = 0
        if (!reported) {
            reported = true
            // 第一次起解码时把「这台机器有哪些 H.264 解码器、选了哪个」记进日志。
            // 这类问题（软解 / 32 位解码器 / 没有硬件解码器）只有清单能说清。
            CodecPicker.report()
        }
        lock.withLock { queue.clear() }
        val wake = wakeAu
        val my = ++gen
        val t = Thread({ loop(my) }, "avc-decode")
        t.isDaemon = true
        t.start()
        thread = t
        AppLog.i("DEC", "Decode thread started (" + max(16, wantW) + "x" + max(16, wantH)
                + ", waiting for the first AU" + (if (wake == null) "" else ", cached key frame "
                + wake.size + "B") + ", surface valid=" + s.isValid() + ")")
    }

    fun stop() {
        running = false
        gen++                                     // 老线程从这一刻起就是「过期代」
        lock.withLock {
            queue.clear()
            arrival.signalAll()
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            // join 得很短：这个方法在主线程上被调用（切引擎、Surface 重建），
            // 解码线程最长只会在 dequeueInputBuffer(8000) 里停 8ms，300ms 足够它退出。
            // 以前给 800ms，用户点「解码」时能感到明显的一顿。
            try {
                t.join(300)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (t.isAlive) {
                t.interrupt()
                try {
                    t.join(200)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        val c = active
        if (t == null || !t.isAlive) {
            active = null
            if (c != null) {
                // 线程已经退出，它就是不可能再用这个解码器了，主线程兜底释放。
                AppLog.w("DEC", "Decode thread exited but the codec is still attached, releasing it on the main thread")
                releaseQuiet(c)
            }
        } else {
            // 线程还活着（多半卡在 create/configure 里，硬解配置偶尔要 1 秒）。
            // **千万不能在这里还回去**：它一 release，那根线程下一次 dequeueOutput
            // 就抛 "Invalid to call at Released state"，然后它自己再重建一个 ——
            // 于是同一个 Surface 上有两根线程各自解一半帧，谁都出不来。
            // 日志里 01:37:45.400 那条就是这么来的。交给线程自己收尾。
            AppLog.w("DEC", "Decode thread has not exited yet: letting it release the codec itself")
        }
        surface = null
        surfaceLost = false
        needKey = true
    }

    /**
     * 丢掉「上一轮会话」的全部缓存（关键帧、参数集、待解队列）。
     *
     * **为什么必须有这一步**：断开再重连时，[wakeAu] 里还躺着上一轮的 IDR，
     * 而新一轮的 SPS/PPS 是另外一套。新解码器起来后 [kick] 会把那段旧字节重放进去 ——
     * 真机上的结果是一帧都不吐、也不报错，屏幕上就是「连上了但一直黑」。
     * 这是修「断开再连黑屏」的核心一步。
     */
    fun resetSession() {
        wakeAu = null
        sps = null
        pps = null
        needKey = true
        lock.withLock { queue.clear() }
    }

    /** 从 SPS 读到的真实尺寸；变化超过 8px 才重开解码器。 */
    fun setVideoSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        if (abs(w - wantW) <= 8 && abs(h - wantH) <= 8) {
            return
        }
        wantW = w
        wantH = h
        needOpen = true
        AppLog.i("DEC", "Video size updated to " + w + "x" + h + ", recreating the decoder")
    }

    /** 解析到的参数集，作为 csd-0/csd-1 交给解码器（码流里不带也能起）。 */
    fun setCodecConfig(s: ByteArray?, p: ByteArray?) {
        if (s != null) {
            sps = s
        }
        if (p != null) {
            pps = p
        }
    }

    /** 入队一帧（Annex-B）。不阻塞、不抛异常。 */
    fun feed(au: ByteArray?) {
        if (!running || au == null || au.size < 5) {
            return
        }
        if (AvcStream.startsWithIdr(au)) {
            // 只缓存「以关键帧开头」的 AU。用 isIdr（里面含 IDR 就算）会缓存成
            // 「P 图尾巴 + 下一张 IDR」，重放时先给解码器一张没参考帧的 P 图。
            //
            // 而且一定要补上 SPS/PPS：对端只在视频初始化那一帧带参数集，之后每个 IDR
            // 都是裸的 type 5。日志里，带参数集的那一次出画了，裸的全都不吐帧。
            wakeAu = AvcStream.prependParams(au, sps, pps)
        }
        lock.withLock {
            if (queue.size >= MAX_QUEUE) {
                queue.pollFirst()
                dropped++
            }
            queue.addLast(au)
            arrival.signalAll()
        }
    }

    // ------------------------------------------------------------ 内部

    private fun loop(my: Int) {
        var c: MediaCodec? = null
        var lastOutAt = now()
        var lastInputAt = now()
        var restarts = 0L
        var openFails = 0
        try {
            while (running && my == gen) {
                if (c == null) {
                    // 连续重建都救不回来时，退成几秒一次 —— 日志里 15 秒建了 12 个
                    // 解码器，每个都喂同一段裸 IDR、每个都不吐帧。那种频率除了把硬解实例
                    // 池耗掉，没有任何好处。
                    val pause = openPauseUntil - now()
                    if (pause > 0) {
                        lock.withLock {
                            try {
                                arrival.await(minOf(pause, 500L), TimeUnit.MILLISECONDS)
                            } catch (e: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return
                            }
                        }
                        continue
                    }
                    c = openNow(my)
                    if (c == null) {
                        openFails++
                        if (openFails == 5) {
                            // Surface 作废时 configure/start 会一直失败，界面层得换一块新的
                            notifyStall(2, "the decoder cannot be created at all (the surface is probably dead)")
                        }
                        // 冷却：等一会儿再试。用条件等待而不是 sleep —— stop() 要能立刻叫醒。
                        lock.withLock {
                            try {
                                arrival.await(RETRY_OPEN_MS, TimeUnit.MILLISECONDS)
                            } catch (e: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return
                            }
                        }
                        continue
                    }
                    openFails = 0
                    lastOutAt = now()
                    lastInputAt = lastOutAt
                    lastFedAt = lastOutAt
                    kick(c)
                }
                var au: ByteArray? = null
                lock.withLock {
                    if (queue.isEmpty()) {
                        try {
                            arrival.await(60, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    } else {
                        au = queue.pollFirst()
                    }
                }
                if (!running || my != gen) {
                    break
                }
                if (needOpen) {
                    releaseLocal(c)
                    c = null
                    lastOutAt = now()
                    continue
                }
                val t = now()
                if (au != null) {
                    lastInputAt = t
                    if (!submit(c, au)) {
                        releaseLocal(c)
                        c = null
                        lastOutAt = now()
                        continue
                    }
                }
                val r = drain(c)
                if (r < 0) {
                    releaseLocal(c)
                    c = null
                    lastOutAt = now()
                    continue
                }
                if (r > 0) {
                    lastOutAt = t
                    if (restarts > 0) {
                        AppLog.i("DEC", "Rendering again (restarted " + restarts + " times)")
                        restarts = 0
                    }
                }
                // 看门狗：最近还在喂帧，却一帧都没出 → 硬解进了错误态 / 挂在作废的 Surface 上。
                //
                // 判据用 lastFedAt 而不是「最近有帧入队」：闸门关着等关键帧时队列里
                // 一堆 P 帧在被丢掉，那不算「在喂」——按入队时间判会把解码器翻来覆去重建，
                // 正好和「等一个新 IDR」打架。
                if (stallWatch && fed > 0 && t - lastOutAt > STALL_MS && t - lastFedAt < 400) {
                    restarts++
                    this.restarts = restarts
                    val why = "${t - lastOutAt}ms without a single frame (fed $fed, " +
                            "rendered $rendered, dropped $dropped)"
                    if (restarts <= 3 || restarts % 10 == 0L) {
                        AppLog.w("DEC", "Decoder stalled: $why - recreating it")
                    }
                    releaseLocal(c)
                    c = null
                    lastOutAt = now()
                    // 队列里攒着的多半是没有参考帧的 P 帧：清掉，让重建后的解码器
                    // 从一个新的关键帧重新起步（这也顺带把内存上界压回去）。
                    resetStream()
                    if (restarts > 5) {
                        openPauseUntil = now() + 3000
                    }
                    if (restarts >= 2) {
                        notifyStall(restarts, why)
                    }
                }
            }
        } catch (e: Throwable) {
            // 本方法跑在 "avc-decode" 线程上：未捕获异常会让**整个进程**闪退。
            // 解码出问题最多是没画面，绝不能把应用带走。
            AppLog.e("DEC", "Decode thread exited unexpectedly (everything else keeps running, the picture stops)", e)
            listener?.onError("decode thread failed: " + e.javaClass.simpleName)
        } finally {
            releaseLocal(c)
        }
    }

    /** 丢掉攒在队列里、还没喂进去的帧（重建解码器之后它们已经没有意义了）。 */
    private fun resetStream() {
        lock.withLock { queue.clear() }
        needKey = true
        noKeySkipped = 0
    }

    /** 通知界面层「解码器自己救不回来了，换 Surface」。同一轮最多喊两次，免得刷屏。 */
    private fun notifyStall(restarts: Long, why: String) {
        if (restarts > 4) {
            return
        }
        val l = listener ?: return
        try {
            l.onStall(restarts.toInt(), why)
        } catch (e: Throwable) {
            AppLog.w("DEC", "Could not report the stall: $e")
        }
    }

    /** 新解码器起来后先喂缓存的关键帧：硬解只认 IDR 起步，没有它就一直是黑的。 */
    private fun kick(c: MediaCodec) {
        var idr = wakeAu
        if (idr == null || idr.size < 5) {
            AppLog.i("DEC", "No replayable key frame at hand - waiting for the next IDR (all P-frames dropped)")
            return
        }
        if (!AvcStream.startsWithIdr(idr)) {
            // 缓存里躺着的不是「从头开始的关键帧」：宁可扔掉等新的，也不能拿它去喂。
            // 黑屏死循环就是每次重建都重放同一段这种字节。
            AppLog.w("DEC", "Cached key frame is unusable (does not start with an IDR, "
                    + AvcStream.nalTypes(idr) + "), dropped; waiting for a new one")
            wakeAu = null
            return
        }
        // 参数集可能在缓存之后才解析出来（第一块就是 SPS/PPS+IDR 时不会），这里再补一次。
        idr = AvcStream.prependParams(idr, sps, pps) ?: idr
        if (submit(c, idr)) {
            AppLog.i("DEC", "Replaying the cached key frame (" + idr.size + "B, "
                    + AvcStream.nalTypes(idr) + ") to wake up the decoder")
        }
    }

    private fun openNow(my: Int): MediaCodec? {
        val s = surface
        if (s == null || !s.isValid) {
            if (openFailLogs++ < 3) {
                AppLog.w("DEC", "Surface is invalid (null or released), not creating the decoder yet")
            }
            return null
        }
        val name = CodecPicker.pick()
        var c: MediaCodec? = null
        try {
            try {
                c = create(name)
                c.configure(buildFormat(true), s, null, 0)
            } catch (e: Throwable) {
                // 低延迟 / 实时优先级这套参数个别机型不吃（ColorOS 上见过 configure 直接抛），
                // 退回最朴素的配置再试一次 —— 能出画面比低延迟重要得多。
                AppLog.w("DEC", "configure with low-latency keys failed, falling back to the default configuration: $e")
                releaseQuiet(c)
                c = create(name)
                c.configure(buildFormat(false), s, null, 0)
            }
            c.start()
            if (my != gen) {
                // 建到一半被 stop() 换代了：这个实例已经不该存在，立刻还回去，
                // 免得「老线程的解码器」和「新线程的解码器」同时挂在一块 Surface 上。
                releaseQuiet(c)
                return null
            }
            active = c
            needOpen = false
            // 新解码器一律从关键帧起步：闸门关掉之前，P 帧不许进解码器。
            needKey = true
            noKeySkipped = 0
            ptsUs = 0
            opens++
            try {
                AppLog.i("DEC", "Decoder started for the " + opens + "th time: " + c.name
                        + (if (CodecPicker.chosenIsHardware()) " (hardware)" else " (software)")
                        + " | " + max(16, wantW) + "x" + max(16, wantH)
                        + " | key frames only, P-frames dropped at the gate")
            } catch (ignored: Throwable) {
            }
            return c
        } catch (e: Throwable) {
            if (openFailLogs++ < 3) {
                AppLog.e("DEC", "Could not create the decoder", e)
            }
            releaseQuiet(c)
            if (listener != null && openFailLogs <= 2) {
                listener.onError("cannot create the decoder: " + e.javaClass.simpleName
                        + (if (e.message == null) "" else " " + e.message))
            }
            return null
        }
    }

    /**
     * 解码器配置。
     *
     * @param tuned true 时带上「低延迟 + 实时优先级」。CarLife 是实时投屏，
     *              这两个参数能明显减少排队的帧（默认管线会攒几帧再吐），
     *              代价是个别机型不认 —— 所以外面有回退。
     */
    private fun buildFormat(tuned: Boolean): MediaFormat {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, max(16, wantW), max(16, wantH))
        val a = sps
        val b = pps
        if (a != null && b != null) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(a))
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(b))
            AppLog.i("DEC", "Attaching SPS/PPS (" + a.size + "B/" + b.size + "B)")
        }
        if (tuned) {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)    // 0 = 实时
            } catch (ignored: Throwable) {
            }
        }
        return fmt
    }

    /** @return false 表示解码器已经不可用，调用方必须重建。 */
    private fun submit(c: MediaCodec?, au: ByteArray?): Boolean {
        if (c == null || au == null) {
            return false
        }
        if (needKey) {
            if (!AvcStream.startsWithIdr(au)) {
                // 解码器刚建起来，先来的 P 帧一律不进：喂进去不会报错，
                // 只会让它从此一帧都不吐（真机上就是「黑屏且换什么都救不回来」）。
                noKeySkipped++
                return true
            }
            needKey = false
            AppLog.i("DEC", "First key frame handed to the decoder (" + au.size + "B, "
                    + AvcStream.nalTypes(au) + ", " + noKeySkipped + " frames dropped before)")
        }
        try {
            val idx = c.dequeueInputBuffer(8000)
            if (idx < 0) {
                // 拿不到输入缓冲 = 解码器在闹别扭。以前这里只丢帧不留证据，
                // 于是「一帧都不出、日志很干净」查了很久。
                dropped++
                if (tryAgainLogs++ < 3) {
                    AppLog.w("DEC", "No input buffer available, frame dropped (occurrence " + tryAgainLogs + ")")
                }
                return true
            }
            val ib = c.getInputBuffer(idx) ?: return true
            ib.clear()
            if (au.size <= ib.capacity()) {
                ib.put(au)
                c.queueInputBuffer(idx, 0, au.size, nextPts(), 0)
                fed++
                lastFedAt = now()
                return true
            }
            // 单帧超出输入缓冲：按 NAL 拆开喂（同一 AU 共用同一个 PTS）
            val pts = nextPts()
            val nals = splitNals(au)
            var n = 0
            for (nal in nals) {
                val i2 = if (n == 0) idx else c.dequeueInputBuffer(8000)
                if (i2 < 0) {
                    break
                }
                val b2 = c.getInputBuffer(i2) ?: break
                b2.clear()
                if (nal.size > b2.capacity()) {
                    break
                }
                b2.put(nal)
                c.queueInputBuffer(i2, 0, nal.size, pts, 0)
                n++
            }
            if (n == 0) {
                if (oversizeLogs++ < 3) {
                    AppLog.w("DEC", "Frame of " + au.size + "B exceeds the input buffer ("
                            + ib.capacity() + "B), dropped")
                }
                dropped++
            } else {
                fed++
                lastFedAt = now()
            }
            return true
        } catch (e: Throwable) {
            if (oversizeLogs++ < 3) {
                AppLog.e("DEC", "Feeding a frame failed (recreating the decoder)", e)
            }
            return false
        }
    }

    private fun nextPts(): Long {
        ptsUs += PTS_STEP_US
        return ptsUs
    }

    /** @return -1 = 解码器已坏；0 = 暂时没有输出；1 = 出了帧。 */
    private fun drain(c: MediaCodec?): Int {
        if (c == null) {
            return 0
        }
        var any = false
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = c.dequeueOutputBuffer(info, 0)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    val w = if (f.containsKey("width")) f.getInteger("width") else 0
                    val h = if (f.containsKey("height")) f.getInteger("height") else 0
                    AppLog.i("DEC", "Output format " + w + "x" + h
                            + (if (f.containsKey("crop-right"))
                        " crop=" + (f.getInteger("crop-right") + 1) + "x"
                                + (f.getInteger("crop-bottom") + 1) else ""))
                    if (listener != null && w > 0 && h > 0) {
                        listener.onVideoSize(w, h)
                    }
                    continue
                }
                if (idx < 0) {
                    break                       // TRY_AGAIN_LATER / BUFFERS_CHANGED
                }
                val hasBuf = info.size != 0
                // Surface 没了就把画面丢在解码器里（不交给 BufferQueue）：那块队列已经作废，
                // 往上面渲染只会报错。解码器继续跑，参考帧状态留着，回来一接就能出画。
                val render = hasBuf && !surfaceLost
                c.releaseOutputBuffer(idx, render)
                if (hasBuf) {
                    any = true
                    if (render) {
                        rendered++
                        if (!shown) {
                            shown = true
                            AppLog.i("DEC", "★ First frame rendered on screen")
                            listener?.onFirstFrame()
                        }
                    }
                }
            }
            return if (any) 1 else 0
        } catch (e: Throwable) {
            AppLog.e("DEC", "Failed to dequeue an output buffer (recreating the decoder)", e)
            return -1
        }
    }

    private fun releaseLocal(c: MediaCodec?) {
        if (c == null) {
            return
        }
        if (active === c) {
            active = null
        }
        try {
            c.stop()
        } catch (e: Throwable) {
            AppLog.w("DEC", "Decoder stop failed (most likely already in the error state): $e")
        }
        try {
            c.release()
        } catch (e: Throwable) {
            AppLog.w("DEC", "Decoder release failed: $e")
        }
    }

    companion object {
        /** 队列上限：解码跟不上时丢最旧的，宁可掉帧也不要让内存涨。 */
        private const val MAX_QUEUE = 8

        /** 解码器建不起来时的冷却时间（再收到帧才重试，不空转）。 */
        private const val RETRY_OPEN_MS = 700L

        /**
         * 卡死判据：最近 400ms 内还在喂帧，却已经 [STALL_MS] 没有任何一帧出画。
         *
         * 为什么要「最近还在喂」这个前提：画面静止时对端也是有帧的，但如果流本身停了
         * （会话断了），没输出是正常的，不该把解码器翻来覆去重建。
         */
        private const val STALL_MS = 1500L

        /** 单帧 PTS 步长（按 30fps 估；调试器不追求音画同步，只要单调递增）。 */
        private const val PTS_STEP_US = 33_333L

        /** 按名字创建；名字为空时退回系统默认选择。 */
        @Throws(IOException::class)
        private fun create(name: String?): MediaCodec {
            if (name == null || name.isEmpty()) {
                return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            return MediaCodec.createByCodecName(name)
        }

        private fun releaseQuiet(c: MediaCodec?) {
            if (c == null) {
                return
            }
            try {
                c.stop()
            } catch (ignored: Throwable) {
            }
            try {
                c.release()
            } catch (ignored: Throwable) {
            }
        }

        private fun now(): Long = System.currentTimeMillis()

        /** Annex-B → NAL 列表（每个 NAL 自带 4 字节起始码）。 */
        @JvmStatic
        fun splitNals(annexB: ByteArray): MutableList<ByteArray> {
            val out = ArrayList<ByteArray>()
            for (r in AvcStream.nals(annexB)) {
                val one = ByteArray(r[1] + 4)
                one[3] = 1
                System.arraycopy(annexB, r[0], one, 4, r[1])
                out.add(one)
            }
            return out
        }
    }
}
