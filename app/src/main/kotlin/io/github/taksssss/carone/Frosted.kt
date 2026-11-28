package io.github.taksssss.carone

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
 * 底栏磨砂背板：GPU 实时模糊（[RenderEffect]），不是抓图后逐帧重画。
 * 录 [BackdropBox] 的显示列表整块平移进来裁成胶囊；每帧现算，跟手无滞后。
 * 录制范围外扩 [padPx] 供模糊取样，画时裁回，避免边缘发暗。
 */
internal class Frosted(c: Context) : View(c) {

    /** 要模糊的背景；设置后滚动/布局变化只需重画本 View。 */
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
                // 滚动与重布局都要重画：顺手重录显示列表，防止个别 ROM 引用不实时生效。
                vt.addOnScrollChangedListener { markDirty() }
                vt.addOnGlobalLayoutListener { markDirty() }
            }
            markDirty()
        }

    /** 胶囊圆角（dp），与底栏全胶囊一致。 */
    var radiusDp = 28f

    /** 模糊半径（dp），COUI 默认 20。 */
    var blurDp = 20f

    /** 模糊后的饱和度（1 = 不变）；提一点才看得出是玻璃。 */
    var saturation = 1.4f

    /** 每边外扩的 px，供模糊取样。 */
    var padPx = 0

    /** 抓不到背景时的半透底色。 */
    var baseColor = 0xF2FFFFFF.toInt()

    /** 磨砂之上的半透色，决定玻璃偏色。 */
    var tint = 0x75FFFFFF

    /** 描边颜色（0 = 不画）；暗色下靠它拉轮廓。 */
    var borderColor = 0

    private val node = RenderNode("nav-frost")
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rrect = RectF()
    private val me = IntArray(2)
    private val there = IntArray(2)

    /** 按「高度 + 颜色」缓存渐变，避免每帧新建。 */
    private var tintShader: Shader? = null
    private var tintH = -1f
    private var tintColor = 0

    /** 需要重录显示列表。 */
    private var dirty = true

    /** 录过至少一次才敢直接画节点。 */
    private var recorded = false
    private var effectRadius = -1f

    /** 失败退避重试计数，成功清零。 */
    private var fails = 0
    private var retryAt = 0L

    private var logged = false

    private val layoutWatch = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> markDirty() }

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
        // 兜底底色：磨砂只是装饰，不能搞坏界面。
        val save = canvas.save()
        canvas.clipPath(pillPath(rr))
        canvas.drawColor(baseColor)
        canvas.restoreToCount(save)
        drawBorder(canvas, rr)
    }

    /** 胶囊位置：四周留 [padPx] 给模糊取样。 */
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

    /** 上亮下暗的竖渐变 tint，避免白卡背景糊完像实色板。 */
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
        // 先存边界：rr 可能是共享的 rrect，就地改会污染原值。
        val l = rr.left
        val t = rr.top
        val rt = rr.right
        val b = rr.bottom
        rrect.set(l + sw / 2f, t + sw / 2f, rt - sw / 2f, b - sw / 2f)
        canvas.drawRoundRect(rrect, r, r, strokePaint)
        rrect.set(l, t, rt, b)
    }

    /** 模糊挂在节点上，半径变了才重设；outer 提饱和、inner 模糊。 */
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

    /** 整块平移把背景显示列表搬进来；平移量是两 View 的窗口位置差，恒定。 */
    private fun record(src: BackdropBox) {
        getLocationInWindow(me)
        src.getLocationInWindow(there)
        val dx = there[0] - me[0]
        val dy = there[1] - me[1]
        try {
            node.setPosition(0, 0, width, height)
            val c = node.beginRecording()
            try {
                // 裁剪到背板范围，避免模糊整页变贵。
                c.clipRect(0f, 0f, width.toFloat(), height.toFloat())
                c.translate(dx.toFloat(), dy.toFloat())
                c.drawRenderNode(src.contentNode)
            } finally {
                // 必须收尾，否则节点停在录制中会让后续绘制崩掉。
                node.endRecording()
            }
            recorded = true
            dirty = false
            fails = 0
            retryAt = 0L
            if (!logged) {
                logged = true
                AppLog.i(
                    "NAV", "Frosted: live blur from BackdropBox (dx=" + dx + ", dy=" + dy
                            + ", pad=" + padPx + "px, blur=" + blurDp + "dp)"
                )
            }
        } catch (t: Throwable) {
            onFail("record", t)
        }
    }

    /** 失败退避重试，不永久放弃。 */
    private fun onFail(what: String, t: Throwable) {
        fails++
        // 前两次立刻重试，之后拉长到 2 秒免得刷日志。
        retryAt = SystemClock.uptimeMillis() + if (fails >= 3) 2000L else 250L
        if (fails <= 3) {
            AppLog.w("NAV", "Frosted " + what + " failed (" + fails + "): " + t.message)
        }
    }

    private companion object {
        /** 渐变上下缘透明度差（0..255）。 */
        const val TINT_SHEEN = 26
    }
}
