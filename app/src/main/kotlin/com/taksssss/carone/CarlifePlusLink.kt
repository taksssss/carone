package com.taksssss.carone

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min

/**
 * CarLife+ 七通道客户端：车机侧连本机 Car+ 七个端口取 H.264 / PCM，不 hook、不 root。
 * CMD 由手机侧发 0x100xx 请求、车机侧回 0x180xx；[FirstFrame] 控制首帧策略。
 */
class CarlifePlusLink {

    interface Listener {
        fun onFrame(frame: CarlifeFrame)

        fun onState(text: String, connected: Int, total: Int)

        /**
         * 一轮会话结束、即将重连时回调；解码器需重置流状态（新 SPS/IDR）。
         * @param round 结束的是第几轮（从 1 开始）
         * @param why 结束原因
         */
        fun onRoundEnd(round: Int, why: String) {
        }

        /**
         * 端口长时间没人监听时回调，由界面层拉起 Car+ 重新绑定端口。
         * @param round 第几轮
         * @param attempt 已重试次数（约每次 800ms）
         */
        fun onNeedCarPlus(round: Int, attempt: Int) {
        }

        /** 发现对端有自己的分辨率档位；界面层应持久化，下次先装回（[setPeerProfile]）以免弹确认框。 */
        fun onPeerProfile(w: Int, h: Int) {
        }

        /** 记下对端编码尺寸（仅供菜单显示），不改变跟随策略。 */
        fun onPeerSize(w: Int, h: Int) {
        }

        /** 手机端 0x10035 当前歌曲信息（歌名/歌手/专辑/封面/时长），交给网页媒体面板。 */
        fun onMediaInfo(info: CarlifeMediaInfo) {
        }

        /** 手机端 0x10036 播放进度（毫秒）。 */
        fun onMediaProgress(ms: Int) {
        }

        /** 0x10026 音乐模块状态变化；同步浏览器媒体面板的播放/暂停图标。 */
        fun onMediaPlaybackState(playing: Boolean) {
        }
    }

    /** 连上之后我们做什么。 */
    enum class FirstFrame(@JvmField val label: String) {
        /** 连上七通道后发 0x18001，之后按对端请求事件驱动应答。 */
        HANDSHAKE("handshake"),

        /** 一个字节都不发，纯监听（对照用：能证明「不发 0x18001 对端就永远不开口」）。 */
        LISTEN("listen");

        fun next(): FirstFrame {
            val v = entries
            return v[(ordinal + 1) % v.size]
        }
    }


    private val sockets = ConcurrentHashMap<CarlifeChannel, Socket>()

    /** 每通道一个发送端：专用写线程 + 队列，避免主线程写 socket。 */
    private val sinks = ConcurrentHashMap<CarlifeChannel, Sink>()
    private val readers = ConcurrentHashMap<CarlifeChannel, Thread>()
    private val rxBytes = ConcurrentHashMap<CarlifeChannel, AtomicLong>()
    private val firstRxAt = ConcurrentHashMap<CarlifeChannel, Long>()
    private val connectedAt = ConcurrentHashMap<CarlifeChannel, Long>()

    /** 每通道出现过的 messageId 集合 —— 「谁在说话」最直接的证据。 */
    private val seenIds = ConcurrentHashMap<CarlifeChannel, MutableSet<Int>>()

    @Volatile
    private var running = false

    /** 主动断开中：读线程继续读完对端剩余字节与 FIN，之后才关 socket。 */
    @Volatile
    private var draining = false

    /** 轮内收尾中：此时读线程的异常是预期内的，不打错误日志。 */
    @Volatile
    private var closingRound = false

    /** 本轮有几条通道看到了对端关连接（EOF）。断开日志用它证明「对面也走了」。 */
    private val peerEof = AtomicInteger()

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var host = "127.0.0.1"

    /**
     * 对端模式：连另一台开着车联的设备（MD 侧监听，我们作为 HU 侧去连 7240/8240/…）。
     * 一轮就是找到开端口的那头并连上；找不到隔 2 秒再找；本机自己也可作为对端。
     */
    @Volatile
    private var peerMode = false

    /** 对端模式优先尝试的地址（一般是当前网络网关，连热点时即对端）。 */
    @Volatile
    private var peerHint: String? = null

    /** 已经确定的对端地址；找到一次就一直用它，直到成功建成链。 */
    @Volatile
    private var peerHost: String? = null

    @Volatile
    private var connectTimeoutMs = 800

    /** 出现过「帧读到一半就断」的通道次数（会话汇总里能看到）。 */
    private val desyncs = AtomicInteger()

    @Volatile
    private var firstFrame = FirstFrame.HANDSHAKE

    /** 最多跑几轮；`<= 0` 表示不限（默认）。按「有没有字节」判活，会话真结束才自动重连。 */
    @Volatile
    private var sessionRounds = 0

    /** CMD 端口的等待次数，`<= 0` 表示一直等（调试器用）。 */
    @Volatile
    private var maxCmdAttempts = 20

    /** 会话代次：重连时 +1。旧线程必须靠它认出「我已经过期了」，不能去改新一轮的 running。 */
    @Volatile
    private var epoch = 0

    /** 会话轮次号：异步的序列/试探线程必须校验它，避免往上一轮已关闭的 socket 灌包。 */
    @Volatile
    private var currentSession = 0

    /** 握手用的临时 RSA 密钥对（0x1806a 请求到来时才生成）。 */
    @Volatile
    private var rsa: RsaKey? = null

    /** 0x18048 的 `"2.0;<32hex>"`，对端拿它验 0x10049 的证明。 */
    @Volatile
    private var mdVersion: String? = null

    /** 上次 0x10026 里对端说没开的模块号（空 = 都开着）。 */
    private var mdOffIds: List<Int> = emptyList()

    /** 0x10026 里音乐模块（3）是否 RUNNING；网页按播放键时据此改发暂停键。 */
    @Volatile
    private var mdMusicRunning = false

    /**
     * 0x10035 日志节流 key：手机歌词滚动时每帧都发 0x10035（只改 song 字段），
     * 全打进日志会刷屏。按歌手/专辑/封面大小判断「换曲」，只有换曲才记一条。
     */
    private var lastMediaLogKey = ""

    /**
     * 本地播放/暂停操作后的保护窗口（毫秒）：这段时间内忽略 0x10026 回推的相反状态。
     * 手机在换歌时会把操作前的旧状态（常是 playing）随 0x10035 一起回推，约几十 ms 后
     * 到达，正好盖掉刚设的暂停，表现为「暂停被忽略、要再点一次」。窗口内以本地为准。
     */
    @Volatile
    private var musicCmdAt = 0L
    private var musicCmdTarget = false
    private val MUSIC_CMD_GUARD_MS = 1500L

    /** 是否收到过手机证明（0x10049），供 MD 阶段看门狗判断。 */
    @Volatile
    private var proofSeen = false

    /** 从 0x1006c 解出来的内容密钥；为 null 表示走明文。 */
    @Volatile
    private var aesKey: ByteArray? = null

    /** 是否已进入加密通道（0x1006e 之后）。 */
    @Volatile
    private var encrypted = false

    /** 触摸报文固定发密文；改明文会让触控整块失效。 */
    @Volatile
    private var touchEncrypt = true

    /** 0x18007 第 9 位固定关闭；打开会改变输入坐标系，导致触控失效。 */
    @Volatile
    private var needAdapterScreen = false

    /** 是否已收到 VIDEO_INIT_DONE（握手完成标志）。 */
    @Volatile
    private var handshakeDone = false

    /**
     * 是否压住 0x18009 不发：Surface 未就绪时先存 0x10008，等画面就绪再 ACK，
     * 避免第一个 IDR 落到空 Surface 上；6 秒兜底。
     */
    @Volatile
    private var holdVideoAck = false

    /** 已收到 0x10008 但还没 ACK。 */
    @Volatile
    private var videoInitPending = false

    /** 0x10008 里报的 {宽, 高, 帧率}，供界面显示。 */
    @Volatile
    private var videoFormat: IntArray? = null

    /**
     * 写入 0x18007 的编码分辨率（宽, 高），按偶数对齐；无屏幕尺寸时用 [EncodeSize] 兜底值。
     * 对端有自己的档位时改报它的值。
     */
    @Volatile
    private var encodeSize = intArrayOf(EncodeSize.FALLBACK_W, EncodeSize.FALLBACK_H)

    /** [setCarScreen] 收到的原始屏幕尺寸（宽, 高，已按方向排好），换算前的值。 */
    @Volatile
    private var screenSize = intArrayOf(0, 0)

    /**
     * 仪表投屏：仪表自带固定分辨率/帧率，握手时直接报它，不走缩放档也不跟对端档位。
     * null / 0 表示普通投屏，继续用 [VIDEO_FPS] 和屏幕尺寸档。
     */
    @Volatile
    private var instrumentSize: IntArray? = null

    @Volatile
    private var instrumentFps = 0

    /** 0x18007 第 3 位：仪表档用仪表帧率，普通档固定 60。 */
    private fun handshakeFps(): Int = if (instrumentFps > 0) instrumentFps else VIDEO_FPS

    /**
     * 设置仪表固定画面参数；传 0 退出仪表档。只影响下一次握手，会话中另调 [resendEncoderSize]。
     */
    fun setInstrumentFormat(w: Int, h: Int, fps: Int) {
        val next = if (w > 0 && h > 0) intArrayOf(w, h) else null
        val old = instrumentSize
        val changed = if (next == null) {
            old != null || instrumentFps != 0
        } else {
            old == null || old[0] != next[0] || old[1] != next[1] || instrumentFps != fps
        }
        instrumentSize = next
        instrumentFps = if (next != null && fps > 0) fps else 0
        if (changed) {
            applyEncodeSize("instrument profile "
                    + (if (next == null) "off" else next[0].toString() + "x" + next[1] + "@" + fps))
        }
    }

    /** 已选的画面尺寸档（[EncodeSize.SIZE_UNSET] = 按对端推断）。 */
    @Volatile
    private var sizePref = EncodeSize.SIZE_UNSET


    /** 对端自己选的分辨率档位（手动档），握手时直接报它以免反复弹确认框。 */
    @Volatile
    private var peerOwnFormat: IntArray? = null

    /** 上一次「只记下来、不跟随」的那一对尺寸（去重日志与回调，别每帧刷）。 */
    private var peerSeenW = 0
    private var peerSeenH = 0


    /** VIDEO 通道加密状态：0 未判定 / 1 密文 / 2 明文；以起始码判定后锁定。 */
    @Volatile
    private var videoCrypto = 0

    /** 密文解不开的次数，只吼前几次，免得刷屏。 */
    private var videoCryptoMiss = 0

    private val videoBytes = AtomicLong()
    private val videoChunks = AtomicLong()
    private val audioPackets = AtomicLong()
    private val otherFrames = AtomicLong()
    private val totalRx = AtomicLong()

    fun setListener(l: Listener?) {
        listener = l
    }

    /**
     * 只在 listener 仍是 [expected] 时清掉它。覆盖安装 / Activity 重建时，旧实例的
     * onDestroy 可能晚于新实例的 onCreate —— 无条件 setListener(null) 会把新实例
     * 刚挂上的 listener 一起清掉，于是链路照常连上、onState 回调却全丢，界面卡在首页。
     * 按身份条件清，谁挂的谁摘，绝不误伤继任者。
     */
    fun clearListenerIf(expected: Listener) {
        synchronized(this) {
            if (listener === expected) listener = null
        }
    }

    fun setTarget(host: String?, timeoutMs: Int) {
        if (host != null && host.isNotEmpty()) {
            this.host = host
        }
        if (timeoutMs > 0) {
            this.connectTimeoutMs = timeoutMs
        }
    }

    fun setFirstFrame(m: FirstFrame?) {
        if (m != null) {
            firstFrame = m
        }
    }

    /** 切换连接模式。下一轮建链生效 —— 正在跑的会话不会被这一下打断。 */
    fun setPeerMode(v: Boolean) {
        peerMode = v
        if (!v) {
            peerHost = null
        }
    }

