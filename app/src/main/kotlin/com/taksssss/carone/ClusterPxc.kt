package com.taksssss.carone

import android.content.Context
import android.graphics.Point
import android.net.Network
import android.os.Build
import android.util.Base64
import android.view.WindowManager
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Arrays
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher

/**
 * 仪表投屏的 PXC TCP 会话（移植自 CarWithin 的 TailingConnection）。
 *
 * 台铃 4.3 寸逐帧请求 0x72 + JPEG，极核 6.2 寸逐帧反馈 + H.264：
 * 三个监听口（10922 配套、10921 协商/反向控制、10920 视频）先起来，
 * 再向 10930 报 0x70000010，核对仪表身份后才开始送帧。
 * 封包统一走 [ClusterProtocol]，这里只保留会话状态机；所有后台线程 catch Throwable。
 */
internal class ClusterPxc(
    private val context: Context,
    private val local: Inet4Address,
    private val remote: Inet4Address,
    private val network: Network?,
    private val targetName: String,
    private val zeeho: Boolean,
    private val profile: ClusterProfile,
    private val log: (String) -> Unit,
    private val fail: (Throwable) -> Unit,
    /** 项目没有 BuildConfig，传 -1 时运行时从 PackageManager 读真实构建号。 */
    private val versionCode: Int = -1,
    /** 钱江赛 550ES 走极核 SE+ 的 PXC 会话，但 0x10010 的 HUName 是 GZLHxx-xxxx 供应商代号。 */
    private val qj550Es: Boolean = false
) : AutoCloseable {
    private val resources = CopyOnWriteArrayList<Closeable>()
    private val threadIds = AtomicInteger()
    private val threads: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "carone-pxc-" + threadIds.incrementAndGet()).apply { isDaemon = true }
    }
    private val identified = CountDownLatch(1)
    private val videoArrived = CountDownLatch(1)
    private val mediaStarted = CountDownLatch(1)

    @Volatile
    private var closed = false

    @Volatile
    private var video: Socket? = null

    @Volatile
    private var reverseControl: Socket? = null

    @Volatile
    private var failure: IOException? = null

    private var keys: KeyPair? = null
    private var phoneId = ""

    @Volatile
    private var instrumentIdentity: String? = null

    @Volatile
    private var signedIdentity: ByteArray? = null

    private var videoPrefixSent = false

    private fun brand(): String = if (zeeho) "极核" else "台铃"

    private fun <T : Closeable> track(c: T): T {
        resources.add(c)
        if (closed) {
            c.close()
            throw IOException("台铃会话已停止")
        }
        return c
    }

    fun start() {
        loadIdentity()
        // All listeners must exist before announcing the phone to the instrument.
        for (port in intArrayOf(10922, 10921, 10920)) {
            val server = track(ServerSocket())
            server.reuseAddress = true
            try {
                server.bind(InetSocketAddress(local, port))
            } catch (e: BindException) {
                throw IOException(brand() + " TCP " + port + "被占用，请退出官方App投屏后重试", e)
            }
            threads.execute { accept(server, port) }
        }
        // Java 版的 listener.stats 只是一条状态提示，本项目只有 log 回调，合并到同一处。
        log(brand() + " Wi-Fi 已连接 · 正在协商投屏会话")
        outbound(10930).use { s ->
            s.getOutputStream().write(
                ClusterProtocol.pxcMessage(
                    0x70000010,
                    JSONObject()
                        .put("phoneType", "Android")
                        .put("packageName", context.packageName)
                        .toString()
                )
            )
            val reply = readPxc(s.getInputStream())
            if (reply.command != 0x70000011 || !json(reply).optBoolean("status")) {
                throw IOException("仪表未接受投屏连接请求")
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!closed && failure == null &&
            (identified.count > 0 || videoArrived.count > 0 || mediaStarted.count > 0)
        ) {
            if (System.nanoTime() >= deadline) {
                throw SocketTimeoutException(
                    brand() + "会话未就绪，请退出官方投屏后重试；必要时重新连接仪表"
                )
            }
            Thread.sleep(50)
        }
        check()
        log(brand() + "投屏会话已就绪：TCP10920，等待逐帧反馈")
    }

    /**
     * Java 版对极核放宽了 PXC 头的 reserved（仪表标记位），其它情况仍严格校验。
     * 这里把该位清零后复用公共 pxcRead，避免再写一份封包解析。
     */
    private fun readPxc(input: InputStream): ClusterProtocol.PxcMessage {
        if (!zeeho) {
            return ClusterProtocol.pxcRead(input)
        }
        val head = ClusterProtocol.readExact(input, 16)
        head[12] = 0
        head[13] = 0
        head[14] = 0
        head[15] = 0
        val patched = SequenceInputStream(ByteArrayInputStream(head), input)
        return ClusterProtocol.pxcRead(patched)
    }

    private fun loadIdentity() {
        synchronized(ClusterPxc::class.java) {
            val prefs = context.getSharedPreferences("tailing_identity", Context.MODE_PRIVATE)
            val pub = prefs.getString("public", null)
            val priv = prefs.getString("private", null)
            val pair: KeyPair
            if (pub != null && priv != null) {
                val f = KeyFactory.getInstance("RSA")
                pair = KeyPair(
                    f.generatePublic(X509EncodedKeySpec(Base64.decode(pub, Base64.NO_WRAP))),
                    f.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP)))
                )
            } else {
                val g = KeyPairGenerator.getInstance("RSA")
                g.initialize(1024)
                pair = g.generateKeyPair()
            }
            keys = pair
            val savedId = prefs.getString("phone_id", null)
            phoneId = savedId ?: UUID.randomUUID().toString()
            val saved = prefs.edit()
                .putString("public", Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP))
                .putString("private", Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP))
                .putString("phone_id", phoneId)
                .commit()
            if (!saved) {
                throw IOException("无法保存台铃本机身份")
            }
        }
    }

    private fun outbound(port: Int): Socket {
        val s = track(Socket())
        network?.bindSocket(s)
        s.bind(InetSocketAddress(local, 0))
        s.connect(InetSocketAddress(remote, port), 3000)
        s.soTimeout = 3000
        return s
    }

    private fun accept(server: ServerSocket, port: Int) {
        try {
            while (!closed) {
                val s = track(server.accept())
                if (remote != s.inetAddress) {
                    s.close()
                    continue
                }
                s.tcpNoDelay = true
                s.soTimeout = 10000
                if (port == 10920) {
                    val current = video
                    if (current != null) {
                        s.close()
                        continue
                    }
                    video = s
                    videoArrived.countDown()
                } else {
                    threads.execute { handle(s, port) }
                }
            }
        } catch (t: Throwable) {
            // 仪表断开或会话停止都会到这里，统一记账后释放资源。
            fail(t)
        }
    }

    private fun handle(s: Socket, port: Int) {
        try {
            if (port == 10921) {
                auxiliary(s)
                return
            }
            val input = s.getInputStream()
            while (!closed) {
                val m = readPxc(input)
                val cmd = m.command
                var response: String? = null
                var reply = true
                when (cmd) {
                    0x10000, 0x20000, 0x10740, 0x10040, 0x70000000 -> Unit
                    0x10690, 0x10780, 0x103e0 ->
                        if (!zeeho) throw IOException("意外的 PXC 能力消息")
                    0x0, 0x20591, 0x70000001 -> reply = false
                    0x10010 -> {
                        val info = json(m)
                        val name = info.optString("HUName")
                        if (zeeho) {
                            // 极核固件可能用 CFDL 内部名上报 HUName，不能只认所选 P2P 名；
                            // 550ES 同走此 PXC 会话但上报 GZLHxx-xxxx 供应商代号，用专用校验。
                            // 匹配规则抽成纯逻辑，见 ClusterModel.matchesZeehoHuName / matchesQj550EsHuName。
                            val matched = if (qj550Es) {
                                ClusterModel.matchesQj550EsHuName(targetName, name)
                            } else {
                                ClusterModel.matchesZeehoHuName(targetName, name)
                            }
                            if (!matched || !info.optBoolean("supportScreenMirroring")) {
                                throw IOException("仪表身份或投屏能力与所选配置不一致")
                            }
                        } else if ("TL-DASH-V2" != name) {
                            throw IOException("仪表身份或投屏能力与所选配置不一致")
                        }
                        val huid = info.optString("HUID")
                        if (huid.isEmpty()) {
                            throw IOException("仪表未提供会话身份")
                        }
                        instrumentIdentity = huid
                        response = phoneInfo(huid)
                        identified.countDown()
                        log(brand() + "能力已核对：" + name)
                    }
                    0x10450 -> {
                        val time = System.currentTimeMillis()
                        val zone = TimeZone.getDefault()
                        response = JSONObject()
                            .put("time", time)
                            .put("currentTime", time + zone.getOffset(time))
                            .put("currentTimeZone", zone.getID())
                            .toString()
                    }
                    0x80000010.toInt() -> reply = false
                    0x20021, 0x20031 -> reply = false // Responses, never requests.
                    else -> throw IOException(
                        "未支持的 " + brand() + " 协商命令 0x" + Integer.toHexString(cmd)
                    )
                }
                if (reply) {
                    sendControl(s, cmd + 1, response)
                }
                if (cmd == 0x20000 && zeeho) {
                    reverseControl = s
                    sendControl(s, 0x20590, "{\"control\":1}")
                    threads.execute { zeehoKeepalive(s) }
                } else if (cmd == 0x20000) {
                    sendControl(s, 0x20490, "{\"status\":0}")
                    sendControl(s, 0x20020, display(2))
                    sendControl(s, 0x20030, display())
                    sendControl(s, 0x20050, null)
                    sendControl(s, 0x205a0, "{\"isMaskVisible\":false}")
                    // Full-frame mirroring uses SAME mode while the host's native navigation UI is backgrounded.
                    threads.execute {
                        try {
                            while (!closed && !s.isClosed) {
                                Thread.sleep(2000)
                                sendControl(s, 0x20030, display())
                            }
                        } catch (t: Throwable) {
                            // 反向控制通道已断，停止心跳并交给统一失败处理。
                            fail(t)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            // 协商通道异常时终结会话，避免半连接状态下继续送帧。
            fail(t)
        }
    }

    private fun zeehoKeepalive(s: Socket) {
        try {
            while (!closed && !s.isClosed) {
                Thread.sleep(1000)
                if (!closed) {
                    sendControl(s, 0x70000000, null)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            // 保活失败说明链路已断，走统一失败处理。
            fail(t)
        }
    }

    private fun sendControl(s: Socket, command: Int, json: String?) {
        synchronized(s) {
            val out = s.getOutputStream()
            out.write(ClusterProtocol.pxcMessage(command, json))
            out.flush()
        }
    }

    private fun display(): String = display(1)

    private fun display(mode: Int): String {
        val windows = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: throw IOException("无法获取屏幕服务")
        val display = windows.defaultDisplay ?: throw IOException("无法获取默认屏幕")
        val size = Point()
        display.getRealSize(size)
        val phone = intArrayOf(size.x, size.y, display.rotation)
        val width = if (mode == 2) Math.min(phone[0], phone[1]) else phone[0]
        val height = if (mode == 2) Math.max(phone[0], phone[1]) else phone[1]
        return JSONObject()
            .put("displayRotation", if (mode == 2) 0 else phone[2])
            .put("width", width)
            .put("height", height)
            .put("enableAccessibility", false)
            .put("enableAOAHid", false)
            .put("mode", mode)
            .toString()
    }

    private fun json(m: ClusterProtocol.PxcMessage): JSONObject =
        JSONObject(String(m.payload, StandardCharsets.UTF_8))

    private fun phoneInfo(huid: String): String {
        val pair = keys ?: throw IOException("本机身份尚未加载")
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, pair.private)
        val identity = huid.toByteArray(StandardCharsets.UTF_8)
        if (identity.size > 117) {
            throw IOException("仪表身份长度异常")
        }
        signedIdentity = rsa.doFinal(identity)
        val sig = signedIdentity ?: throw IOException("仪表身份签名失败")
        val code = if (versionCode >= 0) versionCode else appVersionCode()
        val j = JSONObject()
            .put("pxcVersion", "1.0.2")
            .put("phoneUUID", phoneId)
            .put("phoneBrand", Build.BRAND)
            .put("phoneModel", Build.MODEL)
            .put("phoneOsVersion", Build.VERSION.SDK_INT.toString())
            .put("phoneOs", "Android")
            .put("package", context.packageName)
            .put("versionCode", code)
            .put("token", 0)
            .put("pubkey", Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP))
            .put("encryptedHUID", Base64.encodeToString(sig, Base64.NO_WRAP))
            .put("bluetoothName", "")
            .put("supportH264IFrame", zeeho)
        if (zeeho) {
            j.put("supportFunctionEx", 1073741952)
        } else {
            j.put("supportFunction", 128)
        }
        return j.toString()
    }

    /** 没有 BuildConfig，构建号从包信息读；读不到就写 0，仪表只拿它做展示。 */
    private fun appVersionCode(): Int = try {
        context.packageManager.getPackageInfo(context.packageName, 0).getLongVersionCode().toInt()
    } catch (ignored: Throwable) {
        // 包信息异常时继续握手，versionCode 用 0 兜底。
        0
    }

    private fun auxiliary(s: Socket) {
        val input = s.getInputStream()
        val output = s.getOutputStream()
        var configured = false
        s.soTimeout = 0
        while (!closed) {
            val request = ClusterProtocol.readAux(input)
            val command = request.command
            val token = request.token
            val payload = request.payload
            when (command) {
                16 -> {
                    if (payload.size < 32) {
                        throw IOException("台铃媒体配置过短")
                    }
                    val dimensions = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).int
                    val expected = if (zeeho) (488 shl 16) or 1024 else (272 shl 16) or 480
                    if (dimensions != expected) {
                        throw IOException(
                            "仪表媒体参数与配置不符：" + (dimensions and 65535) + "×" + (dimensions ushr 16)
                        )
                    }
                    if (!identified.await(5, TimeUnit.SECONDS)) {
                        throw IOException("媒体配置早于有效仪表身份")
                    }
                    val echoed = Base64.decode(
                        Arrays.copyOfRange(payload, 32, payload.size),
                        Base64.DEFAULT
                    )
                    val sig = signedIdentity ?: throw IOException("媒体身份尚未生成")
                    if (!Arrays.equals(echoed, sig)) {
                        throw IOException("台铃媒体身份回显不匹配")
                    }
                    val pair = keys ?: throw IOException("本机身份尚未加载")
                    val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                    rsa.init(Cipher.DECRYPT_MODE, pair.public)
                    val decrypted = String(rsa.doFinal(echoed), StandardCharsets.UTF_8)
                    if (instrumentIdentity != decrypted) {
                        throw IOException("台铃媒体身份校验失败")
                    }
                    val response = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(if (zeeho) 2 else 1)
                        .putShort(profile.width.toShort())
                        .putShort(profile.height.toShort())
                        .array()
                    output.write(ClusterProtocol.aux(17, token, response))
                    output.flush()
                    configured = true
                    log("台铃媒体配置已回应：" + payload.size + "字节，身份回显核对通过")
                }
                112 -> {
                    if (!configured) {
                        throw IOException("仪表在媒体配置前请求启动")
                    }
                    output.write(ClusterProtocol.aux(113, token, null))
                    output.flush()
                    mediaStarted.countDown()
                    log("台铃媒体启动请求0x70已回应0x71")
                }
                64 -> {
                    output.write(ClusterProtocol.aux(65, token, null))
                    output.flush()
                }
                48 -> {
                    val response = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(5002)
                        .putInt(1)
                        .array()
                    output.write(ClusterProtocol.aux(49, token, response))
                    output.flush()
                }
                96 -> {
                    // Only the captured single-frame pull mode is implemented; no movie credits.
                    output.write(
                        ClusterProtocol.aux(
                            97,
                            token,
                            "{\"supportFunction\":0}".toByteArray(StandardCharsets.UTF_8)
                        )
                    )
                    output.flush()
                }
                32 -> Unit // Do not execute screen touch commands.
                else -> {
                    output.write(ClusterProtocol.aux(32514, token, null))
                    output.flush()
                    log("台铃配套通道暂不支持0x" + Integer.toHexString(command))
                }
            }
        }
    }

    /** 台铃：读 114 逐帧请求，再写长度前缀 + JPEG。 */
    fun sendJpeg(jpeg: ByteArray) {
        check()
        val s = video ?: throw IOException("台铃视频通道未连接")
        s.soTimeout = 5000
        val request = ClusterProtocol.readAux(s.getInputStream())
        if (request.command != 114 || request.payload.isNotEmpty()) {
            throw IOException("台铃逐帧请求格式不匹配")
        }
        ClusterProtocol.writeJpeg(s.getOutputStream(), jpeg)
    }

    /** 极核：读 0x72 逐帧反馈，再写 8 字节前导 + 长度 + Annex-B。 */
    fun sendAvc(annexB: ByteArray) {
        check()
        val s = video ?: throw IOException("极核视频通道未连接")
        s.soTimeout = 5000
        if (!ClusterProtocol.pxcFeedback(ClusterProtocol.readExact(s.getInputStream(), 8))) {
            throw IOException("极核逐帧请求格式不匹配")
        }
        val output = s.getOutputStream()
        if (!videoPrefixSent) {
            output.write(ByteArray(8))
            videoPrefixSent = true
        }
        output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(annexB.size).array())
        output.write(annexB)
        output.flush()
    }

    fun cancelVideoRead() {
        val socket = video
        // Wake a blocked frame request. The session worker still owns the control channel.
        if (socket != null) {
            try {
                socket.shutdownInput()
            } catch (ignored: Throwable) {
                // 视频通道可能已被仪表关闭，唤醒失败无需上报。
            }
        }
    }

    fun finishMedia() {
        val control = reverseControl
        if (!closed && control != null) {
            try {
                sendControl(control, 0x20590, "{\"control\":0}")
            } catch (ignored: Throwable) {
                // 反向控制通道断开时无需再发停止命令。
            }
        }
    }

    private fun check() {
        val f = failure
        if (f != null) {
            throw f
        }
        if (closed) {
            throw IOException("台铃会话已停止")
        }
    }

    private fun fail(t: Throwable) {
        if (!closed) {
            failure = if (t is IOException) t else IOException(t)
            close()
        }
    }

    override fun close() {
        closed = true
        for (c in resources) {
            try {
                c.close()
            } catch (ignored: Throwable) {
                // 资源可能已经被对端关闭，退出路径不重复报错。
            }
        }
        threads.shutdownNow()
    }
}
