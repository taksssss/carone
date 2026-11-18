package com.taksss.carlinkmonitor

import android.view.Surface
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * 浏览器模式的视频出口：把解码器吐出的画面转成 WebRTC 的视频轨。
 *
 * ## 为什么不是 PixelCopy + JPEG
 *
 * MJPEG 那条路每帧要做两件很贵的事：`PixelCopy` 把像素从 GPU 拷到 CPU、再
 * `Bitmap.compress(JPEG)` 压一遍。1920×880 下这两步就是几十毫秒，10fps 是它的天花板 ——
 * 调参数只会让画质/带宽变差，不会让帧率变高（第 140 章已经撞过这面墙）。
 *
 * 这里走的是全程不过 CPU 的路径：
 *
 * ```
 *   MediaCodec ──► Surface(SurfaceTexture) ──► OES 纹理
 *                                               │
 *                                     VideoFrame.TextureBuffer
 *                                               │
 *                              WebRTC 硬件 H.264 编码器（直接吃纹理）
 * ```
 *
 * 所以帧率上限变成「编码器能编多少」，而不是「拷贝+压缩能挤多少」。
 *
 * ## 为什么不换掉主投屏链路的 Surface
 *
 * 主链路（SurfaceView）是零拷贝直显，第 132~135 章反复验证过「中途换 Surface 就要
 * 重新等 IDR、还可能花屏」。所以这里**只在浏览器模式下**给解码器换一块输出面：
 * 浏览器模式下本机本来就不显示画面，没有「两边都要」的矛盾。
 *
 * ## 生命周期
 *
 * `start()` 建 EGL/纹理/轨，`surface()` 交给解码器，`stop()` 全拆。一个进程同时只服务
 * 一个浏览器（车机就一个屏）：第二个页面连上来会先顶掉第一个，而不是让两路编码抢 CPU。
 */
internal class RtcVideo {

    /** 状态变化（连上/断开/失败），在 WebRTC 回调线程上触发，调用方自己切回主线程。 */
    var onState: ((String) -> Unit)? = null

    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var pc: PeerConnection? = null

    /** 当前这条出站视频的 sender：连通之后再设一次码率，见 [applyBitrate] 的注释。 */
    private var sender: org.webrtc.RtpSender? = null
    private var surface: Surface? = null

    @Volatile
    private var width = 0

    @Volatile
    private var height = 0

    @Volatile
    private var running = false

    /** 最近一次「对端真的连上了」的时间，供状态卡显示。 */
    @Volatile
    var connectedAt = 0L
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun isRunning(): Boolean = running

    /**
     * 建好整条编码链路。失败返回 false，原因写 [lastError]。
     *
     * @param w 编码宽（像素，必须偶数 —— H.264 的 4:2:0 不接奇数）
     * @param h 编码高
     */
    fun start(w: Int, h: Int): Boolean {
        if (running) {
            return true
        }
        val f = Rtc.factory() ?: run {
            lastError = "PeerConnectionFactory is not ready"
            return false
        }
        val eglCtx = Rtc.eglContext() ?: run {
            lastError = "no EGL context"
            return false
        }
        if (w < 16 || h < 16) {
            lastError = "picture size is not known yet ($w x $h)"
            return false
        }
        try {
            width = w and 0xFFFE
            height = h and 0xFFFE
            val sth = SurfaceTextureHelper.create("carlinkmonitor-rtc-capture", eglCtx)
            helper = sth
            sth.setTextureSize(width, height)
            val vs = f.createVideoSource(false)
            source = vs
            val vt = f.createVideoTrack("carlinkmonitor-video", vs)
            track = vt

            // 解码器直接往这块 Surface 上解 —— 它背后就是上面那条纹理
            surface = Surface(sth.surfaceTexture)

            // 150 起的 API 直接给一个 VideoFrame（里面已经是 OES 纹理 + 变换矩阵），
            // 不需要自己拼 TextureBufferImpl，也不用手工算旋转
            sth.startListening { frame -> onCaptured(frame) }
            // 没有这一步，VideoSource 会认为自己「没在采集」，onFrameCaptured 全被丢掉
            vs.capturerObserver.onCapturerStarted(true)
            running = true
            lastError = null
            AppLog.i("RTC", "Video path ready: " + width + "x" + height
                    + " (decoder renders into an OES texture, encoder eats it directly)")
            return true
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName + ": " + (t.message ?: "")
            AppLog.w("RTC", "Cannot start the video path (" + lastError + ")")
            stop()
            return false
        }
    }

