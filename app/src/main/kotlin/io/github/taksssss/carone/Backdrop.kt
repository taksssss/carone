package io.github.taksssss.carone

import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderNode
import android.widget.FrameLayout

/**
 * 磨砂背景副本容器：把子视图这一帧的绘制录进 RenderNode 显示列表，供磨砂层平移复用。
 * 录制走框架 dispatchDraw，显示列表与屏幕内容逐像素一致，无需手工算滚动偏移。
 * 约束：子视图不能含 SurfaceView / TextureView（不在显示列表里，会整块消失）。
 */
internal class BackdropBox(c: Context) : FrameLayout(c) {

    /** 当前这一帧的背景内容，引用它的磨砂层自动跟着变。 */
    val contentNode = RenderNode("nav-backdrop")

    /** 录制失败过的次数（只用来限流日志）。 */
    private var fails = 0

    override fun dispatchDraw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated || width <= 0 || height <= 0) {
            // 软件画布 / 未测量：直接画，磨砂层退回半透底色
            super.dispatchDraw(canvas)
            return
        }
        contentNode.setPosition(0, 0, width, height)
        val rec = try {
            contentNode.beginRecording()
        } catch (t: Throwable) {
            onFail(t)
            super.dispatchDraw(canvas)
            return
        }
        var ok = false
        try {
            super.dispatchDraw(rec)
            ok = true
        } catch (t: Throwable) {
            onFail(t)
        } finally {
            // 无论成败都要 endRecording，否则后续绘制全崩
            contentNode.endRecording()
        }
        if (ok) {
            canvas.drawRenderNode(contentNode)
        } else {
            super.dispatchDraw(canvas)
        }
    }

    private fun onFail(t: Throwable) {
        fails++
        if (fails <= 3) {
            AppLog.w("NAV", "Backdrop record failed (" + fails + "): " + t.message)
        }
    }
}
