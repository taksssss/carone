package com.taksss.carlinkmonitor

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult

/**
 * 手工 TLS：把「已经读过几个字节的 socket」变成一对明文流。
 *
 * ## 为什么不用现成的 API
 *
 * 浏览器模式只开一个端口，同一个口子既要接 `https://`（TLS），也要接 `http://`
 * （回 307 跳到 https）。判断靠首字节：`0x16` 是 TLS 的 ClientHello，其余是明文请求行。
 * 麻烦在于**读过的那一个字节怎么还回去**：
 *
 * - `Socket.getInputStream()` 不支持 mark/reset，读掉就是读掉了；
 * - `SSLSocketFactory.createSocket(Socket, InputStream, boolean)` 正是为此设计的，但
 *   它是 **Java 9 / Android 13（API 33）** 才有的重载，而且在 Android 上由 Conscrypt
 *   实现，对 `consumed` 的语义与 JSSE 不一定一致 —— 现场（OnePlus / Android 17）
 *   上就是握手直接失败，浏览器只看到 `ERR_CONNECTION_RESET`。
 *
 * `SSLEngine` 的输入缓冲完全在调用方手里，首字节想放哪就放哪，还顺带摆脱了版本限制
 * （API 32 也能用）。
 *
 * ## 并发
 *
 * [SSLEngine] 不是线程安全的，而 WebSocket 是一读一写两条线程：读线程收触摸，
 * 写线程推视频帧。所以：
 *
 * - 所有 `engine` 操作 + `netIn`/`netOut` 的读写都在 [lock] 内；
 * - **从 socket 读密文不持锁**（[readNet] 先在锁外 `read`，再进锁装进缓冲）——
 *   否则读线程阻塞在网络上时，写线程会被它卡死。
 */
