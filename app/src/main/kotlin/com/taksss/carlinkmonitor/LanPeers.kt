package com.taksss.carlinkmonitor

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 在对端所在的局域网里找「已经开好 CarLife 端口」的设备。
 *
 * 对端模式的整条链路是：
 *
 * ```
 * 对端手机开个人热点 → 本机连上这个热点 → 对端打开车联、选「百度CarLife+ 无线连接」
 *   → 对端在自己的 IP 上监听 7240/8240/… → 本机主动连过去
 * ```
 *
 * 最后一步要求本机知道对端地址。这里提供两条线索：
 *
 * 1. **网关**。[gateway] 取当前默认路由的下一跳 —— 在「连的是对端热点」这个部署里，
 *    对端就是网关，所以它几乎总是对的，而且不用用户输入任何东西。
 * 2. **扫网段**。同路由器（不是热点）的部署里网关是路由器，得靠扫 —— 对端开着 7240
 *    的那台机器一眼就能认出来。
 *
 * 只探 CMD 端口：七条通道是同生共死的，7240 不通就没有必要问其余的。
 */
/**
 * 手动连接里「这一遍到底连谁」的选择规则。
 *
 * 单独抽出来是因为它有唯一正确答案、且不看环境：网段里真有另一台设备时，那台才是用户
 * 要连的（他大概率是特意把车联开在那边）；只有网段里什么都没有，才轮到本机自己 ——
 * 那一档其实就是「自己连自己」，和「OPPO、一加、真我」那一档连的是同一个 Car+。
 *
 * 纯逻辑，PC 端自测直接调（见 SelfTest 的 [PeerPick] 段）。
 */
object PeerPick {

    /** 指向本机的地址：Car+ 和我们在同一台设备上，走回环最直接。 */
    const val SELF = "127.0.0.1"

    /**
     * @param selfOpen 本机 127.0.0.1 上的 CMD 端口开着（Car+ 已经在这台设备上监听了）
     * @param lanHits  这一遍扫网段命中的地址（不含本机 —— 扫描本来就会跳过自己）
     * @return 这一遍要连的地址；一个都没有时返回 null，调用方继续找不到
     */
    @JvmStatic
    fun choose(selfOpen: Boolean, lanHits: List<String>): String? {
        val first = lanHits.firstOrNull()
        if (first != null && first.isNotEmpty()) {
            return first
        }
        return if (selfOpen) SELF else null
    }
}

object LanPeers {

    /** CMD 通道的端口，也是判断「对端准备好没有」的唯一依据。 */
    const val CMD_PORT = 7240

    /** 单台设备的连接超时。局域网里 RST 是立刻回来的，这个值只兜住「被防火墙丢了」的情况。 */
    private const val PROBE_TIMEOUT_MS = 260

    /** 扫网段时的并发数。/24 共 254 个地址，48 路并发大约 1.5 秒扫完。 */
    private const val SCAN_THREADS = 48

