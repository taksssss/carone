package com.taksss.carlinkmonitor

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
 * CarLife+ 七通道客户端 —— 车机侧的取流入口。
 *
 * 本机 Car+ 在 127.0.0.1 上监听七个端口，我们扮成「车机侧」连上去取 H.264 / PCM。
 * 不需要 hook、不需要 root、不修改任何组件。
 *
 * **关于"连上却没有画面"**：端口 accept 只代表监听在，不代表会话已建立。
 * 0.8.2 的 RX 分发（`k4.smali` 的 sparse-switch）显示，CarLife+ 的 CMD 握手是
 * **手机侧先发 0x100xx 请求**，车机侧用 0x180xx 应答：
 * ```
 *   0x10002 / 0x10004 / 0x10008 / 0x10049 / 0x1004b
 *   0x10051(资格结果) / 0x1006a(RSA 请求) / 0x1006c(加密就绪) / 0x1006e
 *   → 我们发 0x18052(CONTENT_ENCRYPTION) / 0x1804a / 0x18003 / 0x18027 / 0x1806b / 0x1806d
 * ```
 * 所以本类提供四种「首帧策略」，用于判断到底是"手机不开口"还是"我们回错了"。
 */
class CarlifePlusLink {

    interface Listener {
        fun onFrame(frame: CarlifeFrame)

        fun onState(text: String, connected: Int, total: Int)

        /**
         * 一轮会话结束、即将自动重连时回调。
         *
         * 给解码器用：新一轮是全新的视频流（新的 SPS/IDR），上一轮的 `AvcStream`
         * 里还留着半帧数据和旧的 PTS 计时，不重置就会出现「重连后画面停住」或
         * 「第一帧等了很久」。默认什么都不做，方便别的调用方忽略。
         *
         * @param round 结束的是第几轮（从 1 开始）
         * @param why   结束原因
         */
        fun onRoundEnd(round: Int, why: String) {
        }

        /**
         * 端口一直没建起来 —— 请把 Car+ 再叫醒一次。
         *
         * 起因：在 Car+ 的车机界面里手动改分辨率后，Car+ 会收掉
         * 自己的 CarLife 服务，然后**等车机重新来连**（真实场景里手机靠蓝牙发现车机，
         * 主动发起）。我们这条 127.0.0.1 回环没有蓝牙，它就一直不监听，于是界面上
         * 只剩「等待 Car+ 监听端口…」。
         *
         * 所以重试若干次还没人监听时回调这里，由界面层去 `startActivity`
         * （那是我们唯一能让 Car+ 重新 bind 那七条端口的动作）。
         *
         * @param round   第几轮
         * @param attempt 已经重试了多少次（约每次 800ms）
         */
        fun onNeedCarPlus(round: Int, attempt: Int) {
        }

        /**
         * 发现对端有**自己的分辨率档位**（`0x10008` 或 SPS 报的尺寸 ≠ 我们的请求）。
         *
         * 界面层应该把这一对值持久化：下次开进程先装回去（[setPeerProfile]），
         * 这样第一轮握手就直接报它，不会再把车机上的「需要确认修改分辨率」框弹出来 ——
         * 那个框我们点不动（整块画面的触摸都进不去）。
         */
        fun onPeerProfile(w: Int, h: Int) {
        }

        /**
         * 只是**记下**对端会按多大编（`w × h`），不改变「是否跟随」。
         *
         * 和 [onPeerProfile] 的区别就一条：这里不该把用户选的缩放/屏幕顶掉 ——
         * 学到尺寸只为了让下拉框里的「随车联设置（W×H）」显示得出来。
         */
        fun onPeerSize(w: Int, h: Int) {
        }

    }

    /** 连上之后我们做什么。 */
    enum class FirstFrame(@JvmField val label: String) {
        /**
         * 握手（默认）：连上七通道后立刻发 `0x18001`（4 字节），然后进入
         * **事件驱动**模式 —— 对端发什么请求，我们按 0.8.4 的时序表回什么，
         * 不再自己按固定脚本瞎发。
         */
        HANDSHAKE("handshake"),

        /** 一个字节都不发，纯监听（对照用：能证明「不发 0x18001 对端就永远不开口」）。 */
        LISTEN("listen");

        fun next(): FirstFrame {
            val v = entries
            return v[(ordinal + 1) % v.size]
        }
    }

    // ---------------------------------------------------------------- CarLife+ 消息号

    private val sockets = ConcurrentHashMap<CarlifeChannel, Socket>()

    /**
     * 每通道一个发送端：专用写线程 + 队列。
     *
     * **为什么不在调用点直接 write**：触摸事件跑在主线程，主线程写 socket 会被 Android
     * 判成 `NetworkOnMainThreadException` —— 手指一按下整个进程就死
     * （1.1-1608 的实机崩溃就是这么来的）。现在调用方只入队，真正的 `write()`
     * 全落在 `carlife-plus-w-*` 线程里；顺带也解决了「对端读得慢把界面卡住」
     * 这个隐患（触摸 MOVE 每秒 60 次，真卡住就是 ANR）。
     */
    private val sinks = ConcurrentHashMap<CarlifeChannel, Sink>()
    private val readers = ConcurrentHashMap<CarlifeChannel, Thread>()
    private val rxBytes = ConcurrentHashMap<CarlifeChannel, AtomicLong>()
    private val firstRxAt = ConcurrentHashMap<CarlifeChannel, Long>()
    private val connectedAt = ConcurrentHashMap<CarlifeChannel, Long>()

    /** 每通道出现过的 messageId 集合 —— 「谁在说话」最直接的证据。 */
    private val seenIds = ConcurrentHashMap<CarlifeChannel, MutableSet<Int>>()

    @Volatile
    private var running = false

    /**
     * 「正在收尾」：主动断开时置 true，读线程因此**不会**立刻跳出循环。
     *
     * 这个标志的起因是「重连连不上、车联组件一直显示运行中」。
     * `close()` 直接关 socket 的话，我们自己这边是干净的，但对端可能还在往外写
     * （VIDEO 一秒几十帧），它那一侧的会话状态未必收得干净 —— Car+ 就会一直认为
     * 「还连着」，新的连接自然被拒。所以断开要走「半关输出 → 把对端剩下的字节读干净 →
     * 等它自己关 → 最后才 close」这条路。
     */
    @Volatile
    private var draining = false

    /**
     * 轮内收尾进行中。读线程此时读到的异常是**预期内**的（我们自己关了 socket），
     * 不该打成错误 —— 否则重连一轮就多一条吓人的红字。
     */
    @Volatile
    private var closingRound = false

    /** 本轮有几条通道看到了对端关连接（EOF）。断开日志用它证明「对面也走了」。 */
    private val peerEof = AtomicInteger()

    @Volatile
    private var listener: Listener? = null

    @Volatile
    private var host = "127.0.0.1"

    /**
     * 对端模式：不依赖本机的 Car+，改为连「另一台开着车联的手机/平板」。
     *
     * CarLife 的两个角色和端口是分开的 ——
     *
     * ```
     *   通道    MD（手机侧）端口   HU（车机侧）端口
     *   CMD     7240              7200
     *   VIDEO   8240              8200
     *   ...
     * ```
     *
     * **手机侧监听，车机侧连接**（USB 场景里那串 `adb forward tcp:7200 tcp:7240`
     * 就是这个意思：HU 连自己的 7200，落到手机的 7240 上）。本类是车机侧，
     * 所以对端模式下要做的是**去连对端的 7240/8240/…**，而不是自己守端口。
     *
     * 对端不会反向连车机（手机侧只在用户点了「无线连接」之后开始监听），所以
     * 一轮就是：找开着 7240 的那一头、连上去；没找到就等两秒再找一遍，直到用户停止。
     * 守着自己的端口等是白等 —— 那头永远不会有人来敲。
     *
     * 「那一头」既可能是另一台设备，**也可能是本机自己**：Car+ 和我们在同一台手机上时，
     * 手动连接（用户自己点的那一下）照样要能连它 —— 与「OPPO、一加、真我」那一档的区别
     * 只是「谁来触发」，不是「连谁」。见 [findPeer] 与 [PeerPick]。
     */
    @Volatile
    private var peerMode = false

    /**
     * 本机连着的那个网络的网关。对端模式优先试它 —— 连的是对端手机的热点时，
     * 网关就是对端自己，用户不需要输入任何地址。
     */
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

    /**
     * 最多跑几轮；`<= 0` 表示不限（默认）。
     *
     * 这个上限原来是 1，理由是「连续自动重连会被 Car+ 判成重复建链」。真正的原因
     * 其实是我们自己把会话掐死的：`waitAllClosed` 里写死了 180 秒上限，于是每轮
     * 都在第 3 分钟准时结束，用户看到的就是「一段时间后画面卡住不动」。
     *
     * 现在的做法：只要对端还在发字节就一直等下去（看门狗只在长时间零字节时才收尾），
     * 会话真的结束了才自动重连，并且用「连续几轮都活不过 10 秒」来判定被对端拒绝，
     * 而不是预先假定。
     */
    @Volatile
    private var sessionRounds = 0

