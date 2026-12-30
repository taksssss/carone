package com.taksssss.carone

import android.content.Context
import android.content.SharedPreferences

/**
 * 偏好设置：首页与设置页的选项全部落 SharedPreferences，写入一律 commit() 同步落盘。
 * 默认偏安静：自动连接关、调试关、方向横屏、本地解码、分辨率提示开。
 */
internal class Prefs(c: Context) {

    private val sp: SharedPreferences = open(c)

    /** 打开应用即自动连接，默认关。 */
    fun autoConnect(): Boolean = sp.getBoolean("autoConnect", false)

    fun setAutoConnect(v: Boolean) {
        sp.edit().putBoolean("autoConnect", v).commit()
    }

    /**
     * 连接方式：OPPO / 一加 / 真我、小米 / 红米 / vivo、iQOO / 荣耀 / 手动，默认第一档。
     * 前四档拉起厂商车联 App 再连本机端口；小米 / vivo / 荣耀需手动确认，会提示并给「去设置」入口。
     * 手动档作为车机侧去连已开的车联端口（手机侧 7240/8240…，车机侧 7200/8200…），地址靠回环、网关与网段扫描确定。
     */
    fun connMode(): Int = when (val v = sp.getInt("connMode", MODE_OPLUS)) {
        MODE_OPLUS, MODE_XIAOMI, MODE_VIVO, MODE_HONOR, MODE_PEER -> v
        // 未知值回默认档。
        else -> MODE_OPLUS
    }

    fun setConnMode(v: Int) {
        sp.edit()
            .putInt("connMode", validConnMode(v))
            .putBoolean("connModeCustomized", true)   // 已手动选过：开机自动识别到此为止
            .commit()
    }

    /** 开机按厂商猜档位用，不打「已手动选过」标记。 */
    fun setConnModeAuto(v: Int) {
        sp.edit().putInt("connMode", validConnMode(v)).commit()
    }

    /** 是否在设置里手动选过连接方式。 */
    fun connModeCustomized(): Boolean = sp.getBoolean("connModeCustomized", false)

    private fun validConnMode(v: Int): Int = when (v) {
        MODE_OPLUS, MODE_XIAOMI, MODE_VIVO, MODE_HONOR, MODE_PEER -> v
        else -> MODE_OPLUS
    }

    /** 投屏方向：横屏 / 竖屏两档，默认横屏；兼容旧存值 0 = 自动（按横屏处理）。 */
    fun orientation(): Int {
        val v = sp.getInt("orientation", ORIENT_LANDSCAPE)
        return if (v == ORIENT_PORTRAIT) ORIENT_PORTRAIT else ORIENT_LANDSCAPE
    }

    fun setOrientation(v: Int) {
        sp.edit().putInt("orientation", v).commit()
    }

    /** 调试模式，默认关；只控制界面 HUD / 按钮 / 日志入口的显示。 */
    fun debug(): Boolean = sp.getBoolean("debug", false)

    fun setDebug(v: Boolean) {
        sp.edit().putBoolean("debug", v).commit()
    }

    /** 已废弃：本机音频恒开，字段仅为兼容旧数据保留。 */
    @Deprecated("本机音频恒开，见 DbgActivity.ensureAudioThreads / audioPlayback")
    fun localAudio(): Boolean = sp.getBoolean("localAudio", false)

    @Deprecated("本机音频恒开，不再有开关")
    fun setLocalAudio(v: Boolean) {
        sp.edit().putBoolean("localAudio", v).commit()
    }

    /**
     * 输出方式：0 本地投屏（默认），1 浏览器模式，2 仪表投屏。
     * 从旧的 browserMode 布尔值迁移一次：true → 1，避免老用户升级后落到投屏。
     */
    fun outputMode(): Int {
        val v = sp.getInt("outputMode", -1)
        if (v >= 0) {
            return v.coerceIn(OUTPUT_CAST, OUTPUT_CLUSTER)
        }
        return if (sp.getBoolean("browserMode", false)) OUTPUT_BROWSER else OUTPUT_CAST
    }

