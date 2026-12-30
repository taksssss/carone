package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** 面向用户的错误码（只传 key，不带 URL/服务商返回体，避免 Token 泄露到日志）。 */
enum class PublicNameError(val key: String) {
    TOKEN_REJECTED("token-rejected"),
    NAME_NOT_FOUND("name-not-found"),
    PROVIDER_RATE_LIMITED("provider-rate-limited"),
    PROVIDER_UNREACHABLE("provider-unreachable"),
    DNS_NOT_UPDATED("dns-not-updated"),
    /** 用户点「终止申请」主动中断；不算失败，状态行单独显示。 */
    CANCELLED("cancelled"),
    ACME_REJECTED("acme-rejected"),
    ACME_RATE_LIMITED("acme-rate-limited"),
    NO_ADDRESS("no-address"),
}

enum class AcmeLimitScope { NAME, ACCOUNT, ENVIRONMENT }

class PublicNameFailure(
    val error: PublicNameError,
    val retryAfterMillis: Long? = null,
    val detail: String? = null,
    val scope: AcmeLimitScope = AcmeLimitScope.NAME
) : Exception(error.key)

/** URL 可能带 Token，所以 toString 不打印它。 */
class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null
) {
    override fun toString(): String = "$method request"
}

class HttpResponse(status: Int, headers: Map<String?, List<String>>, val body: ByteArray) {
    private val lower = headers.filterKeys { it != null }.mapKeys { it.key!!.lowercase(Locale.ROOT) }
    val status: Int = status
    fun header(name: String): String? = lower[name.lowercase(Locale.ROOT)]?.firstOrNull()
    val text: String get() = String(body, Charsets.UTF_8)
    override fun toString(): String = "HTTP $status"
}

fun interface PublicNameHttp {
    @Throws(IOException::class)
    fun send(request: HttpRequest): HttpResponse
}

/** 平台信任的 HTTPS、15 秒超时、响应体上限 64 KiB、不跟随跳转（防 Token 转交别的主机）。 */
class UrlConnectionHttp(private val userAgent: String, private val httpsOnly: Boolean = true) : PublicNameHttp {
    override fun send(request: HttpRequest): HttpResponse {
        val url = URL(request.url)
        if (httpsOnly && url.protocol != "https") throw IOException("HTTPS required")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = request.method
            connection.setRequestProperty("User-Agent", userAgent)
            request.headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            request.body?.let { body ->
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val bytes = stream?.use { readBounded(it, MAX_BODY_BYTES) } ?: ByteArray(0)
            return HttpResponse(status, connection.headerFields, bytes)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val TIMEOUT_MS = 15_000
        const val MAX_BODY_BYTES = 64 * 1024
        fun userAgent(version: String) = "CarOne/$version (Android)"
        fun readBounded(input: InputStream, limit: Int): ByteArray {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) return buffer.toByteArray()
                if (buffer.size() + count > limit) throw IOException("Response too large")
                buffer.write(chunk, 0, count)
            }
        }
    }
}

/** URL 查询串：Token 会被转义，但整串仍只在发往目标主机时出现。 */
internal fun query(vararg parameters: Pair<String, String>): String =
    parameters.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }

/** Retry-After：数字秒或 HTTP 日期；读不出来返回 null。 */
internal fun retryAfterMillis(value: String?, now: Long): Long? {
    val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    text.toLongOrNull()?.let { return if (it < 0) null else it.coerceAtMost(MAX_RETRY_AFTER_S) * 1000 }
    // HTTP 日期（RFC 1123）在这里用简单解析；ACME/服务商实际返回的多为数字秒。
    return runCatching {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("GMT")
        }
        fmt.parse(text)?.time?.minus(now)
    }.getOrNull()?.coerceIn(0, MAX_RETRY_AFTER_S * 1000)
}

private const val MAX_RETRY_AFTER_S = 30L * 86_400
