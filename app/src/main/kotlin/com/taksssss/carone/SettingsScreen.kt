package com.taksssss.carone

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 设置页：外观 / 投屏 / 调试 / 提示四组，按真实值构建；refresh() 只应对外部改动。 */
internal class SettingsScreen(c: Context, p: Prefs, private val a: Actions) : ScrollView(c) {

    interface Actions {
        fun onDecoder(anchor: View)

        /** 连接方式（OPPO、一加、真我 / 手动连接）。 */
        fun onConnMode(anchor: View)

        /** 画面适配（适应 / 拉伸）。 */
        fun onPickFit(anchor: View)

        fun onTheme(anchor: View)

        fun onDebug(v: Boolean)

        /** 画中画开关。 */
        fun onPip(v: Boolean)

        fun onLog()

        /** @param allow true = 允许提示（即清掉「以后不再提示」） */
        fun onResHint(allow: Boolean)

        /** @param allow true = 允许提示（即清掉「以后不再提示」） */
        fun onFpsHint(allow: Boolean)

        /** 蓝牙音频提醒开关。 */
        fun onAudioHint(allow: Boolean)

        /** 投屏退出按钮是否显示。 */
        fun onShowCastExit(v: Boolean)

        /** 投屏时屏幕是否保持常亮。 */
        fun onCastKeepAwake(v: Boolean)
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
    private val audioHintRow: Ui.Row
    private val castKeepAwakeRow: Ui.Row
    private val castExitRow: Ui.Row

    /** 回填时屏蔽回调，避免 refresh 反向写入设置。 */
    private var binding = false

    init {
        background = Ui.pageBg(c)
        isFillViewport = true
        overScrollMode = OVER_SCROLL_ALWAYS
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        Ui.padForSystemBars(this)

        val body = LinearLayout(c)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(c, Ui.PAGE_MARGIN.toFloat())
        // 底部留白 = 底栏 56 + 底距 12 + 手势条 20，保证末行不被压住。
        body.setPadding(padH, Ui.dp(c, 8f), padH, Ui.dp(c, 88f))
        addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))

        body.addView(Ui.pageHeader(c, "设置", "外观 · 投屏 · 调试 · 提示"))

        Ui.section(body, c, "外 观")
        val look = Ui.card(c)
        themeRow = Ui.row(c, "主题", null, Prefs.themeName(p.themeMode()), true, picker = true) { v -> a.onTheme(v) }
        look.addView(themeRow.view)
        val lkp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        lkp.topMargin = Ui.dp(c, 2f)
        body.addView(look, lkp)

        Ui.section(body, c, "投 屏")
        val cast = Ui.card(c)
        // 连接模式决定谁开那七条端口，故排首位。
        connRow = Ui.row(
            c, "连接模式", null, Prefs.connModeName(p.connMode()), true, picker = true
        ) { v -> a.onConnMode(v) }
        decoderRow = Ui.row(c, "解码方式", null, Prefs.decoderName(p.decoder()), true, picker = true) { v -> a.onDecoder(v) }
        fitRow = Ui.row(c, "画面适配", null, Prefs.fitName(p.fit()), true, picker = true) { v -> a.onPickFit(v) }
        // 投屏保持常亮（默认开）：关掉只让系统按超时息屏，不影响会话的 CPU/WiFi 锁。
        castKeepAwakeRow = Ui.switchRow(c, "投屏保持常亮", null, p.castKeepAwake()) { _, checked ->
            if (!binding) {
                a.onCastKeepAwake(checked)
            }
        }
        castExitRow = Ui.switchRow(c, "投屏退出按钮", null, p.showCastExit()) { _, checked ->
            if (!binding) {
                a.onShowCastExit(checked)
            }
        }
        // 画中画默认开：离开应用时缩成浮窗。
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
        cast.addView(castKeepAwakeRow.view)
        Ui.divider(cast, c)
        cast.addView(castExitRow.view)
        Ui.divider(cast, c)
        cast.addView(pipRow.view)
        val ctlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        ctlp.topMargin = Ui.dp(c, 2f)
        body.addView(cast, ctlp)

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
        audioHintRow = Ui.switchRow(c, "音频输出提示", null, !p.hideAudioRouteHint()) { _, checked ->
            if (!binding) {
                a.onAudioHint(checked)
            }
        }
        tip.addView(hintRow.view)
        Ui.divider(tip, c)
        tip.addView(fpsRow.view)
        Ui.divider(tip, c)
        tip.addView(audioHintRow.view)
        val tlp2 = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        tlp2.topMargin = Ui.dp(c, 2f)
        body.addView(tip, tlp2)
    }

    /** 按当前 prefs 重画各项值。 */
    fun refresh(p: Prefs) {
        binding = true
        try {
            decoderRow.value?.text = Prefs.decoderName(p.decoder())
            fitRow.value?.text = Prefs.fitName(p.fit())
            connRow.value?.text = Prefs.connModeName(p.connMode())
            themeRow.value?.text = Prefs.themeName(p.themeMode())
            setToggle(castKeepAwakeRow.toggle, p.castKeepAwake())
            setToggle(castExitRow.toggle, p.showCastExit())
            setToggle(debugRow.toggle, p.debug())
            setToggle(pipRow.toggle, p.pip())
            setToggle(hintRow.toggle, !p.hideResHint())
            setToggle(fpsRow.toggle, !p.hideFpsHint())
            setToggle(audioHintRow.toggle, !p.hideAudioRouteHint())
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
