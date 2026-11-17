package com.taksss.carlinkmonitor

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 首页 —— 竖屏，只回答一个问题：**现在连不连得上**。
 *
 * 布局顺序就是用户的操作顺序：状态 → 一个主按钮 → 自动连接 → 屏幕信息 → 投屏偏好。
 * 除主按钮外全是「一次设定、之后很少动」的项，所以它们放在下面的分组里，
 * 不跟主按钮抢注意力。
 *
 * 「自动连接 / 屏幕方向 / 画面适配」只在首页出现（设置页不再重复同一项，
 * 两个入口改完一边回另一边看着没变，会以为没生效）—— 所以「自动连接」放在
 * 「屏 幕」之前，免得唯一入口埋在第三组最下面。
 *
 * 主按钮**一步做完所有事**：开始监听端口 + 把 Car+ 叫到前台建链。没有第二个按钮。
 *
 * ### 为什么这里每一处都要「值没变就别动」
 * 通道状态一秒能回调好几次，早期版本每次都 setText/setBackground —— 结果是点一下「开始连接」，
 * 整个状态卡的颜色、边框、按钮底色连着刷三四遍，肉眼看到的就是「界面闪一下」。
 * 现在每个属性都跟上一帧比一次，只有真的变了才写（见 [setState]）。
 *
 * ### 版式
 * 页面左右 18dp、分组之间 22dp、行高 56dp、卡片 28dp 圆角、主按钮全圆角。
 * 层级只靠容器色差，不画边框（Coui 不讲 elevation）。
 *
 * 页头（标题 + 副标题）与设置 / 关于两页同一套规格，见 [Ui.pageHeader]；
 * 底部留 120dp 给底栏（[Ui.navigationBar]）—— 它是盖在页面上的，不留会被压住。
 *
 * 构造函数收下 [Prefs]，**行按真实值构建**（自动连接 / 屏幕方向）。
 * 若先写死默认值再靠 `refresh()` 改，开屏会先闪一帧默认状态。
 */
/** 主按钮在「已连上」时的那句文案（两个调用点都传这个，见 `DbgActivity.refreshHome`）。 */
private const val ACTION_ENTER_CAST = "\u8fdb\u5165\u6295\u5c4f"

internal class HomeScreen(c: Context, p: Prefs, private val a: Actions) : ScrollView(c) {

    interface Actions {
        /** 主按钮：开始连接 / 停止等待 / 进入投屏（由 Activity 按当前状态决定）。 */
        fun onPrimary()

        /**
         * 次要动作第一颗：断开本轮会话（回首页，不退出应用）。
         *
         * 只在连上之后出现。以前这件事只在投屏页的调试栏 / 浏览器页底部才有。
         */
        fun onDisconnect()

        /** 次要动作第二颗：断开后重新建链。 */
        fun onReconnect()

        /**
         * 次要动作第三颗：结束会话并关闭应用。
         *
         * 以前得先进投屏页、再按返回、再在三个选项里挑「退出」。
         */
        fun onQuit()

        /** @param anchor 触发的那一行：下拉框贴着它显示 */
        fun onPickOrientation(anchor: View)

        /** 点「投屏画面」那一行：选编码尺寸 —— 屏幕分辨率 / 缩放分辨率 / 随车联设置。 */
        fun onPickResolution(anchor: View)

        /** 点「输出方式」那一行：投屏画面 / 浏览器。 */
        fun onPickOutput(anchor: View)

        fun onAutoConnect(v: Boolean)
    }

    private val dot: View
    private val stateCard: LinearLayout
    private val stateTitle: TextView
    private val stateDetail: TextView
    private val primary: TextView

    /**
     * 「断开 / 退出」那一行。
     *
     * 连上之后才出现；没连上时收起 —— 但**主按钮不跟着收**，那时它是「开始连接」。
     * （188 章第一次做两行时把整块动作区一起 GONE 掉了，结果未连接时主按钮不见了。）
     */
    private val endRow: LinearLayout

    private val stopBtn: TextView
    private val reconBtn: TextView
    private val quit: TextView
    private val orientRow: Ui.Row
    private val outputRow: Ui.Row
    private val castResRow: Ui.Row
    private val autoRow: Ui.Row
    private val notice: TextView

    /** 通道进度条：连上一条亮一段，比「已连 3/7」这种文字直观得多。 */
    private val segs: Array<View>

    /** 四种状态的卡片底，构造时建好一直复用（每次 new 一个 Drawable 都会触发一整块重绘）。 */
    private val cardBg = arrayOfNulls<Drawable>(4)

    /** 回填开关状态时不要触发回调（否则 refresh → 回调 → refresh 会绕圈）。 */
    private var binding = false