    fun setOutputMode(v: Int) {
        sp.edit().putInt("outputMode", v.coerceIn(OUTPUT_CAST, OUTPUT_CLUSTER)).commit()
    }

    /** 浏览器模式仍用布尔判断（三十多处），由三态派生，不另存一份。 */
    fun browserMode(): Boolean = outputMode() == OUTPUT_BROWSER

    fun setBrowserMode(v: Boolean) {
        setOutputMode(if (v) OUTPUT_BROWSER else OUTPUT_CAST)
    }

    /** 仪表投屏选中型号（[ClusterModel] 的序号），默认九号 5 寸。 */
    fun clusterModel(): Int = sp.getInt("clusterModel", 0).coerceIn(0, ClusterModel.values().size - 1)

    fun setClusterModel(v: Int) {
        sp.edit().putInt("clusterModel", v.coerceIn(0, ClusterModel.values().size - 1)).commit()
    }

    /**
     * 仪表投屏的画面通路：false=重编码（默认，解到取帧面后按仪表型号 profile 的
     * 分辨率/帧率重新编码，ClusterEncoder 全程用 profile.width/height/fps）；
     * true=直通（把手机原始 H.264 Annex-B 直接按仪表协议封包送出去，兼容性看固件）。
     * 握手分辨率/帧率两种通路都按仪表型号走。
     */
    fun clusterPassthrough(): Boolean {
        // 从「默认直通」那几个版本升上来时，落盘值还是 true；一次性迁回重编码，
        // 之后用户再手动选直通就不动它。
        if (!sp.getBoolean("clusterPassMigrated", false)) {
            sp.edit().putBoolean("clusterPassMigrated", true)
                .putBoolean("clusterPassthrough", false).commit()
        }
        return sp.getBoolean("clusterPassthrough", false)
    }

    fun setClusterPassthrough(v: Boolean) {
        sp.edit().putBoolean("clusterPassthrough", v).commit()
    }

    /**
     * 全屏仪表投屏的横/竖选择（仅全屏那一路用，普通投屏方向不受它影响）。
     * 记住用户上次选的，下次进全屏直接沿用。
     */
    fun clusterFullscreenLandscape(): Boolean = sp.getBoolean("clusterFullscreenLandscape", false)

    fun setClusterFullscreenLandscape(v: Boolean) {
        sp.edit().putBoolean("clusterFullscreenLandscape", v).commit()
    }

    /** 仪表投屏的「尚未真车测试」说明是否点过「不再提醒」。 */
    fun clusterDisclaimerSeen(): Boolean = sp.getBoolean("clusterDisclaimerSeen", false)

    fun setClusterDisclaimerSeen(v: Boolean) {
        sp.edit().putBoolean("clusterDisclaimerSeen", v).commit()
    }

    /** 上次成功连过的仪表，按型号存名字与 MAC，供下次自动重连。 */
    fun clusterTarget(index: Int): String? = sp.getString("clusterTarget$index", null)

    fun setClusterTarget(index: Int, value: String) {
        sp.edit().putString("clusterTarget$index", value).commit()
    }

    /**
     * HTTPS 端口，默认 5679，避开 CarLife 的七个端口。
     * 与 [browserHttpPort] 分开：同一端口混 TLS 与明文需自包 TLS（SSLEngine 真机不可用）。
     */
    fun browserPort(): Int = sp.getInt("browserPort", WebBridge.DEFAULT_PORT)

    fun setBrowserPort(v: Int) {
        sp.edit().putInt("browserPort", v).commit()
    }

    /** HTTP 明文端口，默认 5678，不能与 [browserPort] 相同；仅服务 Tesla 或关闭自动跳转的场景。 */
    fun browserHttpPort(): Int = sp.getInt("browserHttpPort", WebBridge.DEFAULT_HTTP_PORT)

    fun setBrowserHttpPort(v: Int) {
        sp.edit().putInt("browserHttpPort", v).commit()
    }

    /** 明文图片帧率，默认 15（wheelplay 默认值），允许 10/15/20/30 档。 */
    fun browserImageFps(): Int = sp.getInt("browserImageFps", 15).coerceIn(5, 30)

