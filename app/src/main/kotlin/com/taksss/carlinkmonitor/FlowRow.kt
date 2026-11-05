package com.taksss.carlinkmonitor

import android.content.Context
import android.view.View
import android.view.MotionEvent
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/**
 * 会换行的横向按钮组 —— 投屏页顶部那排调试按钮用它。
 *
 * **为什么不用 `HorizontalScrollView`**：横向滚动逻辑上「放不下可以滑」，但初始停在
 * 最左边，实际观感是**右边被裁掉** —— 第一屏只能看到前几个按钮，
 * 「去 Car+ / 解码 / 显示 / 重连」，后面那六个（含「退出」）在屏幕外，
 * 既看不出来能滑，也不知道还有。竖屏 360dp 放十个按钮必然放不下，所以换成
 * **放不下就换行**：两行、三行都行，但十个按钮全都在屏幕上。
 *
 * 排法：从左到右、满了换到下一行；[alignRight] = true 时每一行整体右对齐
 * （这一排按钮本来就该靠在右上角，右对齐让右边缘整齐）。
 */
internal class FlowRow(c: Context) : ViewGroup(c) {

    /** 同一行里两个按钮之间的间距（px）。 */
    var hGap = 0

    /** 行与行之间的间距（px）。 */
    var vGap = 0

    /** 每一行是否右对齐。 */
    var alignRight = true

    /**
     * 整块的最大宽度（px）。0 = 不限（跟随父容器）。
     *
     * 为什么要限：横屏时屏宽 800+dp，九个按钮排成**一整行贯过去**，看着像一条横幅，
     * 而不是「角落里的一叠按钮」。限宽之后它会折成两三行，缩成右上角的一块。
     * 竖屏（360dp）本来就没到这个上限，等于不生效 —— 那边仍然是「能排多少排多少」。
     */
    var maxWidth = 0

    /**
     * 热区向外扩出的像素数：左右 [touchExpandX]、上下 [touchExpandY]。
     *
     * 规范 R6.5 要求可点区不小于 48dp，而这些按钮是盖在画面上的浮层，
     * 视觉高度只有 34dp（做太高会挡住画面）。所以**视觉不变、热区放大**：
     * 调试栏给的缝是「上下 12dp、左右 14dp」，于是上下各扩 7dp、左右各扩 5dp，
     * 34+14 = 48 达标，同时两份热区刚好把缝铺满、不重叠。
     *
     * 为什么不用系统的 `TouchDelegate`：它的公开构造一次只带一个矩形 + 一个目标，
     * 九个按钮要九个热区，而 `addHitRect` 在公开 SDK 里是 @hide。自己做反而更直接。
     */
    var touchExpandX = 0
    var touchExpandY = 0

    /** 已经被某个按钮「抓住」的手势 —— 抓住之后只认它，直到抬起或取消。 */
    private var grabbed: View? = null

    /**
     * 按下时找命中的按钮：命中就记住它，并把事件落到它的中心点。
     *
     * 落中心点和系统 TouchDelegate 的做法一致 —— 按钮只关心「有没有被点」，
     * 不关心落在自个儿身上哪儿。抓住之后中途滑出热区也不会丢手势，
     * 否则按钮会一直停在按下状态（这是 TouchDelegate 自己也要处理的坑）。
     */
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

    /** 把可见子视图按宽度打包成行，返回「每行几个」。 */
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
        // 上限只用来「提前换行」，不会把按钮压窄 —— 按钮本身还是按自己的自然宽度量。
        val cap = if (maxWidth > 0) maxWidth - paddingLeft - paddingRight else Int.MAX_VALUE
        return min(parent, cap)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val avail = availWidth(widthSpec)
        val kids = visibleKids()
        var maxW = 0
        for (k in kids) {
            // 高度必须尊重 LayoutParams：这些按钮的高度是调用方给的 34dp，
            // 直接按 UNSPECIFIED 量会量成「文字本来就多高」——按钮会矮一截。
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
