package com.taksssss.carone

/**
 * 浏览器投屏页媒体控制中心的按键映射纯逻辑（不碰 JS / Activity），便于自测。
 *
 * 网页用 navigator.mediaSession 接管系统媒体控制中心，方控/通知栏按播放暂停等键时，
 * 网页把动作名通过 WS 发 `MK <code>` 给 CarOne。CarOne 端：
 *   31/32 → 0x18028 MODULE_CONTROL 恢复/暂停音乐模块（不是 0x68008 硬键）
 *   33    → 内部「播放/暂停切换」，由 0x10026 的音乐模块状态判方向
 *   15/16 → 0x68008 硬键上一曲/下一曲
 * 旧网页缓存可能还在发 85/86/87/88/126/127，parse() 兼容翻译，避免刷新前一直失效。
 */
internal object BrowserMediaKey {

    /** MK 命令前缀（空格分隔，比 JSON 解析轻）。 */
    const val CMD = "MK "

    /** 网页 seekbar 拖到新位置：`SK <毫秒>` → 0x30005。 */
    const val SEEK_CMD = "SK "

    /**
     * 系统媒体会话仲裁（纯控制帧，网页侧 BrowserPage.kt 同步）：
     * YMS = 新页面握手后让旧页面让出媒体会话（停静音锚点、注销方控 handler）；
     * RMS = 持有方断开后让存活页面重新接管。两者都不影响画面/音频，只管系统卡片。
     */
    const val MEDIA_YIELD = "YMS"
    const val MEDIA_RECLAIM = "RMS"

    /** 静音锚点未真正 playing 时的退避重试延迟（毫秒），成功即停。 */
    val anchorRetryDelaysMs: IntArray
        get() = intArrayOf(600, 1200, 2400, 4000)

    // 与 CarlifeTouch.KEY_MEDIA_* 一致；网页侧内嵌的键码必须同步（见 BrowserPage.kt）。
    const val PLAY = 31            // 0x18028 music module status=1
    const val PAUSE = 32           // 0x18028 music module status=0
    const val STOP = 32            // CarLife 没有独立 Stop，暂停/停止共用
    const val NEXT = 16            // KEYCODE_Seek_Add（0x68008）
    const val PREVIOUS = 15        // KEYCODE_Seek_Sub（0x68008）
    const val PLAY_PAUSE = 33      // 内部切换码，不上 0x68008；由车机按 0x10026 判方向

    // 旧版网页误用了 Android KeyEvent 码，收到后翻译到新码。
    private const val LEGACY_PLAY_PAUSE = 85
    private const val LEGACY_STOP = 86
    private const val LEGACY_NEXT = 87
    private const val LEGACY_PREVIOUS = 88
    private const val LEGACY_PLAY = 126
    private const val LEGACY_PAUSE = 127

    /**
     * Media Session action 名 → 键码。未知动作返回 -1（忽略）。
     * Web Media Session 标准 action：play / pause / stop / nexttrack / previoustrack /
     * playpause；seekto 等这里不支持。
     */
    @JvmStatic
    fun actionToKey(action: String): Int = when (action) {
        "play" -> PLAY
        "pause" -> PAUSE
        "stop" -> STOP
        "nexttrack" -> NEXT
        "previoustrack" -> PREVIOUS
        "playpause" -> PLAY_PAUSE
        else -> -1
    }

    /** 解析 `MK <code>`，返回内部键码；非本命令或非法码返回 -1。 */
    @JvmStatic
    fun parse(s: String): Int {
        if (!s.startsWith(CMD)) {
            return -1
        }
        val code = s.substring(CMD.length).trim().toIntOrNull() ?: return -1
        return canonical(code)
    }

    /** 解析 `SK <毫秒>`；负数/非数字返回 -1。 */
    @JvmStatic
    fun parseSeek(s: String): Int {
        if (!s.startsWith(SEEK_CMD)) {
            return -1
        }
        val ms = s.substring(SEEK_CMD.length).trim().toLongOrNull() ?: return -1
        return if (ms < 0 || ms > Int.MAX_VALUE) -1 else ms.toInt()
    }

    /** 是否合法（或可翻译）的媒体键码。 */
    @JvmStatic
    fun valid(code: Int): Boolean = canonical(code) >= 0

    /** 只接受已知的媒体键，避免网页发任意码穿透到硬键通道；旧码翻译到新码。 */
    @JvmStatic
    fun canonical(code: Int): Int = when (code) {
        PLAY, PAUSE, STOP, NEXT, PREVIOUS, PLAY_PAUSE -> code
        LEGACY_PLAY -> PLAY
        LEGACY_PAUSE -> PAUSE
        LEGACY_STOP -> STOP
        LEGACY_NEXT -> NEXT
        LEGACY_PREVIOUS -> PREVIOUS
        LEGACY_PLAY_PAUSE -> PLAY_PAUSE
        else -> -1
    }
}
