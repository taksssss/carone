package io.github.taksssss.carone

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 首页 —— 竖屏，只回答「现在连不连得上」：状态 → 主按钮 → 自动连接 → 屏幕信息 → 投屏偏好。
 * 除主按钮外都是一次设定、很少动的项；「自动连接」只在首页出现，放在「屏幕」之前。
 * 主按钮一步完成监听端口 + 叫起 Car+ 建链；所有属性按值变化写，避免状态回调刷屏（见 [setState]）。
 */
/** 主按钮在「已连上」时的文案。 */
private const val ACTION_ENTER_CAST = "\u8fdb\u5165\u6295\u5c4f"

internal class HomeScreen(c: Context, p: Prefs, private val a: Actions) : ScrollView(c) {

    interface Actions {
        /** 主按钮：开始连接 / 停止等待 / 进入投屏，由 Activity 按当前状态决定。 */
        fun onPrimary()

        /** 次要动作第一颗：断开本轮会话（回首页，不退出应用），只在连上后出现。 */
        fun onDisconnect()

        /** 次要动作第二颗：断开后重新建链。 */
        fun onReconnect()

        /** 次要动作第三颗：结束会话并关闭应用。 */
        fun onQuit()

        /** @param anchor 触发的那一行：下拉框贴着它显示 */
        fun onPickOrientation(anchor: View)

        /** 点「投屏画面」行：选编码尺寸 —— 屏幕分辨率 / 缩放分辨率 / 随车联设置。 */
        fun onPickResolution(anchor: View)

        /** 点「输出方式」行：投屏画面 / 浏览器。 */
        fun onPickOutput(anchor: View)

        fun onAutoConnect(v: Boolean)
    }

    private val dot: View
    private val stateCard: LinearLayout
    private val stateTitle: TextView
    private val stateDetail: TextView
    private val primary: TextView

    /** 断开 / 退出那一行，连上后才显示；主按钮不跟着收，未连接时它是「开始连接」。 */
    private val endRow: LinearLayout

    private val stopBtn: TextView
    private val reconBtn: TextView
    private val quit: TextView

    /** 「断开/退出」行的高度动画，切换时先取消上一个。 */
    private var endRowAnimator: ValueAnimator? = null
    private val orientRow: Ui.Row
    private val outputRow: Ui.Row
    private val castResRow: Ui.Row
    private val autoRow: Ui.Row
    private val notice: TextView

    /** 通道进度条：连上一条亮一段。 */
    private val segs: Array<View>

    /** 四种状态的卡片底，构造时建好复用（每次 new Drawable 会触发重绘）。 */
    private val cardBg = arrayOfNulls<Drawable>(4)

    /** 回填开关时抑制回调，避免 refresh 绕圈。 */
    private var binding = false

    private var lastTitle: String? = null
    private var lastDetail: String? = null
    private var lastAction: String? = null
    private var lastNotice: String? = null
    private var lastCastRes: String? = null
    private var lastOutput: String? = null
    private var lastTone = -1
    private var lastEnabled = false
    private var lastSegs = -1

