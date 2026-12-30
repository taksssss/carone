package com.taksssss.carone

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** RFC 8555 problem document；[type] 已去掉 `urn:ietf:params:acme:error:` 前缀。 */
internal class AcmeProblem(
    val type: String, val detail: String?, val status: Int,
    val retryAfterMillis: Long?, val scope: AcmeLimitScope = AcmeLimitScope.NAME
) : Exception(type)

internal class AcmeResource(val url: String?, val json: JSONObject, val retryAfterMillis: Long?)

/** 最小 RFC 8555 客户端：ES256 JWS、nonce、POST-as-GET；[key] 只有未认证 GET 时可为空。 */
internal class AcmeClient(
    private val http: PublicNameHttp,
    private val directoryUrl: String,
    private val key: KeyPair?,
    var accountUrl: String?,
    private val clock: () -> Long
) {
    private var directory: JSONObject? = null
    private var nonce: String? = null

    fun directory(): JSONObject = directory ?: json(get(directoryUrl)).also { directory = it }

    private fun resource(name: String): String = directory().optString(name).takeIf { it.isNotEmpty() }
        ?: throw AcmeProblem("malformed", "directory has no $name", 0, null)

    val renewalInfo: String? get() = directory().optString("renewalInfo").takeIf { it.isNotEmpty() }

    /** newAccount 只带协议同意，不提交联系邮箱。 */
    fun register(): String {
        val response = post(
            resource("newAccount"),
            JSONObject().put("termsOfServiceAgreed", true).toString(),
            jwk = true
        )
        return response.header("Location")?.also { accountUrl = it }
            ?: throw AcmeProblem("malformed", "no account URL", response.status, null)
    }

    fun newOrder(name: String, replaces: String?): AcmeResource {
        val identifiers = JSONArray().put(JSONObject().put("type", "dns").put("value", name))
        val payload = JSONObject().put("identifiers", identifiers)
        replaces?.let { payload.put("replaces", it) }
        val response = post(resource("newOrder"), payload.toString())
        return AcmeResource(
            response.header("Location")
                ?: throw AcmeProblem("malformed", "no order URL", response.status, null),
            json(response), retryAfterMillis(response.header("Retry-After"), clock())
        )
    }

    fun fetch(url: String): AcmeResource = post(url, null).let {
        AcmeResource(url, json(it), retryAfterMillis(it.header("Retry-After"), clock()))
    }

    fun respond(challenge: String): JSONObject = json(post(challenge, "{}"))

    fun finalize(url: String, csr: ByteArray): JSONObject =
        json(post(url, JSONObject().put("csr", AcmeCrypto.base64Url(csr)).toString()))

    fun download(url: String): String = post(url, null, accept = "application/pem-certificate-chain").text

    /** RFC 9773 renewal information；目录不支持时返回 null。 */
    fun renewalWindow(certId: String): RenewalWindow? {
        val base = renewalInfo ?: return null
        val response = get(base.trimEnd('/') + "/" + certId)
        return try {
            val window = json(response).getJSONObject("suggestedWindow")
            RenewalWindow(
                time(window.getString("start")), time(window.getString("end")),
                retryAfterMillis(response.header("Retry-After"), clock())
            )
        } catch (_: JSONException) {
            throw AcmeProblem("malformed", "renewal information", response.status, null)
        } catch (_: java.time.DateTimeException) {
            throw AcmeProblem("malformed", "renewal information", response.status, null)
        }
    }

    private fun time(text: String): Long = java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli()

    private fun get(url: String): HttpResponse {
        val response = send(HttpRequest("GET", url))
        if (response.status !in 200..299) throw problem(response)
        return response
    }

    private fun newNonce(): String {
        val response = send(HttpRequest("HEAD", resource("newNonce")))
        if (response.status !in 200..299) throw problem(response)
        return response.header("Replay-Nonce")
            ?: throw AcmeProblem("badNonce", "no nonce", response.status, null)
    }

    /** payload 为空即 POST-as-GET；badNonce 拒绝时用响应里的 nonce 重试一次。 */
    private fun post(url: String, payload: String?, jwk: Boolean = false, accept: String? = null): HttpResponse {
        val pair = checkNotNull(key) { "Signing key required" }
        var attempt = 0
        while (true) {
            val protected = JSONObject()
                .put("alg", "ES256")
                .put("nonce", nonce ?: newNonce())
                .put("url", url)
            nonce = null
            if (jwk) {
                protected.put("jwk", JSONObject(AcmeCrypto.jwk(pair.public as ECPublicKey)))
            } else {
                protected.put("kid", checkNotNull(accountUrl) { "Account required" })
            }
            val header = AcmeCrypto.base64Url(protected.toString())
            val body = payload?.let(AcmeCrypto::base64Url).orEmpty()
            val signature = AcmeCrypto.base64Url(
                AcmeCrypto.es256(pair.private, "$header.$body".toByteArray(Charsets.US_ASCII))
            )
            val jws = JSONObject()
                .put("protected", header)
                .put("payload", body)
                .put("signature", signature)
            val headers = mapOf("Content-Type" to "application/jose+json") +
                    (accept?.let { mapOf("Accept" to it) } ?: emptyMap())
            val response = send(HttpRequest("POST", url, headers, jws.toString().toByteArray(Charsets.UTF_8)))
            response.header("Replay-Nonce")?.let { nonce = it }
            if (response.status in 200..299) return response
            val problem = problem(response)
            if (problem.type != "badNonce" || attempt++ > 0) throw problem
        }
    }

    private fun send(request: HttpRequest): HttpResponse = try {
        http.send(request)
    } catch (t: IOException) {
        throw PublicNameFailure(PublicNameError.PROVIDER_UNREACHABLE, detail = networkDetail(t))
    }

    private fun json(response: HttpResponse): JSONObject = try {
        JSONObject(response.text)
    } catch (_: JSONException) {
        throw AcmeProblem("malformed", "unreadable response", response.status, null)
    }

    private fun problem(response: HttpResponse): AcmeProblem {
        val json = runCatching { JSONObject(response.text) }.getOrNull()
        val type = json?.optString("type").orEmpty().removePrefix(ERROR_PREFIX)
            .ifEmpty { if (response.status == 429) "rateLimited" else "http-${response.status}" }
        return AcmeProblem(
            type,
            json?.let { body ->
                val children = body.optJSONArray("subproblems")
                (listOf(body.optString("detail")) + (0 until (children?.length() ?: 0)).map {
                    children!!.optJSONObject(it)?.optString("detail").orEmpty()
                }).filter { it.isNotEmpty() }.joinToString("; ").takeIf { it.isNotEmpty() }
            },
            response.status,
            retryAfterMillis(response.header("Retry-After"), clock()),
            limitScope(json)
        )
    }

    companion object {
        internal fun limitScope(problem: JSONObject?): AcmeLimitScope {
            val text = problem?.optString("detail").orEmpty().lowercase(java.util.Locale.ROOT)
            if (listOf("registration", "new accounts", "ip address", "per ip").any { it in text }) {
                return AcmeLimitScope.ENVIRONMENT
            }
            val identifier = problem?.optJSONObject("identifier")?.optString("type") == "dns" ||
                    listOf("identifier", "domain", "certificates", "authorizations").any { it in text }
            if (!identifier && ("account" in text || "new orders" in text)) return AcmeLimitScope.ACCOUNT
            val children = problem?.optJSONArray("subproblems") ?: return AcmeLimitScope.NAME
            return (0 until children.length()).map { limitScope(children.optJSONObject(it)) }
                .maxByOrNull { it.ordinal } ?: AcmeLimitScope.NAME
        }

        const val ERROR_PREFIX = "urn:ietf:params:acme:error:"
    }
}

