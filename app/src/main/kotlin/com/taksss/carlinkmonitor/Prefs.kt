package com.taksss.carlinkmonitor

import android.content.Context
import android.content.SharedPreferences

/**
 * 用户设置 —— 首页与设置页那几项，全部落 SharedPreferences。
 *
 * 为什么这些值要持久化：它们都是「用户对这台机器的偏好」，不是运行时状态。
 * 尤其是**方向**、**解码方式**与**调试模式** —— 每次打开都要重设一遍，
 * 那这个设置就等于没有。
 *
 * 默认值刻意选得安静：自动连接**关**（一打开就连会让人以为应用失控，而且连上之后
 * 返回键会弹菜单、退出要多按一次），调试模式关闭（正式用不该看见 HUD 和那排按钮），
 * 方向**横屏**（车机屏基本都是横的），解码用本地（延迟最低、链路最短），
 * 分辨率提示开启（第一次该说清楚）。
     *
     * **所有写入一律 `commit()` 同步落盘，不用 `apply()`**：`apply()` 只同步改内存、
     * 落盘扔给后台线程，用户改完设置**立刻**退出应用（返回桌面 / 划掉 Recent）时，
     * 后台那次写可能还没发生进程就没了 —— 下次启动读到的还是旧值（表现就是
     * 「退出去之前明明关掉了，再打开又变回默认」）。这些写入都发生在一次点击上，
     * 量微不足道；同步等这一下换来「改完就一定在」，比异步那点吞吐值得多。
     */
internal class Prefs(c: Context) {

    private val sp: SharedPreferences =
        c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 打开应用就自动开始连：省掉「打开 → 再点一下」。默认关。 */
    fun autoConnect(): Boolean = sp.getBoolean("autoConnect", false)

    fun setAutoConnect(v: Boolean) {
        sp.edit().putBoolean("autoConnect", v).commit()
    }

    /**
     * 连接模式：**自动连接 / 手动连接**，默认自动连接。
     *
     * 自动连接是 Car+ 在这一侧的标准路径 —— 把 CarlifeActivity 叫起来，它在
     * `127.0.0.1` 上开好七条端口，我们再连上去（本机回环，不涉及网络）。
     *
     * 手动连接走的是另一条路：本机不碰 Car+（`com.oplus.ocar` 只属于 ColorOS / 一加），
     * 而是作为车机侧去连**开着的车联网端口** —— 那可能是另一品牌的手机 / 平板，也可能是
     * 本机自己（用户自己打开车联、选「百度CarLife+ 无线连接」）。CarLife 的端口是分角色的
     * （手机侧 7240/8240/…，车机侧 7200/8200/…），手机侧监听、车机侧连接 —— 所以这一档
     * 要做的是「找到对端地址并连过去」，而不是自己守着端口等。地址靠本机回环、网关与
     * 网段扫描自动确定，见 [LanPeers]。
     */
    fun connMode(): Int {
        val v = sp.getInt("connMode", MODE_AUTO)
        return if (v == MODE_PEER) MODE_PEER else MODE_AUTO
    }

    fun setConnMode(v: Int) {
        sp.edit().putInt("connMode", if (v == MODE_PEER) MODE_PEER else MODE_AUTO).commit()
    }

    /**
     * 投屏方向：**只有横屏 / 竖屏两档，默认横屏**。
     *
     * 以前还有「自动」：等画面宽高出来再决定朝哪边转。它的问题不在判断本身，
     * 而在**时机** —— 尺寸要握手完才有，于是投屏页先进去、再转一次，用户看到的是
     * 「先横过去、再竖回来」。而屏幕方向本来是用户自己的决定，让他选一次更省事。
     *
     * 旧版本存过 `0 = 自动`：这里把所有非竖屏的值都当横屏，不需要写迁移代码。
     */
    fun orientation(): Int {
        val v = sp.getInt("orientation", ORIENT_LANDSCAPE)
        return if (v == ORIENT_PORTRAIT) ORIENT_PORTRAIT else ORIENT_LANDSCAPE
    }

