package com.taksss.carlinkmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.view.View
import kotlin.math.max

/**
 * 底栏的磨砂背板 —— **GPU 实时模糊**，不是抓图后逐帧重画。
 *
 * 做法照 COUI 的 `coui-blur`（`layerBackdrop` + `textureBlur`）：把身下的内容录成一张
 * 显示列表，挂一个 [RenderEffect] 的模糊上去，画的时候裁成胶囊。整条链路都在 GPU：
 *
 * ```
 *   beginRecording() → 把 Pager 画进来 → endRecording() → setRenderEffect(blur)
 *   画的时候：clipPath(胶囊) → drawRenderNode(node) → 盖一层 tint → 描边
 * ```
 *
 * 三个关键点在「录进去的是什么」：
 *
 * 1. **录的是引用，不是像素**。`pager.draw(canvas)` 走的是 View 树的硬件路径，录进
 *    显示列表的是各个子 View 的 RenderNode **引用**（不是一个位图）。所以背板内容
 *    一变（列表滚动、文字刷新、切页），这张显示列表不用重录，画的时候自然是新的。
 * 2. **模糊每帧现算**。`RenderEffect` 挂在节点上，每次绘制都重新作用于当前内容 ——
 *    滚动时磨砂是跟手的，没有「抓一次用 400ms」那种滞后感。
 * 3. **本 View 比胶囊大一圈**（[padPx]）。模糊在取样够不到真实像素时会往边缘拉色
 *    （CLAMP），落在胶囊边上就是一圈发暗的光晕；所以录的范围往外扩 [padPx]，画的时候
 *    再裁回胶囊 —— 边上用的是真实内容，不会有光圈。
 *
 * 唯一需要重录的情况是**几何变了**（滚动、换页、换尺寸）：子 View 的位置是录进显示
 * 列表的那一刻定下来的，内容不必重录、位置必须。这些时机由 [markDirty] 打点。
 *
 * 模糊拿不到时（软件画布、设备不支持）退回半透底色，不会露白。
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
                // 滚动 / 翻页改的是「子 View 的位置」，而位置是录进显示列表那一刻定下的，
                // 所以这两个信号要重录；内容本身的刷新不需要（录进去的是节点引用）。
                vt.addOnScrollChangedListener { markDirty() }
                vt.addOnGlobalLayoutListener { markDirty() }
            }
            markDirty()
        }

    /** 胶囊圆角（dp），与底栏的全胶囊一致。 */
    var radiusDp = 28f

    /** 模糊半径（dp）。COUI 的默认值是 20。 */
    var blurDp = 20f

    /** 本 View 比胶囊每边各大出多少 px —— 留给模糊取样，见类注释第 3 条。 */
    var padPx = 0

    /** 抓不到背景时铺的底色（半透）。 */
    var baseColor = 0xF2FFFFFF.toInt()

    /** 磨砂之上盖的一层半透色，决定玻璃的偏色。 */
    var tint = 0x91FFFFFF.toInt()

    /** 一圈描边（0 = 不画）。暗色下投影落在纯黑上等于没有，全靠它拉出轮廓。 */
    var borderColor = 0

    private val node = RenderNode("nav-frost")
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val rrect = RectF()
    private val me = IntArray(2)
    private val there = IntArray(2)

    /** 需要重录：几何变了 / 尺寸变了 / 刚设进来。 */
    private var dirty = true

    /** 录过至少一次、且没坏掉，才敢直接画节点。 */
    private var recorded = false
    private var broken = false
    private var fails = 0
    private var effectRadius = -1f
    private var recDX = Int.MIN_VALUE
    private var recDY = Int.MIN_VALUE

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
        if (bd != null && !broken && canvas.isHardwareAccelerated) {
            syncEffect()
            if (dirty || moved(bd)) {
                record(bd)
            }
            if (recorded && !broken && drawBlur(canvas, rr)) {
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
            canvas.drawColor(tint)
            return true
        } catch (t: Throwable) {
            broken = true
            AppLog.w("NAV", "Frosted blur failed, falling back to a flat tint: " + t.message)
            return false
        } finally {
            canvas.restoreToCount(save)
        }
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

    /** 模糊半径换算成像素后挂到节点上；半径变了要重录（节点属性与内容无关，但省事）。 */
    private fun syncEffect() {
        val r = Ui.dp(context, blurDp).toFloat()
        if (r == effectRadius) {
            return
        }
        effectRadius = r
        try {
            node.setRenderEffect(
                if (r <= 0f) null else RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
            )
        } catch (t: Throwable) {
            broken = true
            AppLog.w("NAV", "Frosted: no RenderEffect support: " + t.message)
        }
    }

    /** 背景在窗口里挪过位置（换页、布局变化）就得重录：位置是录进显示列表的。 */
    private fun moved(bd: View): Boolean {
        getLocationInWindow(me)
        bd.getLocationInWindow(there)
        return there[0] - me[0] != recDX || there[1] - me[1] != recDY
    }

    /**
     * 重录显示列表。
     *
     * `bd.draw(c)` 走的是 View 的硬件路径，录进去的是子 View 的节点引用 —— 所以之后
     * 内容怎么变都不用再录，只有位置/尺寸变了才需要这一趟。
     */
    private fun record(bd: View) {
        getLocationInWindow(me)
        bd.getLocationInWindow(there)
        val dx = there[0] - me[0]
        val dy = there[1] - me[1]
        try {
            node.setPosition(0, 0, width, height)
            val c = node.beginRecording()
            try {
                c.translate(dx.toFloat(), dy.toFloat())
                bd.draw(c)
            } finally {
                // 无论成功失败都要收尾：节点停在「录制中」会让后面所有绘制崩掉
                node.endRecording()
            }
            recDX = dx
            recDY = dy
            recorded = true
            dirty = false
        } catch (t: Throwable) {
            fails++
            AppLog.w("NAV", "Frosted record failed (" + fails + "): " + t.message)
            if (fails >= 3) {
                broken = true
            }
        }
    }
}
