package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom

/** 一台权威 DNS 服务器对 TXT 查询的回复。 */
sealed class TxtResult {
    data class Answer(val values: List<String>, val truncated: Boolean = false) : TxtResult()
    data object NoAnswer : TxtResult()
    data object Unreachable : TxtResult()
}

fun interface TxtLookup {
    fun query(servers: List<String>, name: String): List<TxtResult>
}

/** ACME DNS-01 验证只需要 TXT 查询与回复解析两条 DNS 消息。 */
object DnsMessage {
    const val TYPE_TXT = 16
    private const val CLASS_IN = 1

    /** 不带递归的标准查询，直接问服务商权威服务器。 */
    fun query(id: Int, name: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write(value shr 8 and 255)
            out.write(value and 255)
        }
        u16(id); u16(0); u16(1); u16(0); u16(0); u16(0)
        name.trimEnd('.').split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63) { "Invalid DNS label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        u16(TYPE_TXT)
        u16(CLASS_IN)
        require(out.size() <= 512) { "Name too long" }
        return out.toByteArray()
    }

    data class Reply(val rcode: Int, val truncated: Boolean, val txt: List<String>)

    /** 不是对 [id] 的回复就返回 null；截断的回复保留已收到的完整记录。 */
    fun parse(message: ByteArray, id: Int): Reply? {
        if (message.size < 12) return null
        fun u8(at: Int): Int {
            if (at >= message.size) throw IndexOutOfBoundsException()
            return message[at].toInt() and 255
        }
        fun u16(at: Int) = u8(at) shl 8 or u8(at + 1)
        if (u16(0) != id) return null
        val flags = u16(2)
        if (flags and 0x8000 == 0 || flags shr 11 and 15 != 0) return null
        val truncated = flags and 0x0200 != 0
        val questions = u16(4)
        val answers = u16(6)
        val values = mutableListOf<String>()
        try {
            var at = 12
            repeat(questions) { at = skipName(message, at) + 4 }
            repeat(answers) {
                at = skipName(message, at)
                val type = u16(at)
                val klass = u16(at + 2)
                val length = u16(at + 8)
                val data = at + 10
                if (data + length > message.size) throw IndexOutOfBoundsException()
                if (type == TYPE_TXT && klass == CLASS_IN) {
                    val text = StringBuilder()
                    var position = data
                    while (position < data + length) {
                        val size = u8(position)
                        if (position + 1 + size > data + length) throw IndexOutOfBoundsException()
                        text.append(String(message, position + 1, size, Charsets.ISO_8859_1))
                        position += 1 + size
                    }
                    values.add(text.toString())
                }
                at = data + length
            }
        } catch (_: IndexOutOfBoundsException) {
            if (!truncated) return null
        }
        return Reply(flags and 15, truncated, values)
    }

    private fun skipName(message: ByteArray, start: Int): Int {
        var at = start
        repeat(128) {
            if (at >= message.size) throw IndexOutOfBoundsException()
            val length = message[at].toInt() and 255
            when {
                length == 0 -> return at + 1
                length and 0xC0 == 0xC0 -> {
                    if (at + 1 >= message.size) throw IndexOutOfBoundsException()
                    return at + 2
                }
                length and 0xC0 != 0 -> throw IndexOutOfBoundsException()
                else -> at += length + 1
            }
        }
        throw IndexOutOfBoundsException()
    }
}

/** 一个 socket 向所有服务器发查询，等 [timeoutMs] 收回复。 */
class UdpTxtLookup(
    private val port: Int = 53,
    private val timeoutMs: Int = 3_000,
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }
) : TxtLookup {
    private val random = SecureRandom()

    override fun query(servers: List<String>, name: String): List<TxtResult> {
        val targets = servers.map { server ->
            runCatching { resolve(server).sortedBy { if (it is Inet4Address) 0 else 1 }.firstOrNull() }.getOrNull()
        }
        val results = MutableList(servers.size) {
            if (targets[it] == null) TxtResult.Unreachable else TxtResult.NoAnswer
        }
        if (targets.all { it == null }) return results
        val ids = IntArray(servers.size) { random.nextInt(65_536) }
        val waiting = BooleanArray(servers.size)
        try {
            DatagramSocket().use { socket ->
                targets.forEachIndexed { index, address ->
                    if (address == null) return@forEachIndexed
                    val message = DnsMessage.query(ids[index], name)
                    try {
                        socket.send(DatagramPacket(message, message.size, InetSocketAddress(address, port)))
                        waiting[index] = true
                    } catch (_: IOException) {
                        results[index] = TxtResult.Unreachable
                    }
                }
                val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                val buffer = ByteArray(4096)
                while (waiting.any { it }) {
                    val left = (deadline - System.nanoTime()) / 1_000_000L
                    if (left <= 0) break
                    socket.soTimeout = left.toInt().coerceAtLeast(1)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    if (packet.length < 2 || packet.port != port) continue
                    val id = (buffer[0].toInt() and 255) shl 8 or (buffer[1].toInt() and 255)
                    val index = targets.indices.firstOrNull {
                        waiting[it] && ids[it] == id && targets[it] == packet.address
                    } ?: continue
                    val reply = DnsMessage.parse(buffer.copyOf(packet.length), id) ?: continue
                    waiting[index] = false
                    results[index] = if (reply.rcode == 0 || reply.rcode == 3) {
                        TxtResult.Answer(reply.txt, reply.truncated)
                    } else {
                        TxtResult.NoAnswer
                    }
                }
            }
        } catch (_: IOException) {
            // 没有 socket：查询的服务器都算无应答。
        }
        return results
    }
}

