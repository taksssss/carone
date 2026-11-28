package io.github.taksssss.carone

/**
 * Tesla 跨网段 ICE 失败的候选回退判据（纯逻辑可自测）。
 * srflx 与手机候选同网段时 STUN 打洞有机会；否则把双方可达的 6.6.6.6 host 候选提到最高优先级，并补进 answer。
 */
object IceFallback {

    /** 共同可达的虚拟地址（TeslaVpnService 加成手机本机地址，TCP/UDP 均本地投递）。 */
    const val BRIDGE_HOST = "6.6.6.6"

    /** 提到最高的候选优先级（超过所有物理网卡 host 的 2116024831）。 */
    const val BRIDGE_PRIORITY = 2130706431

    /** 按 /24 判断两 IPv4 是否同网段；非法 IP 视为不同段（保守回退）。 */
    @JvmStatic
    fun sameSubnet(a: String?, b: String?): Boolean {
        val pa = parseIpv4(a) ?: return false
        val pb = parseIpv4(b) ?: return false
        return pa[0] == pb[0] && pa[1] == pb[1] && pa[2] == pb[2]
    }

    /** srflx 与手机任一候选同网段则无需回退。 */
    @JvmStatic
    fun srflxReachable(srflxHost: String?, phoneHosts: List<String>): Boolean {
        if (srflxHost == null) return false
        return phoneHosts.any { sameSubnet(srflxHost, it) }
    }

    /** Tesla + 已有 srflx + 与手机候选不同段时需要回退。 */
    @JvmStatic
    fun shouldUseBridge(tesla: Boolean, srflxHost: String?, phoneHosts: List<String>): Boolean =
        tesla && srflxHost != null && !srflxReachable(srflxHost, phoneHosts)

    /** 把一条候选行的优先级改成最高（用于 offer 里已有的 6.6.6.6 host 候选）。 */
    @JvmStatic
    fun boostPriority(candidateLine: String?): String? {
        if (candidateLine == null) return null
        val p = candidateLine.trim().split(Regex("\\s+"))
        // a=candidate:<foundation> <component> <transport> <priority> <addr> <port> typ <type>
        if (p.size < 6) return candidateLine
        if (!p[4].contains(BRIDGE_HOST)) return candidateLine
        return p[0] + " " + p[1] + " " + p[2] + " " + BRIDGE_PRIORITY + " " +
            p[4] + " " + p[5] + " " + if (p.size > 6) p.subList(6, p.size).joinToString(" ") else ""
    }

    /** JPEG 停等窗口：RTT 高时 2→3，帧率上限 = 窗口 / RTT；再大只堆延迟。 */
    const val IMAGE_WINDOW_FAST = 3
    const val IMAGE_WINDOW_DEFAULT = 2

    @JvmStatic
    fun imageWindow(highRtt: Boolean): Int =
        if (highRtt) IMAGE_WINDOW_FAST else IMAGE_WINDOW_DEFAULT

    /** 解析点分 IPv4，返回 4 段 0..255；非法返回 null。 */
    private fun parseIpv4(s: String?): IntArray? {
        if (s.isNullOrBlank()) return null
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v < 0 || v > 255) return null
            out[i] = v
        }
        return out
    }
}
