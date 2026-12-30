package com.taksssss.carone

import android.content.Context
import android.net.Network
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Arrays
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仪表投屏会话：拿已核对身份的 P2P 路由 + 本机解码器的输出面，
 * 把车机画面按仪表型号编码并送出去。
 *
 * 为什么不复用浏览器那条路：浏览器把压缩帧直传给车机解码，仪表要固定
 * 分辨率 / 帧率 / Baseline，必须重编码；协议也是各厂商私有的，跟 WebSocket 无关。
 */
internal class ClusterSession(
    private val context: Context,
    private val model: ClusterModel,
    private val route: ClusterP2p.Route,
    private val log: (String) -> Unit,
    private val stats: (String) -> Unit,
    private val finished: (String) -> Unit
) {
    private val profile = model.profile
    private val stopped = AtomicBoolean(false)
    private var encoder: ClusterEncoder? = null
    private var jpegPump: ClusterJpegPump? = null
    private var pxc: ClusterPxc? = null
    private var yunmo: ClusterYunmo? = null
    private var shouqu: ClusterShouqu? = null
    private var kove: ClusterKove? = null
    private var easyConn: ClusterEasyConn? = null
    private var thinker: ClusterThinkerRide? = null
    private var zxmoto: ClusterZxmoto? = null
    private var video: DatagramSocket? = null
    private var control: DatagramSocket? = null
    private var kcp: ClusterKcp? = null
    private var worker: Thread? = null
    private var sequence = 0
    private var packets = 0L
    private var octets = 0L
    private var frames = 0L
    private var replies = 0
    private var counter = 0

    /** 直通：手机原始 Annex-B 直接封包送仪表，不解码不重编码。 */
    @Volatile
    private var passthrough = false

    fun setPassthrough(on: Boolean) {
        passthrough = on
    }

    fun isPassthrough(): Boolean = passthrough

    /** 手机原始 H.264 一帧 → 仪表协议。直通时由 onAccessUnit 直接调。 */
    fun feedRaw(au: ByteArray, ts: Long, key: Boolean) {
        if (stopped.get() || !passthrough) {
            return
        }
        sendFrame(au, key, ts)
    }

    val title: String
        get() = model.title + " · " + profile.label

    fun isRunning(): Boolean = !stopped.get()

    /** 解码器该往哪个 Surface 出帧；编码器没起来时为 null。 */
    fun decoderSurface(): android.view.Surface? = jpegPump?.surface() ?: encoder?.surface()

    fun start(): Boolean {
        if (stopped.get()) {
            return false
        }
        if (passthrough) {
            // 直通不需要取帧面/重编码器：原始 AU 直接封包。仍需下面两条传输通道。
            worker = Thread({ run() }, "carone-cluster-send").apply {
                isDaemon = true
                start()
            }
            return true
        }
        if (profile.codec == ClusterCodec.JPEG) {
            val pump = ClusterJpegPump(profile, log) { jpeg ->
                try {
                    when (profile.transport) {
                        ClusterTransport.YUNMO_TCP -> yunmo?.send(jpeg)
                        ClusterTransport.SHOUQU_JPEG_TCP -> shouqu?.offer(jpeg)
                        else -> pxc?.sendJpeg(jpeg)
                    }
                    frames++
                    true
                } catch (t: Throwable) {
                    if (!stopped.get()) {
                        log("JPEG 送帧失败：" + t.javaClass.simpleName)
                    }
                    false
                }
            }
            if (!pump.start()) {
                finished("JPEG 取帧器初始化失败")
                return false
            }
            jpegPump = pump
        } else {
            val enc = ClusterEncoder(profile, log)
            val sink = ClusterEncoder.Sink { data, key, ts -> sendFrame(data, key, ts) }
            if (!enc.start(sink)) {
                finished("编码器初始化失败")
                return false
            }
            encoder = enc
        }
        worker = Thread({ run() }, "carone-cluster-send").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun bindSocket(port: Int): DatagramSocket {
        val s = DatagramSocket(null)
        try {
            if (route.network != null) {
                route.network.bindSocket(s)
            }
            s.bind(InetSocketAddress(route.local, port))
            s.connect(route.remote, port)
            soTimeout(s, 1)
            s.sendBufferSize = 256 * 1024
            return s
        } catch (t: Throwable) {
            s.close()
            throw t
        }
    }

    private fun soTimeout(s: DatagramSocket, ms: Int) {
        s.soTimeout = ms
    }

    private fun run() {
        var failure: Throwable? = null
        try {
            when (profile.transport) {
                ClusterTransport.TAILING_TCP, ClusterTransport.ZEEHO_TCP,
                ClusterTransport.ZEEHO_SE_PLUS_TCP, ClusterTransport.ZEEHO_AE2_TCP,
                ClusterTransport.VOGE_PXC, ClusterTransport.TAILING_SEVEN -> runPxc()
                ClusterTransport.DIRECT, ClusterTransport.KCP -> runUdp()
                ClusterTransport.YUNMO_TCP -> runYunmo()
                ClusterTransport.SHOUQU_JPEG_TCP, ClusterTransport.SHOUQU_SQ_TCP -> runShouqu()
                ClusterTransport.KOVE_450RR_TCP, ClusterTransport.KOVE_800X_EY_TCP -> runKove()
                ClusterTransport.THINKERRIDE_TCP -> runThinkerRide()
                ClusterTransport.ZXMOTO_820R_TCP, ClusterTransport.ZXMOTO_500RR_TCP -> runZxmoto()
                else -> if (profile.transport.isEasyConn) {
                    runEasyConn()
                } else {
                    throw IllegalStateException("该车型协议尚未接入：" + profile.transport.tag)
                }
            }
        } catch (t: Throwable) {
            failure = t
            if (!stopped.get()) {
                log("仪表会话失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            }
        } finally {
            log("会话结束：编码 " + frames + " 帧 / " + packets + " 包 / " +
                octets / 1024 + " KiB" + (if (kcp != null) "" else " / RTCP 回应 " + replies + " 次"))
            cleanup()
            finished(failure?.message ?: "仪表投屏已停止")
        }
    }

    /** 云摩（凯越 625X / 摩托莫里尼）：连接后等退出，JPEG 由取帧回调走 yunmo.send。 */
    private fun runYunmo() {
        val session = ClusterYunmo()
        yunmo = session
        session.start(route, profile.width, profile.height)
        log("云摩仪表已就绪：" + profile.width + "×" + profile.height + " JPEG")
        while (!stopped.get()) {
            Thread.sleep(50)
        }
    }

    /** 首驱：4.3/5 寸 JPEG 走 offer 轮询，6.2 寸 H.264 走 sendVideo。 */
    private fun runShouqu() {
        val session = ClusterShouqu(context, route, profile)
        shouqu = session
        val height = session.start()
        log("首驱仪表已就绪：画面高度 " + height)
        while (!stopped.get()) {
            Thread.sleep(50)
        }
    }

    /** 凯越 450RR / 800X：H.264 逐帧，非硬汉每 2 秒保活。 */
    private fun runKove() {
        val hard = profile.transport == ClusterTransport.KOVE_800X_EY_TCP
        val session = ClusterKove(hard)
        kove = session
        session.start(route)
        log("凯越仪表已就绪：" + (if (hard) "800X 硬汉" else "450RR 曼岛Ⅱ"))
        var nextTick = System.nanoTime() / 1_000_000L
        while (!stopped.get()) {
            val now = System.nanoTime() / 1_000_000L
            if (now >= nextTick) {
                session.tick(now)
                nextTick = now + 500
            }
            Thread.sleep(50)
        }
    }

    /** ThinkerRide（凯越 450R / 450 Rally / 800X）：仪表回连三个 TCP 通道。 */
    private fun runThinkerRide() {
        val session = ClusterThinkerRide(route.local, route.remote, profile, log)
        thinker = session
        try {
            session.start()
        } catch (t: Throwable) {
            thinker = null
            try {
                session.close()
            } catch (ignored: Throwable) {
                // 启动失败时句柄已经关过，忽略二次关闭异常。
            }
            throw t
        }
        log("ThinkerRide 仪表已就绪：" + profile.label)
        while (!stopped.get()) {
            Thread.sleep(50)
        }
    }

    /** 张雪 820R / 500RR：EYLink 镜像 TCP，500RR 另开消息通道。 */
    private fun runZxmoto() {
        val session = ClusterZxmoto(route, profile, log)
        zxmoto = session
        try {
            session.start()
        } catch (t: Throwable) {
            zxmoto = null
            try {
                session.close()
            } catch (ignored: Throwable) {
                // 启动失败时句柄已经关过，忽略二次关闭异常。
            }
            throw t
        }
        while (!stopped.get()) {
            Thread.sleep(50)
        }
    }

    /** 通用 EasyConn（春风/贝纳利/无极/升仕/钱江/本田/赛科龙）。 */
    private fun runEasyConn() {
        val session = ClusterEasyConn(context, route, profile, log)
        easyConn = session
        session.start()
        log("EasyConn 仪表已就绪：" + profile.label)
        while (!stopped.get()) {
            Thread.sleep(50)
        }
    }

    private fun runPxc() {
        val zeeho = profile.transport.isZeeho
        val qj550Es = model == ClusterModel.QJ_SAISA_550_ES
        val session = ClusterPxc(
            context, route.local, route.remote, route.network, route.name, zeeho, profile,
            log, { t -> if (!stopped.get()) log("PXC 失败：" + t.message) },
            qj550Es = qj550Es
        )
        pxc = session
        session.start()
        while (!stopped.get()) {
            Thread.sleep(50)
        }
    }

    private fun runUdp() {
        video = bindSocket(ClusterProtocol.VIDEO_PORT)
        control = bindSocket(ClusterProtocol.CONTROL_PORT)
        log("UDP 已绑定 " + route.local.hostAddress + ":5012/5013 → " + route.remote.hostAddress)
        val k = if (profile.transport == ClusterTransport.KCP) setupKcp() else null
        kcp = k
        val began = System.currentTimeMillis()
        var nextBeat = began + 1000
        var nextStats = began + 1000
        val probes = LinkedHashMap<Int, Long>()
        while (!stopped.get()) {
            val now = System.currentTimeMillis()
            if (k != null) {
                drainKcp(k)
                k.update(now)
                if (k.getState() < 0) {
                    throw java.io.IOException("七寸 KCP 连接失效，请停止后重新连接仪表")
                }
            }
            val ctl = control
            if (ctl != null) {
                if (now >= nextBeat) {
                    val beat = ClusterProtocol.heartbeat(++counter)
                    ctl.send(DatagramPacket(beat, beat.size))
                    probes[counter] = now
                    while (probes.size > 8) {
                        probes.remove(probes.keys.first())
                    }
                    nextBeat = now + 1000
                }
                for (n in 0 until 8) {
                    val response = DatagramPacket(ByteArray(2048), 2048)
                    try {
                        ctl.receive(response)
                    } catch (t: SocketTimeoutException) {
                        break
                    }
                    val p = Arrays.copyOf(response.data, response.length)
                    val id = ClusterProtocol.heartbeatReply(p)
                    val sent = if (id >= 0) probes.remove(id) else null
                    if (sent != null) {
                        replies++
                        log("RTCP #" + id + " 回应，往返 " + (System.currentTimeMillis() - sent) + "ms")
                    }
                }
            }
            if (now >= nextStats) {
                stats(title + "\n编码 " + frames + " 帧 · " + packets + " 包 / " +
                    octets / 1024 + " KiB\nRTCP 回应 " + replies + " 次")
                nextStats = now + 1000
            }
            Thread.sleep(1)
        }
    }

    private fun setupKcp(): ClusterKcp {
        val ctl = control ?: throw java.io.IOException("控制通道未就绪")
        val initial = ClusterProtocol.heartbeat(0)
        ctl.send(DatagramPacket(initial, initial.size))
        val reset = ClusterProtocol.bye()
        ctl.send(DatagramPacket(reset, reset.size))
        val deadline = System.currentTimeMillis() + 3000
        var conv: Long? = null
        while (!stopped.get() && System.currentTimeMillis() < deadline) {
            val response = DatagramPacket(ByteArray(2048), 2048)
            try {
                ctl.receive(response)
            } catch (t: SocketTimeoutException) {
                continue
            }
            val reply = Arrays.copyOf(response.data, response.length)
            if (ClusterProtocol.heartbeatReply(reply) == 0 && reply.size == 24) {
                conv = ClusterProtocol.kcpConversation(reply)
                break
            }
        }
        if (conv == null) {
            throw java.io.IOException("七寸未完成 KCP 会话协商，请检查仪表投屏模式")
        }
        val k = ClusterKcp(conv) { data, len ->
            if (stopped.get()) {
                throw java.io.IOException("已停止")
            }
            video?.send(DatagramPacket(data, len))
            packets++
            octets += len.toLong()
        }
        k.setNodelay(1, 10, 2, true)
        k.setMtu(1400)
        k.setWndSize(10240, 10240)
        log("七寸 KCP 协商完成：conv=" + conv + "，MTU1400，窗口10240")
        return k
    }

    private fun drainKcp(k: ClusterKcp) {
        val v = video ?: return
        for (n in 0 until 16) {
            val ack = DatagramPacket(ByteArray(2048), 2048)
            try {
                v.receive(ack)
            } catch (t: SocketTimeoutException) {
                break
            }
            k.input(Arrays.copyOf(ack.data, ack.length))
        }
    }

    /** 编码线程回调：按型号协议封包并发出去。 */
    private fun sendFrame(data: ByteArray, key: Boolean, timestampMs: Long) {
        if (stopped.get()) {
            return
        }
        try {
            when (profile.transport) {
                ClusterTransport.TAILING_TCP -> {
                    // 台铃的 JPEG 由 jpegPump 直接送，H.264 编码器这条路用不上。
                }
                ClusterTransport.ZEEHO_TCP -> {
                    pxc?.sendAvc(data)
                    frames++
                }
                ClusterTransport.KCP, ClusterTransport.DIRECT -> {
                    val k = kcp
                    val sink = ClusterProtocol.Sink { p ->
                        if (k != null) {
                            k.send(p)
                            k.flush()
                        } else {
                            video?.send(DatagramPacket(p, p.size))
                            packets++
                            octets += p.size.toLong()
                        }
                    }
                    ClusterProtocol.sendH264(data, timestampMs, key, true, intArrayOf(sequence), sink)
                    frames++
                }
                ClusterTransport.KOVE_450RR_TCP, ClusterTransport.KOVE_800X_EY_TCP -> {
                    kove?.send(data, timestampMs)
                    frames++
                }
                ClusterTransport.SHOUQU_SQ_TCP -> {
                    shouqu?.sendVideo(data)
                    frames++
                }
                ClusterTransport.YUNMO_TCP -> Unit  // JPEG 路径，由 jpegPump 回调走 yunmo.send。
                ClusterTransport.THINKERRIDE_TCP -> {
                    thinker?.send(data)
                    frames++
                }
                ClusterTransport.ZXMOTO_820R_TCP, ClusterTransport.ZXMOTO_500RR_TCP -> {
                    zxmoto?.send(data, timestampMs)
                    frames++
                }
                else -> if (profile.transport.isEasyConn) {
                    easyConn?.sendAvc(data)
                    frames++
                }
            }
        } catch (t: Throwable) {
            if (!stopped.get()) {
                log("送帧失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            }
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) {
            return
        }
        encoder?.close()
        jpegPump?.close()
        cleanup()
        worker?.interrupt()
        log("已请求停止仪表投屏")
    }

    private fun cleanup() {
        try {
            control?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        control = null
        try {
            video?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        video = null
        try {
            pxc?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        pxc = null
        try {
            yunmo?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        yunmo = null
        try {
            shouqu?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        shouqu = null
        try {
            kove?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        kove = null
        try {
            easyConn?.cancelVideoRead()
            easyConn?.finishMedia()
            easyConn?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        easyConn = null
        try {
            thinker?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        thinker = null
        try {
            zxmoto?.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        zxmoto = null
    }
}