    fun setOrientation(v: Int) {
        sp.edit().putInt("orientation", v).commit()
    }

    /**
     * 调试模式：默认**关**。
     *
     * 关掉时投屏页只有画面本身 —— HUD、那排按钮、日志入口都不出现，
     * 手滑的区域也全给 CarLife。需要看数字时在设置里打开。
     *
     * **默认关，但用户一旦打开就保持打开**：没有任何地方会把它自动置回 false，
     * 唯一的写入点是设置页那个开关（[setDebugMode]）。想改回来只能用户自己关。
     */
    fun debug(): Boolean = sp.getBoolean("debug", false)

    /**
     * 写调试开关。和本类其他 setter 一样用 `commit()`（理由见类文档）——
     * 默认关，但用户一旦打开就保持打开，没有任何别处会把它置回 false。
     */
    fun setDebug(v: Boolean) {
        sp.edit().putBoolean("debug", v).commit()
    }

    /** 用户勾过「以后不再提示」。 */
    fun hideResHint(): Boolean = sp.getBoolean("hideResHint", false)

    fun setHideResHint(v: Boolean) {
        sp.edit().putBoolean("hideResHint", v).commit()
    }

    /**
     * 「音频正走互联通道」这条提示被关掉了。
     *
     * 和分辨率提示分开存：两件事关不关完全是两回事，共用一个键的话
     * 关掉一个会把另一个也一起关掉。
     */
    fun hideAudioHint(): Boolean = sp.getBoolean("hideAudioHint", false)

    fun setHideAudioHint(v: Boolean) {
        sp.edit().putBoolean("hideAudioHint", v).commit()
    }

    /**
     * 「投屏不是 60 帧」这条提示被关掉了。
     *
     * 和另外两条分开存，理由同上。
     */
    fun hideFpsHint(): Boolean = sp.getBoolean("hideFpsHint", false)

    fun setHideFpsHint(v: Boolean) {
        sp.edit().putBoolean("hideFpsHint", v).commit()
    }

    /**
     * 上一次连接时投屏画面的真实分辨率。
     *
     * 没连的时候首页也要有个数可看 —— 显示「—」等于什么都没说，
     * 而「上次 1920×1080」至少让人知道这台 Car+ 会给多大的画面。
     */
    fun lastCastW(): Int = sp.getInt("lastCastW", 0)

    fun lastCastH(): Int = sp.getInt("lastCastH", 0)

    fun setLastCast(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        sp.edit().putInt("lastCastW", w).putInt("lastCastH", h).commit()
    }

    /** 上一次实测到的投屏帧率（0 = 还没测出来）。 */
    fun lastFps(): Int = sp.getInt("lastFps", 0)

    fun setLastFps(v: Int) {
        if (v <= 0) {
            return
        }
        sp.edit().putInt("lastFps", v).commit()
    }

    /**
     * 解码方式：**默认本地 MediaCodec**。
     *
     * 本地解码是这条链路的基准线：没有播放器时间轴、没有渲染器排队，解完立刻上屏，
     * 延迟最低。media3 更顺滑（自带时间轴与丢帧/追赶策略），代价是多一层排队。
     */
    fun decoder(): Int =
        if (sp.getInt("decoder", DECODER_LOCAL) == DECODER_M3) DECODER_M3 else DECODER_LOCAL

    fun setDecoder(v: Int) {
        sp.edit().putInt("decoder", if (v == DECODER_M3) DECODER_M3 else DECODER_LOCAL).commit()
    }

    /** 画面适配：[FIT_FIT] 适应 / [FIT_STRETCH] 拉伸。 */
    fun fit(): Int {
        // 兼容旧键：早期存的是 boolean "fill"（填满=等比裁切），读到它按「拉伸」处理。
        if (sp.contains("fit")) {
            return if (sp.getInt("fit", FIT_FIT) == FIT_STRETCH) FIT_STRETCH else FIT_FIT
        }
        return if (sp.getBoolean("fill", false)) FIT_STRETCH else FIT_FIT
    }

