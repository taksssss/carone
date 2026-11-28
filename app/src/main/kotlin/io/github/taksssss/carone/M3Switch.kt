package io.github.taksssss.carone

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import kotlin.math.roundToInt

/** Coui 风格手绘开关：50×30dp 轨道、24dp 拇指、180ms 动画；接口对齐 CompoundButton。 */
internal class M3Switch(c: Context) : View(c) {

    fun interface OnChecked {
        fun onChecked(v: M3Switch, checked: Boolean)
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRect = RectF()
    private val argb = ArgbEvaluator()

    private val density = c.resources.displayMetrics.density
    private val trackW = TRACK_W_DP * density
    private val trackH = TRACK_H_DP * density
    private val thumb = THUMB_DP * density

    private var checked = false

    /** 0 = 关，1 = 开（动画期间是中间值）。 */
    private var progress = 0f
    private var listener: OnChecked? = null
    private var anim: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // 高度只取轨道高度；48dp 可点范围由整行提供。
        val w = resolveSize((trackW + 8 * density).roundToInt(), widthSpec)
        val h = resolveSize(trackH.toInt(), heightSpec)
        setMeasuredDimension(w, h)
    }

    fun isChecked(): Boolean = checked

    fun setChecked(v: Boolean) {
        setChecked(v, true)
    }

    /**
     * @param notify 回填界面时传 false，避免刷新被当成主动修改
     */
    fun setChecked(v: Boolean, notify: Boolean) {
        if (checked == v) {
            if (progress != (if (v) 1f else 0f) && anim == null) {
                progress = if (v) 1f else 0f
                invalidate()
            }
            return
        }
        checked = v
        if (width == 0) {
            // 未上屏时直接到位，避免开屏自动拨动。
            progress = if (v) 1f else 0f
            invalidate()
        } else {
            animateTo(if (v) 1f else 0f)
        }
        if (notify) {
            listener?.onChecked(this, v)
        }
    }

    fun setOnCheckedChange(l: OnChecked?) {
        listener = l
    }

    private fun animateTo(target: Float) {
        anim?.cancel()
        val a = ValueAnimator.ofFloat(progress, target)
        anim = a
        a.duration = ANIM_MS.toLong()
        a.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        a.addUpdateListener { va ->
            progress = va.animatedValue as Float
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                anim = null
            }
        })
        a.start()
    }

    override fun performClick(): Boolean {
        super.performClick()
        setChecked(!checked)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val p = progress
        val h = trackH
        val cx = width / 2f
        val cy = height / 2f

        trackRect.set(cx - trackW / 2f, cy - h / 2f, cx + trackW / 2f, cy + h / 2f)

        trackPaint.style = Paint.Style.FILL
        trackPaint.color = lerp(Ui.TRACK_OFF, Ui.SWITCH_ON, p)
        val radius = h / 2f
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        val pad = 3f * density
        val thumbCx = trackRect.left + pad + thumb / 2f +
            (trackRect.width() - 2 * pad - thumb) * p
        thumbPaint.style = Paint.Style.FILL
        thumbPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(thumbCx, cy, thumb / 2f, thumbPaint)
    }

    private fun lerp(from: Int, to: Int, t: Float): Int =
        argb.evaluate(t, from, to) as Int

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        // 让读屏识别为可勾选开关，而非普通按钮。
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = checked
        info.text = contentDescription
    }

    private companion object {
        const val TRACK_W_DP = 50
        const val TRACK_H_DP = 30
        const val THUMB_DP = 24
        const val ANIM_MS = 180
    }
}
