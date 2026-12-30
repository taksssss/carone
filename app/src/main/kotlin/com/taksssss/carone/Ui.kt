package com.taksssss.carone

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coui 风格样式层：纯代码实现的亮暗双主题色板、字号、形状与状态层；构建界面前须调用 [applyTheme]。
 */
internal object Ui {

    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT


    const val SHAPE_SMALL = 8f

    const val SHAPE_MEDIUM = 12f

    const val SHAPE_LARGE = 16f

    const val SHAPE_XL = 28f

    /** 卡片圆角 28dp（coui_round_corner_xxxl）。 */
    const val CARD_RADIUS = 28f

    /** 列表行高 56dp。 */
    const val ROW_HEIGHT = 56

    /** 页面左右边距 18dp。 */
    const val PAGE_MARGIN = 18

    /** 悬浮底栏高 56dp；宽按屏宽 68.6% 缩放，不写死 dp。 */
    const val NAV_HEIGHT = 56

    /** 底栏宽 / 屏宽（实测 873/1272）。 */
    const val NAV_WIDTH_RATIO = 0.686f

    /** 下限：三个 item 各 ≥68dp + 两侧 12dp。 */
    const val NAV_MIN_WIDTH = 228

    /** 离屏边缘最小留白（窄屏兜底）。 */
    const val NAV_MIN_MARGIN = 24

    /** 胶囊底边到导航条上沿 6dp；只取 navigationBars inset，不并 systemGestures。 */
    const val NAV_BOTTOM = 6

    const val NAV_RADIUS = NAV_HEIGHT / 2f

    const val NAV_PAD_H = 12

    /** 上内边距 ≥ 投影高度，否则上边缘投影被裁掉。 */
    const val NAV_SHADOW_ROOM = 14

    const val NAV_LIFT = 8

    /** 磨砂模糊半径 20dp（COUI coui-blur 默认）；背板只比胶囊大一圈以控制 GPU 代价。 */
    const val FROST_BLUR_DP = 20f

    /** 磨砂颜色浓度（1 = 原样）；提饱和才能在淡灰底上显出玻璃感。 */
    const val FROST_SATURATION = 1.6f


    var dark = true
        private set

    @JvmField
    var SURFACE = 0xFF000000.toInt()

    @JvmField
    var SURFACE_DIM = 0xFF000000.toInt()

    @JvmField
    var CONTAINER_LOWEST = 0xFF000000.toInt()

    @JvmField
    var CONTAINER_LOW = 0xFF141414.toInt()

    @JvmField
    var CONTAINER = 0xFF1C1C1C.toInt()

    @JvmField
    var CONTAINER_HIGH = 0xFF1A1A1A.toInt()

    @JvmField
    var CONTAINER_HIGHEST = 0xFF2E2E2E.toInt()

    /** 强调色：品牌红 #f50514，亮暗同值（不跟随壁纸）；大标题的 One 与主题同色。 */
    private const val PRIMARY_LIGHT = 0xFFF50514.toInt()
    private const val PRIMARY_DARK = 0xFFF50514.toInt()
    private const val BRAND_RED = PRIMARY_DARK

    /** 开关轨道红（与主题同色，亮暗一档）。 */
    @JvmField
    var SWITCH_ON = 0xFFF50514.toInt()

    @JvmField
    var TRACK_OFF = 0xFF3A3A3A.toInt()

    /** 暗色下底栏描边：黑投影落在纯黑上不可见，用细边拉出轮廓。 */
    @JvmField
    var NAV_EDGE = 0xFF2E2E2E.toInt()

    @JvmField
    var PRIMARY = PRIMARY_DARK

    @JvmField
    var ON_PRIMARY = 0xFFFFFFFF.toInt()

    @JvmField
    var PRIMARY_CONTAINER = 0xFF3A0F14.toInt()

    @JvmField
    var ON_PRIMARY_CONTAINER = 0xFFFFB3B8.toInt()

    @JvmField
    var ON_SURFACE = 0xFFFFFFFF.toInt()

    @JvmField
    var ON_SURFACE_VARIANT = 0xFF8C8C8C.toInt()

    @JvmField
    var OUTLINE = 0xFF4A4A4A.toInt()

    @JvmField
    var OUTLINE_VARIANT = 0xFF2A2A2A.toInt()

    @JvmField
    var ERROR = 0xFFFF6A5C.toInt()

    @JvmField
    var ERROR_CONTAINER = 0xFF3A1512.toInt()

    @JvmField
    var ON_ERROR_CONTAINER = 0xFFFFD9D4.toInt()

    /** Coui 无 success/warning role，自定义补两支。 */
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
    var ACCENT_PRESS = 0xFFFF6E77.toInt()