internal class TlsPipe(
    private val raw: Socket,
    firstByte: Int,
    ctx: SSLContext
) {

    private val rawIn: InputStream = raw.getInputStream()
    private val rawOut: OutputStream = raw.getOutputStream()
    private val engine: SSLEngine = ctx.createSSLEngine().apply { useClientMode = false }
    private val lock = Any()
    private val scratch = ByteArray(16 * 1024)
    private val empty: ByteBuffer = ByteBuffer.allocate(0)

    private var netIn: ByteBuffer
    private var netOut: ByteBuffer
    private val appIn: ByteBuffer

    init {
        val ses = engine.session
        netIn = ByteBuffer.allocate(ses.packetBufferSize + 1024)
        netOut = ByteBuffer.allocate(ses.packetBufferSize + 1024)
        appIn = ByteBuffer.allocate(ses.applicationBufferSize)
        // 嗅探读掉的那一字节放回我们自己的缓冲，引擎从它开始解。
        netIn.clear()
        netIn.put(firstByte.toByte())
        netIn.flip()
    }

    /**
     * 跑完握手。**必须在交给读/写线程之前调完**：握手期间 engine 会在 NEED_WRAP 与
     * NEED_UNWRAP 之间来回跳，只有一个线程驱动它才不会乱。
     */
    fun handshake() {
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> return

                SSLEngineResult.HandshakeStatus.NEED_TASK -> runTasks()

                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    synchronized(lock) {
                        // 一次握手会产出好几条记录（ServerHello / Certificate / …），
                        // 必须一直 wrap 到状态不再是 NEED_WRAP；容量不够就先扩容。
                        while (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                            netOut.clear()
                            val r = engine.wrap(empty, netOut)
                            netOut.flip()
                            if (netOut.hasRemaining()) writeRaw(netOut)
                            if (r.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                                netOut = ByteBuffer.allocate(netOut.capacity() * 2)
                                continue
                            }
                            if (r.status == SSLEngineResult.Status.CLOSED) {
                                throw EOFException("closed during handshake")
                            }
                            if (r.bytesProduced() == 0) {
                                break
                            }
                        }
                        rawOut.flush()
                    }
                }

                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    var progress: Boolean
                    synchronized(lock) {
                        appIn.clear()
                        val r = engine.unwrap(netIn, appIn)
                        appIn.clear()          // 握手期不会真有应用数据，丢掉以防污染
                        progress = r.status != SSLEngineResult.Status.BUFFER_UNDERFLOW
                        if (r.status == SSLEngineResult.Status.CLOSED) {
                            throw EOFException("peer closed during handshake")
                        }
                    }
                    if (!progress && !readNet()) {
                        throw EOFException("eof during handshake")
                    }
                }

                else -> return
            }
        }
    }

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                var again: Boolean
                synchronized(lock) {
                    if (appIn.hasRemaining()) {
                        val n = minOf(len, appIn.remaining())
                        appIn.get(b, off, n)
                        return n
                    }
                    appIn.clear()
                    val r = engine.unwrap(netIn, appIn)
                    appIn.flip()
                    if (appIn.hasRemaining()) {
                        val n = minOf(len, appIn.remaining())
                        appIn.get(b, off, n)
                        return n
                    }
                    if (r.status == SSLEngineResult.Status.CLOSED) return -1
                    if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        netOut.clear()
                        engine.wrap(empty, netOut)
                        netOut.flip()
                        writeRaw(netOut)
                        rawOut.flush()
                    }
                    // 没吐出应用数据：还有密文就接着解，没有就去读 socket
                    again = netIn.hasRemaining() && r.status == SSLEngineResult.Status.OK
                }
                if (again) continue
                if (!readNet()) return -1
            }
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            synchronized(lock) {
                var pos = off
                var left = len
                while (left > 0) {
                    val src = ByteBuffer.wrap(b, pos, left)
                    netOut.clear()
                    val r = engine.wrap(src, netOut)
                    val used = left - src.remaining()
                    pos += used
                    left = src.remaining()
                    netOut.flip()
                    writeRaw(netOut)
                    if (r.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        // 一帧能有几十 KB，比 packetBufferSize 大：扩容后继续
                        netOut = ByteBuffer.allocate(netOut.capacity() * 2)
                        continue
                    }
                    if (r.status == SSLEngineResult.Status.CLOSED) {
                        throw EOFException("closed while writing")
                    }
                    if (used == 0 && left > 0) {
                        throw IOException("TLS wrap made no progress")
                    }
                }
                rawOut.flush()
            }
        }
    }

    fun close() {
        try {
            synchronized(lock) {
                engine.closeOutbound()
                netOut.clear()
                engine.wrap(empty, netOut)
                netOut.flip()
                writeRaw(netOut)
                rawOut.flush()
            }
        } catch (t: Throwable) {
            // 对端早就走了：close_notify 发不出去不影响收尾
            val ignored = t
        }
        try {
            raw.close()
        } catch (t: Throwable) {
            val ignored = t
        }
    }

    private fun runTasks() {
        while (true) {
            val t = engine.delegatedTask ?: return
            t.run()
        }
    }

    /** 读密文：**锁外阻塞**，读回来再进锁装进 `netIn`。 */
    private fun readNet(): Boolean {
        val n = try {
            rawIn.read(scratch)
        } catch (t: IOException) {
            return false
        }
        if (n < 0) return false
        synchronized(lock) {
            netIn.compact()
            if (netIn.remaining() < n) {
                val bigger = ByteBuffer.allocate(
                    maxOf(netIn.capacity() * 2, netIn.position() + n)
                )
                netIn.flip()
                bigger.put(netIn)
                netIn = bigger
            }
            netIn.put(scratch, 0, n)
            netIn.flip()
        }
        return true
    }

    private fun writeRaw(b: ByteBuffer) {
        if (b.hasRemaining()) {
            rawOut.write(b.array(), b.arrayOffset() + b.position(), b.remaining())
            b.position(b.limit())
        }
    }
}
