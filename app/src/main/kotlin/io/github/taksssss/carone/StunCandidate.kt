package io.github.taksssss.carone

/**
 * 把 STUN 观察到的车机映射地址拼成 WebRTC srflx remote candidate，补进 answer（纯逻辑可自测）。
 * SDP 行格式：`candidate:<foundation> 1 udp 2130706431 <addr> <port> typ srflx`（component=1 RTP，transport=udp）。
 */
object StunCandidate {

    /** srflx 候选的固定 foundation。 */
    const val FOUNDATION = "1"

    /** srflx 高优先级（0x7F000001<<8），让 native 优先检查这条。 */
    const val PRIORITY = 2130706431

    /**
     * 拼一条 srflx candidate 行（不含 `a=` 前缀和换行）。
     * @param ip 点分 IPv4（STUN 看到的车机映射地址），非法返回 null
     * @param port 1..65535，非法返回 null
     */
    @JvmStatic
    fun srflxLine(ip: String?, port: Int): String? {
        if (ip.isNullOrBlank() || !validIpv4(ip) || port <= 0 || port > 65535) {
            return null
        }
        return "candidate:$FOUNDATION 1 udp $PRIORITY $ip $port typ srflx"
    }

    /** 把候选追加到第一个 m=video 段的 a= 属性区（找不到则追加到结尾）；已有同 ip:port 则原样返回。 */
    @JvmStatic
    fun appendToAnswer(sdp: String?, line: String?): String {
        if (sdp.isNullOrEmpty() || line.isNullOrEmpty()) {
            return sdp ?: ""
        }
        val key = candidateAddress(line)
        if (key != null && sdp.lineSequence().any { candidateAddress(it) == key }) {
            return sdp
        }
        val crlf = sdp.contains("\r\n")
        val nl = if (crlf) "\r\n" else "\n"
        val lines = sdp.split(if (crlf) "\r\n" else "\n").toMutableList()
        var videoStart = -1
        for (i in lines.indices) {
            if (lines[i].startsWith("m=video")) { videoStart = i; break }
        }
        val insertAt = if (videoStart < 0) {
            lines.size
        } else {
            var last = videoStart
            for (i in videoStart + 1 until lines.size) {
                if (lines[i].startsWith("m=")) break
                if (lines[i].startsWith("a=candidate:")) last = i
            }
            last + 1
        }
        lines.add(insertAt, "a=" + line)
        return lines.joinToString(nl)
    }

    /** 从一条 candidate 行里取 `ip port`（用于幂等比较），取不到返回 null。 */
    @JvmStatic
    fun candidateAddress(line: String?): String? {
        if (line.isNullOrBlank()) return null
        val p = line.trim().split(Regex("\\s+"))
        if (p.size >= 6 && (p[0].startsWith("a=candidate:") || p[0].startsWith("candidate:"))) {
            return "${p[4]}:${p[5]}"
        }
        return null
    }

    /** 严格 IPv4：四段、每段 0..255、无多余字符。 */
    private fun validIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            if (p.isEmpty() || p.length > 3) return false
            val v = p.toIntOrNull() ?: return false
            if (v < 0 || v > 255) return false
            if (p.length > 1 && p[0] == '0') return false
        }
        return true
    }
}
