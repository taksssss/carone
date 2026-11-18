package com.taksss.carlinkmonitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 浏览器能用哪个地址访问本机 —— 这里出唯一答案。
 *
 * ## 判据照 wheelplay 抄，不再按网段猜
 *
 * 以前这里是「`192.168.43.x` 就是热点、`192.168.x` 就是局域网」，那是把某个 ROM
 * 的默认网段当成了事实：热点换段、厂商改默认段、或者用户手动改了网关，判断就全错，
 * 而且错的方向恰好是「给了一个车机连不上的地址」。
 *
 * wheelplay 的口径是两层：
 *
 * ```
 * 1. framework 的 transport 是权威   ConnectivityManager.getAllNetworks().hasTransport
 * 2. 接口名只用来补 framework 不报的那几类   热点 / USB / P2P 在 allNetworks 里没有条目
 * ```
 *
 * 第二层里 `ap0` / `softap0` / `swlan0` 是热点，`rndis0` / `ncm0` 是 USB 共享，
 * `p2p0` 是 Wi-Fi 直连 —— 这些名字各 ROM 略有出入，但前缀相当稳定。
 *
 * ## 排序：Wi-Fi 在热点之前（这点和直觉相反）
 *
 * 优先级是 `ETHERNET/WIFI 10 → HOTSPOT 20 → USB 30 → OTHER 50 → P2P 60 →
 * VPN 90 → CELLULAR 100`。同时开着热点又连着上级路由时，先给「本机所在那个
 * 局域网」的地址 —— 车机浏览器绝大多数时候和本机在同一个 Wi-Fi 里。
 *
 * 只有**私有地址**算候选（[Inet4Address.isSiteLocalAddress]：`10/8`、`172.16/12`、
 * `192.168/16`）：公网地址从车机连不进来，`169.254` 的链路本地地址更没有意义。
 * 回环不在这里出现，由调用方在「一块网卡都没有」时自己兜底。
 */
object LanAddresses {

    /**
     * 网络类型。`priority` 越小越先显示 —— 与 wheelplay 的取值一致。
     */
    enum class Kind(val label: String, val priority: Int) {
        ETHERNET("网线", 10),
        WIFI("Wi-Fi", 10),
        HOTSPOT("热点", 20),
        USB("USB 网络", 30),
        OTHER("其它网络", 50),
        P2P("Wi-Fi 直连", 60),
        VPN("VPN", 90),
        CELLULAR("移动网络", 100)
    }

    /**
     * 一块网卡上的一个 IPv4 地址。
     *
     * @param active 这块网卡是不是系统当前的默认网络（同一优先级时它排前面）
     */
    data class Entry(
        val iface: String,
        val address: String,
        val kind: Kind,
        val active: Boolean,
        /**
         * 这条地址是不是只能走明文（Tesla 兼容的那一条）。
         *
         * 车机浏览器进不了 https（证书错误页没有「继续前往」），所以那条地址
         * 必须以 `http://` 显示 —— 写成 https 只会让人打开一个打不开的页面。
         */
        val plain: Boolean = false
    ) {
        /**
         * 四参构造，给 Java 用（`SelfTest` 里就是四参）。
         *
         * Kotlin 的默认参数不会生成重载，Java 那边看不到 `plain` 的默认值 ——
         * 加一个显式的转发构造，比让测试到处写 `false` 清楚。
         */
        constructor(iface: String, address: String, kind: Kind, active: Boolean) :
            this(iface, address, kind, active, false)

        /** 展示用来源：`Wi-Fi · wlan0`。 */
        val source: String get() = kind.label + " · " + iface
    }

    private val EN_INDEX = Regex("en[0-9]+")

