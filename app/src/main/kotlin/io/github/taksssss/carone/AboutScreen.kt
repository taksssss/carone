package io.github.taksssss.carone

import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * 关于页（底栏第三个目的地）：版本信息 + 开源仓库 + 「关注」平台入口。
 * 版式同首页/设置页；构建时刻不上屏（版本号已能自证包）。
 */
internal class AboutScreen(c: Context, private val a: Actions) : ScrollView(c) {

    interface Actions {
        /** 打开 GitHub 仓库。 */
        fun onGitHub()

        /** 打开抖音。 */
        fun onDouyin()

        /** 打开小红书。 */
        fun onXiaohongshu()

        /** 打开酷安。 */
        fun onCoolapk()
    }

    init {
        background = Ui.pageBg(c)
        isFillViewport = true
        overScrollMode = OVER_SCROLL_ALWAYS
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        Ui.padForSystemBars(this)

        val body = LinearLayout(c)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(c, 16f)
        // 底部留出底栏高度（56+6，统一到 88dp），否则胶囊上方会空出色带
        body.setPadding(padH, Ui.dp(c, 16f), padH, Ui.dp(c, 88f))
        addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))

        body.addView(Ui.pageHeader(c, "关于", "Car(s) in One"))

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

        Ui.section(body, c, "开 源")
        val repo = Ui.card(c)
        repo.addView(
            Ui.row(
                c, "GitHub 仓库", "taksssss/carone", null, true,
                icon = M3Icon(c, M3Icon.GITHUB, false, Ui.TEXT),
                click = View.OnClickListener { a.onGitHub() }
            ).view
        )
        val rlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        rlp.topMargin = Ui.dp(c, 2f)
        body.addView(repo, rlp)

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
    }
}
