package com.taksss.carlinkmonitor

import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 横向翻页容器 —— 三页（首页 / 设置 / 关于）的骨架。
 *
 * ## 为什么不用 ViewPager2
 * 这个 APK 没有 Gradle、没有 androidx 依赖（见 build.sh：kotlinc + d8 直接出包），
 * 引不进 `androidx.viewpager2`。所以要自己写一个：**只做 ViewPager 最核心的那部分**
 * —— 子视图并排、跟手拖、
 * 甩动、落页吸附。不做好看的插值器、不做什么变换特效，那都是花活。
 *
 * ## 与"点击底栏"的关系
 * 点击和滑动最终都走 [animateTo]，同一条 260ms 曲线 —— 手感必须一致，
 * 否则用户点一下和滑一下是两种动画，很割裂。
 *
 * ## 与"预测式返回"的关系
 * 返回手势的进度由 [backProgress] 直接写成 scrollX，取消时 [settleBack] 弹回，
 * 确认时 [animateTo] 收尾。三条路共用同一套位移，返回动画和手动滑动天然一致。
 *
 * ## 触摸的取舍
 * 页面里是 ScrollView（竖滚）。方向判断只有一次机会：
 * 横移超过 slop 且**大于**竖移才抢，否则整次手势让给子视图（[declined]）。
 * 一旦判成纵向就不再翻案 —— 中途改主意比一开始判对更让人烦。
 *
 * 约束：只能放在 MATCH_PARENT 的位置用（子页按容器宽高测量）。
 */
internal class Pager(c: Context) : ViewGroup(c) {

    interface Listener {
        /** 某一页落定（拖动/甩动/点击/返回，四条路都走这里）。 */
        fun onPageSettled(i: Int)

        /**
         * 滚动位置（单位：页，浮点）。手指拖、落页补间、预测式返回都走这里 ——
         * 底栏指示器靠它跟手平移（点底栏也有动画，因为 animateTo 每帧
         * 都 scrollTo）。
         */
        fun onPageScrolled(pos: Float) {}
    }

    /** 落页补间的时长（ms）—— 点击、甩动、返回确认共用。 */
    private val settleMs = 260L

    /** 落页曲线：M3 的 "emphasized decelerate"，起步快、收尾稳。 */
    private val curve = PathInterpolator(0.2f, 0f, 0f, 1f)

    var listener: Listener? = null

    /** 当前停在第几页（拖动途中不变，落定才变）。 */
    var page = 0
        private set

    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private val minFling = ViewConfiguration.get(c).scaledMinimumFlingVelocity

    private var downX = 0f
    private var downY = 0f
    private var dragBase = 0f      // 上手时的 scrollX
    private var dragging = false
    private var declined = false   // 这次手势已经让给竖滚/子视图
    private var vel: VelocityTracker? = null
    private var settle: ValueAnimator? = null

    /** 一页宽（px）。0 表示还没量过。 */
    fun pageWidth(): Int = width

    /** 总页数。 */
    fun pageCount(): Int = childCount

    /**
     * 直接落到某一页。
     *
     * @param animate false = 不带动画（从投屏页回来、旋转之后归位用）
     */
    fun setPage(i: Int, animate: Boolean) {
        val n = childCount
        if (n == 0) {
            return
        }
        val t = i.coerceIn(0, n - 1)
        if (t == page && scrollX == t * width) {
            return
        }
        if (!animate) {
            settle?.cancel()
            scrollTo(t * width, 0)
            if (t != page) {
                page = t
                listener?.onPageSettled(t)
            }
        } else {
            animateTo(t)
        }
    }

    /** 带动画滑到某一页（点击底栏 / 返回确认 / 甩动都走这里）。 */
    fun animateTo(i: Int) {
        val n = childCount
        if (n == 0 || width == 0) {
            return
        }
        val t = i.coerceIn(0, n - 1)
        settle?.cancel()
        val from = scrollX.toFloat()
        val to = t * width.toFloat()
        if (from == to) {
            if (t != page) {
                page = t
                listener?.onPageSettled(t)
            }
            return
        }
        settle = ValueAnimator.ofFloat(from, to).apply {
            duration = settleMs
            interpolator = curve
            addUpdateListener {
                val x = (it.animatedValue as Float).roundToInt()
                if (x != scrollX) {
                    scrollTo(x, 0)
                }
            }
            doOnEnd {
                if (t != page) {
                    page = t
                    listener?.onPageSettled(t)
                }
            }
            start()
        }
    }

