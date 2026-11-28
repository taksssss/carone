package io.github.taksssss.carone

import android.content.Context
import android.view.View
import android.view.MotionEvent
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/**
 * 会换行的横向按钮组，用于投屏页顶部的调试按钮：放不下就换行，保证按钮全在屏幕上。
 * 从左到右排列，满了换行；[alignRight] = true 时每行整体右对齐。
 */
internal class FlowRow(c: Context) : ViewGroup(c) {

    /** 同行按钮间距（px）。 */
    var hGap = 0

    /** 行间距（px）。 */
    var vGap = 0

    /** 每行是否右对齐。 */
    var alignRight = true

    /** 整块最大宽度（px），0 = 不限；用于横屏时折成多行。 */
    var maxWidth = 0

    /** 热区向外扩的像素数：左右 [touchExpandX]、上下 [touchExpandY]；视觉不变、热区放大。 */
    var touchExpandX = 0
    var touchExpandY = 0

    /** 已抓住手势的按钮，直到抬起/取消只认它。 */
    private var grabbed: View? = null

    /** 按下命中按钮后抓住它，并把事件落到其中心，避免滑出热区卡在按下态。 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val g = grabbed
        if (g != null) {
            ev.setLocation(g.width / 2f, g.height / 2f)
            val handled = g.dispatchTouchEvent(ev)
            val a = ev.actionMasked
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                grabbed = null
            }
            return handled
        }
        if (touchExpandX > 0 || touchExpandY > 0) {
            val x = ev.x.toInt()
            val y = ev.y.toInt()
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                for (i in 0 until childCount) {
                    val c = getChildAt(i)
                    if (c.visibility != View.VISIBLE) {
                        continue
                    }
                    if (x >= c.left - touchExpandX && x < c.right + touchExpandX &&
                        y >= c.top - touchExpandY && y < c.bottom + touchExpandY
                    ) {
                        grabbed = c
                        ev.setLocation(c.width / 2f, c.height / 2f)
                        return c.dispatchTouchEvent(ev)
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 把可见子视图按宽度打包成行，返回每行个数。 */
    private fun pack(avail: Int): IntArray {
        val kids = visibleKids()
        val rows = ArrayList<Int>()
        var idx = 0
        while (idx < kids.size) {
            var rowW = 0
            var n = 0
            while (idx + n < kids.size) {
                val cw = kids[idx + n].measuredWidth
                val add = (if (n > 0) hGap else 0) + cw
                if (n > 0 && rowW + add > avail) {
                    break
                }
                rowW += add
                n++
            }
            if (n == 0) {
                n = 1      // 单个就比一行还宽：独占一行（measureChild 已经把它压到 avail）
            }
            rows.add(n)
            idx += n
        }
        return rows.toIntArray()
    }

    private fun visibleKids(): List<View> {
        val out = ArrayList<View>(childCount)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility != View.GONE) {
                out.add(c)
            }
        }
        return out
    }

    private fun availWidth(spec: Int): Int {
        val parent = if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE / 4
        } else {
            max(0, MeasureSpec.getSize(spec) - paddingLeft - paddingRight)
        }
        // 上限只用于提前换行，不压窄按钮。
        val cap = if (maxWidth > 0) maxWidth - paddingLeft - paddingRight else Int.MAX_VALUE
        return min(parent, cap)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val avail = availWidth(widthSpec)
        val kids = visibleKids()
        var maxW = 0
        for (k in kids) {
            // 高度尊重 LayoutParams，按 UNSPECIFIED 量会矮一截。
            val lpH = k.layoutParams?.height ?: LayoutParams.WRAP_CONTENT
            val hSpec = if (lpH >= 0) {
                MeasureSpec.makeMeasureSpec(lpH, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            }
            k.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST), hSpec)
        }
        val counts = pack(avail)

        var y = 0
        var maxH = 0
        var idx = 0
        for (n in counts) {
            var rowW = 0
            var rowH = 0
            for (i in 0 until n) {
                val k = kids[idx + i]
                rowW += (if (i > 0) hGap else 0) + k.measuredWidth
                rowH = max(rowH, k.measuredHeight)
            }
            maxW = max(maxW, rowW)
            if (y > 0) {
                y += vGap
            }
            y += rowH
            maxH = y
            idx += n
        }

        setMeasuredDimension(
            resolveSize(maxW + paddingLeft + paddingRight, widthSpec),
            resolveSize(maxH + paddingTop + paddingBottom, heightSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val avail = max(0, width - paddingLeft - paddingRight)
        val kids = visibleKids()
        val counts = pack(avail)

        var y = paddingTop
        var idx = 0
        for (n in counts) {
            var rowW = 0
            var rowH = 0
            for (i in 0 until n) {
                val k = kids[idx + i]
                rowW += (if (i > 0) hGap else 0) + k.measuredWidth
                rowH = max(rowH, k.measuredHeight)
            }
            var x = if (alignRight) paddingLeft + avail - rowW else paddingLeft
            for (i in 0 until n) {
                val k = kids[idx + i]
                if (i > 0) {
                    x += hGap
                }
                k.layout(x, y, x + k.measuredWidth, y + k.measuredHeight)
                x += k.measuredWidth
            }
            y += rowH + vGap
            idx += n
        }
    }
}
