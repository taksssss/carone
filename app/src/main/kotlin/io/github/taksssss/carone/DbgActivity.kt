package io.github.taksssss.carone

import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * CarOne：以车机侧身份连本机 Car+ 的 CarLife 通道，H.264 解到屏幕并按 TOUCH 协议回写手势。
 * 无需改组件/root。握手最后一步 0x18009 必须等 Surface 就绪再回，否则首帧落空只剩黑屏（见 [CarlifePlusLink.setHoldVideoAck]）。
 */
class DbgActivity : Activity(), CarlifePlusLink.Listener {

    private val ui = Handler(Looper.getMainLooper())

    // 重连/退出期间禁止再触发。
    @Volatile
    private var reconnecting = false

    /** 重连期间再次收到重连请求需排队（切输出、改分辨率会连着触发）。 */
    private var reconnectQueued = false

    // 排队那次是否连对端档位记忆一起清（长按重连/换方向）。
    private var reconnectQueuedRelearn = false

    @Volatile
    private var quitting = false

    // 正在打包导出，一次只能一个。
    @Volatile
    private var exporting = false

    // 正在换 SurfaceView，期间会连锁触发两次 surface 回调。
    @Volatile
    private var rebuilding = false

    private var link: CarlifePlusLink? = null
    private var decoder: H264Decoder? = null
    private var m3: M3Decoder? = null

    /** 解码引擎：默认本地 MediaCodec，设置页可切 media3（备选）。 */
    private var useM3 = false
    private var audio: CarlifeAudio? = null

    /** 导航播报音频（TTS 通道 9241），已混进主轨。 */
    private var nav: NavAudio? = null

    // 播报叠进音乐 PCM，声卡只留一条流。
    private var navMix: NavMix? = null
    private var avc: AvcStream? = null

    // ------------------------------------------------------------ 界面层

    private var prefs: Prefs? = null
    private var home: HomeScreen? = null
    private var settings: SettingsScreen? = null
    private var about: AboutScreen? = null

    // M3 底栏，投屏页隐藏以免切掉 80dp 画面。
    private var navBar: Ui.NavBar? = null

    /** 首页/设置/关于是平级三页，三个 layer 是 pager 的子视图。 */
    private var pager: Pager? = null
    private var homeLayer: View? = null
    private var settingsLayer: View? = null
    private var aboutLayer: View? = null
    private var castLayer: View? = null

    /** 投屏页的调试按钮栏：调试模式关掉时整条不出现，把屏幕全给画面。 */
    private var castBar: View? = null
    private var page = PAGE_HOME

    /** 「投屏分辨率与手机不一致」这一轮已经提示过（每轮只提示一次，不重复弹）。 */
    private var saidResWarn = false

    /** 该弹比例提示时应用恰好在后台（例如还在 Car+ 里）—— 等回到前台再弹。 */
    private var pendingResWarn = false

    /** MEDIA 通道音频字节数，仅本机自连时累计（[CarlifeAudio.bytesIn] 此时为 0）。 */
    @Volatile
    private var mediaAudioBytes = 0L

    /** 送去车机浏览器播放的字节数（和本机播放分开记；排查「浏览器没声音」时看它）。 */
    private var pageAudioBytes = 0L

    /** 浏览器发来的移动事件条数（只用于日志汇总）。 */
    private var pageMoves = 0

    /** TTS 通道收到的字节数，同上。 */
    @Volatile
    private var ttsAudioBytes = 0L

    /** 蓝牙音频通道提示这一轮连接已经弹过（永久关闭由 Prefs.hideAudioRouteHint 记）。 */
    private var saidAudioWarn = false

    /** 该弹音频提示时应用不在投屏页/在后台 —— 等回到前台与投屏页再弹。 */
    private var pendingAudioWarn = false

    /** 「帧率」这条提示这一轮已经给过结论（提示过 / 判定不必提示）。 */
    private var saidFpsWarn = false

    /** 实测最高帧率（0=未测到）；取峰值而非瞬时值，手机端 VFR 静止时不发帧。 */
    private var fpsPeak = 0

    /** 「画面在动」的采样点数（每秒一次，见 [FpsHint.isActive]）。 */
    private var fpsActiveSamples = 0

    /** 连续低帧采样数；任一采样超过 30 帧即清零，仅用于日志。 */
    private var fpsLowStreak = 0
    private var fpsLowActive = 0

    /** 帧率观察兜底截止时刻（uptimeMillis，0=未开始）。 */
    private var fpsObserveEnd = 0L

    /** 预热截止时刻（uptimeMillis，0=未开始），见 [FPS_WARMUP_MS]。 */
    private var fpsWarmUntil = 0L

    /** 是否已排下一次采样；同时只留一个 tick，避免采样点数两遍。 */
    private var fpsTickPending = false

    /** 该弹帧率提示时不在投屏页 —— 等进了投屏页再弹。 */
    private var pendingFpsWarn = false

    /** 是否在前台。弹窗前必须看它：后台 show 对话框会 BadTokenException。 */
    private var resumed = false

    private var root: FrameLayout? = null
    private var surfaceView: SurfaceView? = null

    // ---------------------------------------------------------- 浏览器模式
    private var web: WebBridge? = null

    private var browserOverlay: View? = null

    /** 浏览器模式的「更多设置」子页（端口 / Tesla 访问地址）。 */
    private var browserSettingsOverlay: View? = null

    /** 地址区（每条地址 + 一句「怎么连得上」，条目之间是灰线）。 */
    private var browserAddrList: LinearLayout? = null

    /** 「查看全部 N 个地址 / 收起」那一行（只有一条地址时不显示）。 */
    private var browserAddrToggle: TextView? = null

    /** 上一次刷进列表的地址串，只用来判断要不要重建 / 打日志。 */
    private var browserAddrKey = ""

    /** 分辨率切换代号：连续换档只认最后一次的检查。 */
    private var sizeApplyGen = 0

    /** 新尺寸未到位的截止时刻；期间首页按新档位显示预估尺寸。 */
    private var sizePendingUntil = 0L

    /** 对端是否无视 0x18007 补发；实测确认后直接重连。 */
    private var peerIgnoresResend = false

    /** 地址列表是否展开（默认只显示第一个，点一下看全部）。 */
    private var browserUrlExpanded = false
    private var browserStatText: TextView? = null

    /** 「画面通路」那一行的值（压缩帧直传 / 有没有人在放声音）。 */
    private var browserPathText: TextView? = null

    /** Tesla 兼容那行的开关（授权回调里要回滚它的状态）。 */
    private var teslaRowSwitch: M3Switch? = null

    /** Tesla 兼容那一行下面的说明（地址就绪后要改文案）。 */
    private var teslaSubText: TextView? = null

    /** 授权/重试入口：开关开但 VPN 未就绪时显示。 */
    private var teslaRetryWrap: View? = null

    /** 「访问地址」那一行（改完要立刻反映出来）。 */
    private var teslaAddrRow: Ui.Row? = null

    /** 浏览器主页「后台运行权限」那一行（授权回调后要刷新它的状态）。 */
    private var backgroundRunRow: Ui.Row? = null

    /** 本进程是否已经主动弹过后台运行权限申请（避免切页/重连反复弹）。 */
    private var bgPermAskedThisProcess = false

    /** 兼容模式分组里的「渲染方案」那一行（选完立刻反映出来）。 */
    private var videoRendererRow: Ui.Row? = null

    /** 本轮连接是不是蓝牙触发的自动接收 —— 这种情况下不许把原厂界面顶到前台。 */
    @Volatile
    private var autoReceiveSession = false

    /** 「画布 WebGL 渲染」开关那一行（原生视频方案下置灰）。对齐 WheelPlay。 */
    private var canvasWebglRow: Ui.Row? = null

    /** 地址卡里的「HTTPS 端口」那一行。 */
    private var browserPortRow: Ui.Row? = null

    /** 地址卡里的「HTTP 端口」那一行。 */
    private var browserHttpPortRow: Ui.Row? = null

    /** 地址卡里的「HTTP 自动跳转 HTTPS」那一行（Tesla 兼容时要强制关掉）。 */
    private var httpRedirectRow: Ui.Row? = null

    /** 明文页面画面出口：本机解码 → ImageReader → JPEG；https 走 WebCodecs 直传。 */
    private var imagePump: ImagePump? = null

    /** 解码器现在是不是正往往 imagePump 的输出面上解。 */
    private var decodeForImages = false

    /** 正在显示的输入弹层（同一时间只允许一个）。 */
    private var askScrim: View? = null

    /** 窗口未获焦时记下输入框，等 onWindowFocusChanged 再弹键盘。 */
    private var pendingImeInput: android.widget.EditText? = null

    /** 上一轮 tick 时 6.6.6.6 在不在。变一次就重启一次解码（解不解码取决于它）。 */
    private var teslaWasRunning = false


    /** 浏览器全屏物理像素尺寸（0,0=未报过）；编码尺寸以它为准，页面已乘过 devicePixelRatio。 */
    private var browserFull = intArrayOf(0, 0)

    /** SurfaceHolder 回调：rebuildSurface 换新实例时必须挂同一个回调。 */
    private var surfaceCallback: SurfaceHolder.Callback? = null

    /** 投屏页「画面到底有没有在走」的巡检起点（0 = 没在巡检）。 */
    private var ensureSince = 0L

    /** 巡检里重建过几次 Surface（最多两次，再多就是别的问题）。 */
    private var ensureRebuilds = 0

    /** 一轮「等首帧」的起点：media3 建播放器慢，不能按 1.5 秒就下判断。 */
    private var watchFrom = 0L

    /** 等首帧这件事的代数：每次重新开始都 +1，旧的那条计时链据此自行作废。 */
    private var watchToken = 0

    /** 不透明黑幕：盖住 SurfaceView 残留的上一轮最后一帧，首帧上屏后撤掉。 */
    private var curtain: View? = null
    /** 投屏页常驻退出按钮：进入时半透明，数秒后变清晰；仅本机投屏显示。 */
    private var castExitBtn: TextView? = null
    private var hud: TextView? = null
    /** HUD + 调试按钮块的那块顶栏（FrameLayout，两块各贴一个角）。 */
    private var topArea: FrameLayout? = null

    /** 顶栏重算的「已经在下一帧排了一次」标志 —— 防止 posted 回调再排新回调。 */
    private var topRetry = false
    private var hint: TextView? = null
    private var logPanel: LinearLayout? = null

    /** 日志面板上那颗「停止记录 / 开始记录」按钮（切完要改字）。 */
    private var logRecBtn: Button? = null
    private var logText: TextView? = null

    /** 日志面板那行标题 —— 它同时是「本次连接 / 全部」的切换按钮。 */
    private var logTitle: TextView? = null

    /** 面板最前面那段固定内容（上次崩溃报告 + 未正常退出的尾巴），每次打开时算一次。 */
    private var logHead = ""

    /** true = 看全部运行日志；false = 只看本次连接（默认）。 */
    private var logFull = false

    /** 上一次画到面板上的文本，用来判断「这一秒有没有新行」——没变就不重绘，别跟滚动打架。 */
    private var lastLogText: String? = null

    /** 换文本后等布局落定再滚动的监听器；换文本前先摘掉，避免叠加。 */
    private var logScrollFix: View.OnLayoutChangeListener? = null

    /** 自身 scrollTo 的时刻（uptimeMillis）；120ms 内的滚动事件算代码触发。 */
    private var logScrollByUsAt = 0L

    /** 最后一次手动滚动时间（uptimeMillis）；校正滚动需给它让路。 */
    private var logUserScrollAt = 0L

    private var fitBtn: Button? = null
    private var engBtn: Button? = null

    /** SPS / 解码器报出的真实画面尺寸。0 表示还不知道（此刻不发触摸）。 */
    @Volatile
    private var videoW = 0

    @Volatile
    private var videoH = 0

    @Volatile
    private var videoKnown = false

    /** 画面适配：[TouchMap.MODE_FIT] 适应 / [TouchMap.MODE_STRETCH] 拉伸。 */
    @Volatile
    private var fitMode = TouchMap.MODE_FIT

    @Volatile
    private var surfaceReady = false

    /** Surface 销毁时刻（uptimeMillis，0=未销毁）；后台/通话销毁回来时要重开音频。 */
    private var surfaceGoneAt = 0L

    /** 「是否期望连接」：UI 上的运行/停止以它为准，不看建链线程此刻跑到哪一步。 */
    @Volatile
    private var linkWanted = false

    /** 界面是否活着（onCreate→true，onDestroy 开头→false）；KeepAliveService 据此判断能否派发通知操作。 */
    @Volatile
    internal var alive = false

    /** 本次连接流程里有没有自动拉起过 Car+（一次连接只拉一次，免得反复抢前台）。 */
    private var carPlusOpened = false

    private var gesture = false

    /** 整笔手势是否走复合通道 0x68001；中途切换会让对端指针状态错位。 */
    private var multiActive = false

    // 调试栏不提供对照实验按钮（固定密文/关适配/原生尺寸），需要时临时加回。

    /** 最后一次触摸换算到视频坐标后的位置 —— 断开时补发 UP 要用（否则对端停在「按住」）。 */
    private var lastPx = 0
    private var lastPy = 0
    private var lastMoveAt = 0L
    private var touchSent = 0L
    private var touchFail = 0L

    @Volatile
    private var pcmFrames = 0L

    @Volatile
    private var chunkSeen = 0L
    private var fps = 0L
    private var fpsRenderedAt = 0L
    private var fpsAt = 0L

    /** 黑屏自救走到第几级（0=没走过；1=换掉了旧关键帧；2=换掉了 SurfaceView）。 */
    @Volatile
    private var resumeLevel = 0

    /** media3 的「推了帧却没上屏」看门狗（切引擎后定住时自动退回本地）。 */
    private var m3RenderedSeen = 0L
    private var m3PushedSeen = 0L
    private var m3StuckSince = 0L

    /** 上一次看到的 m3 会话（[M3Decoder.startedAt]）：换了会话就把计数归零。 */
    private var m3Session = 0L
    private var saidNoSize = false
    private var saidFirstChunk = false
    private var saidPcm = false

    /** PCM 模式：0=判定中 1=明文 2=AES 密文（见 sniffPcm）。只由 MEDIA 读线程写。 */
    @Volatile
    private var pcmMode = 0
    private var pcmCipherVotes = 0
    private var pcmProbeBlocks = 0

    /** TTS 通道首帧只记一次。 */
    private var saidTts = false

    /** TTS 通道见过的消息号：每出现一个新 id 记一行，靠日志把「哪个 id 是参数/数据」钉死。 */
    private val ttsIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** MEDIA 通道见过的「非 0x30001/0x30006」消息号（看有没有第三条音频流藏在里面）。 */
    private val mediaIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** 收到过多少块播报数据（HUD 上直接看「TTS 到底有没有数据」）。 */
    @Volatile
    private var ttsBlocks = 0L
    private var saidTtsNoCfg = false
    private var saidTtsGuess = false

    /** TTS 载荷取证：长度/间隔/首字节稳定性 —— 用来定「是不是裸 PCM、有没有帧头」。 */
    private val ttsStat = TtsStat()
    private var ttsStatLogAt = 0L

    /** 「播报开/关」：关掉后 TTS 只统计不播 —— 用来隔离「是不是播报轨拖累了音乐」。 */
    @Volatile
    private var navMuted = false

    /** TTS 音频块标准长度（0x40003 定长 1024B）；控制帧长度差一个量级，按长度挡掉。 */
    private var ttsPcmLen = 0

    /** 因为长度不像音频块而被挡掉的帧数。 */
    @Volatile
    private var ttsOddLen = 0L

    /** 「解不开但不像密文」的块只提示一次，免得刷屏。 */
    private var saidTtsLoudBlock = false

    /** 判成「密文噪声」丢掉的块数（前几条打日志，之后只计数）。 */
    private var ttsNoiseDrops = 0

    /** 收到过几个 IDR / 上一个 IDR 的时刻 —— 用来解释「切回来要黑多久」。 */
    @Volatile
    private var idrSeen = 0L

    @Volatile
    private var lastIdrAt = 0L

    /** 上次崩溃报告；面板文本 = 崩溃报告 + 本次日志，复制时由 [copyLog] 统一拼接。 */
    private var crashReport: String? = null

    // 上次运行日志尾部（被系统杀掉时唯一的线索），正常退出为 null。
    private var lastRunTail: String? = null

    /** 「上次没有正常退出」的标志文件：启动时创建，onDestroy 时删除。 */
    private var runMarker: java.io.File? = null

    /** 资源遥测（内存/线程/fd）与 TTS 诊断的节流时间戳。 */
    private var lastResourceAt = 0L

    /** 上一次视频计数的字节数与时刻（算对端码率用）。 */
    private var lastVideoBytes = 0L
    private var lastVideoBytesAt = 0L

    /** 上一次打解码计数的时间（见 [logVideoCounters]）。 */
    private var lastVideoStatAt = 0L
    private var lastTtsRaw = 0L
    private var lastTtsFrames = 0L
    private var lastTtsLogAt = 0L

    /** TTS 通道派发到 onTts 的帧数（和「原始字节」对比，就能看出帧有没有卡住）。 */
    @Volatile
    private var ttsFrames = 0L

    // ------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive = true
        Crash.stage(this, "DbgActivity.onCreate: enter")
        try {
            boot()
        } catch (e: Throwable) {
            // 启动期抛错画到屏幕上，便于截图回传。
            showFatal("onCreate", e)
        }
    }

    private fun boot() {
        Crash.stage(this, "DbgActivity.onCreate: log-sink")
        attachLogSink()
        // 设置先于任何界面/方向决定。
        val p = Prefs(this)
        prefs = p
        // 日志默认一直记，调试开关只决定界面显示量。
        AppLog.setRecord(true)
        fitMode = if (p.fit() == Prefs.FIT_STRETCH) TouchMap.MODE_STRETCH else TouchMap.MODE_FIT
        // 主题与动态取色须早于首次 buildUi：颜色在构造 View 时读取。
        Ui.applyTheme(this, p.themeMode())
        Ui.applyDynamicColor(this)
        Crash.stage(this, "DbgActivity.onCreate: orientation")
        applyOrientation()
        try {
            // 屏幕常亮只跟投屏页走（见 [keepScreenOn]）；不加 FLAG_FULLSCREEN，全屏交给 hideSystemBars 的 insets 控制。
            // Android 15+ 强制 edge-to-edge：关掉 decorFitsSystemWindows，由页面自己处理 inset。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            }
            // 系统栏透明（显式写，免得 ROM 默认值不同）。
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                // 必须写回：个别 ROM 的 getAttributes() 返回副本。
                window.attributes = lp
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "Window flags failed (cosmetic only): $e")
        }
        // 隐藏系统栏不能在 onCreate 做：此时 decorView 还没建；实际调用点在 showPage。

        Crash.stage(this, "DbgActivity.onCreate: decoder")
        decoder = H264Decoder(object : H264Decoder.Listener {
            override fun onVideoSize(w: Int, h: Int) {
                if (w > 0 && h > 0 && (w != videoW || h != videoH)) {
                    videoW = w
                    videoH = h
                    videoKnown = true
                    // 新尺寸已到：当场认定成功，并翻回「对端不吃补发」的结论。
                    if (sizePendingUntil > 0) {
                        AppLog.i(TAG, "Encoder size switch took: " + w + "x" + h
                                + " (new SPS, no reconnect)")
                        sizePendingUntil = 0
                        peerIgnoresResend = false
                    }
                    // 记下真实尺寸，断开后首页显示「上次 1920×1080」。
                    prefs?.setLastCast(w, h)
                    ui.post {
                        applyLayerSize(force = true)
                        // 「自动」方向就是靠这个尺寸决定的：画面是宽的转横屏、是高的转竖屏
                        applyOrientation()
                        updateHomeRes()      // 首页那两行分辨率跟着刷新
                    }
                }
            }

            override fun onFirstFrame() {
                ui.post {
                    // 缓存帧重放会产生假首帧，不进投屏页（见 CastGate.enterOnFirstFrame）。
                    if (!CastGate.enterOnFirstFrame(castingLive(), quitting)) {
                        return@post
                    }
                    resumeLevel = 0
                    // 顺序不能反：先摆画面层尺寸再撤黑幕，否则过渡帧会被拉伸。
                    applyLayerSize(force = true)
                    (surfaceView ?: castLayer)?.post { hideCurtain() }
                    hint("画面已就绪 —— 可直接在画面上滑动操作车联")
                    // force 重下发尺寸：参数已对但缓冲区还是旧尺寸时会早退，首次连接画面铺不满。
                    applyLayerSize(force = true)
                    enterCast("first frame")
                    // 再补两次 force 布局：一次等布局稳定，一次等系统栏收起。
                    ui.postDelayed({ applyLayerSize(force = true) }, 150)
                    ui.postDelayed({ applyLayerSize(force = true) }, 500)
                    ui.postDelayed({ maybeWarnResolution() }, 800)
                    ui.postDelayed({ maybeWarnFps() }, 1600)
                }
            }

            override fun onError(why: String) {
                // 解码失败会直接表现为黑屏，不能因为调试关闭就不报告
                ui.post { alert("解码失败：$why") }
            }

            /** 连重启都不出画说明 Surface 已作废（硬解不报错，只静默不吐帧）；换新 SurfaceView。回调在解码线程，须 post 回主线程。 */
            override fun onStall(restarts: Int, why: String) {
                ui.post { rebuildSurface("no frame from the decoder $restarts times: $why") }
            }
        })

        // media3 装配仍在此完成：切引擎只改标志，重建会丢掉记住的 Format。
        var wantM3 = p.decoder() == Prefs.DECODER_M3
        if (wantM3 && !M3Deps.ok()) {
            AppLog.w(TAG, "media3 selected in settings but dependencies are missing: "
                    + M3Deps.missing() + " -> using the local decoder this time")
            wantM3 = false
        } else if (wantM3 && media3TookUsDown(Crash.readLast(this))) {
            // media3 会导致进程被系统回收，因此回到本地解码，避免再次触发
            AppLog.w(TAG, "Last crash happened inside media3, using the local decoder for this run")
            wantM3 = false
        }
        useM3 = wantM3
        m3 = M3Decoder(this, object : M3Decoder.Listener {
            override fun onFirstFrame() {
                ui.post {
                    // 同本地解码：缓存帧重放的假首帧不进投屏页（见上面本地解码那处）。
                    if (!CastGate.enterOnFirstFrame(castingLive(), quitting)) {
                        return@post
                    }
                    // 同本地解码：先摆层再撤黑幕（见 H264Decoder.onFirstFrame 的注释）
                    applyLayerSize(force = true)
                    (surfaceView ?: castLayer)?.post { hideCurtain() }
                    hint("画面已就绪（media3 硬解）—— 直接在画面上滑动即可操作车联")
                    applyLayerSize(force = true)
                    ui.postDelayed({ applyLayerSize(force = true) }, 150)
                    enterCast("first frame (media3)")
                    ui.postDelayed({ maybeWarnResolution() }, 800)
                    ui.postDelayed({ maybeWarnFps() }, 1600)
                }
            }

            override fun onError(why: String) {
                // media3 出错立刻切回本地解码。
                ui.post { fallbackToLocal(why) }
            }

            /** media3 报出的真实画面尺寸：回前台/重连后 SPS 可能迟迟不来，触摸映射需要它。 */
            override fun onVideoSize(w: Int, h: Int) {
                if (w > 0 && h > 0 && (w != videoW || h != videoH)) {
                    videoW = w
                    videoH = h
                    videoKnown = true
                    prefs?.setLastCast(w, h)
                    AppLog.i(TAG, "Video size " + w + "x" + h
                            + " reported by media3 (touch mapping enabled)")
                    ui.post {
                        applyLayerSize(force = true)
                        applyOrientation()
                        updateHomeRes()
                    }
                }
            }
        })

        avc = AvcStream { au, ts, chunks -> onAccessUnit(au, ts, chunks) }
        // 样本自带 SPS/PPS（浏览器和本机同一份字节）；B 图只在浏览器路丢（无 ctts，PTS=DTS）。
        val webNow = prefs?.browserMode() == true
        avc?.sinkWantsParams = true
        avc?.dropNonRefB = webNow

        Crash.stage(this, "DbgActivity.onCreate: ui")
        buildUi()
        // 返回键：33 起走 OnBackInvokedDispatcher，34 起还能拿到跟手进度
        installBackHandler()

        Crash.stage(this, "DbgActivity.onCreate: link")
        // 优先接盘进程级链路，七条通道与会话状态原样继承。
        val old = sharedLink
        val lk = old ?: CarlifePlusLink().also { sharedLink = it }
        link = lk
        // 先装回对端档位再算编码尺寸（syncEncodeSize 会读它）。
        val pw = prefs?.peerW() ?: 0
        val ph = prefs?.peerH() ?: 0
        // 仅在「随车联设置」时装回历史档位，偏好值保留以便界面选回。
        if (pw > 0 && ph > 0 && prefs?.peerActive() == true) {
            lk.setPeerProfile(pw, ph)
        }
        // 浏览器全屏尺寸跨进程保存：重启后首次握手就报它，否则会退回手机屏分辨率。
        val bw = prefs?.browserW() ?: 0
        val bh = prefs?.browserH() ?: 0
        if (bw > 0 && bh > 0) {
            browserFull = intArrayOf(bw, bh)
        }
        // 尺寸档装回；未设置则由链路取默认（缩放分辨率）。
        lk.setSizeMode(sizeModePref())
        // 编码尺寸写在 0x18007；是否被采纳取决于 0x18052 的 DISABLE_RESOLUTION_OPTION（见 Pb.featureConfig）。
        // 方向随画面走；每次都设，重建/旋转后可能不同。
        syncEncodeSize()
        lk.setListener(this)
        if (old == null) {
            lk.setTarget("127.0.0.1", 800)
            lk.setFirstFrame(CarlifePlusLink.FirstFrame.HANDSHAKE)
            // 一直等：可能要在 Car+ 里停留半分钟才会点「连接」
            lk.setMaxCmdAttempts(0)
            // 开局 Surface 必然还没有，先把 0x18009 压住
            lk.setHoldVideoAck(true)
            // 触摸封包固定密文：明文在 9340 会被整帧丢弃，实测两种都点不动。
            lk.setTouchEncrypt(true)
            // needAdapterScreen 写死关：一开就废触控。
            lk.setNeedAdapterScreen(false)
            AppLog.i(TAG, "New CarLife+ session object (first in this process)")
        } else {
            AppLog.i(TAG, "Reusing the process-wide CarLife+ session: channels "
                    + lk.connectedCount() + "/" + CHANNEL_COUNT
                    + ", video started " + lk.videoStarted())
        }

        // 音频：MEDIA 通道的 PCM 直接进 AudioTrack，参数等 0x30001 来了再改
        val au = CarlifeAudio(this)
        audio = au
        // 按档位设主轨 usage：OPPO/vivo 用 USAGE_UNKNOWN 避开自连双路混音（CarMode 同策略）。
        au.setRouteUsageForMode(currentMode())
        // 导航播报混进主轨，不再自建第二条轨。
        val mix = NavMix()
        // 起播前攒 64ms（两块，每块 32ms），避免网络抖动造成静音。
        mix.setPrefillMs(64)
        navMix = mix
        au.setNavMix(mix)
        // 静音状态必须在此落一次：syncBrowserMode 启动时跑得更早，那时 audio 还是 null。
        syncLocalAudioMute()
        // 浏览器模式音频走 tap 直达页面；本地音频恒开。
        au.tapOnly = prefs?.browserMode() == true
        au.tap = { b, off, len ->
            // 浏览器模式下声音全给浏览器；同一份 PCM 只一个播放器，避免回声。
            val w = web
            if (prefs?.browserMode() == true && w != null) {
                // 换格式重建 AudioTrack 时 tap 会停顿；量出停顿便于排查采样率切换卡顿。
                val nowMs = System.currentTimeMillis()
                val gap = if (lastTapAt == 0L) 0L else nowMs - lastTapAt
                if (gap > 300 && tapGaps++ < 5) {
                    AppLog.w(TAG, "Browser audio: the tap paused for " + gap
                            + "ms (format switch / track rebuild?)")
                }
                if (gap > 600) {
                    // 断了这么久，页面那边肯定已经欠载；清掉残留再从头锁相
                    w.resetPageAudio("tap was silent for " + gap + "ms")
                }
                lastTapAt = nowMs
                // 统一成 48kHz 双声道再送页面：重采样放本机（Resample.Stream 已验证），页面只按 48k 播放。
                val out = tapNormalize(b, off, len)
                if (out != null) {
                    w.pushAudio(out, 0, out.size)
                    pageAudioBytes += out.size.toLong()
                }
            }
        }
        au.start()
        val nv = NavAudio(mix)
        nav = nv
        nv.start()

        Crash.stage(this, "DbgActivity.onCreate: session")
        // 打开应用即连接：默认关；它与「连接模式」不同，后者决定走哪家通路。
        if (p.autoConnect()) {
            AppLog.i(TAG, "Auto-connect is on: starting the session right away (mode "
                    + Prefs.connModeTag(p.connMode()) + ")")
            linkWanted = true
            startSession()
            ui.postDelayed({ openCarPlusIfIdle() }, CAR_PLUS_DELAY_MS)
        } else {
            AppLog.i(TAG, "Auto-connect is off: waiting for the user to press CONNECT")
            refreshHome()
        }
        ui.post(stats)
        maybeShowDisclaimer()
        Crash.stage(this, "DbgActivity.onCreate: done")
        showLastCrash()
        askNotifyPermission()
        // 冷启动带 AUTO_RECONNECT 时直接重连（链路已建好），延迟等首帧布局稳定。
        if (intent?.getIntExtra(EXTRA_AUTO, 0) == AUTO_RECONNECT) {
            ui.postDelayed({ notifyReconnect() }, 300)
        }
    }

    /** Android 13+ 运行时申请通知权限；拒绝也不影响保活服务。 */
    private fun askNotifyPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            return
        }
        try {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        } catch (e: Throwable) {
            // 个别 ROM 上 checkSelfPermission 会抛（权限被策略藏掉），不影响主流程
            AppLog.w(TAG, "POST_NOTIFICATIONS check failed (cosmetic only): $e")
        }
    }

    /** 首次启动必须先同意免责声明；不同意直接退出，下次启动再问。 */
    private fun maybeShowDisclaimer() {
        val p = prefs ?: return
        if (p.disclaimerAgreed()) {
            return
        }
        val text = "CarOne 是非官方的开源 CarLife 车机端实现，仅供个人学习与研究使用。\n\n" +
                "开源地址：" + GITHUB_URL + "\n" +
                "开源协议：GNU General Public License v3.0（GPL-3.0）\n\n" +
                "二次开发或再分发必须同样以 GPL-3.0 开源并保留原作者署名，不得闭源商用；" +
                "使用时请遵守当地法律法规，风险由使用者自行承担。本项目与百度及各车联厂商无关。"
        try {
            AlertDialog.Builder(this)
                .setTitle("免责声明")
                .setMessage(text)
                .setCancelable(false)
                .setNegativeButton("不同意") { _, _ -> finish() }
                .setPositiveButton("同意并继续") { _, _ ->
                    p.setDisclaimerAgreed()
                    AppLog.i(TAG, "Disclaimer agreed: " + GITHUB_URL)
                }
                .show()
        } catch (e: Throwable) {
            AppLog.w(TAG, "Disclaimer dialog failed: $e")
        }
    }

    /** 日志按连接落盘（filesDir/logs/session-*），并用 marker 判断上次是否异常退出。 */
    private fun attachLogSink() {
        try {
            val dir = logDir()
            val marker = java.io.File(filesDir, MARKER)
            runMarker = marker
            // 兼容改名前留下的 marker，升级后首次启动仍能识别。
            val legacyMarker = java.io.File(filesDir, LEGACY_MARKER)
            val unclean = marker.exists() || legacyMarker.exists()
            migrateLegacyLog(dir)
            // 必须先读尾巴，再开新文件（开新文件之后「上一份」就定格了）
            val prev = AppLog.newestFile(dir)
            val tail = if (unclean) AppLog.tailOf(prev, 6000) else null
            AppLog.openSink(dir)
            if (tail != null && tail.isNotEmpty()) {
                lastRunTail = tail
            }
            if (unclean) {
                AppLog.w(TAG, "Previous run did not exit cleanly (process was most likely killed); "
                        + "its last log lines are appended below")
            }
            try {
                java.io.FileOutputStream(marker, false).close()
                legacyMarker.delete()
            } catch (ignored: Throwable) {
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "Could not open the log file sink (not fatal): $e")
        }
    }

    // 连接日志目录（内部存储，导出时打包）。
    private fun logDir(): java.io.File = java.io.File(filesDir, "logs")

    /** 把改名前的 cldbg-last.log 搬进 logs/；文件名故意保持不变，否则找不到。 */
    private fun migrateLegacyLog(dir: java.io.File) {
        val old = java.io.File(filesDir, LEGACY_LOG)
        if (!old.exists()) {
            return
        }
        try {
            dir.mkdirs()
            val dest = java.io.File(dir, "session-legacy.log")
            if (!dest.exists() && old.renameTo(dest)) {
                return
            }
        } catch (ignored: Throwable) {
        }
        old.delete()
    }

    /** 首页/设置恒竖屏；投屏页按设置档位，自动档拿到 SPS 后按画面宽高比决定。Android 16+ 大屏会忽略锁定请求。 */
    private fun applyOrientation() {
        val p = prefs
        // 画中画里不改方向：比例由 enterPip 的 aspectRatio 定。
        if (inPip) {
            return
        }
        val want: Int
        if (page != PAGE_CAST || p == null || p.browserMode()) {
            // 首页/设置竖屏；浏览器模式下投屏页只剩状态卡，也用竖屏。
            want = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            // 投屏页按设置的方向档；「自动」要等画面宽高，先横过去再竖回来。
            want = if (p.orientation() == Prefs.ORIENT_PORTRAIT) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
        try {
            if (requestedOrientation != want) {
                requestedOrientation = want
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "setRequestedOrientation failed (Android 16+ ignores it on large screens): $e")
        }
    }

    /** 上次崩溃报告贴到日志面板顶部并展开，只在崩溃后首次启动提示。 */
    private fun showLastCrash() {
        val last = Crash.readLast(this) ?: return
        // 每次 onCreate 都贴会像还在崩，故只在崩溃后首次启动弹提示。
        crashReport = last
        if (Crash.alreadySeen(this, last)) {
            return
        }
        Crash.markSeen(this, last)
        AppLog.w(TAG, "Previous run crashed at stage " + Crash.stageOf(this))
        showLog("════ 上次运行时崩溃 ════\n$last\n════ 本次日志 ════\n")
        hint("上次运行时曾崩溃 —— 详情已打开，请点击「复制」发送给开发者")
    }

    /** 启动期致命错误页：堆栈铺屏并落盘，方便复制回传。 */
    private fun showFatal(where: String, e: Throwable) {
        try {
            val txt = Crash.report(this, Thread.currentThread(), e)
            Crash.save(this, txt)
            AppLog.e(TAG, "Startup failed at $where", e)
            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            box.setBackgroundColor(0xFF141414.toInt())
            box.setPadding(dp(14), dp(12), dp(14), dp(12))

            val title = TextView(this)
            title.text = "启动失败：$where\n堆栈信息如下，请点击右下角「复制」发送给开发者以便定位。"
            title.setTextColor(0xFFFF6A5C.toInt())
            title.textSize = 13f
            box.addView(title)

            val body = TextView(this)
            body.text = txt
            body.setTextColor(0xFFE8E8E8.toInt())
            body.textSize = 9f
            body.typeface = Typeface.MONOSPACE
            body.setTextIsSelectable(true)
            val sv = ScrollView(this)
            sv.addView(body)
            box.addView(
                sv, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )

            val bar = LinearLayout(this)
            bar.orientation = LinearLayout.HORIZONTAL
            bar.gravity = Gravity.END
            bar.addView(smallButton("复制") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("carlife-dbg-crash", txt))
            }, smallLp())
            bar.addView(smallButton("知道了") { Crash.clearLast(this) }, smallLp())
            bar.addView(smallButton("退出") { finish() }, smallLp())
            box.addView(bar)
            setContentView(box)
        } catch (ignored: Throwable) {
            // 连错误页都建不起来：只能让系统照常崩，Crash 已经落盘了
        }
    }

    /** 状态栏常驻通知的唯一推送入口；退出/断开时不再上屏，避免通知复活。 */
    private fun pushKeepAlive(text: String, sub: String, busy: Boolean = false) {
        if (quitting || !linkWanted) {
            return
        }
        KeepAliveService.update(this, text, sub, busy)
    }

    /** 状态栏通知的「重连」按钮；reconnect 自带幂等。 */
    internal fun notifyReconnect() {
        ui.post {
            if (!reconnecting && !quitting) {
                reconnect()
            }
        }
    }

    /** 状态栏通知的「退出」按钮。 */
    internal fun notifyExit() {
        ui.post { quit() }
    }

    override fun onStart() {
        super.onStart()
        // 只挂给保活服务，不在 onStop 摘：后台按 Home 时通知按钮仍需直达；挂载点是伴生对象静态槽位。
        KeepAliveService.attachHost(this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 从通知的「重连」按钮拉起（Activity 被收走后）：走和按钮一样的路
        if (intent?.getIntExtra(EXTRA_AUTO, 0) == AUTO_RECONNECT) {
            notifyReconnect()
        }
    }

    /** 系统授权回调：VPN 授权成功则启动服务，拒绝则回滚开关。 */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_IGNORE_BATTERY -> {
                val granted = resultCode == android.app.Activity.RESULT_OK
                        || isIgnoringBattery()
                if (granted) {
                    AppLog.i("WEB", "Battery optimization exemption granted")
                } else {
                    AppLog.i("WEB", "Battery optimization exemption denied")
                    notifyUser("未允许后台运行，锁屏后画面可能停止更新；可点击主页「后台运行权限」重试")
                }
                refreshBackgroundRow()
                return
            }
            REQ_TESLA_VPN -> Unit
            else -> return
        }
        if (resultCode == android.app.Activity.RESULT_OK) {
            ensureTeslaVpnForSession()
        } else {
            // 在系统框里点「取消」：开关跟着回滚，别留一个开着却没生效的开关
            prefs?.setTeslaCompat(false)
            teslaRowSwitch?.setChecked(false, false)
            notifyUser("未授予 VPN 权限，Tesla 兼容未开启")
            AppLog.i("WEB", "Tesla VPN permission denied")
        }
        refreshTeslaRow()
    }

    /** 系统是否已经把本应用排除在电池优化之外（=允许后台运行）。 */
    private fun isIgnoringBattery(): Boolean {
        return try {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (t: Throwable) {
            // 个别 ROM 没有这项：保守当成「没豁免」，并引导前往设置开启
            AppLog.w("WEB", "Cannot query battery optimization state: " + t.javaClass.simpleName)
            false
        }
    }

    /** 申请忽略电池优化：已豁免则不打扰，否则先弹系统框，失败再退到设置列表/应用详情。 */
    private fun askBackgroundRunPermission(fromUser: Boolean = false) {
        if (isIgnoringBattery()) {
            if (fromUser) notifyUser("已允许后台运行，锁屏后画面会继续更新")
            refreshBackgroundRow()
            return
        }
        // 一级：系统确认弹窗，需 manifest 声明权限，否则静默失败。
        val dialog = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        dialog.data = android.net.Uri.parse("package:" + packageName)
        val canDialog = try {
            packageManager.resolveActivity(dialog, 0) != null
        } catch (t: Throwable) {
            false
        }
        if (canDialog) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(dialog, REQ_IGNORE_BATTERY)
                AppLog.i("WEB", "Asking for battery optimization exemption (system dialog)")
                return
            } catch (t: Throwable) {
                AppLog.w("WEB", "Battery dialog failed: " + t.javaClass.simpleName)
            }
        } else {
            AppLog.w("WEB", "No activity handles ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")
        }
        // 二级：电池优化列表；国产 ROM 直弹常漏掉本应用。
        openBatterySettingsList()
    }

    /** 直接弹框不可用时的兜底：系统「电池优化」应用列表。 */
    private fun openBatterySettingsList() {
        val list = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        try {
            list.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(list)
            AppLog.i("WEB", "Opened battery optimization settings list")
            return
        } catch (t: Throwable) {
            AppLog.w("WEB", "Battery settings list failed: " + t.javaClass.simpleName)
        }
        // 第三级：本应用详情页，每家 ROM 都有。
        openAppDetailsSettings()
    }

    /** 打不开电池优化弹框时的最后兜底：本应用的系统详情页。 */
    private fun openAppDetailsSettings() {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        intent.data = android.net.Uri.parse("package:" + packageName)
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            AppLog.i("WEB", "Opened app details settings")
        } catch (t: Throwable) {
            notifyUser("无法打开系统设置，请前往「设置 → 应用 → CarOne → 电池/后台运行」手动允许")
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        leavingByUs = false
        syncSystemBars()
        // 从系统设置页返回后刷新「后台运行权限」状态字（可能刚开了豁免）
        refreshBackgroundRow()
        // VPN 仅在 startSession 真正连接时按需建立，不因开关状态或仅打开 App 就拉起。
        // 从别的应用切回来时，dispatcher 上的开关可能被系统重置过 —— 按当前页面重设一次
        syncBackCallback()
        // 回到前台：Surface 可能刚被重建过，画面层再按当前适配方式摆一次
        if (page == PAGE_CAST) {
            applyLayerSize(force = true)
            ui.postDelayed({ applyLayerSize(force = true) }, 200)
        }
        // 只压未握手的连接：0x18009 只发一次，握手后再压无意义。
        link?.let { if (!surfaceReady && !it.videoStarted()) it.setHoldVideoAck(true) }
        if (pendingResWarn) {
            pendingResWarn = false
            ui.postDelayed({ maybeWarnResolution() }, 600)
        }
        if (pendingAudioWarn) {
            pendingAudioWarn = false
            ui.postDelayed({ maybeWarnTunnelAudio() }, 900)
        }
        if (pendingFpsWarn) {
            pendingFpsWarn = false
            ui.postDelayed({ maybeWarnFps() }, 1100)
        }
        // 回前台时检查「有数据但没上屏」，见 armResumeWatch。
        if (page == PAGE_CAST) {
            armResumeWatch()
        }
        // 被切后台打断的自动拉起回前台补一次；carPlusOpened 防止来回跳。
        if (linkWanted && !carPlusOpened && !autoReceiveSession && page == PAGE_HOME
            && link?.connectedCount() == 0
        ) {
            ui.postDelayed({ openCarPlusIfIdle() }, CAR_PLUS_DELAY_MS)
        }
        maybeRegisterAutoLink()
    }

    /** vivo/荣耀档后台等车机蓝牙连上后自动接收；权限被拒则静默退回手动。 */
    private fun maybeRegisterAutoLink() {
        val mode = currentMode()
        val wanted = (prefs?.autoReceive() ?: true)
                && (mode == Prefs.MODE_VIVO || mode == Prefs.MODE_HONOR)
        if (!wanted) {
            BluetoothAutoLink.unregister(this)
            return
        }
        if (BluetoothAutoLink.register(this) { onCarBluetoothConnected() }) {
            return
        }
        if (Build.VERSION.SDK_INT >= 31
            && !(prefs?.autoReceivePermAsked() ?: false)
        ) {
            prefs?.setAutoReceivePermAsked()
            try {
                requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 2)
            } catch (t: Throwable) {
                AppLog.w(TAG, "Cannot ask for BLUETOOTH_CONNECT: " + t.javaClass.simpleName)
            }
        }
    }

    /** 车机蓝牙连上 → 若开关开着且当前是 vivo / 荣耀档，后台开始等原厂端口。 */
    private fun onCarBluetoothConnected() {
        ui.post {
            if (quitting || !resumed || linkWanted) {
                return@post
            }
            val mode = currentMode()
            if (!(prefs?.autoReceive() ?: true)
                || (mode != Prefs.MODE_VIVO && mode != Prefs.MODE_HONOR)
            ) {
                return@post
            }
            AppLog.i(TAG, "Bluetooth connected - start auto receive")
            startConnect(auto = true)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) {
            maybeRegisterAutoLink()
        }
    }

    override fun onPause() {
        resumed = false
        // 「本应用主动跳去别家 App」的标志到这里就过期了：onUserLeaveHint 早在
        // onPause 之前就调用过（或没调用），再留着只会让下次真回桌面时误判。
        leavingByUs = false
        // 不停止会话：CarLife+ 只允许一条会话，断了再连会被拒（第 3 轮只活 2 秒就是证据）。
        // 只把「编码器点火」压住，等 Surface 回来再放 —— 而且只在还没点火时才有意义。
        link?.let { if (!it.videoStarted()) it.setHoldVideoAck(true) }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            pendingImeInput?.let { showIme(it) }
            syncSystemBars()
            // 提示框关掉、从别的窗口回来都会走到这里。窗口重新拿到焦点的那一刻
            // 画面层最容易停在旧几何上，顺手重摆一次。
            if (page == PAGE_CAST) {
                applyLayerSize(force = true)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 系统深/浅色变了：跟随系统的那一档必须整套色板重来，否则读的还是旧值。
        // 颜色是构造 View 时读走的，所以换完色板只能重建界面（页内状态都在 Activity 上，不受影响）。
        val wasDark = Ui.dark
        Ui.applyTheme(this, prefs?.themeMode() ?: Prefs.THEME_AUTO)
        if (wasDark != Ui.dark) {
            AppLog.i(TAG, "System theme changed -> "
                    + (if (Ui.dark) "dark" else "light") + " palette, rebuilding the UI (fade)")
            Ui.applyDynamicColor(this)
            // rebuildUi 自己会把当前页补回去（旧的写法在这里再补一次 showPage(page)，
            // 但那时 page 已经被 buildUi 改成首页了，等于没补）。
            rebuildUi(fade = true)
            return
        }
        syncSystemBars()
        applyLayerSize(force = true)
        // 转向之后「车机屏幕」的宽高也换了 —— 竖屏档必须竖着报（0x18007 只影响下次握手，
        // 正在播的这一轮不会被打断）。
        syncEncodeSize()
        // 横竖一换，顶栏可用宽度就变了 —— HUD 该不该让到按钮块下面要重算。
        // 必须在下一帧算：这一帧的 measuredWidth 还是换方向之前那一套。
        hud?.maxWidth = resources.displayMetrics.widthPixels - dp(24)
        topRetry = false
        ui.post { syncTopArea() }
        ui.postDelayed({ syncTopArea() }, 160)
        if (page == PAGE_CAST && videoKnown) {
            // 转了方向之后画面层要重新等比摆一次（Surface 尺寸也跟着变）
            ui.postDelayed({ applyLayerSize(force = true) }, 120)
        }
    }

    override fun onDestroy() {
        // 先关掉「活着」标志：这一刻之后，通知上的重连/退出该走服务侧的兜底，
        // 而不是往一个已经没有视图的实例上派发。
        alive = false
        ui.removeCallbacksAndMessages(null)
        BluetoothAutoLink.unregister(this)
        // 浏览器服务与帧泵都要停：它们各有一条线程和一个 listening socket，
        // 留着就是泄漏一个端口（下次进来 bind 会失败）
        stopBrowser()
        // 从保活服务上摘掉自己：服务可能比 Activity 活得久（Activity 被系统收走、
        // 链路留给下一个实例的那种情况），那时通知按钮该走兜底路径。
        // 弱引用本来也会随 GC 失效，这里只是把那个窗口提前关掉。
        KeepAliveService.detachHost(this)
        // 双保险：quit() 里已经撤过保活通知，但「link == null 直接 finish」那条路
        // 不走 quit 主体—— 正常退出就不该留一条常驻通知
        if (quitting) {
            KeepAliveService.stop(this)
        }
        // 正常退出就抹掉 marker：下次启动看到它就说明「上一次是被杀的」
        runMarker?.let {
            try {
                it.delete()
            } catch (ignored: Throwable) {
            }
        }
        link?.let {
            if (quitting) {
                AppLog.i(TAG, "App closing: " + it.summaryText())
                it.stop()
                sharedLink = null
            } else {
                // 不是主动退出（系统收走 / ROM 顺手 finish）—— 链路留给
                // 下一个 Activity，只摘监听防泄漏。decoder / audio 停掉不影响
                // 会话本身，新 Activity 会把它们重建并接回这条 link。
                it.setListener(null)
                AppLog.i(TAG, "Activity gone without quit: link kept alive (channels "
                        + it.connectedCount() + "/" + CHANNEL_COUNT + ")")
            }
        }
        decoder?.stop()
        m3?.stop()
        audio?.stop()
        nav?.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 取流

    private fun startSession() {
        // 一次连接 = 一段日志。必须在第一行就打标记：
        // 面板默认只显示这一段，落盘也换一个新文件，「启动 / Env」这些关键行
        // 正好落在这一段的开头。手动连接、重连、自动重连全都走这里，所以只需一处。
        AppLog.beginSession()
        AppLog.i(TAG, "★ CarLink Monitor started, build " + Ver.STAMP
                + " (connection log " + AppLog.sessionNumber() + ", the last " + AppLog.SESSION_FILES
                + " are kept on disk)")
        // 状态栏保活：连接流程一开始就挂上前台服务。
        // 按 Home 回桌面、Activity 被系统收走时，链路和这条通知都不断。
        KeepAliveService.start(this)
        // 上一次「断开」把后台全收了（浏览器服务 + 唤醒锁 + 蓝牙监听）：
        // 新一轮会话要把它们拉回来，否则浏览器模式重连后没有服务、页面连不上。
        if ((prefs?.browserMode() == true) && web == null) {
            startBrowser()
        }
        // Tesla VPN 等到车联通道连上后再检查（见 onState 的 all-connected 分支）：
        // 刚发起连接时端口还没 bind，过早建 VPN 没意义。断连时由
        // stopTeslaCompatOnDisconnect 对称地停。
        // 重连后须显式拉回音频线程：stopAllBackground 已停掉，audio.running=false 时 feed 丢帧。start() 幂等。
        ensureAudioThreads()
        maybeRegisterAutoLink()
        try {
            AppLog.i(TAG, "Env: " + CarPlusLauncher.describe(this)
                    + " | device " + Build.MANUFACTURER + " " + Build.MODEL
                    + " | Android " + Build.VERSION.RELEASE
                    + " (API " + Build.VERSION.SDK_INT + ")")
        } catch (e: Throwable) {
            AppLog.w(TAG, "Could not read environment info: $e")
        }
        if (!currentVendorInstalled()) {
            if (peerMode()) {
                // 手动连接不碰厂商 App：车联可能在本机，也可能在另一台设备上
                AppLog.i(TAG, "Manual mode: no vendor link App is needed (this device or another "
                        + "one runs CarLife; the user opens it and picks the wireless link)")
            } else {
                AppLog.w(TAG, "Vendor link App for " + Prefs.connModeTag(currentMode())
                        + " is not installed, so there is no local CarLife service to connect to")
                if (!offerListenMode()) {
                    // 弹过窗就不再叠一条提示：没得切的时候才用一句话交代清楚
                    alert("本机没有「" + Prefs.connModeName(currentMode()) + "」对应的车联 App，该方式不可用")
                }
            }
        }
        // 模式必须在 start 之前设：sessionLoop 一进去就按它分叉
        val peer = peerMode()
        link?.setPeerMode(peer)
        if (peer) {
            // 网关是对端模式的第一条线索：连着对端手机的热点时，网关就是对端自己
            val gw = LanPeers.gateway(this)
            link?.setPeerHint(gw)
            AppLog.i(TAG, "Peer mode: gateway hint = " + (gw ?: "none")
                    + ", local addresses " + LanPeers.localV4().joinToString("/") {
                it.hostAddress
            })
        }
        link?.start()
    }

    /**
     * 没有 Car+ 时提示切「手动连接」，一次连接只问一次。
     * @return true 表示这次真的弹了窗
     */
    private fun offerListenMode(): Boolean {
        val p = prefs ?: return false
        if (listenOfferShown || quitting || p.connMode() == Prefs.MODE_PEER) {
            return false
        }
        listenOfferShown = true
        val mode = currentMode()
        val missing = if (mode == Prefs.MODE_OPLUS) {
            "com.oplus.ocar"
        } else {
            CarPlusLauncher.vendorName(mode)
        }
        Ui.alert(
            this,
            "没有找到车联组件",
            "本机没有 " + missing + "，「" + Prefs.connModeName(mode) + "」模式不可用。\n\n"
                    + "如果要连接其他品牌的手机，或者让本机充当车机端，可以切到「手动连接」。",
            arrayOf("切换成手动连接", "不用"),
            arrayOf<Runnable?>(
                Runnable { applyConnMode(Prefs.MODE_PEER) },
                null
            ),
            0
        )
        return true
    }

    /** 「没有 Car+」的提示问过没有 —— 一次连接里只问一次。 */
    private var listenOfferShown = false

    /** 当前是不是「手动连接」模式（建链/重连/文案统一走这里）。 */
    private fun peerMode(): Boolean = prefs?.connMode() == Prefs.MODE_PEER

    /** 当前连接档位（读不到偏好时回默认 OPPO）。 */
    private fun currentMode(): Int = prefs?.connMode() ?: Prefs.MODE_OPLUS

    /** 这一档拉起厂商 App 后是否还要手动点一次连接；OPPO 拉起即建端口，其他档要提示去点。 */
    private fun needsManualTap(mode: Int = currentMode()): Boolean =
        mode == Prefs.MODE_XIAOMI || mode == Prefs.MODE_VIVO || mode == Prefs.MODE_HONOR

    /** 当前档位对应的厂商 App 装了没。手动档不需要厂商 App，恒为 true。 */
    private fun currentVendorInstalled(): Boolean {
        val mode = currentMode()
        if (mode == Prefs.MODE_PEER) {
            return true
        }
        return if (mode == Prefs.MODE_OPLUS) {
            CarPlusLauncher.hasCarPlus(this)
        } else {
            CarPlusLauncher.hasVendor(this, mode)
        }
    }

    /** 当前档位首页状态卡的「正在等」文案（四处共用，避免点连接时闪一下）。 */
    private fun waitTitle(): String = if (peerMode()) PEER_WAIT_TITLE else OPLUS_WAIT_TITLE

    /** 当前档位首页状态卡的「正在等」副标题。 */
    private fun waitDetail(): String = if (peerMode()) PEER_WAIT_DETAIL
        else "等待 " + CarPlusLauncher.vendorName(currentMode()) + " 把端口建起来…"

    /** 浏览器模式下画面压缩帧直传（本机不解码）；服务没起来时仍正常解码。 */
    private fun browserPass(): Boolean = prefs?.browserMode() == true && web != null

    /** Tesla 兼容是否真生效：开关开且 6.6.6.6 确实在本机网卡上。 */
    private fun teslaActive(): Boolean =
        (prefs?.teslaCompat() ?: false) && TeslaVpnService.running

    /** 是否明文直服：Tesla 兼容生效（无「继续前往」）或已关 HTTP 自动跳转；其余明文请求 307。 */
    private fun plainWanted(): Boolean =
        teslaActive() || prefs?.httpRedirect() == false

    /** 把 [plainWanted] 推到运行中的服务；plainServing 每条连接读入，下一跳生效，无需重建监听。 */
    private fun applyPlainServing() {
        val w = web ?: return
        val want = plainWanted()
        if (w.plainServing == want) {
            return
        }
        w.plainServing = want
        AppLog.i("WEB", "Plain HTTP is now " + (if (want) "served as-is" else "redirected to https"))
    }

    /** 按需建立 Tesla VPN：开关开、浏览器模式、车联已连上且有授权才建。 */
    private fun ensureTeslaVpnForSession() {
        val compatOn = prefs?.teslaCompat() ?: false
        val browser = prefs?.browserMode() ?: false
        val authorized = TeslaVpnService.requestPermission(this) == null
        if (!TeslaVpnGate.wanted(compatOn, browser, castingLive(), authorized, TeslaVpnService.running)) {
            return
        }
        TeslaVpnService.start(this, prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS)
        AppLog.i("WEB", "Tesla VPN started (address "
                + (prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS) + ")")
    }

    /** 断开投屏时关掉 Tesla 兼容以释放唯一 VPN 槽位；仅在真断开时调，自动重连不能关。 */
    private fun stopTeslaCompatOnDisconnect(reason: String) {
        val on = prefs?.teslaCompat() ?: false
        val running = TeslaVpnService.running
        if (!on && !running) {
            return
        }
        // 只停服务，保留开关（配置项，断连/退出不改）。
        AppLog.i("WEB", "Tesla VPN stopped (" + reason + "); switch preference kept=" + on)
        TeslaVpnService.stop(this)
        refreshTeslaRow()
        // 地址卡上那一条要变回局域网地址
        browserAddrKey = ""
        refreshBrowserAddresses()
    }

    /** 打开 / 关闭 Tesla 兼容（含 VPN 授权那一跳）。 */
    private fun applyTeslaCompat() {
        val on = prefs?.teslaCompat() ?: false
        if (!on) {
            TeslaVpnService.stop(this)
            refreshTeslaRow()
            return
        }
        val perm = TeslaVpnService.requestPermission(this)
        if (perm != null) {
            // 首次使用要在系统对话框里点「确定」，结果在 onActivityResult 里
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(perm, REQ_TESLA_VPN)
            } catch (t: Throwable) {
                AppLog.w("WEB", "Cannot ask for VPN permission: " + t.javaClass.simpleName)
                prefs?.setTeslaCompat(false)
                teslaRowSwitch?.setChecked(false, false)
            }
            return
        }
        ensureTeslaVpnForSession()
        refreshTeslaRow()
    }

    /** 改 Tesla 访问地址：校验 → 落盘 → 重建 tun（地址变了只能重建）。 */
    private fun askTeslaAddress() {
        val cur = prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS
        askText("访问地址", cur, "例如 6.6.6.6") { v ->
            val ip = v.trim()
            if (!validTetherAddress(ip)) {
                notifyUser("地址要用 IPv4（例如 192.168.229.1），且不能是 192.168.229.229")
                false
            } else {
                prefs?.setTeslaAddress(ip)
                if (prefs?.teslaCompat() == true && TeslaVpnService.running) {
                    // 只发一次 start：stop 后紧跟 start 会被系统合并，新地址落空；换地址由 TeslaVpnService.apply 先拆再建。
                    TeslaVpnService.start(this, ip)
                }
                teslaWasRunning = false
                teslaAddrRow?.value?.text = ip
                refreshTeslaRow()
                browserAddrKey = ""
                refreshBrowserAddresses()
                true
            }
        }
    }

    /** 地址校验：只收 IPv4 单播，且不能等于占位 tun 地址 192.168.229.229。 */
    private fun validTetherAddress(v: String): Boolean {
        if (v.isEmpty() || v == "0.0.0.0" || v == "255.255.255.255") {
            return false
        }
        if (v == "192.168.229.229") {
            return false
        }
        val parts = v.split('.')
        if (parts.size != 4) {
            return false
        }
        for (p in parts) {
            val n = p.toIntOrNull() ?: return false
            if (n < 1 || n > 254) {
                return false
            }
        }
        // 回环、组播、链路本地都不该出现在车机的地址栏里
        val first = parts[0].toIntOrNull() ?: return false
        return first != 127 && first < 224
    }

    /** 改浏览器端口：https 决定改哪一个；两口不能相同，也不能占用 CarLife 七端口。 */
    private fun askBrowserPort(https: Boolean) {
        val cur = if (https) {
            prefs?.browserPort() ?: WebBridge.DEFAULT_PORT
        } else {
            prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT
        }
        val other = if (https) {
            prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT
        } else {
            prefs?.browserPort() ?: WebBridge.DEFAULT_PORT
        }
        askText(if (https) "HTTPS 端口" else "HTTP 端口", "" + cur, "1024 ~ 65535") { v ->
            val n = v.trim().toIntOrNull()
            val reserved = intArrayOf(7240, 8240, 9240, 9241, 9242, 9340, 9440)
            if (n == null || n < 1024 || n > 65535 || reserved.contains(n)) {
                notifyUser("端口要在 1024 ~ 65535 之间，且不能占用车联自己的端口")
                false
            } else if (n == other) {
                notifyUser("两个端口不能相同（另一个已经是 " + other + "）")
                false
            } else {
                if (https) {
                    prefs?.setBrowserPort(n)
                    browserPortRow?.value?.text = "" + n
                } else {
                    prefs?.setBrowserHttpPort(n)
                    browserHttpPortRow?.value?.text = "" + n
                }
                restartBrowserServer()
                true
            }
        }
    }

    /** 换端口后必须重建监听：WebBridge 的端口是构造参数。 */
    private fun restartBrowserServer() {
        val wasOn = prefs?.browserMode() == true
        stopBrowser()
        if (wasOn) {
            startBrowser()
        }
        browserAddrKey = ""
        refreshBrowserAddresses()
        notifyUser("端口已改成 HTTPS " + (prefs?.browserPort() ?: WebBridge.DEFAULT_PORT)
                + " / HTTP " + (prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT)
                + "，请用新地址重新打开页面")
    }

    /** 自绘文本输入弹层（28dp 圆角卡片、Coui 配色），自行处理遮罩/键盘/关闭时机。 */
    private fun askText(title: String, value: String, hint: String, onOk: (String) -> Unit) {
        // 挂到 android.R.id.content，不挂 castLayer：动画会整块替换画面层并移除弹层。
        val layer = findViewById<ViewGroup>(android.R.id.content) ?: return
        if (askScrim != null) {
            return
        }
        val margin = Ui.dp(this, 32f)
        val pad = Ui.dp(this, 22f)

        // 遮罩：点空白处关闭（和系统对话框一致）
        val scrim = FrameLayout(this)
        // 40% 黑：这一层只是为了把注意力移到卡片上，压太狠会让人以为页面切走了
        scrim.setBackgroundColor(0x66000000.toInt())
        scrim.isClickable = true
        scrim.setOnClickListener { dismissAsk() }

        val card = Ui.card(this)
        // 卡片自己吃掉点击，否则点到卡片空白处会被遮罩当成「点在外面」
        card.isClickable = true

        val tv = TextView(this)
        tv.setTextColor(Ui.TEXT)
        tv.textSize = 17f
        tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
        tv.text = title
        tv.setPadding(pad, Ui.dp(this, 20f), pad, Ui.dp(this, 4f))
        card.addView(tv)

        val input = android.widget.EditText(this)
        input.setText(value)
        input.hint = hint
        input.setSingleLine(true)
        input.setTextColor(Ui.TEXT)
        input.setHintTextColor(Ui.DIM)
        input.textSize = 16f
        input.background = null
        input.setPadding(pad, Ui.dp(this, 10f), pad, Ui.dp(this, 10f))
        input.setSelection(input.text.length)
        card.addView(input)

        Ui.divider(card, this)

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = android.view.Gravity.END
        bar.setPadding(Ui.dp(this, 8f), Ui.dp(this, 6f), Ui.dp(this, 8f), Ui.dp(this, 6f))
        bar.addView(Ui.textButton(this, "取消", Ui.DIM) { dismissAsk() })
        bar.addView(Ui.textButton(this, "确定", Ui.PRIMARY) {
            val v = input.text.toString().trim()
            dismissAsk()
            onOk(v)
        })
        card.addView(bar)

        // 卡片贴底（离键盘一条 24dp 的缝），键盘一弹就整体上移 —— 这是
        // 「跟着输入法走」最省事也最准的做法：不用量键盘高度，只吃 ime inset。
        val lp = FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        lp.leftMargin = margin
        lp.rightMargin = margin
        lp.gravity = android.view.Gravity.BOTTOM
        lp.bottomMargin = Ui.dp(this, 24f)
        scrim.addView(card, lp)
        layer.addView(scrim, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        // 调试栏、提示胶囊都可能后加进来，弹层要压在最上面
        scrim.bringToFront()
        askScrim = scrim

        // 入场用 alpha 淡入，translationY 留给 ime 位移。
        card.alpha = 0f
        card.scaleX = 0.97f
        card.scaleY = 0.97f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start()
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(140).start()

        // 跟随输入法：ime 一出现就把整张卡片抬起来（导航栏的 inset 直接留成底部留白）
        scrim.setOnApplyWindowInsetsListener { _, insets ->
            val bar = insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
            if (scrim.paddingBottom != bar) {
                scrim.setPadding(0, 0, 0, bar)
            }
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            // 键盘收起时回到 0 —— 动画保持一致，别「弹起是滑的、落下是跳的」
            if (card.translationY != -ime.toFloat()) {
                card.animate().translationY(-ime.toFloat()).setDuration(180).start()
            }
            insets
        }
        scrim.requestApplyInsets()

        // 弹键盘要等挂载并让出一帧，再等 120ms 确认焦点，避免被系统先弹后收。
        input.requestFocus()
        input.post {
            if (askScrim !== scrim) {
                return@post
            }
            if (hasWindowFocus()) {
                showIme(input)
            } else {
                // 窗口焦点还没回来（刚切页）——记住它，等回调再弹
                pendingImeInput = input
            }
        }
    }

    /** 真去弹键盘。调用前已经确认过窗口有焦点，所以不会「弹了又收」。 */
    private fun showIme(input: android.widget.EditText) {
        pendingImeInput = null
        if (!input.isFocused) {
            input.requestFocus()
        }
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        } catch (t: Throwable) {
            // 没有输入法（车机/电视盒子）时不该让这一次点击失败
            val ignored = t
        }
    }

    private fun dismissAsk() {
        val scrim = askScrim ?: return
        askScrim = null
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(scrim.windowToken, 0)
        } catch (t: Throwable) {
            val ignored = t
        }
        (scrim.parent as? ViewGroup)?.removeView(scrim)
    }

    /** 跳系统个人热点页：先 resolve 非公开的 WIFI_TETHER_SETTINGS，取不到再退公开无线设置页。 */
    private fun openHotspotSettings() {
        val hotspot = Intent("com.android.settings.WIFI_TETHER_SETTINGS")
        val hasPage = try {
            packageManager.resolveActivity(hotspot, 0) != null
        } catch (t: Throwable) {
            val ignored = t
            false
        }
        if (hasPage) {
            try {
                startActivity(hotspot)
                return
            } catch (t: Throwable) {
                // 声明了却打不开（个别 ROM 的 pendingIntent 限制），继续退回公开页
                val ignored = t
            }
        }
        val fallback = Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)
        try {
            startActivity(fallback)
        } catch (t: Throwable) {
            val ignored = t
            notifyUser("无法打开本机热点设置，请前往「设置 → 连接与共享 → 个人热点」手动开启")
        }
    }

    /** 刷新 Tesla 那一行的说明文字（每秒跟着 tick 走）。 */
    private fun refreshTeslaRow() {
        val on = prefs?.teslaCompat() ?: false
        val running = TeslaVpnService.running
        // 开关与真实状态对齐（授权被撤时系统会让 running 变 false）
        teslaRowSwitch?.let { if (it.isChecked() != on) it.setChecked(on, false) }
        applyPlainServing()
        // 这一行跟着 Tesla 状态变：Tesla 生效时强制关掉、点不动
        httpRedirectRow?.let { row ->
            val forced = on && running
            val show = (prefs?.httpRedirect() ?: false) && !forced
            row.toggle?.let { if (it.isChecked() != show) it.setChecked(show, false) }
            row.view?.alpha = if (forced) 0.45f else 1f
            val want = if (forced) {
                "Tesla 兼容只跑明文，此项已自动关闭"
            } else if (show) {
                "HTTPS 更流畅，首次需点「高级 → 继续前往」"
            } else {
                "明文直连，无需额外配置"
            }
            val sub = row.sub
            if (sub != null && sub.text.toString() != want) {
                sub.text = want
            }
        }
        if (running != teslaWasRunning) {
            teslaWasRunning = running
            // 地址刚生效 / 刚失效：地址卡上的那一条要跟着换（热点那行改写成 6.6.6.6）
            browserAddrKey = ""
            refreshBrowserAddresses()
        }
        val port = prefs?.browserPort() ?: WebBridge.DEFAULT_PORT
        val plainPort = prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT
        val addr = prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS
        // 先刷两行的值再取说明控件（控件可能已随页面重建消失）。
        teslaAddrRow?.value?.text = addr
        browserPortRow?.value?.text = "" + port
        browserHttpPortRow?.value?.text = "" + plainPort
        val t = teslaSubText ?: return
        // Tesla 只认明文，地址一定是 http + 明文口。
        val url = "http://" + addr + ":" + plainPort
        val text = when {
            !on -> "特斯拉、极氪等车机屏蔽私有网络，可尝试打开该模式。"
            running -> "① 打开手机热点，让车机连上这个热点\n" +
                "② 车机浏览器打开 " + url
            else -> "正在配置 " + addr + "…\n" +
                "若未生效，请点击下方的「授权或重试」（部分系统会收回 VPN 授权）"
        }
        if (t.text.toString() != text) {
            t.text = text
        }
        // 「授权或重试」只在开关开了但没跑起来时出现：授权被撤 / 配置失败都有地方点。
        // 真的生效了（running）或开关关着时藏起来，别占一行。
        teslaRetryWrap?.visibility = if (on && !running) View.VISIBLE else View.GONE
    }

    /** 刷新浏览器主页「后台运行权限」那一行的状态字。 */
    private fun refreshBackgroundRow() {
        val row = backgroundRunRow ?: return
        val ok = isIgnoringBattery()
        row.value?.text = if (ok) "已允许" else "未开启 · 点击设置"
    }

    /** 让拼帧器丢半帧等下一关键帧；浏览器模式不做（本机无解码器，页面自行起播）。 */
    private fun resyncFraming() {
        if (browserPass()) {
            return
        }
        avc?.requestResync()
    }

    /** 上一次推给页面的视频参数集尺寸（变了才重推）。 */
    private var videoCfgW = 0
    private var videoCfgH = 0

    /** 一帧（按时戳/切片头拼好的）到了：先读 SPS 定尺寸，再交给解码器。 */
    private fun onAccessUnit(au: ByteArray, ts: Long, chunks: Int) {
        if (au.size < 5) {
            return
        }
        try {
            // IDR 间隔是我们「切引擎/回前台后多久能出画」的唯一决定因素：
            // 解码器只认关键帧起步，P 帧再多也解不出东西。这一行把它变成可读的数字。
            if (AvcStream.startsWithIdr(au)) {
                val now = System.currentTimeMillis()
                val gap = if (lastIdrAt == 0L) 0 else now - lastIdrAt
                lastIdrAt = now
                idrSeen++
                if (idrSeen <= 5 || gap >= 3000) {
                    AppLog.i(TAG, "IDR #" + idrSeen
                            + (if (gap > 0) " ($gap" + "ms since the previous one)"
                    else " (first key frame)"))
                }
            }
            val wh = H264Sps.findInAnnexB(au)
            if (wh != null && (wh[0] != videoW || wh[1] != videoH)) {
                videoW = wh[0]
                videoH = wh[1]
                videoKnown = true
                prefs?.setLastCast(wh[0], wh[1])
                AppLog.i(TAG, "SPS reports " + wh[0] + "x" + wh[1]
                        + " (touch coordinates are mapped onto it)")
                // SPS 是最可靠的「对端实际编了多大」：与我们请求的不一样，说明 Car+ 那边
                // 有自己的分辨率档位（手动档位），记下来下轮跟随，别再跟它对着来。
                link?.notePeerSize(wh[0], wh[1])
                decoder?.setVideoSize(wh[0], wh[1])
                m3?.setVideoFormat(wh[0], wh[1], avc?.sps(), avc?.pps(), negFps())
                // 新 SPS 到达当场认定改分辨率成功并清窗口：decoder 上报 crop 尺寸不再触发判重，必须在这里清。
                if (sizePendingUntil > 0) {
                    AppLog.i(TAG, "Encoder size switch took: " + wh[0] + "x" + wh[1]
                            + " (new SPS, no reconnect)")
                    sizePendingUntil = 0
                    peerIgnoresResend = false
                }
                // 图片链路的 ImageReader 是固定尺寸的：对端换了分辨率就得重建，
                // 否则新画面会被裁掉一块（页面那边看到的就是「右下角少了」）
                if (imagePump != null) {
                    stopImagePump()
                    ensureImagePump()
                }
                ui.post {
                    applyLayerSize(force = true)
                    applyOrientation()       // 「自动」方向靠它决定横/竖
                    updateHomeRes()
                }
            }
            if (browserPass()) {
                // 参数集每张关键帧都补发一次：页面晚连或 MSE 重试才不会拿不到参数集；页面侧幂等。
                val sps = avc?.sps()
                val pps = avc?.pps()
                val key = AvcStream.startsWithIdr(au)
                if (key && wh != null && sps != null && pps != null) {
                    if (wh[0] != videoCfgW || wh[1] != videoCfgH) {
                        videoCfgW = wh[0]
                        videoCfgH = wh[1]
                        AppLog.i("WEB", "Video config -> " + wh[0] + "x" + wh[1]
                                + " (sps " + sps.size + "B, pps " + pps.size + "B, profile "
                                + ((sps.getOrNull(1)?.toInt() ?: 0) and 0xff) + ")")
                    }
                    // 单独兜一层：参数集出错不能吞掉这一张关键帧。
                    try {
                        web?.pushVideoConfig(wh[0], wh[1], sps, pps)
                    } catch (t: Throwable) {
                        AppLog.e(TAG, "Pushing the video config failed", t)
                    }
                }
                web?.pushVideo(au, key)
                // 明文页面要 JPEG 兜底时，这一份才喂给本机解码器（图片泵的输出面）。
                // WebRTC 那条路是压缩帧直传，手机这边连解码都不做，无需喂帧。
                if (decodeForImages && imagePump?.isRunning() == true) {
                    try {
                        decoder?.setCodecConfig(sps, pps)
                        decoder?.feed(au)
                    } catch (t: Throwable) {
                        AppLog.e(TAG, "Feeding the local decoder failed", t)
                    }
                }
                return
            }
            if (useM3) {
                m3?.feed(au)
            } else {
                decoder?.setCodecConfig(avc?.sps(), avc?.pps())
                decoder?.feed(au)
            }
        } catch (e: Throwable) {
            // 这里跑在 VIDEO 通道的读线程上：不 catch 就是整个进程闪退
            AppLog.e(TAG, "Failed to process one access unit (" + au.size + "B)", e)
        }
    }

    // ------------------------------------------------------------ 解码引擎切换

    private fun engineName(): String = if (useM3) "media3/ExoPlayer" else "本地 MediaCodec"

    /** 把当前引擎挂到 Surface：media3 须先 start 建 source 再 setVideoFormat，顺序反了帧全被挡在 staging。 */
    private fun startDecoder(h: SurfaceHolder) {
        startDecoder(h, true)
    }

    /**
     * 允许重放缓存的关键帧。
     * @param allowReplay 仅当缓存确认是干净关键帧时为 true；重放过仍不出画的字节不可再用。
     */
    private fun startDecoder(h: SurfaceHolder, allowReplay: Boolean) {
        val a = avc
        if (browserPass()) {
            val pump = imagePump
            if (pump == null || !pump.isRunning()) {
                // 浏览器模式默认本机不解码：压缩帧直传，页面用 WebCodecs 解；只有明文页面才转 JPEG。
                AppLog.i("WEB", "Browser mode: forwarding compressed frames, no local decode")
                decodeForImages = false
                return
            }
            // 明文链路：解到 ImagePump 的 ImageReader 面上，那边压成 JPEG 发出去。
            decoder?.setCodecConfig(a?.sps(), a?.pps())
            // 解到图片链路上时，卡死看门狗会把「压图顶住」误判成「解码器坏了」
            decoder?.stallWatch = false
            decodeForImages = true
            AppLog.i("IMG", "Decoder output -> image pump")
            decoder?.start(pump.surface())
            return
        }
        if (useM3) {
            surfaceView?.let { m3?.start(it) }
            if (videoKnown) {
                m3?.setVideoFormat(videoW, videoH, a?.sps(), a?.pps(), negFps())
            }
        } else {
            decoder?.setCodecConfig(a?.sps(), a?.pps())
            // 本地解码必须有卡死看门狗，使用 RTC 纹理时也不能关闭
            decoder?.stallWatch = true
            decoder?.start(h.surface)
        }
        // 只重放以 IDR 开头且带 SPS/PPS 的干净 AU；否则等下一个 IDR。缓存帧若不带参数集，解码器不吐帧。
        val idr = if (allowReplay) a?.keyWithParams() else null
        if (idr != null && AvcStream.startsWithIdr(idr)) {
            AppLog.i(TAG, "Replaying the cached key frame (" + idr.size + "B, "
                    + AvcStream.nalTypes(idr) + ") to wake up the new decoder")
            if (useM3) m3?.feed(idr) else decoder?.feed(idr)
            return
        }
        if (a != null) {
            a.awaitKeyframe()
        }
        AppLog.i(TAG, (if (idr == null) "No cached key frame available"
        else "Cached key frame is unusable (does not start with an IDR)")
                + ": waiting for a fresh IDR from the peer, all P-frames are dropped")
    }

    private fun stopDecoders() {
        m3?.stop()
        decoder?.stop()
    }

    /** 换全新 SurfaceView：硬解挂在作废的 BufferQueue 上会静默不吐帧，重新 start 拿到的还是同一块队列。 */
    private fun rebuildSurface(why: String) {
        val old = surfaceView
        val cb = surfaceCallback
        if (rebuilding || quitting || old == null || cb == null) {
            return
        }
        // 首页/设置页的投屏层是 GONE，Surface 本来就不存在 —— 在那里「重建 Surface」没有意义，
        // 只会把状态搅乱，等真正进投屏时 surfaceCreated 会自己把解码器起来。
        if (page != PAGE_CAST) {
            return
        }
        val parent = castLayer as? ViewGroup ?: return
        rebuilding = true
        AppLog.w(TAG, "Rebuilding SurfaceView: $why")
        stopDecoders()
        avc?.let {
            resyncFraming()
            // 换 Surface 是最后一级自救：连旧关键帧也一起扔掉，别让它在下一轮重建时
            // 又把新解码器带进同一个坑。
            it.clearIdr()
            it.awaitKeyframe()
        }

        var lp = old.layoutParams
        if (lp == null) {
            lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER
            )
        }
        val fresh = SurfaceView(this)
        fresh.holder.addCallback(cb)
        fresh.layoutParams = lp

        // 按真实父容器换：先摘旧的（它可能挂在投屏层上，而不是 root），再挂新的。
        // 新 View 放在 index 0，正好是它原来的层级 —— 黑幕与 HUD 都压在它上面。
        val vp = old.parent
        if (vp is ViewGroup) {
            vp.removeView(old)
        } else if (vp != null) {
            AppLog.w(TAG, "SurfaceView has an unexpected parent: " + vp.javaClass.name)
        }
        surfaceView = fresh
        parent.addView(fresh, 0, lp)
        surfaceReady = false
        hint("画面已停止更新，已更换新的 Surface 重新渲染（$why）")
        ui.postDelayed({
            rebuilding = false
            ensureSince = 0
            ensureRebuilds = 0
        }, 3000)
    }

    /** 上次崩溃报告里是否有 media3/ExoPlayer 痕迹：其 HandlerThread 异常接不住，但 [Crash] 已落盘。 */
    private fun media3TookUsDown(report: String?): Boolean {
        if (report.isNullOrEmpty()) {
            return false
        }
        val signs = arrayOf(
            "androidx.media3", "androidx.collection", "ExoPlayer",
            "MediaCodecVideoRenderer", "MediaCodecRenderer"
        )
        for (s in signs) {
            if (report.contains(s)) {
                return true
            }
        }
        return false
    }

    /** 在 media3 与手写 MediaCodec 之间切一次（Surface 立即重建，不需要重连）。 */
    private fun switchEngine() {
        if (!useM3 && !M3Deps.ok()) {
            // 想切到 M3 但依赖不全：直接拒绝，避免点按钮后闪退
            hint("media3 依赖不完整，将使用本地解码：" + M3Deps.missing())
            return
        }
        useM3 = !useM3
        AppLog.i(TAG, "Decoder engine -> " + engineName()
                + " (recreating the decoder and requesting a resync)")
        // 这里切了就等于改了设置：下次打开还按这个来（自动退回本地不走这里，见 fallbackToLocal）
        prefs?.let { p ->
            p.setDecoder(if (useM3) Prefs.DECODER_M3 else Prefs.DECODER_LOCAL)
            home?.refresh(p)
            settings?.refresh(p)
        }
        stopDecoders()
        // 关键一步：拼帧器可能正卡在「一帧只收到一半」，换引擎不对齐就是把下半帧
        // 接到新引擎的第一帧上 —— 之后帧边界全错，画面永远黑。
        // 走 requestResync（不直接改状态）：喂帧在 VIDEO 读线程上，跨线程改状态会打架。
        avc?.let {
            resyncFraming()
            // 换引擎这条路本来就不稳（硬解一建起来就可能哑），再叠上「重放一段可疑的
            // 旧关键帧」就是必黑。这里干脆把旧帧扔掉、只放行新的 IDR —— 多等 1~2 秒，
            // 换的是「一定能出画」。
            it.clearIdr()
            it.awaitKeyframe()
        }
        val sv = surfaceView
        val h = sv?.holder
        if (surfaceReady && h != null && h.surface.isValid) {
            startDecoder(h, false)
            watchFirstFrame("engine switch")
        }
        hint("解码引擎：" + engineName() + "（等待对端新的关键帧，约 1~2 秒）")
    }

    /** media3 出问题原地换回本地 MediaCodec：会话与帧继续，不重连；切完重挂 Surface。 */
    private fun fallbackToLocal(why: String) {
        if (!useM3) {
            return
        }
        useM3 = false
        AppLog.w(TAG, "media3 failed, falling back to the local decoder: $why"
                + " (" + M3Deps.missing() + ")")
        stopDecoders()
        // 同上：换引擎必须请求重新对齐，否则半帧会接在新引擎的第一帧上。
        // 这里连旧关键帧一起扔掉 —— media3 就是喂了它之后一帧都不出的。
        avc?.let {
            resyncFraming()
            it.clearIdr()
            it.awaitKeyframe()
        }
        engBtn?.text = "解码:本地"
        val h = surfaceView?.holder
        if (surfaceReady && h != null && h.surface.isValid) {
            startDecoder(h, false)
        }
        hint("media3 不可用，已回退至本地解码（等待新的关键帧）")
    }

    /** 解码器重启后盯首帧：1.5 秒还没出画就把「在等关键帧」说出来，避免误以为故障。 */
    private fun watchFirstFrame(why: String) {
        watchFirstFrame(why, 0)
    }

    /** @param deferred 因流未开始而推迟的轮数，判据见 [WatchGate]。 */
    private fun watchFirstFrame(why: String, deferred: Int) {
        // 浏览器模式本机不解码，renderedTotal() 恒为 0；看门狗整条链不跑。
        if (prefs?.browserMode() == true) {
            return
        }
        // 每一轮「等首帧」都有自己的编号：新会话开始时旧的那条链必须立刻作废。
        // 不然旧链会一路数到上限，在新会话刚开始几百毫秒时打出一句「30 秒没出画面」——
        // 那句话在日志里看起来就像解码器出事了，实际只是上一轮的计时还没走完。
        val token = if (deferred == 0) ++watchToken else watchToken
        val before = renderedTotal()
        if (deferred == 0) {
            watchFrom = System.currentTimeMillis()
        }
        val waitedFrom = System.currentTimeMillis()
        ui.postDelayed({
            if (quitting || token != watchToken) {
                return@postDelayed
            }
            val now = renderedTotal()
            val waited = System.currentTimeMillis() - waitedFrom
            val sinceIdr = if (lastIdrAt == 0L) -1L else System.currentTimeMillis() - lastIdrAt
            val a = avc
            val waitingKey = a != null && a.awaitingKey()
            // 流还没开始时黑屏不成立；判据收进 [WatchGate]（对端没送帧就不动它）。
            val v = WatchGate.decide(now - before, chunkSeen, lastIdrAt, deferred)
            if (v == WatchGate.Verdict.RENDERED) {
                resumeLevel = 0           // 有画面了，自救阶梯归零
                watchFrom = 0
                return@postDelayed
            }
            if (v == WatchGate.Verdict.WAIT_MORE || v == WatchGate.Verdict.GIVE_UP) {
                if (v == WatchGate.Verdict.GIVE_UP) {
                    AppLog.w(TAG, "No frame after " + (WatchGate.DEFER_MAX * 1500 / 1000) + "s ("
                            + why + "), " + WatchGate.why(chunkSeen, lastIdrAt)
                            + ": not a decoder problem, stop black-screen recovery")
                    return@postDelayed
                }
                if (deferred == 0) {
                    AppLog.i(TAG, "No frame " + waited + "ms after " + why + ", but "
                            + WatchGate.why(chunkSeen, lastIdrAt)
                            + ": stream not live yet, re-check every 1.5s")
                }
                resumeLevel = 0          // 上一轮的阶梯计数对「还没开始的流」没有意义
                hint(if (chunkSeen == 0L) "等待 CarLife 开始推流…" else "等待首个关键帧（IDR）…")
                watchFirstFrame(why, deferred + 1)
                return@postDelayed
            }
            // media3 的宽容期：ExoPlayer 要建解码器、排渲染器，再等一个 IDR，
            // 6 秒内不动它 —— 闪退就是「1.5 秒就宣判、3 秒就换 Surface」撞出来的。
            val total = if (watchFrom == 0L) waited else System.currentTimeMillis() - watchFrom
            if (useM3 && total < M3_GRACE_MS) {
                hint("media3 正在启动播放，请稍候…")
                watchFirstFrame(why, deferred)
                return@postDelayed
            }
            AppLog.w(TAG, "Still no frame " + waited + "ms after " + why + ": IDR=" + idrSeen
                    + (if (sinceIdr >= 0) ", last " + sinceIdr + "ms ago" else ", none received yet")
                    + (if (waitingKey) ", gate closed (waiting for a key frame)" else "")
                    + (if (sinceIdr >= 0) " -> decoder needs an IDR, wait for the next one"
            else " -> video stream never reached a key frame, check the VIDEO channel"))
            hint(if (waitingKey)
                "等关键帧（IDR）… 距上一个 " + (max(0L, sinceIdr) / 1000) + "s"
            else "黑屏：尚未收到关键帧（IDR），请查看日志中的 VIDEO 通道")
            // 这一步一旦缺着：黑屏时只是反复重建解码器，而每次重建都重放同一段
            // 可疑的旧关键帧 —— 于是「换 5 次解码器 + 换 1 次 media3 + 换 1 次 SurfaceView」
            // 全都救不回来。现在按阶梯来，每一级都换掉一个变量。
            when (resumeLevel) {
                0 -> {
                    resumeLevel = 1
                    retryWithFreshKey(why)
                }

                1 -> {
                    resumeLevel = 2
                    if (useM3) {
                        // media3 这条路不换 Surface（它自己会挂新面），直接降回本地解码 ——
                        // 换 Surface 在 media3 上是纯粹的折腾，还会顺带把调用栈弄崩。
                        fallbackToLocal("media3 rendered nothing for " + (M3_GRACE_MS / 1000) + "s")
                    } else {
                        rebuildSurface(why)
                    }
                }

                2 -> {
                    // 本地解码这条路在真机上已经证明「换什么都是黑」（换 5 个解码器实例、
                    // 换 1 块 SurfaceView 全灭）。media3 反而稳（切后台回来能恢复），
                    // 所以最后一级不再折腾 Surface，直接换引擎 —— 能出画面比引擎重要。
                    resumeLevel = 3
                    fallbackToM3(why)
                }
            }
        }, 1500)
    }

    /** 自救第一级：清掉缓存旧关键帧，放行新 IDR（自带参数集与参考，是唯一可靠的起点）。 */
    private fun retryWithFreshKey(why: String) {
        avc?.let {
            it.clearIdr()
            resyncFraming()
            it.awaitKeyframe()
        }
        AppLog.w(TAG, "Recovery 1/2: dropping the cached key frame, resyncing, "
                + "waiting for a fresh IDR ($why)")
        stopDecoders()
        val h = surfaceView?.holder
        if (surfaceReady && h != null && h.surface.isValid) {
            startDecoder(h, false)
            watchFirstFrame("after recovery")
        }
        hint("黑屏恢复：等待对端新的关键帧…")
    }

    /** 自救第三级：本地解码救不回来时换 media3。 */
    private fun fallbackToM3(why: String) {
        if (useM3 || !M3Deps.ok()) {
            return
        }
        if (prefs?.browserMode() == true) {
            // 浏览器模式不许自动切 media3：输出面在 ExoPlayer 手里，WebRTC 拿不到帧。
            AppLog.w(TAG, "Not switching to media3 in browser mode (it would kill WebRTC): $why")
            return
        }
        // 兜底的第二道门禁：没收到过任何 IDR 的时候，换引擎不可能有画面 ——
        // 那说明对端还没点火，跟本地解码器一点关系都没有。
        if (chunkSeen == 0L || lastIdrAt == 0L) {
            AppLog.w(TAG, "Local decoder produced no frame, but the VIDEO channel "
                    + (if (chunkSeen == 0L) "sent no bytes" else "never sent an IDR")
                    + ": not a decoder problem, keeping the local engine ($why)")
            return
        }
        AppLog.w(TAG, "Local decoder keeps producing no frame, handing over to media3: $why")
        stopDecoders()
        useM3 = true
        engBtn?.text = "解码:M3"
        resyncFraming()
        val h = surfaceView?.holder
        if (surfaceReady && h != null && h.surface.isValid) {
            startDecoder(h, true)
            watchFirstFrame("after switching to media3")
        }
        hint("本地解码不可用，已切换至 media3（$why）")
    }

    /** 两个引擎的「已上屏帧数」之和（切换引擎时计数不会互相抵消）。 */
    private fun renderedTotal(): Long {
        val n = decoder?.rendered() ?: 0
        return n + (m3?.rendered() ?: 0)
    }

    // ------------------------------------------------------------ 监听回调（网络线程）

    override fun onFrame(frame: CarlifeFrame) {
        if (frame.channel == CarlifeChannel.MEDIA) {
            onMedia(frame)
            return
        }
        if (frame.channel == CarlifeChannel.TTS) {
            // 导航播报/提示音走 TTS 通道（9241），和 MEDIA 的 PCM 是两回事。
            onTts(frame)
            return
        }
        if (frame.channel == CarlifeChannel.VR) {
            // VR 通道（语音识别）是另一套东西，还没解，只把首帧记下来。
            if (!saidTts && frame.body.isNotEmpty()) {
                saidTts = true
                AppLog.i(TAG, "★ First " + frame.channel + " frame: id=0x"
                        + Integer.toHexString(frame.messageId) + " " + frame.body.size + "B "
                        + CarlifePlusLink.hex(frame.body, 0, 64)
                        + " (channel not decoded yet, logging only)")
            }
            return
        }
        if (frame.channel != CarlifeChannel.VIDEO) {
            return
        }
        if (frame.messageId != CarlifeChannel.MSG_VIDEO_CHUNK) {
            return
        }
        chunkSeen++
        if (!saidFirstChunk) {
            saidFirstChunk = true
            AppLog.i(TAG, "First video chunk " + frame.body.size + "B | ts=" + frame.timestamp
                    + " | head=" + CarlifePlusLink.hex(frame.body, 0, 16))
            ui.post { hint("已开始接收视频数据块，等待首个 IDR…") }
        }
        val a = avc ?: return
        try {
            a.feed(frame.body, frame.timestamp)
        } catch (e: Throwable) {
            // 同样跑在读线程上：拼帧出任何意外都不许把进程带走
            AppLog.e(TAG, "Frame reassembly failed", e)
        }
    }

    override fun onState(text: String, connected: Int, total: Int) {
        val wasLive = castingLive()
        ui.post {
            hint("$text　（$connected/$total）")
            updateHomeState(text, connected, total)
            // 状态栏常驻通知跟着刷新：标题就是连接状态，
            // 在桌面上拉状态栏即可看到当前连接进度
            val all = total > 0 && connected >= total
            // 通知只报阶段，不报 n/t 进度与分辨率：刷新通道与界面不同步，数字对不上反像故障。
            val title = when {
                !linkWanted -> "已断开"
                connected == 0 -> waitTitle()
                !all -> "正在连接…"
                else -> "投屏中"
            }
            pushKeepAlive(title, "点通知回到应用", busy = reconnecting)
            // 会话从「没连上」变成「连上」（或反过来）时，返回手势的归宿会变 ——
            // 活着要转接画中画，没活着走系统回调回桌面。dispatcher 上的目标得跟着换，
            // 否则连上之后按返回还是直愣愣回桌面，画中画永远等不到。
            if (castingLive() != wasLive) {
                syncBackCallback()
            }
            // 所有通道一齐就进投屏：Surface 建好才会放行 0x18009，编码器才会点火。
            // 如果一直停在首页，视频流永远不会开始 —— 这是一个死结，必须在这里解开。
            if (total > 0 && connected >= total) {
                // 车联已连上，这时才检查要不要开 Tesla VPN（此时 onState 已在 UI 线程）。
                ensureTeslaVpnForSession()
                enterCast("channels connected")
            }
        }
    }

    /** 一轮会话结束由建链线程回调，这里把清理搬到主线程；不清会让新一轮续在旧时间轴上、画面停住。 */
    override fun onRoundEnd(round: Int, why: String) {
        val wasLive = castingLive()
        ui.post {
            if (quitting) {
                return@post
            }
            AppLog.i(TAG, "Round $round ended ($why"
                    + "): resetting decoders, waiting for the next round")
            // 对端收掉会话算一次新协商机会，补充自动重握名额。
            if (autoRelearnLeft < 1) {
                autoRelearnLeft = 1
            }
            resetStream()
            if (!linkWanted) {
                // 已主动断开（这一轮只是对端把收尾做完）：VPN 一起还回去
                stopTeslaCompatOnDisconnect("session ended, not reconnecting")
            }
            hint("会话结束（$why）—— 正在自动重连，无需干预")
            pushKeepAlive("自动重连中", why, busy = true)
            // 和 onState 同一个理：会话死活变了，返回手势的归宿（画中画 vs 回桌面）
            // 也得跟着换。
            if (castingLive() != wasLive) {
                syncBackCallback()
            }
        }
    }

    /** 端口没起来时催 Car+（仅 OPPO/一加/真我档）：需在其界面点一次连接，7240 才监听；每 6 秒最多催一次。 */
    override fun onNeedCarPlus(round: Int, attempt: Int) {
        ui.post {
            if (quitting || !linkWanted || !resumed) {
                return@post
            }
            if (peerMode()) {
                // 手动连接：只报告，不动手。正常也走不到这里（链路在那一档不回调这条），
                // 留一道闸是怕以后有人在别处调 —— 把 Car+ 顶到前台在手动模式里就是错的。
                AppLog.i(TAG, "Round " + round + ": nothing answers on the CarLife ports (attempt "
                        + attempt + ") — manual mode does not launch Car+, it keeps scanning")
                return@post
            }
            if (autoReceiveSession) {
                // 蓝牙触发的后台等待：只轮询、不拉原厂界面、不弹 toast 抢屏。
                // 原厂侧把 WLAN 直连 + 蓝牙建好后端口自然出现，链路会自己接上。
                AppLog.i(TAG, "Round " + round + ": auto receive waiting for the native link")
                pushKeepAlive("等待车机连接", "请在原厂界面选 WLAN 直连并连上蓝牙", busy = true)
                return@post
            }
            val now = System.currentTimeMillis()
            if (now - lastCarPlusNudge < CAR_PLUS_NUDGE_MS) {
                return@post
            }
            val mode = currentMode()
            if (needsManualTap(mode)) {
                // 小米 / vivo：拉起后要手动点连接，反复顶 App 到前台没用。
                // 前几次用 toast 提醒「去点连接」；连到 25 次还不行（约 2 分钟）说明
                // 多半卡在互联设置里，给一次「去设置」入口，直接跳厂商互联设置页。
                val name = CarPlusLauncher.vendorName(mode)
                if (attempt >= 25) {
                    AppLog.w(TAG, "Round " + round + ": " + name + " still not listening after "
                            + attempt + " attempts — opening its connection settings")
                    if (!CarPlusLauncher.openVendorSettings(this, mode)) {
                        notifyUser("无法打开" + name + "设置，请前往系统设置手动开启互联/无线投屏")
                    }
                    // 跳一次设置就别再每 6 秒重复弹：把节流窗口拉长到 60 秒
                    lastCarPlusNudge = now + CAR_PLUS_SETTINGS_COOLDOWN_MS
                } else {
                    AppLog.i(TAG, "Round " + round + ": waiting for the user to tap CONNECT in "
                            + name + " (attempt " + attempt + ")")
                    toast("未连上，请在" + name + "中点击「连接 / 开始投屏」")
                }
                pushKeepAlive("等待连接", "请在" + name + "中点击一次「连接」", busy = true)
                return@post
            }
            AppLog.i(TAG, "Round " + round + ": nothing answers on the CarLife ports (attempt "
                    + attempt + ") — opening Car+ so its seven ports can come up")
            if (attempt >= 25) {
                // 二十几次都没人监听：多半是上一轮会话没被收干净，组件还挂在「已连接」。
                // 杀掉它再拉起，比继续干等有效（见 CarPlusLauncher.killBackground）。
                CarPlusLauncher.killBackground("nothing listens on the CarLife ports any more")
            }
            pushKeepAlive("等待连接", "请前往车联 App 界面点击「连接」", busy = true)
            goCarPlus()
        }
    }

    /** 上一次「催 Car+ 起来」的时间戳（节流用，见 [onNeedCarPlus]）。 */
    private var lastCarPlusNudge = 0L

    /** 链路报告 Car+ 自有分辨率档位时记进偏好，避免进程被杀后重弹点不动的确认框。w<=0 表示忘掉。只记录，不改「正在跟随」。 */
    override fun onPeerSize(w: Int, h: Int) {
        val ww = w
        val hh = h
        ui.post {
            prefs?.setPeerSize(ww, hh)
            AppLog.i(TAG, "Remembered the peer size " + ww + "x" + hh
                    + " for the menu (not following it, the size mode stays in charge)")
            updateHomeRes()
        }
    }

    override fun onPeerProfile(w: Int, h: Int) {
        val ww = w
        val hh = h
        ui.post {
            prefs?.setPeerProfile(ww, hh)
            AppLog.i(TAG, if (ww > 0 && hh > 0)
                "Saved the peer resolution profile " + ww + "x" + hh
                        + " (next start asks for it right away)"
            else "Stopped following the saved peer resolution profile "
                    + "(the size itself is kept so the menu can offer it back)")
            if (ww > 0 && hh > 0 && autoRelearnLeft > 0 && linkWanted && !quitting) {
                // 学到新对端档位时自动重握一次，带新尺寸避开「需要确认修改分辨率」的点不动确认框。
                autoRelearnLeft--
                AppLog.i(TAG, "The peer has its own profile: re-handshaking once with "
                        + ww + "x" + hh + " so the car stops asking to confirm the resolution")
                hint("车联用的是手动档位，按它的 " + ww + "x" + hh + " 重新握手一次")
                // 700ms 是「等着别太急」和「别让那个歪画面挂在屏幕上太久」的折中：
                // 0x10008 之后对端已经把这一轮的编码器建好了，隔太久只换来更长的闪。
                ui.postDelayed({
                    if (!quitting && linkWanted) {
                        reconnectImpl(false)
                    }
                }, 700)
            }
        }
    }

    /** 还允许几次自动重握：连接/重连各 1 次、对端收会话补到 1；有上限避免档位抖动导致不停重连。 */
    private var autoRelearnLeft = 1

    /** 两次催 Car+ 的最小间隔：太频繁会把前台刷成一团。 */
    private val CAR_PLUS_NUDGE_MS = 6000L

    /** 换设置页后冷却 60 秒，避免操作时被反复拽回。 */
    private val CAR_PLUS_SETTINGS_COOLDOWN_MS = 60000L

    /** MEDIA 通道：0x30001 是加密音频参数（44100Hz/2ch/16bit），0x30006 是明文 PCM；只解参数帧，PCM 直接进 AudioTrack。 */
    private fun onMedia(f: CarlifeFrame) {
        val a = audio ?: return
        // 本地投屏照常解码播放音频；字节数照旧累计，用于判断确实有音频在走。
        mediaAudioBytes += f.body.size
        try {
            if (f.messageId != CarlifeAudio.MSG_FORMAT && f.messageId != CarlifeAudio.MSG_PCM
                && mediaIds.add(f.messageId)
            ) {
                // 万一对端把「导航/提示音」也塞进 MEDIA 通道、只是换了个消息号，
                // 这一行就是唯一的线索（目前只出现 0x30001 / 0x30006 两种）。
                AppLog.i(TAG, "★ New MEDIA message id=0x" + Integer.toHexString(f.messageId)
                        + " " + f.body.size + "B head=" + CarlifePlusLink.hex(f.body, 0, 48))
            }
            if (f.messageId == CarlifeAudio.MSG_FORMAT) {
                val key = link?.sessionKey()
                var plain: ByteArray? = f.body
                if (key != null) {
                    plain = Aes.decrypt(key, f.body)
                    if (plain == null) {
                        plain = Aes.decryptRaw(key, f.body)   // 万一没按 PKCS5 补位
                    }
                }
                val cfg = CarlifeAudio.parseConfig(plain)
                if (cfg == null) {
                    AppLog.w(TAG, "Cannot parse the audio config frame (" + f.body.size + "B, "
                            + (if (key == null) "no session key" else "session key present")
                            + "), playing with " + a.format() + " for now")
                    return
                }
                if (a.configure(cfg[0], cfg[1], cfg[2])) {
                    // 换了采样率：对端会停发一秒多，页面那边的环形缓冲必然欠载。
                    // 直接让它清空重来，比让播放头去追一个断掉的时间轴干净
                    // （这就是「切换采样率后卡几秒才恢复」的来路）。
                    web?.resetPageAudio("audio format -> " + cfg[0] + "Hz "
                            + cfg[1] + "ch")
                }
                return
            }
            if (f.messageId == CarlifeAudio.MSG_PCM) {
                pcmFrames++
                var data: ByteArray = f.body
                var mode = pcmMode
                if (mode == 0) {
                    // 头几块先判「明文 / 密文」：判不出来就先不播（总共才 12KB，约 70ms）
                    mode = sniffPcm(data)
                    if (mode == 0) {
                        return
                    }
                    pcmMode = mode
                }
                if (mode == 2) {
                    val key = link?.sessionKey()
                    val plain = if (key == null) null else Aes.decrypt(key, data)
                    if (plain == null || plain.isEmpty()) {
                        return               // 解不开就丢掉，播密文只会是噪声
                    }
                    data = plain
                }
                if (!saidPcm) {
                    saidPcm = true
                    AppLog.i(TAG, "First audio chunk " + data.size + "B ("
                            + (if (mode == 2) "AES decrypted" else "plaintext") + " S16LE PCM), "
                            + (if (audioPlayback()) "playing as " else "sending to the browser as ")
                            + a.format())
                }
                a.feed(data)
            }
        } catch (e: Throwable) {
            // 跑在 MEDIA 读线程上：这里抛出去就是整个进程闪退
            AppLog.e(TAG, "Audio frame handling failed (ignored)", e)
        }
    }

    /** TTS 通道 9241→导航播报：消息号无文档，按包长/rms 形状判参数帧/密文/明文；新 id 写日志以便后续按 id 区分。 */
    private fun onTts(f: CarlifeFrame) {
        val body = f.body
        ttsAudioBytes += body.size
        if (body.isEmpty()) {
            return
        }
        ttsFrames++
        if (ttsIds.add(f.messageId)) {
            AppLog.i(TAG, "★ New TTS message id=0x" + Integer.toHexString(f.messageId)
                    + " " + body.size + "B head=" + CarlifePlusLink.hex(body, 0, 48))
        } else if (ttsFrames <= 5) {
            // 头几帧把长度也记下来：TTS 的「参数帧 / 数据帧」长得什么样，只能靠这几行认
            AppLog.i(TAG, "TTS frame " + ttsFrames + " id=0x" + Integer.toHexString(f.messageId)
                    + " len=" + body.size + " head=" + CarlifePlusLink.hex(body, 0, 32))
        }
        val n = nav ?: return
        try {
            val key = link?.sessionKey()
            // 1) 参数帧：短包，解密后能解析出 采样率/声道/位深
            if (body.size <= 64) {
                var plain = body
                if (key != null) {
                    var d = Aes.decrypt(key, body)
                    if (d == null || d.isEmpty()) {
                        d = Aes.decryptRaw(key, body)       // 万一没按 PKCS5 补位
                    }
                    if (d != null && d.isNotEmpty()) {
                        plain = d
                    }
                }
                val cfg = CarlifeAudio.parseConfig(plain)
                if (cfg != null) {
                    n.configure(cfg[0], cfg[1], cfg[2])
                }
                // 短包不是参数帧 → 多半是控制/心跳，不往声卡里送
                return
            }
            // 2) 数据帧
            ttsBlocks++
            var data: ByteArray = body
            var s = PcmProbe.scan(body, body.size)
            if (s.rms >= 12000 && body.size % 16 == 0 && key != null) {
                var dec = Aes.decrypt(key, body)
                // Aes.decrypt 失败返回入参本身，必须按引用判，否则密文块直接被丢、PCM 留空洞。
                if (dec === body || dec == null || dec.isEmpty()) {
                    dec = Aes.decryptRaw(key, body)
                }
                if (dec != null && dec.isNotEmpty() && dec !== body) {
                    data = dec
                    s = PcmProbe.scan(dec, dec.size)
                }
            }
            // 先确认数据形态（长度/间隔/帧头）再判断格式，比猜测可靠得多。
            //   长度/间隔决定它是不是裸 PCM 分包，首 2 字节恒定说明有帧头要剥。
            val now = System.currentTimeMillis()
            ttsStat.add(data.size, data, s.rms, now)
            if (ttsBlocks <= 3) {
                AppLog.i(TAG, "Nav sample " + ttsBlocks + ": id=0x"
                        + Integer.toHexString(f.messageId) + " len=" + data.size
                        + " rms=" + s.rms.toLong() + " head64=" + CarlifePlusLink.hex(data, 0, 64))
            }
            if (now - ttsStatLogAt >= 5000) {
                ttsStatLogAt = now
                AppLog.i(TAG, "Nav probe: " + ttsStat.summary() + " | histogram "
                        + ttsStat.histText() + " | rms avg " + ttsStat.rmsAvg()
                        + " peak " + ttsStat.rmsMax()
                        + " | pending " + (navMix?.pending() ?: 0) + "B"
                        + " | clipped " + (navMix?.clipped() ?: 0)
                        + (if (ttsOddLen > 0) " | non-audio blocks $ttsOddLen" else "")
                        + " | dropped " + CarlifeAudio.human(n.dropped())
                        + " | mixed " + CarlifeAudio.human(n.bytesOut()))
            }
            if (!n.configured()) {
                // 没有参数帧就不敢播：格式猜错只能灌出一片噪声。
                // 但连着几块都「像 S16LE」的时候按默认格式试一次 —— 声音对不对，
                // 听感可直接验证，比让导航一直哑着强。
                if (!saidTtsNoCfg) {
                    saidTtsNoCfg = true
                    AppLog.w(TAG, "TTS carries data (" + body.size + "B, " + s
                            + ") but no parsable config frame yet: logging only, because a wrong "
                            + "format guess would be pure noise; will try " + n.format()
                            + " after a few more blocks")
                }
                if (ttsBlocks < 6 || !s.audible()) {
                    // audible() 顺带过滤掉「看着像数据、其实是 protobuf/文本」的载荷：
                    // 那种东西当 PCM 播出来只有噪声，而真语音一定同时满足 rms/峰值/零值占比
                    return
                }
                if (!saidTtsGuess) {
                    saidTtsGuess = true
                    AppLog.w(TAG, "TTS sent " + ttsBlocks + " blocks without a config frame, "
                            + "trying " + n.format() + " (payload looks like S16LE: " + s + ")")
                }
            }
            if (s.rms >= 12000) {
                // 按相邻样本相关性而非 rms 判噪声：人声样本连续（≈0.1~0.4），密文≈1.1；判的是待播的 data 而非 body。
                if (PcmProbe.noiseLike(data, data.size)) {
                    ttsNoiseDrops++
                    if (ttsNoiseDrops <= 6) {
                        AppLog.w(TAG, "TTS block is uncorrelated noise ("
                                + body.size + "B, rms " + s.rms.toLong() + ", id=0x"
                                + Integer.toHexString(f.messageId) + "): that is what undecryptable "
                                + "ciphertext looks like, dropping it (a loud but real prompt is "
                                + "correlated and is kept)")
                    }
                    return
                }
                if (!saidTtsLoudBlock) {
                    saidTtsLoudBlock = true
                    AppLog.i(TAG, "TTS block could not be decrypted but it is not noise "
                            + "(adjacent samples are still correlated; rms " + s.rms.toLong()
                            + ", id=0x"
                            + Integer.toHexString(f.messageId)
                            + "): playing it as plaintext PCM instead of leaving a gap")
                }
            }
            if (navMuted) {
                // 「播报:关」时只统计不播：用来隔离「是不是这条轨把音乐/系统拖坏了」。
                // 统计照做 —— 关了也有取证，不然等于把唯一的证据也关掉了。
                return
            }
            // 只把近似音频块长度的数据当 PCM：TTS 还有几十字节的控制帧，定长 1024B 的音频块按长度分辨。
            if (ttsPcmLen == 0 && data.size >= 256 && s.audible()) {
                ttsPcmLen = data.size
                AppLog.i(TAG, "TTS audio block length fixed at " + ttsPcmLen
                        + "B (frames of other lengths are no longer mixed in)")
            } else if (ttsPcmLen > 0 && (data.size < ttsPcmLen / 2 || data.size > ttsPcmLen * 2)) {
                ttsOddLen++
                if (ttsOddLen == 1L) {
                    AppLog.w(TAG, "TTS skipping a non-audio block: " + data.size + "B "
                            + "(audio blocks are " + ttsPcmLen + "B); playing control frames "
                            + "as PCM would only produce noise")
                }
                return
            }
            n.feed(data)
        } catch (e: Throwable) {
            // 跑在 TTS 读线程上：抛出去就是整个进程闪退
            AppLog.e(TAG, "TTS frame handling failed (ignored)", e)
        }
    }

    /**
     * 判 0x30006 是明文 PCM 还是密文：rms<12000 为明文，解密后 rms 明显更低为密文；连判 3 块、2 票为准。
     * @return 1=明文 2=密文 0=未判出
     */
    private fun sniffPcm(body: ByteArray): Int {
        if (body.size < 64) {
            return 1                         // 太短，判不了，按明文放行
        }
        val raw = PcmProbe.scan(body, body.size)
        if (raw.rms < 12000) {
            AppLog.i(TAG, "PCM verdict: plaintext (rms " + raw.rms.toLong()
                    + ", within the normal audio range)")
            return 1
        }
        val key = link?.sessionKey()
        pcmProbeBlocks++
        if (key != null && body.size % 16 == 0) {
            val dec = Aes.decrypt(key, body)
            if (dec != null && dec.isNotEmpty()) {
                val d = PcmProbe.scan(dec, dec.size)
                if (d.rms + 1500 < raw.rms) {
                    pcmCipherVotes++
                    AppLog.i(TAG, "PCM probe " + pcmProbeBlocks + ": decrypted rms "
                            + d.rms.toLong() + " (raw " + raw.rms.toLong() + "), voting ciphertext")
                }
            }
        }
        if (pcmProbeBlocks < 3) {
            return 0
        }
        if (pcmCipherVotes >= 2) {
            AppLog.w(TAG, "PCM verdict: ciphertext (" + pcmCipherVotes + "/" + pcmProbeBlocks
                    + " blocks drop sharply after decryption); every block will be decrypted first")
            return 2
        }
        AppLog.i(TAG, "PCM verdict: plaintext (raw rms " + raw.rms.toLong()
                + " and decryption does not improve it, playing as is)")
        return 1
    }

    // ------------------------------------------------------------ 界面

    private fun buildUi() {
        val rt = FrameLayout(this)
        root = rt
        // 首页是启动页，先用主题底色；切到投屏页时 showPage 会换回黑。
        // 写死黑的话，浅色主题下每次重排/淡入都会先闪一块黑。
        rt.setBackgroundColor(Ui.SURFACE)

        // ---------------------------------------------------------- 投屏层
        val cast = FrameLayout(this)
        cast.setBackgroundColor(Color.BLACK)
        castLayer = cast
        // 换主题会整套重建（rebuildUi → buildUi）：旧浮层跟着旧 castLayer 一起被丢掉，
        // 这几个引用不清空的话 showBrowserOverlay 会把一个不在视图树上的 View 设成可见
        // —— 屏幕上就是一片黑。
        browserOverlay = null
        browserSettingsOverlay = null
        videoRendererRow = null
        canvasWebglRow = null
        browserAddrList = null
        browserAddrToggle = null
        browserAddrKey = ""
        // 地址列表的展开状态也必须跟着重建一起回默认值。漏掉它的话，Activity 重建
        // （换主题 / 清除数据后重新打开）会带着上一次的「已展开」进来，地址卡一上来
        // 就铺开好几条，得手动点一次「收起」才回到一行。
        browserUrlExpanded = false
        browserStatText = null
        browserPathText = null
        // 触摸只在这一层响应：首页/设置页上的滑动不该被换算成车联坐标
        cast.setOnTouchListener { v, e -> onRootTouch(v, e) }
        cast.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyLayerSize() }

        val sv = SurfaceView(this)
        surfaceView = sv
        val cb = object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                surfaceReady = true
                ensureSince = 0
                ensureRebuilds = 0
                // 新队列一挂上来就先盖黑：切出去再回来时，合成器里可能还留着上一轮的像素
                showCurtain()
                // 上一次 Surface 销毁时可能把一帧拆在一半，这里必须请求重新对齐
                // （参数集保留）。注意走 requestResync：真正丢尾巴的动作要发生
                // 在喂帧线程里，直接改内部状态会和读线程打架。
                resyncFraming()
                AppLog.i(TAG, "Surface ready, starting decoder (" + engineName()
                        + ", size " + videoW + "x" + videoH + ")")
                // 从后台回来先看证据再重开音频轨，否则会掐断正常播放的那条。
                val gone = surfaceGoneAt
                surfaceGoneAt = 0
                if (gone > 0 && System.currentTimeMillis() - gone > 1500) {
                    audio?.onSurfaceBack("came back after " + (System.currentTimeMillis() - gone)
                            + "ms without a surface")
                }
                // 手机端切后台会关音频模块（0x10026 里 3=0）且不重开；回前台补一次 0x18028。
                link?.askMdModulesOn("surface is back")
                startDecoder(h, true)
                watchFirstFrame("surface-created")
                // 画面能接住了，这才给编码器点火
                link?.setHoldVideoAck(false)
            }

            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {
                applyLayerSize()
            }

            override fun surfaceDestroyed(h: SurfaceHolder) {
                surfaceReady = false
                surfaceGoneAt = System.currentTimeMillis()
                if (prefs?.browserMode() == true && decodeForImages) {
                    // 解码器解到 RTC 那条纹理上，跟这块 SurfaceView 没关系 ——
                    // 收掉它等于「浏览器画面停在最后一帧、声音还在走」。
                    AppLog.i(TAG, "Surface destroyed, but the decoder renders into the "
                            + "browser texture: leaving it running")
                    return
                }
                if (useM3) {
                    // media3 没有「换输出面」这种接口，只能停掉，回来重建
                    AppLog.i(TAG, "Surface destroyed: media3 has to restart")
                    stopDecoders()
                    resyncFraming()
                } else {
                    // 本地解码：就地收尾。试过「不解码器、回来 setOutputSurface 改接」——
                    // 真机上 Surface 一销毁 Codec2 就进了 Released 终态（日志 01:37:45.400），
                    // 改接根本不可能成功，紧接着就是重建风暴 + 永远黑。
                    decoder?.onSurfaceGone()
                    resyncFraming()
                }
            }
        }
        surfaceCallback = cb
        sv.holder.addCallback(cb)
        cast.addView(
            sv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        // 黑幕压在画面之上：SurfaceView 那一层不属于本窗口，旧帧会一直留在合成器里。
        // 每次开始连接/重连都先盖上，第一帧上屏再撤 —— 这样「退出再连」不会闪一下旧画面。
        val cur = View(this)
        cur.setBackgroundColor(Color.BLACK)
        curtain = cur
        cast.addView(
            cur, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // HUD 贴左上、按钮块贴右上；FrameLayout 叠放；clipChildren=false 让竖屏时 HUD 让位到按钮下方。
        val topBox = FrameLayout(this)
        topArea = topBox
        topBox.clipChildren = false

        val hd = TextView(this)
        hud = hd
        hd.setTextColor(0xFFB7F7C0.toInt())
        hd.textSize = 10f
        hd.typeface = Typeface.MONOSPACE
        hd.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        hd.setPadding(dp(10), dp(6), dp(10), dp(6))
        // 竖屏参数显示不全的起因：HUD 是 WRAP_CONTENT 的单行等宽字，
        // 竖屏只有 360dp 宽，最长那几行（分辨率 / 帧率 / 键位）直接顶出屏幕右边被裁。
        // 给一个「屏宽减去边距」的上限，放不下就折行 —— 参数宁可占两行，不能被吃掉。
        hd.maxWidth = resources.displayMetrics.widthPixels - dp(24)
        hd.maxLines = 12
        hd.isSingleLine = false
        hd.text = "连接中…"
        hd.visibility = if (prefs?.debug() == true) View.VISIBLE else View.GONE
        topBox.addView(
            hd, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        // 按钮排用 FlowRow 换行并限宽 420dp：竖屏放得下全部按钮，横屏不横贯画面。
        val bar = FlowRow(this)
        bar.hGap = dp(6)
        // 行间距给到 12dp：不是为了好看，是为了 FlowRow 能把每个按钮的热区
        // 向上下各扩 7dp（34 + 7 + 7 = 48，正好是规范 R6.5 的下限），
        // 12dp 的缝刚好被两份 7dp 铺满，相邻两行的热区不会互相偷。
        bar.vGap = dp(12)
        bar.alignRight = true
        bar.maxWidth = dp(420)
        bar.setPadding(dp(8), dp(6), dp(8), dp(6))
        // 热区放大：视觉仍是 34dp 的胶囊，可点区扩到 48dp（规范 R6.5）。
        // 缝是「左右 14dp、上下 12dp」，各扩一半多一点刚好铺满、互不重叠。
        bar.touchExpandX = dp(5)
        bar.touchExpandY = dp(7)
        castBar = bar
        bar.visibility = if (prefs?.debug() == true) View.VISIBLE else View.GONE

        // 宽度 WRAP + gravity END：靠右上角。原来用 MATCH_PARENT 是为了让 alignRight
        // 有「整屏宽」可以靠，现在块本身就这么宽，直接靠边即可。
        val barLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        topBox.addView(bar, barLp)
        // 按钮块布局完了才知道它多宽 ——— 窄屏时要判断 HUD 会不会被压住
        bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncTopArea() }

        // 投屏页没有「去 Car+」：把 Car+ 顶到前台，等于把自己的画面藏起来，
        // 而它唯一的作用（让 Car+ 重新 bind 端口）只在「重连」时才需要 —— 那一步
        // reconnect() 里已经自动做了。留在这里只会被误点。

        val eb = smallButton(if (useM3) "解码:M3" else "解码:本地") { v ->
            switchEngine()
            (v as Button).text = if (useM3) "解码:M3" else "解码:本地"
        }
        engBtn = eb
        bar.addView(eb, smallLp())

        // 只留常用按钮；触摸密文/适配关/原生尺寸/返回键写死，不提供对照实验按钮。

        val fb = smallButton(if (fitMode == TouchMap.MODE_STRETCH) "显示:拉伸" else "显示:适应") {
            setFit(
                if (fitMode == TouchMap.MODE_STRETCH) Prefs.FIT_FIT else Prefs.FIT_STRETCH,
                "debug button"
            )
        }
        fitBtn = fb
        bar.addView(fb, smallLp())

        // 重连沿用记忆里的对端档位；长按才按当前屏幕重新谈一次。
        val rb = smallButton("重连") { reconnect() }
        rb.setOnLongClickListener {
            hint("清除对端分辨率记录，按屏幕尺寸重新协商…")
            reconnect(relearn = true)
            true
        }
        bar.addView(rb, smallLp())
        // 「断开」= 断链 + 回首页（不退出进程），合并首页「停止等待」两步。
        bar.addView(smallButton("断开") {
            if (link == null) {
                hint("未连上，没有可断开的会话")
                backToHome()
            } else {
                stopConnect()
                hint("已断开，回到首页")
            }
        }, smallLp())

        // 测音：一秒内就能把「没声音」劈成两半（输出链路坏了 / 数据是静音）
        // 长按 = 重开音频输出（release + 新建一条轨）。这是「挂断后没声音、把音乐暂停再播放
        // 就恢复」的手动版兜底：不用去手机那边点播放器，点一下这里就行。
        val toneBtn = smallButton("测音") {
            val a = audio
            if (a == null) {
                hint("音频尚未初始化")
            } else {
                a.playTestTone()
                hint(
                    "正在播 300ms 测音（走主轨）：听到了 → 输出没问题，问题在 PCM 数据；"
                            + "没听到 → 先查音量/蓝牙/车机音频通道"
                )
            }
        }
        toneBtn.setOnLongClickListener {
            val a = audio
            if (a == null) {
                hint("音频尚未初始化")
            } else {
                a.reopen("manual button (long-press 测音)")
                hint("已重新开启音频输出：新轨道建立后（约 0.3 秒）请再次试听")
            }
            true
        }
        bar.addView(toneBtn, smallLp())
        // 要焦点：默认不申请焦点（一申请就把车机自动播放的音乐按停）。只在
        // 「数据是好的、声卡也在走、就是听不见」时点它试一次 —— 个别 ROM 会
        // 把没焦点的媒体流压成静音。
        bar.addView(smallButton("要焦点") {
            val a = audio
            if (a == null) {
                hint("音频尚未初始化")
            } else {
                a.requestFocusNow()
                hint("已手动申请音频焦点（会打断车机自己的音乐，只在没声音时用）")
            }
        }, smallLp())
        // 播报开/关：这是一次隔离实验的开关。关掉后 TTS 只统计不播（取证照做），
        // 用来回答「是不是第二条轨把我们自己搞卡的」—— 关掉后音乐若立刻正常，
        // 问题就在播报轨（格式/负载）；若音乐照样卡，那就跟播报无关。
        bar.addView(smallButton("播报:开") { v ->
            navMuted = !navMuted
            (v as Button).text = if (navMuted) "播报:关" else "播报:开"
            AppLog.w(TAG, if (navMuted)
                "Nav playback muted (TTS is still measured, just not written to the track)"
            else "Nav playback resumed")
            hint(if (navMuted) "播报已静音（仅统计不播放），音乐播放不受影响" else "播报已恢复")
        }, smallLp())
        bar.addView(smallButton("日志") { showLog() }, smallLp())
        bar.addView(smallButton("首页") { backToHome() }, smallLp())
        bar.addView(smallButton("退出") { quit() }, smallLp())

        cast.addView(
            topBox, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP
            )
        )

        val hi = TextView(this)
        hint = hi
        // 和按钮同一套：深色底 + 固定浅字。跟着主题走的话，亮色模式下这条提示
        // 会变成深字压深底，等于没写。
        hi.setTextColor(ON_VIDEO_TEXT)
        hi.textSize = 13f
        hi.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        // 胶囊底：投屏页默认没有其它 UI，调试模式下这一条是唯一的「现在在干什么」。
        // M3 用 surface-container 配 on-surface 字，圆角取高度的一半。
        hi.background = Ui.bg(0xE61C1C1C.toInt(), 20f, this)
        hi.setPadding(dp(18), dp(10), dp(18), dp(10))
        // 横屏时整屏宽 2000 多像素，不封顶的话下面这条会横贯全屏、字全挤在一行
        hi.maxWidth = min(dp(340), (resources.displayMetrics.widthPixels * 0.8f).toInt())
        hi.maxLines = 3
        hi.text = "正在连接本机 CarLife…"
        // 调试关闭时整条不许出现：只留一次空 setText 不算数，得连 view 一起藏起来。
        // 之后要显示只能走 showPill()（hint 受开关约束，alert 不受）。
        hi.visibility = if (prefs?.debug() == true) View.VISIBLE else View.GONE
        val hintLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        hintLp.bottomMargin = dp(26)
        hintLp.leftMargin = dp(16)
        hintLp.rightMargin = dp(16)
        cast.addView(hi, hintLp)

        // 投屏页常驻退出按钮：小、淡、贴角；仅本机投屏显示，避免与调试栏退出按钮重叠。
        val exit = TextView(this)
        castExitBtn = exit
        exit.text = "退出"
        exit.setTextColor(Color.WHITE)
        exit.textSize = 12f
        // 底色压到 0x66≈40%，再叠加整体 alpha 后几乎不挡画面。
        exit.background = Ui.bg(0x661C1C1C.toInt(), 12f, this)
        exit.setPadding(dp(9), dp(4), dp(9), dp(4))
        exit.isClickable = true
        exit.isFocusable = true
        exit.setOnClickListener { quit() }
        val exitLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
        )
        // 贴右上角但别塞进屏幕圆角里（车机屏幕圆角大，右边距留够才不会被切）
        exitLp.topMargin = dp(6)
        exitLp.rightMargin = dp(14)
        cast.addView(exit, exitLp)

        // 构造参数带 prefs，按真实值建行，避免默认值先上屏再刷新导致闪一下。
        val bp = prefs ?: Prefs(this)
        val hm = HomeScreen(this, bp, object : HomeScreen.Actions {
            override fun onPrimary() {
                onPrimaryAction()
            }

            override fun onDisconnect() {
                // 和投屏页那颗「断开」走同一条路：先让浏览器那几页收掉画面，
                // 再停链 —— 否则浏览器会停在最后一帧上，难以区分是断了还是卡了。
                web?.broadcast("BYE")
                if (link == null) {
                    hint("未连上，没有可断开的会话")
                    return
                }
                stopConnect()
            }

            override fun onReconnect() {
                web?.broadcast("GO")
                reconnect()
            }

            override fun onQuit() {
                quit()
            }

            override fun onPickOrientation(anchor: View) {
                pickOrientation(anchor)
            }

            override fun onPickResolution(anchor: View) {
                pickResolution(anchor)
            }

            override fun onPickOutput(anchor: View) {
                pickOutputMode(anchor)
            }

            override fun onAutoConnect(v: Boolean) {
                setAutoConnect(v, "home")
            }
        })
        home = hm
        homeLayer = hm

        val st = SettingsScreen(this, bp, object : SettingsScreen.Actions {
            // 自动连接 / 屏幕方向 / 画面适配三项不在设置页（首页已有），
            // 这里对应的回调也就没了 —— 改设置只剩一条路，不会出现两处不一致。
            override fun onDecoder(anchor: View) {
                pickDecoder(anchor)
            }

            override fun onPickFit(anchor: View) {
                pickFit(anchor)
            }

            override fun onConnMode(anchor: View) {
                pickConnMode(anchor)
            }

            override fun onTheme(anchor: View) {
                pickTheme(anchor)
            }

            override fun onDebug(v: Boolean) {
                setDebugMode(v)
            }

            override fun onPip(v: Boolean) {
                prefs?.setPip(v)
                AppLog.i(TAG, "Picture-in-picture: " + (if (v) "enabled" else "disabled by the user"))
                hint(if (v) "离开应用时缩小为小窗继续播放" else "离开应用时不再缩成小窗（会话仍在，通知仍在）")
            }

            override fun onLog() {
                showLog()
            }

            override fun onResHint(allow: Boolean) {
                prefs?.setHideResHint(!allow)
                AppLog.i(TAG, "Resolution hint: " + (if (allow) "enabled" else "disabled by the user"))
            }


            override fun onFpsHint(allow: Boolean) {
                prefs?.setHideFpsHint(!allow)
                AppLog.i(TAG, "FPS hint: " + (if (allow) "enabled" else "disabled by the user"))
            }

            override fun onAudioHint(allow: Boolean) {
                prefs?.setHideAudioRouteHint(!allow)
                if (allow) {
                    saidAudioWarn = false
                }
                AppLog.i(TAG, "Audio hint: " + (if (allow) "enabled" else "disabled by the user"))
            }

            override fun onShowCastExit(v: Boolean) {
                prefs?.setShowCastExit(v)
                armCastExitFade()
                AppLog.i(TAG, "Cast exit button -> " + (if (v) "on" else "off"))
            }
        })
        settings = st
        settingsLayer = st

        // 关于页「关注」分组 —— 抖音 / 小红书 / 酷安三个账号，点了跳过去。
        // 三条链接都是真实的个人主页（分享页带 sec_uid / user_id，
        // 能直达，不用再落搜索页）；uid 不再显示在行内。
        val ab = AboutScreen(this, object : AboutScreen.Actions {
            override fun onGitHub() {
                // 开源仓库走系统浏览器；车机没装浏览器时给出完整地址，用户可自行输入。
                leavingByUs = true
                if (!tryOpen(GITHUB_URL, null)) {
                    leavingByUs = false
                    notifyUser("没能打开 GitHub，请用浏览器访问 " + GITHUB_URL)
                }
            }

            override fun onDouyin() {
                // 抖音只发分享短链（v.douyin.com），裸发；其他形态落地页均空。
                openSocial(
                    arrayOf(DOUYIN_URL),
                    "com.ss.android.ugc.aweme", "抖音"
                )
            }

            override fun onXiaohongshu() {
                // 小红书先试私有 scheme（第一轮钉包名），https 长链兜底裸发；App Link 形态 App 升级后不再落地内容。
                openSocial(
                    arrayOf(XHS_SCHEME, XHS_URL),
                    "com.xingin.xhs", "小红书"
                )
            }

            override fun onCoolapk() {
                openSocial(arrayOf(COOLAPK_URL), "com.coolapk.market", "酷安")
            }
        })
        about = ab
        aboutLayer = ab

        val hlm = homeLayer ?: hm
        val slm = settingsLayer ?: st
        val alm = aboutLayer ?: ab

        // 三个底栏目的地平级，装进自绘 Pager；滑动/点击/返回共用一条位移曲线。
        val pg = Pager(this)
        pager = pg
        pg.addView(hlm, ViewGroup.LayoutParams(Ui.MATCH, Ui.MATCH))
        pg.addView(slm, ViewGroup.LayoutParams(Ui.MATCH, Ui.MATCH))
        pg.addView(alm, ViewGroup.LayoutParams(Ui.MATCH, Ui.MATCH))
        pg.listener = object : Pager.Listener {
            override fun onPageSettled(i: Int) {
                // 落定才切逻辑页、改底栏选中态。拖动途中只挪页面、不改「现在在哪」——
                // 否则滑到一半，刷新逻辑和返回键行为就已经跟着变了。
                showPage(navPage(i))
            }

            // 拖动途中底栏指示器跟着翻页平移。手指拖 / 点底栏（animateTo 每帧
            // scrollTo）/ 返回滑回三条路都经 scrollX，所以在这里一处转发就全覆盖。
            override fun onPageScrolled(pos: Float) {
                navBar?.scrollTo(pos)
            }
        }
        rt.addView(
            cast, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // BackdropBox 录显示列表供底栏磨砂；投屏画面留在外面（SurfaceView 不进显示列表）。
        val box = BackdropBox(this)
        box.addView(pg, ViewGroup.LayoutParams(Ui.MATCH, Ui.MATCH))
        rt.addView(
            box, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // 首页/设置页要显示系统栏，内容必须避开状态栏与导航栏（投屏页则反之，全屏）
        applyInsets(hlm)
        applyInsets(slm)
        applyInsets(alm)

        // 底栏三平级 tab，设置是其中一项；点击只把 pager 滑到对应页。投屏页整块隐藏。
        val nav = Ui.navigationBar(
            this,
            arrayOf("首页", "设置", "关于"),
            intArrayOf(M3Icon.HOME, M3Icon.TUNE, M3Icon.INFO),
            { i -> onNavPick(i) },
            box
        )
        navBar = nav
        rt.addView(
            nav.view, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        // 底栏是半透磨砂胶囊，RenderEffect 模糊在 GPU 上完成；内容变化不重录。

        // 日志面板压在最上面（它的可见性自己管）
        buildLogPanel(rt)

        // 到这一步 decorView 才存在，getInsetsController() 才是安全的。
        // 之前是在 onCreate 里直接调 —— decorView 还没建，Android 15+ 上可能直接抛异常，
        // 表现就是「刚看到启动画面就闪退」。
        setContentView(rt)
        showPage(PAGE_HOME)
        // 上次退出时是浏览器模式：启动就把它接上，不必先进一次投屏页。
        // 放在 showPage 之后 —— 帧泵要绑的 SurfaceView 是在建界面时创建的。
        ui.post { syncBrowserMode() }
    }

    /** 让一层避开系统栏（只用于竖屏的首页与设置页）。 */
    private fun applyInsets(v: View?) {
        if (v == null) {
            return
        }
        v.setOnApplyWindowInsetsListener { view, insets ->
            try {
                view.setPadding(
                    0, insets.getInsets(WindowInsets.Type.systemBars()).top,
                    0, insets.getInsets(WindowInsets.Type.systemBars()).bottom
                )
            } catch (ignored: Throwable) {
            }
            insets
        }
    }

    private fun buildLogPanel(rt: FrameLayout) {
        val panel = LinearLayout(this)
        logPanel = panel
        panel.orientation = LinearLayout.VERTICAL
        // M3：面板就是一块 surface，别用纯黑（纯黑配白字看着像终端，不是这个应用的一部分）
        panel.setBackgroundColor(if (Ui.dark) 0xF5141414.toInt() else 0xF7FFFFFF.toInt())
        panel.setPadding(dp(14), dp(12), dp(14), dp(12))
        // 日志面板加上 systemBars inset，避免顶部按钮压在状态栏下；投屏页 inset 为 0 不受影响。
        Ui.padForSystemBars(panel)
        panel.visibility = View.GONE
        panel.isClickable = true      // 吃掉触摸，免得日志面板上滑动被当成操作车联

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL

        // 标题同时是「本次连接/全部」切换按钮，点一下切换。
        val title = TextView(this)
        logTitle = title
        title.text = "本次连接"
        title.setTextColor(Ui.DIM)
        title.textSize = 12f
        title.maxLines = 1
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        title.isClickable = true
        title.setOnClickListener {
            logFull = !logFull
            refreshLog(force = true)
        }
        head.addView(
            title, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        )
        // 停止记录：日志默认一直在记（见 AppLog 的注释），但排障时有时候只想留
        // 「从现在开始」的那一段 —— 或者就是要它别再写盘。这颗按钮就是那道闸。
        val rec = panelButton(if (AppLog.recording()) "停止记录" else "开始记录") { v ->
            val on = !AppLog.recording()
            AppLog.setRecord(on)
            (v as Button).text = if (on) "停止记录" else "开始记录"
            if (on) {
                AppLog.i(TAG, "Log recording resumed from the log panel")
                hint("已开始记录")
            } else {
                AppLog.w(TAG, "Log recording stopped from the log panel (the panel will not grow "
                        + "until it is resumed)")
                hint("已停止记录：面板不再增长")
            }
        }
        logRecBtn = rec
        head.addView(rec, smallLp())
        head.addView(panelButton("复制") { copyLog() }, smallLp())
        head.addView(panelButton("导出") { exportLogs() }, smallLp())
        head.addView(panelButton("清空") { clearLogs() }, smallLp())
        head.addView(panelButton("关闭") { hideLog() }, smallLp())
        panel.addView(head)

        val sv = ScrollView(this)
        val lt = TextView(this)
        logText = lt
        lt.setTextColor(Ui.ON_SURFACE_VARIANT)
        lt.textSize = 9f
        lt.typeface = Typeface.MONOSPACE
        // 不要 setTextIsSelectable：它会把选择起点带进视野，导致日志滚到顶部。
        //
        // 可选中会把 TextView 变成一个带 Editor 的可聚焦控件：`setText()` 之后它会自己
        // 调 `bringPointIntoView`，把「选择起点」（永远是新文本的第 0 个字）带进可见区 ——
        // 外层 ScrollView 收到 requestChildRectangleOnScreen 后滚到顶部。
        // 这正是「新日志在最底下、界面却跳到最上面」的真凶，而且它发生在我们那次
        // 这发生在「等布局落定再滚」之后，光调滚动时机压不住。
        // 要复制日志用头上的「复制」按钮，整段一次拿走。
        val tl = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        tl.topMargin = dp(8)
        sv.addView(lt, tl)
        // 记录「手动滚动了一下」：换文本后的二次校正要靠它让路。
        // 我们自己的 scrollTo 也会走到这里，用 120ms 时间窗排除（见 [scrollLogTo]）。
        sv.setOnScrollChangeListener { _, _, _, _, _ ->
            if (SystemClock.uptimeMillis() - logScrollByUsAt > 120) {
                logUserScrollAt = SystemClock.uptimeMillis()
            }
        }
        panel.addView(
            sv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        rt.addView(
            panel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    // ------------------------------------------------------------ 页面 / 连接动作

    /** 切到某一页：可见性、底栏选中、各页刷新与投屏收尾；动画由 Pager 统一播。需对重复切到同一页免疫。 */
    /** 协商帧率（`0x10008` 的 field 3）；还没协商到时是 0 = 不知道。 */
    private fun negFps(): Int = link?.videoFormat()?.getOrNull(2) ?: 0

    /** 屏幕常亮只跟投屏页走；画中画也保持常亮。 */
    private fun keepScreenOn(on: Boolean) {
        try {
            if (on) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (ignored: Throwable) {
        }
    }

    private fun showPage(p: Int) {
        val prev = page
        // 弹层挂在 content 上，不受页面切换影响 —— 切页时必须自己收，否则会一直浮着
        if (p != prev) {
            dismissAsk()
        }
        // 进浏览器页要放"逆过程"动画：首页这一帧之后就 GONE 了，先拍下来
        if (p == PAGE_CAST && prev != PAGE_CAST && prefs?.browserMode() == true) {
            enterHomeBmp?.recycle()
            enterHomeBmp = snapshotOf(pager)
        }
        page = p
        if (p == PAGE_CAST) {
            // 投屏页：这块屏不能黑 —— 它现在就是车机的中控屏
            keepScreenOn(true)
            // 投屏页：三页与底栏整块收起来，画面吃满整屏
            pager?.visibility = View.GONE
            navBar?.view?.visibility = View.GONE
            castLayer?.visibility = View.VISIBLE
            // 投屏页底色黑，其余跟随主题；浏览器模式用页面底色。
            root?.setBackgroundColor(
                if (prefs?.browserMode() == true) Ui.SURFACE else Color.BLACK
            )
            // 本地投屏右上角退出按钮：每次进投屏页重置半透明、3 秒后变清晰
            armCastExitFade()
        } else {
            // 离开投屏页：撤掉淡入定时任务，按钮跟着 castLayer 一起藏
            ui.removeCallbacks(castExitFade)
            // 首页 / 设置 / 关于：放开常亮，让系统照常息屏
            keepScreenOn(false)
            castLayer?.visibility = View.GONE
            pager?.visibility = View.VISIBLE
            navBar?.view?.visibility = View.VISIBLE
            root?.setBackgroundColor(Ui.SURFACE)
            // 与 pager 的内部页码对表：从投屏页回来、或者旋转重建之后，
            // pager 可能还停在别的页上（它自己的滚动位置是保着的）。
            pager?.setPage(navIndex(p), animate = false)
            if (prev != p) {
                // TalkBack：翻页落定时念一声页名（规范 R6「识别优于回忆」——
                // 无需记忆当前页码）
                pager?.announceForAccessibility(
                    when (p) {
                        PAGE_SETTINGS -> "设置"
                        PAGE_ABOUT -> "关于"
                        else -> "首页"
                    }
                )
            }
        }
        navBar?.select(navIndex(p))
        syncSystemBars()
        applyOrientation()
        applyDebugVisibility()
        // 返回回调只注册一次（见 syncBackCallback），这里顺带确保已挂上
        syncBackCallback()
        if (p == PAGE_CAST) {
            // 投屏页每次进来都重摆一次：从设置页/首页切回来时，投屏层刚从 GONE 变回
            // VISIBLE，而 Surface 那块子 surface 的几何不一定跟着更新（表现为
            // 「从设置页回来画面不全屏」）。这里 force 一次，另加一帧后再补一次。
            layerParentW = 0
            layerParentH = 0
            applyLayerSize(force = true)
            ui.postDelayed({ applyLayerSize(force = true) }, 120)
            // 顶栏的重算同样要等布局：切页那一帧的宽高还是上一页的
            hud?.maxWidth = resources.displayMetrics.widthPixels - dp(24)
            topRetry = false
            ui.post { syncTopArea() }
            ui.postDelayed({ syncTopArea() }, 200)
            // 浏览器模式：进来就把服务和帧泵对齐 —— Surface 可能在别处被换过
            // （换分辨率、切后台回来），旧引用抓不到帧，必须按当前这块重挂。
            syncBrowserMode()
            // 从别页进来时播反向动画；旋转/换主题不播。
            if (prev != PAGE_CAST && prefs?.browserMode() == true) {
                enterBrowserPageAnimated()
            }
        }
        if (p == PAGE_HOME) {
            refreshHome()
            // 从设置页回到首页时，把之前被「不抢前台」规则挡下的那次拉起补上
            if (linkWanted && !carPlusOpened) {
                ui.postDelayed({ openCarPlusIfIdle() }, CAR_PLUS_DELAY_MS)
            }
        }
        if (p == PAGE_SETTINGS) {
            // 每次进设置页都按当前 prefs 重画一遍 —— 否则「投屏时点了提示上的
            // 不再提醒，再进设置页开关还停在旧值」这种不一致会一直在。
            // 设置页是常驻 layer，切回来不会重建，只能在这里主动刷。
            prefs?.let { settings?.refresh(it) }
        }
        if (p == PAGE_CAST && pendingFpsWarn) {
            pendingFpsWarn = false
            ui.postDelayed({ maybeWarnFps() }, 900)
        }
    }

    // ------------------------------------------------------------ 底栏 / 页码换算

    /** 逻辑页 → 底栏下标。投屏页不是底栏目的地，落到「首页」。 */
    private fun navIndex(p: Int): Int = when (p) {
        PAGE_SETTINGS -> 1
        PAGE_ABOUT -> 2
        else -> 0
    }

    /** 底栏下标 → 逻辑页。 */
    private fun navPage(i: Int): Int = when (i) {
        1 -> PAGE_SETTINGS
        2 -> PAGE_ABOUT
        else -> PAGE_HOME
    }

    /** 底栏点击只调 [Pager.animateTo]，与滑动/返回共用曲线；落定后由 Pager 回调 [showPage]。 */
    private fun onNavPick(i: Int) {
        if (page == PAGE_CAST) {
            // 底栏在投屏页是隐藏的，点不到；这里是防御
            return
        }
        if (pager?.page == i) {
            return
        }
        pager?.animateTo(i)
    }

    private fun syncSystemBars() {
        // 画中画窗口没有系统栏可言：此刻去设 insets 控制器只会留下一堆
        // 和窗口状态不符的 flag，展开时再统一恢复。
        if (inPip) {
            return
        }
        if (systemBarsWanted()) {
            showSystemBars()
        } else {
            hideSystemBars()
        }
    }

    /** 该页是否显示系统栏：只有真正的投屏页（非浏览器模式）隐藏。 */
    private fun systemBarsWanted(): Boolean =
        !(page == PAGE_CAST && prefs?.browserMode() != true)

    /** 首页按「链路真实状态」重画 —— 运行与否看 [linkWanted]，不看建链线程此刻在哪一步。 */
    private fun refreshHome() {
        val h = home
        val p = prefs
        if (h == null || p == null) {
            return
        }
        h.refresh(p)
        // 标题与数值一起刷（内部按当前模式选「浏览器画面 / 投屏画面」那一套）
        updateHomeRes()
        val listen = p.connMode() == Prefs.MODE_PEER
        val hasCar = currentVendorInstalled()
        val mode = p.connMode()
        val missing = if (mode == Prefs.MODE_OPLUS) "com.oplus.ocar"
        else CarPlusLauncher.vendorName(mode)
        h.setNotice(if (listen || hasCar) null
        else "本机没找到车联 App（" + missing + "）——「" + Prefs.connModeName(mode)
                + "」模式不可用。可切换至「手动连接」，连其他品牌的手机或充当车机端。")
        val total = CHANNEL_COUNT
        val c = link?.connectedCount() ?: 0
        h.setChannels(c)
        if (!linkWanted) {
            h.setState("未连接", if (listen) "点击下方按钮开始（本机或另一台设备）"
            else "点击下方按钮开始",
                0, "开始连接", true)
        } else if (c == 0) {
            // 副标题两档都保持一行（与链路回调同款前缀），卡片高度不随文案变
            h.setState(waitTitle(), waitDetail(), 1, WAIT_ACTION, true)
        } else if (c < total) {
            h.setState("正在连接", "已就绪 $c / $total", 1, "停止等待", true)
        } else {
            // 第一帧已经上屏之后还写「正在等第一帧画面」就是假话了 —— 从投屏页
            // 返回首页时这句话会一直挂着（refreshHome 只在状态变化时才跑，帧数涨了不会
            // 触发它）。这里按已上屏帧数分两句，顺便把画面尺寸带出来。
            val framed = renderedTotal() > 0
            h.setState(
                "已连接",
                when {
                    !framed -> "正在等第一帧画面"
                    videoW > 0 && videoH > 0 -> "画面已就绪 · " + videoW + "×" + videoH
                    else -> "画面已就绪"
                },
                2, "进入投屏", true
            )
        }
    }

    /** 回前台盯「帧有没有上屏」：对端还在送帧而屏幕帧数不涨才重建整条视频链路；对端没送帧不动。 */
    private fun armResumeWatch() {
        if (quitting || page != PAGE_CAST) {
            return
        }
        val r0 = renderedTotal()
        val c0 = chunkSeen
        val session0 = if (useM3) (m3?.startedAt() ?: 0) else 0
        ui.postDelayed({
            if (quitting || page != PAGE_CAST) {
                return@postDelayed
            }
            // 这期间 Surface 已经重建、播放器也换了新会话：计数从 0 重新算，
            // 拿旧基线比只会误判一次「没出画」，再白折腾一遍。
            val engine = m3
            if (useM3 && engine != null && engine.startedAt() != session0) {
                return@postDelayed
            }
            if (renderedTotal() > r0) {
                return@postDelayed          // 有帧上屏，正常
            }
            val chunks = chunkSeen - c0
            if (chunks < 3) {
                return@postDelayed          // 对端这段时间本来就没送帧，不算卡住
            }
            AppLog.w(TAG, "Picture frozen after returning to the foreground: " + chunks
                    + " video chunks arrived but nothing was rendered; restarting the video pipeline")
            restartVideo("resume-stall")
        }, 1500)
    }

    /** 重建整条视频链路：停解码→拼帧器重新对齐→丢旧关键帧→按当前 Surface 起引擎→盯首帧。 */
    private fun restartVideo(why: String) {
        if (quitting) {
            return
        }
        stopDecoders()
        avc?.let {
            resyncFraming()
            it.clearIdr()
            it.awaitKeyframe()
        }
        val sv = surfaceView
        // 把「有没有可用的输出面」并进 if 条件：这样通过之后的 `sv` 是智能转换过的
        // 非空类型，不需要再 `sv!!.holder`。
        if (sv == null || !surfaceReady || !sv.holder.surface.isValid) {
            // 没有可用的输出面：换一块新的 SurfaceView，surfaceCreated 会自己起解码器
            rebuildSurface(why)
            return
        }
        showCurtain()
        startDecoder(sv.holder, false)
        watchFirstFrame(why)
    }

    /** 音频恒解码播放；输出设备由系统音频通道决定，应用只能提示切换（见 [AudioRouteHint]）。 */
    private fun audioPlayback(): Boolean = true

    /** 蓝牙音频提示（本地投屏和浏览器都弹）：阈值 64KB≈连续两秒有声，避免提示音误触。 */
    private fun maybeWarnTunnelAudio() {
        if (quitting || saidAudioWarn) {
            return
        }
        if (prefs?.hideAudioRouteHint() == true) {
            return                            // 已关闭该提示
        }
        if (mediaAudioBytes < 64 * 1024) {
            return
        }
        if (!resumed || isFinishing || page != PAGE_CAST) {
            pendingAudioWarn = !isFinishing
            return
        }
        saidAudioWarn = true
        val mode = currentMode()
        val route = AudioRouteHint.path(mode)
        val text = AudioRouteHint.body(mode)
        AppLog.w(TAG, "Media audio is playing (${mediaAudioBytes}B) - telling the user how to route "
                + "audio to the car Bluetooth in settings (" + text + ")")
        Ui.alert(
            this, AudioRouteHint.TITLE,
            Ui.boldTail(text, route.length),
            arrayOf("不再提醒", "知道了"),
            arrayOf<Runnable?>(
                Runnable {
                    prefs?.setHideAudioRouteHint(true)
                    AppLog.i(TAG, "User dismissed the Bluetooth audio route hint permanently")
                },
                null
            ),
            1
        )
    }

    /** 已上屏帧数；换分辨率重连后等新 IDR（约 4 秒）期间 fps 为 0，不能当低帧率证据。 */
    private fun renderedFrames(): Long =
        if (useM3) (m3?.rendered() ?: 0) else (decoder?.rendered() ?: 0)

    /** 帧率不足提示：手机端 VFR，先攒够「画面在动」采样并看满 20 秒，峰值始终 ≤30 才提示；一帧没上屏先等，第一帧后跳过预热。 */

    /** 排下一次采样；已经排过就什么都不做（见 [fpsTickPending]）。 */
    private fun scheduleFps() {
        if (fpsTickPending) {
            return
        }
        fpsTickPending = true
        ui.postDelayed({
            fpsTickPending = false
            maybeWarnFps()
        }, FPS_SAMPLE_MS)
    }

    private fun maybeWarnFps() {
        val p = prefs ?: return
        if (saidFpsWarn) {
            return
        }
        if (fps > fpsPeak) {
            fpsPeak = fps.toInt()
        }
        val now = SystemClock.uptimeMillis()
        // 未上屏不开始计时；换分辨率重连先等新 IDR（约 4 秒），再从首帧起算并跳过预热。
        if (renderedFrames() <= 0) {
            scheduleFps()
            return
        }
        if (fpsWarmUntil == 0L) {
            fpsWarmUntil = now + FPS_WARMUP_MS
            fpsObserveEnd = fpsWarmUntil + FPS_OBSERVE_MAX_MS
        }
        if (now < fpsWarmUntil) {
            scheduleFps()
            return
        }
        // 只有画面在动才算证据：VFR 静止时 0~3 帧不能判定。
        val cur = fps.toInt()
        val moving = FpsHint.isActive(cur)
        if (moving) {
            fpsActiveSamples++
        }
        // 连续低帧计数：一冲高（>30）清零，仅一直低才留证据。
        if (cur > FpsHint.MEASURED_ENOUGH) {
            fpsLowStreak = 0
            fpsLowActive = 0
        } else {
            fpsLowStreak++
            if (moving) {
                fpsLowActive++
            }
        }
        // 协商帧率（0x10008 的 field 3）。格式没到就是 0 = 「不知道」，交给判据兜底。
        val f = link?.videoFormat()?.getOrNull(2) ?: 0
        // 观测时长从预热结束起算。
        val observedMs = now - fpsWarmUntil
        // 只认看满 20 秒且峰值从未超过 30；快判捷径误判太多已停用。
        val verdict = FpsHint.decision(f, fpsPeak, fpsActiveSamples, observedMs)
        // 时间不够或画面没怎么动都不是结论，继续攒。
        if (FpsHint.isPending(verdict)) {
            if (now >= fpsObserveEnd) {
                saidFpsWarn = true
                AppLog.i(TAG, "Frame-rate hint skipped: " + FpsHint.describe(verdict)
                        + " even after " + (FPS_OBSERVE_MAX_MS / 1000) + "s"
                        + " (peak " + fpsPeak + " fps, " + fpsActiveSamples + " active samples,"
                        + " observed " + (observedMs / 1000) + "s)")
                return
            }
            scheduleFps()
            return
        }
        if (verdict != FpsHint.WARN) {
            saidFpsWarn = true
            AppLog.i(TAG, "Frame-rate hint skipped: negotiated " + f + " fps, measured peak "
                    + fpsPeak + " fps over " + fpsActiveSamples + " active samples - "
                    + FpsHint.describe(verdict))
            return
        }
        if (p.hideFpsHint()) {
            saidFpsWarn = true
            AppLog.i(TAG, "Frame-rate hint skipped: the user turned it off")
            return
        }
        if (!resumed || isFinishing || page != PAGE_CAST) {
            pendingFpsWarn = !isFinishing
            return
        }
        saidFpsWarn = true
        // 实测峰值兜底记一下档位（仅用于设置页显示，不参与提示）。
        val tier = FpsHint.tier(f, fpsPeak)
        val shown = if (tier == FpsHint.TIER_UNKNOWN) f else tier
        p.setLastFps(shown)
        // 应用读不到 Car+ 的帧率设置，也无法判断档位是否被改 —— 所以不做任何方向
        // 判断（既不区分「第几次」，也不看协商值），一条固定提示把两种建议都讲清，
        // 由使用者自行选择。日志仍写清测量依据，方便排查「为什么弹这一条」。
        val pathNote = "full window: observed " + (observedMs / 1000) + "s, "
            .plus(fpsLowStreak.toString() + " low samples in a row ("
                    + fpsLowActive + " of them moving)")
        AppLog.i(TAG, "Frame-rate hint: measured peak " + fpsPeak
                + " fps over " + fpsActiveSamples + " active samples (negotiated " + f
                + " fps, tier " + tier + ", " + pathNote
                + ") - low, showing the fixed two-way advice")
        val title = "帧率提醒"
        val body = "投屏帧率偏低（实测峰值约 " + fpsPeak + " 帧），滑动时会出现卡顿。" +
                "帧率由手机端决定，应用看不到具体档位。\n\n" +
                "建议到手机端「设置 → 显示设置 → 帧率设置」改成 60 帧；" +
                "如果已经是 60 帧还卡，说明手机性能不足，改回 30 帧会更稳定。"
        Ui.alert(
            this,
            title,
            body,
            arrayOf("不再提醒", "知道了"),
            arrayOf<Runnable?>(
                Runnable {
                    p.setHideFpsHint(true)
                    AppLog.i(TAG, "User dismissed the frame-rate hint permanently")
                },
                null
            ),
            1
        )
    }

    /** 首页「投屏画面」那一行只写分辨率不写比例（宽度不够）。 */
    private fun castResText(): String {
        val browser = prefs?.browserMode() == true
        val measured = videoKnown && videoW > 0 && videoH > 0
        val fmt = link?.videoFormat()
        val negotiated = fmt != null && fmt[0] > 0 && fmt[1] > 0
        // 没连着时一律用计划值，不用上一轮实测/协商值。
        when (ResDisplay.source(castingLive(), System.currentTimeMillis() < sizePendingUntil,
                browser, measured, negotiated)) {
            ResDisplay.SRC_MEASURED -> return videoW.toString() + "×" + videoH
            ResDisplay.SRC_NEGOTIATED -> return fmt!![0].toString() + "×" + fmt[1]
        }
        // 计划值（当前档位 + 当前屏幕 + 方向算出来的结果）。改档时刷一下这一行就对上。
        // 不加「下次」这类后缀：这一行要回答的就是「多大」，多两个字反而要多读一遍。
        val p = plannedCastSize()
        if (p[0] > 0 && p[1] > 0) {
            return p[0].toString() + "×" + p[1]
        }
        // 连屏幕都拿不到（极早期）：只能退回上一次落盘的实测值。
        val lw = prefs?.lastCastW() ?: 0
        val lh = prefs?.lastCastH() ?: 0
        if (lw > 0 && lh > 0) {
            return lw.toString() + "×" + lh
        }
        return "—"
    }

    /** 下一次连接的编码尺寸（宽,高）：优先问链路（含随车联设置档），未建链时按设置算。浏览器与投屏各存一份尺寸档。 */
    private fun sizeModePref(): Int {
        val p = prefs ?: return Prefs.SIZE_UNSET
        return if (p.browserMode()) p.browserSizeMode() else p.sizeMode()
    }

    /** 记着的「随车联设置」那一对（内存优先，其次持久化）；没有就是 `{0, 0}`。 */
    private fun knownPeerProfile(): IntArray {
        val live = link?.peerProfile() ?: intArrayOf(0, 0)
        if (live[0] > 0 && live[1] > 0) {
            return live
        }
        val p = prefs ?: return intArrayOf(0, 0)
        // 必须 peerActive：peerW/H 是历史值，只按 w/h 会把没在跟随的档位当成正在跟随。
        if (!p.peerActive()) {
            return intArrayOf(0, 0)
        }
        val w = p.peerW()
        val h = p.peerH()
        return if (w > 0 && h > 0) intArrayOf(w, h) else intArrayOf(0, 0)
    }

    /** 写回当前模式那一份尺寸档（见 [sizeModePref]）。 */
    private fun saveSizeMode(mode: Int) {
        val p = prefs ?: return
        if (p.browserMode()) {
            p.setBrowserSizeMode(mode)
        } else {
            p.setSizeMode(mode)
        }
    }

    private fun plannedCastSize(): IntArray {
        val e = link?.encodeSize()
        if (e != null && e[0] > 0 && e[1] > 0) {
            return e
        }
        val s = encodeScreenSize()
        if (s[0] <= 0 || s[1] <= 0) {
            return intArrayOf(0, 0)
        }
        // 问链路（它知道浏览器模式下默认是哪一档），链路还没建时才退回设置
        val mode = link?.sizeMode() ?: sizeModePref()
        val cap = if (mode == Prefs.SIZE_SCREEN) 0 else EncodeSize.SCALE_LONG_EDGE
        return if (cap <= 0) {
            EncodeSize.snap(s[0], s[1])
        } else {
            EncodeSize.scaleToLongEdge(s[0], s[1], cap)
        }
    }

    /** 画面尺寸或输出方式变化时刷新首页那一行及标题。 */
    private fun updateHomeRes() {
        val h = home ?: return
        // 标题恒定：这一行说的是「投出去的画面多大」，两种输出方式都成立。
        // 名字随模式变的只有「输出方式」那一行（本地投屏 / 浏览器）。
        h.setResTitle("投屏画面")
        h.setResolutions(castResText())
    }

    /** 建链线程报状态时同步首页（标题按通道数推，细节用对端原话）。 */
    private fun updateHomeState(text: String, connected: Int, total: Int) {
        val h = home
        val p = prefs
        if (h == null || p == null) {
            return
        }
        val all = total > 0 && connected >= total
        val title: String
        val action: String
        val tone: Int
        if (!linkWanted) {
            title = "已断开"
            action = "开始连接"
            tone = 0
        } else if (connected == 0) {
            title = waitTitle()
            action = WAIT_ACTION
            tone = 1
        } else if (!all) {
            title = "正在连接"
            action = "停止等待"
            tone = 1
        } else {
            title = "已连接"
            action = "进入投屏"
            tone = 2
        }
        h.setState(title, text + (if (total > 0) "　$connected/$total" else ""), tone, action, true)
        h.setChannels(connected)
        h.setResolutions(castResText())
    }

    /** 主按钮：没连 → 开始；在等 → 停；已连 → 进投屏。 */
    private fun onPrimaryAction() {
        val lk = link ?: return
        if (lk.connectedCount() >= CHANNEL_COUNT) {
            enterCast("user pressed ENTER CAST")
        } else if (!linkWanted) {
            startConnect()
        } else {
            stopConnect()
        }
    }

    /** 开始连接：立刻轮询端口→半秒后拉 Car+ 到前台→返回后自动握手进投屏。 */
    private fun startConnect(auto: Boolean = false) {
        val lk = link ?: return
        autoReceiveSession = auto
        AppLog.i(TAG, if (auto) "Auto receive started (Bluetooth: waiting for the native link)"
                      else "User pressed CONNECT")
        linkWanted = true
        carPlusOpened = false
        // 主动连接 = 新一轮协商：允许（最多一次）「学到对端档位后自动重握」，
        // 见 onPeerProfile 里那段注释。
        autoRelearnLeft = 1
        // 先全量复位：stopConnect 只断链，旧 AvcStream/关键帧/时间轴会让重连后黑屏；resetStream 换新并把计数清零。
        resetStream()
        // 上一轮已经把 0x18009 发出去了，holdVideoAck 变成 false。新一轮的握手与 Surface
        // 是两回事，必须重新压住，否则第一个 IDR 会落在「还没有 Surface」的时刻。
        lk.setHoldVideoAck(!surfaceReady)
        // 按当前方向重算尺寸；不清学到的对端档位（清了会撞手动档位弹确认框）。换方向/长按需重新谈。
        syncEncodeSize()
        showCurtain()               // 盖掉上一轮留在屏幕上的那一帧
        startSession()
        // 文案须与随后链路回调一致，避免卡片连写两遍闪一下。
        home?.setState(waitTitle(), waitDetail(), 1, WAIT_ACTION, true)
        // 自动接收只在后台等原厂把端口开出来：绝不把原厂界面顶到前台抢屏
        // （CarMode 的 `automatic` 也是这个语义 —— passive wait）。
        if (!auto) {
            ui.postDelayed({ openCarPlusIfIdle() }, CAR_PLUS_DELAY_MS)
        }
    }

    /** 还没连上就把 Car+ 叫到前台：须 linkWanted、零通道、本轮未拉过。 */
    private fun openCarPlusIfIdle() {
        if (quitting || reconnecting || carPlusOpened || !linkWanted) {
            return
        }
        // 手动连接不在这里拉 Car+：它一上来先自己找一圈（本机回环 + 网关 + 网段），
        // 真有另一台设备开着车联时，把 Car+ 顶到前台纯属多余。一圈都没找到，链路那边
        // 会走 [onNeedCarPlus] 把 Car+ 叫起来（连本机自己也要靠它）。
        if (peerMode()) {
            return
        }
        // 已经去了设置页、或者把应用切到后台了：这时候把 Car+ 顶到前台就是抢屏。
        // 等下一次回到首页再补（见 onResume / showPage）。
        if (!resumed || page != PAGE_HOME) {
            return
        }
        val lk = link
        if (lk == null || lk.connectedCount() > 0) {
            return
        }
        if (!currentVendorInstalled()) {
            return
        }
        carPlusOpened = true
        goCarPlus()
    }

    /** 停止/断开在后台线程做：半关+等对端收尾放主线程会卡几百毫秒。
     *  @param andThen 断开收尾完成后在主线程执行（切换输出方式用它接重连）。 */
    private fun stopConnect(andThen: (() -> Unit)? = null) {
        val lk = link ?: return
        linkWanted = false
        // 主动断开收掉一切后台；按 Home 回桌面不断链也不撤通知。
        KeepAliveService.stop(this)
        // 停浏览器服务与唤醒锁，否则断开后页面还能连、CPU/WiFi 锁一直拿着。
        stopBrowser()
        stopAllBackground("user stop")
        carPlusOpened = false
        showCurtain()
        home?.setState("正在断开", "等待对端完成连接收尾", 1, "请稍候", false)
        val t = Thread({
            lk.disconnect("user stop")
            ui.post {
                // 解码器必须一起停掉：Surface 会随着投屏层隐藏而销毁，
                // 留一个「挂着解码器但没有输出面」的实例在后台，下一轮起解码时
                // 就会撞上它（黑屏的另一个来源）。
                stopDecoders()
                resyncFraming()
                // 清缓存关键帧：否则重进 APP 时重放旧 IDR 吐假首帧，把界面拉回投屏页。
                avc?.clearIdr()
                videoW = 0
                videoH = 0
                videoKnown = false
                // 投屏断开 = Tesla 那个 VPN 没用了：关掉，别一直占着 VPN 槽位
                stopTeslaCompatOnDisconnect("cast stopped")
                if (page == PAGE_CAST) {
                    showPage(PAGE_HOME)
                } else {
                    refreshHome()
                }
                andThen?.invoke()
            }
        }, "carone-stop")
        t.isDaemon = true
        t.start()
    }

    /** 进投屏：通道一连上就自动进来（Surface 建好才会放行 0x18009，编码器才点火）。 */
    private fun enterCast(why: String) {
        if (page == PAGE_CAST || quitting) {
            return
        }
        // 通道全连上会走这里（合法）；首帧那条路在 onFirstFrame 已经用 CastGate
        // 拦过一次，这里再兜一道：链路没连着的假首帧/迟到回调一律不进投屏页。
        // 断开后重进 APP 时 avc 缓存 IDR 重放 → 假首帧 → 跳投屏页就是漏在这里（221557）。
        if (!castingLive() && why.startsWith("first frame")) {
            AppLog.i(TAG, "Ignore stale first frame ($why): no live channels")
            return
        }
        AppLog.i(TAG, "Entering cast page ($why)")
        showPage(PAGE_CAST)
        hint("已进入投屏　返回键可重连或退出")
        // 巡检：进投屏之后确认「Surface 在、解码器在跑」。
        // surfaceCreated 在个别时序下会迟到或干脆不来（父容器刚刚可见、Surface 还没挂上），
        // 那时解码器永远不会被启动 —— 屏幕上就是一片黑，日志里却什么都没有。
        ensureSince = 0
        ensureRebuilds = 0
        ui.postDelayed({ ensureCastVideo() }, 1200)
        ui.postDelayed({ maybeWarnResolution() }, 1400)
        ui.postDelayed({ maybeWarnFps() }, 1800)
    }

    /** 投屏页画面巡检（最多 10 秒）：Surface 未就绪换新 SurfaceView，就绪但解码器没跑则起解码器。 */
    private fun ensureCastVideo() {
        if (quitting || page != PAGE_CAST) {
            ensureSince = 0
            return
        }
        // 浏览器模式压缩帧直传、本机无解码器，保持器直接退出。
        if (browserPass()) {
            ensureSince = 0
            return
        }
        if (browserPass()) {
            ensureSince = 0
            return
        }
        val sv = surfaceView
        // holder 取成 val：`ready` 是个 Boolean，编译器没法从它反推 sv 非空，
        // 于是原来在下面写成 `sv!!.holder`。用局部 val 之后这个 `!!` 就不需要了。
        val holder = sv?.holder
        val ready = surfaceReady && holder != null && holder.surface.isValid
        val running = if (useM3) (m3?.isRunning() == true) else (decoder?.isRunning() == true)
        val now = System.currentTimeMillis()
        if (ensureSince == 0L) {
            ensureSince = now
        }
        if (!ready) {
            if (now - ensureSince > 900 && ensureRebuilds < 2 && !rebuilding) {
                ensureRebuilds++
                AppLog.w(TAG, "Cast page has no valid Surface after "
                        + (now - ensureSince) + "ms, rebuilding it (#" + ensureRebuilds + ")")
                rebuildSurface("surface-not-ready")
            }
        } else if (!running && holder != null) {
            AppLog.w(TAG, "Surface is ready but " + engineName() + " is not running, starting it now")
            startDecoder(holder, true)
            watchFirstFrame("ensure-decoder")
        }
        if (now - ensureSince < 10000) {
            ui.postDelayed({ ensureCastVideo() }, 700)
        }
    }

    /** 断开后停掉音频线程与混音等持续耗电资源；下次首帧会懒重建音频线程。 */
    private fun stopAllBackground(reason: String) {
        AppLog.i(TAG, "Stopping all background work (" + reason + ")")
        audio?.stop()
        nav?.stop()
        PlaybackWakeLock.releaseNow()
        BluetoothAutoLink.unregister(this)
    }

    /** 断开时停掉的 audio 对象仍在但 running=false 会丢帧；这里显式 start（幂等），不动已配好的回调。 */
    private fun ensureAudioThreads() {
        val au = audio
        if (au != null && !au.isRunning()) {
            au.start()
            AppLog.i(TAG, "Audio output thread restarted for the new session")
        }
        val nv = nav
        if (nv != null && !nv.isRunning()) {
            nv.start()
        }
    }

    /** 投屏页返回三选一：首页 / 重连 / 退出（顺序按轻重，退出高亮）；样式同 M3 对话框。 */
    /** 从投屏页回首页（不断链，画面继续走，随时可以再进来）。 */
    private fun backToHome() {
        if (page == PAGE_CAST) {
            showPage(PAGE_HOME)
        }
    }

    // ------------------------------------------------------------ 设置项

    private fun setAutoConnect(v: Boolean, from: String) {
        val p = prefs ?: return
        p.setAutoConnect(v)
        AppLog.i(TAG, "Auto-connect -> " + (if (v) "on" else "off") + " (" + from + ")")
        home?.refresh(p)
    }

    private fun pickOrientation(anchor: View) {
        val p = prefs ?: return
        // 方向只有横/竖两档，默认横屏；ORIENT_* 是历史存值，不能用下标当常量。
        val items = arrayOf("横屏", "竖屏")
        val cur = if (p.orientation() == Prefs.ORIENT_PORTRAIT) 1 else 0
        Ui.dropdown(this, anchor, items, cur) { idx ->
            val v = if (idx == 1) Prefs.ORIENT_PORTRAIT else Prefs.ORIENT_LANDSCAPE
            p.setOrientation(v)
            AppLog.i(TAG, "Cast orientation -> " + Prefs.orientationName(v))
            home?.refresh(p)
            settings?.refresh(p)
            if (page == PAGE_CAST) {
                applyOrientation()
            }
            // 换方向先 relearnSize 再 syncEncodeSize：不清记忆会继续报旧方向尺寸。
            link?.relearnSize()
            // 方向档直接决定 0x18007 报横的还是竖的：选完立刻把新方向
            // 算进「车机屏幕」，下次握手就用它。转屏本身会再触发一次，这里不能省：
            // 可能选完就重连，而 requestedOrientation 生效有延迟。
            syncEncodeSize()
            // 尺寸换成新方向的之后再刷一次首页：上面那次 refresh 发生在 syncEncodeSize
            // 之前，两行里的尺寸还是旧方向的。
            updateHomeRes()
        }
    }

    private fun pickFit(anchor: View) {
        val items = arrayOf("适应", "拉伸")
        Ui.dropdown(
            this, anchor, items,
            if (fitMode == TouchMap.MODE_STRETCH) 1 else 0
        ) { idx -> setFit(if (idx == 1) Prefs.FIT_STRETCH else Prefs.FIT_FIT, "settings") }
    }

    /** 首页「投屏画面」那一行选编码尺寸来源：缩放（默认，长边1920）/ 屏幕原生 / 随车联设置（历史值保留，可切回）。 */
    // ------------------------------------------------------------ 浏览器模式

    /** 车机浏览器地址用本机局域网地址（非 127.0.0.1）；排序交给 [LanAddresses]。 */
    private fun browserEntries(): List<LanAddresses.Entry> = LanAddresses.discover(this)

    private fun browserHost(): String = browserEntries().firstOrNull()?.address ?: "127.0.0.1"

    /** 地址区：展开 / 收起（点地址块或下面那行按钮都走这里）。 */
    private fun toggleAddrExpand() {
        browserUrlExpanded = !browserUrlExpanded
        refreshBrowserAddresses()
    }

    /** 通栏文字水平内边距与标题行左边缘对齐（22dp）。 */
    private fun cardTextPadH(): Int = Ui.dp(this, (Ui.PAGE_MARGIN + 4).toFloat())

    /** 一条地址：等宽、主色。 */
    private fun addrUrlView(e: LanAddresses.Entry): TextView {
        val pad = cardTextPadH()
        val v = TextView(this)
        v.setTextColor(Ui.PRIMARY)
        // 14sp：等宽字在竖屏（约 272dp 可用宽）里 15sp 会把 `https://192.168.1.23:5678`
        // 撑到折行，断开之后反而不如一行读完
        v.textSize = 14f
        v.typeface = Typeface.MONOSPACE
        v.setPadding(pad, Ui.dp(this, 12f), pad, Ui.dp(this, 2f))
        // 一律显示 http 入口（默认关自动跳转即明文直服）；显示 https 则没有这个余地。
        v.text = "http://" + e.address + ":" + browserHttpPort()
        return v
    }

    /** 地址说明顶格独立成行，不加缩进。 */
    private fun addrHintView(e: LanAddresses.Entry): TextView {
        val pad = cardTextPadH()
        val v = TextView(this)
        v.setTextColor(Ui.ON_SURFACE_VARIANT)
        v.textSize = 12f
        v.setPadding(pad, 0, pad, Ui.dp(this, 12f))
        // Tesla 那条要说明白「为什么是 http」：它不是我们偷懒，是车机进不了 https
        v.text = if (e.plain) {
            "Tesla 兼容地址（明文，无需点击证书）"
        } else {
            browserReach(e.kind) + "（" + e.iface + "）"
        }
        return v
    }

    /** 现在能当浏览器入口的地址（一块网卡都没有时退回回环）。 */
    private fun browserEntriesNow(): List<LanAddresses.Entry> =
        browserEntries().ifEmpty { listOf(LanAddresses.loopbackOnly()) }

    /** 地址行与免证书入口用同一次地址发现结果刷新，保证同一台机器同一个 IP。 */
    private fun refreshBrowserAddresses() {
        val all = browserEntriesNow()
        // 默认只给排第一的那条（与 wheelplay 的取法一致：排好序取第一个），
        // 点一下才展开其余 —— 多行会把卡片撑得很高，而多数时候第一条就通
        val base = if (browserUrlExpanded) all else all.take(1)
        // Tesla 生效时只显示固定地址，点「查看全部」才铺开局域网地址。
        val teslaOn = (prefs?.teslaCompat() ?: false) && TeslaVpnService.running
        val teslaEntry = LanAddresses.Entry(
            "热点", prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS,
            LanAddresses.Kind.HOTSPOT, true, plain = true
        )
        val shown = when {
            !teslaOn -> base
            browserUrlExpanded -> listOf(teslaEntry) + all
            else -> listOf(teslaEntry)
        }
        val list = browserAddrList
        if (list != null) {
            val key = shown.joinToString(" ") { it.address + (if (it.plain) "p" else "") } + "#" + all.size +
                    (if (browserUrlExpanded) "+" else "")
            if (key != browserAddrKey) {
                browserAddrKey = key
                list.removeAllViews()
                for ((i, e) in shown.withIndex()) {
                    if (i > 0) {
                        // 条目之间一条灰线：两三条地址挨在一起时，光换行分不清
                        // 哪句说明属于哪个 IP
                        Ui.divider(list, this)
                    }
                    list.addView(addrUrlView(e))
                    list.addView(addrHintView(e))
                }
            }
        }
        val more = browserAddrToggle
        if (more != null) {
            if (all.size > 1) {
                more.visibility = View.VISIBLE
                more.text = if (browserUrlExpanded) "收起"
                else "查看全部 " + all.size + " 个地址"
            } else {
                more.visibility = View.GONE
            }
        }
    }

    /** 网络类型能否连上：车机浏览器与本机须在同一可用局域网；Wi-Fi/网线/热点可，VPN/移动/P2P 基本不行。 */
    private fun browserReach(kind: LanAddresses.Kind): String = when (kind) {
        LanAddresses.Kind.WIFI -> "同一 Wi-Fi 下通常可用"
        LanAddresses.Kind.ETHERNET -> "同一网线下通常可用"
        LanAddresses.Kind.HOTSPOT -> "车机连本机热点时可用"
        LanAddresses.Kind.USB -> "USB 网络共享时可用（少见）"
        LanAddresses.Kind.P2P -> "Wi-Fi 直连时可用"
        LanAddresses.Kind.OTHER -> "可能无法连接"
        LanAddresses.Kind.VPN -> "通常无法连接（VPN 地址）"
        LanAddresses.Kind.CELLULAR -> "通常无法连接（移动网络）"
    }

    /** 浏览器地址按可达性排序：热点 AP 地址优先，其次 wlan，无网卡才 127.0.0.1；127.0.0.1 对另一台设备无意义。 */
    private fun browserPort(): Int = prefs?.browserPort() ?: WebBridge.DEFAULT_PORT

    private fun browserHttpPort(): Int =
        prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT

    /** 首页「输出方式」：投屏画面 / 浏览器。 */
    private fun pickOutputMode(anchor: View) {
        // 选项只留名字；首页标题两种模式都叫「投屏画面」，输出方式名字故意不同。
        val items = arrayOf("本地投屏", "浏览器")
        val cur = if (prefs?.browserMode() == true) 1 else 0
        Ui.dropdown(this, anchor, items, cur) { idx ->
            val browser = idx == 1
            if (prefs?.browserMode() == browser) {
                // 选的还是当前那个：不重启服务、也不弹框。
                // 地址在「浏览器」那一页上写着（点主页面的输出方式就能看到），
                // 这里再弹一个「已开启 + 地址」纯属重复。
                return@dropdown
            }
            // 连着时先完整断开再切再连：半断开（reconnect）不重置 linkWanted/后台/解码器，
            // 对端没回 FIN 被强杀后端口不重绑，新一轮会连不上。手动「断开→切换→重连」无此问题。
            if (castingLive()) {
                stopConnect {
                    applyOutputMode(browser)
                    startConnect()
                }
            } else {
                applyOutputMode(browser)
            }
        }
    }

    /** 应用输出方式：落盘、刷首页标签、起停浏览器服务。重连由调用方决定。 */
    private fun applyOutputMode(browser: Boolean) {
        prefs?.setBrowserMode(browser)
        AppLog.i(TAG, "Output mode -> " + (if (browser) "browser (compressed frames over WSS)"
                                           else "cast screen"))
        home?.setOutput(if (browser) "浏览器" else "本地投屏")
        syncBrowserMode()
        hint(if (browser) "已切到浏览器模式，正在重新连接…" else "已改回投屏画面，正在重新连接…")
    }

    /** 起停浏览器服务与帧泵。幂等 —— 页面切换、重连、改设置都会调它。 */
    private fun syncBrowserMode() {
        // 切过去先按新模式显示目标尺寸：重开 sizePendingUntil 窗口，让 castResText 走计划值。
        sizePendingUntil = System.currentTimeMillis() + 15000
        val want = prefs?.browserMode() == true
        if (!want) {
            // 视口尺寸只属于浏览器模式：退出时清掉，免得状态卡上还留着上一次的比例
            val hadViewport = browserFull[0] > 0
            browserFull = intArrayOf(0, 0)
            stopBrowser()
            hideBrowserOverlay()
            if (hadViewport) {
                updateBrowserStat()
            }
            // 浏览器模式下本机压根没起解码器（画面是压缩帧直传给页面的），
            // 退回投屏画面时得把它挂回来，否则本机是一块黑
            val sv = surfaceView
            if (sv != null && sv.holder.surface.isValid) {
                startDecoder(sv.holder, false)
            }
            // 退回投屏画面：尺寸档换回投屏那一套（两套分开存，见 [sizeModePref]），
            // 首页那一行也跟着换回投屏的标题与数值
            link?.setSizeMode(sizeModePref())
            syncEncodeSize()
            updateHomeRes()
            // 退出浏览器模式：车机这一路必须恢复出声（它正为浏览器静音着），
            // 音频也回到「进声卡」那条路
            audio?.tapOnly = false
            avc?.sinkWantsParams = true
            avc?.dropNonRefB = false
            syncLocalAudioMute()
            armCastExitFade()   // 切回本地投屏：按钮重新出现并淡入
            return
        }
        // 浏览器模式：音频改由网络侧直送（不走声卡），退出时恢复
        audio?.tapOnly = true
        // 浏览器路也要 AU 自带 SPS/PPS，两边喂完全相同的字节。
        avc?.sinkWantsParams = true
        // 也不送 B 图：PTS=DTS 时它们会按解码顺序显示（静态没事、一动就花）
        avc?.dropNonRefB = true
        // 浏览器全屏尺寸在退出浏览器模式时被清掉了（车机那边的窗口可能变过），
        // 切回来时先从偏好装一份 —— 不然这一瞬间「浏览器画面的分辨率」就丢了，
        // 只能拿手机屏顶上去。
        if (browserFull[0] <= 0 || browserFull[1] <= 0) {
            val bw = prefs?.browserW() ?: 0
            val bh = prefs?.browserH() ?: 0
            if (bw > 0 && bh > 0) {
                browserFull = intArrayOf(bw, bh)
            }
        }
        // 两套尺寸档分开存：切到浏览器装浏览器那套，否则报的尺寸是错的。
        link?.setSizeMode(sizeModePref())
        syncEncodeSize()
        // 首页那一行（标题 + 数值）也要跟着换：它显示的就是"当前这套会报多大"
        updateHomeRes()
        startBrowser()
        showBrowserOverlay()
        syncLocalAudioMute()
        armCastExitFade()   // 切到浏览器模式：按钮隐藏
        // 主动申请后台运行权限（忽略电池优化）：浏览器模式切后台/锁屏要靠它
        // 才不会被 Doze 冻结。每个进程只在首次进入时弹一次，拒绝后不骚扰，
        // 想再开就点主页「设 置 → 后台运行权限」。
        if (!bgPermAskedThisProcess && !isIgnoringBattery()) {
            bgPermAskedThisProcess = true
            askBackgroundRunPermission()
        }
    }

    /** 上一次把 PCM 送给浏览器的时刻（见 tap 里的停顿统计）。 */
    private var lastTapAt = 0L
    private var tapGaps = 0

    /** 浏览器音频归一化的目标格式。页面那边不再做重采样，全靠这个值。 */
    private val TAP_RATE = 48000

    /** 归一化用的状态化重采样器（对端不是 48k 立体声时才建）。 */
    private var tapRs: Resample.Stream? = null
    private var tapSrcRate = 0
    private var tapSrcCh = 0

    /** 送浏览器的 PCM 统一成 48kHz/双声道/16bit；48k 双声道直接透传，页面不再重采样。 */
    private fun tapNormalize(b: ByteArray, off: Int, len: Int): ByteArray? {
        if (len <= 0) {
            return null
        }
        val parts = audio?.format()?.split('x')
        val r = parts?.getOrNull(0)?.toIntOrNull() ?: TAP_RATE
        val c = parts?.getOrNull(1)?.toIntOrNull() ?: 2
        if (r == TAP_RATE && c == 2) {
            if (tapRs != null) {
                tapRs = null
                tapSrcRate = 0
                tapSrcCh = 0
            }
            return if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
        }
        val rs = tapRs
        if (rs == null || tapSrcRate != r || tapSrcCh != c) {
            tapRs = Resample.Stream(r, c, TAP_RATE, 2)
            tapSrcRate = r
            tapSrcCh = c
            AppLog.i(TAG, "Browser audio: " + r + "Hz/" + c + "ch -> " + TAP_RATE + "Hz/2ch")
        }
        val src = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
        val out = tapRs?.convert(src) ?: return null
        return if (out.isEmpty()) null else out
    }

    /** 车机 AudioTrack 静音判定：浏览器模式永远静音（声音只从浏览器出），静音不拆轨。 */
    private fun syncLocalAudioMute() {
        val p = prefs ?: return
        val au = audio ?: return
        au.setMuted(p.browserMode())
    }

    private fun startBrowser() {
        // 唤醒锁要在 WS 连上来之前就能拿：存 applicationContext，Activity 重建不影响。
        PlaybackWakeLock.bind(applicationContext)
        // 只有 TLS 监听（默认 5678），手机不编解码；去掉了明文 8088 通路。
        var w = web
        if (w == null) {
            val port = prefs?.browserPort() ?: WebBridge.DEFAULT_PORT
            val httpPort = prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT
            w = WebBridge(port, httpPort, object : WebBridge.Listener {
                override fun onBrowserTouch(action: Int, x: Float, y: Float) {
                    sendBrowserTouch(action, x, y)
                }

                override fun onBrowserTouch2(
                    action: Int, x1: Float, y1: Float, x2: Float, y2: Float
                ) {
                    sendBrowserTouch2(action, x1, y1, x2, y2)
                }

                override fun stateJson(): String {
                    val pic = pictureSize()
                    val up = (link?.connectedCount() ?: 0) > 0
                    // rtc 字段：1 = 这条会话正在用 WebRTC（明文 http），0 = 没在用。
                    // 老诊断脚本按它判断「有没有 WebRTC 那条路」，字段名不能改。
                    return "{\"connected\":" + (if (up) "true" else "false") +
                            ",\"w\":" + pic[0] + ",\"h\":" + pic[1] +
                            ",\"fps\":0" +
                            ",\"img\":" + (if (imagePump?.isRunning() == true) 1 else 0) +
                            ",\"clients\":" + (web?.clientCount() ?: 0) + "}"
                }

                override fun audioFormat(): IntArray {
                    // 送给浏览器的是归一化后的 48kHz/双声道/16bit。页面不再重采样。
                    return intArrayOf(TAP_RATE, 2, 16)
                }

                override fun videoRenderer(): Int = prefs?.videoRenderer() ?: Prefs.RENDER_NATIVE

                override fun canvasWebgl(): Boolean = prefs?.canvasWebgl() ?: false

                override fun onBrowserImageMode(images: Boolean) {
                    ui.post {
                        if (images) {
                            ensureImagePump()
                        } else {
                            stopImagePump()
                        }
                    }
                }

                override fun onViewport(w: Int, h: Int, full: Boolean) {
                    ui.post { noteBrowserViewport(w, h, full) }
                }

                override fun onSizeMode(scaled: Boolean) {
                    ui.post { applyBrowserSizeMode(scaled) }
                }

                override fun pictureSize(): IntArray = this@DbgActivity.pictureSize()
            })
            w.start()
            // 明文直服有两个来源：Tesla 兼容（那条链路只能明文）、
            // 或者已关闭「HTTP 自动跳转 HTTPS」。其余情况一律 307 到 https。
            w.plainServing = plainWanted()
            web = w
        }
        // 换端口后重新挂 tick：stopBrowser 会 removeCallbacks，不挂回则端口/Tesla/地址不再刷新。
        ui.removeCallbacks(browserTick)
        ui.post(browserTick)
        AppLog.i("WEB", "Browser video path: compressed frames forwarded to the page (WebCodecs)")
    }

    /** 页面报尺寸只采纳全屏那份：两档尺寸跟着它走；这里不自动重连，0x18007 不补发。 */
    private fun noteBrowserViewport(w: Int, h: Int, full: Boolean) {
        if (w <= 0 || h <= 0) {
            return
        }
        val ratio = String.format(java.util.Locale.ROOT, "%.2f", w.toDouble() / h)
        if (!full) {
            AppLog.i("WEB", "Browser viewport " + w + "x" + h + " (" + ratio
                    + ":1, not fullscreen - not used as the encoder basis)")
            return
        }
        if (browserFull[0] == w && browserFull[1] == h) {
            return
        }
        val was = browserFull
        browserFull = intArrayOf(w, h)
        // 落到偏好里：下次启动、页面还没上报之前就用它当编码基准（见启动时那一段）
        prefs?.setBrowserViewport(w, h)
        syncEncodeSize()
        updateHomeRes()
        val want = link?.encodeSize() ?: intArrayOf(0, 0)
        AppLog.i("WEB", "Browser fullscreen " + w + "x" + h + " (" + ratio
                + ":1) is now the encoder basis -> " + EncodeSize.label(want[0], want[1])
                + (if (was[0] > 0) " (was " + was[0] + "x" + was[1] + ")" else "")
                + "; takes effect on the next handshake")
    }

    /** 浏览器里换分辨率档：换档 + 重连；不用按视口临时算（手机端会压回自己档位）。先清对端档位记忆再换档。 */
    private fun applyBrowserSizeMode(scaled: Boolean) {
        val lk = link ?: return
        // 车联有手动分辨率时跟随它；按自己档位请求不会被采纳，还会弹点不动的确认框。
        val peer = knownPeerProfile()
        if (peer[0] > 0 && peer[1] > 0) {
            prefs?.setPeerProfile(peer[0], peer[1])
            lk.setPeerProfile(peer[0], peer[1])
            lk.setSizeMode(Prefs.SIZE_UNSET)
            prefs?.setBrowserSizeMode(Prefs.SIZE_UNSET)
            syncEncodeSize()
            val got = lk.encodeSize()
            updateHomeRes()
            AppLog.i("WEB", "Browser asked for the " + (if (scaled) "scaled" else "screen")
                    + " size mode, but the peer has its own profile "
                    + peer[0] + "x" + peer[1] + " -> following it; 0x18007 will ask for "
                    + got[0] + "x" + got[1])
            val what = "随车联设置（" + got[0] + "×" + got[1] + "）"
            if (castingLive() || lk.connectedCount() > 0) {
                // 同 [pickResolution]：「随车联设置」也是先补发，不重连
                applyNewEncodeSize("车联已设定分辨率，已切到" + what)
            } else {
                hint("车联已设定分辨率，已切到" + what + "，下次连接生效")
            }
            return
        }
        val mode = if (scaled) Prefs.SIZE_SCALED else Prefs.SIZE_SCREEN
        prefs?.setPeerProfile(0, 0)
        lk.relearnSize()
        lk.setSizeMode(mode)
        prefs?.setBrowserSizeMode(mode)
        syncEncodeSize()
        val got = lk.encodeSize()
        updateHomeRes()
        val name = if (scaled) "缩放分辨率" else "屏幕分辨率"
        AppLog.i("WEB", "Browser asked for the " + (if (scaled) "scaled" else "screen")
                + " size mode -> " + got[0] + "x" + got[1])
        if (castingLive() || lk.connectedCount() > 0) {
            // 同 [pickResolution]：补发 0x18007 让它当场换，不重连。
            // 页面那边会收到新 SPS（`pushVideoConfig`），自己重建解码器，1 秒内就出画。
            applyNewEncodeSize("已切到" + name + "（" + got[0] + "×" + got[1] + "）")
        } else {
            hint("已切到" + name + "，下次连接生效")
        }
    }


    /** 明文页面要图片：先起本机解码到 ImagePump，再建泵；没有解码器泵压不出东西。 */
    private fun ensureImagePump(): ImagePump? {
        val cur = imagePump
        if (cur != null && cur.isRunning()) {
            return cur
        }
        val pic = pictureSize()
        if (pic[0] <= 0 || pic[1] <= 0) {
            AppLog.w("IMG", "Picture size unknown yet, cannot start the image pump")
            return null
        }
        val fps = prefs?.browserImageFps() ?: 15
        val q = prefs?.browserImageQuality() ?: 70
        val pump = ImagePump(pic[0], pic[1], fps, q) { jpeg, w, h -> web?.pushImage(jpeg, w, h) ?: false }
        if (!pump.start()) {
            AppLog.w("IMG", "Cannot start the image pump")
            return null
        }
        imagePump = pump
        decoder?.setCodecConfig(avc?.sps(), avc?.pps())
        decoder?.stallWatch = false
        val surf = pump.surface()
        if (surf == null) {
            AppLog.w("IMG", "The image pump gave no surface")
            stopImagePump()
            return null
        }
        decoder?.start(surf)
        decodeForImages = true
        AppLog.i("IMG", "Local decoder -> image pump (" + pic[0] + "x" + pic[1]
                + " @ " + fps + "fps, q" + q + ")")
        return pump
    }

    private fun stopImagePump() {
        val p = imagePump
        imagePump = null
        decodeForImages = false
        if (p != null) {
            // 先停解码器再拆泵：反过来会往已 release 的 Surface 写，抛 IllegalStateException。
            stopDecoders()
            p.stop()
        }
    }

    private fun stopBrowser() {
        stopImagePump()
        web?.stop()
        web = null
        ui.removeCallbacks(browserTick)
    }

    /** 浏览器触摸→车联触摸，坐标按画面尺寸换算。双指一条消息带两个坐标：action 用 Android 原值（261/262/2），第二组坐标填 pointerx/pointery。 */
    private fun sendBrowserTouch2(action: Int, x1: Float, y1: Float, x2: Float, y2: Float) {
        val lk = link ?: return
        if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
            return
        }
        val pic = pictureSize()
        if (pic[0] <= 0 || pic[1] <= 0) {
            return
        }
        fun cx(v: Float): Int = (v * pic[0]).toInt().coerceIn(0, pic[0] - 1)
        fun cy(v: Float): Int = (v * pic[1]).toInt().coerceIn(0, pic[1] - 1)
        val ok = lk.sendTouch(CarlifeTouch.MSG_ACTION,
                CarlifeTouch.actionBody(action, cx(x1), cy(y1), cx(x2), cy(y2)))
        if (!ok) {
            touchFail++
            if (touchFail <= 3) {
                AppLog.w("WEB", "TOUCH channel is not connected, two-finger gesture dropped")
            }
            return
        }
        touchSent++
        if (action != CarlifeTouch.ACTION_MOVE || touchSent % 20 == 0L) {
            AppLog.i("WEB", "Browser two-finger action=" + action
                    + " p0=(" + cx(x1) + "," + cy(y1) + ") p1=(" + cx(x2) + "," + cy(y2) + ")")
        }
    }

    private fun sendBrowserTouch(action: Int, x: Float, y: Float) {
        val lk = link ?: return
        // 页面那边已经把坐标夹到 0..1；这里再挡一道 NaN —— 老浏览器在某些事件上
        // 拿不到 clientX，算出来是 NaN，toInt() 会变成 0，手指就跳到左上角
        if (x.isNaN() || y.isNaN()) {
            return
        }
        val pic = pictureSize()
        if (pic[0] <= 0 || pic[1] <= 0) {
            return
        }
        val px = (x * pic[0]).toInt().coerceIn(0, pic[0] - 1)
        val py = (y * pic[1]).toInt().coerceIn(0, pic[1] - 1)
        val code = when (action) {
            0 -> MotionEvent.ACTION_DOWN
            1 -> MotionEvent.ACTION_UP
            else -> MotionEvent.ACTION_MOVE
        }
        val ok = lk.sendTouch(CarlifeTouch.MSG_ACTION, CarlifeTouch.actionBody(code, px, py))
        // 移动每 16ms 一条，每 30 条汇总一行日志，避免淹掉。
        if (code == MotionEvent.ACTION_MOVE) {
            pageMoves++
            if (pageMoves % 30 == 0) {
                AppLog.i("WEB", "Browser drag: " + pageMoves + " moves so far, at ("
                        + px + "," + py + ")" + (if (ok) "" else " - send failed"))
            }
            return
        }
        if (code != MotionEvent.ACTION_MOVE) {
            AppLog.i("WEB", "Browser touch " + (if (code == MotionEvent.ACTION_DOWN) "DOWN" else "UP")
                    + " at (" + px + "," + py + ") of " + pic[0] + "x" + pic[1]
                    + (if (ok) "" else " - send failed"))
        }
    }

    private fun buildBrowserOverlay(): View {
        // 浏览器模式本机屏是页面（去哪儿打开），按首页 Coui 版式；FrameLayout 容纳滚动内容+底部按钮，inset 加在这一层。
        val page = FrameLayout(this)
        page.background = Ui.pageBg(this)
        // 真 edge-to-edge：状态栏透明、内容延伸到状态栏区域（字能透过）。
        padBrowserEdgeToEdge(page)

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_ALWAYS
        scroll.isVerticalScrollBarEnabled = false
        scroll.clipToPadding = false
        page.addView(
            scroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(this, Ui.PAGE_MARGIN.toFloat())
        body.setPadding(padH, Ui.dp(this, 8f), padH, Ui.dp(this, 24f))
        scroll.addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))
        // 初始顶部间距 = 状态栏高度 + 8dp（和首页一样），加在滚动内容上，上滑可透过。
        padBrowserBodyTop(body, padH, 8f, 24f)
        body.addView(Ui.pageHeader(this, "浏览器模式", "在车机的浏览器里打开下面的地址"))

        // ------------------------------------------------ 连接状态
        val stat = Ui.card(this)
        val connRow = Ui.row(this, "浏览器连接", null, "0 个", false)
        browserStatText = connRow.value
        stat.addView(connRow.view)
        Ui.divider(stat, this)
        val pathRow = Ui.row(this, "画面通路", null, "—", false)
        browserPathText = pathRow.value
        stat.addView(pathRow.view)
        val statLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        statLp.topMargin = Ui.dp(this, 2f)
        body.addView(stat, statLp)

        // ------------------------------------------------ 地址
        Ui.section(body, this, "地 址")
        val addr = Ui.card(this)
        // 地址用竖排列表：每条地址+独立说明行+灰线分隔，不用多行 TextView。
        val list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        // 点地址块就展开 / 收起（子项都不 clickable，事件会冒到这一层）
        list.setOnClickListener { toggleAddrExpand() }
        browserAddrList = list
        addr.addView(list, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        // 「查看全部 N 个地址 / 收起」：比地址弱一档的颜色，别抢地址本身
        val more = TextView(this)
        more.setTextColor(Ui.ON_SURFACE_VARIANT)
        more.textSize = 13f
        val textPadH = cardTextPadH()
        more.setPadding(textPadH, Ui.dp(this, 10f), textPadH, Ui.dp(this, 12f))
        more.isClickable = true
        more.isFocusable = true
        more.background = Ui.ripple(0, 0f, this)
        more.setOnClickListener { toggleAddrExpand() }
        more.visibility = View.GONE
        browserAddrToggle = more
        addr.addView(more)
        // HTTP 自动跳转 HTTPS：它讲的就是上面这串 http 地址
        // 能不能直接打开，和证书说明放一起最好找。默认关 —— 明文开箱即用，
        // 想要更好的性能再自己打开走 https。Tesla 下会被 refreshTeslaRow 强制关+置灰。
        Ui.divider(addr, this)
        val redRow = Ui.switchRow(
            this, "HTTP 自动跳转 HTTPS", "明文直连，无需额外配置",
            prefs?.httpRedirect() ?: false
        ) { _, checked ->
            if (teslaActive()) {
                notifyUser("Tesla 兼容要用明文访问，先关掉它再改这一项")
                httpRedirectRow?.toggle?.setChecked(false, false)
            } else {
                prefs?.setHttpRedirect(checked)
                applyPlainServing()
            }
        }
        httpRedirectRow = redRow
        addr.addView(redRow.view)
        Ui.divider(addr, this)
        val cert = TextView(this)
        cert.setTextColor(Ui.ON_SURFACE_VARIANT)
        cert.textSize = 12f
        cert.setLineSpacing(Ui.dp(this, 3f).toFloat(), 1f)
        cert.setPadding(textPadH, Ui.dp(this, 12f), textPadH, Ui.dp(this, 14f))
        cert.text = "HTTPS 画面更流畅；首次打开需点「高级 → 继续前往」，部分车机不支持。\n"
            .plus("画面卡顿时，可到「设置」调低投屏分辨率。\n")
            .plus("地址无法打开：请先确认车机与本机处于同一 Wi-Fi，"
                    + "或车机已连接本机热点。")
        addr.addView(cert)
        val addrLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        addrLp.topMargin = Ui.dp(this, 2f)
        body.addView(addr, addrLp)

        // 虚拟地址与渲染方案放同一张卡，中间一条 divider。
        Ui.section(body, this, "车机适配")
        val tesla = Ui.card(this)
        // 通栏说明沿用地址卡那份 textPadH（22dp），整页所有卡里的文字左边缘一致。
        val tRow = Ui.switchRow(
            this, "Tesla 兼容", null, prefs?.teslaCompat() ?: false
        ) { _, checked ->
            prefs?.setTeslaCompat(checked)
            applyTeslaCompat()
        }
        teslaRowSwitch = tRow.toggle
        tesla.addView(tRow.view)
        Ui.divider(tesla, this)
        val tAddr = TextView(this)
        tAddr.setTextColor(Ui.ON_SURFACE_VARIANT)
        tAddr.textSize = 12f
        tAddr.setLineSpacing(Ui.dp(this, 3f).toFloat(), 1f)
        tAddr.setPadding(textPadH, Ui.dp(this, 12f), textPadH, Ui.dp(this, 12f))
        teslaSubText = tAddr
        tesla.addView(tAddr)

        // 「授权或重试」：divider + 行打包成一个整体，没生效时才露出来。
        // applyTeslaCompat 每次都会调 VpnService.prepare —— 已授权就直接 start，
        // 授权被撤就重新弹系统框，所以这一行同时承担「授权」和「重试」两个动作。
        val retryWrap = LinearLayout(this)
        retryWrap.orientation = LinearLayout.VERTICAL
        Ui.divider(retryWrap, this)
        val retryClick = TextView(this)
        retryClick.setTextColor(Ui.PRIMARY)
        retryClick.textSize = 13f
        retryClick.isClickable = true
        retryClick.isFocusable = true
        retryClick.setPadding(textPadH, Ui.dp(this, 12f), textPadH, Ui.dp(this, 12f))
        retryClick.background = Ui.ripple(0, 0f, this)
        retryClick.text = "授权或重试 ›"
        retryClick.setOnClickListener { applyTeslaCompat() }
        retryWrap.addView(retryClick)
        retryWrap.visibility = View.GONE
        teslaRetryWrap = retryWrap
        tesla.addView(retryWrap)

        // 热点那一跳做成可点的：很多人找不到「个人热点」在哪一级菜单里
        Ui.divider(tesla, this)
        val hotspot = TextView(this)
        hotspot.setTextColor(Ui.PRIMARY)
        hotspot.textSize = 13f
        hotspot.isClickable = true
        hotspot.isFocusable = true
        hotspot.setPadding(textPadH, Ui.dp(this, 12f), textPadH, Ui.dp(this, 12f))
        hotspot.background = Ui.ripple(0, 0f, this)
        hotspot.text = "打开个人热点设置 ›"
        hotspot.setOnClickListener { openHotspotSettings() }
        tesla.addView(hotspot)

        // 渲染方案绕开车机遮挡/暂停 <video>（蔚来、理想等）；RND 在 H3 握手无条件下发。
        Ui.divider(tesla, this)
        val renderRow = Ui.row(
            this, "渲染方案", null,
            Prefs.videoRendererName(prefs?.videoRenderer() ?: Prefs.RENDER_NATIVE),
            true, picker = true
        ) { v -> pickVideoRenderer(v) }
        videoRendererRow = renderRow
        tesla.addView(renderRow.view)
        Ui.divider(tesla, this)
        val renderDesc = TextView(this)
        renderDesc.setTextColor(Ui.ON_SURFACE_VARIANT)
        renderDesc.textSize = 12f
        renderDesc.setLineSpacing(Ui.dp(this, 3f).toFloat(), 1f)
        renderDesc.setPadding(textPadH, Ui.dp(this, 2f), textPadH, Ui.dp(this, 12f))
        renderDesc.text = "蔚来、理想等车机行车时会遮挡或暂停画面，画面卡顿时可切换为画布方案。"
        tesla.addView(renderDesc)

        // 自动接收不做开关（vivo/荣耀默认开）；画布后端 WebGL 快但个别车机花屏，2D 稳，原生视频方案下置灰。
        Ui.divider(tesla, this)
        val webglRow = Ui.switchRow(
            this, "画布 WebGL 渲染", null,
            prefs?.canvasWebgl() ?: false
        ) { _, checked ->
            prefs?.setCanvasWebgl(checked)
            notifyUser("画布后端已切到「" + (if (checked) "WebGL" else "2D")
                    + "」，刷新车机上的页面后生效")
        }
        canvasWebglRow = webglRow
        tesla.addView(webglRow.view)
        refreshCanvasWebglRow()

        val teslaLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        teslaLp.topMargin = Ui.dp(this, 2f)
        body.addView(tesla, teslaLp)

        // 端口/Tesla 地址等搬到「更多设置」子页，浏览器主页一屏看完。
        Ui.section(body, this, "设 置")
        val moreCard = Ui.card(this)
        // 「后台运行权限」设置按钮：点击弹「忽略电池优化」系统框（和进入浏览器
        // 模式时主动申请的是同一个）。右侧显示当前状态，权限被拒后可从这里重试。
        val bgRow = Ui.row(this, "后台运行权限", null,
                if (isIgnoringBattery()) "已允许" else "未开启 · 点击设置",
                true, false) { askBackgroundRunPermission(fromUser = true) }
        backgroundRunRow = bgRow
        moreCard.addView(bgRow.view)
        Ui.divider(moreCard, this)
        // 进入型行：右侧画 `›`（不是选择型的上下箭头），且不写灰色说明 ——
        // 子页就那几项，写一行说明反而把「里面有什么」说窄了。
        val moreRow = Ui.row(this, "更多设置", null, null, true, false) { openBrowserSettings() }
        moreCard.addView(moreRow.view)
        val moreLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        moreLp.topMargin = Ui.dp(this, 2f)
        body.addView(moreCard, moreLp)

        // 先把那一行文字填好，别等第一次 tick（1 秒后才刷）
        refreshTeslaRow()
        refreshBackgroundRow()
        return page
    }

    /** 浏览器「更多设置」子页：端口、Tesla 访问地址；独立一页盖在主页上，inset 自己处理。 */
    private fun buildBrowserSettings(): View {
        val page = FrameLayout(this)
        page.background = Ui.pageBg(this)
        padBrowserEdgeToEdge(page)

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_ALWAYS
        scroll.isVerticalScrollBarEnabled = false
        scroll.clipToPadding = false
        page.addView(
            scroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(this, Ui.PAGE_MARGIN.toFloat())
        body.setPadding(padH, Ui.dp(this, 8f), padH, Ui.dp(this, 24f))
        scroll.addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))
        padBrowserBodyTop(body, padH, 8f, 24f)

        // 返回靠侧滑手势 / 系统返回键（见 backFollowable 与 handleBack），不再放
        // 左上角那行蓝色「‹ 返回浏览器模式」—— 占地方又和整个 App 的返回约定不一致。
        body.addView(Ui.pageHeader(this, "更多设置", "端口、访问方式"))

        // ------------------------------------------------ 端口
        Ui.section(body, this, "端 口")
        val ports = Ui.card(this)
        // 两个端口分开：https 一个、明文一个。同一个口既认 TLS 又认明文只能靠
        // 「读首字节再分流」，那条路要自己包 TLS（试过 SSLEngine，真机必挂）。
        // HTTP 在前、HTTPS 在后：车机浏览器 / Tesla 用的都是明文那个口。
        val plainPortRow = Ui.row(
            this, "HTTP 端口", null,
            "" + (prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT), true, false
        ) { askBrowserPort(https = false) }
        browserHttpPortRow = plainPortRow
        ports.addView(plainPortRow.view)
        Ui.divider(ports, this)
        val portRow = Ui.row(
            this, "HTTPS 端口", null, "" + (prefs?.browserPort() ?: WebBridge.DEFAULT_PORT),
            true, false
        ) { askBrowserPort(https = true) }
        browserPortRow = portRow
        ports.addView(portRow.view)
        // HTTP 自动跳转 HTTPS 在浏览器主页「地址」卡 ——
        // 它决定地址卡里那串 http 能不能打开，和证书说明放一起更好找。
        val portsLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        portsLp.topMargin = Ui.dp(this, 2f)
        body.addView(ports, portsLp)

        // ------------------------------------------------ 车机适配
        Ui.section(body, this, "车机适配")
        val tesla = Ui.card(this)
        // 有的车机认别的地址，或者 6.6.6.6 在自家网络里已被占用。
        // 这一行的动作是「弹输入框」而不是「上下挑」，所以用进入型 `›`。
        val addrRow = Ui.row(
            this, "Tesla 兼容地址", null,
            prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS, true, false
        ) { askTeslaAddress() }
        teslaAddrRow = addrRow
        tesla.addView(addrRow.view)

        // 渲染方案放在主页「车机适配」组（画面不动时第一时间要找它），不放这里。

        val teslaLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        teslaLp.topMargin = Ui.dp(this, 2f)
        body.addView(tesla, teslaLp)

        return page
    }

    /** 弹出「渲染方案」三选一。档位与名字都从 Prefs 来，改一处即可。 */
    private fun pickVideoRenderer(anchor: View) {
        val values = intArrayOf(
            Prefs.RENDER_NATIVE, Prefs.RENDER_VIDEO_CANVAS, Prefs.RENDER_TRACK_CANVAS
        )
        val items = Array(values.size) { Prefs.videoRendererName(values[it]) }
        Ui.dropdown(this, anchor, items, prefs?.videoRenderer() ?: Prefs.RENDER_NATIVE) { idx ->
            val v = values[idx]
            prefs?.setVideoRenderer(v)
            videoRendererRow?.value?.text = Prefs.videoRendererName(v)
            refreshCanvasWebglRow()
            AppLog.i(TAG, "Video renderer -> " + Prefs.videoRendererName(v))
            notifyUser("渲染方案已切到「" + Prefs.videoRendererName(v)
                    + "」，刷新车机上的页面后生效")
        }
    }

    /** 原生视频方案下画布后端开关没意义 —— 置灰，但保留勾选值。 */
    private fun refreshCanvasWebglRow() {
        val row = canvasWebglRow ?: return
        val canvasMode = (prefs?.videoRenderer() ?: Prefs.RENDER_NATIVE) != Prefs.RENDER_NATIVE
        row.view?.alpha = if (canvasMode) 1f else 0.45f
        row.toggle?.isEnabled = canvasMode
    }

    /** 打开浏览器设置子页：盖在主页之上，返回键优先关它。 */
    private fun openBrowserSettings() {
        val layer = castLayer as? ViewGroup ?: return
        var v = browserSettingsOverlay
        if (v == null) {
            v = buildBrowserSettings()
            browserSettingsOverlay = v
            layer.addView(
                v, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH)
            )
        }
        // 先透明：新建的子页这一帧还没量过，推入动画要等它量完才能拍图。
        // 原来直接 VISIBLE，等待的那 32ms 里整页硬闪出来，和首页推入动画不一致。
        // 用 alpha 而不是 INVISIBLE，是因为返回逻辑按 visibility 判断子页是否开着。
        v.alpha = 0f
        v.visibility = View.VISIBLE
        v.requestApplyInsets()
        v.post {
            if (v.paddingTop == 0) {
                applyBrowserPageInsets(v)
            }
        }
        // 子页里的地址 / 端口是刚建好的，先按当前值刷一遍。
        // 直接复用 refreshTeslaRow：它本来就负责刷新这些引用，别另写一份漂移的逻辑。
        refreshTeslaRow()
        // 和首页进浏览器同一套推入动画；返回那套 beginBackFollow 已经按
        // backFromSettings 分流，两条路观感一致。
        enterSettingsAnimated()
    }

    /** 关掉设置子页，回到浏览器主页。 */
    private fun closeBrowserSettings() {
        browserSettingsOverlay?.visibility = View.GONE
    }

    private fun browserSettingsOpen(): Boolean =
        browserSettingsOverlay?.visibility == View.VISIBLE

    private fun showBrowserOverlay() {
        val layer = castLayer as? ViewGroup ?: return
        var ov = browserOverlay
        if (ov == null) {
            // 新建主页时地址列表一律从「只显示一条」起步：清掉展开状态和重建 key，
            // 否则上一次的展开会跟着新卡片一起回来（需要手动点一次「收起」）。
            browserUrlExpanded = false
            browserAddrKey = ""
            ov = buildBrowserOverlay()
            browserOverlay = ov
            layer.addView(ov, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        }
        ov.visibility = View.VISIBLE
        // 新挂的子树要主动 requestApplyInsets，否则文字跑到状态栏上面。
        ov.requestApplyInsets()
        ov.post {
            // 兜底：真拿不到回调（个别 ROM 上 addView 之后不重派发），直接问窗口要一次
            if (ov.paddingTop == 0) {
                applyBrowserPageInsets(ov)
            }
        }
        // 顶栏提到最前，否则状态卡盖住调试按钮。
        topArea?.bringToFront()
        // 提示胶囊也提到页面之上，并抬高底距 —— 底下那排按钮会把它压住、挡住
        raiseHintForBrowserPage(true)
        refreshBrowserAddresses()
        ui.removeCallbacks(browserTick)
        ui.post(browserTick)
    }

    /** 浏览器页真 edge-to-edge：顶部不 pad，底部导航条与左右刘海让开；与首页 padForSystemBars 不同。 */
    private fun padBrowserEdgeToEdge(v: View) {
        v.setOnApplyWindowInsetsListener { view, insets ->
            val i = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            view.setPadding(i.left, 0, i.right, i.bottom)
            insets
        }
    }

    /**
     * 滚动内容顶部间距加在 body 上（随内容滚走），不能加在 ScrollView 上。
     * @param baseTopDp 叠加在状态栏高度上的留白（8dp）
     */
    private fun padBrowserBodyTop(body: View, padH: Int, baseTopDp: Float, bottomDp: Float) {
        val base = Ui.dp(this, baseTopDp)
        val bottom = Ui.dp(this, bottomDp)
        body.setOnApplyWindowInsetsListener { v, insets ->
            val top = insets.getInsets(WindowInsets.Type.systemBars()).top + base
            v.setPadding(padH, top, padH, bottom)
            insets
        }
        // 新子树可能拿不到首次派发：直接用窗口当前 inset 兜底设一次。
        body.post {
            val ins = root?.rootWindowInsets
            if (ins != null && body.paddingTop <= base) {
                val top = ins.getInsets(WindowInsets.Type.systemBars()).top + base
                body.setPadding(padH, top, padH, bottom)
            }
        }
    }

    /** [showBrowserOverlay] 的兜底：新子树没收到首次 inset 派发时直接问窗口要一次。 */
    private fun applyBrowserPageInsets(v: View) {
        val ins = root?.rootWindowInsets ?: return
        val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        if (i.top == 0 && i.bottom == 0 && i.left == 0 && i.right == 0) {
            return
        }
        // 浏览器页顶部不 pad：内容延伸到状态栏区域。底部/左右照常让开。
        v.setPadding(i.left, 0, i.right, i.bottom)
    }

    /** 进浏览器页之前拍下的首页（切页之后它就 GONE 了，拍不到）。 */
    private var enterHomeBmp: Bitmap? = null

    /** 进入动画等布局的那一帧（只等一次，避免自己咬自己）。 */
    private var enterAnimWaiting = false

    /** 「主页 → 更多设置」进入动画等布局的那一帧，和首页进浏览器那套分开记。 */
    private var enterSettingsAnimWaiting = false

    /** 把一块 View 画成位图；拿不到（没量过 / 抛异常）就 null。 */
    private fun snapshotOf(v: View?): Bitmap? {
        if (v == null || v.width <= 0 || v.height <= 0) {
            return null
        }
        return try {
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(b))
            b
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 进入型转场：top 从右推入、底页左退变暗，用截图实现以免动层级。
     * @param top 要进来的页
     * @param bottomBmp 底页截图
     * @param bottomReal 底页真身（动画期间藏起）
     */
    private fun playEnterAnim(
        top: View, topBmp: Bitmap?, bottomBmp: Bitmap?, bottomReal: View?
    ) {
        val r = root as? FrameLayout ?: return
        val w = (if (r.width > 0) r.width else resources.displayMetrics.widthPixels).toFloat()
        val page = topBmp ?: snapshotOf(top)
        if (page == null) {
            // 拿不到位图（极少见）：只让这一页推进来，功能不受影响
            bottomBmp?.let { if (!it.isRecycled) it.recycle() }
            top.translationX = w
            top.post {
                top.animate().translationX(0f).setDuration(380)
                    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f)).start()
            }
            return
        }
        // 真页面先藏起来，屏幕上只留截图在演
        top.visibility = View.INVISIBLE
        // 底页截图没拍到时别藏真身，否则底下直接露出黑屏（闪一下）
        if (bottomBmp != null) {
            bottomReal?.visibility = View.INVISIBLE
        }

        val bottomShot = ImageView(this)
        bottomShot.scaleType = ImageView.ScaleType.FIT_XY
        if (bottomBmp != null) {
            bottomShot.setImageBitmap(bottomBmp)
            r.addView(
                bottomShot, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        // 压暗层：跟着底页一起"由亮到暗"（返回时是反过来）
        val dim = View(this)
        dim.setBackgroundColor(Color.BLACK)
        dim.alpha = 0f
        r.addView(
            dim, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        val pageShot = ImageView(this)
        pageShot.scaleType = ImageView.ScaleType.FIT_XY
        pageShot.setImageBitmap(page)
        r.addView(
            pageShot, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val va = android.animation.ValueAnimator.ofFloat(0f, 1f)
        va.duration = 380L
        va.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        va.addUpdateListener { a ->
            val p = a.animatedValue as Float
            // 这一页从右侧滑到位
            pageShot.translationX = w * (1f - p)
            // 底页往左退、同时暗下去 —— 和侧滑返回的 revealHome 完全对称
            bottomShot.translationX = -0.22f * w * p
            val sc = 1f - 0.06f * p
            bottomShot.scaleX = sc
            bottomShot.scaleY = sc
            dim.alpha = 0.45f * p
        }
        va.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                r.removeView(pageShot)
                r.removeView(dim)
                r.removeView(bottomShot)
                page.recycle()
                bottomBmp?.let { if (!it.isRecycled) it.recycle() }
                bottomReal?.visibility = View.VISIBLE
                top.translationX = 0f
                top.visibility = View.VISIBLE
            }
        })
        va.start()
    }

    /** 进浏览器页：底页是首页，截图须在切页前拍好。 */
    private fun enterBrowserPageAnimated() {
        val ov = browserOverlay ?: return
        if (ov.width <= 0) {
            // 刚 addView 上去、还没量过（第一次进浏览器模式就是这样）：
            // 等一帧再来。只等一次，避免一直重排时死循环。
            if (!enterAnimWaiting) {
                enterAnimWaiting = true
                ui.postDelayed({
                    enterAnimWaiting = false
                    enterBrowserPageAnimated()
                }, 32)
            }
            return
        }
        val home = enterHomeBmp
        enterHomeBmp = null
        playEnterAnim(ov, snapshotOf(ov), home, null)
    }

    /** 进「更多设置」子页：同推入动画，底页现拍截图并藏起真身；首帧等布局量过再拍。 */
    private fun enterSettingsAnimated() {
        val ov = browserSettingsOverlay ?: return
        if (ov.width <= 0) {
            if (!enterSettingsAnimWaiting) {
                enterSettingsAnimWaiting = true
                ui.postDelayed({
                    enterSettingsAnimWaiting = false
                    enterSettingsAnimated()
                }, 32)
            }
            return
        }
        ov.alpha = 1f
        val top = snapshotOf(ov)
        val bottom = snapshotOf(browserOverlay)
        playEnterAnim(ov, top, bottom, browserOverlay)
    }

    private fun hideBrowserOverlay() {
        browserOverlay?.visibility = View.GONE
        // 子页盖在它上面：主页收起时子页也得跟着收，否则留一层空白页挡着
        closeBrowserSettings()
        raiseHintForBrowserPage(false)
        ui.removeCallbacks(browserTick)
    }

    /** 浏览器页提示胶囊抬到页面之上并提高底距，避免被页面和按钮盖住。 */
    private fun raiseHintForBrowserPage(on: Boolean) {
        val h = hint ?: return
        val lp = h.layoutParams as? FrameLayout.LayoutParams ?: return
        val want = dp(if (on) 40 else 26)
        if (lp.bottomMargin != want) {
            lp.bottomMargin = want
            h.layoutParams = lp
        }
        if (on) {
            h.bringToFront()
        }
    }

    /** 状态卡两行：连接数与通路；不显示帧数等诊断数据。 */
    private fun updateBrowserStat() {
        val w = web ?: return
        val n = w.clientCount()
        val tail = if (w.audioClients() > 0) " · 声音" else ""
        browserStatText?.text = if (n <= 0) "无连接" else n.toString() + " 个"
        browserPathText?.text = if (n <= 0) "—" else "压缩帧直传" + tail
    }

    private var browserTicks = 0
    private var pageAudioLogged = 0L

    private val browserTick = object : Runnable {
        override fun run() {
            updateBrowserStat()
            // 有页面在要图但泵没起来（比如它先发了 IMG、而那时还没有 SPS）：
            // 每秒补一次，别让页面一直黑着
            if (web?.hasImageClients() == true) {
                val p = imagePump
                if (p == null || !p.isRunning()) {
                    ensureImagePump()
                }
            }
            // 有页面在要图但泵没起来（比如它先发了 IMG、而那时还没有 SPS）：
            // 每秒补一次，别让页面一直黑着
            if (web?.hasImageClients() == true) {
                val p = imagePump
                if (p == null || !p.isRunning()) {
                    ensureImagePump()
                }
            }
            // 每秒兜一次静音状态：切模式、改「本机音频」都可能绕开 syncBrowserMode
            syncLocalAudioMute()
            // 每 5 秒报一次「送去浏览器多少音频字节」「几路在放」：
            // 排查「浏览器没声音」时，靠这行区分「没送出去」和「送了但页面没放」
            browserTicks++
            if (browserTicks % 5 == 0 || pageAudioLogged == 0L) {
                if (pageAudioBytes != pageAudioLogged) {
                    pageAudioLogged = pageAudioBytes
                    AppLog.i("WEB", "Audio to browser: " + (pageAudioBytes / 1024) + "KB sent, "
                            + (web?.audioClients() ?: 0) + " page(s) playing")
                }
            }
            // 地址每秒跟着刷新：热点是随时开关的，地址变了要立刻反映出来，
            // 否则照着旧地址打不开，会被误以为服务挂了。
            refreshTeslaRow()
            val before = browserAddrKey
            refreshBrowserAddresses()
            if (browserAddrKey != before) {
                AppLog.i("WEB", "Browser address -> " + browserAddrKey)
            }
            ui.postDelayed(this, 1000)
        }
    }

    /** 对端实际编了多大：SPS 优先，其次 `0x10008`；0,0 = 还不知道。 */
    private fun actualStreamSize(): IntArray {
        if (videoKnown && videoW > 0 && videoH > 0) {
            return intArrayOf(videoW, videoH)
        }
        val fmt = link?.videoFormat()
        if (fmt != null && fmt.size >= 2 && fmt[0] > 0 && fmt[1] > 0) {
            return intArrayOf(fmt[0], fmt[1])
        }
        return intArrayOf(0, 0)
    }

    /** 补发 0x18007 让对端立刻按新尺寸重建编码器（不重连）；5 秒后流尺寸没变则退回重连。 */
    private fun applyNewEncodeSize(note: String) {
        val lk = link ?: return
        // 先打尺寸待定标记再 updateHomeRes：那行靠它决定显示目标值还是实测值。
        sizePendingUntil = System.currentTimeMillis() + 10000
        syncEncodeSize()
        updateHomeRes()
        val target = lk.encodeSize()
        val before = actualStreamSize()
        if (before[0] > 0 && before[0] == target[0] && before[1] == target[1]) {
            // 流的尺寸本来就是目标值（例如切回「随车联设置」，对端一直在按它编）：
            // 不用惊动对端，一次补发都省了。
            AppLog.i(TAG, "Size switch: the stream is already " + target[0] + "x" + target[1]
                    + ", nothing to resend")
            sizePendingUntil = 0
            updateHomeRes()
            hint(note)
            return
        }
        // 上次已经证明它对补发没反应：直接重连，别再白等一轮判据。
        if (peerIgnoresResend) {
            AppLog.i(TAG, "Size switch: this peer ignored the resend before, reconnecting directly")
            hint(note + "，正在重新连接…")
            reconnect()
            return
        }
        val gen = ++sizeApplyGen
        if (!lk.resendEncoderSize()) {
            // 发不出去（会话已经断了）：这一行退回真实情况，别挂着目标值
            sizePendingUntil = 0
            updateHomeRes()
            hint(note + "，下一次连接生效")
            return
        }
        hint(note + "，正在切换…")
        AppLog.i(TAG, "Size switch: asked for " + target[0] + "x" + target[1]
                + " (stream was " + before[0] + "x" + before[1] + "), no reconnect needed")
        ui.postDelayed({
            if (gen != sizeApplyGen) {
                return@postDelayed
            }
            val now = actualStreamSize()
            val changed = now[0] > 0 && (now[0] != before[0] || now[1] != before[1])
            if (changed) {
                AppLog.i(TAG, "Encoder size switch took: " + now[0] + "x" + now[1]
                        + " (asked " + target[0] + "x" + target[1] + ")")
                // 到位了：这一行改回显示真实尺寸（对端可能夹过）。
                sizePendingUntil = 0
                updateHomeRes()
                return@postDelayed
            }
            AppLog.w(TAG, "The peer ignored the new size " + target[0] + "x" + target[1]
                    + " (stream still " + now[0] + "x" + now[1] + "), falling back to a reconnect"
                    + " - future size changes will reconnect directly")
            peerIgnoresResend = true
            sizePendingUntil = 0
            reconnect()
        }, 2500)
    }

    private fun pickResolution(anchor: View) {
        val lk = link ?: return
        val s = encodeScreenSize()
        // 当前正在跟随的那一对（内存）；空 = 现在按屏幕尺寸报
        val live = lk.peerProfile()
        // 记着的历史档位（持久化，只在学到新档位时被覆盖）
        val pw = prefs?.peerW() ?: 0
        val ph = prefs?.peerH() ?: 0
        val kw = if (pw > 0) pw else live[0]
        val kh = if (ph > 0) ph else live[1]
        val known = kw > 0 && kh > 0
        val screenItem = if (s[0] > 0) {
            "屏幕分辨率（" + s[0] + "×" + s[1] + "）"
        } else {
            "屏幕分辨率"
        }
        val scaledItem = if (s[0] > 0) {
            val sc = EncodeSize.scaleToLongEdge(s[0], s[1], Prefs.SCALE_LONG_EDGE)
            "缩放分辨率（" + sc[0] + "×" + sc[1] + "）"
        } else {
            "缩放分辨率"
        }
        val peerItem = if (known) {
            "随车联设置（" + kw + "×" + kh + "）"
        } else {
            "随车联设置（尚未学习到）"
        }
        // 顺序 = 默认在前：0 缩放（默认） / 1 屏幕 / 2 随车联设置
        val items = arrayOf(scaledItem, screenItem, peerItem)
        val cur = when {
            live[0] > 0 -> 2
            lk.sizeMode() == Prefs.SIZE_SCALED -> 0
            else -> 1
        }
        Ui.dropdown(this, anchor, items, cur) { idx ->
            if (idx == 2) {
                if (!known) {
                    hint("尚未学习到车联的设置 —— 请先连接一次；当对端不接受本应用上报的尺寸时，将自动记录。")
                    return@dropdown
                }
                // 切回「跟随」：把记着的那一对重新装进链路，并按它重谈一次。
                prefs?.setPeerProfile(kw, kh)
                lk.setPeerProfile(kw, kh)
                syncEncodeSize()
                AppLog.i(TAG, "Resolution source -> peer profile " + kw + "x" + kh
                        + (if (live[0] > 0) ", it was already the active one"
                           else ", back from the screen size"))
                // 首页那一行立刻对上：否则显示的是上一轮的尺寸，像没生效
                updateHomeRes()
                if (castingLive() || lk.connectedCount() > 0) {
                    // 同样不重连：目标尺寸就是车联自己的档位，补发一次 0x18007 它就会
                    // 按这个尺寸编（当前流若是别的档，几秒内就换过来）。
                    applyNewEncodeSize("已改成随车联设置（" + kw + "×" + kh + "）")
                } else {
                    hint("已改成随车联设置（" + kw + "×" + kh + "），下一次连接生效")
                }
                return@dropdown
            }
            // 前两项（0 缩放 / 1 屏幕）：先停止随车联设置（历史值留着，随时能选回来），再定尺寸档。
            val wantMode = if (idx == 0) Prefs.SIZE_SCALED else Prefs.SIZE_SCREEN
            val modeName = if (wantMode == Prefs.SIZE_SCALED) "缩放分辨率" else "屏幕分辨率"
            lk.relearnSize()
            // 再显式落一次「不跟随」：万一内存里本来就没有档位，relearnSize 的
            // 回调语义在某些时序下不足以覆盖持久化那一份。
            prefs?.setPeerProfile(0, 0)
            saveSizeMode(wantMode)
            lk.setSizeMode(wantMode)
            syncEncodeSize()
            val now = castingLive() || lk.connectedCount() > 0
            val got = lk.encodeSize()
            val what = modeName + "（" + got[0] + "×" + got[1] + "）"
            AppLog.i(TAG, "Resolution source -> "
                    + (if (wantMode == Prefs.SIZE_SCALED) "scaled" else "screen")
                    + " (" + s[0] + "x" + s[1] + " -> " + got[0] + "x" + got[1] + "), "
                    + (if (now) "renegotiating now" else "next connect")
                    + (if (known) ", stopped following the peer profile " + kw + "x" + kh
                       else ""))
            // 首页那一行立刻换成新尺寸（见 [castResText] 的「下次」分支）
            updateHomeRes()
            if (now) {
                // 不重连，直接补发 0x18007；对端不理才退回重连。
                applyNewEncodeSize("已改成" + what)
            } else {
                hint("已改成" + what + "，下一次连接生效")
            }
        }
    }

    /** 主题：跟随系统 / 亮色 / 暗色。 */
    private fun pickTheme(anchor: View) {
        val items = arrayOf("跟随系统", "亮色", "暗色")
        Ui.dropdown(this, anchor, items, prefs?.themeMode() ?: Prefs.THEME_AUTO) { idx ->
            applyThemeMode(idx)
        }
    }

    /** 名字不能叫 setTheme（与 Activity.setTheme 重名，Kotlin 会要求 override）。 */
    private fun applyThemeMode(mode: Int) {
        val p = prefs ?: return
        if (p.themeMode() == mode) {
            return
        }
        p.setThemeMode(mode)
        AppLog.i(TAG, "Theme -> " + Prefs.themeName(mode) + ", rebuilding the UI in place (fade)")
        // 颜色构造 View 时读取，换色板须重建界面；留在当前页并交叉淡出。
        Ui.applyTheme(this, mode)
        Ui.applyDynamicColor(this)
        rebuildUi(fade = true)
    }

    /**
     * 重建整个界面（换主题/深浅色）：先摘旧 SurfaceView 回调，避免其 surfaceDestroyed 打乱新状态。
     * @param fade true=交叉淡出旧界面截图
     */
    private fun rebuildUi(fade: Boolean = false) {
        // 重建后补回当前页：buildUi 末尾 showPage 时 Pager 还没量宽，落位要等下一帧。
        val keep = page
        val old = surfaceView
        val cb = surfaceCallback
        if (old != null && cb != null) {
            try {
                old.holder.removeCallback(cb)
            } catch (ignored: Throwable) {
            }
        }
        // 快照须在 buildUi 之前画：重建后 root 已是新色板。
        val snap = if (fade) snapshot() else null
        surfaceReady = false
        buildUi()
        if (keep != PAGE_HOME) {
            showPage(keep)
            // 布局落定之后补两次（一次「下一帧」、一次 60ms 后兜底），把 scrollX 真正
            // 挪到那一页。`page == keep` 是防止这几十毫秒内被手动切走。
            root?.post { if (page == keep) showPage(keep) }
            root?.postDelayed({ if (page == keep) showPage(keep) }, 60)
        }
        if (snap != null) {
            fadeOutSnapshot(snap)
        }
    }

    /** 把当前界面画成位图用于换主题淡出；SurfaceView 不在画布里（投屏页会是黑的），画不出返回 null。 */
    private fun snapshot(): Bitmap? {
        val r = root ?: return null
        if (r.width <= 0 || r.height <= 0) {
            return null
        }
        return try {
            val bmp = Bitmap.createBitmap(r.width, r.height, Bitmap.Config.ARGB_8888)
            r.draw(Canvas(bmp))
            bmp
        } catch (t: Throwable) {
            AppLog.w(TAG, "Theme fade: snapshot failed, switching colours without the animation")
            null
        }
    }

    /** 旧界面那张图压在最上面淡出（新界面已经在它下面了）。 */
    private fun fadeOutSnapshot(snap: Bitmap) {
        val r = root ?: return
        val v = ImageView(this)
        v.scaleType = ImageView.ScaleType.FIT_XY
        v.setImageBitmap(snap)
        r.addView(
            v, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // 和底栏翻页同一条曲线（M3 的「标准缓动」），换色不抢戏。
        v.animate().alpha(0f)
            .setDuration(THEME_FADE_MS)
            .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
            .withEndAction {
                r.removeView(v)
                snap.recycle()
            }
            .start()
    }

    private fun setFit(v: Int, from: String) {
        val p = prefs ?: return
        fitMode = if (v == Prefs.FIT_STRETCH) TouchMap.MODE_STRETCH else TouchMap.MODE_FIT
        p.setFit(v)
        fitBtn?.text = if (fitMode == TouchMap.MODE_STRETCH) "显示:拉伸" else "显示:适应"
        // 换了适配方式就重新允许提示（只开闸，不立刻弹）。
        saidResWarn = false
        home?.refresh(p)
        settings?.refresh(p)
        // 换适配方式必须 force：从「适应」切到「拉伸」时，画面层的参数确实变了；
        // 但反过来在比例恰好相等的屏上参数可能一模一样 —— 那种情况下缓冲区同样
        // 得重新对齐一次，否则「点了拉伸却没变化」。
        applyLayerSize(force = true)
        AppLog.i(TAG, "Fit mode -> " + Prefs.fitName(v) + " (" + from + ")")
    }

    /** 解码方式选择：本地 MediaCodec 最跟手（默认），media3 更顺但慢半拍；改了立刻生效，只重建解码器不重连。 */
    private fun pickDecoder(anchor: View) {
        val items = arrayOf("本地解码", "Media3解码")
        Ui.dropdown(this, anchor, items, prefs?.decoder() ?: Prefs.DECODER_LOCAL) { idx -> setDecoder(idx) }
    }

    private fun setDecoder(v: Int) {
        val p = prefs ?: return
        val wantM3 = v == Prefs.DECODER_M3
        if (wantM3 && !M3Deps.ok()) {
            notifyUser("Media3 依赖不完整，将使用本地解码：" + M3Deps.missing())
            p.setDecoder(Prefs.DECODER_LOCAL)
            settings?.refresh(p)
            return
        }
        p.setDecoder(v)
        AppLog.i(TAG, "Decoder -> " + Prefs.decoderName(v))
        settings?.refresh(p)
        if (wantM3 == useM3) {
            return
        }
        switchEngine()          // 里面会重建解码器并把新值写回设置
        if (page != PAGE_CAST) {
            notifyUser("解码方式已切到 " + Prefs.decoderName(v) + "，下次投屏按这个走")
        }
    }

    private fun pickConnMode(anchor: View) {
        // 档位与名字都从 Prefs 来：以后加品牌只动 Prefs，这里不用再对「下标 → 常量」
        val modes = Prefs.connModes()
        val items = Array(modes.size) { Prefs.connModeName(modes[it]) }
        val cur = modes.indexOf(prefs?.connMode() ?: Prefs.MODE_OPLUS).coerceAtLeast(0)
        Ui.dropdown(this, anchor, items, cur) { idx ->
            applyConnMode(modes.getOrElse(idx) { Prefs.MODE_OPLUS })
        }
    }

    /** 切换连接方式：建链方向相反，正在连的必须拆掉重来。手动档需提示打开车联并选无线连接（本机充当车机端）。 */
    private fun applyConnMode(v: Int) {
        val p = prefs ?: return
        if (p.connMode() == v) {
            return
        }
        p.setConnMode(v)
        val peer = v == Prefs.MODE_PEER
        link?.setPeerMode(peer)
        link?.setPeerHint(if (peer) LanPeers.gateway(this) else null)
        settings?.refresh(p)
        // 日志只写英文档位名（`oplus` / `manual`）：界面文案会随品牌调整，锚点不能跟着变
        AppLog.i(TAG, "Connection mode -> " + Prefs.connModeTag(v)
                + (if (peer) " (look for a CarLife phone side: this device or another one)"
        else " (launch the built-in Car+ and connect to its local ports)"))
        if (peer) {
            Ui.alert(
                this,
                "已切换到手动连接",
                MANUAL_MODE_BODY,
                arrayOf("知道了"),
                null,
                0
            )
        } else {
            alert("已切到「" + Prefs.connModeName(v) + "」：将启动车联 App 后连接本机端口")
        }
        maybeRegisterAutoLink()
        if (linkWanted) {
            reconnectImpl(false)
        }
    }

    private fun setDebugMode(v: Boolean) {
        val p = prefs ?: return
        p.setDebug(v)
        // 调试模式只在设置里手动打开，打开后保持；它不再控制日志（日志一直记）。
        AppLog.i(TAG, "Debug mode -> " + (if (v) "on" else "off"))
        applyDebugVisibility()
        armCastExitFade()   // 开调试用调试栏的退出、关掉则恢复右上角常驻按钮
        home?.refresh(p)
        if (!v) {
            hideLog()               // 关掉调试就连面板带 ticker 一起收（ticker 会自己判可见性）
            // 关掉调试就立刻收掉还挂在屏幕上的那条提示 —— 否则它会赖到下一次
            // hideHint 到点（最长 6 秒）才消失，看起来像关不掉。
            ui.removeCallbacks(hideHint)
            hint?.visibility = View.GONE
            syncBackCallback()      // 幂等：回调只注册一次，这里确保挂着
        }
        // 顶部那块（HUD + 按钮）消失/出现都会让投屏层的布局重算一次，
        // 而 Surface 的缓冲区不一定会跟着变 —— 「连上之后关闭调试模式，画面就不全屏了」
        // 就是这一下。这里强制重摆一次，一帧后再补一次。
        if (page == PAGE_CAST) {
            applyLayerSize(force = true)
            ui.postDelayed({ applyLayerSize(force = true) }, 120)
        }
    }

    private fun applyDebugVisibility() {
        val d = prefs?.debug() == true
        hud?.visibility = if (d) View.VISIBLE else View.GONE
        castBar?.visibility = if (d) View.VISIBLE else View.GONE
        if (d) {
            // 打开调试那一刻，HUD 的位移可能是上一轮留下的（比如上一轮在竖屏下让过位）。
            // 先归零，再在布局完成后重新判断该不该让 —— 两个方向都重来一遍。
            hud?.animate()?.cancel()
            hud?.translationY = 0f
            topRetry = false
            syncTopArea()
            ui.post { syncTopArea() }
            ui.postDelayed({ syncTopArea() }, 200)
        }
    }

    /** HUD 与按钮块都贴顶：横屏并排、竖屏按钮折行时让到 HUD 下面；让位用 topMargin（热区按实际位置算）。 */
    /** 退出按钮淡入时机：仅本机投屏页显示，进入时 0.28、3 秒后升到 0.6。 */
    private fun armCastExitFade() {
        val btn = castExitBtn ?: return
        ui.removeCallbacks(castExitFade)
        val localCast = page == PAGE_CAST && prefs?.browserMode() != true
                && prefs?.debug() != true && prefs?.showCastExit() != false
        btn.visibility = if (localCast) View.VISIBLE else View.GONE
        if (!localCast) {
            btn.alpha = 1f
            return
        }
        btn.alpha = 0.22f
        ui.postDelayed(castExitFade, 3000)
    }

    private val castExitFade = Runnable {
        castExitBtn?.animate()?.alpha(0.5f)?.setDuration(400)?.start()
    }

    private fun syncTopArea() {
        val area = topArea ?: return
        val hd = hud ?: return
        val bar = castBar ?: return

        // 布局宽高为 0 时补一次下一帧重算，只补一次。
        if (area.width <= 0 || bar.width <= 0) {
            if (!topRetry) {
                topRetry = true
                ui.post {
                    topRetry = false
                    syncTopArea()
                }
            }
            return
        }

        // 调试关掉时两块都 GONE，顶栏不该占高度
        if (bar.visibility != View.VISIBLE || hd.visibility != View.VISIBLE) {
            if (area.minimumHeight != 0) {
                area.minimumHeight = 0
            }
            if (hd.translationY != 0f) {
                hd.animate().cancel()
                hd.translationY = 0f
            }
            val lp0 = bar.layoutParams as? FrameLayout.LayoutParams
            if (lp0 != null && lp0.topMargin != 0) {
                lp0.topMargin = 0
                bar.layoutParams = lp0
            }
            return
        }

        // 横屏按宽度给 HUD 限宽折行，避免按钮刷新后 HUD 被误判碰撞下移。
        if (area.width >= dp(600)) {
            val cap = area.width - bar.width - dp(12)
            if (cap > 0 && hd.maxWidth != cap) {
                hd.maxWidth = cap
            }
            if (hd.translationY != 0f) {
                hd.animate().cancel()
                hd.animate().translationY(0f).setDuration(140)
                    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                    .start()
            }
            if (area.minimumHeight != bar.height) {
                area.minimumHeight = bar.height
            }
            // 横屏并排，按钮块回顶（从竖屏旋过来时可能还带着 margin）
            val lp0 = bar.layoutParams as? FrameLayout.LayoutParams
            if (lp0 != null && lp0.topMargin != 0) {
                lp0.topMargin = 0
                bar.layoutParams = lp0
            }
            return
        }

        // 竖屏：HUD 钉死在第一行（translationY 恒 0），按钮块整体退到它下面。
        val clash = hd.width + bar.width + dp(12) > area.width
        val barTop = if (clash) hd.height + dp(4) else 0
        if (hd.translationY != 0f) {
            hd.animate().cancel()
            hd.animate().translationY(0f).setDuration(140)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
        }

        // 顶栏高度要跟着撑开装下两行，否则竖屏参数被裁。
        val need = if (clash) bar.height + hd.height + dp(4) else bar.height
        if (area.minimumHeight != need) {
            area.minimumHeight = need
        }

        // 按钮块退到 HUD 下面。走 topMargin：值没变就不动，不会和
        // addOnLayoutChangeListener → syncTopArea 绕成回环。
        val lp = bar.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.topMargin != barTop) {
            lp.topMargin = barTop
            bar.layoutParams = lp
        }
    }

    /** 投屏比例与手机不一致时按宽高比说明一次（像素几乎总不同）；勾「不再提醒」写进设置。 */
    private fun maybeWarnResolution() {
        val p = prefs
        if (saidResWarn || !videoKnown || videoW <= 0 || videoH <= 0 || p == null) {
            return
        }
        if (p.hideResHint()) {
            return
        }
        // 浏览器模式不弹比例提示：那是页面顶端提示的职责。
        if (browserPass()) {
            AppLog.i(TAG, "Aspect: browser mode, the page shows its own hint")
            return
        }
        // 后台不许弹（BadTokenException）；记下来，等回到前台再弹
        if (!resumed || isFinishing) {
            pendingResWarn = !isFinishing
            return
        }
        val scr = screenSize()
        if (scr[0] <= 0 || scr[1] <= 0) {
            return
        }
        saidResWarn = true
        // 手机分辨率显示顺序跟随投屏方向。
        val landscape = videoW >= videoH
        val s0 = if (landscape) max(scr[0], scr[1]) else min(scr[0], scr[1])
        val s1 = if (landscape) min(scr[0], scr[1]) else max(scr[0], scr[1])
        val castRatio = max(videoW, videoH).toDouble() / min(videoW, videoH)
        val phoneRatio = max(scr[0], scr[1]).toDouble() / min(scr[0], scr[1])
        val diff = abs(castRatio - phoneRatio) / phoneRatio
        AppLog.i(TAG, "Aspect: cast " + videoW + "x" + videoH + " ("
                + ratioText(videoW, videoH) + ") | screen " + s0 + "x" + s1 + " ("
                + ratioText(s0, s1) + ") | difference " + (diff * 100).roundToInt() + "%")
        if (diff < 0.03) {
            return
        }
        val stretch = fitMode == TouchMap.MODE_STRETCH
        val body = "投屏 " + videoW + "×" + videoH + "（" + ratioText(videoW, videoH) + "）\n"
            .plus("手机 " + s0 + "×" + s1 + "（" + ratioText(s0, s1) + "）\n\n")
            .plus("两者比例不同，画面会" + (if (stretch) "被拉伸变形" else "留下黑边") + "。")
            .plus("可以随时在设置里改「画面适配」。")
        // 「保持当前」是默认动作，filled 放最右。
        Ui.alert(
            this, "投屏比例和手机不一致", body,
            arrayOf(
                "不再提醒",
                if (stretch) "改成适应" else "改成拉伸",
                if (stretch) "保持拉伸" else "保持适应"
            ),
            arrayOf<Runnable?>(
                Runnable {
                    p.setHideResHint(true)
                    AppLog.i(TAG, "User dismissed the resolution hint permanently")
                },
                Runnable {
                    // 「改成…」只切适配方式，不写 hideResHint；只有「不再提醒」才永久关闭。
                    AppLog.i(TAG, "User changed fit mode from the resolution hint")
                    setFit(if (stretch) Prefs.FIT_FIT else Prefs.FIT_STRETCH, "resolution hint")
                },
                null
            ),
            2
        )
    }

    /** 16:9 这种形式（约简到最接近的常见比例，只为了好读）。 */
    private fun ratioText(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) {
            return "?"
        }
        val a = max(w, h)
        val b = min(w, h)
        val g = gcd(a, b)
        val x = a / g
        val y = b / g
        if (x > 40 || y > 40) {                 // 1280x718 这种约不出好看的整数
            return String.format(Locale.ROOT, "%.2f:1", a / b.toDouble())
        }
        return "$x:$y"
    }

    private fun gcd(a0: Int, b0: Int): Int {
        var a = a0
        var b = b0
        while (b != 0) {
            val t = a % b
            a = b
            b = t
        }
        return if (a == 0) 1 else a
    }

    private fun screenSize(): IntArray {
        return try {
            val dm = android.util.DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(dm)
            intArrayOf(dm.widthPixels, dm.heightPixels)
        } catch (e: Throwable) {
            intArrayOf(0, 0)
        }
    }

    /** 写入 0x18007 的车机屏幕尺寸：取物理长/短边并按方向档排序（横屏长边作宽，竖屏短边作宽），只影响下一次握手。onCreate 早期方向未定，getRealMetrics 给的是自然方向。 */
    private fun encodeScreenSize(): IntArray {
        // 浏览器模式下车机屏幕就是浏览器全屏：两档尺寸都跟着它，方向不重排。
        val bf = browserFull
        if (prefs?.browserMode() == true && bf[0] > 0 && bf[1] > 0) {
            return EncodeSize.fit(bf[0], bf[1])
        }
        val scr = screenSize()
        if (scr[0] <= 0 || scr[1] <= 0) {
            return scr
        }
        val longSide = maxOf(scr[0], scr[1])
        val shortSide = minOf(scr[0], scr[1])
        val portrait = prefs?.orientation() == Prefs.ORIENT_PORTRAIT
        return if (portrait) intArrayOf(shortSide, longSide) else intArrayOf(longSide, shortSide)
    }

    /** 把当前方向算出来的尺寸交给链路（只影响下一次握手）。 */
    private fun syncEncodeSize() {
        val lk = link ?: return
        val s = encodeScreenSize()
        if (s[0] > 0 && s[1] > 0) {
            lk.setCarScreen(s[0], s[1])
        }
    }

    /** 画面尺寸来源：SPS > 0x10008 协商值 > 请求值。Car+ 弹确认框时一帧不发，只看 SPS 会导致触摸死锁；画面层/PiP/触摸必须共用同一份。 */
    private fun pictureSize(): IntArray {
        if (videoKnown && videoW > 0 && videoH > 0) {
            return intArrayOf(videoW, videoH)
        }
        val fmt = link?.videoFormat()
        if (fmt != null && fmt.size >= 2 && fmt[0] > 0 && fmt[1] > 0) {
            return intArrayOf(fmt[0], fmt[1])
        }
        val req = link?.encodeSize()
        if (req != null && req[0] > 0 && req[1] > 0) {
            return intArrayOf(req[0], req[1])
        }
        return intArrayOf(0, 0)
    }

    /** 投屏页胶囊按钮用 Button（要按状态改文案）；底色字色写死，不跟主题（浮在视频上，跟主题会看不见）。 */
    private fun smallButton(text: String, l: View.OnClickListener): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 12f
        b.isAllCaps = false
        b.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        b.setTextColor(ON_VIDEO_TEXT)
        b.minWidth = 0
        b.minimumWidth = 0
        b.minHeight = 0
        b.minimumHeight = 0
        b.setIncludeFontPadding(false)
        b.setPadding(dp(12), 0, dp(12), 0)
        b.background = Ui.pillBg(CONTAINER_TONAL, dp(34), 0x1FFFFFFF, this)
        b.stateListAnimator = null
        b.setOnClickListener(l)
        return b
    }

    private fun smallLp(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34))
        lp.setMargins(dp(4), 0, dp(4), 0)
        return lp
    }

    /** 日志面板按钮比 smallButton 小一号（11sp/8dp），给四颗按钮和标题腾宽度。 */
    private fun panelButton(text: String, l: View.OnClickListener): Button {
        val b = smallButton(text, l)
        b.textSize = 11f
        b.setPadding(dp(8), 0, dp(8), 0)
        return b
    }

    /**
     * 把画面层摆到正确位置大小：适应=等比内接，拉伸=铺满。
     * @param force 跳过早退强制重下发（首帧缓冲区可能还是旧尺寸）；容器尺寸变化也重下，另有 healLayerSize 巡检
     */
    private fun applyLayerSize(force: Boolean = false) {
        val sv = surfaceView
        // 用投屏层算尺寸，不是整页：首页/设置页是另外两层，不参与画面摆放
        val r = castLayer
        if (sv == null || r == null || r.width == 0 || r.height == 0) {
            return
        }
        val pic = pictureSize()
        val vw = if (pic[0] > 0) pic[0] else 16
        val vh = if (pic[1] > 0) pic[1] else 9
        val size = TouchMap.layerSize(r.width, r.height, vw, vh, fitMode)
        val cur = sv.layoutParams
        // 容器尺寸变了也必须重下：只比「参数是否等于目标值」的话，容器一变
        // 目标值就跟着变，看起来是自洽的 —— 但真机上出现过「参数对、Surface 缓冲区
        // 还停在旧尺寸」，于是画面缩在一角。容器尺寸是这条路径上唯一可靠的触发器。
        val parentChanged = r.width != layerParentW || r.height != layerParentH
        if (!force && !parentChanged && cur != null
            && cur.width == size[0] && cur.height == size[1]
        ) {
            return         // 尺寸没变就别再 requestLayout —— 会和 surfaceChanged 打成回环
        }
        layerParentW = r.width
        layerParentH = r.height
        sv.layoutParams = FrameLayout.LayoutParams(size[0], size[1], Gravity.CENTER)
    }

    /** 上一次成功摆画面时投屏层的尺寸（用来发现「容器变了但参数没重下」）。 */
    private var layerParentW = 0
    private var layerParentH = 0

    /** 上一次「画面自愈」的时间戳，用来节流（见 [healLayerSize]）。 */
    private var lastHealAt = 0L

    /** 上一次「窗口没铺满 → 重收系统栏」的时间戳，同样用来节流。 */
    private var lastWindowFixAt = 0L

    /** 画面层自愈巡检（每 500ms）：比对 View 实际尺寸与期望，不一致就强制重下发；覆盖关调试/首连/从设置回来没铺满。 */
    private fun healLayerSize() {
        if (page != PAGE_CAST || quitting) {
            return
        }
        val sv = surfaceView ?: return
        val r = castLayer ?: return
        if (r.width <= 0 || r.height <= 0 || sv.width <= 0 || sv.height <= 0) {
            return
        }

        // 先看「窗口本身是不是整屏」：投屏层比屏幕小，说明窗口被系统缩过（系统栏没藏住、
        // 或者从别的页面回来时窗口尺寸没恢复）。这种情况怎么摆 Surface 都补不上黑边，
        // 得把系统栏再收一次。只在明显差一截时才动（20px 容差防圆角/取整抖动）。
        val scr = screenSize()
        if (scr[0] > 0 && scr[1] > 0
            && (r.width + 20 < scr[0] || r.height + 20 < scr[1])
        ) {
            val now0 = System.currentTimeMillis()
            if (now0 - lastWindowFixAt >= 2000) {
                lastWindowFixAt = now0
                AppLog.w(TAG, "Cast layer is " + r.width + "x" + r.height
                        + " but the screen is " + scr[0] + "x" + scr[1]
                        + " — re-hiding the system bars")
                syncSystemBars()
            }
        }

        val pic = pictureSize()
        val vw = if (pic[0] > 0) pic[0] else 16
        val vh = if (pic[1] > 0) pic[1] else 9
        val want = TouchMap.layerSize(r.width, r.height, vw, vh, fitMode)
        val lp = sv.layoutParams
        val paramsBad = lp == null || lp.width != want[0] || lp.height != want[1]
        val laidBad = sv.width != want[0] || sv.height != want[1]
        if (!paramsBad && !laidBad) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastHealAt < 1000) {
            return                 // 刚重下过，等布局跑完再看，别和 surfaceChanged 打成回环
        }
        lastHealAt = now
        AppLog.w(TAG, "Picture layer is " + sv.width + "x" + sv.height
                + " but should be " + want[0] + "x" + want[1]
                + " (container " + r.width + "x" + r.height
                + ", screen " + scr[0] + "x" + scr[1] + ", fit "
                + (if (fitMode == TouchMap.MODE_STRETCH) "stretch" else "fit") + ") — reapplying")
        applyLayerSize(force = true)
    }

    // ------------------------------------------------------------ 黑幕

    /** 盖住上一轮的画面（SurfaceView 的像素不随视图消失，只能拿东西遮）。 */
    private fun showCurtain() {
        val c = curtain ?: return
        c.animate().cancel()
        c.alpha = 1f
        c.visibility = View.VISIBLE
    }

    /** 真正的第一帧上屏了才撤 —— 短淡出，避免「黑 → 画面」硬切。 */
    private fun hideCurtain() {
        val c = curtain ?: return
        if (c.visibility != View.VISIBLE) {
            return
        }
        c.animate().cancel()
        c.animate().alpha(0f).setDuration(120).withEndAction {
            if (c.alpha < 0.05f) {
                c.visibility = View.GONE
                c.alpha = 1f
            }
        }.start()
    }

    // ------------------------------------------------------------ 按钮

    private fun goCarPlus() {
        lastCarPlusNudge = System.currentTimeMillis()
        val mode = currentMode()
        if (mode == Prefs.MODE_PEER) {
            return
        }
        if (needsManualTap(mode)) {
            goVendorLink(mode)
            return
        }
        // ---------------- OPPO / 一加 / 真我：原逻辑，一个字不改 ----------------
        if (!CarPlusLauncher.hasCarPlus(this)) {
            notifyUser("本机没有 Car+（com.oplus.ocar），该方式不可用")
            return
        }
        // 先压住点火开关：接下来 Surface 会被销毁（但仅当还没握手；已握手时压不住任何东西）
        link?.let { if (!it.videoStarted()) it.setHoldVideoAck(true) }
        if (CarPlusLauncher.launch(this)) {
            // 拉起 Car+ 不等于端口起来，用 hint 提示去点一次连接；不再弹窗。
            hint("请在 Car+ 界面点击一次「连接」，然后按返回键切回本应用")
        } else {
            notifyUser("启动 Car+ 失败，详情请查看日志")
        }
    }

    /** 小米/vivo 拉起后端口不会立刻起来，须在互联界面点连接；用 toast 明确提醒这一步。 */
    private fun goVendorLink(mode: Int) {
        val name = CarPlusLauncher.vendorName(mode)
        if (!CarPlusLauncher.hasVendor(this, mode)) {
            notifyUser("本机没有找到「" + name + "」，请先在系统设置中安装/开启")
            return
        }
        link?.let { if (!it.videoStarted()) it.setHoldVideoAck(true) }
        if (CarPlusLauncher.launchVendor(this, mode)) {
            toast("已打开" + name + "，请在其界面点击「连接 / 开始投屏」，然后返回本应用")
            pushKeepAlive("等待连接", "请在" + name + "中点击一次「连接」", busy = true)
        } else {
            notifyUser("拉起" + name + "失败，请点击设置中的「去设置」手动开启")
        }
    }

    /**
     * 断开前补 UP：对端靠 UP 松手，否则重连后停在「按住」。
     * @return true 表示补发了，调用方留时间写出
     */
    private fun releaseGesture(): Boolean {
        if (!gesture) {
            return false
        }
        gesture = false
        val lk = link ?: return false
        if (multiActive) {
            // 复合通道也要补一个 ACTION_UP，否则对端停在「按住」状态
            closeMultiTouch()
            return true
        }
        val ok = lk.sendTouch(CarlifeTouch.MSG_UP, CarlifeTouch.body(lastPx, lastPy))
        if (ok) {
            AppLog.i(TAG, "Sending TOUCH UP -> (" + lastPx + "," + lastPy
                    + ") before disconnecting, so the peer does not keep the finger pressed")
        }
        return ok
    }

    /**
     * 重连 = 断开旧会话→拉起 Car+ 重新发起连接→再连上。Car+ 的七端口由它自己 bind，不拉起只重试会一直超时。
     * @param relearn true=忘掉对端档位按当前屏幕重谈（仅长按重连/换方向）
     */
    private fun reconnect(relearn: Boolean = false) {
        if (reconnecting) {
            // 别丢：记下来等这一轮收尾再补一次（见 [runQueuedReconnect]）
            reconnectQueued = true
            reconnectQueuedRelearn = reconnectQueuedRelearn || relearn
            AppLog.i(TAG, "Reconnect is already running: queued another one after it")
            return
        }
        reconnectImpl(relearn)
    }

    /** @param relearn true=忘掉对端档位按当前屏幕重谈；学到新档位后的自动重连传 false，否则白学。 */
    private fun reconnectImpl(relearn: Boolean) {
        val lk = link
        if (lk == null || reconnecting || quitting) {
            return
        }
        reconnecting = true
        linkWanted = true
        syncEncodeSize()
        // 重连会耗尽页面 WebRTC 额度降级到 JPEG；先武装 RTX 重试让服务端发 RTW 恢复。
        web?.armRtcRetry()
        // 新一轮协商，无论清不清记忆都给「学到新档位后自动重握」留一次名额：
        // 对端若真改过档位（手动档换到另一个），这一轮就会学到它，得有人去用。
        autoRelearnLeft = 1
        if (relearn) {
            // 只在长按重连（或换方向）时走这条：忘掉记忆、按当前屏幕重新试探。
            lk.relearnSize()
        } else {
            AppLog.i(TAG, "Reconnect keeps the learned peer profile "
                    + "so Car+ does not ask to confirm the resolution again")
        }
        showCurtain()               // 重连的第一秒屏幕上不该还留着上一轮的最后一帧
        val upSent = releaseGesture()
        val listen = peerMode()
        hint(if (listen) "正在断开旧会话，然后重新搜索车联设备…"
        else "正在断开旧会话，然后启动车联 App 重新发起连接…")
        pushKeepAlive(
            "重连中…",
            if (listen) "正在断开旧会话并重新搜索车联设备" else "正在断开旧会话并拉起车联 App",
            busy = true
        )
        // 断开必须放后台：半关之后要等对端收尾，堵在 UI 线程上就是「点了没反应」
        val t = Thread({
            if (upSent) {
                nap(UP_FLUSH_MS)          // 补发的 UP 得先写出去，否则被停发一起丢掉
            }
            lk.disconnect("reconnect")
            // 断开和重连之间必须留一段空档。CarLife 组件处理「会话结束」是异步的，
            // 紧接着连上去会被判成重复建链 —— 现象是新一轮连上了却一个字节都不来。
            nap(RECONNECT_SETTLE_MS)
            ui.post {
                if (listen) {
                    // 对端模式：没有 Car+ 可拉，也就不用等它重新 bind
                    AppLog.i(TAG, "Peer mode: Car+ is not launched, looking for the peer "
                            + "again in about 0.9s")
                } else {
                    // 先让 Car+ 重新建链：它的七条 listener 只有自己会 bind
                    goCarPlus()
                    AppLog.i(TAG, "Car+ launched, connecting again in about 0.9s")
                }
                // 0.9 秒够 Car+ bind 七条 listener（实测 0.4~0.9 秒）；没起来 connect 自带轮次重试。
                ui.postDelayed({ restartSession() }, 900)
            }
        }, "carone-reconnect")
        t.isDaemon = true
        t.start()
    }

    /** 旧会话断干净后复位本地状态并重新建链，跑在主线程。 */
    private fun restartSession() {
        val lk = link
        if (lk == null || quitting) {
            reconnecting = false
            runQueuedReconnect()
            return
        }
        resetStream()
        lk.setHoldVideoAck(!surfaceReady)
        reconnecting = false
        startSession()
        runQueuedReconnect()
    }

    /** 补上排队重连：推迟 600ms，避免刚 startSession 就断开被判重复建链。 */
    private fun runQueuedReconnect() {
        if (!reconnectQueued || quitting) {
            return
        }
        reconnectQueued = false
        val relearn = reconnectQueuedRelearn
        reconnectQueuedRelearn = false
        AppLog.i(TAG, "Running the queued reconnect")
        ui.postDelayed({
            if (!quitting) {
                reconnect(relearn)
            }
        }, 600)
    }

    /** 把一条视频流状态全归零（解码器/AvcStream/计数/画面尺寸），手动与自动重连都走这里；须主线程调用。 */
    private fun resetStream() {
        showCurtain()
        stopDecoders()
        // 新会话不许带着上一轮的缓存起来：旧的 IDR 会被 kick() 重放进新解码器，
        //   结果是一帧都不吐（真机上就是「连上了但一直黑」）。参数集同理。
        decoder?.resetSession()
        m3?.resetSession()
        avc = AvcStream { au, ts, chunks -> onAccessUnit(au, ts, chunks) }
        // 样本一律自带 SPS/PPS（175 章）：浏览器和本机解码器吃同一份字节。
        // B 图只在浏览器那条路丢，因为那边没有 ctts（PTS=DTS），B 图会按解码顺序显示。
        val webNow = prefs?.browserMode() == true
        avc?.sinkWantsParams = true
        avc?.dropNonRefB = webNow
        chunkSeen = 0
        saidFirstChunk = false
        saidPcm = false
        saidTts = false
        saidTtsNoCfg = false
        saidTtsGuess = false
        ttsBlocks = 0
        ttsFrames = 0
        ttsPcmLen = 0
        ttsOddLen = 0
        saidTtsLoudBlock = false
        ttsStat.reset()
        ttsStatLogAt = 0
        navMix?.let {
            it.clear()
            it.resetStats()
        }
        lastTtsRaw = 0
        lastTtsFrames = 0
        ttsIds.clear()
        mediaIds.clear()
        pcmFrames = 0
        // 新一轮要重新判 PCM 是明文还是密文（密钥都换了，上一轮的结论不算数）
        pcmMode = 0
        pcmCipherVotes = 0
        pcmProbeBlocks = 0
        saidNoSize = false
        touchSent = 0
        touchFail = 0
        fps = 0
        fpsRenderedAt = 0
        fpsAt = 0
        // 提示标记按轮重置：重连路径绕过 startConnect，不清会导致重连后不再提示。
        saidResWarn = false
        saidFpsWarn = false
        // 观察状态也跟着新一轮重来：上一轮的实测峰值属于上一轮的画面，不能拿来
        // 证明这一轮够顺（换了档位正好要重新判）。
        fpsPeak = 0
        fpsActiveSamples = 0
        fpsLowStreak = 0
        fpsLowActive = 0
        fpsObserveEnd = 0L
        fpsWarmUntil = 0L
        // 音频提醒按轮重置：点过「不再提醒」时由 Prefs.hideAudioRouteHint
        // 永久挡在 maybeWarnTunnelAudio 入口，这里只重置「本轮已弹」标记。
        saidAudioWarn = false
        mediaAudioBytes = 0
        pageAudioBytes = 0
        pageAudioLogged = 0
        pageMoves = 0
        ttsAudioBytes = 0
        videoW = 0
        videoH = 0
        videoKnown = false
        updateHomeRes()
        // 解码器刚被停掉，Surface 还在 —— 必须重新挂上去，否则画面永远停住
        val sv = surfaceView
        val s: Surface? = sv?.holder?.surface
        if (sv != null && s != null && s.isValid) {
            startDecoder(sv.holder)
        }
        // 音频线程一直活着（断的只是通道），但体检统计要按轮清零，
        // 否则新一秒的数字里混着上一轮的峰值，看不出这一轮到底有没有声音。
        audio?.resetProbe()
        nav?.resetProbe()
    }

    /** 返回键先断开 CarLife 再关应用，走完半关→等对端收尾；用 finishAndRemoveTask 不留空任务卡。 */
    private fun quit() {
        val lk = link
        if (quitting) {
            return
        }
        if (lk == null) {
            // 没有链路也要把常驻通知收掉：这条早退分支绕开了下面的 stop，
            // 留着就是一条「已断开」却划不掉的孤条。
            quitting = true
            KeepAliveService.stop(this)
            finishAndRemoveTask()
            return
        }
        quitting = true
        linkWanted = false
        // 退出 = 链路要断、保活通知也要撤；Tesla 那个 VPN 也一起还回去
        KeepAliveService.stop(this)
        stopBrowser()
        stopAllBackground("app quit")
        stopTeslaCompatOnDisconnect("app quit")
        val upSent = releaseGesture()
        hint("正在断开 CarLife…")
        val t = Thread({
            if (upSent) {
                nap(UP_FLUSH_MS)
            }
            lk.disconnect("quit")
            ui.post { finishAndRemoveTask() }
        }, "carone-quit")
        t.isDaemon = true
        t.start()
        // 兜底：断开那一段要等对端收尾，个别情况下能拖到一秒以上。
        // 已按下返回，界面不该吊在那里等 —— 最多给 500ms，剩下的交给 onDestroy
        // 里的 link.stop()（进程退出时 socket 一定会关，只是少一次「礼貌的半关」）。
        ui.postDelayed({
            if (!isFinishing) {
                finishAndRemoveTask()
            }
        }, 500)
    }

    private fun nap(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (ignored: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 返回唯一入口（新旧接口收敛）：日志面板→关面板；投屏页→弹菜单；会话活着→画中画；其余→回桌面。设置/关于直接回桌面。 */
    private fun handleBack() {
        // 画中画里又收到返回（个别 ROM 会把浮窗状态下的返回也派发过来）：
        // 浮窗没有「再缩一级」可言，直接收回后台 —— 会话照活。
        if (inPip) {
            moveTaskToBack(true)
            return
        }
        // 日志面板开着时先关它（否则返回键看起来没反应）
        if (logPanelOpen()) {
            hideLog()               // 顺带停掉每秒刷新的 ticker
            return
        }
        // 浏览器设置子页开着时先退回浏览器主页，不是直接回首页
        if (browserSettingsOpen()) {
            closeBrowserSettings()
            return
        }
        // 投屏页：菜单是「重连 / 首页 / 退出」。非调试模式下投屏页一个按钮都没有，
        // 这条菜单是唯一的出口 —— 所以投屏页的返回永远走菜单，不进画中画
        // （画中画从其他页进，见 [enterPip]）。
        if (page == PAGE_CAST) {
            // 投屏页/浏览器页返回直接回首页，不断链；首页已有断开与退出入口。
            backToHome()
            return
        }
        // 会话活着：返回桌面 = 进画中画，画面在浮窗里接着走
        // （设置 → 投 屏 → 画中画 关掉时，[enterPip] 内部直接改走 [backToDesktop]）
        if (castingLive()) {
            enterPip("back")
            return
        }
        // 没会话：回桌面不断链。若这里走 quit()，侧滑返回桌面就等于断开 CarLife，
        // 而按 Home 键明明不断，两条路行为不一致。
        backToDesktop()
    }

    /** 返回回调只在启动时注册一次、永不注销（动态注册在部分 ROM 不生效）；没会话页挂系统 moveTaskToBackCallback，播预测式动画且不 finish。 */
    private fun installBackHandler() {
        backRegistered = true
        try {
            val cb = backConsumer ?: makeBackAnim().also { backConsumer = it }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
            )
            backMode = 1
        } catch (e: Throwable) {
            // 启动时就注册失败：什么都不挂，系统按默认处理（播动画 + finish）。
            // 有 sharedLink 在，finish 也不断链（见 onDestroy）。
            backMode = 0
            AppLog.w(TAG, "Could not register the back callback: $e")
        }
        syncBackCallback()
    }

    /** 我们的返回回调（API 34+）启动注册、永不注销；处理投屏/面板/画中画返回，不驱动自定义位移。 */
    private var backConsumer: android.window.OnBackInvokedCallback? = null

    /** 系统回桌面回调（API 36+）：没会话页挂它，系统播预测式动画并 moveTaskToBack；拿不到则降级。 */
    private var backSystem: android.window.OnBackInvokedCallback? = null

    /** 当前挂的状态：0 = 都没挂 / 1 = 只有我们的 / 2 = 系统的叠在我们的之上。 */
    private var backMode = 0

    /** 当前是否已挂在 dispatcher 上（注册失败时不去动 dispatcher 的开关）。 */
    private var backRegistered = false

    /**
     * 是否正在画中画里。PiP 窗口不跟手机方向转、不碰系统栏，
     * 展开时要把这些恢复回去。
     */
    private var inPip = false

    /** 进画中画之前停在哪一页 —— 展开时回到该页。 */
    private var prePipPage = -1

    /**
     * 「这一次离开是应用自己发起的」（点「关注」行跳去抖音 / 小红书 / 酷安）。
     *
     * [onUserLeaveHint] 分不清「按 Home 回桌面」和「跳去别家 App」——
     * 不置这个标志的话，点一行社交链接就会先把本应用缩成画中画，再打开对方 App。
     */
    private var leavingByUs = false

    /** 全应用共用的返回回调：只分流不驱动跟手位移（系统动画负责），onBackStarted/Progressed/Cancelled 空转。 */
    private fun makeBackAnim(): android.window.OnBackInvokedCallback {
        if (Build.VERSION.SDK_INT >= 34) {
            return object : android.window.OnBackAnimationCallback {
                override fun onBackStarted(e: android.window.BackEvent) {
                    // 只有浏览器页跟手侧滑（有上一页可露），其余松手才动作。
                    if (backFollowable()) {
                        beginBackFollow()
                    }
                }

                override fun onBackProgressed(e: android.window.BackEvent) {
                    if (backShotView == null) {
                        return
                    }
                    // 位移、圆角、压暗全在 applyBackFollow 里 —— 松手补完也用同一套
                    applyBackFollow(e.progress)
                }

                override fun onBackCancelled() {
                    settleBackFollow(commit = false)
                }

                override fun onBackInvoked() {
                    if (backShotView != null) {
                        settleBackFollow(commit = true)
                        return
                    }
                    handleBack()
                }
            }
        }
        return android.window.OnBackInvokedCallback { handleBack() }
    }

    /** 侧滑跟手时压在最上面的那张页面截图（手势结束就回收）。 */
    private var backShotView: ImageView? = null

    private var backShotBmp: Bitmap? = null

    /** 退更多设置时底下露浏览器主页：用截图+底色垫层，避免平移真身露出黑边。 */
    private var backBottomShot: ImageView? = null
    private var backBottomBmp: Bitmap? = null
    private var backBottomBg: View? = null

    /** 盖在底页上的那层暗色：跟着手指由暗到亮（1-p），这是标准预测式返回的样子。 */
    private var backScrim: View? = null

    /** 截图圆角半径（px），随进度从 0 长到 18dp。 */
    private var backShotRadius = 0f

    /** 当前进度（0..1）。松手时从这里补完剩下的距离，不会"啪"一下跳过去。 */
    private var backFollowProgress = 0f

    /**
     * 本次跟手退的是「更多设置子页 → 浏览器主页」（true）还是「浏览器主页 → 首页」。
     * 两条路共用一套截图位移，但底下露出的那页、松手后的归宿都不同，得记一笔。
     */
    private var backFromSettings = false

    /** 跟手动画第 p 帧：截图右移缩到 0.96 并收圆角，首页从 -22% 推入并放大，压暗层由暗到亮；截图不淡出。 */
    private fun applyBackFollow(p: Float) {
        backFollowProgress = p
        val iv = backShotView
        if (iv != null) {
            iv.translationX = p * iv.width
            val shrink = 1f - 0.04f * p
            iv.scaleX = shrink
            iv.scaleY = shrink
            // 圆角起手就与屏幕四角一致，不做直角渐变。
            backShotRadius = screenCornerRadius()
            iv.invalidateOutline()
        }
        backScrim?.alpha = 0.45f * (1f - p)
        // 两条路都要让底页「从左往右移动」：返回首页推 pager，退设置子页推
        // 浏览器主页截图 —— 观感和返回首页保持一致。
        if (backFromSettings) {
            revealBrowserHome(p)
        } else {
            revealHome(p)
        }
    }

    /** 首页露出到第 p 帧：标准预测式返回位移（左 22%→0，0.94→1），alpha 恒 1 避免透出底层。 */
    private fun revealHome(p: Float) {
        val v = pager ?: return
        val r = root
        val w = if (r != null && r.width > 0) r.width else resources.displayMetrics.widthPixels
        v.translationX = -0.22f * w * (1f - p)
        val s = 0.94f + 0.06f * p
        v.scaleX = s
        v.scaleY = s
        v.alpha = 1f
    }

    /** 退设置子页时浏览器主页露出，位移同 [revealHome]，动的是截图。 */
    private fun revealBrowserHome(p: Float) {
        val v = backBottomShot ?: return
        val r = root
        val w = if (r != null && r.width > 0) r.width else resources.displayMetrics.widthPixels
        v.translationX = -0.22f * w * (1f - p)
        val s = 0.94f + 0.06f * p
        v.scaleX = s
        v.scaleY = s
        v.alpha = 1f
    }

    /** 屏幕四角的圆角半径（px），取不到就按卡片圆角 28dp 兜底。缓存一次。 */
    private var screenCornerPx = -1

    private fun screenCornerRadius(): Float {
        val cached = screenCornerPx
        if (cached >= 0) {
            return cached.toFloat()
        }
        var r = 0
        var from = "none"
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                // 圆角优先取窗口 insets（与系统窗口收缩动画一致），Display.getRoundedCorner 个别 ROM 会差。
                val wc = root?.rootWindowInsets
                    ?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)
                if (wc != null && wc.radius > 0) {
                    r = wc.radius
                    from = "window"
                }
                if (r <= 0) {
                    val d = display
                        ?: getSystemService(WindowManager::class.java)?.defaultDisplay
                    val dc = d?.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)
                    if (dc != null && dc.radius > 0) {
                        r = dc.radius
                        from = "display"
                    }
                }
            }
        } catch (t: Throwable) {
            // 个别 ROM 不支持 / 抛异常：走下面的兜底
        }
        if (r <= 0) {
            r = dp(28)
            from = "fallback-28dp"
        }
        screenCornerPx = r
        // 留一行日志：圆角"还是不对"时，先看这个数对不对（作者只有一台机器，猜不出来）
        AppLog.i("WEB", "Back corner radius = " + r + "px (" + from + ")")
        return r.toFloat()
    }

    /** 本次返回是否为浏览器页退上一页：两档都跟手。 */
    private fun backFollowable(): Boolean =
        page == PAGE_CAST && prefs?.browserMode() == true && !inPip && !logPanelOpen()

    /** 开始跟手：拍浏览器页截图压在首页之上右滑；平移 View 本身会露出黑 SurfaceView。 */
    private fun beginBackFollow() {
        // 设置子页开着就退它：拍子页、底下露浏览器主页；否则拍浏览器主页、露首页。
        // 两条路共用同一套截图位移 scrim，只是「哪张在滑、底下露谁」不同。
        val fromSettings = browserSettingsOpen()
        backFromSettings = fromSettings
        // 分两支判空：写成 `if (..) a else b ?: return` 时 ?: 只绑 else 分支，类型是 View?
        val ov: View = if (fromSettings) {
            browserSettingsOverlay ?: return
        } else {
            browserOverlay ?: return
        }
        if (backShotView != null || ov.width <= 0 || ov.height <= 0) {
            return
        }
        val r = root as? FrameLayout ?: return
        val bmp = try {
            Bitmap.createBitmap(ov.width, ov.height, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            null
        } ?: return
        try {
            ov.draw(Canvas(bmp))
        } catch (t: Throwable) {
            bmp.recycle()
            return
        }
        if (fromSettings) {
            // 退设置子页：子页真身藏起来，底下露出浏览器主页。
            // 主页要像返回首页那样「从左往右移动」，但它底下是 castLayer 的黑 SurfaceView，
            // 平移真身会露黑边 —— 拍一张截图做同样的位移，真身藏起来，再垫一层页面底色。
            ov.visibility = View.INVISIBLE
            val home = browserOverlay
            if (home != null && home.width > 0 && home.height > 0) {
                val bbmp = try {
                    Bitmap.createBitmap(home.width, home.height, Bitmap.Config.ARGB_8888)
                } catch (t: Throwable) {
                    null
                }
                if (bbmp != null) {
                    try {
                        home.draw(Canvas(bbmp))
                        val bg = View(this)
                        bg.background = Ui.pageBg(this)
                        r.addView(
                            bg, FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                        val biv = ImageView(this)
                        biv.scaleType = ImageView.ScaleType.FIT_XY
                        biv.setImageBitmap(bbmp)
                        r.addView(
                            biv, FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT
                            )
                        )
                        home.visibility = View.INVISIBLE
                        backBottomBg = bg
                        backBottomShot = biv
                        backBottomBmp = bbmp
                    } catch (t: Throwable) {
                        bbmp.recycle()
                    }
                }
            }
        } else {
            // 底下那页先摆好：页码回首页、数据刷一遍（地址和状态可能刚变过）
            pager?.setPage(0, animate = false)
            navBar?.select(0)
            refreshHome()
            pager?.visibility = View.VISIBLE
            navBar?.view?.visibility = View.VISIBLE
            root?.setBackgroundColor(Ui.SURFACE)
            // 投屏层整块收起来：首页在跟手过程中会缩到 0.94、还会从左侧推入，
            // 留出的空隙只能看到页面底色 —— 不收起的话那里露的是浏览器画面。
            castLayer?.visibility = View.INVISIBLE
        }

        // 压暗层：首页"由暗到亮"地出现（见 applyBackFollow）
        val scrim = View(this)
        scrim.setBackgroundColor(Color.BLACK)
        scrim.alpha = 0f
        r.addView(
            scrim, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val iv = ImageView(this)
        iv.scaleType = ImageView.ScaleType.FIT_XY
        iv.setImageBitmap(bmp)
        // 圆角随进度长：起手与屏幕四角一致，滑走才收圆。
        iv.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) {
                o.setRoundRect(0, 0, v.width, v.height, backShotRadius)
            }
        }
        iv.clipToOutline = true
        r.addView(
            iv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        backScrim = scrim
        backShotView = iv
        backShotBmp = bmp
        applyBackFollow(0f)
        AppLog.i("WEB", "Back gesture on the browser page: following the finger back to home")
    }

    /** 松手/取消按剩余距离补完（220ms 全程、最少 90ms），不直接跳过去。 */
    private fun settleBackFollow(commit: Boolean) {
        if (backShotView == null) {
            if (commit) {
                backToHome()
            }
            return
        }
        val from = backFollowProgress
        val to = if (commit) 1f else 0f
        val span = kotlin.math.abs(to - from)
        val va = android.animation.ValueAnimator.ofFloat(from, to)
        va.duration = (span * 220f).toLong().coerceIn(90L, 220L)
        va.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        va.addUpdateListener { a -> applyBackFollow((a.animatedValue as Float)) }
        va.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                val fromSettings = backFromSettings
                dropBackShot()
                if (fromSettings) {
                    // 退设置子页：提交就真关掉它；取消就把真身放回来（截图期间被藏了）
                    if (commit) {
                        closeBrowserSettings()
                    } else {
                        browserSettingsOverlay?.visibility = View.VISIBLE
                    }
                    return
                }
                revealHome(1f)
                if (commit) {
                    backToHome()
                } else {
                    // 取消：回到「浏览器模式那一页」，首页重新收起来、投屏层放回来
                    pager?.visibility = View.GONE
                    navBar?.view?.visibility = View.GONE
                    castLayer?.visibility = View.VISIBLE
                }
            }
        })
        va.start()
    }

    private fun dropBackShot() {
        val iv = backShotView ?: return
        backShotView = null
        (iv.parent as? ViewGroup)?.removeView(iv)
        iv.setImageDrawable(null)
        val sc = backScrim
        backScrim = null
        (sc?.parent as? ViewGroup)?.removeView(sc)
        val b = backShotBmp
        backShotBmp = null
        if (b != null && !b.isRecycled) {
            b.recycle()
        }
        // 退设置子页那套底页截图 / 底色垫层：移除、回收，主页真身放回来。
        val bs = backBottomShot
        backBottomShot = null
        (bs?.parent as? ViewGroup)?.removeView(bs)
        bs?.setImageDrawable(null)
        val bg = backBottomBg
        backBottomBg = null
        (bg?.parent as? ViewGroup)?.removeView(bg)
        val bb = backBottomBmp
        backBottomBmp = null
        if (bb != null && !bb.isRecycled) {
            bb.recycle()
        }
        if (backFromSettings && browserOverlay != null) {
            browserOverlay?.visibility = View.VISIBLE
        }
        backShotRadius = 0f
        backFollowProgress = 0f
    }

    /** 返回回调：我们的永不注销，只动态切系统「回桌面」回调；会话/投屏/面板由我们处理，没会话页系统播预测式动画。 */
    private fun syncBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || !backRegistered) {
            return
        }
        // 系统回调只接纯回桌面（没会话、非投屏、面板未开）；关掉画中画后会话也算回桌面。
        val desktopOnly = page != PAGE_CAST && !logPanelOpen() && (!castingLive() || !pipOn())
        val want = if (desktopOnly) 2 else 1
        if (want == backMode) {
            return
        }
        try {
            if (want == 2) {
                // 把系统回调叠上来（成为 dispatch 目标）。
                // 拿不到（API<36 / flag 没开）就维持 1：由我们的回调
                // moveTaskToBack 回桌面 —— 没有预测式动画，但目的地是对的。
                val sys = backSystem ?: systemBackCallback()
                if (sys != null) {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, sys
                    )
                    backMode = 2
                    AppLog.i(TAG, "Back -> system (predictive animation, task to back)")
                }
            } else {
                // 摘掉系统回调。我们的回调从启动起一直挂着，
                // 摘掉它立刻重新成为 dispatch 目标。
                if (backMode == 2) {
                    backSystem?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
                    backMode = 1
                }
                // 双保险：再注册一次我们的（幂等）。万一摘除失败，
                // 同优先级里后注册的是目标 —— 我们仍然是 dispatch 目标。
                val cb = backConsumer ?: makeBackAnim().also { backConsumer = it }
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
                )
                AppLog.i(TAG, "Back on page " + page + " -> app (we handle it)")
            }
        } catch (e: Throwable) {
            // 我们的回调从启动起就挂着，失败也不清零 backMode —— 下次切页再试。
            AppLog.w(TAG, "Could not switch the back callback: $e")
        }
    }

    /** 系统回桌面回调（API 36+ @FlaggedApi）：注册后系统播动画并 moveTaskToBack，不 finish；flag 没开返回 null 走降级。 */
    private fun systemBackCallback(): android.window.OnBackInvokedCallback? {
        if (Build.VERSION.SDK_INT < 36) {
            return null
        }
        return try {
            android.window.SystemOnBackInvokedCallbacks.moveTaskToBackCallback(this)
                .also { backSystem = it }
        } catch (e: Throwable) {
            AppLog.w(TAG, "System back-to-home callback unavailable: $e")
            null
        }
    }

    /** 回桌面降级路径：moveTaskToBack 不断链（socket 原样活着），linkWanted 保持 true。 */
    private fun backToDesktop() {
        AppLog.i(TAG, "Back -> home (task to back, link kept)")
        moveTaskToBack(true)
    }

    // ------------------------------------------------------------ 画中画

    /** 会话活着 = 七通道至少连一条；决定返回是进画中画还是纯回桌面。 */
    private fun castingLive(): Boolean = (link?.connectedCount() ?: 0) > 0

    /** 进画中画（返回/Home 离开时缩成浮窗接着播）；浏览器模式一律不进。入口不切页，等 PiP 回调再切投屏页；拿不到 PiP 降级回桌面。prefs 未就绪按开算。 */
    private fun pipOn(): Boolean =
        prefs?.pip() != false && prefs?.browserMode() != true

    private fun enterPip(why: String) {
        if (inPip || quitting) {
            return
        }
        // 设置里关了「画中画」：不缩窗，直接回桌面。会话不断 —— 只是没有浮窗。
        if (!pipOn()) {
            AppLog.i(TAG, "PiP off ("
                    + (if (prefs?.browserMode() == true) "browser mode has no picture"
                       else "disabled in settings")
                    + "): staying out of the floating window ($why)")
            backToDesktop()
            return
        }
        if (Build.VERSION.SDK_INT < 26) {
            backToDesktop()
            return
        }
        prePipPage = page
        val ratio = pipRatio()
        try {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(ratio)
                .build()
            AppLog.i(TAG, "Enter PiP ($why), aspect " + ratio.numerator + ":" + ratio.denominator)
            enterPictureInPictureMode(params)
        } catch (e: Throwable) {
            AppLog.w(TAG, "PiP unavailable, falling back to task-to-back: $e")
            prePipPage = -1
            backToDesktop()
        }
    }

    /** PiP 窗口比例：跟着投屏画面走，还没解出画面时按 16:9。 */
    private fun pipRatio(): Rational {
        val pic = pictureSize()
        val w = if (pic[0] > 0) pic[0] else 16
        val h = if (pic[1] > 0) pic[1] else 9
        return Rational(w, h)
    }

    /** PiP 模式变化：进入时切投屏页并收起调试 overlay，退出时恢复页面并重摆画面层。 */
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            AppLog.i(TAG, "PiP on: showing the cast page in the floating window")
            if (page != PAGE_CAST) {
                showPage(PAGE_CAST)
            }
            applyDebugVisibility()
            hud?.visibility = View.GONE
            castBar?.visibility = View.GONE
            hint?.visibility = View.GONE
        } else {
            AppLog.i(TAG, "PiP off: back to full screen")
            applyDebugVisibility()
            hint?.visibility = if (prefs?.debug() == true) View.VISIBLE else View.GONE
            syncSystemBars()
            val back = prePipPage
            prePipPage = -1
            if (back >= 0 && back != page) {
                showPage(back)
            }
            applyLayerSize(force = true)
            ui.postDelayed({ applyLayerSize(force = true) }, 120)
        }
    }

    /** Home/多任务键离开：会话活着就进画中画；[leavingByUs] 区分跳去别家 App。 */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (leavingByUs || quitting || inPip) {
            return
        }
        if (castingLive() && pipOn()) {
            enterPip("home-key")
        }
    }

    /**
     * 打开社交主页：按候选顺序试，App scheme 第一轮钉包名、https 裸发交给 App Link/浏览器。
     * @param uris 候选 URI
     * @param pkg 优先包名（只对非 http 生效）
     * [leavingByUs] 标记主动跳去别家 App。
     */
    private fun openSocial(uris: Array<String>, pkg: String, name: String) {
        leavingByUs = true
        for (u in uris) AppLog.i(TAG, "Open $name -> $u")
        // 第一轮：只把 App scheme 钉进目标 App。
        for (u in uris) if (!u.startsWith("http") && tryOpen(u, pkg)) return
        // 第二轮全部裸发（不是每条试两次），否则第一条被浏览器接住后面 scheme 就轮不到。
        for (u in uris) if (tryOpen(u, null)) return
        leavingByUs = false
        notifyUser("没能打开$name，请检查是否安装了对应应用")
        AppLog.w(TAG, "Every way to open $name failed: " + uris.joinToString(" | "))
    }

    /** 试一把 startActivity；没人接就返回 false（不弹任何东西）。 */
    private fun tryOpen(url: String, pkg: String?): Boolean {
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            if (pkg != null) {
                i.setPackage(pkg)
            }
            startActivity(i)
            true
        } catch (e: Throwable) {
            AppLog.i(TAG, "  no handler for $url" + (if (pkg != null) " in $pkg" else "") + ": " + e)
            false
        }
    }

    /** 日志浮层是否正盖在页面上（盖着时返回是「关它」，不是「退出去」）。 */
    private fun logPanelOpen(): Boolean = logPanel?.visibility == View.VISIBLE

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    private fun showLog() {
        showLog("")
    }

    /** @param prefix 插在日志最前面的内容（用来贴上次的崩溃报告）。 */
    private fun showLog(prefix0: String?) {
        val panel = logPanel ?: return
        logRecBtn?.text = if (AppLog.recording()) "停止记录" else "开始记录"
        if (logText == null) {
            return
        }
        // 每次打开都从头算一遍这段头：崩溃报告是「这一次打开」才有的，缓存住反而会
        // 在清空之后又冒出来。不传前缀时也补上 —— 否则从「日志」按钮重新打开就没了。
        // `isNullOrEmpty()` 带 contract（返回 false 就蕴含非空），else 分支里不需要 `!!`。
        logHead = if (prefix0.isNullOrEmpty()) crashHeader() else prefix0
        // 打开的一律回到「本次连接」：默认视图是它，上一次选成「全部」不该被记住
        logFull = false
        lastLogText = null
        panel.visibility = View.VISIBLE
        refreshLog(force = true, scrollDown = true)
        // 面板盖在首页上时，返回该由我们吃掉（先关面板），不能放去 finish 应用
        syncBackCallback()
        // 日志面板开着就持续刷新（快照会逼人反复开关，漏掉中间内容）。
        ui.removeCallbacks(logTicker)
        ui.postDelayed(logTicker, LOG_TICK_MS)
    }

    private fun hideLog() {
        ui.removeCallbacks(logTicker)
        logPanel?.visibility = View.GONE
        syncBackCallback()
    }

    /** 面板每秒重画一次；没新行就什么都不做（不然每秒重排一次会跟滚动打架）。 */
    private val logTicker = object : Runnable {
        override fun run() {
            if (!logPanelOpen()) {
                return
            }
            refreshLog()
            ui.postDelayed(this, LOG_TICK_MS)
        }
    }

    /**
     * 重画日志面板。
     * @param force 内容没变也重画
     * @param scrollDown 强制滚到底
     */
    private fun refreshLog(force: Boolean = false, scrollDown: Boolean = false) {
        val lt = logText ?: return
        val session = AppLog.hasSession()
        val full = logFull || !session
        val body = if (full) AppLog.tail(LOG_LINES) else AppLog.sessionTail(LOG_LINES)
        val text = logHead + body
        logTitle?.text = when {
            !session -> "运行日志"
            full -> "全部日志 ▴"
            else -> "本次连接 ▾"
        }
        if (!force && text == lastLogText) {
            return
        }
        lastLogText = text
        val sv = logScrollView()
        if (sv == null) {
            lt.text = text
            return
        }
        // 「是否贴底」须在换文本前问，换完后可滚范围变大就永远不跟随。
        val follow = scrollDown || logAtBottom(sv)
        val keep = sv.scrollY
        lt.text = text
        applyLogScroll(sv, lt, follow, keep)
    }

    /** 日志文本所在的滚动容器。 */
    private fun logScrollView(): ScrollView? = logText?.parent as? ScrollView

    /** 日志区域能滚到的最大 scrollY（含 TextView 的上下 margin，否则贴底总差十几像素）。 */
    private fun logMaxScroll(sv: ScrollView): Int {
        val child = sv.getChildAt(0) ?: return 0
        val lp = child.layoutParams as? ViewGroup.MarginLayoutParams
        val margins = (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
        return (child.height + margins + sv.paddingTop + sv.paddingBottom - sv.height)
            .coerceAtLeast(0)
    }

    /** 是否贴底：留 8dp 容差（canScrollVertically 差 1 像素就答 true，会误以为不跟随）。 */
    private fun logAtBottom(sv: ScrollView): Boolean =
        sv.scrollY >= logMaxScroll(sv) - dp(8)

    /** 我们自己发起的滚动（打时间戳，好让滚动监听把这一下从手动动作里排除）。 */
    private fun scrollLogTo(sv: ScrollView, y: Int) {
        logScrollByUsAt = SystemClock.uptimeMillis()
        sv.scrollTo(0, y)
    }

    /** 换文本后摆正滚动位置：等布局落定、不用 setTextIsSelectable、按 logMaxScroll 自算目标（8dp 容差）+100ms 确认。 */
    private fun applyLogScroll(sv: ScrollView, lt: TextView, follow: Boolean, keep: Int) {
        val old = logScrollFix
        if (old != null) {
            lt.removeOnLayoutChangeListener(old)
        }
        val fix = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, l: Int, t: Int, r: Int, b: Int,
                ol: Int, ot: Int, or: Int, ob: Int
            ) {
                lt.removeOnLayoutChangeListener(this)
                if (logScrollFix === this) {
                    logScrollFix = null
                }
                settleLogScroll(sv, lt, follow, keep)
            }
        }
        logScrollFix = fix
        lt.addOnLayoutChangeListener(fix)
        // 兜底：文本高度恰好没变时上面那次布局不会来（也不会回调），60ms 后自己收尾。
        // 两个名额用 `logScrollFix === fix` 互斥，谁先跑谁干活，晚到的那个什么都不做。
        lt.postDelayed({
            if (logScrollFix === fix) {
                lt.removeOnLayoutChangeListener(fix)
                logScrollFix = null
                settleLogScroll(sv, lt, follow, keep)
            }
        }, 60)
    }

    /** 把 [applyLogScroll] 算好的目标真正落下去，跟随模式下再补一次确认。 */
    private fun settleLogScroll(sv: ScrollView, lt: TextView, follow: Boolean, keep: Int) {
        val max = logMaxScroll(sv)
        val target = if (follow) max else keep.coerceIn(0, max)
        scrollLogTo(sv, target)
        if (!follow) {
            return
        }
        val startedAt = SystemClock.uptimeMillis()
        lt.postDelayed({
            val stillOpen = logPanelOpen() && logScrollView() === sv && !sv.isPressed
            // 这几百毫秒内手动滚过 → 以手动位置为准，绝不拽回去
            val userMoved = logUserScrollAt > startedAt
            if (stillOpen && !userMoved) {
                val m = logMaxScroll(sv)
                if (sv.scrollY < m - dp(4)) {
                    // 文本变长后的二次滚动修正是预期行为，不写日志（每秒都发生会淹掉重要信息）。
                    scrollLogTo(sv, m)
                }
            }
        }, 100)
    }

    /** 日志面板固定头：上次崩溃报告 + 上次运行日志尾部（进程被杀时唯一线索）。 */
    private fun crashHeader(): String {
        val sb = StringBuilder()
        val crash = crashReport
        if (!crash.isNullOrEmpty()) {
            sb.append("════ 上次运行时崩溃 ════\n").append(crash).append('\n')
        }
        val tail = lastRunTail
        if (!tail.isNullOrEmpty()) {
            sb.append("════ 上次运行的最后一段日志（没有正常退出，多半是进程被杀） ════\n")
                .append(tail).append('\n')
        }
        if (sb.length == 0) {
            return ""
        }
        return sb.append("════ 本次日志 ════\n").toString()
    }

    /** 复制全部：上次崩溃报告 + 本次日志（崩溃报告不在日志缓冲里）。 */
    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            hint("剪贴板不可用")
            return
        }
        val body = AppLog.dump()
        val head = crashHeader()
        val hasCrash = head.isNotEmpty()
        val text = head + body
        try {
            cm.setPrimaryClip(ClipData.newPlainText("carlife-dbg-log", text))
            hint(
                if (hasCrash) "已复制：崩溃报告 + 本次日志（" + text.length + " 字）"
                else "日志已复制到剪贴板（" + text.length + " 字）"
            )
        } catch (e: Throwable) {
            // Android 13+ 个别 ROM 会在前台不可见时禁写剪贴板
            hint("复制失败：" + e.javaClass.simpleName)
        }
    }

    /** 导出 zip：本次全量+本次连接+历史连接+崩溃报告+环境信息；后台线程打包，结果用 toast 回话。 */
    private fun exportLogs() {
        if (exporting) {
            toast("正在打包，请稍候")
            return
        }
        exporting = true
        toast("正在打包日志…")
        // 先把队列里攒着的行落到文件，否则「导出前最后 1 秒」的内容只存在于内存里
        AppLog.flushNow()
        val stamp = System.currentTimeMillis()
        val name = LogPack.zipName(stamp)
        val head = logHead
        val crash = crashReport
        val t = Thread({
            var where = ""
            var size = 0L
            var err: String? = null
            try {
                val items = ArrayList<LogPack.Item>()
                // 1) 本次运行从头到尾 —— 复现问题时要的是完整时序，不是最后 400 行
                items.add(LogPack.Item("run-full.log", AppLog.dump().toByteArray(Charsets.UTF_8)))
                // 2) 本次连接那一段 —— 面板默认显示的就是它
                items.add(
                    LogPack.Item(
                        "current-session.log",
                        AppLog.sessionText().toByteArray(Charsets.UTF_8)
                    )
                )
                // 3) 磁盘上的历史连接，最多 5 个；序号越大越新
                val files = AppLog.sessionFiles()
                for (i in files.indices) {
                    val f = files[i]
                    val seq = files.size - i
                    val text = try {
                        f.readText()
                    } catch (e: Throwable) {
                        "(unreadable: " + e.javaClass.simpleName + ")"
                    }
                    items.add(
                        LogPack.Item(
                            LogPack.historyName(seq, f.name),
                            text.toByteArray(Charsets.UTF_8)
                        )
                    )
                }
                // 4) 崩溃报告（有才写）
                if (!crash.isNullOrEmpty()) {
                    items.add(LogPack.Item("last-crash.txt", crash.toByteArray(Charsets.UTF_8)))
                }
                // 5) 环境 + 这份包的说明
                items.add(
                    LogPack.Item(
                        "info.txt",
                        exportInfo(head, name, files.size).toByteArray(Charsets.UTF_8)
                    )
                )
                val bos = java.io.ByteArrayOutputStream(1 shl 19)
                LogPack.zip(bos, items)
                val bytes = bos.toByteArray()
                size = bytes.size.toLong()
                where = saveZip(name, bytes)
            } catch (e: Throwable) {
                err = e.javaClass.simpleName + (if (e.message == null) "" else ": " + e.message)
                AppLog.e(TAG, "Log export failed", e)
            }
            ui.post {
                exporting = false
                if (err != null) {
                    notifyUser("导出失败：" + err)
                } else {
                    toast("已导出 " + where + "（" + (size / 1024) + " KB）")
                    hint("已导出：" + where)
                }
            }
        }, "carone-export")
        t.isDaemon = true
        t.start()
    }

    /**
     * zip 落到共享存储根目录（RELATIVE_PATH 为空串，无需存储权限），失败退下载根目录再退应用外部目录。
     * @return 可展示的位置描述
     */
    private fun saveZip(name: String, bytes: ByteArray): String {
        try {
            val cv = ContentValues()
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "")
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1)
            val uri = contentResolver.insert(MediaStore.Files.getContentUri("external"), cv)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                val done = ContentValues()
                done.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, done, null, null)
                return "内部存储根目录/" + name
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "MediaStore root export failed, trying Downloads: $e")
        }
        // 车机 ROM 拦了根目录就退到下载根目录，至少还是一层、不用翻文件夹
        try {
            val cv = ContentValues()
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1)
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                val done = ContentValues()
                done.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, done, null, null)
                return "下载/" + name
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "MediaStore Downloads export failed, falling back to the app dir: $e")
        }
        val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "export")
        if (!dir.exists() && !dir.mkdirs()) {
            throw java.io.IOException("no writable directory")
        }
        val f = java.io.File(dir, name)
        f.writeBytes(bytes)
        return f.absolutePath
    }

    /** info.txt 先写环境再写包内文件说明，打开 zip 第一眼就能定位。 */
    private fun exportInfo(head: String, name: String, historyFiles: Int): String {
        val sb = StringBuilder()
        sb.append("CarOne · 日志包\n")
        sb.append("file        ").append(name).append('\n')
        sb.append("build       ").append(Ver.VERSION).append(" / ").append(Ver.STAMP).append('\n')
        sb.append("device      ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("android     ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        try {
            val dm = resources.displayMetrics
            sb.append("screen      ").append(dm.widthPixels).append('x').append(dm.heightPixels)
                .append("  ").append(dm.densityDpi).append("dpi\n")
        } catch (ignored: Throwable) {
        }
        try {
            val s = screenSize()
            val e = encodeScreenSize()
            sb.append("native      ").append(s[0]).append('x').append(s[1]).append('\n')
            sb.append("requested   ").append(e[0]).append('x').append(e[1])
                .append("  (what we put in 0x18007)\n")
        } catch (ignored: Throwable) {
        }
        sb.append("received    ")
        if (videoW > 0 && videoH > 0) {
            sb.append(videoW).append('x').append(videoH)
        } else {
            sb.append("no frame decoded this run")
        }
        sb.append('\n')
        val p = prefs
        if (p != null) {
            sb.append("prefs       debug=").append(p.debug())
                .append(" autoConnect=").append(p.autoConnect())
                .append(" orientation=").append(Prefs.orientationName(p.orientation()))
                .append(" decoder=").append(Prefs.decoderName(p.decoder()))
                .append(" fit=").append(Prefs.fitName(p.fit()))
                .append(" pip=").append(p.pip())
                .append('\n')
        }
        sb.append("memory      ").append(AppLog.size()).append(" lines buffered, connection #")
            .append(AppLog.sessionNumber()).append('\n')
        sb.append('\n')
        sb.append("包里有什么：\n")
        sb.append("  info.txt             本文件\n")
        sb.append("  run-full.log         本次运行从头到尾（含本次连接的完整时序）\n")
        sb.append("  current-session.log  本次连接那一段（调试面板默认显示的就是它）\n")
        sb.append("  session-NN-*.log     历史连接，NN 越大越新，磁盘上最多留 ")
            .append(AppLog.SESSION_FILES).append(" 个（本次 ").append(historyFiles).append(" 个）\n")
        sb.append("  last-crash.txt       上次崩溃的堆栈（有才写）\n")
        sb.append('\n')
        if (head.isNotEmpty()) {
            sb.append("面板顶部那段「上次运行」的记录：\n")
            sb.append(head)
        }
        return sb.toString()
    }

    /** 清空日志：内存与磁盘一起清，清完换新空文件继续写。 */
    private fun clearLogs() {
        val removed = AppLog.clearAll()
        // 崩溃报告与上次运行尾巴也一起清掉（只在这块面板上）。
        crashReport = null
        lastRunTail = null
        logHead = ""
        logFull = false
        lastLogText = null
        // 磁盘崩溃报告与 stage 文件一起删，否则下次启动又会提示。
        try {
            Crash.clearLast(this)
            Crash.stage(this, null)
        } catch (t: Throwable) {
            AppLog.w(TAG, "Cannot delete the crash report on disk: " + t.javaClass.simpleName)
        }
        AppLog.i(TAG, "Logs cleared by the user (" + removed + " files on disk, crash report removed)")
        refreshLog(force = true, scrollDown = true)
        toast(if (removed > 0) "已清空（含 " + removed + " 个历史文件与崩溃报告）" else "日志与崩溃报告已清空")
    }

    // ------------------------------------------------------------ 触摸

    /** 手指→车联：黑边不发 DOWN；DOWN/MOVE/UP 配对；不知道视频尺寸不发。多指一条 0x68001 消息带两个触点（action 原值+pointerx/y）；触摸方式默认多指走 0x68001，兼容单指走 0x68002/3/4。 */
    private fun onRootTouch(v: View, e: MotionEvent): Boolean {
        // 浏览器模式本机触摸一个都不发（否则两路输入互相打断）。
        if (prefs?.browserMode() == true) {
            return false
        }
        val sv = surfaceView ?: return false
        if (sv.width <= 0) {
            return false
        }
        val left = sv.left
        val top = sv.top
        val w = sv.width
        val h = sv.height
        val x = e.x
        val y = e.y

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!TouchMap.inside(x, y, left, top, w, h)) {
                    gesture = false
                    return true                 // 误触黑边，什么都不发
                }
                // 尺寸不再只认 SPS：握手谈好的尺寸也够把触点按相对位置
                // 映射回去。Car+ 弹「需要确认修改分辨率」时它一个帧都不发，只认 SPS
                // 就会把那次点击整段丢掉 —— 确认框永远点不到。
                val pic = pictureSize()
                if (pic[0] <= 0) {
                    if (!saidNoSize) {
                        saidNoSize = true
                        hint("尚未协商好画面尺寸，暂不发送触摸事件（等待握手）")
                        AppLog.w(TAG, "Picture size unknown (no SPS, no 0x10008, no request "
                                + "yet), touch input dropped")
                    }
                    gesture = false
                    return true
                }
                // 上一笔的 UP 没送到就要先补一个：对端（Car+ / CarLife 引擎）的
                // `onActionDownEvent` 里有一道 latch —— 缺抬起会让 eventIng 永远是 true，
                // 之后每一次 DOWN 都被丢掉，整块屏就此死掉。
                if (gesture) {
                    AppLog.w(TAG, "Previous touch had no UP: compensating UP ("
                            + lastPx + "," + lastPy + ") before the new DOWN")
                    sendRaw(CarlifeTouch.MSG_ACTION, lastPx, lastPy, "UP (compensated)")
                }
                gesture = true
                multiActive = true
                lastMoveAt = 0
                sendTouchAction(e, left, top, w, h, "DOWN")
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gesture) {
                    sendTouchAction(e, left, top, w, h, "POINTER_DOWN")
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!gesture) {
                    return true
                }
                val now = System.currentTimeMillis()
                if (now - lastMoveAt < MOVE_INTERVAL_MS) {
                    return true
                }
                lastMoveAt = now
                sendTouchAction(e, left, top, w, h, "MOVE")
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (gesture) {
                    sendTouchAction(e, left, top, w, h, "POINTER_UP")
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (gesture) {
                    gesture = false
                    multiActive = false
                    sendTouchAction(
                        e, left, top, w, h,
                        if (e.actionMasked == MotionEvent.ACTION_CANCEL) "UP (cancel)" else "UP"
                    )
                }
                return true
            }

            else -> return true
        }
    }

    // ------------------------------------------------------------ 多指

    /** 发一条复合动作报文：一条消息带两个触点。action 用 event.action 原值（261/262/2/0/1），x/y 是指针 0，pointerx/y 是指针 1。 */
    private fun sendTouchAction(
        e: MotionEvent, left: Int, top: Int, w: Int, h: Int, what: String
    ) {
        val lk = link ?: return
        val pic = pictureSize()
        if (pic[0] <= 0) {
            return
        }
        val p0 = pointOf(e, 0, left, top, w, h, pic)
        // 补发 UP 用它
        lastPx = p0[0]
        lastPy = p0[1]
        var p1x = -1
        var p1y = -1
        if (e.pointerCount > 1) {
            // 官方只处理 index 1：协议里也只有一组 pointerx/pointery，三指以上没法表达
            val p1 = pointOf(e, 1, left, top, w, h, pic)
            p1x = p1[0]
            p1y = p1[1]
        }
        val ok = lk.sendTouch(
            CarlifeTouch.MSG_ACTION,
            CarlifeTouch.actionBody(e.action, p0[0], p0[1], p1x, p1y)
        )
        touchSent++
        if (!ok) {
            touchFail++
            if (touchFail <= 3) {
                AppLog.w(TAG, "TOUCH channel is not connected, $what dropped ("
                        + lk.connectedCount() + "/" + CHANNEL_COUNT + ")")
            }
            return
        }
        if (what != "MOVE" || touchSent % 10 == 0L) {
            AppLog.i(TAG, "TOUCH " + what + " action=" + e.action
                    + " p0=(" + p0[0] + "," + p0[1] + ")"
                    + (if (p1x >= 0) " p1=(" + p1x + "," + p1y + ")" else "")
                    + " pointers=" + e.pointerCount
                    + " event #" + touchSent
                    + " " + (if (lk.touchEncrypted()) "encrypted" else "plain"))
        }
    }

    /** 结束复合通道手势，仅用于没有 MotionEvent 可读时（断开前补 UP）。 */
    private fun closeMultiTouch() {
        if (!multiActive) {
            return
        }
        sendRaw(CarlifeTouch.MSG_ACTION, lastPx, lastPy, "UP (before disconnect)")
        multiActive = false
    }

    /** 某个指针的屏幕坐标 → 视频坐标（钳到画面内）。 */
    private fun pointOf(
        e: MotionEvent, i: Int, left: Int, top: Int, w: Int, h: Int, pic: IntArray
    ): IntArray {
        val p = TouchMap.toVideo(e.getX(i), e.getY(i), left, top, w, h, pic[0], pic[1])
        return intArrayOf(
            p[0].coerceIn(0, (pic[0] - 1).coerceAtLeast(0)),
            p[1].coerceIn(0, (pic[1] - 1).coerceAtLeast(0))
        )
    }

    /** 直接按视频像素发一条（补发 UP 用，不再经过屏幕坐标换算）。 */
    private fun sendRaw(msgId: Int, px: Int, py: Int, what: String) {
        val lk = link ?: return
        val pic = pictureSize()
        val cx = px.coerceIn(0, (pic[0] - 1).coerceAtLeast(0))
        val cy = py.coerceIn(0, (pic[1] - 1).coerceAtLeast(0))
        // 复合通道补发的是 ACTION_UP（复合动作报文）；单点通道补发的是 0x68003
        val body = if (msgId == CarlifeTouch.MSG_ACTION) {
            CarlifeTouch.actionBody(CarlifeTouch.ACTION_UP, cx, cy, -1, -1)
        } else {
            CarlifeTouch.body(cx, cy)
        }
        val ok = lk.sendTouch(msgId, body)
        if (ok) {
            AppLog.i(TAG, "TOUCH " + what + " -> (" + cx + "," + cy + ")")
        }
    }

    // ------------------------------------------------------------ 系统栏 / 状态

    /** 显示系统栏（首页/设置要，投屏/浏览器页不要）；图标明暗跟随主题。 */
    private fun showSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bars30.show(window, Ui.dark)
            } else {
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
            // 浏览器模式（这是「车机那块屏」的页面）要真 edge-to-edge：状态栏透明，
            // 页面内容延伸到状态栏底下透过 —— 字能出现在状态栏区域。首页维持原样。
            window.statusBarColor = if (page == PAGE_CAST && prefs?.browserMode() == true) {
                android.graphics.Color.TRANSPARENT
            } else {
                Ui.BG_TOP
            }
            window.navigationBarColor = Ui.BG
        } catch (e: Throwable) {
            AppLog.w(TAG, "showSystemBars failed (cosmetic only): $e")
        }
    }

    private fun hideSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bars30.hide(window)
            } else {
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "hideSystemBars failed (cosmetic only): $e")
        }
    }

    /** 隔离 API 30+ 的类型引用，避免低版本设备在校验阶段就去找 WindowInsetsController。 */
    private object Bars30 {
        fun hide(w: android.view.Window) {
            val c = w.insetsController ?: return
            c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE)
        }

        /** @param dark true=深色底（清 light 标志用浅色图标）；false=亮色底（置 light 标志）。 */
        fun show(w: android.view.Window, dark: Boolean) {
            val c = w.insetsController ?: return
            c.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            c.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        }
    }

    /** 调试胶囊提示，仅调试模式显示；正式使用时的过程噪音。给使用者的信息走 [alert]。 */
    private fun hint(text: String) {
        if (prefs?.debug() != true) {
            return
        }
        showPill(text, 3500)
    }

    /** 必须展示给使用者的失败（解码失败/没装 Car+/依赖不全），不看调试开关；停留 6 秒。 */
    private fun alert(text: String) {
        if (!showPill(text, 6000)) {
            toast(text)
        }
    }

    /** @return 是否真的画到了投屏页的胶囊上（不在投屏页时返回 false，交给调用方兜底） */
    private fun showPill(text: String, ms: Long): Boolean {
        val t = hint
        if (t == null || page != PAGE_CAST) {
            return false
        }
        t.text = text
        t.visibility = View.VISIBLE
        ui.removeCallbacks(hideHint)
        ui.postDelayed(hideHint, ms)
        return true
    }

    private val hideHint = Runnable { hint?.visibility = View.GONE }

    /** 给出一条简短提示：投屏页用底部胶囊，首页/设置页用 toast（那边没有 bottom hint）。 */
    private fun notifyUser(text: String) {
        // 只有失败走 alert（操作指引走 hint），别被调试开关吞掉。
        alert(text)
    }

    private fun toast(text: String) {
        try {
            android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
        } catch (ignored: Throwable) {
        }
    }

    /** 每 5 秒一行资源+TTS 遥测（堆/原生堆/线程/fd + 原始字节 vs 成帧数）；每 15 秒一行解码计数（fed/rendered/skipped/dropped/resync）用于定位花屏来源。 */
    private fun logVideoCounters(now: Long) {
        if (now - lastVideoStatAt < 15000) {
            return
        }
        if (!castingLive() || (decoder == null && m3 == null)) {
            return
        }
        lastVideoStatAt = now
        val bw = web
        if (browserPass() && bw != null) {
            val v = bw.videoStats()
            // 对端实际给过来的码率：画面动得快时如果这个数被顶在某个上限，
            // 说明对端在按固定码率压（画面糊/花是编码端的选择，不是我们的链路）
            val secs = if (lastVideoBytesAt > 0) (now - lastVideoBytesAt) / 1000.0 else 0.0
            val kbps = if (secs > 0.5)
                Math.round((v[7] - lastVideoBytes) * 8 / 1000.0 / secs).toLong() else 0L
            lastVideoBytes = v[7]
            lastVideoBytesAt = now
            AppLog.i("WEB", "VIDEO forward: seen " + v[0] + " | sent " + v[1]
                    + " | nobody " + v[2] + " | queue-dropped " + v[3]
                    + " | key frames " + v[4] + " | config " + v[5]
                    + " | max AU " + v[6] + "B | " + kbps + "kbps"
                    + " | B seen " + (avc?.bSeen() ?: 0L)
                    + " / dropped " + (avc?.bDropped() ?: 0L))
            return
        }
        val d = decoder
        if (d != null && !useM3) {
            AppLog.i(TAG, "VID: fed " + d.fed() + " | rendered " + d.rendered()
                    + " | skipped " + d.skipped() + " | dropped " + d.dropped()
                    + " | resync " + d.resyncs() + " | decoder opens " + d.opens()
                    + " | " + fps + "fps")
            return
        }
        val m = m3
        if (m != null) {
            AppLog.i(TAG, "VID: media3 rendered " + m.rendered() + " | pushed " + m.pushed()
                    + " | dropped " + m.dropped() + " | backlog " + m.backlog()
                    + " | " + fps + "fps")
        }
    }

    private fun telemetry(now: Long) {
        if (now - lastResourceAt < 5000) {
            return
        }
        lastResourceAt = now
        try {
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()) / 1048576L
            val maxMem = rt.maxMemory() / 1048576L
            val nat = android.os.Debug.getNativeHeapAllocatedSize() / 1048576L
            val threads = Thread.activeCount()
            val fds = countFds()
            var avail = "?"
            var low = false
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                if (am != null) {
                    val mi = android.app.ActivityManager.MemoryInfo()
                    am.getMemoryInfo(mi)
                    avail = (mi.availMem / 1048576L).toString() + "MB"
                    low = mi.lowMemory
                }
            } catch (ignored: Throwable) {
            }
            AppLog.i(TAG, "Resources: java heap " + used + "/" + maxMem + "MB | native " + nat
                    + "MB | threads " + threads + " | fd " + fds + " | system free " + avail
                    + " | lowMemory=" + low)
        } catch (e: Throwable) {
            AppLog.w(TAG, "Resource telemetry failed: $e")
        }
        logVideoCounters(now)
        val lk = link ?: return
        val raw = lk.rxOf(CarlifeChannel.TTS)
        val frames = ttsFrames
        val na = nav
        val wrote = na?.bytesOut() ?: 0
        if (raw > 0 || frames > 0) {
            val grewBytes = raw > lastTtsRaw
            val grewFrames = frames > lastTtsFrames
            if (grewBytes && !grewFrames) {
                // 字节在涨、帧不来：解析卡在「半个帧」上。每 5 秒提醒一次，直到通道被关
                AppLog.w(TAG, "TTS bytes are growing (" + bytes(raw) + ") but no frame is "
                        + "dispatched: the frame length does not match the real bytes, this channel "
                        + "is stuck on a half frame (navigation will stay silent)")
            } else if (now - lastTtsLogAt >= 15000) {
                lastTtsLogAt = now
                AppLog.i(TAG, "TTS channel: raw " + bytes(raw) + " | frames " + frames
                        + " | nav blocks " + ttsBlocks + " | written " + CarlifeAudio.human(wrote)
                        + (if (na != null && na.configured()) " | format " + na.format()
                        else " | format unknown"))
            }
        } else if (now - lastTtsLogAt >= 30000) {
            lastTtsLogAt = now
            AppLog.i(TAG, "TTS channel has 0 bytes: if navigation is silent look at this line "
                    + "first, the peer never sent anything on this channel")
        }
        lastTtsRaw = raw
        lastTtsFrames = frames
    }

    /** 打开的 fd 数：一路涨就是 socket/线程泄漏。 */
    private fun countFds(): Int {
        return try {
            val list = java.io.File("/proc/self/fd").list()
            if (list == null) -1 else list.size
        } catch (e: Throwable) {
            -1
        }
    }

    /** 心跳间隔：前台 500ms，后台 2 秒；后台三件事都不急迫，降频不影响功能且省电。 */
    private fun tickMs(): Long = if (resumed) STATS_TICK_MS else STATS_TICK_BG_MS

    private val stats = object : Runnable {
        override fun run() {
            if (isFinishing) {
                return
            }
            val lk = link
            if (lk == null) {
                ui.postDelayed(this, tickMs())
                return
            }
            val now = System.currentTimeMillis()
            telemetry(now)
            // 音频走没走互联通道，只有「MEDIA 通道真的收到 PCM」能证明（见 maybeWarnTunnelAudio）
            maybeWarnTunnelAudio()
            // fps 得按「真正上屏的帧」算：M3 下 decoder.rendered() 恒为 0（那是本地解码器的
            // 计数），media3 引擎上这一格会一直是 0fps，看着像卡住了。
            val rendered = if (useM3) (m3?.rendered() ?: 0) else (decoder?.rendered() ?: 0)
            if (fpsAt == 0L) {
                fpsAt = now
                fpsRenderedAt = rendered
            } else if (now - fpsAt >= 1000) {
                fps = (rendered - fpsRenderedAt) * 1000L / max(1L, now - fpsAt)
                fpsRenderedAt = rendered
                fpsAt = now
            }
            // media3 兜底：推帧但 3 秒没上屏就退回本地；m3 取局部 val 避免会话切换导致判空与使用的对象不一致。
            val m = m3
            if (useM3 && m != null && m.isRunning()) {
                val session = m.startedAt()
                val mr = m.rendered()
                val mp = m.pushed()
                if (session != m3Session) {
                    // 新 ExoPlayer 会话要重置计数与计时器，否则刚切过去就被判失败。
                    m3Session = session
                    m3RenderedSeen = mr
                    m3PushedSeen = mp
                    m3StuckSince = now
                } else if (mr != m3RenderedSeen || mp == m3PushedSeen) {
                    m3RenderedSeen = mr
                    m3PushedSeen = mp
                    m3StuckSince = now
                } else if (mp > 0 && now - m3StuckSince > 3000
                    && avc?.awaitingKey() != true && !m.awaitingKey()
                ) {
                    // 等 IDR/闸门未开时没新帧上屏属正常，不判卡死切回本地。
                    m3StuckSince = now
                    fallbackToLocal("media3 pushed " + mp + " frames but rendered " + mr + " for 3s")
                }
            }
            val hs: String
            if (lk.videoStarted()) {
                hs = "完成"
            } else if (lk.videoAckHeld()) {
                hs = "等画面(压着0x18009)"
            } else {
                hs = "进行中"
            }
            // 调试面板关着时整段不拼 HUD，避免白跑与临时字符串。
            val hd = hud
            if (hd != null && hd.visibility == View.VISIBLE) {
                val sb = StringBuilder()
                sb.append("通道 ").append(lk.connectedCount()).append('/').append(CHANNEL_COUNT)
                    .append("　握手 ").append(hs)
                val fmt = lk.videoFormat()
                if (fmt != null) {
                    sb.append("　协商 ").append(fmt[0]).append('x').append(fmt[1])
                        .append('@').append(fmt[2])
                }
                val a = avc
                sb.append('\n').append("画面 ")
                    .append(if (videoKnown) "" + videoW + "x" + videoH else "未知")
                    .append("　块 ").append(chunkSeen)
                    .append("　帧 ").append(a?.units() ?: 0)
                // 取成 val 再判空：`decoder` 是成员 var，`if (decoder != null)` 之后
                // 它仍可能被换掉，所以原来要写 `decoder!!`。
                val d = decoder
                if (d != null) {
                    sb.append('\n').append("解码 ").append(rendered)
                        .append("　丢 ").append(d.dropped())
                        .append("　跳 ").append(d.skipped())
                        .append("　").append(fps).append("fps")
                        .append("　解码器 ").append(d.opens()).append(" 次")
                        .append("　视频 ").append(bytes(lk.rxOf(CarlifeChannel.VIDEO)))
                        .append("　触摸 ").append(touchSent)
                    if (touchFail > 0) {
                        sb.append("(失败 ").append(touchFail).append(')')
                    }
                    if (useM3) {
                        val m = m3
                        if (m != null) {
                            sb.append('\n').append("M3 ").append(m.decoderName())
                                .append("　").append(m.stateText())
                                .append("　出画 ").append(m.latencyMs()).append("ms")
                                .append("　积压 ").append(m.lagMs()).append("ms")
                                .append("　队 ").append(m.backlog()).append("帧")
                            if (m.cutMs() > 0) {
                                sb.append("　抹平 ").append(m.cutMs()).append("ms")
                            }
                            if (m.trimming()) {
                                sb.append("　追赶 ").append(M3VideoSource.fmtSpeed(m.speed())).append('x')
                            }
                            if (m.dropped() > 0) {
                                sb.append("　丢 ").append(m.dropped())
                            }
                        }
                    } else {
                        val cd = CodecPicker.chosenShort()
                        if (cd != null) {
                            sb.append('\n').append("硬解 ").append(cd)
                        }
                    }
                    val au2 = audio
                    if (au2 != null) {
                        sb.append('\n').append("音频 ").append(au2.format())
                            .append("　块 ").append(pcmFrames)
                            .append("　写 ").append(CarlifeAudio.human(au2.bytesOut()))
                            // 「写进去」和「声卡真的在放」是两件事，必须分开看：
                            // 写入涨、播放头不动 = 设备没消费（路由/独占），代码这边无解
                            .append("　声卡 ").append(au2.headFrames()).append("帧")
                            .append("　").append(au2.playStateText())
                            .append("　音量 ").append(au2.volumeText())
                            .append("　").append(au2.routeText())
                            // 体检：有数据却没声音时，这一行直接把「静音 / 密文 / 正常」分开
                            .append('\n').append("　").append(au2.probeText())
                            // 累计值一旦响过一次就永远是「正常」，所以「现在有没有声音」看窗口
                            .append('\n').append("　最近5秒 ").append(au2.windowText())
                    }
                    // 导航播报（TTS 通道）单独记账：0 块就说明对端压根没往这条通道送东西，
                    // 那样「导航没声音」就不是播放的问题，而是通道/消息号的问题。
                    val na = nav
                    val ttsRaw = lk.rxOf(CarlifeChannel.TTS)
                    sb.append('\n').append("播报 ")
                    if (na == null) {
                        sb.append("未启用")
                    } else if (ttsBlocks == 0L) {
                        sb.append(if (ttsRaw == 0L)
                            "TTS 通道 0 字节（对端没往这条送）"
                        else "TTS 原始 " + bytes(ttsRaw) + "／成帧 " + ttsFrames
                                + "（字节在涨但成不了帧 = 这条通道卡住了）")
                    } else {
                        sb.append(na.format()).append("　成帧 ").append(ttsFrames)
                            .append("　块 ").append(ttsBlocks)
                            .append("　混入 ").append(CarlifeAudio.human(na.bytesOut()))
                            .append("　积压 ").append(navMix?.pendingMs() ?: 0).append("ms")
                            .append("　限幅 ").append(navMix?.clipped() ?: 0)
                            .append(if (ttsOddLen > 0) "　非音频块 $ttsOddLen" else "")
                            .append("　").append(na.status())
                            // 取证：这一段直接把「是不是裸 PCM / 有没有帧头」写在屏幕上，
                            // 不用再靠听感猜（也不用等我分析日志）
                            .append('\n').append("　").append(ttsStat.verdict())
                            .append('\n').append("　").append(na.probeText())
                    }
                }

                hd.text = sb.toString()
            }
            // 画面层对账：「关调试 / 首连 / 从设置回来不全屏」都发生在没有任何
            // 布局回调的时刻，只能靠这条常驻巡检兜底（不一致才动手，正常时零开销）。
            healLayerSize()
            ui.postDelayed(this, tickMs())
        }
    }

    private fun bytes(n: Long): String {
        if (n < 1024) {
            return n.toString() + "B"
        }
        if (n < 1024 * 1024) {
            return (n / 1024).toString() + "KB"
        }
        return String.format(Locale.ROOT, "%.1fMB", n / 1048576.0)
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).roundToInt()

    companion object {
        private const val TAG = "DBG"

        /** 手动模式等待卡标题：四处共用同一组值，避免点连接时先写一句再被回调覆盖闪一下。 */
        private const val PEER_WAIT_TITLE = "请到车联界面手动连接"
        // 副标题保持一行，前缀与链路首帧一致，避免回调换文案时卡片重排。
        private const val PEER_WAIT_DETAIL = "正在搜索车联设备…"
        private const val OPLUS_WAIT_TITLE = "等待车联 App"
        private const val WAIT_ACTION = "停止等待"

        /** 向系统要 VPN 授权用的 requestCode（Tesla 兼容）。 */
        private const val REQ_TESLA_VPN = 0x7E51

        /** 申请「忽略电池优化」（后台运行）用的 requestCode。 */
        private const val REQ_IGNORE_BATTERY = 0x7E52

        /** 上次没走完的标记文件；改名前的 LEGACY_MARKER 认一次后删掉。 */
        private const val MARKER = "carone-running.marker"
        private const val LEGACY_MARKER = "cldbg-running.marker"

        /** 改名前的单文件日志。只用来迁移，见 [migrateLegacyLog]。 */
        private const val LEGACY_LOG = "cldbg-last.log"

        /** 手动模式说明正文（全应用只此一份），先讲身份再讲动作。 */
        internal const val MANUAL_MODE_BODY = "当前手机充当车机端。\n\n" +
                "在当前手机或局域网内其他手机中，打开车联，并选「百度CarLife+」通道的「无线连接」。"

        /** 进程级链路：Activity 没了也不丢；只有点退出才断，否则 onDestroy 只摘监听，下一 Activity 接着用。 */
        private var sharedLink: CarlifePlusLink? = null

        /** 把车机方控媒体键转发给手机播放器（经 0x68008）；链路进程级，Activity 不在也能转发。 */
        internal fun onMediaKey(keycode: Int) {
            val lk = sharedLink
            if (lk == null) {
                AppLog.w(TAG, "Media key " + keycode + " ignored: no CarLife link")
                return
            }
            val ok = lk.sendHardKey(keycode)
            AppLog.i(TAG, "Media key " + keycode + " forwarded to the phone (ok=" + ok + ")")
        }

        /** Activity 不在时从通知退出：补一次礼貌半关并清引用，回来后 onCreate 新建链路。 */
        internal fun dropLinkForExit() {
            val lk = sharedLink
            sharedLink = null
            if (lk == null) {
                return
            }
            AppLog.i(TAG, "Notification exit: dropping the process-wide link")
            Thread({
                try {
                    lk.disconnect("exit from notification")
                } catch (e: Throwable) {
                    AppLog.w(TAG, "disconnect on exit failed: $e")
                }
            }, "carone-notify-exit").apply { isDaemon = true }.start()
        }

        /**
         * 从通知拉起本 Activity 时要它自动做的事（[KeepAliveService.onReconnect]）。
         * Activity 活着时走 [notifyReconnect]，只有被收走时才用这条 extra。
         */
        internal const val EXTRA_AUTO = "ocar.auto"

        /** 自动重连（extra 值）。 */
        internal const val AUTO_RECONNECT = 1

        /** 三个页面同住一个 Activity：解码器、链路、Surface 都不用跟着页面重建。 */
        private const val PAGE_HOME = 0
        private const val PAGE_SETTINGS = 1
        private const val PAGE_CAST = 2

        /** 关于页编号排最后，避免与投屏页撞（投屏页非底栏目的地）。 */
        private const val PAGE_ABOUT = 3

        /** 换主题淡出时长 260ms，与底栏翻页 settle 一致。 */
        private const val THEME_FADE_MS = 260L

        /** 触摸 MOVE 的最小间隔：60Hz 够顺，再密只会把 TOUCH 通道灌满。 */
        private const val MOVE_INTERVAL_MS = 16L


        /** 断开与重连之间的空档：会话结束异步处理，400ms 留够一个调度周期，避免被判重复建链。 */
        private const val RECONNECT_SETTLE_MS = 400L

        /** 浏览器 ICE 10 秒没连上就放弃转 MJPEG（15 秒是 ICE 自身超时，等它等于对着黑屏站半分钟）。 */
        private const val RTC_GIVE_UP_MS = 10_000L

        /** 断开前补发的 UP 需要多久写出去才安全（ms）。发送线程 200ms 醒一次，40ms 够用。 */
        private const val UP_FLUSH_MS = 40L

        /** 日志面板一次画 400 行（每秒重画一次，行数直接决定排版开销）。 */
        private const val LOG_LINES = 400

        /** 面板刷新间隔（ms）。一秒一次：日志本身就是按秒刷盘的节奏，更快只是白烧电。 */
        private const val LOG_TICK_MS = 1000L

        /** 前台统计心跳 500ms，也是 media3 推帧不上屏兜底的采样点（判定窗口 3 秒）。 */
        private const val STATS_TICK_MS = 500L

        /** 后台统计心跳 2 秒：只剩 media3 兜底需要跑，把 2Hz 唤醒降回 0.5Hz。 */
        private const val STATS_TICK_BG_MS = 2000L

        /** 帧率观察兜底上限 120 秒：只为全程静止凑不够证据时安静放弃。 */
        private const val FPS_OBSERVE_MAX_MS = 120000L

        /** 帧率提示预热期 2 秒：重连头一两秒解码器追时间轴，fps 偏低。 */
        private const val FPS_WARMUP_MS = 2000L

        /** 采样间隔 1 秒，须对齐 fps 更新周期（否则同值记两次、N 个采样只覆盖 N/2 秒）。 */
        private const val FPS_SAMPLE_MS = 1000L

        /** 抖音 sec_uid（账号加密 id，稳定）；由其派生的长链/scheme 仅留档。 */
        private const val DOUYIN_SEC_UID =
            "MS4wLjABAAAAT1O314XZ-gbhkc5Vx_10HKTFSBfRCVyJhI9YdFaf204"

        /** 抖音网页长链：留档，不在候选列表（App Links 接管后落地页空）。 */
        private const val DOUYIN_WEB = "https://www.douyin.com/user/" + DOUYIN_SEC_UID

        /** 抖音私有 scheme：留档，不在候选列表（钉包名无匹配 activity，裸发又会落空白页）。 */
        private const val DOUYIN_SCHEME = "snssdk1128://user/profile/" + DOUYIN_SEC_UID

        /** 抖音数字 uid scheme：不在候选列表（能唤起但落地页空白，需开放平台签名跳转）。 */
        private const val DOUYIN_SCHEME_UID =
            "snssdk1128://user/profile/2223882182?refer=web"

        /** 抖音分享短链：失效了换新的；必须先于 DOUYIN_URL 声明（const 不能向后引用）。 */
        private const val DOUYIN_SHORT = "https://v.douyin.com/jedVEHFUkuA/"

        /** 抖音主页当前唯一候选（分享短链）：长链会被浏览器接走，短链才落 App；https 候选只走第二轮裸发。 */
        private const val DOUYIN_URL = DOUYIN_SHORT

        /** 小红书私有 scheme 排第一（绕过 App Link 直接走 App 深链路由）；钉不上再裸发 XHS_URL。 */
        private const val XHS_SCHEME =
            "xhsdiscover://user/5ba6282c6b58b733daff0893"

        /** 小红书主页 https 长链（user/profile 后是 user_id），已降到第二道。 */
        private const val XHS_URL =
            "https://www.xiaohongshu.com/user/profile/5ba6282c6b58b733daff0893"

        /** 酷安主页（/u/ 后面是酷安的数字 uid）。 */
        private const val COOLAPK_URL = "https://www.coolapk.com/u/423329"

        /** 项目开源仓库：关于页入口与首次启动免责声明共用。 */
        private const val GITHUB_URL = "https://github.com/taksssss/carone"

        /** 点开始连接后 0.5 秒拉 Car+：留出首页画完第一帧显示「正在等待」的时间。 */
        private const val CAR_PLUS_DELAY_MS = 500L

        /** media3 起播宽容期 6.5 秒：建播放器/解码器/排渲染器比本地慢一个数量级。 */
        private const val M3_GRACE_MS = 6500L

        /** 投屏页按钮的底色（M3 filled tonal = surface-container + 12% primary 状态层）。 */
        private val CONTAINER_TONAL = 0xE61C1C1C.toInt()

        /** 投屏页按钮字色写死浅色：底色是写死的深色，跟主题会变深字看不见。 */
        private val ON_VIDEO_TEXT = 0xFFF2F2F2.toInt()

        private val CHANNEL_COUNT = CarlifeChannel.entries.size
    }
}