    @JvmField
    var OK = SUCCESS

    @JvmField
    var WARN = WARNING

    @JvmField
    var ERR = ERROR

    @JvmField
    var IDLE = OUTLINE

    private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val REGULAR: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private val BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD)

    @JvmField
    var STATE_8 = 0x14FFFFFF

    @JvmField
    var STATE_12 = 0x1FFFFFFF

    @JvmField
    var STATE_PRIMARY_12 = 0x1FF50514

    /**
     * 按系统主题重写整套色板；必须在每次构建界面前调用（boot / onConfigurationChanged）。
     * 亮暗是 Coui 两套配色，暗色为真黑而非深灰。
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
            SURFACE = 0xFF000000.toInt()
            SURFACE_DIM = 0xFF000000.toInt()
            CONTAINER_LOWEST = 0xFF000000.toInt()
            CONTAINER_LOW = 0xFF141414.toInt()
            CONTAINER = 0xFF1C1C1C.toInt()
            CONTAINER_HIGH = 0xFF1A1A1A.toInt()
            CONTAINER_HIGHEST = 0xFF2E2E2E.toInt()
            PRIMARY = PRIMARY_DARK
            ON_PRIMARY = 0xFFFFFFFF.toInt()
            PRIMARY_CONTAINER = 0xFF3A0F14.toInt()
            ON_PRIMARY_CONTAINER = 0xFFFFB3B8.toInt()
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
            ACCENT_PRESS = 0xFFC80411.toInt()
            SECONDARY = 0xFF8C8C8C.toInt()
            SECONDARY_CONTAINER = 0xFF262626.toInt()
            ON_SECONDARY_CONTAINER = 0xFFFFFFFF.toInt()
            STATE_8 = 0x14FFFFFF
            STATE_12 = 0x1FFFFFFF
            STATE_PRIMARY_12 = 0x1FF50514
            TRACK_OFF = 0xFF3A3A3A.toInt()
            NAV_EDGE = 0xFF2E2E2E.toInt()
        } else {
            SURFACE = 0xFFF1F2F4.toInt()
            SURFACE_DIM = 0xFFF1F2F4.toInt()
            CONTAINER_LOWEST = 0xFFFFFFFF.toInt()
            CONTAINER_LOW = 0xFFFFFFFF.toInt()
            CONTAINER = 0xFFFFFFFF.toInt()
            CONTAINER_HIGH = 0xFFFFFFFF.toInt()
            CONTAINER_HIGHEST = 0xFFE6E7EA.toInt()
            PRIMARY = PRIMARY_LIGHT
            ON_PRIMARY = 0xFFFFFFFF.toInt()
            PRIMARY_CONTAINER = 0xFFFFE2E4.toInt()
            ON_PRIMARY_CONTAINER = 0xFFB30410.toInt()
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
            ACCENT_PRESS = 0xFFC80411.toInt()
            SECONDARY = 0xFF797A7D.toInt()
            SECONDARY_CONTAINER = 0xFFF2F3F5.toInt()
            ON_SECONDARY_CONTAINER = 0xFF0B0B0C.toInt()
            STATE_8 = 0x14000000
            STATE_12 = 0x1F000000
            STATE_PRIMARY_12 = 0x1FF50514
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
     * edge-to-edge 内边距：把 systemBars + displayCutout 的 inset 加到内边距上。
     * Android 15 起强制 edge-to-edge；投屏页系统栏隐藏、inset 为 0，本方法等于空操作。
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
     * 动态取色（停用）：Coui 用固定品牌蓝，保留空实现以免改 DbgActivity 调用点。
     */
    @JvmStatic
    fun applyDynamicColor(c: Context?) {
    }

    @JvmStatic
    fun dp(c: Context, v: Float): Int = (c.resources.displayMetrics.density * v).roundToInt()

    // 系统私有特效 API 第三方拿不到：按压只叠 Ripple 状态色，底栏为实色胶囊 + 投影。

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
     * 可点区域：背景不变、按下叠半透明状态层。
     * @param normal 底色（透明就传 0 或用 [ripple]）
     */
    @JvmStatic
    fun pressable(normal: Int, pressed: Int, radiusDp: Float, c: Context): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), bg(pressed, radiusDp, c))
            addState(intArrayOf(), bg(normal, radiusDp, c))
        }

    /** M3 状态层：12% on-surface 按压水波纹，不换底色（深色下换底会闪）。 */
    @JvmStatic
    fun ripple(content: Int, radiusDp: Float, c: Context): Drawable =
        ripple(content, radiusDp, STATE_12, c)

    @JvmStatic
    fun ripple(content: Int, radiusDp: Float, rippleColor: Int, c: Context): Drawable {
        val base = bg(content, radiusDp, c)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, null)
    }

    @JvmStatic
    fun pillBg(color: Int, heightPx: Int, rippleColor: Int, c: Context): Drawable {
        val base = bg(color, 0f, c)
        base.cornerRadius = heightPx / 2f
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, null)
    }

    // ------------------------------------------------------------ 文字

    @JvmStatic
    fun label(c: Context, text: CharSequence?, sp: Float, color: Int, medium: Boolean): TextView =
        TextView(c).apply {
            setText(text)
            setTextSize(sp)
            setTextColor(color)
            typeface = if (medium) MEDIUM else REGULAR
            includeFontPadding = false
        }

    /** 提到 Coui 加粗档（700）。 */
    @JvmStatic
    fun bold(t: TextView?): TextView? {
        t?.typeface = BOLD
        return t
    }

    /**
     * 大标题里 CarOne 的 One 用品牌红，Car 仍跟随标题色。
     * 只给标题里的 One 上色，不动副标题、正文、TAG 里的 CarOne。
     */
    @JvmStatic
    fun brandTitle(text: String): CharSequence {
        val i = text.indexOf("One")
        if (i < 0) {
            return text
        }
        return SpannableString(text).apply {
            setSpan(ForegroundColorSpan(BRAND_RED), i, i + 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /**
     * 页面头：标题（700）+ 一行 12sp 副标题。
     */
    @JvmStatic
    fun pageHeader(c: Context, title: CharSequence, sub: String?): LinearLayout {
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
     * COUI 分类标题 SmallTitle：12sp / medium / DIM 灰，水平缩进 32dp、最小高 16dp。
     */
    @JvmStatic
    fun section(parent: LinearLayout, c: Context, text: String) {
        val t = label(c, text, SP_SECTION, DIM, true)
        t.minHeight = dp(c, 16f)
        // 上 16 / 下 6，卡到卡合计 56dp。
        val lp = LinearLayout.LayoutParams(WRAP, WRAP)
        lp.leftMargin = dp(c, 20f)
        lp.topMargin = dp(c, 16f)
        lp.bottomMargin = dp(c, 6f)
        parent.addView(t, lp)
    }

    // ------------------------------------------------------------ 卡片与行

    /**
     * 分组卡：纯白 / #1A1A1A、圆角 28dp；上下无内边距，靠 clipToOutline 把行状态色裁进圆角。
     */
    @JvmStatic
    fun card(c: Context): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = bg(CONTAINER_HIGH, CARD_RADIUS, c)
        // 行按压色是方的，按卡圆角裁切，否则首行按下时四角会探出。
        clipToOutline = true
    }

    @JvmStatic
    fun gap(card: LinearLayout, c: Context) {
        card.addView(View(c), LinearLayout.LayoutParams(MATCH, dp(c, 8f)))
    }

    /**
     * 行间分隔线：内缩到文字起点，极淡色（亮 #E7E8EA / 暗 #2A2A2A），只断行不参与层级。
     */
    @JvmStatic
    fun divider(card: LinearLayout, c: Context) {
        val v = View(c)
        v.setBackgroundColor(OUTLINE_VARIANT)
        val lp = LinearLayout.LayoutParams(MATCH, max(1, dp(c, 0.7f)))
        lp.leftMargin = dp(c, PAGE_MARGIN.toFloat())
        card.addView(v, lp)
    }

    /** 一行的可更新引用（改文案不必重新 find）。 */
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
     * 列表行：左标题(+副标题)，右值 + 箭头；整行可点，最小高 56dp。
     * @param icon 行首图标（24dp），null 不显示
     * 顺序上 icon 必须在 click 之前：click 常以尾部 lambda 传入，会绑到最后一个参数。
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
            // 长按不绑定动作：Material 列表行的默认语义，避免多出无提示入口。
            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener(click)
            // 按压只叠一层中性状态色，不自绘光斑。
            row.background = ripple(0, 0f, c)
        }

        if (icon != null) {
            val ilp = LinearLayout.LayoutParams(dp(c, 24f), dp(c, 24f))
            ilp.rightMargin = dp(c, 14f)
            row.addView(icon, ilp)
        }

        val left = LinearLayout(c)
        left.orientation = LinearLayout.VERTICAL
        r.title = label(c, title, 16f, TEXT, true)
        left.addView(r.title)
        if (!sub.isNullOrEmpty()) {
            val subView = label(c, sub, SP_BODY_MEDIUM - 1f, DIM, false)
            subView.setLineSpacing(dp(c, 2f).toFloat(), 1f)
            r.sub = subView
            val slp = LinearLayout.LayoutParams(WRAP, WRAP)
            slp.topMargin = dp(c, 2f)
            left.addView(subView, slp)
        }
        row.addView(left, LinearLayout.LayoutParams(0, WRAP, 1f))

        if (value != null) {
            val valueView = label(c, value, 14f, DIM, false)
            valueView.gravity = Gravity.END
            r.value = valueView
            row.addView(valueView, LinearLayout.LayoutParams(WRAP, WRAP))
        } else {
            r.value = label(c, "", 14f, DIM, false)
        }
        if (chevron) {
            if (picker) {
                // 选择型用上下双箭头：原地弹候选、上下挑一个，不是跳到下一页。
                val a = M3Icon(c, M3Icon.UNFOLD, false, DIM)
                val lp = LinearLayout.LayoutParams(dp(c, 20f), dp(c, 20f))
                lp.leftMargin = dp(c, 8f)
                row.addView(a, lp)
            } else {
                // 进入型用右箭头图标（不用字符 ›）：图标在 24 网格里几何居中。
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
        row.background = ripple(0, 0f, c)

        val left = LinearLayout(c)
        left.orientation = LinearLayout.VERTICAL
        r.title = label(c, title, 16f, TEXT, true)
        left.addView(r.title)
        if (!sub.isNullOrEmpty()) {
            val subView = label(c, sub, SP_BODY_MEDIUM - 1f, DIM, false)
            subView.setLineSpacing(dp(c, 2f).toFloat(), 1f)
            r.sub = subView
            val slp = LinearLayout.LayoutParams(WRAP, WRAP)
            slp.topMargin = dp(c, 2f)
            left.addView(subView, slp)
        }
        row.addView(left, LinearLayout.LayoutParams(0, WRAP, 1f))

        // 自绘 M3 开关：系统 Switch 是 M2 造型。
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

    /** 主按钮：54dp、全圆角、accent 底 + 白字。 */
    @JvmStatic
    fun primaryButton(c: Context, text: String): TextView {
        val b = label(c, text, 17f, ON_PRIMARY, true)
        b.gravity = Gravity.CENTER
        b.background = pillBg(PRIMARY, dp(c, 54f), (0x26 shl 24) or 0xFFFFFF, c)
        b.isClickable = true
        b.isFocusable = true
        return b
    }

    /** 次要按钮：淡蓝底 + 强调色字。 */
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
        // 按钮文字不折行：放不下由布局解决。
        b.isSingleLine = true
        b.maxLines = 1
        // 可点区域 ≥ 48dp，视觉高度靠内边距控制。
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
        b.minimumHeight = dp(c, 48f)
        b.background = ripple(0, CARD_RADIUS, STATE_12, c)
        b.isClickable = true
        b.isFocusable = true
        b.setOnClickListener(l)
        return b
    }

    /**
     * 状态点：8dp 圆点 + 24% 同色光晕。
     */
    @JvmStatic
    fun statusDot(c: Context, color: Int): View = View(c).apply {
        background = circle(color)
        layoutParams = LinearLayout.LayoutParams(dp(c, 8f), dp(c, 8f))
    }

    /**
     * 状态胶囊 assist chip：高 32、全圆角、容器色 + 字。
     * @param tint 字色与底色的来源（OK / WARN / ERR / IDLE）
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


/** Coui 字号级数：标题 24、分类 12、正文 14、底栏 11（sp）。 */
    const val SP_HEADLINE_SMALL = 24f

/** 分组标题 12sp（DIM 色，见 [section]）。 */
    const val SP_SECTION = 12f

    const val SP_NAV = 11f

    const val SP_TITLE_LARGE = 22f

    const val SP_TITLE_MEDIUM = 16f

    const val SP_BODY_MEDIUM = 14f

    const val SP_LABEL_MEDIUM = 12f

    const val SP_LABEL_LARGE = 14f

    const val SP_BODY_LARGE = 16f


    /**
     * secondary 一族：只为底栏选中指示器存在（规范要求 secondaryContainer，状态层不能替代）。
     */
    @JvmField
    var SECONDARY = 0xFFC4C3EB.toInt()

    @JvmField
    var SECONDARY_CONTAINER = 0xFF69698D.toInt()

    @JvmField
    var ON_SECONDARY_CONTAINER = 0xFFFFFFFF.toInt()

    /** 底栏状态：每个 item 的图标、标签留引用，切页只改这两样。 */
    class NavBar {
        @JvmField
        var view: FrameLayout? = null

        @JvmField
        var surface: FrameLayout? = null

        @JvmField
        var icons: Array<M3Icon?> = arrayOfNulls(0)

        @JvmField
        var labels: Array<TextView?> = arrayOfNulls(0)

        /**
         * Coui 底栏无选中药丸，选中只靠图标变实心 + 标签变黑加粗；此字段恒为 null，保留兼容。
         */
        @JvmField
        var indicator: View? = null

        @JvmField
        var kinds: IntArray = IntArray(0)

        /** 磨砂背板，未传 backdrop 时为 null。 */
        @JvmField
        var frosted: Frosted? = null

        @JvmField
        var selected = -1

        /**
         * 切选中项：图标换实心、标签变黑并加粗；未选中为次级灰，无药丸/指示器。
         */
        fun select(index: Int) {
            // 换页后磨砂层要重抓（翻页是平移，不触发滚动回调）。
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
         * 空实现，保留签名：Coui 底栏没有指示器需要跟着翻页走。
         */
        fun scrollTo(pos: Float) {
        }
    }

    /**
     * Coui 悬浮底栏：高 56dp、全胶囊、占屏宽 68.6% 居中、离导航条 6dp；亮色实时磨砂 + 投影，暗色补 1dp 描边。
     * 结构为外层留白（边距、inset、投影落脚）+ 内层胶囊；外层上内边距不能为 0，否则上边缘投影被裁掉。
     * @param backdrop 要模糊的背景（包住三页翻页容器的 [BackdropBox]）；null 退化为纯半透色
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
        // 只取 navigationBars，不并 systemGestures（手势区 inset 是给识别用的）。
        var insetLogged = false
        outer.setOnApplyWindowInsetsListener { v, insets ->
            val ins = insets.getInsets(WindowInsets.Type.navigationBars())
            val gestures = insets.getInsets(WindowInsets.Type.systemGestures())
            // 下限 4dp：部分 ROM 手势导航下 navigationBars 报 0，胶囊会被手势条压住。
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

        // 宽度 = 屏宽 × 68.6%，夹在三个 68dp item 与屏宽减最小留白之间；不写死 dp。
        val screenW = a.resources.displayMetrics.widthPixels
        val pillW = max(
            dp(a, NAV_MIN_WIDTH.toFloat()),
            min((screenW * NAV_WIDTH_RATIO).roundToInt(), screenW - 2 * hMargin)
        )

        // 背景 = 实时磨砂（GPU 模糊）+ 投影；胶囊底色是模糊拿不到时的兜底。
        // 暗色下黑投影落在纯黑上不可见，补 1dp 描边由磨砂层画在最上层。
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

        // 磨砂背板铺在胶囊最底下，四周各多出 pad：模糊取样够不到边缘会拉色发暗。
        // pad = 2.2 × 模糊半径（Skia 高斯约扩散 1.7 倍）。
        if (backdrop != null) {
            val blurPx = dp(a, FROST_BLUR_DP).toFloat()
            val pad = ceil(blurPx * 2.2f).toInt()
            val frost = Frosted(a)
            frost.radiusDp = NAV_RADIUS
            frost.blurDp = FROST_BLUR_DP
            frost.saturation = FROST_SATURATION
            frost.padPx = pad
            frost.baseColor = base
            // tint 48%：太不透明会把背后的形状糊没。
            frost.tint = if (dark) 0x8A1A1A1A.toInt() else 0x7AFFFFFF.toInt()
            frost.borderColor = NAV_EDGE
            // 背景是现成显示列表（[BackdropBox]），只做整块平移，滚动不错位。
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
            // CENTER 让图标+标签整体竖直居中，靠顶对齐会底下耷拉一条空。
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
     * 弹层宽度上限：横屏下防 MATCH_PARENT 被拉成横贯全屏的长条，取 420dp（约 24 汉字/行）。
     * @param maxDp 内容宽度上限（dp）
     */
    private fun dialogWidth(a: Activity, maxDp: Int): Int {
        val screen = a.resources.displayMetrics.widthPixels
        val margin = dp(a, 36f)
        val cap = dp(a, maxDp.toFloat())
        return min(max(dp(a, 200f), screen - margin), cap + 2 * dp(a, 14f))
    }

    /**
     * 下拉菜单（M3 exposed dropdown）：单选设置用，点开即换、选完即收。
     * 宽度与锚点行等宽、20dp 圆角 + elevation 3dp 柔和阴影、行高 52dp、下方放不下翻到上方。
     * @param anchor 触发下拉的那一行
     * @param select 当前值，-1 表示无选中
     */
    @JvmStatic
    fun dropdown(
        a: Activity?, anchor: View?, items: Array<String>, select: Int, pick: Pick?
    ): PopupWindow? {
        if (a == null || anchor == null || items.isEmpty()) {
            return null
        }
        val pw = PopupWindow(a)
        // card 恒为 contentView，行放内层 rows；长列表时 rows 外面套 ScrollView，
        // 保持 popup 的 contentView 为 LinearLayout。
        val card = LinearLayout(a)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(0, dp(a, 6f), 0, dp(a, 6f))
        val rows = LinearLayout(a)
        rows.orientation = LinearLayout.VERTICAL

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
            rows.addView(r)
        }

        // 圆角背景 + 3dp elevation 阴影；背景非 null 才能判断「点在菜单外」。
        pw.setBackgroundDrawable(bg(CONTAINER, 20f, a))
        pw.isOutsideTouchable = true
        pw.isFocusable = true
        pw.elevation = dp(a, 3f).toFloat()
        pw.animationStyle = android.R.style.Animation_Dialog
        pw.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED

        val width = max(anchor.width, dp(a, 220f))
        rows.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val measured = rows.measuredHeight
        val screenH = a.resources.displayMetrics.heightPixels
        // 长列表实测高度超屏时限高，并把 rows 包进 ScrollView 作为 card 的内层子 View。
        var scroll: ScrollView? = null
        var contentH = measured
        if (DropdownLayout.needsScroll(measured, screenH)) {
            val h = DropdownLayout.resolveHeight(measured, screenH)
            val sv = ScrollView(a)
            sv.overScrollMode = View.OVER_SCROLL_NEVER
            sv.isVerticalScrollBarEnabled = false
            sv.setBackgroundColor(Color.TRANSPARENT)
            sv.addView(rows, ViewGroup.LayoutParams(MATCH, WRAP))
            card.addView(sv, LinearLayout.LayoutParams(MATCH, h))
            scroll = sv
            contentH = h
            // 选中项滚到可视中部，进菜单就能看到当前型号，不用手动翻。
            val cur = select.coerceIn(0, items.size - 1)
            sv.post {
                val row = rows.getChildAt(cur)
                if (row != null) {
                    sv.scrollTo(0, (row.top + row.height / 2 - h / 2).coerceAtLeast(0))
                }
            }
        } else {
            card.addView(rows, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        pw.contentView = card
        pw.width = width
        pw.height = WRAP

        val rect = android.graphics.Rect()
        anchor.getGlobalVisibleRect(rect)
        val below = screenH - rect.bottom - dp(a, 8f)
        val above = rect.top - dp(a, 8f)
        if (DropdownLayout.showAbove(contentH, below, above)) {
            // 下方放不下就翻到锚点上方。
            pw.showAsDropDown(anchor, 0, -(contentH + rect.height() + dp(a, 4f)))
        } else {
            pw.showAsDropDown(anchor, 0, dp(a, 4f))
        }
        return pw
    }

    /**
     * 品牌-车型二级下拉（手风琴）：一级为品牌，点品牌展开/收起该品牌车型，点车型即选中。
     * 顺序与 CarWithin 的 instrumentBrands 一致；选中回调返回车型的持久化序号（ordinal）。
     * 默认展开当前型号所属品牌，并把该型号滚到可视中部。
     */
    @JvmStatic
    fun dropdownBrands(
        a: Activity?,
        anchor: View?,
        brands: List<ClusterBrands.Brand>,
        selected: ClusterModel,
        pick: Pick?
    ): PopupWindow? {
        if (a == null || anchor == null || brands.isEmpty()) return null
        val pw = PopupWindow(a)
        // 宽度基准与 Ui.dropdown 保持一致（220f）。
        val width = max(anchor.width, dp(a, 220f))
        val screenH = a.resources.displayMetrics.heightPixels
        var expanded = ClusterBrands.initialBrandIndex(selected)
        var shown = false

        // 与 Ui.dropdown 相同的容器结构：card(LinearLayout, 承载 padding) 恒为 contentView，
        // 行放内层 rows，长列表时 ScrollView 只是 card 的子 View。
        val card = LinearLayout(a)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(0, dp(a, 6f), 0, dp(a, 6f))
        val rows = LinearLayout(a)
        rows.orientation = LinearLayout.VERTICAL
        val scroll = ScrollView(a)
        scroll.overScrollMode = View.OVER_SCROLL_NEVER
        scroll.isVerticalScrollBarEnabled = false
        scroll.setBackgroundColor(Color.TRANSPARENT)

        fun contentHeight(): Int {
            rows.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            return rows.measuredHeight
        }

        /** 依据当前内容重排 card 内层，返回用于定位的内容高度。 */
        fun applyContent(): Int {
            val measured = contentHeight()
            card.removeAllViews()
            if (DropdownLayout.needsScroll(measured, screenH)) {
                val h = DropdownLayout.resolveHeight(measured, screenH)
                (rows.parent as? ViewGroup)?.removeView(rows)
                scroll.removeAllViews()
                scroll.addView(rows, ViewGroup.LayoutParams(MATCH, WRAP))
                card.addView(scroll, LinearLayout.LayoutParams(MATCH, h))
                pw.contentView = card
                pw.width = width
                pw.height = WRAP
                return h
            }
            (rows.parent as? ViewGroup)?.removeView(rows)
            card.addView(rows, LinearLayout.LayoutParams(MATCH, WRAP))
            pw.contentView = card
            pw.width = width
            pw.height = WRAP
            return measured
        }

        // 车型行：缩进一级，选中打勾。
        fun modelRow(model: ClusterModel): View {
            val on = model == selected
            val r = LinearLayout(a)
            r.orientation = LinearLayout.HORIZONTAL
            r.gravity = Gravity.CENTER_VERTICAL
            r.minimumHeight = dp(a, 52f)
            r.setPadding(dp(a, 36f), dp(a, 10f), dp(a, 12f), dp(a, 10f))
            r.background = ripple(0, 0f, if (on) STATE_PRIMARY_12 else STATE_12, a)
            r.addView(
                label(a, model.title, SP_BODY_MEDIUM, if (on) PRIMARY else TEXT, on),
                LinearLayout.LayoutParams(0, WRAP, 1f)
            )
            if (on) r.addView(label(a, "\u2713", SP_BODY_MEDIUM, PRIMARY, true))
            r.setOnClickListener {
                pw.dismiss()
                pick?.on(model.ordinal)
            }
            return r
        }

        // 品牌行点击 → 展开/收起 → 重建 rows → update 高度。
        var refilter: (() -> Unit)? = null
        fun brandRow(index: Int): View {
            val b = brands[index]
            val on = expanded == index
            val contains = selected in b.models
            val r = LinearLayout(a)
            r.orientation = LinearLayout.HORIZONTAL
            r.gravity = Gravity.CENTER_VERTICAL
            r.minimumHeight = dp(a, 52f)
            r.setPadding(dp(a, PAGE_MARGIN.toFloat()), dp(a, 12f), dp(a, 12f), dp(a, 12f))
            r.background = ripple(0, 0f, if (on) STATE_PRIMARY_12 else STATE_12, a)
            r.addView(
                label(a, b.name, SP_BODY_LARGE, if (contains || on) PRIMARY else TEXT, on),
                LinearLayout.LayoutParams(0, WRAP, 1f)
            )
            // 展开指示器与选项行保持一致：同一枚 UNFOLD 矢量图标，展开态主色、收起态次要色。
            val iconLp = LinearLayout.LayoutParams(dp(a, 20f), dp(a, 20f))
            iconLp.leftMargin = dp(a, 8f)
            r.addView(M3Icon(a, M3Icon.UNFOLD, false, if (on || contains) PRIMARY else DIM), iconLp)
            r.setOnClickListener {
                expanded = if (expanded == index) -1 else index
                refilter?.invoke()
                applyContent()
                if (shown) pw.update(width, pw.height)
            }
            return r
        }

        refilter = {
            rows.removeAllViews()
            for (i in brands.indices) {
                rows.addView(brandRow(i))
                if (expanded == i) {
                    for (m in brands[i].models) rows.addView(modelRow(m))
                }
            }
        }
        refilter!!.invoke()

        // 与 Ui.dropdown 相同：圆角背景 + elevation 3dp 柔和阴影，长短列表完全一致。
        pw.setBackgroundDrawable(bg(CONTAINER, 20f, a))
        pw.isOutsideTouchable = true
        pw.isFocusable = true
        pw.elevation = dp(a, 3f).toFloat()
        pw.animationStyle = android.R.style.Animation_Dialog
        pw.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        // 定位要用实际内容高度，不能用 pw.height（WRAP 时为 -2）。
        val initialH = applyContent()

        // 当前车型滚到可视中部（仅长列表、ScrollView 生效）。
        if (scroll.parent === card) {
            val bi = expanded.coerceIn(0, brands.size - 1)
            val mi = ClusterBrands.modelIndexOf(bi, selected)
            if (mi >= 0) {
                scroll.post {
                    val target = rows.getChildAt(bi + 1 + mi)
                    if (target != null) {
                        scroll.scrollTo(0, (target.top + target.height / 2 - initialH / 2).coerceAtLeast(0))
                    }
                }
            }
        }

        val rect = android.graphics.Rect()
        anchor.getGlobalVisibleRect(rect)
        val below = screenH - rect.bottom - dp(a, 8f)
        val above = rect.top - dp(a, 8f)
        val ph = initialH
        if (DropdownLayout.showAbove(ph, below, above)) {
            pw.showAsDropDown(anchor, 0, -(ph + rect.height() + dp(a, 4f)))
        } else {
            pw.showAsDropDown(anchor, 0, dp(a, 4f))
        }
        shown = true
        return pw
    }

    /**
     * 多动作对话框：标题 + 正文 + 一排按钮，投屏页返回时用。
     * @param labels 按钮文案
     * @param runs 与 labels 一一对应的动作（点完自动关框）
     * @param primaryIndex filled 按钮下标；-1 全为 text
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
     * M3 提示对话框：标题 + 正文 + 一排按钮；主要动作在最右，primaryIndex 指定 filled。
     * @param labels 按钮文案（左 → 右）
     * @param runs 与 labels 一一对应的动作
     * @param primaryIndex filled 按钮下标；-1 全为 text
     */
    /**
     * 把 text 末尾 tailLen 个字符加粗（Spannable，前半句保持常规字重）。
     */
    @JvmStatic
    fun boldTail(text: String, tailLen: Int): CharSequence {
        val s = SpannableString(text)
        val from = maxOf(0, text.length - maxOf(0, tailLen))
        if (from < text.length) {
            s.setSpan(StyleSpan(Typeface.BOLD), from, text.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    @JvmStatic
    fun alert(
        a: Activity, title: String, body: CharSequence,
        labels: Array<String>, runs: Array<Runnable?>?, primaryIndex: Int,
        maxDp: Int = 400, fillCardWidth: Boolean = false,
        /** 正文 TextView 建好后的回调，用于让弹窗正文随外部状态实时更新。 */
        onBody: ((android.widget.TextView) -> Unit)? = null
    ): Dialog {
        val d = Dialog(a)
        val wrap = LinearLayout(a)
        wrap.orientation = LinearLayout.VERTICAL
        val pad = dp(a, 22f)
        // fillCardWidth：去掉外层左右留白、白框撑满 window，这样白框宽度 = 设置页卡片宽度。
        val sidePad = if (fillCardWidth) 0 else pad
        wrap.setPadding(sidePad, pad, sidePad, pad)

        val box = LinearLayout(a)
        box.orientation = LinearLayout.VERTICAL
        box.background = bg(CONTAINER_HIGH, SHAPE_XL, a)
        box.setPadding(dp(a, 24f), dp(a, 24f), dp(a, 24f), dp(a, 16f))

        val titleView = label(a, title, 20f, TEXT, false)
        titleView.typeface = BOLD
        box.addView(titleView)
        // 正文支持富文本（如设置路径加粗），String 调用自动兼容。
        val b = label(a, null, 14f, DIM, false)
        b.text = body
        // 免责声明里的仓库名是 ClickableSpan，没 movementMethod 点了不会响应。
        b.movementMethod = LinkMovementMethod.getInstance()
        b.linksClickable = true
        b.setLineSpacing(dp(a, 5f).toFloat(), 1f)
        b.setPadding(0, dp(a, 12f), 0, 0)
        onBody?.invoke(b)
        box.addView(b)

        box.addView(actionBar(a, d, labels, runs, primaryIndex, maxDp))

        wrap.addView(box, if (fillCardWidth) {
            LinearLayout.LayoutParams(MATCH, WRAP)
        } else {
            LinearLayout.LayoutParams(WRAP, WRAP)
        })
        d.setContentView(wrap)
        tuneWindow(d, Gravity.CENTER)
        d.show()
        d.window?.setLayout(dialogWidth(a, maxDp), WRAP)
        return d
    }

    /**
     * 对话框底部按钮排：宽度够横排（主要动作最右），不够竖排（主要动作最下）。
     * 竖排不用横向滚动：按钮藏在屏幕外等于没有；竖排只多占两行。
     */
    private fun actionBar(
        a: Activity, d: Dialog, labels: Array<String>,
        runs: Array<Runnable?>?, primaryIndex: Int, maxDp: Int = 400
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

        // UNSPECIFIED = 不限制宽度，量出按钮的自然宽度。
        var need = gap * max(0, btns.size - 1)
        for (b in btns) {
            b.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            need += b.measuredWidth
        }
        // 弹层内容宽度 = 窗宽 - wrap 的 22dp 边距 ×2 - box 的 24dp 内边距 ×2
        val avail = dialogWidth(a, maxDp) - dp(a, 44f) - dp(a, 48f)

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