    fun setFit(v: Int) {
        sp.edit().putInt("fit", if (v == FIT_STRETCH) FIT_STRETCH else FIT_FIT).commit()
    }

    /**
     * 画中画：离开应用时要不要把小窗留在桌面上。**默认开**。
     *
     * 开：投屏会话活着时按返回 / 按 Home 缩成浮窗接着播。
     * 关：直接回桌面，会话照样保留、通知照样在，只是不再有那个小窗 ——
     * 有人嫌浮窗挡路（车机前台常常是导航），需要它干脆不出现。
     */
    fun pip(): Boolean = sp.getBoolean("pip", true)

    fun setPip(v: Boolean) {
        sp.edit().putBoolean("pip", v).commit()
    }

    /**
     * 上次上学到的「Car+ 自有分辨率档位」（宽, 高）；0 = 没学过。
     *
     * Car+ 的分辨率设置有两档语义：
     * ```
     *   默认档位 → 听车机的，用 0x18007 里报的屏幕分辨率
     *   手动档位 → 坚持自己那个，并在车机上弹「需要确认修改分辨率」
     * ```
     * 手动档位时我们只能跟着它走。这个值就是「跟着走」的记忆：存下来的话，
     * 重开应用 / 重新点「开始连接」都直接报它，不再拿屏幕尺寸去撞一次、
     * 也不再弹那个点不动的框。「开始连接」不清这份记忆（清了就会出现「关掉应用
     * 再连又回到自适应」）；想重新按屏幕试探就走「重连」，那条路会调
     * `link.relearnSize()` 把它清掉。
     */
    fun peerW(): Int = sp.getInt("peerW", 0)

    fun peerH(): Int = sp.getInt("peerH", 0)

    /**
     * 「跟随车联设定」现在是**正在生效**，还是只留着一份历史值？
     *
     * 「学到的档位」和「当前是否用它」是两件事。若 `relearnSize()` 连 w/h 一起清，
     * 选过一次「按屏幕尺寸协商」之后下拉框里就永远写着「跟随车联设定（还没学到）」——
     * 明明上一秒还在跟着它。所以 w/h 作为**历史值**一直留着（只有学到新的才覆盖），
     * 是否生效看这一位。
     */
    fun peerActive(): Boolean = sp.getBoolean("peerActive", false)

