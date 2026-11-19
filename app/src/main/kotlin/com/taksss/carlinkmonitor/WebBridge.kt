package com.taksss.carlinkmonitor

import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 浏览器模式的服务端：画面、声音、触摸都从这里进出。
 *
 * ## 一条 WebSocket，四样东西
 *
 * ```
 *   视频  压缩帧直传（Annex-B），页面自己解
 *   音频  PCM S16LE
 *   触摸  T <action> <x> <y>，归一化坐标
 *   遥控  CFG / VRESET / ARESET / BYE / GO
 * ```
 *
 * **为什么触摸走 WebSocket 而不是一个个 GET**：以前每条触摸是 `new Image().src`，
 * 一个事件一条 TCP 连接。滑动时一秒几十个事件，连接建立/关闭的开销比事件本身还大，
 * 而且**到达顺序没有保证** —— 现场日志里出现过「UP 比下一次 DOWN 还晚到」，
 * 对端看到的就是一次错乱的点击。WebSocket 是一条长连接，天然有序。
 *
 * **视频为什么直传而不是 WebRTC**：WebRTC 那条路要「解到纹理 → 硬件 H.264 再编
 * 一次」，现场日志里编出来只有 13fps，而解码端明明是 21fps。直传之后手机这边
 * **连解码都不用做**，页面拿到的就是对端编出来的原始访问单元。
 *
 * 页面怎么解、解不出来怎么办，全在 [BrowserPage]（那里有完整的说明）。
 * 这里只负责三件事：**按顺序把字节送出去**、**缓存最近一段完整 GOP**、
 * 以及**在页面要的时候把这段 GOP 立刻补发一遍**（`RQ`）。
 *
 * 线程：`carlinkmonitor-web-accept` 负责 accept；每个客户端一个读线程
 * （`carlinkmonitor-web-cliN`）+ 一个写线程（`carlinkmonitor-web-wriN`）。
 * 音频由解码线程调 [pushAudio]，所以**必须**经写线程排队 —— 不能让解码线程
 * 卡在一个慢客户端上。
 */
