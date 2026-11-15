package com.taksss.carlinkmonitor

import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 浏览器模式的服务端：画面、声音、触摸都从这里进出。
 *
 * ## 三条通道，各有各的理由
 *
 * ```
 *   WebRTC   解码器 → OES 纹理 → 硬件 H.264        （画面主力，见 RtcVideo）
 *   MJPEG    抓帧 → JPEG → multipart/x-mixed-replace （兜底，浏览器不支持 RTC 时用）
 *   WebSocket 触摸 / PCM 音频 / RTC 信令             （双向，有序）
 * ```
 *
 * **为什么触摸走 WebSocket 而不是一个个 GET**：以前每条触摸是 `new Image().src`，
 * 一个事件一条 TCP 连接。滑动时一秒几十个事件，连接建立/关闭的开销比事件本身还大，
 * 而且**到达顺序没有保证** —— 现场日志里出现过「UP 比下一次 DOWN 还晚到」，
 * 对端看到的就是一次错乱的点击。WebSocket 是一条长连接，天然有序。
 *
 * **为什么音频走 WebSocket 而不是 WebRTC 的音频轨**：WebRTC 的音频要
 * `AudioDeviceModule` + 录音权限 + 系统音频路由，为了「把 PCM 送给浏览器播放」
 * 付这个代价不值。这里直接把 S16LE 交给页面，用 Web Audio 播。
 *
 * **为什么 MJPEG 还留着**：车机浏览器可能是五六年前的 WebView，没有
 * `RTCPeerConnection`。没有它的时候至少还能看能点。
 *
 * 线程：`carlinkmonitor-web-accept` 负责 accept；每个客户端一个读线程
 * （`carlinkmonitor-web-cliN`）+ 一个写线程（`carlinkmonitor-web-wriN`）。
 * 音频由解码线程调 [pushAudio]，所以**必须**经写线程排队 —— 不能让解码线程
 * 卡在一个慢客户端上。
 */
