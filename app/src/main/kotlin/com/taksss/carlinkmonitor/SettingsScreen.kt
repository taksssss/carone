package com.taksss.carlinkmonitor

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 设置页 —— 底栏三个目的地里的第二个。
 *
 * 分组顺序按「改的频次」排：外观 > 投屏 > 调试 > 提示。改得越少，排得越靠下。
 * 「关于」已经拆成独立一页（[AboutScreen]）—— 它和运行日志、恢复提示这些排障入口
 * 放在一起更顺；顺带把这一页缩短了三分之一，滚动条不用再拖了。
 *
 * **「打开应用自动连接 / 屏幕方向 / 画面适配」不在这页**：它们在首页，
 * 同一个设置放两个入口，改完一边回另一边看着没变，会以为没生效。
 * 这一页只保留首页没有的：主题、解码方式、调试、提示。
 *
 * 所有选项只有「名字 + 当前值」两段，没有行底小字：一页下来七八行灰字，
 * 反而什么都没说清。三档以上的单选项点开是**下拉框**（M3 的 exposed dropdown），
 * 选完立刻收起，不遮页面。
 *
 * 构造函数收下 [Prefs]，**行按真实值构建**：先写死默认值再靠 `refresh()` 改的话，
 * 开屏会先显示一帧默认状态再闪到正确状态（开关那 180ms 拨动动画还会跟着亮一次）。
 * `refresh()` 仍然保留，但只应对「弹窗上点了不再提醒」这类外部改动。
 */
internal class SettingsScreen(c: Context, p: Prefs, private val a: Actions) : ScrollView(c) {

    interface Actions {
        fun onDecoder(anchor: View)

        /** 连接方式（OPPO、一加、真我 / 手动连接）。 */
        fun onConnMode(anchor: View)

        /** 画面适配（适应 / 拉伸）—— 从首页搬过来，和「投屏怎么显示」同一组。 */
        fun onPickFit(anchor: View)

        fun onTheme(anchor: View)

        fun onDebug(v: Boolean)

        /** 画中画开关（投屏分组）。 */
        fun onPip(v: Boolean)

        fun onLog()

        /** @param allow true = 允许提示（即清掉「以后不再提示」） */
        fun onResHint(allow: Boolean)

        /** @param allow true = 允许提示（即清掉「以后不再提示」） */
        fun onFpsHint(allow: Boolean)
    }

    private val decoderRow: Ui.Row
    private val fitRow: Ui.Row
    private val connRow: Ui.Row
    private val pipRow: Ui.Row
    private val themeRow: Ui.Row
    private val logRow: Ui.Row
    private val debugRow: Ui.Row
    private val hintRow: Ui.Row
    private val fpsRow: Ui.Row

    /** 填值时不触发回调，否则 refresh 会把用户设置又写一遍（甚至打架）。 */
    private var binding = false

