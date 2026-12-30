package com.taksssss.carone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 地址卡「入口那一条」显示哪串 URL（纯逻辑，可自测）。
 *
 * 优先级：Tesla 兼容开关打开 → Tesla 兼容地址（不管 VPN 是否真的生效，车机进不了 https，
 * 只能明文）；否则可信 HTTPS 已就绪 → https://域名；否则 → 局域网 http://IP。
 *
 * Tesla 的「开了就显示 Tesla 地址」是有意为之：用户要的是开关即所见，
 * 等 VPN 起来再切会让刚打开那几秒还显示旧 IP。
 */
object BrowserAddrPick {
    /**
     * @param teslaOn Tesla 兼容开关是否打开（不是 VPN 是否 running）
     * @param teslaAddress 用户设置的 Tesla 兼容地址
     * @param httpsReady 可信 HTTPS 证书是否已就绪
     * @param domain 已申请到的域名
     * @param lanAddress 局域网入口地址
     * @param httpPort 明文端口
     * @param httpsPort HTTPS 端口
     * @return 要显示的完整 URL 与说明
     */
    @JvmStatic
    fun pick(
        teslaOn: Boolean, teslaAddress: String,
        httpsReady: Boolean, domain: String,
        lanAddress: String, httpPort: Int, httpsPort: Int
    ): Pick = when {
        teslaOn -> Pick(
            "http://" + teslaAddress + ":" + httpPort,
            "Tesla 兼容地址（明文，无需点击证书）"
        )
        httpsReady && domain.isNotEmpty() -> Pick(
            "https://" + domain + ":" + httpsPort,
            "可信 HTTPS 域名（地址随证书自动续期）"
        )
        else -> Pick("http://" + lanAddress + ":" + httpPort, "")
    }

    data class Pick(val url: String, val hint: String)

    /**
     * 实际登记到 DDNS 的 IP（纯逻辑，显示与实际登记共用同一判据，避免漂移）。
     * - 显式选「跟随 Tesla」→ 无条件用 Tesla 地址；
     * - 自动模式且 Tesla 兼容开着 → 用 Tesla 地址（真实登记的就是它）；
     * - 否则 → [autoAddress]（热点优先，否则候选第一个）。
     */
    @JvmStatic
    fun registrationAddress(
        ipMode: Int, teslaOn: Boolean, teslaAddress: String, autoAddress: String?
    ): String? = when {
        ipMode == 1 || teslaOn -> teslaAddress
        else -> autoAddress
    }

    /**
     * 「查看全部 N 个地址」里的 N：展开后真正会列出的条目数。
     * 局域网候选每条占一行；域名就绪时多一条 https 域名入口（占用第一条的显示位但另算一条）；
     * Tesla 兼容开着时多一条 Tesla 地址。纯逻辑，PC 自测可直接验证。
     */
    @JvmStatic
    fun addressCount(lanCount: Int, domainReady: Boolean, teslaOn: Boolean): Int =
        lanCount + (if (domainReady) 1 else 0) + (if (teslaOn) 1 else 0)
}

/**
 * 给出浏览器访问本机的 IPv4 候选：framework transport 为主、接口名为辅，只取私有地址。
 * 排序为 Wi-Fi 优先于热点；回环由调用方兜底。
 */
object LanAddresses {

    /** 网络类型，priority 越小越先显示。 */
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

    /** 一块网卡上的 IPv4 地址；active 表示系统当前默认网络（同优先级靠前）。 */
    data class Entry(
        val iface: String,
        val address: String,
        val kind: Kind,
        val active: Boolean,
        /** 只能走明文（车机浏览器进不了 https），显示必须用 http://。 */
        val plain: Boolean = false
    ) {
        /** 四参构造，给 Java 调用。 */
        constructor(iface: String, address: String, kind: Kind, active: Boolean) :
            this(iface, address, kind, active, false)

        val source: String get() = kind.label + " · " + iface
    }

    private val EN_INDEX = Regex("en[0-9]+")

    /**
     * 接口名 + framework transport → 网络类型。
     * @param transport null 表示 framework 无条目（热点 / USB / P2P），此时只看名字
     */
    @JvmStatic
    fun classify(name: String, transport: Kind?): Kind {
        val n = name.lowercase()
        return when {
            // VPN 须先判：transport 可能是底层承载，名字常是 tun0。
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

    /** 按类型优先级 → 活跃网卡 → 接口名 → 地址排序，保证每次扫描顺序稳定。 */
    @JvmStatic
    fun rank(entries: Collection<Entry>): List<Entry> =
        entries.distinctBy { it.iface to it.address }
            .sortedWith(
                compareBy<Entry> { it.kind.priority }
                    .thenByDescending { it.active }
                    .thenBy { it.iface }
                    .thenBy { it.address }
            )

    /**
     * 扫描网卡，返回排好序的候选地址。
     * context 为 null 时只按接口名判断（自测环境无 Android）。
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
                // 个别 ROM 会抛异常，退化成只看接口名。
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
                // 单块网卡读失败就跳过，不影响其它网卡。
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
