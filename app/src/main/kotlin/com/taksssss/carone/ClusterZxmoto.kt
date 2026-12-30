package com.taksssss.carone

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 张雪 820R / 500RR 的 EYLink 镜像协议，移植自 CarWithin android-v1.1.5 的
 * ZxmotoConnection.java + Zxmoto500rr.java（SPDX AGPL-3.0-only）。
 *
 * 两款共用一条镜像 TCP：820R 走 11111、500RR 也走 11111，只是封包不同；
 * 500RR 另开一条 EY 消息 TCP 11113 做对时/激活/心跳。仪表需先由官方 App
 * 加入 Wi-Fi 并处于互联态，属实验档、未真车验证。
 *
 * 上游基于 Kove450RRConnection.connect / packet 原语，这里复用 [ClusterKoveFrames]。
 * 纯封包逻辑在 [ClusterZxmotoFrames]，PC 自检可直接验证字节布局。
 */

/**
 * 镜像通道 + 500RR 可选消息通道。仪表回连后：
 *  - 镜像口连上，循环发 dimensions(4) 直到读到 0x4f4b 画面参数；
 *  - 之后每帧按 [ClusterZxmotoFrames.video]（500RR）或凯越硬汉封包（820R）送出，
 *    每 2 秒补一次 dimensions(6) 尺寸报告；
 *  - 500RR 另开消息口对时/激活，并在 12 秒无心跳时报故障。
 */
