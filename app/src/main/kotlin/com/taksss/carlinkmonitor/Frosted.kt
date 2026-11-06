package com.taksss.carlinkmonitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.max

/**
 * 底栏的磨砂背板 —— 「半透磨砂」真正落地的那一块。
 *
 * 系统没有给第三方应用「模糊背后的内容」的能力（`Window.setBackgroundBlurRadius`
 * 模糊的是整个窗口之外，`RenderEffect` 模糊的是**自己**的内容），所以只能自己抓：
 *
 * ```
 *   1. 把胶囊正下方那一块从 [backdrop] 上抓下来，画进一张 1/6 的小图（缩放后绘制，成本很低）
 *   2. 在这张小图上做两趟盒式模糊（145×28 像素，亚毫秒）
 *   3. 放大铺回胶囊，再盖一层 [tint] —— 看上去就是磨砂玻璃
 * ```
 *
 * 和 0.1.4 被撤掉的那版自绘玻璃的区别在两处，也是当时「滚动时糊成一片」的两个原因：
 * - **不做逐帧全量重绘**：只在 `dirty`（背后滚动了 / 换页了）或久了（[STALE_MS]）才重抓，
 *   且两次之间至少隔 [MIN_GAP_MS] —— 抓一次 1/6 的小图比每帧重绘整个页面便宜得多
 * - **裁到胶囊范围内**：`clipRect` 之后 ViewGroup 会把不相交的子视图快速跳过，
 *   绘制量只和「压在线下面那几行」有关，不是整页
 *
 * 抓不到（还没布局、页面不可见）时画 [baseColor] 兜底，看起来仍然是半透的底色。
 */
internal class Frosted(c: Context) : View(c) {

    /** 抓取对象（三页的翻页容器）。设进来时会挂上滚动监听。 */
    var backdrop: View? = null
        set(v) {
            field = v
            hook()
        }

    /** 胶囊圆角（dp），与底栏的全胶囊一致。 */
    var radiusDp = 24f

    /** 降采样倍数：6 表示 1/6 分辨率。越小越省、越糊。 */
    var scale = 6

    /** 小图上的模糊半径（px）。5 在小图里约等于原图 30px ≈ 8dp 的模糊。 */
    var blurRadius = 5

    /** 抓不到时铺的底色（半透）。 */
    var baseColor = 0xF2FFFFFF.toInt()

    /** 磨砂之上再盖的一层半透色，决定「玻璃的偏色」。 */
    var tint = 0x59FFFFFF

    /** 一圈描边（0 = 不画）。暗色下投影落在纯黑上等于没有，全靠它拉出轮廓。 */
    var borderColor = 0

    private var bmp: Bitmap? = null
    private var pixels: IntArray? = null
    private var scratch: IntArray? = null
    private var dirty = true
    private var lastAt = 0L
    private var hooked: View? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val rrect = RectF()
    private val dst = Rect()

    /** 背后的内容变了（滚动 / 换页）—— 下一帧重抓。 */
    fun markDirty() {
        dirty = true
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        hook()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        dirty = true
    }

