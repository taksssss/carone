package com.taksssss.carone

/**
 * 仪表投屏输出：画面参数档（移植自 CarWithin 的 StreamProfile，按本项目风格改写）。
 *
 * 为什么不用投屏那套 EncodeSize：仪表要的是固定小分辨率 / 低帧率 / Baseline，
 * 跟车机屏幕的 1920 长边完全不是一回事；写死档位免得用户调出仪表解不了的参数。
 * 纯 Kotlin，不碰 Android，PC 自测可直接验证。
 */
internal enum class ClusterCodec(val tag: String) {
    H264("H.264"),
    JPEG("JPEG")
}

internal enum class ClusterScale(val tag: String) {
    FIT("适应"),
    CROP("裁切"),
    STRETCH("拉伸")
}

internal enum class ClusterTransport(val tag: String) {
    /** 九号 5 寸 / 4.3 寸：私有 RTP 直接打 UDP 5012。 */
    DIRECT("UDP RTP"),
    /** 九号 7 寸：同一端口外面套 KCP（conv=3）可靠层。 */
    KCP("UDP KCP"),
    /** 台铃：PXC 会话，逐帧请求 + JPEG。 */
    TAILING_TCP("PXC JPEG"),
    /** 极核 6.2 寸：PXC 会话，逐帧请求 + H.264。 */
    ZEEHO_TCP("PXC H.264"),
    /** 云摩（凯越 625X / 摩托莫里尼）：JPEG + ACK 窗口。 */
    YUNMO_TCP("云摩 JPEG"),
    /** 凯越 450RR 曼岛Ⅱ：控制/视频双 TCP + H.264 封包。 */
    KOVE_450RR_TCP("凯越 450RR TCP"),
    /** 首驱 4.3 / 5 寸：P2P + JPEG。 */
    SHOUQU_JPEG_TCP("首驱 JPEG"),
    /** 首驱 5/6.2 寸：P2P + H.264。 */
    SHOUQU_SQ_TCP("首驱 H.264"),
    /** 极核 SE+ 5/5.5 寸：PXC 扩展通知 + H.264。 */
    ZEEHO_SE_PLUS_TCP("极核 SE+ TCP"),
    /** 极核 AE2 Pro 5 寸：PXC + H.264。 */
    ZEEHO_AE2_TCP("极核 AE2 TCP"),
    /** 凯越 800X 硬汉：双 TCP + H.264。 */
    KOVE_800X_EY_TCP("凯越 800X TCP"),
    /** 通用 EasyConn PXC（春风/贝纳利/无极/升仕/钱江等）。 */
    EASYCONN_TCP("EasyConn TCP"),
    NS150LA_TCP("本田 NS150LA TCP"),
    NS150GX_TCP("本田 NS150GX TCP"),
    NS125LA_TCP("本田 NS125LA TCP"),
    RT150E_TCP("赛科龙 RT150E TCP"),
    // ---- CarWithin main 新增：追加在末尾，ordinal 与上游 StreamProfile 一致 ----
    THINKERRIDE_TCP("ThinkerRide TCP"),
    EASYCONN_BLE_TCP("EasyConn BLE TCP"),
    CFMOTO_800MTX_TCP("春风 800MT-X TCP"),
    ZONTES_150D_TCP("升仕 150D TCP"),
    // ---- CarWithin android-v1.1.5 新增：ordinal 20..27 与上游 StreamProfile 一致 ----
    NWT150_PRO_2025_TCP("五羊本田 NWT150 Pro 25 款 TCP"),
    ZXMOTO_820R_TCP("张雪 820R TCP"),
    UFR150VVL_TCP("豪爵 UFR150 VVL TCP"),
    QJ600RS_TCP("钱江赛 600RS TCP"),
    KOVE800X_TRAVEL23_TCP("凯越 800X 23 旅行版 TCP"),
    RC401_TCP("赛科龙 RC401 TCP"),
    VOGE_SR250GT_TCP("无极 SR250GT TCP"),
    ZXMOTO_500RR_TCP("张雪 500RR TCP"),
    // ---- CarWithin android 1.2.1 新增：ordinal 28..34 与上游 StreamProfile 一致 ----
    PXC_HEARTBEAT_TCP("PXC 心跳保活 TCP"),
    STORR500_TCP("高金 STORR500 TCP"),
    PXC_LEGACY("PXC 旧版双通道 TCP"),
    PXC_NK_ADVANCED("春风 NK Advanced TCP"),
    PXC_552X_25("贝纳利 552X 25 款 TCP"),
    VOGE_PXC("无极 PXC TCP"),
    TAILING_SEVEN("台铃 7 寸 TCP");

    /** 是否走通用 PXC 家族（台铃/极核/EasyConn/本田/赛科龙）。 */
    val isPxc: Boolean
        get() = this == TAILING_TCP || this == ZEEHO_TCP || this == ZEEHO_SE_PLUS_TCP ||
            this == ZEEHO_AE2_TCP || isEasyConn ||
            // CarWithin 1.2.1：无极 250RR / 台铃 7 寸走独立 PXC 会话（非 EasyConn）。
            this == VOGE_PXC || this == TAILING_SEVEN