    /** 对端模式下的第一条线索（一般是当前网络的网关），每轮会先探它。 */
    fun setPeerHint(h: String?) {
        peerHint = h
        if (h == null) {
            peerHost = null
        }
    }

    /**
     * 设置车机屏幕尺寸；只影响下一次握手的 0x18007，不补发（重发会重置对端编码器）。
     * 尺寸按偶数对齐，缩放档压长边到 1920；对端有自己的档位时改报它。
     */
    /** 会话中途补发 0x18007，让对端按新尺寸重建编码器；对端不理时由调用方兜底重连。 */
    fun resendEncoderSize(): Boolean {
        if (sockets.isEmpty()) {
            return false
        }
        val size = encodeSize
        if (size[0] <= 0 || size[1] <= 0) {
            return false
        }
        val fps = handshakeFps()
        val fmt = Pb.videoEncoderInit(size[0], size[1], fps, needAdapterScreen)
        AppLog.i("CMD", "Resending 0x18007 mid-session: " + size[0] + "x" + size[1] + "@" + fps
                + " (the peer rebuilds its encoder, the stream restarts with a new SPS)")
        reply(MSG_ENCRYPT_READY, fmt, "resend video format " + size[0] + "x" + size[1])
        return true
    }

    fun setCarScreen(w: Int, h: Int) {
        screenSize = intArrayOf(w, h)
        val want = requestedSize()
        val cap = capLongEdge()
        val remembered = peerOwnFormat
        // 方向相反的 remembered 档位直接丢弃，按已选档位谈。
        val contradictory = remembered != null && w > 0 && h > 0 &&
                (EncodeSize.isLandscape(remembered[0], remembered[1]) !=
                        EncodeSize.isLandscape(w, h))
        if (contradictory) {
            peerOwnFormat = null
            AppLog.w("CMD", "Dropping the remembered peer profile " + remembered!![0] + "x"
                    + remembered[1] + ": other orientation than the requested "
                    + want[0] + "x" + want[1] + ", the user's size mode wins")
            try {
                listener?.onPeerProfile(0, 0)
            } catch (t: Throwable) {
                AppLog.w("CMD", "onPeerProfile(clear) callback threw (ignored)")
            }
        }
        // 仪表自带分辨率优先于对端自报档：选中哪台仪表就报哪台的原始尺寸。
        val fixed = instrumentSize
        val own = if (contradictory || fixed != null) null else remembered
        val size = fixed ?: if (own != null) intArrayOf(own[0], own[1]) else want
        val before = encodeSize
        encodeSize = size
        val aspect = if (w > 0 && h > 0) {
            val ls = EncodeSize.longShort(w, h)
            String.format(java.util.Locale.ROOT, "%.2f", ls[0].toDouble() / ls[1])
        } else {
            "?"
        }
        val adjusted = w > 0 && h > 0 && (size[0] != w || size[1] != h)
        val scaled = cap > 0 && w > 0 && h > 0 && maxOf(w, h) > cap
        AppLog.i("CMD", "Encoder size for 0x18007: screen " + w + "x" + h + " (aspect " + aspect
                + (if (w > 0 && h > 0 && EncodeSize.isLandscape(w, h)) ", landscape"
                   else if (w > 0 && h > 0) ", portrait" else "")
                + ") -> " + EncodeSize.label(size[0], size[1])
                + (if (own != null) " [peer-own profile]"
                   else if (w <= 0 || h <= 0) " [fallback]"
                   else if (scaled) " [scaled to " + cap + "]"
                   else if (adjusted) " [even-aligned]" else " [native]")
                + (if (own != null && w > 0 && h > 0
                        && EncodeSize.isLandscape(own[0], own[1]) != EncodeSize.isLandscape(w, h))
                    " [peer profile is " + EncodeSize.label(own[0], own[1])
                            + ", other orientation than the setting]" else "")
                + (if (fixed != null) " [instrument profile]" else "")
                + (if (before[0] != size[0] || before[1] != size[1])
                    " [was " + before[0] + "x" + before[1] + "]" else ""))
    }

    /** 忘掉对端自有档位，下次握手重新按屏幕尺寸试探；换方向或长按「重连」时调用。 */
    fun relearnSize() {
        val was = peerOwnFormat
        peerOwnFormat = null
        if (was != null) {
            AppLog.i("CMD", "Re-probing the encoder size: forgetting the peer's own profile "
                    + was[0] + "x" + was[1] + ", the next handshake asks for the screen again")
        }
        // w=0 只表示停止跟随；持久化的那份可能与内存不一致，必须通知界面层清掉。
        try {
            listener?.onPeerProfile(0, 0)
        } catch (t: Throwable) {
            AppLog.w("CMD", "onPeerProfile(clear) callback threw (ignored)")
        }
        val s = screenSize
        if (s[0] > 0 && s[1] > 0) {
            setCarScreen(s[0], s[1])
        }
    }

