package com.taksssss.carone

import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.net.wifi.p2p.WifiP2pDevice

/**
 * 仪表投屏页：像浏览器模式一样，是 castLayer 上的独立 overlay（不是底栏第四页）。
 * 结构照浏览器页来：页头 + 状态卡 + 型号/设备 + 说明；按钮由 Activity 接。
 *
 * 为什么单独成文件：DbgActivity 已经八千多行，这页的控件引用和刷新逻辑放一起更好维护。
 */
internal class ClusterScreen(
    private val a: Activity,
    private val prefs: Prefs
) {

    data class Views(
        val root: FrameLayout,
        val status: TextView,
        val route: TextView,
        val model: TextView,
        val devices: LinearLayout,
        val stats: TextView,
        val preview: TextureView
    )

    private var statusText: TextView? = null
    private var modelText: TextView? = null
    private var deviceBox: LinearLayout? = null
    private var deviceSection: View? = null
    private var statsText: TextView? = null
    private var modelTitle: TextView? = null
    private var deviceClickListener: ((WifiP2pDevice) -> Unit)? = null
    private var modelChangeListener: (() -> Unit)? = null
    private var passthroughChangeListener: (() -> Unit)? = null
    private var passText: TextView? = null
    private var previewView: TextureView? = null
    private var previewCorners: View? = null
    /** 预览黑幕：Surface 重建期间盖住 BufferQueue 里的残留旧帧，首帧渲染后再揭开。 */
    private var previewCurtain: View? = null
    private var previewBox: FrameLayout? = null
    private var previewBoxLp: LinearLayout.LayoutParams? = null
    /** 预览框的初始高度（190dp），全屏退出时回到它，再由 [relayoutPreview] 按画面比例重算。 */
    private var previewBaseHeight = 0
    /** 预览框高度变化的过渡动画：画面比例变了、回前台重算高度时平滑过渡，不瞬间跳变。 */
    private var previewHeightAnimator: ValueAnimator? = null
    private var fullscreenBtn: TextView? = null
    private var previewBody: LinearLayout? = null
    private var previewScroll: ScrollView? = null
    private var previewOverlayRoot: FrameLayout? = null
    private var fullscreenBar: LinearLayout? = null
    private val siblingVisibility = java.util.HashMap<View, Int>()
    private var fullscreen = false
    /** 进全屏前 body / root 的 padding 与背景，退出时原样恢复。 */
    private var savedBodyPadding: IntArray? = null
    private var savedRootPadding: IntArray? = null
    private var savedRootBg: android.graphics.drawable.Drawable? = null
    // 横/竖只记在全屏这一路，且落盘记忆；初值取上次用户选的。
    private var fullscreenLandscape = prefs.clusterFullscreenLandscape()
    private var fullscreenListener: ((Boolean, Boolean) -> Unit)? = null
    private var previewTouchListener: ((MotionEvent) -> Boolean)? = null
    private var previewSizeProvider: (() -> IntArray)? = null
    private var scanClickListener: (() -> Unit)? = null
    private var apClickListener: (() -> Unit)? = null
    private var apRow: Ui.Row? = null
    private var hintText: TextView? = null

    fun onDeviceClick(listener: (WifiP2pDevice) -> Unit) {
        deviceClickListener = listener
    }

    /** 换型号后要按新仪表的分辨率/帧率重新握手，由 Activity 接。 */
    fun onModelChanged(listener: () -> Unit) {
        modelChangeListener = listener
    }

    /** 预览进入/退出全屏、切横竖：Activity 据此改方向与系统栏。 */
    fun onFullscreen(listener: (Boolean, Boolean) -> Unit) {
        fullscreenListener = listener
    }

    /** 预览画面的真实宽高（SPS 或 0x10008），用来把 SurfaceView 按画面比例居中。 */
    fun previewSize(provider: () -> IntArray) {
        previewSizeProvider = provider
    }

    /**
     * SurfaceView 在框里的尺寸。
     * 普通态：宽度恒等于框宽（撑满宽度），高度按画面比例算、可变；框本身跟着这个高度变（见 [relayoutPreview]）。
     * 全屏态：保持原来的等比内接（FIT），画面完整显示——竖屏比例画面若按宽度撑满，高度会超过屏高被裁掉。
     * 没有画面尺寸时也退回 FIT，避免还没握手时把框撑歪。
     */
    private fun surfaceLayerSize(boxW: Int, boxH: Int): IntArray {
        val size = previewSizeProvider?.invoke() ?: intArrayOf(0, 0)
        if (size[0] <= 0 || size[1] <= 0) {
            return ClusterPreview.layerSize(boxW, boxH, 0, 0)
        }
        // 普通态与全屏态都用等比内接：普通态框高按画面比例（且有屏高上限），
        // 竖屏画面在框里 FIT；全屏态框高由 weight 撑满，同样 FIT。这样画面永不变形、
        // 竖屏 profile 也不会撑爆框把设备列表顶出屏幕。
        return ClusterPreview.layerSize(boxW, boxH, size[0], size[1])
    }

    /** 直通/重编码切换：Activity 收到后重连让手机按新通路重建编码器。 */
    fun onPassthroughChanged(listener: () -> Unit) {
        passthroughChangeListener = listener
    }

    /** 预览上的触摸转给手机端 CarLife 链路（坐标换算在 Activity 做）。 */
    fun onPreviewTouch(listener: (MotionEvent) -> Boolean) {
        previewTouchListener = listener
    }

    /** 点「仪表连接」那一行重新扫描。 */
    fun onScan(listener: () -> Unit) {
        scanClickListener = listener
    }

    /** 点「连接仪表热点（AP）」：由 Activity 读当前 Wi-Fi 网关直连仪表。 */
    fun onApConnect(listener: () -> Unit) {
        apClickListener = listener
    }

    /**
     * 这一页所有列表行都锁单行：标题和右侧值都不换行，过长直接省略号。
     * Ui.row 的 value 默认 WRAP，长文案会把行撑成两行；这里改成带权重的定宽。
     */
    private fun oneLine(row: Ui.Row, valueWeight: Float = 1.3f) {
        row.title?.let {
            it.isSingleLine = true
            it.ellipsize = TextUtils.TruncateAt.END
        }
        row.sub?.let {
            it.isSingleLine = true
            it.ellipsize = TextUtils.TruncateAt.END
        }
        row.value?.let { v ->
            v.isSingleLine = true
            v.ellipsize = TextUtils.TruncateAt.END
            val lp = v.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                lp.width = 0
                lp.weight = valueWeight
                // 只写 END 会连带把垂直对齐丢成 top；必须显式补 CENTER_VERTICAL。
                lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                v.layoutParams = lp
            }
        }
    }

    /** 型号行的右侧只留分辨率/帧率这些不重复的信息；型号名本身放在左侧标题。 */
    private fun profileBrief(model: ClusterModel): String {
        val p = model.profile
        return p.width.toString() + "×" + p.height + "@" + p.fps
    }

    fun views(): Views {
        val root = FrameLayout(a)
        root.background = Ui.pageBg(a)
        // 真 edge-to-edge：顶部不 pad，底部导航条与左右刘海让开。和浏览器页同一套 inset。
        root.setOnApplyWindowInsetsListener { v, insets ->
            // 全屏切横竖时系统栏 inset 会重新派发：此时不能再把边距加回来，
            // 否则画面框缩一圈，视频看着像“横屏内容不对/四周留黑”。
            if (fullscreen) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                // 底部指示条不在根层让开（会在底部留一条空白死区），改由滚动 body 处理，
                // 内容可覆盖指示条区域；左右刘海照常让开。
                v.setPadding(i.left, 0, i.right, 0)
            }
            insets
        }

        val scroll = ScrollView(a)
        scroll.isFillViewport = true
        scroll.overScrollMode = View.OVER_SCROLL_ALWAYS
        scroll.isVerticalScrollBarEnabled = false
        scroll.clipToPadding = false
        root.addView(
            scroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val body = LinearLayout(a)
        body.orientation = LinearLayout.VERTICAL
        val padH = Ui.dp(a, Ui.PAGE_MARGIN.toFloat())
        val baseTop = Ui.dp(a, 8f)
        val bottom = Ui.dp(a, 24f)
        body.setPadding(padH, baseTop, padH, bottom)
        scroll.addView(body, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))
        // 顶部间距加在滚动内容上（随内容滚走），和浏览器页 padBrowserBodyTop 一个套路。
        fun applyBodyInsets(v: android.view.View, insets: WindowInsets) {
            if (fullscreen) {
                // 全屏是纯黑底 + MatchParent 画面，状态栏/导航栏一律不让开。
                v.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                // 底部指示条高度加在滚动 body 上（配合 scroll clipToPadding=false），
                // 内容能滚到指示条区域显示，不留空白死区。
                v.setPadding(padH, bars.top + baseTop, padH, bottom + bars.bottom)
            }
        }
        body.setOnApplyWindowInsetsListener { v, insets ->
            applyBodyInsets(v, insets)
            insets
        }
        body.post {
            val ins = root.rootWindowInsets
            if (ins != null && !fullscreen && body.paddingTop <= baseTop) {
                applyBodyInsets(body, ins)
            }
        }

        previewBody = body
        previewScroll = scroll
        previewOverlayRoot = root

        // 页头 + 全屏按钮放同一个 FrameLayout：按钮随页面一起滑动，
        // 右沿对齐画面（header 与 previewBox 同宽同左右 padding），下沿贴页头文字底部。
        val header = Ui.pageHeader(a, "仪表投屏", "把画面投到 Wi-Fi Direct 仪表")
        val headerBox = FrameLayout(a)
        headerBox.addView(header, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        val fs = Ui.pill(a, "全屏", true)
        fs.isClickable = true
        val fsLp = FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP)
        // 相对「仪表投屏 + 把画面投到…」两行组成的页头块垂直居中、右端对齐。
        fsLp.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        fsLp.rightMargin = Ui.dp(a, 2f)
        headerBox.addView(fs, fsLp)
        body.addView(headerBox)
        fullscreenBtn = fs

        // ------------------------------------------------ 车联触控画面
        // 手机端推来的画面在仪表上显示，这里给车机一份同画面预览；触摸转给手机端 CarLife。
        // 用 FrameLayout 包一层做圆角遮罩 + 右上角全屏按钮，全屏时只改这一层的尺寸，
        // SurfaceView 真身不搬家 —— 搬家会让 Holder destroy/create，回来要等 IDR，黑屏。
        val previewBox = FrameLayout(a)
        // 必须赋给字段：toggleFullscreen / relayoutPreview / resetFullscreen 都读它。
        // 绑定全屏按钮，供 Activity 挂点击监听。
        this.previewBox = previewBox
        // 用 TextureView 而非 SurfaceView：SurfaceView 是独立窗口层，不参与父 View 的
        // 裁剪/变换——页面滚动回弹时画面会溢出框底、并残留上一帧（「倒影/错位」）。
        // TextureView 是普通 View，严格按 layoutParams 定位、受圆角裁剪，滚动时与框同步。
        val preview = TextureView(a)
        val pvlp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        )
        pvlp.gravity = Gravity.CENTER
        previewBox.addView(preview, pvlp)
        // 画面按比例内接在框里，SurfaceView 真身就等画面层大小：这样画面铺满 Surface、
        // 不留黑边，触摸映射按 Surface 宽高换算才不会整体错位。
        previewBox.addOnLayoutChangeListener { box, _l, _t, _r, _b, _ol, _ot, _or, _ob ->
            val layer = surfaceLayerSize(box.width, box.height)
            val lp = preview.layoutParams as? FrameLayout.LayoutParams ?: return@addOnLayoutChangeListener
            if (lp.width != layer[0] || lp.height != layer[1]) {
                lp.width = layer[0]
                lp.height = layer[1]
                lp.gravity = Gravity.CENTER
                preview.layoutParams = lp
            }
            // 圆角遮罩必须盖在「画面真正占的那块」上，而不是整个框：
            // Surface 按画面比例内接后比框小，遮罩留在框四角就压不到画面，圆角看起来就消失了。
            val mask = previewCorners
            if (mask != null) {
                val mlp = mask.layoutParams as? FrameLayout.LayoutParams
                if (mlp != null && (mlp.width != layer[0] || mlp.height != layer[1])) {
                    mlp.width = layer[0]
                    mlp.height = layer[1]
                    mlp.gravity = Gravity.CENTER
                    mask.layoutParams = mlp
                }
            }
        }
        preview.setOnTouchListener { _, e -> previewTouchListener?.invoke(e) ?: false }
        // SurfaceView 的 surface 不走 View 裁剪：叠一层四角遮罩做出圆角观感。
        val corners = object : View(a) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                val r = Ui.dp(a, 14f).toFloat()
                val path = android.graphics.Path()
                path.fillType = android.graphics.Path.FillType.EVEN_ODD
                path.addRect(0f, 0f, width.toFloat(), height.toFloat(), android.graphics.Path.Direction.CW)
                path.addRoundRect(
                    0f, 0f, width.toFloat(), height.toFloat(), r, r,
                    android.graphics.Path.Direction.CW
                )
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                paint.color = Ui.SURFACE
                canvas.drawPath(path, paint)
            }
        }
        previewBox.addView(
            corners, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        corners.isClickable = false
        previewCorners = corners
        // 黑幕盖在最上层：Surface 重建期间挡住 BufferQueue 里的残留旧帧。
        val curtain = View(a)
        curtain.setBackgroundColor(Ui.SURFACE)
        curtain.isClickable = false
        curtain.visibility = View.GONE
        previewBox.addView(
            curtain, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        previewCurtain = curtain
        // 全屏按钮由 Activity 直接挂到 overlay 根层、浮在画面框右上外侧：
        // 挂在 body 里会被 ScrollView/预览触摸吃掉，挂在框里会被 SurfaceView 吃掉。
        previewBaseHeight = Ui.dp(a, 190f)
        previewBoxLp = LinearLayout.LayoutParams(Ui.MATCH, previewBaseHeight)
        previewBoxLp!!.bottomMargin = Ui.dp(a, 6f)
        body.addView(previewBox, previewBoxLp)
        previewView = preview

        // ------------------------------------------------ 连接状态
        val stat = Ui.card(a)
        // 状态行不放上下箭头：它只是“点整行重扫”，picker 图标会白拿 28dp，
        // 让「正在扫描…（发现 N 台设备）」被截成「…」。值给足权重，整行文字优先。
        val conn = Ui.row(a, "仪表连接", null, "点击扫描仪表", false) { _ ->
            scanClickListener?.invoke()
        }
        oneLine(conn, 3.2f)
        // 红色 = 可点的行动提示，跟首页主按钮同一套语义。
        conn.value?.setTextColor(Ui.PRIMARY)
        statusText = conn.value
        stat.addView(conn.view)
        Ui.divider(stat, a)
        val st = Ui.row(a, "投屏状态", null, "—", false)
        oneLine(st)
        statsText = st.value
        stat.addView(st.view)
        val slp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        slp.topMargin = Ui.dp(a, 2f)
        body.addView(stat, slp)

        // ------------------------------------------------ 型号
        Ui.section(body, a, "仪 表")
        val modelCard = Ui.card(a)
        val current = ClusterModel.at(prefs.clusterModel())
        // 左侧显示型号名，右侧只留参数。
        val modelRow = Ui.row(a, current.title, null, profileBrief(current), true, picker = true) { v ->
            // 品牌-车型二级目录：顺序对齐 CarWithin instrumentBrands。
            // 回调给的是 ClusterModel 的持久化序号，走 setClusterModel。
            Ui.dropdownBrands(a, v, ClusterBrands.brands, ClusterModel.at(prefs.clusterModel())) { idx ->
                prefs.setClusterModel(idx)
                setModel(ClusterModel.at(idx))
                modelChangeListener?.invoke()
            }
        }
        oneLine(modelRow)
        modelTitle = modelRow.title
        modelText = modelRow.value
        modelCard.addView(modelRow.view)
        Ui.divider(modelCard, a)
        val passRow = Ui.row(
            a, "画面通路", null,
            if (prefs.clusterPassthrough()) "直通" else "重编码", true, picker = true
        ) { v ->
            Ui.dropdown(a, v, arrayOf("重编码", "直通"), if (prefs.clusterPassthrough()) 1 else 0) { idx ->
                prefs.setClusterPassthrough(idx == 1)
                passText?.text = if (idx == 1) "直通" else "重编码"
                passthroughChangeListener?.invoke()
            }
        }
        oneLine(passRow)
        passText = passRow.value
        passRow.value?.setTextColor(Ui.PRIMARY)
        modelCard.addView(passRow.view)
        val mcardLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        mcardLp.topMargin = Ui.dp(a, 2f)
        body.addView(modelCard, mcardLp)

        // ------------------------------------------------ 设备列表
        // 整块可收起：没有设备时不再放「未发现仪表」行 —— 它和「仪表连接：未连接」重复。
        val devSection = LinearLayout(a)
        devSection.orientation = LinearLayout.VERTICAL
        Ui.section(devSection, a, "设 备")
        val devCard = Ui.card(a)
        // 无 Wi-Fi Direct 名字的车型（凯越/云摩/春风等）靠仪表热点直连网关，
        // 只有支持 AP 的车型才显示这一行。
        apRow = Ui.row(a, "连接仪表热点（AP）", "先连仪表 Wi-Fi，再点此直连网关",
            null, true, false) { _ -> apClickListener?.invoke() }
        devCard.addView(apRow!!.view)
        Ui.divider(devCard, a)
        deviceBox = LinearLayout(a)
        deviceBox!!.orientation = LinearLayout.VERTICAL
        devCard.addView(deviceBox, ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))
        devSection.addView(devCard, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        deviceSection = devSection
        val dcardLp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        dcardLp.topMargin = Ui.dp(a, 2f)
        body.addView(devSection, dcardLp)

        // ------------------------------------------------ 说明
        // 扫描改为进入本页自动进行；扫描/连接进度统一写到「仪表连接」那一行，
        // 不再单放一个「扫描仪表」按钮，也不在这里重复一遍状态。
        val hint = TextView(a)
        hint.text = "仪表开启投屏后会自动扫描，点下方设备即可连接；\n" +
            "画面在仪表上显示，点画面可操作手机、点右上角「全屏」横竖屏铺满。"
        hint.setTextColor(Ui.DIM)
        hint.textSize = 12f
        hint.setLineSpacing(Ui.dp(a, 4f).toFloat(), 1f)
        // 说明文字的左右边界和上方选项卡片里的内容对齐：卡片行有 PAGE_MARGIN 内边距，
        // 若 hint 直接 MATCH 贴着 body 边缘，文字会比选项内容靠左一截，显得宽度不一致。
        val hintPad = Ui.dp(a, Ui.PAGE_MARGIN.toFloat())
        hint.setPadding(hintPad, 0, hintPad, 0)
        val hlp = LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)
        hlp.topMargin = Ui.dp(a, 14f)
        body.addView(hint, hlp)
        hintText = hint

        return Views(root, statusText!!, statusText!!, modelText!!, deviceBox!!, statsText!!, preview)
    }

    /**
     * 点「全屏」进/出：SurfaceView 真身始终不动（避免 Holder destroy→重建→等 IDR 的黑屏），
     * 只把外层 previewBox 在 body 内改成整屏高度、其余控件收起。
     */
    fun toggleFullscreen() {
        AppLog.i("CLUSTER", "toggleFullscreen enter, state=" + fullscreen)
        val box = previewBox ?: run {
            AppLog.w("CLUSTER", "toggleFullscreen: no previewBox")
            return
        }
        val lp = previewBoxLp ?: run {
            AppLog.w("CLUSTER", "toggleFullscreen: no previewBoxLp")
            return
        }
        val body = previewBody ?: run {
            AppLog.w("CLUSTER", "toggleFullscreen: no previewBody")
            return
        }
        val scroll = previewScroll
        val overlayRoot = previewOverlayRoot
        fullscreen = !fullscreen
        if (fullscreen) {
            // 存下原样，退出时恢复。
            savedBodyPadding = intArrayOf(
                body.paddingLeft, body.paddingTop, body.paddingRight, body.paddingBottom
            )
            if (overlayRoot != null) {
                savedRootPadding = intArrayOf(
                    overlayRoot.paddingLeft, overlayRoot.paddingTop,
                    overlayRoot.paddingRight, overlayRoot.paddingBottom
                )
                savedRootBg = overlayRoot.background
            }
            // previewBox 的父容器 body 是 WRAP_CONTENT：全屏时让 body 撑满 ScrollView、
            // previewBox 用 weight 吃满，并清掉 body/root 的左右边距，画面才真正铺满宽度。
            val blp = body.layoutParams
            blp.height = Ui.MATCH
            body.layoutParams = blp
            body.setPadding(0, 0, 0, 0)
            overlayRoot?.setPadding(0, 0, 0, 0)
            overlayRoot?.setBackgroundColor(Color.BLACK)
            lp.height = 0
            lp.weight = 1f
            lp.topMargin = 0
            lp.bottomMargin = 0
            box.layoutParams = lp
            box.setBackgroundColor(Color.BLACK)
            hideSiblings(box)
            // 全屏不要圆角：遮罩收起，Surface 铺满宽度（画面按比例居中，上下留黑）。
            previewCorners?.visibility = View.GONE
            scroll?.isFillViewport = true
            scroll?.scrollTo(0, 0)
            fullscreenBtn?.visibility = View.GONE
            // 控制条只放到画面框里、右上角，不落到 Activity root：
            // 跟本地投屏退出按钮同一套样式（半透明深灰 + 白字小号）。
            val bar = fullscreenControlBar()
            box.addView(bar, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = Ui.dp(a, 6f)
                rightMargin = Ui.dp(a, 10f)
            })
            bar.bringToFront()
            fullscreenBar = bar
            AppLog.i("CLUSTER", "toggleFullscreen done -> full, box=" + box.width + "x" + box.height)
        } else {
            fullscreenBar?.let { (it.parent as? ViewGroup)?.removeView(it) }
            fullscreenBar = null
            val blp = body.layoutParams
            blp.height = Ui.WRAP
            body.layoutParams = blp
            savedBodyPadding?.let {
                body.setPadding(it[0], it[1], it[2], it[3])
            }
            savedBodyPadding = null
            if (overlayRoot != null) {
                savedRootPadding?.let {
                    overlayRoot.setPadding(it[0], it[1], it[2], it[3])
                }
                overlayRoot.background = savedRootBg
            }
            savedRootPadding = null
            savedRootBg = null
            lp.height = previewBaseHeight
            lp.weight = 0f
            lp.topMargin = 0
            lp.bottomMargin = Ui.dp(a, 6f)
            box.layoutParams = lp
            box.setBackgroundResource(0)
            showSiblings(box)
            previewCorners?.visibility = View.VISIBLE
            fullscreenBtn?.visibility = View.VISIBLE
            fullscreenBtn?.text = "全屏"
            AppLog.i("CLUSTER", "toggleFullscreen done -> normal")
        }
        fullscreenListener?.invoke(fullscreen, fullscreenLandscape)
        // 布局参数改完要等下一帧测量完，再按新尺寸重摆 SurfaceView，画面才会跟着铺满。
        box.post { relayoutPreview() }
    }

    fun isFullscreen(): Boolean = fullscreen

    /**
     * 切走仪表档时复位全屏：body 恢复 WRAP、previewBox 恢复 190dp、兄弟控件恢复可见。
     * 否则在全屏状态下切到浏览器再切回来，body 还撑满、其它行还 GONE，画面就错位/看不到。
     */
    fun resetFullscreen() {
        // 没进过全屏就别动布局：否则 showSiblings 会把本该 GONE 的设备区恢复成可见。
        if (!fullscreen && siblingVisibility.isEmpty()) return
        fullscreenBar?.let { (it.parent as? ViewGroup)?.removeView(it) }
        fullscreenBar = null
        val body = previewBody
        if (body != null) {
            val blp = body.layoutParams
            blp.height = Ui.WRAP
            body.layoutParams = blp
        }
        val lp = previewBoxLp
        if (lp != null && previewBox != null) {
            lp.height = previewBaseHeight
            lp.weight = 0f
            lp.topMargin = 0
            lp.bottomMargin = Ui.dp(a, 6f)
            previewBox!!.layoutParams = lp
        }
        val box = previewBox
        if (box != null) {
            showSiblings(box)
            box.setBackgroundResource(0)
        }
        savedBodyPadding?.let {
            previewBody?.setPadding(it[0], it[1], it[2], it[3])
        }
        savedBodyPadding = null
        if (previewOverlayRoot != null) {
            savedRootPadding?.let {
                previewOverlayRoot!!.setPadding(it[0], it[1], it[2], it[3])
            }
            previewOverlayRoot!!.background = savedRootBg
        }
        savedRootPadding = null
        savedRootBg = null
        previewCorners?.visibility = View.VISIBLE
        fullscreen = false
        fullscreenLandscape = prefs.clusterFullscreenLandscape()
        fullscreenBtn?.visibility = View.VISIBLE
        fullscreenBtn?.text = "全屏"
    }

    private fun hideSiblings(box: View) {
        val body = previewBody ?: return
        for (i in 0 until body.childCount) {
            val v = body.getChildAt(i)
            if (v !== box) {
                siblingVisibility[v] = v.visibility
                v.visibility = View.GONE
            }
        }
    }

    private fun showSiblings(box: View) {
        val body = previewBody ?: return
        for (i in 0 until body.childCount) {
            val v = body.getChildAt(i)
            if (v !== box) {
                v.visibility = siblingVisibility[v] ?: View.VISIBLE
            }
        }
        siblingVisibility.clear()
    }

    /** 全屏控制条：横/竖 + 返回，样式跟本地投屏退出按钮一致（半透明深灰 + 白字小号）。 */
    private fun fullscreenControlBar(): LinearLayout {
        fun control(text: String, click: () -> Unit): TextView {
            val t = TextView(a)
            t.text = text
            t.setTextColor(Color.WHITE)
            t.textSize = 12f
            t.background = Ui.bg(0x661C1C1C.toInt(), 12f, a)
            t.setPadding(Ui.dp(a, 9f), Ui.dp(a, 4f), Ui.dp(a, 9f), Ui.dp(a, 4f))
            t.isClickable = true
            t.isFocusable = true
            t.setOnClickListener { click() }
            return t
        }
        val bar = LinearLayout(a)
        bar.orientation = LinearLayout.HORIZONTAL
        lateinit var rot: TextView
        rot = control(if (fullscreenLandscape) "竖屏" else "横屏") {
            fullscreenLandscape = !fullscreenLandscape
            // 记忆只写全屏这一路，不影响普通投屏方向。
            prefs.setClusterFullscreenLandscape(fullscreenLandscape)
            rot.text = if (fullscreenLandscape) "竖屏" else "横屏"
            fullscreenListener?.invoke(true, fullscreenLandscape)
            // 旋转后容器从宽变高（或反过来）：立刻按新框宽重算等比画面层。
            previewBox?.post { relayoutPreview() }
        }
        bar.addView(rot, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP))
        val back = control("返回") { toggleFullscreen() }
        val blp = LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP)
        blp.leftMargin = Ui.dp(a, 6f)
        bar.addView(back, blp)
        return bar
    }

    fun previewView(): TextureView? = previewView

    /** 预览面当前可用的 Surface（TextureView 的 SurfaceTexture 包一层），供 Activity 起解码器。 */
    fun previewSurface(): Surface? {
        val st = previewView?.surfaceTexture ?: return null
        return try {
            Surface(st)
        } catch (ignored: Throwable) {
            null
        }
    }

    /** Surface 销毁时取消进行中的高度过渡动画，避免带着半截尺寸回来。 */
    fun cancelHeightAnimator() {
        previewHeightAnimator?.cancel()
        previewHeightAnimator = null
    }

    /** 盖住预览画面（Surface 重建期间挡住残留旧帧）。 */
    fun showPreviewCurtain() {
        previewCurtain?.visibility = View.VISIBLE
    }

    /** 首帧渲染后揭开预览黑幕。 */
    fun hidePreviewCurtain() {
        previewCurtain?.visibility = View.GONE
    }

    /** 页头里的全屏按钮，Activity 拿去设点击监听。 */
    fun fsButton(): TextView? = fullscreenBtn

    /**
     * 进入本页时滚回顶部。浮层是复用的，上次离开时的 scrollY 会留着；
     * 设备区收起后内容变短，停在半截就会出现「底部不对、要上滑到底才对齐」。
     */
    fun resetScroll() {
        previewScroll?.scrollTo(0, 0)
    }


    /** 断开/重连时擦掉画面上那一帧旧画面，不然会残留到新流的第一帧。 */
    fun clearPreview() {
        val pv = previewView ?: return
        // TextureView 可以 lockCanvas（有 SurfaceTexture 时）；失败就靠黑幕兜底。
        val h = try {
            pv.lockCanvas()
        } catch (ignored: Throwable) {
            null
        } ?: return
        try {
            h.drawColor(Ui.SURFACE)
        } finally {
            try {
                pv.unlockCanvasAndPost(h)
            } catch (ignored: Throwable) {
            }
        }
    }

    /** 仪表档下预览面就是「能接住首帧的那块 Surface」，用它替代本机投屏面去放行 0x18009。 */
    fun previewReady(): Boolean {
        val pv = previewView ?: return false
        return pv.width > 0 && pv.height > 0 && pv.isAvailable
    }

    /**
     * 画面尺寸变了 / 回前台 / 切回本页：按当前画面比例摆一次 Surface，不靠 requestLayout 碰运气。
     * @param instant true=跳过高度过渡动画，立刻按目标尺寸定死；
     *   切后台回来首帧要画时必须用它，避免首帧落在动画中间尺寸的 Surface 上。
     */
    fun relayoutPreview(instant: Boolean = false) {
        val box = previewBox ?: return
        if (box.width <= 0 || box.height <= 0) {
            box.post { relayoutPreview(instant) }
            return
        }
        // 普通态：预览框高度跟着画面比例走（宽度不变、撑满），不是固定 190dp。
        // 全屏时高度由 weight 吃满父容器，这里不能改 lp.height，否则会破坏全屏布局。
        val size = previewSizeProvider?.invoke() ?: intArrayOf(0, 0)
        val boxLp = previewBoxLp
        if (!fullscreen && boxLp != null && size[0] > 0 && size[1] > 0) {
            val screenH = a.resources.displayMetrics.heightPixels
            val wantH = ClusterPreview.boxHeight(box.width, size[0], size[1], screenH)
            if (instant) {
                // 先取消在跑的过渡动画，避免它下一帧又用 fromH 把高度改回去。
                previewHeightAnimator?.cancel()
                previewHeightAnimator = null
                if (boxLp.height != wantH) {
                    boxLp.height = wantH
                    previewBox?.layoutParams = boxLp
                }
                val layer = ClusterPreview.layerSize(box.width, wantH, size[0], size[1])
                layoutSurface(layer[0], layer[1])
                return
            }
            if (boxLp.height != wantH) {
                // 高度变化时平滑过渡：每帧同步改预览框高度和 Surface 尺寸，画面跟着框一起变。
                // 已有动画在跑就更新终点，别叠多个 animator。
                val fromH = box.height.coerceAtLeast(1)
                val running = previewHeightAnimator
                if (running != null) {
                    running.cancel()
                }
                val anim = ValueAnimator.ofInt(fromH, wantH)
                anim.addUpdateListener { a ->
                    val h = (a.animatedValue as Int).coerceAtLeast(1)
                    val cur = previewBoxLp ?: return@addUpdateListener
                    cur.height = h
                    previewBox?.layoutParams = cur
                    layoutSurfaceForHeight(h)
                }
                anim.addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(x: android.animation.Animator) {
                        previewHeightAnimator = null
                        // 收尾按精确高度再摆一次，避免末帧取整误差。
                        relayoutPreview()
                    }

                    override fun onAnimationCancel(x: android.animation.Animator) {
                        previewHeightAnimator = null
                    }
                })
                anim.duration = 240
                anim.interpolator = android.view.animation.DecelerateInterpolator()
                previewHeightAnimator = anim
                anim.start()
                return
            }
        }
        val layer = surfaceLayerSize(box.width, box.height)
        layoutSurface(layer[0], layer[1])
    }

    /** 把 Surface 与圆角遮罩摆成指定像素尺寸（普通态撑满框、全屏 FIT 都走这里）。 */
    private fun layoutSurface(w: Int, h: Int) {
        val pv = previewView ?: return
        val lp = pv.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = Gravity.CENTER
            pv.layoutParams = lp
        }
        val mask = previewCorners
        val mlp = mask?.layoutParams as? FrameLayout.LayoutParams
        if (mlp != null && (mlp.width != w || mlp.height != h)) {
            mlp.width = w
            mlp.height = h
            mlp.gravity = Gravity.CENTER
            mask.layoutParams = mlp
        }
    }

    /**
     * 高度过渡动画的每帧：普通态 Surface 宽度撑满框、高度跟着框高走，画面与框一起伸缩。
     * （不调用 surfaceLayerSize：那一路在普通态算的正是 wantH，而这里要用动画中间值。）
     */
    private fun layoutSurfaceForHeight(h: Int) {
        val boxW = previewBox?.width ?: return
        val size = previewSizeProvider?.invoke() ?: intArrayOf(0, 0)
        val layer = if (size[0] > 0 && size[1] > 0) {
            ClusterPreview.layerSize(boxW, h, size[0], size[1])
        } else {
            intArrayOf(boxW, h.coerceAtLeast(1))
        }
        layoutSurface(layer[0], layer[1])
    }

    fun setStatus(text: String) {
        statusText?.text = text
    }

    /** P2P 路由行已移除，保留空入口给既有调用。 */
    fun setRoute(text: String) {
    }

    fun setStats(text: String) {
        statsText?.text = text
    }

    fun setModel(model: ClusterModel) {
        modelTitle?.text = model.title
        modelText?.text = profileBrief(model)
        currentSupportsAp = model.supportsAp
        apRow?.view?.visibility = if (model.supportsAp) View.VISIBLE else View.GONE
        // 型号切换可能发生在 P2P 扫描回调之后：区块此前已被按旧型号收起，
        // 这里必须用纯逻辑重算一次，否则 AP 行自身可见但父区块仍 GONE、偶现看不到。
        applyDeviceSection()
    }
    private var currentSupportsAp = false
    private var hasDevices = false

    /** 设备区显隐统一入口：两个回调都走它，去掉先后顺序依赖。 */
    private fun applyDeviceSection() {
        deviceSection?.visibility = if (ClusterApPick.sectionVisible(hasDevices, currentSupportsAp)) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    /** 重建设备列表；只列与当前型号匹配的，点行回到 Activity 去连接。 */
    fun setDevices(peers: List<WifiP2pDevice>, pattern: String) {
        val box = deviceBox ?: return
        box.removeAllViews()
        // 没有可选设备时整块收起，「仪表连接」那一行已经是唯一状态源，不再重复说未发现。
        if (peers.isEmpty()) {
            hasDevices = false
            applyDeviceSection()
            previewScroll?.scrollTo(0, 0)
            return
        }
        val re = try {
            Regex(pattern)
        } catch (ignored: Throwable) {
            // 型号正则来自常量常量表，写错就一个都不列。
            hasDevices = false
            applyDeviceSection()
            previewScroll?.scrollTo(0, 0)
            return
        }
        val matched = peers.filter { re.matches(it.deviceName.orEmpty()) }
        if (matched.isEmpty()) {
            hasDevices = false
            applyDeviceSection()
            previewScroll?.scrollTo(0, 0)
            return
        }
        for (p in matched) {
            val row = Ui.row(a, p.deviceName.orEmpty(), p.deviceAddress, "连接", false) { _ ->
                deviceClickListener?.invoke(p)
            }
            oneLine(row, 0.6f)
            box.addView(row.view)
        }
        hasDevices = true
        applyDeviceSection()
        // 设备区从无到有会改变内容高度，残留在半截的 scrollY 会让底部错位（要上滑到底才对齐）。
        previewScroll?.scrollTo(0, 0)
    }

    /** 扫描/连接进度由 P2P 的 status 回调写进「仪表连接」那一行，这里不再有独立按钮。 */
    fun setBusy(busy: Boolean) {
        // 保留入口给 Activity 的既有调用：忙碌时给状态行降一点透明度即可。
        statusText?.alpha = if (busy) 0.7f else 1f
    }
}