/**
 * DoH（DNS over HTTPS）兜底：走 443 查询，绕开某些网络对权威 DNS UDP 53 的封锁。
 * 只解析 Google/Cloudflare 的 dns-json 格式里 TXT 记录的 data 字段。
 */
object DohTxtAnswer {
    /**
     * 从 dns-json 响应里取 TXT 值。data 形如 "\"abcdef\""（外层是 JSON 字符串，
     * 内容是 DNS TXT 的带引号表示），多段用 " " 拼接，这里合并成单个值。
     */
    fun parse(json: String): List<String> {
        val result = mutableListOf<String>()
        // 手工扫 "data" 键，避免自测环境依赖 android.jar 的 org.json。
        val dataKey = "\"data\""
        var at = 0
        while (true) {
            val key = json.indexOf(dataKey, at)
            if (key < 0) break
            val colon = json.indexOf(':', key + dataKey.length)
            if (colon < 0) break
            var p = colon + 1
            while (p < json.length && json[p].isWhitespace()) p++
            if (p < json.length && json[p] == '"') {
                val (value, next) = readString(json, p)
                // data 里是 "v" 或 "a" "b" 这种 DNS TXT 引号串，去掉引号拼起来。
                result.add(unquoteTxt(value))
                at = next
            } else {
                at = colon + 1
            }
        }
        return result
    }

    /** DNS TXT 的 data 可能是 "\"abc\"" 或 "\"ab\" \"cd\""，取引号内的片段拼接。 */
    private fun unquoteTxt(data: String): String {
        val pieces = mutableListOf<String>()
        var i = 0
        while (i < data.length) {
            if (data[i] != '"') { i++; continue }
            val start = ++i
            while (i < data.length && data[i] != '"') i++
            if (i > start) pieces.add(data.substring(start, i))
            i++
        }
        return pieces.joinToString("")
    }

    /** 读 JSON 字符串，返回（解码后的值，结束位置后一位）。 */
    private fun readString(json: String, start: Int): Pair<String, Int> {
        val out = StringBuilder()
        var i = start + 1
        while (i < json.length) {
            val c = json[i++]
            if (c == '"') return out.toString() to i
            if (c == '\\' && i < json.length) {
                when (val e = json[i++]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '"', '\\', '/' -> out.append(e)
                    'u' -> {
                        if (i + 4 <= json.length) {
                            out.append(json.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: '?')
                            i += 4
                        }
                    }
                    else -> out.append(e)
                }
            } else {
                out.append(c)
            }
        }
        return out.toString() to i
    }
}

/** 用 HTTPS 查询 DoH，返回和 UdpTxtLookup 一样的 TxtResult 列表。多个端点依次试，任一成功即用。 */
class DohTxtLookup(
    private val http: PublicNameHttp,
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    private val maxBytes: Int = 64 * 1024
) : TxtLookup {
    override fun query(servers: List<String>, name: String): List<TxtResult> {
        // DoH 用公共递归解析器，servers 参数在这里忽略（权威列表直连不通才走这条）。
        val encoded = java.net.URLEncoder.encode(name, "UTF-8")
        var last: TxtResult = TxtResult.Unreachable
        for (endpoint in endpoints) {
            val url = endpoint + "?name=" + encoded + "&type=TXT"
            last = try {
                val response = http.send(HttpRequest("GET", url, mapOf("Accept" to "application/dns-json")))
                if (response.status !in 200..299) {
                    TxtResult.Unreachable
                } else {
                    val values = DohTxtAnswer.parse(response.text.take(maxBytes))
                    if (values.isEmpty()) TxtResult.NoAnswer else TxtResult.Answer(values)
                }
            } catch (_: Throwable) {
                TxtResult.Unreachable
            }
            // 查到值或拿到明确空答复就停；只有网络不可达才换下一个端点。
            if (last !is TxtResult.Unreachable) break
        }
        return listOf(last)
    }

    companion object {
        /**
         * DoH 递归解析器（走 443，绕开权威 DNS UDP 53 被拦的网络）。
         *
         * 国内必须把阿里/腾讯排在前面：实测国内网络下 dns.google 返回 502、
         * cloudflare-dns.com TLS 握手失败，两个端点全不通，导致 DNS-01 验证
         * 永远查不到 TXT（即便权威记录已正确生效）。阿里 /resolve 与腾讯
         * /dns-query 都返回同构的 RFC 8484 JSON（Status/Answer/data），
         * [DohTxtAnswer.parse] 直接兼容。google/cloudflare 留作境外网络兜底。
         */
        val DEFAULT_ENDPOINTS = listOf(
            "https://dns.alidns.com/resolve",
            "https://doh.pub/dns-query",
            "https://dns.google/resolve",
            "https://cloudflare-dns.com/dns-query"
        )
    }
}

