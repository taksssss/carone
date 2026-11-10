package com.taksss.carlinkmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * 底栏的磨砂背板 —— **GPU 实时模糊**，不是抓图后逐帧重画。
 *
 * 做法照 COUI 的 `coui-blur`（`layerBackdrop` + `textureBlur`）：把身下的内容录成一张
 * 显示列表，挂一个 [RenderEffect] 的模糊上去，画的时候裁成胶囊。整条链路都在 GPU：
 *
 * ```
 *   beginRecording() → 把背景那份显示列表整块平移进来 → endRecording()
 *   → setRenderEffect(模糊 + 饱和) → 画的时候 clipPath(胶囊) + drawRenderNode + tint + 描边
 * ```
 *
 * ## 三个关键点
 *
 * 1. **录的是别人录好的引用，不是自己算出来的坐标**。背景由 [BackdropBox] 录 —— 那一层
 *    让**框架自己**把子视图画进显示列表，滚动/翻页/背景补偿全按框架的规矩来。这里只做
 *    一次「整块平移」，平移量 = 背景容器与本 View 的窗口位置差，是个**常量**：滚动、
 *    翻页都不会让它变。
 *
 *    0.2.0 前两版是自己 `page.draw(canvas)` 再手工 `translate(-scrollX, -scrollY)` ——
 *    那是把框架的绘制流程重写了一遍，只要有一个量算偏（或者算的时刻和框架画的时刻差一帧），
 *    磨砂里的内容就跟底下对不上；**滚得越快，偏得越多**，表现出来就是底栏上/下缘冒出
 *    一条白条 / 黑条。
 * 2. **模糊每帧现算**。`RenderEffect` 挂在节点上，每次绘制都重新作用于当前内容 ——
 *    滚动时磨砂是跟手的，没有「抓一次用 400ms」那种滞后感。
 * 3. **本 View 比胶囊大一圈**（[padPx]）。模糊在取样够不到真实像素时会往边缘拉色
 *    （CLAMP），落在胶囊边上就是一圈发暗的光晕；所以录的范围往外扩 [padPx]，画的时候
 *    再裁回胶囊 —— 边上用的是真实内容，不会有光圈。
 */
internal class Frosted(c: Context) : View(c) {

    /**
     * 要模糊的那块背景（[BackdropBox]）。设进来之后，任何滚动/布局变化都只需重画本 View。
     */
    var source: BackdropBox? = null
        set(v) {
            if (field === v) {
                return
            }
            val old = field
            field = v
            if (old != null) {
                old.removeOnLayoutChangeListener(layoutWatch)
            }
            v?.addOnLayoutChangeListener(layoutWatch)
            v?.viewTreeObserver?.let { vt ->
                // 滚动（翻页、页面内竖滚）与重布局都要重画：内容本身由框架重建（显示列表
                // 里存的是引用），这里只要保证本 View 出现在这一帧的绘制里。
                // 重录一遍显示列表也就几个 op，顺手做掉 —— 万一某些 ROM 的引用不是实时
                // 生效，也不会停在旧画面上。
                vt.addOnScrollChangedListener { markDirty() }
                vt.addOnGlobalLayoutListener { markDirty() }
            }
            markDirty()
        }

    /** 胶囊圆角（dp），与底栏的全胶囊一致。 */
    var radiusDp = 28f

    /** 模糊半径（dp）。COUI 的默认值是 20。 */
    var blurDp = 20f

    /**
     * 模糊之后再把颜色浓度提一档（1 = 不动）。
     *
     * 磨砂玻璃「一眼看出是玻璃」靠的是背后的颜色，而 Android 的页面底色本来就是一层
     * 很淡的灰 —— 不提饱和的话，糊完只剩一片灰白，和一块实色板看不出区别。
     */
    var saturation = 1.4f

    /** 本 View 比胶囊每边各大出多少 px —— 留给模糊取样，见类注释第 3 条。 */
    var padPx = 0

    /** 抓不到背景时铺的底色（半透）。 */
    var baseColor = 0xF2FFFFFF.toInt()

    /** 磨砂之上盖的一层半透色，决定玻璃的偏色。 */
    var tint = 0x75FFFFFF

    /** 一圈描边（0 = 不画）。暗色下投影落在纯黑上等于没有，全靠它拉出轮廓。 */
    var borderColor = 0