    /** JPEG 质量 0~100，默认 70。 */
    fun browserImageQuality(): Int = sp.getInt("browserImageQuality", 70).coerceIn(30, 95)

    /** Tesla 兼容：把固定地址变成本机地址，让车机浏览器照常走 https 访问。 */
    fun teslaCompat(): Boolean = sp.getBoolean("teslaCompat", false)

    /** Tesla 访问地址，默认 6.6.6.6（车机固定访问）；改动后需重建 tun。 */
    fun teslaAddress(): String =
        sp.getString("teslaAddress", TeslaVpnService.DEFAULT_ADDRESS)
            ?.takeIf { it.isNotBlank() } ?: TeslaVpnService.DEFAULT_ADDRESS

    fun setTeslaAddress(v: String) {
        sp.edit().putString("teslaAddress", v).commit()
    }

    fun setTeslaCompat(v: Boolean) {
        sp.edit().putBoolean("teslaCompat", v).commit()
    }

    /**
     * 明文 http 是否自动跳 https，默认关（https 要过自签证书，部分车机进不了）。
     * Tesla 兼容打开时必须关，界面强制关闭且点不动，但保留所选值。
     */
    fun httpRedirect(): Boolean = sp.getBoolean("httpRedirect", false)

    fun setHttpRedirect(v: Boolean) {
        sp.edit().putBoolean("httpRedirect", v).commit()
    }

    /**
     * 浏览器模式画面渲染方案：仅作用于 WebRTC 链路（车机可能遮挡 video 标签）。
     * 落盘值为下拉框下标，往后排不改动已有数字；默认 [RENDER_NATIVE]。
     */
    fun videoRenderer(): Int {
        val v = sp.getInt("videoRenderer", RENDER_NATIVE)
        return if (v == RENDER_VIDEO_CANVAS || v == RENDER_TRACK_CANVAS) v else RENDER_NATIVE
    }

    fun setVideoRenderer(v: Int) {
        val safe = if (v == RENDER_VIDEO_CANVAS || v == RENDER_TRACK_CANVAS) v else RENDER_NATIVE
        sp.edit().putInt("videoRenderer", safe).commit()
    }

    /** 车联「自动接收」：vivo / 荣耀后台等 WLAN 直连 + 蓝牙建好后自动接上，默认开。 */
    fun autoReceive(): Boolean = sp.getBoolean("autoReceive", true)

    fun setAutoReceive(v: Boolean) {
        sp.edit().putBoolean("autoReceive", v).commit()
    }

    /** 蓝牙权限是否已自动弹过一次。 */
    fun autoReceivePermAsked(): Boolean = sp.getBoolean("autoReceivePermAsked", false)

    fun setAutoReceivePermAsked() {
        sp.edit().putBoolean("autoReceivePermAsked", true).commit()
    }

    /** 首次启动免责声明是否已同意；不同意就每次启动再问。 */
    fun disclaimerAgreed(): Boolean = sp.getBoolean("disclaimerAgreed", false)

    fun setDisclaimerAgreed() {
        sp.edit().putBoolean("disclaimerAgreed", true).commit()
    }

    /** 本机投屏右上角「退出」按钮是否显示，默认开。 */
    fun showCastExit(): Boolean = sp.getBoolean("showCastExit", true)

    fun setShowCastExit(v: Boolean) {
        sp.edit().putBoolean("showCastExit", v).commit()
    }

    /** 投屏时屏幕是否保持常亮，默认开（关掉只放系统息屏，CPU/WiFi 锁仍按会话走）。 */
    fun castKeepAwake(): Boolean = sp.getBoolean("castKeepAwake", true)

    fun setCastKeepAwake(v: Boolean) {
        sp.edit().putBoolean("castKeepAwake", v).commit()
    }

    /** 画布后端：true=WebGL（更快，个别车机花屏），false=2D canvas（默认）；原生方案下无效。 */
    fun canvasWebgl(): Boolean = sp.getBoolean("canvasWebgl", false)

    fun setCanvasWebgl(v: Boolean) {
        sp.edit().putBoolean("canvasWebgl", v).commit()
    }

    fun hideResHint(): Boolean = sp.getBoolean("hideResHint", false)