    /**
     * SPS 里对端实际编码的尺寸。同方向新尺寸 = 用户在车联里改了分辨率：
     * 记成档位并触发一次按新尺寸重握（见 onPeerProfile），重连后画面正常。
     * 反方向只记菜单，不接管。
     */
    fun notePeerSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        val want = requestedSize()
        val own = peerOwnFormat
        if (w == want[0] && h == want[1]) {
            if (own != null) {
                AppLog.i("CMD", "Peer now encodes our requested " + w + "x" + h
                        + ": dropping the remembered peer profile")
                peerOwnFormat = null
                try {
                    listener?.onPeerProfile(0, 0)
                } catch (t: Throwable) {
                    AppLog.w("CMD", "onPeerProfile(clear) callback threw (ignored)")
                }
            }
            return
        }
        if (want[0] > 0 && want[1] > 0
                && EncodeSize.isLandscape(w, h) != EncodeSize.isLandscape(want[0], want[1])) {
            if (peerSeenW != w || peerSeenH != h) {
                peerSeenW = w
                peerSeenH = h
                try {
                    listener?.onPeerSize(w, h)
                } catch (t: Throwable) {
                    AppLog.w("CMD", "onPeerSize callback threw (ignored)")
                }
            }
            return
        }
        if (own != null && own[0] == w && own[1] == h) {
            return
        }
        peerSeenW = w
        peerSeenH = h
        peerOwnFormat = intArrayOf(w, h)
        AppLog.i("CMD", "Peer encodes " + w + "x" + h + " while we asked "
                + want[0] + "x" + want[1] + " - following it and re-handshaking once")
        applyEncodeSize("peer changed resolution")
        try {
            listener?.onPeerProfile(w, h)
        } catch (t: Throwable) {
            AppLog.w("CMD", "onPeerProfile callback threw (ignored)")
        }
    }

    /** 装入用户显式选择的「随车联设置」档位，下次握手直接报它。 */
    fun setPeerProfile(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        peerOwnFormat = intArrayOf(w, h)
        AppLog.i("CMD", "Remembered peer profile " + w + "x" + h + " from the last run: "
                + "0x18007 will ask for it instead of the screen, so Car+ does not ask again")
        val s = screenSize
        if (s[0] > 0 && s[1] > 0) {
            setCarScreen(s[0], s[1])
        } else {
            // 屏幕尺寸还没设：直接把档位当本次报出的值，不留在 1920×1080 兜底。
            encodeSize = intArrayOf(w, h)
        }
    }

    /** 当前记住的对端档位；没有返回 `{0,0}`。返回副本，外部改动不影响内部。 */
    fun peerProfile(): IntArray {
        val own = peerOwnFormat ?: return intArrayOf(0, 0)
        return intArrayOf(own[0], own[1])
    }

    /** 当前要声明的编码分辨率（宽, 高）。 */
    fun encodeSize(): IntArray = encodeSize

    /** 投屏画面尺寸档：屏幕原生 / 缩放（默认，长边 1920）。 */
    fun sizeMode(): Int {
        val p = sizePref
        return if (p == EncodeSize.SIZE_SCREEN || p == EncodeSize.SIZE_SCALED) p
        else defaultSizeMode()
    }

    /**
     * 改投屏画面尺寸档，只影响下一次握手（0x18007 不补发）。
     * @param mode [EncodeSize.SIZE_SCREEN] / [SIZE_SCALED] / [SIZE_UNSET]（回默认缩放）
     */
    fun setSizeMode(mode: Int) {
        val nv = if (mode == EncodeSize.SIZE_SCREEN || mode == EncodeSize.SIZE_SCALED) mode
        else EncodeSize.SIZE_UNSET
        if (nv == sizePref) {
            return
        }
        val before = sizeMode()
        sizePref = nv
        if (before != sizeMode()) {
            applyEncodeSize("size mode -> " + sizeModeName(sizeMode()))
        }
    }

    /** 没选过时的默认档：缩放分辨率。 */
    private fun defaultSizeMode(): Int = EncodeSize.SIZE_SCALED

    /** 这一档要不要封长边；0 = 不封。 */
    private fun capLongEdge(): Int =
        if (sizeMode() == EncodeSize.SIZE_SCALED) EncodeSize.SCALE_LONG_EDGE else 0

    /** 日志用：`screen` / `scaled-1920` / `auto(screen)` 之类，一句话能看出为什么是这个值。 */
    private fun sizeModeName(mode: Int): String {
        val tail = if (sizePref == EncodeSize.SIZE_UNSET) ", inferred" else ""
        return (if (mode == EncodeSize.SIZE_SCALED)
            "scaled to " + EncodeSize.SCALE_LONG_EDGE else "screen size") + tail
    }

    /** 屏幕尺寸、尺寸档或对端变了：按当前设置重算一次要报的尺寸（不补发 0x18007）。 */
    private fun applyEncodeSize(reason: String) {
        val sc = screenSize
        if (sc[0] <= 0 || sc[1] <= 0) {
            return
        }
        // 仪表档一律用仪表 profile，绝不让历史 peerOwnFormat（比如 1920x1080）顶掉：
        // 否则 0x18007 会定死在上次记住的尺寸，握手偶现变 1920x1080。
        val fixed = instrumentSize
        val next = if (fixed != null) {
            intArrayOf(fixed[0], fixed[1])
        } else {
            peerOwnFormat?.let { intArrayOf(it[0], it[1]) } ?: requestedSize()
        }
        // 结果没变就别再走一遍 setCarScreen：那会重复打一条完整日志，看起来像换了尺寸
        if (next[0] == encodeSize[0] && next[1] == encodeSize[1]) {
            return
        }
        AppLog.i("CMD", "Re-deriving the encoder size ($reason)")
        setCarScreen(sc[0], sc[1])
    }

    /** 我们自己想报的尺寸（屏幕原生或缩放），判断对端是否改尺寸的基准，尚未考虑对端档位。 */
    private fun requestedSize(): IntArray {
        // 仪表档固定用仪表自己的分辨率：不缩放、不按屏幕方向重排。
        val fixed = instrumentSize
        if (fixed != null) {
            return intArrayOf(fixed[0], fixed[1])
        }
        val sc = screenSize
        if (sc[0] <= 0 || sc[1] <= 0) {
            return intArrayOf(EncodeSize.FALLBACK_W, EncodeSize.FALLBACK_H)
        }
        val cap = capLongEdge()
        return if (cap > 0) {
            EncodeSize.scaleToLongEdge(sc[0], sc[1], cap)
        } else {
            EncodeSize.snap(sc[0], sc[1])
        }
    }

    /** @param n 等待 CMD 端口的次数；`<= 0` 表示一直等（独立调试器用这个）。 */
    fun setMaxCmdAttempts(n: Int) {
        maxCmdAttempts = n
    }

    /** 回 0x18028 把 0x10026 里对端说没开的模块置 1；只在前台补一次。 */
    fun askMdModulesOn(reason: String) {
        if (!handshakeDone) {
            return
        }
        val off = mdOffIds
        if (off.isEmpty()) {
            return
        }
        mdOffIds = emptyList()
        try {
            reply(
                MSG_MODULE_CONTROL, Pb.moduleControl(off),
                "module control: turn on " + off + " (" + reason + ")"
            )
        } catch (t: Throwable) {
            AppLog.w("CMD", "0x18028 failed (" + reason + "): " + t.message)
        }
    }

    fun setHoldVideoAck(hold: Boolean) {
        holdVideoAck = hold
        if (!hold) {
            flushVideoInit("surface ready")
        }
    }

    /** 是否已经 ACK 过 VIDEO_INIT_DONE。 */
    fun videoStarted(): Boolean = handshakeDone

    /** 是否正压着 0x18009 等画面就绪。 */
    fun videoAckHeld(): Boolean = videoInitPending

    /** 对端在 0x10008 里报的视频格式 {宽, 高, 帧率}，没收到返回 null。 */
    fun videoFormat(): IntArray? = videoFormat

    fun firstFrame(): FirstFrame = firstFrame

    fun isRunning(): Boolean = running

    fun connectedCount(): Int = sockets.size

    /** 当前连上的对端是否本机（回环）；只有连另一台设备时才由我们解码播放音频。 */
    fun peerIsLocal(): Boolean {
        for (s in sockets.values) {
            try {
                if (!s.isClosed) {
                    return s.inetAddress.isLoopbackAddress
                }
            } catch (ignored: Throwable) {
            }
        }
        return true
    }

    fun videoBytes(): Long = videoBytes.get()

    fun videoChunks(): Long = videoChunks.get()

    fun audioPackets(): Long = audioPackets.get()

    fun otherFrames(): Long = otherFrames.get()

    fun totalRx(): Long = totalRx.get()

    /** 该通道收到的原始字节数。 */
    fun rxOf(ch: CarlifeChannel): Long = rxBytes[ch]?.get() ?: 0

    /** 是否任何一个通道收到过字节。 */
    fun anyRx(): Boolean = totalRx.get() > 0

    /** 指定通道是否收到过字节（判断「谁在说话」必须按通道看，不能全局看）。 */
    fun anyRx(ch: CarlifeChannel): Boolean = rxOf(ch) > 0

    /** 异步建立会话；结果通过 [Listener.onState] 汇报。 */
    fun start() {
        if (running) {
            return
        }
        running = true
        val e = ++epoch
        draining = false
        peerEof.set(0)
        resetRoundState()
        val t = Thread({ sessionLoop(e) }, "carlife-plus-session")
        t.isDaemon = true
        t.start()
    }

    /** 清掉一轮会话的全部状态；每轮都要做，否则第二轮的 CMD 帧会被整段跳过。 */
    private fun resetRoundState() {
        rsa = null
        aesKey = null
        encrypted = false
        handshakeDone = false
        proofSeen = false
        mdVersion = null
        mdOffIds = emptyList()
        mdMusicRunning = false
        lastMediaLogKey = ""
        musicCmdAt = 0L
        videoInitPending = false
        videoFormat = null
        seenIds.clear()
        firstRxAt.clear()
        connectedAt.clear()
    }

    private fun sessionLoop(e: Int) {
        var round = 0
        var quickDeaths = 0
        val total = CHANNEL_COUNT
        try {
            while (running && e == epoch && (sessionRounds <= 0 || round < sessionRounds)) {
                round++
                resetRoundState()
                val t0 = System.currentTimeMillis()
                val ok = connectAll(round)
                if (!ok) {
                    if (!running || e != epoch) {
                        break
                    }
                    // 连不上不等于会话结束：退避后继续等，别把链路关掉。
                    val wait = backoffMs(round)
                    AppLog.i("CarLife+", "Round $round could not be established, retrying in "
                            + wait + "ms (waiting for the user to tap CONNECT in Car+)")
                    sleep(wait)
                    continue
                }
                val why = watch(e)
                if (!running || e != epoch) {
                    break
                }
                val lived = System.currentTimeMillis() - t0
                AppLog.w("CarLife+", "Round " + round + " ended after " + (lived / 1000)
                        + "s ($why) | " + summary())
                try {
                    listener?.onRoundEnd(round, why)
                } catch (t: Throwable) {
                    AppLog.e("CarLife+", "onRoundEnd callback threw (ignored)", t)
                }
                closeRound(why)
                if (lived < QUICK_DEATH_MS) {
                    quickDeaths++
                } else {
                    quickDeaths = 0
                }
                if (sessionRounds > 0 && round >= sessionRounds) {
                    break
                }
                if (quickDeaths >= QUICK_DEATH_MAX) {
                    AppLog.w("CarLife+", "$quickDeaths rounds in a row died within "
                            + (QUICK_DEATH_MS / 1000) + "s: Car+ is most likely rejecting a "
                            + "duplicate session, so auto-reconnect stops here. Check that no "
                            + "stale session is left in Car+, then press RECONNECT")
                    notifyState(
                        "自动重连已停止（车联 App 拒绝重复建链）——请在其界面点击「断开」，再点击「重连」",
                        0, total
                    )
                    break
                }
                val wait = backoffMs(round)
                notifyState(
                    "会话结束，" + (wait / 1000) + " 秒后自动重连（第 " + (round + 1) + " 轮）",
                    0, total
                )
                AppLog.i("CarLife+", "Auto-reconnect in " + wait + "ms (round " + (round + 1) + ")")
                sleep(wait)
            }
        } catch (t: Throwable) {
            // 独立线程：异常必须兜住，不能以闪退收场。
            AppLog.e("CarLife+", "Session thread exited unexpectedly (open channels are kept)", t)
            notifyState("建链线程异常：" + t.javaClass.simpleName, connectedCount(), CHANNEL_COUNT)
        } finally {
            // 只有当前代次的线程才有资格收尾，旧线程不能改新会话的 running。
            if (e == epoch) {
                running = false
                AppLog.i("CarLife+", "All sessions finished: " + summary())
                if (sessionRounds > 0 && round >= sessionRounds) {
                    AppLog.i("CarLife+", "Stopped after the " + sessionRounds
                            + "-round limit. To try again press RECONNECT")
                }
            }
        }
    }

    /** 重连退避：第 1 轮 1.5 秒，之后 3 秒，再往后 5 秒封顶。 */
    private fun backoffMs(round: Int): Long {
        if (round <= 1) {
            return 1500
        }
        return if (round == 2) 3000 else 5000
    }

    /** 会话汇总（调试器关掉时打一行就够看清这轮到底取到了什么）。 */
    fun summaryText(): String = summary()

    private fun summary(): String {
        val sb = StringBuilder()
        sb.append("RX total ").append(totalRx.get()).append("B")
        for (ch in CarlifeChannel.entries) {
            val n = rxOf(ch)
            if (n > 0) {
                sb.append(" | ").append(ch).append('=').append(n)
                val ids = seenIds[ch]
                if (ids != null && ids.isNotEmpty()) {
                    sb.append('(')
                    var first = true
                    for (id in ids) {
                        if (!first) {
                            sb.append(',')
                        }
                        sb.append("0x").append(Integer.toHexString(id))
                        first = false
                    }
                    sb.append(')')
                }
            }
        }
        sb.append(" | videoChunks=").append(videoChunks.get())
            .append(" audio=").append(audioPackets.get())
            .append(" other=").append(otherFrames.get())
        if (desyncs.get() > 0) {
            sb.append(" | desyncs=").append(desyncs.get()).append(" (channel closed)")
        }
        return sb.toString()
    }

    /**
     * 对端模式下找这一遍该连谁：先试已知地址，再探本机回环和网关，最后扫网段。
     * 命中一次就记住；网段里真有另一台时连它，否则连本机自己。
     * @param scan 第几遍（只用于日志）
     * @return 要连的地址；没找到返回 null
     */
    private fun findPeer(scan: Int): String? {
        val cmdPort = CarlifeChannel.CMD.port
        val known = peerHost
        if (known != null) {
            if (LanPeers.open(known, cmdPort)) {
                return known
            }
            AppLog.i("CarLife+", "Peer mode: " + known + " stopped answering on " + cmdPort
                    + ", looking again (scan " + scan + ")")
            peerHost = null
        }
        // 本机自己：Car+ 的七条端口就在这台设备上。先探回环，扫网段时问不到它。
        val selfOpen = LanPeers.open(PeerPick.SELF, cmdPort)
        if (selfOpen && scan == 1) {
            AppLog.i("CarLife+", "Peer mode: this device itself listens on " + cmdPort
                    + " (Car+ is running here), so " + PeerPick.SELF + " is a candidate too")
        }
        val hint = peerHint
        if (hint != null) {
            notifyState("正在探测 " + hint + "…", 0, CHANNEL_COUNT)
            if (LanPeers.open(hint, cmdPort)) {
                AppLog.i("CarLife+", "Peer mode: the gateway " + hint + " has " + cmdPort
                        + " open, using it as the peer")
                peerHost = hint
                return hint
            }
            AppLog.i("CarLife+", "Peer mode: the gateway " + hint + " does not answer on "
                    + cmdPort + ", scanning the local /24 instead")
        } else {
            AppLog.i("CarLife+", "Peer mode: no gateway on the current network, scanning "
                    + "the local /24 for an open " + cmdPort)
        }
        if (scan > 1) {
            AppLog.i("CarLife+", "Peer mode: scan " + scan + " on port " + cmdPort)
        }
        notifyState("正在搜索车联设备…", 0, CHANNEL_COUNT)
        val found = LanPeers.scan(cmdPort) { running }
        val pick = PeerPick.choose(selfOpen, found)
        if (pick == null) {
            return null
        }
        peerHost = pick
        if (pick == PeerPick.SELF) {
            AppLog.i("CarLife+", "Peer mode: nothing else answers on " + cmdPort
                    + ", connecting to this device itself (" + pick + ")")
        } else {
            AppLog.i("CarLife+", "Peer mode: peer is " + pick + " (" + found.size
                    + " candidate(s), using the first)")
        }
        return pick
    }

    private fun connectAll(round: Int): Boolean {
        val session = ++currentSession
        val cmdPort = CarlifeChannel.CMD.port
        if (peerMode) {
            // 手动连接可连另一台设备，也可「自己连自己」；这一档不拉起 Car+，只管反复找。
            var pass = 0
            var peer: String? = null
            while (running && session == currentSession && peer == null) {
                pass++
                peer = findPeer(pass)
                if (peer == null && running && session == currentSession) {
                    // 手动连接不碰 Car+，这里不回调 onNeedCarPlus，避免刷无意义的日志。
                    notifyState("未找到车联设备，正在继续搜索…", 0, CHANNEL_COUNT)
                    waitWhileActive(PEER_RESCAN_MS, session)
                }
            }
            if (peer == null) {
                return false
            }
            host = peer
            // 兜底重算尺寸，必须在 connect(CMD) 之前；尺寸没变时 applyEncodeSize 会早退。
            applyEncodeSize("peer resolved to " + peer)
        }
        AppLog.i("CarLife+", "Connecting CarLife+ -> " + host
                + " (round " + round + (if (peerMode) ", peer mode" else "")
                + ", first-frame policy=" + firstFrame.label + ")")
        notifyState(if (!peerMode) "等待车联 App 监听端口…"
        else if (host == PeerPick.SELF) "正在连接本机的车联 App…"
        else "正在连接 " + host + "…",
            0, CHANNEL_COUNT)

        var attempt = 0
        val total = CHANNEL_COUNT
        while (running && !connect(CarlifeChannel.CMD, false)) {
            attempt++
            if (attempt == 3) {
                if (peerMode) {
                    notifyState("对端尚未接受连接，正在重试", 0, total)
                } else {
                    // 区分「Car+ 没开服务」和「端口绑到了别的地址」，后者改握手没用。
                    if (LanPeers.listening(cmdPort)) {
                        AppLog.w("CarLife+", "$cmdPort already has a listener, yet 127.0.0.1 "
                                + "refuses: the service is bound to another address. "
                                + "Retrying, but this is not a Car+-not-running problem")
                    } else {
                        AppLog.i("CarLife+", "Nothing listens on " + cmdPort + " yet: Car+ has "
                                + "not started its CarLife service. Open Car+ and tap CONNECT "
                                + "there, then this side picks it up by itself")
                    }
                    notifyState("正在启动车联 App，等待其建立端口", 0, total)
                }
            } else if (attempt % 10 == 0) {
                notifyState(if (peerMode) "对端仍未接受连接（第 " + attempt + " 次）"
                else "仍在等待车联 App 建立端口（第 " + attempt + " 次）", 0, total)
                AppLog.i("CarLife+", "CMD port not up yet, still waiting (attempt $attempt)")
            }
            // 自动模式在 1/6/20 秒各催一次 Car+ 重新 bind；对端模式没有 Car+ 可催。
            if (!peerMode && (attempt == 2 || attempt == 8 || attempt == 25 || attempt == 60)) {
                try {
                    listener?.onNeedCarPlus(round, attempt)
                } catch (t: Throwable) {
                    AppLog.e("CarLife+", "onNeedCarPlus callback threw (ignored)", t)
                }
            }
            // 对端模式几秒拿不到就退出重扫；自动模式仍按调用方的上限一直等。
            val cap = if (peerMode) PEER_CMD_ATTEMPTS else maxCmdAttempts
            if (cap > 0 && attempt >= cap) {
                val why = if (peerMode) {
                    "the peer stopped accepting, or this side is on the wrong network"
                } else {
                    ("Car+ is not running, CONNECT was not tapped, or this version does not "
                            + "listen on " + cmdPort)
                }
                AppLog.w("CarLife+", "CMD port refused " + attempt + " times: " + why)
                notifyState(if (peerMode) "连接失败：请先确认两台设备处于同一网络"
                else "尚未就绪：车联 App 未建立连接", 0, total)
                return false
            }
            if (!running) {
                return false
            }
            sleep(CMD_RETRY_MS)
        }
        if (!running) {
            return false
        }
        AppLog.i("CarLife+", "CMD connected (attempt " + (attempt + 1) + ")")

        var ok = 1
        for (ch in CarlifeChannel.entries) {
            if (ch == CarlifeChannel.CMD || !running) {
                continue
            }
            if (connect(ch, true)) {
                ok++
            } else {
                AppLog.w("CarLife+", ch.toString() + " failed to connect (port " + ch.port + ")")
            }
            notifyState("正在建链", ok, CHANNEL_COUNT)
        }

        AppLog.i("CarLife+", "Channel result: " + ok + " connected, host " + host
                + "; now logging every peer byte, no bytes within 20s means the peer stays silent")
        notifyState("已连接", ok, CHANNEL_COUNT)

        // 开场包必须等七条通道就位再发，否则可能因「通道不全」被丢弃。
        startHandshake(session)
        return ok > 0
    }

    /** 等一段时间，但「断开 / 新一轮」能立刻打断它 —— 别让 sleep 挡住重连。 */
    private fun waitWhileActive(ms: Long, session: Int) {
        var left = ms
        while (left > 0 && running && session == currentSession) {
            sleep(200)
            left -= 200
        }
    }

    /** 这条 socket 的对端地址（`ip:port`）。取不到时返回 `?`，不让日志因为读属性抛异常而丢行。 */
    private fun peerAddress(s: Socket): String {
        return try {
            s.inetAddress.hostAddress + ":" + s.port
        } catch (e: Throwable) {
            "?"
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 七通道就位后发 0x18001，然后交给 [onCmdFrame] 事件驱动；LISTEN 策略不发。 */
    private fun startHandshake(session: Int) {
        if (firstFrame == FirstFrame.LISTEN) {
            AppLog.i("CarLife+", "Policy=listen: 0x18001 is not sent on purpose (the peer should "
                    + "stay completely silent, used as a control)")
            return
        }
        if (!alive(session)) {
            return
        }
        val hello = Pb.hello()
        val ok = sendManual(CarlifeChannel.CMD, MSG_HELLO, false, hello)
        AppLog.i("CarLife+", (if (ok) "TX" else "TX failed") + " CMD 0x18001 hello ("
                + hello.size + "B) " + hex(hello, 0, 8)
                + (if (ok) " - waiting for the peer to speak (104ms in the reference run)" else ""))
    }

    /**
     * CMD 帧按握手时序应答：0x18001 → 收 0x10002/0x1001b/0x10018/0x10004 → 0x18048 → 0x10049
     * → 0x1804a/0x18003/0x18027/0x18052 → 0x1006a → 0x1806b → 0x1006c → 0x1806d
     * → 0x1006e → 0x18007 → 0x1004b → 0x10008 → 0x18009。
     */
    private fun onCmdFrame(f: CarlifeFrame) {
        val id = f.messageId
        // 运营期的高频 CMD（进度每秒、状态/曲目每次翻转）不逐帧打，否则日志刷屏；
        // 握手期照常打，便于排查握手失败。
        if (!handshakeDone || (id != 0x10026 && id != 0x10035 && id != 0x10036)) {
            AppLog.i("CMD", "RX 0x" + Integer.toHexString(id) + " [" + labelOf(id)
                    + "] body=" + f.body.size + "B " + hex(f.body, 0, 48))
        }
        when (id) {
            RX_VERSION,
            0x10018,
            0x1001b,
            0x10022,
            0x10031,
            RX_ENCRYPT_READY ->
                // 通知类：0.8.4 收到后不回应（只置标志位）
                Unit

            RX_ELIGIBILITY -> {
                // 0x1004b：1=授权通过，0=被手机拒绝；由 0x18048 随机值和 0x18003 设备信息决定。
                val elig = cmdPlain(f.body)
                val dumped = Pb.dump(elig)
                val passed = dumped.contains("1:1")
                AppLog.i("CMD", "0x1004b authenResult = " + (if (passed) "PASSED" else "REFUSED")
                        + " " + dumped + "  raw(" + f.body.size + "B)=" + hex(elig, 0, 64))
                if (!passed) {
                    AppLog.w("CMD", "The phone refused this device (authenResult=false): "
                            + "check that 0x18003 went out before 0x18048 and that the "
                            + "randomValue carries a parseable connect time")
                }
            }

            0x10026 -> {
                // 0x10026 是密文的 MD 模块状态表；只解密记录 off 的模块，不回 0x18028。
                val plain = cmdPlain(f.body)
                val mods = parseMdModules(plain)
                // 记下来：回到前台时要把这些模块要回来（见 [askMdModulesOn]）
                mdOffIds = mods.filter { it[1] == 0 }.map { it[0] }
                // 音乐模块状态：既是网页播放/暂停的方向依据，也要回写浏览器媒体面板。
                // 只在真正翻转时回写：手机暂停时会连发多条 [3=0]，每条都广播 MS 会反复
                // 触发网页写 playbackState、喂 Chromium 500ms 通知节流器，暂停图标因此滞后数秒。
                // 页面晚加入的初始状态由 WebBridge 缓存的 MS 在 H3 握手补发，不靠这里的重复广播。
                mods.firstOrNull { it[0] == 3 }?.let {
                    val running = it[1] == 1
                    val guarded = android.os.SystemClock.elapsedRealtime() - musicCmdAt < MUSIC_CMD_GUARD_MS
                    // 手机在换歌时会把「操作前的旧状态」随 0x10035 一起回推，几十 ms 后到达，
                    // 正好把刚设的暂停翻回 playing（表现为「暂停被忽略、要再点一次」）。
                    // 只挡这一个方向：本地刚发 PAUSE、保护窗口内回推 playing 时忽略；
                    // 暂停方向（MS 0）永远即时放行，否则车联侧真实暂停会被拖到 5 秒才同步。
                    val stalePlaying = guarded && !musicCmdTarget && running
                    if (!stalePlaying && running != mdMusicRunning) {
                        mdMusicRunning = running
                        listener?.onMediaPlaybackState(running)
                    }
                }
            }

            0x10035 -> {
                // 当前歌曲信息（0x10035）：解出歌名/歌手/专辑/封面，交给网页媒体面板。
                val plain = cmdPlain(f.body)
                val info = CarlifeMediaInfo.parse(plain)
                if (info != null) {
                    // 歌词滚动只改 song，歌手/专辑/封面不变 → 视为同一曲，不重复打日志。
                    // 广播仍每帧都发（网页要保持封面/进度/曲目最新），只省日志。
                    val logKey = info.artist + "|" + info.album + "|" + (info.art?.size ?: 0)
                    if (logKey != lastMediaLogKey) {
                        lastMediaLogKey = logKey
                        AppLog.i("CMD", "0x10035 media info: " + info.song + " / "
                                + info.artist + " / " + info.album
                                + " (art=" + (info.art?.size ?: 0) + "B, duration="
                                + info.durationSec + "s)")
                    }
                    listener?.onMediaInfo(info)
                } else {
                    AppLog.w("CMD", "0x10035 media info unparsable (" + plain.size + "B)")
                }
            }

            0x10036 -> {
                // 播放进度每秒一条；只把它推给网页 setPositionState，不刷日志。
                val ms = CarlifeMediaInfo.parseProgress(cmdPlain(f.body))
                if (ms >= 0) {
                    listener?.onMediaProgress(ms)
                }
            }

            RX_MD_INFO -> {
                // MD_INFO 后必须先发 0x18003（设备信息），再发 0x18048（授权请求）。
                if (peerMode) {
                    sendDeviceInfo()
                }
                // randomValue 用 32 位 hex（Car+）或时间串（真 CarLife），见 [Pb.newAuthRandom]。
                val v = if (peerMode) Pb.newAuthRandom() else Pb.newMdVersion()
                mdVersion = v
                val ack = Pb.mdInfoAck(v)
                reply(MSG_MD_INFO_ACK, ack, "auth request randomValue=" + v + " (" + ack.size + "B)")
                if (!peerMode && ack.size != 38) {
                    AppLog.w("CMD", "0x18048 is " + ack.size + "B but Car+ expects 38B"
                            + " - the peer may reject it")
                }
                armProofWatchdog()
            }

            RX_PROOF -> {
                proofSeen = true
                // 0.8.4 在这一步验签手机证明，然后三条连着回，最后才是 0x18052
                AppLog.i("CMD", "Peer proof: " + describeProof(f.body) + ", nonce=" + mdVersion)
                reply(MSG_PROOF_RESULT, Pb.boolField(1, true), "proof result = PASSED")
                // Car+ 在证明之后才要 0x18003；对端模式已发过，不重发。
                if (!peerMode) {
                    sendDeviceInfo()
                }
                // 0x18027 第 4 字段是车机渠道号，须用渠道号格式；填地址无效。
                reply(
                    MSG_CHANNEL_INFO,
                    Pb.channelInfo(
                        RECEIVER_ID, RECEIVER_CARLIFE_VERSION, RECEIVER_VERSION_CODE,
                        RECEIVER_CHANNEL
                    ),
                    "statistics info (channel=" + RECEIVER_CHANNEL + ")"
                )
                // 0x18052 必须带 DISABLE_RESOLUTION_OPTION=1，否则 0x18007 的宽会被压回 1920。
                val feat = Pb.featureConfig(1)
                reply(
                    MSG_CAPABILITY,
                    feat,
                    "feature config CONTENT_ENCRYPTION=1 + DISABLE_RESOLUTION_OPTION=1"
                )
                AppLog.i("CMD", "0x18052 plaintext " + hex(feat, 0, feat.size)
                        + " (" + feat.size + "B, 2 entries)")
            }

            RX_RSA_REQUEST -> {
                val k = RsaKey.generate()
                rsa = k
                if (k == null) {
                    AppLog.w("CMD", "RSA key pair generation failed, cannot answer 0x1006a")
                } else {
                    AppLog.i("RSA", "Ephemeral key pair generated: " + k.publicAlgorithm())
                    reply(MSG_RSA_KEY, Pb.rsaKey(k.publicBase64()), "RSA public key")
                }
            }

            RX_ENCRYPTED_SEED -> {
                val r = rsa
                val seed = r?.decryptSeed(f.body)
                val key = Aes.normalizeKey(seed)
                aesKey = key
                if (key == null) {
                    AppLog.w("CMD", "Content key from 0x1006c is unusable (" + f.body.size
                            + "B), everything stays plaintext")
                } else {
                    AppLog.i("AES", "Content key ready: " + key.size + "B, "
                            + "0x18007/0x18009 use AES/ECB/PKCS5Padding from now on")
                }
                // 0x1806d 在 0.8.4 日志里仍是 encrypted=false —— 加密从下一条才开始
                reply(MSG_SEED_ACK, ByteArray(0), "seed ack")
                encrypted = key != null
                AppLog.i("CMD", "Content encryption from the next frame on: "
                        + (if (encrypted) "enabled" else "not enabled"))
            }

            RX_MD_ENCRYPT_READY -> {
                // 0x18007 载荷是 CarlifeVideoEncoderInfo：{1:宽,2:高,3:帧率} 报屏幕尺寸。
                // needAdapterScreen 固定关；打开会改变输入坐标系导致触控失效。值取快照避免发送途中被改。
                // 最后一道保险：仪表档 0x18007 一律报仪表 profile，绝不被历史记忆
                // 的 1920x1080 顶掉（syncEncodeSize/applyEncodeSize 之外还可能有装回路径）。
                val fixed = instrumentSize
                val size = if (fixed != null) intArrayOf(fixed[0], fixed[1]) else encodeSize
                val w = size[0]
                val h = size[1]
                val adapter = needAdapterScreen
                val fps = handshakeFps()
                val fmt = Pb.videoEncoderInit(w, h, fps, adapter)
                // 明文 hex 单独打一行：加密后日志里看不到载荷内容。
                AppLog.i("CMD", "0x18007 plaintext " + hex(fmt, 0, fmt.size)
                        + " = {1:" + w + ", 2:" + h + ", 3:" + fps
                        + (if (adapter) ", 9:needAdapterScreen=1" else "") + "}")
                reply(
                    MSG_ENCRYPT_READY,
                    fmt,
                    "encrypt ready + video format " + w + "x" + h + "@" + fps
                            + (if (adapter) " (needAdapterScreen=1)" else "")
                )
            }

            RX_VIDEO_INIT -> onVideoInit(f.body)

            else -> {
                // 未分类消息也解密摊开打，先看清楚再决定要不要回。
                val plain = cmdPlain(f.body)
                AppLog.w("CMD", "Unclassified RX 0x" + Integer.toHexString(id)
                        + " (" + f.body.size + "B) = " + Pb.dump(plain)
                        + "  raw=" + hex(plain, 0, 64)
                        + ", logged but not answered")
            }
        }
    }

    /** 用内容密钥解开 CMD body（加密从 0x18007 起生效）；不是密文时原样返回。 */
    private fun cmdPlain(body: ByteArray): ByteArray {
        val k = aesKey
        if (!encrypted || k == null || body.isEmpty() || body.size % 16 != 0) {
            return body
        }
        val p = Aes.decrypt(k, body) ?: return body
        // Aes.decrypt 失败时把入参原样返回（同一个引用）：那说明这块不是密文
        if (p === body || p.isEmpty()) {
            return body
        }
        return p
    }

    /** 收 0x10008（VIDEO_INIT_DONE）：0x18009 是编码器点火开关，Surface 未就绪时压住不回。 */
    private fun onVideoInit(cipher: ByteArray) {
        // 0x10008 body 是密文（16B），先解密再解 {w,h,fps}。
        val body = cmdPlain(cipher)
        // 对端报的协商格式：{1:w, 2:h, 3:fps}
        val fmt = parseVideoFormat(body)
        if (fmt != null) {
            videoFormat = fmt
            // 基准用 requestedSize()（本次真正报出的尺寸），不是裸屏幕尺寸，缩放档下两者不同。
            val want = requestedSize()
            val s = screenSize
            val drifted = fmt[0] != want[0] || fmt[1] != want[1]
            AppLog.i("CMD", "Peer video format " + fmt[0] + "x" + fmt[1] + "@" + fmt[2]
                    + (if (drifted)
                        " - we asked " + want[0] + "x" + want[1] + " (screen " + s[0] + "x" + s[1]
                                + "), the peer clamped it"
                      else ", as requested")
                    + " (the real size still comes from SPS)")
            notePeerSize(fmt[0], fmt[1])
        } else {
            AppLog.w("CMD", "0x10008 has no usable {w,h,fps} after decrypting ("
                    + cipher.size + "B cipher -> " + body.size + "B plain, "
                    + hex(body, 0, 32) + "); the real size will come from SPS")
        }
        if (holdVideoAck) {
            videoInitPending = true
            AppLog.i("CMD", "Surface not ready yet - holding 0x18009 back so the encoder does "
                    + "not ignite before the first IDR can be rendered")
            armVideoAckWatchdog()
            return
        }
        reply(MSG_VIDEO_ACK, ByteArray(0), "VIDEO_ACK")
        handshakeDone = true
        AppLog.i("CMD", "★ Handshake complete, waiting for the VIDEO stream")
    }

    /**
     * 把压住的 0x18009 补发出去（Surface 就绪 / 兜底超时都走这里）。
     *
     * @return true 表示这次真的发了
     */
    fun flushVideoInit(why: String): Boolean {
        synchronized(this) {
            if (!videoInitPending || handshakeDone) {
                return false
            }
            videoInitPending = false
            reply(MSG_VIDEO_ACK, ByteArray(0), "VIDEO_ACK($why)")
            handshakeDone = true
        }
        AppLog.i("CMD", "★ Handshake complete ($why), waiting for the VIDEO stream")
        return true
    }

    /** 压太久对端会判超时，6 秒还没等到 Surface 就照常 ACK，别把整条会话拖死。 */
    private fun armVideoAckWatchdog() {
        val session = currentSession
        val t = Thread({
            try {
                sleep(6000)
                if (!alive(session) || !videoInitPending) {
                    return@Thread
                }
                AppLog.w("CMD", "Surface still not ready after 6s, sending 0x18009 anyway (the "
                        + "first IDR may be missed, the next one will be used)")
                flushVideoInit("watchdog fallback")
            } catch (e: Throwable) {
                AppLog.e("CMD", "Video-ACK fallback thread threw (ignored)", e)
            }
        }, "carlife-plus-vack-watchdog")
        t.isDaemon = true
        t.start()
    }

    /** 发 0x18003 车机元信息；field 14 机型保持中文，其余按语义填。 */
    private fun sendDeviceInfo() {
        val info = Pb.deviceInfo(
            RECEIVER_PLATFORM, RECEIVER_VENDOR, RECEIVER_NAME,
            RECEIVER_SDK, android.os.Build.VERSION.SDK_INT, RECEIVER_CARLIFE_VERSION
        )
        reply(MSG_RECEIVER_INFO, info, "device info " + Pb.dump(info))
    }

    private fun reply(msgId: Int, body: ByteArray, what: String) {
        var payload = body
        val enc = encrypted && aesKey != null
        if (enc) {
            payload = Aes.encrypt(aesKey, body) ?: body
        }
        val ok = sendManual(CarlifeChannel.CMD, msgId, false, payload)
        AppLog.i("CMD", (if (ok) "TX" else "TX failed") + " 0x" + Integer.toHexString(msgId)
                + " " + what + " body=" + payload.size + "B"
                + (if (enc) " encrypted" else " plaintext"))
    }

    /** 发完 0x18048 后 3 秒还没等到 0x10049，就把结论直接写进日志，免得盯着 socket 瞎猜。 */
    private fun armProofWatchdog() {
        val session = currentSession
        val t = Thread({
            try {
                sleep(3000)
                if (!alive(session) || proofSeen) {
                    return@Thread
                }
                AppLog.w("CMD", "0x18048 was sent 3s ago but 0x10049 (peer proof) never arrived"
                        + " - the peer did not enter the proof stage. Verify that 0x18048 is 38B "
                        + "and that its first field is a version string like \"2.0;<32hex>\"")
            } catch (e: Throwable) {
                AppLog.e("CMD", "Proof watchdog thread threw (ignored)", e)
            }
        }, "carlife-plus-proof-watchdog")
        t.isDaemon = true
        t.start()
    }

    fun handshakeDone(): Boolean = handshakeDone

    /** 当前是否有可用的内容密钥。 */
    fun hasKey(): Boolean = aesKey != null

    /** 会话是否还是「本轮、且 CMD 还在」—— 异步线程必须绑定轮次，否则会往旧 socket 灌包。 */
    private fun alive(session: Int): Boolean =
        running && session == currentSession && sockets.containsKey(CarlifeChannel.CMD)

    /** 指定 8/12 字节头发帧，排除头长猜错这个变量。 */
    private fun sendManual(ch: CarlifeChannel, msgId: Int, twelveByte: Boolean, body: ByteArray): Boolean {
        val sink = sinks[ch] ?: return false
        val header = if (twelveByte) 12 else 8
        val buf = ByteArray(header + body.size)
        if (twelveByte) {
            CarlifeFrame.putU32(buf, 0, body.size.toLong())
            CarlifeFrame.putU32(buf, 4, (System.currentTimeMillis() / 1000L) and 0xffffffffL)
            CarlifeFrame.putU32(buf, 8, msgId.toLong() and 0xffffffffL)
        } else {
            CarlifeFrame.putU16(buf, 0, body.size)
            CarlifeFrame.putU16(buf, 2, 0)
            CarlifeFrame.putU32(buf, 4, msgId.toLong() and 0xffffffffL)
        }
        System.arraycopy(body, 0, buf, header, body.size)
        return sink.post(Out(msgId, buf))
    }

    private fun connect(ch: CarlifeChannel, verbose: Boolean): Boolean {
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.keepAlive = true
            // VIDEO 缓冲给足（VIDEO_RCVBUF），避免读线程偶发拖慢导致对端丢帧。
            s.receiveBufferSize = if (ch == CarlifeChannel.VIDEO) VIDEO_RCVBUF else DEFAULT_RCVBUF
            s.connect(InetSocketAddress(host, ch.port), connectTimeoutMs)
            adopt(ch, s, "connected")
            return true
        } catch (e: ConnectException) {
            if (verbose) {
                AppLog.w("CarLife+", "x " + ch + ":" + ch.port + " connection refused")
            }
            return false
        } catch (e: Throwable) {
            if (verbose) {
                AppLog.e("CarLife+", "✗ " + ch + ":" + ch.port, e)
            }
            return false
        }
    }

    /** 接管一条已建好的连接：注册发送端、起读线程，集中处理粘包与加密判定。 */
    private fun adopt(ch: CarlifeChannel, s: Socket, how: String) {
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            // 读超时见 SO_TIMEOUT_MS 的注释：它不是「连接超时」，是给「帧读到一半就断」留证据的
            s.soTimeout = SO_TIMEOUT_MS
        } catch (ignored: Throwable) {
        }
        sockets[ch] = s
        val sink = Sink(ch, s.getOutputStream())
        sinks[ch] = sink
        sink.start()
        rxBytes.putIfAbsent(ch, AtomicLong())
        // 重连时必须清掉上一轮的首字节时刻，否则 delay 会算成负数（上一轮的时间戳 - 本轮连接时刻）
        firstRxAt.remove(ch)
        connectedAt[ch] = System.currentTimeMillis()
        // 记下对端地址：出问题时第一件事就是确认连的是谁。
        AppLog.i("CarLife+", "✓ " + ch + ":" + ch.port + " (" + how + ", peer="
                + peerAddress(s) + ", header=" + ch.headerSize + "B)")
        val r = Thread({ readLoop(ch, s) }, "carlife-plus-" + ch.name)
        r.isDaemon = true
        readers[ch] = r
        r.start()
    }

    private fun readLoop(ch: CarlifeChannel, s: Socket) {
        val startAt = connectedAt[ch]
        try {
            val input: InputStream = Tap(s.getInputStream(), ch)
            // draining 期间继续读，收完对端剩余字节和 FIN。
            while (running || draining) {
                var f: CarlifeFrame?
                try {
                    f = CarlifeFrame.read(input, ch)
                } catch (se: CarlifeFrame.StalledException) {
                    // 半个帧永远等不到：通道从此只涨字节不出帧，关掉它。
                    desyncs.incrementAndGet()
                    AppLog.e("CarLife+", "$ch frame is incomplete: " + se.message
                            + " - the length field in the header does not match the real bytes "
                            + "(wrong header layout or a gap in the stream). Reading on would stall "
                            + "on a half frame forever, so this channel is closed while the others "
                            + "keep running", se)
                    break
                } catch (te: SocketTimeoutException) {
                    // 一帧都没开始读：通道只是安静，继续等（见 SO_TIMEOUT_MS）
                    continue
                }
                if (f == null) {
                    peerEof.incrementAndGet()
                    AppLog.w("CarLife+", ch.toString() + " closed by the peer (received "
                            + rxOf(ch) + "B)")
                    break
                }
                if (ch == CarlifeChannel.VIDEO) {
                    val plain = decryptVideo(f.body)
                    if (plain != null && plain !== f.body) {
                        f = CarlifeFrame(f.channel, f.messageId, f.timestamp, f.sequence, plain)
                    }
                }
                logFrame(f)
                account(f)
                // CMD 控制帧只在握手期应答；0x10026/0x10035/0x10036 是运营期持续下发的
                // 模块状态、曲目信息、播放进度，握手后也必须读，否则媒体面板永远是空的。
                if (ch == CarlifeChannel.CMD && (!handshakeDone
                                || f.messageId == 0x10026
                                || f.messageId == 0x10035
                                || f.messageId == 0x10036)) {
                    try {
                        onCmdFrame(f)
                    } catch (e: Throwable) {
                        AppLog.e("CMD", "Failed to answer 0x" + Integer.toHexString(f.messageId), e)
                    }
                }
                listener?.onFrame(f)
            }
        } catch (e: Throwable) {
            // 收尾时我们自己关了 socket，这时抛出来的异常是预期内的，不要打成错误
            if (running && !closingRound) {
                val lived = if (startAt == null) 0 else System.currentTimeMillis() - startAt
                AppLog.e("CarLife+", "$ch reader exited after " + lived
                        + "ms, received " + rxOf(ch) + "B", e)
            }
        } finally {
            close(ch)
            notifyState("通道变化：" + ch + " 断开", connectedCount(), CHANNEL_COUNT)
        }
    }

    /**
     * VIDEO body 解密：以起始码自适应判定密文/明文。
     * @return 明文；不需要或解不出来时返回 null（调用方保持原样）
     */
    private fun decryptVideo(body: ByteArray?): ByteArray? {
        if (body == null || body.size < 16) {
            return null
        }
        if (videoCrypto == 2) {
            return null                      // 已确认明文，别再解
        }
        val looksAnnexB = isAnnexB(body, 0)
        if (videoCrypto == 0 && looksAnnexB) {
            videoCrypto = 2
            AppLog.i("AES", "VIDEO channel is plaintext (starts with a start code), skipping decryption")
            return null
        }
        val key = aesKey
        if (key == null || body.size % 16 != 0) {
            if (videoCrypto == 0 && videoCryptoMiss++ < 3) {
                AppLog.w("AES", "VIDEO looks encrypted but "
                        + (if (key == null) "there is no content key yet"
                else "its length " + body.size + "B is not a multiple of 16")
                        + ", passing this block to the decoder untouched")
            }
            return null
        }
        // PKCS5 与 NoPadding 各试一次，谁解出起始码就认谁
        val a = Aes.decrypt(key, body)
        if (a != null && a !== body && isAnnexB(a, 0)) {
            markEncrypted()
            return a
        }
        val b = Aes.decryptRaw(key, body)
        if (b != null && isAnnexB(b, 0)) {
            markEncrypted()
            return b
        }
        // 帧中间的分片不一定以起始码开头：已确认加密时无脑按 PKCS5 解
        if (videoCrypto == 1 && a != null && a !== body) {
            return a
        }
        if (videoCrypto == 1 && b != null) {
            return b
        }
        if (videoCryptoMiss++ < 3) {
            AppLog.w("AES", "Cannot find a start code after decrypting VIDEO (" + body.size
                    + "B, first 16B of ciphertext " + hex(body, 0, 16) + ") - wrong key?")
            val pk = Aes.decrypt(key, body)
            if (pk != null && pk !== body) {
                AppLog.w("AES", "  PKCS5 output head 16B: " + hex(pk, 0, 16))
            }
            val np = Aes.decryptRaw(key, body)
            if (np != null) {
                AppLog.w("AES", "  NoPadding output head 16B: " + hex(np, 0, 16))
            }
        }
        return null
    }

    private fun markEncrypted() {
        if (videoCrypto == 0) {
            videoCrypto = 1
            AppLog.i("AES", "★ VIDEO channel is AES/ECB ciphertext - decrypting block by block "
                    + "before handing the bytes to the H.264 reassembler")
        }
    }

    /** 控制类通道逐帧打印；视频/音频只打印前几块，运营期高频 CMD 静默，避免刷屏。 */
    private fun logFrame(f: CarlifeFrame) {
        when (f.channel) {
            CarlifeChannel.VIDEO -> if (videoChunks.get() < 3 || f.messageId != CarlifeChannel.MSG_VIDEO_CHUNK) {
                AppLog.i("RX", f.describe() + " body=" + hex(f.body, 0, 32))
            }

            CarlifeChannel.MEDIA,
            CarlifeChannel.TTS,
            CarlifeChannel.VR -> if (audioPackets.get() < 6) {
                AppLog.i("RX", f.describe() + " body=" + hex(f.body, 0, 32))
            }

            CarlifeChannel.CMD -> {
                val id = f.messageId
                if (!handshakeDone || (id != 0x10026 && id != 0x10035 && id != 0x10036)) {
                    AppLog.i("RX", f.describe() + " body=" + hex(f.body, 0, 96))
                }
            }

            else -> AppLog.i("RX", f.describe() + " body=" + hex(f.body, 0, 96))
        }
    }

    private fun account(f: CarlifeFrame) {
        val ids = seenIds.getOrPut(f.channel) { ConcurrentHashMap.newKeySet() }
        ids.add(f.messageId)
        when (f.channel) {
            CarlifeChannel.VIDEO -> if (f.messageId == CarlifeChannel.MSG_VIDEO_CHUNK) {
                videoChunks.incrementAndGet()
                videoBytes.addAndGet(f.body.size.toLong())
            } else {
                otherFrames.incrementAndGet()
            }

            CarlifeChannel.MEDIA,
            CarlifeChannel.TTS,
            CarlifeChannel.VR -> audioPackets.incrementAndGet()

            else -> otherFrames.incrementAndGet()
        }
    }

    /** 上报 0x18052：flag=1 加密，固定带 DISABLE_RESOLUTION_OPTION=1，否则编码尺寸会被压回 1920。 */
    fun sendCapability(flag: Int): Boolean {
        val payload = Pb.featureConfig(flag)
        val ok = send(CarlifeChannel.CMD, MSG_CAPABILITY, payload)
        AppLog.i("CarLife+", (if (ok) "TX" else "TX failed") + " CMD 0x18052 feature config "
                + "(CONTENT_ENCRYPTION=" + flag + ", DISABLE_RESOLUTION_OPTION=1, "
                + payload.size + "B) " + hex(payload, 0, 32))
        return ok
    }

    /** 发一条消息：只入队不写 socket，可在任意线程调用；返回值只表示帧已进队列。 */
    fun send(ch: CarlifeChannel, msgId: Int, body: ByteArray): Boolean {
        val sink = sinks[ch] ?: return false
        val buf: ByteArray
        try {
            buf = CarlifeFrame(ch, msgId, 0L, 0L, body).toBytes(0)
        } catch (e: RuntimeException) {
            AppLog.e("CarLife+", "$ch encode failed for 0x" + Integer.toHexString(msgId), e)
            return false
        }
        return sink.post(Out(msgId, buf))
    }

    /** 发触摸报文，按 [touchEncrypt] 决定是否 AES 加密。 */
    fun sendTouch(msgId: Int, body: ByteArray?): Boolean {
        if (body == null) {
            return false
        }
        var payload = body
        if (touchEncrypt && encrypted && aesKey != null && body.isNotEmpty()) {
            val enc = Aes.encrypt(aesKey, body)
            if (enc != null) {
                payload = enc
            }
        }
        return send(CarlifeChannel.TOUCH, msgId, payload)
    }

    fun setTouchEncrypt(on: Boolean) {
        touchEncrypt = on
        AppLog.i("TOUCH", "Touch packets: " + (if (on) "AES encrypted" else "plaintext (control)"))
    }

    /** 0x18007 第 9 位，默认关；只影响下一次握手，改完需重连。 */
    fun setNeedAdapterScreen(on: Boolean) {
        needAdapterScreen = on
        AppLog.w("CMD", "0x18007 needAdapterScreen -> " + on
                + (if (on) " (diagnostic: the engine may re-scale the input space)"
                   else " (default)"))
    }

    /**
     * 暂停/恢复：三路一起发，兼容不同手机 CarLife 的实现差异。
     * 1) 0x18028 MODULE_CONTROL（指南 8.4.2）：music moduleID=3，statusID=1/0；
     * 2) 0x1800e PAUSE_MEDIA（上游常量里的备用暂停命令）；
     * 3) 0x68008 硬键 31/32（实机上一部分手机只认这条）。
     * 任何一路生效即可；本地状态先记账，0x10026 回来再校准。
     */
    fun setMusicPlaying(on: Boolean): Boolean {
        if (!handshakeDone) {
            AppLog.w("CMD", "music " + (if (on) "RESUME" else "PAUSE")
                    + " ignored: handshake not done")
            return false
        }
        reply(MSG_MODULE_CONTROL, Pb.moduleControl(listOf(3), if (on) 1 else 0),
                "music module " + (if (on) "RESUME(status=1)" else "PAUSE(status=0)"))
        if (!on) {
            reply(MSG_PAUSE_MEDIA, ByteArray(0), "pause media (0x1800e)")
        }
        val key = if (on) CarlifeTouch.KEY_MEDIA_PLAY else CarlifeTouch.KEY_MEDIA_PAUSE
        sendHardKey(key)
        mdMusicRunning = on
        musicCmdTarget = on
        musicCmdAt = android.os.SystemClock.elapsedRealtime()
        listener?.onMediaPlaybackState(on)
        return true
    }

    /** 进度拖动：0x30005 MEDIA_SEEK_TO，body `{1:毫秒}`；浏览器 seekbar 调这里。 */
    fun seekTo(ms: Int): Boolean {
        val body = Pb.mediaSeek(ms.coerceAtLeast(0))
        var payload = body
        if (encrypted && aesKey != null) {
            payload = Aes.encrypt(aesKey, body) ?: body
        }
        val ok = send(CarlifeChannel.MEDIA, MSG_MEDIA_SEEK_TO, payload)
        AppLog.i("MEDIA", (if (ok) "TX" else "TX failed") + " 0x30005 seek to "
                + ms + "ms (" + payload.size + "B)")
        return ok
    }

    /** 往 0x68008 发硬按键（body `{1:keycode}`）；绕过可能被模态框吃掉的触摸路径。 */
    fun sendHardKey(code: Int): Boolean {
        val body = CarlifeTouch.hardKeyBody(code)
        var payload = body
        if (touchEncrypt && encrypted && aesKey != null) {
            val enc = Aes.encrypt(aesKey, body)
            if (enc != null) payload = enc
        }
        val ok = send(CarlifeChannel.TOUCH, CarlifeTouch.MSG_HARD_KEY, payload)
        AppLog.i("TOUCH", (if (ok) "TX" else "TX failed") + " hard key code=" + code
                + " (0x68008, " + payload.size + "B " + (if (touchEncrypted()) "encrypted" else "plain") + ")")
        return ok
    }

    /** 0x10026 报告的音乐模块是否 RUNNING；网页按播放键时据此改发暂停键。 */
    fun mdMusicRunning(): Boolean = mdMusicRunning

    /** 当前会不会真的加密（会话没加密时，这个开关没有意义）。 */
    fun touchEncrypted(): Boolean = touchEncrypt && encrypted && aesKey != null

    /** 会话内容密钥（MEDIA 的 0x30001 参数帧自己也是密文，播放端要用它解）。 */
    fun sessionKey(): ByteArray? = aesKey

    /**
     * 主动断开：先停写线程、半关输出（FIN），等对端收尾并回 FIN 后再 close。
     * 直接 close 会让对端会话停不下来，下一次连接被拒或收不到字节。
     * @param why 断开原因，直接进日志
     */
    fun disconnect(why: String) {
        val hadAny = running || sockets.isNotEmpty()
        val t0 = System.currentTimeMillis()
        // epoch+1 隔离旧线程，避免它改到下一轮的状态。
        running = false
        epoch++
        if (!hadAny) {
            notifyState("已断开", 0, CHANNEL_COUNT)
            return
        }
        draining = sockets.isNotEmpty()          // 读线程继续读，直到对端 EOF 或我们关 socket
        var total = 0
        var half = 0
        for (ch in CarlifeChannel.entries) {
            val s = sockets[ch] ?: continue
            total++
            sinks[ch]?.shutdown()                  // ① 停发
            try {
                if (!s.isClosed && !s.isOutputShutdown) {
                    s.shutdownOutput()         // ② 半关：FIN 出去，读方向还开着
                    half++
                }
            } catch (e: Throwable) {
                AppLog.w("CarLife+", "$ch half-close failed ("
                        + e.javaClass.simpleName + "), this one has to be closed hard")
            }
        }
        AppLog.i("CarLife+", "Disconnecting ($why): stop writers -> half-close " + half
                + "/" + total + " channels, waiting for the peer to finish")
        if (half > 0) {
            sleep(BYE_GRACE_MS)                // ③ 收尾窗口
        }
        for (ch in CarlifeChannel.entries) {
            close(ch)
        }
        sinks.clear()
        draining = false
        val eof = peerEof.get()
        AppLog.i("CarLife+", "Disconnect complete: half-closed " + half + "/" + total
                + ", peer EOF " + eof + "/" + total + ", took "
                + (System.currentTimeMillis() - t0) + "ms")
        if (half > 0 && eof < half) {
            AppLog.w("CarLife+", "The peer did not close after the half-close (EOF " + eof + "/"
                    + half + "): the CarLife component still thinks the session is alive")
            // 对端不回 FIN 时端口可能不再监听，只能杀掉它的后台进程让它重新初始化。
            CarPlusLauncher.killBackground("the peer kept " + (half - eof) + " channels open")
        }
        notifyState("已断开", 0, CHANNEL_COUNT)
    }

    /** 停止会话；[disconnect] 的别名。 */
    fun stop() {
        disconnect("stop")
        AppLog.i("CarLife+", "Session summary: " + summary())
    }

    private fun close(ch: CarlifeChannel) {
        val s = sockets.remove(ch)
        val sink = sinks.remove(ch)
        readers.remove(ch)
        sink?.shutdown()
        if (s != null) {
            try {
                s.close()
            } catch (ignored: IOException) {
            }
        }
    }

    /**
     * 守着这一轮会话，直到对端关掉全部通道或长时间零字节。
     * 按「有没有字节」判活，不用固定时长；VIDEO 单独看停滞。
     * @return 结束原因（写进日志）
     */
    private fun watch(e: Int): String {
        var lastRx = totalRx.get()
        var idleAt = System.currentTimeMillis()
        var lastVideoRx = rxOf(CarlifeChannel.VIDEO)
        var videoAt = idleAt
        while (running && e == epoch && sockets.isNotEmpty()) {
            sleep(500)
            val now = System.currentTimeMillis()
            val rx = totalRx.get()
            if (rx != lastRx) {
                lastRx = rx
                idleAt = now
            } else if (now - idleAt >= IDLE_DEAD_MS) {
                AppLog.w("CarLife+", "No bytes for " + (IDLE_DEAD_MS / 1000) + "s (RX total "
                        + rx + "B, " + sockets.size + " channels still open): dead session")
                return "peer sent nothing for " + (IDLE_DEAD_MS / 1000) + "s"
            }
            // 整体还在流动，但视频不来了 —— 那就是「画面卡住、声音还在」，只有重连能救
            val vrx = rxOf(CarlifeChannel.VIDEO)
            if (vrx != lastVideoRx) {
                lastVideoRx = vrx
                videoAt = now
            } else if ((handshakeDone || vrx > 0)
                && sockets.containsKey(CarlifeChannel.VIDEO)
                && now - videoAt >= VIDEO_STALL_MS
            ) {
                AppLog.w("CarLife+", "VIDEO channel has no new bytes for " + (VIDEO_STALL_MS / 1000)
                        + "s (" + vrx + "B total): picture is stuck, reconnecting")
                return "VIDEO had no new bytes for " + (VIDEO_STALL_MS / 1000) + "s"
            }
        }
        return "peer closed every channel"
    }

    /** 轮内收尾：优雅关掉 socket 但保住 running；与 [disconnect] 不同，不动 epoch。 */
    private fun closeRound(why: String) {
        if (sockets.isEmpty()) {
            return
        }
        val t0 = System.currentTimeMillis()
        closingRound = true
        draining = sockets.isNotEmpty()
        var total = 0
        var half = 0
        for (ch in CarlifeChannel.entries) {
            val s = sockets[ch] ?: continue
            total++
            sinks[ch]?.shutdown()
            try {
                if (!s.isClosed && !s.isOutputShutdown) {
                    s.shutdownOutput()
                    half++
                }
            } catch (ignored: Throwable) {
            }
        }
        if (half > 0) {
            sleep(300)
        }
        for (ch in CarlifeChannel.entries) {
            close(ch)
        }
        sinks.clear()
        draining = false
        closingRound = false
        AppLog.i("CarLife+", "Round teardown ($why): half-closed " + half + "/" + total
                + ", peer EOF " + peerEof.get() + "/" + total
                + ", took " + (System.currentTimeMillis() - t0) + "ms")
    }

    private fun notifyState(text: String, connected: Int, total: Int) {
        listener?.onState(text, connected, total)
    }

    /** 一条待发帧：只带已经编好的字节，发送线程拿到就能直接 write。 */
    private class Out(@JvmField val msgId: Int, @JvmField val data: ByteArray)

    /**
     * 单通道发送端：队列 + 专用写线程，避免主线程写 socket。
     * 队列满时优先丢 MOVE（DOWN/UP 必须配对）；写失败即判定通道死亡。
     */
    private inner class Sink(private val ch: CarlifeChannel, private val out: OutputStream) : Runnable {

        private val queue = ArrayDeque<Out>()
        private val lock = ReentrantLock()
        private val arrival = lock.newCondition()

        @Volatile
        private var closed = false
        private var thread: Thread? = null
        private var written = 0L
        private var dropped = 0L

        fun start() {
            val t = Thread(this, "carlife-plus-w-" + ch.name)
            t.isDaemon = true
            t.start()
            thread = t
        }

        fun post(o: Out): Boolean = lock.withLock {
            if (closed) {
                return@withLock false
            }
            if (queue.size >= MAX_QUEUE && !dropOldestMove()) {
                // 没有 MOVE 可丢时拒收新帧，不能悄悄丢掉关键应答。
                dropped++
                return@withLock false
            }
            queue.addLast(o)
            arrival.signalAll()
            true
        }

        /** 丢掉队首那条 MOVE。@return 是否真的丢了（没有 MOVE 时返回 false）。 */
        private fun dropOldestMove(): Boolean {
            val it = queue.iterator()
            while (it.hasNext()) {
                if (it.next().msgId == CarlifeTouch.MSG_MOVE) {
                    it.remove()
                    dropped++
                    return true
                }
            }
            return false
        }

        override fun run() {
            while (!closed) {
                var o: Out? = null
                lock.withLock {
                    while (!closed && queue.isEmpty()) {
                        try {
                            arrival.await(200, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            closed = true
                            break
                        }
                    }
                    if (!closed) {
                        o = queue.pollFirst()
                    }
                }
                if (closed) {
                    break
                }
                val frame = o ?: continue
                try {
                    out.write(frame.data)
                    out.flush()
                    written++
                } catch (e: Throwable) {
                    closed = true
                    AppLog.e("CarLife+", "$ch writer exited (" + written
                            + " frames written, " + dropped + " dropped)", e)
                    break
                }
            }
        }

        fun shutdown() {
            closed = true
            lock.withLock {
                queue.clear()
                arrival.signalAll()
            }
        }
    }

    private inner class Tap(private val input: InputStream, private val ch: CarlifeChannel) : InputStream() {

        private var firstLogged = false

        /** 上一次打「累计」的时间 —— 打点要限速，否则它一个人就把 2000 行日志缓冲吃光。 */
        private var lastSummaryAt = 0L
        private var lastSummaryBytes = 0L

        override fun read(): Int {
            val b = input.read()
            if (b >= 0) {
                onRaw(byteArrayOf(b.toByte()), 0, 1)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = input.read(b, off, len)
            if (n > 0) {
                onRaw(b, off, n)
            }
            return n
        }

        /** 原始字节日志限速：每通道头 4KB 带 hex 全打，之后每 100KB 且距上次 ≥10 秒打一条。 */
        private fun onRaw(b: ByteArray, off: Int, n: Int) {
            val counter = rxBytes.getOrPut(ch) { AtomicLong() }
            val total = counter.addAndGet(n.toLong())
            totalRx.addAndGet(n.toLong())
            firstRxAt.putIfAbsent(ch, System.currentTimeMillis())
            if (!firstLogged) {
                firstLogged = true
                lastSummaryAt = System.currentTimeMillis()
                val at = firstRxAt[ch]
                val st = connectedAt[ch]
                val delay = if (at == null || st == null) 0 else at - st
                AppLog.i("RX-RAW", "$ch first byte! " + delay + "ms after connect, +" + n
                        + "B: " + hex(b, off, min(n, 96)))
            } else if (total <= 4096) {
                AppLog.i("RX-RAW", ch.toString() + " +" + n + "B (" + total + "B total): "
                        + hex(b, off, min(n, 64)))
            } else {
                val now = System.currentTimeMillis()
                if (total - lastSummaryBytes >= 102400L && now - lastSummaryAt >= 10_000L) {
                    lastSummaryAt = now
                    lastSummaryBytes = total
                    AppLog.i("RX-RAW", "$ch $total" + "B total")
                }
            }
        }
    }

    companion object {

        /** 车机侧开场：`08 04 10 00`。不发它，对端全程零字节。 */
        const val MSG_HELLO = 0x18001

        /** 车机元信息（收到 0x10049 后连发三条之一）。 */
        const val MSG_RECEIVER_INFO = 0x18003

        /** 统计信息（含车机渠道号）。 */
        const val MSG_CHANNEL_INFO = 0x18027

        /** MD_INFO 的应答。 */
        const val MSG_MD_INFO_ACK = 0x18048

        /** 手机证明结果。 */
        const val MSG_PROOF_RESULT = 0x1804a

        /** 内容加密能力。 */
        const val MSG_CAPABILITY = 0x18052

        /** 模块开启（0x18028），回 0x10026 的 MD_MODULE_STATUS。 */
        const val MSG_MODULE_CONTROL = 0x18028

        /** 上游常量里的「暂停媒体」备用命令；和 0x18028、硬键 32 一起发提高兼容。 */
        const val MSG_PAUSE_MEDIA = 0x1800e

        /** 上游常量里的媒体快进（0x30005），body `{1:进度毫秒}`。 */
        const val MSG_MEDIA_SEEK_TO = 0x30005

        /** 我方 RSA 公钥。 */
        const val MSG_RSA_KEY = 0x1806b

        /** 收到加密种子的确认。 */
        const val MSG_SEED_ACK = 0x1806d

        /** 加密就绪 + 视频格式（= CarLife 的 VIDEO_ENCODER_INIT，载荷 `{1:宽, 2:高, 3:帧率}`）。 */
        const val MSG_ENCRYPT_READY = 0x18007

        /** 0x18007 声明的期望帧率，固定 60；0x10008 回报值跟它走。 */
        const val VIDEO_FPS = 60

        /** VIDEO_INIT_DONE 的应答。 */
        const val MSG_VIDEO_ACK = 0x18009

        /**
         * 0x18003 的四个字段按语义填：平台 / 厂商 / 机型 / 版本。
         * 机型保持中文（Car+ 设备列表显示它）；版本用像 HU SDK 的号，字段填错会被判授权失败。
         */
        const val RECEIVER_PLATFORM = "Android"
        const val RECEIVER_VENDOR = "Baidu"

        /** 机型位。Car+ 的「已连接设备」里显示的就是这个字符串，保持中文。 */
        const val RECEIVER_NAME = "CarOne"

        /** 通道名 / 接收端标识（纯 ASCII，某些对端会把它当 URI 片段拼）。 */
        const val RECEIVER_ID = "carone-receiver"

        /** `CarlifeDeviceInfo.sdk`（field 20）：Android API 级别的字符串，不是版本号。 */
        const val RECEIVER_SDK = "37"

        /** 车机端 CarLife 版本（field 24）；必须发送，缺了会授权失败。 */
        const val RECEIVER_CARLIFE_VERSION = "4.1.9.3"

        /** 车机渠道号（0x18027 第 4 字段）：须匹配 `2\d{7}` 且不为 20000000。 */
        const val RECEIVER_CHANNEL = "20011100"

        /** `CarlifeStatisticsInfo.versionCode` —— 只进统计，手机端不据此判定。 */
        const val RECEIVER_VERSION_CODE = 1

        /** 视频通道的接收缓冲（内核侧）。见 [connect] 里那段注释。 */
        private const val VIDEO_RCVBUF = 4 * 1024 * 1024

        private const val DEFAULT_RCVBUF = 512 * 1024

        private const val RX_VERSION = 0x10002
        private const val RX_MD_INFO = 0x10004
        private const val RX_VIDEO_INIT = 0x10008
        private const val RX_PROOF = 0x10049
        private const val RX_ELIGIBILITY = 0x1004b
        private const val RX_ENCRYPT_READY = 0x10051
        private const val RX_RSA_REQUEST = 0x1006a
        private const val RX_ENCRYPTED_SEED = 0x1006c
        private const val RX_MD_ENCRYPT_READY = 0x1006e

        /**
         * 读超时（毫秒）：一帧没开始读 = 通道安静，读到一半 = 长度字段对不上，通道判死。
         */
        private const val SO_TIMEOUT_MS = 5000

        /** 一轮存活不到这个时间，算「刚连上就被拒」。 */
        private const val QUICK_DEATH_MS = 10_000L

        /** 连续这么多轮快速死亡就停止自动重连（判定 Car+ 在拒绝重复建链）。 */
        private const val QUICK_DEATH_MAX = 3

        /** 这么多秒一个字节都没有，才判定会话已经死了。 */
        private const val IDLE_DEAD_MS = 45_000L

        /** VIDEO 多久没有新字节就算流断：取 20 秒，大于实测最长 IDR 间隔（约 11 秒）。 */
        private const val VIDEO_STALL_MS = 20_000L

        /** CMD 未就绪时的轮询间隔（700ms；次数由 [setMaxCmdAttempts] 决定）。 */
        private const val CMD_RETRY_MS = 700L

        /** 对端模式 CMD 重试上限（8 次 ≈ 5.6 秒），拿不到就退出重扫。 */
        private const val PEER_CMD_ATTEMPTS = 8

        /** 两次网段扫描的间隔（毫秒）。 */
        private const val PEER_RESCAN_MS = 2000L

        /** 半关之后等对端 FIN 的收尾窗口（毫秒）。 */
        private const val BYE_GRACE_MS = 200L

        /** 队列上限。本地回环根本用不到这么大，纯粹是防「对端突然不读」时把内存吃光。 */
        private const val MAX_QUEUE = 240

        private val CHANNEL_COUNT = CarlifeChannel.entries.size

        /** 每收到一个 RX 号，就在日志里标出它在 0.8.4 时序里的位置。 */
        private fun labelOf(id: Int): String = when (id) {
            RX_VERSION -> "version"
            RX_MD_INFO -> "MD_INFO"
            RX_VIDEO_INIT -> "VIDEO_INIT_DONE"
            RX_PROOF -> "phone proof"
            RX_ELIGIBILITY -> "eligibility"
            RX_ENCRYPT_READY -> "encrypt ready"
            RX_RSA_REQUEST -> "RSA request"
            RX_ENCRYPTED_SEED -> "encrypted seed"
            RX_MD_ENCRYPT_READY -> "MD_ENCRYPT_READY"
            0x10018 -> "handshake intermediate"
            0x1001b -> "heartbeat / status"
            0x10022 -> "keepalive"
            0x10026 -> "MD channel status"
            0x10031 -> "status"
            0x10035 -> "bulk data (3KB+)"
            0x10036 -> "small chunk"
            else -> "unclassified"
        }

        /**
         * 解析 0x10026 的通道状态表 `{1:条数,2:重复{1:通道号,2:状态}}`，越界就停手不抛。
         */
        @JvmStatic
        fun describeMdChannels(b: ByteArray?): String {
            if (b == null || b.isEmpty()) {
                return "(empty)"
            }
            val sb = StringBuilder()
            var i = 0
            var count = -1
            while (i < b.size) {
                val at = i
                val tag = b[i++].toInt() and 0xff
                val field = tag ushr 3
                val wire = tag and 7
                if (wire == 0) {
                    val r = readVarint(b, i, b.size)
                    if (r == null) {
                        sb.append(" varint truncated@").append(at)
                        break
                    }
                    i = r[1].toInt()
                    if (field == 1) {
                        count = r[0].toInt()
                    }
                } else if (wire == 2) {
                    val r = readVarint(b, i, b.size)
                    if (r == null) {
                        sb.append(" length truncated@").append(at)
                        break
                    }
                    i = r[1].toInt()
                    val len = r[0]
                    if (len < 0 || len > b.size - i) {
                        sb.append(" bad submessage length(").append(len).append("B)@").append(i)
                            .append(", stop parsing here")
                        break
                    }
                    val end = i + len.toInt()
                    if (field == 2) {
                        var ch = -1
                        var st = -2
                        var j = i
                        while (j < end) {
                            val t2 = b[j++].toInt() and 0xff
                            val f2 = t2 ushr 3
                            if ((t2 and 7) != 0) {
                                break
                            }
                            val v = readVarint(b, j, end)
                            if (v == null) {
                                break
                            }
                            j = v[1].toInt()
                            if (f2 == 1) {
                                ch = v[0].toInt()
                            } else if (f2 == 2) {
                                st = v[0].toInt()
                            }
                        }
                        if (sb.isNotEmpty()) {
                            sb.append(' ')
                        }
                        sb.append(if (ch < 0) "?" else ch.toString()).append('=').append(st)
                    }
                    i = end
                } else if (wire == 5) {
                    i += 4
                } else if (wire == 1) {
                    i += 8
                } else {
                    sb.append(" unknown wire=").append(wire).append('@').append(at)
                    break
                }
            }
            if (count >= 0) {
                sb.insert(0, "$count entries [")
                sb.append(']')
            }
            if (sb.isEmpty()) {
                return hex(b, 0, 48)
            }
            return sb.toString()
        }

        /** 解析 0x10026 的模块表，返回 `[通道号, 状态]`；越界就停手不抛。 */
        @JvmStatic
        fun parseMdModules(b: ByteArray?): List<IntArray> {
            val out = ArrayList<IntArray>()
            if (b == null || b.isEmpty()) {
                return out
            }
            var i = 0
            while (i < b.size) {
                val tag = b[i++].toInt() and 0xff
                val field = tag ushr 3
                val wire = tag and 7
                if (wire == 0) {
                    val r = readVarint(b, i, b.size) ?: break
                    i = r[1].toInt()
                } else if (wire == 2) {
                    val r = readVarint(b, i, b.size) ?: break
                    i = r[1].toInt()
                    val len = r[0]
                    if (len < 0 || len > b.size - i) {
                        break
                    }
                    val end = i + len.toInt()
                    if (field == 2) {
                        var id = -1
                        var st = 0
                        var j = i
                        while (j < end) {
                            val t2 = b[j++].toInt() and 0xff
                            if ((t2 and 7) != 0) {
                                break
                            }
                            val v = readVarint(b, j, end) ?: break
                            j = v[1].toInt()
                            val f2 = t2 ushr 3
                            if (f2 == 1) {
                                id = v[0].toInt()
                            } else if (f2 == 2) {
                                st = v[0].toInt()
                            }
                        }
                        if (id >= 0) {
                            out.add(intArrayOf(id, st))
                        }
                    }
                    i = end
                } else if (wire == 5) {
                    i += 4
                } else if (wire == 1) {
                    i += 8
                } else {
                    break
                }
            }
            return out
        }

        /** 读一个 varint，返回 `[值, 结束下标]`；超界或超 64 位返回 null。 */
        private fun readVarint(b: ByteArray, from: Int, limit: Int): LongArray? {
            var v = 0L
            var shift = 0
            var i = from
            val end = min(limit, b.size)
            while (i < end && shift < 64) {
                val x = b[i++].toInt() and 0xff
                v = v or ((x and 0x7f).toLong() shl shift)
                if (x and 0x80 == 0) {
                    return longArrayOf(v, i.toLong())
                }
                shift += 7
            }
            return null
        }
        /** 0x10049 的 field1 是手机证明串，只取前 64 字符用于对照。 */
        @JvmStatic
        fun describeProof(b: ByteArray?): String {
            if (b == null || b.size < 2) {
                return "(empty)"
            }
            var i = 0
            while (i < b.size) {
                val tag = b[i++].toInt() and 0xff
                val field = tag ushr 3
                val wire = tag and 7
                if (wire == 0) {
                    while (i < b.size && (b[i++].toInt() and 0x80) != 0) {
                        // skip varint
                    }
                } else if (wire == 2) {
                    var len = 0
                    var shift = 0
                    while (i < b.size) {
                        val x = b[i++].toInt() and 0xff
                        len = len or ((x and 0x7f) shl shift)
                        if (x and 0x80 == 0) {
                            break
                        }
                        shift += 7
                    }
                    val end = min(b.size, i + len)
                    if (field == 1) {
                        val s = String(b, i, end - i, StandardCharsets.UTF_8)
                        return if (s.length > 64) s.substring(0, 64) + "...(" + s.length + " chars)" else s
                    }
                    i = end
                } else if (wire == 5) {
                    i += 4
                } else if (wire == 1) {
                    i += 8
                } else {
                    break
                }
            }
            return "(no field1)"
        }

        /** 解析 0x10008 的 {1:宽, 2:高, 3:帧率}。 */
        @JvmStatic
        fun parseVideoFormat(b: ByteArray?): IntArray? {
            if (b == null) {
                return null
            }
            try {
                var i = 0
                val out = IntArray(4)
                while (i < b.size) {
                    val tag = b[i++].toInt() and 0xff
                    val field = tag ushr 3
                    val wire = tag and 7
                    if (wire != 0) {
                        break
                    }
                    var v = 0
                    var shift = 0
                    while (i < b.size) {
                        val x = b[i++].toInt() and 0xff
                        v = v or ((x and 0x7f) shl shift)
                        if (x and 0x80 == 0) {
                            break
                        }
                        shift += 7
                    }
                    if (field in 1..3) {
                        out[field] = v
                    }
                }
                if (out[1] > 0 && out[2] > 0) {
                    return intArrayOf(out[1], out[2], max(1, out[3]))
                }
            } catch (ignored: Throwable) {
            }
            return null
        }

        /** 是否以 H.264 起始码开头（00 00 01 / 00 00 00 01）。 */
        @JvmStatic
        fun isAnnexB(b: ByteArray?, off: Int): Boolean {
            if (b == null || off + 3 > b.size) {
                return false
            }
            if (b[off].toInt() == 0 && b[off + 1].toInt() == 0 && b[off + 2].toInt() == 1) {
                return true
            }
            return off + 4 <= b.size && b[off].toInt() == 0 && b[off + 1].toInt() == 0
                    && b[off + 2].toInt() == 0 && b[off + 3].toInt() == 1
        }

        @JvmStatic
        fun hex(b: ByteArray?, off: Int, len: Int): String {
            if (b == null || b.isEmpty()) {
                return ""
            }
            val end = min(b.size, off + len)
            val sb = StringBuilder((end - off) * 2)
            for (i in off until end) {
                sb.append(String.format(Locale.ROOT, "%02x", b[i].toInt() and 0xff))
            }
            if (end < b.size) {
                sb.append("…(").append(b.size).append("B)")
            }
            return sb.toString()
        }
    }
}