    init {
        background = Ui.pageBg(c)
        isFillViewport = true
        // 越界用系统自带的 Stretch Overscroll（Android 12+），页面与容器同色，拉出的缝隙不会露白条。
        overScrollMode = OVER_SCROLL_ALWAYS
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        // Android 15+ 强制 edge-to-edge：系统栏 inset 只能由内容自己让开。
        Ui.padForSystemBars(this)

        val body = LinearLayout(c)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(c, Ui.PAGE_MARGIN.toFloat())
        // 底部留白只需让最后一行不被底栏压住；留太多内容永远穿不过底栏。
        body.setPadding(padH, Ui.dp(c, 8f), padH, Ui.dp(c, 88f))
        addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))

        // 标题用统一规格（headlineSmall 24 + bodyMedium 14），与设置页一致；字号取 M3 已有档位。
        // 同一个目的地只留一个入口：设置已归入底栏，页头不再放「设置」按钮。
        body.addView(Ui.pageHeader(c, "CarOne", "Car(s) in One"))

        val card = Ui.card(c)
        stateCard = card
        val cp = Ui.dp(c, 18f)
        card.setPadding(cp, Ui.dp(c, 18f), cp, Ui.dp(c, 18f))
        // 四态共用中性卡；颜色只出现在圆点、状态词、进度条上，不整块染色。
        val radius = Ui.CARD_RADIUS
        cardBg[0] = Ui.bg(Ui.CONTAINER_HIGH, radius, c)
        cardBg[1] = Ui.bg(Ui.CONTAINER_HIGH, radius, c)
        cardBg[2] = Ui.bg(Ui.CONTAINER_HIGH, radius, c)
        cardBg[3] = Ui.bg(Ui.CONTAINER_HIGH, radius, c)
        card.background = cardBg[0]

        val cap = LinearLayout(c)
        cap.orientation = LinearLayout.HORIZONTAL
        cap.gravity = Gravity.CENTER_VERTICAL
        dot = View(c)
        dot.background = Ui.circle(Ui.IDLE)
        // 纯装饰，色点不让 TalkBack 念。
        dot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val dlp = LinearLayout.LayoutParams(Ui.dp(c, 8f), Ui.dp(c, 8f))
        dlp.rightMargin = Ui.dp(c, 8f)
        cap.addView(dot, dlp)
        cap.addView(Ui.label(c, "连接状态", 12f, Ui.DIM, true))
        card.addView(cap)

        stateTitle = Ui.label(c, "未连接", 26f, Ui.TEXT, false)
        // 状态大字加粗。
        Ui.bold(stateTitle)
        val stlp = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP)
        stlp.topMargin = Ui.dp(c, 8f)
        card.addView(stateTitle, stlp)

        stateDetail = Ui.label(c, "点击下方按钮开始", 14f, Ui.DIM, false)
        // 副标题恒定单行：自动缩字号塞进一行，既不折行（高度恒定）也不丢字。
        stateDetail.maxLines = 1
        stateDetail.ellipsize = android.text.TextUtils.TruncateAt.END
        stateDetail.setAutoSizeTextTypeUniformWithConfiguration(
            10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP
        )
        stateDetail.setLineSpacing(Ui.dp(c, 4f).toFloat(), 1f)
        val sdlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        sdlp.topMargin = Ui.dp(c, 6f)
        card.addView(stateDetail, sdlp)

        val total = CarlifeChannel.entries.size
        segs = Array(total) { View(c) }
        val bars = LinearLayout(c)
        bars.orientation = LinearLayout.HORIZONTAL
        for (i in 0 until total) {
            val v = segs[i]
            v.background = Ui.bg(Ui.CONTAINER_HIGHEST, 3f, c)
            // 装饰元素，不让 TalkBack 念。
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val blp = LinearLayout.LayoutParams(0, Ui.dp(c, 4f), 1f)
            if (i > 0) {
                blp.leftMargin = Ui.dp(c, 4f)
            }
            bars.addView(v, blp)
        }
        val barLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        barLp.topMargin = Ui.dp(c, 16f)
        card.addView(bars, barLp)

        primary = actionPill(c, "开始连接", Ui.PRIMARY, Ui.ON_PRIMARY) { a.onPrimary() }

        // 四个动作两行摆、同一套 54dp 胶囊样式，只换配色；一行四颗会挤到折行且容易按错。
        val acts = LinearLayout(c)
        acts.orientation = LinearLayout.VERTICAL
        val actsLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        actsLp.topMargin = Ui.dp(c, 18f)
        card.addView(acts, actsLp)

        val hp = Ui.dp(c, 54f)

        val rowMain = LinearLayout(c)
        rowMain.orientation = LinearLayout.HORIZONTAL
        acts.addView(rowMain, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        rowMain.addView(primary, LinearLayout.LayoutParams(0, hp, 1f))
        // 三个次要动作同底色，只有「退出」把字染错误色。
        reconBtn = actionPill(c, "重连", Ui.CONTAINER_HIGHEST, Ui.TEXT) {
            a.onReconnect()
        }
        val mid = LinearLayout.LayoutParams(0, hp, 1f)
        mid.leftMargin = Ui.dp(c, 8f)
        rowMain.addView(reconBtn, mid)

        val rowEnd = LinearLayout(c)
        rowEnd.orientation = LinearLayout.HORIZONTAL
        val endLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        endLp.topMargin = Ui.dp(c, 8f)
        acts.addView(rowEnd, endLp)
        stopBtn = actionPill(c, "断开", Ui.CONTAINER_HIGHEST, Ui.TEXT) { a.onDisconnect() }
        quit = actionPill(c, "退出", Ui.CONTAINER_HIGHEST, Ui.ERROR) { a.onQuit() }
        rowEnd.addView(stopBtn, LinearLayout.LayoutParams(0, hp, 1f))
        val lq = LinearLayout.LayoutParams(0, hp, 1f)
        lq.leftMargin = Ui.dp(c, 8f)
        rowEnd.addView(quit, lq)

        // 主按钮永远在，只收起另外三颗；第一行必须 GONE（INVISIBLE 会分掉一半宽度）。
        reconBtn.visibility = View.GONE
        // 第二行 GONE 不占位；展开用高度动画，避免瞬间多一行把下面顶下去。
        rowEnd.visibility = View.GONE
        endRow = rowEnd

        val clp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        clp.topMargin = Ui.dp(c, 16f)
        body.addView(card, clp)

        notice = Ui.label(c, "", Ui.SP_LABEL_MEDIUM, Ui.WARNING, false)
        notice.setLineSpacing(Ui.dp(c, 3f).toFloat(), 1f)
        notice.background = Ui.bg(Ui.WARNING_CONTAINER, 20f, c)
        val np = Ui.dp(c, 14f)
        notice.setPadding(np, Ui.dp(c, 12f), np, Ui.dp(c, 12f))
        notice.visibility = View.GONE
        val nlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        nlp.topMargin = Ui.dp(c, 12f)
        body.addView(notice, nlp)

        // 这一组放在「屏幕」之前：设置页没有这个开关，这里是唯一入口。
        Ui.section(body, c, "连 接")
        val conn = Ui.card(c)
        // 默认关；名字不带「自动连接」，以免和设置页的「连接模式」混淆。
        autoRow = Ui.switchRow(c, "打开应用即连接", null, p.autoConnect()) { _, checked ->
            if (!binding) {
                a.onAutoConnect(checked)
            }
        }
        conn.addView(autoRow.view)
        val connLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        connLp.topMargin = Ui.dp(c, 2f)
        body.addView(conn, connLp)

        Ui.section(body, c, "屏 幕")
        val res = Ui.card(c)
        // 「投屏画面」行可点：选向 Car+ 声明的编码尺寸；不单列「手机屏幕」行（尺寸已写在选项里）。
        // 「输出方式」决定画面去哪儿，放最上面；浏览器模式靠本机 HTTP 服务供车机浏览器打开。
        outputRow = Ui.row(
            c, "输出方式", null,
            // 默认是本地投屏；「投屏画面」是窗口标题名，不是输出方式名。
            if (p.browserMode()) "浏览器" else "本地投屏",
            true, picker = true
        ) { v -> a.onPickOutput(v) }
        outputRow.value?.setTextColor(Ui.PRIMARY)
        res.addView(outputRow.view)
        Ui.divider(res, c)
        // 标题恒定「投屏画面」：两种输出方式共用这一行，说的是画面多大。
        castResRow = Ui.row(c, "投屏画面", null, "—", true, picker = true) { v -> a.onPickResolution(v) }
        // 可点的行，值用强调色。
        castResRow.value?.setTextColor(Ui.PRIMARY)
        res.addView(castResRow.view)
        // 屏幕方向与屏幕信息同一组：都决定报给对端的宽高怎么算。
        orientRow = Ui.row(c, "屏幕方向", null, Prefs.orientationName(p.orientation()), true, picker = true) { v -> a.onPickOrientation(v) }
        Ui.divider(res, c)
        res.addView(orientRow.view)
        val rlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        rlp.topMargin = Ui.dp(c, 2f)
        body.addView(res, rlp)

        // 首页不放日志入口：排障入口在设置页的「调试」分组。

    }

    /**
     * 更新首页状态；按值变化写，避免状态回调刷屏。
     * @param tone 0 灰（未连接）/ 1 黄（在等）/ 2 绿（已连）/ 3 红（出错）
     */
    fun setState(title: String, detail: String, tone: Int, action: String, actionEnabled: Boolean) {
        if (title != lastTitle) {
            lastTitle = title
            stateTitle.text = title
        }
        if (detail != lastDetail) {
            lastDetail = detail
            stateDetail.text = detail
        }
        if (tone != lastTone) {
            lastTone = tone
            val color = when (tone) {
                2 -> Ui.OK
                1 -> Ui.WARN
                3 -> Ui.ERR
                else -> Ui.IDLE
            }
            dot.background = Ui.circle(color)
            // 容器色随状态：绿 / 黄 / 红。
            stateCard.background = cardBg[maxOf(0, minOf(3, tone))]
            // 深色容器上文字换 on-xxx，避免黄底黄字。
            stateTitle.setTextColor(
                when (tone) {
                    1 -> Ui.WARNING
                    2 -> Ui.SUCCESS
                    3 -> Ui.ON_ERROR_CONTAINER
                    else -> Ui.TEXT
                }
            )
        }
        if (action != lastAction) {
            lastAction = action
            primary.text = action
        }
        if (actionEnabled != lastEnabled) {
            lastEnabled = actionEnabled
            primary.alpha = if (actionEnabled) 1f else 0.45f
            primary.isEnabled = actionEnabled
        }
        // 只有另外三颗跟着状态走，主按钮必须一直在。
        val wantRow = action == ACTION_ENTER_CAST
        // 重连键用 GONE：INVISIBLE 会和主按钮分掉一半宽度。
        val showFirst = if (wantRow) View.VISIBLE else View.GONE
        if (reconBtn.visibility != showFirst) {
            reconBtn.visibility = showFirst
        }
        animateEndRow(wantRow)
    }

    /** 展开 / 收起「断开 / 退出」行：用 180ms 高度动画避免瞬间多一行造成闪烁，结束时归位到 WRAP / 8dp。 */
    private fun animateEndRow(show: Boolean) {
        val target = if (show) View.VISIBLE else View.GONE
        if (endRow.visibility == target && endRowAnimator == null) {
            return
        }
        endRowAnimator?.cancel()
        endRowAnimator = null

        val lp = endRow.layoutParams as LinearLayout.LayoutParams
        val fullH = Ui.dp(endRow.context, 54f)
        val fullTop = Ui.dp(endRow.context, 8f)
        if (show) {
            // 展开：先 VISIBLE 且高度 0，再长到 fullH。
            lp.height = 0
            lp.topMargin = 0
            endRow.visibility = View.VISIBLE
        }
        val fromH = if (show) 0 else maxOf(1, endRow.height)
        val fromTop = if (show) 0 else lp.topMargin
        val toH = if (show) fullH else 0
        val toTop = if (show) fullTop else 0

        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.addUpdateListener { a ->
            val f = a.animatedFraction
            val h = (fromH + (toH - fromH) * f).toInt()
            val top = (fromTop + (toTop - fromTop) * f).toInt()
            val cur = endRow.layoutParams as LinearLayout.LayoutParams
            if (cur.height != h || cur.topMargin != top) {
                cur.height = h
                cur.topMargin = top
                endRow.layoutParams = cur
            }
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                val cur = endRow.layoutParams as LinearLayout.LayoutParams
                cur.height = Ui.WRAP
                cur.topMargin = fullTop
                endRow.layoutParams = cur
                endRow.visibility = target
                endRowAnimator = null
            }
        })
        anim.duration = 180
        anim.interpolator = DecelerateInterpolator()
        anim.start()
        endRowAnimator = anim
    }

    /** 「投屏画面」行的标题；浏览器模式下换成「浏览器画面」（改的是另一套尺寸）。 */
    fun setResTitle(t: String) {
        if (castResRow.title?.text?.toString() == t) {
            return
        }
        castResRow.title?.text = t
    }

    /** 动作按钮统一样式：54dp 胶囊、同字号、同圆角、居中，只换配色。 */
    private fun actionPill(
        c: Context, text: String, bg: Int, fg: Int, act: () -> Unit
    ): TextView {
        val b = Ui.label(c, text, 15f, fg, true)
        b.gravity = Gravity.CENTER
        b.background = Ui.pillBg(bg, Ui.dp(c, 54f), Ui.STATE_12, c)
        b.isClickable = true
        b.isFocusable = true
        b.setOnClickListener { act() }
        return b
    }

    /** 通道进度：前 connected 段点亮。 */
    fun setChannels(connected: Int) {
        if (connected == lastSegs) {
            return
        }
        lastSegs = connected
        for (i in segs.indices) {
            segs[i].background = Ui.bg(
                if (i < connected) Ui.PRIMARY else Ui.CONTAINER_HIGHEST, 3f, context
            )
        }
    }

    /**
     * 「投屏画面」行的值；未连接时显示当前设置会用的尺寸，而非「—」。只写分辨率不写比例。
     * @param cast "1920×880"
     */
    fun setResolutions(cast: String) {
        if (cast != lastCastRes) {
            lastCastRes = cast
            castResRow.value?.text = cast
        }
    }

    /** 「输出方式」行的值：投屏画面 / 浏览器。 */
    fun setOutput(name: String) {
        if (name != lastOutput) {
            lastOutput = name
            outputRow.value?.text = name
        }
    }

    fun setNotice(text: String?) {
        if (text == lastNotice) {
            return
        }
        lastNotice = text
        if (text.isNullOrEmpty()) {
            notice.visibility = View.GONE
        } else {
            notice.text = text
            notice.visibility = View.VISIBLE
        }
    }

    fun refresh(p: Prefs) {
        setValue(orientRow, Prefs.orientationName(p.orientation()))
        val toggle = autoRow.toggle
        if (toggle != null && toggle.isChecked() != p.autoConnect()) {
            binding = true
            try {
                toggle.setChecked(p.autoConnect())
            } finally {
                binding = false
            }
        }
    }

    private fun setValue(r: Ui.Row, v: String) {
        val tv = r.value
        if (tv != null && !v.contentEquals(tv.text)) {
            tv.text = v
        }
    }
}
