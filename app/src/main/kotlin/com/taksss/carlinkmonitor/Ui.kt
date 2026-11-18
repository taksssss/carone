package com.taksss.carlinkmonitor

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 样式层 —— **ColorOS 17 的 Coui 设计规范**，亮 / 暗双方案，纯代码实现。
 *
 * 这个 APK **没有 `res/` 目录**（aapt2 只 link 一个 manifest，见 build.sh），拿不到
 * Material Components 那套主题与布局文件，所以色板、字号、形状、状态层全部手写。
 *
 * 与 Material 3 的三条硬差别：
 * ```
 * 颜色  中性灰底 + 纯白卡片（暗色是纯黑 + #1A1A1A），一支固定蓝 #0066FF；
 *       不跟随系统动态取色（Coui 是品牌色，不是 Material You）。
 * 形状  卡片 28dp（coui_round_corner_xxxl）、按钮全圆角、底栏是悬浮胶囊。
 * 字体  分组标题 12sp / medium / DIM 灰，不是标题级的大字。
 * ```
 *
 * 几条贯穿全站的约定：
 * ```
 * 状态层  按压只叠一层中性色（亮 12% 黑 / 暗 12% 白），不描边、不改背景。
 * 间距    页面左右 18dp、行高 56dp、分组之间 22dp、卡片圆角 28dp。
 * 层级    靠容器色差表达，不画边框。暗色的投影落在纯黑上等于没有，
 *         所以底栏另加 1dp 描边把轮廓拉出来。
 * ```
 *
 * ### 为什么颜色字段不是 `const`
 * 亮暗两套主题下同一个 role 有两个值。为了让直呼 `Ui.TEXT` 这种写法继续能用，
 * 颜色留成 `@JvmField var`，由 [applyTheme] 在每次构建界面前整组重写 —— 把主题切换
 * 收敛成一个函数，而不是散在二十几个 `getColor()` 调用里。
 */
internal object Ui {

    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    // ------------------------------------------------------------ Coui 形状 token

    /** coui_round_corner_s。 */
    const val SHAPE_SMALL = 8f

    /** coui_round_corner_m。 */
    const val SHAPE_MEDIUM = 12f

    /** coui_round_corner_l。 */
    const val SHAPE_LARGE = 16f

    /** coui_round_corner_xxxl（对话框、底部弹层）。 */
    const val SHAPE_XL = 28f

    /**
     * 卡片圆角 = 28dp。
     *
     * 从 APK 里的 `coui_round_corner_xxxl = 28dp` 取得，截图拟合也正好 27.8dp
     * （1272px 宽的机子上量到 r≈83.5px，除密度 3.0）。0.1.1 之前是 M3 的 20。
     */
    const val CARD_RADIUS = 28f

    /** 列表行高（Coui 的一行标准高，48dp 只是可点下限）。 */
    const val ROW_HEIGHT = 56

    /** 页面左右边距：截图量到 56px / 密度 3.0 ≈ 18.7dp。 */
    const val PAGE_MARGIN = 18

    /**
     * 悬浮底栏（数值是截图像素反推的，密度 3.0）。
     *
     * ```
     * 高    170px / 3 = 56.7dp  → **56**
     * 宽    873px / 3 = 291dp   → 占屏 873/1272 = **68.6%**
     * 圆角  **全胶囊** = 高的一半（跟着高度自动变，不再是写死的 28）
     * 图标  60px / 3 = 20dp 上下 → 取 24（与系统图标的 24dp 网格对齐）
     * 标签  44px / 3 ≈ 14.7dp 字高 → 11sp
     * ```
     *
     * 0.2.0 曾按用户「有点太高了」把高度压到 48，下一轮就还原成 56 了 —— 用户说的
     * 「太高」指的是**底栏离屏幕底部太远**（[NAV_BOTTOM] 12 + 手势区 inset 叠起来
     * 有 40dp 上下），不是胶囊本身胖。高度只跟「装得下 24dp 图标 + 11sp 标签」有关。
     *
     * **宽度是屏宽的比例，不是固定 dp**。0.1.3 用「三个 88dp 的 item 撑出 288dp」，
     * 在 424dp 宽的机器上正好等于 291dp，看着没问题；换到 393dp / 360dp 的机器上
     * 就占到了 73% / 80%，一眼比参考应用胖 —— 用户就是这么看出来的。比例才是
     * 「对齐」的本义：任何屏宽都保持 68.6%，左右留白同比例。
     */
    const val NAV_HEIGHT = 56

    /** 底栏宽 / 屏宽。目标应用实测 873px ÷ 1272px。 */
    const val NAV_WIDTH_RATIO = 0.686f

    /** 内容下限：三个 item 每个至少 68dp，再加栏内两侧 12dp。 */
    const val NAV_MIN_WIDTH = 228

    /** 离屏幕左右边缘的最小留白（窄屏兜底）。 */
    const val NAV_MIN_MARGIN = 24

    /**
     * 胶囊底边到「导航条上沿」的距离（dp）。
     *
     * 0.2.0 原来是 12，用户反馈「离底下太远」—— 原因不只是这个数：inset 取的是
     * `navigationBars` **和** `systemGestures` 的较大值，手势区 inset 是给「手势识别
     * 区域」用的（24~48dp），拿来做布局就等于凭空多垫一大截。现在只用
     * `navigationBars`（真实导航条高度，手势导航时通常只有几个 dp），再加这 6dp。
     */
    const val NAV_BOTTOM = 6

    /** 全胶囊：圆角 = 高的一半。 */
    const val NAV_RADIUS = NAV_HEIGHT / 2f

    /** 栏内部左右内边距：`FloatingNavigationBarDefaults.HorizontalPadding`。 */
    const val NAV_PAD_H = 12

    /**
     * 投影需要的留白（dp）。
     *
     * **这一条是 0.1.1 丢阴影的直接原因**：胶囊原来顶在外层容器的上边界，elevation 的
     * 投影是往四周扩散后再由父容器裁的，上边缘那一圈全被裁掉，只剩下方看得见。
     * 外层上内边距必须 ≥ 投影高度，投影才画得出来。
     */
    const val NAV_SHADOW_ROOM = 14

    /** 投影高度（dp）。COUI 的 FloatingToolbar 默认 4，悬浮导航栏那样的小面板 4~8 都合理。 */
    const val NAV_LIFT = 8

    /**
     * 底栏磨砂的模糊半径（dp）。
     *
     * COUI `coui-blur` 的默认值就是 20 —— 再小像「没擦干净的玻璃」，再大背后什么都
     * 认不出来。模糊在 GPU 上算，代价跟半径关系不大、跟**面积**关系大，所以背板
     * 只比胶囊大一圈，不是整屏。
     */
    const val FROST_BLUR_DP = 20f

    /**
     * 磨砂的**颜色浓度**（1 = 原样）。
     *
     * 页面底色本来就是很淡的一层灰，糊完再盖一层半透白，如果不提饱和，结果就是一片灰白
     * —— 和一块实色板看不出区别（用户的原话：「设置和关于页不生效」）。提一档之后，
     * 背后的卡片、文字、图标糊成带颜色的色块，玻璃感才出得来。
     */
    const val FROST_SATURATION = 1.6f

    // ------------------------------------------------------------ 颜色（M3 color roles）

    /** 当前是不是暗色（决定状态层用白还是黑）。 */
    var dark = true
        private set

    @JvmField
    var SURFACE = 0xFF000000.toInt()

    /** 页面底（首页 / 设置页铺的就是它，和 SURFACE 同色）。 */
    @JvmField
    var SURFACE_DIM = 0xFF000000.toInt()

    @JvmField
    var CONTAINER_LOWEST = 0xFF000000.toInt()

    @JvmField
    var CONTAINER_LOW = 0xFF141414.toInt()

    /** 弹出层 / 底栏胶囊（Coui 的「浮起来的一层」，比卡片高一档）。 */
    @JvmField
    var CONTAINER = 0xFF1C1C1C.toInt()

    /** 卡片底色：Coui 的分组卡（亮 = 纯白，暗 = #1A1A1A）。 */
    @JvmField
    var CONTAINER_HIGH = 0xFF1A1A1A.toInt()

