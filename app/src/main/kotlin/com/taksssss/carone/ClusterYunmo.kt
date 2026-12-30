package com.taksssss.carone

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * 云摩协议（凯越 625X / 摩托莫里尼 X-Cape）：TCP 8200 控制 + JPEG 帧，ACK 窗口 2。
 * 全量移植自 CarWithin android-v1.0.10 的 YunmoConnection.java
 * （SPDX AGPL-3.0-only；上游 MOTO-HUB，Copyright 2026 Vincenzo Buonomano）。
 * 按 CarOne 风格改写：包的编解码抽到 [Frames] 纯逻辑，可在 PC 自测直接验证。
 */
internal class ClusterYunmo : AutoCloseable {
    private val socket = Socket()
    private val state = Object()
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var width = 0
    private var height = 0
    private var sent = -1L
    private var acknowledged = -1L
    private var confirmed = false
    private var failure: IOException? = null
    @Volatile
    private var closed = false

    /** 连接 + 尺寸协商：期望尺寸来自 Profile，仪表上报不一致直接拒绝。 */
    fun start(route: ClusterP2p.Route, expectedWidth: Int, expectedHeight: Int) {
        route.network?.bindSocket(socket)
        socket.bind(InetSocketAddress(route.local, 0))
        socket.connect(InetSocketAddress(route.remote, 8200), 4000)
        socket.soTimeout = 15000
        socket.tcpNoDelay = true
        input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        output = socket.getOutputStream()
        Thread({ read() }, "CarOne Yunmo receiver").start()
        val out = output ?: throw IOException("输出流未建立")
        out.write(ClusterYunmoFrames.simple(0xb0, 1, 0, 1))
        // 显存模式 A0{6}，仪表没确认就重发，最多三次。
        var modeConfirmed = false
        for (attempt in 0 until 3) {
            out.write(ClusterYunmoFrames.simple(0xa0, 6))
            synchronized(state) {
                await({ confirmed }, 2000)
                modeConfirmed = confirmed
            }
            if (modeConfirmed) break
        }
        synchronized(state) {
            await({ width > 0 }, 3000)
            if (width != expectedWidth || height != expectedHeight) {
                throw IOException(
                    if (width == 0) "仪表未上报画面尺寸，请打开互联页面"
                    else "仪表尺寸为 " + width + "×" + height + "，与此档不符"
                )
            }
        }
    }

    /** 发一帧 JPEG：窗口内最多两帧未确认，32 字节对齐，序号 32 位循环。 */
    fun send(jpeg: ByteArray) {
        val id: Long
        synchronized(state) {
            await({ sent - acknowledged < 2 }, 6000)
            if (sent - acknowledged >= 2) throw SocketTimeoutException("仪表未确认 JPEG")
            if (sent == 0xffffffffL) throw IOException("帧序号已用尽")
            id = ++sent
        }
        val padded = (jpeg.size + 31) / 32 * 32
        if (jpeg.isEmpty() || padded > (65535 - 1) * 32) throw IOException("JPEG 长度无效")
        val header = ClusterYunmoFrames.header(0x1d, padded / 32 + 1, 40)
        ClusterYunmoFrames.little(header, 8, jpeg.size.toLong(), 4)
        var sum = 0
        for (value in jpeg) sum += value.toInt() and 0xff
        ClusterYunmoFrames.little(header, 12, sum.toLong(), 2)
        ClusterYunmoFrames.little(header, 16, id, 4)
        val out = output ?: throw IOException("输出流未建立")
        out.write(header)
        out.write(jpeg)
        out.write(ByteArray(padded - jpeg.size))
    }

    private fun await(condition: () -> Boolean, timeoutMs: Long) {
        val deadline = nowMs() + timeoutMs
        while (!condition() && !closed && failure == null) {
            val remaining = deadline - nowMs()
            if (remaining <= 0) break
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (state as java.lang.Object).wait(remaining)
        }
        failure?.let { throw it }
        if (closed) throw EOFException("会话已关闭")
    }

    private fun read() {
        try {
            val stream = input ?: return
            while (!closed) {
                val h = ByteArray(8)
                stream.readFully(h)
                var skip = 0
                while (!ClusterYunmoFrames.magic(h)) {
                    if (skip == 4096) throw IOException("Yunmo 帧同步失败")
                    System.arraycopy(h, 1, h, 0, 7)
                    h[7] = stream.readUnsignedByte().toByte()
                    skip++
                }
                val type = h[4].toInt() and 0xff
                val size = (h[5].toInt() and 0xff) * 256 + (h[6].toInt() and 0xff)
                if (size > 10240 || ((h[5] + h[6]).toByte() != h[7])) {
                    throw IOException("Yunmo 帧长度异常")
                }
                val data = ByteArray(size)
                stream.readFully(data)
                val trailer = stream.readUnsignedByte()
                var sum = type + (h[5].toInt() and 0xff) + (h[6].toInt() and 0xff) + (h[7].toInt() and 0xff)
                for (value in data) sum += value.toInt()
                if ((sum and 0xff) != trailer && !(type == 0x41 && size == 513 && trailer == 0)) {
                    throw IOException("Yunmo 帧校验失败")
                }
                synchronized(state) {
                    when {
                        (type == 0x32 || type == 0x33) && size >= 8 -> {
                            val w = (((data[4].toInt() and 0xff) * 256 + (data[5].toInt() and 0xff)) and 1.inv())
                            val hgt = (((data[6].toInt() and 0xff) * 256 + (data[7].toInt() and 0xff)) and 1.inv())
                            if (w in 16..1920 && hgt in 16..1080) {
                                if (width > 0 && (w != width || hgt != height)) {
                                    throw IOException("仪表尺寸发生变化")
                                }
                                width = w
                                height = hgt
                            }
                        }
                        type == 0x34 -> throw IOException("仪表拒绝显示请求")
                        type == 0xa0 && size > 0 -> when (data[0].toInt() and 0xff) {
                            6 -> confirmed = true
                            5, 2 -> throw IOException("仪表已退出互联")
                            0 -> if (size >= 5) {
                                var ack = 0L
                                for (j in 0 until 4) ack = ack or ((data[j + 1].toLong() and 0xff) shl (j * 8))
                                if (ack <= sent && ack > acknowledged) acknowledged = ack
                            }
                        }
                    }
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (state as java.lang.Object).notifyAll()
                }
            }
        } catch (error: IOException) {
            synchronized(state) {
                if (!closed) failure = error
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (state as java.lang.Object).notifyAll()
            }
        }
    }

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (ignored: Throwable) {
            // 已关闭时忽略。
        }
        synchronized(state) {
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (state as java.lang.Object).notifyAll()
        }
    }

    companion object {
        private fun nowMs(): Long = System.nanoTime() / 1_000_000L
    }
}
