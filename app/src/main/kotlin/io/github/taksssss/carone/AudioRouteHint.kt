package io.github.taksssss.carone

/**
 * 蓝牙音频通道提示的标题与文案（纯逻辑可自测），对齐 CarMode 的 soundPath()。
 * 本地投屏和浏览器投屏都提醒；四家同一套引导句，差异只在路径最后一步。
 */
object AudioRouteHint {

    /** 短标题。 */
    const val TITLE = "车机蓝牙音频"

    /** 四家统一的动作引导句；各机型的具体差异放在 [path] 的最后一步。 */
    const val ACTION = "把音频输出切到车机蓝牙"

    /** 精确路径；未识别的档位给通用兜底。 */
    @JvmStatic
    fun path(mode: Int): String = when (mode) {
        VendorDetect.MODE_OPLUS -> "设置 → 声音与小布助手 → 关闭「互联通道传输音频」"
        VendorDetect.MODE_VIVO -> "设置 → 播报、声音与Jovi语音 → 使用蓝牙播放音频"
        VendorDetect.MODE_HONOR -> "设置 → 音频播放通道"
        VendorDetect.MODE_XIAOMI -> "设置 → 音频设置 → 音频输出"
        else -> "设置 → 蓝牙 → 点开车机设备，确认已打开「媒体音频」"
    }

    /** 正文 = 统一引导 + 换行 + 路径；路径恒在末尾，界面据此加粗。 */
    @JvmStatic
    fun body(mode: Int): String =
        "想让声音从车机蓝牙出来，请在投屏画面的车联设置里" + ACTION + "：\n" + path(mode)
}