class IssuedCertificate(val chain: List<X509Certificate>, val key: PrivateKey)
data class RenewalWindow(val start: Long, val end: Long, val retryAfterMillis: Long?)

/** 证书申请接口，便于测试时替换成假 CA。 */
interface CertificateIssuer {
    /** [beforeOrder] 在每次 newOrder 前调用，用于本地下单限额计数。 */
    fun issue(
        config: PublicNameConfig, provider: DnsProvider, replaces: String?,
        pause: (Long) -> Unit, beforeOrder: () -> Unit
    ): IssuedCertificate

    fun renewalWindow(config: PublicNameConfig, certId: String): RenewalWindow?
}

/** 一次 DNS-01 订单：写 TXT、等权威服务器生效、验证、清理 TXT。 */
class AcmeIssuer(
    private val http: PublicNameHttp,
    private val txt: TxtLookup,
    private val accountUrlOf: (String) -> String?,
    private val saveAccountUrl: (String, String?) -> Unit,
    private val accountKey: () -> KeyPair?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val directoryOf: (AcmeEnvironment) -> String = { it.directory },
    /** 阶段进度：把「卡在哪一步」推给界面/日志，参数是带圈号的中文短句。 */
    private val onStage: (String) -> Unit = {},
    /** 第五步每轮 DNS 查询的细粒度进度；默认空实现兼容测试。 */
    private val onProgress: (String) -> Unit = {},
    /** 取消检查：各等待循环每轮检查，true 时抛 CANCELLED 立即退出。 */
    private val abort: () -> Boolean = { false }
) : CertificateIssuer {

    override fun issue(
        config: PublicNameConfig, provider: DnsProvider, replaces: String?,
        pause: (Long) -> Unit, beforeOrder: () -> Unit
    ): IssuedCertificate = mapped {
        onStage("② 正在连接证书机构…")
        val directory = directoryOf(config.acme)
        val account = checkNotNull(accountKey()) { "Configuration removed" }
        val client = AcmeClient(http, directory, account, accountUrlOf(directory), clock)

        fun register() { saveAccountUrl(directory, client.register()) }
        fun newOrder(replacing: String?): AcmeResource {
            beforeOrder()
            onStage("③ 正在提交证书订单…")
            return client.newOrder(config.name, replacing)
        }

        if (client.accountUrl == null) register()
        val order = try {
            try {
                newOrder(replaces?.takeIf { client.renewalInfo != null })
            } catch (problem: AcmeProblem) {
                if (problem.type != "alreadyReplaced" || replaces == null) throw problem
                newOrder(null)
            }
        } catch (problem: AcmeProblem) {
            if (problem.type != "accountDoesNotExist") throw problem
            register()
            newOrder(null)
        }

        val orderUrl = checkNotNull(order.url)
        val authorizations = order.json.optJSONArray("authorizations") ?: throw rejected("no authorizations")
        for (index in 0 until authorizations.length()) {
            authorize(client, authorizations.getString(index), config, provider, pause, account)
        }
        onStage("⑦ 正在等待验证结果…")
        var state = poll(client, orderUrl, pause) { it.optString("status") != "pending" }
        if (state.optString("status") == "ready") {
            val certificateKey = KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            onStage("⑧ 正在提交 CSR 并签发…")
            state = client.finalize(state.getString("finalize"), AcmeCrypto.csr(config.name, certificateKey))
            if (state.optString("status") in setOf("ready", "processing")) {
                state = poll(client, orderUrl, pause) { it.optString("status") !in setOf("ready", "processing") }
            }
            if (state.optString("status") != "valid") {
                throw rejected(state.optJSONObject("error")?.optString("detail")?.takeIf { it.isNotEmpty() }
                    ?: "order ${state.optString("status")}")
            }
            onStage("⑨ 正在下载证书…")
            val chain = AcmeCrypto.parseChain(client.download(state.getString("certificate")))
            val leaf = chain.firstOrNull() ?: throw rejected("empty certificate chain")
            if ((leaf.publicKey as? ECPublicKey)?.w != (certificateKey.public as ECPublicKey).w ||
                !AcmeCrypto.covers(leaf, config.name)
            ) {
                throw rejected("certificate does not match the request")
            }
            leaf.checkValidity()
            return@mapped IssuedCertificate(chain, certificateKey.private)
        }
        throw rejected("order ${state.optString("status")}")
    }

    private fun authorize(
        client: AcmeClient, url: String, config: PublicNameConfig,
        provider: DnsProvider, pause: (Long) -> Unit, account: KeyPair
    ) {
        val authorization = client.fetch(url).json
        when (authorization.optString("status")) {
            "valid" -> return
            "pending" -> Unit
            else -> throw rejected("authorization ${authorization.optString("status")}")
        }
        val challenges = authorization.optJSONArray("challenges") ?: throw rejected("no challenges")
        val challenge = (0 until challenges.length()).map { challenges.getJSONObject(it) }
            .firstOrNull { it.optString("type") == "dns-01" }
            ?: throw rejected("no dns-01 challenge")
        val value = AcmeCrypto.dnsValue(
            AcmeCrypto.keyAuthorization(challenge.getString("token"), account.public as ECPublicKey)
        )
        onStage("④ 正在写入 DNS 验证记录…")
        val record = provider.setChallenge(value)
        try {
            onStage("⑤ 正在等待 DNS 记录生效…")
            TxtPropagation({ servers, name -> txt.query(servers, name) }, pause, clock, onProgress, abort)
                .await(provider.nameServers, "_acme-challenge.${config.name}", value)
            onStage("⑥ 正在提交域名验证…")
            client.respond(challenge.getString("url"))
            val done = poll(client, url, pause) { it.optString("status") != "pending" }
            if (done.optString("status") != "valid") {
                val failed = done.optJSONArray("challenges")?.let { all ->
                    (0 until all.length()).map { all.getJSONObject(it) }
                }?.firstOrNull { it.optString("type") == "dns-01" }?.optJSONObject("error")
                throw rejected(
                    failed?.optString("detail")?.takeIf { it.isNotEmpty() }
                        ?: "authorization ${done.optString("status")}"
                )
            }
        } finally {
            try {
                provider.clearChallenge(record)
            } catch (failure: PublicNameFailure) {
                AppLog.w("HTTPS", "TXT record not cleared: " + failure.error.key)
            } catch (t: Throwable) {
                AppLog.w("HTTPS", "TXT record not cleared: " + t.javaClass.simpleName)
            }
        }
    }

    /** 遵守 Retry-After（默认 3 秒），最多 120 秒。 */
    private fun poll(
        client: AcmeClient, url: String, pause: (Long) -> Unit, done: (JSONObject) -> Boolean
    ): JSONObject {
        val start = clock()
        while (true) {
            if (abort()) throw PublicNameFailure(PublicNameError.CANCELLED)
            val resource = client.fetch(url)
            if (done(resource.json)) return resource.json
            if (resource.json.optString("status") == "invalid") return resource.json
            val wait = (resource.retryAfterMillis ?: 3_000).coerceIn(1_000, POLL_LIMIT_MS)
            if (clock() - start + wait > POLL_LIMIT_MS) throw rejected("no answer in time")
            pause(wait)
        }
    }

    override fun renewalWindow(config: PublicNameConfig, certId: String): RenewalWindow? = mapped {
        AcmeClient(http, directoryOf(config.acme), null, null, clock).renewalWindow(certId)
    }

    private inline fun <T> mapped(block: () -> T): T = try {
        block()
    } catch (problem: AcmeProblem) {
        throw when {
            problem.type == "rateLimited" || problem.status == 429 ->
                PublicNameFailure(
                    PublicNameError.ACME_RATE_LIMITED, problem.retryAfterMillis,
                    printable(problem.detail ?: problem.type), problem.scope
                )
            else -> rejected(problem.detail ?: problem.type)
        }
    } catch (_: JSONException) {
        throw rejected("unreadable response")
    } catch (_: java.security.cert.CertificateException) {
        throw rejected("certificate not usable")
    }

    companion object {
        private const val POLL_LIMIT_MS = 120_000L
        internal fun rejected(detail: String) = PublicNameFailure(
            PublicNameError.ACME_REJECTED, detail = printable(detail)
        )
        private fun printable(detail: String) = detail.map {
            if (it.isISOControl()) ' ' else it
        }.joinToString("").trim().take(200)
    }
}