    init {
        background = Ui.pageBg(c)
        isFillViewport = true
        // 越界效果同首页：系统 Stretch Overscroll，不自绘、不震动。
        overScrollMode = OVER_SCROLL_ALWAYS
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        Ui.padForSystemBars(this)

        val body = LinearLayout(c)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(c, Ui.PAGE_MARGIN.toFloat())
        // 底部留白只需让「滚到底时最后一行不被底栏压住」= 底栏 56 + 底距 12 + 手势条 20 上下。
        // 留太多（0.1.3 是 116）内容就永远穿不过底栏，玻璃下面永远是纯色 —— 磨砂也就白做了。
        body.setPadding(padH, Ui.dp(c, 8f), padH, Ui.dp(c, 88f))
        addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))

        // 设置是**底栏的一个目的地**，不是从首页压上来的一页：
        // 页内不要返回箭头（返回由系统手势 / 底栏承担），标题与另外两页同一套规格。
        body.addView(Ui.pageHeader(c, "设置", "外观 · 投屏 · 调试 · 提示"))

        // ---------------------------------------------- 外观
        Ui.section(body, c, "外 观")
        val look = Ui.card(c)
        themeRow = Ui.row(c, "主题", null, Prefs.themeName(p.themeMode()), true, picker = true) { v -> a.onTheme(v) }
        look.addView(themeRow.view)
        val lkp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        lkp.topMargin = Ui.dp(c, 2f)
        body.addView(look, lkp)

        // ---------------------------------------------- 投屏
        // 屏幕方向在首页「屏 幕」那一组（和分辨率讲的是同一件事）；
        // 画面适配在这里 —— 它是「画面怎么摆进这块屏」，属于本机呈现细节。
        Ui.section(body, c, "投 屏")
        val cast = Ui.card(c)
        // 连接模式放在这一组第一行：它决定「谁来开那七条端口」，其余几项都排在它后面。
        connRow = Ui.row(
            c, "连接模式", null, Prefs.connModeName(p.connMode()), true, picker = true
        ) { v -> a.onConnMode(v) }
        decoderRow = Ui.row(c, "解码方式", null, Prefs.decoderName(p.decoder()), true, picker = true) { v -> a.onDecoder(v) }
        fitRow = Ui.row(c, "画面适配", null, Prefs.fitName(p.fit()), true, picker = true) { v -> a.onPickFit(v) }
        // 画中画（默认开）：控制「离开应用时缩成浮窗」这件事。
        // 放在投屏组，和解码方式同一类 —— 都是「投屏怎么present」的选择。
        pipRow = Ui.switchRow(c, "画中画", null, p.pip()) { _, checked ->
            if (!binding) {
                a.onPip(checked)
            }
        }
        cast.addView(connRow.view)
        Ui.divider(cast, c)
        cast.addView(decoderRow.view)
        Ui.divider(cast, c)
        cast.addView(fitRow.view)
        Ui.divider(cast, c)
        cast.addView(pipRow.view)
        val ctlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        ctlp.topMargin = Ui.dp(c, 2f)
        body.addView(cast, ctlp)

        // ---------------------------------------------- 调试
        Ui.section(body, c, "调 试")
        val dbg = Ui.card(c)
        debugRow = Ui.switchRow(c, "调试模式", null, p.debug()) { _, checked ->
            if (!binding) {
                a.onDebug(checked)
            }
        }
        logRow = Ui.row(c, "运行日志", null, null, true) { a.onLog() }
        dbg.addView(debugRow.view)
        Ui.divider(dbg, c)
        dbg.addView(logRow.view)
        val dlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        dlp.topMargin = Ui.dp(c, 2f)
        body.addView(dbg, dlp)

        // ---------------------------------------------- 提示
        Ui.section(body, c, "提 示")
        val tip = Ui.card(c)
        hintRow = Ui.switchRow(c, "投屏分辨率提示", null, !p.hideResHint()) { _, checked ->
            if (!binding) {
                a.onResHint(checked)
            }
        }
        fpsRow = Ui.switchRow(c, "帧率不足提示", null, !p.hideFpsHint()) { _, checked ->
            if (!binding) {
                a.onFpsHint(checked)
            }
        }
        tip.addView(hintRow.view)
        Ui.divider(tip, c)
        tip.addView(fpsRow.view)
        val tlp2 = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        tlp2.topMargin = Ui.dp(c, 2f)
        body.addView(tip, tlp2)

        // 0.1.5 起没有入场动画：那套「错峰浮入」是 ColorOS 17 流体动效的等效实现，
        // 用不了原生效果就不做（见 Ui 里那段说明）。
    }

    /** 每次打开设置页都按当前 prefs 重画一遍值 —— 别让界面和实际设置不一致。 */
    fun refresh(p: Prefs) {
        binding = true
        try {
            decoderRow.value?.text = Prefs.decoderName(p.decoder())
            fitRow.value?.text = Prefs.fitName(p.fit())
            connRow.value?.text = Prefs.connModeName(p.connMode())
            themeRow.value?.text = Prefs.themeName(p.themeMode())
            setToggle(debugRow.toggle, p.debug())
            setToggle(pipRow.toggle, p.pip())
            setToggle(hintRow.toggle, !p.hideResHint())
            setToggle(fpsRow.toggle, !p.hideFpsHint())
        } finally {
            binding = false
        }
    }

    private fun setToggle(s: M3Switch?, on: Boolean) {
        if (s != null && s.isChecked() != on) {
            s.setChecked(on)
        }
    }
}
