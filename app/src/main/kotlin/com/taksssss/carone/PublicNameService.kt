package com.taksssss.carone
import java.security.cert.X509Certificate

/** 可信 HTTPS 的运行时状态（给界面显示）。 */
data class PublicNameStatus(
    val state: String,        // off / updating / acquiring / ready / error
    val message: String,      // 一行短文案，界面状态行直接显示
    val domain: String = "",
    val validUntil: Long = 0L,
    val nextAttempt: Long = 0L,
    /** 点状态行看到的完整诊断：阶段、错误码、异常类名/状态码、域名。 */
    val detail: String = ""
)

/**
 * 免费域名的后台任务：登记地址 + ACME DNS-01 申请/续期。
 *
 * 单线程顺序执行；所有网络调用在调用线程之外（由调用方起后台线程），
 * 通过 [onStatus] 把状态推给界面。
 */
internal class PublicNameService(
    private val store: PublicNameStore,
    private val http: PublicNameHttp,
    private val txt: TxtLookup,
    private val onStatus: (PublicNameStatus) -> Unit,
    private val userAgent: String = "CarOne/1.1 (Android)",
    /** 登记到 DDNS 的 IP 覆盖：返回非空就用它（跟随 Tesla 兼容地址），否则自动选局域网地址。 */
    private val addressOverride: () -> String? = { null },
    /** 车机可见的地址候选；默认只按接口名判断（无 Android 上下文时用）。 */
    private val addressSource: () -> List<LanAddresses.Entry> = { LanAddresses.discover(null) },
    /** 配置变更打断旧申请后，用它安排新一轮（由调用方起线程；默认空实现便于测试）。 */
    private val scheduleRefresh: () -> Unit = {}
) {
    @Volatile
    private var busy = false

    /** 用户点了「终止申请」：所有等待循环每轮检查它，尽快退出而不是干等超时。 */
    @Volatile
    private var canceled = false

    /**
     * 切域名/Token 时旧申请还在跑：先取消旧的，并记下「结束后要重跑」。
     * 否则 refresh 会被 busy 直接丢弃，界面看着就是「切换域名没反应」。
     */
    @Volatile
    private var pendingRefresh = false

    /** 最近一次推进到的阶段，失败时带上它就能看出卡在哪一步。 */
    private var lastStage = ""

    /** 本轮申请/刷新的完整过程（带时间戳），点状态行可看。 */
    private val timeline = StringBuilder()

    /** HH:mm:ss，和日志里的时间格式一致。 */
    private fun stamp(): String {
        val now = java.util.Calendar.getInstance()
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d",
            now.get(java.util.Calendar.HOUR_OF_DAY),
            now.get(java.util.Calendar.MINUTE),
            now.get(java.util.Calendar.SECOND))
    }

    private fun report(
        state: String, message: String, domain: String = "", until: Long = 0L, detail: String = ""
    ) {
        onStatus(PublicNameStatus(state, message, domain, until, detail = detail))
    }

    /** 记一笔带时间的进度到过程时间线。 */
    private fun note(text: String) {
        timeline.append(stamp()).append(' ').append(text).append('\n')
    }

    /** 推进一步：写日志、记时间线、推界面状态。 */
    private fun stage(state: String, text: String, domain: String) {
        lastStage = text
        note(text)
        AppLog.i("HTTPS", text)
        report(state, text, domain, detail = currentDetail(domain))
    }

    /** 第五步每一轮 DNS 查询后的细粒度进度：只刷状态行正文，不重复记时间线/日志。 */
    private fun progress(text: String, domain: String) {
        lastStage = text
        report("acquiring", text, domain, detail = currentDetail(domain) + "当前：" + text + '\n')
    }

    private fun currentDetail(domain: String): String = buildString {
        append("域名：").append(domain.ifEmpty { "（未设置）" }).append('\n')
        append("── 申请过程 ──\n").append(timeline)
    }

    /** 可取消的等待：拆成 200ms 小段，点终止后最多 200ms 就响应。 */
    private fun pauseChecked(ms: Long) {
        var left = ms
        while (left > 0) {
            if (canceled) throw PublicNameFailure(PublicNameError.CANCELLED)
            val slice = minOf(left, 200L)
            Thread.sleep(slice)
            left -= slice
        }
    }

    /**
     * 登记域名地址：网络抖动/服务商临时故障时重试，最多 [DdnsRetryPolicy.MAX_ATTEMPTS] 次。
     * 每次失败记进时间线（用户点状态行能看到），重试间隔可取消。
     */
    private fun updateAddressWithRetry(provider: DnsProvider, address: String, domain: String) {
        var last: Throwable? = null
        for (attempt in 1..DdnsRetryPolicy.MAX_ATTEMPTS) {
            if (canceled) throw PublicNameFailure(PublicNameError.CANCELLED)
            try {
                provider.updateAddress(address)
                return
            } catch (failure: Throwable) {
                last = failure
                if (attempt < DdnsRetryPolicy.MAX_ATTEMPTS) {
                    note("登记失败（第 $attempt 次），${DdnsRetryPolicy.DELAY_MS / 1000} 秒后重试")
                    AppLog.w("HTTPS", "Register address attempt $attempt/$DdnsRetryPolicy.MAX_ATTEMPTS failed: " +
                        (failure.message ?: failure.javaClass.simpleName))
                    progress("① 正在登记域名地址…（第 $attempt 次失败，重试中）", domain)
                    pauseChecked(DdnsRetryPolicy.DELAY_MS)
                }
            }
        }
        throw last ?: PublicNameFailure(PublicNameError.PROVIDER_UNREACHABLE)
    }


    /**
     * 用户主动终止：置标志让正在跑的申请在下一个检查点抛 CANCELLED。
     * 不直接清 busy —— 由申请线程在 finally 里复位，避免新申请和旧申请并行写证书。
     */
    fun cancel() {
        if (!busy) return
        canceled = true
        AppLog.i("HTTPS", "证书申请收到终止请求")
        report("off", "已终止申请", store.config()?.name.orEmpty(),
            detail = "用户主动终止，已有证书不受影响。\n" + currentDetail(store.config()?.name.orEmpty()))
    }

    /**
     * 配置变更（切域名/Token/服务商）要重跑：若旧申请在途就取消它并标记待重跑，
     * 结束后由 [pendingRefresh] 触发新一轮；空闲时返回 true，由调用方起线程执行。
     */
    fun requestRefreshAfterConfigChange(): Boolean {
        if (busy) {
            canceled = true
            pendingRefresh = true
            AppLog.i("HTTPS", "配置已变更，取消在途申请并将用新配置重试")
            return false
        }
        return true
    }

    /** 车机网络里的 IPv4 候选（热点优先，排除 VPN/P2P/移动网络）。 */
    private fun localAddresses(): List<AddressCandidate> =
        PublicNamePolicy.carCandidates(addressSource())

    /** 同步执行一次「登记地址 + 确保证书」。可在任意后台线程调用。 */
    fun refresh(force: Boolean = false) {
        if (busy) return
        val config = store.config()
        if (config == null || !config.enabled || !config.complete) {
            report("off", "未开启或设置不完整")
            return
        }
        busy = true
        canceled = false
        lastStage = ""
        timeline.setLength(0)
        try {
            stage("updating", "① 正在登记域名地址…", config.name)
            // IP 来源：用户选「跟随 Tesla 兼容地址」时用它登记，否则自动选局域网地址。
            val address = addressOverride() ?: PublicNamePolicy.chooseAddress(localAddresses())
            if (address == null) {
                throw PublicNameFailure(PublicNameError.NO_ADDRESS)
            }
            note("登记地址：" + address)
            AppLog.i("HTTPS", "域名指向地址：" + address)
            val provider = dnsProvider(config, http)
            val registered = store.lastRegistered()
            val nowMs = System.currentTimeMillis()
            if (PublicNamePolicy.needRepublish(registered.first, address, force, registered.second, nowMs)) {
                updateAddressWithRetry(provider, address, config.name)
                store.saveRegistered(address, nowMs)
                note("域名地址已登记")
            } else {
                // IP 没变（且未到定期重发）：跳过 DDNS 登记，减少无谓的网络写入。
                note("域名指向地址未变化，跳过重新登记")
                AppLog.i("HTTPS", "Registered address unchanged, skip DDNS update")
            }

            val existing = store.certificate()
            val leaf = existing?.first?.firstOrNull()
            val now = System.currentTimeMillis()
            val validUntil = leaf?.notAfter?.time
            val renewalDue = if (leaf != null) {
                PublicNamePolicy.renewalDue(leaf.notBefore.time, leaf.notAfter.time, null, now)
            } else {
                true
            }
            // 域名变了但旧证书还覆盖不到新域名：必须重新申请，不能沿用旧证书。
            val coversCurrent = leaf != null && AcmeCrypto.covers(leaf, config.name)
            if (leaf != null && !coversCurrent) {
                note("旧证书不覆盖新域名，需重新申请")
            }
            when (PublicNamePolicy.orderDecision(store.recentOrders(), validUntil, renewalDue, now)) {
                is PublicNamePolicy.OrderDecision.KeepCurrent -> {
                    if (coversCurrent) {
                        note("证书有效，沿用现有证书")
                        report("ready", "已就绪", config.name, validUntil ?: 0L,
                            detail = timeline.toString())
                        return
                    }
                    // 不覆盖当前域名：忽略 KeepCurrent，继续走重新申请。
                }
                is PublicNamePolicy.OrderDecision.Wait -> {
                    // 这是本地「每 24 小时 3 单」的节流，不是 Let's Encrypt 官方限流
                    // （官方 429 会抛 ACME_RATE_LIMITED）。不报「申请过于频繁」误导用户，
                    // 但给一个明确状态，免得界面停在「正在登记」看着像卡死。
                    AppLog.i("HTTPS", "Local order throttle, waiting for the next automatic retry")
                    note("本地限额，等待下次自动续期")
                    report("ready", "已就绪，等待下次自动续期", config.name, validUntil ?: 0L,
                        detail = timeline.toString())
                    return
                }
                is PublicNamePolicy.OrderDecision.Allowed -> Unit
            }

            val issuer = AcmeIssuer(
                http = http,
                txt = txt,
                accountUrlOf = { store.accountUrl(it) },
                saveAccountUrl = { dir, url -> if (url != null) store.saveAccountUrl(dir, url) },
                accountKey = { store.accountKey() },
                onStage = { text -> stage("acquiring", text, config.name) },
                onProgress = { text -> progress(text, config.name) },
                abort = { canceled }
            )
            store.noteOrder(System.currentTimeMillis())
            // 登记重试与 ACME 等待共用同一个可取消的 pause。
            val pause: (Long) -> Unit = { ms -> pauseChecked(ms) }
            val issued = issuer.issue(config, provider, null, pause) { }
            store.saveCertificate(issued.chain, issued.key)
            val until = issued.chain.firstOrNull()?.notAfter?.time ?: 0L
            note("证书签发成功")
            report("ready", "已就绪", config.name, until, detail = timeline.toString())
            AppLog.i("HTTPS", "Certificate issued for " + config.name + ", valid until " + until)
        } catch (failure: PublicNameFailure) {
            if (failure.error == PublicNameError.CANCELLED) {
                report("off", "已终止申请", config.name,
                    detail = "用户主动终止，已有证书不受影响。\n" + currentDetail(config.name))
                AppLog.i("HTTPS", "Public name canceled at [" + lastStage + "]")
            } else if (failure.error == PublicNameError.DNS_NOT_UPDATED) {
                // DNS 传播没等到 ≠ 申请失败：不影响已有证书连接，稍后自动重试即可。
                // 不把它停在红色 error，避免误报 HTTPS 不可用。
                val reason = failure.detail?.takeIf { it.isNotEmpty() } ?: "无更多细节"
                report("ready", "DNS 未生效，暂用现有证书，稍后自动重试", config.name,
                    detail = errorDetail("dns-not-updated", reason, config.name))
                AppLog.i("HTTPS", "TXT not visible in time, keep current certificate: " + reason)
            } else {
                val reason = failure.detail?.takeIf { it.isNotEmpty() } ?: "无更多细节"
                report("error", "失败：" + failure.error.key, config.name,
                    detail = errorDetail(failure.error.key, reason, config.name))
                AppLog.w("HTTPS", "Public name failed at [" + lastStage + "]: " + failure.error.key + ": " + reason)
            }
        } catch (t: Throwable) {
            val reason = t.message?.takeIf { it.isNotEmpty() }?.take(120) ?: "无更多细节"
            val key = t.javaClass.simpleName
            report("error", "失败：" + key, config.name, detail = errorDetail(key, reason, config.name))
            AppLog.w("HTTPS", "Public name failed at [" + lastStage + "]: " + key + ": " + reason)
        } finally {
            busy = false
            // 配置在申请途中被改过：旧申请已经停了，用新配置再跑一轮（否则界面像卡住）。
            if (pendingRefresh) {
                pendingRefresh = false
                canceled = false
                scheduleRefresh()
            }
        }
    }

    /** 状态行点开后显示的完整诊断：错误摘要 + 整个过程时间线。 */
    private fun errorDetail(key: String, reason: String, domain: String): String = buildString {
        append("卡在：").append(lastStage.ifEmpty { "（尚未开始）" }).append('\n')
        append("错误：").append(key).append('\n')
        append("原因：").append(reason).append('\n')
        append("域名：").append(domain.ifEmpty { "（未设置）" }).append('\n')
        append("── 申请过程 ──\n").append(timeline)
    }

    /** 当前证书展示用信息。 */
    fun currentCertificate(): X509Certificate? = store.certificate()?.first?.firstOrNull()
}