    private fun hook() {
        val bd = backdrop ?: return
        if (hooked === bd) {
            return
        }
        hooked = bd
        // 页面滚动不会 invalidate 到我们这块（damage 区域不同），所以主动记一笔
        bd.viewTreeObserver.addOnScrollChangedListener { markDirty() }
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val stale = now - lastAt >= STALE_MS
        if (width > 0 && height > 0 && (dirty || stale) && now - lastAt >= MIN_GAP_MS) {
            dirty = false
            lastAt = now
            capture()
        }
        val b = bmp
        if (b == null) {
            canvas.drawColor(baseColor)
            return
        }
        // 圆角裁掉四角：胶囊是全圆角，方形的位图不裁会在两端露出直角
        val r = Ui.dp(context, radiusDp).toFloat()
        rrect.set(0f, 0f, width.toFloat(), height.toFloat())
        path.reset()
        path.addRoundRect(rrect, r, r, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(path)
        dst.set(0, 0, width, height)
        canvas.drawBitmap(b, null, dst, paint)
        canvas.drawColor(tint)
        canvas.restoreToCount(save)
        // 描边画在裁剪之外：胶囊边缘那半圈不能被自己的 clip 切掉
        if (borderColor != 0) {
            val sw = max(1f, Ui.dp(context, 1f).toFloat())
            strokePaint.color = borderColor
            strokePaint.strokeWidth = sw
            rrect.inset(sw / 2f, sw / 2f)
            canvas.drawRoundRect(rrect, r - sw / 2f, r - sw / 2f, strokePaint)
        }
    }

    /** 抓一次背景：缩放画进小图 → 盒式模糊。 */
    private fun capture() {
        val bd = backdrop ?: return
        if (!bd.isShown || bd.width <= 0 || bd.height <= 0) {
            return
        }
        val w = width
        val h = height
        val sw = max(12, w / scale)
        val sh = max(8, h / scale)
        var b = bmp
        if (b == null || b.width != sw || b.height != sh) {
            b = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            bmp = b
            pixels = IntArray(sw * sh)
            scratch = IntArray(sw * sh)
        }
        val out = pixels ?: return
        val tmp = scratch ?: return
        try {
            val c = Canvas(b)
            // 先铺底色再画背景：小图是不透明的，后面只算 RGB 就够了
            c.drawColor(baseColor)
            val me = IntArray(2)
            getLocationInWindow(me)
            val there = IntArray(2)
            bd.getLocationInWindow(there)
            val dx = (me[0] - there[0]).toFloat()
            val dy = (me[1] - there[1]).toFloat()
            c.scale(sw.toFloat() / w, sh.toFloat() / h)
            c.translate(-dx, -dy)
            c.clipRect(dx, dy, dx + w, dy + h)
            bd.draw(c)
            b.getPixels(out, 0, sw, 0, 0, sw, sh)
            if (blurRadius > 0) {
                boxBlur(out, tmp, sw, sh, blurRadius)
            }
            b.setPixels(out, 0, sw, 0, 0, sw, sh)
        } catch (e: Throwable) {
            // 抓不到就继续用上一张（或底色）：磨砂只是装饰，不能因为它崩掉界面
            AppLog.w("NAV", "Frosted capture failed: " + e.message)
        }
    }

    companion object {
        /** 两次抓取的最小间隔（ms）：≈30fps，滚动时够顺、不至于每帧都抓。 */
        private const val MIN_GAP_MS = 32L

        /** 多久没抓过就补一次：页面里没有滚动但内容变了（状态文字刷新）也能跟上。 */
        private const val STALE_MS = 400L

        /**
         * 两趟可分离盒式模糊（横一趟、竖一趟），等价于半径更大的近似高斯。
         *
         * 只算 RGB、A 直接给 255：小图是先铺底色再画背景的，本来就不透明。
         */
        private fun boxBlur(px: IntArray, tmp: IntArray, w: Int, h: Int, r: Int) {
            val d = 2 * r + 1
            // 横向
            for (y in 0 until h) {
                val row = y * w
                var sr = 0
                var sg = 0
                var sb = 0
                for (i in -r..r) {
                    val p = px[row + i.coerceIn(0, w - 1)]
                    sr += p ushr 16 and 0xFF
                    sg += p ushr 8 and 0xFF
                    sb += p and 0xFF
                }
                for (x in 0 until w) {
                    tmp[row + x] = (0xFF shl 24) or (sr / d shl 16) or (sg / d shl 8) or (sb / d)
                    val out = px[row + (x - r).coerceIn(0, w - 1)]
                    val inn = px[row + (x + r + 1).coerceIn(0, w - 1)]
                    sr += (inn ushr 16 and 0xFF) - (out ushr 16 and 0xFF)
                    sg += (inn ushr 8 and 0xFF) - (out ushr 8 and 0xFF)
                    sb += (inn and 0xFF) - (out and 0xFF)
                }
            }
            // 纵向
            for (x in 0 until w) {
                var sr = 0
                var sg = 0
                var sb = 0
                for (i in -r..r) {
                    val p = tmp[i.coerceIn(0, h - 1) * w + x]
                    sr += p ushr 16 and 0xFF
                    sg += p ushr 8 and 0xFF
                    sb += p and 0xFF
                }
                for (y in 0 until h) {
                    px[y * w + x] = (0xFF shl 24) or (sr / d shl 16) or (sg / d shl 8) or (sb / d)
                    val out = tmp[(y - r).coerceIn(0, h - 1) * w + x]
                    val inn = tmp[(y + r + 1).coerceIn(0, h - 1) * w + x]
                    sr += (inn ushr 16 and 0xFF) - (out ushr 16 and 0xFF)
                    sg += (inn ushr 8 and 0xFF) - (out ushr 8 and 0xFF)
                    sb += (inn and 0xFF) - (out and 0xFF)
                }
            }
        }
    }
}