internal class ClusterZxmoto(
    private val route: ClusterP2p.Route,
    private val profile: ClusterProfile,
    private val log: (String) -> Unit
) : AutoCloseable {
    private val mirror = Socket()
    private val message = Socket()
    private val ready = CountDownLatch(1)
    @Volatile private var geometry: ClusterZxmotoFrames.Geometry? = null
    @Volatile private var failure: IOException? = null
    @Volatile private var closed = false
    @Volatile private var heartbeatAt = 0L
    private var nextSizeReport = 0L
    private var sent = 0
    private val is500rr = profile.transport.isZxmoto500Rr
    private val model = if (is500rr) "张雪 500RR" else "张雪 820R"

    fun start() {
        if (is500rr) openMessage()
        connect(mirror, ClusterZxmotoFrames.MIRROR_PORT)
        Thread({ readMirror() }, "CarOne ZXMOTO mirror").start()
        val start = ClusterZxmotoFrames.dimensions(
            4, Math.min(profile.width, profile.height), Math.max(profile.width, profile.height)
        )
        val deadline = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < deadline && ready.count > 0) {
            checkHealth()
            try {
                mirror.getOutputStream().write(start)
            } catch (ignored: Throwable) {
                // 读线程可能刚置失败，下一轮 checkHealth 会抛；这里只管继续等回包。
            }
            if (ready.await(500, TimeUnit.MILLISECONDS)) break
        }
        checkHealth()
        if (geometry == null) throw IOException(model + " 仪表未返回画面参数")
        if (is500rr) activate()
        log(model + " 已就绪：" + geometry!!.width + "×" + geometry!!.height +
            " @" + geometry!!.fps + "fps")
    }

    private fun connect(socket: Socket, port: Int) {
        route.network?.bindSocket(socket)
        socket.bind(InetSocketAddress(route.local, 0))
        socket.connect(InetSocketAddress(route.remote, port), 4000)
        socket.tcpNoDelay = true
    }

    private fun openMessage() {
        try {
            connect(message, ClusterZxmotoFrames.MESSAGE_PORT)
            val now = System.currentTimeMillis()
            val zone = java.util.TimeZone.getDefault().getOffset(now) / 3600000
            message.getOutputStream().write(
                ClusterZxmotoFrames.messageFrame(ClusterZxmotoFrames.timeJson(now, zone))
            )
            Thread({ drainMessage() }, "CarOne ZXMOTO message").start()
        } catch (error: Throwable) {
            log("张雪 500RR 消息通道不可用，继续使用镜像通道：" + (error.message ?: ""))
            try {
                message.close()
            } catch (ignored: Throwable) {
                // 已关闭时忽略。
            }
        }
    }

    private fun activate() {
        if (message.isClosed) return
        try {
            message.getOutputStream().write(
                ClusterZxmotoFrames.messageFrame(ClusterZxmotoFrames.ACTIVATE_JSON)
            )
        } catch (error: Throwable) {
            log("张雪 500RR 激活命令未送达：" + (error.message ?: ""))
        }
    }

    private fun drainMessage() {
        try {
            val input = DataInputStream(message.getInputStream())
            val buffer = ByteArray(4096)
            while (!message.isClosed) {
                message.soTimeout = 0
                if (input.readUnsignedByte() != 0x45 || input.readUnsignedByte() != 0x59) {
                    throw IOException("500RR 消息帧头无效")
                }
                message.soTimeout = 5000
                val json = input.readInt()
                val extra = input.readInt()
                if (json < 0 || json > 65536 || extra < 0 || extra > 1048576) {
                    throw IOException("500RR 消息长度无效")
                }
                var left = json + extra
                while (left > 0) {
                    val n = Math.min(left, buffer.size)
                    input.readFully(buffer, 0, n)
                    left -= n
                }
            }
        } catch (error: Throwable) {
            if (!message.isClosed) log("张雪 500RR 消息通道结束：" + (error.message ?: ""))
        }
    }

    private fun readMirror() {
        try {
            val input = DataInputStream(mirror.getInputStream())
            while (!mirror.isClosed) {
                mirror.soTimeout = 0
                val first = input.readUnsignedByte()
                mirror.soTimeout = 5000
                val second = input.readUnsignedByte()
                if (first == 0x4f && second == 0x4b) {
                    val body = ByteArray(11)
                    input.readFully(body)
                    if (geometry == null) {
                        geometry = ClusterZxmotoFrames.parseGeometry(
                            body, profile.fps, profile.bitrate
                        )
                        ready.countDown()
                    }
                } else if (is500rr && first == 0x54 && second == 0x50) {
                    input.readFully(ByteArray(13))
                } else if (first == 0xaa && second == 0xbb &&
                    input.readUnsignedByte() == 0xcc && input.readUnsignedByte() == 0x0f
                ) {
                    input.readInt()
                    val length = Integer.reverseBytes(input.readInt())
                    if (length < 0 || length > 2048) throw IOException("EYLink 心跳长度无效")
                    val body = ByteArray(length)
                    input.readFully(body)
                    if (is500rr && ClusterZxmotoFrames.isHeartbeat(body)) {
                        heartbeatAt = System.nanoTime()
                    }
                } else {
                    throw IOException(model + " 仪表回应格式不受支持")
                }
            }
        } catch (error: Throwable) {
            if (!mirror.isClosed) fail(error)
        } finally {
            ready.countDown()
        }
    }

    fun send(annexB: ByteArray, milliseconds: Long) {
        checkHealth()
        val now = System.nanoTime()
        if (now >= nextSizeReport) {
            mirror.getOutputStream().write(ClusterZxmotoFrames.dimensions(
                6, Math.max(profile.width, profile.height), Math.min(profile.width, profile.height)
            ))
            nextSizeReport = now + 2_000_000_000L
        }
        val packet = if (is500rr) {
            ClusterZxmotoFrames.video(annexB, milliseconds)
        } else {
            ClusterKoveFrames.hardVideoPacket(annexB, milliseconds)
        }
        mirror.getOutputStream().write(packet)
        sent++
        if (is500rr && heartbeatAt > 0 && System.nanoTime() - heartbeatAt > 12_000_000_000L) {
            throw IOException("张雪 500RR 心跳超时")
        }
    }

    fun checkHealth() {
        failure?.let { throw it }
        if (closed || mirror.isClosed) throw IOException(model + " 会话已停止")
    }

    private fun fail(error: Throwable) {
        synchronized(this) {
            if (!closed) {
                failure = IOException(model + " 会话结束：" + error.message, error)
                closeLocked()
            }
        }
    }

    override fun close() = synchronized(this) { closeLocked() }

    private fun closeLocked() {
        if (closed) return
        closed = true
        ready.countDown()
        try {
            if (is500rr && geometry != null && !mirror.isClosed) {
                mirror.getOutputStream().write(ClusterKoveFrames.packet(5, 0).array())
            }
        } catch (ignored: Throwable) {
            // 停止帧发不出去不影响清理。
        }
        try {
            message.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        try {
            mirror.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
    }
}
