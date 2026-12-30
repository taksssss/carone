package com.taksssss.carone

/**
 * 仪表型号的品牌-车型二级分组，顺序与 CarWithin android 1.2.1 MainActivity.instrumentBrands 对齐
 * （同一份数据在 iOS 输出菜单里的顺序）。16 个品牌 / 72 个型号，与 [ClusterModel] 一一对应。
 *
 * 只做展示：型号的内存序号（ordinal）是持久化编号，保持不变；这里仅改“按什么顺序、分几级”显示。
 * SPDX AGPL-3.0-only。纯逻辑，PC 自测可直接验证。
 */
internal object ClusterBrands {
    data class Brand(val name: String, val models: List<ClusterModel>)

    @JvmStatic
    val brands: List<Brand> = listOf(
        Brand("九号", listOf(
            ClusterModel.NINEBOT_JPEG43, ClusterModel.NINEBOT_FIVE, ClusterModel.NINEBOT_SEVEN)),
        Brand("台铃", listOf(ClusterModel.TAILING, ClusterModel.TAILING_SEVEN)),
        Brand("极核", listOf(
            ClusterModel.ZEEHO, ClusterModel.ZEEHO_AE5I, ClusterModel.ZEEHO_SEPLUS,
            ClusterModel.ZEEHO_AE2, ClusterModel.ZEEHO_AE4I, ClusterModel.ZEEHO_AE6, ClusterModel.ZEEHO_AE3)),
        Brand("春风", listOf(
            ClusterModel.CFMOTO_5, ClusterModel.CFMOTO_62, ClusterModel.CFMOTO_700MT,
            ClusterModel.CFMOTO_800MT, ClusterModel.CFMOTO_800MTX, ClusterModel.CFMOTO_675SRR,
            ClusterModel.CFMOTO_500SR, ClusterModel.CFMOTO_450MT, ClusterModel.CFMOTO_450NK,
            ClusterModel.CFMOTO_675NK, ClusterModel.CFMOTO_800NK_ADVANCED)),
        Brand("本田", listOf(
            ClusterModel.HONDA_NS150LA, ClusterModel.HONDA_NS125LA, ClusterModel.HONDA_NS150GX,
            ClusterModel.HONDA_NWG150, ClusterModel.HONDA_NWZ150, ClusterModel.HONDA_NWF150,
            ClusterModel.WUYANG_NWT150_PRO_2025)),
        Brand("赛科龙", listOf(
            ClusterModel.ZONGSHEN_RT150E, ClusterModel.ZONGSHEN_RT250, ClusterModel.ZONGSHEN_RC401)),
        Brand("贝纳利", listOf(
            ClusterModel.BENELLI_TRK, ClusterModel.BENELLI_552X_2024,
            ClusterModel.BENELLI_552X_2024_TEST2, ClusterModel.BENELLI_552X_2025,
            ClusterModel.BENELLI_552X_2026)),
        Brand("高金", listOf(ClusterModel.GAOKIN_STORR500)),
        Brand("无极", listOf(
            ClusterModel.VOGE_250RR, ClusterModel.VOGE_DS625X_2026, ClusterModel.VOGE_DS800X,
            ClusterModel.VOGE_SR150C, ClusterModel.VOGE_SR250GT)),
        Brand("升仕", listOf(
            ClusterModel.ZONTES_150D, ClusterModel.ZONTES_368E, ClusterModel.ZONTES_368G,
            ClusterModel.ZONTES_703RR)),
        Brand("豪爵", listOf(ClusterModel.HAOJUE_UFR150_VVL)),
        Brand("钱江", listOf(
            ClusterModel.QJ_SRT550, ClusterModel.QJ_SAISA_450, ClusterModel.QJ_SAISA_550_ES,
            ClusterModel.QJ_SAI_600_RS, ClusterModel.QJ_XIAO_600_2024)),
        Brand("首驱", listOf(
            ClusterModel.SHOUQU_43, ClusterModel.SHOUQU_FIVE, ClusterModel.SHOUQU_FIVE_JPEG,
            ClusterModel.SHOUQU_62)),
        Brand("张雪", listOf(
            ClusterModel.ZXMOTO_820R, ClusterModel.ZXMOTO_500RR_2025, ClusterModel.ZXMOTO_500RR_2026)),
        Brand("凯越", listOf(
            ClusterModel.KOVE_625X, ClusterModel.KOVE_450RR_MAN1, ClusterModel.KOVE_450R_2024,
            ClusterModel.KOVE_450RR, ClusterModel.KOVE_450RR_HP, ClusterModel.KOVE_450R,
            ClusterModel.KOVE_450_RALLY, ClusterModel.KOVE_800X, ClusterModel.KOVE_800X_HARD,
            ClusterModel.KOVE_800X_TRAVEL_2023)),
        Brand("摩托莫里尼", listOf(ClusterModel.MORINI_XCAPE)),
    )

    /** 型号所属的分组下标；找不到（不该发生）时返回 -1。 */
    @JvmStatic
    fun brandIndexOf(model: ClusterModel): Int =
        brands.indexOfFirst { model in it.models }

    /** 型号在其分组内的下标；找不到返回 -1。 */
    @JvmStatic
    fun modelIndexOf(brandIndex: Int, model: ClusterModel): Int =
        if (brandIndex in brands.indices) brands[brandIndex].models.indexOf(model) else -1

    /** 展开态初始化：当前选中的型号所属品牌，找不到时默认展开第一个。 */
    @JvmStatic
    fun initialBrandIndex(model: ClusterModel): Int {
        val i = brandIndexOf(model)
        return if (i >= 0) i else 0
    }
}
