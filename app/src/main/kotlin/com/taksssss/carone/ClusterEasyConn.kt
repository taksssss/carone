package com.taksssss.carone

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/**
 * 通用 EasyConn PXC 协议（春风/贝纳利/无极/升仕/钱江/本田/赛科龙），
 * 移植自 CarWithin android-v1.1.5 的 TailingConnection.easyConn* 分支。
 * SPDX AGPL-3.0-only。独立类，不改动已验证的台铃/极核 [ClusterPxc]。
 * 媒体协商/会话判定纯逻辑在 [ClusterEasyConnFrames] 可自测。
 */
internal class ClusterEasyConn(
    private val context: Context,
    private val route: ClusterP2p.Route,
    private val profile: ClusterProfile,
    private val onLog: (String) -> Unit,
    /** SR250GT 每 30 帧回调一次帧确认时刻（上游 acknowledged），供会话层做 lag 判定。 */
    private val onFrameAck: (() -> Unit)? = null
) : AutoCloseable {
    private val hondaWake = profile.transport.isHondaWake
    private val hondaTft = profile.transport.isHondaTft
    private val resources = CopyOnWriteArrayList<Closeable>()
    private val threads = Executors.newCachedThreadPool()
    private val identified = CountDownLatch(1)
    private val videoArrived = CountDownLatch(1)
    private val mediaStarted = CountDownLatch(1)
    @Volatile private var closed = false
    @Volatile private var failure: IOException? = null
    private var keys: KeyPair? = null
    private var phoneId: String? = null
    private var instrumentIdentity: String? = null
    @Volatile private var video: Socket? = null
    @Volatile private var reverseControl: Socket? = null
    @Volatile private var mediaWidth = 0
    @Volatile private var mediaHeight = 0
    private var switchFrontPending = false

    // v1.1.5 会话行为：帧计数、命令去重汇总、RC401 双控制通道、SR250GT 断线重连判定。
    private var framesSent = 0
    private val controlCodes = LinkedHashSet<String>()
    private val mediaCodes = LinkedHashSet<String>()
    private var summaryLogged = false
    private val rcControls = CopyOnWriteArrayList<Socket>()
    private var identifiedLogged = false
    private var firstMediaHeartbeatLogged = false

    private val isMtxHandshake: Boolean get() = profile.transport.usesMtxHandshake
    private val isVogeSr250Gt: Boolean get() = profile.transport == ClusterTransport.VOGE_SR250GT_TCP
    private val isNwt150Pro: Boolean get() = profile.transport.isNwt150Pro2025
    private val isRc401: Boolean get() = profile.transport.isRc401
    private val isTravel23: Boolean get() = profile.transport.isTravel23
    private val isQj600Rs: Boolean get() = profile.transport.isQj600Rs
    private val isUfr150Vvl: Boolean get() = profile.transport.isUfr150Vvl
    private val isEasyConnBle: Boolean get() = profile.transport.isEasyConnBle

    /** 关闭时打一次命令汇总（去重后的码表），避免逐条刷屏。 */
    private fun logSummary() {
        if (summaryLogged || (controlCodes.isEmpty() && mediaCodes.isEmpty())) return
        summaryLogged = true
        onLog("EasyConn 命令汇总 10922=" + controlCodes + " 10921=" + mediaCodes)
    }

    private fun rememberCommand(codes: LinkedHashSet<String>, command: Int) {
        if (codes.size < 32) codes.add(ClusterEasyConnFrames.commandKey(command))
    }

    /**
     * SR250GT 断线重连判定：已送帧且失败是网络异常时允许上层原路由重连。
     * 本地 Socket 读异常统一经 fail() 归为 IOException，network 子类用类名判定。
     */
    fun shouldReopen(cause: Throwable?): Boolean {
        val error = failure ?: cause ?: return false
        val network = error is java.io.EOFException ||
            error is java.net.SocketTimeoutException ||
            error is java.net.SocketException
        return ClusterEasyConnFrames.shouldReopen(isVogeSr250Gt, framesSent, network)
    }

    fun start() {
        loadIdentity()
        for (port in intArrayOf(10922, 10921, 10920)) {
            val server = track(ServerSocket())
            server.reuseAddress = true
            try {
                server.bind(InetSocketAddress(route.local, port))
            } catch (e: BindException) {
                throw IOException("EasyConn TCP $port 被占用，请退出官方 App 投屏后重试", e)
            }
            threads.execute { accept(server, port) }
        }
        onLog("EasyConn Wi-Fi 已连接 · 正在协商投屏会话")
        var attempt = 1
        while (true) {
            try {
                val socket = outbound(10930)
                val packageName = profile.transport.pxcPackage(context.packageName)
                socket.getOutputStream().write(ClusterProtocol.pxcMessage(0x70000010,
                    JSONObject().put("phoneType", "Android").put("packageName", packageName).toString()))
                val reply = ClusterProtocol.pxcRead(socket.getInputStream())
                val accepted = reply.command == 0x70000011 &&
                    try {
                        JSONObject(String(reply.payload, Charsets.UTF_8)).optBoolean("status")
                    } catch (_: Throwable) {
                        false
                    }
                if (!accepted) throw IOException("仪表未接受投屏连接请求")
                break
            } catch (error: IOException) {
                if (hondaWake && identified.count == 0L) break
                if (attempt == 4 || closed) throw error
                Thread.sleep(1200)
                attempt++
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!closed && failure == null &&
            (identified.count != 0L || videoArrived.count != 0L || mediaStarted.count != 0L)
        ) {
            if (System.nanoTime() >= deadline) {
                throw java.net.SocketTimeoutException("EasyConn 会话未就绪，请退出官方投屏后重试")
            }
            Thread.sleep(50)
        }
        check()
        onLog("EasyConn 会话已就绪：TCP10920，等待逐帧反馈")
    }

    private fun loadIdentity() {
        val sp = context.getSharedPreferences("cluster_easyconn_identity", Context.MODE_PRIVATE)
        val pub = sp.getString("public", null)
        val priv = sp.getString("private", null)
        if (pub != null && priv != null) {
            val factory = KeyFactory.getInstance("RSA")
            keys = KeyPair(
                factory.generatePublic(X509EncodedKeySpec(Base64.decode(pub, Base64.NO_WRAP))),
                factory.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP)))
            )
        } else {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048)
            keys = generator.generateKeyPair()
        }
        phoneId = sp.getString("phone_id", null) ?: UUID.randomUUID().toString()
        if (!sp.edit().putString("public", base64(keys!!.public.encoded))
                .putString("private", base64(keys!!.private.encoded))
                .putString("phone_id", phoneId).commit()) {
            throw IOException("无法保存 EasyConn 本机身份")
        }
    }

    private fun <T : Closeable> track(socket: T): T {
        resources.add(socket)
        return socket
    }

    private fun outbound(port: Int): Socket {
        val socket = track(Socket())
        route.network?.bindSocket(socket)
        socket.bind(InetSocketAddress(route.local, 0))
        socket.connect(InetSocketAddress(route.remote, port), 3000)
        socket.soTimeout = 3000
        return socket
    }

    private fun accept(server: ServerSocket, port: Int) {
        try {
            while (!closed) {
                val socket = track(server.accept())
                if (route.remote != socket.inetAddress) {
                    socket.close()
                    continue
                }
                socket.tcpNoDelay = true
                socket.soTimeout = 10000
                if (port == 10920) {
                    if (video != null) {
                        socket.close()
                        continue
                    }
                    video = socket
                    videoArrived.countDown()
                } else {
                    threads.execute { handle(socket, port) }
                }
            }
        } catch (error: Throwable) {
            fail(error)
        }
    }

    private fun handle(socket: Socket, port: Int) {
        try {
            if (port == 10921) easyConnMedia(socket) else easyConnControl(socket)
        } catch (error: Throwable) {
            fail(error)
        }
    }

    /** RC401 开两条 10922 通道，只有主通道消费 SWITCH_FRONT；每 2s 补心跳 + 首帧后补发。 */
    private fun renewRcScreen(primary: Socket) {
        try {
            while (!closed) {
                Thread.sleep(2000)
                if (closed) return
                sendControl(primary, 0x70000000, null)
                if (mediaStarted.count == 0L) showRcScreen()
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            if (!closed) fail(error)
        }
    }

    private fun showRcScreen() {
        for (channel in rcControls) sendControl(channel, 0x201d0, null)
    }

    /** MTX / QJ600RS / 800X旅行版 的控制通道保活：每 2s 递增 id 发 0x70000000。 */
    private fun cfmotoKeepalive(socket: Socket) {
        var id = 1
        try {
            while (!closed && !socket.isClosed) {
                Thread.sleep(2000)
                if (!closed && !socket.isClosed) sendControl(socket, 0x70000000, null)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            if (!closed && !socket.isClosed) fail(error)
        }
    }

    private fun easyConnControl(socket: Socket) {
        if (isRc401) {
            synchronized(this) {
                rcControls.add(socket)
                if (rcControls.size == 1) threads.execute { renewRcScreen(socket) }
            }
        }
        socket.soTimeout = 0
        var keepaliveStarted = false
        while (!closed) {
            val request = ClusterProtocol.pxcRead(socket.getInputStream())
            val command = request.command
            rememberCommand(controlCodes, command)
            // NWT150 Pro 0x10040 只回 ACK，不参与后续协商。
            if (ClusterEasyConnFrames.isNwtClientInfoAck(isNwt150Pro, command)) {
                sendControl(socket, command + 1, null)
                continue
            }
            val startsKeepalive = (isMtxHandshake && (command == 0x10000 || command == 0x20000)) ||
                ((isQj600Rs || isTravel23) && (command == 0x10430 || command == 0x10450))
            if (startsKeepalive && !keepaliveStarted) {
                keepaliveStarted = true
                threads.execute { cfmotoKeepalive(socket) }
            }
            var response: String? = null
            when (command) {
                0x10000, 0x10690, 0x70000000 -> Unit
                0x20000 -> {
                    sendControl(socket, command + 1, null)
                    if (hondaTft || isEasyConnBle) {
                        reverseControl = socket
                        if (switchFrontPending) sendControl(socket, 0x201d0, null)
                        switchFrontPending = false
                    }
                    continue
                }
                0x10040, 0x10430, 0x103b0, 0x104a0, 0x10630 -> {
                    val allowed = hondaWake || hondaTft || isRc401 || isEasyConnBle || isMtxHandshake ||
                        isQj600Rs || isTravel23 || (isUfr150Vvl && command == 0x10630)
                    if (!allowed) continue
                }
                0x107a0 -> {
                    if (!isUfr150Vvl) continue
                }
                0x10450 -> {
                    if (!hondaWake && !hondaTft && !isRc401 && !isEasyConnBle && !isMtxHandshake && !isNwt150Pro) continue
                    val now = System.currentTimeMillis()
                    val zone = TimeZone.getDefault()
                    val format = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", java.util.Locale.ROOT)
                    format.timeZone = zone
                    response = JSONObject().put("time", now)
                        .put("currentTime", now + zone.getOffset(now))
                        .put("currentTimeZone", zone.id).put("dateTime", format.format(now)).toString()
                }
                0x10010 -> {
                    val info = try {
                        JSONObject(String(request.payload, Charsets.UTF_8))
                    } catch (_: Throwable) {
                        JSONObject()
                    }
                    val identity = info.optString("HUID", info.optString("huid", ""))
                    val maxIdentityBytes = if (isEasyConnBle) 117 else 245
                    if (identity.isEmpty() || identity.toByteArray(Charsets.UTF_8).size > maxIdentityBytes) {
                        throw IOException("EasyConn 仪表身份无效")
                    }
                    if (instrumentIdentity != null && instrumentIdentity != identity) {
                        throw IOException("EasyConn 仪表身份改变")
                    }
                    val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                    rsa.init(Cipher.ENCRYPT_MODE, keys!!.private)
                    val easyRideLike = hondaTft || isEasyConnBle
                    val reply = JSONObject()
                        .put("pxcVersion", "1.0.2").put("phoneUUID", phoneId)
                        .put("phoneBrand", Build.BRAND).put("phoneModel", Build.MODEL)
                        .put("phoneOs", "Android").put("phoneOsVersion", Build.VERSION.RELEASE)
                        .put("package", profile.transport.pxcPackage(context.packageName))
                        .put("versionCode", if (easyRideLike) 100 else 204).put("token", 0)
                        .put("pubkey", base64(keys!!.public.encoded))
                        .put("encryptedHUID", base64(rsa.doFinal(identity.toByteArray(Charsets.UTF_8))))
                        .put("bluetoothName", "CarOne").put("supportH264IFrame", true)
                        .put("supportFunction", if (isMtxHandshake) 128 else if (easyRideLike) info.optInt("supportFunction") else 0)
                        .put("appVersionFingerPrint", if (easyRideLike) "1.0.0" else "carone")
                    if (isEasyConnBle) reply.put("supportFunctionEx", 0)
                    if (isMtxHandshake) reply.put("supportSyncCorrectTime", false)
                    response = reply.toString()
                    if (!identifiedLogged) {
                        identifiedLogged = true
                        onLog("EasyConn 仪表身份已核对")
                    }
                    sendControl(socket, command + 1, response)
                    instrumentIdentity = identity
                    identified.countDown()
                    continue
                }
                0x103e0 -> {
                    if (identified.count != 0L) throw IOException("EasyConn 未完成仪表身份交换")
                    if (profile.transport != ClusterTransport.NS150LA_TCP) {
                        sendControl(socket, command + 1, null)
                    }
                    val info = try {
                        JSONObject(String(request.payload, Charsets.UTF_8))
                    } catch (_: Throwable) {
                        JSONObject()
                    }
                    val status = JSONObject().put("isOk", true).put("errCode", 0).put("errMsg", "")
                        .put("id", info.optString("sn"))
                        .put("client_set", if (hondaWake) "" else "easy_conn")
                    sendControl(socket, 0x201c0, status.toString())
                    continue
                }
                else -> {
                    val high = command and 0xff000000.toInt()
                    val familyOk = hondaTft || isEasyConnBle || isMtxHandshake || isQj600Rs ||
                        isTravel23 || profile.transport == ClusterTransport.NS150GX_TCP
                    if (!familyOk || (command and 1) != 0 || high == 0x80000000.toInt() ||
                        high == 0x60000000.toInt() || command == 0x40010 || command == 0x30020 ||
                        command == 0x30030 || command == 0x30040 || command == 0x102b0
                    ) {
                        continue
                    }
                }
            }
            sendControl(socket, command + 1, response)
        }
    }

    /** PXC 控制帧的 id 在 payload 里（EasyConn 不复用台铃的 16B 头 id 字段）。 */
    private fun requestPayloadId(request: ClusterProtocol.PxcMessage): Int =
        try {
            JSONObject(String(request.payload, Charsets.UTF_8)).optInt("id", 0)
        } catch (_: Throwable) {
            0
        }

    private fun easyConnMedia(socket: Socket) {
        socket.soTimeout = 0
        while (!closed) {
            val request = ClusterProtocol.readAux(socket.getInputStream())
            rememberCommand(mediaCodes, request.command)
            val response: ByteArray
            when (request.command) {
                16 -> {
                    // v1.1.5：800MT-X/SR250GT 走 16 对齐；800X 旅行版用专用 8 字节回复。
                    var reply = if (isTravel23) {
                        ClusterEasyConnFrames.travel23CaptureReply(request.payload)
                    } else {
                        ClusterEasyConnFrames.captureReply(request.payload, isMtxHandshake)
                    } ?: throw IOException("EasyConn 媒体尺寸无效")
                    if (isRc401 || hondaTft || profile.transport == ClusterTransport.NS150LA_TCP || isEasyConnBle) {
                        ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 3)
                        if ((!hondaTft && !isRc401 && !isEasyConnBle) || reply[8] == 0.toByte()) {
                            reply = reply.copyOf(8)
                        }
                    }
                    val size = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN)
                    val width = java.lang.Short.toUnsignedInt(size.getShort(4))
                    val height = java.lang.Short.toUnsignedInt(size.getShort(6))
                    if (mediaWidth != 0 && (width != mediaWidth || height != mediaHeight)) {
                        throw IOException("EasyConn 会话内媒体尺寸改变")
                    }
                    mediaWidth = width
                    mediaHeight = height
                    response = reply
                }
                48 -> response = byteArrayOf(3, 0, 0, 0, 1, 0, 0, 0)
                64 -> {
                    response = ByteArray(0)
                    if (!firstMediaHeartbeatLogged) {
                        firstMediaHeartbeatLogged = true
                        onLog("EasyConn 10921 收到首条媒体心跳 0x40")
                    }
                }
                96 -> response = "{\"state\":0}".toByteArray(Charsets.UTF_8)
                112 -> {
                    if (mediaWidth == 0) throw IOException("EasyConn 媒体未配置")
                    response = ByteArray(0)
                }
                else -> continue
            }
            // v1.1.5：800X 旅行版媒体协商回包的 token 固定 0。
            val token = if (isTravel23 && request.command == 16) 0 else request.token
            socket.getOutputStream().write(ClusterProtocol.aux(request.command + 1, token, response))
            if (request.command == 16 && (hondaTft || isEasyConnBle)) {
                val control = reverseControl
                if (control == null) switchFrontPending = true
                else sendControl(control, 0x201d0, null)
            }
            if (isRc401 && (request.command == 16 || request.command == 112)) showRcScreen()
            if (request.command == 112) mediaStarted.countDown()
        }
    }

    private fun sendControl(socket: Socket, command: Int, json: String?) {
        synchronized(socket) {
            socket.getOutputStream().write(ClusterProtocol.pxcMessage(command, json))
        }
    }

    /** 逐帧 H.264：等仪表辅助帧 0x72 拉帧，写 4 字节长度 + Annex-B。 */
    fun sendAvc(annexB: ByteArray) {
        check()
        val socket = video ?: throw IOException("EasyConn 视频通道未连接")
        socket.soTimeout = 5000
        var data = annexB
        if (data.size < 5 || data.size > 8 * 1024 * 1024 || ClusterKoveFrames.startLength(data, 0) == 0) {
            throw IOException("EasyConn H.264 帧格式无效")
        }
        if (ClusterKoveFrames.startLength(data, 0) == 3) {
            data = ClusterProtocol.join(byteArrayOf(1), data)
        }
        val request = ClusterProtocol.readAux(socket.getInputStream())
        if (request.command != 114 || request.payload.isNotEmpty()) {
            throw IOException("EasyConn 拉帧格式无效")
        }
        val out = socket.getOutputStream()
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array())
        out.write(data)
        out.flush()
        framesSent++
        // SR250GT 每 30 帧给会话层一次帧确认（上游 acknowledged），用于 lag 判定。
        if (isVogeSr250Gt && framesSent % 30 == 1) onFrameAck?.invoke()
    }

    fun cancelVideoRead() {
        try {
            video?.shutdownInput()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
    }

    fun finishMedia() {
        val control = reverseControl
        if (!closed && control != null) {
            try {
                sendControl(control, 0x20590, "{\"control\":0}")
            } catch (ignored: Throwable) {
                // 退出时忽略。
            }
        }
    }

    fun check() {
        failure?.let { throw it }
        if (closed) throw IOException("EasyConn 会话已停止")
    }

    private fun fail(error: Throwable) {
        if (!closed) {
            failure = if (error is IOException) error else IOException(error)
            close()
        }
    }

    override fun close() {
        closed = true
        logSummary()
        for (socket in resources) {
            try {
                socket.close()
            } catch (ignored: Throwable) {
                // 已关闭时忽略。
            }
        }
        threads.shutdownNow()
    }

    private fun base64(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
}
