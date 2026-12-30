package com.taksssss.carone

import android.os.SystemClock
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
 * 浏览器模式服务端：一条 WebSocket 承载视频（Annex-B 直传）、音频（S16LE）、触摸与遥控；
 * 负责按序转发并缓存最近一段完整 GOP，页面请求时补发（RQ）。页面解码与恢复见 [BrowserPage]。
 * 线程：accept 线程 + 每客户端一读一写；[pushAudio] 由解码线程调用，只入队。
 */
class WebBridge(
    /** HTTPS 端口（默认 5679）。 */
    private val port: Int,
    /** HTTP 明文端口（默认 5678）：明文直服或 307 跳到 [port]。 */
    private val httpPort: Int,
    private val listener: Listener
) {

    interface Listener {
        /** 浏览器触摸。
         * @param action 0=按下 1=抬起 2=移动
         * @param x 0..1 归一化横坐标（左上角为 0）
         * @param y 0..1 归一化纵坐标
         */
        fun onBrowserTouch(action: Int, x: Float, y: Float)

        /** 双指复合动作。action 为 Android 动作码：261=第二根按下，262=抬起，2=移动；坐标 0..1。
         * 默认只转第一根，需双指的实现覆盖本方法。
         */
        fun onBrowserTouch2(action: Int, x1: Float, y1: Float, x2: Float, y2: Float) {
            onBrowserTouch(action, x1, y1)
        }

        /** 给页面的状态串（分辨率、是否在投）。 */
        fun stateJson(): String


        /** 音频格式 [采样率, 声道, 位深]，页面据此建 AudioContext。 */
        fun audioFormat(): IntArray

        /** 当前画面像素尺寸 [w, h]，页面算坐标映射用，拿不到回 0。 */
        fun pictureSize(): IntArray

        /** 画面渲染方案：0=原生 video，1=兼容 canvas，2=直接 canvas（H3 下发）。默认 0。 */
        fun videoRenderer(): Int = 0

        /** 画布后端：true=WebGL，false=2D（H3 下发）。 */
        fun canvasWebgl(): Boolean = false

        /** 页面尺寸（物理像素，已乘 dpr）。
         * @param full 是否全屏时测得；仅全屏尺寸被采纳为车机屏幕大小。
         */
        fun onViewport(w: Int, h: Int, full: Boolean)

        /** 投屏尺寸档：true=缩放分辨率，false=屏幕分辨率（仅这两档）。 */
        fun onSizeMode(scaled: Boolean)

        /** 页面进/出图片模式：true 时本机解码压 JPEG，false 时停掉。 */
        fun onBrowserImageMode(images: Boolean) = Unit

        /** 网页 navigator.mediaSession 的媒体键，转给手机播放器。 */
        fun onBrowserMediaKey(code: Int) = Unit

        /** 网页 seekbar 拖到的新位置（毫秒），转给手机播放器。 */
        fun onBrowserSeek(ms: Int) = Unit

    }

    private var server: ServerSocket? = null

    /** 明文直服（不跳 https），仅 Tesla 兼容模式用；该链路无 WebCodecs，页面改走 WebRTC。 */
    @Volatile
    var plainServing = false

    /** 内部那个只绑回环的 TLS 监听。 */
    private var innerServer: ServerSocket? = null

    /** 内部 TLS 监听的实际端口（每次启动随机）。 */
    @Volatile
    private var tlsPort = 0

    /** WebRTC 直通轨道：H.264 原样打成 RTP，不重编码；一个 WebBridge 只一条。 */
    private var rtcStream: RtcStream? = null

    /** 一条 native peer 只能有一个远端：第二份 answer 会 rtcSetRemoteDescription -2 并连累所有页面回落 JPEG，故只认第一份。 */
    private var rtcAnswerApplied = false

    /** 已应用 answer 的那一页：只有它放弃时才拆轨。 */
    private var rtcOwner: Ws? = null

    /** 最近一次媒体状态：晚打开的页面握手时补发，避免系统卡片先显示占位「CarOne 投屏」。 */
    @Volatile
    private var lastMediaInfo: String? = null
    @Volatile
    private var lastMediaProgress: String? = null
    @Volatile
    private var lastMediaPlaying: String? = null

    /** 媒体广播日志节流：进度每秒一条，全打进日志会刷屏；状态翻转仍每条都记。 */
    private var lastProgressLogAt = 0L
    private var lastProgressLogState = -1
    private var lastInfoLog = ""

    /** 最近一次 offer SDP：后加入的页面直接拿它建 peer，不必重建 native 轨。 */
    private var rtcOfferSdp: String? = null

    /** H.264 的 profile-level-id（SPS 第 1~3 字节）+ 参数集（Annex-B）。 */
    private var rtcProfile: String? = null
    private var rtcParams: ByteArray? = null

    /** 重连后是否允许页面再申请 WebRTC：由 [armRtcRetry] 置位，[pushVideoConfig] 收到新参数集后发 RTW 并清位。 */
    @Volatile
    private var rtcRetryArmed = false

    /** 上次发 RTW 的时刻；3 秒内抑制 onLost 的 RTX，避免页面被踢回 JPEG 后又拿到旧 offer。 */
    @Volatile
    private var lastRelinkAt = 0L

    /** 本轮建轨时刻与参数集：rtcBuiltAt > rtcArmAt 为重连后页面自建的活轨，应保留。 */
    @Volatile
    private var rtcBuiltAt = 0L

    @Volatile
    private var rtcBuiltParams: ByteArray? = null

    /** 本轮重连开始的时刻（[armRtcRetry]）。 */
    @Volatile
    private var rtcArmAt = 0L

    /** 明文那条监听（[httpPort]）。 */
    private var plainServer: ServerSocket? = null

    /** 手机侧 STUN server（默认端口），Tesla 经 6.6.6.6 可达；随 [start]/[stop] 启停。 */
    private var stunServer: StunServer? = null

    /** HTTPS 那条监听是不是真的起来了。 */
    @Volatile
    private var secureReady = false
    private val running = AtomicBoolean(false)

    private val clients = mutableListOf<Socket>()
    private val wsClients = mutableListOf<Ws>()

    /** 正在播放画面的那一路：同一时刻只服务一个浏览器。 */
    private var videoClient: Ws? = null

    /** 曾经有几个页面连上来过（只用于日志）。 */
    private var videoClients = 0


    /** 当前连着几个浏览器。 */
    fun clientCount(): Int = synchronized(clients) { clients.size }

    /** 有几路 WS 真的在放声音（页面点了画面之后才开）。 */
    fun audioClients(): Int = synchronized(wsClients) { wsClients.count { it.soundOn } }

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (running.getAndSet(true)) {
            return
        }
        // 同端口给 http 回 307，避免地址栏少打一个 s 就打不开。
        val ctx = Https.context()
        if (ctx == null) {
            running.set(false)
            AppLog.w("WEB", "TLS context unavailable - browser mode stays off")
            return
        }
        val t = Thread({ acceptOn(ctx) }, "carone-web-tls")
        t.isDaemon = true
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        t.start()
        // 明文独立监听：不碰 TLS，避免同端口分流后自包 TLS 触发 protocol error。
        if (httpPort != port) {
            val r = Thread({ acceptPlain() }, "carone-web-plain")
            r.isDaemon = true
            r.start()
        } else {
            AppLog.w("WEB", "HTTP port equals the HTTPS port (" + port + ") - "
                    + "plain http has no separate socket")
        }
        // STUN 给 Tesla 跨网段车机提供 srflx；绑 6.6.6.6 发包使响应源地址与车机请求目标一致。
        val stun = StunServer(StunServer.DEFAULT_PORT, TeslaVpnService.address)
        stunServer = stun
        stun.start()
    }

    /** 明文监听的 accept 循环，连接一律当普通 HTTP 处理。 */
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
            val th = Thread({ openPlain(sock) }, "carone-web-plain" + n)
            th.isDaemon = true
            th.start()
        }
        closeQuietly(ss)
    }

    /** 明文连接：按 plainServing 决定明文服务还是 307 跳 https。 */
    private fun openPlain(raw: Socket) {
        try {
            raw.tcpNoDelay = true
            val pin = PushbackInputStream(raw.getInputStream(), 1)
            raw.soTimeout = SNIFF_TIMEOUT_MS
            // 先读一个字节再还回去：连上不说话的连接不能长期占线程。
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

    /** 监听起来后才值得在界面给地址。 */
    fun secureReady(): Boolean = secureReady

    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        // 停服后释放唤醒锁，否则退出应用后手机永远不睡。
        PlaybackWakeLock.releaseNow()
        closeQuietly(server)
        server = null
        closeQuietly(plainServer)
        plainServer = null
        stunServer?.stop()
        stunServer = null
        closeQuietly(innerServer)
        innerServer = null
        secureReady = false
        synchronized(gopLock) {
            // 缓存只属于本次连接，跨启动回放会用旧 SPS 配新参数而花屏。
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

    /** 送一段 PCM（S16LE）给所有放音页面；由解码线程调用，只入队不做 IO。 */
    fun pushAudio(pcm: ByteArray, off: Int, len: Int) {
        if (len <= 0) {
            return
        }
        // 帧类型头：0=PCM，1=参数集，2=视频帧；补 2 字节使 Int16Array(buf,2) 免拷贝。
        val head = ByteArray(2)
        // 所有要声音的页面各发一份、各自缓冲。
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (!w.soundOn || w.blocked) {
                continue
            }
            w.sendTyped(TYPE_AUDIO, head, pcm, off, len)
        }
    }

    /** 压缩帧原样交给页面用 WebCodecs 解（起不来才退 MSE），手机侧不解码；由 VIDEO 读线程调用，只入队。 */
    /** 建 WebRTC 直通轨道；参数集未到则回 RTN 让页面稍后再要。 */
    private fun startRtc(owner: Ws? = null) {
        val profile = rtcProfile
        val params = rtcParams
        if (profile == null || params == null) {
            sendAllText("RTN")
            AppLog.i("WEB", "WebRTC requested before the parameter sets arrived")
            return
        }
        // 先 stopRtc 再记录 rtcOwner，否则第一份 answer 会被当后来者丢掉。
        stopRtc()
        synchronized(this) {
            rtcAnswerApplied = false
            rtcOfferSdp = null
            rtcOwner = owner
        }

        // fmtp 直接用 SPS 的 profile-level-id，浏览器据此选解码器。
        val fmtp = "profile-level-id=" + profile + ";packetization-mode=1;level-asymmetry-allowed=1"

        val s = RtcStream(
            profile = fmtp,
            parameters = params,
            onOffer = { rawSdp ->
                // 记录候选地址：ICE 15s 超时可据此区分 mDNS / TUN 网关 / 局域网 IP。
                val cands = rawSdp.lineSequence().filter { it.startsWith("a=candidate:") }
                AppLog.i("WEB", "WebRTC offer (" + rawSdp.length + "B, "
                        + cands.count() + " candidate(s))")
                cands.take(6).forEach { AppLog.i("WEB", "  native candidate: " + it.trim()) }
                // Tesla 下提升 6.6.6.6 候选优先级：该地址经 VPN 本地投递双向可达。
                val sdp = if (TeslaVpnService.address != null) boostBridgeCandidate(rawSdp) else rawSdp
                if (sdp != rawSdp) {
                    AppLog.i("WEB", "Offer: raised the 6.6.6.6 candidate priority "
                            + "(Tesla bridge path)")
                }
                synchronized(this@WebBridge) { rtcOfferSdp = sdp }
                sendAllText("RTO " + sdp)
            },
            onConnected = { updateRtcPage() },
            onLost = { why ->
                AppLog.w("WEB", "WebRTC track lost (" + why + ")")
                val inRelink = android.os.SystemClock.elapsedRealtime() - lastRelinkAt < 3_000L
                stopRtc()
                if (inRelink) {
                    // 重连窗口内不回 RTX：RTW 已发，页面将用新 offer 重建；RTX 会把它踢回 JPEG 且拿到旧 offer。
                    AppLog.i("WEB", "Track lost during relink - skipping RTX, pages rebuild with the new offer")
                } else {
                    sendAllText("RTX")
                    // 车机先拆轨也要 resumeCompressed，否则页面降级后一帧都收不到。
                    resumeCompressed()
                }
            }
        )
        synchronized(this) {
            rtcStream = s
            // 记录建轨时刻与参数集，供 pushVideoConfig 判断重连后是否保留该轨。
            rtcBuiltAt = SystemClock.elapsedRealtime()
            rtcBuiltParams = params.copyOf()
        }
        s.start()
        AppLog.i("WEB", "WebRTC track starting (passthrough, profile " + profile + ")")
    }

    /** 从最近一份 offer SDP 里取所有候选 IP（判断 srflx 是否与手机同网段）。 */
    private fun offerCandidateHosts(): List<String> {
        val sdp = synchronized(this) { rtcOfferSdp } ?: return emptyList()
        return sdp.lineSequence()
            .filter { it.startsWith("a=candidate:") }
            .mapNotNull { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.size >= 6) p[4] else null
            }
            .distinct()
            .toList()
    }

    /** 把 offer SDP 里那条 6.6.6.6 候选的优先级提到最高（Tesla 桥接路径优先）。 */
    private fun boostBridgeCandidate(sdp: String): String {
        var changed = false
        val out = sdp.lineSequence().map { line ->
            if (line.startsWith("a=candidate:") && line.contains(IceFallback.BRIDGE_HOST)) {
                val boosted = IceFallback.boostPriority(line)
                if (boosted != null && boosted != line) {
                    changed = true
                    boosted
                } else line
            } else line
        }.joinToString("\n")
        // SDP 换行符与 native 保持一致（lineSequence 会吃掉分隔符）。
        return if (changed) {
            if (sdp.contains("\r\n")) out.replace("\n", "\r\n") else out
        } else sdp
    }

    private fun stopRtc() {
        val s = synchronized(this) {
            val cur = rtcStream
            rtcStream = null
            rtcOwner = null
            rtcOfferSdp = null
            rtcAnswerApplied = false
            rtcBuiltParams = null
            rtcBuiltAt = 0L
            cur
        }
        s?.close()
    }

    /** WebRTC 断了：恢复压缩帧下发并补一段缓存 GOP，免得干等下一个 IDR（3~15 秒）。 */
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

    /** 仅当页面真的在放 WebRTC 时才算有人看 H.264。 */
    private fun updateRtcPage() {
        // 目前只有一路画面，不额外统计，只保证开关状态一致。
    }

    private fun sendAllText(t: String) {
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (!w.blocked) {
                w.sendText(t)
            }
        }
    }

    /** 有几路页面在要 JPEG（明文页面）；0 就该停掉本机解码。 */
    fun hasImageClients(): Boolean = synchronized(wsClients) { wsClients.any { it.wantImage } }

    /** 把一张 JPEG 发给所有要图的页面。
     * @return 是否有页面收下（false 可让编码侧歇一下）。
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
        // 拼一次供缓存与队列共用；缓存与页面无关也要更新，否则回放后参考链断裂。
        val f = videoWsFrame(au, key)
        // WebRTC 轨吃同一份压缩帧（恒直通，本机不解码、不重编码）。
        rtcStream?.frame(au, key, System.nanoTime() / 1000)
        synchronized(gopLock) {
            if (key) {
                // 每个 IDR 重新开一段：gopFrames[0] 恒为关键帧。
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
            // 同一 AU 发给所有压缩路径页面：各自队列与预算互不影响。
            val snapshot = synchronized(wsClients) { wsClients.toList() }
            var sent = 0
            for (w in snapshot) {
                if (w.blocked || w.wantImage || w.wantRtc) {
                    // 要图的解不了 H.264、走 WebRTC 的自己有轨：发过去白占带宽。
                    continue
                }
                w.sendVideoFrame(f, key)
                sent++
            }
            if (sent == 0) {
                // 无人占位时计数，用于区分没送出与送出解不开。
                videoNoClient++
                return
            }
            videoSent++
            if (key) {
                videoKey++
            }
        }
    }

    /** 视频计数：[收到 AU, 送出, 无人收, 队列丢, 关键帧, 配置帧, 最大 AU, 累计字节]，用于定位出画问题。 */
    fun videoStats(): LongArray =
        longArrayOf(videoSeen, videoSent, videoNoClient, droppedVideo, videoKey, videoCfgSent,
                videoMaxAu.toLong(), videoBytesSeen)

    /** 请页面清空音频环形缓冲并重新锁相；仅换采样率或 tap 长中断时调，正常播放调会咔一下。 */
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

    /** 下发视频参数集（SPS/PPS）+ 尺寸；每张关键帧及新页面握手时补发，页面按字节去重。 */
    fun pushVideoConfig(w: Int, h: Int, sps: ByteArray?, pps: ByteArray?) {
        val b = WebFrames.videoConfig(w, h, sps, pps) ?: return
        val old = videoConfig
        if (old == null || !old.contentEquals(b)) {
            // 参数集真变了就清 GOP 缓存：旧 SPS 编的帧不能回放。
            synchronized(gopLock) {
                gopFrames.clear()
                gopBytes = 0
                gopOpen = false
            }
        }
        videoConfig = b
        videoCfgSent++
        // profile-level-id = SPS 第 1~3 字节的十六进制；参数集为 Annex-B。
        if (sps != null && sps.size >= 4 && pps != null && pps.isNotEmpty()) {
            rtcProfile = "%02x%02x%02x".format(
                sps[1].toInt() and 0xff, sps[2].toInt() and 0xff, sps[3].toInt() and 0xff
            )
            rtcParams = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
        }
        // 参数集变了每个页面都得重建解码器；页面侧对相同字节幂等。
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            if (w.blocked) {
                continue
            }
            w.sendBinary(b, 0, b.size)
        }
        // 新参数集到达时通知页面可再要 WebRTC；getAndSet 保证每轮重连只发一次 RTW。
        if (rtcRetryArmed && sps != null && pps != null) {
            rtcRetryArmed = false
            // 活轨（重连后新建且参数未变）保留，不拆不发 RTW；旧轨或参数真变了才拆轨清 offer 再发 RTW。
            val trackAlive: Boolean
            val builtAfterArm: Boolean
            val paramsSame: Boolean
            synchronized(this) {
                trackAlive = rtcStream != null
                builtAfterArm = rtcArmAt > 0L && rtcBuiltAt > rtcArmAt
                paramsSame = RtcRelink.sameParams(rtcBuiltParams, rtcParams)
            }
            if (RtcRelink.keepFreshTrack(trackAlive, builtAfterArm, paramsSame)) {
                AppLog.i("WEB", "Link is back: keeping the live WebRTC track the page rebuilt "
                        + "during relink (no teardown, no RTW)")
            } else {
                stopRtc()
                lastRelinkAt = android.os.SystemClock.elapsedRealtime()
                sendAllText("RTW")
                AppLog.i("WEB", "Link is back: told pages they may retry WebRTC again (old track cleared)")
            }
        }
    }

    /** 给所有页面广播控制指令（BYE / GO / QUIT），供手机侧断开/重连/退出使用。 */
    fun broadcast(cmd: String) {
        // 记住最新媒体状态：晚打开的页面在 H3 握手时补发，系统卡片一建起来就是真实曲目。
        if (cmd.startsWith("MI ")) lastMediaInfo = cmd
        else if (cmd.startsWith("MP ")) lastMediaProgress = cmd
        else if (cmd.startsWith("MS ")) lastMediaPlaying = cmd
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        for (w in snapshot) {
            w.sendText(cmd)
        }
        // 媒体链路已调通，日志按「变化才记」降频：进度每秒一条但内容几乎一样，
        // 只在状态位翻转或距上次 >=30 秒时记一条；MI 同曲不重复记；MS 每次翻转都记。
        val now = android.os.SystemClock.elapsedRealtime()
        val shouldLog = when {
            cmd.startsWith("MP ") -> {
                val state = cmd.substringAfterLast(' ').trim().toIntOrNull() ?: -1
                val stateChanged = state != lastProgressLogState
                val due = now - lastProgressLogAt >= 30_000L
                if (stateChanged || due) {
                    lastProgressLogState = state
                    lastProgressLogAt = now
                    true
                } else false
            }
            cmd.startsWith("MI ") -> {
                // 歌词滚动会改 song 字段（第一字段），但歌手/专辑不变 → 用第 2、3 字段
                // （base64 歌手/专辑）做 key，同一首歌重复推只记一次。
                val fields = cmd.removePrefix("MI ").split(' ')
                val key = if (fields.size >= 3) fields[1] + "|" + fields[2] else cmd
                if (key != lastInfoLog) {
                    lastInfoLog = key
                    true
                } else false
            }
            else -> true   // MS / GO / BYE 等低频指令照常记
        }
        if (shouldLog) {
            // MI 带整段 base64 封面（数十 KB），全文打进日志会瞬间撑爆；只记命令类型。
            val summary = when {
                cmd.startsWith("MI ") -> "MI (" + cmd.length + "B)"
                else -> cmd
            }
            AppLog.i("WEB", "Sent " + summary + " to " + snapshot.size + " browser page(s)")
        }
    }

    /** 标记本轮重连后可再申请 WebRTC；RTW 须等新参数集到达再发。 */
    fun armRtcRetry() {
        rtcRetryArmed = true
        // 记录本轮重连起点：之后页面自建的轨要保留，之前的旧轨才拆。
        rtcArmAt = SystemClock.elapsedRealtime()
        AppLog.i("WEB", "WebRTC retry armed for the next parameter set after relink")
    }

    // ------------------------------------------------------------------ accept

    /**
     * 对外一条监听（默认 5679）按首字节分流：0x16 转给绑回环的平台 TLS 监听，其余回 307 跳 https。
     * 握手与加解密交给平台 SSLServerSocket，自己只搬字节（双向各一线程）。
     */
    private fun acceptOn(ctx: javax.net.ssl.SSLContext) {
        var outer: ServerSocket? = null
        try {
            // ① 内部：平台自己的 TLS 监听，只绑回环，外面连不到。
            val inner = ctx.serverSocketFactory.createServerSocket(
                0, 50, InetAddress.getByName("127.0.0.1")
            )
            innerServer = inner
            tlsPort = inner.localPort
            val it = Thread({ acceptTls(inner) }, "carone-web-tls")
            it.isDaemon = true
            it.start()

            // ② 外部：普通 ServerSocket，只做分流。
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
                // 关闭 ServerSocket 会让 accept 抛异常，这是正常退出路径。
                if (running.get()) {
                    AppLog.w("WEB", "accept failed: " + t.javaClass.simpleName)
                }
                break
            }
            val sock = c ?: continue
            n++
            synchronized(clients) { clients.add(sock) }
            // 嗅探放连接线程，避免半开连接堵住 accept。
            val t = Thread({ openConnection(sock) }, "carone-web-cli" + n)
            t.isDaemon = true
            t.start()
        }
        closeQuietly(outer)
    }

    /** 内部 TLS 监听的 accept 循环，拿到的 socket 已是解密后的流。 */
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
            }, "carone-web-page")
            t.isDaemon = true
            t.start()
        }
        closeQuietly(ss)
    }

    /** 首字节 0x16 则连内部 TLS 并转发（TLS 交给平台），否则回 307。 */
    private fun openConnection(raw: Socket) {
        try {
            raw.tcpNoDelay = true
            val pin = PushbackInputStream(raw.getInputStream(), 1)
            // 连上不发字节（端口扫描、预连接）不能长期占线程。
            raw.soTimeout = SNIFF_TIMEOUT_MS
            val b0 = pin.read()
            if (b0 < 0) {
                return
            }
            if (b0 != 0x16) {
                pin.unread(b0)
                // https 端口上的明文一律跳 httpPort，明文由独立监听处理。
                redirectToHttps(raw, pin, port)
                return
            }
            raw.soTimeout = 0
            forwardTls(pin, raw, b0.toByte())
        } catch (t: Throwable) {
            // 必须记异常类型，否则日志只剩 ERR_CONNECTION_RESET 无法定位。
            AppLog.w("WEB", "Connection setup failed: " + t.javaClass.simpleName
                    + (t.message?.let { ": " + it } ?: ""))
        } finally {
            synchronized(clients) { clients.remove(raw) }
            closeQuietly(raw)
        }
    }

    /** 把已开头的 TLS 连接转给内部 SSLServerSocket；双向各一线程，任一侧出错即两端同关。 */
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
                "carone-web-up"
            )
            val down = Thread(
                { relay(inner.getInputStream(), client.getOutputStream(), inner, client) },
                "carone-web-down"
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
            // 任何一侧关闭都会让 read/write 抛异常，这就是退出条件。
            val ignored = t
        } finally {
            closeQuietly(inner)
            closeQuietly(client)
        }
    }

    /** 明文回 307 而非 301：307 不永久缓存，换端口/证书后仍能回到正确地址。 */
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
            // 对端已经走了，不需要补救。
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
                    // WS 连上就持唤醒锁：Doze 会冻结 read()，不能等第一帧。
                    PlaybackWakeLock.acquire()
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
            // 浏览器中途关页面、切 WiFi 都走到这里，属正常情况。
            val ignored = t
        } finally {
            ws?.close()
            if (ws != null) {
                val wasImage = ws.wantImage
                val survivors = synchronized(wsClients) {
                    wsClients.remove(ws)
                    wsClients.toList()
                }
                if (survivors.isEmpty()) {
                    // 空窗留给页面刷新/重连；真停服务时 stop() 会立刻放掉。
                    PlaybackWakeLock.releaseSoon()
                } else {
                    // 让出过媒体会话的页面还在（比如两个标签页，关掉持有卡片那个）：
                    // 通知剩下的一页重新接管，否则系统卡片和方控一起消失。
                    for (w in survivors) {
                        w.sendText("RMS")
                    }
                }
                if (videoClient === ws) {
                    videoClient = null
                    AppLog.i("WEB", "The browser that was playing disconnected")
                }
                // 拥有轨的页面走了才拆轨；后来者断开不动轨。
                if (synchronized(this) { rtcOwner === ws }) {
                    synchronized(this) { rtcOwner = null }
                    AppLog.i("WEB", "The WebRTC page disconnected - releasing the track")
                    stopRtc()
                    resumeCompressed()
                }
                // 最后一路要图的页面走了，通知界面停掉解码。
                if (wasImage) {
                    listener.onBrowserImageMode(hasImageClients())
                }
            }
            // clients 只记外部（分流层）连接，见 openConnection。
            closeQuietly(sock)
        }
    }

    /** 读请求头到空行；触摸走 WS 文本帧，不解析 body。 */
    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder(256)
        var guard = 0
        // 一次读一个字节足够：请求头只有几百字节，不需极致吞吐。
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

    /** WebSocket 握手：Accept = base64(sha1(key + GUID))。 */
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
            // 关闭失败没有补救手段，也不影响后续（socket 会被系统回收）。
        }
    }

    // ------------------------------------------------------------------- WS

    /** 一条 WS：读线程解析分发，写线程从队列发送；控制帧不丢，音频帧可丢旧的。 */
    private inner class Ws(
        private val sock: Socket,
        private val input: InputStream,
        private val out: OutputStream
    ) {
        private val qLock = Object()
        private val ctrl = ArrayDeque<ByteArray>()
        private val audio = ArrayDeque<ByteArray>()
        /** 握手时补发的 GOP，独立队列：不能进 audio（有 12 帧 backlog 上限）。 */
        private val replay = ArrayDeque<ByteArray>()
        private val video = ArrayDeque<ByteArray>()

        /** 视频队列压着的字节数，比帧数更能反映链路是否跟得上。 */
        private var videoBytes = 0

        /** 丢过东西后只发关键帧：丢 P 图会让后续帧全花，直到下一个 IDR。 */
        private var videoKeyOnly = false

        @Volatile
        var soundOn = false

        /** 要 JPEG 的页面（明文）：不发 H.264 与参数集，那种浏览器解不了。 */
        @Volatile
        var wantImage = false

        /** 已切到 WebRTC：不再发 H.264（它自己有轨）。 */
        @Volatile
        var wantRtc = false

        /** 图片队列：最多一条在途，上一张没 ACK 前不再塞。 */
        private val images = ArrayDeque<ByteArray>()

        /** 在途未 ACK 的图片数，图片链路唯一节流依据。 */
        private var imgInflight = 0

        /** 发出去的图片序号（页面 ACK 时原样带回）。 */
        private var imgSeq = 0

        /** 因上一张未 ACK 被丢掉的图片数（诊断用）。 */
        private var imgDropped = 0L

        @Volatile
        var blocked = false

        /** 这一路还活不活：刷新时旧连接常已 close 但还没从 videoClient 摘掉。 */
        fun isAlive(): Boolean = alive && !sock.isClosed

        @Volatile
        private var alive = true

        fun run() {
            val w = Thread({ writeLoop() }, "carone-web-wri")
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

        /** 参数集走 ctrl 而非 audio：audio 有 12 帧 backlog 且排在音频后，会拖慢首帧。 */
        fun sendBinaryFirst(b: ByteArray, off: Int, len: Int) {
            enqueue(ctrl, frameOf(OP_BIN, b, off, len))
        }

        /** 带类型字节的二进制帧（音频走这条，类型 0）。 */
        fun sendTyped(type: Byte, head: ByteArray, b: ByteArray, off: Int, len: Int) {
            head[0] = type
            val buf = ByteArray(head.size + len)
            System.arraycopy(head, 0, buf, 0, head.size)
            System.arraycopy(b, off, buf, head.size, len)
            enqueue(audio, frameOf(OP_BIN, buf, 0, buf.size))
        }

        /** 推压缩视频帧；队列超预算就整段丢、等关键帧，避免延迟堆积与花屏。 */
        fun sendVideoFrame(f: ByteArray, key: Boolean) {
            if (videoKeyOnly && !key) {
                droppedVideo++
                return
            }
            // f 与 GOP 缓存共用同一份拼好的帧，避免大帧多拷几百 KB。
            synchronized(qLock) {
                if (!alive) {
                    return
                }
                if (videoBytes + f.size > MAX_VIDEO_BYTES || video.size > MAX_VIDEO_FRAMES) {
                    // 整段丢：让页面清缓冲，从下一个关键帧重新起步。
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

        /** 推一张 JPEG：最多 IMAGE_WINDOW 张未 ACK 在途，页面回 A <seq> 放行下一张。
         * @return false 表示不要图或窗口满。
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
                // 只认发出去过的最近两张，乱序/重复/过期 ACK 不能多放行。
                if (seq <= 0 || seq > imgSeq) {
                    return
                }
                if (imgInflight > 0) {
                    imgInflight--
                }
                qLock.notifyAll()
            }
        }

        /** 页面改成图片模式：丢掉排队的 H.264，别让它占窗口。 */
        private fun switchToImages() {
            synchronized(qLock) {
                video.clear()
                videoBytes = 0
                replay.clear()
                videoKeyOnly = true
            }
            wantImage = true
        }

        /** 持 qLock 时入控制帧（sendText 会自己加锁，不能重入）。 */
        private fun sendTextLocked(t: String) {
            val b = t.toByteArray(Charsets.UTF_8)
            ctrl.addLast(frameOf(OP_TEXT, b, 0, b.size))
        }

        /** 一次性把缓存 GOP 压入队列；调用方须持 gopLock，与 pushVideo 的缓存+入队同锁。 */
        fun enqueueReplay(frames: List<ByteArray>) {
            synchronized(qLock) {
                if (!alive) {
                    return
                }
                for (f in frames) {
                    replay.addLast(f)
                }
                // 回放首帧是 IDR、参考链完整，故放开只等关键帧闸门。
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
                // 音频队列上限 12 帧（约 0.3 秒），超出丢最旧的。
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
                            // 图片优先于音频：图片客户端没有别的画面来源。
                            images.isNotEmpty() -> images.removeFirst()
                            // 写循环顺序：ctrl > images > audio(含 config) > replay > video；config 须先于回放 GOP。
                            audio.isNotEmpty() -> audio.removeFirst()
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
                    // 每帧 flush：音频队列常满，攒批会形成突发卡顿；音频帧本就 20ms 一个。
                    out.flush()
                }
            } catch (t: Throwable) {
                // 对端断开、切 WiFi：让读线程也退出。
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
                // 触摸 T <action> <x> <y>：空格分隔比 JSON 解析开销小。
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
                // 双指 T2 <action> <x1> <y1> <x2> <y2>，坐标 0..1；单指仍走 T。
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
                // 网页 navigator.mediaSession 的媒体键：MK <code> → 转给手机播放器。
                s.startsWith(BrowserMediaKey.CMD) -> {
                    val code = BrowserMediaKey.parse(s)
                    if (code >= 0) {
                        listener.onBrowserMediaKey(code)
                    }
                }
                // 网页 seekbar：`SK <毫秒>` → 0x30005 MEDIA_SEEK_TO。
                s.startsWith(BrowserMediaKey.SEEK_CMD) -> {
                    val ms = BrowserMediaKey.parseSeek(s)
                    if (ms >= 0) {
                        listener.onBrowserSeek(ms)
                    }
                }
                // WebRTC 握手：RTS → RTO(sdp) → RTA(sdp) → RTR(ready)。
                s == "RTS" -> {
                    val live = synchronized(this@WebBridge) { rtcStream != null }
                    val mine = synchronized(this@WebBridge) { rtcOwner === this@Ws }
                    if (!live) {
                        // 还没有轨道：这一页成为拥有者，建一条。
                        wantRtc = true
                        startRtc(this@Ws)
                    } else if (mine) {
                        // 拥有者重发 RTS 只回缓存 offer，不重建：重建要等 IDR，实测冻结 5 秒。
                        val cached = synchronized(this@WebBridge) {
                            if (rtcOfferSdp != null) {
                                // 放开这一次 answer 限制，否则重连的拥有者会被一份为限挡住。
                                rtcAnswerApplied = false
                            }
                            rtcOfferSdp
                        }
                        if (cached != null) {
                            sendText("RTO " + cached)
                            AppLog.i("WEB", "WebRTC owner asked again - resent the cached offer (no rebuild)")
                        }
                    } else {
                        // 一条 native peer 只配一个浏览器：后来者回 RTX 走压缩路径，避免第二份 answer 把 native 打 -2。
                        wantRtc = false
                        sendText("RTX")
                        AppLog.i("WEB", "Extra page keeps the compressed path - reusing the live WebRTC track (no rebuild)")
                    }
                }
                s.startsWith("RTA ") -> {
                    var answer = s.substring(4)
                    // 确诊用：看页面回的候选被 fixLocalSdp 规范成了什么地址。
                    answer.lineSequence().filter { it.startsWith("a=candidate:") }
                            .take(6).forEach { AppLog.i("WEB", "  page candidate: " + it.trim()) }
                    // Tesla 兜底：把 STUN 观察到的 srflx 补进 answer，否则车机只有 host 候选时 native 无法 ICE 连通。
                    val srflx = stunServer?.observedSrflx
                    val host = srflx?.substringBeforeLast(':')
                    val port = srflx?.substringAfterLast(':')?.toIntOrNull() ?: 0
                    val line = StunCandidate.srflxLine(host, port)
                    if (line != null) {
                        val withCandidate = StunCandidate.appendToAnswer(answer, line)
                        if (withCandidate != answer) {
                            AppLog.i("WEB", "Injecting srflx candidate into answer: " + line)
                            answer = withCandidate
                        }
                    }
                    // 对称 NAT 时走 offer 侧提权 6.6.6.6；不往 answer 注入（那会变成自环假连通）。
                    val bridgeAddr = TeslaVpnService.address
                    if (bridgeAddr != null && host != null) {
                        val phoneHosts = offerCandidateHosts()
                        if (IceFallback.shouldUseBridge(true, host, phoneHosts)) {
                            AppLog.i("WEB", "srflx " + host + " shares no subnet with the phone's "
                                    + "candidates; relying on the raised 6.6.6.6 offer candidate "
                                    + "for the ICE bridge")
                        }
                    }
                    // 一条轨只吃一份 answer：第二份会 rtcSetRemoteDescription -2 → onLost → 所有页面回落 JPEG。
                    val accepted = synchronized(this@WebBridge) {
                        if (rtcStream == null || rtcAnswerApplied || rtcOwner !== this@Ws) {
                            false
                        } else {
                            rtcAnswerApplied = true
                            true
                        }
                    }
                    if (accepted) {
                        rtcStream?.answer(answer)
                    } else {
                        AppLog.w("WEB", "Ignoring an extra WebRTC answer - one native peer serves one page")
                        if (synchronized(this@WebBridge) { rtcOwner !== this@Ws }) {
                            wantRtc = false
                            sendText("RTX")
                        }
                    }
                }
                s == "RTR" -> {
                    AppLog.i("WEB", "The page is showing the WebRTC stream")
                    updateRtcPage()
                }
                // RTF：页面放弃轨道，仅拥有者可拆轨并恢复压缩帧。
                s == "RTF" -> {
                    AppLog.w("WEB", "The page gave up on WebRTC, back to the compressed path")
                    val wasOwner = synchronized(this@WebBridge) {
                        val o = rtcOwner === this@Ws
                        if (o) rtcOwner = null
                        o
                    }
                    if (wasOwner) {
                        stopRtc()
                        resumeCompressed()
                    }
                }
                // 明文页面要图片 IMG：此后只给它 JPEG，不发 H.264。
                s == "IMG" -> {
                    if (!wantImage) {
                        switchToImages()
                        listener.onBrowserImageMode(hasImageClients())
                        AppLog.i("WEB", "A page switched to JPEG images (no WebCodecs)")
                    }
                }
                // 图片显示完成（或解码失败）：A <seq>。
                s.startsWith("A ") -> {
                    val seq = s.substring(2).trim().toIntOrNull()
                    if (seq != null) {
                        ackImage(seq)
                    }
                }
                // 页面第一次点画面（AudioContext 只能在手势里启动）。
                s == "S" -> {
                    soundOn = true
                    AppLog.i("WEB", "Page started audio playback ("
                            + listener.audioFormat().joinToString("/") + ")")
                }
                s == "S0" -> {
                    soundOn = false
                }
                // 老页面 MJ 回 GO 重载；同一 when 只取首个命中，重复分支会反复重载。
                s == "MJ" -> {
                    AppLog.w("WEB", "A page is still asking for MJPEG; asking it to reload")
                    sendText("GO")
                }
                // 页面自检 P 行：ready/ap/stall/seek/quota/reset/q/vw/t/buf，区分未送出、未解码、播放器停；P 避免撞 T。
                s.startsWith("P ") -> {
                    if (pageStatLogs++ < 400) {
                        AppLog.i("WEB", "Page video: " + s.substring(2))
                    }
                }
                // 页面解码器放弃/重建原因（W 行），与 P 行 wcr 对照；W 不撞 T。
                s.startsWith("W ") -> {
                    AppLog.w("WEB", "Page video decoder: " + s.substring(2).take(80))
                }
                // RQ：在 gopLock 内取缓存 GOP 补发，免得干等 IDR；与 pushVideo 同锁防止实时帧插队。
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
                // 页面尺寸 VW <w> <h> <full>：w/h 为物理像素（已乘 dpr），full=1 才采纳为屏幕尺寸。
                s.startsWith("VW ") -> {
                    val p = s.split(' ')
                    val vw = p.getOrNull(1)?.toIntOrNull() ?: return
                    val vh = p.getOrNull(2)?.toIntOrNull() ?: return
                    if (vw > 0 && vh > 0) {
                        listener.onViewport(vw, vh, p.getOrNull(3) == "1")
                    }
                }
                // 换档：SZ 0 = 缩放分辨率，SZ 1 = 屏幕分辨率。
                s.startsWith("SZ ") -> {
                    val scaled = s.substring(3).trim() == "0"
                    listener.onSizeMode(scaled)
                }
                // 页面主动停下画面只影响自己。
                s == "IDLE" -> {
                    if (videoClient === this) {
                        videoClient = null
                    }
                    AppLog.i("WEB", "One browser stopped playing on request (others keep going)")
                }
                // 旧版 H 握手走已废弃的 RTC/MJPEG，回 GO 重载。
                s == "H" -> {
                    if (legacyReloads++ < 5) {
                        AppLog.w("WEB", "Old page handshake (\"H\"): sending GO so it reloads")
                    }
                    sendText("GO")
                    return
                }
                // 旧版 H2 握手：当前协议是 H3，回 GO 重载。
                s.startsWith("H2") -> {
                    if (legacyReloads++ < 5) {
                        AppLog.w("WEB", "Page still speaks H2 (an older build); asking it to reload")
                    }
                    sendText("GO")
                }
                // H3 <构建戳>：戳与 Ver.STAMP 不符则回 GO——覆盖安装不会让已打开的标签页自行重载。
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
                        // 每个页面各有队列与最近 GOP 回放，连上即可出画。
                        videoClient = this
                        videoClients++
                        // 先发 RND：页面需在 ontrack 前定渲染方案，否则会闪一下。
                        sendText("RND " + listener.videoRenderer() + " " +
                                (if (listener.canvasWebgl()) 1 else 0))
                        // STUN 端口给车机取 srflx（Tesla 跨网段）；地址用 location.hostname。
                        sendText("STUN " + StunServer.DEFAULT_PORT)
                        // 参数集若早已解析则补发：页面靠它建解码器/init segment。
                        sendText("CFG " + pic[0] + " " + pic[1] + " " + fmt.getOrElse(0) { 0 }
                                + " " + fmt.getOrElse(1) { 2 } + " 1")
                        if (cfg != null) {
                            sendBinaryFirst(cfg, 0, cfg.size)
                        }
                        // 紧接参数集补发完整 GOP；取样+入队须在 gopLock 内完成，避免实时帧插到回放前。
                        val cached = if (gopOpen) gopFrames.toList() else emptyList()
                        if (cached.isNotEmpty()) {
                            enqueueReplay(cached)
                            replayed = cached.size
                        }
                    }
                    // 补发最新媒体信息/进度/播放态：晚打开的页面别只在系统卡片上显示
                    // 占位「CarOne 投屏」，要等下一轮 0x10035/0x10026（可能几十秒才来）。
                    lastMediaInfo?.let { sendText(it) }
                    lastMediaPlaying?.let { sendText(it) }
                    lastMediaProgress?.let { sendText(it) }
                    // 系统媒体卡片只能有一个宿主。多标签页并存时，先连上的页面还留着
                    // 静音锚点在播、方控 handler 还注册着，会和这个页面抢音频焦点，
                    // 结果谁都建不起卡片、方控键一个都发不出来（日志里 "Browser media
                    // key" 0 条）。让旧页面让出媒体会话，画面/音频照常，不受影响。
                    val others = synchronized(wsClients) {
                        wsClients.filter { it !== this@Ws }
                    }
                    if (others.isNotEmpty()) {
                        for (w in others) {
                            w.sendText("YMS")
                        }
                        AppLog.i("WEB", "Told " + others.size
                                + " older page(s) to yield the system media session")
                    }
                    AppLog.i("WEB", "Page joined (now " + clientCount() + " browser(s) connected)")
                    if (replayed > 0) {
                        AppLog.i("WEB", "Replayed " + replayed
                                + " cached frames (a full GOP from the last IDR) so the page starts at once")
                    } else {
                        AppLog.i("WEB", "No complete GOP cached yet - the page waits for the next IDR")
                    }
                }
                // 未识别消息前 20 条打日志，便于发现前缀撞车或拼错。
                else -> {
                    if (unknownTexts++ < 20) {
                        AppLog.w("WEB", "Unrecognised message from the page: "
                                + s.take(60).replace('\n', ' '))
                    }
                }
            }
        }

        /** 读一帧，返回 (opcode, payload)；连接断开返回 null。 */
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

    /** WS 帧头（服务端帧不加掩码），视频大帧路径也用它省一次拷贝。 */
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

    /** 拼完整视频帧 [WS头][类型=2][关键帧标志][AU]，缓存与发送共用一份，避免大帧多拷几百 KB。 */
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

    /** 收到旧页面握手的次数（见 onText 的 H 分支）。 */
    private var legacyReloads = 0L

    /** 页面自检行的日志次数上限。 */
    private var pageStatLogs = 0

    /** 认不出的页面消息计数。 */
    private var unknownTexts = 0

    @Volatile
    private var videoSeen = 0L

    @Volatile
    private var videoSent = 0L

    @Volatile
    private var videoNoClient = 0L

    @Volatile
    private var videoKey = 0L

    /** 参数集帧推了几次（页面每张关键帧前收到一份，按字节去重）。 */
    @Volatile
    private var videoCfgSent = 0L

    /** 最大单个 AU 字节数：大帧决定单条 WS 消息大小，配合页面 stall/buf 定位花屏。 */
    @Volatile
    private var videoMaxAu = 0

    /** 累计收到的 AU 字节（用来算对端实际码率）。 */
    @Volatile
    private var videoBytesSeen = 0L

    /** 最近一次参数集帧：新页面可能在 SPS 解析后才连上，握手时补发。 */
    @Volatile
    private var videoConfig: ByteArray? = null

    /** 最近一段从 IDR 起的完整 GOP（拼好的 WS 帧），握手时整段回放。
     * 只存最近一段：超预算整段作废，回放半截 GOP 会从 P 图起步而花屏。
     */
    private val gopLock = Object()
    private val gopFrames = ArrayDeque<ByteArray>()
    private var gopBytes = 0L
    private var gopOpen = false

    companion object {
        /** HTTPS 默认端口 5679（避开 CarLife 的 7240/8240/…）；明文用 5678，老地址 307 跳转。 */
        const val DEFAULT_PORT = 5679

        /** 二进制帧类型：图片（JPEG）。见 Ws.sendImage 的头布局。 */
        const val TYPE_IMAGE: Byte = 3

        /** 图片帧头：[3][seq:4][w:2][h:2]，后跟完整 JPEG。 */
        const val IMAGE_HEAD = 9

        /** 图片窗口：帧率上限约等于窗口/RTT；取 3 以在车机高 RTT 下兼顾帧率与延迟。 */
        const val IMAGE_WINDOW = IceFallback.IMAGE_WINDOW_FAST

        /** HTTP 明文默认端口 5678，必须和 DEFAULT_PORT 不同。 */
        const val DEFAULT_HTTP_PORT = 5678

        /** 首字节/请求头等待超时：防止连上不说话的连接长期占线程。 */
        private const val SNIFF_TIMEOUT_MS = 3000

        /** 连内部 TLS 监听的上限：就在回环上，连不上说明自身出错。 */
        private const val CONNECT_TIMEOUT_MS = 3000

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        private const val OP_TEXT = 1
        private const val OP_BIN = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10

        /** 音频队列上限（帧）：每帧约 23ms，12 帧约 0.3 秒余量。 */
        private const val MAX_AUDIO_BACKLOG = 12

        /** 视频队列预算：超限整段丢、等关键帧。 */
        private const val MAX_VIDEO_BYTES = 6 * 1024 * 1024

        private const val MAX_VIDEO_FRAMES = 300

        /** GOP 缓存上限：够盖住一个关键帧间隔，又不长期占着几 MB。 */
        private const val MAX_GOP_FRAMES = 240
        private const val MAX_GOP_BYTES = 3 * 1024 * 1024

        /** 二进制帧类型字节（定义见 WebFrames）。 */
        private const val TYPE_AUDIO: Byte = WebFrames.TYPE_AUDIO.toByte()

        /** 单个 WS 帧上限。SDP 也就几 KB，1MB 非常宽松。 */
        private const val MAX_FRAME = 1 shl 20

        /** 浏览器页 HTML/CSS/JS（全内联），与监听/队列/音频 tap 无耦合，单独放一个文件。 */
        private val PAGE: String = BrowserPage.PAGE
    }
}