    /** 只把档位记成「不生效」（用户选了「按屏幕尺寸协商」）：尺寸本身留着，随时能选回来。 */
    fun setPeerProfile(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            sp.edit().putInt("peerW", w).putInt("peerH", h)
                .putBoolean("peerActive", true).commit()
        } else {
            // 只是「不再跟随」：档位本身留着，好让下拉框还能把它列出来让用户选回去
            sp.edit().putBoolean("peerActive", false).commit()
        }
    }

    /**
     * 投屏画面尺寸：**按屏幕尺寸协商**（不限制长宽）还是**按屏幕尺寸缩放**（最长边 1920）。
     *
     * `-1` = 用户没选过 —— 这时由链路按「对端是谁」决定默认值：
     * ```
     *   本机自己（127.0.0.1 / 自动连接） → 协商，不限制长宽
     *   局域网里另一台设备               → 缩放到最长边 1920（对端不一定编得动车机屏尺寸）
     * ```
     * 用户一旦自己选过，就一直沿用他的选择，不再按对端推断。
     */
    fun sizeMode(): Int {
        val v = sp.getInt("sizeMode", SIZE_UNSET)
        return if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
    }

    /** `-1` 写回「没选过」，让默认推断重新生效。 */
    fun setSizeMode(v: Int) {
        val nv = if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
        sp.edit().putInt("sizeMode", nv).commit()
    }

    /**
     * 亮暗主题：**默认跟随系统**。
     *
     * 两套都做了：白天在车上看亮色更清楚，晚上深色更安静 —— 交给系统日夜切换
     * 最省事，想固定的再在设置里锁死。
     */
    fun themeMode(): Int {
        val v = sp.getInt("themeMode", THEME_AUTO)
        return if (v == THEME_LIGHT || v == THEME_DARK) v else THEME_AUTO
    }

    fun setThemeMode(v: Int) {
        sp.edit().putInt("themeMode", if (v == THEME_LIGHT || v == THEME_DARK) v else THEME_AUTO)
            .commit()
    }

    companion object {
        /**
         * 投屏方向：强制横屏（正反都接受）。**默认值**。
         *
         * 1 = 历史存值，别改：旧版本按 0/1/2 存过「自动/横屏/竖屏」，
         * 改数字等于把所有老用户的设置整体错位一档（见 [orientation]）。
         */
        const val ORIENT_LANDSCAPE = 1

        /** 投屏方向：强制竖屏。 */
        const val ORIENT_PORTRAIT = 2

        /** 解码方式：本地 MediaCodec（默认）。 */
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

        /** 连接模式：自动连接（拉起 Car+ 并连本机端口，默认）。 */
        const val MODE_AUTO = 0

        /** 连接模式：手动连接（不碰 Car+，主动去连开着的车联：本机自己或另一台设备）。 */
        const val MODE_PEER = 1

        /**
         * 投屏画面尺寸档。值定义在 [EncodeSize] 里（那一层不依赖 Android，链路和自测都要用），
         * 这里只给界面层留一套同名常量，省得到处写 `EncodeSize.SIZE_xxx`。
         */
        const val SIZE_UNSET = EncodeSize.SIZE_UNSET

        /** 投屏画面尺寸：按屏幕尺寸协商，不限制长宽。 */
        const val SIZE_SCREEN = EncodeSize.SIZE_SCREEN

        /** 投屏画面尺寸：按屏幕尺寸缩放，最长边压到 1920。 */
        const val SIZE_SCALED = EncodeSize.SIZE_SCALED

        /** 「按屏幕尺寸缩放」那一档的长边上限（CarLife 的经典档位）。 */
        const val SCALE_LONG_EDGE = EncodeSize.SCALE_LONG_EDGE

        /** 偏好文件名。全工程只此一份 —— [DbgApp] 也走这里，别再硬编码一遍。 */
        const val FILE = "cldbg-prefs"

        /**
         * 不建 [Prefs] 实例读一次调试开关（[DbgApp] 用）。
         *
         * 为什么要有这个静态入口：Application.onCreate 是进程内最早能读偏好的时机，
         * 那时还没有 Context 语义上的 Activity。以前 [DbgApp] 自己
         * `getSharedPreferences("cldbg-prefs", ...)` 硬编码文件名 —— 一旦哪边改了名，
         * 两边读的就是不同文件，进程重启后调试模式看起来「自己关了」，而
         * [DbgActivity.boot] 里那次校准读的还是对的，现象会变成「时好时坏」。
         * 抽出来只有一个真相来源。
         */
        @JvmStatic
        fun debugOf(c: Context): Boolean =
            c.applicationContext
                .getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getBoolean("debug", false)

        @JvmStatic
        fun orientationName(v: Int): String =
            if (v == ORIENT_PORTRAIT) "竖屏" else "横屏"

        @JvmStatic
        /**
         * 界面上的名字。不带解释性括号，media3 首字母大写：
         * 设置页那一行和下拉框用的是同一个名字，改一处就得一起改。
         * 日志里仍写 `media3`（[DbgActivity.engineName]），那是给排障看的引擎名。
         */
        fun decoderName(v: Int): String = if (v == DECODER_M3) "Media3解码" else "本地解码"

        @JvmStatic
        fun fitName(v: Int): String = if (v == FIT_STRETCH) "拉伸" else "适应"

        @JvmStatic
        fun themeName(v: Int): String = when (v) {
            THEME_LIGHT -> "亮色"
            THEME_DARK -> "暗色"
            else -> "跟随系统"
        }

        /** 设置页那一行和下拉框共用这一个名字，改一处就得一起改。 */
        @JvmStatic
        fun connModeName(v: Int): String = if (v == MODE_PEER) "手动连接" else "自动连接"
    }
}