    /**
     * CMD 端口的等待次数，`<= 0` 表示一直等。
     *
     * 这里的场景：点「去 Car+」之后要在 Car+ 界面里
     * 手动点一次「连接」，可能耗掉几十秒。这里要是还按 14 秒放弃，
     * 用户切回来只会看到「CMD 未就绪」，所以调试器把它设成一直等。
     */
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

    /**
     * 0x18048 里那个 `"2.0;<32hex>"` 串。对端拿它当一次性 nonce 去验 0x10049 的证明，
     * 所以必须留存 —— 万一以后需要自己复算证明，就靠它。
     */
    @Volatile
    private var mdVersion: String? = null

    /**
     * 上一次 `0x10026` 里「对端说没开」的模块号（空 = 对端认为都开着）。
     *
     * 手机端在我们切到后台时会把音频模块关掉（真机 `0x10026 = [3=0]`，随后 MEDIA 通道
     * 再也没有 PCM），回到前台它不会自己重开 —— 见 [askMdModulesOn]。
     */
    private var mdOffIds: List<Int> = emptyList()

    /** 是否收到过手机证明（0x10049），供 MD 阶段看门狗判断。 */
    @Volatile
    private var proofSeen = false

    /** 从 0x1006c 解出来的内容密钥；为 null 表示走明文。 */
    @Volatile
    private var aesKey: ByteArray? = null

    /** 是否已进入加密通道（0x1006e 之后）。 */
    @Volatile
    private var encrypted = false

    /**
     * 触摸报文是否按会话密钥加密。**固定 true（密文）**。
     *
     * 现场对照：
     *
     * | 9340 发什么 | 0x18007 第 9 位 | 触控 |
     * |---|---|---|
     * | AES 密文 | 不发 | 正常 |
     * | 明文 | `48 01` | **整块失效**；切回密文也一样 |
     *
     * 参考实现 `CarPToCarL` 发的是明文（它 `featureConfig()` 不带
     * `CONTENT_ENCRYPTION`，`sendTouch()` 也不做 AES），理由是「6B 密文被当成
     * 非法 protobuf 整帧丢弃」。但现场否掉了这个结论：改成明文没让触控回来，
     * 同一轮里拨回密文也没回来 —— 说明 9340 的加密不是那条断点，真正的断点是
     * 同一轮新加的第 9 个字段（见 [Pb.videoEncoderInit]）。
     */
    @Volatile
    private var touchEncrypt = true

    /**
     * 0x18007 第 9 位 `needAdapterScreen`（默认关，见 [Pb.videoEncoderInit]）。
     *
     * 打开它引擎会先按自己那档渲染再适配，输入坐标系跟着变，按画布发的触点
     * 就全落空了（现场表现为触控整块失效）。所以固定关闭。
     */
    @Volatile
    private var needAdapterScreen = false

    /** 是否已收到 VIDEO_INIT_DONE（握手完成标志）。 */
    @Volatile
    private var handshakeDone = false

    /**
     * 是否「压住」0x18009（VIDEO_INIT_DONE 的应答）不发。
     *
     * 为什么需要这个开关：**编码器是被我们这条 ACK 点着的**。
     * 0x10008 一到，如果我们立刻回 0x18009，手机侧马上开始编码并吐出第一个 IDR ——
     * 可这时 Surface 可能还不存在（用户正在 Car+ 界面里点「连接」，我们的界面在后台），
     * 于是 IDR 全被丢掉，切回来就是一片黑，只能干等下一个 IDR。
     *
     * 所以调试器在 Surface 不可用时把它设为 true，先把 0x10008 存起来；
     * Surface 一起来（[flushVideoInit]）再 ACK，第一个 IDR 就能落在屏幕上。
     * 另配 6 秒兜底：压太久对端可能判超时，超时就照常 ACK 并在日志里说清楚。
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
     * 要写进 0x18007 的编码分辨率（宽, 高）—— 也就是「车机屏幕」的尺寸。
     *
     * 不写死 `1920×1080`：由 [setCarScreen] 按本机屏幕填。
     *
     * 曾经试过 1920 档位吸附、16 宏块对齐、1920 宽内等比换算 —— 都是错的方向：
     * 真正的闸门是 0x18052 里的 DISABLE_RESOLUTION_OPTION，开了它引擎才按报的
     * 原生尺寸编。对齐只需偶数、方向也不强制长边当宽（见 [EncodeSize]）。
     *
     * 若对端有**自己的分辨率档位**（Car+ 里手动选的），这里会改用它 —— 见 [peerOwnFormat]。
     */
    @Volatile
    private var encodeSize = intArrayOf(EncodeSize.FALLBACK_W, EncodeSize.FALLBACK_H)

    /** [setCarScreen] 收到的原始屏幕尺寸（宽, 高，已按方向排好），换算前的值。 */
    @Volatile
    private var screenSize = intArrayOf(0, 0)

    /**
     * 用户选的投屏画面尺寸档（[EncodeSize.SIZE_UNSET] = 没选过，按对端推断）。
     *
     * 存的是「用户的选择」而不是「当前生效的档」—— 后者要结合对端算，见 [sizeMode]。
     * 这样用户切回 Car+ 那一档时不用做任何事，「本机就协商」自动回来。
     */
    @Volatile
    private var sizePref = EncodeSize.SIZE_UNSET


    /**
     * 对端**自己的**分辨率档位：Car+ 在「手动档位」下不采纳我们的请求时会记在这里。
     *
     * Car+ 的分辨率设置有两档语义：
     * ```
     *   默认档位 → 采纳 0x18007 里报的尺寸（= 手机屏幕分辨率，我们现在这样）
     *   手动档位 → 坚持它自己选的那个（并在车机上弹「需要确认修改分辨率」）
     * ```
     * 手动档位时如果每轮都报屏幕尺寸，它每轮都要弹一次确认框 —— 用户点「取消」就还是
     * 按它的档位编，下一轮我们又报屏幕尺寸，于是每次重连都在弹框。所以一旦发现它没采纳
     * （`0x10008` 回的、或 SPS 里的尺寸 ≠ 我们的请求），就记住它的值，下次握手直接报它，
     * 不再冲突。用户回到 Car+ 改回默认档位后，换一次屏幕方向（或长按调试栏的「重连」）
     * 会调 [relearnSize] 重新试探 —— 普通重连不清记忆，见 [relearnSize] 的注释。
     */
    @Volatile
    private var peerOwnFormat: IntArray? = null

    /** 上一次「只记下来、不跟随」的那一对尺寸（去重日志与回调，别每帧刷）。 */
    private var peerSeenW = 0
    private var peerSeenH = 0


    /**
     * VIDEO 通道的加密状态：0 = 还没判定，1 = 已确认加密，2 = 已确认明文。
     *
     * 曾经在这一点上判错过：VIDEO 的 body 其实是 AES/ECB 密文，
     * 我们直接当 Annex-B 喂给重组器，于是 `split()` 一个 NAL 都切不出来、
     * 一帧都收不了口 —— 日志上表现为 `videoChunks=597` 但 `units=0`。
     * 判据必须自适应：解出来的数据以起始码开头就认密文，否则保持明文，
     * 一旦判定就锁定，避免逐帧试探。
     */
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
     * 告诉链路「车机屏幕有多大」——结果是 0x18007 里声明的编码分辨率。
     *
     * 入参**要按目标方向排好**（宽在前；竖屏就传 1272×2772）。**不吸附档位、不封顶
     * 1920、不凑 16、也不再把长边当宽**：1920 那个上限是引擎「按宽度分档」的结果，
     * 而分档开关就在 0x18052 的 `DISABLE_RESOLUTION_OPTION` 里（见 [Pb.featureConfig]）。
     * 换算只剩偶数对齐，见 [EncodeSize]：本机横屏 2772×1272、竖屏 1272×2772。
     *
     * **唯一的例外是「缩放分辨率」那一档**（[sizeMode] == `SIZE_SCALED`）：那时
     * 保持宽高比把最长边压到 1920（[EncodeSize.scaleToLongEdge]）。这一档要用户自己选
     * （**默认就是它**）；让对端按 2772 宽编码再无线传回来，很多机器吃不消。
     *
     * 若对端有自己的档位（[peerOwnFormat] 非空），这里**无条件**改报它的值 —— 这样下一轮
     * 握手不会和它对冲，也就不会再弹「需要确认修改分辨率」。
     *
     * 「无条件」是刻意的：Car+ 在手动档位下**不采纳**我们的请求，不弹框确认它一个视频帧
     * 都不发（现场那条死锁），所以「跟着它走」必须压过「用户选的屏幕方向」。两者不一致时
     * 日志会多一句 `[peer profile is … , other orientation than the setting]`；
     * 用户改方向时会走 `relearnSize()` 重新试探一次，那时才是真正按方向谈。
     *
     * 每次建 Activity / 转向都会调一次，但**只影响下一次握手** ——
     * 已经发出去的 0x18007 不会补发：重发会把对端的编码器重置掉（hypercar 的
     * 重连教训：`VIDEO_ENCODER_INIT` 会重建 GL / 渲染源，表现为帧刚来就断）。
     */
    /**
     * 会话中途**补发** 0x18007，让对端按新的编码尺寸重建编码器。
     *
     * 这和 [setCarScreen] 注释里那句「已经发出去的 0x18007 不补发」是**相反的取舍**，
     * 两边都写在这儿：
     *
     * - 补发：对端重建一次编码器（GL / 渲染源重建），随后发新 SPS + IDR，
     *   本机 `onVideoSize` 跟到新尺寸 —— 几秒内画面就是新的，链路不断。
     * - 不补发：得等下一次握手。而一次握手要断开、等对端收尾、重新授权，
     *   现场感受是 5~10 秒黑屏。
     *
     * 用户的要求是「改完分辨率立刻上屏，不要等重连」，所以这里补发。
     * 对端不理我们（Car+ 手动档位那一套）时由调用方兜底重连，
     * 见 `DbgActivity.applyNewEncodeSize`。
     */
    fun resendEncoderSize(): Boolean {
        if (sockets.isEmpty()) {
            return false
        }
        val size = encodeSize
        if (size[0] <= 0 || size[1] <= 0) {
            return false
        }
        val fmt = Pb.videoEncoderInit(size[0], size[1], VIDEO_FPS, needAdapterScreen)
        AppLog.i("CMD", "Resending 0x18007 mid-session: " + size[0] + "x" + size[1]
                + " (the peer rebuilds its encoder, the stream restarts with a new SPS)")
        reply(MSG_ENCRYPT_READY, fmt, "resend video format " + size[0] + "x" + size[1])
        return true
    }

