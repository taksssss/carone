package com.taksssss.carone

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/**
 * 首驱（Shouqu）仪表协议，全量移植自 CarWithin android-v1.0.10 的 ShouquConnection.java。
 * 多端口监听 + RSA 身份 + PXC 辅助帧；底层 aux/writeJpeg/readExact 复用 [ClusterProtocol]。
 * 封包布局抽在 [ClusterShouquFrames] 可自测。
 */
internal class ClusterShouqu(
    private val context: Context,
    private val route: ClusterP2p.Route,
    private val profile: ClusterProfile
) : AutoCloseable {
    companion object {
        const val MAX_JPEG_BYTES = 40 * 1024
        private const val PACKAGE = "com.skymotor.wujie"
        private const val VIEW_OK = "{\"viewAreaConfig\":{\"state\":0}}"
    }

    private val h264 = profile.codec == ClusterCodec.H264
    private val push = h264 && profile.width == 1024
    private val jpeg5 = !h264 && profile.width == 800
    private fun sqControl(): Boolean = h264 && !push

    private val sockets = Collections.synchronizedSet(HashSet<Closeable>())
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val ready = CountDownLatch(3)
    private val identityReady = CountDownLatch(1)
    @Volatile private var closed = false
    @Volatile private var failure: Exception? = null
    private var keys: KeyPair? = null
    private var phoneId: String? = null
    private var huid: String? = null
    private var control: Socket? = null
    private var image: Socket? = null
    private var imageSeen = false
    private var imageGeneration = 0
    private var configured = false
    private var pending: ByteArray? = null
    private var last: ByteArray? = null
    private var lastSentAt = 0L
    private var mediaHeight = 0
    private var sequence = 0

    /** 连接握手，返回仪表上报的画面高度（没上报则用 Profile 的）。 */
    fun start(): Int {
        loadIdentity()
        listen(10922)
        listen(10711)
        if (push) {
            listen(10921)
            listen(10920)
        } else {
            listen(10710)
        }
        var attempt = 1
        while (true) {
            try {
                probe()
                break
            } catch (error: Exception) {
                if (attempt == 4 || closed) throw error
                Thread.sleep(1200)
                attempt++
            }
        }
        if (!ready.await(20, TimeUnit.SECONDS)) throw IOException("首驱仪表握手未完成")
        checkHealth()
        return synchronized(this) { if (mediaHeight == 0) profile.height else mediaHeight }
    }

    private fun probe() {
        val probe = track(Socket())
        try {
            route.network?.bindSocket(probe)
            probe.bind(InetSocketAddress(route.local, 0))
            probe.connect(InetSocketAddress(route.remote, 10930), 4000)
            probe.soTimeout = 4000
            writeControl(probe, sqControl(), 0x70000010, 0,
                JSONObject().put("packageName", PACKAGE).put("phoneType", "Android").toString())
            val reply = readControl(probe, sqControl(), false)
            val accepted = reply.command == 0x70000011 &&
                try {
                    JSONObject(reply.body).optBoolean("status")
                } catch (_: Throwable) {
                    false
                }
            if (!accepted) throw IOException("首驱仪表未接受投屏请求")
        } finally {
            sockets.remove(probe)
            try {
                probe.close()
            } catch (ignored: Throwable) {
                // 已关闭时忽略。
            }
        }
    }

    private fun listen(port: Int) {
        val server = track(ServerSocket())
        server.reuseAddress = true
        server.bind(InetSocketAddress(route.local, port))
        Thread({
            try {
                while (!closed) {
                    val incoming = server.accept()
                    if (route.remote != incoming.inetAddress) {
                        incoming.close()
                        continue
                    }
                    track(incoming)
                    incoming.tcpNoDelay = true
                    incoming.soTimeout = 15000
                    Thread({ receive(incoming, port) }, "CarOne Shouqu $port").start()
                }
            } catch (error: Throwable) {
                fail(error)
            }
        }, "CarOne Shouqu listen $port").start()
    }

    private fun receive(socket: Socket, port: Int) {
        try {
            when (port) {
                10922 -> receiveControl(socket)
                10711 -> receiveView(socket)
                10710 -> receiveImage(socket)
                10921 -> receiveMedia(socket)
                10920 -> synchronized(this) {
                    if (image == null) {
                        image = socket
                        ready.countDown()
                    }
                    while (!closed) {
                        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                        (this as java.lang.Object).wait()
                    }
                }
                else -> throw IllegalArgumentException("Unexpected port")
            }
        } catch (error: Throwable) {
            synchronized(this) {
                if (port == 10710 && !h264) {
                    jpegDisconnected(socket, error)
                } else if (port != 10922 || control == socket) {
                    fail(error)
                }
            }
        } finally {
            sockets.remove(socket)
            try {
                socket.close()
            } catch (ignored: Throwable) {
                // 已关闭时忽略。
            }
        }
    }

    private fun receiveControl(socket: Socket) {
        var sentInfo = false
        while (!closed) {
            val message = readControl(socket, sqControl(), false)
            when (message.command) {
                0x10000, 0x10040, 0x70000000, 0x20110, 0x201e0 ->
                    send(socket, message.command + 1, message.id, null)
                0x10010 -> {
                    val peer = try {
                        JSONObject(message.body).optString("HUID")
                    } catch (_: Throwable) {
                        ""
                    }
                    val length = peer.toByteArray(Charsets.UTF_8).size
                    if (length == 0 || length > 128) throw IOException("首驱仪表身份无效")
                    val first = synchronized(this) {
                        if (huid != null && huid != peer) throw IOException("首驱仪表身份变更")
                        val isFirst = huid == null
                        huid = peer
                        identityReady.countDown()
                        isFirst
                    }
                    if (first) send(socket, 0x70000020, message.id, null)
                    if (!sentInfo) {
                        send(socket, 0x10011, message.id, phoneInfo(peer).toString())
                        sentInfo = true
                    }
                }
                0x103e0 -> if (h264) send(socket, 0x103e1, message.id, null)
                0x10450 -> {
                    val now = System.currentTimeMillis()
                    val format = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", java.util.Locale.ROOT)
                    format.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                    send(socket, 0x10451, message.id, JSONObject()
                        .put("currentTimeZone", "Asia/Shanghai")
                        .put("dateTime", format.format(now))
                        .put("time", now).put("currentTime", now + 28800000).toString())
                }
                0x20000 -> {
                    send(socket, 0x20001, message.id, null)
                    synchronized(this) {
                        if (control == null) {
                            control = socket
                            ready.countDown()
                            initialize(socket)
                        }
                    }
                }
                0x80000010.toInt(), 0x70000001 -> Unit
                else -> if ((message.command and -65536) == 0x20000) {
                    send(socket, 0x80000010.toInt(), message.id, null)
                }
            }
        }
    }

    private fun initialize(active: Socket) {
        schedule(active, 0, 0x204c0, "{\"state\":0,\"msg\":\"\"}")
        schedule(active, 500, 0x20490, "{\"status\":0}")
        schedule(active, 1300, 0x20020, "{\"height\":896,\"width\":414,\"mode\":2,\"displayRotation\":0}")
        schedule(active, 1900, 0x20210, "{\"sendPlayEvent\":false}")
        schedule(active, 1900, 0x201e0, "{\"status\":true}")
        schedule(active, 2900, 0x200e0, "{\"type\":1}")
        timer.scheduleAtFixedRate({ sendScheduled(active, 0x70000000, null) }, 1000, 1000, TimeUnit.MILLISECONDS)
    }

    private fun schedule(socket: Socket, delay: Long, command: Int, body: String) {
        timer.schedule({ sendScheduled(socket, command, body) }, delay, TimeUnit.MILLISECONDS)
    }

    private fun sendScheduled(socket: Socket, command: Int, body: String?) {
        val id = synchronized(this) { ++sequence }
        try {
            send(socket, command, id, body)
        } catch (error: IOException) {
            fail(error)
        }
    }

    private fun receiveView(socket: Socket) {
        var accepted = false
        while (!closed) {
            val message = ClusterProtocol.readAux(socket.getInputStream())
            val payload = message.payload
            if (payload.size > 4096) throw IOException("首驱视区消息过长")
            when (message.command) {
                0x10 -> {
                    if (payload.size < 4) throw IOException("首驱媒体通道缺少握手字段")
                    if (sqControl()) {
                        val reply = ClusterShouquFrames.pushMediaReply(payload)
                            ?: throw IOException("首驱 6.2 寸媒体尺寸无效")
                        socket.getOutputStream().write(ClusterProtocol.aux(message.command + 1, message.token, reply))
                        val height = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).getShort(4).toInt() and 0xffff
                        synchronized(this) {
                            if (mediaHeight != 0 && mediaHeight != height) throw IOException("首驱 H.264 媒体尺寸改变")
                            mediaHeight = height
                            if (!configured) {
                                configured = true
                                ready.countDown()
                            }
                        }
                        accepted = true
                    }
                }
                0x20 -> {
                    if (!identityReady.await(4, TimeUnit.SECONDS)) throw IOException("首驱视区缺少身份")
                    socket.getOutputStream().write(ClusterProtocol.aux(message.command + 1, message.token, VIEW_OK.toByteArray()))
                    accepted = true
                }
                else -> socket.getOutputStream().write(ClusterProtocol.aux(message.command + 1, message.token, null))
            }
            if (!accepted && message.command == 0x10) {
                throw IOException("首驱视区命令未接受")
            }
        }
    }

    private fun receiveMedia(socket: Socket) {
        while (!closed) {
            val message = ClusterProtocol.readAux(socket.getInputStream())
            val request = message.command
            val payload = message.payload
            if (request == 0x10 && sqControl()) {
                verifyViewIdentity(payload)
            }
            val response = if (sqControl() && request == 0x10) {
                ClusterShouquFrames.pushMediaReply(payload)
                    ?: throw IOException("首驱 6.2 寸媒体尺寸无效")
            } else {
                null
            }
            socket.getOutputStream().write(ClusterProtocol.aux(request + 1, message.token, response))
            if (request == 16 && response != null) {
                val height = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN).getShort(6).toInt() and 0xffff
                synchronized(this) {
                    if (mediaHeight != 0 && mediaHeight != height) throw IOException("首驱 H.264 媒体尺寸改变")
                    mediaHeight = height
                    if (!configured) {
                        configured = true
                        ready.countDown()
                    }
                }
            }
        }
    }

    private fun verifyViewIdentity(payload: ByteArray) {
        if (payload.size < 376 || !identityReady.await(4, TimeUnit.SECONDS)) {
            throw IOException("首驱媒体通道缺少身份")
        }
        val echo = Base64.decode(payload.copyOfRange(32, 376), Base64.DEFAULT)
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.DECRYPT_MODE, keys!!.public)
        val decoded = String(rsa.doFinal(echo), Charsets.UTF_8)
        if (huid != decoded) throw IOException("首驱媒体通道身份校验失败")
    }

    private fun jpegDisconnected(socket: Socket, error: Throwable) {
        if (closed || image != socket) return
        image = null
        val generation = imageGeneration
        timer.schedule({
            if (waitingForJpeg(generation)) {
                try {
                    probe()
                } catch (ignored: Throwable) {
                    // 探测失败由后面的超时兜底。
                }
            }
        }, 3, TimeUnit.SECONDS)
        timer.schedule({
            synchronized(this) {
                if (waitingForJpeg(generation)) fail(IOException("首驱 JPEG 图像通道未恢复", error))
            }
        }, 12, TimeUnit.SECONDS)
    }

    private fun waitingForJpeg(generation: Int): Boolean =
        !closed && image == null && imageGeneration == generation

    private fun receiveImage(socket: Socket) {
        synchronized(this) {
            if (image != null && h264) return
            val previous = image
            image = socket
            imageGeneration++
            previous?.close()
            if (!h264 && pending == null) pending = last
            if (!imageSeen) {
                imageSeen = true
                ready.countDown()
            }
        }
        while (!closed) {
            val request = ClusterProtocol.readAux(socket.getInputStream())
            if (request.command != 0x72 || request.payload.isNotEmpty()) {
                throw IOException("首驱 JPEG 轮询格式无效")
            }
            val frame: ByteArray?
            synchronized(this) {
                val now = nowMs()
                frame = if (image == socket && configured && control != null) {
                    val f = pending ?: if (!h264 && lastSentAt == 0L) last else null
                    if (f != null) {
                        pending = null
                        lastSentAt = now
                        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                        (this as java.lang.Object).notifyAll()
                    }
                    f
                } else {
                    null
                }
            }
            val out = socket.getOutputStream()
            if (frame == null) {
                out.write(ByteArray(4))
            } else if (h264) {
                out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frame.size).array())
                out.write(frame)
            } else {
                ClusterProtocol.writeJpeg(out, frame)
            }
        }
    }

    /** 编码器有帧时投递（JPEG 路径：等仪表轮询来取，只保留最新一帧）。 */
    @Synchronized
    fun offer(frame: ByteArray) {
        if (frame.size <= MAX_JPEG_BYTES && !frame.contentEquals(last)) {
            pending = frame
            last = frame
        }
    }

    /** H.264 路径：push 模式直写视频 socket，否则等仪表拉取。 */
    fun sendVideo(frame: ByteArray) {
        var data = frame
        if (startLength(data, 0) == 3) data = ClusterProtocol.join(byteArrayOf(1), data)
        if (data.size <= 4 || data.size > 200 * 1024 || startLength(data, 0) != 4) {
            throw IOException("首驱 SQ H.264 帧格式或长度无效")
        }
        if (push) {
            val video = synchronized(this) {
                checkHealth()
                image
            } ?: throw IOException("首驱 10920 视频未连接")
            val out = video.getOutputStream()
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array())
            out.write(data)
            return
        }
        synchronized(this) {
            val deadline = nowMs() + 5000
            while (pending != null && !closed) {
                val remaining = deadline - nowMs()
                if (remaining <= 0) throw IOException("等待首驱 SQ 仪表拉取视频帧超时")
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (this as java.lang.Object).wait(remaining)
            }
            checkHealth()
            pending = data
        }
    }

    private fun loadIdentity() {
        val sp = context.getSharedPreferences("cluster_shouqu_identity", Context.MODE_PRIVATE)
        phoneId = sp.getString("id", null)
        val pub = sp.getString("public", null)
        val priv = sp.getString("private", null)
        if (phoneId != null && pub != null && priv != null) {
            val factory = KeyFactory.getInstance("RSA")
            keys = KeyPair(
                factory.generatePublic(X509EncodedKeySpec(Base64.decode(pub, Base64.NO_WRAP))),
                factory.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP)))
            )
            return
        }
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        keys = generator.generateKeyPair()
        phoneId = UUID.randomUUID().toString()
        if (!sp.edit().putString("id", phoneId)
                .putString("public", base64(keys!!.public.encoded))
                .putString("private", base64(keys!!.private.encoded)).commit()) {
            throw IOException("无法保存首驱本机身份")
        }
    }

    private fun phoneInfo(peer: String): JSONObject {
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, keys!!.private)
        return JSONObject()
            .put("bluetoothAddress", "").put("pxcVersion", "1.0.2")
            .put("bluetoothName", Build.MODEL).put("supportFunctionEx", 0)
            .put("phoneBrand", Build.BRAND).put("currentHUTime", System.currentTimeMillis())
            .put("phoneUUID", phoneId).put("supportH264IFrame", true).put("token", 0)
            .put("versionCode", 204).put("pubkey", base64(keys!!.public.encoded))
            .put("phoneOs", "Android").put("package", PACKAGE).put("supportFunction", 128)
            .put("phoneModel", Build.MODEL)
            .put("encryptedHUID", base64(rsa.doFinal(peer.toByteArray(Charsets.UTF_8))))
            .put("phoneOsVersion", Build.VERSION.RELEASE).put("mirrorRequestReconnect", true)
    }

    private data class Control(val command: Int, val id: Int, val body: String)

    private fun writeControl(socket: Socket, sq: Boolean, command: Int, id: Int, body: String?) {
        val packet = ClusterShouquFrames.control(command, id, body, sq)
        synchronized(socket) { socket.getOutputStream().write(packet) }
    }

    private fun readControl(socket: Socket, sq: Boolean, allowIdle: Boolean): Control {
        val input = socket.getInputStream()
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        if (allowIdle) {
            socket.soTimeout = 0
            header.put(ClusterProtocol.readExact(input, 1))
            socket.soTimeout = 15000
        }
        header.put(ClusterProtocol.readExact(input, header.remaining())).flip()
        val command = header.int
        val size = header.int
        val tag = header.int
        val id = header.int
        if (size < 16 || size > 8192 || (!sq && tag != (command xor size))) {
            throw IOException("首驱控制报文格式无效")
        }
        val body = String(ClusterProtocol.readExact(input, size - 16), Charsets.UTF_8)
        return Control(command, id, body)
    }

    private fun send(socket: Socket, command: Int, id: Int, body: String?) =
        writeControl(socket, sqControl(), command, id, body)

    private fun <T : Closeable> track(socket: T): T {
        synchronized(this) {
            if (closed || sockets.size >= 24) {
                socket.close()
                throw IOException("首驱会话连接不可用")
            }
            sockets.add(socket)
        }
        return socket
    }

    fun checkHealth() {
        failure?.let { throw IOException("首驱会话结束：" + it.message, it) }
        if (closed) throw IOException("首驱会话已停止")
    }

    private fun fail(error: Throwable) {
        synchronized(this) {
            if (!closed) {
                failure = if (error is Exception) error else IOException(error)
                closeLocked()
            }
        }
    }

    override fun close() = synchronized(this) { closeLocked() }

    private fun closeLocked() {
        if (closed) return
        closed = true
        timer.shutdownNow()
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        (this as java.lang.Object).notifyAll()
        for (socket in sockets) {
            try {
                socket.close()
            } catch (ignored: Throwable) {
                // 已关闭时忽略。
            }
        }
        sockets.clear()
        identityReady.countDown()
        while (ready.count > 0) ready.countDown()
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /** Annex-B 起始码长度（3=00 00 01，4=00 00 00 01，0=不是）。 */
    private fun startLength(b: ByteArray, i: Int): Int {
        if (i + 2 < b.size && b[i] == 0.toByte() && b[i + 1] == 0.toByte()) {
            if (b[i + 2] == 1.toByte()) {
                return 3
            }
            if (i + 3 < b.size && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) {
                return 4
            }
        }
        return 0
    }

    private fun base64(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
}