    /**
     * 当前默认路由的下一跳（IPv4 点分十进制）。拿不到（没网、只有 IPv6）时返回 null。
     *
     * 在「本机连着对端手机的热点」时这个值就是对端自己，是本模式最省事的入口。
     */
    fun gateway(ctx: Context): String? {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val net = cm.activeNetwork ?: return null
            val props = cm.getLinkProperties(net) ?: return null
            for (r in props.routes) {
                val gw: InetAddress = r.gateway ?: continue
                // 没有默认路由时有些 ROM 会给出 0.0.0.0 而不是 null，照抄下去会变成
                // 「去连 0.0.0.0:7240」，白等 260ms 还写一行看不懂的日志。
                if (gw is Inet4Address && !gw.isAnyLocalAddress && gw.hostAddress != null) {
                    return gw.hostAddress
                }
            }
        } catch (e: Throwable) {
            AppLog.w("LanPeers", "Cannot read the default gateway: " + e.javaClass.simpleName)
        }
        return null
    }

    /** 本机所有可用于外网的 IPv4 地址（跳过回环、点对点与蜂窝）。 */
    fun localV4(): List<Inet4Address> {
        val out = ArrayList<Inet4Address>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) {
                    continue
                }
                // 蜂窝口必须排除：那里扫 /24 就是拿流量往外发 254 个探测包，
                // 既没用（对端不可能在对端运营商的网里）又费钱。
                if (isCellular(nif.name)) {
                    continue
                }
                for (a in nif.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        out.add(a)
                    }
                }
            }
        } catch (e: Throwable) {
            AppLog.w("LanPeers", "Cannot enumerate interfaces: " + e.javaClass.simpleName)
        }
        return out
    }

    /**
     * 本机热点（AP）的地址，没开热点就是 null。
     *
     * 浏览器模式要把地址告诉用户，而「手机开热点、车机连上来」是最常见的一种：
     * 这时该给的是 AP 那块的地址（一般是 `192.168.x.1`），不是 wlan 的客户端地址 ——
     * 热点开着的手机 wlan 往往还连着上级路由，两个地址都在，给错了车机就打不开。
     *
     * 判定按接口名优先（`ap0` / `wlan1` / `swlan0` / `softap0` 这类各家叫法不一），
     * 名字都不像就退回地址段：AOSP 默认热点网段是 `192.168.43.x`。
     */
    fun hotspotV4(): Inet4Address? {
        var bySegment: Inet4Address? = null
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback || isCellular(nif.name)) {
                    continue
                }
                val name = nif.name ?: continue
                val apLike = name.startsWith("ap") || name.startsWith("wlan1")
                        || name.startsWith("swlan") || name.startsWith("softap")
                        || name.startsWith("wlan-ap")
                for (a in nif.inetAddresses) {
                    if (a !is Inet4Address || a.isLoopbackAddress) {
                        continue
                    }
                    if (apLike) {
                        return a
                    }
                    val host = a.hostAddress ?: continue
                    if (host.startsWith("192.168.43.")) {
                        bySegment = a
                    }
                }
            }
        } catch (e: Throwable) {
            AppLog.w("LanPeers", "Cannot look for a hotspot interface: "
                    + e.javaClass.simpleName)
        }
        return bySegment
    }

    private fun isCellular(name: String?): Boolean {        val n = name ?: return false
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp")
                || n.startsWith("clat") || n.startsWith("dummy")
    }

    /** [host] 的 [port] 通不通。无论结果如何都会把探测用的 socket 关掉。 */
    fun open(host: String, port: Int, timeoutMs: Int = PROBE_TIMEOUT_MS): Boolean {
        val s = Socket()
        return try {
            s.connect(InetSocketAddress(host, port), timeoutMs)
            true
        } catch (e: Throwable) {
            false
        } finally {
            try {
                s.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * 本机 [port] 上有没有人在监听。
     *
     * 做法是抢着 bind 一次：抢到了说明没人占，抢不到说明有 —— 比读 `/proc/net/tcp`
     * 可靠，那几张表从 Android 10 起只给应用看自己的连接。
     *
     * 用途是分辨「端口没开」和「开了但连不上」：前者要等 Car+ 启动服务，后者是
     * 地址族或绑定网卡的问题，改再多握手代码也没用。
     */
    fun listening(port: Int): Boolean {
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port), 1)
            ss.close()
            false
        } catch (e: Throwable) {
            true
        }
    }

    /**
     * 扫一遍本机所在的所有 /24，返回开着 [port] 的地址（按发现顺序）。
     *
     * 只覆盖 /24：热点和家用路由器都是这个规模，而 /16 要扫六万多个地址，
     * 在手机上得跑好几分钟，用户等不了。
     */
    fun scan(port: Int = CMD_PORT, alive: () -> Boolean = { true }): List<String> {
        val targets = candidates()
        if (targets.isEmpty()) {
            return emptyList()
        }
        val hits = ConcurrentLinkedQueue<String>()
        val pool: ExecutorService = Executors.newFixedThreadPool(SCAN_THREADS) { r ->
            val t = Thread(r, "carlife-scan")
            t.isDaemon = true
            t
        }
        val done = CountDownLatch(targets.size)
        try {
            for (ip in targets) {
                pool.execute {
                    try {
                        if (alive() && open(ip, port)) {
                            hits.add(ip)
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            // 每 200ms 回头看一次「还要不要继续」：用户点了断开就别把网段扫完
            while (!done.await(200, TimeUnit.MILLISECONDS)) {
                if (!alive()) {
                    break
                }
            }
        } catch (e: Throwable) {
            AppLog.w("LanPeers", "Scan failed: " + e.javaClass.simpleName)
        } finally {
            pool.shutdownNow()
        }
        val list = ArrayList(hits)
        AppLog.i("LanPeers", "Scanned " + targets.size + " addresses on port " + port
                + " -> " + if (list.isEmpty()) "nothing" else list.toString())
        return list
    }

    /** 每个本机地址所在 /24 里的全部主机（去掉自己）。只扫私有网段。 */
    private fun candidates(): List<String> {
        val out = LinkedHashSet<String>()
        for (a in localV4()) {
            // 只有站点本地地址才可能是「和另一台设备同处一个局域网」。
            // 公网地址（少见，比如某些校园网）扫 /24 没有意义。
            if (!a.isSiteLocalAddress) {
                continue
            }
            val b = a.address
            if (b.size != 4) {
                continue
            }
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            val prefix = "$b0.$b1.$b2."
            val self = a.hostAddress
            for (i in 1..254) {
                val ip = prefix + i
                if (ip != self) {
                    out.add(ip)
                }
            }
        }
        return ArrayList(out)
    }
}