    /** 按下态 / 未点亮的轨道（首页七段通道进度条的暗段）。 */
    @JvmField
    var CONTAINER_HIGHEST = 0xFF2E2E2E.toInt()

    /**
     * Coui 的强调色：**一支固定的蓝 #0066FF**，亮暗两套同值。
     *
     * 从「快捷指令」里量到图标蓝是 #0065FF / #0166FF，APK 里对应 `couiBlueTintControlNormal
     * #ff006aff` 那一族。Coui 是品牌色系统，不像 Material You 那样跟着壁纸变 ——
     * 所以 0.1.1 起**不再调用动态取色**（见 [applyDynamicColor]）。
     */
    private const val PRIMARY_LIGHT = 0xFF0066FF.toInt()
    private const val PRIMARY_DARK = 0xFF0066FF.toInt()

    /**
     * 开关轨道专用的蓝。
     *
     * 截图里开关是 #0080FF，比图标那支蓝亮一档 —— 这是实测值，不是调色手滑。
     */
    @JvmField
    var SWITCH_ON = 0xFF0080FF.toInt()

    /** 开关「关」时的轨道（截图实测亮色 #C7C7C7 附近、暗色一档灰）。 */
    @JvmField
    var TRACK_OFF = 0xFF3A3A3A.toInt()

    /**
     * 悬浮底栏的描边色（只在暗色下用）。
     *
     * elevation 的投影是**黑色**的：暗色主题页面底是纯黑 #000000，黑投影落在黑底上等于
     * 没有，胶囊就「飘」不起来。COUI 的悬浮组件正好留了 `showDivider` 这个口子
     * （`FloatingNavigationBar` 默认 false，但系统在暗色下会补一圈极淡的边），
     * 这里用一个比胶囊自己亮一档的细边把轮廓拉出来。
     */
    @JvmField
    var NAV_EDGE = 0xFF2E2E2E.toInt()

    /** 强调色（主按钮底、链接文字、选中态）。 */
    @JvmField
    var PRIMARY = PRIMARY_DARK

    @JvmField
    var ON_PRIMARY = 0xFFFFFFFF.toInt()

    /** 强调色的淡底（tonal 按钮 / 图标底板）。 */
    @JvmField
    var PRIMARY_CONTAINER = 0xFF10233F.toInt()

    @JvmField
    var ON_PRIMARY_CONTAINER = 0xFF6FA8FF.toInt()

    @JvmField
    var ON_SURFACE = 0xFFFFFFFF.toInt()

    /** 次要文字：白 54%。 */
    @JvmField
    var ON_SURFACE_VARIANT = 0xFF8C8C8C.toInt()

    @JvmField
    var OUTLINE = 0xFF4A4A4A.toInt()

    /** 分隔线：白 9%（Coui 的分隔线极淡，只用来断行，不参与层级）。 */
    @JvmField
    var OUTLINE_VARIANT = 0xFF2A2A2A.toInt()

    @JvmField
    var ERROR = 0xFFFF6A5C.toInt()

    @JvmField
    var ERROR_CONTAINER = 0xFF3A1512.toInt()

    @JvmField
    var ON_ERROR_CONTAINER = 0xFFFFD9D4.toInt()

    /** Coui 没有 success/warning 两个 role，这里按「自定义 role」补两支。 */
    @JvmField
    var SUCCESS = 0xFF22C834.toInt()

    @JvmField
    var SUCCESS_CONTAINER = 0xFF10301A.toInt()

    @JvmField
    var WARNING = 0xFFFFA22E.toInt()

    @JvmField
    var WARNING_CONTAINER = 0xFF33240D.toInt()

    // 旧名字保留：其它文件按这套语义引用，改色板时只改上面一处
    @JvmField
    var BG = SURFACE

    @JvmField
    var BG_TOP = SURFACE_DIM

    @JvmField
    var CARD = CONTAINER_HIGH

    @JvmField
    var CARD_PRESS = CONTAINER_HIGHEST

    @JvmField
    var LINE = OUTLINE_VARIANT

    @JvmField
    var TEXT = ON_SURFACE

    @JvmField
    var DIM = ON_SURFACE_VARIANT

    @JvmField
    var FAINT = OUTLINE

    @JvmField
    var ACCENT = PRIMARY

    @JvmField
    var ACCENT_PRESS = 0xFF88A9FF.toInt()

    @JvmField
    var OK = SUCCESS

    @JvmField
    var WARN = WARNING

    @JvmField
    var ERR = ERROR

    @JvmField
    var IDLE = OUTLINE

