package com.taksss.carlinkmonitor

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import java.util.Locale

/**
 * 挑 H.264 解码器 —— 策略照搬 media3 的 `MediaCodecUtil`，只是不引入那个依赖。
 *
 * **为什么必须自己挑**：`MediaCodec.createDecoderByType("video/avc")` 由系统
 * 随手返回「第一个能用的」，它经常是
 * `OMX.google.h264.decoder`（纯软件、CPU 软解）或某个老的 32 位兼容解码器。
 * 在 ColorOS 17 这类新系统上，软解 1080p 会发热掉帧，而 32 位解码器在某些机型上
 * 干脆出黑帧。所以必须显式按「硬件 + Codec2 + 厂商」排序后再按名字创建。
 *
 * 排序权重（与 media3 的思路一致）：
 * 1. **硬件加速** [MediaCodecInfo.isHardwareAccelerated] —— 决定性的；
 * 2. **非纯软件** [MediaCodecInfo.isSoftwareOnly] —— 纯软件的排最后；
 * 3. **Codec2**（名字以 `c2.` 开头）—— Codec2 是 Android 10 之后的正规通路，
 *    跑在独立的 64 位 codec 进程里，稳定性和并发都优于老的 `OMX.` 通路；
 * 4. **厂商解码器**（qti / qcom / exynos / mtk / hisi …）—— 高通/联发科的硬件解码器
 *    通常比 AOSP 参考实现快，且支持低延迟模式。
 *
 * 别名（[MediaCodecInfo.isAlias]）一律排除：别名只是同一个解码器的另一个名字，
 * 按别名创建会拿到重复实例。
 */
object CodecPicker {

    private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    /** 各家的硬件解码器名字前缀。命中 +50，同级里优先选厂商实现。 */
    private val VENDOR_MARKS = arrayOf(
        "qti", "qcom", "exynos", "mtk", "mediatek", "hisi", "kirin",
        "amlogic", "nvidia", "intel", "mali", "samsung", "oplus"
    )

    @Volatile
    private var chosen: String? = null

    @Volatile
    private var chosenHw = false

    @Volatile
    private var chosenDesc = "not picked"

    /** 一个候选解码器及它的评分。 */
    class Cand(
        @JvmField val name: String,
        @JvmField val hardware: Boolean,
        @JvmField val softwareOnly: Boolean,
        @JvmField val codec2: Boolean,
        @JvmField val score: Int
    ) {
        override fun toString(): String {
            val sb = StringBuilder(name)
            sb.append(if (hardware) " [hw]" else " [sw]")
            if (codec2) {
                sb.append(" [Codec2]")
            }
            if (softwareOnly) {
                sb.append(" [sw-only]")
            }
            sb.append(" score=").append(score)
            return sb.toString()
        }
    }

    /**
     * 评分：纯逻辑，可离线自测。
     *
     * @param hardware     `isHardwareAccelerated()`
     * @param softwareOnly `isSoftwareOnly()`
     * @param name         解码器名字（用来判 Codec2 / 厂商）
     */
    @JvmStatic
    fun score(hardware: Boolean, softwareOnly: Boolean, name: String?): Int {
        var s = 0
        if (hardware && !softwareOnly) {
            s += 1000
        }
        if (softwareOnly) {
            s -= 500
        }
        if (isCodec2(name)) {
            s += 200
        }
        if (isVendor(name)) {
            s += 50
        }
        return s
    }

    @JvmStatic
    fun isCodec2(name: String?): Boolean =
        name != null && (name.startsWith("c2.") || name.contains(".c2."))

    @JvmStatic
    fun isVendor(name: String?): Boolean {
        if (name == null) {
            return false
        }
        val lower = name.lowercase(Locale.ROOT)
        return VENDOR_MARKS.any { lower.contains(it) }
    }

    /** 列出所有能解 H.264 的解码器，按分数从高到低。 */
    @JvmStatic
    fun ranked(): List<Cand> {
        val out = ArrayList<Cand>()
        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder && supports(info)) {
                    val hw = info.isHardwareAccelerated
                    val sw = info.isSoftwareOnly
                    val n = info.name
                    out.add(Cand(n, hw, sw, isCodec2(n), score(hw, sw, n)))
                }
            }
        } catch (e: Throwable) {
            AppLog.e("DEC", "Failed to enumerate decoders", e)
        }
        out.sortWith { a, b -> b.score.compareTo(a.score) }
        return out
    }

    private fun supports(info: MediaCodecInfo): Boolean {
        try {
            val types = info.supportedTypes ?: return false
            for (t in types) {
                if (MIME.equals(t, ignoreCase = true)) {
                    return !info.isAlias
                }
            }
        } catch (ignored: Throwable) {
        }
        return false
    }

    /**
     * 选中一个解码器名字；返回 null 表示枚举失败（调用方退回
     * `createDecoderByType`）。
     */
    @JvmStatic
    @Synchronized
    fun pick(): String? {
        chosen?.let { return it }
        val all = ranked()
        if (all.isEmpty()) {
            AppLog.w("DEC", "No H.264 decoder listed by the system, falling back to createDecoderByType")
            return null
        }
        var best = all[0]
        // 只要有一个硬件解码器就绝不用纯软件的 —— 软解 1080p 会直接把手机烤热
        val hw = all.firstOrNull { it.hardware && !it.softwareOnly }
        if (hw != null) {
            best = hw
        }
        chosen = best.name
        chosenHw = best.hardware && !best.softwareOnly
        chosenDesc = best.toString()
        return chosen
    }

    /** 选中结果（给 HUD / 日志用）。 */
    @JvmStatic
    fun chosenDesc(): String = chosenDesc

    /** 短名字 + 硬/软标记，给 HUD 一行显示用（还没选时返回 null）。 */
    @JvmStatic
    fun chosenShort(): String? {
        val n = chosen ?: return null
        return n + (if (chosenHw) " (hw)" else " (sw)")
    }

    /** 把所有候选打一遍日志 —— 出问题时一眼看出「到底有没有硬件解码器」。 */
    @JvmStatic
    fun report() {
        val all = ranked()
        if (all.isEmpty()) {
            AppLog.w("DEC", "Decoder list is empty (does this device have any H.264 decoder?)")
            return
        }
        val sb = StringBuilder("Decoder candidates (by score):")
        for (c in all) {
            sb.append("\n    ").append(c)
        }
        AppLog.i("DEC", sb.toString())
        val abi = if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) {
            "none (32-bit only)"
        } else {
            Build.SUPPORTED_64_BIT_ABIS.joinToString(",")
        }
        AppLog.i(
            "DEC", "Process ABI: " + Build.SUPPORTED_ABIS[0] +
                " | 64-bit ABIs supported by the system: " + abi
        )
        if (!all[0].hardware) {
            AppLog.w(
                "DEC", "★ No hardware decoder available - software decoding only, " +
                    "1080p will heat up and drop frames (CarLife video is H.264 High profile)"
            )
        }
    }

    /** 当前选中的解码器是否真的是硬件实现（仅用于日志措辞）。 */
    @JvmStatic
    fun chosenIsHardware(): Boolean = chosenHw
}
