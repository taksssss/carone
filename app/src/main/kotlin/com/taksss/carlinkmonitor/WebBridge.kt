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
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (w.soundOn) {
                w.sendBinary(pcm, off, len)
            }
        }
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
                s == "S0" -> soundOn = false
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
                        sendText("ERR rtc unavailable")
                    }
                }
                // 页面准备好了，要一份配置
                s == "H" -> {
                    val other = videoClient
                    if (other != null && other !== this) {
                        AppLog.w("WEB", "Rejecting a second browser: one is already playing")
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
</style></head>
<body>
<div id="wrap">
  <video id="vv" playsinline webkit-playsinline muted autoplay></video>
  <img id="v" alt="">
  <div id="tip">正在连接…</div>
  <div id="fs">全屏</div>
</div>
<script>
(function(){
  var wrap=document.getElementById('wrap'),
      vv=document.getElementById('vv'),
      v=document.getElementById('v'),
      tip=document.getElementById('tip');

  var ws=null, pc=null, mode='', rtcOk=0, picW=1920, picH=880;
  var rate=44100, ch=2, pendingSound=0, started=0, busyTries=0;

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
  // PCM 走 WebSocket 的二进制帧。**不用 ScriptProcessor**：它跑在主线程上，
  // 而这个页面同时还在解 H.264 —— 主线程一忙，回调就迟到，声音就一顿一顿。
  // 改成「攒一块 → createBufferSource 排到未来某个时刻播」：排好之后由音频线程
  // 自己走，主线程卡 100ms 也不影响已经排进去的那几块。
  var actx=null, asr=0;
  var chunk=new Float32Array(4096), clen=0;
  var nextAt=0, scheduled=0;
  var phase=0, step=0, prev=0, havePrev=false;

  function unlockAudio(){
    if(actx){
      if(actx.state==='suspended' && actx.resume) actx.resume();
      return;
    }
    var AC=window.AudioContext||window.webkitAudioContext;
    if(!AC) return;
    try{ actx=new AC(); }catch(e){ return; }
    asr=actx.sampleRate||48000;
    nextAt=0;
    if(ws && ws.readyState===1) ws.send('S'); else pendingSound=1;
  }

  function schedule(buf){
    var t=nextAt;
    if(t < actx.currentTime+0.02){
      // 刚起播 / 欠载过：留 200ms 提前量，让后面几块能接上
      t = actx.currentTime + 0.2;
    }
    var src=actx.createBufferSource();
    src.buffer=buf;
    src.connect(actx.destination);
    try{ src.start(t); }catch(e){ return; }
    nextAt = t + buf.duration;
    scheduled++;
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
    // 采样率和 AudioContext 不一致（44100 vs 48000）：线性插值重采样
    if(step===0) step=asr/rate;
    if(!havePrev){ prev=x; havePrev=true; return; }
    while(phase<1){ push(prev+(x-prev)*phase); phase+=step; }
    phase-=1; prev=x;
  }

  function onPcm(ab){
    if(!actx) return;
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
    pc.createOffer().then(function(o){
      return pc.setLocalDescription(o);
    }).then(function(){
      waitIce(0);
    }).catch(function(){ startMjpeg(); });
    // 兜底：20 秒还没出画就退回 MJPEG（既不报错也不连上的极端情况）
    setTimeout(function(){ if(mode==='') startMjpeg(); },20000);
  }
  var rtcTries=0;
  function closePc(){ if(pc){ try{ pc.close(); }catch(e){} pc=null; } }
  // 连不上先自己重试几次，**不整页刷新** —— 刷新会把 AudioContext 一起丢了，
  // 声音就得再点一次才回来。只有「已经出过画再断」才值得整页重来。
  function rtcFail(){
    if(mode==='rtc'){
      closePc();
      tip.textContent='连接断开，正在重连…';
      tip.style.display='block';
      setTimeout(function(){ location.reload(); },1500);
      return;
    }
    closePc();
    rtcTries++;
    if(rtcTries<=3){
      tip.textContent='正在连接…（第 '+rtcTries+' 次）';
      tip.style.display='block';
      setTimeout(startRtc,250);
    } else {
      AppLogLine('RTC gave up after '+rtcTries+' attempts, using MJPEG');
      startMjpeg();
    }
  }
  function AppLogLine(s){ /* 页面没有日志面板，占位保持语义清晰 */ }

  function waitIce(n){
    if(!pc) return;
    if(pc.iceGatheringState==='complete' || n>40){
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

  v.onload=function(){ if(mode!=='rtc'){ v.style.display='block'; tip.style.display='none'; } };

  // ---------------------------------------------------------------- 控制通道
  function onText(s){
    if(s.substring(0,3)==='CFG'){
      var a=s.split(' ');
      picW=parseInt(a[1],10)||1920; picH=parseInt(a[2],10)||880;
      rate=parseInt(a[3],10)||44100; ch=parseInt(a[4],10)||2;
      rtcOk=parseInt(a[5],10)||0;
      if(pendingSound && ws){ ws.send('S'); pendingSound=0; }
      if(rtcOk && window.RTCPeerConnection) startRtc(); else startMjpeg();
    } else if(s.substring(0,4)==='ANS '){
      applyAnswer(s.substring(4));
    } else if(s.substring(0,4)==='ERR '){
      rtcFail();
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