    /** 交给解码器的输出面。**只在浏览器模式下用**，见类注释。 */
    fun surface(): Surface? = surface

    /** 分辨率变了要同步给纹理和编码器，否则编出来的画面会切成一条一条的。 */
    fun setSize(w: Int, h: Int) {
        val nw = w and 0xFFFE
        val nh = h and 0xFFFE
        if (nw < 16 || nh < 16 || (nw == width && nh == height)) {
            return
        }
        width = nw
        height = nh
        try {
            helper?.setTextureSize(nw, nh)
            AppLog.i("RTC", "Video path resized to " + nw + "x" + nh)
        } catch (t: Throwable) {
            AppLog.w("RTC", "Cannot resize the video path: " + t.javaClass.simpleName)
        }
    }

    /**
     * 取到一帧就交给编码器。这个回调运行在 SurfaceTextureHelper 自己的线程上。
     *
     * ★ **绝对不要在这里 `frame.release()`。**
     *
     * 我按老样例写过一次「onFrameCaptured 之后 release」，真机上是立刻崩：
     *
     * ```
     * java.lang.IllegalStateException: release() called on an object with refcount < 1
     *   at org.webrtc.TextureBufferImpl.release
     *   at org.webrtc.SurfaceTextureHelper.tryDeliverTextureFrame
     * ```
     *
     * 150 这套 API 里，`startListening(VideoSink)` 是**由 SurfaceTextureHelper 自己**
     * 在交付之后释放那一帧（`tryDeliverTextureFrame` 末尾），调用方只是借用。
     * 我们再放一次就成了重复释放，refcount 直接穿底。
     *
     * 也就是说「纹理池化、必须还回去」这件事它自己管了 —— 我们要做的只是**别多手**。
     */
    private fun onCaptured(frame: VideoFrame?) {
        val vs = source ?: return
        if (frame == null || width <= 0 || height <= 0) {
            return
        }
        try {
            vs.capturerObserver.onFrameCaptured(frame)
        } catch (t: Throwable) {
            AppLog.w("RTC", "Encoding a frame failed: " + t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------ 信令

    /**
     * 处理浏览器发来的 offer，同步返回 answer（SDP 里已内联 ICE 候选）。
     *
     * 用「非 trickle」：等候选收齐再回一个完整 SDP。同一局域网只有 host 候选，
     * 收齐通常几十毫秒；换来的是页面那边不需要一条额外的候选通道。
     */
    fun answer(offer: String): String? {
        val f = Rtc.factory() ?: run {
            lastError = "PeerConnectionFactory is not ready"
            return null
        }
        val vt = track ?: run {
            lastError = "video track is not ready"
            return null
        }
        // offer 里带几个候选是「ICE 能不能通」的第一手证据：0 个就意味着页面
        // 的 gathering 没跑起来（个别车机 WebView 会这样），那条路只能靠页面
        // 后续的 trickle 补（见 [addCandidate]）。
        //
        // **地址也打出来**：Chrome/WebView 会把 host 候选的 IP 换成
        // `<uuid>.local`（mDNS 隐私保护），而 native WebRTC 解不了这种名字 ——
        // 那时 ICE 会一路 CHECKING 到超时，日志里只有这一行能证明是它。
        val inside = offerCandidates(offer)
        AppLog.i("RTC", "Offer received (" + offer.length + "B, "
                + inside.size + " candidate(s) inside)")
        for (c in inside.take(3)) {
            AppLog.i("RTC", "  peer candidate: " + c)
        }
        // 候选可能比 offer 先到（页面 gather 完就先发了小包，而 offer 还在等
        // waitIce 的那 600ms）—— closePeer 会清队列，所以先接住，建好 PC 再放回去
        val early = ArrayList<IceCandidate>()
        synchronized(pending) {
            early.addAll(pending)
            pending.clear()
        }
        closePeer()
        try {
            val cfg = PeerConnection.RTCConfiguration(emptyList<PeerConnection.IceServer>())
            cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // 局域网直连：不配 STUN/TURN。配上反而会让「开始」多等几秒去试一个
            // 根本用不上的外部服务器（车机通常没有外网）
            cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            val conn = f.createPeerConnection(cfg, observer) ?: run {
                lastError = "createPeerConnection returned null"
                return null
            }
            pc = conn
            val sender = conn.addTrack(vt, listOf("carlinkmonitor"))
            val sdp = SessionDescription(SessionDescription.Type.OFFER, offer)
            if (!awaitSetRemote(conn, sdp)) {
                lastError = "setRemoteDescription failed (the offer is malformed?)"
                return null
            }
            // 页面在 offer 之后陆续 trickle 过来的候选，这一刻之前只能排队
            synchronized(pending) { pending.addAll(early) }
            flushPending(conn)
            val answerSdp = awaitAnswer(conn) ?: run {
                lastError = "createAnswer failed"
                return null
            }
            if (!awaitSetLocal(conn, answerSdp)) {
                lastError = "setLocalDescription failed"
                return null
            }
            this@RtcVideo.sender = sender
            applyBitrate(sender)
            startStats(conn)
            // 等候选收齐再取 localDescription，这样 SDP 里自带 a=candidate。
            //
            // **候选数为 0 时必须判失败**：一份没有 a=candidate 的 answer 发出去，
            // 浏览器会一直等到 ICE 超时（约 5 秒）再来一轮 —— 现场就是「刚连上的
            // 十几秒里连着失败两次才成功」，用户感觉到的就是「刚连上很卡」。
            // 宁可当场失败、让页面立刻重试，也不要发一份注定连不上的 SDP。
            var out = waitCandidates(conn)
            if (countCandidates(out) == 0) {
                AppLog.w("RTC", "No ICE candidate in the answer yet, waiting one more round")
                Thread.sleep(400)
                out = conn.localDescription?.description
            }
            if (out.isNullOrEmpty()) {
                lastError = "localDescription is empty"
                return null
            }
            val cands = countCandidates(out)
            if (cands == 0) {
                lastError = "no ICE candidate (network not ready?)"
                AppLog.w("RTC", "Answer has no candidate, refusing to send it (" + out.length + "B)")
                return null
            }
            AppLog.i("RTC", "Answer ready (" + out.length + "B, " + cands + " candidate(s), gathering "
                    + conn.iceGatheringState() + ")")
            return out
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName + ": " + (t.message ?: "")
            AppLog.w("RTC", "Cannot answer the offer (" + lastError + ")")
            return null
        }
    }

    /**
     * 把编码码率抬上去。
     *
     * 默认的 RtpParameters 不给 maxBitrateBps，靠带宽估计（BWE）自己爬。局域网里
     * BWE 没有拥塞信号，会长时间停在一两兆 —— 1920×880 在这个码率下**一有动作就糊成
     * 一片方块**（静止画面帧间几乎不变，所以看着很清楚，正好对上实测描述）。
     *
     * 同一局域网、单路 1920 宽的视频，给 12Mbps 上限、2.5Mbps 下限是安全的：
     * 上限只是允许它用，下限保证编码器不会为了省带宽先把画质牺牲掉。
     */
    private fun applyBitrate(sender: org.webrtc.RtpSender?) {
        val s = sender ?: return
        try {
            val p = s.parameters
            // encodings 在 setLocalDescription 之后才有内容；万一还是空，说明时机没到，
            // 记一笔 —— 否则「设了个空数组」看起来像成功，实际码率还是默认值
            if (p.encodings.isEmpty()) {
                AppLog.w("RTC", "No RTP encoding to configure yet (bitrate stays at the default)")
                return
            }
            for (enc in p.encodings) {
                enc.maxBitrateBps = MAX_BITRATE_BPS
                enc.minBitrateBps = MIN_BITRATE_BPS
                enc.maxFramerate = MAX_FPS
                enc.active = true
            }
            s.parameters = p
            AppLog.i("RTC", "Video bitrate window " + (MIN_BITRATE_BPS / 1000) + "-"
                    + (MAX_BITRATE_BPS / 1000) + "kbps, up to " + MAX_FPS + "fps ("
                    + p.encodings.size + " encoding)")
        } catch (t: Throwable) {
            // 设置失败只是回到默认码率，不影响能不能出画
            AppLog.w("RTC", "Cannot raise the video bitrate: " + t.javaClass.simpleName)
        }
    }

    /**
     * 每 5 秒打一行「出站画面」的实况。
     *
     * 用户报「一开始很卡」时，光看我们的日志分不清是**编码器没跟上**、**码率没爬上来**
     * 还是**接收端在丢包**。这一行把三者分开：
     *
     * ```
     *   fps 上不去 + limit=cpu      → 编码器是瓶颈（想别的办法降负载）
     *   fps 正常 + target 很低      → 带宽估计压在低位（码率还没爬上来）
     *   target 很高 + limit=bandwidth → 对端真的在丢包（网络问题）
     * ```
     *
     * 不引 typed stats 类：`RTCStats.members` 是个 Map，按 key 取就好，
     * 这样 webrtc 换版本改了字段也不会编译不过。
     */
    private fun startStats(conn: PeerConnection) {
        val t = Thread({
            while (running && pc === conn) {
                try {
                    Thread.sleep(5000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                try {
                    conn.getStats { report ->
                        try {
                            for (st in report.statsMap.values) {
                                if (st.type != "outbound-rtp") {
                                    continue
                                }
                                val m = st.members
                                val fps = m["framesPerSecond"]
                                val target = (m["targetBitrate"] as? Number)?.toLong() ?: 0L
                                val sent = (m["bytesSent"] as? Number)?.toLong() ?: 0L
                                AppLog.i("RTC", "outbound-rtp fps=" + fps
                                        + " target=" + (target / 1000) + "kbps"
                                        + " limit=" + (m["qualityLimitationReason"] ?: "?")
                                        + " sent=" + (sent / 1024) + "KB")
                            }
                        } catch (ignored: Throwable) {
                            // 统计拿不到不影响出画
                        }
                    }
                } catch (ignored: Throwable) {
                    // 同上
                }
            }
        }, "carlinkmonitor-rtc-stats")
        t.isDaemon = true
        t.start()
    }

    /** 等 ICE 候选收齐（最多 [ICE_WAIT_MS]），然后取 localDescription。 */
    private fun waitCandidates(conn: PeerConnection): String? {        val deadline = System.currentTimeMillis() + ICE_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (conn.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                break
            }
            Thread.sleep(20)
        }
        return conn.localDescription?.description
    }

    private fun countCandidates(sdp: String?): Int {
        if (sdp.isNullOrEmpty()) {
            return 0
        }
        var n = 0
        for (line in sdp.lineSequence()) {
            if (line.startsWith("a=candidate:")) {
                n++
            }
        }
        return n
    }

    /** SDP 里的候选原文（去掉 `a=` 前缀），诊断 mDNS / 不可达地址时直接看这一行。 */
    private fun offerCandidates(sdp: String): List<String> {
        val out = ArrayList<String>(8)
        for (line in sdp.lineSequence()) {
            if (line.startsWith("a=candidate:")) {
                out.add(line.substring(2))
            }
        }
        return out
    }

    private fun awaitSetRemote(conn: PeerConnection, sdp: SessionDescription): Boolean =
        latch { obs -> conn.setRemoteDescription(obs, sdp) }

    private fun awaitSetLocal(conn: PeerConnection, sdp: SessionDescription): Boolean =
        latch { obs -> conn.setLocalDescription(obs, sdp) }

    private fun latch(call: (SdpObserver) -> Unit): Boolean {
        var ok = false
        val done = java.util.concurrent.CountDownLatch(1)
        call(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) = Unit
            override fun onSetSuccess() {
                ok = true
                done.countDown()
            }

            override fun onCreateFailure(p0: String?) = done.countDown()
            override fun onSetFailure(p0: String?) = done.countDown()
        })
        done.await(SDP_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        return ok
    }

    private fun awaitAnswer(conn: PeerConnection): SessionDescription? {
        var sdp: SessionDescription? = null
        val done = java.util.concurrent.CountDownLatch(1)
        val cons = MediaConstraints()
        // 只要 recvonly 的视频：音频走 PCM over WebSocket（见 WebBridge），
        // RTC 的音频链路要 AudioDeviceModule 和录音权限，代价远大于收益
        conn.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {
                sdp = p0
                done.countDown()
            }

            override fun onSetSuccess() = Unit
            override fun onCreateFailure(p0: String?) = done.countDown()
            override fun onSetFailure(p0: String?) = Unit
        }, cons)
        done.await(SDP_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        return sdp
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            AppLog.i("RTC", "ICE " + state)
            if (state == PeerConnection.IceConnectionState.CONNECTED
                || state == PeerConnection.IceConnectionState.COMPLETED
            ) {
                connectedAt = System.currentTimeMillis()
                // 连通之后再设一次码率：引擎在「还没 negotiated」时会忽略一次
                // SetParameters，等通道真的通了再设一次才会落到编码器的目标码率上
                // （现场表现就是「一开始糊/卡，过十几秒才清楚」）。
                applyBitrate(sender)
                onState?.invoke("connected")
            } else if (state == PeerConnection.IceConnectionState.FAILED) {
                // **FAILED 和 DISCONNECTED 要分开**：DISCONNECTED 可能只是抖一下
                // （切后台、对端短暂丢包），这时切 MJPEG 会把本来能恢复的画面扔掉；
                // FAILED 是不可逆的，继续等只会让用户对着黑屏多站十几秒。
                onState?.invoke("failed")
            } else if (state == PeerConnection.IceConnectionState.DISCONNECTED) {
                onState?.invoke("lost")
            }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(candidate: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) = Unit
        override fun onSignalingChange(p0: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionReceivingChange(p0: Boolean) = Unit
        override fun onAddStream(p0: MediaStream?) = Unit
        override fun onRemoveStream(p0: MediaStream?) = Unit
        override fun onDataChannel(p0: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) = Unit
        override fun onTrack(p0: RtpTransceiver?) = Unit
    }

    // ------------------------------------------------------------ trickle
    //
    // 非 trickle（answer 里内联候选）只解决了「浏览器拿不到我们的地址」。反方向没有解：
    // 页面那份 offer 里若一个 `a=candidate` 都没有，我们永远不知道浏览器监听在哪个
    // 地址上，ICE 只能一路 CHECKING 到 15 秒超时 —— 现场就是「打开后一直黑屏」，
    // 日志里 `outbound-rtp sent=0KB`、`ICE FAILED` 各来一遍（第 151 章）。
    //
    // 所以候选改成**双向**：页面 offer 照旧（快路径），同时把每个候选单独送过来。
    // 这里要缓存 —— 候选可能在 PeerConnection 建好之前就到达（页面先发 offer 再 gather）。

    private val pending = ArrayList<IceCandidate>()

    /**
     * 收一条页面 trickle 过来的候选。
     *
     * @param cand 形如 `candidate:1 1 udp 2130706431 192.168.31.23 51234 typ host`
     */
    fun addCandidate(mid: String, index: Int, cand: String) {
        if (cand.isEmpty()) {
            return
        }
        val c = IceCandidate(mid, index, cand)
        val conn = pc
        if (conn == null) {
            synchronized(pending) {
                if (pending.size < MAX_PENDING_CANDIDATES) {
                    pending.add(c)
                }
            }
            return
        }
        try {
            conn.addIceCandidate(c)
            AppLog.i("RTC", "Remote candidate added (" + mid + "/" + index + ") " + cand)
        } catch (t: Throwable) {
            AppLog.w("RTC", "Cannot add the remote candidate ("
                    + t.javaClass.simpleName + ") " + cand)
        }
    }

    private fun flushPending(conn: PeerConnection) {
        val list: List<IceCandidate>
        synchronized(pending) {
            list = ArrayList(pending)
            pending.clear()
        }
        for (c in list) {
            try {
                conn.addIceCandidate(c)
                AppLog.i("RTC", "Remote candidate added from the queue: " + c.sdp)
            } catch (t: Throwable) {
                AppLog.w("RTC", "Cannot add a queued candidate ("
                        + t.javaClass.simpleName + ")")
            }
        }
        if (list.isNotEmpty()) {
            AppLog.i("RTC", "Flushed " + list.size + " candidate(s) that arrived early")
        }
    }

    fun closePeer() {
        try {
            pc?.close()
        } catch (ignored: Throwable) {
            // 关闭失败不影响后续：新连接会覆盖这个引用
        }
        pc = null
        sender = null
        connectedAt = 0L
        // 旧连接的候选对新连接没用，留着只会在下一轮被加到一个无关的 PC 上
        synchronized(pending) { pending.clear() }
    }

    fun stop() {
        running = false
        closePeer()
        try {
            source?.capturerObserver?.onCapturerStarted(false)
        } catch (ignored: Throwable) {
            // 停采集失败无补救手段
        }
        try {
            helper?.stopListening()
        } catch (ignored: Throwable) {
            // 同上
        }
        try {
            surface?.release()
        } catch (ignored: Throwable) {
            // 同上
        }
        surface = null
        try {
            track?.dispose()
        } catch (ignored: Throwable) {
            // 同上
        }
        track = null
        try {
            source?.dispose()
        } catch (ignored: Throwable) {
            // 同上
        }
        source = null
        try {
            helper?.dispose()
        } catch (ignored: Throwable) {
            // 同上
        }
        helper = null
        width = 0
        height = 0
    }

    private companion object {
        /** 等 ICE 候选收齐的上限。局域网 host 候选通常 50ms 内就齐了。 */
        const val ICE_WAIT_MS = 2500L

        const val SDP_TIMEOUT_MS = 4000L

        /** 局域网单路视频的码率窗口：见 [applyBitrate]。 */
        const val MAX_BITRATE_BPS = 12_000_000
        const val MIN_BITRATE_BPS = 2_500_000
        const val MAX_FPS = 30

        /** 提前到达的候选最多排这么多（一台机器通常 3~8 条，不会更多）。 */
        const val MAX_PENDING_CANDIDATES = 32
    }
}