    val isEasyConn: Boolean
        get() = this == EASYCONN_TCP || isHondaWake || isHondaTft ||
            this == EASYCONN_BLE_TCP || usesMtxHandshake || this == ZONTES_150D_TCP ||
            this == NWT150_PRO_2025_TCP || this == UFR150VVL_TCP || this == QJ600RS_TCP ||
            this == KOVE800X_TRAVEL23_TCP || this == RC401_TCP ||
            // CarWithin 1.2.1：legacyPxc / PXC 心跳 / STORR500 都走 EasyConn 会话。
            isLegacyPxc || this == PXC_HEARTBEAT_TCP || this == STORR500_TCP

    /** 上游 legacyPxc()：春风 MotoPlay / 贝纳利 552X 旧版双通道拉帧。 */
    val isLegacyPxc: Boolean
        get() = this == PXC_LEGACY || this == PXC_NK_ADVANCED || this == PXC_552X_25

    val isHondaWake: Boolean
        get() = this == NS150LA_TCP || this == NS150GX_TCP

    val isHondaTft: Boolean
        get() = this == NS125LA_TCP || this == RT150E_TCP

    val isThinkerRide: Boolean get() = this == THINKERRIDE_TCP
    val isEasyConnBle: Boolean get() = this == EASYCONN_BLE_TCP
    val isCfMoto800Mtx: Boolean get() = this == CFMOTO_800MTX_TCP
    val isZontes150D: Boolean get() = this == ZONTES_150D_TCP
    /** 上游 usesMtxHandshake：800MT-X 与 SR250GT 复用同一套 MTX 握手。 */
    val usesMtxHandshake: Boolean get() = this == CFMOTO_800MTX_TCP || this == VOGE_SR250GT_TCP
    val isNwt150Pro2025: Boolean get() = this == NWT150_PRO_2025_TCP
    val isUfr150Vvl: Boolean get() = this == UFR150VVL_TCP
    val isQj600Rs: Boolean get() = this == QJ600RS_TCP
    val isTravel23: Boolean get() = this == KOVE800X_TRAVEL23_TCP
    val isRc401: Boolean get() = this == RC401_TCP
    val isZxmoto820R: Boolean get() = this == ZXMOTO_820R_TCP
    val isZxmoto500Rr: Boolean get() = this == ZXMOTO_500RR_TCP
    val isZxmoto: Boolean get() = isZxmoto820R || isZxmoto500Rr

    val isZeeho: Boolean
        get() = this == ZEEHO_TCP || this == ZEEHO_SE_PLUS_TCP || this == ZEEHO_AE2_TCP

    /** EasyConn 族的 mDNS 包名（仪表发现用）。 */
    fun pxcPackage(fallback: String): String = when (this) {
        RC401_TCP -> "net.easyconn.carman.neutral"
        UFR150VVL_TCP -> "com.steelmate.hjcnmoto"
        RT150E_TCP, EASYCONN_BLE_TCP, ZONTES_150D_TCP -> "net.easyconn.carman.easyride"
        NS150LA_TCP, NS150GX_TCP, NS125LA_TCP -> "com.sundirohonda.app"
        // CarWithin 1.2.1：legacyPxc（春风 MotoPlay/贝纳利 552X）用春风国际包名。
        PXC_LEGACY, PXC_NK_ADVANCED, PXC_552X_25 -> "com.cfmoto.cfmotointernational"
        else -> fallback
    }
}

