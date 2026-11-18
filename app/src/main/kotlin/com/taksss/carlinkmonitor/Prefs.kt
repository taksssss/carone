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
 * 默认值刻意选得安静：打开应用即连接**关**（一打开就连会让人以为应用失控，而且连上之后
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

    private val sp: SharedPreferences = open(c)

    /** 打开应用就自动开始连：省掉「打开 → 再点一下」。默认关。 */
    fun autoConnect(): Boolean = sp.getBoolean("autoConnect", false)

    fun setAutoConnect(v: Boolean) {
        sp.edit().putBoolean("autoConnect", v).commit()
    }

    /**
     * 连接方式：**OPPO、一加、真我 / 手动连接**，默认第一档。
     *
     * 第一档（[MODE_OPLUS]）是这几家的标准路径：它们的系统里都装着 OPPO 的「Car+ 车联」
     * （`com.oplus.ocar`，realme UI 底子是 ColorOS，所以同样有）。把 CarlifeActivity 叫起来，
     * 它在 `127.0.0.1` 上开好七条端口，我们再连上去（本机回环，不涉及网络）。
     *
     * **界面为什么按品牌写、不叫「自动连接」**：这一档能不能用，只取决于本机有没有
     * `com.oplus.ocar`。叫「自动连接」听起来像「什么手机都行」，连不上时用户分不清是自己
     * 机型不对还是别处出了问题；写成品牌名，一眼就知道适用范围，也给以后加别的品牌留下位置
     * （加一档 = 加一个常量 + [connMode] 白名单放行 + [connModeName] 补分支 +
     * 下拉框数组加一项；链路那边只关心「是不是手动」，见 `CarlifePlusLink.setPeerMode`）。
     *
     * 手动连接走的是另一条路：本机不碰 Car+，而是作为车机侧去连**开着的车联网端口** ——
     * 那可能是别的品牌的手机 / 平板，也可能是本机自己（用户自己打开车联、
     * 选「百度CarLife+ 无线连接」）。CarLife 的端口是分角色的（手机侧 7240/8240/…，
     * 车机侧 7200/8200/…），手机侧监听、车机侧连接 —— 所以这一档要做的是「找到对端地址
     * 并连过去」，而不是自己守着端口等。地址靠本机回环、网关与网段扫描自动确定，见 [LanPeers]。
     */
    fun connMode(): Int = when (val v = sp.getInt("connMode", MODE_OPLUS)) {
        MODE_PEER -> MODE_PEER
        // 未知值（降级安装、以后删掉的档位）一律回到默认档，不要停在「什么都不匹配」上
        else -> MODE_OPLUS
    }

    fun setConnMode(v: Int) {
        sp.edit().putInt("connMode", if (v == MODE_PEER) MODE_PEER else MODE_OPLUS).commit()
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

    /**
     * 本机自连时也由本应用放音频（**调试用**，默认关）。
     *
     * 正常情况下本机自连不碰音频：音频本来就在同一台机器里，再解一遍既多余又会和车机
     * 自己的输出打架。这条只给调试模式下的「我想验证一下音频链路」用 ——
     * 打开后本机自连也走解码播放，那条强制提醒随之不再弹。
     */
    fun localAudio(): Boolean = sp.getBoolean("localAudio", false)

    fun setLocalAudio(v: Boolean) {
        sp.edit().putBoolean("localAudio", v).commit()
    }

    /**
     * 输出方式：`false` = 投屏画面（默认），`true` = 浏览器模式。
     *
     * 浏览器模式下本机不再显示投屏画面，改成起一个 HTTP 服务，让车机上的浏览器
     * 打开一个地址就能看画面、能点。开关本身不改变链路 —— 解码、音频、触摸回注
     * 全都照旧，只是画面多走一路 MJPEG 出去。
     */
    fun browserMode(): Boolean = sp.getBoolean("browserMode", false)

    fun setBrowserMode(v: Boolean) {
        sp.edit().putBoolean("browserMode", v).commit()
    }

    /**
     * **HTTPS** 端口。默认 5679，避开 CarLife 自己那七个端口。
     *
     * 和 [browserHttpPort] 分成两个口是必须的：同一个端口上既要认 TLS 又要认明文，
     * 只能靠「读首字节再分流」——那条路要自己包 TLS（试过 SSLEngine，真机必挂）。
     * 分成两个端口之后，**两条链路各说各的语言**，https 那一条可以完全交给平台的
     * SSLServerSocket。
     */
    fun browserPort(): Int = sp.getInt("browserPort", WebBridge.DEFAULT_PORT)

    fun setBrowserPort(v: Int) {
        sp.edit().putInt("browserPort", v).commit()
    }

    /**
     * **HTTP（明文）** 端口。默认 5678。不能和 [browserPort] 相同。
     *
     * 这条口只服务两种人：车机浏览器进不了 https（Tesla），或者用户自己关掉了
     * 「HTTP 自动跳转 HTTPS」。其余情况它只回一条 307，跳到 [browserPort]。
     */
    fun browserHttpPort(): Int = sp.getInt("browserHttpPort", WebBridge.DEFAULT_HTTP_PORT)

    fun setBrowserHttpPort(v: Int) {
        sp.edit().putInt("browserHttpPort", v).commit()
    }

    /**
     * 明文页面（http）用图片显示画面时的帧率。默认 **15**（wheelplay 的默认值）。
     *
     * 图片是没有帧间预测的，15fps 已经够看导航、点按钮；再往上码率和 CPU 都吃紧。
     * 允许 10 / 15 / 20 / 30 四档（界面上暂时不暴露，先用默认值）。
     */
    fun browserImageFps(): Int = sp.getInt("browserImageFps", 15).coerceIn(5, 30)

    /** 图片质量（JPEG 0~100）。默认 70：再高码率翻倍，再低文字发虚。 */
    fun browserImageQuality(): Int = sp.getInt("browserImageQuality", 70).coerceIn(30, 95)

    /**
     * Tesla 兼容：把可配置的固定地址变成本机地址，车机浏览器照常走 https 打开。
     *
     * 为什么是「本机地址」而不是转发：车机浏览器只认这个固定地址，而手机的
     * 热点网段是 192.168.x.x —— 让它也属于本机，监听 0.0.0.0 的服务就自然能收到。
     * 见 [TeslaVpnService]。
     */
    fun teslaCompat(): Boolean = sp.getBoolean("teslaCompat", false)

    /**
     * Tesla 兼容用的访问地址。默认 `6.6.6.6`（Tesla 车机固定访问它）。
     *
     * 可改：有的车机认的是别的地址，或者家里的网络里 6.6.6.6 已经被占用。
     * 改完要重建 tun —— 见 `TeslaVpnService.start`。
     */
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
     * 明文 `http://` 请求要不要自动跳到 `https://`。**默认开**。
     *
     * 开着的时候，同一个端口上收到明文的 `GET` 会回一条 307 —— 用户少打一个 s
     * 也不会撞墙。关掉是给「车机浏览器进不了 https」那种情况留的：这时明文请求
     * 直接以明文服务，页面拿不到 WebCodecs，画面自己改走 WebRTC。
     *
     * **Tesla 兼容打开时这一项必须关**（见 [com.taksss.carlinkmonitor.TeslaVpnService]
     * 那条链路只跑明文），所以界面上它会被强制关掉且点不动 —— 但存的仍然是用户
     * 的选择，关掉 Tesla 之后自动恢复。
     */
    fun httpRedirect(): Boolean = sp.getBoolean("httpRedirect", true)

    fun setHttpRedirect(v: Boolean) {
        sp.edit().putBoolean("httpRedirect", v).commit()
    }

    /** 用户勾过「以后不再提示」。 */
    fun hideResHint(): Boolean = sp.getBoolean("hideResHint", false)

    fun setHideResHint(v: Boolean) {
        sp.edit().putBoolean("hideResHint", v).commit()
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
     * 曾经为了「少花屏」把默认换成 media3，理由是它有时间轴、有渲染器排队、对残帧温和。
     * 后来按真机日志对过一轮：**花屏的产地是「我们自己丢了一帧 P 帧」**（见第 126 章），
     * 换引擎根本不在那条因果链上 —— 两边都会丢、都会花，只是丢的时机不同。
     *
     * 而 media3 的代价是实打实的：多一层时间轴与渲染器排队，日志里长期是
     * `Playback speed 1.2x` 在追、`cut … over … stalls` 在抹平，操作起来永远差半拍。
     * 本地解码是解完立刻 `releaseOutputBuffer` 上屏，没有队列、没有追赶 —— 跟手。
     *
     * 所以默认换回本地；media3 留在设置里，给「画面更顺、能容忍一点延迟」的场景。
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
     * 「随车联设置」现在是**正在生效**，还是只留着一份历史值？
     *
     * 「学到的档位」和「当前是否用它」是两件事。若 `relearnSize()` 连 w/h 一起清，
     * 选过一次「屏幕分辨率」之后下拉框里就永远写着「随车联设置（还没学到）」——
     * 明明上一秒还在跟着它。所以 w/h 作为**历史值**一直留着（只有学到新的才覆盖），
     * 是否生效看这一位。
     */
    fun peerActive(): Boolean = sp.getBoolean("peerActive", false)

    /**
     * 只记下「对端会按多大编」，**不动「是否跟随」这一位**。
     *
     * 用于 [CarlifePlusLink.notePeerSize] 学到的那一刻：尺寸要记（下拉框里
     * 「随车联设置（W×H）」得显示得出来），但**不能顺手把用户选的缩放/屏幕顶掉** ——
     * 现场就是「明明没手动改过分辨率，切换输出方式后莫名跳到跟随车机」。
     */
    fun setPeerSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        sp.edit().putInt("peerW", w).putInt("peerH", h).commit()
    }

    /** 只把档位记成「不生效」（用户选了「屏幕分辨率」或「缩放分辨率」）：尺寸本身留着，随时能选回来。 */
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
     * 投屏画面尺寸：**屏幕原生尺寸**（不限制长宽）还是**缩放到最长边 1920**。
     *
     * `-1` = 用户没选过 —— 这时用**缩放分辨率**（0.2.7 定案，见 `CarlifePlusLink.sizeMode`）：
     * 全分辨率在无线链路上容易卡/花，缩放只是画面小一点，要全分辨率自己选一次。
     * 用户一旦自己选过，就一直沿用他的选择。
     */
    fun sizeMode(): Int {
        val v = sp.getInt("sizeMode", SIZE_UNSET)
        return if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
    }

    /**
     * 上一次浏览器**全屏**时的物理像素尺寸；`0` = 还没报过。
     *
     * 为什么要跨进程记：浏览器页面要连上之后才会 `VW` 上报视口，而握手比它早。
     * 不记的话，每次重启应用，第一次握手只能拿**手机屏**去谈 —— 现场表现就是
     * 「每次重启后，浏览器投屏分辨率又变回手机分辨率」。
     */
    fun browserW(): Int = sp.getInt("browserW", 0)

    fun browserH(): Int = sp.getInt("browserH", 0)

    fun setBrowserViewport(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        sp.edit().putInt("browserW", w).putInt("browserH", h).commit()
    }

    /** `-1` 写回「没选过」，让默认档重新生效。 */
    fun setSizeMode(v: Int) {
        val nv = if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
        sp.edit().putInt("sizeMode", nv).commit()
    }

    /**
     * **浏览器模式那一套**尺寸档：和投屏画面分开存。
     *
     * 两件事互不相干：投屏画面要报的是「这台手机的屏多大」，浏览器模式要报的是
     * 「车机浏览器全屏时多大」（页面用 `VW` 上报物理像素）。共用一个值的话，
     * 在浏览器里选了一次「屏幕分辨率」，回到投屏画面就跟着变 —— 而那两个尺寸
     * 往往差一倍（1920×880 vs 1264×2780），谁都不是对方想要的那个。
     *
     * 取值语义与 [sizeMode] 完全一致（`-1` = 没选过，走默认的缩放档）。
     */
    fun browserSizeMode(): Int {
        val v = sp.getInt("browserSizeMode", SIZE_UNSET)
        return if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
    }

    fun setBrowserSizeMode(v: Int) {
        val nv = if (v == SIZE_SCREEN || v == SIZE_SCALED) v else SIZE_UNSET
        sp.edit().putInt("browserSizeMode", nv).commit()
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

        /**
         * 连接方式：OPPO / 一加 / 真我（拉起这三个品牌系统自带的 Car+ 车联，再连本机端口）。
         *
         * 值是**下拉框下标**，也是落盘的取值 —— 加新品牌时往后排，不要改动已有数字，
         * 否则用户存下来的选择会指向另一档。
         */
        const val MODE_OPLUS = 0

        /** 连接方式：手动连接（不碰 Car+，主动去连开着的车联：本机自己或另一台设备）。 */
        const val MODE_PEER = 1

        /**
         * 投屏画面尺寸档。值定义在 [EncodeSize] 里（那一层不依赖 Android，链路和自测都要用），
         * 这里只给界面层留一套同名常量，省得到处写 `EncodeSize.SIZE_xxx`。
         */
        const val SIZE_UNSET = EncodeSize.SIZE_UNSET

        /** 投屏画面尺寸：屏幕原生尺寸，不限制长宽。 */
        const val SIZE_SCREEN = EncodeSize.SIZE_SCREEN

        /** 投屏画面尺寸：缩放到最长边 1920（**默认**，下拉框第一项）。 */
        const val SIZE_SCALED = EncodeSize.SIZE_SCALED

        /** 「缩放分辨率」那一档的长边上限（CarLife 的经典档位）。 */
        const val SCALE_LONG_EDGE = EncodeSize.SCALE_LONG_EDGE

        /** 偏好文件名。全工程只此一份 —— [DbgApp] 也走这里，别再硬编码一遍。 */
        const val FILE = "carlinkmonitor-prefs"

        /**
         * 改名前（应用还叫 cldbg 的那几版）用的偏好文件名。
         *
         * 只在 [open] 的迁移里读一次，之后不再写。保留这个常量是为了让老用户的设置
         * 跟着搬过来 —— 只改 [FILE] 不做迁移的话，升级后所有选项会回到默认值。
         */
        private const val LEGACY_FILE = "cldbg-prefs"

        /** 迁移只做一次（每次构造 [Prefs] 都跑一遍就是白读两次 XML）。 */
        @Volatile
        private var migrated = false

        /**
         * 打开偏好文件；第一次打开时把老文件名里的设置搬过来。
         *
         * 判据是「新文件里一条都没有」而不是「新文件不存在」：SharedPreferences 的
         * 文件是异步落盘的，拿文件是否存在判断会漏。搬完清空旧文件，避免下次再搬。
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
                    return                      // 新文件已经有数据：不覆盖用户后来的改动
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
                // 迁移失败不影响使用（只是回到默认设置），不能把启动流程带崩
            }
        }

        /**
         * 不建 [Prefs] 实例读一次调试开关（[DbgApp] 用）。
         *
         * 为什么要有这个静态入口：Application.onCreate 是进程内最早能读偏好的时机，
         * 那时还没有 Context 语义上的 Activity。以前 [DbgApp] 自己
         * `getSharedPreferences(<文件名>, ...)` 硬编码文件名 —— 一旦哪边改了名，
         * 两边读的就是不同文件，进程重启后调试模式看起来「自己关了」，而
         * [DbgActivity.boot] 里那次校准读的还是对的，现象会变成「时好时坏」。
         * 抽出来只有一个真相来源。
         *
         * 这里也要触发一次 [migrateLegacy]：这条入口比任何 [Prefs] 实例都早，
         * 不迁移的话 Application 读到的是空的新文件，调试开关会「升级后自己关掉」。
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

        /**
         * 下拉框的**档位顺序**，同时也是落盘取值。
         *
         * 界面只认这一个数组：名字来自 [connModeName]，切换时按下标换成值。
         * 以后加小米 / vivo，只在这里排一项、在 [connModeName] 补一个分支就行，
         * 不必再回 DbgActivity 里对齐「下标 → 常量」那条 if。
         */
        @JvmStatic
        fun connModes(): IntArray = intArrayOf(MODE_OPLUS, MODE_PEER)

        /**
         * 设置页那一行、下拉框、各类提示**共用这一个名字**，改一处就全改。
         *
         * 第一档写品牌名（「OPPO、一加、真我」）而不是「自动连接」：这三个品牌的系统里都有
         * OPPO 的 Car+ 车联（`com.oplus.ocar`），这一档就是拉它；别的品牌要走「手动连接」。
         * 以后接小米 / vivo，这里加一个分支、下拉框加一项即可。
         */
        @JvmStatic
        fun connModeName(v: Int): String = when (v) {
            MODE_PEER -> "手动连接"
            else -> "OPPO、一加、真我"
        }

        /**
         * 日志里的短标识。**不要用 [connModeName]**：界面文案会随品牌调整（还会加新档），
         * 日志锚点要能一直 grep 到同一串英文。`oplus` = 这三家的 Car+ 通路，`manual` = 手动。
         */
        @JvmStatic
        fun connModeTag(v: Int): String = if (v == MODE_PEER) "manual" else "oplus"
    }
}
