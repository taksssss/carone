package com.taksssss.carone

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/** 一个域名服务商账号：维护域名的 A 记录和 `_acme-challenge` 的 TXT 记录。 */
interface DnsProvider {
    /** 权威 DNS 服务器，用于直接查询确认 TXT 已生效。 */
    val nameServers: List<String>
    fun updateAddress(ipv4: String)
    fun setChallenge(value: String): ChallengeRecord
    fun clearChallenge(record: ChallengeRecord)
}

/** 清理 TXT 记录所需的定位信息。 */
data class ChallengeRecord(val zone: String? = null, val id: String? = null)

/** 服务端地址（测试时可指向本地）。 */
data class ProviderEndpoints(
    val duckdns: String = "https://www.duckdns.org",
    val dynv6: String = "https://dynv6.com"
)

fun dnsProvider(
    config: PublicNameConfig,
    http: PublicNameHttp,
    endpoints: ProviderEndpoints = ProviderEndpoints(),
    clock: () -> Long = System::currentTimeMillis
): DnsProvider = when (checkNotNull(config.provider)) {
    DnsProviderId.DUCKDNS -> DuckDns(config.name, config.token, http, endpoints.duckdns, clock)
    DnsProviderId.DYNV6 -> Dynv6(config.name, config.token, http, endpoints.dynv6, clock)
}

private const val CHALLENGE_LABEL = "_acme-challenge"

/** 底层 IOException 的类名/消息放进 detail，日志和界面都能看到具体原因（不含 URL/Token）。 */
internal fun networkDetail(t: IOException): String =
    t.javaClass.simpleName + (t.message?.let { " " + it }?.take(120) ?: "")

/** 2xx 通过；401/403 Token 错、404 域名找不到、429 太频繁，其余不可达。 */
internal fun providerCall(http: PublicNameHttp, request: HttpRequest, clock: () -> Long): HttpResponse {
    val response = try {
        http.send(request)
    } catch (t: IOException) {
        throw PublicNameFailure(PublicNameError.PROVIDER_UNREACHABLE, detail = networkDetail(t))
    }
    return when (response.status) {
        in 200..299 -> response
        401, 403 -> throw PublicNameFailure(PublicNameError.TOKEN_REJECTED, detail = "HTTP ${response.status}")
        404 -> throw PublicNameFailure(PublicNameError.NAME_NOT_FOUND, detail = "HTTP ${response.status}")
        429 -> throw PublicNameFailure(
            PublicNameError.PROVIDER_RATE_LIMITED,
            retryAfterMillis(response.header("Retry-After"), clock()),
            detail = "HTTP ${response.status}"
        )
        else -> throw PublicNameFailure(PublicNameError.PROVIDER_UNREACHABLE, detail = "HTTP ${response.status}")
    }
}

private inline fun <T> parsed(block: () -> T): T = try {
    block()
} catch (_: JSONException) {
    throw PublicNameFailure(PublicNameError.PROVIDER_UNREACHABLE)
}

/** zone / record id 会拼进 URL 路径，只放行纯标识符。 */
private fun identifier(value: Any): String =
    value.toString().takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
        ?: throw PublicNameFailure(PublicNameError.PROVIDER_UNREACHABLE)

/** DuckDNS：一个 TXT 供所有子域共用，challenge 只能串行。 */
internal class DuckDns(
    name: String,
    private val token: String,
    private val http: PublicNameHttp,
    private val base: String,
    private val clock: () -> Long
) : DnsProvider {
    private val label = name.removeSuffix(PublicNameRules.DUCKDNS_SUFFIX)
    override val nameServers = (1..9).map { "ns$it.duckdns.org" }

    private fun update(vararg parameters: Pair<String, String>) {
        val response = providerCall(
            http,
            HttpRequest("GET", "$base/update?" + query("domains" to label, "token" to token, *parameters)),
            clock
        )
        val first = response.text.lineSequence().firstOrNull()?.trim().orEmpty()
        when (first) {
            "OK" -> Unit
            "KO" -> throw PublicNameFailure(PublicNameError.TOKEN_REJECTED, detail = "provider returned KO")
            // 服务商有时返回网关拦截页/维护页（200 但正文不是 OK/KO），把首行截短带出来便于定位。
            else -> throw PublicNameFailure(
                PublicNameError.PROVIDER_UNREACHABLE,
                detail = "HTTP ${response.status}, body: " + first.take(80)
            )
        }
    }

    override fun updateAddress(ipv4: String) = update("ip" to ipv4)

    override fun setChallenge(value: String): ChallengeRecord {
        update("txt" to value)
        return ChallengeRecord()
    }

    override fun clearChallenge(record: ChallengeRecord) = update("txt" to "", "clear" to "true")
}

/** dynv6：用 Bearer Token 调 v2 API 管理 zone 下的 TXT 记录。 */
internal class Dynv6(
    private val name: String,
    private val token: String,
    private val http: PublicNameHttp,
    private val base: String,
    private val clock: () -> Long
) : DnsProvider {
    private val bearer = mapOf("Authorization" to "Bearer $token")
    override val nameServers = listOf("ns1.dynv6.com", "ns2.dynv6.com", "ns3.dynv6.com")

    override fun updateAddress(ipv4: String) {
        providerCall(
            http,
            HttpRequest("GET", "$base/api/update?" + query("zone" to name, "token" to token, "ipv4" to ipv4)),
            clock
        )
    }

    override fun setChallenge(value: String): ChallengeRecord {
        val zone = providerCall(http, HttpRequest("GET", "$base/api/v2/zones/by-name/$name", bearer), clock)
            .let { parsed { identifier(JSONObject(it.text).get("id")) } }
        val records = providerCall(http, HttpRequest("GET", "$base/api/v2/zones/$zone/records", bearer), clock)
            .let { parsed { JSONArray(it.text) } }
        // 中断遗留的旧 TXT 会和新的并存，先删掉。
        for (index in 0 until records.length()) {
            val record = records.optJSONObject(index) ?: continue
            if (record.optString("type") == "TXT" && record.optString("name") == CHALLENGE_LABEL) {
                providerCall(
                    http,
                    HttpRequest("DELETE", "$base/api/v2/zones/$zone/records/${identifier(record.get("id"))}", bearer),
                    clock
                )
            }
        }
        val body = JSONObject().put("type", "TXT").put("name", CHALLENGE_LABEL).put("data", value)
        val created = providerCall(
            http,
            HttpRequest(
                "POST", "$base/api/v2/zones/$zone/records",
                bearer + ("Content-Type" to "application/json"), body.toString().toByteArray()
            ),
            clock
        )
        return ChallengeRecord(zone, parsed { identifier(JSONObject(created.text).get("id")) })
    }

    override fun clearChallenge(record: ChallengeRecord) {
        val zone = record.zone ?: return
        val id = record.id ?: return
        providerCall(http, HttpRequest("DELETE", "$base/api/v2/zones/$zone/records/$id", bearer), clock)
    }
}