    fun setHideResHint(v: Boolean) {
        sp.edit().putBoolean("hideResHint", v).commit()
    }

    fun hideFpsHint(): Boolean = sp.getBoolean("hideFpsHint", false)

    fun setHideFpsHint(v: Boolean) {
        sp.edit().putBoolean("hideFpsHint", v).commit()
    }

    fun hideAudioRouteHint(): Boolean = sp.getBoolean("hideAudioRouteHint", false)

    fun setHideAudioRouteHint(v: Boolean) {
        sp.edit().putBoolean("hideAudioRouteHint", v).commit()
    }

    /** 可信 HTTPS 的来源档：0=内置自签（默认）/ 1=自有域名（导入证书）/ 2=免费域名（ACME）。 */
    fun httpsMode(): Int = sp.getInt("httpsMode", 0).coerceIn(0, 2)

    fun setHttpsMode(v: Int) {
        sp.edit().putInt("httpsMode", v.coerceIn(0, 2)).commit()
    }

    /**
     * 证书来源提醒：仅内置自签模式下有意义。开着 Tesla 兼容时若仍是自签，
     * 提示用户改用免费域名以获得可信 HTTPS；默认开，用户点「不再提醒」后关掉。
     */
    fun certSourceRemind(): Boolean = sp.getBoolean("certSourceRemind", true)

    fun setCertSourceRemind(v: Boolean) {
        sp.edit().putBoolean("certSourceRemind", v).commit()
    }

    /** 自有域名模式：用户填写的域名（证书由导入文件提供，这里只作展示）。 */
    fun ownDomain(): String = sp.getString("ownDomain", "").orEmpty()

    fun setOwnDomain(v: String) {
        sp.edit().putString("ownDomain", v.trim()).commit()
    }

    /** 免费域名登记到 DDNS 的 IP 来源：0=自动选局域网地址 / 1=跟随 Tesla 兼容地址。 */
    fun publicNameIpMode(): Int = sp.getInt("publicNameIpMode", 0).coerceIn(0, 1)

    fun setPublicNameIpMode(v: Int) {
        sp.edit().putInt("publicNameIpMode", v.coerceIn(0, 1)).commit()
    }

    /**
     * 免费域名按服务商分开保存，互不影响、默认都为空。
     * 当前生效的那一份由 [providerDnsName]/[providerDnsToken] 按 provider 读取。
     */
    fun dnsName(provider: String): String = sp.getString("dnsName_" + provider, "").orEmpty()

    fun setDnsName(provider: String, v: String) {
        sp.edit().putString("dnsName_" + provider, v.trim().lowercase(java.util.Locale.ROOT)).commit()
    }

    fun dnsToken(provider: String): String = sp.getString("dnsToken_" + provider, "").orEmpty()

    fun setDnsToken(provider: String, v: String) {
        sp.edit().putString("dnsToken_" + provider, v.trim()).commit()
    }

    /**
     * Let's Encrypt 订户协议同意状态：和域名/Token 一样放 Prefs，独立于 config 文件。
     * 切服务商或首次配置重建 config 不会丢失；config 只作兼容旧数据的回退。
     */
    fun agreedTerms(): Boolean = sp.getBoolean("agreeLetsEncryptTerms", false)

    fun setAgreedTerms(v: Boolean) {
        sp.edit().putBoolean("agreeLetsEncryptTerms", v).commit()
    }

    /** 上次连接时投屏画面的真实分辨率（宽/高），未连过时给首页显示用。 */
    fun lastCastW(): Int = sp.getInt("lastCastW", 0)

    fun lastCastH(): Int = sp.getInt("lastCastH", 0)

    fun setLastCast(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        sp.edit().putInt("lastCastW", w).putInt("lastCastH", h).commit()
    }

    /** 上次实测投屏帧率，0 = 未测。 */
    fun lastFps(): Int = sp.getInt("lastFps", 0)

    fun setLastFps(v: Int) {
        if (v <= 0) {
            return
        }
        sp.edit().putInt("lastFps", v).commit()
    }