    // 上一帧的值：全部用来抑制重复写入，见类注释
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
        // 越界效果就用系统自带的 Stretch Overscroll（Android 12+）：拖到顶/底时整页被
        // 拉伸一点点，松手自己弹回，不做任何自定义动画、也不震动。
        // 页面自己铺了页面底色、根容器也是同一个颜色，所以拉出来那点缝隙看到的还是
        // 页面底色，不会像早期版本那样露一条白条/黑条（见第 121 章）。
        overScrollMode = OVER_SCROLL_ALWAYS
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        // Android 15+ 强制 edge-to-edge：状态栏/导航栏那几条 inset 只能由内容自己让开
        Ui.padForSystemBars(this)

        val body = LinearLayout(c)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(c, Ui.PAGE_MARGIN.toFloat())
        // 底部留白只需让「滚到底时最后一行不被底栏压住」= 底栏 56 + 底距 12 + 手势条 20 上下。
        // 留太多内容就永远穿不过底栏，底栏下面那层永远见不到内容。
        body.setPadding(padH, Ui.dp(c, 8f), padH, Ui.dp(c, 88f))
        addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))

        // ---------------------------------------------- 页头
        // 标题用统一规格（headlineSmall 24 + bodyMedium 14）。
        // 之前这里写死 26sp，26 根本不在 M3 的 15 档里 —— 它和设置页的 22sp 并排放着，
        // 一眼能看出「两个页面不是同一套设计」。
        //
        // 右上角那颗「设置」文字按钮也删了：设置现在是底栏的一项，同一个目的地
        // 不该有两个入口（留着只会让人犹豫点哪个）。
        body.addView(Ui.pageHeader(c, "车联小屏", "本地车联监看器"))

        // ---------------------------------------------- 状态卡（filled card）
        val card = Ui.card(c)
        stateCard = card
        val cp = Ui.dp(c, 18f)
        card.setPadding(cp, Ui.dp(c, 18f), cp, Ui.dp(c, 18f))
        // 未连接 / 等待 / 已连接 / 出错：**四种状态用同一块中性卡**。
        //
        // 不整块染成黄/绿/红的容器色：Coui 的卡永远是中性白底，
        // 颜色只出现在小元素上（圆点、状态词、进度条），整块染色是 iOS 的做法。
        // 现在四档同一个底，状态靠「圆点 + 状态词的颜色」表达。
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
        // 纯装饰：状态由下面那行「未连接 / 已连接」说，色点不要再被 TalkBack 念一遍
        dot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val dlp = LinearLayout.LayoutParams(Ui.dp(c, 8f), Ui.dp(c, 8f))
        dlp.rightMargin = Ui.dp(c, 8f)
        cap.addView(dot, dlp)
        cap.addView(Ui.label(c, "连接状态", 12f, Ui.DIM, true))
        card.addView(cap)

        stateTitle = Ui.label(c, "未连接", 26f, Ui.TEXT, false)
        // Coui 的状态大字是加粗的（参考应用里「打开车联小屏」那一档）
        Ui.bold(stateTitle)
        val stlp = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP)
        stlp.topMargin = Ui.dp(c, 8f)
        card.addView(stateTitle, stlp)

        stateDetail = Ui.label(c, "点下面的按钮开始", 14f, Ui.DIM, false)
        stateDetail.setLineSpacing(Ui.dp(c, 4f).toFloat(), 1f)
        val sdlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        sdlp.topMargin = Ui.dp(c, 6f)
        card.addView(stateDetail, sdlp)

        // 通道进度：一条一段
        val total = CarlifeChannel.entries.size
        segs = Array(total) { View(c) }
        val bars = LinearLayout(c)
        bars.orientation = LinearLayout.HORIZONTAL
        for (i in 0 until total) {
            val v = segs[i]
            v.background = Ui.bg(Ui.CONTAINER_HIGHEST, 3f, c)
            // 同理：进度条是装饰，具体数字由状态副标题承担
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

        // 四个动作**两行摆**，**同一套样式**（54dp 胶囊、同字号、同圆角），只换配色：
        //
        //   [ 进入投屏 ][ 重连 ]      实心强调 / 中性底
        //   [  断开   ][  退出 ]      中性底   / 中性底 + 错误色字
        //
        // 为什么不排成一行四颗：一行里每个只剩 80dp 左右，「进入投屏」会被挤到折行；
        // 四颗轻重也不分，拇指容易按到隔壁那颗（按错「退出」= 会话没了）。
        //
        // **形状必须一样**：之前第一行是「实心 + 描边」、第二行是「纯文字」，
        // 三个样子拼在一起像是从别处搬来的。现在只让底色分层 —— 统一、又分得出主次。
        val acts = LinearLayout(c)
        acts.orientation = LinearLayout.VERTICAL
        val actsLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        actsLp.topMargin = Ui.dp(c, 18f)
        card.addView(acts, actsLp)

        val hp = Ui.dp(c, 54f)

        // 第一行：进入 / 重连
        val rowMain = LinearLayout(c)
        rowMain.orientation = LinearLayout.HORIZONTAL
        acts.addView(rowMain, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        rowMain.addView(primary, LinearLayout.LayoutParams(0, hp, 1f))
        // 三个次要动作**同一个底色**：再按「强调淡底 / 中性 / 错误淡底」分三色就太花了，
        // 一屏四个色块看不出哪个是哪个。只有「退出」把**字**染成错误色 ——
        // 它是唯一会结束会话的动作，靠颜色提醒就够了，不用再换一整块底。
        reconBtn = actionPill(c, "重连", Ui.CONTAINER_HIGHEST, Ui.TEXT) {
            a.onReconnect()
        }
        val mid = LinearLayout.LayoutParams(0, hp, 1f)
        mid.leftMargin = Ui.dp(c, 8f)
        rowMain.addView(reconBtn, mid)

        // 第二行：断开 / 退出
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

        // **主按钮永远在**（没连上时它就是「开始连接 / 停止等待」）：
        // 只收起另外三颗。把整块动作区 GONE 掉会让未连接时连主按钮都看不见。
        reconBtn.visibility = View.GONE
        rowEnd.visibility = View.GONE
        endRow = rowEnd

        val clp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        clp.topMargin = Ui.dp(c, 16f)
        body.addView(card, clp)

        // ---------------------------------------------- 提示条（出问题才显示）
        notice = Ui.label(c, "", Ui.SP_LABEL_MEDIUM, Ui.WARNING, false)
        notice.setLineSpacing(Ui.dp(c, 3f).toFloat(), 1f)
        notice.background = Ui.bg(Ui.WARNING_CONTAINER, 20f, c)
        val np = Ui.dp(c, 14f)
        notice.setPadding(np, Ui.dp(c, 12f), np, Ui.dp(c, 12f))
        notice.visibility = View.GONE
        val nlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        nlp.topMargin = Ui.dp(c, 12f)
        body.addView(notice, nlp)

        // ---------------------------------------------- 连接
        // 从页面最底下挪到「屏 幕」之前。设置页不再有「打开应用自动连接」，
        // （同一个开关两个入口，改哪边都像没生效），这里就成了**唯一的入口** ——
        // 藏在第三组最下面，等于藏起来。放在屏幕信息前面，是因为它影响的是
        // 「要不要连」，而下面两块讲的是「连成什么样」。
        Ui.section(body, c, "连 接")
        val conn = Ui.card(c)
        // 默认关：一打开就自动连，返回键会弹菜单、退出要多按一次，很多人当成「卡住了」
        // 名字里不带「自动连接」四个字：设置页有一项叫「连接模式 / OPPO、一加、真我」，
        // 那是「怎么连」，这一开关只管「打开应用要不要马上连」，两个词撞在一起容易看混。
        autoRow = Ui.switchRow(c, "打开应用即连接", null, p.autoConnect()) { _, checked ->
            if (!binding) {
                a.onAutoConnect(checked)
            }
        }
        conn.addView(autoRow.view)
        val connLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        connLp.topMargin = Ui.dp(c, 2f)
        body.addView(conn, connLp)

        // ---------------------------------------------- 屏幕信息（分辨率）
        Ui.section(body, c, "屏 幕")
        val res = Ui.card(c)
        // 「投屏画面」这一行**可点**：点开选「屏幕分辨率 / 缩放分辨率 / 随车联设置」。
        //
        // 这个选择决定的是「向 Car+ 声明哪个编码尺寸」，落点就是这块画面本身。
        // 它同时解决「改了 Car+ 分辨率之后切不回来」：记忆一旦学成，能清掉它的入口
        // 只剩长按重连 / 换方向两个看不见的动作，而这一行是常态可见的。
        //
        // 曾经下面还有一行「手机屏幕」（本机屏多大）。删掉的原因：本机屏尺寸是**常量**，
        // 永远不变，而「投屏画面」里选「屏幕分辨率（1264×2780）」时已经把这个数字写在
        // 选项里了 —— 同一页重复一次，只是多一行要读的字，还容易被当成「投屏现在这么大」。
        // 「输出方式」放在这一组最上面：它决定这块画面**去哪儿**，下面两行决定它**多大、朝哪**。
        // 浏览器模式下本机不再显示投屏画面，车机用自带的浏览器打开一个地址就能看能点 ——
        // 靠的是本机起的一个 HTTP 服务（见 WebBridge）。
        outputRow = Ui.row(
            c, "输出方式", null,
            // 清除数据后 prefs 全是默认值 → 走这里。默认是**本地投屏**，
            // 以前写的是「投屏画面」—— 那是窗口标题的名字，被当成了输出方式名。
            if (p.browserMode()) "浏览器" else "本地投屏",
            true, picker = true
        ) { v -> a.onPickOutput(v) }
        outputRow.value?.setTextColor(Ui.PRIMARY)
        res.addView(outputRow.view)
        Ui.divider(res, c)
        // 标题恒定「投屏画面」：两种输出方式（本地投屏 / 浏览器）共用这一行，
        // 它说的是「投出去的画面多大」，不随输出方式变名。
        castResRow = Ui.row(c, "投屏画面", null, "—", true, picker = true) { v -> a.onPickResolution(v) }
        // 这一行是「可点进去改」的，值用强调色（参考应用里那种蓝色取值）
        castResRow.value?.setTextColor(Ui.PRIMARY)
        res.addView(castResRow.view)
        // 屏幕方向跟着屏幕信息放在一组：它决定的是「报给对端的宽高按哪个方向算」，
        // 和上面那行讲的是同一件事（这块画面多大、朝哪儿）。原来单独占一组「投 屏」，
        // 而那一组只剩它和画面适配两行，画面适配又搬去设置页了，空着一组没有意义。
        orientRow = Ui.row(c, "屏幕方向", null, Prefs.orientationName(p.orientation()), true, picker = true) { v -> a.onPickOrientation(v) }
        Ui.divider(res, c)
        res.addView(orientRow.view)
        val rlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        rlp.topMargin = Ui.dp(c, 2f)
        body.addView(res, rlp)

        // 首页底部不放「打开运行日志」按钮：首页是「连不连得上」这一件事的地方，
        // 日志属于排障，排障入口在设置页的「调试」分组里（那里还有一个开关要开）。

    }

    /**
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
            // 状态卡的容器色跟着走：连上是绿的、在等是黄的、出错是红的 —— 不靠读字也知道
            stateCard.background = cardBg[maxOf(0, minOf(3, tone))]
            // 深色容器上的文字要跟着换成 on-xxx-container，否则黄底黄字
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
        // 只有另外三颗跟着状态走：没连上时主按钮是「开始连接 / 停止等待」，
        // 它必须一直在；断开/重连/退出那时要么重复、要么无从谈起。
        val wantRow = action == ACTION_ENTER_CAST
        val show = if (wantRow) View.VISIBLE else View.GONE
        if (reconBtn.visibility != show) {
            reconBtn.visibility = show
        }
        if (endRow.visibility != show) {
            endRow.visibility = show
        }
    }

    /**
     * 「投屏画面」那一行的标题。
     *
     * 浏览器模式下改的是**另一套**尺寸（`Prefs.browserSizeMode`），标题跟着换成
     * 「浏览器画面」，否则用户会以为改的还是投屏画面那一套。
     */
    fun setResTitle(t: String) {
        if (castResRow.title?.text?.toString() == t) {
            return
        }
        castResRow.title?.text = t
    }

    /**
     * 动作区四颗按钮的**同一种样式**：54dp 胶囊、同字号、同圆角、居中。
     *
     * 只有底色和字色不同 —— 形状一不一样，四个按钮看着像来自四个地方；
     * 统一形状之后靠底色就能分层（实心强调 / 强调淡底 / 中性 / 错误淡底）。
     */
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

    /** 通道进度：前 `connected` 段点亮。 */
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
     * 「投屏画面」那一行的值。
     *
     * 没连着时显示按当前设置会用的尺寸（由 Activity 拼成 `1920×880`），不是「—」——
     * 一个空横杠什么都说明不了，而且改档之后必须立刻能看见。
     *
     * **只写分辨率、不写比例**（`1920×880`，不写 `1920×880 · 2.18:1`）：这一行的宽度就
     * 那么点，比例是个可以自己心算的派生值；真要看比例，点开选项，三项里都写着完整尺寸。
     *
     * 值用行默认的 DIM 灰以外的强调色（见构造处）：它可点，要看得出是「能改的」。
     *
     * @param cast   "1920×880"
     */
    fun setResolutions(cast: String) {
        if (cast != lastCastRes) {
            lastCastRes = cast
            castResRow.value?.text = cast
        }
    }

    /** 「输出方式」那一行的值：投屏画面 / 浏览器。 */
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
