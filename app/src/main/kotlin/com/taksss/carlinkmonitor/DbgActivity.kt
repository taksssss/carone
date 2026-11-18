package com.taksss.carlinkmonitor

import android.app.Activity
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
 * 车联小屏 —— 独立应用（`com.taksss.carlinkmonitor`）。
 *
 * 它只做一件事：**以「车机侧」的身份连上本机 Car+ 的 CarLife 通道，
 * 把 H.264 解到屏幕上，再把手指的滑动按 CarLife TOUCH 协议回写**。
 *
 * 整个过程不改组件、不冒充包名、不要 root / LSPosed / Shizuku —— 就一个普通应用。
 *
 * ### 一条实际会被卡住的时序，以及这里怎么解
 * ```
 *   1. 点「开始连接」→ 立刻开始轮询 CMD(7240)；Car+ 还没监听，就一直等（不设超时）
 *   2. 半秒后自动把 Car+ 叫到前台（那几条监听只有它自己 bind），本应用进后台
 *   3. Car+ 里点一次「连接」→ 端口起来 → 后台线程自动连上并跑完握手
 *   4. 回本应用 → Surface 重建 → 才回 0x18009 → 第一帧上屏，黑幕撤掉
 * ```
 * 第 4 步是关键：`0x18009` 是编码器的点火开关，提前回就等于让第一个 IDR
 * 落在没有 Surface 的时候，切回来只能看到黑屏。所以握手最后一步被「压」到画面就绪
 * （详见 [CarlifePlusLink.setHoldVideoAck]）。
 *
 * ### 兼容性
 *  - minSdk 33 / targetSdk 36 —— Android 13 一直到 Android 16/17 都能装能跑；
 *  - Android 15+ 强制 edge-to-edge：本页本来就是全屏 + 隐藏系统栏，不受影响；
 *  - Android 16+ 在**大屏（sw600dp 以上）**上会忽略 `screenOrientation`
 *    的锁定请求，这是系统行为、应用层绕不过去 —— 真遇到时画面会按等比居中，
 *    只是转成了竖屏方向，功能不受影响；
 *  - 纯 Kotlin + MediaCodec，没有 native 库，不受 16KB page size 要求影响。
 */
class DbgActivity : Activity(), CarlifePlusLink.Listener {

    /** 触摸 MOVE 的最小间隔：60Hz 够顺，再密只会把 TOUCH 通道灌满。 */
    private val ui = Handler(Looper.getMainLooper())

    /** 重连/退出正在后台走「断开 → 收尾」，这两个期间不许再触发（否则两路同时在关）。 */
    @Volatile
    private var reconnecting = false

    /**
     * 重连期间又有人要求重连（切输出方式、改分辨率都可能连着触发）。
     *
     * 以前 [reconnect] 看到 `reconnecting` 直接 return —— 那一次请求就白点了，
     * 现场表现是「从浏览器切回本地投屏，偶尔没断开重连，画面还是浏览器的」。
     */
    private var reconnectQueued = false

    /** 排队那一次要不要连「对端档位记忆」一起清（长按重连 / 换方向才会）。 */
    private var reconnectQueuedRelearn = false

    @Volatile
    private var quitting = false

    /** 正在打包导出：一次只能一个（连点两下会打出两个包，还互相抢文件）。 */
    @Volatile
    private var exporting = false

    /** 正在换 SurfaceView（防抖：换的时候会连锁触发两次 surface 回调）。 */
    @Volatile
    private var rebuilding = false

    private var link: CarlifePlusLink? = null
    private var decoder: H264Decoder? = null
    private var m3: M3Decoder? = null

    /**
     * 解码引擎：**默认本地 MediaCodec**，由设置页的「解码方式」决定。
     *
     * 本地解码是这条链路的基准线：没有时间轴、没有渲染器排队，解完立刻上屏，最跟手。
     * 曾经为了「少花屏」把默认换成 media3，后来按真机日志对清楚 —— 花屏的产地是
     * 「我们自己丢了一帧 P 帧」，换引擎不在这条因果链上（第 126 章）。而 media3 那层
     * 排队与追赶是能感觉到的（日志里长期 `Playback speed 1.2x`），所以默认换回本地，
     * media3 留在设置里备选。
     */
    private var useM3 = false
    private var audio: CarlifeAudio? = null

    /**
     * 导航播报的输出轨（TTS 通道 9241）。
     *
     * MEDIA 通道只带音乐 —— 导航播报走的是另一条通道，不接一条轨就是
     * 「音乐正常、导航没声音」。先单独一条 AudioTrack，后改为混进主轨。
     */
    private var nav: NavAudio? = null

    /** 导航播报的混音缓冲：播报在应用层叠进音乐那条 PCM，声卡上只留一条流。 */
    private var navMix: NavMix? = null
    private var avc: AvcStream? = null

    // ------------------------------------------------------------ 界面层

    private var prefs: Prefs? = null
    private var home: HomeScreen? = null
    private var settings: SettingsScreen? = null
    private var about: AboutScreen? = null

    /** 底栏（M3 NavigationBar）。投屏页要把它藏起来，否则画面被切掉一条 80dp。 */
    private var navBar: Ui.NavBar? = null

    /**
     * 三页（首页 / 设置 / 关于）的翻页容器 —— 它们是**平级**的，
     * 不再是谁盖在谁上面。三个 layer 字段仍然留着，它们就是 pager 的三个子视图。
     */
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

    /**
     * MEDIA 通道收到的音频字节数（**只在本机自连时累计**）。
     *
     * 本机自连那条路上我们不处理音频，所以 [CarlifeAudio.bytesIn] 永远是 0 ——
     * 判「音频真的被搬进互联通道了」只能在这里数。
     */
    @Volatile
    private var mediaAudioBytes = 0L

    /** 送去车机浏览器播放的字节数（和本机播放分开记，用户报「浏览器没声音」时要看它）。 */
    private var pageAudioBytes = 0L

    /** 浏览器发来的移动事件条数（只用于日志汇总）。 */
    private var pageMoves = 0

    /** TTS 通道收到的字节数，同上。 */
    @Volatile
    private var ttsAudioBytes = 0L

    /** 「音频走互联通道」这条提示这一轮连接已经弹过（强制提醒，没有「不再提醒」）。 */
    private var saidAudioWarn = false

    /** 该弹音频提示时应用不在投屏页/在后台 —— 等回到前台与投屏页再弹。 */
    private var pendingAudioWarn = false

    /** 「帧率」这条提示这一轮已经给过结论（提示过 / 判定不必提示）。 */
    private var saidFpsWarn = false

    /**
     * 实测到的**最高**帧率（0 = 一帧都还没测到）。
     *
     * 只要出现过超过 30 帧的画面，就认定手机端配的是 60 帧档。
     * 取**峰值**而不是瞬时值 —— 手机端发的是变率（VFR），画面不动就不发帧，
     * 瞬时值会低到 0，拿它当证据只会误报。
     */
    private var fpsPeak = 0

    /**
     * 累计「画面在动」的采样点数（见 [FpsHint.isActive]）。
     *
     * 这是「先证明画面真的动过，再说它慢」的那一步：刚连上时车联首页是定住的，
     * 手机端 VFR 又只在画面变化时发帧，那几秒测到的 0~3 帧**不能**当「卡」的证据。
     * 攒不够 [FpsHint.ACTIVE_SAMPLES] 个就一直是 [FpsHint.SKIP_STILL]，继续等。
     * 采样间隔 1 秒（[FPS_SAMPLE_MS]），所以这个数字就是「动了几秒」。
     */
    private var fpsActiveSamples = 0

    /**
     * 连续「跑不到 60 帧档」的采样数，以及这段连续窗口里「画面在动」的采样数。
     *
     * 一旦某个采样冲过 30 帧，两个都清零 —— 那说明这条流本来就能跑 60 帧档，
     * 起步那几拍的低帧不算证据。攒满 [FpsHint.QUICK_SAMPLES] 个就直接下结论，
     * 不再等那 20 秒（见 [FpsHint.quickVerdict]）—— **212 起这条捷径停用了**：
     * 误判太多，现在只认「看满 20 秒 + 峰值始终没超过 30」。这两个计数仍然在算，只给日志。
     */
    private var fpsLowStreak = 0
    private var fpsLowActive = 0

    /**
     * 观察的兜底截止时刻（`uptimeMillis`；0 = 还没开始）。
     *
     * 正常情况下这个循环会因为「判完了」而退出（不再重投）；只有一种情况会耗到它 ——
     * 用户连上之后一直不碰屏幕，画面全程静止、始终攒不够证据。那就安静地放弃，
     * 别一直每秒空转（也避免进后台之后还在轮询）。
     */
    private var fpsObserveEnd = 0L

    /**
     * 预热期的截止时刻（`uptimeMillis`；0 = 还没开始）。
     *
     * 第一帧上屏之后先跳过这一段再取样，见 [FPS_WARMUP_MS]。
     */
    private var fpsWarmUntil = 0L

    /**
     * 是否已经排了下一次采样。
     *
     * [maybeWarnFps] 有五个入口（进投屏页、切解码引擎、回前台、切页、新一轮），
     * 两个循环同时跑会把「画面在动」的采样点**数两遍** —— 10 秒的证据 5 秒就攒够，
     * 等于又变回「急着下结论」。所以同一时刻只留一个 tick 在排队（见 [scheduleFps]）。
     */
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

    /** 地址区（每条地址 + 一句「怎么连得上」，条目之间是灰线）。 */
    private var browserAddrList: LinearLayout? = null

    /** 「查看全部 N 个地址 / 收起」那一行（只有一条地址时不显示）。 */
    private var browserAddrToggle: TextView? = null

    /** 上一次刷进列表的地址串，只用来判断要不要重建 / 打日志。 */
    private var browserAddrKey = ""

    /**
     * 「改完分辨率立刻生效」的代号。
     *
     * 换档后会在几秒后检查对端到底有没有换过来；连续换档时只认最后一次 ——
     * 否则第一次的检查会把第二次刚发出去的请求判成「没生效」并触发重连。
     */
    private var sizeApplyGen = 0

    /**
     * 「刚改过尺寸档、新尺寸还没到位」的截止时刻。
     *
     * 这段时间里首页那一行显示**按新档位会报多大**（不是上一轮的实测值）。
     * 以前这里先取实测/协商值，用户改完档往下看，那一行还是旧数字，得等重连完成才变，
     * 看着像没生效 —— 用户的原话是「选项框显示的值没变，很不直观」。
     * 10 秒足够覆盖「补发 → 对端换尺寸 → 新 SPS」这一轮；到期没生效会走兜底重连，
     * 那时真实值本来就会变。
     */
    private var sizePendingUntil = 0L

    /**
     * 这台设备**吃不吃「补发 0x18007」**。
     *
     * 现场（OnePlus + Car+）实测：补发之后对端根本不重建编码器，流一直是老尺寸，
     * 于是每次改分辨率都要白等一整段判据才重连。记住这件事之后，第二次起直接重连，
     * 不再等 —— 反正结果一样，少等那两三秒。
     */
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

    /** 「访问地址」那一行（改完要立刻反映出来）。 */
    private var teslaAddrRow: Ui.Row? = null

    /** 地址卡里的「HTTPS 端口」那一行。 */
    private var browserPortRow: Ui.Row? = null

    /** 地址卡里的「HTTP 端口」那一行。 */
    private var browserHttpPortRow: Ui.Row? = null

    /** 地址卡里的「HTTP 自动跳转 HTTPS」那一行（Tesla 兼容时要强制关掉）。 */
    private var httpRedirectRow: Ui.Row? = null

    /**
     * 明文页面（http）的画面出口：本机解码 → ImageReader → JPEG。
     *
     * https 那条路（WebCodecs 直传）不需要它 —— 手机这边连解码都不做。
     */
    private var imagePump: ImagePump? = null

    /** 解码器现在是不是正往往 imagePump 的输出面上解。 */
    private var decodeForImages = false

    /** 正在显示的输入弹层（同一时间只允许一个）。 */
    private var askScrim: View? = null

    /**
     * 窗口还没拿到焦点时先记下这个输入框，等 [onWindowFocusChanged] 再弹键盘。
     *
     * 刚切进浏览器页那一刻窗口焦点还在别处：这时 `showSoftInput` 会让系统先弹一次
     * 再收回去（现场：键盘闪一下）。**不是靠延时解决的** —— 等的是焦点，不是时间。
     */
    private var pendingImeInput: android.widget.EditText? = null

    /** 上一轮 tick 时 6.6.6.6 在不在。变一次就重启一次解码（解不解码取决于它）。 */
    private var teslaWasRunning = false


    /**
     * 浏览器**全屏时**的尺寸（物理像素），`0,0` = 还没报过。
     *
     * 浏览器模式下这就是「车机那块屏有多大」：[encodeScreenSize] 直接返回它，
     * 于是「屏幕分辨率」档就是浏览器全屏的原始尺寸、「缩放分辨率」档是它缩到长边
     * 1920 —— 两档都跟着浏览器走，而不是跟着跑本应用那台设备的屏幕。
     *
     * 只认全屏那一份：不全屏时地址栏、标签栏还占着几百像素，拿它当基准的话
     * 投屏画面会比窗口小一圈（用户报的「比例/分辨率不对」有一半是这个）。
     * 页面报的是**物理像素**（自己乘过 devicePixelRatio），别再拿 dp 当像素用
     * （第 150 章 362×624 那个事故）。
     */
    private var browserFull = intArrayOf(0, 0)

    /**
     * SurfaceView 的回调。
     *
     * 单独存一份是因为 [rebuildSurface] 会换一个**全新的** SurfaceView 实例 ——
     * 新实例必须挂同一个回调，否则它永远不会走 surfaceCreated，解码器也就永远不会起来。
     */
    private var surfaceCallback: SurfaceHolder.Callback? = null

    /** 投屏页「画面到底有没有在走」的巡检起点（0 = 没在巡检）。 */
    private var ensureSince = 0L

    /** 巡检里重建过几次 Surface（最多两次，再多就是别的问题）。 */
    private var ensureRebuilds = 0

    /** 一轮「等首帧」的起点：media3 建播放器慢，不能按 1.5 秒就下判断。 */
    private var watchFrom = 0L

    /** 等首帧这件事的代数：每次重新开始都 +1，旧的那条计时链据此自行作废。 */
    private var watchToken = 0

    /**
     * 盖在画面上的黑幕。
     *
     * SurfaceView 的内容**不属于这个窗口**，视图本身画的东西没了，那一层像素还留在
     * 合成器里 —— 所以「断开 → 重新连上」的头一两秒，屏幕上会一直是上一轮的最后一帧。
     * 一块不透明的黑 View 直接把它盖住，等真正的第一帧上屏再撤（见 [hideCurtain]）。
     */
    private var curtain: View? = null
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

    /**
     * 「换完文本、等这一帧布局落定之后」要做的那次滚动（见 [refreshLog]）。
     *
     * 存着它只为一件事：下一次换文本时先把上一次的摘掉，别让监听器越叠越多。
     */
    private var logScrollFix: View.OnLayoutChangeListener? = null

    /**
     * 我们自己的某次 `scrollTo` 发生在什么时候（`uptimeMillis`）。
     *
     * 滚动监听里分不清「这一下是用户的手指还是我们代码」，只能用时间窗排除：
     * 刚滚过 120ms 之内的事件都算我们的（见 [scrollLogTo]）。
     */
    private var logScrollByUsAt = 0L

    /**
     * 用户最后一次**自己**滚动日志的时间（`uptimeMillis`）。
     *
     * 唯一用处：换文本后的二次校正在「用户刚动过手」时必须让路 —— 否则他正往上翻着看，
     * 100ms 后被我们拽回底部，比不跟随还恼人。
     */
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

    /**
     * Surface 被销毁的时刻（0 = 没销毁过）。
     *
     * [rebuildSurface] 是「摘下来立刻挂回去」，几十毫秒就回来；而**切到后台/被通话界面盖住**
     * 是秒级的。用这个时间差区分两种 `surfaceCreated`：后者要顺手把音频输出也重开一次
     * （通话期间系统把媒体流重路由过，回来时那条轨不一定还出声）。
     */
    private var surfaceGoneAt = 0L

    /** 「用户想连」：UI 上的运行/停止以它为准，不看建链线程此刻跑到哪一步。 */
    @Volatile
    private var linkWanted = false

    /**
     * 界面是否真的活着（[onCreate] 起来 → true，[onDestroy] 开头 → false）。
     *
     * [KeepAliveService] 拿它判断「通知上的重连/退出能不能派发到这个实例」。
     * 光看弱引用不够：Activity 已经 destroy、但对象还没被 GC 的窗口里，
     * `host.get()` 照样非 null —— 往那儿派发，`quit()` / `reconnect()` 全部落空，
     * 表现就是「点了没反应」。
     */
    @Volatile
    internal var alive = false

    /** 本次连接流程里有没有自动拉起过 Car+（一次连接只拉一次，免得反复抢前台）。 */
    private var carPlusOpened = false

    private var gesture = false

    /**
     * 这一笔手势走的是复合动作通道（`0x68001`）。
     *
     * 从 `ACTION_DOWN` 到 `ACTION_UP` 整笔都在复合通道上 —— 两条通道各维护一套指针状态，
     * 中途切换会让对端的状态机错位（第 110 章的现场）。
     */
    private var multiActive = false

    // 调试栏不提供「对照实验」按钮：它们只在某一次排查里有用，留在界面上只会被误点。
    //
    //   触摸:密文/明文   → 固定密文（9340 只在密文下能点）
    //   适配:关/开       → 固定关（needAdapterScreen 一开就废掉触控）
    //   尺寸:原生/1920   → 固定原生（原生尺寸这条路已经通了，退路用不着）
    //
    // 依据见 CarlifePlusLink 的对应注释；真要做对照实验时临时加回来即可。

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

    /**
     * 音频块的标准长度（TTS 的 0x40003 是定长 1024B）。
     *
     * TTS 通道不是只有音频：开始/结束播报、音量、播放状态这些控制帧也走这条通道，
     * 它们的解密结果是 protobuf/文本。这种块当 PCM 混进主轨，就是一小段「沙沙」的杂声
     * —— 长度跟音频块差一个量级，用长度就能挡掉，不必等听感来发现。
     */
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

    /**
     * 上次运行时留下的崩溃报告（没有崩过就是 null）。
     *
     * 它必须单独存一份：面板里的文字是 `崩溃报告 + 本次日志` 拼出来的，
     * 而 [AppLog] 只记本次运行的日志 —— 1.3 的「复制」只拷了日志，
     * 用户复制完贴过来的是半截，崩溃堆栈整段丢了。现在拼在 [copyLog] 里。
     */
    private var crashReport: String? = null

