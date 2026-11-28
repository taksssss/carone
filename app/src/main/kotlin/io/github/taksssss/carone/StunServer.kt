package io.github.taksssss.carone

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手机侧极简 STUN server（只回 binding request），供 Tesla 跨网段 WebRTC 使用。
 * 回包源地址必须等于车机请求目标（6.6.6.6），否则客户端判不可信丢弃响应。
 * 回的是车机 NAT 映射地址（XOR-MAPPED-ADDRESS），native 据此生成 srflx 候选打通跨网段 UDP。
 */
internal class StunServer(
    private val port: Int,
    /** 回包绑定地址（Tesla 下为 6.6.6.6）；绑定失败退回 0.0.0.0。 */
    private val bindAddress: String? = null
) {

    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    /** 最近一次 binding request 的车机映射地址 "ip:port"，WebBridge 据此补 srflx 候选。 */
    @Volatile
    var observedSrflx: String? = null
        private set

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (running.getAndSet(true)) {
            return
        }
        val t = Thread({ loop() }, "carone-stun")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        try {
            socket?.close()
        } catch (ignored: Throwable) {
            // 进程退出时内核也会回收
        }
        socket = null
        thread = null
    }

    private fun loop() {
        var ds: DatagramSocket? = null
        try {
            // 绑定 6.6.6.6 发包，使响应源地址 = 车机请求目标；绑定失败退回 0.0.0.0。
            val addr = bindAddress?.let { try { InetAddress.getByName(it) } catch (t: Throwable) { null } }
            ds = if (addr != null) {
                try {
                    DatagramSocket(port, addr)
                } catch (t: Throwable) {
                    AppLog.w("WEB", "STUN bind to " + bindAddress + " failed ("
                            + t.javaClass.simpleName + ") - falling back to 0.0.0.0")
                    DatagramSocket(port)
                }
            } else {
                DatagramSocket(port)
            }
            ds.reuseAddress = true
            socket = ds
            AppLog.i("WEB", "STUN server listening on UDP " + port + " bind="
                    + (addr?.hostAddress ?: "0.0.0.0")
                    + " (Tesla cross-network WebRTC)")
        } catch (t: Throwable) {
            running.set(false)
            AppLog.w("WEB", "Cannot start STUN server on UDP " + port + ": "
                    + t.javaClass.simpleName + " - Tesla WebRTC relay stays off")
            return
        }
        val buf = ByteArray(1500)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                ds.receive(packet)
                if (packet.length < Stun.HEADER_SIZE) {
                    continue
                }
                val request = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                if (!Stun.isBindingRequest(request)) {
                    continue
                }
                val ip = Stun.ipv4ToInt(packet.address.address)
                val response = Stun.bindingResponse(request, ip, packet.port) ?: continue
                observedSrflx = packet.address.hostAddress + ":" + packet.port
                val reply = DatagramPacket(response, response.size, packet.address, packet.port)
                ds.send(reply)
                AppLog.i("WEB", "STUN binding: " + packet.address.hostAddress + ":" + packet.port
                        + " -> srflx (Tesla WebRTC can now reach this candidate)")
            } catch (e: SocketException) {
                if (running.get()) {
                    AppLog.w("WEB", "STUN socket error: " + e.message)
                }
                break
            } catch (t: Throwable) {
                // 坏报文不影响后续接收
                continue
            }
        }
    }

    companion object {
        /** STUN 端口，与 HTTP(5678)/HTTPS(5679) 分开避免撞监听。 */
        const val DEFAULT_PORT = 5680
    }
}