    /**
     * 解码方式，默认本地 MediaCodec（无队列、跟手）；media3 多一层时间轴排队，操作差半拍。
     * 花屏根因是丢 P 帧，与换解码引擎无关。
     */
    fun decoder(): Int =
        if (sp.getInt("decoder", DECODER_LOCAL) == DECODER_M3) DECODER_M3 else DECODER_LOCAL

    fun setDecoder(v: Int) {
        sp.edit().putInt("decoder", if (v == DECODER_M3) DECODER_M3 else DECODER_LOCAL).commit()
    }

    /** 画面适配：[FIT_FIT] 适应 / [FIT_STRETCH] 拉伸。 */
    fun fit(): Int {
        // 兼容旧布尔键 "fill"：true 按拉伸处理。
        if (sp.contains("fit")) {
            return if (sp.getInt("fit", FIT_FIT) == FIT_STRETCH) FIT_STRETCH else FIT_FIT
        }
        return if (sp.getBoolean("fill", false)) FIT_STRETCH else FIT_FIT
    }

    fun setFit(v: Int) {
        sp.edit().putInt("fit", if (v == FIT_STRETCH) FIT_STRETCH else FIT_FIT).commit()
    }

    /** 画中画：离开应用时保留小窗继续播放，默认开。 */
    fun pip(): Boolean = sp.getBoolean("pip", true)

    fun setPip(v: Boolean) {
        sp.edit().putBoolean("pip", v).commit()
    }

    /**
     * 上次学到的 Car+ 自有分辨率档位 (宽, 高)，0 = 没学过；手动档位下需跟着它走。
     * 「开始连接」不清这份记忆，「重连」经 link.relearnSize() 清掉。
     */
    fun peerW(): Int = sp.getInt("peerW", 0)

    fun peerH(): Int = sp.getInt("peerH", 0)

    /** 「随车联设置」当前是否生效；学到的尺寸作为历史值一直留着。 */
    fun peerActive(): Boolean = sp.getBoolean("peerActive", false)

