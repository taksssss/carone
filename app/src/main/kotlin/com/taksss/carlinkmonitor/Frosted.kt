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
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/**
 * 底栏的磨砂背板 —— **GPU 实时模糊**，不是抓图后逐帧重画。
 *
 * 做法照 COUI 的 `coui-blur`（`layerBackdrop` + `textureBlur`）：把身下的内容录成一张
 * 显示列表，挂一个 [RenderEffect] 的模糊上去，画的时候裁成胶囊。整条链路都在 GPU：
 *
 * ```
 *   beginRecording() → 把视野里的页面画进来 → endRecording() → setRenderEffect(模糊 + 饱和)
 *   画的时候：clipPath(胶囊) → drawRenderNode(node) → 盖一层 tint → 描边
 * ```
 *
 * 三个关键点在「录进去的是什么」：
 *
 * 1. **录的是引用，不是像素**。`page.draw(canvas)` 走的是 View 树的硬件路径，录进
 *    显示列表的是各个子 View 的 RenderNode **引用**（不是一个位图）。所以背板内容
 *    一变（列表滚动、文字刷新、切页），这张显示列表不用重录，画的时候自然是新的。
 * 2. **模糊每帧现算**。`RenderEffect` 挂在节点上，每次绘制都重新作用于当前内容 ——
 *    滚动时磨砂是跟手的，没有「抓一次用 400ms」那种滞后感。
 * 3. **本 View 比胶囊大一圈**（[padPx]）。模糊在取样够不到真实像素时会往边缘拉色
 *    （CLAMP），落在胶囊边上就是一圈发暗的光晕；所以录的范围往外扩 [padPx]，画的时候
 *    再裁回胶囊 —— 边上用的是真实内容，不会有光圈。
 *
 * ## 坐标必须自己算，一处都不能省
 *
 * 两版都在这里翻过车，结论记死：
 *
 * ```
 * ① 翻页容器的 scrollX 要自己减
 *    bd.draw(c) 走的是单参数 draw(Canvas) —— 它不施加视图自己的滚动
 *    （AOSP 里子视图的滚动是父容器在 translate(mLeft - sx, mTop - sy) 那一步施加的，
 *     `sx/sy` 就是子视图自身的 mScrollX/mScrollY）。所以直接画一个 View，看到的永远是
 *    它「滚到 0」的样子：第一版因此三页都只映出首页。
 * ② 页面自己的 scrollX/scrollY 也要自己减
 *    三个页面都是 ScrollView。由①同理，直接 draw 它们会丢掉各自的滚动量 ——
 *    页面往下滑过之后，磨砂里映的还是没滑的那一版，看着就是「跟底下对不上」。
 * ③ 只画「与视野相交」的页，而且可以不止一页
 *    拖动到一半时屏幕上同时看得到两页。只画占多数的那一页，磨砂在分界处会映错内容。
 * ```
 *
 * 所以录制时的变换是「整页坐标系对齐到屏幕」再逐页摆位：
 *
 * ```
 *   translate(pager 在窗口的位置 - 本 View 在窗口的位置 - pager.scrollX/Y)
 *   每页再 translate(child.left - child.scrollX, child.top - child.scrollY)
 * ```
 *
 * 剩下唯一需要重录的情况就是**几何变了**（滚动、翻页、换尺寸、页面内部滚动）：子 View
 * 的位置是录进显示列表那一刻定下来的。判据见 [buildKey] —— 直接把「位置 + 各页滚动量」
 * 拼成一组整数逐帧比，不依赖任何回调是否送达（前两版都栽在回调上）。
 */
internal class Frosted(c: Context) : View(c) {

    /** 要模糊的那块背景（三页的翻页容器）。 */
    var backdrop: View? = null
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
                // 滚动（翻页、页面内竖滚）与重布局都要重录。这两个监听只是「早点叫醒」
                // 本 View 重画：真正判「要不要重录」的是 [buildKey] 的逐项比对，
                // 少收到一次回调也只是晚一帧，不会长期错位。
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

    /** 需要重录：几何变了 / 尺寸变了 / 刚设进来。 */
    private var dirty = true

    /** 录过至少一次，才敢直接画节点。 */
    private var recorded = false
    private var effectRadius = -1f

    /** 当前这一帧的「几何指纹」，以及上一次录进去的那一份。 */
    private var keyBuf = IntArray(24)
    private var keyLen = 0
    private var recKey = IntArray(24)
    private var recKeyLen = -1

    /** 上次报过哪几页（只在可见页集合变化时打一行日志）。 */
    private var loggedPages = ""