/**
 * 级联查询：先直连权威 DNS（UDP 53），权威没查到「非空 TXT」时再用 DoH 兜底。
 * 关键：权威返回空 TXT（values=[""]，列表非空但内容是空串）也必须有条件触发兜底 ——
 * 某些网络下权威只回一个空值，真正的 TXT 要走递归解析器才查得到。
 * DoH 的结果追加在权威结果后面，[TxtPropagation] 只要任意一台查到期望值就通过。
 */
class CascadingTxtLookup(
    private val authoritative: TxtLookup,
    private val fallback: TxtLookup
) : TxtLookup {
    override fun query(servers: List<String>, name: String): List<TxtResult> {
        val primary = authoritative.query(servers, name)
        // 只认「有实际内容的 TXT」；空串不算，否则空 TXT 会挡住 DoH 兜底。
        val hasRealValue = primary.any { r ->
            r is TxtResult.Answer && r.values.any { it.isNotBlank() }
        }
        return if (hasRealValue) primary else primary + fallback.query(servers, name)
    }
}

/**
 * 每 5 秒向服务商权威服务器查询 TXT，确认生效后再等 5 秒。
 *
 * 超时判定在查询之前，避免单轮 UDP/DoH 查询叠加超出总时限；
 * 每轮回报进度并检查取消，点终止后无需等当前网络查询结束。
 */
class TxtPropagation(
    private val lookup: TxtLookup,
    private val pause: (Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** 每轮进度文案（推给界面状态行），默认空实现兼容测试。 */
    private val onProgress: (String) -> Unit = {},
    /** 取消检查：返回 true 立刻抛 [PublicNameError.CANCELLED]。 */
    private val abort: () -> Boolean = { false }
) {
    fun await(servers: List<String>, name: String, value: String) {
        val start = clock()
        var answered = false
        var lastSeen = ""
        var unreachable = 0
        var total = 0
        var round = 0
        while (true) {
            if (abort()) throw canceled()
            val elapsed = clock() - start
            // 查询前判定上限：最多多花一轮查询的时间，不会再累计到 171 秒。
            if (elapsed >= LIMIT_MS) throw notUpdated(lastSeen, value, unreachable, total)
            round++
            val reached = if (total == 0) "查询中" else (total - unreachable).toString() + "/" + total + " 台有答复"
            onProgress("⑤ 正在等待 DNS 生效…（第 " + round + " 轮 / " + (elapsed / 1000) +
                    " 秒 / " + reached + "）")
            val results = lookup.query(servers, name)
            if (abort()) throw canceled()
            total = results.size
            unreachable = results.count { it == TxtResult.Unreachable }
            if (!answered && results.all { it == TxtResult.Unreachable }) {
                pause(FIXED_WAIT_MS)
                if (abort()) throw canceled()
                return
            }
            val answers = results.filterIsInstance<TxtResult.Answer>()
                .filter { !it.truncated || value in it.values }
            if (answers.isNotEmpty()) answered = true
            // 记录查到的值，失败时能看到「权威 DNS 查不到/查到的是别的值」。
            lastSeen = answers.flatMap { it.values }.distinct().take(3).joinToString(",")
            if (answers.isNotEmpty() && answers.all { value in it.values }) {
                pause(SETTLE_MS)
                if (abort()) throw canceled()
                return
            }
            if (!answered && clock() - start >= FIXED_WAIT_MS) return
            pause(INTERVAL_MS)
        }
    }

    private fun canceled() = PublicNameFailure(PublicNameError.CANCELLED)

    private fun notUpdated(
        lastSeen: String, value: String, unreachable: Int, total: Int
    ): PublicNameFailure {
        val seen = if (lastSeen.isEmpty()) "查不到 TXT" else "查到：[" + lastSeen + "]"
        return PublicNameFailure(
            PublicNameError.DNS_NOT_UPDATED,
            detail = seen + "，期望：[" + value + "]，" + unreachable + "/" +
                    maxOf(total, 1) + " 台 DNS 不可达"
        )
    }

    companion object {
        const val INTERVAL_MS = 5_000L
        /** 75 秒：DNS-01 通常几十秒内生效，且进度可见、可随时终止。 */
        const val LIMIT_MS = 75_000L
        const val SETTLE_MS = 5_000L
        const val FIXED_WAIT_MS = 30_000L
    }
}
