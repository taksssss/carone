package com.taksssss.carone

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * 仪表热点（AP）连接：部分车型没有 Wi-Fi Direct 名字，要先在系统 Wi-Fi 里连上仪表热点，
 * 再直连该热点的默认网关（如云摩 192.168.4.1 / 凯越 192.168.13.1）。
 * 移植自 CarWithin android-v1.0.10 的 ProjectionService.connectInstrumentAp。
 *
 * 网关挑选逻辑抽到 [Pick] 纯对象，PC 自测可直接验证。
 */
internal object ClusterApConnect {
    data class Candidate(
        val network: Network?,
        val iface: String,
        val local: Inet4Address,
        val gateway: Inet4Address,
        val ssid: String = ""
    )

    /**
     * 从候选网络里挑出唯一可用的仪表热点。
     * [expectedGateway] 非空时网关必须精确匹配（云摩/凯越的固定地址）；
     * [expectedSsid] 非空时 SSID 必须匹配（首驱/春风/本田等靠名字认的 AP）。
     */
    fun pick(
        candidates: List<Candidate>,
        expectedGateway: String?,
        matchesSsid: (String) -> Boolean
    ): Candidate? {
        // 判据与纯逻辑 [ClusterApPick] 共用，避免自测与运行时漂移。
        val keys = candidates.map {
            ClusterApPick.Candidate(
                "", it.iface, it.local.hostAddress.orEmpty(),
                it.gateway.hostAddress.orEmpty(), it.ssid
            )
        }
        val picked = ClusterApPick.pick(keys, expectedGateway, matchesSsid) ?: return null
        return candidates.first { it.gateway.hostAddress == picked.gateway }
    }

    /** 从系统当前网络里找出符合车型的 Wi-Fi 网关。 */
    fun find(context: Context, model: ClusterModel): Candidate? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val expected = model.apGateway
        val candidates = ArrayList<Candidate>()
        for (network in manager.allNetworks) {
            if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                continue
            }
            val properties: LinkProperties = manager.getLinkProperties(network) ?: continue
            val gateway = properties.routes.firstOrNull { route ->
                route.isDefaultRoute && route.gateway is Inet4Address &&
                    (expected.isNullOrEmpty() || (route.gateway as Inet4Address).hostAddress == expected)
            }?.gateway as? Inet4Address ?: continue
            val local = properties.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address }
                ?: continue
            val ssid = if (model.usesNamedAp) {
                runCatching {
                    @Suppress("DEPRECATION")
                    (context.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo?.ssid
                        ?: "").trim('"')
                }.getOrDefault("")
            } else {
                ""
            }
            candidates.add(Candidate(network, properties.interfaceName.orEmpty(), local, gateway, ssid))
        }
        return pick(candidates, expected) { ssid -> ssid.isNotEmpty() && model.matches(ssid) }
    }

    /** 把候选转成协议层用的 Route（AP 模式没有 P2P 设备名/MAC）。 */
    fun routeOf(candidate: Candidate): ClusterP2p.Route = ClusterP2p.Route(
        "", "", candidate.iface, candidate.local, candidate.gateway, candidate.network
    )
}