    private val node = RenderNode("nav-frost")
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rrect = RectF()
    private val me = IntArray(2)
    private val there = IntArray(2)

    /** 渐变着色器按「高度 + 颜色」缓存：每帧新建一个 LinearGradient 是白白的分配。 */
    private var tintShader: Shader? = null
    private var tintH = -1f
    private var tintColor = 0

    /** 需要重录：背景换了 / 本 View 挪了 / 尺寸变了。 */
    private var dirty = true

    /** 录过至少一次，才敢直接画节点。 */
    private var recorded = false
    private var effectRadius = -1f

    /**
     * 录坏了几次、什么时候可以再试。
     *
     * 上一版是「连续失败 3 次就永久 `broken`，退回实色」—— 一次偶发异常会让磨砂在这一整
     * 次运行里再也不出现，而且完全没有恢复路径。改成退避重试：失败后歇一会儿再试，
     * 成功一次就把计数清零。
     */
    private var fails = 0
    private var retryAt = 0L

    /** 只在第一次录成功时打一行日志。 */
    private var logged = false

    private val layoutWatch = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> markDirty() }

    /** 位置/尺寸变了：下一帧重录一遍显示列表。 */
    fun markDirty() {
        dirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        dirty = true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        source?.removeOnLayoutChangeListener(layoutWatch)
    }

    override fun onDraw(canvas: Canvas) {
        val rr = pillRect()
        if (rr.width() <= 1f || rr.height() <= 1f) {
            return
        }
        val src = source
        val now = SystemClock.uptimeMillis()
        if (src != null && canvas.isHardwareAccelerated && now >= retryAt) {
            syncEffect()
            if (dirty || !recorded) {
                record(src)
            }
            if (recorded && drawBlur(canvas, rr)) {
                drawBorder(canvas, rr)
                return
            }
        }
        // 兜底：半透底色。磨砂只是装饰，不能因为它把界面搞坏
        val save = canvas.save()
        canvas.clipPath(pillPath(rr))
        canvas.drawColor(baseColor)
        canvas.restoreToCount(save)
        drawBorder(canvas, rr)
    }

    /** 胶囊在本 View 里的位置：四周各留 [padPx] 给模糊取样。 */
    private fun pillRect(): RectF {
        val p = padPx.toFloat()
        rrect.set(p, p, width - p, height - p)
        return rrect
    }

    private fun pillPath(rr: RectF): Path {
        val r = max(0f, Ui.dp(context, radiusDp).toFloat())
        path.reset()
        path.addRoundRect(rr, r, r, Path.Direction.CW)
        return path
    }

    /** 把胶囊区域画成「模糊后的背景 + 一层 tint」。 */
    private fun drawBlur(canvas: Canvas, rr: RectF): Boolean {
        val save = canvas.save()
        try {
            canvas.clipPath(pillPath(rr))
            canvas.drawRenderNode(node)
            drawTint(canvas, rr)
            return true
        } catch (t: Throwable) {
            onFail("blur", t)
            return false
        } finally {
            canvas.restoreToCount(save)
        }
    }

    /**
     * 玻璃那层半透色 —— **上亮下暗的竖渐变**，不是一整块平色。
     *
     * 这一步是「背后什么都没糊到」时的最后一道保险：设置页、关于页大半屏都是白卡，
     * 白卡糊出来还是白，一块平色的半透白盖上去也就还是白，看着跟实色板没区别。
     * 渐变让胶囊上缘比下缘亮一档（真实玻璃总是上方吃光），于是不管背后是白卡还是
     * 灰底，都能看出「这是一块压在上面的玻璃」。
     */
    private fun drawTint(canvas: Canvas, rr: RectF) {
        val h = rr.height()
        if (tintShader == null || tintH != h || tintColor != tint) {
            tintH = h
            tintColor = tint
            val a = (tint ushr 24) and 0xFF
            val topA = min(255, a + TINT_SHEEN)
            val botA = max(0, a - TINT_SHEEN)
            val rgb = tint and 0xFFFFFF
            tintShader = LinearGradient(
                rr.left, rr.top, rr.left, rr.bottom,
                (topA shl 24) or rgb, (botA shl 24) or rgb,
                Shader.TileMode.CLAMP
            )
        }
        tintPaint.shader = tintShader
        canvas.drawRect(rr, tintPaint)
    }

    private fun drawBorder(canvas: Canvas, rr: RectF) {
        if (borderColor == 0) {
            return
        }
        val sw = max(1f, Ui.dp(context, 1f).toFloat())
        strokePaint.color = borderColor
        strokePaint.strokeWidth = sw
        val r = max(0f, Ui.dp(context, radiusDp).toFloat() - sw / 2f)
        // 用局部变量记原始边界：rr 可能就是共享的 rrect，就地改会把原值一起改掉
        val l = rr.left
        val t = rr.top
        val rt = rr.right
        val b = rr.bottom
        rrect.set(l + sw / 2f, t + sw / 2f, rt - sw / 2f, b - sw / 2f)
        canvas.drawRoundRect(rrect, r, r, strokePaint)
        rrect.set(l, t, rt, b)
    }

    /**
     * 模糊 + 提饱和挂到节点上；半径变了才重设（节点属性与内容无关，不用重录）。
     *
     * 顺序是「先糊、再提饱和」：`createChainEffect(outer, inner)` 里 outer 作用在 inner
     * 的结果上，所以 outer 给饱和度、inner 给模糊。
     */
    private fun syncEffect() {
        val r = Ui.dp(context, blurDp).toFloat()
        if (r == effectRadius) {
            return
        }
        effectRadius = r
        try {
            if (r <= 0f) {
                node.setRenderEffect(null)
                return
            }
            val blur = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
            val sat = RenderEffect.createColorFilterEffect(
                ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(this@Frosted.saturation) })
            )
            node.setRenderEffect(RenderEffect.createChainEffect(sat, blur))
        } catch (t: Throwable) {
            effectRadius = -1f
            node.setRenderEffect(null)
            onFail("effect", t)
        }
    }

    // ------------------------------------------------------------ 录制

    /**
     * 重录本 View 的显示列表：**只做一次整块平移，把背景那份显示列表搬进来**。
     *
     * 平移量是「背景容器的窗口位置 − 本 View 的窗口位置」，滚动/翻页都不会让它变 ——
     * 这正是这一版和上一版的根本区别：上一版要把每页自身的滚动量也减掉，减的时刻只要
     * 跟框架画那一帧差一点点，磨砂就跟底下错位。
     */
    private fun record(src: BackdropBox) {
        getLocationInWindow(me)
        src.getLocationInWindow(there)
        val dx = there[0] - me[0]
        val dy = there[1] - me[1]
        try {
            node.setPosition(0, 0, width, height)
            val c = node.beginRecording()
            try {
                // 录制范围收到背板这一块：模糊（作用于整个节点位图）不跟着整页变贵
                c.clipRect(0f, 0f, width.toFloat(), height.toFloat())
                c.translate(dx.toFloat(), dy.toFloat())
                c.drawRenderNode(src.contentNode)
            } finally {
                // 无论成功失败都要收尾：节点停在「录制中」会让后面所有绘制崩掉
                node.endRecording()
            }
            recorded = true
            dirty = false
            fails = 0
            retryAt = 0L
            if (!logged) {
                logged = true
                // 一行就够：以后再有「磨砂跟底下的内容对不上」，先看这两个数是不是常量。
                AppLog.i(
                    "NAV", "Frosted: live blur from BackdropBox (dx=" + dx + ", dy=" + dy
                            + ", pad=" + padPx + "px, blur=" + blurDp + "dp)"
                )
            }
        } catch (t: Throwable) {
            onFail("record", t)
        }
    }

    /** 失败：退避重试，不永久放弃（偶发一次异常不该让磨砂整场消失）。 */
    private fun onFail(what: String, t: Throwable) {
        fails++
        // 前两次立刻重试（大概率是「正在录制」这类瞬时冲突），之后拉长到 2 秒，
        // 免得每帧都抛一次、日志刷满。
        retryAt = SystemClock.uptimeMillis() + if (fails >= 3) 2000L else 250L
        if (fails <= 3) {
            AppLog.w("NAV", "Frosted " + what + " failed (" + fails + "): " + t.message)
        }
    }

    private companion object {
        /** 渐变上下缘的透明度差（0..255）。10% 上下 —— 再多就成了一条渐变带，不像玻璃。 */
        const val TINT_SHEEN = 26
    }
}