    /** Coui 的 medium 字重（500）：列表行标题、按钮。 */
    private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val REGULAR: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    /** Coui 的加粗（700）：页面标题、状态大字、卡片标题 —— 参考应用的标题就是这一档。 */
    private val BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD)

    /** 状态层：on-surface 在 8%（hover）/ 12%（press）的不透明度。 */
    @JvmField
    var STATE_8 = 0x14FFFFFF

    @JvmField
    var STATE_12 = 0x1FFFFFFF

    @JvmField
    var STATE_PRIMARY_12 = 0x1F0066FF

    /**
     * 按当前系统主题把整套色板重写一遍。
     *
     * 必须在**每次构建界面之前**调用（`DbgActivity.boot` 与 `onConfigurationChanged`）。
     *
     * 两套配色是 Coui 的亮 / 暗两个版本，不是同一色板调透明度：暗色的卡片是 #1A1A1A
     * 压在纯黑上，亮色是纯白压在 #F1F2F4 上 —— Coui 的暗色是**真黑**，不是深灰。
     */
    @JvmStatic
    fun applyTheme(c: Context?, mode: Int) {
        val sysDark = c != null &&
            (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (mode) {
            Prefs.THEME_LIGHT -> false
            Prefs.THEME_DARK -> true
            else -> sysDark
        }
        dark = isDark
        if (isDark) {
            // 暗色：纯黑底 + #1A1A1A 卡片
            SURFACE = 0xFF000000.toInt()
            SURFACE_DIM = 0xFF000000.toInt()
            CONTAINER_LOWEST = 0xFF000000.toInt()
            CONTAINER_LOW = 0xFF141414.toInt()
            CONTAINER = 0xFF1C1C1C.toInt()
            CONTAINER_HIGH = 0xFF1A1A1A.toInt()
            CONTAINER_HIGHEST = 0xFF2E2E2E.toInt()
            PRIMARY = PRIMARY_DARK
            ON_PRIMARY = 0xFFFFFFFF.toInt()
            PRIMARY_CONTAINER = 0xFF10233F.toInt()
            ON_PRIMARY_CONTAINER = 0xFF6FA8FF.toInt()
            ON_SURFACE = 0xFFFFFFFF.toInt()
            ON_SURFACE_VARIANT = 0xFF8C8C8C.toInt()
            OUTLINE = 0xFF4A4A4A.toInt()
            OUTLINE_VARIANT = 0xFF2A2A2A.toInt()
            ERROR = 0xFFFF6A5C.toInt()
            ERROR_CONTAINER = 0xFF3A1512.toInt()
            ON_ERROR_CONTAINER = 0xFFFFD9D4.toInt()
            SUCCESS = 0xFF22C834.toInt()
            SUCCESS_CONTAINER = 0xFF10301A.toInt()
            WARNING = 0xFFFFA22E.toInt()
            WARNING_CONTAINER = 0xFF33240D.toInt()
            ACCENT_PRESS = 0xFF3384FF.toInt()
            SECONDARY = 0xFF8C8C8C.toInt()
            SECONDARY_CONTAINER = 0xFF262626.toInt()
            ON_SECONDARY_CONTAINER = 0xFFFFFFFF.toInt()
            STATE_8 = 0x14FFFFFF
            STATE_12 = 0x1FFFFFFF
            STATE_PRIMARY_12 = 0x1F0066FF
            TRACK_OFF = 0xFF3A3A3A.toInt()
            NAV_EDGE = 0xFF2E2E2E.toInt()
        } else {
            // 亮色：#F1F2F4 底 + 纯白卡片（截图实测 #F0F1F3 / #FFFFFF）
            SURFACE = 0xFFF1F2F4.toInt()
            SURFACE_DIM = 0xFFF1F2F4.toInt()
            CONTAINER_LOWEST = 0xFFFFFFFF.toInt()
            CONTAINER_LOW = 0xFFFFFFFF.toInt()
            CONTAINER = 0xFFFFFFFF.toInt()
            CONTAINER_HIGH = 0xFFFFFFFF.toInt()
            CONTAINER_HIGHEST = 0xFFE6E7EA.toInt()
            PRIMARY = PRIMARY_LIGHT
            ON_PRIMARY = 0xFFFFFFFF.toInt()
            PRIMARY_CONTAINER = 0xFFE8F0FF.toInt()
            ON_PRIMARY_CONTAINER = 0xFF0052CC.toInt()
            ON_SURFACE = 0xFF0B0B0C.toInt()
            ON_SURFACE_VARIANT = 0xFF797A7D.toInt()
            OUTLINE = 0xFFB9BBBE.toInt()
            OUTLINE_VARIANT = 0xFFE7E8EA.toInt()
            ERROR = 0xFFD9332A.toInt()
            ERROR_CONTAINER = 0xFFFFE9E6.toInt()
            ON_ERROR_CONTAINER = 0xFFB3261C.toInt()
            SUCCESS = 0xFF00A015.toInt()
            SUCCESS_CONTAINER = 0xFFE4F7E6.toInt()
            WARNING = 0xFFD97A00.toInt()
            WARNING_CONTAINER = 0xFFFFF1DF.toInt()
            ACCENT_PRESS = 0xFF004FCC.toInt()
            SECONDARY = 0xFF797A7D.toInt()
            SECONDARY_CONTAINER = 0xFFF2F3F5.toInt()
            ON_SECONDARY_CONTAINER = 0xFF0B0B0C.toInt()
            STATE_8 = 0x14000000
            STATE_12 = 0x1F000000
            STATE_PRIMARY_12 = 0x1F0066FF
            TRACK_OFF = 0xFFD9DADC.toInt()
            NAV_EDGE = 0xFFE7E8EA.toInt()
        }
        BG = SURFACE
        BG_TOP = SURFACE_DIM
        CARD = CONTAINER_HIGH
        CARD_PRESS = CONTAINER_HIGHEST
        LINE = OUTLINE_VARIANT
        TEXT = ON_SURFACE
        DIM = ON_SURFACE_VARIANT
        FAINT = OUTLINE
        ACCENT = PRIMARY
        OK = SUCCESS
        WARN = WARNING
        ERR = ERROR
        IDLE = OUTLINE
    }

    /**
     * edge-to-edge 的内边距处理。
     *
     * Android 15 起系统**强制** edge-to-edge：应用窗口不再被自动内缩，
     * `setStatusBarColor()` 也变成空操作。于是「页面顶到状态栏底下」只能由
     * 内容自己让开 —— 这里的做法是把 systemBars + 刘海那几条 inset 加到内边距上。
     *
     * 投屏页是例外：那时候系统栏是隐藏的，inset 本来就是 0，所以同一个方法
     * 在投屏页上等于什么都不做，画面仍然铺满整屏。
     */
    @JvmStatic
    fun padForSystemBars(v: View?) {
        if (v == null) {
            return
        }
        val l0 = v.paddingLeft
        val t0 = v.paddingTop
        val r0 = v.paddingRight
        val b0 = v.paddingBottom
        v.setOnApplyWindowInsetsListener { view, insets ->
            val ins: Insets = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            view.setPadding(l0 + ins.left, t0 + ins.top, r0 + ins.right, b0 + ins.bottom)
            insets
        }
    }

    /**
     * 动态取色 —— **0.1.1 起停用**。
     *
     * Coui 是品牌色系统：ColorOS 自己的界面无论壁纸什么颜色都是那支蓝，
     * 跟着系统取色会让「车联小屏」和它参照的那套规范对不上。方法留着是为了
     * 不改 `DbgActivity` 的调用点，也留个开关给以后。
     */
    @JvmStatic
    fun applyDynamicColor(c: Context?) {
        // 停用原因见方法注释：Coui 用固定的品牌蓝，不跟随壁纸取色。
        // 保留空实现是为了不动 DbgActivity 里的调用点。
    }

    @JvmStatic
    fun dp(c: Context, v: Float): Int = (c.resources.displayMetrics.density * v).roundToInt()

    // ------------------------------------------------------ 关于「系统特效」
    //
    // ColorOS 17 的凝光 / 流体动效 / 柔性反馈 / 玻璃底栏走的是系统私有渲染通道
    // （`com/oplus/view/OplusViewBackgroundRenderEffect` 一类，位于 oplus-framework.jar，
    // 属于 boot classpath 的 hidden API），第三方应用拿不到；AOSP 侧的
    // `BackgroundBlurDrawable` 同样是 @hide，`FLAG_BLUR_BEHIND` 只糊整个窗口背后。
    //
    // 所以这里不做「等效实现」：按压只有 RippleDrawable 的一层状态色，底栏是实色
    // 胶囊 + 投影，进页面不做入场动画。朴素，但每一下按压的颜色都是对的。
    // ------------------------------------------------------------ 背景

    /** 页面底：M3 是纯色，不叠渐变。层级交给卡片。 */
    @JvmStatic
    fun pageBg(c: Context): Drawable = bg(SURFACE, 0f, c)

    @JvmStatic
    fun bg(color: Int, radiusDp: Float, c: Context): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(c, radiusDp).toFloat()
        }

    /** 只圆上面两个角（底部弹层用）。 */
    @JvmStatic
    fun bgTopRounded(color: Int, radiusDp: Float, c: Context): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            val r = dp(c, radiusDp).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

    @JvmStatic
    fun stroke(fill: Int, radiusDp: Float, strokeColor: Int, strokeDp: Float, c: Context): GradientDrawable =
        bg(fill, radiusDp, c).apply {
            setStroke(max(1, dp(c, strokeDp)), strokeColor)
        }

    @JvmStatic
    fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /**
     * 可点区域：M3 的「状态层」—— 背景色不变，按下时叠一层半透明色。
     *
     * @param shape 底色（完全透明就传 0 或者用 [ripple]）
     */
    @JvmStatic
    fun pressable(normal: Int, pressed: Int, radiusDp: Float, c: Context): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), bg(pressed, radiusDp, c))
            addState(intArrayOf(), bg(normal, radiusDp, c))
        }

    /**
     * M3 状态层（ripple）：内容底 + 一层按压水波纹。
     *
     * 规范里按压是「叠 12% 的 on-surface」，不是把底色整个换掉 —— 换底色的写法
     * 在深色主题下会闪一下，看着很廉价。
     */
    @JvmStatic
    fun ripple(content: Int, radiusDp: Float, c: Context): Drawable =
        ripple(content, radiusDp, STATE_12, c)

    @JvmStatic
    fun ripple(content: Int, radiusDp: Float, rippleColor: Int, c: Context): Drawable {
        val base = bg(content, radiusDp, c)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, null)
    }

    /**
     * 圆角为「高度的一半」的胶囊底（M3 的按钮形状）。
     */
    @JvmStatic
    fun pillBg(color: Int, heightPx: Int, rippleColor: Int, c: Context): Drawable {
        val base = bg(color, 0f, c)
        base.cornerRadius = heightPx / 2f
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, null)
    }

    // ------------------------------------------------------------ 文字

    @JvmStatic
    fun label(c: Context, text: String?, sp: Float, color: Int, medium: Boolean): TextView =
        TextView(c).apply {
            setText(text)
            setTextSize(sp)
            setTextColor(color)
            typeface = if (medium) MEDIUM else REGULAR
            includeFontPadding = false
        }

    /** 把一段文字提到 Coui 的加粗档（页面/卡片的大标题用它）。 */
    @JvmStatic
    fun bold(t: TextView?): TextView? {
        t?.typeface = BOLD
        return t
    }

    /**
     * 页面头：标题 + 一行副标题。
     *
     * Coui 的页面标题是重的一档（700），副标题比 M3 小一号（12sp）—— 参考应用里
     * 「编辑自动指令」那种标题就是加粗、与正文拉开距离。
     */
    @JvmStatic
    fun pageHeader(c: Context, title: String, sub: String?): LinearLayout {
        val box = LinearLayout(c)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER_VERTICAL
        box.minimumHeight = dp(c, 76f)
        val t = label(c, title, SP_HEADLINE_SMALL, TEXT, false)
        t.typeface = BOLD
        box.addView(t)
        if (!sub.isNullOrEmpty()) {
            val s = label(c, sub, SP_LABEL_MEDIUM, DIM, false)
            val lp = LinearLayout.LayoutParams(WRAP, WRAP)
            lp.topMargin = dp(c, 3f)
            box.addView(s, lp)
        }
        return box
    }

    /**
     * 分组标题。
     *
     * Coui 的分组标题是**实色的 15sp 中粗**（参考应用里「如果」「就」那一档），
     * 不是 M3 那种 12sp 带字距的灰 label —— 这是换风格后观感差别最大的一条。
     */
    /**
     * COUI 的分类标题（`SmallTitle`）。
     *
     * ```
     * 字号   12sp
     * 字重   medium
     * 颜色   onBackgroundVariant（= 我们的 DIM）
     * 缩进   水平 32dp（比卡片多缩一档，截图实测文字起点 115px / 3 ≈ 38dp）
     * 高度   最小 16dp
     * ```
     *
     * 0.1.1 把它改成了「15sp 实色中粗」是**改错了**：那是参考应用编辑页里条件块的
     * 标题，不是分类标题。设置类页面的分类标题在 COUI 里就是这支灰色小字，用户的
     * 原话是「连接、屏幕、投屏之类的字体颜色不对」。
     */
    @JvmStatic
    fun section(parent: LinearLayout, c: Context, text: String) {
        val t = label(c, text, SP_SECTION, DIM, true)
        t.minHeight = dp(c, 16f)
        // 0.1.5：上 16 / 下 6。原来 20/8 —— 加上卡自己的 6+6 内边距，
        // 两块内容之间空出 40dp，竖向节奏被拉得很松。参考应用实测卡到卡 56dp。
        val lp = LinearLayout.LayoutParams(WRAP, WRAP)
        lp.leftMargin = dp(c, 20f)
        lp.topMargin = dp(c, 16f)
        lp.bottomMargin = dp(c, 6f)
        parent.addView(t, lp)
    }

    // ------------------------------------------------------------ 卡片与行

    /**
     * 分组容器：Coui 的分组卡（纯白 / #1A1A1A / 圆角 28）。
     *
     * **上下不留内边距**（0.1.5）。参考应用的卡是「行直接顶到卡的上下边缘」，
     * 圆角靠 `clipToOutline` 把第一行 / 最后一行的状态色裁进圆角里 —— 0.1.1~0.1.4
     * 靠的是上下各 6dp 内边距躲开圆角，代价是每张卡白长 12dp；一张两行的卡
     * 再加上 48dp 的开关行，整页看起来就「选项特别高」。
     */
    @JvmStatic
    fun card(c: Context): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = bg(CONTAINER_HIGH, CARD_RADIUS, c)
        // 行的按压色是方的，必须按卡的圆角裁一刀，否则第一行按下时四角会探出来
        clipToOutline = true
    }

    @JvmStatic
    fun gap(card: LinearLayout, c: Context) {
        card.addView(View(c), LinearLayout.LayoutParams(MATCH, dp(c, 8f)))
    }

    /**
     * 行之间的分隔线：内缩到文字起始位置（= 行的左右内边距），颜色极淡
     * （亮 #E7E8EA / 暗 #2A2A2A）—— Coui 的分隔线只负责断行，不参与层级。
     */
    @JvmStatic
    fun divider(card: LinearLayout, c: Context) {
        val v = View(c)
        v.setBackgroundColor(OUTLINE_VARIANT)
        val lp = LinearLayout.LayoutParams(MATCH, max(1, dp(c, 0.7f)))
        lp.leftMargin = dp(c, PAGE_MARGIN.toFloat())
        card.addView(v, lp)
    }

    /** 一行的可更新引用（改文案时不用再 find 一遍）。 */
    class Row {
        @JvmField
        var view: View? = null

        @JvmField
        var title: TextView? = null

        @JvmField
        var sub: TextView? = null

        @JvmField
        var value: TextView? = null

        @JvmField
        var toggle: M3Switch? = null
    }

    /**
     * 列表行：左标题(+副标题)，右值 + 箭头。整行可点，最小高度 56dp（M3 的一行标准高）。
     *
     * @param icon 行首图标（[M3Icon]，24dp）。关于页「关注」分组起才有行带图标 ——
     *   版本 / 设备那几行是纯文字，加了图标反而碎。传 null 时与旧版完全一致。
     *
     * 参数顺序上 **icon 必须在 click 之前**：click 几乎总是以尾部 lambda 传入，
     * 而尾部 lambda 绑的是最后一个参数 —— click 不压阵的话，`row(...) { ... }`
     * 会把 lambda 塞给 icon（六个调用点会一起编译失败）。
     */
    @JvmStatic
    fun row(
        c: Context, title: String, sub: String?, value: String?, chevron: Boolean,
        picker: Boolean = false,
        icon: View? = null, click: View.OnClickListener? = null
    ): Row {
        val r = Row()
        val row = LinearLayout(c)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val px = dp(c, PAGE_MARGIN.toFloat())
        val py = dp(c, 12f)
        row.setPadding(px, py, px, py)
        row.minimumHeight = dp(c, ROW_HEIGHT.toFloat())
        if (click != null) {
            // 长按什么都不做 —— Material 列表行的默认语义。真绑成跳转，长按就变成
            // 一个没有提示的第二入口；放开长按涟漪又会一路亮到松手、松手后什么都不
            // 发生，手感是断的。
            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener(click)
            // 按压只有一层中性状态色（12% on-surface），没有自绘光斑：亮色卡片上
            // 一层随手指走的蓝色径向渐变既不像系统组件，也盖住了内容。
            row.background = ripple(0, 0f, c)
        }

        if (icon != null) {
            val ilp = LinearLayout.LayoutParams(dp(c, 24f), dp(c, 24f))
            ilp.rightMargin = dp(c, 14f)
            row.addView(icon, ilp)
        }

        val left = LinearLayout(c)
        left.orientation = LinearLayout.VERTICAL
        // Coui 的行标题是中粗的（参考应用里「连接蓝牙」「执行完成通知」都是这一档）
        r.title = label(c, title, 16f, TEXT, true)
        left.addView(r.title)
        if (!sub.isNullOrEmpty()) {
            // 造好、摆好再挂到 Row 上：`r.sub` 是 `TextView?`，先赋值再 `r.sub!!`
            // 等于让类型系统为「刚赋过值」这件事开一次口子。
            val subView = label(c, sub, SP_BODY_MEDIUM - 1f, DIM, false)
            subView.setLineSpacing(dp(c, 2f).toFloat(), 1f)
            r.sub = subView
            val slp = LinearLayout.LayoutParams(WRAP, WRAP)
            slp.topMargin = dp(c, 2f)
            left.addView(subView, slp)
        }
        row.addView(left, LinearLayout.LayoutParams(0, WRAP, 1f))

        if (value != null) {
            // 行值用正文色（不再加粗）：Coui 里「值」比标题轻一档
            val valueView = label(c, value, 14f, DIM, false)
            valueView.gravity = Gravity.END
            r.value = valueView
            row.addView(valueView, LinearLayout.LayoutParams(WRAP, WRAP))
        } else {
            r.value = label(c, "", 14f, DIM, false)
        }
        if (chevron) {
            if (picker) {
                // 选择型（连接模式、主题、解码方式、分辨率……）：**上下双箭头**。
                //
                // 照 ColorOS 那套（「安全性   WPA2-Personal  ⌃⌄」）：这类行的动作是
                // 「原地弹出候选、上下挑一个」，不是「跳到下一页」。画 `›` 会让人以为
                // 点进去还有一层，而实际上选项就在弹层里 —— 一个符号两种含义，
                // 用户只能靠点一下才知道。
                val a = M3Icon(c, M3Icon.UNFOLD, false, DIM)
                val lp = LinearLayout.LayoutParams(dp(c, 20f), dp(c, 20f))
                lp.leftMargin = dp(c, 8f)
                row.addView(a, lp)
            } else {
                // 进入型（运行日志、外链、输入框）：右箭头，表示「后面还有一页」。
                //
                // **用图标不用字符 `›`**：字符版本和旁边的值字号不同，而且 `›` 在
                // 字体里的位置不在行高正中 —— 一行数字配一个偏上的箭头，看着就是没对齐。
                // 图标在 24 网格里画，纵向几何中心 = 视觉中心。
                val a = M3Icon(c, M3Icon.CHEVRON, false, OUTLINE)
                val lp = LinearLayout.LayoutParams(dp(c, 20f), dp(c, 20f))
                lp.leftMargin = dp(c, 6f)
                row.addView(a, lp)
            }
        }

        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.leftMargin = dp(c, 4f)
        lp.rightMargin = dp(c, 4f)
        row.layoutParams = lp
        r.view = row
        return r
    }

    /** 开关行：点整行也能切（比只点那个小开关好按）。 */
    @JvmStatic
    fun switchRow(
        c: Context, title: String, sub: String?, checked: Boolean,
        l: M3Switch.OnChecked?
    ): Row {
        val r = Row()
        val row = LinearLayout(c)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val px = dp(c, PAGE_MARGIN.toFloat())
        val py = dp(c, 12f)
        row.setPadding(px, py, px, py)
        row.minimumHeight = dp(c, ROW_HEIGHT.toFloat())
        // 行在卡片里，高亮交给卡片自己裁圆角：这里给 0 圆角，免得行内出现一段方角亮块
        row.background = ripple(0, 0f, c)

        val left = LinearLayout(c)
        left.orientation = LinearLayout.VERTICAL
        r.title = label(c, title, 16f, TEXT, true)
        left.addView(r.title)
        if (!sub.isNullOrEmpty()) {
            // 造好、摆好再挂到 Row 上：`r.sub` 是 `TextView?`，先赋值再 `r.sub!!`
            // 等于让类型系统为「刚赋过值」这件事开一次口子。
            val subView = label(c, sub, SP_BODY_MEDIUM - 1f, DIM, false)
            subView.setLineSpacing(dp(c, 2f).toFloat(), 1f)
            r.sub = subView
            val slp = LinearLayout.LayoutParams(WRAP, WRAP)
            slp.topMargin = dp(c, 2f)
            left.addView(subView, slp)
        }
        row.addView(left, LinearLayout.LayoutParams(0, WRAP, 1f))

        // M3 开关是自己画的：系统 Switch 是 M2 造型（细轨道、白色拇指），
        // 跟这套 M3 的其它控件放在一起会像两个年代的产物。
        val sw = M3Switch(c)
        sw.setChecked(checked, false)
        if (l != null) {
            sw.setOnCheckedChange(l)
        }
        val slp = LinearLayout.LayoutParams(WRAP, WRAP)
        slp.leftMargin = dp(c, 12f)
        row.addView(sw, slp)
        r.toggle = sw

        row.setOnClickListener { sw.performClick() }

        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.leftMargin = dp(c, 4f)
        lp.rightMargin = dp(c, 4f)
        row.layoutParams = lp
        r.view = row
        return r
    }

    // ------------------------------------------------------------ 按钮

    /** Coui 主按钮：高 54dp、全圆角、accent 底 + 白字（亮暗同色，Coui 的主按钮就是一支蓝）。 */
    @JvmStatic
    fun primaryButton(c: Context, text: String): TextView {
        val b = label(c, text, 17f, ON_PRIMARY, true)
        b.gravity = Gravity.CENTER
        b.background = pillBg(PRIMARY, dp(c, 54f), (0x26 shl 24) or 0xFFFFFF, c)
        b.isClickable = true
        b.isFocusable = true
        return b
    }

    /** Coui 次要按钮：强调色淡底 + 强调色字（参考应用里「取消」是白底黑字，这里用淡蓝避免与主按钮抢）。 */
    @JvmStatic
    fun tonalButton(c: Context, text: String): TextView {
        val b = label(c, text, SP_LABEL_LARGE, ON_PRIMARY_CONTAINER, true)
        b.gravity = Gravity.CENTER
        b.background = pillBg(PRIMARY_CONTAINER, dp(c, 48f), STATE_12, c)
        b.isClickable = true
        b.isFocusable = true
        return b
    }

    /** M3 outlined button：用于「不推荐但允许」的动作（比如强制重连）。 */
    @JvmStatic
    fun outlinedButton(c: Context, text: String): TextView {
        val b = label(c, text, SP_LABEL_LARGE, PRIMARY, true)
        b.gravity = Gravity.CENTER
        b.background = RippleDrawable(
            ColorStateList.valueOf(STATE_PRIMARY_12),
            stroke(0, SHAPE_XL, OUTLINE, 1f, c), null
        )
        b.isClickable = true
        b.isFocusable = true
        return b
    }

    /** M3 text button：没有底、只有状态层。 */
    @JvmStatic
    fun ghostButton(c: Context, text: String): TextView {
        val b = label(c, text, SP_LABEL_LARGE, PRIMARY, true)
        b.gravity = Gravity.CENTER
        b.background = ripple(0, CARD_RADIUS, STATE_PRIMARY_12, c)
        b.isClickable = true
        b.isFocusable = true
        return b
    }

    /** 小胶囊按钮（对话框、日志条头）。 */
    @JvmStatic
    fun pill(c: Context, text: String, primary: Boolean): TextView {
        val b = label(c, text, 15f, if (primary) ON_PRIMARY else PRIMARY, true)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(c, 20f), dp(c, 10f), dp(c, 20f), dp(c, 10f))
        // 按钮文字一律不折行：「保持适应」在窄屏里曾被折成两行「保持 / 适应」，
        // 看着像两个按钮叠在一起。放不下应该由布局去解决（见 [actions] 的换行策略），
        // 而不是让文字自己断开。
        b.isSingleLine = true
        b.maxLines = 1
        // R6.5：可点区域不小于 48dp。视觉高度可以靠内边距控制在 40dp 上下，
        // 但**可点范围**必须是 48 —— 圆角半径跟着 48 走，视觉上仍是标准胶囊。
        val h = dp(c, 48f)
        b.minimumHeight = h
        b.background = pillBg(
            if (primary) PRIMARY else 0, h,
            if (primary) (0x33 shl 24) or (ON_PRIMARY and 0x00FFFFFF) else STATE_12, c
        )
        b.isClickable = true
        b.isFocusable = true
        return b
    }

    /** 文字按钮（「设置」「返回」这种入口）：M3 text button，状态层是胶囊。 */
    @JvmStatic
    fun textButton(c: Context, text: String, color: Int, l: View.OnClickListener?): TextView {
        val b = label(c, text, 14f, color, true)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(c, 14f), dp(c, 8f), dp(c, 14f), dp(c, 8f))
        // 同上：文字按钮的视觉高度约 32dp，可点区补到 48
        b.minimumHeight = dp(c, 48f)
        b.background = ripple(0, CARD_RADIUS, STATE_12, c)
        b.isClickable = true
        b.isFocusable = true
        b.setOnClickListener(l)
        return b
    }

    /**
     * M3 的状态点：8dp 圆点 + 一圈同色 24% 的光晕。
     *
     * 首页「连接状态」用它 —— 比一行纯文字更容易一眼扫到，也比整块彩色卡片安静。
     */
    @JvmStatic
    fun statusDot(c: Context, color: Int): View = View(c).apply {
        background = circle(color)
        layoutParams = LinearLayout.LayoutParams(dp(c, 8f), dp(c, 8f))
    }

    /**
     * 状态胶囊：M3 的 assist chip 形状（高 32、全圆角、容器色 + 字）。
     *
     * @param tint 字色 + 底色的来源（OK / WARN / ERR / IDLE）
     */
    @JvmStatic
    fun chip(c: Context, text: String, tint: Int): TextView {
        val bgColor = if (dark) {
            // 暗色下用 tint 的 18% 做底，字用 tint 本身 —— 比直接铺一坨饱和色安静
            (0x2E shl 24) or (tint and 0x00FFFFFF)
        } else {
            (0x1F shl 24) or (tint and 0x00FFFFFF)
        }
        val t = label(c, text, 12f, tint, true)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(c, 10f), dp(c, 5f), dp(c, 10f), dp(c, 5f))
        t.background = bg(bgColor, 8f, c)
        return t
    }

    // ------------------------------------------------------------ 字体级数（Coui type scale）

    /**
     * Coui 的几档：标题 20 / 分组 15 / 行标题 16 / 正文 14 / 副标题 12 / 底栏 11。
     *
     * APK 里的对应令牌：`coui_title_text_size = 20sp`、`coui_textview_text_size = 15sp`、
     * `coui_btn_text_size = 16sp`、`summary_text_size = 12sp`、
     * `color_navigation_item_default_text_size = 10sp`（底栏取 11sp 更耐看）。
     */
    const val SP_HEADLINE_SMALL = 24f

    /** 分组标题：`SmallTitle` 的 12sp（COLOR 用 DIM，见 [section]）。 */
    const val SP_SECTION = 12f

    /** 底栏标签。 */
    const val SP_NAV = 11f

    /** title-large：顶栏标题。 */
    const val SP_TITLE_LARGE = 22f

    /** title-medium：列表主标题、对话框标题。 */
    const val SP_TITLE_MEDIUM = 16f

    /** body-medium：正文、副标题。 */
    const val SP_BODY_MEDIUM = 14f

    /** label-medium：分组标题、底栏标签。 */
    const val SP_LABEL_MEDIUM = 12f

    /** label-large：按钮文字（M3 的按钮统一 14sp medium）。 */
    const val SP_LABEL_LARGE = 14f

    /** body-large：菜单项 / 正文强调（16sp regular）。 */
    const val SP_BODY_LARGE = 16f

    // ------------------------------------------------------------ 导航底栏

    /**
     * M3 的 secondary 一族 —— **只为导航栏的选中指示器而存在**。
     *
     * 规范 R2.4 是硬要求：「激活指示器用 secondaryContainer，不许覆盖」。
     * 之前整套色板里只有 primary 一支强调色，底栏指示器只能用 primary 的
     * 12% 状态层凑，那是**状态层**不是容器色，深浅和字色都对不上。
     */
    @JvmField
    var SECONDARY = 0xFFC4C3EB.toInt()

    @JvmField
    var SECONDARY_CONTAINER = 0xFF69698D.toInt()

    @JvmField
    var ON_SECONDARY_CONTAINER = 0xFFFFFFFF.toInt()

    /** 底栏的状态：每个 item 的图标、标签都留着引用，切页时只改这两样。 */
    class NavBar {
        @JvmField
        var view: FrameLayout? = null

        /** 胶囊本体（底栏的可见部分），宽度用来算 item 的等分。 */
        @JvmField
        var surface: FrameLayout? = null

        @JvmField
        var icons: Array<M3Icon?> = arrayOfNulls(0)

        @JvmField
        var labels: Array<TextView?> = arrayOfNulls(0)

        /**
         * Coui 的底栏**没有**选中药丸：选中只靠「图标变实心 + 标签变黑加粗」。
         *
         * 字段留着是为了不改 [navigationBar] 之外的历史调用与 `Pager` 的转发，
         * 它现在恒为 null。
         */
        @JvmField
        var indicator: View? = null

        @JvmField
        var kinds: IntArray = IntArray(0)

        /** 磨砂背板（没有传 backdrop 时为 null，胶囊是纯半透色）。 */
        @JvmField
        var frosted: Frosted? = null

        @JvmField
        var selected = -1

        /**
         * 切选中项：Coui 只变两样 —— **图标换实心**、**标签变黑并加粗**。
         *
         * 未选中两项都是次级灰（ON_SURFACE_VARIANT）。参考应用的底栏就是这个规则，
         * 没有药丸、没有指示器。
         */
        fun select(index: Int) {
            // 换页 = 背后换了内容：磨砂那一层要重抓（翻页是平移，不会触发滚动回调）
            frosted?.markDirty()
            if (index == selected || index < 0 || index >= icons.size) {
                return
            }
            selected = index
            for (i in icons.indices) {
                val on = i == index
                icons[i]?.set(kinds[i], on, if (on) ON_SURFACE else ON_SURFACE_VARIANT)
                labels[i]?.setTextColor(if (on) ON_SURFACE else ON_SURFACE_VARIANT)
                labels[i]?.typeface = if (on) BOLD else MEDIUM
            }
        }

        /**
         * 空实现，保留签名。
         *
         * 曾是「选中药丸」跟手平移的入口；Coui 的底栏没有药丸，翻页途中不需要
         * 任何指示器跟着走。`Pager` 仍然每帧回调，这里什么也不做。
         */
        fun scrollTo(pos: Float) {
        }
    }

    /**
     * Coui 的悬浮底栏（0.1.1 起，0.1.2 按 COUI 库的常量表校正）。
     *
     * ```
     * 形态   高 56dp、全胶囊（圆角 28）、占屏宽 68.6% 居中、离导航条 6dp
     * 本体   亮 = 实时磨砂（GPU 模糊）+ 8dp 投影；暗 = 同左 + 1dp 描边
     * 图标   24dp；选中 filled，未选中 outlined + 次级灰
     * 标签   11sp；选中加粗变实色，未选中常规灰
     * 栏内   左右各 12dp，三个 item 均分
     * 指示器 **没有** —— Coui 不用药丸，靠图标与字重区分
     * ```
     *
     * 结构是「外层留白 + 内层胶囊」：外层负责边距、导航条 inset 和**投影的落脚处**，
     * 胶囊才是看得见的那一块。外层上内边距不能是 0 —— 投影先画到视图外、再由父容器裁，
     * 胶囊顶到外层上边界时上边缘那圈投影会被整条裁掉（0.1.1 就是这样丢掉上半圈阴影的）。
     *
     * @param backdrop 磨砂要模糊的那块背景（包住三页翻页容器的 [BackdropBox]）。
     *   传 null 就退化成纯半透色。
     */
    @JvmStatic
    fun navigationBar(
        a: Activity, labels: Array<String>, kinds: IntArray, onPick: (Int) -> Unit,
        backdrop: BackdropBox? = null
    ): NavBar {
        val bar = NavBar()

        val hMargin = dp(a, NAV_MIN_MARGIN.toFloat())
        val vTop = dp(a, NAV_SHADOW_ROOM.toFloat())
        val vBottom = dp(a, NAV_BOTTOM.toFloat())

        val outer = FrameLayout(a).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(hMargin, vTop, hMargin, vBottom)
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP)
        }
        // 避开导航条：inset 加在外层的下内边距上，胶囊本身高度不变。
        //
        // **只取 navigationBars，不能并上 systemGestures**：手势区 inset 描述的是
        // 「系统要吃掉多大一块做手势识别」（24~48dp），本来就不该整块让出来做留白。
        // 0.2.0 用 max(两者) 的结果是胶囊离屏幕底边 40dp 上下，用户的原话是「太远」。
        var insetLogged = false
        outer.setOnApplyWindowInsetsListener { v, insets ->
            val ins = insets.getInsets(WindowInsets.Type.navigationBars())
            val gestures = insets.getInsets(WindowInsets.Type.systemGestures())
            // 留一个下限（4dp）：少数 ROM 在手势导航下把 navigationBars 报成 0，
            // 那样胶囊会贴着屏幕底边、被手势条压住一半。
            val extra = max(ins.bottom, dp(a, 4f))
            v.setPadding(hMargin, vTop, hMargin, vBottom + extra)
            if (!insetLogged) {
                insetLogged = true
                AppLog.i(
                    "NAV", "Nav bar insets: navigationBars=" + ins.bottom
                            + "px, systemGestures=" + gestures.bottom
                            + "px, bottom=" + (vBottom + extra) + "px"
                )
            }
            insets
        }

        // 宽度 = 屏宽 × 68.6%（目标应用的比例），夹在「三个 68dp 的 item」与
        // 「屏宽减去最小留白」之间。任何屏宽都按同一比例缩，不写死任何一个 dp 值 ——
        // 写死就会变成「在一台机器上刚好、换一台就胖一圈」。
        val screenW = a.resources.displayMetrics.widthPixels
        val pillW = max(
            dp(a, NAV_MIN_WIDTH.toFloat()),
            min((screenW * NAV_WIDTH_RATIO).roundToInt(), screenW - 2 * hMargin)
        )

        // 背景 = **实时磨砂**（[Frosted]，GPU 模糊）+ elevation 投影。
        //
        // 0.1.4 试过自绘玻璃又撤掉（滚动时糊成一片）；0.2.0 先做了一版「抓 1/6 小图 +
        // CPU 盒式模糊」，用户一眼看出「太假、不像实时的」，于是换成 COUI `coui-blur`
        // 的路子：把背后内容录成显示列表 → 挂 `RenderEffect` 模糊 → 裁成胶囊。
        // 胶囊自身的底色是**兜底**：模糊拿不到（软件画布）时它就是那层半透色。
        //
        // 暗色下投影落在纯黑上等于没有，所以补 1dp 描边把轮廓拉出来
        // （对应 COUI 的 `showDivider`）。描边由磨砂层自己画在最上面，
        // 否则会被背板盖住。
        val base = if (dark) 0xF21A1A1A.toInt() else 0xF2FFFFFF.toInt()
        val pill = FrameLayout(a).apply {
            background = bg(base, NAV_RADIUS, a)
            elevation = dp(a, NAV_LIFT.toFloat()).toFloat()
            clipChildren = false
            clipToPadding = false
        }
        outer.addView(
            pill, FrameLayout.LayoutParams(
                pillW, dp(a, NAV_HEIGHT.toFloat()), Gravity.CENTER_HORIZONTAL
            )
        )

        // 磨砂背板：铺在胶囊最底下（在图标/标签之下、在背景之上）。
        //
        // 它比胶囊四周各**大出 pad**：模糊取样够不到真实像素时会往边缘拉色，胶囊边上
        // 就会出现一圈发暗的光晕。多录一圈真实内容、画的时候再裁回胶囊，边缘才干净。
        // pad 取 2.2 倍模糊半径（Skia 的高斯大约扩散到 1.7 倍半径，留点余量）。
        if (backdrop != null) {
            val blurPx = dp(a, FROST_BLUR_DP).toFloat()
            val pad = ceil(blurPx * 2.2f).toInt()
            val frost = Frosted(a)
            frost.radiusDp = NAV_RADIUS
            frost.blurDp = FROST_BLUR_DP
            frost.saturation = FROST_SATURATION
            frost.padPx = pad
            frost.baseColor = base
            // tint 决定「玻璃有多厚」。0.2.0 第一版盖了 95% 的白，糊得再准也看不见；
            // 第二版留到 57%，可底下是白色卡片时（设置页、关于页大半屏都是白卡）
            // 还是糊成一片白 —— 再降到 48%，背后的形状才透得出来。
            frost.tint = if (dark) 0x8A1A1A1A.toInt() else 0x7AFFFFFF.toInt()
            frost.borderColor = NAV_EDGE
            // 背景不是「一堆 View」，而是一张现成的显示列表（[BackdropBox] 让框架自己
            // 把三页画进去）。这一层只做整块平移，所以滚动多快都不会错位。
            frost.source = backdrop
            pill.addView(
                frost, FrameLayout.LayoutParams(
                    pillW + 2 * pad, dp(a, NAV_HEIGHT.toFloat()) + 2 * pad, Gravity.CENTER
                )
            )
            bar.frosted = frost
        }

        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(a, NAV_PAD_H.toFloat()), 0, dp(a, NAV_PAD_H.toFloat()), 0)
        }

        bar.view = outer
        bar.surface = pill
        bar.icons = arrayOfNulls(labels.size)
        bar.labels = arrayOfNulls<TextView>(labels.size)
        bar.kinds = kinds

        for (i in labels.indices) {
            val item = LinearLayout(a)
            item.orientation = LinearLayout.VERTICAL
            // CENTER 而不是 CENTER_HORIZONTAL：竖直居中让「图标 + 标签」这块整体居中，
            // 靠顶对齐会全堆在上面、底下耷拉一条空的。
            item.gravity = Gravity.CENTER
            item.setPadding(0, dp(a, 4f), 0, dp(a, 4f))
            item.isClickable = true
            item.isFocusable = true
            // 可点区域不小于 48dp；整块 item（胶囊高 56dp、等分宽度）都算它
            item.minimumHeight = dp(a, 48f)
            item.background = ripple(0, NAV_RADIUS, STATE_12, a)

            val icon = M3Icon(a, kinds[i], false, ON_SURFACE_VARIANT)
            item.addView(
                icon, LinearLayout.LayoutParams(dp(a, 24f), dp(a, 24f)).also {
                    it.gravity = Gravity.CENTER_HORIZONTAL
                }
            )

            val lab = label(a, labels[i], SP_NAV, ON_SURFACE_VARIANT, true)
            lab.gravity = Gravity.CENTER
            val llp = LinearLayout.LayoutParams(MATCH, WRAP)
            llp.topMargin = dp(a, 2f)
            item.addView(lab, llp)

            item.setOnClickListener { onPick(i) }
            row.addView(item, LinearLayout.LayoutParams(0, MATCH, 1f))
            bar.icons[i] = icon
            bar.labels[i] = lab
        }

        pill.addView(row, FrameLayout.LayoutParams(MATCH, MATCH))
        return bar
    }

    // ------------------------------------------------------------ 弹层

    fun interface Pick {
        fun on(index: Int)
    }

    private fun tuneWindow(d: Dialog, gravity: Int) {
        val w = d.window ?: return
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.setLayout(MATCH, WRAP)
        w.setGravity(gravity)
        val lp = w.attributes
        lp.dimAmount = 0.6f
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        w.attributes = lp
    }

    /**
     * 弹层宽度：**不让它跟着屏幕一直变宽**。
     *
     * 横屏时屏幕宽 2400px（约 900dp），一个 MATCH_PARENT 的卡片会被拉成一条横贯全屏的
     * 长条 —— 里面的三五行字全挤在左半边，看着像没排过版。桌面端的经验是「正文一行别超过
     * 40 来个汉字」，这里取 420dp 上限（约 24 个汉字/行），横屏竖屏都好看。
     *
     * @param maxDp 内容宽度上限（dp）
     */
    private fun dialogWidth(a: Activity, maxDp: Int): Int {
        val screen = a.resources.displayMetrics.widthPixels
        val margin = dp(a, 36f)
        val cap = dp(a, maxDp.toFloat())
        return min(max(dp(a, 200f), screen - margin), cap + 2 * dp(a, 14f))
    }

    /**
     * 下拉框（M3 的 exposed dropdown menu）—— 方向、适配、解码方式都用它。
     *
     * 为什么不用底部的选择弹层：那套在原生 Android 上是「操作清单」的形状，
     * 而这三项都是**单选设置**，用户的心智是「点开当前值 → 换一个 → 收起来」。
     * M3 规范里单选题一律用附着在字段下方的下拉菜单，选完即收，不遮住页面。
     *
     * 下面这几处都是规范里的硬要求，不是随手调的：
     * ```
     * 宽度   与触发它的那一行等宽（M3：菜单不得宽于字段，也不能窄到换行）
     * 容器   surface-container + 16dp 圆角 + elevation 3，不画描边
     * 行高   48dp，左侧 16dp 内边距，选中项右侧打勾
     * 翻转   下方放不下就翻到上面 —— 设置页最后一行正好在最底下
     * ```
     *
     * @param anchor 触发这个下拉的那一行（菜单贴着它显示）
     * @param select 当前值；传 -1 表示没有选中项
     */
    @JvmStatic
    fun dropdown(
        a: Activity?, anchor: View?, items: Array<String>, select: Int, pick: Pick?
    ): PopupWindow? {
        if (a == null || anchor == null || items.isEmpty()) {
            return null
        }
        val pw = PopupWindow(a)
        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(0, dp(a, 6f), 0, dp(a, 6f))

        for (i in items.indices) {
            val on = i == select
            val r = LinearLayout(a)
            r.orientation = LinearLayout.HORIZONTAL
            r.gravity = Gravity.CENTER_VERTICAL
            r.minimumHeight = dp(a, 52f)
            r.setPadding(dp(a, PAGE_MARGIN.toFloat()), dp(a, 12f), dp(a, 12f), dp(a, 12f))
            r.background = ripple(0, 0f, if (on) STATE_PRIMARY_12 else STATE_12, a)
            r.addView(
                label(a, items[i], SP_BODY_LARGE, if (on) PRIMARY else TEXT, on),
                LinearLayout.LayoutParams(0, WRAP, 1f)
            )
            if (on) {
                r.addView(label(a, "\u2713", SP_BODY_LARGE, PRIMARY, true))
            }
            r.setOnClickListener {
                pw.dismiss()
                pick?.on(i)
            }
            box.addView(r)
        }

        // 背景必须非 null：PopupWindow 靠它判断「点在菜单外面」，也是 elevation 画阴影的前提
        pw.setBackgroundDrawable(bg(CONTAINER, 20f, a))
        pw.contentView = box
        pw.isOutsideTouchable = true
        pw.isFocusable = true
        pw.elevation = dp(a, 10f).toFloat()
        pw.animationStyle = android.R.style.Animation_Dialog
        pw.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED

        val width = max(anchor.width, dp(a, 220f))
        box.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val height = box.measuredHeight
        pw.width = width
        pw.height = WRAP

        val screenH = a.resources.displayMetrics.heightPixels
        val rect = android.graphics.Rect()
        anchor.getGlobalVisibleRect(rect)
        val below = screenH - rect.bottom - dp(a, 8f)
        val above = rect.top - dp(a, 8f)
        if (height > below && above > below) {
            // 下方放不下就翻到上面：以「锚点底边 - 菜单高 - 间距」的方式贴上去
            pw.showAsDropDown(anchor, 0, -(height + rect.height() + dp(a, 4f)))
        } else {
            pw.showAsDropDown(anchor, 0, dp(a, 4f))
        }
        return pw
    }

    /**
     * 多动作对话框：标题 + 正文 + 一排按钮（其中一个可以是 filled）。
     *
     * 投屏页按返回时用它 —— 三个动作（重连 / 首页 / 退出）平铺在一排按钮上，
     * 视觉规格与分辨率提示那个框完全一致：同一个容器色、同一个 28dp 圆角、
     * 同一套 filled/text 按钮规则。
     *
     * @param labels       按钮文案
     * @param runs         与 `labels` 一一对应的动作（点完自动关框）
     * @param primaryIndex 哪个按钮是 filled（高亮）；-1 表示全部 text 样式
     */
    @JvmStatic
    fun actions(
        a: Activity, title: String, body: String?,
        labels: Array<String>, runs: Array<Runnable?>?, primaryIndex: Int
    ): Dialog {
        val d = Dialog(a)
        val wrap = LinearLayout(a)
        wrap.orientation = LinearLayout.VERTICAL
        val pad = dp(a, 22f)
        wrap.setPadding(pad, pad, pad, pad)

        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        box.background = bg(CONTAINER_HIGH, SHAPE_XL, a)
        box.setPadding(dp(a, 24f), dp(a, 24f), dp(a, 24f), dp(a, 16f))

        val titleView = label(a, title, 20f, TEXT, false)
        titleView.typeface = BOLD
        box.addView(titleView)
        if (!body.isNullOrEmpty()) {
            val b = label(a, body, 14f, DIM, false)
            b.setLineSpacing(dp(a, 5f).toFloat(), 1f)
            b.setPadding(0, dp(a, 12f), 0, 0)
            box.addView(b)
        }

        box.addView(actionBar(a, d, labels, runs, primaryIndex))

        wrap.addView(box)
        d.setContentView(wrap)
        tuneWindow(d, Gravity.CENTER)
        d.show()
        d.window?.setLayout(dialogWidth(a, 400), WRAP)
        return d
    }

    /**
     * M3 提示对话框（圆角 28、surface-container-high）：标题 + 正文 + 一排按钮。
     *
     * **不用「以后不再提示」的勾选框**。勾选框的问题是要先勾再按确定、
     * 两步操作，而且它夹在正文和按钮中间，看起来像第二个动作。现在把「不再提醒」
     * 直接做成一个按钮：点它既关框又记住选择，一步到位。
     *
     * 按钮顺序按 M3：**主要动作在最右**，`primaryIndex` 指定的那个用 filled 样式。
     *
     * @param labels       按钮文案（左 → 右）
     * @param runs         与 `labels` 一一对应的动作（点完自动关框）
     * @param primaryIndex 哪个按钮是 filled（高亮）；-1 表示全部 text 样式
     */
    @JvmStatic
    fun alert(
        a: Activity, title: String, body: String,
        labels: Array<String>, runs: Array<Runnable?>?, primaryIndex: Int
    ): Dialog {
        val d = Dialog(a)
        val wrap = LinearLayout(a)
        wrap.orientation = LinearLayout.VERTICAL
        val pad = dp(a, 22f)
        wrap.setPadding(pad, pad, pad, pad)

        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        box.background = bg(CONTAINER_HIGH, SHAPE_XL, a)
        box.setPadding(dp(a, 24f), dp(a, 24f), dp(a, 24f), dp(a, 16f))

        // headline-small（24sp）是 M3 对话框标题的级数
        val titleView = label(a, title, 20f, TEXT, false)
        titleView.typeface = BOLD
        box.addView(titleView)
        val b = label(a, body, 14f, DIM, false)
        b.setLineSpacing(dp(a, 5f).toFloat(), 1f)
        b.setPadding(0, dp(a, 12f), 0, 0)
        box.addView(b)

        box.addView(actionBar(a, d, labels, runs, primaryIndex))

        wrap.addView(box)
        d.setContentView(wrap)
        tuneWindow(d, Gravity.CENTER)
        d.show()
        // 同样不许跟着横屏一起拉宽：正文一行太长反而更难读
        d.window?.setLayout(dialogWidth(a, 400), WRAP)
        return d
    }

    /**
     * 对话框底部那排按钮。
     *
     * 宽度够就横排（M3 的默认形态，主要动作在最右）；不够就竖排。
     *
     * **为什么不横向滚动**：对话框里的按钮是要被看见的 —— 藏在屏幕外、要用户先滑一下
     * 才能发现，等于没有这个按钮。竖排多占两行高度，但每个都点得到。
     * 竖排时主要动作放**最下面**，与横排「主要动作在最右」是同一套阅读顺序。
     */
    private fun actionBar(
        a: Activity, d: Dialog, labels: Array<String>,
        runs: Array<Runnable?>?, primaryIndex: Int
    ): View {
        val gap = dp(a, 8f)
        val btns = ArrayList<TextView>(labels.size)
        for (i in labels.indices) {
            val btn = pill(a, labels[i], i == primaryIndex)
            btn.setOnClickListener {
                d.dismiss()
                if (runs != null && i < runs.size) {
                    runs[i]?.run()
                }
            }
            btns.add(btn)
        }

        // 先按「一行文字」量出每个按钮的自然宽度，再决定怎么排。
        // UNSPECIFIED 就是「不限制宽度」，量出来的就是它自己想占多宽。
        var need = gap * max(0, btns.size - 1)
        for (b in btns) {
            b.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            need += b.measuredWidth
        }
        // 弹层内容宽度 = 窗宽 - wrap 的 22dp 边距 ×2 - box 的 24dp 内边距 ×2
        val avail = dialogWidth(a, 400) - dp(a, 44f) - dp(a, 48f)

        val bar = LinearLayout(a)
        bar.setPadding(0, dp(a, 20f), 0, 0)
        if (need <= avail) {
            bar.orientation = LinearLayout.HORIZONTAL
            bar.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            for (i in btns.indices) {
                if (i > 0) {
                    val lp = LinearLayout.LayoutParams(WRAP, WRAP)
                    lp.leftMargin = gap
                    bar.addView(btns[i], lp)
                } else {
                    bar.addView(btns[i])
                }
            }
        } else {
            bar.orientation = LinearLayout.VERTICAL
            val ordered: List<TextView> =
                if (primaryIndex >= 0 && primaryIndex < btns.size) {
                    btns.filterIndexed { i, _ -> i != primaryIndex } + btns[primaryIndex]
                } else {
                    btns
                }
            for (i in ordered.indices) {
                val lp = LinearLayout.LayoutParams(MATCH, WRAP)
                if (i > 0) {
                    lp.topMargin = gap
                }
                bar.addView(ordered[i], lp)
            }
        }
        return bar
    }
}