class WebBridge(
    private val port: Int,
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

        /** 给页面的状态串（分辨率、是否在投），浏览器用来判断要不要提示「还没连上」。 */
        fun stateJson(): String

        /** 是否已经收到过第一帧 —— 页面据此把「等待画面」的遮罩撤掉。 */
        fun hasFrame(): Boolean

        /**
         * 浏览器发来的 SDP offer → 返回 answer（含内联 ICE 候选）。
         *
         * **页面已经不用这条路了**（改成压缩帧直传 + MSE），保留是为了 RtcVideo
         * 那套代码还能单独验证；没有任何调用点。
         *
         * **页面已经不用这条路了**（改成压缩帧直传 + MSE），保留是为了 RtcVideo
         * 那套代码还能单独验证；没有任何调用点。
         *
         * 返回 null 表示这条路当前走不通，页面会退回 MJPEG。
         * **可能阻塞一两秒**（等候选收齐），所以只在 WS 读线程上调用。
         */
        fun onRtcOffer(offer: String): String?

        /** 音频格式 `[采样率, 声道, 位深]`，页面据此建 AudioContext。 */
        fun audioFormat(): IntArray

        /** RTC 视频链路此刻可用吗。不可用就别让页面白等，直接给 MJPEG。 */
        fun rtcReady(): Boolean

        /** 当前画面的像素尺寸 `[w, h]`。页面用它算坐标映射，拿不到就回 0。 */
        fun pictureSize(): IntArray

        /**
         * 页面说「这一轮 RTC 建不起来，请把我切成 MJPEG」。
         *
         * **也已无人调用**（页面不再有 MJPEG 这条路）。保留签名，免得 RtcVideo
         * 相关的回归排查少一个入口。
         *
         * **也已无人调用**（页面不再有 MJPEG 这条路）。保留签名，免得 RtcVideo
         * 相关的回归排查少一个入口。
         *
         * 服务端要先做一步真事：把解码器从 RTC 纹理挪回 SurfaceView、起帧泵 ——
         * 否则 `/stream` 抓到的是一块黑，页面切过去照样没画面。
         */
        fun onNeedMjpegFallback()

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
         * 页面 trickle 过来的一条 ICE 候选。
         *
         * 方向必须是双向的：answer 里内联我们的候选，只保证浏览器知道我们在哪；
         * 页面那份 offer 里**可能一个候选都没有**（个别车机 WebView 的 gathering
         * 不跑），那时 ICE 只能一路 CHECKING 到 15 秒超时，画面永远是黑的。
         *
         * @param mid       SDP 里的 media id
         * @param index     m-line index
         * @param candidate 形如 `candidate:1 1 udp 2130706431 192.168.31.23 51234 typ host`
         */
        fun onRtcCandidate(mid: String, index: Int, candidate: String)
    }

    private var server: ServerSocket? = null

    /** 唯一的一条监听（HTTPS）是不是真的起来了。 */
    @Volatile
    private var secureReady = false
    private val running = AtomicBoolean(false)

    /** 最新一帧 JPEG，以及它的序号（MJPEG 客户端靠序号判断「有没有新帧」）。 */
    private val lock = Object()
    private var frame: ByteArray? = null
    private var frameSeq = 0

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

    /** 当前连着几个浏览器。首页/投屏页可以据此说「已连上 N 个浏览器」。 */
    fun clientCount(): Int = synchronized(clients) { clients.size }

    /** 有几路 WebSocket 真的在放声音（页面点了画面之后才开）。 */
    fun audioClients(): Int = synchronized(wsClients) { wsClients.count { it.soundOn } }

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (running.getAndSet(true)) {
            return
        }
        // **只有一条 HTTPS 监听，就在 8099**。明文那条删掉不是省事，是为了不再有人
        // 打开旧地址：http 页面既拿不到 VideoDecoder，又会把人引回 fMP4 那条花屏路。
        // Chromium 只在 secure context 里给 WebCodecs，所以 TLS 是唯一的入口。
        val ctx = Https.context()
        if (ctx == null) {
            running.set(false)
            AppLog.w("WEB", "TLS context unavailable - browser mode stays off")
            return
        }
        val factory = ctx.serverSocketFactory
        val t = Thread({ acceptOn(factory) }, "carlinkmonitor-web-tls")
        t.isDaemon = true
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        t.start()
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
        secureReady = false
        synchronized(gopLock) {
            // 缓存属于**这一次连接**：留到下次启动再回放，就是拿旧 SPS 的帧
            // 配新参数集，页面第一屏必然花。
            gopFrames.clear()
            gopBytes = 0
            gopOpen = false
        }
        videoClient = null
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
        synchronized(lock) {
            frame = null
            frameSeq++
            lock.notifyAll()
        }
    }

    /**
     * 投送一帧 JPEG。只保留最新一帧：浏览器读得慢的时候宁可让它跳过中间那些，
     * 也不能让队列一直涨 —— 队列一涨，画面延迟就秒级了。
     */
    fun publish(jpeg: ByteArray) {
        synchronized(lock) {
            frame = jpeg
            frameSeq++
            lock.notifyAll()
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
        // **只有「正在看画面」的那一路拿音频。**
        //
        // 以前凡是 `soundOn` 的都发：本地浏览器多开一个标签页时，第二页虽然被 BUSY
        // 挡住不放画面，却照样在放声音 —— 两路同一份 PCM 差几十毫秒，听起来就是
        // 「声音在反复重放」（用户报的「本地浏览器打开音频无限重复」）。
        val owner = videoClient
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (!w.soundOn || w.blocked) {
                continue
            }
            if (owner != null && w !== owner) {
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
            val w = videoClient
            if (w == null || w.blocked) {
                // 没有页面在占位：帧到了也没人收。这个数一直涨就说明「画面没人要」，
                // 而不是「送出去了但页面解不开」—— 两者排查方向完全不同。
                videoNoClient++
                return
            }
            w.sendVideoFrame(f, key)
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
        val cur = videoClient ?: return
        cur.sendBinary(b, 0, b.size)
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

    /** 唯一的 TLS 监听，端口就是 [DEFAULT_PORT]。 */
    private fun acceptOn(factory: javax.net.ssl.SSLServerSocketFactory) {
        var ss: ServerSocket? = null
        try {
            ss = factory.createServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            server = ss
            secureReady = true
            AppLog.i("WEB", "Browser mode listening on " + port + " (HTTPS, WebCodecs)")
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot listen on " + port + ": " + t.javaClass.simpleName
                    + " - browser mode stays off")
            running.set(false)
            closeQuietly(ss)
            return
        }
        var n = 0
        while (running.get()) {
            var c: Socket? = null
            try {
                c = ss.accept()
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
            val t = Thread({ serve(sock) }, "carlinkmonitor-web-cli" + n)
            t.isDaemon = true
            t.start()
        }
        closeQuietly(ss)
    }

    // --------------------------------------------------------------- 每个连接

    private fun serve(sock: Socket) {
        var ws: Ws? = null
        try {
            sock.tcpNoDelay = true
            val input = sock.getInputStream()
            val out = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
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
                bare == "/stream" -> streamLoop(sock, out)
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
                synchronized(wsClients) { wsClients.remove(ws) }
                if (videoClient === ws) {
                    videoClient = null
                    AppLog.i("WEB", "The browser that was playing disconnected")
                }
            }
            synchronized(clients) { clients.remove(sock) }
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

    /** MJPEG：一个连接上持续写「边界 + JPEG」，直到浏览器关掉或服务停止。 */
    private fun streamLoop(sock: Socket, out: OutputStream) {
        val head = ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        out.write(head)
        out.flush()
        var last = -1
        while (running.get() && !sock.isClosed) {
            val data: ByteArray?
            val seq: Int
            synchronized(lock) {
                while (running.get() && frameSeq == last) {
                    lock.wait(500)
                }
                if (!running.get()) {
                    return
                }
                data = frame
                seq = frameSeq
            }
            last = seq
            if (data == null) {
                continue
            }
            try {
                out.write(("\r\n--" + BOUNDARY + "\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + data.size + "\r\n\r\n").toByteArray(Charsets.US_ASCII))
                out.write(data)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            } catch (t: Throwable) {
                // 浏览器关了页面 / 车机断了 WiFi：退出这个连接就行
                return
            }
        }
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

        /** 被 BUSY 挡下的那一路：既不推画面也不推音频。 */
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
                        if (ctrl.isEmpty() && audio.isEmpty() && replay.isEmpty() && video.isEmpty()) {
                            qLock.wait(500)
                        }
                        f = when {
                            ctrl.isNotEmpty() -> ctrl.removeFirst()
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
                // 页面第一次点画面（AudioContext 只能在用户手势里启动）
                s == "S" -> {
                    soundOn = true
                    AppLog.i("WEB", "Page started audio playback ("
                            + listener.audioFormat().joinToString("/") + ")")
                }
                s == "S0" -> {
                    soundOn = false
                }
                // **老页面在用已经删掉的那两条路。**
                //
                // 改协议之后，浏览器里可能还跑着更新前就打开着的那个页面（页面是内存里
                // 的脚本，App 更新不会让它重载）。它会先发 `RTC <offer>`，再发 `MJ`，
                // 而这两条在服务端已经不存在了 —— 表现就是「只有声音、没有画面，
                // 还弹了一句切兼容模式」。
                //
                // 页面认识 `GO`（= 整页重载），发它一条就自愈了。
                s.startsWith("RTC ") || s == "MJ" -> {
                    AppLog.w("WEB", "This page is from an older build (it still speaks "
                            + "RTC/MJPEG); asking it to reload")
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
                        if (videoClient === this && gopOpen) {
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
                // 页面自己停下了画面（车机那边按了「断开」）：把「当前在放画面的那一路」
                // 让出来，不然下一个页面连上来会被 BUSY 挡住 —— 而用户看到的是
                // 「明明断开了，新的却连不上」
                s == "IDLE" -> {
                    if (videoClient === this) {
                        videoClient = null
                        AppLog.i("WEB", "Browser stopped playing on request, the slot is free")
                    }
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
                // 页面准备好了，要一份配置
                s.startsWith("H2") -> {
                    // 页面带的构建戳必须和本 APK 一致：浏览器里那个标签页跑的是打开时
                    // 那份脚本，覆盖安装不会让它重载 —— 而页面协议每次都在动。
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
                    var rejected = false
                    synchronized(gopLock) {
                        val other = videoClient
                        // **旧的一路已经断了就直接接管**：刷新页面时旧 Ws 常常还挂在
                        // videoClient 上，readLoop 的清理晚半拍。那时把新页面判成 BUSY，
                        // 它会发 `H` → 我们回 GO → 它整页重载 → 再来一次，永远连不上。
                        if (other != null && other !== this && other.isAlive()) {
                            rejected = true
                            // 挡住之后连音频也不能给：否则第二个页面对着提示文案在放同一份声音
                            blocked = true
                            soundOn = false
                            sendText("BUSY")
                        } else {
                            videoClient = this
                            // 参数集可能早就算出来了（SPS 在页面连上之前就解析过），补发一份；
                            // 页面靠它建解码器 / fMP4 的 init segment，没有它就解不出一帧。
                            sendText("CFG " + pic[0] + " " + pic[1] + " " + fmt.getOrElse(0) { 0 }
                                    + " " + fmt.getOrElse(1) { 2 } + " 1")
                            if (cfg != null) {
                                sendBinaryFirst(cfg, 0, cfg.size)
                            }
                            // **首帧不用等 IDR**：把最近一段完整 GOP 紧接着参数集补发出去。
                            // 接管 + 取样 + 入队必须在 gopLock 内一次做完，pushVideo 也是
                            // 在同一把锁里「缓存 + 入队」，否则实时帧会插到回放前面。
                            val cached = if (gopOpen) gopFrames.toList() else emptyList()
                            if (cached.isNotEmpty()) {
                                enqueueReplay(cached)
                                replayed = cached.size
                            }
                        }
                    }
                    if (rejected) {
                        AppLog.w("WEB", "Rejecting a second browser: one is already playing")
                    } else if (replayed > 0) {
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
        /** 8099：避开 CarLife 自己那七个端口（7240/8240/9240…）。现在它直接是 HTTPS。 */
        const val DEFAULT_PORT = 8099

        private const val BOUNDARY = "carlinkmonitor-frame"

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

        private val PAGE = """
<!DOCTYPE html>
<html><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>车联小屏</title>
<style>
  html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}
  #wrap{position:absolute;left:0;top:0;width:100%;height:100%;
        touch-action:none;-ms-touch-action:none;-webkit-user-select:none;user-select:none}
  #vv,#v,#cv{position:absolute;left:0;top:0;width:100%;height:100%;object-fit:contain;
         background:#000;display:none;-webkit-user-drag:none}
  #tip{position:absolute;left:0;right:0;top:46%;text-align:center;color:#8a8a8a;
       font:14px sans-serif;pointer-events:none;white-space:pre-line;padding:0 18px}
  /* 全屏按钮：固定在右上角，闲置几秒后淡到几乎看不见，一碰又亮起来 ——
     车机屏幕上不该老挂着一块遮挡 */
  #fs{position:absolute;right:10px;top:10px;z-index:9;
      padding:7px 12px;border-radius:18px;
      background:rgba(0,0,0,.45);color:#fff;font:13px sans-serif;
      opacity:.25;-webkit-transition:opacity .3s;transition:opacity .3s;
      -webkit-user-select:none;user-select:none;cursor:pointer}
  #fs.on{opacity:.9}
  /* 比例提示条：全屏之后发现「画面比例 ≠ 浏览器比例」才出现。
     **这里没有断开/重连/退出按钮** —— 那三个已经挪到车机（手机端）的界面上：
     网页里的按钮点下去既会被当成一次触摸传给手机，车机浏览器上也不好点中。 */
  #asp{position:absolute;left:8px;right:8px;bottom:10px;z-index:9;display:none;
       padding:9px 10px;border-radius:14px;background:rgba(0,0,0,.74);
       color:#eee;font:12px/1.6 sans-serif;text-align:center;
       -webkit-user-select:none;user-select:none}
  #asp .b{display:inline-block;margin:7px 4px 0;padding:6px 14px;border-radius:16px;
          background:rgba(255,255,255,.18);color:#fff;font-size:12px;cursor:pointer}
  /* 首次点击的遮罩：浏览器的自动播放策略要求「一次用户手势」才肯放画面和声音，
     在此之前 `vv.play()` 会被拒、AudioContext 也是 suspended —— 用户看到的就是
     「打开后黑屏/没声音，点一下才正常」。所以主动铺一层灰底明说「点一下」，
     而不是让人对着黑屏猜。点击后它自己消失。 */
  /* 很淡的一层：**画面要能看见在动**，它只负责提示「点一下」。
     真正需要手势的只有声音和全屏（视频是 muted 的，浏览器允许自动播放）。 */
  #tap{position:absolute;left:0;top:0;width:100%;height:100%;z-index:20;
       background:rgba(0,0,0,.22);display:flex;align-items:flex-end;justify-content:center;
       padding-bottom:16%;box-sizing:border-box;
       -webkit-user-select:none;user-select:none;cursor:pointer}
  #tap div{color:#fff;font:15px/1.7 sans-serif;text-align:center;
           background:rgba(0,0,0,.62);padding:10px 18px;border-radius:22px}
  #tap em{display:block;margin-top:4px;color:#bbb;font-size:12px;font-style:normal}
  /* 右上角的齿轮：几个只影响本页的开关放在这儿（自动全屏 / 视频通道 / 实测帧率）。
     「编码格式」只读显示 H.264 —— 对端编的就是 H.264，我们这边没有 HEVC 的协商位，
     给个假选项不如把真实情况写出来。 */
  #gear{position:absolute;right:10px;top:46px;z-index:10;
        padding:7px 11px;border-radius:18px;background:rgba(0,0,0,.45);color:#fff;
        font:13px sans-serif;opacity:.35;-webkit-user-select:none;user-select:none;
        cursor:pointer;-webkit-transition:opacity .3s;transition:opacity .3s}
  #gear.on{opacity:.95}
  #cfg{position:absolute;right:10px;top:84px;z-index:10;display:none;min-width:190px;
       padding:8px 10px;border-radius:14px;background:rgba(0,0,0,.8);color:#eee;
       font:12px/1.9 sans-serif;-webkit-user-select:none;user-select:none}
  #cfg .r{display:flex;justify-content:space-between;align-items:center;
          -webkit-box-pack:justify;padding:1px 0}
  #cfg .k{color:#bbb;margin-right:14px}
  #cfg .v{color:#fff}
  #cfg .v.tap{cursor:pointer;color:#8cc4ff}
</style></head>
<body>
<div id="wrap">
  <video id="vv" playsinline webkit-playsinline muted autoplay></video>
  <!-- WebCodecs 那条路把解出来的帧画在这块画布上（MSE 那条路不用它） -->
  <canvas id="cv"></canvas>
  <img id="v" alt="">
  <div id="tip">正在连接…</div>
  <div id="fs">全屏</div>
  <div id="asp"><span id="aspText"></span><br>
    <span class="b" id="aspScale">缩放分辨率</span><span class="b" id="aspScreen">屏幕分辨率</span><span class="b" id="aspIg">忽略</span><span class="b" id="aspNo">不再提醒</span>
  </div>
  <div id="gear">⚙</div>
  <div id="cfg">
    <div class="r"><span class="k">自动全屏</span><span class="v tap" id="cfgFs">开</span></div>
    <div class="r"><span class="k">编码格式</span><span class="v" id="cfgCodec">H.264 直传</span></div>
    <div class="r"><span class="k">实测帧率</span><span class="v" id="cfgFps">—</span></div>
  </div>
  <div id="tap"><div>点一下开启声音和全屏<em>画面会照常播放，声音要一次点击才能放</em></div></div>
</div>
<script>
(function(){
  var wrap=document.getElementById('wrap'),
      vv=document.getElementById('vv'),
      v=document.getElementById('v'),
      tip=document.getElementById('tip');

  var ws=null, picW=1920, picH=880;
  var rate=44100, ch=2, pendingSound=0, started=0, busyTries=0;
  // noAspectTip：用户点过「不再提醒」，记在本地（车机浏览器一般支持 localStorage）
  var noAspectTip=0, aspShown=0;
  try{ if(localStorage.getItem('cmNoAspectTip')==='1') noAspectTip=1; }catch(e){}

  // ---------------------------------------------------------------- 坐标换算
  // 画面按 object-fit:contain 铺，左右/上下会有黑边，那部分不算画面
  function frameSize(){
    // WebCodecs 那条路画面在画布上；MSE 在 <video> 上
    if(wc && cvEl && cvEl.width) return [cvEl.width, cvEl.height];
    // MSE 起播前 videoWidth 是 0；参数集里的宽高同样是「对端编了多大」，够用
    if(vv.videoWidth) return [vv.videoWidth, vv.videoHeight];
    return [picW, picH];
  }
  function pos(e){
    if(!e || e.clientX===undefined || e.clientY===undefined) return null;
    var r=wrap.getBoundingClientRect(), cw=r.width, chh=r.height;
    var fs=frameSize(), iw=fs[0], ih=fs[1];
    if(!iw || !ih) return null;
    var s=Math.min(cw/iw, chh/ih), dw=iw*s, dh=ih*s;
    var ox=(cw-dw)/2, oy=(chh-dh)/2;
    var cx=(e.clientX-r.left-ox)/dw, cy=(e.clientY-r.top-oy)/dh;
    if(cx<0)cx=0; if(cx>1)cx=1; if(cy<0)cy=0; if(cy>1)cy=1;
    return [cx,cy];
  }

  // ---------------------------------------------------------------- 触摸
  var down=false, lastT=0, lx=0, ly=0;
  function sendT(a,x,y){
    if(ws && ws.readyState===1){
      // 空格分隔，不走 JSON：一秒几十条，少一层解析就少一点抖动
      ws.send('T '+a+' '+x.toFixed(4)+' '+y.toFixed(4));
    } else {
      var i=new Image(); i.src='/touch?a='+a+'&x='+x.toFixed(4)+'&y='+y.toFixed(4);
    }
  }
  function onDown(e){
    if(e && e.preventDefault) e.preventDefault();
    // 第一次触摸是最靠谱的「用户手势」：AudioContext 和全屏都在这里解
    fsAuto();
    unlockAudio();
    down=true; lastT=0;
    if(e && e.pointerId!==undefined && wrap.setPointerCapture){
      try{ wrap.setPointerCapture(e.pointerId); }catch(ig){}
    }
    var p=pos(e); if(!p) return;
    lx=p[0]; ly=p[1]; sendT(0,lx,ly);
  }
  function onMove(e){
    if(!down) return;
    if(e && e.preventDefault) e.preventDefault();
    var now=Date.now(); if(now-lastT<16) return; lastT=now;
    var p=pos(e); if(!p) return;
    lx=p[0]; ly=p[1]; sendT(2,lx,ly);
  }
  function onUp(e){
    if(!down) return; down=false;
    if(e && e.preventDefault) e.preventDefault();
    // 抬起一律用最后一次已知坐标：touchend 常常没有 clientX
    sendT(1,lx,ly);
  }
  function bindTouch(){
    if(window.PointerEvent){
      wrap.addEventListener('pointerdown',onDown,false);
      wrap.addEventListener('pointermove',onMove,false);
      wrap.addEventListener('pointerup',onUp,false);
      wrap.addEventListener('pointercancel',onUp,false);
    } else {
      wrap.addEventListener('touchstart',function(e){onDown(e.touches[0]);},false);
      wrap.addEventListener('touchmove',function(e){onMove(e.touches[0]);},false);
      wrap.addEventListener('touchend',onUp,false);
      wrap.addEventListener('mousedown',onDown,false);
      wrap.addEventListener('mousemove',onMove,false);
      wrap.addEventListener('mouseup',onUp,false);
    }
  }

  // ---------------------------------------------------------------- 音频
  // PCM 走 WebSocket 的二进制帧，播放交给 **AudioWorklet**。
  //
  // 以前是「主线程攒 4096 个采样 → 逐点重采样 → createBufferSource 排到未来某刻播」，
  // 三个毛病全在声音里能听出来：
  //   1. 逐点换算跑在**主线程**上，而这个页面同时在收画面/解触摸，主线程一卡就裂；
  //   2. `nextAt` 一旦被主线程拖慢，后面每一块都会排得更晚 —— 延迟只增不减，
  //      于是「声音越来越滞后于画面」，听起来像回声；
  //   3. 没有时钟漂移修正：手机和浏览器两边的晶振差几十 ppm，
  //      跑十分钟就攒出一整块的重放/漏播。
  //
  // 现在采样一个字节都不进主线程：整块 ArrayBuffer 直接 transfer 给 AudioWorklet，
  // 环形缓冲 + 目标水位 80ms（欠载过就加到最多 300ms）+ ±1% 变速消除漂移，
  // 超过 600ms 直接跳到目标水位（切后台回来不会补放几分钟的旧声音）。
  // 这套是按 xcertplay（wheelplay）的 WebDisplays 播放器改的。
  var actx=null, anode=null, legacy=0, asr=0;
  var chunk=null, clen=0;            // 只有 AudioWorklet 不可用时的老路才用
  var nextAt=0, phase=0, step=0, prev=0, havePrev=false;

  var PLAYER=[
    // LIMIT：攒到这么多就认为「落后了」，直接跳到目标水位。换采样率时对端会停发
    // 一秒多，0.6s 会让它每次切换都跳一次（听感是「咔」一下 + 后面几秒不自然），
    // 放到 1.5s 就能把这段空档吞掉。
    "const MIN_T=0.08,MAX_T=0.30,STEP_T=0.04,LIMIT=1.50;",
    "registerProcessor('carlink-audio',class extends AudioWorkletProcessor{",
    "  constructor(){super();this.s=null;this.port.onmessage=e=>this.recv(e.data);}",
    "  recv(m){",
    "    if(m.reset){this.s=null;return;}",
    "    let s=this.s;",
    "    if(!s||s.rate!==m.rate||s.ch!==m.ch){",
    "      const cap=Math.ceil(m.rate*LIMIT*2);",
    "      s={rate:m.rate,ch:m.ch,cap:cap,ring:new Float32Array(cap*m.ch),",
    "         w:0,r:0,playing:false,target:MIN_T,starvedAt:-1};",
    "      this.s=s;",
    "    }",
    "    const pcm=new Int16Array(m.pcm, m.off||0),frames=(pcm.length/s.ch)|0;",
    "    for(let i=0;i<frames;i++){",
    "      const at=((s.w+i)%s.cap)*s.ch;",
    "      for(let c=0;c<s.ch;c++)s.ring[at+c]=pcm[i*s.ch+c]/32768;",
    "    }",
    "    s.w+=frames;",
    "    if(s.w-s.r>s.rate*LIMIT)s.r=s.w-s.rate*s.target;",
    "  }",
    "  process(_,outputs){",
    "    const out=outputs[0],n=out[0].length,s=this.s;",
    "    if(!s)return true;",
    "    let fill=s.w-s.r;",
    "    if(!s.playing){",
    "      if(fill<s.rate*s.target)return true;",
    "      if(s.starvedAt>=0&&currentTime-s.starvedAt<0.5)s.target=Math.min(MAX_T,s.target+STEP_T);",
    "      s.playing=true;",
    "    }",
    "    const err=fill/s.rate-s.target;",
    "    const speed=1+Math.max(-0.01,Math.min(0.01,err*0.05));",
    "    const stepS=s.rate/sampleRate*speed,C=s.ch;",
    "    for(let i=0;i<n;i++){",
    "      const index=Math.floor(s.r);",
    "      if(index+1>=s.w){s.playing=false;s.starvedAt=currentTime;break;}",
    "      const f=s.r-index,p=(index%s.cap)*C,q=((index+1)%s.cap)*C;",
    "      for(let c=0;c<out.length;c++){",
    "        const k=Math.min(c,C-1),a=s.ring[p+k];",
    "        out[c][i]+=a+(s.ring[q+k]-a)*f;",
    "      }",
    "      s.r+=stepS;",
    "    }",
    "    return true;",
    "  }",
    "});"
  ].join('\n');

  function askSound(){
    if(ws && ws.readyState===1) ws.send('S'); else pendingSound=1;
  }

  // 断开/重连时把环形缓冲清掉：留着它，下一次连上会先把上一次的旧声音放出来。
  function dropAudio(){
    if(anode){
      try{ anode.port.postMessage({reset:true}); }catch(e){}
    }
    if(legacy){ clen=0; nextAt=0; phase=0; step=0; havePrev=false; }
  }

  // AudioWorklet 起不来时的退路：还是老的四千采样一块排期。质量差，但总比没声音强。
  function legacyStart(){
    legacy=1;
    chunk=new Float32Array(4096);
    clen=0;
    askSound();
  }

  function unlockAudio(){
    if(actx){
      if(actx.state==='suspended' && actx.resume) actx.resume();
      return;
    }
    var AC=window.AudioContext||window.webkitAudioContext;
    if(!AC) return;
    try{ actx=new AC(); }catch(e){ return; }
    asr=actx.sampleRate||48000;
    if(actx.state==='suspended' && actx.resume) actx.resume();
    if(!actx.audioWorklet){ legacyStart(); return; }
    var url=null;
    try{
      url=URL.createObjectURL(new Blob([PLAYER],{type:'text/javascript'}));
      actx.audioWorklet.addModule(url).then(function(){
        try{
          anode=new AudioWorkletNode(actx,'carlink-audio',{numberOfInputs:0,outputChannelCount:[2]});
          anode.connect(actx.destination);
        }catch(e){ anode=null; legacyStart(); }
        try{ URL.revokeObjectURL(url); }catch(e){}
        if(anode) askSound();
      },function(){ try{ URL.revokeObjectURL(url); }catch(e){} legacyStart(); });
    }catch(e){ legacyStart(); }
  }

  // ---- 老路（只在拿不到 AudioWorklet 时用）----
  function schedule(buf){
    var t=nextAt;
    if(t < actx.currentTime+0.02) t = actx.currentTime + 0.2;
    var src=actx.createBufferSource();
    src.buffer=buf;
    src.connect(actx.destination);
    try{ src.start(t); }catch(e){ return; }
    nextAt = t + buf.duration;
  }
  function flushChunk(){
    if(!actx || clen<=0) return;
    var n=clen;
    clen=0;
    var buf=actx.createBuffer(1,n,asr);
    buf.getChannelData(0).set(chunk.subarray(0,n));
    schedule(buf);
  }
  function push(x){
    if(!actx) return;
    chunk[clen++]=x;
    if(clen>=chunk.length) flushChunk();
  }
  function feed(x){
    if(!asr || asr===rate){ push(x); return; }
    if(step===0) step=asr/rate;
    if(!havePrev){ prev=x; havePrev=true; return; }
    while(phase<1){ push(prev+(x-prev)*phase); phase+=step; }
    phase-=1; prev=x;
  }

  function onPcm(ab){
    // 二进制帧头 2 字节是类型 + 对齐填充（见服务端 pushAudio），PCM 从偏移 2 开始
    if(ab.byteLength<=2) return;
    // 正路：整块转交给音频线程，主线程一个采样都不碰
    if(anode){
      try{ anode.port.postMessage({rate:rate, ch:ch, pcm:ab, off:2}, [ab]); }catch(e){}
      return;
    }
    if(!legacy || !actx) return;
    var i16=new Int16Array(ab, 2), n=(i16.length/ch)|0;
    for(var k=0;k<n;k++){
      var v=0;
      for(var c=0;c<ch;c++) v+=i16[k*ch+c];
      feed(v/ch/32768);
    }
  }

  // ---------------------------------------------------------------- 画面（压缩帧直传 + MSE）
  //
  // 服务端把手机那路 H.264 **原样**转发过来，这里用 Media Source 解。
  //
  // 以前是 WebRTC：先解到纹理、再硬件编码一次、走 ICE 建链 —— 车机上白白多一次
  // 重编码（日志里 `outbound-rtp fps=13`，而解码端 21fps），还要赌 ICE 能不能通
  // （VPN 环境下候选是 172.19.0.1，必挂）。现在手机那边连解码都不做。
  var vcfg=null;          // {w,h,codec,avcc} —— 视频参数集，页面靠它建 init segment
  var blobUrl=null;       // 当前 <video> 的 blob URL（换源时要 revoke，否则越积越多）
  var mse=null;           // {source,buffer,ready,seq,dts,lastAt,queue,bytes}
  var vKeyOnly=1;         // 还没遇到关键帧（新的 init 之后必须从 IDR 起步）
  var vFrames=0, vFps=0, vShown=0;

  function hex2(n){ n=n&255; return (n<16?'0':'')+n.toString(16); }

  // Annex-B → AVCC（4 字节长度前缀）。MSE 只吃 AVCC。
  //
  // 这一步必须做对：混进一个没改写长度的 NAL，整个 sample 就废了，
  // MediaSource 不报错、只是不出画（和硬解「安静地不吐帧」一个脾气）。
  function toAvcc(b){
    var starts=[], i=0, n=b.length;
    while(i+3<n){
      if(b[i]===0 && b[i+1]===0){
        if(b[i+2]===1){ starts.push(i+3); i+=3; continue; }
        if(b[i+3]===1){ starts.push(i+4); i+=4; continue; }
      }
      i++;
    }
    if(!starts.length) return null;
    var total=0, k, s0, e0;
    // 重来一遍，这次把「起始码的开始位置」也记住，边界就用它
    var at=[], p=0;
    while(p+3<n){
      if(b[p]===0 && b[p+1]===0){
        if(b[p+2]===1){ at.push([p,3]); p+=3; continue; }
        if(b[p+3]===1){ at.push([p,4]); p+=4; continue; }
      }
      p++;
    }
    if(!at.length) return null;
    total=0;
    for(k=0;k<at.length;k++){
      s0=at[k][0]+at[k][1];
      e0=(k+1<at.length)?at[k+1][0]:n;
      if(e0>s0) total+=4+(e0-s0);
    }
    var out=new Uint8Array(total);
    var w=0;
    for(k=0;k<at.length;k++){
      s0=at[k][0]+at[k][1];
      e0=(k+1<at.length)?at[k+1][0]:n;
      if(e0<=s0) continue;
      var len=e0-s0;
      out[w++]=(len>>>24)&255; out[w++]=(len>>>16)&255; out[w++]=(len>>>8)&255; out[w++]=len&255;
      out.set(b.subarray(s0,e0), w); w+=len;
    }
    return out;
  }

  // avcC 的内容（不含 box 头）：SPS/PPS 各一份，长度前缀 4 字节
  function avcC(sps,pps){
    var out=new Uint8Array(11+sps.length+pps.length);
    var a=0;
    out[a++]=1;                 // configurationVersion
    out[a++]=sps[1];            // AVCProfileIndication
    out[a++]=sps[2];            // profile_compatibility
    out[a++]=sps[3];            // AVCLevelIndication
    out[a++]=0xff;              // 111111 + lengthSizeMinusOne=3
    out[a++]=0xe1;              // 111 + numOfSPS=1
    out[a++]=(sps.length>>8)&255; out[a++]=sps.length&255;
    out.set(sps,a); a+=sps.length;
    out[a++]=1;                 // numOfPPS
    out[a++]=(pps.length>>8)&255; out[a++]=pps.length&255;
    out.set(pps,a);
    return out;
  }

  // ---- 极简 fMP4 封装（一个视频轨、一帧一个 fragment）----
  var ascii=function(t){ var o=new Uint8Array(t.length); for(var i=0;i<t.length;i++)o[i]=t.charCodeAt(i); return o; };
  function concat(parts){
    var n=0,i; for(i=0;i<parts.length;i++)n+=parts[i].length;
    var o=new Uint8Array(n), at=0;
    for(i=0;i<parts.length;i++){ o.set(parts[i],at); at+=parts[i].length; }
    return o;
  }
  function uint(bytes,value){
    var o=new Uint8Array(bytes);
    for(var i=bytes-1;i>=0;i--){ o[i]=value%256; value=Math.floor(value/256); }
    return o;
  }
  var u8=function(v){return uint(1,v);}, u16=function(v){return uint(2,v);},
      u24=function(v){return uint(3,v);}, u32=function(v){return uint(4,v);},
      u64=function(v){return uint(8,v);}, zero=function(n){return new Uint8Array(n);};
  function box(type){
    var parts=[],i;
    for(i=1;i<arguments.length;i++)parts.push(arguments[i]);
    var body=concat(parts);
    return concat([u32(body.length+8), ascii(type), body]);
  }
  function fullBox(type,version,flags){
    var parts=[u8(version),u24(flags)],i;
    for(i=3;i<arguments.length;i++)parts.push(arguments[i]);
    return box.apply(null,[type].concat(parts));
  }

  function initSegment(cfg){
    var matrix=[0x10000,0,0,0,0x10000,0,0,0,0x40000000], m=[],i;
    for(i=0;i<matrix.length;i++)m.push(u32(matrix[i]));
    var entry=box('avc1', zero(6), u16(1), zero(16), u16(cfg.w), u16(cfg.h),
      u32(0x480000), u32(0x480000), u32(0), u16(1), zero(32), u16(0x18), u16(0xffff),
      box('avcC', cfg.avcc));
    var stbl=box('stbl', fullBox('stsd',0,0,u32(1),entry),
      fullBox('stts',0,0,u32(0)), fullBox('stsc',0,0,u32(0)),
      fullBox('stsz',0,0,u32(0),u32(0)), fullBox('stco',0,0,u32(0)));
    var minf=box('minf', fullBox('vmhd',0,1,zero(8)),
      box('dinf', fullBox('dref',0,0,u32(1),fullBox('url ',0,1))), stbl);
    var mdia=box('mdia',
      fullBox('mdhd',0,0,u32(0),u32(0),u32(90000),u32(0),u16(0x55c4),u16(0)),
      fullBox('hdlr',0,0,u32(0),ascii('vide'),zero(12),ascii('VideoHandler'),u8(0)), minf);
    var trak=box('trak',
      fullBox('tkhd',0,3,u32(0),u32(0),u32(1),u32(0),u32(0),zero(8),
        u16(0),u16(0),u16(0),u16(0), m[0],m[1],m[2],m[3],m[4],m[5],m[6],m[7],m[8],
        u32(cfg.w*65536), u32(cfg.h*65536)), mdia);
    var moov=box('moov',
      fullBox('mvhd',0,0,u32(0),u32(0),u32(1000),u32(0),u32(0x10000),u16(0x100),zero(10),
        m[0],m[1],m[2],m[3],m[4],m[5],m[6],m[7],m[8],zero(24),u32(2)),
      trak, box('mvex', fullBox('trex',0,0,u32(1),u32(1),u32(0),u32(0),u32(0))));
    return concat([box('ftyp', ascii('isom'), u32(0x200), ascii('isom'), ascii('iso6'), ascii('mp41')), moov]);
  }

  function mediaSegment(seq,data,key,dts,dur){
    function moof(off){
      return box('moof', fullBox('mfhd',0,0,u32(seq)),
        box('traf', fullBox('tfhd',0,0x020000,u32(1)),
          fullBox('tfdt',1,0,u64(dts)),
          fullBox('trun',0,0x000701,u32(1),u32(off),u32(dur),u32(data.length),
            u32(key?0x02000000:0x01010000))));
    }
    return concat([moof(moof(0).length+8), box('mdat', data)]);
  }

  // ---- 播放 ----
  function stopMse(){
    if(mse && mse.source){
      try{ if(mse.source.readyState==='open') mse.source.endOfStream(); }catch(e){}
    }
    try{ vv.pause(); }catch(e){}
    try{ vv.removeAttribute('src'); vv.load(); }catch(e){}
    if(blobUrl){
      try{ URL.revokeObjectURL(blobUrl); }catch(e){}
      blobUrl=null;
    }
    mse=null;
    vShown=0;
    vKeyOnly=1;
  }

  function startMse(){
    if(!vcfg) return;
    var MS=window.ManagedMediaSource||window.MediaSource;
    if(!MS){
      tip.textContent='这个浏览器没有 Media Source，放不了画面。\n请用 Chromium 内核的浏览器。';
      tip.style.display='block';
      return;
    }
    var mime='video/mp4; codecs="'+vcfg.codec+'"';
    var ok=false;
    try{ ok=MS.isTypeSupported(mime); }catch(e){ ok=false; }
    if(!ok){
      tip.textContent='这个浏览器解不了 '+vcfg.codec+'（'+vcfg.w+'×'+vcfg.h+'）。\n请换 Chromium 内核的浏览器。';
      tip.style.display='block';
      return;
    }
    stopMse();
    var src=new MS();
    mse={source:src, buffer:null, ready:false, seq:0, dts:0, lastAt:0,
         queue:[], bytes:0, keys:[], fdur:0, t0:0};
    src.addEventListener('sourceopen', function(){
      if(!mse || mse.source!==src) return;
      var buf=null;
      try{ buf=src.addSourceBuffer(mime); }catch(e){}
      if(!buf){
        tip.textContent='这个浏览器开不了视频缓冲（'+mime+'）。';
        tip.style.display='block';
        return;
      }
      mse.buffer=buf;
      buf.mode='segments';
      // 直播流没有「总时长」：不设成 Infinity，部分 Chromium 版本会把
      // buffered.end 当成结尾，追直播边缘那一步直接跳过
      try{ src.duration=Infinity; }catch(e){}
      buf.addEventListener('updateend', onAppended, false);
      buf.addEventListener('error', function(){ resetPlayback('缓冲出错'); }, false);
      try{ buf.appendBuffer(initSegment(vcfg)); }catch(e){ resetPlayback('初始化失败'); }
      vKeyOnly=1;
      vv.style.display='block';
      v.style.display='none';
      tip.style.display='none';
    }, false);
    src.addEventListener('error', function(){ resetPlayback('MediaSource 出错'); }, false);
    try{
      blobUrl=URL.createObjectURL(src);
      vv.src=blobUrl;
      vv.play().catch(function(){});
    }catch(e){ resetPlayback('起播失败'); }
  }

  // 一帧在时间轴上占多久（毫秒）。**输入是 Date.now() 的毫秒**，别在这里做
  // 「微秒→90kHz 刻度」的换算（那是 `/10`，一秒会被算成 5ms），见下面 onVideoFrame 里的注释。
  function frameDurationMs(now, last){
    if(!last) return 33;
    var d=now-last;
    if(!(d>0)) return 5;
    if(d<5) return 5;
    if(d>100) return 100;
    return d;
  }

  // 时间轴：**按帧数推进，但被真实时间兜着**。
  //
  // 只用「到达时刻」当时间轴，成批到货时会一次跳几十毫秒；只用累加又会让每次抖动
  // 永久留在轴上。折中：按平滑后的帧时长累加，一旦落后真实时间超过 0.5 秒就对齐过去
  // （只往前对，保证单调递增）。
  function nextDts(now){
    var raw=frameDurationMs(now, mse.lastAt);
    mse.fdur = mse.fdur ? (mse.fdur*0.9 + raw*0.1) : raw;
    var dur=Math.round(mse.fdur);
    if(dur<10) dur=10;
    if(dur>100) dur=100;
    mse.lastAt=now;
    if(!mse.t0) mse.t0=now;
    mse.dts += dur*90;
    var abs=(now-mse.t0)*90;
    if(abs-mse.dts>450000){ mse.dts=abs; }
    return dur;
  }

  // ---------------------------------------------------------------- WebCodecs 路线
  //
  // **为什么要它**：MSE 那条路上我们能控的都控过了（时间轴、容器、队列，页面自检全部
  // 健康），剩下的不确定性都在「fMP4 容器 + Chrome 的解复用器」这一段。WebCodecs
  // 把这一段整个拿掉：一个访问单元一个 `EncodedVideoChunk`，Annex-B 原样进去。
  // 好处是**坏数据会通过 error 回调明确报错**（MSE 是安静地花屏），还能看到
  // `decodeQueueSize` 直接判断解码器跟不跟得上。
  //
  // 代价：它只在 secure context 里可用 —— 必须用 https://<ip>:8099 打开
  // （171 章起唯一通道就是 TLS，首次会有一次自签证书提示）。非 secure 时自动退回 MSE。
  var cvEl=document.getElementById('cv'), cctx=null;
  var wc=null, decMode='', wcTs=0, wcErr=0, wcFr=0, wcSince=0, wcRetry=0;

  function wcSupported(){
    try{
      // **不拿 isSecureContext 当闸门**：自签证书被「高级 → 继续前往」放行之后，
      // 各家 Chromium 对 isSecureContext 的判定并不一致，但 VideoDecoder 有没有挂到
      // window 上是确定的（不安全上下文里浏览器压根不给这个构造器）。真不支持时
      // configure() 会同步抛，startWebCodecs 自己会退回 MSE，不会白屏。
      return !!(window.VideoDecoder && window.EncodedVideoChunk);
    }catch(e){ return false; }
  }

  function stopWc(){
    if(wc && wc.dec){
      try{ wc.dec.close(); }catch(e){}
    }
    wc=null;
    decMode='';
    // **断线重连后必须重置 vShown**：output 回调里只有 !vShown 才会把画布
    // 重新显示、把「正在连接」提示收起来。stopWc 把 canvas 设成 none 却不置 0，
    // 重连后解码器照常吐帧，画布却一直是隐藏的 —— 又是一次「有声音没画面」。
    vShown=0;
    if(cvEl) cvEl.style.display='none';
  }

  /**
   * WebCodecs 起不来 / 不出画的统一出口。
   *
   * 171 章那个「`.then` 回调吞掉 configure 异常」已随同步建解码器消失（见 DEVLOG）。
   * 现在只剩两类原因：configure 真抛，或喂过帧却一帧不吐（173 章的裸 IDR 缺参数集）。
   * 原因一律用 `W ` 回传车机日志 —— 只打在浏览器控制台，现场一个字都看不到。
   */
  function wcFail(why){
    if(!wc) return;
    stopWc();
    console.log('webcodecs unavailable: '+why);
    // 只打在浏览器控制台等于没打：现场日志是车机这边的，得把原因送回去，
    // 否则下回还是只能靠猜「到底是不支持、configure 抛了、还是解码器不吐帧」。
    try{
      if(ws && ws.readyState===1)
        ws.send('W '+String(why).replace(/\s+/g,'_').substring(0,70));
    }catch(e){}
    if(wcRetry++ < 2){
      tip.textContent='画面正在恢复，请稍等…';
      tip.style.display='block';
      setTimeout(function(){
        if(wc || !vcfg || !startWebCodecs()) return;
        // 重建出来的解码器 needKey=1，本来要白等下一个 IDR（1~4 秒）。
        // 让服务端把缓存的那段完整 GOP 再发一遍，首帧就是 IDR —— 立刻起步，
        // 和页面第一次握手时的补发是同一套机制（172 章）。
        try{ if(ws && ws.readyState===1) ws.send('RQ'); }catch(e){}
      },600);
    }else{
      // 两次都不行就别耗着：MSE 在这条 HTTPS 页面上照样能用，至少能出画
      startMse();
    }
  }

  function wcCallbacks(my){
    return {
      output:function(frame){
        if(wc!==my){ try{frame.close();}catch(e){} return; }
        var w=frame.displayWidth||0, h=frame.displayHeight||0;
        if(w && h && (cvEl.width!==w || cvEl.height!==h)){
          cvEl.width=w; cvEl.height=h;
          cctx=null;
        }
        // **不要开低延迟画布选项**：它会把 2D canvas 直接交给合成器，硬件
        // VideoFrame 的 drawImage 拷贝还在 GPU 队列里就把 frame 归还了解码器 ——
        // 画面上就是一块块的残影/撕裂，而且解码器一声不响。
        if(!cctx){ cctx=cvEl.getContext('2d',{alpha:false}); }
        if(!cctx){
          // 拿不到 2D 上下文时旧代码把 drawImage 的异常吞掉，fr 照涨、画面却在原地 ——
          // 连「画面停滞」看门狗都会被骗过去。至少让车机日志看到原因。
          try{ frame.close(); }catch(e){}
          if(wc===my && !my.dead){ my.dead=1; wcFail('no 2d context'); }
          return;
        }
        try{ cctx.drawImage(frame,0,0); }catch(e){}
        try{ frame.close(); }catch(e){}
        my.fr++; wcFr++;
        my.lastFr=Date.now();
        // 真的出过画就把重建预算还回来：wcRetry 是全局累加的，不清零的话
        // 一次长会话里只要重建三次，之后任何一次抖动都会直接退到花屏的 MSE。
        if(my.fr===1) wcRetry=0;
        if(!vShown){
          vShown=1;
          cvEl.style.display='block';
          vv.style.display='none'; v.style.display='none';
          tip.style.display='none';
          setTimeout(checkAspect,300);
        }
      },
      error:function(e){
        my.err++; wcErr++;
        // **报错就必须重建，不能只置 needKey**。Chromium 的 VideoDecoder 进 error
        // 回调之后会变成不可 decode 的状态：此后每次 decode() 都抛，wcPush 的 catch
        // 又只把 needKey 置回 1 —— 每来一个 IDR 失败一次，wcfed/wcfr 永远停在原地。
        // 174 章现场：wcerr=1 之后 20 秒 wcfed=101、wcfr=97 一动不动，而服务端
        // 同期送了 827 帧、14 个关键帧。看门狗又因为条件是 fr===0（本次 fr=97）
        // 完全没救它。这里一次重建 + 让服务端补发 GOP，比等下一个 IDR 快得多。
        console.log('webcodecs error', e && e.message);
        if(wc===my && !my.dead){
          my.dead=1;
          wcFail('decoder error: '+(e && e.message ? e.message : 'unknown'));
        }
      }
    };
  }

  function startWebCodecs(){
    if(wc || !vcfg) return false;
    // fed / firstFed 是「到底喂进去过没有」的判据。等 IDR 那些秒里 fed=0 是**正常**的，
    // 不能拿它当解码器死了（172 章那个 5 秒兜底就是这么把 WebCodecs 反复杀掉的）。
    var my={dec:null, needKey:1, err:0, fr:0, fed:0, firstFed:0, dropped:0, over:0,
            born:Date.now(), avcc:1, lastFr:0, lastFed:0, decodeFail:0, badAu:0, dead:0};
    wc=my;
    decMode='wc';
    wcSince=Date.now();
    // **description 是这一章的关键**。浏览器模式下 AvcStream 把 AU 里的 SPS/PPS
    // 剥掉了（sinkWantsParams=false，本来是给 MSE 的 avcC 用的）。WebCodecs 没有
    // init segment：只给 codec 不给参数集，解码器会「收下 chunk、一帧不吐、也不报错」
    // —— 173 章现场重载后 wcfed 涨到 216、wcfr=0、wcerr=0，8 秒后被判死退到花屏的 MSE。
    // xcertplay 的 WebDisplays 正是 `description + 长度前缀样本`，照它配。
    var attempts=[
      {codec:vcfg.codec, description:vcfg.avcc, optimizeForLatency:true},
      // 个别老 WebView 不接受 description：退回原来的 Annex-B 原样喂，至少保留
      // 172 章那条能出画的路（第一次连接时流里自带参数集，它能起步）。
      {codec:vcfg.codec, optimizeForLatency:true, avc:{format:'annexb'}}
    ];
    for(var i=0;i<attempts.length;i++){
      var dec=null;
      try{
        // **同步建，不再等「能力探测」的 Promise**：部分车机 WebView 上它会挂起
        // 不 resolve，my.dec 一直是 null，期间的 IDR 全被静默丢掉。
        dec=new VideoDecoder(wcCallbacks(my));
        dec.configure(attempts[i]);
        my.dec=dec;
        my.avcc=(i===0)?1:0;
        return true;
      }catch(e){
        if(dec){ try{ dec.close(); }catch(ig){} }
        if(i===attempts.length-1){
          wcFail('configure: '+(e && e.message));
          return false;
        }
        console.log('webcodecs: description config rejected, retrying annexb');
      }
    }
    return false;
  }

  function wcPush(key, b){
    // **全程用局部的 my**：重建（wcFail）可能在 decode 的 error 回调里同步发生，
    // 那时全局 wc 已经是 null 了，再写 wc.xxx 只会抛 TypeError 把这一帧吞得更深。
    var my=wc;
    var dec=my && my.dec;
    if(!dec) return;
    if(my.needKey){
      if(!key) return;                 // 参考链没接上之前，P 图一律不喂
      my.needKey=0;
    }
    // 解码器实在跟不上（排队快到一秒）才丢整串等 IDR。
    // **这里和 MSE 不一样**：WebCodecs 没有我们手写的时间轴，队列堆积只是延迟，
    // 不会因为多送一张就花屏。早先按 8 帧就丢，反而是现场「偶尔卡一下」的来源
    // （日志里 wcdrop 每涨一次就白等一个 IDR）。再加两轮滞回，避开瞬时抖动。
    // 握手时服务端会补发整段 GOP（172 章），几百帧一次性到货，解码队列瞬间堆高是
    // **预期**的，不是「解码器跟不上」。建好解码器后的 2.5 秒里放宽阈值，否则
    // 回放会被自己的丢帧保护打断，页面又要白等下一个 IDR。之后恢复 24 帧的正常保护。
    var qLimit=(Date.now()-my.born<2500) ? 400 : 24;
    if(dec.decodeQueueSize>qLimit){
      if(++my.over>=2){
        my.over=0;
        my.dropped++;
        my.needKey=1;
        return;
      }
    }else{
      my.over=0;
    }
    var now=Date.now();
    if(now<=wcTs) now=wcTs+1;
    wcTs=now;
    var payload=b.subarray(2);
    try{
      // description 那条路用默认 avc 格式（4 字节长度前缀），Annex-B 得转一次；
      // 降级路（annexb）原样喂。toAvcc 和 MSE 用的是同一个函数，26 项字节测试钉着。
      if(my.avcc){
        var av=toAvcc(payload);
        if(!av){
          my.needKey=1;
          // 连着三帧连起始码都找不到 = 送来的字节根本不是 Annex-B，等 IDR 也等不来
          if(++my.badAu>=3 && !my.dead && wc===my){
            my.dead=1; wcFail('bad AU: no start code');
          }
          return;
        }
        payload=av;
      }
      dec.decode(new EncodedVideoChunk({
        type: key?'key':'delta',
        timestamp: now*1000,
        data: payload
      }));
      my.fed++;
      my.lastFed=Date.now();
      my.decodeFail=0; my.badAu=0;
      if(!my.firstFed) my.firstFed=Date.now();
    }catch(e){
      my.needKey=1;
      // decode() 连续抛 = 解码器已经不可恢复（error 回调之后就是这个状态）。
      // 只置 needKey 会让它每个 IDR 都失败一次，页面永远卡在最后一帧。
      if(++my.decodeFail>=3 && !my.dead && wc===my){
        my.dead=1;
        wcFail('decode threw: '+(e && e.message ? e.message : 'unknown'));
      }
    }
  }

  /** 有参数集了：优先 WebCodecs，不行再 MSE。 */
  function startVideo(){
    if(wc) return;
    if(wcSupported() && startWebCodecs()) return;
    startMse();
  }

  function onVideoFrame(b){
    var key=(b[1]&1)===1;
    // WebCodecs 那条路：**不建 MSE、不做 fMP4**，AU 原样交给解码器
    if(wc){ wcPush(key, b); return; }
    // init 之前只认关键帧，而且**只有真的收下了才清这个闸**：
    // 清早了（比如 MSE 还没建好就把关键帧丢掉）后面会从 P 图开始喂，
    // MediaSource 直接把这个片段丢掉 —— 画面黑着，且不报错。
    if(vKeyOnly && !key) return;
    if(!mse || !mse.buffer) return;
    var avcc=toAvcc(b.subarray(2));
    if(!avcc) return;
    if(!mse.ready){
      // init 还在路上：先攒着，updateend 之后按顺序一起塞
      if(mse.queue.length<120) mse.queue.push([avcc,key]);
      if(key) vKeyOnly=0;
      return;
    }
    if(key) vKeyOnly=0;
    var dur=nextDts(Date.now());
    // 记下每个关键帧在时间轴上的位置（秒）：「删旧缓冲」只能落在关键帧上，
    // 切在 P 图上就是从一张没有参考的图开始解 —— 花屏，一直到下一个 IDR
    if(key){
      mse.keys.push(mse.dts/90000);
      if(mse.keys.length>64) mse.keys.shift();
    }
    var at=mse.dts;
    var frag=mediaSegment(++mse.seq, avcc, key, at, dur*90);
    enqueueFrag(frag, avcc.length);
  }

  function enqueueFrag(frag, bytes){
    if(!mse || !mse.buffer) return;
    mse.queue.push(frag);
    mse.bytes+=(bytes||frag.length);
    if(mse.bytes>6*1024*1024){
      // 攒太多说明这条链路跟不上：丢掉、等下一个关键帧重来
      mse.queue.length=0;
      mse.bytes=0;
      vKeyOnly=1;
      try{ if(ws && ws.readyState===1) ws.send('K'); }catch(e){}
    }
    pumpMse();
  }

  // 追加缓冲。**一次最多 1.2MB**：一个 6MB 的 appendBuffer 要做一次大拷贝，
  // 主线程卡住的那几百毫秒里，后面的帧全在队列里排着 —— 表现就是「一顿一顿」。
  function pumpMse(){
    if(!mse || !mse.buffer || mse.buffer.updating) return;
    if(!mse.queue.length) return;
    var parts=[], size=0, guard=0;
    while(mse.queue.length && guard++<600){
      var it=mse.queue[0];
      if(!it || !it.length){ mse.queue.shift(); continue; }
      if(parts.length && size+it.length>1200*1024) break;
      mse.queue.shift();
      parts.push(it);
      size+=it.length;
    }
    if(!parts.length) return;
    try{
      mse.buffer.appendBuffer(concat(parts));
      mse.bytes=0;
      stat.ap++;
    }catch(e){
      mse.queue=parts.concat(mse.queue);
      if(e && e.name==='QuotaExceededError'){
        // 缓冲塞满了：把老数据切掉再试。**不清 MSE** —— 清一次就是黑屏一下
        stat.quota++;
        evictOld(3);
        return;
      }
      resetPlayback('append 失败');
    }
  }

  function onAppended(){
    if(!mse || !mse.buffer) return;
    if(!mse.ready){
      mse.ready=true;
      // init 进去了：把缓冲期间攒的帧一次性补上（那时还没时间轴，按 33ms 铺）
      var q=mse.queue;
      mse.queue=[];
      for(var i=0;i<q.length;i++){
        var it=q[i];
        mse.dts += 33*90;
        var frag=mediaSegment(++mse.seq, it[0], it[1], mse.dts, 33*90);
        mse.queue.push(frag);
      }
      mse.lastAt=Date.now();
      mse.t0=Date.now()-Math.round(mse.dts/90);
    }
    pumpMse();
    updateLiveEdge();
  }

  // 时间轴上「不晚于 t 的最后一个关键帧」，没有就 null
  function lastKeyBefore(t){
    if(!mse || !mse.keys.length) return null;
    var k=null;
    for(var i=0;i<mse.keys.length;i++){
      if(mse.keys[i]<=t) k=mse.keys[i]; else break;
    }
    return k;
  }

  // 把「当前播放位置之前 behind 秒、且落在关键帧上」的老数据删掉。
  // 绝不伸进正在播的那个 GOP：那里的关键帧是参考，删了就是花屏。
  function evictOld(behind){
    if(!mse || !mse.buffer || mse.buffer.updating) return;
    var b=vv.buffered;
    if(!b || !b.length) return;
    var cut=lastKeyBefore(vv.currentTime-behind);
    if(cut===null || cut<=b.start(0)+0.5) return;
    try{ mse.buffer.remove(0,cut); }catch(e){}
  }

  function updateLiveEdge(){
    if(!mse || !mse.buffer) return;
    var b=vv.buffered;
    if(!b || !b.length) return;
    var end=b.end(b.length-1);
    var lag=end-vv.currentTime;
    // **不加速。** 数据是按真实时间到货的，1.08x/1.15x 只会把缓冲抽干 →
    // 欠载 → 停一下 → 再抽干，画面一顿一顿（看起来就像花）。恒 1.0x。
    if(vv.playbackRate!==1){ try{ vv.playbackRate=1; }catch(e){} }
    // 只有真的积压到 2 秒才跳（正常延迟 0.3~0.8 秒），跳到离末端 0.3 秒处。
    // 跳到缓冲里的任意位置都行：浏览器会回退到它前面那个关键帧，而那个没被删。
    if(vShown && lag>2.0){
      stat.seek++;
      try{ vv.currentTime=Math.max(0,end-0.3); }catch(e){}
    }
    if(vv.paused){ vv.play().catch(function(){}); }
    // 缓冲超过 20 秒才裁（live 只留最近 10 秒）
    if(vv.currentTime>20){ evictOld(10); }
    if(!vShown && end>0){ vShown=1; tip.style.display='none'; setTimeout(checkAspect,300); }
    // 顺带报一次自检：**跟着「有数据」走**，不依赖定时器。个别车机 WebView 会把
    // 后台页面的 setInterval 压到一分钟一次，那几次日志就白丢了。
    if(!statAt || Date.now()-statAt>2000){ statAt=Date.now(); reportStat(); }
  }

  // ---------------------------------------------------------------- 页面自检
  // 每 2 秒把这些数报给服务端（它写进日志）：视频到底卡在哪一环，看这几个数就够。
  //
  // **前缀必须是 `P `，不能是 `T `** —— `T` 是触摸协议（`T <action> <x> <y>`），
  // 撞上去之后服务端会把它当触摸去 `toIntOrNull()`，失败就 return，日志里什么都没有
  // （第 166 章就是这样白丢了两轮日志）。
  // ap=追加次数 stall=播放器等数据 seek=我们跳了几次 quota=缓冲满 reset=重建 MSE
  var stat={ap:0,stall:0,seek:0,quota:0,reset:0}, statAt=0;
  vv.addEventListener('waiting',function(){ stat.stall++; },false);
  function reportStat(){
    // **只有「确实喂进去过、却一帧都不吐」才算解码器死了。**
    // 等 IDR 期间 fed=0 是正常状态：对端 3~15 秒才给一个关键帧（171 章实测约 3~6 秒），
    // 按「建好后 5 秒没输出」计时会把正在等关键帧的解码器反复杀掉；每次重建又把
    // needKey 置回 1 重新等，三次之后必然退到花屏的 MSE —— 172 章现场日志
    // dec=wc wcfr=0 → dec=none wcr=1/2/3 就是这个死循环。
    // 8 秒太长：真坏的时候用户要对着「正在连接…」干等 24 秒才退到画面（173 章现场）。
    // fed>8 已经排除「还在等 IDR」，喂过 8 帧却 3 秒一帧不吐就够判死了。
    if(wc && wc.fed>8 && wc.fr===0 && wc.firstFed && Date.now()-wc.firstFed>3000){
      wcFail('no output after '+wc.fed+' chunks (fmt='+(wc.avcc?'avcc':'annexb')+')');
    }
    // **已经出过画，却 8 秒不再吐帧，而且这期间还在不停喂帧** = 解码器/渲染卡死了。
    // 这条专门补 174 章的漏洞：上面那个判死条件写着 fr===0，可现场 fr=97，
    // 解码器报错后 wcfed/wcfr 停在 101/97 整整 20 秒，看门狗一次都没触发。
    // fr>0 排除「刚建好还等 IDR」，lastFed 在涨排除「上游本来就没帧」，两者合起来
    // 不会把 172 章那个「等 IDR 是正常状态」误判成故障。
    if(wc && wc.fr>0 && wc.lastFr && wc.lastFed && !wc.dead
       && Date.now()-wc.lastFr>8000 && Date.now()-wc.lastFed<3000){
      wc.dead=1;
      wcFail('stalled after '+wc.fr+' frames');
    }
    if(!ws || ws.readyState!==1) return;
    var b=vv.buffered, r='none';
    if(b && b.length){ r=b.start(0).toFixed(2)+'-'+b.end(b.length-1).toFixed(2)+'/'+b.length; }
    // d=解码器吐了多少 / 丢了多少：**这两个数才说明是不是解码器在丢帧**
    var tf=0, df=0;
    try{
      if(vv.getVideoPlaybackQuality){
        var q=vv.getVideoPlaybackQuality();
        tf=q.totalVideoFrames||0; df=q.droppedVideoFrames||0;
      }
    }catch(e){}
    try{
      var dec=decMode||'none';
      var vwid=wc?((cvEl&&cvEl.width)||0):(vv.videoWidth||0);
      var wcinfo=wc?(' wcfr='+wc.fr+' wcfed='+wc.fed+' wcerr='+wc.err+' wcdrop='+wc.dropped
                     +' wcr='+wcRetry+' fmt='+(wc.avcc?'avcc':'annexb')
                     +' wclast='+(wc.lastFr?((Date.now()-wc.lastFr)/1000).toFixed(1):'-'))
                   :(' wcr='+wcRetry);
      ws.send('P dec='+dec+' sec='+(window.isSecureContext?1:0)
        +' ws='+(location.protocol==='https:'?'wss':'ws')
        +' ready='+(mse&&mse.ready?1:0)+' ap='+stat.ap+' stall='+stat.stall
        +' seek='+stat.seek+' quota='+stat.quota+' reset='+stat.reset
        +' q='+(mse?mse.queue.length:0)+' vw='+vwid
        +' t='+(vv.currentTime||0).toFixed(2)+' d='+tf+'/'+df+' buf='+r+wcinfo);
    }catch(e){}
  }
  setInterval(reportStat,2000);

  function resetPlayback(why){
    stat.reset++;
    stopMse();
    tip.textContent='画面中断（'+why+'），正在重连…';
    tip.style.display='block';
    setTimeout(function(){ if(!mse) startMse(); },800);
  }

  // ---------------------------------------------------------------- 控制通道
  function onText(s){
    if(s.substring(0,3)==='CFG'){
      var a=s.split(' ');
      picW=parseInt(a[1],10)||1920; picH=parseInt(a[2],10)||880;
      rate=parseInt(a[3],10)||44100; ch=parseInt(a[4],10)||2;
      // 声音一律由这里放：车机那一路在浏览器模式下一律静音
      // （同一份 PCM 两个播放器 = 几十毫秒的差 = 回声）
      if(pendingSound && ws){
        ws.send('S'); pendingSound=0;
      }
      // 首次把视口尺寸报上去（只进日志，服务端不用它算尺寸）
      sendViewport();
      // 画面不在这里起：等二进制「视频参数集」帧到了才建 MSE
      // （没有 SPS/PPS 就没有 init segment，建了也是一块黑）
      if(!vcfg){
        tip.textContent='正在连接…';
        tip.style.display='block';
      } else {
        startVideo();
      }
    } else if(s==='ARESET'){
      // 服务端说「音频换格式了 / 断了很久」：把环形缓冲清掉，从下一个数据块重新开始。
      // 留着旧的那半截，播放头会一直在追一个已经不存在的时间轴 —— 听感就是
      // 「切换采样率之后卡好几秒」。
      dropAudio();
    } else if(s==='VRESET'){
      // 服务端那条链路跟不上，整段丢了视频：清掉缓冲，从下一个关键帧重来
      if(wc){
        wc.needKey=1;
      } else {
        stopMse();
        vKeyOnly=1;
        if(vcfg) startMse();
      }
    } else if(s.substring(0,4)==='BUSY'){
      // 同一时刻只允许一个浏览器：另一个页面在放画面
      busyTries++;
      if(busyTries<=3){
        tip.textContent='已有另一个浏览器在连接，正在重试…';
        tip.style.display='block';
        setTimeout(function(){ if(ws && ws.readyState===1) ws.send('H'); },1500);
      } else {
        // 明说原因：多一个观众就要多编一路、多占一倍带宽，做不到「不额外消耗」
        tip.textContent='已有一个浏览器在播放。\n同一时刻只能一个页面观看：多一路就要多编码一次、多占一倍带宽。\n请先关闭那个页面，再刷新这里。';
        tip.style.display='block';
      }
    } else if(s==='BYE'){
      // 车机（手机端）那块屏上按了「断开」
      stopMse();
      stopWc();
      vv.style.display='none'; v.style.display='none';
      tip.textContent='已在车机上断开。\n到车机上点「重连」重新连接。';
      tip.style.display='block';
      dropAudio();
      // 告诉服务端「我不占画面了」：否则这一路还挂在 videoClient 上，
      // 另一个浏览器连上来会被 BUSY 挡住，而屏幕上什么提示也没有
      try{ if(ws && ws.readyState===1) ws.send('IDLE'); }catch(ig){}
    } else if(s==='GO'){
      // 车机那边按了「重连」：整页重来最干脆 —— SDP、RTC、MJPEG 连接全部重建，
      // 比在这里修修补补可靠（重连本来就是「出问题了」时按的）
      try{ location.reload(); }catch(err){ try{ location.href=location.href; }catch(ig){} }
    } else if(s==='QUIT'){
      // 车机那边退出浏览器模式了：画面留着也没意义
      stopMse();
      stopWc();
      vv.style.display='none'; v.style.display='none';
      tip.textContent='已在车机上退出浏览器模式。';
      tip.style.display='block';
      dropAudio();
      try{ window.close(); }catch(ign){}
    }
  }
  var wsFail=0;
  // 只剩一条 HTTPS（8099）通道，scheme 写死 wss：留着按协议判断的分支只会让人
  // 以为明文那条还在。170 章那个「https 页面发明文 WS 被当混合内容掐掉」就是代价。
  function wsScheme(){ return 'wss://'; }
  function openWs(){
    if(!window.WebSocket){
      tip.textContent='这个浏览器没有 WebSocket，用不了。';
      tip.style.display='block';
      return;
    }
    try{ ws=new WebSocket(wsScheme()+location.host+'/ws'); }
    catch(e){
      ws=null;
      tip.textContent='正在连接车机…';
      tip.style.display='block';
      setTimeout(function(){ if(!ws) openWs(); },600);
      return;
    }
    ws.binaryType='arraybuffer';
    // `H2`：这一版页面的握手。服务端见到裸 `H` 就知道对面是旧页面（老版本只发 H），
    // 会回一条 GO 让它整页重载 —— 升级 App 之后浏览器里那个标签页就是这么自愈的。
    // 握手带上**页面自己的构建戳**（编译时写死）。服务端拿它和 App 的构建戳比 ——
    // 不一致就说明这个标签页跑的是更新前那份脚本（覆盖安装不会让页面重载），
    // 回一条 GO 让它整页重来。靠「页面发不发 RTC/MJ」猜版本太脆，第 162 章栽过一次。
    ws.onopen=function(){ started=1; wsFail=0; ws.send('H2 ${Ver.STAMP}'); };
    ws.onmessage=function(e){
      if(typeof e.data==='string'){ onText(e.data); return; }
      // 二进制帧第一个字节是类型：0 = PCM，1 = 视频参数集，2 = 视频帧
      var b=new Uint8Array(e.data);
      if(b.length<1) return;
      if(b[0]===0) onPcm(e.data);
      else if(b[0]===1) onVideoConfig(b);
      else if(b[0]===2) onVideoFrame(b);
    };
    ws.onclose=function(){
      ws=null;
      wsFail++;
      // wss 连不上多半不是网络问题，而是证书例外没覆盖到 WebSocket：
      // 光写「正在重试」用户会一直等。给一句能照做的话。
      if(location.protocol==='https:' && wsFail>=3){
        tip.textContent='wss 连不上车机。\n先回到证书提示页点「高级 → 继续前往」，再刷新本页；\n地址请照抄首页那条 https://…:8099（明文 http 那条已经删了）。';
        tip.style.display='block';
      }
      dropAudio();
      // 链路断了画面也断了：清掉缓冲，重连后从头再来。
      // 600ms 别再等 1.5 秒：刷新 / 切后台回来那一瞬间的空窗，用户看到的就是
      // 「显示到一半提示连接中断」。服务端 H2 会立刻补发参数集 + 整段 GOP。
      stopMse();
      stopWc();
      setTimeout(function(){ if(!ws) openWs(); },600);
    };
    ws.onerror=function(){};
  }

  function sameBytes(a,b){
    if(!a || !b || a.length!==b.length) return false;
    for(var i=0;i<a.length;i++) if(a[i]!==b[i]) return false;
    return true;
  }

  // 视频参数集：`[1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]`
  function onVideoConfig(b){
    if(b.length<8) return;
    var w=(b[1]<<8)|b[2], h=(b[3]<<8)|b[4];
    var sn=(b[5]<<8)|b[6];
    if(sn<=0 || 7+sn+2>b.length) return;
    var sps=b.subarray(7,7+sn);
    var at=7+sn;
    var pn=(b[at]<<8)|b[at+1];
    if(pn<=0 || at+2+pn>b.length) return;
    var pps=b.subarray(at+2,at+2+pn);
    picW=w; picH=h;
    // 服务端每张关键帧都会补发一次参数集；**完全一样就别重建 MSE**
    // （重建会把正在放的画面清掉，看起来就是「每隔几秒黑一下」）
    if(vcfg && vcfg.w===w && vcfg.h===h && sameBytes(vcfg.sps,sps) && sameBytes(vcfg.pps,pps)){
      // **断线重连后必须重新起步**：onclose 里 stopWc()/stopMse() 把解码器和
      // MediaSource 都清了，而服务端补发回来的参数集和原来一模一样。以前这里直接
      // return，页面就再也不会调用 startVideo() —— 表现是「有声音、没画面」，
      // 直到用户手动刷新整页。参数集没变只是不必重建 MSE 的 init segment，
      // 不等于解码器还在。
      if(!wc && !mse) startVideo();
      return;
    }
    vcfg={w:w,h:h,sps:sps,pps:pps,
          codec:'avc1.'+hex2(sps[1])+hex2(sps[2])+hex2(sps[3]),
          avcc:avcC(sps,pps)};
    startVideo();
  }

  // ---------------------------------------------------------------- 全屏
  // 车机浏览器多半还留着地址栏/标签栏，占掉一条屏幕。全屏 API 各家前缀不一，
  // 逐个试一遍；一个都没有就静默不动（不影响看画面）。
  var fsBtn=document.getElementById('fs'), fsIdle=0;
  function fsElement(){
    return document.fullscreenElement || document.webkitFullscreenElement
        || document.webkitCurrentFullScreenElement || document.msFullscreenElement;
  }
  function fsToggle(e){
    if(e){
      if(e.preventDefault) e.preventDefault();
      if(e.stopPropagation) e.stopPropagation();
    }
    var el=document.documentElement;
    try{
      if(fsElement()){
        var ex=document.exitFullscreen||document.webkitExitFullscreen
              ||document.webkitCancelFullScreen||document.msExitFullscreen;
        if(ex) ex.call(document);
      } else {
        var rq=el.requestFullscreen||el.webkitRequestFullscreen
              ||el.webkitRequestFullScreen||el.msRequestFullscreen;
        if(rq) rq.call(el);
      }
    }catch(err){}
    fsWake();
  }
  function fsLabel(){
    // 全屏之后**不显示这个按钮**：浏览器自己会带退出方式（返回手势 / Esc / 悬浮条），
    // 再压一个按钮在画面角上纯属多余
    var on=!!fsElement();
    fsBtn.innerHTML = on ? '' : '全屏';
    fsBtn.style.display = on ? 'none' : '';
  }
  // 尽量自动进全屏：加载时就试一次（多数浏览器会因为没有用户手势而拒绝，静默失败），
  // 真正的机会是**第一次触摸/点击**——那是一次合法手势，在 onDown 里再试。
  function fsAuto(){
    if(autoFs===0) return;      // 面板里关掉了「自动全屏」
    if(fsElement()) return;
    try{
      var el=document.documentElement;
      var rq=el.requestFullscreen||el.webkitRequestFullscreen
            ||el.webkitRequestFullScreen||el.msRequestFullscreen;
      if(rq) rq.call(el);
    }catch(err){}
  }
  function fsWake(){
    fsBtn.className='on';
    fsIdle=Date.now();
    setTimeout(function(){
      // 4 秒没人碰就淡下去，但不会完全消失（不然用户找不到）
      if(Date.now()-fsIdle>=3900) fsBtn.className='';
    },4000);
  }
  // 按下只负责「别让这次点击传回手机」；**切换只挂在 click 上** ——
  // 两个事件都切会一开一合（pointerdown 进全屏、click 又退出来）
  function fsStop(e){ if(e && e.stopPropagation) e.stopPropagation(); fsWake(); }
  fsBtn.addEventListener('pointerdown',fsStop,false);
  fsBtn.addEventListener('touchstart',fsStop,false);
  fsBtn.addEventListener('mousedown',fsStop,false);
  fsBtn.addEventListener('click',fsToggle,false);
  document.addEventListener('fullscreenchange',fsLabel,false);
  document.addEventListener('webkitfullscreenchange',fsLabel,false);
  document.addEventListener('msfullscreenchange',fsLabel,false);
  fsWake();
  fsAuto();

  // ---------------------------------------------------------------- 比例与视口
  // 画面是手机的镜像，浏览器窗口是车机那块屏 —— 比例对不上就留黑边。
  //
  // 处理方式很简单：页面自己算比例、自己提示，**按钮直接切「投屏画面」的两档**
  // （缩放分辨率 / 屏幕分辨率），点了由服务端改档并重连。
  //
  // 这里**不按视口算尺寸**：页面的 innerWidth/Height 是 CSS 像素（dp），
  // 车机屏 1272×2772 报出来只有 363×792，当尺寸用会发一个量级错误的值给手机端
  // （第 150 章 362×624 那个事故）。尺寸只有那两档，别自创。
  //
  // 提示**只在全屏时**出现：不全屏时视口还被地址栏占着，算出来更难看，
  // 而且用户此刻在挑地址、操作浏览器，弹这条只会碍事。
  var aspEl=document.getElementById('asp'), aspText=document.getElementById('aspText');

  function sendViewport(){
    if(!ws || ws.readyState!==1) return;
    // **报物理像素**：CSS 像素是 dp，车机屏 1272×2772 报出来只有 363×792，
    // 当尺寸用会发出一个量级错误的值（第 150 章 362×624 那个事故）
    var dpr=window.devicePixelRatio||1;
    var w=Math.round((window.innerWidth||0)*dpr);
    var h=Math.round((window.innerHeight||0)*dpr);
    if(!w || !h) return;
    // 最后一位：1 = 全屏。服务端只采纳全屏那一份（不全屏时地址栏还占着几百像素）
    ws.send('VW '+w+' '+h+' '+(fsElement()?1:0));
  }

  function hideAspect(){ if(aspEl) aspEl.style.display='none'; }

  function checkAspect(){
    if(noAspectTip) return;
    if(!fsElement()){ hideAspect(); return; }   // 只认全屏
    // 还没出画时比的是默认值，没意义：`vShown` 在首帧真正上屏时置位
    if(!vShown) return;
    var fs=frameSize();
    if(!fs[0] || !fs[1]) return;
    var vw=window.innerWidth||0, vh=window.innerHeight||0;
    if(!vw || !vh) return;
    var ar=fs[0]/fs[1], br=vw/vh;
    // 相对差 5% 以内肉眼基本看不出黑边，不值得打扰用户
    if(Math.abs(ar-br)/br < 0.05){ hideAspect(); aspShown=0; return; }
    // 同一个视口只提示一次；转屏 / 重新进全屏换了视口可以再提示一次
    var key=vw+'x'+vh;
    if(aspShown===key) return;
    aspShown=key;
    var flip=(ar>=1)!==(br>=1);
    aspText.innerHTML='画面 '+fs[0]+'×'+fs[1]+'（'+ar.toFixed(2)+':1）与浏览器 '
        + vw+'×'+vh+'（'+br.toFixed(2)+':1）比例不同，'
        + (ar>br?'上下':'左右')+'会留黑边'
        + (flip ? '；方向也相反，先改车机上的「屏幕方向」更有效' : '')
        + '。可以换个「投屏画面」档试试：';
    aspEl.style.display='block';
  }

  function aspPick(scaled){
    return function(e){
      if(e){ if(e.preventDefault) e.preventDefault(); if(e.stopPropagation) e.stopPropagation(); }
      sendSizeMode(scaled);
      aspText.innerHTML='已切到'+(scaled?'缩放分辨率':'屏幕分辨率')+'，正在重连…';
      setTimeout(function(){ location.reload(); },9000);
    };
  }
  function sendSizeMode(scaled){
    try{ if(ws && ws.readyState===1) ws.send('SZ '+(scaled?'0':'1')); }catch(ig){}
  }
  function aspIgnore(e){
    if(e){ if(e.preventDefault) e.preventDefault(); if(e.stopPropagation) e.stopPropagation(); }
    // 只关掉这一次：同一个视口不再提，转屏 / 重新全屏（视口变了）还会提
    hideAspect();
  }
  function aspNo(e){
    if(e){ if(e.preventDefault) e.preventDefault(); if(e.stopPropagation) e.stopPropagation(); }
    noAspectTip=1;
    try{ localStorage.setItem('cmNoAspectTip','1'); }catch(ig){}
    hideAspect();
  }
  function aspStop(e){ if(e && e.stopPropagation) e.stopPropagation(); }
  var aspScaleEl=document.getElementById('aspScale'),
      aspScreenEl=document.getElementById('aspScreen'),
      aspIgEl=document.getElementById('aspIg'),
      aspNoEl=document.getElementById('aspNo');
  aspEl.addEventListener('pointerdown',aspStop,false);
  aspEl.addEventListener('touchstart',aspStop,false);
  aspEl.addEventListener('mousedown',aspStop,false);
  aspScaleEl.addEventListener('click',aspPick(true),false);
  aspScreenEl.addEventListener('click',aspPick(false),false);
  aspIgEl.addEventListener('click',aspIgnore,false);
  aspNoEl.addEventListener('click',aspNo,false);

  // 全屏 / 转屏 / 缩放：视口一变就重新报一次（日志用），并重算提示
  function onViewportChanged(){
    sendViewport();
    setTimeout(checkAspect,350);
  }
  window.addEventListener('resize',onViewportChanged,false);
  window.addEventListener('orientationchange',onViewportChanged,false);
  document.addEventListener('fullscreenchange',onViewportChanged,false);
  document.addEventListener('webkitfullscreenchange',onViewportChanged,false);
  // 首帧尺寸出来之后才有「画面比例」可比
  vv.addEventListener('loadedmetadata',function(){ setTimeout(checkAspect,300); },false);

  // ---------------------------------------------------------------- 首次点击
  // 浏览器的自动播放策略：没有一次用户手势，`vv.play()` 会被拒、AudioContext 是
  // suspended。表现就是「打开后黑屏、也没声音，点一下才对」。与其让人对着黑屏猜，
  // 不如一开始就铺一层灰底写清楚「点一下」—— 点完它自己消失，并顺手把全屏也进了。
  var tapEl=document.getElementById('tap');
  function tapStart(e){
    if(e){ if(e.preventDefault) e.preventDefault(); if(e.stopPropagation) e.stopPropagation(); }
    if(tapEl){ tapEl.style.display='none'; }
    fsAuto();
    unlockAudio();
    // 有的车机浏览器首帧仍被策略挡住，手势里再 play 一次就好
    try{ if(vv.srcObject && vv.play){ vv.play(); } }catch(ig){}
  }
  if(tapEl){
    // **只挂 click**：`requestFullscreen` 要的是「用户激活」，而部分车机 WebView
    // 只认 click，不认 pointerdown —— 现场就是「点了有声音、全屏还得再点一次」。
    tapEl.addEventListener('pointerdown',function(e){
      if(e && e.stopPropagation) e.stopPropagation();
    },false);
    tapEl.addEventListener('click',tapStart,false);
  }

  // ---------------------------------------------------------------- 小设置面板
  // 这几个开关只影响本页，存在 localStorage 里。**「编码格式」是只读的**：
  // 对端编的就是 H.264，`0x18007` 里也没有编解码协商位，给个 H.265 选项只会
  // 变成「选了没反应」——不如把真实情况写出来。
  var gearEl=document.getElementById('gear'), cfgEl=document.getElementById('cfg');
  var cfgFsEl=document.getElementById('cfgFs'), cfgFpsEl=document.getElementById('cfgFps');
  var autoFs=1, fpsMark=0, fpsShown=0, fpsAt=0;
  try{
    autoFs = localStorage.getItem('cmAutoFs')==='0' ? 0 : 1;
  }catch(ig){}

  function cfgPaint(){
    if(cfgFsEl){ cfgFsEl.innerHTML = autoFs ? '开' : '关'; }
  }
  function cfgToggle(e){
    if(e){ if(e.stopPropagation) e.stopPropagation(); }
    if(cfgEl){
      cfgEl.style.display = (cfgEl.style.display==='block') ? 'none' : 'block';
    }
    if(gearEl){ gearEl.className='on'; }
  }
  function cfgAutoFs(e){
    if(e){ if(e.stopPropagation) e.stopPropagation(); }
    autoFs = autoFs ? 0 : 1;
    try{ localStorage.setItem('cmAutoFs', autoFs?'1':'0'); }catch(ig){}
    cfgPaint();
  }
  if(gearEl){
    gearEl.addEventListener('pointerdown',function(e){
      if(e && e.stopPropagation) e.stopPropagation();
    },false);
    gearEl.addEventListener('click',cfgToggle,false);
  }
  if(cfgEl){
    cfgEl.addEventListener('pointerdown',function(e){
      if(e && e.stopPropagation) e.stopPropagation();
    },false);
  }
  if(cfgFsEl){ cfgFsEl.addEventListener('click',cfgAutoFs,false); }
  cfgPaint();

  // 实测帧率：**这是判断「卡在浏览器还是编码」的那把尺**。
  // RTC 用 `getVideoPlaybackQuality().totalVideoFrames` 的增量（真正被解出来并
  // 送去显示的帧数，比任何 stats 都实在）；MJPEG 数 onload 次数。
  // 服务端日志里有 outbound-rtp fps —— 两边一比就知道谁在掉。
  function tickFps(){
    var now=Date.now();
    var n=0;
    if(vv.getVideoPlaybackQuality){
      n=vv.getVideoPlaybackQuality().totalVideoFrames||0;
    } else if(vv.webkitDecodedFrameCount){
      n=vv.webkitDecodedFrameCount;
    }
    if(fpsAt>0 && now>fpsAt){
      var dt=(now-fpsAt)/1000;
      if(dt>0){ fpsShown=Math.round((n-fpsMark)/dt); }
    }
    fpsMark=n; fpsAt=now;
    if(cfgFpsEl && cfgEl && cfgEl.style.display==='block'){
      cfgFpsEl.innerHTML = (fpsShown>0) ? (fpsShown+' fps') : '—';
    }
    setTimeout(tickFps, 1000);
  }
  setTimeout(tickFps, 1500);

  bindTouch();
  openWs();
  // 看门狗：8 秒还没有参数集就明说卡在哪，别让用户对着黑屏猜
  setTimeout(function(){
    if(!vcfg && !mse){
      tip.textContent='还没收到画面参数 —— 确认车机上正在投屏。';
      tip.style.display='block';
    }
  },8000);

  // 刷新 / 关标签页时把解码器还回去：不 close 的话浏览器要等一会儿才回收硬件解码器
  // 实例，新页面紧接着 configure 常常直接抛 —— 正是 wcFail 里那个坑的成因。
  window.addEventListener('pagehide', function(){
    try{ stopWc(); stopMse(); dropAudio(); }catch(e){}
  });
})();
</script>
</body></html>
""".trimIndent()
    }
}
