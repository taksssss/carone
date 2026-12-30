package com.taksssss.carone

/**
 * 仪表热点（AP）网关挑选纯逻辑，移植自 CarWithin 的 ProjectionService.connectInstrumentAp。
 * 不碰 Android 类型，PC 自测可直接验证。
 */
internal object ClusterApPick {
    data class Candidate(
        val networkKey: String,
        val iface: String,
        val local: String,
        val gateway: String,
        val ssid: String = ""
    )

    /**
     * 从候选 Wi-Fi 里挑出唯一可用的仪表热点：
     * - [expectedGateway] 非空（云摩/凯越）：网关须精确匹配，SSID 不重要；
     * - [expectedGateway] 为空（首驱/春风等）：按 SSID 名字匹配。
     * 多个候选同时符合时返回 null，宁可不连也不连错网络。
     */
    fun pick(
        candidates: List<Candidate>,
        expectedGateway: String?,
        matchesSsid: (String) -> Boolean
    ): Candidate? {
        val filtered = candidates.filter { c ->
            val gatewayOk = expectedGateway.isNullOrEmpty() || c.gateway == expectedGateway
            val ssidOk = if (expectedGateway.isNullOrEmpty()) matchesSsid(c.ssid) else true
            gatewayOk && ssidOk
        }
        return filtered.singleOrNull()
    }

    /**
     * 「设备」区块是否显示：有匹配设备就显示；没有设备但只要型号支持 AP 热点直连，
     * 也要显示——「连接仪表热点（AP）」这一行就在这个区块里。
     * setModel / setDevices 的回调先后顺序不定（P2P 扫描可能先于型号设置到达），
     * 两边都用它重算，避免先收起后再没人把区块展开导致 AP 行偶现不显示。
     */
    fun sectionVisible(hasDevices: Boolean, supportsAp: Boolean): Boolean = hasDevices || supportsAp
}
