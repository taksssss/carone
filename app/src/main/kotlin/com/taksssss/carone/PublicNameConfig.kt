package com.taksssss.carone

import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * 可信 HTTPS 的设置模型（移植自 OpenXPlay-Relay 的 public-name，AGPL-3.0）。
 * 免费域名通过 DuckDNS / dynv6 登记私有地址，再用 ACME DNS-01 向 Let's Encrypt 申请证书。
 *
 * 这里只放纯逻辑（可被 SelfTest 直接测）：配置、域名/Token 校验、配置文件解析。
 * 网络、ACME、存储、界面在别的类里。
 */

/** 支持的动态域名服务商；[key] 是配置文件里的值。 */
enum class DnsProviderId(
    val key: String, val label: String,
    /** 免费域名后缀：切换服务商时域名跟着换。 */
    val suffix: String,
    /** 官网，界面上给跳转按钮。 */
    val site: String
) {
    DUCKDNS("duckdns", "DuckDNS", ".duckdns.org", "https://www.duckdns.org/"),
    DYNV6("dynv6", "dynv6", ".dynv6.net", "https://dynv6.com/");

    companion object {
        fun of(key: String): DnsProviderId? = entries.firstOrNull { it.key == key }
    }
}

/** ACME 环境：生产或 Let's Encrypt 的 staging（证书不受信任，仅测试用）。 */
enum class AcmeEnvironment(val key: String, val directory: String) {
    PRODUCTION("production", "https://acme-v02.api.letsencrypt.org/directory"),
    STAGING("staging", "https://acme-staging-v02.api.letsencrypt.org/directory");

    companion object {
        fun of(key: String): AcmeEnvironment? = entries.firstOrNull { it.key == key }
    }
}

/** 一份配置；Token 永远不出现在 [toString] 里，防日志泄露。 */
data class PublicNameConfig(
    val enabled: Boolean,
    val provider: DnsProviderId?,
    val name: String,
    val token: String,
    val agreeTerms: Boolean,
    val acme: AcmeEnvironment = AcmeEnvironment.PRODUCTION
) {
    /** 登记地址 + 申请证书所需的字段是否齐全（含协议同意）。 */
    val complete: Boolean
        get() = provider != null && PublicNameRules.nameValid(provider, name)
                && PublicNameRules.tokenValid(provider, token) && agreeTerms

    override fun toString(): String = "PublicNameConfig(enabled=$enabled, provider=${provider?.key}, " +
            "name=$name, token=${if (token.isEmpty()) "none" else "set"}, " +
            "agreeTerms=$agreeTerms, acme=${acme.key})"
}

/**
 * 设置页状态行右侧的短文案：左侧「状态」两字 + 右箭头占掉宽度，长文案会把标题挤没，
 * 所以这里只留一眼能懂的关键词，完整原因点开状态行看 detail。纯逻辑便于自检。
 */
/** 登记域名地址失败时的重试策略（网络抖动/服务商临时故障）。 */
object DdnsRetryPolicy {
    /** 最多尝试次数（含第一次）。 */
    const val MAX_ATTEMPTS = 3
    /** 两次尝试之间的等待，毫秒。 */
    const val DELAY_MS = 1_500L

    /** 第 attempt 次（从 1 起）失败后是否还要再试。纯逻辑便于自检。 */
    fun shouldRetry(attempt: Int): Boolean = attempt < MAX_ATTEMPTS
}

/**
 * 切换服务商时把域名按新后缀迁移（设计意图见 [DnsProviderId.suffix]）：
 * carone.dynv6.net 切到 DuckDNS → carone.duckdns.org。仅在目标槽位为空时用，
 * 不覆盖用户已经填好的目标域名。纯逻辑便于自检。
 */
object PublicNameDomainMigration {
    fun convert(domain: String, from: DnsProviderId, to: DnsProviderId): String {
        val d = domain.trim().lowercase(java.util.Locale.ROOT)
        if (d.isEmpty() || from == to) return ""
        val base = d.removeSuffix(from.suffix)
        if (base == d) return ""          // 域名不属于来源服务商，不乱猜
        return base + to.suffix
    }
}

object PublicNameStatusText {
    fun brief(message: String): String {
        val m = message.trim()
        if (m.isEmpty()) return "—"
        // 进行中原文带圈号短句 + 括号进度（第 N 轮/已等 X 秒），括号里的内容不进状态行。
        val paren = m.indexOf('（')
        val head = if (paren > 0) m.substring(0, paren).trim() else m
        return when {
            m.startsWith("DNS 未生效") -> "DNS 未生效"
            m.startsWith("已终止") -> "已终止"
            m.startsWith("未开启") || m.startsWith("未设置") || m.startsWith("待填写") -> "待配置"
            m.startsWith("失败：") -> "失败 · " + m.removePrefix("失败：").take(12)
            // ①…⑨ 阶段原文已经是短句（去掉括号进度即可），再截反而看不懂。
            head.firstOrNull() in '①'..'⑨' -> head
            head.length > 12 -> head.take(12) + "…"
            else -> head
        }
    }
}

/** 域名 / Token 的校验规则，两家服务商各有约束。 */
object PublicNameRules {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    const val DUCKDNS_SUFFIX = ".duckdns.org"

    fun normalizeName(raw: String): String = raw.lowercase(Locale.ROOT)

