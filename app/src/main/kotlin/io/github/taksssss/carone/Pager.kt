package io.github.taksssss.carone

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
 * 横向翻页容器：三页（首页/设置/关于）并排、跟手拖、甩动吸附。
 * 点击/甩动/预测式返回共用同一条 260ms 曲线与同一套 scrollX 位移。
 * 只能放在 MATCH_PARENT 位置使用（子页按容器宽高测量）。
 */
internal class Pager(c: Context) : ViewGroup(c) {

    interface Listener {
        /** 页面落定回调。 */
        fun onPageSettled(i: Int)

        /** @param pos 浮点页位，供底栏指示器跟手平移。 */
        fun onPageScrolled(pos: Float) {}
    }

    /** 落页时长（ms），点击/甩动/返回共用。 */
    private val settleMs = 260L

    /** M3 emphasized decelerate 曲线。 */
    private val curve = PathInterpolator(0.2f, 0f, 0f, 1f)

    var listener: Listener? = null

    /** 当前页；拖动途中不变，落定才变。 */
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

    /** 一页宽（px），0 表示还没量过。 */
    fun pageWidth(): Int = width

    fun pageCount(): Int = childCount

    /** @param animate false 为无动画归位（投屏返回、旋转后）。 */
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

    /** 预测式返回：进度 0..1 直接映射 scrollX，跟手无动画。 */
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

    fun settleBack() {
        animateTo(page)
    }

    /** 掐掉正在跑的落页补间（上手/返回手势开始时先掐）。 */
    fun cancelSettle() {
        settle?.cancel()
    }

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
        // 页宽变化后按新宽度归位，避免停在半页。
        if (w > 0 && ow > 0) {
            scrollTo(page * w, 0)
        }
    }

    /** scrollX 变化时上报浮点页位；拖动/补间/返回都经 [scrollTo]。 */
    override fun onScrollChanged(x: Int, y: Int, oldx: Int, oldy: Int) {
        super.onScrollChanged(x, y, oldx, oldy)
        if (width > 0 && x != oldx) {
            listener?.onPageScrolled(x.toFloat() / width)
        }
    }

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
                    // 竖移先过线就让给竖滚，不再翻案。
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
                    // 被上层掐断时吸附到最近页，不停在半路。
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

/** 结束回调；cancel 也会触发 onAnimationEnd，需区分，避免误报页码。 */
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