    /** 只记对端编码尺寸，不动「是否跟随」位，避免顶掉已选的缩放档。 */
    fun setPeerSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        sp.edit().putInt("peerW", w).putInt("peerH", h).commit()
    }

    /** 只把档位记成「不生效」，尺寸本身留着。 */
    fun setPeerProfile(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            sp.edit().putInt("peerW", w).putInt("peerH", h)
                .putBoolean("peerActive", true).commit()
        } else {
            sp.edit().putBoolean("peerActive", false).commit()
        }
    }

    /** 投屏画面尺寸档：屏幕原生 / 缩放到最长边 1920；-1 = 没选过（走缩放档）。 */
    fun sizeMode(): Int {
        val v = sp.getInt("sizeMode", SIZE_UNSET)
        return if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
    }

    /** 上次浏览器全屏时的物理像素尺寸，0 = 未上报；跨进程记忆避免重启后用手机屏去握手。 */
    fun browserW(): Int = sp.getInt("browserW", 0)

    fun browserH(): Int = sp.getInt("browserH", 0)

    fun setBrowserViewport(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        sp.edit().putInt("browserW", w).putInt("browserH", h).commit()
    }

    /** -1 = 没选过，让默认档生效。 */
    fun setSizeMode(v: Int) {
        val nv = if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
        sp.edit().putInt("sizeMode", nv).commit()
    }

    /** 浏览器模式自己的尺寸档，与投屏画面分开存；语义同 [sizeMode]。 */
    fun browserSizeMode(): Int {
        val v = sp.getInt("browserSizeMode", SIZE_UNSET)
        return if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
    }

    fun setBrowserSizeMode(v: Int) {
        val nv = if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
        sp.edit().putInt("browserSizeMode", nv).commit()
    }

    /** 亮暗主题，默认跟随系统。 */
    fun themeMode(): Int {
        val v = sp.getInt("themeMode", THEME_AUTO)
        return if (v == THEME_LIGHT || v == THEME_DARK) v else THEME_AUTO
    }

    fun setThemeMode(v: Int) {
        sp.edit().putInt("themeMode", if (v == THEME_LIGHT || v == THEME_DARK) v else THEME_AUTO)
            .commit()
    }

    companion object {
        /** 强制横屏（默认值）；1 是历史存值，改动会让已有设置整体错位。 */
        const val ORIENT_LANDSCAPE = 1

        /** 投屏方向：强制竖屏。 */
        const val ORIENT_PORTRAIT = 2

        /** 解码方式：本地 MediaCodec（默认，最跟手）。 */
        const val DECODER_LOCAL = 0

        /** 解码方式：media3 / ExoPlayer。 */
        const val DECODER_M3 = 1

        /** 画面适配：等比内接，比例不一致时留黑边。 */
        const val FIT_FIT = 0

        /** 画面适配：拉伸铺满整屏，比例不一致时画面变形。 */
        const val FIT_STRETCH = 1

        /** 主题：跟随系统。 */
        const val THEME_AUTO = 0

        /** 主题：强制亮色。 */
        const val THEME_LIGHT = 1

        /** 主题：强制暗色。 */
        const val THEME_DARK = 2

        /** 连接方式：OPPO / 一加 / 真我。值是下拉框下标兼落盘值，勿改已有数字。 */
        const val MODE_OPLUS = VendorDetect.MODE_OPLUS

        /** 手动连接：不碰厂商 App，主动去连已开的车联（本机或另一台设备）。 */
        const val MODE_PEER = VendorDetect.MODE_PEER

        /** 小米 / 红米 / POCO（CarWith：com.miui.carlink）。 */
        const val MODE_XIAOMI = VendorDetect.MODE_XIAOMI

        /** vivo / iQOO（Jovi InCar：com.vivo.carlauncher）。 */
        const val MODE_VIVO = VendorDetect.MODE_VIVO

        /** 荣耀车联：com.hihonor.auto。 */
        const val MODE_HONOR = VendorDetect.MODE_HONOR

        /** 输出方式：本地投屏（默认）。 */
        const val OUTPUT_CAST = 0

        /** 输出方式：浏览器模式（本机起 HTTP 服务供车机浏览器访问）。 */
        const val OUTPUT_BROWSER = 1

        /** 输出方式：仪表投屏（Wi-Fi Direct 推到摩托车仪表）。 */
        const val OUTPUT_CLUSTER = 2

        /** 渲染方案：原生视频（默认，帧率最好；车机遮挡 video 时换下面两套）。 */
        const val RENDER_NATIVE = 0

        /** 渲染方案：兼容画布 —— video 标签移到屏幕外继续解码，帧画到可见 canvas。 */
        const val RENDER_VIDEO_CANVAS = 1

        /** 渲染方案：直接画布 —— 用 MediaStreamTrackProcessor 读帧画 canvas，不用 video 标签。 */
        const val RENDER_TRACK_CANVAS = 2

        /** 尺寸档常量别名，定义在 [EncodeSize]（不依赖 Android，链路与自测共用）。 */
        const val SIZE_UNSET = EncodeSize.SIZE_UNSET

        /** 投屏画面尺寸：屏幕原生尺寸，不限制长宽。 */
        const val SIZE_SCREEN = EncodeSize.SIZE_SCREEN

        /** 缩放到最长边 1920（默认）。 */
        const val SIZE_SCALED = EncodeSize.SIZE_SCALED

        /** 「缩放分辨率」那一档的长边上限（CarLife 的经典档位）。 */
        const val SCALE_LONG_EDGE = EncodeSize.SCALE_LONG_EDGE

        /** 偏好文件名，全工程只此一份。 */
        const val FILE = "carone-prefs"

        /** 改名前的旧偏好文件名，只在 [open] 迁移里读一次。 */
        private const val LEGACY_FILE = "cldbg-prefs"

        /** 迁移只做一次。 */
        @Volatile
        private var migrated = false

        /**
         * 打开偏好文件，首次打开时把老文件里的设置搬过来。
         * 判据是新文件无数据（而非文件不存在）：SharedPreferences 异步落盘。
         */
        private fun open(c: Context): SharedPreferences {
            migrateLegacy(c.applicationContext)
            return c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }

        private fun migrateLegacy(app: Context) {
            if (migrated) {
                return
            }
            migrated = true
            try {
                val fresh = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                if (fresh.all.isNotEmpty()) {
                    return                      // 新文件已经有数据：不覆盖后来的改动
                }
                val legacy = app.getSharedPreferences(LEGACY_FILE, Context.MODE_PRIVATE)
                val all = legacy.all
                if (all.isEmpty()) {
                    return
                }
                val ed = fresh.edit()
                for ((k, v) in all) {
                    when (v) {
                        is String -> ed.putString(k, v)
                        is Int -> ed.putInt(k, v)
                        is Long -> ed.putLong(k, v)
                        is Float -> ed.putFloat(k, v)
                        is Boolean -> ed.putBoolean(k, v)
                        is Set<*> -> ed.putStringSet(k, v.map { it.toString() }.toSet())
                        else -> Unit         // 未知类型丢掉：留着也只会在新文件里变成怪东西
                    }
                }
                ed.commit()
                legacy.edit().clear().commit()
                AppLog.i("DBG", "Preferences migrated from the old file name (" + LEGACY_FILE
                        + " -> " + FILE + ", " + all.size + " keys)")
            } catch (ignored: Throwable) {
            // 迁移失败按默认设置继续，不带崩启动流程。
            }
        }

        /**
         * 不建 [Prefs] 实例读一次调试开关（[DbgApp] 用，Application 最早时机）。
         * 必须触发 [migrateLegacy]：此入口比任何 [Prefs] 实例都早。
         */
        @JvmStatic
        fun debugOf(c: Context): Boolean {
            migrateLegacy(c.applicationContext)
            return c.applicationContext
                .getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getBoolean("debug", false)
        }

        @JvmStatic
        fun orientationName(v: Int): String =
            if (v == ORIENT_PORTRAIT) "竖屏" else "横屏"

        @JvmStatic
        /** 界面显示名；设置页与下拉框共用，日志里仍写 media3（[DbgActivity.engineName]）。 */
        fun decoderName(v: Int): String = if (v == DECODER_M3) "Media3解码" else "本地解码"

        @JvmStatic
        fun fitName(v: Int): String = if (v == FIT_STRETCH) "拉伸" else "适应"

        @JvmStatic
        fun videoRendererName(v: Int): String = when (v) {
            RENDER_VIDEO_CANVAS -> "兼容画布"
            RENDER_TRACK_CANVAS -> "直接画布"
            else -> "原生视频"
        }

        @JvmStatic
        fun themeName(v: Int): String = when (v) {
            THEME_LIGHT -> "亮色"
            THEME_DARK -> "暗色"
            else -> "跟随系统"
        }

        /** 下拉框档位顺序（界面只认此数组；不是落盘取值，落盘直接存常量值）。 */
        @JvmStatic
        fun connModes(): IntArray = intArrayOf(MODE_OPLUS, MODE_XIAOMI, MODE_VIVO, MODE_HONOR, MODE_PEER)

        /** 连接方式界面名，设置页 / 下拉框 / 提示共用；用品牌名而非「自动连接」。 */
        @JvmStatic
        fun connModeName(v: Int): String = when (v) {
            MODE_XIAOMI -> "小米、红米"
            MODE_VIVO -> "vivo、iQOO"
            MODE_HONOR -> "荣耀"
            MODE_PEER -> "手动连接"
            else -> "OPPO、一加、真我"
        }

        /** 日志短标识：英文锚点，便于一直 grep，不随界面文案变。 */
        @JvmStatic
        fun connModeTag(v: Int): String = when (v) {
            MODE_XIAOMI -> "xiaomi"
            MODE_VIVO -> "vivo"
            MODE_HONOR -> "honor"
            MODE_PEER -> "manual"
            else -> "oplus"
        }

        /**
         * 按厂商猜连接档位，只在没手动选过时用一次。
         * 用 MANUFACTURER + BRAND 转小写后 contains 匹配；认不出返回 null，保持默认 OPPO 档。
         */
        @JvmStatic
        fun detectVendorMode(manufacturer: String?, brand: String?): Int? =
            VendorDetect.detect(manufacturer, brand)
    }
}
