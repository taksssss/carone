package com.taksss.carlinkmonitor

/**
 * PC 端自测用的日志替身 —— 真正的 AppLog 依赖 `android.util.Log`，
 * 在桌面上跑不了（android.jar 里全是抛 `Stub!` 的空壳）。
 *
 * 这个替身让纯逻辑类（AvcStream / CarlifePlusLink / Aes / Pb …）可以直接在 JDK 上跑。
 * 签名与真身保持一致，调用点一行都不用改。
 */
object AppLog {

    fun interface Listener {
        fun onLine(line: String)
    }

    @JvmStatic
    fun setListener(l: Listener?) {
    }

    @JvmStatic
    fun i(tag: String, msg: String) {
    }

    @JvmStatic
    fun w(tag: String, msg: String) {
    }

    @JvmStatic
    fun e(tag: String, msg: String, t: Throwable?) {
    }

    @JvmStatic
    fun dump(): String = ""

    @JvmStatic
    fun tail(n: Int): String = ""

    @JvmStatic
    fun clear() {
    }
}
