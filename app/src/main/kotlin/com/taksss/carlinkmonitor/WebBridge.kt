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
     * 同一时刻只服务一个浏览器：`RtcVideo` 只有一条视频轨、一个 PeerConnection，
     * 第二个页面连上来会把第一个顶掉（`answer()` 开头就 closePeer），两边都黑。
     * 与其互相踢，不如明确告诉后来者「已经有一个在用了」。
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
        val t = Thread({ acceptLoop() }, "carlinkmonitor-web-accept")
        t.isDaemon = true
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        t.start()
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        closeQuietly(server)
        server = null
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
            w.sendBinary(pcm, off, len)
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

    private fun acceptLoop() {
        var ss: ServerSocket? = null
        try {
            ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            server = ss
            AppLog.i("WEB", "Browser mode listening on $port (this device's LAN address)")
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot listen on $port: " + t.javaClass.simpleName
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

        @Volatile
        var soundOn = false

        /** 被 BUSY 挡下的那一路：既不推画面也不推音频。 */
        @Volatile
        var blocked = false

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
                        if (ctrl.isEmpty() && audio.isEmpty()) {
                            qLock.wait(500)
                        }
                        f = when {
                            ctrl.isNotEmpty() -> ctrl.removeFirst()
                            audio.isNotEmpty() -> audio.removeFirst()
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
                // 页面重试用尽，请求切 MJPEG（服务端会把解码器和帧泵换回来）
                s == "MJ" -> {
                    AppLog.w("WEB", "Page asked for MJPEG: switching this session over")
                    listener.onNeedMjpegFallback()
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
                // trickle 候选：`IC <mid>|<mline index>|<candidate>`。
                // 用竖线分隔是因为 candidate 本身带空格（`typ host generation 0`）。
                s.startsWith("IC ") -> {
                    val p = s.substring(3).split('|', limit = 3)
                    if (p.size < 3) {
                        return
                    }
                    val index = p[1].toIntOrNull() ?: 0
                    listener.onRtcCandidate(p[0], index, p[2])
                }
                // RTC 信令：`RTC <offer sdp 原文>`
                s.startsWith("RTC ") -> {
                    val offer = s.substring(4)
                    val ans = try {
                        listener.onRtcOffer(offer)
                    } catch (t: Throwable) {
                        AppLog.w("WEB", "RTC signalling failed: " + t.javaClass.simpleName)
                        null
                    }
                    if (ans != null) {
                        videoClient = this
                        sendText("ANS " + ans)
                    } else {
                        // MJ = 「这台机器这一轮只能走 MJPEG 了」。服务端会同时把解码器
                        // 挪回 SurfaceView 并起帧泵，所以页面切过去**真的能看到画面**，
                        // 而不是对着一块黑 <img> 等。
                        sendText("MJ")
                    }
                }
                // 页面准备好了，要一份配置
                s == "H" -> {
                    val other = videoClient
                    if (other != null && other !== this) {
                        AppLog.w("WEB", "Rejecting a second browser: one is already playing")
                        // 挡住之后连音频也不能给：否则第二个页面对着提示文案在放同一份声音
                        blocked = true
                        soundOn = false
                        sendText("BUSY")
                        return
                    }
                    val fmt = listener.audioFormat()
                    val pic = listener.pictureSize()
                    sendText("CFG " + pic[0] + " " + pic[1] + " " + fmt.getOrElse(0) { 0 }
                            + " " + fmt.getOrElse(1) { 2 } + " "
                            + (if (listener.rtcReady()) 1 else 0))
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

    private fun frameOf(op: Int, data: ByteArray, off: Int, len: Int): ByteArray {
        val head: ByteArray = when {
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
        val f = ByteArray(head.size + len)
        System.arraycopy(head, 0, f, 0, head.size)
        System.arraycopy(data, off, f, head.size, len)
        return f
    }

    private var droppedAudio = 0L

    companion object {
        /** 8099：避开 CarLife 自己那七个端口（7240/8240/9240…）。 */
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
  #vv,#v{position:absolute;left:0;top:0;width:100%;height:100%;object-fit:contain;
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
  <img id="v" alt="">
  <div id="tip">正在连接…</div>
  <div id="fs">全屏</div>
  <div id="asp"><span id="aspText"></span><br>
    <span class="b" id="aspScale">缩放分辨率</span><span class="b" id="aspScreen">屏幕分辨率</span><span class="b" id="aspIg">忽略</span><span class="b" id="aspNo">不再提醒</span>
  </div>
  <div id="gear">⚙</div>
  <div id="cfg">
    <div class="r"><span class="k">自动全屏</span><span class="v tap" id="cfgFs">开</span></div>
    <div class="r"><span class="k">视频通道</span><span class="v tap" id="cfgCh">自动</span></div>
    <div class="r"><span class="k">编码格式</span><span class="v" id="cfgCodec">H.264</span></div>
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

  var ws=null, pc=null, mode='', rtcOk=0, picW=1920, picH=880;
  var rate=44100, ch=2, pendingSound=0, started=0, busyTries=0;
  // noAspectTip：用户点过「不再提醒」，记在本地（车机浏览器一般支持 localStorage）
  var noAspectTip=0, aspShown=0;
  try{ if(localStorage.getItem('cmNoAspectTip')==='1') noAspectTip=1; }catch(e){}

  // ---------------------------------------------------------------- 坐标换算
  // 画面按 object-fit:contain 铺，左右/上下会有黑边，那部分不算画面
  function frameSize(){
    if(mode==='rtc' && vv.videoWidth) return [vv.videoWidth, vv.videoHeight];
    if(mode!=='rtc' && v.naturalWidth) return [v.naturalWidth, v.naturalHeight];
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
    "const MIN_T=0.08,MAX_T=0.30,STEP_T=0.04,LIMIT=0.60;",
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
    "    const pcm=new Int16Array(m.pcm),frames=(pcm.length/s.ch)|0;",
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
    // 正路：整块转交给音频线程，主线程一个采样都不碰
    if(anode){
      try{ anode.port.postMessage({rate:rate, ch:ch, pcm:ab}, [ab]); }catch(e){}
      return;
    }
    if(!legacy || !actx) return;
    var i16=new Int16Array(ab), n=(i16.length/ch)|0;
    for(var k=0;k<n;k++){
      var v=0;
      for(var c=0;c<ch;c++) v+=i16[k*ch+c];
      feed(v/ch/32768);
    }
  }

  // ---------------------------------------------------------------- 画面
  function startMjpeg(){
    if(mode==='mjpeg') return;
    mode='mjpeg';
    if(pc){ try{ pc.close(); }catch(e){} pc=null; }
    vv.style.display='none';
    v.style.display='block';
    v.src='/stream?t='+Date.now();
    tip.textContent='正在连接…';
  }
  function startRtc(){
    if(mode==='rtc' || pc) return;
    try{ pc=new RTCPeerConnection({iceServers:[]}); }catch(e){ startMjpeg(); return; }
    try{ pc.addTransceiver('video',{direction:'recvonly'}); }catch(e){}
    pc.ontrack=function(ev){
      if(rtcWatch){ clearTimeout(rtcWatch); rtcWatch=0; }
      var st=(ev.streams && ev.streams[0]) || new MediaStream([ev.track]);
      try{ vv.srcObject=st; }catch(e){}
      if(vv.play) vv.play();
      mode='rtc';
      vv.style.display='block'; v.style.display='none';
      tip.style.display='none';
    };
    pc.onconnectionstatechange=function(){
      var st=pc && pc.connectionState;
      if(st!=='failed' && st!=='closed') return;
      rtcFail();
    };
    // **候选必须双向走**：offer 里带候选只在我们这边 gathering 正常时才成立，
    // 个别车机 WebView 的 gathering 直接不跑，那份 offer 一个候选都没有，
    // 服务端就永远不知道浏览器的地址 —— 表现是「打开后一直黑屏」（第 151 章）。
    // 所以每条候选单独送一份，服务端缓存着等 PeerConnection 建好再加。
    pc.onicecandidate=function(ev){
      if(!ev || !ev.candidate) return;
      var c=ev.candidate;
      try{
        ws.send('IC '+(c.sdpMid||'0')+'|'+(c.sdpMLineIndex==null?0:c.sdpMLineIndex)
                +'|'+c.candidate);
      }catch(e){}
    };
    pc.createOffer().then(function(o){
      return pc.setLocalDescription(o);
    }).then(function(){
      waitIce(0);
    }).catch(function(){ startMjpeg(); });
    // **看门狗**：4 秒还没出画就自己判失败。ICE 从连不上到超时是 15 秒，
    // 干等就是半分钟黑屏（现场日志里就是这样：11:54:11 开始、11:54:26 才 FAILED）；
    // 局域网里建链正常只要几十毫秒，4 秒还没起来基本就是起不来了。
    if(rtcWatch){ clearTimeout(rtcWatch); }
    rtcWatch=setTimeout(function(){ rtcWatch=0; if(mode!=='rtc') rtcFail(); },4000);
  }
  var rtcTries=0, rtcWatch=0;
  function closePc(){ if(pc){ try{ pc.close(); }catch(e){} pc=null; } }
  // 连不上先自己重试**一次**就退回 MJPEG —— 再多的重试也只是让黑屏时间翻倍。
  // 只有「已经出过画再断」才值得整页重来（那样才可能恢复硬件直通）。
  function rtcFail(){
    if(rtcWatch){ clearTimeout(rtcWatch); rtcWatch=0; }
    if(mode==='rtc'){
      closePc();
      tip.textContent='连接断开，正在重连…';
      tip.style.display='block';
      setTimeout(function(){ location.reload(); },1500);
      return;
    }
    closePc();
    rtcTries++;
    if(rtcTries<=1){
      tip.textContent='正在连接…';
      tip.style.display='block';
      setTimeout(startRtc,250);
    } else {
      // 重试用尽：请服务端把解码器挪回 SurfaceView 并起帧泵，然后再切 MJPEG。
      // 直接 `startMjpeg()` 会是一块黑 —— 浏览器模式下解码器解在纹理上，
      // SurfaceView 什么都没有，`/stream` 抓到的自然是黑帧（用户报的「有时黑屏」）。
      tip.textContent='画面连接失败，正在切换到兼容模式…';
      tip.style.display='block';
      try{ if(ws && ws.readyState===1) ws.send('MJ'); }catch(err){}
      setTimeout(function(){ startMjpeg(); },800);
    }
  }
  function AppLogLine(s){ /* 页面没有日志面板，占位保持语义清晰 */ }

  function waitIce(n){
    if(!pc) return;
    // 最多等 600ms：候选已经改成逐条 trickle（见 pc.onicecandidate），
    // 没必要为了「集齐再发」白等两秒 —— 用户看到的是「点开浏览器两秒黑屏」。
    if(pc.iceGatheringState==='complete' || n>12){
      try{ ws.send('RTC '+(pc.localDescription?pc.localDescription.sdp:'')); }
      catch(e){ startMjpeg(); }
      return;
    }
    setTimeout(function(){ waitIce(n+1); },50);
  }
  function applyAnswer(sdp){
    if(!pc) return;
    try{
      pc.setRemoteDescription(new RTCSessionDescription({type:'answer',sdp:sdp}))
        .catch(function(){ startMjpeg(); });
    }catch(e){ startMjpeg(); }
  }

  v.onload=function(){
    if(mode!=='rtc'){
      mjFrames++;
      v.style.display='block'; tip.style.display='none';
      // MJPEG 这条路没有 loadedmetadata，尺寸要等这张图真正解出来
      setTimeout(checkAspect,300);
    }
  };

  // ---------------------------------------------------------------- 控制通道
  function onText(s){
    if(s.substring(0,3)==='CFG'){
      var a=s.split(' ');
      picW=parseInt(a[1],10)||1920; picH=parseInt(a[2],10)||880;
      rate=parseInt(a[3],10)||44100; ch=parseInt(a[4],10)||2;
      rtcOk=parseInt(a[5],10)||0;
      // 声音一律由这里放：车机那一路在浏览器模式下一律静音
      // （同一份 PCM 两个播放器 = 几十毫秒的差 = 回声）
      if(pendingSound && ws){
        ws.send('S'); pendingSound=0;
      }
      // 首次把视口尺寸报上去（只进日志，服务端不用它算尺寸）
      sendViewport();
      if(forceMj){
        // 面板里选了「只用 MJPEG」：让服务端先把解码器挪回 SurfaceView 再拉流
        try{ if(ws && ws.readyState===1) ws.send('MJ'); }catch(ig){}
        startMjpeg();
      } else if(rtcOk && window.RTCPeerConnection){
        startRtc();
      } else {
        startMjpeg();
      }
    } else if(s.substring(0,4)==='ANS '){
      applyAnswer(s.substring(4));
    } else if(s.substring(0,4)==='ERR '){
      rtcFail();
    } else if(s.substring(0,2)==='MJ'){
      // 服务端已经把画面挪回 MJPEG 了（解码器换输出面 + 帧泵），直接切过去。
      // **切过去之后别再自己试 RTC**：服务端是被 ICE 反复失败逼过来的，
      // 页面再抢一次只会又黑十几秒（现场：RTC 候选是 VPN 的 172.19.0.1，永远不通）
      rtcTries=99;
      if(rtcWatch){ clearTimeout(rtcWatch); rtcWatch=0; }
      closePc();
      startMjpeg();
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
      closePc();
      mode='';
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
      closePc();
      mode='';
      vv.style.display='none'; v.style.display='none';
      tip.textContent='已在车机上退出浏览器模式。';
      tip.style.display='block';
      dropAudio();
      try{ window.close(); }catch(ign){}
    }
  }
  function openWs(){
    if(!window.WebSocket){ startMjpeg(); return; }
    try{ ws=new WebSocket('ws://'+location.host+'/ws'); }
    catch(e){ ws=null; startMjpeg(); return; }
    ws.binaryType='arraybuffer';
    ws.onopen=function(){ started=1; ws.send('H'); };
    ws.onmessage=function(e){
      if(typeof e.data==='string') onText(e.data);
      else onPcm(e.data);
    };
    ws.onclose=function(){
      ws=null;
      dropAudio();
      if(!started){ startMjpeg(); }
      setTimeout(function(){ if(!ws) openWs(); },1500);
    };
    ws.onerror=function(){};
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
    if(!mode) return;                          // 还没出画，比的是默认值，没意义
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
  var cfgFsEl=document.getElementById('cfgFs'), cfgChEl=document.getElementById('cfgCh'),
      cfgFpsEl=document.getElementById('cfgFps');
  var autoFs=1, forceMj=0, mjFrames=0, fpsMark=0, fpsShown=0, fpsAt=0;
  try{
    autoFs = localStorage.getItem('cmAutoFs')==='0' ? 0 : 1;
    forceMj = localStorage.getItem('cmForceMj')==='1' ? 1 : 0;
  }catch(ig){}

  function cfgPaint(){
    if(cfgFsEl){ cfgFsEl.innerHTML = autoFs ? '开' : '关'; }
    if(cfgChEl){ cfgChEl.innerHTML = forceMj ? '只用 MJPEG' : '自动'; }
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
  function cfgChannel(e){
    if(e){ if(e.stopPropagation) e.stopPropagation(); }
    forceMj = forceMj ? 0 : 1;
    try{ localStorage.setItem('cmForceMj', forceMj?'1':'0'); }catch(ig){}
    cfgPaint();
    // 换通道整页重来最干净：SDP、PeerConnection、采集全重建
    setTimeout(function(){ location.reload(); }, 250);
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
  if(cfgChEl){ cfgChEl.addEventListener('click',cfgChannel,false); }
  cfgPaint();

  // 实测帧率：**这是判断「卡在浏览器还是编码」的那把尺**。
  // RTC 用 `getVideoPlaybackQuality().totalVideoFrames` 的增量（真正被解出来并
  // 送去显示的帧数，比任何 stats 都实在）；MJPEG 数 onload 次数。
  // 服务端日志里有 outbound-rtp fps —— 两边一比就知道谁在掉。
  function tickFps(){
    var now=Date.now();
    var n=0;
    if(mode==='rtc'){
      if(vv.getVideoPlaybackQuality){
        n=vv.getVideoPlaybackQuality().totalVideoFrames;
      }
    } else if(mode==='mjpeg'){
      n=mjFrames;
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
  // 控制通道 2 秒没起来就先上 MJPEG，别让用户对着黑屏等
  setTimeout(function(){ if(!started && mode==='') startMjpeg(); },2000);
})();
</script>
</body></html>
""".trimIndent()
    }
}