    /** 预测式返回：进度 0..1 直接映射成 scrollX（不带动画，跟着手指）。 */
    fun backProgress(p: Float) {
        if (width == 0) {
            return
        }
        val q = p.coerceIn(0f, 1f)
        val x = (page * width * (1f - q)).roundToInt()
        if (x != scrollX) {
            scrollTo(x, 0)
        }
    }

    /** 预测式返回被取消：弹回当前页。 */
    fun settleBack() {
        animateTo(page)
    }

    /** 掐掉正在跑的落页补间（上手 / 返回手势开始时要先掐）。 */
    fun cancelSettle() {
        settle?.cancel()
    }

    // ------------------------------------------------------------ 测量 / 布局

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        val cw = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        val ch = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i).measure(cw, ch)
        }
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.layout(i * w, 0, i * w + w, h)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        // 横竖一换页宽就变了：把偏移按新宽度归位，否则会停在一页的中间
        if (w > 0 && ow > 0) {
            scrollTo(page * w, 0)
        }
    }

    /**
     * scrollX 一变就往外报一次浮点页位。
     *
     * 手指拖 / 落页补间 / 预测式返回三条路最终都落在 [scrollTo] 上，
     * 所以在这一个点转发就全覆盖 —— 不需要在 animateTo 里再插回调。
     */
    override fun onScrollChanged(x: Int, y: Int, oldx: Int, oldy: Int) {
        super.onScrollChanged(x, y, oldx, oldy)
        if (width > 0 && x != oldx) {
            listener?.onPageScrolled(x.toFloat() / width)
        }
    }

    // ------------------------------------------------------------ 触摸

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settle?.cancel()
                vel?.recycle()
                vel = VelocityTracker.obtain()
                downX = ev.x
                downY = ev.y
                dragBase = scrollX.toFloat()
                dragging = false
                declined = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (declined) {
                    return false
                }
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!dragging && abs(dx) > slop && abs(dx) > abs(dy)) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    vel?.addMovement(ev)
                    return true
                }
                if (!dragging && abs(dy) > slop) {
                    // 竖移先过线：整次手势归竖滚，后面再看也不再翻案
                    declined = true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vel?.recycle()
                vel = null
                if (dragging) {
                    dragging = false
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settle?.cancel()
                vel?.recycle()
                vel = VelocityTracker.obtain()
                downX = ev.x
                downY = ev.y
                dragBase = scrollX.toFloat()
                dragging = false
                declined = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dx) > slop && abs(dx) > abs(dy)) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    } else {
                        return true
                    }
                }
                vel?.addMovement(ev)
                val max = ((childCount - 1) * width).toFloat()
                val x = (dragBase - (ev.x - downX)).coerceIn(0f, max)
                scrollTo(x.roundToInt(), 0)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    vel?.addMovement(ev)
                    vel?.computeCurrentVelocity(1000)
                    val vx = vel?.xVelocity ?: 0f
                    val n = childCount
                    val target = when {
                        abs(vx) > minFling ->
                            if (vx < 0f) (page + 1).coerceAtMost(n - 1)
                            else (page - 1).coerceAtLeast(0)
                        else -> ((scrollX + width / 2f) / width).roundToInt()
                            .coerceIn(0, n - 1)
                    }
                    animateTo(target)
                }
                vel?.recycle()
                vel = null
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    // 中途被上层掐断（比如来了电话）：吸附到最近一页，不停在半路
                    val n = childCount
                    animateTo(((scrollX + width / 2f) / width).roundToInt().coerceIn(0, n - 1))
                }
                vel?.recycle()
                vel = null
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        settle?.cancel()
        vel?.recycle()
        vel = null
        super.onDetachedFromWindow()
    }
}

/**
 * ValueAnimator 的结束回调（framework 没有 withEndAction，自己补一个）。
 *
 * 必须区分「正常结束」和「被 cancel」：cancel 之后系统也会调一次 onAnimationEnd，
 * 不区分的话，落页补间被掐断的那一次会把错误的页码报出去。
 */
private fun ValueAnimator.doOnEnd(body: () -> Unit) {
    var cancelled = false
    addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationCancel(animation: android.animation.Animator) {
            cancelled = true
        }

        override fun onAnimationEnd(animation: android.animation.Animator) {
            if (!cancelled) {
                body()
            }
        }
    })
}