    /** LDH 标签、最长 253、不带尾点；DuckDNS 必须是 `<名字>.duckdns.org`。 */
    fun nameValid(provider: DnsProviderId?, name: String): Boolean {
        if (name.isEmpty() || name.length > 253 || name.endsWith('.')) return false
        val labels = name.split('.')
        if (labels.size < 2 || labels.any { !label.matches(it) }) return false
        return provider != DnsProviderId.DUCKDNS ||
                (labels.size == 3 && name.endsWith(DUCKDNS_SUFFIX))
    }

    /** 1–256 个可打印 ASCII 且不含空格；DuckDNS 的 Token 是 UUID。 */
    fun tokenValid(provider: DnsProviderId?, token: String): Boolean =
        token.length in 1..256 && token.all { it in '!'..'~' } &&
                (provider != DnsProviderId.DUCKDNS || uuid.matches(token))
}

/** 稳定的按字段错误码，和 OpenXPlay 的 Linux 中继/网站共用。 */
enum class ConfigProblem(val code: String) {
    MISSING("missing"), INVALID("invalid"), UNKNOWN_KEY("unknown-key"),
    BAD_VERSION("bad-version"), TOO_LARGE("too-large"), NOT_JSON("not-json")
}

data class ConfigError(val key: String, val problem: ConfigProblem) {
    companion object { const val FILE = "file" }
}

sealed class ConfigParse {
    data class Valid(val config: PublicNameConfig) : ConfigParse()
    data class Invalid(val errors: List<ConfigError>) : ConfigParse()
}

/** public-name.json 的解析与生成（导入文件与本地存储同一格式）。 */
object PublicNameFile {
    const val MAX_BYTES = 16 * 1024
    private const val VERSION = "version"
    private const val ENABLED = "enabled"
    private const val PROVIDER = "provider"
    private const val NAME = "name"
    private const val TOKEN = "token"
    private const val TERMS = "agreeLetsEncryptTerms"
    private const val ACME = "acme"
    private val keys = listOf(VERSION, ENABLED, PROVIDER, NAME, TOKEN, TERMS, ACME)

    /**
     * [partial]=true 接受本地存储里尚未填完的配置；导入文件必须完整（协议除外仍校验）。
     */
    fun parse(bytes: ByteArray, partial: Boolean = false): ConfigParse {
        if (bytes.size > MAX_BYTES) return invalid(ConfigError.FILE, ConfigProblem.TOO_LARGE)
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            return invalid(ConfigError.FILE, ConfigProblem.NOT_JSON)
        }
        val json = try {
            val tokener = JSONTokener(text)
            (tokener.nextValue() as? JSONObject)?.takeIf { tokener.nextClean() == '\u0000' }
        } catch (_: org.json.JSONException) {
            null
        } ?: return invalid(ConfigError.FILE, ConfigProblem.NOT_JSON)

        val errors = mutableListOf<ConfigError>()
        json.keys().asSequence().filter { it !in keys }.sorted().forEach {
            errors.add(ConfigError(it, ConfigProblem.UNKNOWN_KEY))
        }
        fun missing(key: String) = errors.add(ConfigError(key, ConfigProblem.MISSING))
        fun invalid(key: String) = errors.add(ConfigError(key, ConfigProblem.INVALID))

        when (val version = json.opt(VERSION)) {
            null -> missing(VERSION)
            !is Number -> errors.add(ConfigError(VERSION, ConfigProblem.BAD_VERSION))
            else -> if (version.toDouble() != 1.0) errors.add(ConfigError(VERSION, ConfigProblem.BAD_VERSION))
        }
        fun bool(key: String, default: Boolean): Boolean = when (val value = json.opt(key)) {
            null -> default
            is Boolean -> value
            else -> { invalid(key); default }
        }
        fun string(key: String): String? = when (val value = json.opt(key)) {
            null -> { if (!partial) missing(key); null }
            is String -> value
            else -> { invalid(key); null }
        }

        val enabled = bool(ENABLED, true)
        val provider = string(PROVIDER)?.let { key ->
            DnsProviderId.of(key).also { if (it == null && !(partial && key.isEmpty())) invalid(PROVIDER) }
        }
        val name = string(NAME)?.let(PublicNameRules::normalizeName)
        if (name != null && !(partial && name.isEmpty()) && !PublicNameRules.nameValid(provider, name)) invalid(NAME)
        val token = string(TOKEN)
        if (token != null && !(partial && token.isEmpty()) && !PublicNameRules.tokenValid(provider, token)) invalid(TOKEN)
        val terms = bool(TERMS, false)
        val acme = when (val value = json.opt(ACME)) {
            null -> AcmeEnvironment.PRODUCTION
            is String -> AcmeEnvironment.of(value) ?: run { invalid(ACME); AcmeEnvironment.PRODUCTION }
            else -> { invalid(ACME); AcmeEnvironment.PRODUCTION }
        }
        if (errors.isNotEmpty()) {
            return ConfigParse.Invalid(errors.sortedBy { keys.indexOf(it.key).let { i -> if (i < 0) keys.size else i } })
        }
        return ConfigParse.Valid(PublicNameConfig(enabled, provider, name.orEmpty(), token.orEmpty(), terms, acme))
    }

    /** 本地存储格式（含 Token），只写私有目录。 */
    fun encode(config: PublicNameConfig): ByteArray = JSONObject()
        .put(VERSION, 1).put(ENABLED, config.enabled).put(PROVIDER, config.provider?.key.orEmpty())
        .put(NAME, config.name).put(TOKEN, config.token).put(TERMS, config.agreeTerms)
        .put(ACME, config.acme.key).toString().toByteArray(Charsets.UTF_8)

    private fun invalid(key: String, problem: ConfigProblem) =
        ConfigParse.Invalid(listOf(ConfigError(key, problem)))
}