    /** 上一次运行留下的日志尾部（进程被系统杀掉时唯一的现场），正常退出则为 null。 */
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
            // 启动期任何一步炸掉都不许直接闪退：把堆栈画到屏幕上，用户截图/复制就能给过来
            showFatal("onCreate", e)
        }
    }

    private fun boot() {
        Crash.stage(this, "DbgActivity.onCreate: log-sink")
        attachLogSink()
        // 设置要先于任何界面/方向决定：首页竖屏、投屏方向、调试开关全都读它
        val p = Prefs(this)
        prefs = p
        // 日志记录与调试开关**无关**：默认一直记（DbgApp 里已经打开，这里只是把它
        // 写死一遍，防止将来有人在别处关掉）。调试开关只决定界面显示多少东西。
        AppLog.setRecord(true)
        fitMode = if (p.fit() == Prefs.FIT_STRETCH) TouchMap.MODE_STRETCH else TouchMap.MODE_FIT
        // 主题必须早于第一次 buildUi：颜色是构造 View 时读走的。
        // 亮/暗两套色板的语义位不同（40/100/90/10 与 80/20/30/90），不能只换一部分。
        Ui.applyTheme(this, p.themeMode())
        // 动态取色同样必须早于第一次 buildUi：它覆盖 primary 一族
        Ui.applyDynamicColor(this)
        Crash.stage(this, "DbgActivity.onCreate: orientation")
        applyOrientation()
        try {
            // 屏幕常亮**不在这里加**，跟着页面走（见 [keepScreenOn] 与 [showPage]）：
            // 只有投屏页需要它，停在首页/设置页时那盏屏该息就息。
            // **仍然不加 FLAG_FULLSCREEN**：那是「把状态栏藏起来」的老开关，跟 insets
            // controller 混用时会互相打架 —— 首页明明要显示状态栏，却因为这条 flag 一直
            // 出不来（edge-to-edge 下更明显）。投屏页要全屏，交给 hideSystemBars() 里
            // 那条正规的 insets 控制。
            // Android 15+ 强制 edge-to-edge：setStatusBarColor 已经无效，页面得自己处理 inset。
            // 关掉 decorFitsSystemWindows 之后，状态栏底下就是我们的页面底 —— 首页那两层
            // 用 applyInsets 让开，投屏页因为藏着系统栏，inset 是 0，照样铺满。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            }
            // 系统栏透明（35 起本来也是透明的，这里显式写一遍，免得 ROM 默认值不同）
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                // 必须写回去：getAttributes() 在个别 ROM 上给的是副本，光改对象不生效
                window.attributes = lp
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "Window flags failed (cosmetic only): $e")
        }
        // 注意：隐藏系统栏**不能**在这里做 —— 此时 decorView 还没建，
        // getInsetsController() 在部分新版系统上是 null 甚至直接抛异常。
        // 真正的调用点是 buildUi() 末尾的 setContentView → showPage。

        Crash.stage(this, "DbgActivity.onCreate: decoder")
        decoder = H264Decoder(object : H264Decoder.Listener {
            override fun onVideoSize(w: Int, h: Int) {
                if (w > 0 && h > 0 && (w != videoW || h != videoH)) {
                    videoW = w
                    videoH = h
                    videoKnown = true
                    // 改档后新尺寸到了：**当场认定成功**，不用等那 2.5 秒判据。
                    // 也顺手把「对端不吃补发」的结论翻回来 —— 它是真吃了。
                    if (sizePendingUntil > 0) {
                        AppLog.i(TAG, "Encoder size switch took: " + w + "x" + h
                                + " (new SPS, no reconnect)")
                        sizePendingUntil = 0
                        peerIgnoresResend = false
                    }
                    // 记下这一轮的真实大小：断开后首页还要靠它显示「上次 1920×1080」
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
                    resumeLevel = 0
                    // **顺序不能反**：先把画面层摆到真实尺寸，再撤黑幕。
                    //
                    // 之前是先 hideCurtain() 再 applyLayerSize()，中间那一帧的层还是
                    // 上一轮/协商值的比例（常见 16:9），而首帧是新尺寸（2.18:1）——
                    // 用户看到的就是「刚进去的过渡画面被拉伸一下才归位」。
                    // post 到下一帧再撤，是为了让 Surface 的 resize 先落地。
                    applyLayerSize(force = true)
                    (surfaceView ?: castLayer)?.post { hideCurtain() }
                    hint("有画面了 —— 直接在画面上滑动即可操作车联")
                    // 立刻强制摆一次：此时视频尺寸刚确定，SurfaceView 的 layout 参数
                    // 可能已经等于目标值（早退），但 Surface 缓冲区还是旧尺寸 —— 首次
                    // 连接画面没铺满就是这么来的。force 会重新下发并触发 resize。
                    applyLayerSize(force = true)
                    enterCast("first frame")
                    // 再补两次：一次赶在布局稳定后，一次赶在系统栏收起、可视区变大之后。
                    // 这两次也走 force —— 非 force 的话，「参数已对、缓冲区
                    // 还是旧的」那种情况它一次都修不上（早退），首次连接就停在小一号。
                    ui.postDelayed({ applyLayerSize(force = true) }, 150)
                    ui.postDelayed({ applyLayerSize(force = true) }, 500)
                    ui.postDelayed({ maybeWarnResolution() }, 800)
                    ui.postDelayed({ maybeWarnFps() }, 1600)
                }
            }

            override fun onError(why: String) {
                // 解码挂了是用户会直接看到的现象（黑屏），不能因为调试关着就不吭声
                ui.post { alert("解码失败：$why") }
            }

            /**
             * 解码器连续重启还是不出画 —— 问题不在码流，在那块 Surface 上
             * （硬解挂在已作废的 BufferQueue 上时不会报错，只会安静地不吐帧）。
             * 这里换一块新的 SurfaceView，等于给硬解一条全新的渲染队列。
             *
             * 回调在解码线程上，必须 post 回主线程再碰 View。
             */
            override fun onStall(restarts: Int, why: String) {
                ui.post { rebuildSurface("no frame from the decoder $restarts times: $why") }
            }
        })

        // media3 引擎：装不装得上看设置里的「解码方式」（默认本地，最跟手）。
        //
        // 装配仍然要在这里做完：切引擎只是改一个标志位，不重建对象 —— 重建会把
        // 「上一次记住的 Format」丢掉，那正是切引擎黑屏的来源。
        var wantM3 = p.decoder() == Prefs.DECODER_M3
        if (wantM3 && !M3Deps.ok()) {
            AppLog.w(TAG, "media3 selected in settings but dependencies are missing: "
                    + M3Deps.missing() + " -> using the local decoder this time")
            wantM3 = false
        } else if (wantM3 && media3TookUsDown(Crash.readLast(this))) {
            // 上一次就是 media3 把进程带走的：这一轮先回本地，别让用户再撞一次
            AppLog.w(TAG, "Last crash happened inside media3, using the local decoder for this run")
            wantM3 = false
        }
        useM3 = wantM3
        m3 = M3Decoder(this, object : M3Decoder.Listener {
            override fun onFirstFrame() {
                ui.post {
                    // 同本地解码：先摆层再撤黑幕（见 H264Decoder.onFirstFrame 的注释）
                    applyLayerSize(force = true)
                    (surfaceView ?: castLayer)?.post { hideCurtain() }
                    hint("有画面了（media3 硬解）—— 直接在画面上滑动即可操作车联")
                    applyLayerSize(force = true)
                    ui.postDelayed({ applyLayerSize(force = true) }, 150)
                    enterCast("first frame (media3)")
                    ui.postDelayed({ maybeWarnResolution() }, 800)
                    ui.postDelayed({ maybeWarnFps() }, 1600)
                }
            }

            override fun onError(why: String) {
                // media3 自己报了错（解不出来、Surface 丢了、解码器建不起来）：
                // 立刻切回本地解码继续出画面，别把「调试器」变成「黑屏器」。
                ui.post { fallbackToLocal(why) }
            }

            /**
             * media3 报出来的真实画面尺寸。
             *
             * 这条回调是「切回来之后触摸失灵」的解药：SPS 只在码流开头带参数集，
             * 回前台/重连之后可能很久都等不到新的 SPS，而 ExoPlayer 早就出画了。
             * 以前尺寸只从 SPS 读，于是 videoKnown 一直是 false —— 画面在动，
             * 手指却完全没反应（日志里那句 "Video size unknown" 就是这个状态）。
             */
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
        // 样本一律自带 SPS/PPS（175 章）：浏览器和本机解码器吃同一份字节。
        // B 图只在浏览器那条路丢，因为那边没有 ctts（PTS=DTS），B 图会按解码顺序显示。
        val webNow = prefs?.browserMode() == true
        avc?.sinkWantsParams = true
        avc?.dropNonRefB = webNow

        Crash.stage(this, "DbgActivity.onCreate: ui")
        buildUi()
        // 返回键：33 起走 OnBackInvokedDispatcher，34 起还能拿到跟手进度
        installBackHandler()

        Crash.stage(this, "DbgActivity.onCreate: link")
        // 优先接盘进程级链路（上一个 Activity 被系统收走时留下的）——
        // 七条通道、会话状态原样继承；进程里没有活的才新建。
        val old = sharedLink
        val lk = old ?: CarlifePlusLink().also { sharedLink = it }
        link = lk
        // 先把上次学到的「Car+ 自有档位」装回去，再算编码尺寸 —— 顺序不能反：
        // syncEncodeSize 走的是 setCarScreen，它内部会看 link 有没有记住的对端档位。
        val pw = prefs?.peerW() ?: 0
        val ph = prefs?.peerH() ?: 0
        // 只有「上一次是在随车联设置」才装回去。历史值仍然留在偏好里：
        // 选过「屏幕分辨率」之后它不会被删，只是不生效 —— 界面上还能选回来。
        if (pw > 0 && ph > 0 && prefs?.peerActive() == true) {
            lk.setPeerProfile(pw, ph)
        }
        // 浏览器全屏尺寸**跨进程**记着：重启后第一次握手就该报它。
        // 不装回来的话，页面还没连上时 `encodeScreenSize()` 只能退回手机屏，
        // 于是拿手机分辨率去和 Car+ 谈 —— 现场表现就是
        // 「每次重启应用，浏览器投屏分辨率又变回手机分辨率」。
        val bw = prefs?.browserW() ?: 0
        val bh = prefs?.browserH() ?: 0
        if (bw > 0 && bh > 0) {
            browserFull = intArrayOf(bw, bh)
        }
        // 投屏画面尺寸档：用户选过的装回去；没选过传「未设置」，由链路取默认值
        // （0.2.7 起默认 = 缩放分辨率，不分自动/手动）。也要在 syncEncodeSize 之前。
        lk.setSizeMode(sizeModePref())
        // 编码分辨率：我们扮的是车机侧，所以「车机屏幕」就是这台手机的屏幕。
        // 0x18007 里声明它 —— 能不能被采纳不取决于宽，而取决于握手时 0x18052 里的
        // DISABLE_RESOLUTION_OPTION（见 Pb.featureConfig）。
        // 方向也要跟着走：竖屏档就报竖的（见 encodeScreenSize）；转向后再补一次。
        // 每次都设一遍：Activity 重建/旋转后屏幕尺寸可能不同；只影响下一次握手。
        syncEncodeSize()
        lk.setListener(this)
        if (old == null) {
            lk.setTarget("127.0.0.1", 800)
            lk.setFirstFrame(CarlifePlusLink.FirstFrame.HANDSHAKE)
            // 一直等：用户可能要在 Car+ 里磨蹭半分钟才点「连接」
            lk.setMaxCmdAttempts(0)
            // 开局 Surface 必然还没有，先把 0x18009 压住
            lk.setHoldVideoAck(true)
            // 触摸封包：**固定密文**。
            //
            // 改成明文的理由是「9340 在手机端按 CarlifeCmdMessage 直接解 protobuf，
            // 6B 加密成 16B 会被整帧丢弃」。现场否掉了它：明文/密文两种都点不动，
            // 而密文且 0x18007 不带第 9 位时触控是好的。所以写死 true。
            lk.setTouchEncrypt(true)
            // 第 9 位 needAdapterScreen 同样写死关：一开就废触控。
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
        // 导航播报不再自建第二条轨 —— 混进主轨那一条 PCM 里。
        // 多一条流就多一次系统路由/音量策略的重算，那份策略改不动（反复试过的结论）。
        val mix = NavMix()
        // 起播前攒约 64ms（两块）再开口：对端按 32ms 一块送、我们按需一块块取，
        // 队列贴着 0 的时候一次网络抖动就是一段静音 —— 那就是「播报一顿一顿」。
        mix.setPrefillMs(64)
        navMix = mix
        au.setNavMix(mix)
        // 浏览器模式：把混好的成品 PCM 复制一份送车机浏览器。
        // 取的是混音之后的缓冲，所以导航播报也会一起过去（见 CarlifeAudio.tap 的注释）。
        // ★ 静音状态必须**在这里**落一次。
        //
        // `syncBrowserMode()` 在启动时跑得比这里早，那时 `audio` 还是 null，
        // `audio?.setMuted(...)` 就静默没生效 —— 现场表现就是「浏览器模式开着，
        // 手机喇叭照样响」，日志里连一句 `Local output muted` 都没有。
        syncLocalAudioMute()
        // 浏览器模式：音频从网络侧直接送给页面（见 CarlifeAudio.tapOnly）。
        // 这样换采样率时的「重建声卡」完全不参与，页面听到的只是网络的一次停顿。
        au.tapOnly = prefs?.browserMode() == true && prefs?.localAudio() != true
        au.tap = { b, off, len ->
            // 浏览器模式下声音**全给浏览器**（车机那一路已静音，见 [syncLocalAudioMute]）。
            // 本机打开网页也一样：同一份 PCM 只有一个播放器在放，才不会有回声
            val w = web
            if (prefs?.browserMode() == true && w != null) {
                // 音频线程换格式时会重建 AudioTrack，这段时间里它不调 tap ——
                // 页面那边就是「音频断了零点几秒」。这里把停顿量出来，
                // 下次「切换 44.1/48 时卡顿」就能对上是哪一段。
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
                // **统一成 48kHz 双声道再送**。页面那边就不做任何重采样了 ——
                // 44.1kHz 那种「只有 48k 正常」的现场，重采样这一步放在我们这边
                // （[Resample.Stream] 是已经在导航链路上验证过的），页面的播放器
                // 只负责「按 48k 往外放」，少一个会错的环节。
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
        // 「打开应用即连接」：开就直接走一遍完整的连接流程（启动会话 + 把车机端叫到前台）。
        // 默认**关**：打开应用就自己连、还把车机端顶到前台，正是最不想要的。
        // 注意它和「连接模式」不是一回事：这个开关只决定「现在连不连」，
        // 连接模式决定「走哪一家的通路去连」。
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
        Crash.stage(this, "DbgActivity.onCreate: done")
        showLastCrash()
        askNotifyPermission()
        // 冷启动时带 AUTO_RECONNECT（通知的「重连」按钮在 Activity 不在时拉起）：
        // 链路已经建好（上面 onCreate: link 段），可以直接重连。延迟一点等首帧布局稳了。
        if (intent?.getIntExtra(EXTRA_AUTO, 0) == AUTO_RECONNECT) {
            ui.postDelayed({ notifyReconnect() }, 300)
        }
    }

    /**
     * Android 13+ 要运行时通知权限。
     *
     * 没有它常驻通知不显示 —— 而保活服务照跑，状态栏看不到任何东西，
     * 「状态栏保活」就白做了。弹一次系统申请，用户不给也不强求
     * （服务本身不受影响，只是没有那行状态）。
     */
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

    /**
     * 日志落盘 + 「上次有没有正常退出」判定（落盘按连接分段）。
     *
     * 为什么非要落盘：「导航卡顿一下之后闪退」那次，从界面上复制出来的日志停在半行、
     * **一条异常都没有** —— 因为进程是被系统杀掉的（低内存 / 原生崩溃），Java 层
     * 根本来不及写任何东西，[Crash] 那套 uncaught handler 也接不住。
     *
     * 现在的办法是「先把日志落盘，再判断上次是不是活着出去的」：
     * ```
     *   启动时留下 carlinkmonitor-running.marker，正常 onDestroy 时删掉
     *   下次启动发现 marker 还在 → 上次没走完 → 把落盘日志的最后几 KB 贴到面板最上面
     * ```
     * 落盘不再是「一次启动一个文件」，而是 `filesDir/logs/` 下
     * **一次连接一个** `session-<时间戳>.log`，最多留 [AppLog.SESSION_FILES] 个 ——
     * 用户要的是「最近 5 次连接的日志」，而不是「最近 5 次启动」。
     */
    private fun attachLogSink() {
        try {
            val dir = logDir()
            val marker = java.io.File(filesDir, MARKER)
            runMarker = marker
            // 改名前留下的 marker 也要认：不认的话，升级后第一次启动就漏报「上次是
            // 被杀掉的」—— 而那恰好是升级后最想看的现场。认完顺手删掉旧的那份。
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

    /** 连接日志目录。**内部存储**：用户看不到也无所谓，导出时打包带走。 */
    private fun logDir(): java.io.File = java.io.File(filesDir, "logs")

    /**
     * 早期只落一个 `cldbg-last.log`（那时应用还叫 cldbg）。升级后第一次启动把它搬进
     * `logs/` 当一条历史。
     *
     * **这个文件名故意不跟着改名**：[LEGACY_LOG] 存在的意义就是「找出改名前留下的
     * 那个文件」，跟着改成 `carlinkmonitor-last.log` 就永远找不到它了。
     *
     * 不搬的话：那个文件永远不再更新（1MB 占着地方），而它恰恰是「上一次怎么死的」
     * 唯一现场 —— 正好是升级后第一次排查要看的东西。搬不动就删，别留半个别扭状态。
     */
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

    /**
     * 方向：**首页与设置页永远竖屏**，只有投屏页听设置的。
     *
     * 投屏方向三档：
     * ```
     *   自动   拿到 SPS 之后按投屏画面的宽高比决定；还没拿到时先按横屏等（投屏绝大多数是宽的）
     *   横屏   SENSOR_LANDSCAPE（正反都收）
     *   竖屏   SENSOR_PORTRAIT
     * ```
     *
     * Android 16+ 在 sw600dp 以上会忽略锁定请求（系统行为），忽略也不该崩。
     */
    private fun applyOrientation() {
        val p = prefs
        // 画中画里不跟手机方向转：窗口比例由 enterPip 的 aspectRatio 定，
        // 此刻 requestedOrientation 设什么都不会生效，反倒会在展开时弹一次旋转。
        if (inPip) {
            return
        }
        val want: Int
        if (page != PAGE_CAST || p == null || p.browserMode()) {
            // 首页/设置页：竖屏（正反都接受，别逼用户把手机转到「正」方向）
            // 浏览器模式下的投屏页：那块画面上只剩一张状态卡（画面送去车机浏览器了），
            // 没有要横过来的内容 —— 这时候用户是在自己手机上看地址，竖屏才对。
            want = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            // 投屏页：只看设置里的方向档，没有第三分支。所谓「自动」要等画面宽高才决定
            // 朝哪边转，实际就是「先横过去再竖回来」转两次；而方向是用户自己的选择，
            // 选一次比每次猜准。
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

    /**
     * 上次崩过就把报告贴到日志面板最上面，并自动展开。
     *
     * 这是「闪退」唯一能自救的办法：应用当场是看不到日志的，
     * 但下一次打开就能读到上一次留下的现场。
     */
    private fun showLastCrash() {
        val last = Crash.readLast(this) ?: return
        // 「复制」始终带得上它（见 copyLog），**但只在崩溃后的第一次启动里弹一次**。
        // Activity 会因为旋转、切深浅色、从浏览器模式回首页而反复走 onCreate ——
        // 早先那版每次都贴一遍，用户看到的是「崩溃提示一直挂着」，像还在崩。
        crashReport = last
        if (Crash.alreadySeen(this, last)) {
            return
        }
        Crash.markSeen(this, last)
        AppLog.w(TAG, "Previous run crashed at stage " + Crash.stageOf(this))
        showLog("════ 上次运行时崩溃 ════\n$last\n════ 本次日志 ════\n")
        hint("上次崩过 —— 详情已打开，点「复制」发给开发者")
    }

    /**
     * 启动期致命错误页：把堆栈直接铺在屏幕上。
     *
     * 比闪退强一百倍 —— 至少能复制。注意这里还会再往 [Crash.save] 写一份，
     * 这样即使系统马上把进程收走，下次打开也还看得到。
     */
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
            title.text = "启动失败：$where\n堆栈在下面，点右下「复制」发给开发者即可定位。"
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

    /**
     * 推一次连接状态到状态栏常驻通知 —— **唯一的推送入口**。
     *
     * 为什么不直接调 [KeepAliveService.update]：退出 / 主动断开是「先撤通知、
     * 再后台断链」，而断链过程里链路还会回调 `onState("已断开")`。那一下如果
     * 照常推过去，服务的 `wanted` 又被置回 true，刚撤掉的前台通知立刻重新长
     * 出来 —— 用户看到的就是「退出后通知还在」。所以只要 [quitting] 或
     * [linkWanted] 为 false，状态一律不再上屏。
     */
    private fun pushKeepAlive(text: String, sub: String, busy: Boolean = false) {
        if (quitting || !linkWanted) {
            return
        }
        KeepAliveService.update(this, text, sub, busy)
    }

    /**
     * 状态栏通知的「重连」按钮。
     *
     * [KeepAliveService] 在 Activity 活着时直接调到这里；[reconnect] 自己有
     * `reconnecting` 幂等，连点两下第二下会被挡掉。
     */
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
        // 把自己挂给保活服务：通知上的「重连 / 退出」才有直达的对象。
        // 注意**不在 onStop 摘**：按 Home 回桌面时 Activity 只是停下，
        // 通知按钮还该直达它（quit 在后台也能 finishAndRemoveTask）；
        // 只有 onDestroy 才摘。
        // 挂载点是服务**伴生对象**里的静态槽位，和 Service 实例是否已经创建无关 ——
        // startForegroundService 是排队执行的，这里不能假设实例已就位。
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

    override fun onResume() {
        super.onResume()
        resumed = true
        leavingByUs = false
        syncSystemBars()
        // 从别的应用切回来时，dispatcher 上的开关可能被系统重置过 —— 按当前页面重设一次
        syncBackCallback()
        // 回到前台：Surface 可能刚被重建过，画面层再按当前适配方式摆一次
        if (page == PAGE_CAST) {
            applyLayerSize(force = true)
            ui.postDelayed({ applyLayerSize(force = true) }, 200)
        }
        // 只压「还没握手」的那种情况：握手已完成后再压没有任何作用
        // （0x18009 只发一次），却会让日志看起来像「编码器被我们停住了」。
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
        // 从别的应用切回来：有时候画面会「有数据但不动」（Surface/播放器那一侧没接上）。
        // 这里不能只看「Surface 在不在」，还要看「帧到底有没有上屏」—— 见 armResumeWatch。
        if (page == PAGE_CAST) {
            armResumeWatch()
        }
        // 自动拉起 Car+ 被切后台打断了（这一轮一直没拉过）→ 回到前台补一次。
        // carPlusOpened 保证「从 Car+ 空手回来」不会又被弹进去，不会来回跳。
        if (linkWanted && !carPlusOpened && page == PAGE_HOME
            && link?.connectedCount() == 0
        ) {
            ui.postDelayed({ openCarPlusIfIdle() }, CAR_PLUS_DELAY_MS)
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
                // 不是用户退出（系统收走 / ROM 顺手 finish）—— 链路留给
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
        // 面板默认只显示这一段，落盘也换一个新文件，「★ 启动 / Env」这些关键行
        // 正好落在这一段的开头。手动连接、重连、自动重连全都走这里，所以只需一处。
        AppLog.beginSession()
        AppLog.i(TAG, "★ CarLink Monitor started, build " + Ver.STAMP
                + " (connection log " + AppLog.sessionNumber() + ", the last " + AppLog.SESSION_FILES
                + " are kept on disk)")
        // 状态栏保活：连接流程一开始就挂上前台服务。
        // 用户按 Home 回桌面、Activity 被系统收走，链路和这条通知都不断。
        KeepAliveService.start(this)
        try {
            AppLog.i(TAG, "Env: " + CarPlusLauncher.describe(this)
                    + " | device " + Build.MANUFACTURER + " " + Build.MODEL
                    + " | Android " + Build.VERSION.RELEASE
                    + " (API " + Build.VERSION.SDK_INT + ")")
        } catch (e: Throwable) {
            AppLog.w(TAG, "Could not read environment info: $e")
        }
        if (!CarPlusLauncher.hasCarPlus(this)) {
            if (peerMode()) {
                // 手动连接不碰 Car+：车联可能在本机，也可能在另一台设备上
                AppLog.i(TAG, "Manual mode: Car+ is not needed (this device or another one "
                        + "runs CarLife; the user opens it and picks the wireless link)")
            } else {
                AppLog.w(TAG, "Car+ is not installed, so there is no local CarLife service "
                        + "to connect to; offering the listen-only mode")
                if (!offerListenMode()) {
                    // 弹过窗就不再叠一条提示：没得切的时候才用一句话交代清楚
                    alert("本机没有车机端（com.oplus.ocar），这条路用不了")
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
     * 没有 Car+ 时给一条退路：切到「手动连接」，自己去打开车联。
     *
     * 只问一次（[listenOfferShown]）—— 每次重连都弹就成了骚扰；
     * 用户点过「不用」之后想改，设置页里随时能切。
     *
     * @return true 表示这次真的弹了窗（调用方据此决定要不要再补一句提示）
     */
    private fun offerListenMode(): Boolean {
        val p = prefs ?: return false
        if (listenOfferShown || quitting || p.connMode() == Prefs.MODE_PEER) {
            return false
        }
        listenOfferShown = true
        Ui.alert(
            this,
            "没有找到车联组件",
            "本机没有 com.oplus.ocar，「" + Prefs.connModeName(Prefs.MODE_OPLUS) + "」这一档用不了。\n\n"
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

    /**
     * 当前是不是「手动连接」模式。
     *
     * 判断散在十几处（建链、重连、拉 Car+、界面文案），统一走这里 ——
     * 以后再加模式也只改这一处。
     */
    private fun peerMode(): Boolean = prefs?.connMode() == Prefs.MODE_PEER

    /**
     * 浏览器模式下画面走「压缩帧直传」：本机不解码，页面用 MSE 解。
     *
     * 判据是「浏览器模式 + WebBridge 起来了」—— 服务没起来时没有接收方，
     * 那时仍然要正常解码，不然本机也黑。
     */
    private fun browserPass(): Boolean = prefs?.browserMode() == true && web != null

    /**
     * Tesla 兼容真的生效了没有：开关打开 **且** 6.6.6.6 确实在本机网卡上。
     *
     * 只认实测，不认开关 —— 授权被撤、ROM 回收接口时开关还亮着，但地址已经没了。
     */
    private fun teslaActive(): Boolean =
        (prefs?.teslaCompat() ?: false) && TeslaVpnService.running

    /**
     * 现在该不该「明文直服」。
     *
     * 两个来源：Tesla 兼容生效（那条链路只能明文 —— 车机浏览器没有「继续前往」），
     * 或者用户自己关掉了「HTTP 自动跳转 HTTPS」。其余情况明文请求一律 307。
     */
    private fun plainWanted(): Boolean =
        teslaActive() || prefs?.httpRedirect() == false

    /**
     * 把 [plainWanted] 推到正在跑的服务上。
     *
     * **不用重建监听**：`plainServing` 是每条连接进来时读的开关，改完下一跳就生效。
     */
    private fun applyPlainServing() {
        val w = web ?: return
        val want = plainWanted()
        if (w.plainServing == want) {
            return
        }
        w.plainServing = want
        AppLog.i("WEB", "Plain HTTP is now " + (if (want) "served as-is" else "redirected to https"))
    }

    /**
     * 断开投屏时把 Tesla 兼容关掉。
     *
     * 为什么必须关：那个 VPN 只是为了把 `6.6.6.6` 变成本机地址，**投屏断了它就没有
     * 意义了**，留着还占着系统里唯一的 VPN 槽位（状态栏一直挂着一个钥匙图标，别的
     * VPN 也用不了）。用户下次要连，再打一次开关即可。
     *
     * **只在「真的断开了」时调**：自动重连（[onRoundEnd] 里 linkWanted 仍为真）不能关，
     * 那会把车机上正开着的页面一起断掉。
     */
    private fun stopTeslaCompatOnDisconnect(reason: String) {
        val on = prefs?.teslaCompat() ?: false
        val running = TeslaVpnService.running
        if (!on && !running) {
            return
        }
        AppLog.i("WEB", "Tesla compat turned off (" + reason + ")")
        if (on) {
            prefs?.setTeslaCompat(false)
        }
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
            // 第一次用要用户在系统对话框里点「确定」，结果在 onActivityResult 里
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
        TeslaVpnService.start(this)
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
                if (prefs?.teslaCompat() == true) {
                    // **只发一次 start**：stop 之后紧跟 start，两条命令会被系统合并，
                    // 新地址那次常常落空（现场：一直提示正在配置）。
                    // 换地址由 [TeslaVpnService.apply] 自己「先拆再建」。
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

    /**
     * 地址能不能用。
     *
     * 只收 IPv4 单播（车机浏览器按点分十进制输入），并且**不能等于占位 tun 的地址**
     * `192.168.229.229` —— 那个地址我们自己已经用了，撞上就等于把占位接口变成业务入口。
     */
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

    /** 改浏览器端口：校验 → 落盘 → 重启监听（旧端口上的页面会断开，需重新打开）。 */
    /**
     * 改端口。[https] 决定改哪一个 —— **两个口不许相同**，也不许占用 CarLife 那七个。
     *
     * 两个口撞在一起的后果不是「谁能赢」而是「谁的监听先绑上谁活」：明文那条会
     * bind 失败，于是 http 打不开、307 也不会出现。所以这里必须拦住。
     */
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

    /**
     * 文本输入弹层：**自己画**，跟首页/设置页同一套（28dp 圆角卡片、Coui 配色）。
     *
     * 以前用系统的 `AlertDialog`：M2 的直角白卡、蓝色按钮，和这个应用里所有的
     * 28dp 圆角卡片摆在一起像两个应用。代价是自己处理遮罩、键盘和关闭时机，
     * 但只有这一处输入，值得。
     */
    private fun askText(title: String, value: String, hint: String, onOk: (String) -> Unit) {
        // **挂到 android.R.id.content，不挂 castLayer**：浏览器页的入场/返回动画
        // 会整块替换画面层（截图 + 平移缩放），弹层要是它的子 View，动画一结束就
        // 跟着被移除 —— 表现就是「刚点进去就点，键盘弹起来又收回去」。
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

        // 入场：卡片从下方轻轻升起 + 淡入；遮罩同时淡入。
        // **不用 translationY 做入场**：那个量要留给 ime 位移，混着用会互相覆盖。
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

        // 弹键盘：**要等挂上去、而且要让出一帧**。
        //
        // 直接 post 里弹，刚进浏览器模式时（页面还在做入场动画、overlay 正在
        // requestApplyInsets）会被系统先弹后收 —— 现场表现是「键盘闪一下就没了」。
        // 多等 120ms，并确认这个弹层还在、焦点还在输入框上。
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

    /**
     * 跳到系统的「个人热点」设置。
     *
     * 没有公开的「直接打开热点页」的 API：各家 ROM 的入口不同，
     * 依次试无线设置 → 热点设置 → 连接设置，全都打不开就把话说明白。
     */
    private fun openHotspotSettings() {
        val tries = listOf(
            "android.settings.TETHER_SETTINGS",
            android.provider.Settings.ACTION_WIRELESS_SETTINGS,
            "android.settings.TETHER_PROVISIONING_UI"
        )
        for (action in tries) {
            try {
                startActivity(android.content.Intent(action))
                return
            } catch (t: Throwable) {
                // 这个 ROM 没有这一页，试下一个
                val ignored = t
            }
        }
        notifyUser("这台手机打不开热点设置，请到「设置 → 连接与共享 → 个人热点」手动打开")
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
            val show = (prefs?.httpRedirect() ?: true) && !forced
            row.toggle?.let { if (it.isChecked() != show) it.setChecked(show, false) }
            row.view?.alpha = if (forced) 0.45f else 1f
            val want = if (forced) {
                "Tesla 兼容只跑明文，此项已自动关闭"
            } else {
                "关掉后 http 地址直接以明文打开（画面改走 WebRTC）"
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
        // **先把两行的值刷掉**，再取说明控件：说明控件可能已经随着页面重建没了，
        // 放在前面会让「改了端口但那一行不动」变成必然。
        teslaAddrRow?.value?.text = addr
        browserPortRow?.value?.text = "" + port
        browserHttpPortRow?.value?.text = "" + plainPort
        val t = teslaSubText ?: return
        // Tesla 只认明文（证书错误页没有「继续前往」），所以这里给的一定是 http，
        // 端口也一定是**明文那个口**（两个口是分开的）
        val url = "http://" + addr + ":" + plainPort
        val text = when {
            !on -> "只认固定地址的车机浏览器（Tesla）用它。打开后 " + addr +
                " 就是这台手机，上面的地址照旧可用。"
            running -> "① 打开手机热点，让车机连上这个热点\n" +
                "② 车机浏览器打开 " + url + "\n" +
                "③ 这条是明文 http，不会弹证书提示；画面走 WebRTC，触摸和声音都正常"
            else -> "正在配置 " + addr +
                "…没反应就检查系统里的 VPN 授权（部分系统会在锁屏后收回）"
        }
        if (t.text.toString() != text) {
            t.text = text
        }
    }

    /**
     * 让拼帧器丢掉半张图、等下一个关键帧重新对齐。
     *
     * **浏览器模式下直接不做**：本机没有解码器，页面是按「关键帧 → P 帧」自己起播的，
     * 拼帧器这边「丢尾巴 + 关闸」只会让页面白等 1~2 秒（日志里那几行
     * `Dropped a half frame` 就是它，每次 Surface 重建都会来一次）。
     */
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
                // 图片链路的 ImageReader 是固定尺寸的：对端换了分辨率就得重建，
                // 否则新画面会被裁掉一块（页面那边看到的就是「右下角少了」）
                if (imagePump != null) {
                    stopImagePump()
                    ensureImagePump()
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
                // 参数集**每张关键帧都补发一次**（几秒才一次，几十字节）。
                //
                // 只发「尺寸变化那一次」的话，页面要是在那之前/之后才连上来、或者
                // 建 MSE 失败重试一次，就再也拿不到参数集 —— 表现是「有声音没画面」。
                // 页面侧对完全相同的一份参数集是幂等的（不会重建 MSE）。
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
                    // 单独兜一层：参数集这里出错不该把**这一张关键帧**一起吞掉
                    // （第 160 章就是这么丢的：一个越界异常被外层 catch 吃掉，
                    //  于是每张 IDR 都没送出去，页面永远等不到关键帧）
                    try {
                        web?.pushVideoConfig(wh[0], wh[1], sps, pps)
                    } catch (t: Throwable) {
                        AppLog.e(TAG, "Pushing the video config failed", t)
                    }
                }
                web?.pushVideo(au, key)
                // **明文页面要 WebRTC 时，这一份还得再喂给本机解码器。**
                //
                // 转发那一份是给 https 页面（WebCodecs）的；WebRTC 那条链路是
                // 「本机解码 → OES 纹理 → 硬件编码 → SRTP」，没有这一步就没有画面。
                // 0.3.1 恢复 WebRTC 时只接上了 startDecoder 那一半，这里漏了 ——
                // 现场表现是「有声音、没有图像」，日志里 `outbound-rtp sent=0KB`，
                // 解码器停在 `waiting for the first AU`。
                if (decodeForImages && imagePump?.isRunning() == true) {
                    try {
                        decoder?.setCodecConfig(sps, pps)
                        decoder?.feed(au)
                    } catch (t: Throwable) {
                        AppLog.e(TAG, "Feeding the local decoder for images failed", t)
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

    /**
     * 把当前引擎挂到这块 Surface 上。
     *
     * 顺序不能反：media3 的 `start()` 里会新建 [M3VideoSource]，
     * 先 `setVideoFormat` 再 `start` 等于把 Format 交给一只马上被扔掉的对象 ——
     * 新 source 没有 Format，`SampleQueue` 就一直不格式化，帧全被挡在 staging，
     * 屏幕全黑。所以现在是「先建、再喂格式」。
     */
    private fun startDecoder(h: SurfaceHolder) {
        startDecoder(h, true)
    }

    /**
     * @param allowReplay 允许重放缓存的关键帧。只有「缓存那一段确定是干净的关键帧」时才该为 true：
     *                    一次「重放旧帧 → 解码器一帧都不吐」之后，那段字节就已经不可信了，
     *                    再重放只会把新解码器带进同一个坑（换 5 个解码器实例、换 1 次 media3、
     *                    1 次 SurfaceView 全都黑，就是每次都先喂同一段坏字节）。
     */
    private fun startDecoder(h: SurfaceHolder, allowReplay: Boolean) {
        val a = avc
        if (browserPass()) {
            val pump = imagePump
            if (pump == null || !pump.isRunning()) {
                // **浏览器模式默认本机不解码。**
                //
                // 画面走「压缩帧直传」：手机只管把对端的 H.264 原样转发出去，
                // 页面用 WebCodecs 解 —— 延迟最低、CPU 最省。
                // 只有明文页面（http，没有 WebCodecs）才需要下面那条：
                // 手机解得出来、压成 JPEG 再送过去。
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
            // 本地解码必须有卡死看门狗（以前解到 RTC 纹理时会关掉它）
            decoder?.stallWatch = true
            decoder?.start(h.surface)
        }
        // 新解码器只认关键帧起步。缓存里那段要是「以 IDR 开头」的干净 AU，重放一次屏幕立刻有东西；
        // 否则宁可等对端下一个 IDR（约 1~2 秒），也不要拿一段可疑字节去试 —— 试坏的代价是永久黑屏。
        //
        // 关键在于 keyWithParams()：缓存的关键帧一定带上 SPS/PPS。对端只在视频初始化那一帧
        // 带参数集，之后每个 IDR 都是裸的 type 5；日志里「带 7,8 的那次出画了，
        // 只有 5 的那些一次都没出」—— 差别就在这几十个字节。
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

    /**
     * 换一块全新的 SurfaceView —— 解码器那层能做的都做完了还是黑，就只剩这个可能：
     * **硬解挂在一块已经作废的 Surface 上**。
     *
     * 为什么必须换 View 而不是「重新 start 一次」：[H264Decoder.start] 用的是
     * `holder.getSurface()`，只要 SurfaceView 自己没重建，拿到的还是同一块
     * BufferQueue —— 一条已经作废的队列再配置一遍，硬解照样一帧不吐（也不会报错）。
     * 把 View 摘下来再挂回去才会走 `surfaceDestroyed → surfaceCreated`。
     *
     * **闪退就出在这里**：旧实现 `root.removeView(surfaceView)` 找错了
     * 父容器（SurfaceView 挂在投屏层 [castLayer] 上，不在 `root` 里），
     * removeView 什么都没做，紧接着 addView 就抛
     * `IllegalStateException: The specified child already has a parent`。
     * 现在按真实父容器换，并且换的是一个新实例（旧实例的 BufferQueue 已经不可信了）。
     */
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
        hint("画面停住了，已换一块新 Surface 重来（$why）")
        ui.postDelayed({
            rebuilding = false
            ensureSince = 0
            ensureRebuilds = 0
        }, 3000)
    }

    /**
     * 上次的崩溃报告里有没有 media3 / ExoPlayer 的痕迹。
     *
     * 比「装个标志文件」靠谱：ExoPlayer 的 HandlerThread 上抛的异常我们接不住，
     * 进程直接没了，标志文件根本没机会更新；但 [Crash] 的兜底处理器已经把它写进了
     * `last-crash.txt`，读它就知道上次是不是 media3 把进程带走的。
     */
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
            // 想切到 M3 但依赖不全：直接拒绝，别让用户点了按钮之后闪退
            hint("media3 依赖不全，只能本地解码：" + M3Deps.missing())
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
        hint("解码引擎：" + engineName() + "（等对方新的关键帧，约 1~2 秒）")
    }

    /**
     * media3 出问题时的降落伞：关掉 ExoPlayer，原地换成本地 MediaCodec 继续解。
     *
     * 换引擎不重连 —— 会话还在、帧还在流，只是换个人解。切完把 Surface 重新挂一遍，
     * 因为 [H264Decoder.stop] 已经把输出的 Surface 放了。
     */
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
        hint("media3 不行，已退回本地解码（等新的关键帧）")
    }

    /**
     * 解码器重启之后盯一眼：1.5 秒还没出画，就把「在等关键帧」说出来。
     *
     * 本地 MediaCodec 与 media3 都一样 —— 解码器只认 IDR 起步，之前的 P 帧全解不出来。
     * 用户看到的就是「切回来一片黑」，而日志里什么错误都没有。把等待的原因写在提示栏，
     * 比让他怀疑是应用坏了强。
     */
    private fun watchFirstFrame(why: String) {
        watchFirstFrame(why, 0)
    }

    /**
     * @param deferred 因为「流还没开始」而推迟了几轮。判据见 [WatchGate]。
     */
    private fun watchFirstFrame(why: String, deferred: Int) {
        // 浏览器模式本机**不解码**（压缩帧原样转给页面），renderedTotal() 永远是 0。
        // 看门狗会把「没有上屏帧」当成黑屏，一路走到 retryWithFreshKey()：清掉
        // AvcStream 缓存的 IDR、stopDecoders/startDecoder、弹「黑屏自救」提示 ——
        // 全是本机解码器的顾虑，在直传链路上只会让页面白等一个 IDR（对端 3~15 秒
        // 才发一个），还把日志刷得像解码器坏了。整条链在这里直接不跑。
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
            // ★ 门禁：**流还没开始的时候，黑屏不成立**。
            //
            // 日志把这条钉死了：02:40:34 启动、七通道 02:40:37.9 才连上，
            // 而 1.5 秒的看门狗在 02:40:35.9 / 02:40:37.4 / 02:40:38.9 连放三级自救
            // （扔关键帧 → 换 SurfaceView → 换 media3）。用户看到的就是
            // 「还没开始连，本地解码就急着切到 M3」。
            //
            // 三级自救换的全是「解码这一侧」的变量；对端一个字节都没来时，换什么都没画面。
            // 判据收进 [WatchGate]（纯逻辑，PC 自测第 [17] 组钉着）。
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
                hint(if (chunkSeen == 0L) "等 CarLife 开始送流…" else "等第一个关键帧（IDR）…")
                watchFirstFrame(why, deferred + 1)
                return@postDelayed
            }
            // media3 的宽容期：ExoPlayer 要建解码器、排渲染器，再等一个 IDR，
            // 6 秒内不动它 —— 闪退就是「1.5 秒就宣判、3 秒就换 Surface」撞出来的。
            val total = if (watchFrom == 0L) waited else System.currentTimeMillis() - watchFrom
            if (useM3 && total < M3_GRACE_MS) {
                hint("media3 正在起播，再等一会儿…")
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
            else "黑屏：还没收到关键帧（IDR），看日志里 VIDEO 通道")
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

    /**
     * 自救第一级：把「缓存的旧关键帧」这个变量换掉。
     *
     * 它已经被证明叫不醒解码器了，留着只会在下一次重建时继续害人。清掉之后
     * 打开只放行关键帧的闸门，等对端一个新的 IDR —— 那一帧一定自洽（自带参数集、
     * 自带参考），是唯一能让硬解无条件开始工作的起点。
     */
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
        hint("黑屏自救：等对方新的关键帧…")
    }

    /**
     * 自救第三级：本地解码救不回来，换 media3。
     *
     * 依据是实机对比 —— 同样是切后台回来，m3 正常、本地黑；本地换了 5 个解码器实例、
     * 1 块 SurfaceView 也没救回来。与其继续在本地这条路上换变量，不如换一条被证明能走的路。
     */
    private fun fallbackToM3(why: String) {
        if (useM3 || !M3Deps.ok()) {
            return
        }
        if (prefs?.browserMode() == true) {
            // 浏览器模式下**不许**自动切 media3：那条路的输出面在 ExoPlayer 手里，
            // WebRTC 就拿不到帧了（现场：热点下 WebRTC 整个不生效，只能走 10~15 帧的
            // MJPEG）。宁可让本地解码再试一轮，也别把唯一的流畅通路掐掉。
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
        hint("本地解码出不来，已换 media3（$why）")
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
            ui.post { hint("开始收到视频块，等第一个 IDR…") }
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
            // 用户在桌面上拉着状态栏一眼能看到现在连到什么程度
            val all = total > 0 && connected >= total
            // 通知只报「阶段」，**不报 n/t 进度**。
            // 通知的刷新走系统通道（低优先级渠道还会被合并/延后），和界面上的
            // 计数天然不同步；两个数字对不上反而让人以为连接出问题了。
            // 分辨率同理不再进标题 —— 那也是一串会变、容易不一致的数字。
            val title = when {
                !linkWanted -> "已断开"
                connected == 0 -> if (peerMode()) "正在找对端" else "等待车机端连接"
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
                enterCast("channels connected")
            }
        }
    }

    /**
     * 自动重连：一轮会话结束后由建链线程回调（非主线程），这里把清理搬到主线程。
     *
     * 不清的话，新一轮的视频会续在上一轮的时间轴上 —— 老 [AvcStream]
     * 带着半帧数据等下一个切片，画面就会停在最后一帧，看起来正是「卡住不动」。
     */
    override fun onRoundEnd(round: Int, why: String) {
        val wasLive = castingLive()
        ui.post {
            if (quitting) {
                return@post
            }
            AppLog.i(TAG, "Round $round ended ($why"
                    + "): resetting decoders, waiting for the next round")
            // 每一次「对端把会话收了」都算一次新的协商机会，因此重新给一个自动重握名额。
            // 现场最需要它的场景：在 Car+ 里改分辨率 —— 它会先收掉会话，新一轮握手如果
            // 撞上手动档位，就得靠「学到尺寸后再握一次」把那个点不动的确认框躲过去。
            // 原来只有用户按「连接/重连」时才给名额，切换分辨率这条路上名额早就用光了。
            if (autoRelearnLeft < 1) {
                autoRelearnLeft = 1
            }
            resetStream()
            if (!linkWanted) {
                // 用户已经按过「断开」（这一轮只是对端把收尾做完）：VPN 一起还回去
                stopTeslaCompatOnDisconnect("session ended, not reconnecting")
            }
            hint("会话结束（$why）—— 正在自动重连，不用管它")
            pushKeepAlive("自动重连中", why, busy = true)
            // 和 onState 同一个理：会话死活变了，返回手势的归宿（画中画 vs 回桌面）
            // 也得跟着换。
            if (castingLive() != wasLive) {
                syncBackCallback()
            }
        }
    }

    /**
     * 端口一直没建起来 —— 把 Car+ 叫醒。
     *
     * **只给「OPPO、一加、真我」那一档用**：手动连接不碰 `com.oplus.ocar`。那一档是给其他
     * 系统、或者局域网里另一台手机用的，本机有没有 Car+ 完全无所谓；就算要在本机自己身上连，
     * 也是用户自己去打开车联、选「百度CarLife+ 无线连接」，不由我们替他把 Car+ 顶到前台。
     *
     * **Car+ 不会自己把七条端口开出来**：它要把界面亮出来、用户在里面点一次「连接」，
     * 那之后 7240 才开始监听。这一下点击谁也替不了 —— 所以这里拉它，并在首页状态 /
     * 保活通知上写清「去 Car+ 界面点一下连接」。
     *
     * 每 6 秒最多催一次（[CAR_PLUS_NUDGE_MS]），别把它刷成「反复抢前台」。
     */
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
            val now = System.currentTimeMillis()
            if (now - lastCarPlusNudge < CAR_PLUS_NUDGE_MS) {
                return@post
            }
            AppLog.i(TAG, "Round " + round + ": nothing answers on the CarLife ports (attempt "
                    + attempt + ") — opening Car+ so its seven ports can come up")
            if (attempt >= 25) {
                // 二十几次都没人监听：多半是上一轮会话没被收干净，组件还挂在「已连接」。
                // 杀掉它再拉起，比继续干等有效（见 CarPlusLauncher.killBackground）。
                CarPlusLauncher.killBackground("nothing listens on the CarLife ports any more")
            }
            pushKeepAlive("等待连接", "去车机端界面点一下连接", busy = true)
            goCarPlus()
        }
    }

    /** 上一次「催 Car+ 起来」的时间戳（节流用，见 [onNeedCarPlus]）。 */
    private var lastCarPlusNudge = 0L

    /**
     * 链路报告「Car+ 有自己的分辨率档位」—— 记进偏好，下次开进程直接用。
     *
     * 为什么非存不可：手动档位下我们每报一次屏幕尺寸，车机上就弹一次
     * 「需要确认修改分辨率」，而那个框**整块画面的触摸都进不去**（现场点不动）。
     * 只放内存的话，进程一被杀（车机后台待久了很常见）记忆就没了，
     * 用户下次打开又要撞一次、再弹一个点不动的框。
     *
     * `w <= 0` 是「忘掉」。两个来源：用户点了「重连」（他在 Car+ 里改了设置），
     * 或者对端这次编出来的正好是我们请求的尺寸（说明它回到了默认档位）。
     */
    /**
     * 对端按自己的尺寸编，但我们**没有**在跟随它：只把这一对记下来。
     *
     * 用途只有一个 —— 首页「投屏画面 / 浏览器画面」点开时能看到
     * 「随车联设置（W×H）」是多少。**绝不改「正在跟随」那一位**。
     */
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
                // 学到一个**新的**对端档位：此刻车机上多半正挂着「需要确认修改分辨率」的框，
                // 而那个框把整块画面的触摸都吃掉了（现场点不动）。再握一次手就带着新尺寸
                // 去谈，框不会出现 —— 这是唯一不需要用户去点那个框的办法。
                // 名额见 [autoRelearnLeft]：用户按「连接/重连」各给一次，对端每收一次
                // 会话再补一次（切换分辨率的路上就靠这个）。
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

    /**
     * 还允许几次「学到对端档位后自动重握一次」。
     *
     * 三个来源：用户按「开始连接」= 1、按「重连」= 1、对端收掉会话（[onRoundEnd]）补到 1。
     * 有上限是必要的：对端档位如果在切换过程中抖动，无上限的重连就变成
     * 「屏幕一直黑着不停重连」。
     */
    private var autoRelearnLeft = 1

    /** 两次催 Car+ 的最小间隔：太频繁会把前台刷成一团。 */
    private val CAR_PLUS_NUDGE_MS = 6000L

    /**
     * MEDIA 通道：`0x30001` 是**加密的**音频参数，`0x30006` 是**明文** PCM。
     *
     * 抓包实证（19:26 会话）：
     * ```
     *   0x30001 16B = 717d88ba…（AES/ECB 密文）
     *        解出来 08 c4d802 10 02 18 10 → 44100Hz / 2 声道 / 16bit
     *   0x30006 4096B = 1b00afff1400a8ff…（S16LE 采样，不是密文）
     * ```
     * 所以这里只解参数帧，PCM 直接进 AudioTrack。
     */
    private fun onMedia(f: CarlifeFrame) {
        val a = audio ?: return
        // 本机自连（127.0.0.1）**一个字节都不处理**：音频本来就在这台机器里，
        // 再解一遍既多余、又必然和车机自己的输出打架。那种情况只数一下字节数，
        // 由 [maybeWarnTunnelAudio] 提醒用户去关掉「互联通道传输音频」。
        // 只有连的是另一台设备（局域网）时才需要我们来解码播放。
        // （浏览器模式在 [audioPlayback] 里已经算作「要解码」，送到车机那一路
        //   走的是 [CarlifeAudio.tap]，取的是混完导航之后的成品）
        if (!audioPlayback()) {
            mediaAudioBytes += f.body.size
            return
        }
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

    /**
     * TTS 通道（9241）→ 导航播报（[NavAudio]）。
     *
     * **这条通道的消息号没有文档**，所以不认 id、只认「形状」：
     * ```
     *   短包（≤64B）→ 先当参数帧：会话密钥 AES 解 → protobuf{1:采样率,2:声道,3:位深}
     *   大包，rms≈18918 → 密文：先解密再播（解不开就丢，播密文只是噪声）
     *   大包，rms<12000 → 明文 S16LE：直接播
     * ```
     * 每个**新出现**的 id 都写一行日志 —— 让用户复现一次导航，日志里就能看出哪个 id
     * 是参数帧、哪个是数据帧，下一版直接把它写死，不用再靠猜。
     */
    private fun onTts(f: CarlifeFrame) {
        val body = f.body
        if (!audioPlayback()) {
            ttsAudioBytes += body.size
            return
        }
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
                // ⚠ Aes.decrypt 解密失败时**返回入参本身**（不是 null）—— 所以必须按引用判，
                //   否则 PKCS5 校验没过的那一块永远走不到 decryptRaw 兜底，
                //   直接被当成「密文解不开」丢掉。日志里每几秒就有 2~3 块这样丢掉，
                //   播报的 PCM 流被挖出 32ms 的空洞（听感就是「顿一下」）。
                if (dec === body || dec == null || dec.isEmpty()) {
                    dec = Aes.decryptRaw(key, body)
                }
                if (dec != null && dec.isNotEmpty() && dec !== body) {
                    data = dec
                    s = PcmProbe.scan(dec, dec.size)
                }
            }
            // ★ 取证（先于一切判断）：这块数据到底长什么样，比「猜格式」可靠得多。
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
                // 用户一听就知道，比让导航一直哑着强。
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
                // ★ 判据从「rms >= 16000 就当密文丢」改成「看相邻样本还有没有相关性」。
                //
                // 只看响度分不开这两件事：AES 密文的 rms 稳定在 18918 附近，而**一句重音播报**
                // 的 rms 也能到 16000~18500 —— 现场日志里正是这样（rms 18471/18263/…/16256，
                // 一路跟着语音包络往下走）。按旧判据一次丢掉 8 块，也就是 32ms × 8 = 256ms，
                // 播报听着就是「一顿一顿」。
                //
                // 人声的相邻样本几乎连续（E|s[n]-s[n-1]|/rms ≈ 0.1~0.4），密文/噪声互不相关
                // （≈1.1），这个差别比响度可靠得多。判成噪声才丢 —— 那才是真解不开的密文，
                // 硬播只会是一段刺耳的沙沙声。
                // ★ 判的是**准备播出去的那份**（data），不是信封（body）：
                //   解密成功时 body 还是密文，拿它判噪声必然为真 —— 那些响度较高的
                //   正常播报块就会被成批误杀。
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
            // ★ 只把「和音频块同一量级」的数据当 PCM。
            //   TTS 上除了 0x40003 的音频块，还有开始/结束播报、音量之类的控制帧，
            //   它们的解密结果是 protobuf/文本 —— 当 PCM 混进主轨就是一小段杂声。
            //   音频块是定长 1024B，控制帧通常几十字节，差一个量级，长度足以分辨。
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
     * 判 `0x30006` 到底是明文 PCM 还是密文 —— **用统计量判，不靠猜**。
     *
     * 抓包结论是明文（`1b00 afff 1400 a8ff` 是连续的小幅度采样），但那是早期版本。
     * 会话一旦启用内容加密，对端把 PCM 也加密掉是完全可能的，而**密文播放出来的听感是
     * 「沙沙的噪声」甚至被系统当成无效数据** —— 用户描述成「没声音」一点也不奇怪。
     *
     * 判据用 [PcmProbe]：正常音乐/人声的 rms 落在 500~8000，而 AES 输出的每个字节
     * 都均匀分布，rms 恒定在 18918 上下。所以：
     * ```
     *   rms < 12000                          → 明文（正常数据不会那么"白"）
     *   解密成功 且 解密后 rms 明显更低        → 密文
     * ```
     * 连判 3 块、2 票为准 —— 明文块有 1/256 的概率恰好通过 PKCS5 解包，
     * 单块投票会被这种偶然带偏。
     *
     * @return 1 = 明文，2 = 密文，0 = 还没判出来（调用方先别播）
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
        browserAddrList = null
        browserAddrToggle = null
        browserAddrKey = ""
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
                // 从后台回来：**先看证据再动手**（见 CarlifeAudio.onSurfaceBack）。
                // 以前这里无条件重开一条轨，等于把还在正常播放的那条当面掐断 —— 丢半个
                // 缓冲 + 跳过队列里那截，用户听到的就是「切回来音乐卡一下、还跳了一小段」。
                val gone = surfaceGoneAt
                surfaceGoneAt = 0
                if (gone > 0 && System.currentTimeMillis() - gone > 1500) {
                    audio?.onSurfaceBack("came back after " + (System.currentTimeMillis() - gone)
                            + "ms without a surface")
                }
                // 手机端会在我们切到后台时把音频模块关掉（`0x10026` 里 `3=0`），回来时
                // 它不会自己重开 —— 现场就是「画面回来了、音乐一直没声，去车机上点一下才响」。
                // 回到前台补一次 `0x18028`，让对端把模块重新打开。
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

        // 顶部这一块（只有调试模式显示）：HUD 钉在**左上角**，按钮块钉在**右上角**。
        //
        // 这里原本是个竖直 LinearLayout（HUD 一行 + 按钮在下面一行），
        // 结果按钮块永远掉在「HUD 那条水平线之下」的右侧 —— 看起来不在右上角。
        // 现在换成 FrameLayout 叠着放：两块各自贴一个角，互不影响。
        //
        // clipChildren = false 是因为竖屏时按钮块会横跨整行、压到 HUD 上，
        // 那时要把 HUD 让到按钮块下面（见 [syncTopArea]），位移会超出这一块的高度。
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

        // 这排按钮本来有十个，竖屏（约 360dp 宽）一行绝对放不下。横向滚动试过，
        // 结果是右边缘被裁、后面几个（含「退出」）根本看不到。换成会换行的
        // FlowRow：放不下就往下排，按钮全在屏幕上。
        //
        // 还得**限宽**。横屏时屏宽 800+dp，九个按钮排成一整行横贯过去，
        // 看着像一条横幅压着画面顶部；限到 420dp 之后折成两行（约 390dp 宽），
        // 缩成右上角的一块。竖屏可用宽度 344dp 本来就没到这个上限，行为不变。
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

        // 这一排只留真正有用的几颗。不提供四颗「对照实验」按钮：
        //   触摸:密文/明文   明文直接无法触摸，没有第二选项
        //   适配:关/开       needAdapterScreen 一开就废触控，且画面并无改善
        //   尺寸:原生/1920   原生这条路已经验证可行，留着的唯一作用是制造误点
        //   返回键           0x68008 在 Car+ 上没有任何反应
        // 三处写死的位置：setTouchEncrypt(true) / setNeedAdapterScreen(false) / encodeScreenSize()。

        val fb = smallButton(if (fitMode == TouchMap.MODE_STRETCH) "显示:拉伸" else "显示:适应") {
            setFit(
                if (fitMode == TouchMap.MODE_STRETCH) Prefs.FIT_FIT else Prefs.FIT_STRETCH,
                "debug button"
            )
        }
        fitBtn = fb
        bar.addView(fb, smallLp())

        // 「重连」= 与首页「开始连接」**完全一条路**：沿用记忆里的对端档位。
        // 若在这里清掉记忆重新试探，就会拿屏幕尺寸去撞 Car+ 的手动档位，结果是分辨率
        // 被强制回手机那块屏（车机上还会闪一下确认框）。
        // 想强制「按屏幕重新谈一次」（刚在 Car+ 里把手动档改回默认）→ **长按**它。
        // 不加第五颗按钮：这一栏已经删过四颗「偶尔有用」的东西，长按不会误触。
        val rb = smallButton("重连") { reconnect() }
        rb.setOnLongClickListener {
            hint("忘记对方的分辨率，按屏幕尺寸重新协商一次…")
            reconnect(relearn = true)
            true
        }
        bar.addView(rb, smallLp())
        // 「断开」：断链 + 回首页（投屏页上想退出投屏、但不想关掉整个应用时用）。
        //
        // 走的是首页那颗「停止等待」的同一条路（[stopConnect]）：撤保活通知、
        // 停解码器、清画面尺寸、回到首页。**不退出进程** —— 想彻底退出还有「退出」。
        // 以前只能先按「首页」再按「停止等待」，两次点击，中间那一秒画面上还在放。
        bar.addView(smallButton("断开") {
            if (link == null) {
                hint("还没连上，没有可断开的会话")
                backToHome()
            } else {
                stopConnect()
                hint("已断开，回到首页")
            }
        }, smallLp())

        // 本机音频（调试用）：正常情况下本机自连不处理音频 —— 声音由车机自己出。
        // 打开这颗按钮就让本机自连也走解码播放（验证音频链路用），关掉即恢复默认。
        val localAudioBtn = smallButton(
            if (prefs?.localAudio() == true) "本机音频:开" else "本机音频:关"
        ) { v ->
            val p = prefs ?: return@smallButton
            val on = !p.localAudio()
            p.setLocalAudio(on)
            (v as Button).text = if (on) "本机音频:开" else "本机音频:关"
            // 静音重新算一遍：浏览器模式下这一路始终是静音的（见 [syncLocalAudioMute]）
            audio?.tapOnly = p.browserMode() && !on
            syncLocalAudioMute()
            AppLog.w(TAG, if (on)
                "Local audio playback forced ON (debug): this device's own CarLife audio will be "
                        + "decoded and played here, and the tunnel-audio reminder is suppressed"
            else "Local audio playback back to default: a self-connection leaves audio to the car "
                    + "head unit and only counts the bytes")
            hint(if (on) {
                if (prefs?.browserMode() == true) {
                    "已打开本机音频，但浏览器模式下这台设备始终静音（声音从浏览器出）"
                } else {
                    "本机音频已打开：连接本机时也由这里出声（下一次连接生效）"
                }
            } else {
                "本机音频已关闭：本机自连仍由车机出声"
            })
        }
        bar.addView(localAudioBtn, smallLp())

        // 测音：一秒内就能把「没声音」劈成两半（输出链路坏了 / 数据是静音）
        // 长按 = 重开音频输出（release + 新建一条轨）。这是「挂断后没声音、把音乐暂停再播放
        // 就恢复」的手动版兜底：不用去手机那边点播放器，点一下这里就行。
        val toneBtn = smallButton("测音") {
            val a = audio
            if (a == null) {
                hint("音频还没初始化")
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
                hint("音频还没初始化")
            } else {
                a.reopen("manual button (long-press 测音)")
                hint("已重开音频输出：新轨建好后（约 0.3 秒）再听一次")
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
                hint("音频还没初始化")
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
            hint(if (navMuted) "播报已静音（只统计不播），音乐照常" else "播报已恢复")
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

        // ---------------------------------------------------------- 首页 / 设置页
        // 两页的构造参数里带上 prefs：行按真实值构建，避免「默认值先上屏、
        // refresh 再改过来」导致的开屏闪一下。
        // prefs 在 boot() 最前面就建好了，这里必然拿得到；兜底那次构造只为安抚空安全。
        val bp = prefs ?: Prefs(this)
        val hm = HomeScreen(this, bp, object : HomeScreen.Actions {
            override fun onPrimary() {
                onPrimaryAction()
            }

            override fun onDisconnect() {
                // 和投屏页那颗「断开」走同一条路：先让浏览器那几页收掉画面，
                // 再停链 —— 否则浏览器会停在最后一帧上，用户分不清是断了还是卡了。
                web?.broadcast("BYE")
                if (link == null) {
                    hint("还没连上，没有可断开的会话")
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
                hint(if (v) "离开应用时缩成小窗接着播" else "离开应用时不再缩成小窗（会话仍在，通知仍在）")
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
        })
        settings = st
        settingsLayer = st

        // 关于页「关注」分组 —— 抖音 / 小红书 / 酷安三个账号，点了跳过去。
        // 三条链接都是真实的个人主页（分享页带 sec_uid / user_id，
        // 能直达，不用再落搜索页）；uid 不再显示在行内。
        val ab = AboutScreen(this, object : AboutScreen.Actions {
            override fun onDouyin() {
                // **只发分享短链**（v.douyin.com/…），裸发，见 [openSocial] 与 [DOUYIN_URL]。
                //
                // 其余几种都试过，没有一条能稳定落到内容：
                //  - sec_uid 的 scheme：钉包名时抖音没有匹配的 activity（会抛），
                //    裸发能进 App，但落地页是空的；
                //  - https 长链：App Link 接管后落地页同样是空的；
                //  - 数字 uid 的 scheme：能唤起抖音，落地页空白。
                // https 候选在 [openSocial] 里只走第二轮裸发（第一轮只给非 http 的
                // 候选钉包名），由系统 App Link 决定送进抖音还是浏览器。
                openSocial(
                    arrayOf(DOUYIN_URL),
                    "com.ss.android.ugc.aweme", "抖音"
                )
            }

            override fun onXiaohongshu() {
                // 顺序：App 私有 scheme 打头（第一轮钉包名 /
                // 第二轮裸发），https 长链兜底。见 [openSocial] 与 [XHS_SCHEME]。
                //
                // https 深链「之前正常、这个版本失效」——代码侧核验过：URL 字符串、
                // 调用链、混淆映射全完好，和加 R8 之前行为一致。失效发生在设备侧：
                // 小红书 App 升级后不再认 www.xiaohongshu.com/user/profile 这种
                // App Link 形态（和抖音 44.5 的空白页同一类问题 —— App 收了
                // intent 但不认链接，页面什么都不加载）。私有 scheme 走 App
                // 自己的路由，绕开 App Link 那层。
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

        // ---------------------------------------------------------- 三页 + 翻页容器
        //
        // 三个底栏目的地是**并排的三个平级页面**，不是「一层层盖在首页上」，
        // 装进自绘的 [Pager]（这个包没有 Gradle / androidx，引不进 ViewPager2）。
        //
        // 左右滑动、点底栏、返回手势，三条路全部收敛到 Pager 的同一条位移曲线上；
        // 于是原先那套「层叠返回」（卡片缩放 + 圆角 + 叠影 + 下层视差）
        // 整体退役 —— 它本来是为了解决「页压页」的层级问题，而 tab 就是平级的，
        // 再留着就是两层动画语言并存。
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
        // 三页外面再套一层 [BackdropBox]：它把「框架画出来的样子」录成一张显示列表，
        // 底栏的磨砂直接拿这份录好的内容去糊。自己重算 translate 的版本已经在真机上
        // 翻过车（滚快了底栏上/下缘冒白条），详见 Frosted / BackdropBox 的注释。
        // 注意：投屏画面（cast）必须留在这一层**外面** —— SurfaceView 不进显示列表。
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

        // ------------------------------------------------ 底栏（M3 NavigationBar）
        //
        // 设置是底栏的一项，不是「首页右上角的一颗文字按钮」。规范 §2.1 要求
        // 3~5 个目的地、标签常显、选中用 filled 图标 —— 于是把设置页最底下那组
        // 「关于」拆成第三页，正好凑成三个，也把设置页缩短了一截。
        //
        // 三个目的地是**平级的 tab**（左右可滑，见上面的 Pager），
        // 底栏的点击不再「开一页」，只是把 pager 滑到对应下标。
        //
        // 底栏挂在 root 上、盖在三页之上：投屏页要整块藏起来（否则画面被切掉 80dp），
        // 另外两页的 ScrollView 底部已经各留了 120dp 的内边距。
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

        // 底栏是**半透磨砂**胶囊（见 Frosted）：把身下的内容录成一张显示列表挂
        // `RenderEffect` 模糊，画的时候裁成胶囊 —— 整条链路在 GPU，滚动时跟手，
        // 内容变了也不用重录（录进去的是子 View 的节点引用，不是像素）。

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
        // 竖屏从首页/设置页开日志时，状态栏是显示的 —— 面板顶到 TOP，
        // 那排「复制 / 关闭」正好压在状态栏底下（时间、电量叠在字上，还少半截可点区）。
        // 这里把 systemBars 的 inset 加进内边距：投屏页本来就藏着系统栏，inset 是 0，
        // 所以同一句在那边等于什么都没做。
        Ui.padForSystemBars(panel)
        panel.visibility = View.GONE
        panel.isClickable = true      // 吃掉触摸，免得日志面板上滑动被当成操作车联

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL

        // 标题同时是「本次连接 / 全部」的切换按钮。
        //
        // 用户要的是「默认显示最近连接后的日志」—— 默认就该是这一段。但只给这一段、
        // 不给出口也不行：连了五六次之后想看看「第一次连接时协商成了什么」，只能翻磁盘。
        // 所以标题上挂一个小箭头：默认「本次连接 ▾」，点一下切「全部日志 ▴」，再点回来。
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
        // **不要 `setTextIsSelectable(true)`**。
        //
        // 可选中会把 TextView 变成一个带 Editor 的可聚焦控件：`setText()` 之后它会自己
        // 调 `bringPointIntoView`，把「选择起点」（永远是新文本的第 0 个字）带进可见区 ——
        // 落到外面的 ScrollView 上就是 `requestChildRectangleOnScreen` → **滚到顶部**。
        // 这正是「新日志在最底下、界面却跳到最上面」的真凶，而且它发生在我们那次
        // 「等布局落定再滚」**之后**，光调滚动时机压不住它。
        // 要复制日志用头上的「复制」按钮，整段一次拿走。
        val tl = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        tl.topMargin = dp(8)
        sv.addView(lt, tl)
        // 记录「用户自己滚了一下」：换文本后的二次校正要靠它让路。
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

    /**
     * 切页：方向与系统栏都跟着页面走。
     *
     * 首页是「应用」，所以竖屏 + 带状态栏；投屏页是「画面」，所以按设置的方向 + 全屏。
     * 三页同住一个 Activity（只切可见性），解码器与链路都不受影响。
     */
    /**
     * 切到某一页。
     *
     * 三个底栏目的地是**平级**的（都在 [Pager] 里并排），所以这里不再
     * 演任何「盖上来 / 抽走」的动画 —— 动画只由 Pager 自己播（跟手、点底栏、
     * 返回确认三条路共用同一条 260ms 曲线）。showPage 只负责：
     * 可见性、底栏选中态、根布局底色、各页的刷新与投屏页的收尾。
     *
     * 由 Pager 的落页回调驱动（拖动 / 甩动 / 点击 / 返回，四条路都走这里），
     * 所以这里的逻辑必须对「重复切到同一页」免疫。
     */
    /** 协商帧率（`0x10008` 的 field 3）；还没协商到时是 0 = 不知道。 */
    private fun negFps(): Int = link?.videoFormat()?.getOrNull(2) ?: 0

    /**
     * 屏幕常亮跟着页面走。
     *
     * 以前是在 [boot] 里无条件 `addFlags(FLAG_KEEP_SCREEN_ON)` —— 于是停在首页或设置页
     * 时这块屏也永不熄灭：车机上就是「没人看也一直亮着」，而亮屏本身就是整机最大的一口电。
     * 现在只有投屏页点亮（那时它确实就是中控屏），回首页/设置页立刻放开。
     *
     * 画中画不受影响：PiP 时页面还是投屏页，浮窗里照样常亮，那正是想要的行为。
     */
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
            // 根布局的底色：投屏页必须是黑（画面之外那些边就该是黑的），
            // 其余几页跟着主题走。之前一律写死 Color.BLACK —— 浅色主题下任何一次
            // 重排都会先闪一块黑。
            // 浏览器模式没有画面要铺满整屏：底色用页面底色（亮色主题下不该闪一块黑）
            root?.setBackgroundColor(
                if (prefs?.browserMode() == true) Ui.SURFACE else Color.BLACK
            )
        } else {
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
                // 用户不必记得现在是第几页）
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
            // 从别的页**进来**时放一遍反向动画：这一页从右侧推进来。
            // 旋转 / 换主题导致的 showPage 不放 —— 那两种不是"进入"。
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

    /**
     * 底栏点击。
     *
     * 只调 [Pager.animateTo] —— 和左右滑动、甩动、返回确认**同一条曲线**，
     * 不另写一套「点击专属」动画（同一个动作两套动画，
     * 用户说不出哪里不对，但就是觉得糙）。落定后由 Pager 回调 [showPage]。
     */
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
        // 浏览器模式那块屏是一个普通页面（地址 + 说明 + 四个按钮），不是画面：
        // 系统栏照常显示，页头才不会被状态栏压住。
        if (page == PAGE_CAST && !(prefs?.browserMode() == true)) {
            hideSystemBars()
        } else {
            showSystemBars()
        }
    }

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
        val hasCar = CarPlusLauncher.hasCarPlus(this)
        h.setNotice(if (listen || hasCar) null
        else "本机没找到车机端（com.oplus.ocar）——「" + Prefs.connModeName(Prefs.MODE_OPLUS)
                + "」这一档走不通。可切到「手动连接」，连其他品牌的手机或充当车机端。")
        val total = CHANNEL_COUNT
        val c = link?.connectedCount() ?: 0
        h.setChannels(c)
        if (!linkWanted) {
            h.setState("未连接", if (listen) "点下面的按钮开始（本机或另一台设备）"
            else "点下面的按钮开始",
                0, "开始连接", true)
        } else if (c == 0) {
            h.setState(
                if (listen) "正在找车联设备" else "等待车机端",
                if (listen) "在当前手机或其他手机上打开车联，选「无线连接」"
                else "还在等车机端开端口，去车机端界面点一下连接",
                1, "停止等待", true
            )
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

    /**
     * 回到前台之后盯一眼「帧到底有没有上屏」。
     *
     * 现象：从别的应用切回来时，**画面停在切走前那一帧**，而连接还在、
     * 日志里没有任何错误。这类卡住有两个来源，光看状态位分不出来：
     * ```
     *   1. Surface 被销毁又重建，解码器的输出面还挂在旧队列上（不报错，就是不吐帧）
     *   2. media3 的播放器还在，但时间轴/渲染器已经停了（推帧在进，出画不动）
     * ```
     * 判据只用一个：**对端还在送帧，而屏幕上的帧数不涨**。这时候把整条视频链路
     * 重建一次（换解码器 + 请求重新对齐 + 等新 IDR），比让用户自己按重连快。
     *
     * 反过来说：对端没送帧就不动它 —— 那是「画面本来就是静止的」，不是卡住。
     */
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

    /**
     * 重建整条视频链路（本地与 media3 都适用）：停解码器 → 拼帧器重新对齐 → 丢掉旧关键帧
     * → 用当前 Surface 重新起引擎 → 盯首帧。
     *
     * 丢旧关键帧是必须的：那段字节可能正是「让新解码器一帧不吐」的元凶
     * （换 5 个解码器全黑就是这么来的），宁可多等一个 IDR。
     */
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

    /**
     * 音频正在走互联通道时提示一次。
     *
     * CarLife 把车机/手机的音频整条搬到 MEDIA 通道上，由**本应用**解码播放 ——
     * 中间多了一次「编码 → 传输 → 再解码」，音质必然比手机本地直接播放差一档
     * （这也是为什么有些人觉得「投屏之后音乐变闷」）。判断依据很直接：MEDIA 通道
     * 真的收到了成规模的 PCM 数据，说明对端确实在往这边送音频。
     *
     * 阈值取 64KB：16kHz 单声道 16bit 约 32KB/s，也就是「连续放了两秒」才算数 ——
     * 太灵敏会被一声提示音误触。
     *
     * 文案顺序按用户要求排：**第一句就是动作**（去关掉「互联通道传输音频」），
     * 最后一句才补上「声音要走车机蓝牙的话，这一项一定要关」。
     */
    /**
     * 这一次连接的音频该不该由我们解码播放。
     *
     * ```
     *   连的是另一台设备（局域网） → 放：声音从对端过来，这台机器不发声，不放就没声音
     *   本机自连（127.0.0.1）     → 不放：音频本来就在同一台机器里，再解一遍纯属多余，
     *                               还会和车机自己的输出打架 —— 那种情况要提醒用户去关掉
     *                               「互联通道传输音频」
     * ```
     *
     * 判据取**实际连上的那条 socket 的地址**，不看设置里的模式 —— 手动连接也可能连到
     * 本机自己（对端没开时先扫回环），那时同样不该放。
     */
    /**
     * 音频要不要**在本机**（这台手机的喇叭）解码播放。
     *
     * 两个来源，任意一个成立就播：
     * - 调试栏强制开的「本机音频」（排查用）
     * - 对端在另一台设备上（局域网/热点连接，车机自己不会出声，只能由我们播）
     *
     * **浏览器模式下也要解码**：音频的接收方是车机浏览器，但解码、混音（导航播报）
     * 仍然只有这一条路。区别在于「出来的声音去哪儿」——
     * 走 [CarlifeAudio.tap] 复制一份给浏览器，再按设置决定本机要不要静音。
     * 不解码就没有东西可送，所以这里必须算进来。
     */
    private fun audioPlayback(): Boolean =
        prefs?.localAudio() == true
                || prefs?.browserMode() == true
                || link?.peerIsLocal() == false

    /**
     * 车机音频被搬进互联通道时的**强制提醒** —— 没有「不再提醒」，每轮连接都会重新判。
     *
     * 只在本机自连时弹：那时候音频走的是同一台机器，我们不处理它，于是就没声音；
     * 局域网对端的音频由正常播放，不需要提醒。
     *
     * 判据只看字节数，不解码音频。阈值 64KB：16kHz 单声道 16bit 约 32KB/s，
     * 也就是「连续来了两秒」才算数，一声提示音不会误触。
     */
    private fun maybeWarnTunnelAudio() {
        if (quitting || saidAudioWarn) {
            return
        }
        // 浏览器模式下声音送到车机浏览器去播了，这条提醒就不成立了
        if (audioPlayback() || prefs?.browserMode() == true) {
            return                            // 局域网对端的音频由我们自己放，没什么要提醒的
        }
        if (mediaAudioBytes < 64 * 1024) {
            return
        }
        if (!resumed || isFinishing || page != PAGE_CAST) {
            pendingAudioWarn = !isFinishing
            return
        }
        saidAudioWarn = true
        AppLog.w(TAG, "Tunnel audio detected on a self-connection: the MEDIA channel carried "
                + mediaAudioBytes + "B, and this app does not play audio on a self-connection - "
                + "telling the user to turn \"audio over the link\" off on the head unit")
        Ui.alert(
            this, "请关闭互联通道传输音频",
            "车机的音频正在通过 CarLife 传过来，而本应用只投屏画面、不处理任何音频，"
                    + "所以现在是没有声音的。\n\n"
                    + "请到设置里找到「声音与小布助手」，关闭「互联通道传输音频」，然后重新连接。",
            arrayOf("知道了"),
            arrayOf<Runnable?>(null),
            0
        )
    }

    /**
     * 已经**上屏**多少帧（两个解码引擎各有一套计数，见 [stats]）。
     *
     * 只用来回答「画面到底开始了没有」：换分辨率重连之后对端要先吐一个新的 IDR
     * （现场 IDR 间隔 4 秒左右），这段时间里 [fps] 恒为 0，拿它当「帧率低」的证据就是误报。
     */
    private fun renderedFrames(): Long =
        if (useM3) (m3?.rendered() ?: 0) else (decoder?.rendered() ?: 0)

    /**
     * 「帧率不足」提示：**先证明画面真的在动，再说它慢**。
     *
     * 帧率由**手机端**决定（本机只是解码播放），而且手机端发的是变率（VFR）——
     * 画面不动就不发帧。所以「一秒只有 2 帧」既可能是 30 帧档真的在卡，
     * 也可能是 60 帧档对着一个静止画面。历次口径都栽在这里：
     * ```
     *   只看 f = 1..59    → 会把兜底值 1 当成「只有 1 帧」
     *   无条件弹一次      → 60 帧的用户每次连上都被劝一次，纯打扰
     *   只认协商帧率      → 协商报 30、实际画面很顺也照弹
     *   固定 3 秒窗口     → 刚连上时车联首页是定住的，这段峰值必然低 →
     *                       明明不卡也提示
     *   动过就判（V98）   → 攒够「画面在动」的采样点再看峰值 —— 但还是太急：
     *                       4 秒里随手划两下就够数，60 帧档起步那几拍照样本判低
     *   先看够 20 秒（V106）→ 时间闸门（[FpsHint.OBSERVE_MIN_MS]）+ 10 秒动画面，
     *                       两个都满足了才允许下结论 —— 但真卡时要等 21 秒，
     *                       用户早就滑完了，弹窗和刚才那次卡顿对不上号
     *   连续 5 秒都低（现在 V138）→ 一冲高就清零，只有「一直低」才留下证据；
     *                       实测约 7 秒出声。20 秒那条退回成兜底：只在「动一秒停一秒」、
     *                       攒不出连续窗口时才会用到
     * ```
     *
     * 所以这里不是一个窗口，而是一个**一直转到有结论为止**的采样循环（每 1 秒一次，
     * 对齐 [fps] 的刷新周期）：
     * ```
     *   一帧没上屏        → 等（换分辨率重连要先等新的 IDR，现场 4 秒左右）
     *   第一帧后          → 先跳 [FPS_WARMUP_MS]（解码器从起来到满帧那一段本来就低）
     *   一律等满 20 秒     → 观测不满 [FpsHint.OBSERVE_MIN_MS] / 没动够 10 秒：
     *                       [FpsHint.SKIP_EARLY] / [FpsHint.SKIP_STILL]：继续等，
     *                       **不置** saidFpsWarn（212 起不再有「连续低 5 秒」的快判）
     *   峰值超过 30 帧    → 60 帧档跑得动，不提示
     *   动过、峰值 ≤ 30、协商 60  → [FpsHint.ADVISE_30]：这台设备撑不住 60，建议调回 30
     *   动过、峰值 ≤ 30、协商 30  → [FpsHint.WARN]：档位本来就低，建议往上调
     * ```
     *
     * 兜底上限 [FPS_OBSERVE_MAX_MS]：用户全程不碰屏幕就一直攒不够证据，那就安静放弃。
     */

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
        // ★ 一帧都还没上屏时**不开始计时**。
        //
        // 换分辨率重连之后要先等对端吐一个新的 IDR（现场实测 IDR 间隔 4 秒左右，
        // 这段时间日志里是 `waiting for a fresh IDR, all P-frames are dropped`）。
        // 原来的窗口从「进投屏页后 1.6 秒」就开始算 3 秒，正好整段落在「没有画面」上：
        // 峰值 0，协商值 30 → 判定「投屏只有 30 帧」。用户看到的就是「明明不卡却提示帧率低」。
        // 现在窗口从「真的开始出帧」起算，并且先跳过预热期（解码器从刚起来跑到满帧那一段）。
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
        // ★ 「画面在动」才算证据。
        //
        // 刚连上车联那几秒首页是定住的，手机端又是变率（VFR，画面不变就不发帧）——
        // 这段时间测到的 0~3 帧既可能是 30 帧档在卡、也可能是 60 帧档对着静止画面，
        // 两种情况的数字一模一样。攒够 [FpsHint.ACTIVE_SAMPLES] 秒「在动」的画面，
        // 才承认「这条流确实按这个帧率在跑」。
        val cur = fps.toInt()
        val moving = FpsHint.isActive(cur)
        if (moving) {
            fpsActiveSamples++
        }
        // ★ 连续低帧率的计数（V138）。这一对数字才是「快判」的依据：
        //
        //   一冲高（> 30）就双双清零 —— 这条流能跑 60 帧档，起步那几拍的低帧不算数，
        //   也就永远不会因为「刚连上时低」去劝用户改设置。
        //   一直低就累加，攒满 [FpsHint.QUICK_SAMPLES] 个就下结论（约 7 秒），
        //   不再等 [FpsHint.OBSERVE_MIN_MS] 那 20 秒 —— 20 秒的提示来得太晚，
        //   用户早就滑完了，弹窗和刚才那次卡顿对不上号。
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
        // 观测时长从**预热结束**起算（fpsWarmUntil 在下面第一帧时置好，此时必然已过）。
        val observedMs = now - fpsWarmUntil
        // **只认「看满 20 秒 + 峰值始终没超过 30」**（212）。
        //
        // 138 章加过一条「连续低 5 秒就快判」的捷径（约 7 秒出声），误判太多：
        // 换分辨率重连后等 IDR 那几拍、车联首页刚起来那几秒、或者用户正好停在
        // 静止画面上，都能凑出 5 个「连续低」的样本 —— 明明不卡却弹一句劝改设置。
        // 用户的原话是「太容易误判，20 秒还是没超过才提示」。
        //
        // decision() 已经包含两条闸门：[OBSERVE_MIN_MS]（20 秒）与「峰值 > 30 就不提」，
        // 所以这里不再插快判。fpsLowStreak / fpsLowActive 仍然在算，只留给日志看。
        val verdict = FpsHint.decision(f, fpsPeak, fpsActiveSamples, observedMs)
        // 时间没看够 / 画面还没怎么动过：**都不是结论**，继续攒，不能置 saidFpsWarn。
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
        if (verdict != FpsHint.WARN && verdict != FpsHint.ADVISE_30) {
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
        // 提示里那个数字用**档位**而不是协商值：Car+ 的帧率设置是 20 / 30 / 60 三档，
        // 协商值只说明「手机端说它配了多少」，而实测峰值能证明画面真跑了多少 ——
        // 「协商 30、实际 60」就是这么暴露出来的；反过来也可能报 30 实为 20。
        val tier = FpsHint.tier(f, fpsPeak)
        val shown = if (tier == FpsHint.TIER_UNKNOWN) f else tier
        p.setLastFps(shown)
        // 两种结论的建议**方向相反**，所以文案也分成两套（见 [FpsHint.ADVISE_30]）：
        //   WARN       档位本来就低 → 往上调
        //   ADVISE_30  已经调到 60 但跑不动 → 调回 30，这台设备撑不住 60
        val downgrade = verdict == FpsHint.ADVISE_30
        // 日志里写清这一条是「看满多长时间、连续低了几下」出来的 —— 下次有人问
        // 「为什么弹这一条」，这一行就是答案。
        val pathNote = "full window: observed " + (observedMs / 1000) + "s, "
            .plus(fpsLowStreak.toString() + " low samples in a row ("
                    + fpsLowActive + " of them moving)")
        if (downgrade) {
            AppLog.i(TAG, "Frame-rate hint: negotiated " + f + " fps but the measured peak is only "
                    + fpsPeak + " fps over " + fpsActiveSamples + " active samples (" + pathNote
                    + ") - this device cannot hold that tier, suggesting 30 fps instead")
        } else {
            AppLog.i(TAG, "Frame-rate hint: negotiated $f fps (measured peak " + fpsPeak
                    + " fps over " + fpsActiveSamples + " active samples, tier " + tier
                    + ", " + pathNote + ") - low, telling the user where to raise it")
        }
        // 标题**不随档位变**：20 帧档和 30 帧档说的其实是同一件事（「这条流没到 60」），
        // 分别写成「投屏只有 20 帧」「投屏只有 30 帧」只是把同一条提醒换了个数字，
        // 用户记住的是两个不同的弹窗。具体多少帧放在正文里，一处说清就够了。
        val title = if (downgrade) "建议改成 30 帧" else "投屏帧率偏低"
        // 「帧率越高，滑动越顺」这一句不单独成行：它解释的是上一句（帧率由手机端决定），
        // 跟在后面读起来是一句话；单独占一段反而把正文撑成五行，在竖屏的小框里全是换行。
        // 路径写全：只说到「设置」等于没指路，里面还有一级「显示设置」，
        // 帧率在最底下的「帧率设置」里。
        val body = if (downgrade) {
            "手机端已经把帧率设成 " + f + " 帧，但这台手机实测峰值只有 " + fpsPeak + " 帧 —— " +
                    "这一档它跑不满，掉了帧反而更卡，也更费电。\n\n" +
                    "到手机端的「设置 → 显示设置 → 帧率设置」里改成 30 帧：" +
                    "稳在 30 帧比「标称 " + f + "、实际 " + fpsPeak + "」顺得多。"
        } else {
            "画面是在本机解码播放的，帧率取决于手机端发出的编码帧率。" +
                    "现在是 $shown 帧，滑动会发涩。\n\n" +
                    "到手机端的「设置 → 显示设置 → 帧率设置」里改成 60 帧，画面会顺很多。"
        }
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

    /**
     * 首页「投屏画面」那一行：连着报当前值，没连报按设置会用的尺寸。
     *
     * **只写分辨率，不写比例**：这一行的宽度就那么点，`1920×880 · 2.18:1` 会被挤成
     * 两段，而比例是个心算得出来的派生值；要看比例，点开那一行，三个候选里都写着完整尺寸。
     */
    private fun castResText(): String {
        // **刚改过档、还没到位**：先显示「按新档位会报多大」。
        //
        // 这一行和「投屏画面」那个选择项就在同一页上：用户改完选项往下看，
        // 这一行还是上一轮的数字（要等重连/等对端换完才变），看着就像没生效。
        if (System.currentTimeMillis() < sizePendingUntil) {
            val pl = plannedCastSize()
            if (pl[0] > 0 && pl[1] > 0) {
                return pl[0].toString() + "×" + pl[1]
            }
        }
        // 浏览器模式下这一行讲的是「浏览器那一套」：投屏的实测尺寸（videoW/H）
        // 是上一轮投屏画面的，拿它填这一行等于告诉用户一个已经作废的数字。
        if (prefs?.browserMode() != true && videoKnown && videoW > 0 && videoH > 0) {
            return videoW.toString() + "×" + videoH
        }
        // 协商值同理：浏览器模式下这一行要走下面的 [plannedCastSize]（浏览器基准）
        val fmt = if (prefs?.browserMode() == true) null else link?.videoFormat()
        if (fmt != null && fmt[0] > 0 && fmt[1] > 0) {
            return fmt[0].toString() + "×" + fmt[1]
        }
        // ★ 没连上时显示「按现在的设置会投多大」，不是「上一次投了多大」。
        //
        // 这一行和「投屏画面」那个选择项就在同一页上：用户改完档往下看，如果这一行还是
        // 上一轮的老数字（还挂着「上次」），看着就像没生效 —— 实际上它已经变了。
        // 所以这里问 [plannedCastSize]（当前档位 + 当前屏幕 + 方向算出来的结果），
        // 改档时只要刷一下这一行就能立刻对上。
        //
        // 也不加「下次」这类后缀：这一行要回答的就是「多大」，多两个字反而要多读一遍，
        // 而这个状态（没连着）对每个用户都一样，没有信息量。
        val p = plannedCastSize()
        if (p[0] > 0 && p[1] > 0) {
            return p[0].toString() + "×" + p[1]
        }
        // 连屏幕都拿不到（极早期）：只能退回上一次的实测值。
        // 这一行在全站**只有一种形态**：`1920×880`。不加「约」「下次」这类前缀 ——
        // 用户要的就是「多大」，多一个字都得多读一遍，而"这个数是目标还是实测"
        // 对他没有意义。
        val lw = prefs?.lastCastW() ?: 0
        val lh = prefs?.lastCastH() ?: 0
        if (lw > 0 && lh > 0) {
            return lw.toString() + "×" + lh
        }
        return "—"
    }

    /**
     * **下一次连接会用多大的编码尺寸**（宽, 高）。
     *
     * 优先问链路 —— [CarlifePlusLink.encodeSize] 已经把「跟随车联设置」那一档的对端档位
     * 也算进去了，和真正写到 `0x18007` 的值必定一致（不可能出现「首页写一个、实际报另一个」）。
     * 链路还没建起来时（刚启动、还没点过「开始连接」）按设置自己算一遍，算法与
     * [CarlifePlusLink.requestedSize] 保持一字不差。
     */
    /**
     * 当前这套界面的尺寸档：**浏览器和投屏各存一份**。
     *
     * 投屏画面报的是「这台手机的屏多大」，浏览器模式报的是「车机浏览器全屏时多大」
     * （页面 `VW` 上报的物理像素）。两个值差得很远，共用一个设置的话，在浏览器里
     * 选过一次「屏幕分辨率」，回到投屏画面就跟着变 —— 用户报的就是这个。
     */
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
        // **必须 `peerActive`**：`peerW/H` 是「历史值」，学到过就一直留着（好让下拉框
        // 列得出来）。只看 w/h 的话，早就没在跟随的那一对会冒充「正在跟随」。
        if (!p.peerActive()) {
            return intArrayOf(0, 0)
        }
        val w = p.peerW()
        val h = p.peerH()
        return if (w > 0 && h > 0) intArrayOf(w, h) else intArrayOf(0, 0)
    }

    /** 写回**当前模式那一份**尺寸档（见 [sizeModePref]）。 */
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

    /**
     * 画面尺寸变了（或换了输出方式）就把首页那一行刷一下。
     *
     * 标题也在这里换：两套尺寸分开存，浏览器模式下这一行改的是「浏览器画面」那一档，
     * 标题不跟着换的话，用户会以为改的还是投屏画面那一套。
     * 首页没显示时 setText 也是对 GONE 的 View 操作，很便宜。
     */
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
            title = if (peerMode()) "正在找对端" else "等待车机端"
            action = "停止等待"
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

    /**
     * 开始连接 —— **一个按钮把整条流程走完**：
     * ```
     *   1. 立刻开始轮询本机端口（这一步永远有，Car+ 没起来也只是等）
     *   2. 半秒后把 Car+ 叫到前台：那七条监听只有它自己会 bind
     *   3. 用户从 Car+ 返回 / 或者 Car+ 自己连上，我们这边自动完成握手并进投屏
     * ```
     * 以前第 2 步要用户自己去点「打开 Car+」，等于把一个必需动作外包给了用户。
     */
    private fun startConnect() {
        val lk = link ?: return
        AppLog.i(TAG, "User pressed CONNECT")
        linkWanted = true
        carPlusOpened = false
        // 用户主动连接 = 新一轮协商：允许（最多一次）「学到对端档位后自动重握」，
        // 见 onPeerProfile 里那段注释。
        autoRelearnLeft = 1
        // 提示的「本轮已说过」标记由 resetStream() 统一清（重连也要清，见那里）
        // ★ 先做一次**全量复位**。
        //
        // 「断开再连会黑屏」的根子就在这里：stopConnect 只是断链，avc / 解码器 / 计数
        // 全留着上一轮的状态（旧的缓存关键帧、旧的 SPS、旧的时间轴）。
        // 新一轮接上之后，surfaceCreated 会 startDecoder(h, true) —— 也就是把**上一轮**
        // 那段关键帧重放进一个刚建好的解码器；真机上这一步的结果就是一帧都不吐，
        // 而且不会报错（踩过一次同样的坑）。
        // resetStream() 换一个新的 AvcStream、清掉计数与画面尺寸，顺便把解码器停干净。
        resetStream()
        // 上一轮已经把 0x18009 发出去了，holdVideoAck 变成 false。新一轮的握手与 Surface
        // 是两回事，必须重新压住，否则第一个 IDR 会落在「还没有 Surface」的时刻。
        lk.setHoldVideoAck(!surfaceReady)
        // 用户点了「开始连接」：屏幕尺寸按**当前方向**重算一次。
        //
        // **这里不清掉学到的对端档位**。清了的话，重新连接又会拿屏幕尺寸去撞手动档位，
        // 撞的过程就是车机上那个「需要确认修改分辨率」的框闪一下、再自动重握一次才正常。
        // 记忆本来已经持久化在 Prefs.peerW/peerH 里，建 Activity 时也装回去了（见 onCreate），
        // 这里再清一次等于把它白存。
        //
        // 分工是：
        //   开始连接 / 重连 → 沿用上次学到的档位（**都**不清记忆）
        //   换屏幕方向、长按「重连」 → relearnSize()，按当前屏幕重新谈一次
        //     （只在用户真的动过 Car+ 的分辨率设置时才需要）
        syncEncodeSize()
        showCurtain()               // 盖掉上一轮留在屏幕上的那一帧
        startSession()
        if (peerMode()) {
            home?.setState("正在找车联设备",
                "在当前手机或其他手机上打开车联，选「无线连接」", 1, "停止", true)
        } else {
            home?.setState("正在等待车机端", "如果一直没有进展，去车机端界面点一下连接",
                1, "停止等待", true)
        }
        ui.postDelayed({ openCarPlusIfIdle() }, CAR_PLUS_DELAY_MS)
    }

    /**
     * 还没连上就把 Car+ 叫到前台。
     *
     * 三个前提缺一不可：用户确实要连（[linkWanted]）、一条通道都没连上、
     * 这一轮还没拉过（[carPlusOpened]）—— 否则会变成「连上了还反复抢前台」。
     */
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
        // 用户已经去了设置页、或者把应用切到后台了：这时候把 Car+ 顶到前台就是抢屏。
        // 等下一次回到首页再补（见 onResume / showPage）。
        if (!resumed || page != PAGE_HOME) {
            return
        }
        val lk = link
        if (lk == null || lk.connectedCount() > 0) {
            return
        }
        if (!CarPlusLauncher.hasCarPlus(this)) {
            return
        }
        carPlusOpened = true
        goCarPlus()
    }

    /**
     * 停止 / 断开。断开要在后台线程做：中间有一段「半关 + 等对端收尾」，
     * 放在主线程就是几百毫秒的卡顿。
     */
    private fun stopConnect() {
        val lk = link ?: return
        linkWanted = false
        // 用户主动断开：保活通知一起撤。
        // 注意与「按 Home 回桌面」区分 —— 那条路不断链也不撤通知。
        KeepAliveService.stop(this)
        carPlusOpened = false
        showCurtain()
        home?.setState("正在断开", "等对方把连接收完", 1, "请稍候", false)
        val t = Thread({
            lk.disconnect("user stop")
            ui.post {
                // 解码器必须一起停掉：Surface 会随着投屏层隐藏而销毁，
                // 留一个「挂着解码器但没有输出面」的实例在后台，下一轮起解码时
                // 就会撞上它（黑屏的另一个来源）。
                stopDecoders()
                resyncFraming()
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
            }
        }, "carlinkmonitor-stop")
        t.isDaemon = true
        t.start()
    }

    /** 进投屏：通道一连上就自动进来（Surface 建好才会放行 0x18009，编码器才点火）。 */
    private fun enterCast(why: String) {
        if (page == PAGE_CAST || quitting) {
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

    /**
     * 投屏页的「画面在不在走」巡检（最多盯 10 秒）。
     *
     * 它只管两件很朴素的事：
     * ```
     *   Surface 迟迟不就绪   → 换一块新的 SurfaceView（surfaceCreated 会自己起解码器）
     *   Surface 就绪但解码器没跑 → 直接起解码器
     * ```
     * 这两条覆盖了「断开再连 / 切出去回来 / 切引擎」之后全部的「有会话但没有解码器」状态，
     * 也是修「断开再连黑屏」的最后一道保险。
     */
    private fun ensureCastVideo() {
        if (quitting || page != PAGE_CAST) {
            ensureSince = 0
            return
        }
        // 浏览器模式下画面走压缩帧直传，本机**根本没有解码器**：
        // 这个保持器会一直判「解码器没在跑」然后每 700ms 叫一次 startDecoder
        // （现场日志里那串 `forwarding compressed frames` 就是它刷的）。
        // 这里直接退出 —— 没有任何东西需要被「保持」。
        if (browserPass()) {
            ensureSince = 0
            return
        }
        // 浏览器模式下画面走压缩帧直传，本机**根本没有解码器**：
        // 这个保持器会一直判「解码器没在跑」然后每 700ms 叫一次 startDecoder
        // （现场日志里那串 `forwarding compressed frames` 就是它刷的）。
        // 这里直接退出 —— 没有任何东西需要被「保持」。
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

    /**
     * 投屏页按返回：三个动作（顺序是「首页、重连、退出」）。
     *
     * ```
     *   首页  回到首页，会话保持不动，画面继续在后台走
     *   重连  断开会话 → 拉起 Car+ → 重新建链
     *   退出  断开并关闭应用（filled，高亮）
     * ```
     * 顺序按「离得最近的去处 → 最重的动作」排：回首页最轻，放最左；
     * 退出最重，放最右并给高亮。
     *
     * 样式与分辨率提示那个框完全一致 —— 同样是一个 M3 对话框、同样的 28dp 圆角、
     * 同样「默认动作 filled、其余 text」的按钮规则，**没有**每项底下那行解释小字。
     */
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
        // 只有两档，没有「自动」：自动要等画面宽高才能决定朝哪边转，实际体验是
        // 「先横过去、再竖回来」转两次；而方向本来就是用户的决定，选一次，程序别猜。
        // 默认横屏（车机屏基本都是横的）。
        //
        // 注意这里不能用下标直接当常量：ORIENT_LANDSCAPE=1 / ORIENT_PORTRAIT=2 是
        // 历史存值（旧版本还存过 0=自动），下标 0/1 和它们对不上。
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
            // 换方向 = 换一套尺寸去谈，所以先忘掉上次学到的对端档位，再按新方向重算。
            // 顺序不能反：relearnSize() 内部会按 link 记着的旧屏幕尺寸再报一次，
            // 紧接着的 syncEncodeSize() 才把「新方向」写进去。
            // 必须清：不清的话 setCarScreen 会继续报对端那个「旧方向」的尺寸
            // （记忆优先于方向档，见 CarlifePlusLink.setCarScreen 的注释）。
            link?.relearnSize()
            // 方向档直接决定 0x18007 报横的还是竖的：选完立刻把新方向
            // 算进「车机屏幕」，下次握手就用它。转屏本身会再触发一次，这里不能省：
            // 用户可能选完就重连，而 requestedOrientation 生效有延迟。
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

    /**
     * 首页「投屏画面」那一行点开 = 选**编码分辨率的来源**。
     *
     * 为什么挂在这一行：「重连」沿用记忆之后，能清掉这份记忆的只剩「长按重连」和
     * 「换方向」两个看不见的动作 —— 而这一行是界面上唯一常态显示分辨率的地方，
     * 让它承担这个选择最省事，也不用新增一行 / 一颗按钮。
     *
     * 三项**不是常驻模式，而是一次动作**（顺序 = 默认在前）：
     * ```
     *   缩放分辨率      同一套比例，最长边压到 1920 —— **默认**，对端是另一台设备时更稳
     *   屏幕分辨率      报本机屏幕原生尺寸（不限制长宽）→ 下一次握手生效（正连着就立刻重谈）
     *   随车联设置      报记着的那一对尺寸；从没记过就只提示「还没学到」
     * ```
     * 三项的文字都写成「结果」而不是「机制」：括号里就是选完之后画面真的会是多大。
     * 名字只有两三个字，一眼能扫完 —— 之前那版「本机屏幕缩放到 1920」光念一遍就占满一行。
     *
     * 「随车联设置」**能选回去**：w/h 作为历史值一直留着，另用 `peerActive`
     * 记「当前是否在用它」。若 `relearnSize()` 把 w/h 一起清掉，选过一次「屏幕分辨率」
     * 之后这里就永远写着「还没学到」—— 明明上一秒还在跟着它。
     *
     * **没选过时默认是「缩放分辨率」**（见 `CarlifePlusLink.sizeMode`），所以它排第一；
     * 想要全分辨率选第二项，选过就一直沿用。所以这里的 `cur` 要问链路，不能只看偏好。
     */
    // ------------------------------------------------------------ 浏览器模式

    /**
     * 车机浏览器要打开的地址。
     *
     * 用本机在局域网里的地址（不是 127.0.0.1）：浏览器跑在另一台设备上，
     * 回环地址对它没有意义。手动模式下本机就是车机侧，所以这个地址正是车机该访问的。
     *
     * **排序交给 [LanAddresses]**（判据与 wheelplay 一致：framework transport 优先、
     * 接口名兜底，只留私有地址）。这里只做「一块网卡都没有」的兜底。
     */
    private fun browserEntries(): List<LanAddresses.Entry> = LanAddresses.discover(this)

    private fun browserHost(): String = browserEntries().firstOrNull()?.address ?: "127.0.0.1"

    /** 地址区：展开 / 收起（点地址块或下面那行按钮都走这里）。 */
    private fun toggleAddrExpand() {
        browserUrlExpanded = !browserUrlExpanded
        refreshBrowserAddresses()
    }

    /** 一条地址：等宽、主色。 */
    private fun addrUrlView(e: LanAddresses.Entry): TextView {
        val pad = Ui.dp(this, Ui.PAGE_MARGIN.toFloat())
        val v = TextView(this)
        v.setTextColor(Ui.PRIMARY)
        // 14sp：等宽字在竖屏（约 272dp 可用宽）里 15sp 会把 `https://192.168.1.23:5678`
        // 撑到折行，断开之后反而不如一行读完
        v.textSize = 14f
        v.typeface = Typeface.MONOSPACE
        v.setPadding(pad, Ui.dp(this, 12f), pad, Ui.dp(this, 2f))
        // Tesla 兼容那条只能是明文：车机浏览器进不了 https（没有「继续前往」），
        // 显示 https 等于给了一个打不开的地址。两个口是分开的，所以端口也要分开取。
        v.text = if (e.plain) {
            "http://" + e.address + ":" + browserHttpPort()
        } else {
            "https://" + e.address + ":" + browserPort()
        }
        return v
    }

    /**
     * 一条地址下面的说明：**顶格**。
     *
     * 以前它拼在同一段文本里、前面塞了两个空格当缩进 —— 换到独立一行之后前缀一个
     * 字符都不要，否则左边会多出一块说不清的空白。
     */
    private fun addrHintView(e: LanAddresses.Entry): TextView {
        val pad = Ui.dp(this, Ui.PAGE_MARGIN.toFloat())
        val v = TextView(this)
        v.setTextColor(Ui.ON_SURFACE_VARIANT)
        v.textSize = 12f
        v.setPadding(pad, 0, pad, Ui.dp(this, 12f))
        // Tesla 那条要说明白「为什么是 http」：它不是我们偷懒，是车机进不了 https
        v.text = if (e.plain) {
            "Tesla 兼容的地址（明文，不用点证书）"
        } else {
            browserReach(e.kind) + "（" + e.iface + "）"
        }
        return v
    }

    /** 现在能当浏览器入口的地址（一块网卡都没有时退回回环）。 */
    private fun browserEntriesNow(): List<LanAddresses.Entry> =
        browserEntries().ifEmpty { listOf(LanAddresses.loopbackOnly()) }

    /**
     * 把「地址行」和「免证书入口」用**同一次**地址发现结果一起刷。
     *
     * 点展开、进页面、每秒定时都走这里 —— 两处必须永远是同一台机器的同一个 IP。
     */
    private fun refreshBrowserAddresses() {
        val all = browserEntriesNow()
        // 默认只给排第一的那条（与 wheelplay 的取法一致：排好序取第一个），
        // 点一下才展开其余 —— 多行会把卡片撑得很高，而多数时候第一条就通
        val base = if (browserUrlExpanded) all else all.take(1)
        // Tesla 兼容生效时**只显示一条**：车机浏览器只认那个固定地址，多给几条
        // 只会让人犹豫「该打哪个」。点「查看全部」才把局域网地址也铺开。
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

    /**
     * 这个网络类型「通常能不能连上」，一句话说清怎么连。
     *
     * 判断依据只有一条：车机浏览器和本机得在**同一个可用局域网**里。
     * Wi-Fi / 网线 / 热点都能满足；VPN、移动网络、P2P 基本不行 ——
     * 那些地址排在后头，是给「万一」用的，但必须写清楚。
     */
    private fun browserReach(kind: LanAddresses.Kind): String = when (kind) {
        LanAddresses.Kind.WIFI -> "同一 Wi-Fi 下通常可用"
        LanAddresses.Kind.ETHERNET -> "同一网线下通常可用"
        LanAddresses.Kind.HOTSPOT -> "车机连本机热点时可用"
        LanAddresses.Kind.USB -> "USB 网络共享时可用（少见）"
        LanAddresses.Kind.P2P -> "Wi-Fi 直连时可用"
        LanAddresses.Kind.OTHER -> "不一定能连上"
        LanAddresses.Kind.VPN -> "多半连不上（VPN 地址）"
        LanAddresses.Kind.CELLULAR -> "通常连不上（移动网络）"
    }

    /**
     * 浏览器能用来访问本机的地址，**按可达性排序**。
     *
     * 以前这里第一条判据是「车联连的是 127.0.0.1 就给 127.0.0.1」—— 那是错的：
     * Car+ 永远跑在同一台手机上（[CarlifePlusLink.peerIsLocal] 恒为 true），
     * 而浏览器跑在**另一台设备**上，127.0.0.1 对它毫无意义。现场表现就是
     * 「已经连了 WiFi，还是显示 127.0.0.1」。
     *
     * 正确顺序是看**这个地址给谁用**：
     * ```
     *   开着热点（车机连我们的热点）  → AP 那块地址，如 192.168.43.1
     *   同一局域网                   → 本机 wlan 地址，如 192.168.1.23
     *   一个网卡都没有（极罕见）      → 127.0.0.1（只能在车机浏览器和本机是同一台时用）
     * ```
     * 热点优先：热点开着时往往同时还连着上级路由，两个地址都在，而车机只可能
     * 走热点那一侧。
     */
    private fun browserPort(): Int = prefs?.browserPort() ?: WebBridge.DEFAULT_PORT

    private fun browserHttpPort(): Int =
        prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT

    /** 首页「输出方式」：投屏画面 / 浏览器。 */
    private fun pickOutputMode(anchor: View) {
        // 选项只留名字：括号里那两句解释在正常态根本用不上，反而把下拉框撑得很宽。
        // 本机显示的那个叫「本地投屏」，另一个就叫「浏览器」——
        // 而首页那一行的标题**两种模式都叫「投屏画面」**（它说的是"投出去多大的画面"，
        // 跟走哪条路无关）。这两处名字故意不一样，别再统一成一套。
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
            prefs?.setBrowserMode(browser)
            AppLog.i(TAG, "Output mode -> " + (if (browser) "browser (compressed frames over WSS)"
                                               else "cast screen"))
            home?.setOutput(if (browser) "浏览器" else "本地投屏")
            syncBrowserMode()
            // **换了输出方式就重连一次。**
            //
            // 两件事都只有「新握一次手」才会生效：
            //   ① 尺寸档是**两套分开存的**（`sizeMode` / `browserSizeMode`），这里刚
            //      把该模式那一套装回链路，但 `0x18007` 不补发；
            //   ② 通路本身也换了（投屏画面 = 本机解码上屏，浏览器 = 压缩帧直传）。
            // 不重连的话车机那边还是上一套尺寸/上一套通路，现场表现就是
            // 「切了没反应，得自己再按一次重连」。
            val reconnectNow = castingLive()
            if (reconnectNow) {
                AppLog.i(TAG, "Output mode changed: reconnecting so the new size/channel takes effect")
                reconnect()
            }
            // **不再弹提示框**：地址、证书怎么放行、本机不出画面这些，浏览器页上
            // 三张卡写得比弹窗清楚；切换本身也已经由下面这条短提示交代了。
            if (reconnectNow) {
                hint(if (browser) "已切到浏览器模式，正在用新的分辨率重新连接…"
                     else "已改回投屏画面，正在用新的分辨率重新连接…")
            }
        }
    }

    /** 起停浏览器服务与帧泵。幂等 —— 页面切换、重连、改设置都会调它。 */
    private fun syncBrowserMode() {
        // **切过去的那一刻就先按新模式显示目标尺寸**：本地投屏和浏览器报的根本不是
        // 同一个数（前者是手机屏、后者是车机浏览器全屏），等新流上来才改这一行的话，
        // 用户看到的是上一个模式留下的实测值，得等连上才「对」。
        // 这里重开一个窗口（而不是清掉）—— 窗口里 castResText 走 plannedCastSize()，
        // 那边按 `sizeModePref()` 取当前模式那一套，所以显示的必然是**新**模式的数字；
        // 真值到了（onVideoSize）会自动修正，不用谁去关窗口。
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
            return
        }
        // 浏览器模式：音频改由网络侧直送（不走声卡），退出时恢复
        audio?.tapOnly = prefs?.localAudio() != true
        // **浏览器那条路也要 AU 自带 SPS/PPS**（175 章改了）。
        //
        // 以前浏览器样本里剥掉参数集、靠页面的 `description` 提供 —— 但那是一条
        // 只有页面才走的配法，本机解码器从来没这么用过。现在两边喂**完全相同**的字节：
        // 本机解出来是干净的，页面就没有理由不干净。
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
        // 两套尺寸档分开存：切到浏览器就把**浏览器那一套**装回链路（下一次握手生效，
        // `0x18007` 不补发）。不装的话这里会沿用投屏那份，浏览器报出来的尺寸就是错的。
        link?.setSizeMode(sizeModePref())
        syncEncodeSize()
        // 首页那一行（标题 + 数值）也要跟着换：它显示的就是"当前这套会报多大"
        updateHomeRes()
        startBrowser()
        showBrowserOverlay()
        syncLocalAudioMute()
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

    /**
     * 浏览器这一路的 PCM 归一化：不管对端是 44.1k 还是 48k、单声道还是双声道，
     * 出去的一律是 **48kHz / 双声道 / 16bit**。
     *
     * 为什么要在这里归一：用户现场「只有 48kHz 的正常，44.1kHz 的不正常」。
     * 页面的播放器本来也能按源采样率放，但那条路上多一个「源采样率」变量，
     * 一旦它和对端实际送来的不一致，声音就是变调/变速 —— 而这种错在车机上
     * 根本没法现场判断。归一化之后页面只做一件事：按 48k 往外放。
     *
     * 48k 双声道时**直接透传**（不复制、不重采样），这条是最常见的路径。
     */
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

    /**
     * 车机这一路（AudioTrack）该不该静音。
     *
     * **浏览器模式下永远静音，连调试开关「本机音频」也不看。**
     *
     * 用户连着两轮提同一件事：先是「本机打开网页，声音混进车联又从网页出来、
     * 循环播放」，再是「浏览器模式，手机端还是有声音」。两次实测都指向同一个事实 ——
     * 只要这台设备在出声，用户听到的就是它，而不是浏览器。所以浏览器模式下
     * 声音**只从浏览器出**，这里没有例外。
     *
     * 「本机音频」那颗调试开关只在投屏模式下有意义（浏览器模式关着时）。
     *
     * 静音**不拆轨**：拆掉就没有解码、没有混音，也就没东西可送出去了。
     * `setMuted` 自己会判断「没变就不动」，所以每秒调一次也不会刷日志。
     */
    private fun syncLocalAudioMute() {
        val p = prefs ?: return
        val au = audio ?: return
        au.setMuted(p.browserMode())
    }

    private fun startBrowser() {
        // **只有一个监听（TLS，默认 5678），页面用 WebCodecs 解。**
        // 手机这边既不解码也不编码：省掉一次硬件编码、省掉 ICE（VPN 环境下必挂）。
        // 明文 8088 与它上面的缓冲播放 V216 一起删了。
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
                    // 这是**送给浏览器的格式**，不是对端的格式：tap 出去之前已经
                    // 归一化成 48kHz/双声道/16bit 了（见 [tapNormalize]），
                    // 页面的播放器就按这个值往外放，不再做任何重采样。
                    return intArrayOf(TAP_RATE, 2, 16)
                }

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
            // 或者用户关掉了「HTTP 自动跳转 HTTPS」。其余情况一律 307 到 https。
            w.plainServing = plainWanted()
            web = w
        }
        // **tick 必须跟着服务一起回来**：`stopBrowser()` 会 removeCallbacks，
        // 而换端口这条路是 stopBrowser + startBrowser —— 不在这里重新挂上，
        // 之后端口值、Tesla 状态、地址全都不会再刷新（现场：改了端口那一行不动，
        // 改了 Tesla 地址一直显示「正在配置」）。
        ui.removeCallbacks(browserTick)
        ui.post(browserTick)
        AppLog.i("WEB", "Browser video path: compressed frames forwarded to the page (WebCodecs)")
    }

    /**
     * 页面报来尺寸：只有**全屏**那一份会被采纳成「车机屏幕有多大」。
     *
     * 采纳之后两档自动跟着走（见 [encodeScreenSize]）：屏幕分辨率 = 全屏原尺寸，
     * 缩放分辨率 = 长边 1920。**这里不自动重连** —— `0x18007` 不补发，
     * 用户点页面上的「缩放分辨率 / 屏幕分辨率」时才走重连，那一步会带着新值。
     */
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

    /**
     * 页面点了「缩放分辨率」/「屏幕分辨率」：换档 + 重连。
     *
     * **不复用「按视口算尺寸」那套**：编码尺寸只有这两档是现场验证过的
     * （见 [EncodeSize]）。按视口临时算一个「1920×1298」发过去，手机端会按自己
     * 的档位压回来 —— 白折腾一次重连，画面还是老样子，用户只会觉得按钮没用。
     *
     * 顺序与 [pickResolution] 一致：先清「对端自有档位」的记忆（不清的话
     * `setCarScreen` 会无条件跟随对端那一档，我们选什么都不生效），再换档，
     * 最后重连 —— `0x18007` 不补发，不重连就只是记了个偏好。
     */
    private fun applyBrowserSizeMode(scaled: Boolean) {
        val lk = link ?: return
        // **车联里有用户手动设的分辨率时，跟着它走**（= 「随车联设置」）。
        //
        // 这时候按我们自己的缩放/屏幕去请求是白费：Car+ 在手动档位下不采纳，还会弹一个
        // 「需要确认修改分辨率」—— 那个框整块画面都点不动。用户的原话是
        // 「用户手动设置了分辨率的话，就切到随车联设置，而不是又回到缩放分辨率」。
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


    /**
     * 明文页面要图片了：**先把本机解码跑起来**（解到 ImagePump 的 ImageReader 上）。
     *
     * 顺序很重要：没有解码器就没有帧，泵再快也压不出东西。反过来先建泵、
     * 等下一张 IDR 进解码器，页面那边最多等一两秒。
     */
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
            // **先停解码器再拆泵**：反过来的话，解码器还在往一块已经 release 的
            // Surface 上写，会一路抛 IllegalStateException（而且线程已经没人管了）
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

    /** 浏览器里的触摸 → 车联触摸消息。坐标按画面尺寸换算，和本机投屏页同一套编码。 */
    /**
     * 双指：一条消息带两个坐标。
     *
     * `action` 直接用 Android 的动作码（页面发过来的就是 261/262/2），
     * `CarlifeTouch.actionBody` 的第二组坐标就是 pointerx/pointery。
     * 这条路径和本机投屏完全一致 —— 「双指缩放地图」靠的就是它。
     */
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
        // 移动每 16ms 一条，全打日志会淹掉现场：每 30 条汇总一行 ——
        // 有这行才能区分「页面没发移动」和「对端不认移动」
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
        // **这块屏是一个「页面」，不是投屏画面。**
        //
        // 浏览器模式下本机不显示任何画面（画面和触摸都在车机浏览器里），这块屏只回答
        // 一个问题：去哪儿打开。所以它按首页那套 Coui 版式做 —— 页底色 + 分组卡 +
        // 页头，跟着亮/暗主题走；不再是原来那块黑底、居中白字的投屏浮层。
        // 外面套一层 FrameLayout：滚动内容 + **钉在底部**的那排按钮。
        // 系统栏照常显示，所以 inset 加在这一层上 —— 内容与按钮一起让开状态栏/导航栏。
        val page = FrameLayout(this)
        page.background = Ui.pageBg(this)
        Ui.padForSystemBars(page)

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
        // 地址区是一个**竖排列表**：每条 = 地址（等宽、主色）+ 一句「怎么连得上」（灰字），
        // 条目之间一条灰线。
        //
        // 以前是一个多行 TextView —— 两三条挤在一起时分不清哪句说明属于哪个 IP，
        // 而且「查看全部」和地址是同一串等宽字，看着就像地址的一部分。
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
        more.setPadding(padH, Ui.dp(this, 10f), padH, Ui.dp(this, 12f))
        more.isClickable = true
        more.isFocusable = true
        more.background = Ui.ripple(0, 0f, this)
        more.setOnClickListener { toggleAddrExpand() }
        more.visibility = View.GONE
        browserAddrToggle = more
        addr.addView(more)
        Ui.divider(addr, this)
        val cert = TextView(this)
        cert.setTextColor(Ui.ON_SURFACE_VARIANT)
        cert.textSize = 12f
        cert.setLineSpacing(Ui.dp(this, 3f).toFloat(), 1f)
        cert.setPadding(padH, Ui.dp(this, 12f), padH, Ui.dp(this, 14f))
        cert.text = "首次打开会提示自签证书：点「高级 → 继续前往」即可。\n"
            .plus("地址打不开：先确认车机和这台手机在同一个 Wi-Fi，"
                    + "或者车机连的是本机热点。")
        addr.addView(cert)
        Ui.divider(addr, this)
        // 两个端口分开：https 一个、明文一个。
        // 同一个口上既认 TLS 又认明文只能靠「读首字节再分流」，而那条路要自己包 TLS
        // （试过 SSLEngine，真机必挂）；分成两个口之后 https 完全交给平台。
        // **HTTP 在前、HTTPS 在后**：用户先看的是「明文那个口」（5678），
        // 车机浏览器/Tesla 用的都是它；https 是「更好但要求证书」的那条。
        val plainPortRow = Ui.row(
            this, "HTTP 端口", null,
            "" + (prefs?.browserHttpPort() ?: WebBridge.DEFAULT_HTTP_PORT), true, false
        ) { askBrowserPort(https = false) }
        browserHttpPortRow = plainPortRow
        addr.addView(plainPortRow.view)
        Ui.divider(addr, this)
        val portRow = Ui.row(
            this, "HTTPS 端口", null, "" + (prefs?.browserPort() ?: WebBridge.DEFAULT_PORT),
            true, false
        ) { askBrowserPort(https = true) }
        browserPortRow = portRow
        addr.addView(portRow.view)
        Ui.divider(addr, this)
        // 明文访问要不要自动跳到 https。
        //
        // 开着是常态（用户少打一个 s 也不会撞墙）；关掉是给「车机浏览器进不了 https」
        // 那种情况留的 —— 这时 `http://` 直接以明文服务，画面自己改走 WebRTC。
        // Tesla 兼容打开时必须关：那条链路只跑明文（Tesla 没有「继续前往」）。
        val redRow = Ui.switchRow(
            this, "HTTP 自动跳转 HTTPS",
            "关掉后 http 地址直接以明文打开（画面改走 WebRTC）",
            prefs?.httpRedirect() ?: true
        ) { _, checked ->
            if (teslaActive()) {
                // 不可打开：Tesla 那条链路只跑明文，跳转会让车机一个页面都开不了
                notifyUser("Tesla 兼容要用明文访问，先关掉它再改这一项")
                httpRedirectRow?.toggle?.setChecked(false, false)
            } else {
                prefs?.setHttpRedirect(checked)
                applyPlainServing()
            }
        }
        httpRedirectRow = redRow
        addr.addView(redRow.view)
        val addrLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        addrLp.topMargin = Ui.dp(this, 2f)
        body.addView(addr, addrLp)

        // ------------------------------------------------ Tesla 兼容
        Ui.section(body, this, "Tesla 兼容")
        val tesla = Ui.card(this)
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
        tAddr.setPadding(padH, Ui.dp(this, 12f), padH, Ui.dp(this, 12f))
        teslaSubText = tAddr
        tesla.addView(tAddr)
        Ui.divider(tesla, this)
        // 访问地址可改：有的车机认别的地址，或者 6.6.6.6 在自家网络里已被占用
        // `picker = false`：这一行的动作是「弹一个输入框」，不是「上下挑一个」，
        // 所以用进入型的 `›`（和运行日志、外链那几行一致），不画上下双箭头
        val addrRow = Ui.row(
            this, "访问地址", null,
            prefs?.teslaAddress() ?: TeslaVpnService.DEFAULT_ADDRESS, true, false
        ) { askTeslaAddress() }
        teslaAddrRow = addrRow
        tesla.addView(addrRow.view)
        // 热点那一跳做成可点的：很多人找不到「个人热点」在哪一级菜单里
        Ui.divider(tesla, this)
        val hotspot = TextView(this)
        hotspot.setTextColor(Ui.PRIMARY)
        hotspot.textSize = 13f
        hotspot.isClickable = true
        hotspot.isFocusable = true
        hotspot.setPadding(padH, Ui.dp(this, 12f), padH, Ui.dp(this, 12f))
        hotspot.background = Ui.ripple(0, 0f, this)
        hotspot.text = "打开手机热点设置 ›"
        hotspot.setOnClickListener { openHotspotSettings() }
        tesla.addView(hotspot)
        val teslaLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        teslaLp.topMargin = Ui.dp(this, 2f)
        body.addView(tesla, teslaLp)

        // ------------------------------------------------ 说明
        Ui.section(body, this, "说 明")
        val help = Ui.card(this)
        val helpText = TextView(this)
        helpText.setTextColor(Ui.ON_SURFACE_VARIANT)
        helpText.textSize = 13f
        helpText.setLineSpacing(Ui.dp(this, 5f).toFloat(), 1f)
        helpText.setPadding(padH, Ui.dp(this, 14f), padH, Ui.dp(this, 14f))
        helpText.text = "本机不显示画面：触摸、滚轮、双指都在浏览器里操作。\n"
            .plus("声音由浏览器播放，本机保持静音。\n")
            .plus("https 地址用 WebCodecs 解码，浏览器版本要够新（Chrome / Edge 94 以上）。\n")
            .plus("Tesla 兼容那条是明文 http：车机浏览器进不了 https，画面改走 WebRTC，"
                    + "触摸、滚轮、双指和声音都不受影响。")
        help.addView(helpText)
        val helpLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        helpLp.topMargin = Ui.dp(this, 2f)
        body.addView(help, helpLp)

        // 先把那一行文字填好，别等第一次 tick（1 秒后才刷）
        refreshTeslaRow()
        return page
    }

    private fun showBrowserOverlay() {
        val layer = castLayer as? ViewGroup ?: return
        var ov = browserOverlay
        if (ov == null) {
            ov = buildBrowserOverlay()
            browserOverlay = ov
            layer.addView(ov, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        }
        ov.visibility = View.VISIBLE
        // 这块页面是**后来才挂上去**的：窗口的 inset 早在切页时就派发完了，
        // 新子树不主动要一次的话拿不到（`setOnApplyWindowInsetsListener` 不会自己触发），
        // 表现就是「浏览器模式那几个字跑到状态栏上面去了」。
        ov.requestApplyInsets()
        ov.post {
            // 兜底：真拿不到回调（个别 ROM 上 addView 之后不重派发），直接问窗口要一次
            if (ov.paddingTop == 0) {
                applyBrowserPageInsets(ov)
            }
        }
        // 这块页面是**后来才挂上去**的：窗口的 inset 早在切页时就派发完了，
        // 新子树不主动要一次的话拿不到（`setOnApplyWindowInsetsListener` 不会自己触发），
        // 表现就是「浏览器模式那几个字跑到状态栏上面去了」。
        ov.requestApplyInsets()
        ov.post {
            // 兜底：真拿不到回调（个别 ROM 上 addView 之后不重派发），直接问窗口要一次
            if (ov.paddingTop == 0) {
                applyBrowserPageInsets(ov)
            }
        }
        // 调试栏（HUD + 按钮块）是同一个容器里**先**加进去的，这块状态卡后加，
        // 于是把它盖住了 —— 浏览器模式下就「调试模式点了没反应」。
        // 把顶栏提到最前：参数和按钮永远压在卡片之上。
        topArea?.bringToFront()
        // 提示胶囊也提到页面之上，并抬高底距 —— 底下那排按钮会把它压住、挡住
        raiseHintForBrowserPage(true)
        refreshBrowserAddresses()
        ui.removeCallbacks(browserTick)
        ui.post(browserTick)
    }

    /**
     * 把系统栏 / 刘海的高度直接写成这块页面的内边距。
     *
     * 只在 [showBrowserOverlay] 里当兜底用：正常路径是 `Ui.padForSystemBars(page)`
     * 那个监听器在 inset 变化时自己更新；这里只是在"新子树拿不到首次派发"时补一次。
     */
    private fun applyBrowserPageInsets(v: View) {
        val ins = root?.rootWindowInsets ?: return
        val i = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        if (i.top == 0 && i.bottom == 0 && i.left == 0 && i.right == 0) {
            return
        }
        v.setPadding(i.left, i.top, i.right, i.bottom)
    }

    /** 进浏览器页之前拍下的首页（切页之后它就 GONE 了，拍不到）。 */
    private var enterHomeBmp: Bitmap? = null

    /** 进入动画等布局的那一帧（只等一次，避免自己咬自己）。 */
    private var enterAnimWaiting = false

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
     * 进浏览器页：**侧滑返回的逆过程** —— 这一页从右侧推进来，首页往左退并逐渐变暗。
     *
     * 为什么用两张截图演：首页那一摞（pager）压在投屏层**上面**，而这一页在投屏层里，
     * 想让它"盖住首页"就得改层级；改层级又会连累底栏和日志面板。两张截图都挂在 root
     * 最上层，先后关系全由添加顺序决定，谁也不用动。
     */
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
        val r = root as? FrameLayout ?: return
        val w = (if (r.width > 0) r.width else resources.displayMetrics.widthPixels).toFloat()
        val home = enterHomeBmp
        enterHomeBmp = null
        val page = snapshotOf(ov)
        if (page == null) {
            // 拿不到位图（极少见）：只让这一页推进来，功能不受影响
            if (home != null) {
                home.recycle()
            }
            ov.translationX = w
            ov.post { ov.animate().translationX(0f).setDuration(380)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f)).start() }
            return
        }
        // 真页面先藏起来，屏幕上只留两张截图在演
        ov.visibility = View.INVISIBLE

        val homeShot = ImageView(this)
        homeShot.scaleType = ImageView.ScaleType.FIT_XY
        if (home != null) {
            homeShot.setImageBitmap(home)
            r.addView(
                homeShot, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        // 压暗层：跟着首页一起"由亮到暗"（返回时是反过来）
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
            // 首页往左退、同时暗下去 —— 和侧滑返回的 revealHome 完全对称
            homeShot.translationX = -0.22f * w * p
            val sc = 1f - 0.06f * p
            homeShot.scaleX = sc
            homeShot.scaleY = sc
            dim.alpha = 0.45f * p
        }
        va.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                r.removeView(pageShot)
                r.removeView(dim)
                r.removeView(homeShot)
                page.recycle()
                if (home != null && !home.isRecycled) {
                    home.recycle()
                }
                ov.translationX = 0f
                ov.visibility = View.VISIBLE
            }
        })
        va.start()
    }

    private fun hideBrowserOverlay() {
        browserOverlay?.visibility = View.GONE
        raiseHintForBrowserPage(false)
        ui.removeCallbacks(browserTick)
    }

    /**
     * 浏览器页上，提示胶囊要抬到页面之上并抬高底距。
     *
     * 那块页面是不透明的、还盖着底部的四颗按钮：不提到最前就完全看不见，
     * 不提底距就会压在按钮上。
     */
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

    /**
     * 状态卡那两行：**连了几个、走哪条通路**。
     *
     * 早先这里是一整行长文案（「浏览器 1 个连接 · 压缩帧直传（页面解码）· 已送 1896 帧」），
     * 贴在黑底浮层上勉强能读；换成页面之后右侧的值只有一行的宽度，长文案会被挤爆。
     * 帧数这类诊断数据本来每 15 秒就有一行 `VIDEO forward` 日志，不必占界面。
     */
    private fun updateBrowserStat() {
        val w = web ?: return
        val n = w.clientCount()
        val tail = if (w.audioClients() > 0) " · 声音" else ""
        browserStatText?.text = if (n <= 0) "还没连上" else n.toString() + " 个"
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
            // 用户报「浏览器没声音」时，靠这行区分「没送出去」和「送了但页面没放」
            browserTicks++
            if (browserTicks % 5 == 0 || pageAudioLogged == 0L) {
                if (pageAudioBytes != pageAudioLogged) {
                    pageAudioLogged = pageAudioBytes
                    AppLog.i("WEB", "Audio to browser: " + (pageAudioBytes / 1024) + "KB sent, "
                            + (web?.audioClients() ?: 0) + " page(s) playing")
                }
            }
            // 地址每秒跟着刷新：热点是随时开关的，地址变了要立刻反映出来，
            // 否则用户照着旧地址打不开，还以为是服务挂了。
            refreshTeslaRow()
            val before = browserAddrKey
            refreshBrowserAddresses()
            if (browserAddrKey != before) {
                AppLog.i("WEB", "Browser address -> " + browserAddrKey)
            }
            ui.postDelayed(this, 1000)
        }
    }

    /** 对端**实际**编了多大（SPS 优先，其次 `0x10008`）。`0,0` = 还不知道。 */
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

    /**
     * 换完尺寸档之后让对端**立刻**按新尺寸重建编码器 —— 不重连。
     *
     * 以前这里一律 `reconnect()`：`0x18007` 只发一次，只能靠下一次握手生效。
     * 可一次握手要断开、等对端收尾、重新走授权，现场是 5~10 秒黑屏 ——
     * 用户的原话是「改完立刻上屏，不需要等重连」。
     *
     * 现在直接补发 `0x18007`：对端重建编码器 → 发新 SPS + IDR → 本机
     * `onVideoSize` 跟着 `applyLayerSize / applyOrientation`，画面几秒内就是新的。
     *
     * **兜底**：对端若不理（Car+ 手动档位下不采纳我们的尺寸），5 秒后实际流尺寸没变，
     * 就退回重连 —— 那条路至少会把「需要确认修改分辨率」那一轮走完。
     */
    private fun applyNewEncodeSize(note: String) {
        val lk = link ?: return
        // **标记要在 updateHomeRes 之前打上**：那一行正是靠它决定「显示目标值还是实测值」。
        // 顺序反了的话第一次刷新还是旧数字，改档看起来又像没生效。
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
                // 到位了：这一行改回显示**真实**尺寸（对端可能夹过，不一定是我们要的）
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
            "随车联设置（还没学到）"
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
                    hint("还没学到车联的设置 —— 先连一次，它不接受我们报的尺寸时会自动记下来")
                    return@dropdown
                }
                // 切回「跟随」：把记着的那一对重新装进链路，并按它重谈一次。
                prefs?.setPeerProfile(kw, kh)
                lk.setPeerProfile(kw, kh)
                syncEncodeSize()
                AppLog.i(TAG, "Resolution source -> peer profile " + kw + "x" + kh
                        + (if (live[0] > 0) ", it was already the active one"
                           else ", back from the screen size"))
                // 首页那一行立刻对上：否则用户看到的是上一轮的尺寸，像没生效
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
                // **不重连**：直接补发 0x18007，让对端当场换尺寸
                // （见 [applyNewEncodeSize]；它不理我们时才退回重连）。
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

    /**
     * 名字不能叫 `setTheme` —— `Activity.setTheme(int)` 是 final 之外的重名成员，
     * Kotlin 会要求加 `override`，而我们并不想覆写它。
     */
    private fun applyThemeMode(mode: Int) {
        val p = prefs ?: return
        if (p.themeMode() == mode) {
            return
        }
        p.setThemeMode(mode)
        AppLog.i(TAG, "Theme -> " + Prefs.themeName(mode) + ", rebuilding the UI in place (fade)")
        // 颜色是构造 View 时读走的 → 换色板只能重建界面。
        // 会话、解码器、Surface 都不在这里面，重建只是重新摆一遍视图。
        //
        // 重建**留在当前页**（否则换完主题会跳回首页），并用一次交叉淡出盖住
        // 「整块界面瞬间换色」的突变。
        Ui.applyTheme(this, mode)
        Ui.applyDynamicColor(this)
        rebuildUi(fade = true)
    }

    /**
     * 重建整个界面（换主题 / 系统深浅色变化时用）。
     *
     * 先把旧 SurfaceView 上的回调摘掉：不摘的话它的 `surfaceDestroyed` 会晚一步
     * 把 `surfaceReady` 打回 false，把刚建好的新 Surface 状态搅乱。
     *
     * @param fade true = 播一次交叉淡出：把**旧界面**画成位图压在顶上再淡走，
     *             「啪一下换色」变成 260ms 的过渡。换主题、系统深浅色变化都走这个。
     */
    private fun rebuildUi(fade: Boolean = false) {
        // 换主题是「原地换色」，不是「回首页」：先把当前页记下来，重建完补回去。
        //
        // 为什么必须补：buildUi 末尾写死 `showPage(PAGE_HOME)`，而那一步执行时新的
        // Pager 还没量过宽（width == 0），setPage 只改了内部页码、scrollX 仍是 0 ——
        // 于是屏幕上看到的就是首页。真正的落位要等布局给出宽度，所以下面 post 两次。
        val keep = page
        val old = surfaceView
        val cb = surfaceCallback
        if (old != null && cb != null) {
            try {
                old.holder.removeCallback(cb)
            } catch (ignored: Throwable) {
            }
        }
        // 快照必须在 buildUi **之前**画：重建之后 root 已经是新色板的界面了。
        val snap = if (fade) snapshot() else null
        surfaceReady = false
        buildUi()
        if (keep != PAGE_HOME) {
            showPage(keep)
            // 布局落定之后补两次（一次「下一帧」、一次 60ms 后兜底），把 scrollX 真正
            // 挪到那一页。`page == keep` 是防用户在这几十毫秒里自己切走了。
            root?.post { if (page == keep) showPage(keep) }
            root?.postDelayed({ if (page == keep) showPage(keep) }, 60)
        }
        if (snap != null) {
            fadeOutSnapshot(snap)
        }
    }

    /**
     * 把当前界面画成一张位图（换主题时做交叉淡出用）。
     *
     * SurfaceView 的内容不在软件画布里（它是独立的合成层），所以投屏页上这张图会是
     * 黑的 —— 但换主题只发生在设置页 / 首页，那两页投屏层是 GONE，不影响观感。
     * 画不出来就返回 null，退化成「直接换色」，不影响功能。
     */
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
        // 换过适配方式 = 上一轮那句「画面会变形/留黑边」已经过期，重新允许它再提醒。
        // 这里**只重新开闸、不立刻弹**：刚点完「改成拉伸」马上又冒一个相同的框，
        // 那是骚扰。下一次进投屏页（或下一轮连接）时才说。
        saidResWarn = false
        home?.refresh(p)
        settings?.refresh(p)
        // 换适配方式必须 force：从「适应」切到「拉伸」时，画面层的参数确实变了；
        // 但反过来在比例恰好相等的屏上参数可能一模一样 —— 那种情况下缓冲区同样
        // 得重新对齐一次，否则「点了拉伸却没变化」。
        applyLayerSize(force = true)
        AppLog.i(TAG, "Fit mode -> " + Prefs.fitName(v) + " (" + from + ")")
    }

    /**
     * 解码方式。两种都能出画面，差别只在「跟手」与「顺滑」：
     * ```
     *   本地  MediaCodec 解完直接 releaseOutputBuffer 上屏，没有队列、没有追赶 → 最跟手
     *   Media3 ExoPlayer 有自己的时间轴、渲染器排队与丢帧追赶 → 更顺，但永远慢半拍
     * ```
     * **默认本地**（见 [Prefs.decoder] 的注释）：曾经以为 media3 抗花屏，按日志对下来
     * 花屏与我们自己丢 P 帧有关，与引擎无关 —— 那就选跟手的那个。
     * 选项名只留名字本身：解释性括号、「尺寸: 原生 / 1920」这类额外项都不放进下拉框。
     * 改了立刻生效：换引擎不用重连，只是把解码器重建一次（会等对端下一个关键帧）。
     */
    private fun pickDecoder(anchor: View) {
        val items = arrayOf("本地解码", "Media3解码")
        Ui.dropdown(this, anchor, items, prefs?.decoder() ?: Prefs.DECODER_LOCAL) { idx -> setDecoder(idx) }
    }

    private fun setDecoder(v: Int) {
        val p = prefs ?: return
        val wantM3 = v == Prefs.DECODER_M3
        if (wantM3 && !M3Deps.ok()) {
            notifyUser("Media3 依赖不全，只能用本地解码：" + M3Deps.missing())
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

    /**
     * 切换连接方式。两种方式的建链方向相反，所以正在连的那条必须拆掉重来。
     *
     * 切到手动连接时会弹一次说明。两种用法（连本机自己 / 连另一台设备）**要做的事是
     * 同一件**：打开车联，选「百度CarLife+」通道下的「无线连接」。所以文案只讲这一句，
     * 并先说清这一档的身份 —— **本机是车机端**，车联要开在本机或局域网里另一台手机上。
     * 分叉讲反而让人以为「手动 = 只能连别人」。
     */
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
            alert("已切到「" + Prefs.connModeName(v) + "」：会拉起车机端再连本机端口")
        }
        if (linkWanted) {
            reconnectImpl(false)
        }
    }

    private fun setDebugMode(v: Boolean) {
        val p = prefs ?: return
        p.setDebug(v)
        // 唯一的写入点：用户自己在设置里切。**没有任何别处会把调试模式置回 false** ——
        // 默认是关的，一旦用户打开就保持打开（重启、断开、切页、进画中画都不关）。
        // 调试开关**不再动日志闸门**：记录是一直开着的（关掉调试只是不再显示 HUD/调试栏），
        // 这样「平时不记录、出问题才想开」这条最容易丢现场的路就没了。
        AppLog.i(TAG, "Debug mode -> " + (if (v) "on" else "off"))
        applyDebugVisibility()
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

    /**
     * 顶栏里 HUD 与按钮块的排布。
     *
     * 两块都贴 TOP：HUD 靠左、按钮块靠右。
     *
     * - 横屏（800+dp）：两者并排，HUD 放不下就限宽折行。
     * - 竖屏（约 360dp）：按钮块折成多行、横跨整行，一定压到 HUD —— 所以
     *   **让按钮块退到 HUD 下面**（参数在上、按钮在下）。
     *   以前是 HUD 下移，反了：参数是给人读的，就该在视线第一落点。
     *
     * 注意让位走 **topMargin** 而不是 translationY：margin 是布局的一部分，
     * FlowRow 的热区放大（touchExpandX/Y）按子 View 的实际位置算，不认位移。
     */
    private fun syncTopArea() {
        val area = topArea ?: return
        val hd = hud ?: return
        val bar = castBar ?: return

        // 布局这一帧还没算完（切页回来 / 刚要显示调试栏时就是这样，宽高全是 0）。
        // 早期直接 return —— HUD 就停在上一次的位移上，于是「横屏进投屏页
        // 正常、切一趟首页再回来就错位」。这里补一次下一帧的重算，只补一次，
        // 不会自己咬自己。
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

        // 修「横屏点一下按钮 HUD 跑到左侧中间」。
        //
        // 旧判据是「HUD 宽 + 按钮块宽 + 12dp > 顶栏宽」就算撞，撞了就整体下移。
        // 横屏顶栏 800+dp、按钮块限宽 420dp，本该并排放得下；但 HUD 的宽度是跟着
        // 文字长的 —— 点一下按钮，参数刷新一次，最长行能顶到近 700dp ——
        // 于是这一次点击就把 clash 判成真，HUD 被 translationY 挪到按钮块下面
        // （约 92dp，正是用户看到的「左侧中间」）。
        //
        // 按宽度分流：横屏给 HUD 限宽（顶栏宽 - 按钮块宽 - 12dp）让它折行，
        // 永远并排、不下移。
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

        // **顶栏高度必须跟着撑开**：HUD 与按钮块是上下两行，顶栏要装得下两行。
        // FrameLayout 量高度只看布局框，不撑开的话多出来那一截会被裁掉 ——
        // 这就是「竖屏参数显示不全」的另一半。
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

    /**
     * 投屏比例和手机屏不一致时说明一次。
     *
     * 为什么按**宽高比**判、不按像素：投屏几乎永远和手机分辨率不同（1920×1080 vs
     * 1260×2800），按像素判就是每次都弹。真正影响观感的只有比例 —— 比例相同就是等比缩放
     * 铺满，比例不同才会留黑边或裁切。
     *
     * 「以后不再提示」勾上就写进设置，之后在设置页可以再打开。
     */
    private fun maybeWarnResolution() {
        val p = prefs
        if (saidResWarn || !videoKnown || videoW <= 0 || videoH <= 0 || p == null) {
            return
        }
        if (p.hideResHint()) {
            return
        }
        // **浏览器模式一个框都不弹**（179 章之后）。
        //
        // 这块屏不再显示任何投屏画面，它只是一张「去哪儿打开」的说明页；比例对不对
        // 是**页面上那条顶端提示**在管（它按浏览器全屏物理尺寸算，还能「不再提醒」）。
        // 这里再弹一次，是拿手机屏去和画面比，结论和眼前看到的东西无关 —— 用户原话
        // 「切换到浏览器模式后，手机端不再弹投屏分辨率提示」。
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
        // 手机分辨率的**显示顺序跟随投屏画面的方向** —— 投屏是横的
        // （1920×1080），手机也按「宽×高」写（2772×1272）；投屏是竖的就反过来。
        // getRealMetrics 给的是当前屏幕方向的原始值，竖持手机时就是 1272×2772，
        // 和横排的投屏并排读起来一顺一逆，所以显示顺序跟着投屏比例走。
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
        // 「保持当前」是默认动作，按 M3 的规矩用 filled 放在**最右**；
        // 「不再提醒」和「改成另一种」都是 text。这个框只是告知，不该催着用户改设置。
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
                    // ★ 只切换适配方式，**不写 hideResHint**。
                    //   曾经这里顺手把「不再提醒」也写死了，于是点一次「改成拉伸」，
                    //   以后就再也收不到这个提示 —— 而他并没有表达「别再烦我」。
                    //   现在只有按「不再提醒」才永久关闭；按「改成…」只是换个显示方式，
                    //   下一轮连接还会再提一次（当轮不重复弹，免得刚切完又冒出来）。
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

    /**
     * 要报给 Car+ 的「车机屏幕」尺寸（宽, 高）—— 喂给 `0x18007`。
     *
     * 关键是**方向**：Car+ 的「屏幕方向」选竖屏时，投屏页转成竖的（1272×2772），
     * 编码也必须竖着报，否则手机按横屏编，竖着看时画面被裁或变形。
     * 所以这里不能只把 `getRealMetrics` 的返回值原样透传：
     *
     * ```
     * onConfigurationChanged 之后 getRealMetrics 就是当前方向的尺寸，但 onCreate
     * 早期方向还没定下来（requestedOrientation 在 buildUi 之后才设），那时拿到的是
     * 自然方向 —— 竖屏手机横着用的时候就会报反。
     * ```
     *
     * 于是：取物理长/短边 → 按设置里的方向档决定宽高顺序（横屏档用长边作宽，
     * 竖屏档用短边作宽）。只有这两档，没有「自动」——
     * 自动档要等画面尺寸才能决定朝哪边转，实际用起来就是「先横后竖」转两次，
     * 而方向这件事用户自己知道答案，不该让程序猜。
     *
     * 只在建/转向/改设置时算，**只影响下一次握手**（见 [CarlifePlusLink.setCarScreen]）。
     */
    private fun encodeScreenSize(): IntArray {
        // 浏览器模式下**「车机屏幕」就是浏览器全屏那块区域**（见 [browserFull]）：
        // 于是「屏幕分辨率」= 浏览器全屏原始尺寸、「缩放分辨率」= 长边 1920，
        // 两档都跟着浏览器走。方向也不重排 —— 全屏的宽高就是实际朝向。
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

    /**
     * 「画面有多大」的三个来源，按可信度取：**SPS > `0x10008` 协商值 > 我们请求的值**。
     *
     * 为什么不能只看 SPS：
     *
     * ```
     * 用户在 Car+ 里手动改了分辨率 → 它弹「需要确认修改分辨率」等用户点 →
     * 点之前它一个视频帧都不发 → videoKnown 永远是 false →
     * 触摸事件被整段丢弃 → 那个确认框永远点不到 → 死锁。
     * ```
     *
     * 握手时 `0x18007` 已经把尺寸谈好了，用它足够把触点按相对位置映射回画面
     * （[TouchMap.toVideo] 是线性映射，只要画面层矩形对，命中就不受影响）。
     *
     * 画面层、画中画比例、触摸**必须共用这一份**：如果层按 16:9 摆、坐标按 2.18:1
     * 算，点在画面中央的按钮会落到别处。
     */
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

    /**
     * 投屏页的小胶囊按钮。
     *
     * 用 Button 而不是 TextView，是因为有几处要按状态改文案（解码:本地 / 播报:开），
     * 拿到 View 直接强转成 Button 最省事。样式按 M3 的 filled tonal 走：
     * surface-container 底 + on-surface 字 + 全圆角 + 12% 状态层。
     *
     * **底色和字色都是写死的，不跟主题走**：这一排按钮浮在投屏画面上，而画面
     * 绝大多数时候是黑的（视频内容），跟主题没关系。字色用的是 `Ui.TEXT`，
     * 亮色主题下变成 #1A1B20 的深字压在 #1D2024 的深底上 —— 基本看不见。
     */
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

    /**
     * 日志面板标题栏上的按钮：比 [smallButton] 再小一号。
     *
     * 那一行要同时放下「标题 + 复制 / 导出 / 清空 / 关闭」四颗 —— 竖屏 360dp 宽的手机上，
     * 按 smallButton 的 12sp + 左右各 12dp 内边距，四颗就要 224dp，标题只剩 100dp，
     * 「本次连接」直接被省略号吃掉。这里压到 11sp / 8dp，四颗 200dp 出头，标题还留得住。
     */
    private fun panelButton(text: String, l: View.OnClickListener): Button {
        val b = smallButton(text, l)
        b.textSize = 11f
        b.setPadding(dp(8), 0, dp(8), 0)
        return b
    }

    /**
     * 把画面层摆到正确的位置与大小。
     *
     * 适应 = 等比内接（留黑边）；拉伸 = 直接铺满父容器（画面按屏幕比例变形）。
     * 触摸换算只有一份公式，因为它永远按「画面层矩形」线性映射（见 [TouchMap]）。
     *
     * @param force true 时**跳过「尺寸没变就不动」的早退**，强制重新下发一次布局参数。
     *              首帧到达时必须这么来一次：这时候 SurfaceView 的 layout 参数可能
     *              恰好等于目标值（早退），但它的 Surface 缓冲区还停在旧尺寸上 ——
     *              表现就是「画面按小一号贴着左上角、右下留一块黑」（首次连接
     *              没铺满）。重新下发一次会触发 Surface 重新 resize。
     *
     * 第二条早退条件：**投屏层尺寸变了也重下**（[layerParentW]/[layerParentH]）。
     * 另外还有 [healLayerSize] 这条常驻巡检 —— 前两条都是「有机会才修」，而
     * 「关调试 / 首次连 / 从设置回来不全屏」都发生在**没有任何回调**的时刻。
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

    /**
     * 画面层自愈巡检（投屏页每 500ms 走一次）。
     *
     * 三条现象本质是同一条：**关掉调试模式 / 首次连接 / 从设置页回来之后，
     * 画面没有铺满**。它们都发生在「窗口和容器的尺寸没变，但 Surface 那块子 surface
     * 的几何被上一次布局留在了旧值」这种情况 —— 光靠 layoutParams 比对发现不了
     * （参数是对的），必须比对 **View 实际被摆成多大**。
     *
     * 修法是每半秒拿真实值对一次账：不一致就强制重新下发一次布局参数。代价是每 500ms
     * 两个整型比较，收益是这类「看着没铺满」不用用户手动重连。
     */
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
        if (!CarPlusLauncher.hasCarPlus(this)) {
            notifyUser("本机没有车机端（com.oplus.ocar），这条路用不了")
            return
        }
        // 先压住点火开关：接下来 Surface 会被销毁（但仅当还没握手；已握手时压不住任何东西）
        link?.let { if (!it.videoStarted()) it.setHoldVideoAck(true) }
        if (CarPlusLauncher.launch(this)) {
            // 拉起成功**不等于**端口起来了：Car+ 还要用户在它界面里点一次「连接」。
            // 这句是操作指引，走 [hint]（只跟调试开关走）。
            //
            // 曾经在这里挂过一个「还差一步」的弹窗（用户空手回来时把这句话再讲一遍），
            // 0.2.6 整条删掉了：它在真机上判不准 —— 用户明明已经点过、链路正在重试时
            // 照样弹；而且这句指引本身就摆在屏幕上（首页状态 + 保活通知），再弹一个
            // 弹窗只会让人以为出错了。
            hint("在车机端界面点一次「连接」，然后按返回键切回本应用")
        } else {
            notifyUser("拉起车机端失败，日志里有原因")
        }
    }

    /**
     * 断开之前把没抬起来的手势补一个 UP。
     *
     * 手势是「DOWN → MOVE… → UP」三段式，对端靠 UP 才会松手。如果在拖动过程中
     * 按了返回键/重连，对端就一直停在「按住」，重新连上之后表现为「画面不跟手」——
     * 看起来像触摸坏了，其实只差一个 UP。
     *
     * @return true 表示确实补发了一条，调用方最好留一点时间让它写出去再断开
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
     * 重连 = 断开旧会话 → **把 Car+ 叫起来重新发起连接** → 我们再连上去。
     *
     * 为什么必须拉起 Car+：这七个端口是 Car+ 作为手机侧自己 bind 的。会话一旦在它那边
     * 变成「异常结束」，光靠我们重试 connect 只会一直等到超时 —— 它不重建 listener，端口
     * 就一直是死的。只做「断开 + 重连」的话，经常点几次都没反应。
     *
     * 拉起 Car+ 会把本应用压到后台（Surface 可能销毁），因此这条路径必须依赖
     * 「Surface 重建后能自己恢复」—— 那是另一处必须修的。
     *
     * @param relearn true = 先忘掉学到的「对端自有档位」，按当前屏幕重新试探一次。
     *
     * **默认 false**：所有「重连」入口（调试栏、状态栏通知、自动重连）都和首页
     * 「开始连接」走同一条路 —— 沿用记忆里的对端档位。若传 true，记忆一清就又拿
     * 屏幕尺寸去撞 Car+ 的手动档位，结果就是分辨率被强制回手机那块屏。
     *
     * 真要「按屏幕重新谈一次」（例如刚在 Car+ 里把手动档改回默认）只有调试栏**长按**
     * 「重连」：那是刻意动作，不会误触。换屏幕方向也走同一条路（[pickOrientation]）。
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

    /**
     * @param relearn true = 忘掉学到的「对端自有档位」，按当前屏幕重新试探。
     *
     * 我们自己学完对端档位后的**自动**重连 → false：那一次的目的正是「带着新学到的
     * 尺寸再握一次手，让车机上那个点不动的确认框消失」，清掉就白学了。
     */
    private fun reconnectImpl(relearn: Boolean) {
        val lk = link
        if (lk == null || reconnecting || quitting) {
            return
        }
        reconnecting = true
        linkWanted = true
        syncEncodeSize()
        // 新一轮协商，无论清不清记忆都给「学到新档位后自动重握」留一次名额：
        // 对端若真改过档位（手动档换到另一个），这一轮就会学到它，得有人去用。
        autoRelearnLeft = 1
        if (relearn) {
            // 只在**长按**重连（或换方向）时走这条：忘掉记忆、按当前屏幕重新试探。
            lk.relearnSize()
        } else {
            AppLog.i(TAG, "Reconnect keeps the learned peer profile "
                    + "so Car+ does not ask to confirm the resolution again")
        }
        showCurtain()               // 重连的第一秒屏幕上不该还留着上一轮的最后一帧
        val upSent = releaseGesture()
        val listen = peerMode()
        hint(if (listen) "正在断开旧会话，然后重新找车联设备…"
        else "正在断开旧会话，然后拉起车机端重新发起连接…")
        pushKeepAlive(
            "重连中…",
            if (listen) "正在断开旧会话并重新找车联设备" else "正在断开旧会话并拉起车机端",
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
                // **0.9 秒而不是 1.5**：Car+ 从被拉起到 bind 好七条 listener 实测 0.4~0.9 秒
                // （`Launched com.oplus.ocar.CarlifeActivity` 之后 0.5 秒左右就有端口），
                // 1.5 秒里有一半是在干等。真没起来也不怕：connect 自带轮次重试，
                // 下一轮会再试一次，代价只是日志里多一行 round 2。
                ui.postDelayed({ restartSession() }, 900)
            }
        }, "carlinkmonitor-reconnect")
        t.isDaemon = true
        t.start()
    }

    /**
     * 旧会话已经断干净了，复位本地状态并重新建链。**跑在主线程**（Surface/解码器都归它）。
     */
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

    /**
     * 把排队的那次重连补上。
     *
     * 推迟 600ms 再动：刚 `startSession()` 就断开，对端还没开始发字节，
     * 容易被判成重复建链（现象是新一轮连上了却一个字节都不来）。
     */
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

    /**
     * 把「一条视频流」的状态全部归零：解码器、AvcStream、计数、画面尺寸。
     *
     * 手动重连和自动重连都要走这里。新一轮是全新的 SPS/IDR，而 [AvcStream]
     * 里可能还留着上一轮半帧的数据、[PtsClock] 也还记着旧时间轴 —— 不清掉就会
     * 「重连后一直黑屏」或「第一帧等很久」。
     *
     * 必须在主线程调用（ExoPlayer 的全部调用都绑主线程）。
     */
    private fun resetStream() {
        showCurtain()
        stopDecoders()
        // ★ 新会话不许带着上一轮的缓存起来：旧的 IDR 会被 kick() 重放进新解码器，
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
        // 提示按「轮」重新计：只要用户没点过「不再提醒」，每一轮连接都再说一次。
        //
        // 这两行原本只在 startConnect 里清，而「重连」走的是
        // reconnect() → restartSession() → resetStream()，绕过了 startConnect ——
        // 于是同一轮里点过「知道了」之后，重连就再也不提了，看起来像「只弹一次」。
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
        // 音频提醒按轮重置：这是**强制提醒**（没有「不再提醒」），每次连上只要
        // 互联通道真的在搬音频，就再提醒一次 —— 不提醒等于让用户一直没声音。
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

    /**
     * 返回键：**先断开 CarLife 再关闭应用**。
     *
     * 以前「退出」直接 `finish()`，onDestroy 里顺手 close socket —— 我们自己干净了，
     * 但 Car+ 侧还停在「已连接」，组件界面一直显示「运行中」，下次打开也连不上。
     * 现在把「半关 → 等对端收尾 → 关闭」这一段走完再退，日志里能看到
     * `Disconnect complete: half-closed 7/7, peer EOF 7/7`。
     *
     * 用 `finishAndRemoveTask()`：退出就是退出，不留一张空白任务卡在多任务里
     * （否则能从后台划回来一个空壳）。
     */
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
        stopTeslaCompatOnDisconnect("app quit")
        val upSent = releaseGesture()
        hint("正在断开 CarLife…")
        val t = Thread({
            if (upSent) {
                nap(UP_FLUSH_MS)
            }
            lk.disconnect("quit")
            ui.post { finishAndRemoveTask() }
        }, "carlinkmonitor-quit")
        t.isDaemon = true
        t.start()
        // 兜底：断开那一段要等对端收尾，个别情况下能拖到一秒以上。
        // 用户已经按了返回，界面不该吊在那里等 —— 最多给 500ms，剩下的交给 onDestroy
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

    /**
     * 返回键的唯一入口 —— 老接口与新接口都收敛到这里。
     *
     * targetSdk 36 之后系统**不再**调用 `onBackPressed()`：
     * Android 16 把「退出预测式返回」的开关彻底删了，返回事件只走
     * `OnBackInvokedDispatcher`。留 `onBackPressed` 只是为了
     * 万一某个 ROM 还按老路走时有同样的行为。
     *
     * 返回的分流（返回 = 「离开本应用」，去哪一律不断链）：
     * ```
     *   日志面板开着   → 关面板
     *   投屏页         → 弹「重连 / 首页 / 退出」（非调试模式下唯一出口，保留）
     *   会话活着       → 进画中画（浮窗接着播，见 [enterPip]）
     *   其余（没会话） → 回桌面；正常路由走系统回调播预测式动画，
     *                   这里只是降级路径（[backToDesktop]）
     * ```
     * 设置 / 关于页的返回**一律直接回桌面** ——
     * 这个应用的主业就是投屏，返回手势在心里等于「缩回去」，滑回首页反而多点一下。
     *
     * 「退出应用」只剩投屏页菜单里那一个入口 —— 用户按返回的第一诉求是
     * 「离开当前界面」，不是「杀掉 CarLife 会话」。
     */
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
        // 投屏页：菜单是「重连 / 首页 / 退出」。非调试模式下投屏页一个按钮都没有，
        // 这条菜单是唯一的出口 —— 所以投屏页的返回永远走菜单，不进画中画
        // （画中画从其他页进，见 [enterPip]）。
        if (page == PAGE_CAST) {
            // 投屏页 / 浏览器页的返回**都直接回首页**：不断链、画面继续走，
            // 想断开或退出首页上都有按钮。以前这里弹「首页 / 重连 / 退出」三选一，
            // 而那三件事现在首页都有入口 —— 多弹一次只是多一步。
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

    /**
     * 注册返回回调 —— **整个应用只注册一次，在 onCreate 里、setContentView 之前**。
     *
     * 曾经这里是「按页来回 unregister / register」（换观察器、
     * 换动画回调），ColorOS 上**动态注册不生效**：切到设置页后
     * dispatcher 上什么都没挂上，系统按默认处理 —— finish + 回桌面。
     * 「设置、关于的返回也回到了桌面而不是首页」就是它。
     *
     * 现在的结构（三条路的目的地都只由**已注册**的回调决定，不依赖动态注册）：
     * ```
     * 启动时注册一次，之后永不注销：
     *   我们的回调（动画回调，API 34+）—— 投屏页 / 日志面板 / 会话活着（画中画）
     * 按页面挂/摘（只动这一条）：
     *   系统回调 moveTaskToBackCallback（API 36+）—— 没会话的首页/设置/关于回桌面
     * ```
     * 没会话的页面走**系统回调**：注册它之后，返回手势的 dispatch 目标就是它，
     * 系统会播预测式返回动画（跟着手指的那套）并 moveTaskToBack ——
     * **不 finish**，Activity 连 onStop 都不会走，链路原样活着。
     * 这正是「返回桌面的跟手动画」该有的样子（用观察器也能播动画，
     * 但会顺手 finish Activity；改成自己的回调之后动画彻底没了）。
     */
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

    /**
     * 我们的返回回调（动画回调，API 34+；33 上退化成普通回调）。
     *
     * **启动时注册一次，之后永不注销** —— 动态注册在用户机型上不生效
     * （见 [installBackHandler] 的说明）。投屏页 / 日志面板 / 会话活着
     * （进画中画）的返回都由它处理；没会话的首页/设置/关于在系统回调挂着时
     * 轮不到它。
     */
    private var backConsumer: android.window.OnBackInvokedCallback? = null

    /**
     * 系统的「回桌面」回调（API 36+ 的
     * [android.window.SystemOnBackInvokedCallbacks.moveTaskToBackCallback]）。
     *
     * 只在「没会话的首页/设置/关于」挂：它是 dispatch 目标时，系统播预测式
     * 返回动画并 moveTaskToBack（**不 finish**）。拿不到（API<36 / flag 没开）时
     * 降级由 [backConsumer] 走 [backToDesktop]。
     */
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

    /** 进画中画之前停在哪一页 —— 展开时回去（用户从哪缩出去，就回哪）。 */
    private var prePipPage = -1

    /**
     * 「这一次离开是应用自己发起的」（点「关注」行跳去抖音 / 小红书 / 酷安）。
     *
     * [onUserLeaveHint] 分不清「用户按 Home 回桌面」和「我们跳去别家 App」——
     * 不置这个标志的话，点一行社交链接就会先把本应用缩成画中画，再打开对方 App。
     */
    private var leavingByUs = false

    /**
     * 返回回调（全应用共用这一条，启动时注册、永不注销）。
     *
     * 它**不驱动任何自定义跟手位移** —— 返回的两种归宿（系统预测式动画、
     * 画中画收缩转场）都由系统画，我们自己插一腿只会和系统动画打架
     * （试过一轮的教训）。所以 onBackStarted/Progressed/Cancelled 全部空转，
     * 只有 onBackInvoked 做分流（见 [handleBack]）。
     */
    private fun makeBackAnim(): android.window.OnBackInvokedCallback {
        if (Build.VERSION.SDK_INT >= 34) {
            return object : android.window.OnBackAnimationCallback {
                override fun onBackStarted(e: android.window.BackEvent) {
                    // **只有浏览器模式那块屏跟手**：它是一张页面，侧滑本来就该是
                    // 「这一页滑走、首页露出来」。投屏画面/画中画/日志面板没有上一页可露，
                    // 保持原来的做法（松手才动作）。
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

    /** 盖在首页上的那层暗色：跟着手指由暗到亮（1-p），这是标准预测式返回的样子。 */
    private var backScrim: View? = null

    /** 截图当前的圆角半径（px）。**跟着进度长**：起手是 0，滑到底才收圆。 */
    private var backShotRadius = 0f

    /** 当前进度（0..1）。松手时从这里补完剩下的距离，不会"啪"一下跳过去。 */
    private var backFollowProgress = 0f

    /**
     * 把跟手动画摆到第 p 帧。**所有位移都在这里**，手势、松手补完、取消回弹共用一套。
     *
     * ```
     * 这一页(截图)   translationX: 0 → 宽     scale: 1 → 0.96    圆角: 0 → 18dp   alpha 恒 1
     * 首页           translationX: -22% 宽 → 0  scale: 0.94 → 1
     * 压暗层         alpha: 0.45 → 0           （首页"由暗到亮"地出现）
     * ```
     * **不许淡出这一页**：一透明，底下的投屏层（浏览器画面）就透出来了。
     */
    private fun applyBackFollow(p: Float) {
        backFollowProgress = p
        val iv = backShotView
        if (iv != null) {
            iv.translationX = p * iv.width
            val shrink = 1f - 0.04f * p
            iv.scaleX = shrink
            iv.scaleY = shrink
            // **一开始就是圆角**：和屏幕四角同一条弧，不做"直角渐变"——
            // 渐变会在起手那几帧明显看出四角在"长出来"，反而假。
            backShotRadius = screenCornerRadius()
            iv.invalidateOutline()
        }
        backScrim?.alpha = 0.45f * (1f - p)
        revealHome(p)
    }

    /**
     * 首页「露出来」到第 p 帧：0 = 还没进来，1 = 正好落定。
     *
     * 走**标准预测式返回**的位移：上一页从左侧偏移 22% 屏宽的位置往中间推，
     * 同时从 0.94 长到 1。**不淡化**（alpha 恒为 1）—— 半透明的首页会把底下的
     * 投屏层透出来，看起来像"最底层还压着浏览器内容"。
     */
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
                // **优先问窗口**：系统播"窗口收缩"动画时用的就是 `WindowInsets` 这一份，
                // 它按窗口坐标系算（屏幕圆角 + 刘海），和眼前这块内容严丝合缝。
                // `Display.getRoundedCorner` 是整块屏幕的圆角，个别 ROM 上两者会差一截。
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

    /** 这一眼返回是不是「浏览器模式那一页 → 首页」。 */
    private fun backFollowable(): Boolean =
        page == PAGE_CAST && prefs?.browserMode() == true && !inPip && !logPanelOpen()

    /**
     * 开始跟手：把浏览器那一页拍成一张图，压在首页之上跟着手指往右滑。
     *
     * **为什么不直接平移页面本身**：页面底下是投屏层，SurfaceView 在自己的合成层上，
     * 平移一个 View 露出来的是黑色而不是首页。而首页那一摞（`pager` + 底栏）本来就压在
     * 投屏层**上面** —— 只要把它显示出来、再压一张页面截图在它上面平移，就正好是
     * 标准的「上一页滑走、下面那页露出来」。
     */
    private fun beginBackFollow() {
        val ov = browserOverlay ?: return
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
        // 圆角**跟着进度长**：起手是整屏、滑走才收圆（标准的预测式返回就是这样）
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

    /**
     * 松手 / 取消：**把剩下的距离补完**（不是直接跳过去）。
     *
     * 之前 `onBackInvoked` 直接扔截图 + 切页，从 60% 一把跳到结束，看起来像"闪了一下"。
     * 现在按剩余距离算时长（220ms 走完全程，最少 90ms），用同一条曲线补完。
     */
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
                dropBackShot()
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
        backShotRadius = 0f
        backFollowProgress = 0f
    }

    /**
     * 挂上返回回调 —— 只切「回桌面」这一档，且**不动我们的回调**。
     *
     * ```
     *   会话活着 / 投屏页 / 面板盖着 → 我们的回调（进画中画 / 弹菜单 / 关面板）
     *   没会话的首页/设置/关于       → 系统回调 moveTaskToBackCallback（叠在我们的之上）
     * ```
     * 为什么非「纯回桌面」也要我们的回调：会话活着要进画中画、投屏页松手要弹
     * 「重连 / 首页 / 退出」、面板盖着时要关面板 —— 系统都不知道，只能自己处理。
     *
     * 系统回调从「只在首页挂」扩到「没会话的首页 / 设置 / 关于都挂」—— 设置页和
     * 关于页的侧滑也直接回桌面（带系统那套跟手动画），不再滑回首页。
     *
     * 与「按页换观察器」的本质区别：那样会 unregister/register **两条**回调，
     * 动态注册在某些 ROM 上不生效 → 切到设置页后什么都没挂 → 系统 finish → 回桌面。
     * 所以回调
     * **启动时注册一次、永不注销**，动态操作的只有那条系统回调：
     * 挂失败 → 降级走 [backToDesktop]（目的地仍对）；摘失败 → 立刻补注册
     * 我们的（后注册的同优先级回调是 dispatch 目标），双保险。
     */
    private fun syncBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || !backRegistered) {
            return
        }
        // 系统回调只接「纯回桌面」这一档：没会话、不在投屏页、面板没盖着。
        // 会话活着时要由我们转接画中画，投屏页要弹菜单 —— 都轮不到系统。
        // 设置里把画中画关掉之后，「会话活着」也不再需要转接：它就是回桌面，
        // 交给系统回调还能播预测式返回动画。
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

    /**
     * 系统「回桌面」回调（API 36+）。
     *
     * [android.window.SystemOnBackInvokedCallbacks] 是 Android 16 新增的：
     * 把它注册进 dispatcher，系统就会在返回手势时**自己播对应的转场动画**
     * （就是首页退桌面那套跟着手指的），然后 moveTaskToBack —— 不 finish。
     * 它是 `@FlaggedApi`，flag 没开的 ROM 上调用会抛异常，返回 null 走降级。
     */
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

    /**
     * 回桌面（**不断链**）—— 「没会话时返回」的**降级**路径。
     *
     * 正常走系统回调（[syncBackCallback] 的 mode 2）：系统播预测式
     * 返回动画并 moveTaskToBack，Activity 连 onStop 都不走。只有系统回调
     * 拿不到（API<36 / flag 没开 / 注册失败）时，才由 [backConsumer] 走到这里。
     *
     * [moveTaskToBack] 只把 task 挪到后台：onPause 只压视频 ack、onStop 什么都不做，
     * socket 原样活着；从桌面点图标回来直接接着用。linkWanted 保持 true，
     * 万一后台里对端把会话收了，回前台时 openCarPlusIfIdle 会补拉 Car+。
     */
    private fun backToDesktop() {
        AppLog.i(TAG, "Back -> home (task to back, link kept)")
        moveTaskToBack(true)
    }

    // ------------------------------------------------------------ 画中画

    /**
     * 会话是否活着 —— 七条通道至少连上一条。
     *
     * 它决定「返回桌面」的形态：活着 → 进画中画（浮窗接着播），
     * 没活着 → 纯 moveTaskToBack。判定用 connectedCount 而不是 videoStarted：
     * 会话建立起来就算「在播」，手机端还没开始推画面那是另一回事。
     */
    private fun castingLive(): Boolean = (link?.connectedCount() ?: 0) > 0

    /**
     * 进画中画（返回桌面 = 缩成浮窗接着播）。
     *
     * 入口有两：返回手势（[handleBack]）和 Home 键（[onUserLeaveHint]）——
     * 用户说「返回桌面」时两个手势都算，媒体应用的标准做法也是两个都接。
     * 投屏页**不**走这里：它的返回保留「重连 / 首页 / 退出」菜单
     * （非调试模式下投屏页一个按钮都没有，菜单是唯一出口）。
     *
     * 进 PiP 不切页 —— 小窗里先还是用户当前那一页；等系统把窗口收缩完
     * （[onPictureInPictureModeChanged]）再切到投屏页，这样收缩动画播的是
     * 用户熟悉的内容，不会闪一下陌生界面。比例跟着投屏画面走。
     *
     * 拿不到 PiP（ROM 不开 / 参数被拒）就降级回 [backToDesktop] ——
     * 目的地一样是桌面，只是没有浮窗。
     */
    /**
     * 画中画开关（设置 → 投 屏 → 画中画，**默认开**）。
     *
     * `prefs` 还没就绪时按「开」算：这是既定行为，不因为一次
     * 时序问题让老用户突然失去浮窗。
     *
     * **浏览器模式下一律 false**：那块屏上没有画面（画面在车机浏览器里），
     * 缩成浮窗只会得到一张写着地址的小卡片，而用户真正要看的是车机那一页。
     * 所以离开应用就是回桌面 —— 会话、通知、浏览器服务全都照常，只是没有浮窗。
     */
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

    /**
     * 画中画开关（API 26+，minSdk 33 一定有）。
     *
     * 进 PiP：切到投屏页（小窗里只看画面），HUD / 按钮 / 提示全收 ——
     * 24dp 大的窗口里放调试 overlay 只会糊成一片。
     * 出 PiP（点浮窗展开）：回到缩出去之前那一页，调试 overlay 按开关恢复，
     * 画面层重新摆一次（窗口从浮窗尺寸变回全屏，Surface 几何得重算）。
     */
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

    /**
     * 按 Home / 多任务键离开：会话活着就跟返回手势一样进画中画。
     *
     * 分不清「用户回桌面」和「我们跳去别家 App」—— [leavingByUs] 就是为这个
     * 置的：点「关注」行打开抖音时不算回桌面，不缩窗。
     */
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
     * 打开社交账号（关于页「关注」分组）。
     *
     * 三条都是**真实的个人主页**：抖音用 iesdouyin 分享页（里面带 sec_uid）、
     * 小红书用 user/profile（带 user_id）、酷安用 /u/<数字 id> —— 都能直达本人主页，
     * 不再绕搜索页（只有短 ID，构造不出主页链，只能落搜索页）。
     *
     * 先试 App（setPackage 钉包名，装了就落在 App 内置页面里，不用经浏览器），
     * 没装 / 钉不住再让系统挑浏览器。manifest 里有 QUERY_ALL_PACKAGES，
     * 包可见性不构成约束。
     *
     * [leavingByUs]：这一步是「本应用主动跳去别家 App」，不是用户回桌面 ——
     * 置上这个标志，[onUserLeaveHint] 就不会顺手把应用缩成画中画。
     */
    /**
     * 打开社交主页 —— 按候选顺序挨个试，第一个真起来的算数。
     *
     * **第一轮只给 App scheme 钉包名，https 一律裸发**。
     *
     * 之前两轮都钉：`https://www.douyin.com/user/<sec_uid>` 上 `setPackage("抖音")`
     * 时，startActivity 是**成功的** —— 抖音确实声明了 `www.douyin.com` 的 App Links。
     * 但 App 收下这个 intent 之后并不认这种链接形态，页面什么都不加载，
     * 用户看到的就是「点了没任何反应」，而我们还以为跳成功了（tryOpen 返回 true）。
     *
     * 钉包名只适合 `snssdk1128://` 这种**私有 scheme** —— 那本来就是 App 自己声明的
     * 路由。https 要交给系统的 App Link 机制去挑：抖音在、且用户允许它打开支持的链接，
     * 就进 App；否则落浏览器。两种结果用户都能看到内容。
     *
     * @param uris 依次尝试的 URI（App scheme 放前面，https 放后面兜底）
     * @param pkg  优先落进去的包名（只对非 http 候选生效）
     */
    private fun openSocial(uris: Array<String>, pkg: String, name: String) {
        leavingByUs = true
        for (u in uris) AppLog.i(TAG, "Open $name -> $u")
        // 第一轮：只把 App scheme 钉进目标 App。
        for (u in uris) if (!u.startsWith("http") && tryOpen(u, pkg)) return
        // 第二轮：全部裸发，交给系统（App Link / 浏览器）。
        //
        // 不是「每条各试两次」：那样写的话，第一条候选只要被
        // **浏览器**接住，后面几条 App scheme 就永远轮不到了。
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
        // 打开的一律回到「本次连接」：默认视图是它，用户上一次点成「全部」不该被记住
        logFull = false
        lastLogText = null
        panel.visibility = View.VISIBLE
        refreshLog(force = true, scrollDown = true)
        // 面板盖在首页上时，返回该由我们吃掉（先关面板），不能放去 finish 应用
        syncBackCallback()
        // 活着刷新：以前这里是**快照**，打开之后新行不再进面板 ——
        // 排障时最常见的动作就是「连着看它到底停在哪一行」，快照等于逼用户反复开关面板，
        // 而关/开之间那一秒的内容正好会被漏掉。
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
     *
     * @param force  内容没变也重画（清空、切「全部 / 本次」、清掉崩溃头时用）
     * @param scrollDown 强制滚到底；默认只在「用户本来就在底部」时跟到底
     *                   （往上翻着看的时候被拽回底部是最恼人的）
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
        // 「本来贴着底部吗」必须在换文本**之前**问：换完之后内容长高了，能滚的范围
        // 也跟着变大，那时候问就永远得到「没贴底」—— 于是永远不再跟随。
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

    /**
     * 现在是不是贴着底部。
     *
     * 不用 `canScrollVertically(1)`：手指停在离底 1 像素的地方它就答 true，明明看着到底了
     * 却不再跟随，用户就会觉得「日志不自动滚」。留 8dp 容差 —— 惯性滚动收尾时差那么一点
     * 太正常了。
     */
    private fun logAtBottom(sv: ScrollView): Boolean =
        sv.scrollY >= logMaxScroll(sv) - dp(8)

    /** 我们自己发起的滚动（打时间戳，好让滚动监听把这一下从「用户动作」里排除）。 */
    private fun scrollLogTo(sv: ScrollView, y: Int) {
        logScrollByUsAt = SystemClock.uptimeMillis()
        sv.scrollTo(0, y)
    }

    /**
     * 换完文本之后把滚动位置摆对。
     *
     * 三条必须同时成立，缺一条就会「新日志在底下、界面却跳到最上面」：
     * ```
     *   1. 等布局落定再滚（时机）
     *   2. TextView 不能 setTextIsSelectable —— 它 setText 后会 bringPointIntoView，
     *      把第 0 个字带进视野，且发生在我们的滚动之后（真凶）
     *   3. 滚动自己按 [logMaxScroll] 算目标，不用 fullScroll(FOCUS_DOWN)；
     *      「是否在底部」看差值与 8dp 容差，并补一次 100ms 后的确认
     * ```
     */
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
            // 用户这几百毫秒内自己滚过 → 以他为准，绝不拽回去
            val userMoved = logUserScrollAt > startedAt
            if (stillOpen && !userMoved) {
                val m = logMaxScroll(sv)
                if (sv.scrollY < m - dp(4)) {
                    // 这一次修正是**预期行为**（文本刚变长、布局又晚了一步），不是异常，
                    // 所以不写日志：面板开着的时候它每秒都会发生一次，写进去只是把真正的
                    // 现场淹掉。
                    scrollLogTo(sv, m)
                }
            }
        }, 100)
    }

    /**
     * 「上次崩溃 / 上次运行的最后几行 + 分隔线」这段头，什么都没有就是空串。
     *
     * [lastRunTail] 的用途：进程被系统杀掉（低内存、原生崩溃）时
     * 根本没有 Java 异常，[Crash] 也写不了报告 —— 但日志已经落过盘，
     * 那几行就是唯一的现场。
     */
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

    /**
     * 复制全部现场：**上次崩溃报告 + 本次日志**。
     *
     * 1.3 只拷了 [AppLog.dump] —— 崩溃报告是拼在面板文字里的，不在日志缓冲里，
     * 于是用户复制完发过来只有半截，最关键的堆栈整段丢了。这里统一拼好再进剪贴板。
     */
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

    /**
     * 导出：把现场打成一个 zip。
     *
     * 包里装什么见 [exportInfo]；一句话是「**本次运行全量 + 本次连接 + 最近几次连接的历史
     * + 崩溃报告 + 环境信息**」—— 一个包就够复现问题，不用再来回要「再导一次」。
     *
     * 打包放后台线程：5 个 1MB 的日志读 + 压缩在主线程上就是一次白屏。
     * 结果用 toast 回话而不是面板里的胶囊：**面板是整块盖在最上面的**，胶囊在它下面，
     * 用户根本看不见。
     */
    private fun exportLogs() {
        if (exporting) {
            toast("正在打包，稍等")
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
        }, "carlinkmonitor-export")
        t.isDaemon = true
        t.start()
    }

    /**
     * 把 zip 落到用户拿得到的地方。
     *
     * 第一选择是系统「下载」目录（MediaStore）：Android 11+ 之后 `Android/data/…`
     * 从 PC/MTP 里根本进不去，落在那里等于「导出到没人能找到的地方」。
     * 车机上 MediaStore 偶尔会被 ROM 拦（没有 Downloads 提供者），所以留了第二条：
     * 应用自己的外部目录 —— 至少 adb pull 拿得到。
     *
     * @return 给用户看的位置描述
     */
    private fun saveZip(name: String, bytes: ByteArray): String {
        try {
            val cv = ContentValues()
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CarLinkMonitor")
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1)
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                val done = ContentValues()
                done.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, done, null, null)
                return "下载/CarLinkMonitor/" + name
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "MediaStore export failed, falling back to the app dir: $e")
        }
        val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "export")
        if (!dir.exists() && !dir.mkdirs()) {
            throw java.io.IOException("no writable directory")
        }
        val f = java.io.File(dir, name)
        f.writeBytes(bytes)
        return f.absolutePath
    }

    /**
     * zip 里那份 `info.txt`：**先写环境，再写这个包里每个文件是什么**。
     *
     * 为什么环境值跟日志分开存：日志里也有这些行，但它们散在几千行中间 —— 打开 zip
     * 第一眼要能回答「这是哪个包、什么机器、我们请求的编码尺寸是多少、对端实际给了多少」。
     */
    private fun exportInfo(head: String, name: String, historyFiles: Int): String {
        val sb = StringBuilder()
        sb.append("车联小屏 · 日志包\n")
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

    /**
     * 清空日志：内存 + 磁盘上的历史文件一起清。
     *
     * 为什么两步都要清：用户点「清空」的意思是「接下来这一段干净地从零开始」。
     * 只清内存的话，下一次导出照样把前几次连接的日志打进去 —— 那种「清空了还在」
     * 比不给按钮更糟。清完立刻换一个空文件继续写，落盘不中断。
     */
    private fun clearLogs() {
        val removed = AppLog.clearAll()
        // 崩溃报告和「上次运行的尾巴」也是现场的一部分，一起清掉（它们只在这块面板上）
        crashReport = null
        lastRunTail = null
        logHead = ""
        logFull = false
        lastLogText = null
        // ★ 磁盘上的崩溃报告也要删。
        //
        // 只清内存的话，下次启动 `Crash.readLast()` 照样读到那份文件，面板最上面又冒出
        // 「上次运行时崩溃」—— 用户已经点过清空了，还每次提醒，就成了骚扰。
        // 阶段文件（stage.txt）一起清：它是崩溃报告的「死在哪一步」，留着也会被下一次
        // 报告接上去，变成一条对不上的现场。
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

    /**
     * 手指 → 车联。
     *
     * 三条纪律：
     *  1. 落在黑边上不发 DOWN —— 对端会把那一下当成真点击；
     *  2. DOWN/MOVE/UP 必须配对，重复 DOWN 对端会抛 `duplicate down`；
     *  3. 不知道真实视频尺寸时一个字节都不发，否则坐标全错。
     *
     * ### 多指：一条消息带两个触点（第 113 章，反编译官方车机端确认）
     *
     * 官方 `0x68001` 的负载是 `CarlifeTouchAction`，proto 定义里有 **5 个字段**：
     *
     * ```proto
     * message CarlifeTouchAction {
     *     required int32 action   = 1;   // 原始 MotionEvent 动作码（含指针索引）
     *     required int32 x        = 2;   // 指针 0 的 x
     *     required int32 y        = 3;   // 指针 0 的 y
     *     optional int32 pointerx = 4;   // ★ 指针 1 的 x
     *     optional int32 pointery = 5;   // ★ 指针 1 的 y
     * }
     * ```
     *
     * 官方车机端的实现（`Lh8/b.b()`，反编译得到）是：
     *
     * ```java
     * b.setAction(event.getAction());                 // 261 / 262 这种带索引的原值
     * b.setX(getX() * videoW / viewW);                // 指针 0
     * b.setY(getY() * videoH / viewH);
     * if (event.getPointerCount() > 1) {              // ★ 第二根手指塞进同一条消息
     *     b.setPointerx(getX(1) * videoW / viewW);
     *     b.setPointery(getY(1) * videoH / viewH);
     * }
     * ```
     *
     * 也就是说多指**不是**「每根手指各发一条 MOVE」—— 一条消息就能同时表达两个触点。
     * 我们前几版一直没填 `pointerx/pointery`，对端自然永远只看到一个触点：
     * 先是两条 MOVE 互相抢「当前指针」（表现为旋转），后来只发一根（表现为缩放不了）。
     *
     * ### 两条通道
     *
     * ```
     * 触摸方式 = 多指（默认）  整笔走 0x68001，单指也走这里（官方就是这么统一的）
     * 触摸方式 = 单指（兼容）  整笔走 0x68002/3/4，行为和加多指之前完全一样
     * ```
     */
    private fun onRootTouch(v: View, e: MotionEvent): Boolean {
        // 浏览器模式下画面在车机上，本机这块屏**不是输入源**：手机上的触摸一个都不发。
        // 否则「手机点一下 + 车机点一下」两路输入会互相打断（对端看到的是两次 DOWN），
        // 用户要的是「只捕捉浏览器」。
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
                        hint("还没谈好画面尺寸，触摸先不发（等握手）")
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

    /**
     * 发一条复合动作报文：**一条消息带两个触点**（官方车机端就是这么发的）。
     *
     * - `action` 用 `event.action` 原值 —— `POINTER_DOWN/UP` 天然带指针索引
     *   （261 / 262），MOVE 是 2，DOWN/UP 是 0/1；
     * - `x, y` = 指针 0；`pointerx, pointery` = 指针 1（只有一根手指时不填）。
     */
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

    /**
     * 结束复合通道的一笔手势 —— **只给「没有 MotionEvent 可读」的场景用**（断开连接前补 UP）。
     *
     * 正常抬手走 [onRootTouch] 的 `ACTION_UP` 分支，那里有真实坐标。
     */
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

    /**
     * 显示系统栏（首页与设置页要它，投屏页不要）。
     *
     * 状态栏图标颜色要跟着主题走：暗色底给浅色图标（清掉 light 标志），亮色底给深色图标
     * （置上 light 标志）—— 固定成浅色图标在亮色主题下会变成「白底白字」，看不见。
     */
    private fun showSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bars30.show(window, Ui.dark)
            } else {
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
            window.statusBarColor = Ui.BG_TOP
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

        /**
         * @param dark true = 深色底（要浅色图标，清掉 light 标志）；
         *             false = 亮色底（要深色图标，置上 light 标志）
         */
        fun show(w: android.view.Window, dark: Boolean) {
            val c = w.insetsController ?: return
            c.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            c.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        }
    }

    /**
     * 排障用的底部胶囊提示 —— **只在调试模式打开时显示**。
     *
     * 这群提示绝大多数是「正在等第一个 IDR」「已换一块新 Surface 重来」「媒体引擎
     * 切过来了」这类过程说明：开发者看了有用，正式用的时候只是隔一会儿闪一下的噪音，
     * 而且用户既不知道该拿它做什么、也没法追问。所以它跟着调试开关走，
     * 和 HUD、按钮栏一条规矩。
     *
     * 真正要让用户看见的东西走 [alert]，那条路不受开关影响。
     */
    private fun hint(text: String) {
        if (prefs?.debug() != true) {
            return
        }
        showPill(text, 3500)
    }

    /**
     * 必须让用户知道的失败：解码失败、没装 Car+、依赖不全。
     *
     * 和 [hint] 只差一条 —— **不看调试开关**。否则调试模式一关，
     * 「解码失败」就退化成一块沉默的黑屏，那比弹一条提示糟得多。
     * 停留时间给到 6 秒：这类话说短了根本读不完。
     */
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

    /** 给用户一句话：投屏页用底部胶囊，首页/设置页用 toast（那边没有 bottom hint）。 */
    private fun notifyUser(text: String) {
        // 只有**失败**走这里：没装 Car+、拉起 Car+ 失败、切解码不成功 —— 用户自己按
        // 出来的结果出了错，必须回话，所以走 alert 而不是 hint —— 别让「调试模式关着」
        // 把它们一起吞掉。操作指引（拉起 Car+ 后「去点一次连接」）不算失败，
        // 走 hint。
        alert(text)
    }

    private fun toast(text: String) {
        try {
            android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * 每 5 秒一行的「资源 + TTS 通道」遥测。
     *
     * **为什么加这个**：「导航开始没多久、音频有点卡顿、卡顿一会之后闪退」
     * 的日志里一条异常都没有，进程是被系统直接收走的（低内存 / 原生崩溃），
     * 所以下一次必须留下能区分的证据：
     * ```
     *   Java 堆逼近上限 → 我们自己的对象在漏（多半是缓存队列）
     *   原生堆一路涨     → 硬解/音频缓冲，MediaCodec 侧的锅
     *   系统可用很低/低内存=true → 被 LMK 杀的，跟代码无关，得看整机
     *   线程/fd 一路涨   → 线程或 socket 泄漏
     * ```
     *
     * 第二段是 TTS 通道的「原始字节 vs 成帧数」：字节在涨、成帧不涨，就是
     * 「帧读到一半卡死」的铁证（那时导航必然没声音，而且这条通道再也醒不过来）。
     */
    /**
     * 每 15 秒一行解码计数 —— **专门用来证明「花屏是我们自己丢出来的」**。
     *
     * ```
     *   fed      喂进解码器的帧数
     *   rendered 真正上屏的帧数
     *   skipped  解码了、但没上屏（同一批里只显示最新一张；不影响参考链，不会花）
     *   dropped  整段丢掉的帧数（断参考！只允许在等 IDR 时发生）
     *   resync   「整段丢掉、等下一个 IDR」的次数 —— 正常应该一直是 0
     * ```
     *
     * 画面花了而 `resync` 在涨，就是这里丢的；`resync` 一直是 0 却还花，
     * 那就不是我们的解码链路，得往对端编码/链路去看。
     */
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

    /**
     * 统计心跳的间隔：前台 500ms，**看不见时 2 秒**。
     *
     * 这个循环里三件事的急迫程度完全不同：
     * ```
     *   HUD 文本      → 只在调试面板打开时才拼（见 [stats]），前台 2Hz 正好
     *   画面层对账    → 只在投屏页做（[healLayerSize] 自己判断），出问题也是人眼看着的时候
     *   media3 兜底   → 判定窗口本来就是 3 秒，2 秒粒度照样抓得住
     * ```
     * 以前不管在不在前台一律 500ms —— 退到后台之后仍然每秒叫醒两次 CPU，
     * 而这期间上面三件事一件都不会发生。降回 0.5Hz 对功能没有影响。
     */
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
            // 计数），以前这一格在 media3 引擎上一直是 0fps，看着像卡住了。
            val rendered = if (useM3) (m3?.rendered() ?: 0) else (decoder?.rendered() ?: 0)
            if (fpsAt == 0L) {
                fpsAt = now
                fpsRenderedAt = rendered
            } else if (now - fpsAt >= 1000) {
                fps = (rendered - fpsRenderedAt) * 1000L / max(1L, now - fpsAt)
                fpsRenderedAt = rendered
                fpsAt = now
            }
            // media3 的兜底：帧一直在往里推，却三秒没有新帧上屏 —— 与其让用户对着定住的
            // 画面猜，不如直接退回本地解码（本地那条链路自己会重启、会换 Surface）。
            // m3 取成局部 val：它随时可能被别的路径置空，判空和用之间隔着一个会话
            // 比较，两次读成员变量不是同一个东西。
            val m = m3
            if (useM3 && m != null && m.isRunning()) {
                val session = m.startedAt()
                val mr = m.rendered()
                val mp = m.pushed()
                if (session != m3Session) {
                    // 新起了一个 ExoPlayer：三个计数和计时器都属于上一次会话。
                    // 「切到 M3 立刻被弹回本地」就是这条 —— m3StuckSince 还停在
                    // 两次切换之前，一进判断就 now - m3StuckSince > 3000（日志里
                    // 02:04:29.759 切过来，02:04:29.964 就判失败，只有 205ms）。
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
                    // `!m.awaitingKey()`：它也在「丢了参考链、等 IDR」的状态里 —
                    // 那段时间没有新帧上屏是正常的，不能判成卡死切回本地
                    // mp == 0 说明还卡在「等关键帧」的闸门前：那不是 m3 的错，
                    // 闸门还关着同理 —— 里面的 P 帧根本没到 m3 手上。
                    // 这两种情况交给 watchFirstFrame 的阶梯处理，别在这里无谓地切走。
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
            // ★ 调试面板关着就整段不拼。
            //
            // 以前只 gate 了最后那一行 setText：StringBuilder 照拼 30 多次 append
            // （含 String.format、字节换算、几个 getter），而 HUD 绝大多数时间是 GONE —
            // 2Hz 的主线程白跑一趟，顺手还制造一堆临时字符串让 GC 收拾。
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

        /** 向系统要 VPN 授权用的 requestCode（Tesla 兼容）。 */
        private const val REQ_TESLA_VPN = 0x7E51

        /**
         * 「上次没走完」的标记文件。
         *
         * 名字跟着应用名走（`carlinkmonitor`）。[LEGACY_MARKER] 是改名前的同名标记 ——
         * 升级上来时它还躺在 filesDir 里，认它一次，认完删掉，之后只剩新的那份。
         */
        private const val MARKER = "carlinkmonitor-running.marker"
        private const val LEGACY_MARKER = "cldbg-running.marker"

        /** 改名前的单文件日志。只用来迁移，见 [migrateLegacyLog]。 */
        private const val LEGACY_LOG = "cldbg-last.log"

        /**
         * 「手动连接」到底要用户做什么 —— **全应用只此一份**（切换模式、找不到车联、
         * 首页状态、保活通知都用它，改一处就全改）。
         *
         * 顺序按「先讲身份、再讲动作」排：手动连接最容易误会的一点是「我这台是车机还是手机」，
         * 说清了才知道为什么车联要开在**本机或另一台手机**上，而不是本机。
         */
        internal const val MANUAL_MODE_BODY = "当前手机充当车机端。\n\n" +
                "在当前手机或局域网内其他手机中，打开车联，并选「百度CarLife+」通道的「无线连接」。"

        /**
         * 进程级链路：Activity 没了也不丢。
         *
         * 「首页返回桌面还是会断联」的成因：moveTaskToBack 本身不断链，但个别
         * ROM 在返回桌面时会顺手 finish Activity（或系统杀后台），onDestroy 照旧
         * link.stop()，CarLife 就断了。现在链路提升到进程级：**只有用户真的点
         * 「退出」（[quitting]）才断**；否则 onDestroy 只摘监听、对象留着，
         * 下一个 Activity 原样接着用（socket、端口、会话状态全在）。
         */
        private var sharedLink: CarlifePlusLink? = null

        /**
         * 从通知的「退出」按钮断掉进程级链路（Activity 已经不在了时的兜底）。
         *
         * [quit] 走不到（没有 Activity 执行它），但链路还在进程里跑着 ——
         * Car+ 侧会一直停在「已连接」。这里补一次礼貌的半关，然后清引用：
         * 用户之后从任务卡回来，onCreate 会新建一条全新的链路，而不是
         * 接一条我们主动断开的。
         */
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
            }, "carlinkmonitor-notify-exit").apply { isDaemon = true }.start()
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

        /**
         * 关于页。编号排在最后是为了不和投屏页撞 —— 投屏页不是底栏目的地，
         * 它的编号只在这几个 `page ==` 比较里用得到。
         */
        private const val PAGE_ABOUT = 3

        /**
         * 换主题时旧界面淡出的时长。
         *
         * 260ms 和底栏翻页的 settle 时长一致 —— 同一个界面里两个「大动作」用同一条
         * 节奏，看着才是一套动效；再长就会有「卡了一下」的错觉。
         */
        private const val THEME_FADE_MS = 260L

        /** 触摸 MOVE 的最小间隔：60Hz 够顺，再密只会把 TOUCH 通道灌满。 */
        private const val MOVE_INTERVAL_MS = 16L


        /**
         * 断开与重连之间的空档（ms）。
         *
         * CarLife 组件处理「会话结束」是异步的：我们半关之后它的读线程要跑完一轮才能
         * 把状态回落。紧接着连上去会被判成重复建链（0.8.2 里的 "one instance per experiment"），
         * 现象就是新一轮连上了却一个字节都不来。400ms 是留够一个调度周期的最小值。
         */
        private const val RECONNECT_SETTLE_MS = 400L

        /**
         * 浏览器模式下 ICE 这么久还没连上就主动放弃、改用 MJPEG。
         *
         * 局域网里 ICE 正常是几十毫秒，15 秒是 ICE 自己的超时。等它等于让用户
         * 对着黑屏站半分钟；10 秒足够排除「刚连上还在 gather」这种情况。
         */
        private const val RTC_GIVE_UP_MS = 10_000L

        /** 断开前补发的 UP 需要多久写出去才安全（ms）。发送线程 200ms 醒一次，40ms 够用。 */
        private const val UP_FLUSH_MS = 40L

        /**
         * 日志面板一次画多少行。
         *
         * 不再是「越多越好」：面板现在**每秒重画一次**（见 [logTicker]），行数直接决定
         * 每秒的排版开销。400 行 ≈ 一屏半的滚动量，够看清一次连接的来龙去脉，
         * 又不会让 60Hz 的车机屏在重绘时抖一下。
         */
        private const val LOG_LINES = 400

        /** 面板刷新间隔（ms）。一秒一次：日志本身就是按秒刷盘的节奏，更快只是白烧电。 */
        private const val LOG_TICK_MS = 1000L

        /**
         * 统计心跳（前台）：HUD 要跟着走，500ms 一刷正好。
         *
         * 这也是 media3「推了帧却不上屏」的兜底采样点 —— 判定窗口是 3 秒，
         * 500ms 粒度足够，别指望它能更快。
         */
        private const val STATS_TICK_MS = 500L

        /**
         * 统计心跳（**看不见的时候**）：2 秒一次。
         *
         * 退到后台之后 HUD 不显示、画面层对账不适用，只剩 media3 兜底还需要跑，
         * 而它的窗口是 3 秒 —— 2 秒采样最多晚 2 秒发现，换来的是把这 2Hz 的
         * 唤醒降回 0.5Hz（车机上「放着不动也在热」的一大半就是这类心跳）。
         */
        private const val STATS_TICK_BG_MS = 2000L

        /**
         * 帧率观察的兜底上限（ms）：预热结束后最多等这么久，还攒不够证据就放弃。
         *
         * 判据已经不是固定窗口了（见 [maybeWarnFps]），正常情况下会一直等到有结论；
         * 这个上限只为「用户连上之后一直不碰屏幕、画面全程静止」这一种情况准备 ——
         * 那时什么都不该提示，但也不能每秒一直空转下去。
         */
        private const val FPS_OBSERVE_MAX_MS = 120000L

        /**
         * 帧率提示的**预热期**（ms）：第一帧上屏后再等这么久才开始取样。
         *
         * 重连（尤其是换分辨率之后）头一两秒解码器还在追时间轴（日志里的
         * `Playback speed 1.30x ... catching up`），这一段的 [fps] 本来就偏低。
         *
         * V138 从 1.2 秒抬到 2 秒：判据改成「连续 5 个采样都低」之后，起步这几拍
         * 不再靠 20 秒的长窗口去吸收，只能靠预热先避开 —— 多等 0.8 秒换掉一次误报。
         */
        private const val FPS_WARMUP_MS = 2000L

        /**
         * 采样间隔（ms）：**必须对齐 [fps] 的更新周期**（1 秒一次）。
         *
         * 原来这里是 500ms，而 [fps] 每秒才刷新一次 —— 于是同一个数值被记两次，
         * 「攒够 N 个采样点」实际只覆盖了 N/2 秒。判据以为自己看了 4 秒，
         * 其实只看了 2 秒，这就是「太容易误报」的一半原因。
         */
        private const val FPS_SAMPLE_MS = 1000L

        /**
         * 抖音主页的唯一身份：`sec_uid`（账号的加密 id，一人一个、不会变）。
         *
         * 从分享页里解出来的，与短链 302 跳转后带的 `sec_uid` 参数一致。
         * 由它派生的长链 / scheme 现在都只是**留档**（不在候选列表里，见各自注释）——
         * 当前候选只有 [DOUYIN_URL] 一条。
         */
        private const val DOUYIN_SEC_UID =
            "MS4wLjABAAAAT1O314XZ-gbhkc5Vx_10HKTFSBfRCVyJhI9YdFaf204"

        /**
         * 抖音网页版主页长链 —— **留档，不在候选列表里**。
         *
         * 它曾排第一，本意是「账号本身的地址，号在就一直在」。但装了抖音的
         * 机器上它被 App Links 接管后，落地页和 scheme 一样是空的 —— 抖音对
         * 「从外部直接落主页内容」这件事全线收紧，只有分享体系出来的链接才给看。
         * 要恢复它，改 [onDouyin] 的候选数组即可。
         */
        private const val DOUYIN_WEB = "https://www.douyin.com/user/" + DOUYIN_SEC_UID

        /**
         * 抖音 App 的私有 scheme：`snssdk1128://user/profile/<sec_uid>`。
         *
         * **留档，不在候选列表里**。曾用它打头时确实「装了抖音就直落本人主页」，
         * 但那条路是**裸发**走通的：钉包名时抖音没有匹配的 activity，`startActivity`
         * 抛异常，`openSocial` 换下一个候选裸发才送进去。之后同一条路又会落在空白页
         * —— 抖音收紧了外部落内容的口子，所以现在走 https 短链。
         */
        private const val DOUYIN_SCHEME = "snssdk1128://user/profile/" + DOUYIN_SEC_UID

        /**
         * 抖音私有 scheme 的数字 uid 形式：`snssdk1128://user/profile/<uid>?refer=web`。
         *
         * **已不在候选列表里**。留档是因为这串被用户亲手
         * 给出来过，且多次实测结论一致：能唤起抖音，但落地页空白 ——
         * 抖音把 uid 加密了，对外只暴露 sec_uid，外部拿数字 id 拼的 profile 路由
         * 它能认、却取不到内容。要真正落内容得走开放平台 get-user-profile 的
         * 带签名跳转串（access_token + 服务端），这个应用没有这套东西。
         * 哪天抖音放开数字 uid 再把它加回 [openSocial] 的抖音候选。
         */
        private const val DOUYIN_SCHEME_UID =
            "snssdk1128://user/profile/2223882182?refer=web"

        /**
         * 抖音分享短链 —— [DOUYIN_URL] 现在就是它。
         *
         * 短链是分享体系发的码：账号改名/改设置、原分享被删或平台回收都可能让它
         * 失效，而这个失效我们这边完全看不见。失效了就换一条新的短链。
         *
         * 必须先于 [DOUYIN_URL] 声明：Kotlin 的 `const val` 引用另一个 const
         * 时不能向后引用（编译期常量求值顺序），写反了直接报
         * 「variable 'DOUYIN_SHORT' must be initialized」。
         */
        private const val DOUYIN_SHORT = "https://v.douyin.com/jedVEHFUkuA/"

        /**
         * 抖音主页 —— 当前**唯一**的抖音候选，用的是**分享短链**
         * `https://v.douyin.com/jedVEHFUkuA/`。
         *
         * 为什么不用主页长链 [DOUYIN_WEB]：实测 —— **长链
         * `www.douyin.com/user/<sec_uid>` 会被浏览器接走（跳浏览器），短链才
         * 落进抖音 App**。差别在于短链是分享体系发的码，抖音注册了它的
         * App Link / 跳转规则；而账号主页长链在装了浏览器的机器上由 Chrome
         * 一类的 https intent-filter 抢走。
         *
         * https 候选在 [openSocial] 里只走第二轮**裸发**（第一轮只给非 http
         * 钉包名）—— 钉包名会把「App 不认这个链接形态」伪装成
         * 成功，后面的候选就轮不到了。
         */
        private const val DOUYIN_URL = DOUYIN_SHORT

        /**
         * 小红书 App 的私有 scheme：`xhsdiscover://user/<user_id>`
         * 现在排第一）。user_id 与 [XHS_URL] 里是同一个。
         *
         * 为什么加它：https 长链靠系统 App Link 送进小红书，落地页显示什么由
         * App 版本决定 —— 用户实测同一条链接「之前正常、这个版本失效」，而
         * 代码侧（字符串 / 调用链 / 混淆映射）核验完好，失效在设备侧。
         * 私有 scheme 不经过 App Link，直接走 App 自己的深链路由。
         * 钉不上（无匹配 activity）就落到 [XHS_URL] 裸发，由系统决定去处。
         */
        private const val XHS_SCHEME =
            "xhsdiscover://user/5ba6282c6b58b733daff0893"

        /**
         * 小红书主页 https 长链（`user/profile` 后面那串是 user_id）。
         *
         * 实测可直达本人主页，但已降到第二道：小红书 App 升级后这条 App Link
         * 可能不再落地内容（见 [XHS_SCHEME]）。
         */
        private const val XHS_URL =
            "https://www.xiaohongshu.com/user/profile/5ba6282c6b58b733daff0893"

        /** 酷安主页（/u/ 后面是酷安的数字 uid）。 */
        private const val COOLAPK_URL = "https://www.coolapk.com/u/423329"

        /**
         * 「开始连接」之后隔多久去拉 Car+（ms）。
         *
         * 不留这个间隔，用户点完按钮看到的是「界面闪一下 → 直接跳到 Car+」，
         * 状态卡那句话一个字都来不及看。0.5 秒够首页画完第一帧并显示出「正在等待」。
         */
        private const val CAR_PLUS_DELAY_MS = 500L

        /**
         * media3 的起播宽容期（ms）。
         *
         * ExoPlayer 要建播放器、建解码器、排渲染器，再等一个 IDR —— 比本地 MediaCodec 慢一个
         * 数量级。闪退就是拿本地那套「1.5 秒没帧就自救」的节奏套在它身上：3 秒就换
         * Surface，而换 Surface 的代码那时正好找错了父容器。现在 6.5 秒内不动它。
         */
        private const val M3_GRACE_MS = 6500L

        /** 投屏页按钮的底色（M3 filled tonal = surface-container + 12% primary 状态层）。 */
        private val CONTAINER_TONAL = 0xE61C1C1C.toInt()

        /**
         * 投屏页按钮的字色。
         *
         * 固定值，不跟主题走：这排按钮浮在视频画面上，底色是写死的深色，
         * 字就必须是浅色。用 `Ui.TEXT` 会跟着亮色主题变成深字，压在深底上等于隐形。
         */
        private val ON_VIDEO_TEXT = 0xFFF2F2F2.toInt()

        private val CHANNEL_COUNT = CarlifeChannel.entries.size
    }
}
