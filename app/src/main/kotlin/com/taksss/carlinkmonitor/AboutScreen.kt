package com.taksss.carlinkmonitor

import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * 关于页 —— 底栏的第三个目的地。
 *
 * 只放版本信息与说明：一行显示 [Ver.VERSION]、设备与系统。
 * 构建时刻（[Ver.STAMP]）**不再上屏** —— 版本号已经能自证是哪个包，多一行只是噪音；
 * 真要对包，调试面板启动日志第一行和「导出日志」里的 info 都带着它。
 *
 * 「关 注」分组列三个平台（抖音 / 小红书 / 酷安），行首图标统一取自 [Arcticons] 的
 * 48 网格线描，颜色跟行文字走，亮暗都不用手动调；跳转先试 App 的 scheme，不行再走
 * https（见 [DbgActivity.openSocial]）。不显示 uid —— 那是平台内部的数字，对访客没有意义。
 *
 * 版式与另外两页一致：同样的页面边距、分组间距与卡片规格（见 [Ui.pageHeader] /
 * [Ui.section] / [Ui.card]）。
 */
internal class AboutScreen(c: Context, private val a: Actions) : ScrollView(c) {

    interface Actions {
        /** 打开抖音（「得闲聊数码」）。 */
        fun onDouyin()

        /** 打开小红书（「得闲聊数码」）。 */
        fun onXiaohongshu()

        /** 打开酷安（「得閒」）。 */
        fun onCoolapk()
    }

    init {
        background = Ui.pageBg(c)
        isFillViewport = true
        // 越界效果同首页 / 设置页：系统 Stretch Overscroll，不自绘、不震动。
        overScrollMode = OVER_SCROLL_ALWAYS
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        Ui.padForSystemBars(this)

        val body = LinearLayout(c)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(c, 16f)
        // 底部留出底栏 + 一点余量：底栏是盖在页面上的，不留会被压住。
        // 120 是底栏还叫 80dp 时的数 —— 底栏现在 56 + 6，比照首页/设置页统一到 88，
        // 否则胶囊上方会空出一条明显的色带，磨砂下面什么都照不到。
        body.setPadding(padH, Ui.dp(c, 16f), padH, Ui.dp(c, 88f))
        addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))

        body.addView(Ui.pageHeader(c, "关于", "本地车联监看器"))

        // ---------------------------------------------- 版本
        Ui.section(body, c, "版 本")
        val ver = Ui.card(c)
        ver.addView(Ui.row(c, "版本", null, Ver.VERSION, false, click = null).view)
        Ui.divider(ver, c)
        ver.addView(
            Ui.row(c, "设备", null, Build.MANUFACTURER + " " + Build.MODEL, false, click = null).view
        )
        Ui.divider(ver, c)
        ver.addView(
            Ui.row(
                c, "系统", null,
                "Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）",
                false, click = null
            ).view
        )
        val vlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        vlp.topMargin = Ui.dp(c, 2f)
        body.addView(ver, vlp)

        // ---------------------------------------------- 关注（抖音 / 小红书 / 酷安）
        Ui.section(body, c, "关 注")
        val social = Ui.card(c)
        social.addView(
            Ui.row(
                c, "抖音", "得闲聊数码", null, true,
                icon = M3Icon(c, M3Icon.DOUYIN, true, Ui.TEXT),
                click = View.OnClickListener { a.onDouyin() }
            ).view
        )
        Ui.divider(social, c)
        social.addView(
            Ui.row(
                c, "小红书", "得闲聊数码", null, true,
                icon = M3Icon(c, M3Icon.XIAOHONGSHU, true, Ui.TEXT),
                click = View.OnClickListener { a.onXiaohongshu() }
            ).view
        )
        Ui.divider(social, c)
        social.addView(
            Ui.row(
                c, "酷安", "得閒", null, true,
                icon = M3Icon(c, M3Icon.COOLAPK, true, Ui.TEXT),
                click = View.OnClickListener { a.onCoolapk() }
            ).view
        )
        val slp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        slp.topMargin = Ui.dp(c, 2f)
        body.addView(social, slp)

        // ---------------------------------------------- 说明
        Ui.section(body, c, "说 明")
        val note = Ui.label(
            c,
            "画面在本机解码、本机显示，不推给车机；车机侧的角色由本应用扮演。"
                    + "因此连不上时先看日志，再看设置里的「解码方式」。",
            Ui.SP_BODY_MEDIUM, Ui.DIM, false
        )
        note.setLineSpacing(Ui.dp(c, 4f).toFloat(), 1f)
        val nlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        nlp.leftMargin = Ui.dp(c, 4f)
        nlp.rightMargin = Ui.dp(c, 4f)
        nlp.topMargin = Ui.dp(c, 4f)
        body.addView(note, nlp)
    }
}
