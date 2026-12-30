package com.taksssss.carone

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayList
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * ThinkerRide（凯越 450R / 450 Rally / 800X）投屏协议，移植自 CarWithin main 的
 * ThinkerRideConnection / ThinkerRideProtocol（SPDX AGPL-3.0-only，原作适配自
 * MOTO-HUB ThinkerRideTransport，Copyright (C) 2026 Vincenzo Buonomano 及贡献者）。
 *
 * 上游靠 BLE 唤醒并把仪表拉进 Wi-Fi：车机侧没有那条 BLE 链路，这里只实现
 * 仪表回连后的三个 TCP 通道（控制 17818 / 镜像 15457 / 视频 15456）。
 * 仪表激活需官方 App 已完成，属实验档、未真车验证。
 * 封包纯逻辑在 [ClusterThinkerFrames]，PC 自检可直接验证。
 */
internal object ClusterThinkerFrames {
    const val CONTROL_PORT = 17818
    const val MIRROR_PORT = 15457
    const val VIDEO_PORT = 15456

    private const val JSON_MARKER = 0xeefd
    private const val MAX_CONTROL_BODY = 65536

    val keepalive: ByteArray get() = byteArrayOf(2, 1, 0, 0, 0, 0)

    /** 控制帧：小端 marker(2) + 长度(4) + UTF-8 JSON + 尾标记 0xff。 */
    fun controlJson(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        if (body.size > MAX_CONTROL_BODY) {
            throw IllegalArgumentException("ThinkerRide 控制长度异常")
        }
        return ByteBuffer.allocate(7 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(JSON_MARKER.toShort()).putInt(body.size).put(body).put(0xff.toByte()).array()
    }

    fun activationQuery(): ByteArray =
        controlJson("{\"act\":\"GET\",\"func\":\"TUC\",\"msg_id\":27}")

    fun navigationQuery(query: Int): ByteArray =
        controlJson("{\"func\":\"INSIDENAVI\",\"msg_id\":27,\"query\":" + query + "}")

    /** 290 字节握手帧，第 15 字节起 256 字节是设备名。 */
    fun handshake(): ByteArray {
        val packet = ByteBuffer.allocate(290)
        packet.put(byteArrayOf(
            1, 1, 0, 0, 0, 0, 1, 0x17.toByte(), 0, 0, 0, 4, 0, 0, 0,
            2, 1, 0x12.toByte(), 0, 0, 1, 0
        ))
        val nameEnd = packet.position() + 256
        val name = "CarWithin".toByteArray(Charsets.US_ASCII)
        packet.put(name)
        packet.position(nameEnd)
        packet.put(byteArrayOf(1, 0x0e.toByte(), 0, 0, 0, 0, 1, 0x11.toByte(), 0, 0, 0, 0))
        return packet.array()
    }

    /** 69 字节视频头：偏移 1 起是 "android"，末尾 4 字节是宽高。 */
    fun videoHeader(width: Int, height: Int): ByteArray {
        val header = ByteBuffer.allocate(69)
        header.position(1)
        header.put("android".toByteArray(Charsets.US_ASCII))
        header.position(65)
        header.putShort(width.toShort()).putShort(height.toShort())
        return header.array()
    }

    /**
     * 读一帧控制包，返回 true 表示那是一帧心跳、调用方要回 [keepalive]。
     * JSON 帧里若明确仪表未激活（tucs=false / 0）则报错，别傻等回连。
     */
    fun readControl(input: DataInputStream): Boolean {
        val marker = input.readUnsignedShort()
        val length = input.readInt()
        if (length < 0 || length > MAX_CONTROL_BODY) {
            throw IOException("ThinkerRide 控制长度异常")
        }
        if (marker == 0x0201 && length == 0) return true
        if (marker != JSON_MARKER && (marker ushr 8) != 1) {
            throw IOException("ThinkerRide 未知控制帧")
        }
        val body = ByteArray(length)
        input.readFully(body)
        if (marker == JSON_MARKER) {
            if (input.readUnsignedByte() != 0xff) {
                throw IOException("ThinkerRide 控制尾标记异常")
            }
            val text = String(body, Charsets.UTF_8)
            if (text.contains("\"func\":\"TUC\"") &&
                (text.contains("\"tucs\":false") || text.contains("\"tucs\":0"))
            ) {
                throw IOException("仪表互联尚未激活，请先通过官方应用完成激活")
            }
        }
        return false
    }
}

/** 仪表回连的三个 TCP 通道；车机侧只收不建 BLE，详见类注释。 */
internal class ClusterThinkerRide(
    private val local: java.net.InetAddress,
    private val expectedPeer: java.net.InetAddress?,
    private val profile: ClusterProfile,
    private val onLog: (String) -> Unit
) : Closeable {
    private val sockets = Collections.synchronizedList(ArrayList<Closeable>())
    private val channels = Executors.newFixedThreadPool(3)
    private val deadlines = ScheduledThreadPoolExecutor(1)
    @Volatile private var peer: java.net.InetAddress? = expectedPeer
    @Volatile private var video: OutputStream? = null
    @Volatile private var negotiated = false
    @Volatile private var closed = false
    @Volatile private var failure: Throwable? = null

    fun start() {
        try {
            deadlines.removeOnCancelPolicy = true
            val control = listen(ClusterThinkerFrames.CONTROL_PORT)
            val mirror = listen(ClusterThinkerFrames.MIRROR_PORT)
            val media = listen(ClusterThinkerFrames.VIDEO_PORT)
            channels.execute { guard { handle(control, ClusterThinkerFrames.CONTROL_PORT) } }
            channels.execute { guard { handle(mirror, ClusterThinkerFrames.MIRROR_PORT) } }
            channels.execute { guard { handle(media, ClusterThinkerFrames.VIDEO_PORT) } }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
            while (!closed) {
                checkHealth()
                if (negotiated && video != null) return
                if (System.nanoTime() >= deadline) {
                    throw SocketTimeoutException("等待仪表回连超时，请在仪表上开启投屏")
                }
                Thread.sleep(100)
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun guard(body: () -> Unit) {
        try {
            body()
        } catch (t: Throwable) {
            shutdown(t)
        }
    }

    private fun listen(port: Int): ServerSocket {
        val listener = ServerSocket()
        sockets.add(listener)
        listener.reuseAddress = true
        try {
            listener.bind(InetSocketAddress(local, port))
        } catch (t: Throwable) {
            try {
                listener.close()
            } catch (ignored: Throwable) {
                // 绑定失败时句柄一定无效，忽略关闭异常。
            }
            throw IOException("ThinkerRide 无法监听 " + local.hostAddress + ":" + port, t)
        }
        return listener
    }

    private fun accept(listener: ServerSocket): Socket {
        while (!closed) {
            val socket = listener.accept()
            val current = peer
            if (current == null || current == socket.inetAddress) {
                peer = socket.inetAddress
                sockets.add(socket)
                return socket
            }
            try {
                socket.close()
            } catch (ignored: Throwable) {
                // 拒绝非同一台仪表，关闭失败不影响循环。
            }
            checkHealth()
        }
        throw IOException("ThinkerRide 会话已关闭")
    }

    private fun handle(listener: ServerSocket, port: Int) {
        val socket = accept(listener)
        try {
            listener.close()
        } catch (ignored: Throwable) {
            // 回连后监听口已无用，关闭失败不影响会话。
        }
        socket.tcpNoDelay = true
        val output = socket.getOutputStream()
        when (port) {
            ClusterThinkerFrames.CONTROL_PORT -> control(socket, output)
            ClusterThinkerFrames.MIRROR_PORT -> pulse(output, 200)
            else -> {
                write(output, ClusterThinkerFrames.videoHeader(profile.width, profile.height))
                video = output
                onLog("ThinkerRide 视频通道已接入")
                pulse(output, 2000)
            }
        }
    }

    private fun control(socket: Socket, output: OutputStream) {
        socket.soTimeout = 15_000
        val input = DataInputStream(socket.getInputStream())
        write(output, ClusterThinkerFrames.activationQuery())
        while (!closed) {
            if (ClusterThinkerFrames.readControl(input)) {
                write(output, ClusterThinkerFrames.keepalive)
            }
            if (!negotiated) {
                write(output, ClusterThinkerFrames.handshake())
                write(output, ClusterThinkerFrames.navigationQuery(2))
                write(output, ClusterThinkerFrames.navigationQuery(1))
                negotiated = true
                onLog("ThinkerRide 控制通道已协商")
            }
        }
    }

    private fun pulse(output: OutputStream, intervalMs: Long) {
        while (!closed) {
            Thread.sleep(intervalMs)
            write(output, ClusterThinkerFrames.keepalive)
        }
    }

    fun send(annexB: ByteArray) {
        val output = video
        if (output == null || closed) {
            throw IOException("ThinkerRide 视频通道尚未连接")
        }
        checkHealth()
        write(output, annexB)
    }

    @Synchronized
    private fun checkHealth() {
        val error = failure
        if (error != null) throw error
        if (closed) throw IOException("ThinkerRide 会话已关闭")
    }

    private fun write(output: OutputStream, bytes: ByteArray) {
        val timeout = deadlines.schedule({
            shutdown(SocketTimeoutException("ThinkerRide TCP 写入超时"))
        }, 2, TimeUnit.SECONDS)
        try {
            synchronized(output) {
                if (!closed) output.write(bytes)
            }
        } catch (t: Throwable) {
            shutdown(t)
            checkHealth()
        } finally {
            timeout.cancel(false)
        }
    }

    private fun shutdown(error: Throwable) {
        if (closed) return
        synchronized(this) {
            closed = true
            failure = error
            video = null
        }
        val all = ArrayList(sockets)
        sockets.clear()
        for (item in all) {
            try {
                item.close()
            } catch (ignored: Throwable) {
                // 会话已失败，逐个关闭时忽略单个句柄异常。
            }
        }
        channels.shutdownNow()
        deadlines.shutdownNow()
    }

    override fun close() {
        shutdown(IOException("ThinkerRide 会话已关闭"))
    }
}