internal enum class ClusterModel(
    val title: String,
    val profile: ClusterProfile,
    val namePattern: String = ""
) {
    // ---- 原有 5 项：顺序即持久化编号，不能动（升级后不能让用户选错仪表）----
    // Wi-Fi Direct 名字大小写因设备/系统而异（DIRECT-9c4h / DIRECT-9C4H 都见过），
    // 统一带 (?i)：避免大小写不匹配把已扫描到的设备过滤掉。
    NINEBOT_FIVE("九号 5 寸", ClusterProfile.defaults(), "(?i)DIRECT-9c4h[A-Za-z0-9]{4,16}"),
    NINEBOT_SEVEN("九号 7 寸", ClusterProfile.sevenInch(), "(?i)DIRECT-[A-Za-z0-9]{8}"),
    NINEBOT_JPEG43("九号 4.3 寸", ClusterProfile.jpeg43(), "(?i)DIRECT-9c4h[A-Za-z0-9]{4,16}"),
    TAILING("台铃 4.3 寸", ClusterProfile.tailing43(), "(?i)TL-DASH-[A-Fa-f0-9]{6}"),
    ZEEHO("极核 6.2 寸", ClusterProfile.zeeho62(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),

    // ---- CarWithin android-v1.0.10 新增：从索引 5 追加，不插队 ----
    // 注：目标仓库的 BROWSER（局域网浏览器）不迁入——CarOne 的仪表页只接仪表车型，
    // 浏览器输出是主页的另一条路径，混进来会让 profile 变可空、污染所有调用点。
    ZEEHO_AE5I("极核 AE5i Pro 6.2 寸", ClusterProfile.zeehoAe5i(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    ZEEHO_SEPLUS("极核 SE+ 5/5.5 寸", ClusterProfile.zeehoSePlus(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    ZEEHO_AE2("极核 AE2 Pro 5 寸", ClusterProfile.zeehoAe2(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    ZEEHO_AE4I("极核 AE4i Pro+ 6.2 寸", ClusterProfile.zeehoAe4i(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    SHOUQU_43("首驱 4.3 寸", ClusterProfile.shouqu43(), "(?i)(?:DIRECT-)?WJMT_.+"),
    SHOUQU_FIVE("首驱 5 寸 H.264", ClusterProfile.shouquSq(800, 432),
        "(?i)(?:(?:DIRECT-)?WJMT_.+|(?:DIRECT-)?SQ_[0-9A-F]{4,16})"),
    SHOUQU_FIVE_JPEG("首驱 5 寸 JPEG", ClusterProfile.shouqu5Jpeg(), "(?i)(?:DIRECT-)?WJMT_.+"),
    SHOUQU_62("首驱 6.2 寸", ClusterProfile.shouquSq(1024, 512), "(?i)(?:DIRECT-)?WJMT_.+"),
    KOVE_625X("凯越 625X", ClusterProfile.kove625x(), "(?i)KY_ADV_.+"),
    KOVE_450RR("凯越 450RR 曼岛Ⅱ", ClusterProfile.kove450RR(), ""),
    KOVE_800X_HARD("凯越 800X 硬汉", ClusterProfile.kove800XHard(), ""),
    MORINI_XCAPE("摩托莫里尼 X-Cape 1200", ClusterProfile.moriniXCape1200(), ""),
    HONDA_NS150LA("新大洲本田 NS150LA", ClusterProfile.easyConn(896, 768, 30, 4000000, ClusterTransport.NS150LA_TCP),
        "(?i)DIRECT-go-SDH-.+"),
    HONDA_NS150GX("本田 NS150GX", ClusterProfile.easyConn(1600, 700, 30, 4000000, ClusterTransport.NS150GX_TCP),
        "(?i)DIRECT-go-SDH-.+"),
    HONDA_NS125LA("本田 NS125LA 5 寸", ClusterProfile.easyConn(800, 480, 24, 4194304, ClusterTransport.NS125LA_TCP),
        "(?i)DIRECT-LA-.+"),
    ZONGSHEN_RT150E("赛科龙 RT150E 5 寸", ClusterProfile.easyConn(480, 720, 24, 4194304, ClusterTransport.RT150E_TCP),
        "(?i)ZS_.+"),
    CFMOTO_5("春风 5 寸", ClusterProfile.easyConn(800, 386, 25, 2500000), "(?i)(?:DIRECT-)?CFMOTO[-_][A-Za-z0-9-]+"),
    CFMOTO_62("春风 6.2 寸", ClusterProfile.easyConn(1024, 516, 30, 4500000), "(?i)(?:DIRECT-)?CFMOTO[-_][A-Za-z0-9-]+"),
    CFMOTO_700MT("春风 700MT-ADV", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    CFMOTO_800MT("春风 800MT", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    CFMOTO_675SRR("春风 675SRR", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    CFMOTO_500SR("春风 500SR", ClusterProfile.easyConn(800, 386, 25, 2500000)),
    BENELLI_TRK("贝纳利 TRK 502/702", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    VOGE_DS800X("无极 DS800X", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    VOGE_SR150C("无极 SR150C", ClusterProfile.easyConn(480, 800, 30, 3500000)),
    ZONTES_368E("升仕 368E", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    ZONTES_368G("升仕 368G", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    ZONTES_703RR("升仕 703RR", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    QJ_SRT550("钱江 SRT550", ClusterProfile.easyConn(1280, 720, 30, 3500000)),
    KOVE_450RR_HP("凯越 450RR 高性能版", ClusterProfile.easyConn(800, 480, 30, 3500000)),
    // ---- CarWithin main 新增：本田 NWG150 7 寸（实验），编号从索引 35 追加 ----
    HONDA_NWG150("本田 NWG150 7 寸", ClusterProfile.easyConn(1024, 608, 30, 4000000, ClusterTransport.NS150LA_TCP),
        "(?i)(?:DIRECT-go-)?NWG150-[A-Za-z0-9]{6}"),
    // ---- CarWithin main 1.1.0 新增：从索引 36 追加，不插队、不改老编号 ----
    KOVE_450RR_MAN1("凯越 450RR 曼岛一代", ClusterProfile.kove450RREasyConn()),
    ZEEHO_AE3("极核 AE3 / AE3i 5 寸", ClusterProfile.zeehoAe3(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    KOVE_450R("凯越 450R 曼岛一代", ClusterProfile.thinkerRide(1280, 640), ".+"),
    CFMOTO_800MTX("春风 800MT-X", ClusterProfile.easyConn(
        448, 736, 30, 3500000, ClusterTransport.CFMOTO_800MTX_TCP),
        "(?i)(?:DIRECT-)?CFMOTO[-_][A-Za-z0-9-]+"),
    ZEEHO_AE6("极核 AE6 系列 6.2 寸", ClusterProfile.zeehoAe4i(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    QJ_SAISA_450("钱江赛 450／骁 650", ClusterProfile.zeehoSePlus(), "(?i)ZEEHO-[A-Fa-f0-9]{6}"),
    BENELLI_552X_2024("贝纳利 552X 24 款", ClusterProfile.easyConn(800, 480, 30, 3500000)),
    KOVE_450_RALLY("凯越 450 Rally", ClusterProfile.thinkerRide(1280, 640), ".*"),
    KOVE_800X("凯越 800X", ClusterProfile.thinkerRide(600, 1024), ".*"),
    ZONTES_150D("升仕 150D", ClusterProfile.easyConn(800, 384, 30, 3500000, ClusterTransport.ZONTES_150D_TCP)),
    // ---- CarWithin android-v1.1.1~v1.1.5 新增：索引 46~58 顺序追加，不插队、不改老编号 ----
    HONDA_NWF150("五羊本田 NWF150 智能扶手版", ClusterProfile.easyConn(
        600, 726, 30, 4000000, ClusterTransport.NS150GX_TCP),
        "(?i)NWF150-[A-Za-z0-9]{6}"),
    WUYANG_NWT150_PRO_2025("五羊本田 NWT150 Pro 2025 款 7 寸", ClusterProfile.easyConn(
        1024, 608, 30, 3500000, ClusterTransport.NWT150_PRO_2025_TCP)),
    KOVE_450R_2024("凯越 450R 24 款", ClusterProfile.kove450RREasyConn()),
    ZXMOTO_820R("张雪 820R", ClusterProfile.zxmoto820r(),
        "(?i)(?:iteAP|ZXMOTO-[A-Za-z0-9-]+)"),
    QJ_SAISA_550_ES("钱江赛 550ES", ClusterProfile.easyConn(
        1280, 720, 25, 2500000, ClusterTransport.ZEEHO_SE_PLUS_TCP),
        "(?i)qj_moto_p2p_[A-Za-z0-9]+"),
    HAOJUE_UFR150_VVL("豪爵 UFR150 VVL", ClusterProfile.easyConn(
        800, 384, 30, 4194304, ClusterTransport.UFR150VVL_TCP)),
    QJ_SAI_600_RS("钱江 26 款赛 600RS 竞技版", ClusterProfile.easyConn(
        800, 480, 25, 3500000, ClusterTransport.QJ600RS_TCP)),
    KOVE_800X_TRAVEL_2023("凯越 800X 23 款旅行版", ClusterProfile.easyConn(
        448, 832, 25, 3500000, ClusterTransport.KOVE800X_TRAVEL23_TCP)),
    ZONGSHEN_RT250("赛科龙 RT250 6.75 寸", ClusterProfile.rt250(),
        "(?i)(?:DIRECT-)?(?:ZS|CYCLONE|RT250)[-_].+"),
    ZONGSHEN_RC401("赛科龙 RC401 6.75 寸", ClusterProfile.easyConn(
        784, 512, 24, 6000000, ClusterTransport.RC401_TCP)),
    VOGE_SR250GT("无极 SR250GT 二代 Pro 7 寸", ClusterProfile.easyConn(
        1024, 608, 30, 3500000, ClusterTransport.VOGE_SR250GT_TCP),
        "(?i)(?:DIRECT-)?VOGE-[0-9A-F]{4}"),
    ZXMOTO_500RR_2025("张雪 500RR 25 款", ClusterProfile.zxmoto500rr()),
    ZXMOTO_500RR_2026("张雪 500RR 26 款", ClusterProfile.zxmoto500rr()),
    // ---- CarWithin android 1.2.1 新增：索引 59~71 顺序追加，不插队、不改老编号 ----
    // 均为上游标注的「实验」档；协议细节需真机验证，但参数与 transport 已对齐上游。
    VOGE_250RR("无极 250RR（实验）", ClusterProfile.easyConn(
        800, 480, 30, 3500000, ClusterTransport.VOGE_PXC)),
    TAILING_SEVEN("台铃 7 寸（实验）", ClusterProfile.easyConn(
        1024, 600, 30, 4000000, ClusterTransport.TAILING_SEVEN)),
    HONDA_NWZ150("五羊本田 NWZ150 7 寸（实验）", ClusterProfile.easyConn(
        1024, 600, 30, 4000000, ClusterTransport.NS150LA_TCP)),
    GAOKIN_STORR500("高金 STORR500 铁甲蛹（实验）", ClusterProfile.easyConn(
        480, 624, 30, 4500000, ClusterTransport.STORR500_TCP)),
    VOGE_DS625X_2026("无极 DS625X 2026 款（实验）", ClusterProfile.easyConn(
        800, 480, 25, 3500000, ClusterTransport.QJ600RS_TCP)),
    QJ_XIAO_600_2024("钱江骁 600 24 款（实验）", ClusterProfile.easyConn(
        800, 480, 25, 3500000, ClusterTransport.QJ600RS_TCP)),
    CFMOTO_450MT("春风 450MT MotoPlay（实验）", ClusterProfile.easyConn(
        800, 384, 30, 6000000, ClusterTransport.PXC_LEGACY)),
    CFMOTO_450NK("春风 450NK MotoPlay（实验）", ClusterProfile.easyConn(
        800, 400, 30, 6000000, ClusterTransport.PXC_LEGACY)),
    CFMOTO_675NK("春风 675NK MotoPlay（实验）", ClusterProfile.easyConn(
        800, 400, 30, 6000000, ClusterTransport.PXC_LEGACY)),
    CFMOTO_800NK_ADVANCED("春风 800NK Advanced MotoPlay（实验）", ClusterProfile.easyConn(
        720, 712, 30, 6000000, ClusterTransport.PXC_NK_ADVANCED)),
    BENELLI_552X_2024_TEST2("贝纳利 552X 24 款测试 2（实验）", ClusterProfile.easyConn(
        800, 480, 30, 6000000, ClusterTransport.PXC_LEGACY)),
    BENELLI_552X_2025("贝纳利 552X 25 款（实验）", ClusterProfile.easyConn(
        800, 368, 30, 6000000, ClusterTransport.PXC_552X_25)),
    BENELLI_552X_2026("贝纳利 552X 26 款（实验）", ClusterProfile.easyConn(
        800, 480, 30, 6000000, ClusterTransport.PXC_LEGACY));

    val isInstrument: Boolean get() = true
    val isShouqu: Boolean get() = this == SHOUQU_43 || this == SHOUQU_FIVE ||
        this == SHOUQU_FIVE_JPEG || this == SHOUQU_62
    val usesNamedAp: Boolean get() = isShouqu || this == ZXMOTO_820R || name.startsWith("CFMOTO_") ||
        name.startsWith("HONDA_") || this == ZONGSHEN_RT150E || this == ZONGSHEN_RT250
    /** 张雪 500RR 两款按年款分别记网关（25=13.1 / 26=21.1），上游按型号分别保存。 */
    val apGateway: String? get() = when {
        this == HONDA_NWF150 -> "192.168.0.1"
        this == WUYANG_NWT150_PRO_2025 -> "192.168.49.1"
        this == ZXMOTO_500RR_2025 -> "192.168.13.1"
        this == ZXMOTO_500RR_2026 -> "192.168.21.1"
        // CarWithin 1.2.1 新实验档网关（与上游 InstrumentOutput.apGateway 一致）。
        this == VOGE_DS625X_2026 -> "192.168.13.1"
        this == BENELLI_552X_2024_TEST2 || this == BENELLI_552X_2025 ||
            this == BENELLI_552X_2026 -> "192.168.0.1"
        else -> when (profile.transport) {
            ClusterTransport.YUNMO_TCP -> "192.168.4.1"
            ClusterTransport.KOVE_450RR_TCP, ClusterTransport.KOVE_800X_EY_TCP,
            ClusterTransport.ZONTES_150D_TCP -> "192.168.13.1"
            else -> null
        }
    }
    // ThinkerRide / ZXMOTO 那几档靠仪表热点直连（上游 supportsAp 含 usesThinkerRide）。
    val supportsAp: Boolean get() = apGateway != null || usesNamedAp ||
        profile.transport.isThinkerRide || profile.transport.isZxmoto

    /** 设备名是否像这一档仪表；最终身份仍在 P2P 连接时核对。 */
    fun matches(name: String?): Boolean {
        if (name == null || namePattern.isEmpty()) {
            return false
        }
        return try {
            Regex(namePattern).matches(name)
        } catch (ignored: Throwable) {
            // 正则来自上面的常量，只有写错才会抛；写错时宁可不认，不能让读线程崩。
            false
        }
    }

    fun matchesP2p(name: String?, showAll: Boolean): Boolean =
        isInstrument && !name.isNullOrBlank() && (showAll || matches(name))

    companion object {
        @JvmStatic
        fun at(i: Int): ClusterModel = values().getOrElse(i) { NINEBOT_FIVE }

        @get:JvmStatic
        val count: Int get() = values().size

        /**
         * 极核仪表 HUName 校验（移植自 CarWithin main 的 DeviceCatalog.matchesZeehoHuName）：
         * 所选 P2P 组的主人已由 P2pController 核对，报上来的 HUName 要么就是所选名，
         * 要么是仪表固件内部的 CFDL 名（CFDL\d{2}-4 位十六进制），否则判身份不一致。
         * 纯逻辑，PC 自测可直接验证。
         */
        @JvmStatic
        fun matchesZeehoHuName(selectedName: String?, huName: String?): Boolean {
            if (selectedName == null || huName == null) return false
            if (!Regex("(?i)ZEEHO-[A-Fa-f0-9]{6}").matches(selectedName)) return false
            return selectedName.equals(huName, ignoreCase = true) ||
                Regex("CFDL[0-9]{2}-[A-Fa-f0-9]{4}").matches(huName)
        }

        /**
         * 钱江赛 550ES 的 0x10010 名称校验（移植自 CarWithin android-v1.1.5 DeviceCatalog）：
         * 该仪表上报的 HUName 是供应商代号（实测 GZLH03-DC0D），既不是 ZEEHO- 也不是 CFDL，
         * 所以不能复用极核规则。P2P 组所有者已由路由核对，这里只认已知代号前缀或同名。
         */
        @JvmStatic
        fun matchesQj550EsHuName(selectedName: String?, huName: String?): Boolean {
            if (selectedName == null || huName == null) return false
            if (!Regex("(?i)qj_moto_p2p_[A-Za-z0-9]+").matches(selectedName)) return false
            val name = huName.trim()
            return Regex("(?i)GZLH[0-9]{2}-[A-Fa-f0-9]{4}").matches(name) ||
                selectedName.equals(name, ignoreCase = true)
        }
    }
}

internal data class ClusterProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val rotation: Int,
    val scale: ClusterScale,
    val codec: ClusterCodec,
    val jpegQuality: Int,
    val transport: ClusterTransport
) {
    val label: String
        get() = when (transport) {
            ClusterTransport.ZEEHO_SE_PLUS_TCP -> "极核 SE+ 5/5.5 寸 H.264 / TCP"
            ClusterTransport.ZEEHO_AE2_TCP -> "极核 AE2 Pro 5 寸 H.264 / TCP"
            ClusterTransport.ZEEHO_TCP -> "极核 6.2 寸 H.264 / TCP"
            ClusterTransport.TAILING_TCP -> "台铃 4.3 寸 JPEG / TCP"
            ClusterTransport.KCP -> "九号 7 寸 H.264 / KCP"
            ClusterTransport.DIRECT -> if (codec == ClusterCodec.JPEG) {
                "九号 4.3 寸 JPEG / UDP"
            } else {
                "九号 5 寸 H.264 / UDP"
            }
            ClusterTransport.YUNMO_TCP -> "云摩 JPEG / TCP"
            ClusterTransport.KOVE_450RR_TCP -> "凯越 450RR H.264 / TCP"
            ClusterTransport.KOVE_800X_EY_TCP -> "凯越 800X H.264 / TCP"
            ClusterTransport.SHOUQU_JPEG_TCP -> "首驱 JPEG / TCP"
            ClusterTransport.SHOUQU_SQ_TCP -> "首驱 H.264 / TCP"
            ClusterTransport.EASYCONN_TCP -> "EasyConn H.264 / TCP"
            ClusterTransport.NS150LA_TCP -> "本田 NS150LA H.264 / TCP"
            ClusterTransport.NS150GX_TCP -> "本田 NS150GX H.264 / TCP"
            ClusterTransport.NS125LA_TCP -> "本田 NS125LA H.264 / TCP"
            ClusterTransport.RT150E_TCP -> "赛科龙 RT150E H.264 / TCP"
            ClusterTransport.THINKERRIDE_TCP -> "ThinkerRide H.264 / TCP"
            ClusterTransport.EASYCONN_BLE_TCP -> "EasyConn BLE H.264 / TCP"
            ClusterTransport.CFMOTO_800MTX_TCP -> "春风 800MT-X H.264 / TCP"
            ClusterTransport.ZONTES_150D_TCP -> "升仕 150D H.264 / TCP"
            ClusterTransport.NWT150_PRO_2025_TCP -> "五羊本田 NWT150 Pro H.264 / TCP"
            ClusterTransport.ZXMOTO_820R_TCP -> "张雪 820R H.264 / TCP"
            ClusterTransport.UFR150VVL_TCP -> "豪爵 UFR150 VVL H.264 / TCP"
            ClusterTransport.QJ600RS_TCP -> "钱江赛 600RS H.264 / TCP"
            ClusterTransport.KOVE800X_TRAVEL23_TCP -> "凯越 800X 旅行版 H.264 / TCP"
            ClusterTransport.RC401_TCP -> "赛科龙 RC401 H.264 / TCP"
            ClusterTransport.VOGE_SR250GT_TCP -> "无极 SR250GT H.264 / TCP"
            ClusterTransport.ZXMOTO_500RR_TCP -> "张雪 500RR H.264 / TCP"
            ClusterTransport.PXC_HEARTBEAT_TCP -> "PXC 心跳保活 H.264 / TCP"
            ClusterTransport.STORR500_TCP -> "高金 STORR500 H.264 / TCP"
            ClusterTransport.PXC_LEGACY -> "春风 MotoPlay / 贝纳利 552X 旧版 H.264 / TCP"
            ClusterTransport.PXC_NK_ADVANCED -> "春风 NK Advanced H.264 / TCP"
            ClusterTransport.PXC_552X_25 -> "贝纳利 552X 25 款 H.264 / TCP"
            ClusterTransport.VOGE_PXC -> "无极 250RR H.264 / TCP"
            ClusterTransport.TAILING_SEVEN -> "台铃 7 寸 H.264 / TCP"
        }

    /** 极核自适应尺寸是否启用（SE+ / AE2 / AE5i / AE4i）。 */
    val usesNewZeehoMedia: Boolean
        get() = transport == ClusterTransport.ZEEHO_SE_PLUS_TCP ||
            transport == ClusterTransport.ZEEHO_AE2_TCP ||
            (transport == ClusterTransport.ZEEHO_TCP &&
                (height == 600 || width == 2048 || (width == 1600 && height == 770)))

    /** 仪表上报尺寸是否可接受（逐协议规则，移植自 CarWithin）。 */
    fun acceptsMediaSize(reportedWidth: Int, reportedHeight: Int): Boolean = when (transport) {
        ClusterTransport.TAILING_TCP -> reportedWidth == width && reportedHeight == height
        ClusterTransport.ZEEHO_SE_PLUS_TCP -> reportedWidth >= 64 && reportedHeight >= 64 &&
            reportedWidth <= 1920 && reportedHeight <= 1080 && reportedWidth >= reportedHeight &&
            reportedWidth % 2 == 0 && reportedHeight % 2 == 0
        ClusterTransport.ZEEHO_AE2_TCP -> reportedWidth >= 240 && reportedHeight >= 240 &&
            reportedWidth <= 1920 && reportedHeight <= 1080
        ClusterTransport.ZEEHO_TCP -> if (usesNewZeehoMedia) {
            reportedWidth == width && reportedHeight == height
        } else {
            reportedWidth == 1024 && (reportedHeight == 480 || reportedHeight == 488)
        }
        else -> false
    }

    /** H.264 Level：仪表只吃 Baseline，Level 跟分辨率和帧率走。 */
    fun avcLevel(): Int {
        val w = (width + 15) / 16
        val h = (height + 15) / 16
        val mb = w * h
        if (mb <= 1620 && mb.toLong() * fps <= 40500 && w * w <= 1620 * 8 && h * h <= 1620 * 8) {
            return 30
        }
        if (mb <= 3600 && mb.toLong() * fps <= 108000 && w * w <= 3600 * 8 && h * h <= 3600 * 8) {
            return 31
        }
        return 40
    }

    /** 画面放进仪表坐标系的位置，FIT 留黑边、CROP 裁掉、STRETCH 铺满。 */
    fun rect(sourceWidth: Int, sourceHeight: Int): FloatArray {
        val w: Int
        val h: Int
        if (rotation % 180 == 0) {
            w = sourceWidth
            h = sourceHeight
        } else {
            w = sourceHeight
            h = sourceWidth
        }
        if (scale == ClusterScale.STRETCH) {
            return floatArrayOf(0f, 0f, width.toFloat(), height.toFloat())
        }
        val ratio = if (scale == ClusterScale.FIT) {
            Math.min(width.toFloat() / w, height.toFloat() / h)
        } else {
            Math.max(width.toFloat() / w, height.toFloat() / h)
        }
        val rw = w * ratio
        val rh = h * ratio
        return floatArrayOf((width - rw) / 2, (height - rh) / 2, (width + rw) / 2, (height + rh) / 2)
    }

    companion object {
        private fun h264(w: Int, h: Int, fps: Int = 20, bitrate: Int = 2000000): ClusterProfile =
            ClusterProfile(w, h, fps, bitrate, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.DIRECT)

        @JvmStatic
        fun defaults(): ClusterProfile = h264(848, 480)

        @JvmStatic
        fun sevenInch(): ClusterProfile = ClusterProfile(
            1024, 600, 25, 2000000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.KCP
        )

        @JvmStatic
        fun jpeg43(): ClusterProfile = ClusterProfile(
            480, 272, 10, 1500000, 0, ClusterScale.FIT, ClusterCodec.JPEG, 80, ClusterTransport.DIRECT
        )

        @JvmStatic
        fun tailing43(): ClusterProfile = ClusterProfile(
            480, 272, 20, 1500000, 0, ClusterScale.FIT, ClusterCodec.JPEG, 80, ClusterTransport.TAILING_TCP
        )

        @JvmStatic
        fun zeeho62(): ClusterProfile = ClusterProfile(
            1024, 480, 25, 2500000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZEEHO_TCP
        )

        // ---- CarWithin android-v1.0.10 新增档（全量同步）----
        @JvmStatic
        fun zeehoAe5i(): ClusterProfile = ClusterProfile(
            1024, 600, 25, 3750000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZEEHO_TCP
        )

        @JvmStatic
        fun zeehoAe4i(): ClusterProfile = ClusterProfile(
            2048, 968, 25, 8000000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZEEHO_TCP
        )

        @JvmStatic
        fun zeehoSePlus(): ClusterProfile = ClusterProfile(
            800, 480, 25, 2500000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZEEHO_SE_PLUS_TCP
        )

        @JvmStatic
        fun zeehoAe2(): ClusterProfile = ClusterProfile(
            1024, 480, 25, 2500000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZEEHO_AE2_TCP
        )

        @JvmStatic
        fun easyConn(w: Int, h: Int, fps: Int, bitrate: Int): ClusterProfile = ClusterProfile(
            w, h, fps, bitrate, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.EASYCONN_TCP
        )

        @JvmStatic
        fun easyConn(w: Int, h: Int, fps: Int, bitrate: Int, t: ClusterTransport): ClusterProfile =
            ClusterProfile(w, h, fps, bitrate, 0, ClusterScale.FIT, ClusterCodec.H264, 80, t)

        private fun yunmo(w: Int, h: Int): ClusterProfile = ClusterProfile(
            w, h, 10, 1500000, 0, ClusterScale.FIT, ClusterCodec.JPEG, 80, ClusterTransport.YUNMO_TCP
        )

        @JvmStatic
        fun kove625x(): ClusterProfile = yunmo(640, 480)

        @JvmStatic
        fun moriniXCape1200(): ClusterProfile = yunmo(1024, 464)

        @JvmStatic
        fun shouqu43(): ClusterProfile = ClusterProfile(
            480, 208, 5, 1500000, 0, ClusterScale.FIT, ClusterCodec.JPEG, 65, ClusterTransport.SHOUQU_JPEG_TCP
        )

        @JvmStatic
        fun shouqu5Jpeg(): ClusterProfile = ClusterProfile(
            800, 480, 5, 1500000, 0, ClusterScale.FIT, ClusterCodec.JPEG, 65, ClusterTransport.SHOUQU_JPEG_TCP
        )

        @JvmStatic
        fun shouquSq(w: Int, h: Int): ClusterProfile = ClusterProfile(
            w, h, 20, if (w == 800) 320000 else 2000000, 0, ClusterScale.FIT,
            ClusterCodec.H264, 80, ClusterTransport.SHOUQU_SQ_TCP
        )

        @JvmStatic
        fun kove450RR(): ClusterProfile = ClusterProfile(
            640, 352, 30, 2000000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.KOVE_450RR_TCP
        )

        @JvmStatic
        fun kove800XHard(): ClusterProfile = ClusterProfile(
            592, 800, 30, 2500000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.KOVE_800X_EY_TCP
        )

        // ---- CarWithin main 1.1.0 新增档参数（与上游 StreamProfile 工厂一致）----
        @JvmStatic
        fun zeehoAe3(): ClusterProfile = ClusterProfile(
            1600, 770, 25, 6000000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZEEHO_TCP
        )

        @JvmStatic
        fun kove450RREasyConn(): ClusterProfile = ClusterProfile(
            640, 352, 30, 4194304, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.EASYCONN_BLE_TCP
        )

        @JvmStatic
        fun thinkerRide(w: Int, h: Int): ClusterProfile = ClusterProfile(
            w, h, 30, w * h * 3, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.THINKERRIDE_TCP
        )

        // ---- CarWithin android-v1.1.5 新增档参数（与上游 StreamProfile 工厂一致）----
        @JvmStatic
        fun rt250(): ClusterProfile = ClusterProfile(
            1024, 528, 24, 4194304, 0, ClusterScale.STRETCH, ClusterCodec.H264, 80, ClusterTransport.RT150E_TCP
        )

        /** 张雪 820R：1600×736 横屏，走独立 EYLink 镜像协议（11111）。 */
        @JvmStatic
        fun zxmoto820r(): ClusterProfile = ClusterProfile(
            1600, 736, 30, 4000000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZXMOTO_820R_TCP
        )

        /** 张雪 500RR 25/26 款共用 800×400；多一条 EY 消息通道（11113）做对时/激活。 */
        @JvmStatic
        fun zxmoto500rr(): ClusterProfile = ClusterProfile(
            800, 400, 30, 4000000, 0, ClusterScale.FIT, ClusterCodec.H264, 80, ClusterTransport.ZXMOTO_500RR_TCP
        )

        @JvmStatic
        fun intervalMs(fps: Int): Long = Math.round(1000.0 / fps.coerceIn(5, 30))
    }
}
