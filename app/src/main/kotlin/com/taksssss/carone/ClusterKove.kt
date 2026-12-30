package com.taksssss.carone

import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 凯越 450RR 曼岛Ⅱ / 800X 硬汉协议，全量移植自 CarWithin android-v1.0.10 的
 * Kove450RRConnection.java（SPDX AGPL-3.0-only）。
 * 控制 TCP 11113 + 视频 TCP 11111，JSON 协商 + H.264 封包。
 * 封包逻辑在 [ClusterKoveFrames] 可自测。
 */
internal class ClusterKove(private val hard: Boolean) : AutoCloseable {
    private val control = Socket()
    private val video = Socket()
    private val negotiated = CountDownLatch(1)
    @Volatile private var closed = false
    @Volatile private var failure: IOException? = null
    private var nextKeepalive = 0L
    private var frames = 0

    fun start(route: ClusterP2p.Route) {
        connect(control, route, 11113)
        receive(control, true)
        if (hard) {
            val payload = "{\"fun\":\"activate\",\"type\":\"1\"}".toByteArray(Charsets.UTF_8)
            control.getOutputStream().write(
                ByteBuffer.allocate(10 + payload.size).put(0x45.toByte()).put(0x59.toByte())
                    .putInt(payload.size).putInt(0).put(payload).array()
            )
        }
        connect(video, route, 11111)
        receive(video, false)
        video.getOutputStream().write(
            if (hard) ClusterKoveFrames.dimensions(4, 592, 800)
            else ClusterKoveFrames.dimensions(4, 352, 640)
        )
        if (!negotiated.await(if (hard) 20 else 8, TimeUnit.SECONDS)) {
            throw IOException("凯越仪表未返回 H.264 参数")
        }
        checkHealth()
        nextKeepalive = nowMs() + 2000
    }

    private fun connect(socket: Socket, route: ClusterP2p.Route, port: Int) {
        route.network?.bindSocket(socket)
        socket.bind(InetSocketAddress(route.local, 0))
        socket.connect(InetSocketAddress(route.remote, port), 4000)
        socket.tcpNoDelay = true
    }

    private fun receive(socket: Socket, isControl: Boolean) {
        Thread({
            try {
                val input = DataInputStream(socket.getInputStream())
                while (!closed) {
                    socket.soTimeout = 0
                    val first = input.readUnsignedByte()
                    socket.soTimeout = 5000
                    val second = input.readUnsignedByte()
                    if (isControl) {
                        if (first != 0x45 || second != 0x59) throw IOException("凯越控制帧头无效")
                        val length = input.readInt()
                        val extra = input.readInt()
                        if (length <= 0 || length > 65536 || extra < 0 || extra > 2 * 1024 * 1024) {
                            throw IOException("凯越控制帧长度无效")
                        }
                        val event = readJson(input, length)
                        val skip = ByteArray(extra)
                        input.readFully(skip)
                        if ("mirrorControl" == event.optString("fun") && "0" == event.optString("type")) {
                            throw IOException("仪表已退出互联")
                        }
                    } else if (first == 0x4f && second == 0x4b) {
                        val body = ByteArray(11)
                        input.readFully(body)
                        val params = ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        if (hard) {
                            val w = java.lang.Short.toUnsignedInt(params.short)
                            val h = java.lang.Short.toUnsignedInt(params.short)
                            if (w == 0 || h == 0) throw IOException("凯越 800X 硬汉上报尺寸无效")
                        } else {
                            val w = params.short.toInt()
                            val h = params.short.toInt()
                            val w2 = params.short.toInt()
                            val h2 = params.short.toInt()
                            val fps = params.get().toInt()
                            val bitrate = params.short.toInt()
                            if (w != 640 || h != 352 || w2 != 640 || h2 != 352 || fps != 30 || bitrate != 2000) {
                                throw IOException("凯越仪表上报的参数与曼岛Ⅱ H.264 档不符")
                            }
                        }
                        negotiated.countDown()
                    } else {
                        if (first != 0xaa || second != 0xbb || input.readUnsignedByte() != 0xcc ||
                            input.readUnsignedByte() != 0x0f
                        ) {
                            throw IOException("凯越视频响应帧头无效")
                        }
                        input.readInt()
                        val length = Integer.reverseBytes(input.readInt())
                        if (length <= 0 || length > 4096) throw IOException("凯越视频响应长度无效")
                        readJson(input, length)
                    }
                }
            } catch (error: Throwable) {
                fail(error)
            }
        }, if (isControl) "CarOne Kove control" else "CarOne Kove video").start()
    }

    private fun readJson(input: DataInputStream, length: Int): JSONObject {
        val data = ByteArray(length)
        input.readFully(data)
        return JSONObject(String(data, Charsets.UTF_8))
    }

    /** 每帧调一次：非硬汉每 2 秒发一次保活。 */
    fun tick(now: Long) {
        checkHealth()
        if (!hard && now >= nextKeepalive) {
            video.getOutputStream().write(ClusterKoveFrames.dimensions(6, 640, 352))
            nextKeepalive = now + 2000
        }
    }

    fun send(annexB: ByteArray, milliseconds: Long) {
        checkHealth()
        if (hard) {
            video.getOutputStream().write(ClusterKoveFrames.hardVideoPacket(annexB, milliseconds))
            if (++frames % 30 == 0) {
                video.getOutputStream().write(ClusterKoveFrames.dimensions(6, 800, 592))
            }
        } else {
            video.getOutputStream().write(ClusterKoveFrames.packetize(annexB, milliseconds))
        }
    }

    fun checkHealth() {
        failure?.let { throw it }
        if (closed) throw IOException("凯越会话已停止")
    }

    private fun fail(error: Throwable) {
        synchronized(this) {
            if (!closed) {
                failure = IOException("凯越会话结束：" + error.message, error)
                closeLocked()
            }
        }
    }

    override fun close() = synchronized(this) { closeLocked() }

    private fun closeLocked() {
        if (closed) return
        closed = true
        negotiated.countDown()
        try {
            video.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        try {
            control.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
}
