package io.github.taksssss.carone

import java.util.Locale

/**
 * 连接档位纯逻辑（不依赖 Android 类，可进 build-test 自测）：模式值 + 按厂商猜档位。
 * Prefs 与 CarPlusLauncher 共用这里的值避免漂移；猜档仅在从未手动选过时用一次。
 */
object VendorDetect {

    /** OPPO / 一加 / 真我：拉 Car+ 车联。值是落盘契约，固定不变。 */
    const val MODE_OPLUS = 0

    /** 手动连接：本机作为车机侧去连开着的 CarLife 端口。 */
    const val MODE_PEER = 1

    /** 小米 / 红米 / POCO：拉 CarWith。 */
    const val MODE_XIAOMI = 2

    /** vivo / iQOO：拉 Jovi InCar。 */
    const val MODE_VIVO = 3

    /** 荣耀：拉 com.hihonor.auto；值与 CarMode 的 SourceProfile.HONOR 对齐（4=HONOR）。 */
    const val MODE_HONOR = 4

    /** 按厂商猜档位：manufacturer + brand 小写后 contains 匹配；识别不了返回 null（保持默认 OPPO）。 */
    @JvmStatic
    fun detect(manufacturer: String?, brand: String?): Int? {
        val s = ((manufacturer ?: "") + " " + (brand ?: "")).lowercase(Locale.ROOT)
        return when {
            s.contains("honor") -> MODE_HONOR
            s.contains("xiaomi") || s.contains("redmi") || s.contains("poco") -> MODE_XIAOMI
            s.contains("vivo") || s.contains("iqoo") -> MODE_VIVO
            s.contains("oppo") || s.contains("oneplus") || s.contains("realme") -> MODE_OPLUS
            else -> null
        }
    }
}