    fun setCarScreen(w: Int, h: Int) {
        screenSize = intArrayOf(w, h)
        val want = requestedSize()
        val cap = capLongEdge()
        val remembered = peerOwnFormat
        // **方向相反的档位直接不认**：现场 `926×1920`（竖）把「横屏 + 缩放」的设置整个顶掉，
        // 用户看到的是"分辨率自己跳去跟随车机"。那种档位多半是对端按自己的朝向夹出来的，
        // 不是用户手动设的。丢掉它，按用户选的档位谈。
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
        val own = if (contradictory) null else remembered
        val size = if (own != null) intArrayOf(own[0], own[1]) else want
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
                + (if (before[0] != size[0] || before[1] != size[1])
                    " [was " + before[0] + "x" + before[1] + "]" else ""))
    }

    /**
     * 忘掉「对端自有档位」，下一次握手重新按屏幕尺寸试探。
     *
     * **调用点只有两个**：
     * ```
     *   换屏幕方向（pickOrientation）      换方向本来就换一套尺寸，必须重谈
     *   长按调试栏的「重连」                明确要「按屏幕重新谈一次」
     * ```
     * 普通「重连」和「开始连接」都**不调**它 —— 记忆一丢，就得拿屏幕尺寸去撞
     * Car+ 的手动档位，撞的过程就是车机上闪一下「需要确认修改分辨率」、
     * 分辨率被拉回手机那块屏。
     */
    fun relearnSize() {
        val was = peerOwnFormat
        peerOwnFormat = null
        if (was != null) {
            AppLog.i("CMD", "Re-probing the encoder size: forgetting the peer's own profile "
                    + was[0] + "x" + was[1] + ", the next handshake asks for the screen again")
        }
        // 不管内存里原来有没有，都要通知界面层「现在不跟随了」：持久化的那一份可能与
        // 内存不一致（进程刚重建、档位还没装回来），漏通知就会留着 `peerActive = true`，
        // 下次开进程又把旧档位装回来。w=0 只表示「停止跟随」，尺寸本身保留。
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
     * 由解码侧告知「对端实际编出来的尺寸」（SPS，最可靠的那一个）。
     *
     * `0x10008` 有时解不出来（对端可能不回、或密文对不上），SPS 却是每帧都带的。
     * 两者任一与我们的请求不一致，都判定为「对端有自己的档位」，记下来下轮跟随。
     */
    fun notePeerSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            return
        }
        // 基准是「我们实际请求的那一对」而不是屏幕原生尺寸：缩放档下两者不同，
        // 拿屏幕当基准会把「对端听话地照缩放值编」误判成「对端有自己的档位」。
        val want = requestedSize()
        val own = peerOwnFormat
        if (w == want[0] && h == want[1]) {
            // 对端照我们的请求编 → 它是「默认档位」，别留旧记忆
            if (own != null) {
                AppLog.i("CMD", "Peer now encodes our requested " + w + "x" + h
                        + ": dropping the remembered peer profile "
                        + "(and the saved copy, otherwise the next cold start asks for it again)")
                peerOwnFormat = null
                try {
                    listener?.onPeerProfile(0, 0)
                } catch (t: Throwable) {
                    AppLog.w("CMD", "onPeerProfile(clear) callback threw (ignored)")
                }
            }
            return
        }
        // **方向相反的档位不当成「对端档位」**：现场 `926×1920`（竖）把「横屏 + 缩放」
        // 整个顶掉，用户看到的是"分辨率自己跳去跟随车机"。那种档位是对端按自己的朝向
        // 夹出来的，不是手动设置；只记下来，绝不接管。
        if (want[0] > 0 && want[1] > 0
                && EncodeSize.isLandscape(w, h) != EncodeSize.isLandscape(want[0], want[1])) {
            if (peerSeenW != w || peerSeenH != h) {
                peerSeenW = w
                peerSeenH = h
                AppLog.w("CMD", "Peer encodes " + w + "x" + h + " while we asked "
                        + want[0] + "x" + want[1] + " - other orientation, remembering it for the "
                        + "menu only (not following it)")
                try {
                    listener?.onPeerSize(w, h)
                } catch (t: Throwable) {
                    AppLog.w("CMD", "onPeerSize callback threw (ignored)")
                }
            }
            return
        }
        // 已经在跟随：学到新的就更新成新的
        if (own != null) {
            if (own[0] == w && own[1] == h) {
                return
            }
            peerOwnFormat = intArrayOf(w, h)
            AppLog.i("CMD", "Peer encodes " + w + "x" + h + " while we asked "
                    + want[0] + "x" + want[1] + " - following the new profile")
            try {
                listener?.onPeerProfile(w, h)
            } catch (t: Throwable) {
                AppLog.w("CMD", "onPeerProfile callback threw (ignored): " + t.javaClass.simpleName)
            }
            return
        }
        // **没在跟随就不接管**：用户选的是缩放/屏幕，学到的这一对只记下来（下拉框用），
        // 下一次握手仍按用户的档位请求。
        if (peerSeenW != w || peerSeenH != h) {
            peerSeenW = w
            peerSeenH = h
            AppLog.i("CMD", "Peer encodes " + w + "x" + h + " while we asked "
                    + want[0] + "x" + want[1] + " - remembering it for the menu, "
                    + "the user's size mode stays in charge")
            try {
                listener?.onPeerSize(w, h)
            } catch (t: Throwable) {
                AppLog.w("CMD", "onPeerSize callback threw (ignored)")
            }
        }
    }

    /**
     * 把上次学到的「对端自有档位」（持久化在偏好里）装进来。
     *
     * 为什么要跨进程记：Car+ 只在自己被拉起时读一次分辨率设置，用户改完之后
     * Car+ 会收掉服务等人来连 —— 我们这边的进程却可能在中间被杀过。只放内存的话，
     * 重新打开应用又要拿屏幕尺寸去撞一次车机，屏幕上再弹一次「需要确认修改分辨率」，
     * 而那个框我们是点不动的。
     */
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
            // 屏幕尺寸还没设（onCreate 里我们先装档位、再 syncEncodeSize）：
            // 直接把它当作本次要报的值，别让它停在 1920×1080 的兜底上。
            encodeSize = intArrayOf(w, h)
        }
    }

    /**
     * 当前记着的「对端自有档位」；没有就是 `{0, 0}`。
     *
     * 首页「投屏画面」那一行点开的下拉框靠它决定「哪一项是当前值」，
     * 所以给的是**副本**：外面拿到数组随便改，不能影响 [peerOwnFormat]。
     */
    fun peerProfile(): IntArray {
        val own = peerOwnFormat ?: return intArrayOf(0, 0)
        return intArrayOf(own[0], own[1])
    }

    /** 当前要声明的编码分辨率（宽, 高）。 */
    fun encodeSize(): IntArray = encodeSize

    /**
     * 用户选的投屏画面尺寸档：`SIZE_SCREEN`（本机屏幕原尺寸）/ `SIZE_SCALED`（缩放到最长边 1920）。
     *
     * 用户没选过时**一律用缩放档**（见 [defaultSizeMode]）：把 3392×2399 这种车机屏尺寸原样
     * 报过去，对端要按它编码、再走无线传回来，很多机器吃不消。要全分辨率就自己在
     * 「投屏画面」里选「屏幕分辨率」，那个选择会一直沿用（见 [Prefs.sizeMode]，`-1` = 没选过）。
     */
    fun sizeMode(): Int {
        val p = sizePref
        return if (p == EncodeSize.SIZE_SCREEN || p == EncodeSize.SIZE_SCALED) p
        else defaultSizeMode()
    }

    /**
     * 改投屏画面尺寸档。只影响**下一次**握手（0x18007 不补发，见 [setCarScreen]），
     * 正连着时要由调用方自己走一次重连。
     *
     * @param mode [EncodeSize.SIZE_SCREEN] / [EncodeSize.SIZE_SCALED] / [EncodeSize.SIZE_UNSET]（回到默认：缩放）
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

    /**
     * 用户没选过时的默认档：**缩放分辨率**。
     *
     * 历史：0.2.5 按「这一轮连的是谁」推断（连本机就全分辨率、连局域网另一台才缩放）；
     * 0.2.6 收敛成一律缩放；0.2.7 一度改回屏幕分辨率，同版又改回**缩放**并把它排在
     * 下拉框第一项。理由：全分辨率出问题（编码端吃力、无线带宽、对端压不住）的表现是
     * 「卡 / 花 / 连不上」，而缩放的代价只是画面小一点 —— 真要全分辨率选一次就行，
     * 选过就永远沿用（`Prefs.sizeMode()` = 0/1）。
     */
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
        val next = peerOwnFormat?.let { intArrayOf(it[0], it[1]) } ?: requestedSize()
        // 结果没变就别再走一遍 setCarScreen：那会重复打一条完整日志，看起来像换了尺寸
        if (next[0] == encodeSize[0] && next[1] == encodeSize[1]) {
            return
        }
        AppLog.i("CMD", "Re-deriving the encoder size ($reason)")
        setCarScreen(sc[0], sc[1])
    }

    /**
     * **我们自己想报的**尺寸：屏幕原生（[SIZE_SCREEN]）或缩放后的（[SIZE_SCALED]），
     * 还没考虑对端自有档位。
     *
     * 这个值是「判断对端有没有改我们尺寸」的唯一基准。以前两处判据（[notePeerSize] 与
     * `0x10008` 那条日志）都拿 `snap(屏幕)` 当基准，于是在「按屏幕尺寸缩放」那一档必然
     * 误判：我们请的是 1920×1358，对端老老实实编 1920×1358，它和屏幕 3392×2399 不等，
     * 就被当成「对端有自己的档位」记下来 —— 用户刚选的「缩放」下一秒自己跳到
     * 「跟随车联设定」。
     */
    private fun requestedSize(): IntArray {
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

    /**
     * 把「对端说没开」的模块要回来（`0x18028`），只在**回到前台**时调一次。
     *
     * 现场证据：切到后台 2 秒后对端发来 `0x10026`（音频模块 `3=0`），随后 MEDIA 通道
     * 整整 100 多秒没有一块 PCM。参考实现收到 status=0 就回一张全 1 的表；我们补上，
     * 但**不在后台补**（后台保持安静），只等 Surface 重新挂上那一刻发一次，发完清空。
     */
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

    /**
     * 当前连上的对端是不是**本机自己**（回环地址）。
     *
     * 只有「连的是另一台设备」时音频才需要由我们解码播放 —— 声音从对端过来，这台机器
     * 不发声，不放就没声音。本机自连（Car+ 在 127.0.0.1 上）**不处理任何音频**：
     * 那条路上音频本来就在同一台机器里，再解一遍纯属多此一举，还会和车机自己的输出打架。
     *
     * 一条都没连上时按「本机」处理（保守：宁可不放，也不要在半连接状态抢声卡）。
     */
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

    /**
     * 清掉「一轮会话」的全部状态。
     *
     * 因为每轮都会自动重连，这步必须每轮都做：`handshakeDone` 留在 true
     * 的话，第二轮收到的 CMD 帧会被 `onCmdFrame` 整段跳过（判据是
     * `handshakeDone == false`），表现就是「连上了，但一个字节都不回」。
     */
    private fun resetRoundState() {
        rsa = null
        aesKey = null
        encrypted = false
        handshakeDone = false
        proofSeen = false
        mdVersion = null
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
                    // 连不上不等于「会话结束」：多半是用户还没在 Car+ 里点「连接」。
                    // 退避后继续等，而不是把整条链路关掉 —— 那才是「点了没反应」的来源。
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
                        "自动重连已停（车机端在拒绝重复建链）——去车机端点一次「断开」，再按「重连」",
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
            // 这是独立线程：异常没人接就是整个进程闪退。建链失败只是「没画面」，
            // 让它以一条日志收场，绝不该把应用带走。
            AppLog.e("CarLife+", "Session thread exited unexpectedly (open channels are kept)", t)
            notifyState("建链线程异常：" + t.javaClass.simpleName, connectedCount(), CHANNEL_COUNT)
        } finally {
            // 只有「当前这一代」才有资格收尾。旧线程若在重连后才醒过来，
            // 把 running 置 false 会把新会话的读线程一起带走 —— 表现就是重连完一个包都收不到。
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
     * 对端模式下找「这一遍该连谁」。
     *
     * 三条线索，顺序是**网段里有没有另一台设备**优先：
     *
     * 1. **本机回环**。Car+ 就在这台设备上，手动连接同样要能「自己连自己」。
     *    必须先探它：扫网段时会跳过本机地址，光靠扫描永远找不到自己。
     * 2. **网关**。连着对端热点时网关就是对端自己，命中率最高。
     * 3. **网段**。同路由器（不是热点）的部署里网关是路由器，得靠扫。
     *
     * 命中一次就记住，后面的遍直接复用 —— 每次都重扫一遍网段既慢又吵。
     * 选择规则本身在 [PeerPick.choose] 里（纯逻辑，自测覆盖）：网段里真有另一台时
     * 连它，一台都没有才连本机自己。
     *
     * @param scan 第几遍（只用于日志）
     * @return 要连的地址；这一遍什么都没找到时返回 null，调用方隔两秒再来一遍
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
        notifyState("正在找车联设备…", 0, CHANNEL_COUNT)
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
            // 手动连接不只能连另一台设备，也能「自己连自己」（车联就在这台设备上）。
            // 两条路都靠用户自己打开车联、选「百度CarLife+ 无线连接」—— 这一档**不拉起
            // Car+**（它可能是别的系统、或者另一台手机），所以我们只管一遍遍找。
            var pass = 0
            var peer: String? = null
            while (running && session == currentSession && peer == null) {
                pass++
                peer = findPeer(pass)
                if (peer == null && running && session == currentSession) {
                    // 这里**不回调 onNeedCarPlus**：手动连接不碰 Car+，而这条循环每两秒
                    // 走一遍，回调过去只会在日志里刷「没人在监听」—— 那句话在这一档没有意义。
                    notifyState("还没找到车联设备，继续找…", 0, CHANNEL_COUNT)
                    waitWhileActive(PEER_RESCAN_MS, session)
                }
            }
            if (peer == null) {
                return false
            }
            host = peer
            // 默认档不随「连的是谁」变化（0.2.7 起一律缩放分辨率），这里重算一次只是兜底：
            // 万一以后又把某个默认值挂在「连的是谁」上，重算必须发生在 connect(CMD) 之前，
            // 否则这次握手就用了错的尺寸。尺寸没变时 applyEncodeSize 会自己早退，不打日志。
            applyEncodeSize("peer resolved to " + peer)
        }
        AppLog.i("CarLife+", "Connecting CarLife+ -> " + host
                + " (round " + round + (if (peerMode) ", peer mode" else "")
                + ", first-frame policy=" + firstFrame.label + ")")
        notifyState(if (!peerMode) "等待车机端监听端口…"
        else if (host == PeerPick.SELF) "正在连接本机的车机端…"
        else "正在连接 " + host + "…",
            0, CHANNEL_COUNT)

        var attempt = 0
        val total = CHANNEL_COUNT
        while (running && !connect(CarlifeChannel.CMD, false)) {
            attempt++
            if (attempt == 3) {
                if (peerMode) {
                    notifyState("对方还没接受，正在重试", 0, total)
                } else {
                    // 分辨「Car+ 还没开服务」和「开了但 127.0.0.1 连不上」：前者只能等用户
                    // 在 Car+ 里点连接，后者是绑定地址的问题，再改握手也没用。
                    if (LanPeers.listening(cmdPort)) {
                        AppLog.w("CarLife+", "$cmdPort already has a listener, yet 127.0.0.1 "
                                + "refuses: the service is bound to another address. "
                                + "Retrying, but this is not a Car+-not-running problem")
                    } else {
                        AppLog.i("CarLife+", "Nothing listens on " + cmdPort + " yet: Car+ has "
                                + "not started its CarLife service. Open Car+ and tap CONNECT "
                                + "there, then this side picks it up by itself")
                    }
                    notifyState("正在打开车机端建链，等它把端口监听起来", 0, total)
                }
            } else if (attempt % 10 == 0) {
                notifyState(if (peerMode) "对方仍然没接（第 " + attempt + " 次）"
                else "仍在等车机端把端口监听起来（第 " + attempt + " 次）", 0, total)
                AppLog.i("CarLife+", "CMD port not up yet, still waiting (attempt $attempt)")
            }
            // 重连场景里 Car+ 会收掉自己的服务、等着车机来连（改完分辨率之后就是这样），
            // 它不会自己回来。我们在 1 秒 / 6 秒 / 20 秒各催一次，让它重新 bind 端口。
            // 对端模式没有 Car+ 可催 —— 那边的车联是用户手动开的，拉起来只会帮倒忙。
            if (!peerMode && (attempt == 2 || attempt == 8 || attempt == 25 || attempt == 60)) {
                try {
                    listener?.onNeedCarPlus(round, attempt)
                } catch (t: Throwable) {
                    AppLog.e("CarLife+", "onNeedCarPlus callback threw (ignored)", t)
                }
            }
            // 对端模式有自己的上限：这里等的是「扫描命中的那个端口一直开着」，不是
            // 等 Car+ 慢慢把端口建起来，所以几秒拿不到就退出去重扫。
            // 自动模式仍然用调用方给的值 —— 那一档是「无限等 Car+」，不能在这里截断。
            val cap = if (peerMode) PEER_CMD_ATTEMPTS else maxCmdAttempts
            if (cap > 0 && attempt >= cap) {
                val why = if (peerMode) {
                    "the peer stopped accepting, or this side is on the wrong network"
                } else {
                    ("Car+ is not running, CONNECT was not tapped, or this version does not "
                            + "listen on " + cmdPort)
                }
                AppLog.w("CarLife+", "CMD port refused " + attempt + " times: " + why)
                notifyState(if (peerMode) "连不上：先确认两台设备在同一个网络"
                else "还没就绪：车机端那边没建链", 0, total)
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

        // 开场包必须等七条通道都就位再发：提前发的话其余通道还没连上，
        // 对端可能因为「通道不全」直接丢弃。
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

    /**
     * 七通道就位后立刻发 `0x18001`，然后交给 [onCmdFrame] 事件驱动。
     *
     * **为什么是 0x18001**：0.8.4 的正常日志里，七通道连上后的第一条 TX 就是
     * `0x18001 body=4`，103ms 后对端吐出 `0x10002 / 0x1001b / 0x10018 / 0x10004`。
     * 而我们之前发的 `0x18052` 是**握手尾声**才该发的包
     * （0.8.4 它在收到 0x10049 之后才发），对端收到时没有上下文可挂，于是全程零回包。
     *
     * 不发 0x18001 的时候连接能活 180 秒 —— 那不是「对端在等我们」，是它压根没开始。
     */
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
     * CMD 帧到达 → 按 0.8.4 的时序表应答。
     *
     * 完整链路（0.8.4 日志 15:52:16.819 → 17.377）：
     * ```
     *   TX 0x18001 body=4
     *   RX 0x10002 body=2 ─ RX 0x1001b ─ RX 0x10018 ─ RX 0x10004 body=341
     *   TX 0x18048 body=38          (MD_INFO 应答)
     *   RX 0x10049 body=34          (手机证明)
     *   TX 0x1804a body=2  ┐
     *   TX 0x18003 body=31 ├ 三条紧挨着发
     *   TX 0x18027 body=63 ┘
     *   TX 0x18052 body=26          (能力上报，这里才是它的位置)
     *   RX 0x10051 ─ RX 0x10031 ─ RX 0x1006a
     *   TX 0x1806b body=395         (RSA 公钥)
     *   RX 0x1006c body=347         (加密种子)
     *   TX 0x1806d body=0
     *   RX 0x1006e
     *   TX 0x18007 body=16 encrypted (加密就绪 + 视频格式)
     *   RX 0x1004b body=2           (资格 PASSED)
     *   RX 0x10008 body=8           (VIDEO_INIT_DONE)
     *   TX 0x18009 body=0 encrypted
     * ```
     */
    private fun onCmdFrame(f: CarlifeFrame) {
        val id = f.messageId
        AppLog.i("CMD", "RX 0x" + Integer.toHexString(id) + " [" + labelOf(id)
                + "] body=" + f.body.size + "B " + hex(f.body, 0, 48))
        when (id) {
            RX_VERSION,
            0x10018,
            0x1001b,
            0x10022,
            0x10031,
            0x10035,
            0x10036,
            RX_ENCRYPT_READY ->
                // 通知类：0.8.4 收到后不回应（只置标志位）
                Unit

            RX_ELIGIBILITY -> {
                // `CarlifeAuthenResult { required bool authenResult = 1 }`：
                // **1 = 授权通过，0 = 手机端拒绝**（界面上那句「车机版本未经 CarLife
                // 授权，即将断开连接」就是它触发的，随后对端关掉全部通道）。
                //
                // 决定它的输入只有两样：0x18048 的 randomValue（手机端要从里面解出
                // 连接时间，拼成 brand+model+sdk+时间 的授权信息），以及 0x18003 里
                // 的 brand / model / sdk。两者都在握手的前半段 —— 所以顺序错了，
                // 这里就永远是 0。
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
                // MD 侧的模块状态表（`65574 MD_MODULE_STATUS`）。body 是**密文**
                // （48B = 3 个 AES 块），以前直接按明文解析，于是永远只打出一句
                // `unknown wire=7@0` —— 看起来像「对端什么都没说」。
                //
                // 参考实现 `CarPToCarL` 在这里是有动作的：解密 → 解析
                // `{1:条数, 2:重复{1:模块号, 2:状态}}` → 只要有任意一条 status=0，
                // 就回 `98344`（0x18028）把整张表置 1。
                //
                // **这里只解密 + 打日志，不发 0x18028**：从未回这一包时触控就是好的，
                // 说明「模块没开」不是触控失效的原因；贸然补发一个没验证过的包，
                // 只会在排障时多一个变量。
                // 先把解开的内容看清楚（这一行在以前从没出现过，因为 0x10026 总在
                // 握手刚结束那一刻到，被 `!handshakeDone` 挡在了外面）。
                val plain = cmdPlain(f.body)
                val mods = parseMdModules(plain)
                // 记下来：回到前台时要把这些模块要回来（见 [askMdModulesOn]）
                mdOffIds = mods.filter { it[1] == 0 }.map { it[0] }
                AppLog.w("CMD", "0x10026 = MD channel state: " + describeMdChannels(plain)
                        + " (decrypted from " + f.body.size + "B"
                        + (if (mods.isEmpty()) ", 一个模块都没解出来" else "") + ")"
                        + (if (mods.any { it[1] == 0 })
                            " - the peer counts these as off; the reference would answer "
                                    + "0x18028 (not answered: touch works without it)"
                           else ""))
            }

            RX_MD_INFO -> {
                // 收到 MD_INFO 之后的顺序，照官方车机端 SDK 的 handleMDInfo：
                // ```
                //   MD_INFO(0x10004) → 0x18003 车机元信息 → 0x18048 授权请求
                // ```
                // 两条必须是这个先后 —— 手机端算授权信息时要读 brand / model / sdk，
                // 读不到就只能按空值算。
                //
                // 以前我们把 0x18003 留在 0x10049（手机证明）之后才发，那一版是照着
                // Car+ 0.8.4 的日志排的：那条链路上对端不校验，先后无所谓；换成真
                // CarLife 就露出来了 —— 授权信息算不出来，回 `0x1004b {1:0}`。
                if (peerMode) {
                    sendDeviceInfo()
                }
                // randomValue 的两种写法见 [Pb.newAuthRandom]：真 CarLife 解析的是
                // `2.0;<yyyy-MM-dd-HH-mm-ss>` 里的时间，Car+ 接受 32 位 hex。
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
                // Car+ 这条链路在证明之后才要 0x18003；对端模式已经在上一步发过了，
                // 这里不再重发（同一份设备信息发两遍没有任何意义）。
                if (!peerMode) {
                    sendDeviceInfo()
                }
                // 0x18027 = `CarlifeStatisticsInfo`。第 4 个字段是**车机渠道号**，
                // 手机端拿它去 `setVehicleChannel()` → `checkChannel()`，是授权判定
                // 的一环；这里以前填的是 "127.0.0.1"（当成地址了），格式就不对。
                reply(
                    MSG_CHANNEL_INFO,
                    Pb.channelInfo(
                        RECEIVER_ID, RECEIVER_CARLIFE_VERSION, RECEIVER_VERSION_CODE,
                        RECEIVER_CHANNEL
                    ),
                    "statistics info (channel=" + RECEIVER_CHANNEL + ")"
                )
                // 0x18052 = 手机侧的 98386 HU_FEATURE_CONFIG。除了内容加密，**必须**带上
                // DISABLE_RESOLUTION_OPTION=1：不开它，引擎会把 0x18007 报的宽按档位表
                // 压回 1920×1080；开了之后才按我们报的原生尺寸编。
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
                // 0.8.4 日志：TX 0x18007 body=16 encrypted=true —— 正是这条开始加密。
                //
                // 载荷就是 `CarlifeVideoEncoderInfo`：车机侧在这里告诉手机「按这个尺寸编」。
                // 报**屏幕原生尺寸**：真正拦路的是上面 0x18052 里的
                // DISABLE_RESOLUTION_OPTION，开了它引擎才不再把宽压回 1920。
                //
                // 第 9 位 `needAdapterScreen` 固定关闭：打开后引擎改按自己那档渲染，
                // 输入坐标系跟着变，触控整块失效。详见 [Pb.videoEncoderInit]。
                // 值取快照，避免发送途中被 setCarScreen 改掉。
                val size = encodeSize
                val w = size[0]
                val h = size[1]
                val adapter = needAdapterScreen
                val fmt = Pb.videoEncoderInit(w, h, VIDEO_FPS, adapter)
                // 明文 hex 单独打一行：加密后日志里只剩「16B encrypted」，
                // 想核对载荷本身（字段号/varint）就没别的入口了。
                AppLog.i("CMD", "0x18007 plaintext " + hex(fmt, 0, fmt.size)
                        + " = {1:" + w + ", 2:" + h + ", 3:" + VIDEO_FPS
                        + (if (adapter) ", 9:needAdapterScreen=1" else "") + "}")
                reply(
                    MSG_ENCRYPT_READY,
                    fmt,
                    "encrypt ready + video format " + w + "x" + h + "@" + VIDEO_FPS
                            + (if (adapter) " (needAdapterScreen=1)" else "")
                )
            }

            RX_VIDEO_INIT -> onVideoInit(f.body)

            else -> {
                // 未分类的消息也把字段摊开打：`0x10036`（16B，加密）每次都在
                // `0x1004b {1:0}` 之后 200 多毫秒到达，很可能就是手机端发的
                // 授权挑战（`CarlifeAuthenRequest{randomValue}`）—— 但我们从来
                // 没看过它解密后的样子，只当二进制丢了。先看清楚再决定回什么。
                val plain = cmdPlain(f.body)
                AppLog.w("CMD", "Unclassified RX 0x" + Integer.toHexString(id)
                        + " (" + f.body.size + "B) = " + Pb.dump(plain)
                        + "  raw=" + hex(plain, 0, 64)
                        + ", logged but not answered")
            }
        }
    }

    /**
     * 用内容密钥解开 CMD body（加密从 0x18007 起生效）。
     *
     * 我们发了 `0x18052 CONTENT_ENCRYPTION=1`，于是手机的 `0x1004b` /
     * `0x10008` 等回包也是 AES/ECB 密文。之前一律当明文解析，`0x10008`
     * 的 `{w,h,fps}` 永远解不出来 —— 手机到底采用了多大，一直是个盲区。
     *
     * 不是密文（长度不是 16 的倍数、没协商过加密、解不开）时原样返回。
     */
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

    /**
     * 收到 `0x10008`（VIDEO_INIT_DONE）—— 握手最后一步。
     *
     * 这一步的应答 `0x18009` **就是编码器的点火开关**。所以能不能立刻回，
     * 取决于我们此刻能不能接住第一个 IDR：Surface 在就立刻回，Surface 不在就压住。
     */
    private fun onVideoInit(cipher: ByteArray) {
        // 0x10008 的 body 是**加密**的（16B 密文 = 8B 明文 + PKCS#5 填充）。
        // 之前直接当 protobuf 解 → 永远返回 null → 「手机实际采用多大」这条信息
        // 一直看不见，只能拿 SPS 反推。现在先解密再解字段。
        val body = cmdPlain(cipher)
        // 对端报的协商格式：{1:w, 2:h, 3:fps}
        val fmt = parseVideoFormat(body)
        if (fmt != null) {
            videoFormat = fmt
            // 这是「手机实际采用的尺寸」，不是我们请求的那个。开了 0x18052 的
            // DISABLE_RESOLUTION_OPTION 之后它应该原样接受；仍被改小就说明压它的是
            // 别的层（厂商 mix 适配层）——或者 Car+ 那边是**手动档位**，坚持用自己的。
            // 后者要记住它的值，否则每次重连都要跟它对冲（车机上弹「需要确认修改分辨率」）。
            // 基准用 [requestedSize]（本次真正报出去的那一对），不是裸屏幕尺寸 ——
            // 缩放档下两者不同，拿屏幕当基准会把这个尺寸误记成「对端自有档位」。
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

    /** 发一条 CMD 应答，并按当前是否已启用加密决定是否 AES 包一层。 */
    /**
     * 发 `0x18003` —— 车机自身的元信息（`CarlifeDeviceInfo`）。
     *
     * 字段表来自官方车机端 SDK 附带的 `CarlifeDeviceInfoProto.proto`，
     * 这里只填手机端算授权 / 显示设备名会用到的那几个。
     *
     * field 14（机型）在百度组件的「已连接设备」里显示成车机名，保持中文；
     * 其余按语义填（平台 / 厂商 / SDK / CarLife 版本）。
     */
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

    /**
     * 不按通道默认头长、直接指定 8/12 字节头发一帧 —— 试探阶段需要排除「头长猜错」这个变量。
     */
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
            // **VIDEO 通道要预留足够大的接收缓冲。**
            //
            // 一路 1080p 的画面在快速变化时能跑到 40fps / 十几 Mbps，而我们对每一帧
            // 还要做拼帧、拼 WS 帧、入队。只要这个读线程偶发地被拖慢几十毫秒，
            // 内核缓冲一满，对端的 write() 就会阻塞 —— 而它对「写不出去」的处理是
            // **丢掉这一帧继续跑**（实时优先）。它丢一帧，我们这边就花到下一个 IDR。
            // 缓冲给足，这些抖动就被内核吃掉了，对端根本感觉不到。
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

    /**
     * 接管一条已经建好的连接：注册发送端、起读线程。
     *
     * 只有 [connect] 一条路径进来，但注册发送端 / 起读线程 / 粘包处理 / 加密判定
     * 这几件事都集中在这里，改动时只需要看这一处。
     */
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
        // 对端地址必须记下来：出问题时第一个要回答的就是「这个连接到底是谁连的」。
        // 之前只记通道状态，读日志时无从判断连进来的是 Car+、对端手机还是别的什么东西。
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
            // draining 期间继续读：主动断开时要把对端剩下的字节和它的 FIN 收完，
            // 这样它那一侧的会话才算真正结束（只 close 的话对端可能还停在「连接中」）
            while (running || draining) {
                var f: CarlifeFrame?
                try {
                    f = CarlifeFrame.read(input, ch)
                } catch (se: CarlifeFrame.StalledException) {
                    // 已经吃掉半个帧、剩下的永远不会来：这条通道从此只会「字节在涨、帧不出」，
                    // 继续读就是假装它在工作（导航没声音正是这种假活）。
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
                // CMD 是唯一的控制通道：每一帧都交给事件驱动器按 0.8.4 的时序应答。
                //
                // 闸门只对「握手期的应答」有效：握手走完还回 0x18048/0x18052 只会把对端
                // 又拽回握手态。但 `0x10026`（MD 模块状态表）是**握手刚结束那一刻**到的
                // 通知，以前正好被这道闸门吃掉 —— 现场日志里它只出现一行裸帧，没有任何
                // 解析结果。给它一个例外，只读不发。
                if (ch == CarlifeChannel.CMD && (!handshakeDone || f.messageId == 0x10026)) {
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
     * VIDEO 通道的 body 解密。
     *
     * @return 解出来的明文；不需要解密或解不出来时返回 null（调用方保持原样）。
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

    /** 控制类通道逐帧打印；视频只打印前几块，避免刷屏。 */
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

    /**
     * CMD 上报特征配置。flag=1 加密，0 不加密（0.8.2 只在握手成功后发 1）。
     *
     * 和握手路径**同一个构造函数**（[Pb.featureConfig]）：只要少了
     * `DISABLE_RESOLUTION_OPTION=1`，引擎就会把 0x18007 的宽压回 1920 —— 这条丢过
     * 一次就是全链路白测，所以不许在这里「只发加密位」。
     */
    fun sendCapability(flag: Int): Boolean {
        val payload = Pb.featureConfig(flag)
        val ok = send(CarlifeChannel.CMD, MSG_CAPABILITY, payload)
        AppLog.i("CarLife+", (if (ok) "TX" else "TX failed") + " CMD 0x18052 feature config "
                + "(CONTENT_ENCRYPTION=" + flag + ", DISABLE_RESOLUTION_OPTION=1, "
                + payload.size + "B) " + hex(payload, 0, 32))
        return ok
    }

    /**
     * 发一条消息 —— **只入队，不写 socket**。
     *
     * 可以在任意线程调用，包括 UI 线程：编码是纯内存操作，真正的 `write()`
     * 落在 [Sink] 的线程里。返回值只表示「通道在、帧已进队列」，不代表对端已收到
     * （写失败会在发送线程里记日志并关闭该通道）。
     */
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

    /**
     * 发一条触摸报文。
     *
     * 走哪条封装由 [touchEncrypt] 决定：**AES 密文**。改成明文（参考实现的写法）
     * 并没有让触控回来 —— 详见 [touchEncrypt] 里那张对照表。
     */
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

    /**
     * 0x18007 第 9 位：要不要请引擎做「等比适配」。**默认关**。
     *
     * 只影响**下一次握手**（0x18007 只发一次，重发会把对端编码器重置掉），
     * 所以改完要点一次「重连」。
     */
    fun setNeedAdapterScreen(on: Boolean) {
        needAdapterScreen = on
        AppLog.w("CMD", "0x18007 needAdapterScreen -> " + on
                + (if (on) " (diagnostic: the engine may re-scale the input space)"
                   else " (default)"))
    }

    /**
     * 往 9340 发一个**硬按键**（`0x68008`，body `{1: keycode}`）。
     *
     * 存在的理由只有一个：Car+ 自己的模态提示（「确认修改分辨率」）会把触摸吃掉，
     * 而按键在引擎里走的是 `dispatchKeyEvent`，不是同一条路径 —— 现场那次
     * 「整块画面点不动」如果按钮能按掉，就说明只有触摸被挡。
     */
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

    /** 当前会不会真的加密（会话没加密时，这个开关没有意义）。 */
    fun touchEncrypted(): Boolean = touchEncrypt && encrypted && aesKey != null

    /** 会话内容密钥（MEDIA 的 0x30001 参数帧自己也是密文，播放端要用它解）。 */
    fun sessionKey(): ByteArray? = aesKey

    /**
     * 主动断开 —— **先跟对端把话说清楚，再关自己的 socket**。
     *
     * 只做 `sockets.get(ch).close()` 的话，我们自己这边瞬间干净了，
     * 但对端（Car+ 里的 CarLife 会话）还停在「已连接」：
     *
     *  - 它的 VIDEO 编码线程可能正把一帧写完，close 造成的 RST 会让它把这当成「异常掉线」，
     *    于是它的会话状态未必回落；
     *  - Car+ 的界面随之一直显示「运行中」，而 CarLife 只允许一条会话 ——
     *    下一次连接要么被拒，要么连上了但一个字节都不来。
     *
     * 所以现在分三步走，顺序不能换：
     *  1. **停发**：先把 7 条发送线程关掉，保证不会再有半帧写出去；
     *  2. **半关输出**（`shutdownOutput`，发 FIN）：只关写方向，读方向留着 ——
     *     对端读到 EOF 就知道「车机侧主动退出了」，这跟 RST 是两件事；
     *  3. **收尾**：等 [BYE_GRACE_MS]，读线程把对端剩下的字节和它的 FIN 收完，
     *     最后才 `close`。
     *
     * 日志里的 `对端 EOF n/7` 就是这件事到底成没成的证据：全部 7 条都 EOF，
     * 说明对面也走了；不足则警告一句「组件可能仍认为会话在跑」，并且不假装成功。
     *
     * @param why 这次断开的原因（「重连」/「退出」/「停止」），直接进日志
     */
    fun disconnect(why: String) {
        val hadAny = running || sockets.isNotEmpty()
        val t0 = System.currentTimeMillis()
        // 让建链线程和读线程都别再以为自己在服务。epoch+1 之后旧线程只会自己收摊，
        // 不会去改下一轮的状态（曾经就是这里没隔离，导致重连一直连不上）。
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
            // 它不会自己收 —— 现场后果是「之后永远连不上」（端口不再监听）。
            // 唯一的自救是把它的后台进程杀掉，让它下次被拉起时走一遍干净的初始化。
            CarPlusLauncher.killBackground("the peer kept " + (half - eof) + " channels open")
        }
        notifyState("已断开", 0, CHANNEL_COUNT)
    }

    /**
     * 停止会话。现在是 [disconnect] 的别名 —— 以前直接 close，
     * 退出/重连都被 CarLife 判成「异常掉线」，组件一直挂在「运行中」。
     */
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
     * 守着这一轮会话，直到「对端关掉全部通道」或「长时间零字节」。
     *
     * **把「最长等待」当成「会话寿命」是错的**：`deadline = now + 180_000` 然后
     * `while (... && now < deadline)`。它把「最长等待」当成「会话最长寿命」，
     * 于是每一轮都在第 3 分钟被我们自己切断 —— 日志里 MEDIA 还在哗哗进字节，
     * 下一行就是「第 1 轮会话结束」，正是「一段时间后卡住不动」。
     *
     * 改成看门狗：以「有没有字节」为准，只有连续 [IDLE_DEAD_MS] 完全没动静
     * 才认为会话死了。静止画面下对端仍会零星发帧（日志实证：1.3 秒 16KB），
     * 所以 45 秒的静默确实只可能是死会话。
     *
     * @return 结束原因（写进日志，便于区分「对端关的」还是「我们判死的」）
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

    /**
     * 轮内收尾：优雅关掉这一轮的 socket，但保住 `running`（接下来要重连）。
     *
     * 和 [disconnect] 的区别只有一条：不动 `epoch`。
     * 动了的话建链线程自己就会被判成过期，重连逻辑永远走不到。
     */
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
     * 单通道发送端：队列 + 一条专用写线程。
     *
     * 存在的原因只有一个，但足够致命：**主线程不能碰 socket**。
     * 触摸事件跑在 UI 线程，直接 `write()` 会被 Android 判成
     * `NetworkOnMainThreadException` 并杀掉整个进程 —— 表现为「一按屏幕就闪退」。
     *
     * 三条规则：
     *  1. **调用方永不阻塞**：入队即返回，UI 线程再怎么点都不会被 socket 拖住
     *     （触摸 MOVE 每秒 60 次，真卡住就是 ANR）；
     *  2. **队列满了先丢 MOVE**：手势里 DOWN/UP 必须配对（对端漏一个 UP 会一直
     *     停在「按住」状态），中间的 MOVE 丢了只是轨迹粗糙一点，所以只丢它；
     *  3. **写失败即判定通道死亡**：置 closed，后续 `send()` 立刻返回 false，
     *     免得往一条已经断掉的流里无限堆积。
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
                // 没有 MOVE 可丢，说明是控制/应答消息堆积（正常不会发生）：
                // 宁可直接拒收新帧，也不要把关键应答悄悄扔掉。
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

        /**
         * 原始字节日志。**限速是硬要求**：VIDEO 一秒能到 680KB，按「每 16KB 一条」
         * 打就是 40 条/秒，28 秒就能把整个 2000 行缓冲刷掉 —— 真出问题时最该看的那段
         * 反而被这堆数字挤没了（「导航卡顿后闪退」那次就是这么丢掉现场前半段的）。
         *
         * 现在只保留真正有信息量的两类：
         * ```
         *   每个通道的头 4KB —— 带 hex，是判断封装/明文/密文的唯一依据，一条不省
         *   之后每 100KB 且距上一次 ≥10 秒 —— 一条，只为确认「通道还活着」
         * ```
         */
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
        // ------------------------------------------------------------ CarLife+ 消息号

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

        /**
         * 模块开启（`98344 HU_MODULE_CONTROL`），回 `0x10026`（`65574 MD_MODULE_STATUS`）用。
         *
         * 参考实现的做法：对端发来的模块表里只要有 status=0，就把它**整张表**按
         * 「全部置 1」回过去（`{1:条数, 2:重复{1:通道号, 2:1}}`）。不回，对端就一直认为
         * 这些模块没开 —— 视频照推，但输入这类模块级能力可能整体不生效。
         */
        const val MSG_MODULE_CONTROL = 0x18028

        /** 我方 RSA 公钥。 */
        const val MSG_RSA_KEY = 0x1806b

        /** 收到加密种子的确认。 */
        const val MSG_SEED_ACK = 0x1806d

        /** 加密就绪 + 视频格式（= CarLife 的 VIDEO_ENCODER_INIT，载荷 `{1:宽, 2:高, 3:帧率}`）。 */
        const val MSG_ENCRYPT_READY = 0x18007

        /**
         * 0x18007 里的帧率。
         *
         * 本来就跟分辨率是同一条消息的两个字段，所以放在一起。固定 30 —— Car+ 实际
         * 出帧就是 30fps（0.8.2 起没见它变过），调到别的值只会让它重配编码器。
         */
        const val VIDEO_FPS = 30

        /** VIDEO_INIT_DONE 的应答。 */
        const val MSG_VIDEO_ACK = 0x18009

        /**
         * 我们在 CarLife 侧显示成什么。
         *
         * `0x18003`（receiverInfo）的四个字段按参考实现的语义是
         * **平台 / 厂商 / 机型 / 版本**，不是一个「名字」填四遍。
         *
         * 之前四个都填「车联小屏」的结果（2026-11-11 日志）：
         * ```
         *   TX 0x18003 {1:"车联小屏" 4:"车联小屏" 14:"车联小屏" 20:"1.0"}
         *   RX 0x1004b {1:0}                       ← 资格位 0
         *   11 秒后 Round 1 ended (peer closed every channel)
         * ```
         * 手机端把 field 1 当平台名去比对，「车联小屏」显然不是一个平台；
         * field 20 的 "1.0" 也不像任何一个 HU SDK 版本。它给的正是体验模式的期限：
         * 先让你连上、11 秒后断开并提示「车机版本未经 CarLife 授权」。
         *
         * 所以按语义填：平台 Android、厂商 Baidu、机型保留中文（Car+ 的设备列表
         * 显示的就是它）、版本用一个像 HU SDK 的号。这几个常量是**唯一**要动的
         * 地方 —— 哪一组能过资格位，只能一组组试，日志里 `0x1004b` 会立刻给出答案。
         */
        const val RECEIVER_PLATFORM = "Android"
        const val RECEIVER_VENDOR = "Baidu"

        /** 机型位。Car+ 的「已连接设备」里显示的就是这个字符串，保持中文。 */
        const val RECEIVER_NAME = "车联小屏"

        /** 通道名 / 接收端标识（纯 ASCII，某些对端会把它当 URI 片段拼）。 */
        const val RECEIVER_ID = "carlinkmonitor-receiver"

        /** `CarlifeDeviceInfo.sdk`（field 20）：Android API 级别的**字符串**，不是版本号。 */
        const val RECEIVER_SDK = "37"

        /**
         * `CarlifeDeviceInfo.carlifeversion`（field 24）—— **车机端 CarLife 的版本**。
         *
         * 这一位以前根本没发。手机端判「车机版本是否受支持」看的就是它，
         * 缺了直接回 `0x1004b {1:0}`（授权失败）、11 秒后断连。
         *
         * 取值来自车机端 APK 里唯一的版本号常量 `4.1.9.3`。
         */
        const val RECEIVER_CARLIFE_VERSION = "4.1.9.3"

        /**
         * 车机渠道号（`CarlifeStatisticsInfo.channel`，0x18027 的第 4 个字段）。
         *
         * 手机端 `VehicleChannelUtils.checkChannel()` 的规则（反编译 8.8.4 得到）：
         * 非空、匹配 `2\d{7}`、且**不等于** `20000000`（AFTERMARKET，售后渠道）。
         * `20011100` 是 `VEHICLE_CHANNEL_NORMAL`，最中性的一个合法值。
         */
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
         * 读超时（毫秒）。**这条用来抓「通道假活」**。
         *
         * 帧的读取是「先读头里的长度，再按长度读满 body」。一旦长度字段和真实字节对不上
         * （头长猜错、中间漏了一段、或者对端换了封装），`readFully` 就会永远等一段
         * 永远不会来的字节 —— 表现出来**不是报错，而是这条通道静默死掉**：
         * `rxBytes` 还在涨（字节确实进来了），但一帧都不再派发。
         *
         * 有了超时就能把两种情况分开：
         * ```
         *   超时时这一帧一个字节都没开始 → 通道只是安静（TOUCH/DATA 本来就常年没人说话），继续等
         *   超时时这一帧读到一半         → 长度字段对不上，这条通道已经没法再用，明确关掉并报错
         *                                  (CarlifeFrame.StalledException，容忍 20 秒)
         * ```
         * 后者正是「TTS 通道字节在涨、导航却一点声音都没有」那种现象唯一能留下的证据。
         */
        private const val SO_TIMEOUT_MS = 5000

        /** 一轮存活不到这个时间，算「刚连上就被拒」。 */
        private const val QUICK_DEATH_MS = 10_000L

        /** 连续这么多轮快速死亡就停止自动重连（判定 Car+ 在拒绝重复建链）。 */
        private const val QUICK_DEATH_MAX = 3

        /** 这么多秒一个字节都没有，才判定会话已经死了。 */
        private const val IDLE_DEAD_MS = 45_000L

        /**
         * 视频通道多久没有新字节就认为「流断了」。
         *
         * 为什么单独看 VIDEO：其他通道（MEDIA/CMD）还活着、socket 也没断，但视频流
         * 不来了 —— 表现就是「画面永远停在最后一帧」，而全局看门狗因为还有字节在流动
         * 不会触发。日志里静止画面 1.3 秒仍有 16KB，所以完全不发基本只可能是断了。
         *
         * 取 20 秒：在 Car+ 里改分辨率后它会把推流收掉、等车机重连（表现为画面一直
         * 等在那里），20 秒足够自愈；而实测最长 IDR 间隔约 11 秒，仍留了近一倍余量，
         * 不会把「画面真的静止」误判成断流。
         */
        private const val VIDEO_STALL_MS = 20_000L

        /** CMD 未就绪时的轮询间隔（700ms；次数由 [setMaxCmdAttempts] 决定）。 */
        private const val CMD_RETRY_MS = 700L

        /**
         * 对端模式下 CMD 的重试次数上限（8 次 ≈ 5.6 秒）。
         *
         * 这一档要等的是「扫描命中的端口一直开着」，不是等对方慢慢把端口建起来 ——
         * 拿不到就退出去重扫网段，比原地死等有用。
         */
        private const val PEER_CMD_ATTEMPTS = 8

        /**
         * 两次扫描之间的间隔（ms）。
         *
         * 一轮 /24 扫描约 1.5 秒，中间再歇 2 秒 —— 太密只是白烧电，太疏用户在对端
         * 点了「无线连接」之后要干等。这一档不设总次数上限：什么时候开端口由用户
         * 在对面决定，他随时可以自己停。
         */
        private const val PEER_RESCAN_MS = 2000L

        /**
         * 半关之后给对端多少时间把它那一侧也关掉（ms）。
         *
         * 300ms 是实测取的值：本地回环上，对端从收到 FIN 到回 FIN 通常是个位数毫秒，
         * 留 300ms 是为了盖住「它正忙着把一帧 VIDEO 写完」这种情况 —— 写完之后它会发现
         * 读方向已经 EOF，然后关掉自己。太短（<100ms）会看到 EOF 不足 7 条，
         * 太长（>1s）就是让「重连」按钮明显卡一下。
         */
        /**
         * 半关之后等对端 FIN 的收尾窗口。
         *
         * **200ms 而不是 300**：现场（OnePlus + Car+）这条链路对半关**从来不回 FIN**
         * （日志里永远是 `peer EOF 0/7`），300ms 是纯等 —— 每次改分辨率重连都要多付
         * 100ms，而它之后必然要 kill 掉 Car+ 的后台进程重来。
         * 真会优雅收尾的版本，200ms 也够它把最后几个字节和 FIN 送完。
         */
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
         * 解析 0x10026 的通道状态表：`0807 1204 0801 1000 …`
         * （field1=条数，field2=重复子消息 {field1=通道号, field2=状态}）。
         *
         * **为什么写得这么啰嗦**：这只是「打一行日志看看对端怎么说」，却曾经把
         * `onCmdFrame` 整条链路带崩过 ——
         * `ArrayIndexOutOfBoundsException: length=48; index=-134490410`。
         * 原因是长度字段按 `int` 拼、位移超过 31 位后 javac 把 `<<` 按
         * `shift & 31` 处理，拼出一个负数长度；`Math.min(b.length, i + len)`
         * 取到负数，`i = end` 之后下一次 `b[i]` 就越界。
         * 现在长度一律按 `long` 拼、越界就停手 —— 解析失败最多丢一行日志，
         * 绝不允许它影响协议处理。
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

        /**
         * 解析 0x10026（已解密）的模块表，返回 `[通道号, 状态]` 列表。
         *
         * 结构和 [describeMdChannels] 看到的是同一份（`{1:条数, 2:{1:id, 2:status}}`），
         * 但这里要把值**取出来用**（status=0 的模块要回 0x18028 置 1），
         * 所以单独写一个返回结构化结果的版本，且同样「越界就停手、绝不抛」。
         */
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