    /**
     * 录坏了几次、什么时候可以再试。
     *
     * 上一版是「连续失败 3 次就永久 `broken`，退回实色」—— 一次偶发异常会让磨砂在这一整
     * 次运行里再也不出现，而且完全没有恢复路径。改成退避重试：失败后歇一会儿再试，
     * 成功一次就把计数清零。
     */
    private var fails = 0
    private var retryAt = 0L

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
        backdrop?.removeOnLayoutChangeListener(layoutWatch)
    }

    override fun onDraw(canvas: Canvas) {
        val rr = pillRect()
        if (rr.width() <= 1f || rr.height() <= 1f) {
            return
        }
        val bd = backdrop
        val now = SystemClock.uptimeMillis()
        if (bd != null && canvas.isHardwareAccelerated && now >= retryAt) {
            syncEffect()
            buildKey(bd)
            if (dirty || !sameKey()) {
                record(bd)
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

    // ------------------------------------------------------------ 几何指纹

    private fun addKey(v: Int) {
        if (keyLen >= keyBuf.size) {
            keyBuf = keyBuf.copyOf(keyBuf.size * 2)
        }
        keyBuf[keyLen++] = v
    }

    /**
     * 把「录进去时用到的每一个几何量」拼成一组整数。
     *
     * 逐帧比，不依赖回调：前两版分别栽在「换页没触发重录」和「滚动没触发重录」上，
     * 而这两个信号都不保证送达（换页是平移、页面内竖滚是子视图自己滚）。
     * 只要这里多算一项、[record] 里就照着用同一项，两边不会走偏。
     */
    private fun buildKey(bd: View) {
        keyLen = 0
        getLocationInWindow(me)
        bd.getLocationInWindow(there)
        addKey(there[0] - me[0])
        addKey(there[1] - me[1])
        addKey(bd.scrollX)
        addKey(bd.scrollY)
        addKey(width)
        addKey(height)
        val pg = bd as? ViewGroup ?: return
        for (i in 0 until pg.childCount) {
            val ch = pg.getChildAt(i)
            if (ch.visibility != View.VISIBLE) {
                continue
            }
            addKey(i)
            addKey(ch.left)
            addKey(ch.top)
            addKey(ch.scrollX)
            addKey(ch.scrollY)
            addKey(ch.width)
            addKey(ch.height)
        }
    }

    private fun sameKey(): Boolean {
        if (recKeyLen != keyLen) {
            return false
        }
        for (i in 0 until keyLen) {
            if (recKey[i] != keyBuf[i]) {
                return false
            }
        }
        return true
    }

    private fun saveKey() {
        if (recKey.size < keyLen) {
            recKey = IntArray(keyBuf.size)
        }
        System.arraycopy(keyBuf, 0, recKey, 0, keyLen)
        recKeyLen = keyLen
    }

    // ------------------------------------------------------------ 录制

    /**
     * 重录显示列表。
     *
     * 三步都不能省，见类注释「坐标必须自己算」：
     * ① 减翻页容器的 scroll → 把当前视野搬到原点；
     * ② 只画与视野相交的页（拖动中断时是两页），每页按 `left - scrollX` 摆；
     * ③ 页自己的滚动量也减掉 —— `draw(Canvas)` 不管这个，上一版就是漏了这一步，
     *    页面滑过之后磨砂映的还是没滑的那一版。
     */
    private fun record(bd: View) {
        getLocationInWindow(me)
        bd.getLocationInWindow(there)
        val dx = there[0] - me[0] - bd.scrollX
        val dy = there[1] - me[1] - bd.scrollY
        try {
            node.setPosition(0, 0, width, height)
            val c = node.beginRecording()
            try {
                // 录制范围收到背板这一块：背板只有胶囊那么大，整页画进显示列表不但白录，
                // 模糊（作用于整个节点位图）也会跟着变贵。
                c.clipRect(0f, 0f, width.toFloat(), height.toFloat())
                c.translate(dx.toFloat(), dy.toFloat())
                val pg = bd as? ViewGroup
                if (pg == null) {
                    bd.draw(c)
                } else {
                    val shown = StringBuilder()
                    val left = bd.scrollX
                    val right = left + bd.width
                    for (i in 0 until pg.childCount) {
                        val ch = pg.getChildAt(i)
                        if (ch.visibility != View.VISIBLE || ch.right <= left || ch.left >= right) {
                            continue
                        }
                        val save = c.save()
                        c.translate(
                            (ch.left - ch.scrollX).toFloat(),
                            (ch.top - ch.scrollY).toFloat()
                        )
                        ch.draw(c)
                        c.restoreToCount(save)
                        if (shown.isNotEmpty()) {
                            shown.append(',')
                        }
                        shown.append(i)
                    }
                    if (shown.toString() != loggedPages) {
                        loggedPages = shown.toString()
                        AppLog.i(
                            "NAV", "Frosted: recording page(s) " + loggedPages + " of "
                                    + pg.childCount + " (scrollX=" + bd.scrollX
                                    + ", page scroll=" + pageScroll(pg, left, right) + ")"
                        )
                    }
                }
            } finally {
                // 无论成功失败都要收尾：节点停在「录制中」会让后面所有绘制崩掉
                node.endRecording()
            }
            saveKey()
            recorded = true
            dirty = false
            fails = 0
            retryAt = 0L
        } catch (t: Throwable) {
            onFail("record", t)
        }
    }

    /** 日志用：把视野里那几页各自的竖滚量拼成 `i:scrollY`。 */
    private fun pageScroll(pg: ViewGroup, left: Int, right: Int): String {
        val sb = StringBuilder()
        for (i in 0 until pg.childCount) {
            val ch = pg.getChildAt(i)
            if (ch.visibility != View.VISIBLE || ch.right <= left || ch.left >= right) {
                continue
            }
            if (sb.isNotEmpty()) {
                sb.append(',')
            }
            sb.append(i).append(':').append(ch.scrollY)
        }
        return sb.toString()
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
