package com.taksss.carlinkmonitor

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

/**
 * Coui 开关 —— 手绘的那一个（ColorOS 的造型）。
 *
 * 为什么不直接用 `android.widget.Switch`：那是 **M2** 的造型（细轨道 + 直角内缩），
 * 和 Coui / 参考应用里的开关完全是两个物种（这个 APK 没有 `res/` 目录可用，
 * 见 build.sh，拿不到系统控件主题），所以照着截图量出来的几何画一个：
 *
 * ```
 * 轨道   50 × 30dp，圆角 = 高的一半
 *       关 = #D9DADC（暗色 #3A3A3A）实心，**没有描边**
 *       开 = #0080FF（截面实测值，比图标蓝亮一档）
 * 拇指   恒为 24dp 白色圆，两侧各留 3dp
 * 动画   180ms，cubic-bezier(0.2, 0, 0, 1)；颜色与位置一起插值
 * ```
 *
 * 对外接口刻意和 `CompoundButton` 一致（`isChecked` / `setChecked` /
 * `setOnCheckedChange`），这样两页界面里原来的回调一行都不用改。
 */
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
        // 高度 = 轨道高度（30dp），**不再补到 48dp**。
        //
        // 0.1.1~0.1.4 这里把测量高度硬撑到 48（「触摸区至少 48dp」），结果是每个
        // 开关行比别人高出 18dp：56dp 的普通行 + 48dp 的开关 = 一行 72dp，
        // 一页里大半是开关行，撑高 16dp 会让整页看着「每一行都很胖」。
        // 48dp 的可点范围由**整行**提供（[com.taksss.carlinkmonitor.Ui.switchRow]
        // 里 `row.setOnClickListener { sw.performClick() }`，行本身 56dp 高）。
        val w = resolveSize((trackW + 8 * density).roundToInt(), widthSpec)
        val h = resolveSize(trackH.toInt(), heightSpec)
        setMeasuredDimension(w, h)
    }

    fun isChecked(): Boolean = checked

    fun setChecked(v: Boolean) {
        setChecked(v, true)
    }

    /**
     * @param notify 是否回调监听器。回填界面状态时要传 false，否则
     *               「刷新界面」会被当成「用户改了设置」，绕成一个圈。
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
            // 还没上屏（第一次构造时回填设置）：直接到位，别让页面一打开就自己「拨」一下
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

        // 轨道：关 = 实心灰，开 = 实心蓝；Coui 的关态不描边
        trackPaint.style = Paint.Style.FILL
        trackPaint.color = lerp(Ui.TRACK_OFF, Ui.SWITCH_ON, p)
        val radius = h / 2f
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        // 拇指：恒为白色圆，从左 3dp 挪到右 3dp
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
        // 无障碍要认得出「这是个开关、现在是开还是关」，否则读屏只会念一句「按钮」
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
