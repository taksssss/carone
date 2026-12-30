package com.taksssss.carone

/** 一个 IPv4 地址及是否属于热点。 */
data class AddressCandidate(val address: String, val hotspot: Boolean)

/** 纯调度规则：退避、本地下单限额、续期时机（移植自 OpenXPlay-Relay，AGPL-3.0）。 */
object PublicNamePolicy {
    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE
    const val DAY = 24 * HOUR
    private val backoffSteps = listOf(MINUTE, 5 * MINUTE, 30 * MINUTE, 2 * HOUR, 6 * HOUR)
    const val CHECK_INTERVAL = 12 * HOUR
    const val REPUBLISH_AFTER = DAY
    const val ORDERS_PER_DAY = 3
    const val KEEP_VALID_FOR = 7 * DAY

    /** 1、5、30 分钟、2 小时、6 小时，之后每天一次；[failures] 从 1 起。 */
    fun backoff(failures: Int): Long = backoffSteps.getOrElse(failures - 1) { DAY }

    /** 选登记 IP：热点的用它，否则按调用方候选顺序取第一个私有地址。 */
    fun chooseAddress(candidates: Collection<AddressCandidate>): String? =
        candidates.firstOrNull { isPrivateIpv4(it.address) && it.hotspot }?.address
            ?: candidates.firstOrNull { isPrivateIpv4(it.address) }?.address

    /**
     * 车机可见的地址候选（对齐参考实现的 carIpv4）：VPN / P2P / 移动网络不能对外登记，
     * 否则 DDNS 会把域名指向只有本机能到的地址，车机打开 https 域名就撞上别的证书。
     * 热点优先；其余按 [LanAddresses.rank] 的顺序（活跃 Wi-Fi 在前）。
     */
    fun carCandidates(entries: Collection<LanAddresses.Entry>): List<AddressCandidate> {
        val carKinds = setOf(
            LanAddresses.Kind.ETHERNET, LanAddresses.Kind.WIFI,
            LanAddresses.Kind.HOTSPOT, LanAddresses.Kind.USB
        )
        return LanAddresses.rank(entries)
            .filter { it.kind in carKinds }
            .map { AddressCandidate(it.address, it.kind == LanAddresses.Kind.HOTSPOT) }
    }

    fun isPrivateIpv4(address: String): Boolean {
        val parts = address.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 || !it.all { c -> c in '0'..'9' } }) {
            return false
        }
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it > 255 }) return false
        return octets[0] == 10 ||
                (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168)
    }

    /**
     * 证书按服务商分存的文件名后缀：DuckDNS/dynv6 各存一份，切换时直接复用各自的证书，
     * 不会因为另一家没有证书就重新申请。[provider] 为空时退回通用名（兼容旧版单份证书）。
     */
    fun certKey(provider: DnsProviderId?): String = provider?.key ?: "default"

    /**
     * 是否需要重新登记域名地址：只在 IP 真变了、或距上次登记超过 [REPUBLISH_AFTER]、或强制时。
     * @param lastIp 上次成功登记的 IP（空表示从未登记）
     * @param currentIp 当前要登记的 IP（空表示无可用地址）
     */
    fun needRepublish(
        lastIp: String, currentIp: String, force: Boolean, lastAt: Long, now: Long
    ): Boolean {
        if (currentIp.isEmpty()) return false
        if (force || lastIp.isEmpty()) return true
        if (lastIp != currentIp) return true
        return now - lastAt >= REPUBLISH_AFTER
    }

    /** CA 给了 ARI 就用它，否则剩余有效期不足三分之一时续期。 */
    fun renewalDue(notBefore: Long, notAfter: Long, ariRenewAt: Long?, now: Long): Boolean =
        if (ariRenewAt != null) now >= ariRenewAt
        else now >= notAfter - (notAfter - notBefore) / 3

    sealed class OrderDecision {
        data object Allowed : OrderDecision()
        data object KeepCurrent : OrderDecision()
        data class Wait(val at: Long) : OrderDecision()
    }

    /** 每 24 小时最多 3 单；已有证书还剩 7 天以上且未到续期时间就不申请。 */
    fun orderDecision(orders: List<Long>, validUntil: Long?, renewalDue: Boolean, now: Long): OrderDecision {
        if (validUntil != null && validUntil - now > KEEP_VALID_FOR && !renewalDue) {
            return OrderDecision.KeepCurrent
        }
        val recent = orders.filter { now - it < DAY }.sorted()
        if (recent.size >= ORDERS_PER_DAY) return OrderDecision.Wait(recent[recent.size - ORDERS_PER_DAY] + DAY)
        return OrderDecision.Allowed
    }
}