class WebBridge(
    /** HTTPS 端口（默认 5679）。页面、WSS、握手协议都在这个口上。 */
    private val port: Int,
    /** HTTP（明文）端口（默认 5678）。只做两件事：明文直服，或者 307 跳到 [port]。 */
    private val httpPort: Int,
    private val listener: Listener
) {

    interface Listener {
        /**
         * 浏览器发来的触摸。
         *
         * @param action 0=按下 1=抬起 2=移动
         * @param x      0..1 的归一化横坐标（左上角为 0）
         * @param y      0..1 的归一化纵坐标
         */
        fun onBrowserTouch(action: Int, x: Float, y: Float)

        /**
         * 双指（复合动作）。`action` 是 Android 的动作码：第二根按下是
         * `POINTER_DOWN | 1<<8`（261），抬起是 `POINTER_UP | 1<<8`（262），
         * 移动是 2。坐标都是 0..1 的归一化值。
         *
         * 默认实现只转第一根 —— 这样别的实现不用改也能编译；真正要支持双指的实现
         * （DbgActivity）会覆盖它。
         */
        fun onBrowserTouch2(action: Int, x1: Float, y1: Float, x2: Float, y2: Float) {
            onBrowserTouch(action, x1, y1)
        }

        /** 给页面的状态串（分辨率、是否在投），浏览器用来判断要不要提示「还没连上」。 */
        fun stateJson(): String


        /** 音频格式 `[采样率, 声道, 位深]`，页面据此建 AudioContext。 */
        fun audioFormat(): IntArray

        /** 当前画面的像素尺寸 `[w, h]`。页面用它算坐标映射，拿不到就回 0。 */
        fun pictureSize(): IntArray

        /**
         * 页面报来自己的尺寸（**物理像素**，页面已经乘过 devicePixelRatio）。
         *
         * @param full 这个尺寸是不是**全屏时**测的。只有全屏那一份会被采纳为
         *             「浏览器模式下车机屏幕有多大」—— 不全屏时地址栏、标签栏
         *             还占着几百像素，拿它当基准，投屏画面会比窗口小一圈。
         */
        fun onViewport(w: Int, h: Int, full: Boolean)

        /**
         * 页面要求换「投屏画面」尺寸档：`true` = 缩放分辨率，`false` = 屏幕分辨率。
         *
         * 比例对不上时页面给的就是这两个选项，**不自己算尺寸** —— 编码尺寸只有这两档
         * 是经过现场验证的（见 `EncodeSize`）；临时算一个「1920×1298」这种值过去，
         * 手机端会按自己的档位压回来，白折腾一次重连。
         */
        fun onSizeMode(scaled: Boolean)

        /**
         * 有页面切进 / 离开「图片模式」（明文 http，没有 WebCodecs）。
         *
         * `true` 时服务端要开始**本机解码 + 压 JPEG**（见 `ImagePump`）；一个页面
         * 都不要了就该停掉，别让解码器空转烧 CPU。
         */
        fun onBrowserImageMode(images: Boolean) = Unit

    }

    private var server: ServerSocket? = null

    /**
     * 明文请求**直接以明文服务**，而不是回 307 跳到 https。
     *
     * 只有 Tesla 兼容模式会打开：那类车机浏览器没有「继续前往」按钮，进不了 https。
     * 这条链路没有 WebCodecs，页面会自动改走 WebRTC。
     */
    @Volatile
    var plainServing = false

    /** 内部那个只绑回环的 TLS 监听。 */
    private var innerServer: ServerSocket? = null

    /** 内部 TLS 监听的实际端口（每次启动随机）。 */
    @Volatile
    private var tlsPort = 0

    /**
     * WebRTC 直通轨道（浏览器画面）。
     *
     * 对端的 H.264 原样打成 RTP 发出去，**不重编码** —— 帧率就是源的帧率。
     * 一个 WebBridge 只服务一条轨道：车机上就一个屏。
     */
    private var rtcStream: RtcStream? = null

    /** H.264 的 `profile-level-id`（从 SPS 的第 1~3 字节来）+ 参数集（Annex-B）。 */
    private var rtcProfile: String? = null
    private var rtcParams: ByteArray? = null

    /** 明文那条监听（[httpPort]）。 */
    private var plainServer: ServerSocket? = null

    /** HTTPS 那条监听是不是真的起来了。 */
    @Volatile
    private var secureReady = false
    private val running = AtomicBoolean(false)

    private val clients = mutableListOf<Socket>()
    private val wsClients = mutableListOf<Ws>()

    /**
     * 正在播放画面的那一路。
     *
     * 同一时刻只服务一个浏览器：压缩帧直传虽然不用重编码，但多一路就多一份
     * 完整码流、多一条发送队列和几 MB 缓冲。与其让两边互相挤，不如明确
     * 告诉后来者「已经有一个在用了」。
     */
    private var videoClient: Ws? = null

    /** 曾经有几个页面连上来过（只用于日志）。 */
    private var videoClients = 0


    /** 当前连着几个浏览器。首页/投屏页可以据此说「已连上 N 个浏览器」。 */
    fun clientCount(): Int = synchronized(clients) { clients.size }

    /** 有几路 WebSocket 真的在放声音（页面点了画面之后才开）。 */
    fun audioClients(): Int = synchronized(wsClients) { wsClients.count { it.soundOn } }

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (running.getAndSet(true)) {
            return
        }
        // **只有一条监听，就在 [DEFAULT_PORT]（TLS）。**
        //
        // V216 把明文 8088 那条整个删了：它的页面拿不到 WebCodecs，只剩 MediaSource
        // 缓冲播放 —— 现场表现是花屏加秒级延迟。留着一条「能打开但看不清」的地址，
        // 比打不开更糟：用户会以为是我们画面不行，而不是他打开错了入口。
        // 现在同一端口上给 `http://` 回 307（见 [openConnection]），地址栏少打一个 s
        // 也不会撞墙。
        val ctx = Https.context()
        if (ctx == null) {
            running.set(false)
            AppLog.w("WEB", "TLS context unavailable - browser mode stays off")
            return
        }
        val t = Thread({ acceptOn(ctx) }, "carlinkmonitor-web-tls")
        t.isDaemon = true
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        t.start()
        // 明文那一条是**独立的监听**：它不碰 TLS，进来的一定是明文 HTTP/WS。
        // 同端口方案要「读首字节再分流」，而分流之后 https 那条就得自己包 TLS ——
        // 试过 SSLEngine，真机上一半连接 `protocol error`。分开端口就没有这个矛盾。
        if (httpPort != port) {
            val r = Thread({ acceptPlain() }, "carlinkmonitor-web-plain")
            r.isDaemon = true
            r.start()
        } else {
            AppLog.w("WEB", "HTTP port equals the HTTPS port (" + port + ") - "
                    + "plain http has no separate socket")
        }
    }

    /** 明文监听的 accept 循环。这里收到的连接一律当普通 HTTP 处理。 */
    private fun acceptPlain() {
        var ss: ServerSocket? = null
        try {
            ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", httpPort))
            plainServer = ss
            AppLog.i("WEB", "Plain HTTP listening on " + httpPort + " (separate from https " + port + ")")
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot listen on " + httpPort + ": " + t.javaClass.simpleName
                    + " - plain http stays off")
            closeQuietly(ss)
            return
        }
        var n = 0
        while (running.get()) {
            var c: Socket? = null
            try {
                c = ss.accept()
            } catch (t: Throwable) {
                if (running.get()) {
                    AppLog.w("WEB", "Plain accept failed: " + t.javaClass.simpleName)
                }
                break
            }
            val sock = c ?: continue
            n++
            synchronized(clients) { clients.add(sock) }
            val th = Thread({ openPlain(sock) }, "carlinkmonitor-web-plain" + n)
            th.isDaemon = true
            th.start()
        }
        closeQuietly(ss)
    }

    /**
     * 明文端口上的一条连接：要么直接以明文服务（Tesla / 用户关掉了跳转），
     * 要么回 307 让他去 https。
     */
    private fun openPlain(raw: Socket) {
        try {
            raw.tcpNoDelay = true
            val pin = PushbackInputStream(raw.getInputStream(), 1)
            raw.soTimeout = SNIFF_TIMEOUT_MS
            // 先读一个字节再还回去：连上却不说话的连接不能一直占着一条线程
            val b0 = pin.read()
            if (b0 < 0) {
                return
            }
            pin.unread(b0)
            if (plainServing) {
                raw.soTimeout = 0
                serve(raw, pin, BufferedOutputStream(raw.getOutputStream(), 16 * 1024))
            } else {
                redirectToHttps(raw, pin, httpPort)
            }
        } catch (t: Throwable) {
            AppLog.w("WEB", "Plain connection failed: " + t.javaClass.simpleName
                    + (t.message?.let { ": " + it } ?: ""))
        } finally {
            synchronized(clients) { clients.remove(raw) }
            closeQuietly(raw)
        }
    }

    /**
     * 监听是不是真的起来了。只有起来了才值得在界面上给地址 ——
     * 提示一个连不上的地址比不提示更糟。
     */
    fun secureReady(): Boolean = secureReady

    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        closeQuietly(server)
        server = null
        closeQuietly(plainServer)
        plainServer = null
        closeQuietly(innerServer)
        innerServer = null
        secureReady = false
        synchronized(gopLock) {
            // 缓存属于**这一次连接**：留到下次启动再回放，就是拿旧 SPS 的帧
            // 配新参数集，页面第一屏必然花。
            gopFrames.clear()
            gopBytes = 0
            gopOpen = false
        }
        videoClient = null
        stopRtc()
        synchronized(wsClients) {
            for (w in wsClients) {
                w.close()
            }
            wsClients.clear()
        }
        synchronized(clients) {
            for (c in clients) {
                closeQuietly(c)
            }
            clients.clear()
        }
    }

    /**
     * 送一段 PCM（S16LE）给所有正在放声音的页面。
     *
     * 从**解码线程**调用，所以这里只做「拷进队列」，不做 IO。
     */
    fun pushAudio(pcm: ByteArray, off: Int, len: Int) {
        if (len <= 0) {
            return
        }
        // 二进制帧统一带类型头：0 = PCM，1 = 视频参数集，2 = 视频帧。
        // **补成 2 字节**是为了对齐：页面拿 `Int16Array(buf, 2)` 直接套在 PCM 上，
        // 省一次 3KB 的拷贝（Int16Array 的字节偏移必须是偶数）。
        val head = ByteArray(2)
        // **多浏览器同时看**：所有要声音的页面都发，各自缓冲各自播放。
        //
        // 以前只发给「占位」的那一路，是为了避免两个标签页放同一份 PCM
        // （差几十毫秒听起来像重放）。现在多窗口是明确需求 —— 谁开着声音谁就收，
        // 由用户自己决定开几个。
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (!w.soundOn || w.blocked) {
                continue
            }
            w.sendTyped(TYPE_AUDIO, head, pcm, off, len)
        }
    }

    /**
     * 浏览器视频直传：把手机的压缩帧**原样**交给页面，由页面用 WebCodecs 解
     * （解码器起不来才退 MSE）。
     *
     * 为什么不走 WebRTC 了：那条路要「解到纹理 → 硬件 H.264 再编一次」，
     * 编出来的帧率就是现场日志里的 `outbound-rtp fps=13`，而解码端明明是 21fps ——
     * 车机上多一次重编码纯属自找卡顿。直传之后手机这边**连解码都不用做**。
     *
     * 从 VIDEO 通道的读线程调用，只入队。
     */
    /**
     * 建一条 WebRTC 直通轨道。
     *
     * 参数集还没到就别建：`profile-level-id` 和 SPS/PPS 都是从 SPS 里来的，
     * 没有它们 native 建不出轨道。回一条 `RTN`，让页面过一会儿再要。
     */
    private fun startRtc() {
        val profile = rtcProfile
        val params = rtcParams
        if (profile == null || params == null) {
            sendAllText("RTN")
            AppLog.i("WEB", "WebRTC requested before the parameter sets arrived")
            return
        }
        synchronized(this) {
            rtcStream?.let {
                // 已经有一条了：先拆掉，页面拿到新 offer 会重建
                it.close()
                rtcStream = null
            }
        }
        val s = RtcStream(
            profile = "profile-level-id=" + profile
                    + ";packetization-mode=1;level-asymmetry-allowed=1",
            parameters = params,
            onOffer = { sdp -> sendAllText("RTO " + sdp) },
            onConnected = { updateRtcPage() },
            onLost = { why ->
                AppLog.w("WEB", "WebRTC track lost (" + why + ")")
                stopRtc()
                sendAllText("RTX")
                // **车机先拆的也要把 H.264 还回去**：页面收到 RTX 会自己降级，
                // 但如果这边还记着 `wantRtc`，它降级之后一帧都收不到（画面定住）。
                resumeCompressed()
            }
        )
        synchronized(this) { rtcStream = s }
        s.start()
        AppLog.i("WEB", "WebRTC track starting (profile " + profile + ")")
    }

    private fun stopRtc() {
        val s = synchronized(this) {
            val cur = rtcStream
            rtcStream = null
            cur
        }
        s?.close()
    }

    /**
     * WebRTC 那条不通了：把「只发 H.264」的状态还回去，并**补一段缓存 GOP**。
     *
     * 不补的话页面要干等下一个 IDR（3~15 秒）—— 现场表现就是「降级之后画面定住」。
     */
    private fun resumeCompressed() {
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        var any = false
        for (w in snapshot) {
            if (w.wantRtc) {
                w.wantRtc = false
                any = true
            }
        }
        if (!any) {
            return
        }
        synchronized(gopLock) {
            if (!gopOpen || gopFrames.isEmpty()) {
                return
            }
            val frames = gopFrames.toList()
            for (w in snapshot) {
                w.enqueueReplay(frames)
            }
        }
        AppLog.i("WEB", "Compressed frames are flowing again (replayed " + gopFrames.size + " frames)")
    }

    /**
     * 只有「页面真的在放 WebRTC」时才算有人看 H.264：
     * 全部页面都走 WebRTC 或要图片时，`pushVideo` 会记成「没人要」。
     */
    private fun updateRtcPage() {
        // 目前只有一路画面，这里不做额外统计，只保证开关状态一致
    }

    private fun sendAllText(t: String) {
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (!w.blocked) {
                w.sendText(t)
            }
        }
    }

    /** 有几路页面在要 JPEG（明文页面）。0 就该把本机解码停掉了。 */
    fun hasImageClients(): Boolean = synchronized(wsClients) { wsClients.any { it.wantImage } }

    /**
     * 把一张 JPEG 发给所有要图的页面。
     *
     * @return 有没有页面真的收下了 —— `false` 说明没人要，编码那边可以歇一下。
     */
    fun pushImage(jpeg: ByteArray, w: Int, h: Int): Boolean {
        if (jpeg.isEmpty()) {
            return false
        }
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        var taken = false
        for (w2 in snapshot) {
            if (!w2.wantImage) {
                continue
            }
            if (w2.sendImage(jpeg, w, h)) {
                taken = true
            }
        }
        return taken
    }

    fun pushVideo(au: ByteArray?, key: Boolean) {
        if (au == null || au.size < 5) {
            return
        }
        videoSeen++
        videoBytesSeen += au.size.toLong()
        if (au.size > videoMaxAu) {
            videoMaxAu = au.size
        }
        // 只拼一次：这一份既进 GOP 缓存，也直接进当前页面的发送队列。
        // 缓存**不管有没有页面都要更新**，否则刷新页面那一两秒里对端照常出帧，
        // 缓存停在半截，回放完接实时流就断在参考链中间了。
        val f = videoWsFrame(au, key)
        // WebRTC 那条轨道吃的是同一份压缩帧（原样，不重编码）
        rtcStream?.frame(au, key, System.nanoTime() / 1000)
        synchronized(gopLock) {
            if (key) {
                // 每个 IDR 都重新开始一段：gopFrames[0] 永远是关键帧
                gopFrames.clear()
                gopBytes = 0
                gopOpen = true
            }
            if (gopOpen) {
                gopFrames.addLast(f)
                gopBytes += f.size.toLong()
                if (gopFrames.size > MAX_GOP_FRAMES || gopBytes > MAX_GOP_BYTES) {
                    gopFrames.clear()
                    gopBytes = 0
                    gopOpen = false
                }
            }
            // **同一个 AU 发给所有页面**：每个 Ws 有自己的队列、自己的字节预算、
            // 自己的「只等关键帧」闸门，互不影响。慢的那个只会丢自己的帧。
            val snapshot = synchronized(wsClients) { wsClients.toList() }
            var sent = 0
            for (w in snapshot) {
                if (w.blocked || w.wantImage || w.wantRtc) {
                    // 要图的解不了 H.264、走 WebRTC 的自己有轨道：发过去只是白占带宽
                    continue
                }
                w.sendVideoFrame(f, key)
                sent++
            }
            if (sent == 0) {
                // 没有页面在占位：帧到了也没人收。这个数一直涨就说明「画面没人要」，
                // 而不是「送出去了但页面解不开」—— 两者排查方向完全不同。
                videoNoClient++
                return
            }
            videoSent++
            if (key) {
                videoKey++
            }
        }
    }

    /**
     * 视频直传的三个计数：`[收到的 AU, 真送出去的, 没人在收的, 视频队列丢的, 关键帧]`。
     *
     * 出画面问题时分不清「没送出去」和「送出去解不开」—— 这五个数能一次分清。
     */
    fun videoStats(): LongArray =
        longArrayOf(videoSeen, videoSent, videoNoClient, droppedVideo, videoKey, videoCfgSent,
                videoMaxAu.toLong(), videoBytesSeen)

    /**
     * 让页面把音频环形缓冲清掉，从下一个数据块重新锁相。
     *
     * **换采样率时必须做**：对端在切换前后会停发一秒多（日志里 tap 空了 1.5 秒），
     * 页面那边的环形缓冲会先欠载、再被后来的突发灌一下 —— 于是声音要「卡几秒」才
     * 回到正常。与其让它带着半截旧数据慢慢追，不如直接清干净从 80ms 水位重新起。
     *
     * 只在真的换了格式、或者 tap 断了很久时调；正常播放时调它会「咔」一下。
     */
    fun resetPageAudio(why: String) {
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        var n = 0
        for (w in snapshot) {
            if (!w.soundOn || w.blocked) {
                continue
            }
            w.sendText("ARESET")
            n++
        }
        if (n > 0) {
            AppLog.i("WEB", "Asked " + n + " page(s) to reset their audio buffer (" + why + ")")
        }
    }

    /**
     * 视频参数集（SPS/PPS）+ 画面尺寸。页面拿它配 WebCodecs / 建 fMP4 的 init segment。
     *
     * 每张关键帧都补发一份（页面按字节去重）；新页面连上来时也会补发一份（见 `H2`）。
     */
    fun pushVideoConfig(w: Int, h: Int, sps: ByteArray?, pps: ByteArray?) {
        val b = WebFrames.videoConfig(w, h, sps, pps) ?: return
        val old = videoConfig
        if (old == null || !old.contentEquals(b)) {
            // 参数集真变了（换分辨率 / 重新握手）：缓存里那些帧是用旧 SPS 编的，
            // 一次都不能回放。每张 IDR 都补发的同一份参数集不会走到这里。
            synchronized(gopLock) {
                gopFrames.clear()
                gopBytes = 0
                gopOpen = false
            }
        }
        videoConfig = b
        videoCfgSent++
        // WebRTC 直通要用「profile-level-id + SPS/PPS（Annex-B）」这一对。
        // 网页那边的 `profile-level-id` 就是 SPS 的第 1~3 字节写成十六进制。
        if (sps != null && sps.size >= 4 && pps != null && pps.isNotEmpty()) {
            rtcProfile = "%02x%02x%02x".format(
                sps[1].toInt() and 0xff, sps[2].toInt() and 0xff, sps[3].toInt() and 0xff
            )
            rtcParams = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
        }
        // 参数集变了每个页面都得知道（各自重建解码器）；页面侧对相同字节是幂等的
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (w.blocked) {
                continue
            }
            w.sendBinary(b, 0, b.size)
        }
    }

    /**
     * 给所有页面广播一条控制指令（`BYE` / `GO` / `QUIT`）。
     *
     * 手机端（也就是车机自己那块屏）上的「断开 / 重连 / 退出」按钮走这里 ——
     * 页面上的同名按钮已经删掉了：车机浏览器的触摸事件全被我们吃掉送去了手机，
     * 压在自己画面角上的按钮既难点中、又容易被当成一次误触。
     */
    fun broadcast(cmd: String) {
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            w.sendText(cmd)
        }
        AppLog.i("WEB", "Sent \"" + cmd + "\" to " + snapshot.size + " browser page(s)")
    }

    // ------------------------------------------------------------------ accept

    /**
     * 对外只有一条监听（默认 [DEFAULT_PORT]），但它同时服务两种开头：
     * TLS 的 ClientHello，以及浏览器把 `http://` 打过来时那串明文的 `GET / HTTP/1.1`。
     *
     * ## 为什么不是「自己实现 TLS」
     *
     * 试过两条都走不通的路：
     *
     * 1. 直接把监听建成 SSLServerSocket —— 它 accept 回来的 socket 已经是 TLS，
     *    `getInputStream()` 给的是**解密后的明文**，永远分不清客户端用的是哪种协议。
     * 2. 普通 ServerSocket + `SSLSocketFactory.createSocket(Socket, InputStream, boolean)`
     *    —— 读过的首字节能还回去，但要 API 33，而且现场（Android 17 / Conscrypt）
     *    握手直接失败，浏览器只有 `ERR_CONNECTION_RESET`。
     * 3. 普通 ServerSocket + 自己用 SSLEngine 驱动握手 —— 握手能成，但同一批连接里
     *    一半报 `protocol error`，页面始终连不上。
     *
     * **TLS 这种事不该手写。** 所以现在的分工是：
     *
     * ```
     *   0.0.0.0:5678  普通 ServerSocket  ← 只看首字节，不碰 TLS
     *      ├─ 0x16 → 原样转给 127.0.0.1:<内部端口>（平台自己的 SSLServerSocket）
     *      └─ 其它 → 回 307 跳到 https://<同一地址>:5678
     *   127.0.0.1:<随机的内部端口>  SSLServerSocket  ← 握手、加解密全交给平台
     * ```
     *
     * 转发只是搬字节（一条连接两个方向各一个线程），但它让 https 回到了
     * V215 那条久经验证的路径上：SSLServerSocket。
     */
    private fun acceptOn(ctx: javax.net.ssl.SSLContext) {
        var outer: ServerSocket? = null
        try {
            // ① 内部：平台自己的 TLS 监听，只绑回环，外面连不到
            val inner = ctx.serverSocketFactory.createServerSocket(
                0, 50, InetAddress.getByName("127.0.0.1")
            )
            innerServer = inner
            tlsPort = inner.localPort
            val it = Thread({ acceptTls(inner) }, "carlinkmonitor-web-tls")
            it.isDaemon = true
            it.start()

            // ② 外部：普通 ServerSocket，只做分流
            outer = ServerSocket()
            outer.reuseAddress = true
            outer.bind(InetSocketAddress("0.0.0.0", port))
            server = outer
            secureReady = true
            AppLog.i("WEB", "Browser mode listening on " + port
                    + " (HTTPS terminated on 127.0.0.1:" + tlsPort + ")")
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot listen on " + port + ": " + t.javaClass.simpleName
                    + " - browser mode stays off")
            running.set(false)
            closeQuietly(outer)
            closeQuietly(innerServer)
            return
        }
        var n = 0
        while (running.get()) {
            var c: Socket? = null
            try {
                c = outer.accept()
            } catch (t: Throwable) {
                // 关闭 ServerSocket 会让 accept 抛异常，这是正常的退出路径
                if (running.get()) {
                    AppLog.w("WEB", "accept failed: " + t.javaClass.simpleName)
                }
                break
            }
            val sock = c ?: continue
            n++
            synchronized(clients) { clients.add(sock) }
            // **嗅探放到连接线程里**：在 accept 线程读首字节，一个半开连接就能
            // 把后面所有浏览器挡在门外。
            val t = Thread({ openConnection(sock) }, "carlinkmonitor-web-cli" + n)
            t.isDaemon = true
            t.start()
        }
        closeQuietly(outer)
    }

    /** 内部 TLS 监听的 accept 循环。这里拿到的 socket 已经是解密后的流。 */
    private fun acceptTls(ss: ServerSocket) {
        while (running.get()) {
            var c: Socket? = null
            try {
                c = ss.accept()
            } catch (t: Throwable) {
                if (running.get()) {
                    AppLog.w("WEB", "TLS accept failed: " + t.javaClass.simpleName)
                }
                break
            }
            val sock = c ?: continue
            val t = Thread({
                try {
                    sock.tcpNoDelay = true
                    serve(sock, sock.getInputStream(),
                            BufferedOutputStream(sock.getOutputStream(), 16 * 1024))
                } catch (t: Throwable) {
                    // 页面关掉 / TLS 握手失败：这条连接到此为止
                    val ignored = t
                    closeQuietly(sock)
                }
            }, "carlinkmonitor-web-page")
            t.isDaemon = true
            t.start()
        }
        closeQuietly(ss)
    }

    /**
     * 一条新连接：看首字节决定「转发给内部 TLS」还是「回 307」。
     *
     * 转发而不是自己解密，是为了让 TLS 落在平台实现上（见 [acceptOn] 的说明）。
     * 首字节已经在嗅探时读掉了，所以先把它写给内部连接，之后两个方向都是纯字节搬运。
     */
    private fun openConnection(raw: Socket) {
        try {
            raw.tcpNoDelay = true
            val pin = PushbackInputStream(raw.getInputStream(), 1)
            // 连上却不发字节（端口扫描、浏览器的预连接）不能一直占着一条线程
            raw.soTimeout = SNIFF_TIMEOUT_MS
            val b0 = pin.read()
            if (b0 < 0) {
                return
            }
            if (b0 != 0x16) {
                pin.unread(b0)
                // 这是 **https 端口**：明文一律请走 [httpPort]。
                // 以前这里还会「Tesla 兼容就直接明文服务」，现在明文有自己的监听，
                // 两个口各说各的语言，不再需要在 TLS 监听上做这件事。
                redirectToHttps(raw, pin, port)
                return
            }
            raw.soTimeout = 0
            forwardTls(pin, raw, b0.toByte())
        } catch (t: Throwable) {
            // 半截握手、对端关页面、切 WiFi、嗅探超时都会走到这里。**必须记下来** ——
            // 曾经写成 `val ignored = t`，现场只有一句 ERR_CONNECTION_RESET，什么都查不到。
            AppLog.w("WEB", "Connection setup failed: " + t.javaClass.simpleName
                    + (t.message?.let { ": " + it } ?: ""))
        } finally {
            synchronized(clients) { clients.remove(raw) }
            closeQuietly(raw)
        }
    }

    /**
     * 把一条已经开头的 TLS 连接转给内部的 SSLServerSocket。
     *
     * 两个方向各一个线程；任一侧 EOF / 出错就把两端一起关掉，另一个线程的
     * `read` 会立刻抛异常退出，不会留下悬挂线程。
     */
    private fun forwardTls(clientIn: InputStream, client: Socket, firstByte: Byte) {
        val inner = Socket()
        try {
            inner.tcpNoDelay = true
            inner.connect(InetSocketAddress("127.0.0.1", tlsPort), CONNECT_TIMEOUT_MS)
            inner.tcpNoDelay = true
            inner.getOutputStream().write(firstByte.toInt() and 0xff)
            inner.getOutputStream().flush()
            val up = Thread(
                { relay(clientIn, inner.getOutputStream(), inner, client) },
                "carlinkmonitor-web-up"
            )
            val down = Thread(
                { relay(inner.getInputStream(), client.getOutputStream(), inner, client) },
                "carlinkmonitor-web-down"
            )
            up.isDaemon = true
            down.isDaemon = true
            up.start()
            down.start()
            up.join()
            down.join()
        } catch (t: Throwable) {
            closeQuietly(inner)
            throw t
        }
    }

    private fun relay(src: InputStream, dst: OutputStream, inner: Socket, client: Socket) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = src.read(buf)
                if (n < 0) {
                    break
                }
                if (n > 0) {
                    dst.write(buf, 0, n)
                    dst.flush()
                }
            }
        } catch (t: Throwable) {
            // 任何一侧关闭都会让 read/write 抛异常，这就是退出条件
            val ignored = t
        } finally {
            closeQuietly(inner)
            closeQuietly(client)
        }
    }

    /**
     * 明文 `http://` 请求：回 307 指向同一个端口的 https。
     *
     * 用 307 而不是 301/302：307 明确要求客户端**保持原方法和 body** 重新请求，
     * 浏览器对 GET 的处理三种都一样，但 301 会被永久缓存 —— 换端口 / 换证书之后
     * 用户再打开这个旧地址就再也回不到正确的地方。
     */
    private fun redirectToHttps(raw: Socket, input: InputStream, fromPort: Int) {
        raw.soTimeout = SNIFF_TIMEOUT_MS
        val head = readHead(input)
        val path = if (head == null) "/" else targetOf(head)
        val hostHeader = if (head == null) null else headerOf(head, "Host")
        val hostOnly = when {
            hostHeader == null -> null
            hostHeader.startsWith("[") -> hostHeader.substringBefore(']') + "]"
            else -> hostHeader.substringBefore(':')
        }
        val host = hostOnly?.takeIf { it.isNotBlank() } ?: hostOf(raw)
        val loc = "https://" + host + ":" + port + (if (path.startsWith("/")) path else "/" + path)
        val body = "请改用 " + loc + " 打开本页。"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 307 Temporary Redirect\r\n" +
                "Location: " + loc + "\r\n" +
                "Content-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: " + bytes.size + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
        try {
            val out = raw.getOutputStream()
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        } catch (t: Throwable) {
            // 对端已经走了，不需要补救
            val ignored = t
        }
        AppLog.i("WEB", "Plain HTTP on " + fromPort + " redirected to " + loc)
        closeQuietly(raw)
    }

    private fun hostOf(sock: Socket): String {
        val a = sock.inetAddress
        return if (a != null && a.hostAddress != null) a.hostAddress else "127.0.0.1"
    }

    // --------------------------------------------------------------- 每个连接

    private fun serve(sock: Socket, input: InputStream, out: OutputStream) {
        var ws: Ws? = null
        try {
            val head = readHead(input) ?: return
            val path = targetOf(head)
            val query = queryOf(path)
            val bare = path.substringBefore('?')
            when {
                bare == "/ws" && head.contains("Upgrade: websocket", true) -> {
                    val key = headerOf(head, "Sec-WebSocket-Key") ?: return
                    if (!handshake(input, out, key)) {
                        return
                    }
                    val w = Ws(sock, input, out)
                    ws = w
                    synchronized(wsClients) { wsClients.add(w) }
                    w.run()
                }
                bare.startsWith("/touch") -> {
                    handleTouch(query)
                    writeSimple(out, "text/plain; charset=utf-8", "ok")
                }
                bare == "/state" -> writeSimple(out, "application/json", listener.stateJson())
                bare == "/" || bare == "/index.html" ->
                    writeSimple(out, "text/html; charset=utf-8", PAGE)
                else -> writeSimple(out, "text/plain; charset=utf-8", "not found")
            }
        } catch (t: Throwable) {
            // 浏览器中途关页面、切 WiFi 都会走到这里，属于正常情况
            val ignored = t
        } finally {
            ws?.close()
            if (ws != null) {
                val wasImage = ws.wantImage
                synchronized(wsClients) { wsClients.remove(ws) }
                if (videoClient === ws) {
                    videoClient = null
                    AppLog.i("WEB", "The browser that was playing disconnected")
                }
                // 最后一路要图的页面走了：通知界面把本机解码 + 压图停掉，
                // 别让解码器空转烧 CPU
                if (wasImage) {
                    listener.onBrowserImageMode(hasImageClients())
                }
            }
            // clients 列表只记外部（分流层）的连接，见 openConnection
            closeQuietly(sock)
        }
    }

    /** 读请求头（到空行为止）。触摸走 WS 的文本帧，所以这里不解析 body。 */
    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder(256)
        var guard = 0
        // 一次读一个字节足够：请求头只有几百字节，而且这里不需要极致的吞吐
        while (true) {
            val b = input.read()
            if (b < 0) {
                return null
            }
            sb.append(b.toChar())
            guard++
            if (guard > 8192) {
                return null
            }
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) {
                break
            }
        }
        return sb.toString()
    }

    private fun targetOf(head: String): String {
        val first = head.lineSequence().firstOrNull() ?: return "/"
        val parts = first.split(' ')
        return if (parts.size < 2) "/" else parts[1]
    }

    private fun queryOf(target: String): String {
        val q = target.indexOf('?')
        return if (q < 0) "" else target.substring(q + 1)
    }

    private fun headerOf(head: String, name: String): String? {
        for (line in head.lineSequence()) {
            val i = line.indexOf(':')
            if (i > 0 && line.substring(0, i).trim().equals(name, true)) {
                return line.substring(i + 1).trim()
            }
        }
        return null
    }

    /** WebSocket 握手：`Sec-WebSocket-Accept = base64(sha1(key + GUID))`。 */
    private fun handshake(input: InputStream, out: OutputStream, key: String): Boolean {
        val accept = try {
            val md = MessageDigest.getInstance("SHA-1")
            val digest = md.digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
            android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot compute the WebSocket accept key: " + t.javaClass.simpleName)
            return false
        }
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
        return try {
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.flush()
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun handleTouch(query: String) {
        val a = param(query, "a")?.toIntOrNull() ?: 1
        val x = param(query, "x")?.toFloatOrNull() ?: return
        val y = param(query, "y")?.toFloatOrNull() ?: return
        if (x.isNaN() || y.isNaN()) {
            return
        }
        listener.onBrowserTouch(a, x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    private fun param(query: String, name: String): String? {
        for (kv in query.split('&')) {
            val i = kv.indexOf('=')
            if (i > 0 && kv.substring(0, i) == name) {
                return kv.substring(i + 1)
            }
        }
        return null
    }

    private fun writeSimple(out: OutputStream, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: " + type +
                "\r\nContent-Length: " + bytes.size +
                "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun closeQuietly(c: java.io.Closeable?) {
        if (c == null) {
            return
        }
        try {
            c.close()
        } catch (ignored: Throwable) {
            // 关闭失败没有补救手段，也不影响后续（socket 会被系统回收）
        }
    }

    // ------------------------------------------------------------------- WS

    /**
     * 一条 WebSocket 连接。
     *
     * 读线程解析帧并分发（触摸 / 信令 / 控制），写线程从队列往 socket 写。
     * 两条队列分开：控制帧（触摸、answer）**一帧都不能丢**，音频帧可以丢旧的 ——
     * 音频丢几帧只是「咔」一下，触摸丢一帧就是「点了没反应」。
     */
    private inner class Ws(
        private val sock: Socket,
        private val input: InputStream,
        private val out: OutputStream
    ) {
        private val qLock = Object()
        private val ctrl = ArrayDeque<ByteArray>()
        private val audio = ArrayDeque<ByteArray>()
        /** 握手时补发的缓存 GOP。独立队列：不能进 audio（那条有 12 帧的 backlog 上限）。 */
        private val replay = ArrayDeque<ByteArray>()
        private val video = ArrayDeque<ByteArray>()

        /** 视频队列里压着的字节数（比帧数更能反映「这条链路还跟得上吗」）。 */
        private var videoBytes = 0

        /**
         * 刚从队列里丢过东西：接下来的 P 帧一个都不能发。
         *
         * 视频帧和音频不一样 —— 丢一张 P 图，后面的每一张都少了参考，页面那边
         * 解出来就是花屏，一直到下一个 IDR。所以「过载」只能整段丢、等关键帧重来。
         */
        private var videoKeyOnly = false

        @Volatile
        var soundOn = false

        /**
         * 这一路要不要 JPEG 图片（明文页面）。
         *
         * 一旦为真，H.264 帧与参数集都不再发给它 —— 那种浏览器解不了，
         * 发过去只是白占带宽。
         */
        @Volatile
        var wantImage = false

        /** 这一路页面已经切到 WebRTC：不再给它发 H.264（它自己有轨道）。 */
        @Volatile
        var wantRtc = false

        /** 图片队列：最多一条在路上（新的那张没 ACK 之前不再塞）。 */
        private val images = ArrayDeque<ByteArray>()

        /** 已发出、还没收到 ACK 的图片数。**这是图片链路唯一的节流依据。** */
        private var imgInflight = 0

        /** 发出去的图片序号（页面 ACK 时原样带回来）。 */
        private var imgSeq = 0

        /** 因为「上一张还没 ACK」被丢掉的图片数（诊断用）。 */
        private var imgDropped = 0L

        @Volatile
        var blocked = false

        /** 这一路还活不活。刷新页面时旧连接常常已经 close，但还没从 videoClient 摘掉。 */
        fun isAlive(): Boolean = alive && !sock.isClosed

        @Volatile
        private var alive = true

        fun run() {
            val w = Thread({ writeLoop() }, "carlinkmonitor-web-wri")
            w.isDaemon = true
            w.start()
            readLoop()
        }

        fun close() {
            alive = false
            synchronized(qLock) {
                ctrl.clear()
                audio.clear()
                replay.clear()
                video.clear()
                images.clear()
                videoBytes = 0
                qLock.notifyAll()
            }
            closeQuietly(sock)
        }

        fun sendText(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            enqueue(ctrl, frameOf(OP_TEXT, b, 0, b.size))
        }

        fun sendBinary(b: ByteArray, off: Int, len: Int) {
            enqueue(audio, frameOf(OP_BIN, b, off, len))
        }

        /**
         * 握手时补发的参数集：走 `ctrl` 而不是 `audio`。
         *
         * `audio` 有 12 帧的 backlog 上限、写循环里还排在音频后面 —— 参数集明明是
         * 解码器的前提，却要等最多十几帧 PCM 才到。首帧本来就该和 config 同一批到，
         * 这几百毫秒在「刷新后多久出画」上是白白多出来的（173 章）。
         */
        fun sendBinaryFirst(b: ByteArray, off: Int, len: Int) {
            enqueue(ctrl, frameOf(OP_BIN, b, off, len))
        }

        /** 带类型字节的二进制帧（音频走这条，类型=0）。 */
        fun sendTyped(type: Byte, head: ByteArray, b: ByteArray, off: Int, len: Int) {
            head[0] = type
            val buf = ByteArray(head.size + len)
            System.arraycopy(head, 0, buf, 0, head.size)
            System.arraycopy(b, off, buf, head.size, len)
            enqueue(audio, frameOf(OP_BIN, buf, 0, buf.size))
        }

        /**
         * 推一帧压缩视频。经过 WS 队列，但**有字节预算**：
         *
         * 链路跟不上时宁可整段丢掉、等下一个关键帧，也不能一张张挤 ——
         * 挤的结果是延迟越堆越长，最后花屏 + 声画不同步。
         */
        fun sendVideoFrame(f: ByteArray, key: Boolean) {
            if (videoKeyOnly && !key) {
                droppedVideo++
                return
            }
            // f 是 pushVideo 里拼好的完整 WS 帧，发送与 GOP 缓存共用同一份字节。
            // 以前这里自己拼一遍、缓存再拼一遍，一张 1080p 大帧要多拷两三百 KB；
            // 画面动得快时这类拷贝是唯一会让我们读得比对方发得慢的东西
            // （读慢了对方就会自己丢帧，而它丢一帧 = 我们这边花到下一个 IDR）。
            synchronized(qLock) {
                if (!alive) {
                    return
                }
                if (videoBytes + f.size > MAX_VIDEO_BYTES || video.size > MAX_VIDEO_FRAMES) {
                    // 整段丢：让页面清掉缓冲，从下一个关键帧重新起步
                    droppedVideo += video.size + 1L
                    video.clear()
                    videoBytes = 0
                    videoKeyOnly = true
                    sendTextLocked("VRESET")
                    if (!key) {
                        qLock.notifyAll()
                        return
                    }
                }
                videoKeyOnly = false
                video.addLast(f)
                videoBytes += f.size
                qLock.notifyAll()
            }
        }

        /**
         * 推一张 JPEG 给这一路页面。
         *
         * **窗口 = 2**：最多两张没被 ACK 的图片在路上。图片是「最新一张才有意义」
         * 的东西，堆多了只会让延迟一路涨（而且车机内存也扛不住）。
         * 页面每显示（或解码失败）一张就回一条 `A <seq>`，这里凭 ACK 放行下一张。
         *
         * 返回 false 表示「这一路不要图」或者「窗口满了」，调用方据此决定还编不编。
         */
        fun sendImage(jpeg: ByteArray, w: Int, h: Int): Boolean {
            if (!wantImage || blocked || !alive) {
                return false
            }
            synchronized(qLock) {
                if (!alive) {
                    return false
                }
                if (imgInflight >= IMAGE_WINDOW) {
                    imgDropped++
                    return false
                }
                imgSeq++
                imgInflight++
                val head = ByteArray(IMAGE_HEAD)
                head[0] = TYPE_IMAGE
                head[1] = (imgSeq ushr 24).toByte()
                head[2] = (imgSeq ushr 16).toByte()
                head[3] = (imgSeq ushr 8).toByte()
                head[4] = imgSeq.toByte()
                head[5] = (w ushr 8).toByte()
                head[6] = w.toByte()
                head[7] = (h ushr 8).toByte()
                head[8] = h.toByte()
                val frame = ByteArray(IMAGE_HEAD + jpeg.size)
                System.arraycopy(head, 0, frame, 0, IMAGE_HEAD)
                System.arraycopy(jpeg, 0, frame, IMAGE_HEAD, jpeg.size)
                images.addLast(frameOf(OP_BIN, frame, 0, frame.size))
                qLock.notifyAll()
                return true
            }
        }

        /** 页面确认显示了一张图片：还给窗口一个名额。 */
        private fun ackImage(seq: Int) {
            synchronized(qLock) {
                // 乱序 / 重复 / 过期的 ACK 都不能多放行 —— 只认「发出去过的最近两张」。
                if (seq <= 0 || seq > imgSeq) {
                    return
                }
                if (imgInflight > 0) {
                    imgInflight--
                }
                qLock.notifyAll()
            }
        }

        /** 页面改成图片模式：把还在排队的 H.264 全丢掉，别让它占着窗口。 */
        private fun switchToImages() {
            synchronized(qLock) {
                video.clear()
                videoBytes = 0
                replay.clear()
                videoKeyOnly = true
            }
            wantImage = true
        }

        /** 在持有 [qLock] 时入一条控制帧（`sendText` 会自己再加锁，这里不能重入）。 */
        private fun sendTextLocked(t: String) {
            val b = t.toByteArray(Charsets.UTF_8)
            ctrl.addLast(frameOf(OP_TEXT, b, 0, b.size))
        }

        /**
         * 握手时**一次性**把缓存 GOP 压进队列。调用方必须持有 `gopLock`：
         * `pushVideo` 是在同一把锁里「缓存 + 入队」的，这样才不会出现
         * 「实时帧插到回放前面」或「同一帧既回放又实时发」的竞态。
         */
        fun enqueueReplay(frames: List<ByteArray>) {
            synchronized(qLock) {
                if (!alive) {
                    return
                }
                for (f in frames) {
                    replay.addLast(f)
                }
                // **回放本身就是一条完整的参考链**（首帧是 IDR，后面是它带的 P 图），
                // 所以「只等关键帧」的闸门在这里就要放开。否则页面刚靠回放起步，
                // 实时流的 P 图又被丢掉，它只能干等到对端下一个 IDR（1~4 秒）。
                videoKeyOnly = false
                qLock.notifyAll()
            }
        }

        private fun enqueue(q: ArrayDeque<ByteArray>, f: ByteArray) {
            synchronized(qLock) {
                if (!alive) {
                    return
                }
                q.addLast(f)
                // 音频最多排 12 帧（每帧约 23ms，合 0.3 秒）：再多就说明这条链路
                // 跟不上实时，留着只会让声音越来越晚
                if (q === audio && audio.size > MAX_AUDIO_BACKLOG) {
                    audio.removeFirst()
                    droppedAudio++
                }
                qLock.notifyAll()
            }
        }

        private fun writeLoop() {
            try {
                while (alive) {
                    val f: ByteArray?
                    synchronized(qLock) {
                        if (ctrl.isEmpty() && images.isEmpty() && audio.isEmpty()
                                && replay.isEmpty() && video.isEmpty()) {
                            qLock.wait(500)
                        }
                        f = when {
                            ctrl.isNotEmpty() -> ctrl.removeFirst()
                            // 图片排在音频前面：图片客户端**没有别的画面来源**，
                            // 让它躲在几帧 PCM 后面，画面就会一顿一顿
                            images.isNotEmpty() -> images.removeFirst()
                            // JPEG 排在音频之后、视频之前：它是低帧率的兼容画面，
                            // 但一旦有新的就该顶掉旧的那张
                            // 参数集（config）走 audio 队列，必须比回放的 GOP 先到；
                            // 音频排在视频前面：一帧音频只有 3KB，让它插在 30KB 的
                            // 视频帧后面等，声音就会一顿一顿
                            audio.isNotEmpty() -> audio.removeFirst()
                            // 回放的整段 GOP 必须排在实时帧之前，否则参考链接不上
                            replay.isNotEmpty() -> replay.removeFirst()
                            video.isNotEmpty() -> {
                                val v = video.removeFirst()
                                videoBytes -= v.size
                                v
                            }
                            else -> null
                        }
                    }
                    val bytes = f ?: continue
                    out.write(bytes)
                    // **每帧都 flush**。曾经写成「队列空了才 flush」，想让小包攒一批再发，
                    // 结果音频一直有货、队列永远不空 —— 数据在缓冲区里堆着，等它终于
                    // flush 出去时是一大坨突发，页面那边就是「一阵一阵」的卡顿。
                    // 音频帧本来就 20ms 一个，一帧一包才是对的。
                    out.flush()
                }
            } catch (t: Throwable) {
                // 对端断开、切 WiFi：让读线程也退出
                alive = false
                closeQuietly(sock)
            }
        }

        private fun readLoop() {
            while (alive && running.get()) {
                val f = readFrame() ?: break
                when (f.first) {
                    OP_CLOSE -> break
                    OP_PING -> enqueue(ctrl, frameOf(OP_PONG, f.second, 0, f.second.size))
                    OP_TEXT -> onText(String(f.second, Charsets.UTF_8))
                    else -> Unit
                }
            }
            close()
        }

        private fun onText(s: String) {
            if (s.isEmpty()) {
                return
            }
            when {
                // 触摸：`T <action> <x> <y>`。空格分隔而不是 JSON —— 一秒几十条，
                // 少一层解析就少一点抖动
                s.startsWith("T ") -> {
                    val p = s.split(' ')
                    if (p.size < 4) {
                        return
                    }
                    val a = p[1].toIntOrNull() ?: return
                    val x = p[2].toFloatOrNull() ?: return
                    val y = p[3].toFloatOrNull() ?: return
                    if (x.isNaN() || y.isNaN()) {
                        return
                    }
                    listener.onBrowserTouch(a, x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
                }
                // 双指：`T2 <action> <x1> <y1> <x2> <y2>`（坐标都是 0..1）。
                // 单指仍然走 `T`，两者用同一套复合动作通道，动作码决定状态机。
                s.startsWith("T2 ") -> {
                    val p = s.split(' ')
                    if (p.size < 6) {
                        return
                    }
                    val a = p[1].toIntOrNull() ?: return
                    val x1 = p[2].toFloatOrNull() ?: return
                    val y1 = p[3].toFloatOrNull() ?: return
                    val x2 = p[4].toFloatOrNull() ?: return
                    val y2 = p[5].toFloatOrNull() ?: return
                    if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
                        return
                    }
                    listener.onBrowserTouch2(a,
                            x1.coerceIn(0f, 1f), y1.coerceIn(0f, 1f),
                            x2.coerceIn(0f, 1f), y2.coerceIn(0f, 1f))
                }
                // 页面要 WebRTC：`RTS`。
                // 服务端回 `RTO <sdp>`（offer），页面回 `RTA <sdp>`（answer）；
                // 页面把第一帧画出来之后回 `RTR`（ready），服务端拿它判断「这条通了」。
                s == "RTS" -> {
                    // 这一路改成 WebRTC：H.264 不再发给它（它自己有轨道）
                    wantRtc = true
                    startRtc()
                }
                s.startsWith("RTA ") -> {
                    rtcStream?.answer(s.substring(4))
                }
                s == "RTR" -> {
                    AppLog.i("WEB", "The page is showing the WebRTC stream")
                    updateRtcPage()
                }
                // 页面放弃这条轨道（首帧超时 / 解码器起不来）：**把 H.264 还给它**
                s == "RTF" -> {
                    AppLog.w("WEB", "The page gave up on WebRTC, back to the compressed path")
                    stopRtc()
                    resumeCompressed()
                }
                // 明文页面要图片：`IMG`。此后只给它 JPEG，H.264 一路都不发。
                s == "IMG" -> {
                    if (!wantImage) {
                        switchToImages()
                        listener.onBrowserImageMode(hasImageClients())
                        AppLog.i("WEB", "A page switched to JPEG images (no WebCodecs)")
                    }
                }
                // 图片显示完成（或解码失败）：`A <seq>`
                s.startsWith("A ") -> {
                    val seq = s.substring(2).trim().toIntOrNull()
                    if (seq != null) {
                        ackImage(seq)
                    }
                }
                // 页面第一次点画面（AudioContext 只能在用户手势里启动）
                s == "S" -> {
                    soundOn = true
                    AppLog.i("WEB", "Page started audio playback ("
                            + listener.audioFormat().joinToString("/") + ")")
                }
                s == "S0" -> {
                    soundOn = false
                }
                // **不能再有「让页面重载一次」那条分支。**
                //
                // 0.3.1 把 WebRTC 请回来时，恢复的是**后面**那个分支，却把 V216 留下的
                // 「老页面在问 WebRTC，回 GO 让它重载」留在了前面 —— `when` 只取第一个
                // 命中的，于是每个 `RTC <offer>` 都得到 `GO`：页面重载、重新发 offer、
                // 又拿到 `GO`……现场就是"画面一直在闪"。
                // 老页面的 MJPEG 请求：直接让它重载（那条管线早就没有了）
                s == "MJ" -> {
                    AppLog.w("WEB", "A page is still asking for MJPEG; asking it to reload")
                    sendText("GO")
                }
                // 页面自检：`P ready=1 ap=.. stall=.. seek=.. quota=.. reset=.. q=.. vw=.. t=.. buf=a-b/n`
                //
                // 画面出问题时最难分辨的是「数据没送出去」「送出去了页面没解」
                // 「解了但播放器在停」——这几个数一次分开。
                //
                // **前缀是 `P` 不是 `T`**：`T ` 是触摸协议，撞上去会被当成坐标解析，
                // 解析失败静默 return —— 之前那两轮日志就是这么白丢的。
                s.startsWith("P ") -> {
                    if (pageStatLogs++ < 400) {
                        AppLog.i("WEB", "Page video: " + s.substring(2))
                    }
                }
                // 页面解码器为什么被放弃 / 重建。以前只 console.log，车机日志里一个字都
                // 看不到，现场只能靠 P 行的 wcr 猜。前缀 `W ` 不与触摸 `T ` 撞。
                s.startsWith("W ") -> {
                    AppLog.w("WEB", "Page video decoder: " + s.substring(2).take(80))
                }
                // 页面重建解码器后要一份完整 GOP。重建时 needKey=1，本来得白等
                // 下一个 IDR（1~4 秒）；缓存那段的首帧就是 IDR，补发过去立刻起步。
                // 取样必须在 gopLock 内做：pushVideo 也是「缓存 + 入队」同锁，
                // 否则实时帧会插到回放前面，参考链就断了。
                s == "RQ" -> {
                    var n = 0
                    synchronized(gopLock) {
                        if (gopOpen) {
                            val cached = gopFrames.toList()
                            if (cached.isNotEmpty()) {
                                enqueueReplay(cached)
                                n = cached.size
                            }
                        }
                    }
                    AppLog.i("WEB", if (n > 0) {
                        "Replayed " + n + " cached frames for a decoder restart"
                    } else {
                        "No complete GOP cached for the decoder restart - waiting for the next IDR"
                    })
                }
                // 页面尺寸：`VW <w> <h> <full>`，w/h 是**物理像素**（页面乘过 dpr）。
                // full=1 表示全屏时测的 —— 只有这一份会被当成「车机屏幕有多大」。
                s.startsWith("VW ") -> {
                    val p = s.split(' ')
                    val vw = p.getOrNull(1)?.toIntOrNull() ?: return
                    val vh = p.getOrNull(2)?.toIntOrNull() ?: return
                    if (vw > 0 && vh > 0) {
                        listener.onViewport(vw, vh, p.getOrNull(3) == "1")
                    }
                }
                // 换「投屏画面」档：`SZ 0` = 缩放分辨率，`SZ 1` = 屏幕分辨率
                s.startsWith("SZ ") -> {
                    val scaled = s.substring(3).trim() == "0"
                    listener.onSizeMode(scaled)
                }
                // 页面自己停下了画面（车机那边按了「断开」）：只影响它自己，
                // 别的窗口该怎么放还怎么放。
                s == "IDLE" -> {
                    if (videoClient === this) {
                        videoClient = null
                    }
                    AppLog.i("WEB", "One browser stopped playing on request (others keep going)")
                }
                // 旧页面的握手（改协议之前只发 `H`）。它跑的是更新前那份脚本，
                // 这里直接让它整页重载 —— 不重载的话它会一路走 RTC/MJPEG，
                // 而那两条服务端已经没有了（表现：有声音没画面）。
                s == "H" -> {
                    if (legacyReloads++ < 5) {
                        AppLog.w("WEB", "Old page handshake (\"H\"): sending GO so it reloads")
                    }
                    sendText("GO")
                    return
                }
                // 旧页面（174 章之前那版）的握手：协议已经从 H2 换成 H3，
                // 它跑的是更新前那份脚本，直接让它整页重载。
                s.startsWith("H2") -> {
                    if (legacyReloads++ < 5) {
                        AppLog.w("WEB", "Page still speaks H2 (an older build); asking it to reload")
                    }
                    sendText("GO")
                }
                // 页面准备好了，要一份配置：`H3 <构建戳>`。
                //
                // 构建戳必须和本 APK 一致：浏览器里那个标签页跑的是**打开时**那份脚本，
                // 覆盖安装不会让它重载 —— 而页面协议每次都在动。
                s.startsWith("H3") -> {
                    val pageBuild = s.substring(2).trim()
                    if (pageBuild != Ver.STAMP) {
                        AppLog.w("WEB", "Page build \"" + pageBuild + "\" != app build \""
                                + Ver.STAMP + "\", asking it to reload")
                        sendText("GO")
                        return
                    }
                    val fmt = listener.audioFormat()
                    val pic = listener.pictureSize()
                    val cfg = videoConfig
                    var replayed = 0
                    synchronized(gopLock) {
                        // **多浏览器：不再挡第二路**。每个页面各有一份队列和一份
                        // 「最近 GOP」回放，谁连上都立刻能出画；老的 BUSY 逻辑连同
                        // 「挡住之后连音频也不给」一起删掉了。
                        videoClient = this
                        videoClients++
                        // 参数集可能早就算出来了（SPS 在页面连上之前就解析过），补发一份；
                        // 页面靠它建解码器 / fMP4 的 init segment，没有它就解不出一帧。
                        sendText("CFG " + pic[0] + " " + pic[1] + " " + fmt.getOrElse(0) { 0 }
                                + " " + fmt.getOrElse(1) { 2 } + " 1")
                        if (cfg != null) {
                            sendBinaryFirst(cfg, 0, cfg.size)
                        }
                        // **首帧不用等 IDR**：把最近一段完整 GOP 紧接着参数集补发出去。
                        // 取样 + 入队必须在 gopLock 内一次做完，pushVideo 也是
                        // 在同一把锁里「缓存 + 入队」，否则实时帧会插到回放前面。
                        val cached = if (gopOpen) gopFrames.toList() else emptyList()
                        if (cached.isNotEmpty()) {
                            enqueueReplay(cached)
                            replayed = cached.size
                        }
                    }
                    AppLog.i("WEB", "Page joined (now " + clientCount() + " browser(s) connected)")
                    if (replayed > 0) {
                        AppLog.i("WEB", "Replayed " + replayed
                                + " cached frames (a full GOP from the last IDR) so the page starts at once")
                    } else {
                        AppLog.i("WEB", "No complete GOP cached yet - the page waits for the next IDR")
                    }
                }
                // 认不出的文本：**前 20 条打进日志**。
                //
                // 页面的指令都是「一个前缀 + 参数」，撞车（比如曾经的 `T`）或拼错
                // 从外面完全看不出来 —— 服务端只是安静地不认。留这一行，下次五分钟
                // 就能发现。
                else -> {
                    if (unknownTexts++ < 20) {
                        AppLog.w("WEB", "Unrecognised message from the page: "
                                + s.take(60).replace('\n', ' '))
                    }
                }
            }
        }

        /** 读一个帧。返回 (opcode, payload)；连接断开返回 null。 */
        private fun readFrame(): Pair<Int, ByteArray>? {
            val b0 = input.read()
            if (b0 < 0) {
                return null
            }
            val b1 = input.read()
            if (b1 < 0) {
                return null
            }
            val op = b0 and 0x0f
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7f).toLong()
            if (len == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) {
                    return null
                }
                len = ((hi shl 8) or lo).toLong()
            } else if (len == 127L) {
                var v = 0L
                for (k in 0 until 8) {
                    val x = input.read()
                    if (x < 0) {
                        return null
                    }
                    v = (v shl 8) or x.toLong()
                }
                len = v
            }
            if (len < 0 || len > MAX_FRAME) {
                AppLog.w("WEB", "Dropping an oversized WebSocket frame ($len B)")
                return null
            }
            val mask = ByteArray(4)
            if (masked && !readFully(input, mask)) {
                return null
            }
            val data = ByteArray(len.toInt())
            if (!readFully(input, data)) {
                return null
            }
            if (masked) {
                for (i in data.indices) {
                    data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }
            return Pair(op, data)
        }

        private fun readFully(input: InputStream, dst: ByteArray): Boolean {
            var off = 0
            while (off < dst.size) {
                val n = input.read(dst, off, dst.size - off)
                if (n <= 0) {
                    return false
                }
                off += n
            }
            return true
        }
    }

    /** WS 帧头（服务端帧不加掩码）。视频那条大帧路径也用它，省一次整帧拷贝。 */
    private fun wsHead(op: Int, len: Int): ByteArray = when {
        len < 126 -> byteArrayOf((0x80 or op).toByte(), len.toByte())
        len < 65536 -> byteArrayOf(
            (0x80 or op).toByte(), 126,
            (len shr 8).toByte(), len.toByte()
        )
        else -> byteArrayOf(
            (0x80 or op).toByte(), 127,
            0, 0, 0, 0,
            (len ushr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()
        )
    }

    private fun frameOf(op: Int, data: ByteArray, off: Int, len: Int): ByteArray {
        val head = wsHead(op, len)
        val f = ByteArray(head.size + len)
        System.arraycopy(head, 0, f, 0, head.size)
        System.arraycopy(data, off, f, head.size, len)
        return f
    }

    /**
     * 拼一条完整的视频 WS 帧：`[WS 头][类型=2][关键帧标志][AU]`。
     *
     * **只拼一次**：这一份既进 GOP 缓存，也直接进当前页面的发送队列。以前在
     * `Ws.sendVideo` 里拼一次、缓存再拼一遍，一张 1080p 大帧要多拷两三百 KB，
     * VIDEO 读线程被拖慢就是对端开始丢帧、我们花到下一个 IDR 的起点。
     */
    private fun videoWsFrame(au: ByteArray, key: Boolean): ByteArray {
        val head = wsHead(OP_BIN, 2 + au.size)
        val f = ByteArray(head.size + 2 + au.size)
        System.arraycopy(head, 0, f, 0, head.size)
        f[head.size] = WebFrames.TYPE_VIDEO.toByte()
        f[head.size + 1] = if (key) 1 else 0
        System.arraycopy(au, 0, f, head.size + 2, au.size)
        return f
    }

    private var droppedAudio = 0L

    private var droppedVideo = 0L

    /** 收到旧页面握手的次数（见 `onText` 的 `"H"` 分支）。 */
    private var legacyReloads = 0L

    /** 页面自检行的日志次数上限（每 2 秒一条，一场看半小时就够）。 */
    private var pageStatLogs = 0

    /** 认不出的页面消息计数（见 `onText` 的 `else`）。 */
    private var unknownTexts = 0

    @Volatile
    private var videoSeen = 0L

    @Volatile
    private var videoSent = 0L

    @Volatile
    private var videoNoClient = 0L

    @Volatile
    private var videoKey = 0L

    /** 参数集帧推了几次（页面每张关键帧前都会收到一份，页面自己按字节去重）。 */
    @Volatile
    private var videoCfgSent = 0L

    /**
     * 见过的最大一个 AU（字节）。
     *
     * 「画面动得快就花」最可疑的就是大帧：它决定单条 WS 消息有多大。
     * 和页面的 `T` 行（stall / buf 分段）一对，就能看出是不是大帧把链路顶住了。
     */
    @Volatile
    private var videoMaxAu = 0

    /** 累计收到的 AU 字节（用来算对端给我们的实际码率）。 */
    @Volatile
    private var videoBytesSeen = 0L

    /**
     * 最近一次的「视频参数集 + 尺寸」帧（带类型字节的那个 ByteArray）。
     *
     * 新页面可能在 SPS 早就解析完之后才连上来，那时 [pushVideoConfig] 不会再被调用；
     * 所以这里留一份，`H` 时补发。
     */
    @Volatile
    private var videoConfig: ByteArray? = null

    /**
     * 从「最近一个 IDR」开始的**完整一段**压缩帧，已经是拼好的 WS 二进制帧。
     *
     * xcertplay / wheelplay 在页面连上时会 `requestKeyFrame(force)`，CarLife 协议里
     * 没有这条命令，新页面只能干等下一个 IDR（实测 3~15 秒）。这里把对端原始 GOP
     * 存下来，握手时整段补发：页面一接上就有 IDR 起步，而且**参考链是完整的**
     * （IDR 之后每一张 P 图都在），回放完接实时流不会花。
     *
     * 只存最近一段；超预算就整段作废、等下一个 IDR 重新开始 —— 回放半截 GOP
     * 等于从 P 图起步，那必然花屏。
     */
    private val gopLock = Object()
    private val gopFrames = ArrayDeque<ByteArray>()
    private var gopBytes = 0L
    private var gopOpen = false

    companion object {
        /**
         * 5679：**HTTPS** 的默认端口。避开 CarLife 自己那七个端口（7240/8240/9240…）。
         *
         * 曾经是 8099，后来 5678。分成两个口之后 https 让出 5678、改用 5679 ——
         * 老地址 `http://ip:5678` 仍然能用，它会 307 跳到 https。
         */
        const val DEFAULT_PORT = 5679

        /** 二进制帧类型：图片（JPEG）。见 `Ws.sendImage` 的头布局。 */
        const val TYPE_IMAGE: Byte = 3

        /** 图片帧头：`[3][seq:4][w:2][h:2]`，后面是完整 JPEG。 */
        const val IMAGE_HEAD = 9

        /** 同一路页面上最多几张图没被 ACK。再多就是延迟，不是画质。 */
        const val IMAGE_WINDOW = 2

        /** 5678：**HTTP（明文）** 的默认端口。必须和 [DEFAULT_PORT] 不同。 */
        const val DEFAULT_HTTP_PORT = 5678

        /**
         * 嗅探首字节 / 读请求头的等待时间。连上却不说话的连接（端口扫描、
         * 浏览器预连接）不能一直占着一条线程。
         */
        private const val SNIFF_TIMEOUT_MS = 3000

        /** 连内部 TLS 监听的上限。就在本机回环上，连不上说明自己出问题了。 */
        private const val CONNECT_TIMEOUT_MS = 3000

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        private const val OP_TEXT = 1
        private const val OP_BIN = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10

        /** 音频队列上限（帧）。每帧约 23ms，12 帧 ≈ 0.3 秒的余量。 */
        private const val MAX_AUDIO_BACKLOG = 12

        /** 视频队列的预算：3MB ≈ 3 秒 1080p。超了就整段丢、等关键帧。 */
        private const val MAX_VIDEO_BYTES = 6 * 1024 * 1024

        private const val MAX_VIDEO_FRAMES = 300

        /** GOP 缓存上限：够盖住一个 3~15 秒的关键帧间隔，又不长期占着几 MB。 */
        private const val MAX_GOP_FRAMES = 240
        private const val MAX_GOP_BYTES = 3 * 1024 * 1024

        /** 二进制帧的类型字节（定义见 [WebFrames]）。 */
        private const val TYPE_AUDIO: Byte = WebFrames.TYPE_AUDIO.toByte()

        /** 单个 WS 帧上限。SDP 也就几 KB，1MB 已经非常宽松。 */
        private const val MAX_FRAME = 1 shl 20

        /**
         * 浏览器页（HTML/CSS/JS 全内联）。
         *
         * 从这里拆出去单独一个文件：页面是「浏览器那半边」的全部逻辑，
         * 它和监听、队列、音频 tap 没有任何耦合，混在一起只会让人不敢动它。
         */
        private val PAGE: String = BrowserPage.PAGE
    }
}