    /**
     * 接口名 + framework transport → 网络类型。
     *
     * `transport` 传 null 表示 framework 里没有这块网卡的条目（热点、USB 共享、
     * P2P 都属于这种），此时只看名字。
     */
    @JvmStatic
    fun classify(name: String, transport: Kind?): Kind {
        val n = name.lowercase()
        return when {
            // VPN 的判据必须排第一：它的 transport 可能是 WIFI/CELLULAR（底层承载），
            // 而名字又常常是 tun0，两条证据都要压过其它分支
            transport == Kind.VPN || n.startsWith("tun") || n.startsWith("tap")
                    || n.startsWith("wg") || n.startsWith("ipsec") -> Kind.VPN
            n.contains("p2p") -> Kind.P2P
            transport != null -> transport
            n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") -> Kind.CELLULAR
            n.startsWith("ap") || n.startsWith("softap") || n.startsWith("swlan") -> Kind.HOTSPOT
            n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") -> Kind.USB
            n.startsWith("wlan") || n.startsWith("wifi") -> Kind.WIFI
            n.startsWith("eth") || EN_INDEX.matches(n) -> Kind.ETHERNET
            else -> Kind.OTHER
        }
    }

    /**
     * 排序：类型优先级 → 活跃网卡 → 接口名 → 地址。
     *
     * 后三项只是为了「同一台机器每次扫出来的顺序都一样」—— 地址列表在界面上
     * 每秒刷新一次，顺序一抖就会闪。
     */
    @JvmStatic
    fun rank(entries: List<Entry>): List<Entry> =
        entries.distinctBy { it.iface to it.address }
            .sortedWith(
                compareBy<Entry> { it.kind.priority }
                    .thenByDescending { it.active }
                    .thenBy { it.iface }
                    .thenBy { it.address }
            )

    /**
     * 扫一遍网卡，返回**排好序**的候选地址。
     *
     * `context` 为 null 也能跑（只按接口名判断）—— 自测环境里没有 Android。
     */
    @JvmStatic
    fun discover(context: Context?): List<Entry> {
        val transports = HashMap<String, Kind>()
        var active: String? = null
        if (context != null) {
            try {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                if (cm != null) {
                    active = cm.activeNetwork?.let { cm.getLinkProperties(it)?.interfaceName }
                    for (net in cm.allNetworks) {
                        val name = cm.getLinkProperties(net)?.interfaceName ?: continue
                        val caps = cm.getNetworkCapabilities(net) ?: continue
                        val kind = when {
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Kind.VPN
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Kind.CELLULAR
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Kind.ETHERNET
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Kind.WIFI
                            else -> null
                        }
                        if (kind != null) {
                            transports[name] = kind
                        }
                    }
                }
            } catch (t: Throwable) {
                // 个别 ROM 会在这里抛（权限 / 厂商改造），退化成「只看接口名」也比不给地址强
                AppLog.w("NET", "Cannot read ConnectivityManager ("
                        + t.javaClass.simpleName + "), using interface names only")
            }
        }
        val ifaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (t: Throwable) {
            AppLog.w("NET", "Cannot enumerate network interfaces ("
                    + t.javaClass.simpleName + ")")
            emptyList()
        }
        val out = ArrayList<Entry>(4)
        for (iface in ifaces) {
            val name = iface.name ?: continue
            try {
                if (!iface.isUp || iface.isLoopback) {
                    continue
                }
                for (addr in iface.inetAddresses.toList()) {
                    val v4 = addr as? Inet4Address ?: continue
                    if (!v4.isSiteLocalAddress) {
                        continue
                    }
                    val host = v4.hostAddress ?: continue
                    out.add(Entry(name, host, classify(name, transports[name]), name == active))
                }
            } catch (t: Throwable) {
                // 单块网卡读失败（网卡在扫描过程中消失）就跳过，不影响其它网卡
                AppLog.w("NET", "Skipping interface " + name + " ("
                        + t.javaClass.simpleName + ")")
            }
        }
        return rank(out)
    }

    /** 只有回环可用时的兜底 —— 车机浏览器和本机是同一台设备时才成立。 */
    @JvmStatic
    fun loopbackOnly(): Entry = Entry("lo", "127.0.0.1", Kind.OTHER, false)
}
