package com.taksss.carlinkmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderNode
import android.widget.FrameLayout

/**
 * 磨砂的「背景副本」容器 —— 把子视图**这一帧画出来的样子**录成一张显示列表。
 *
 * ## 为什么要多这一层
 *
 * 磨砂背板（[Frosted]）需要「把它身下的内容再画一遍，然后糊掉」。可以直接在一张
 * `RenderNode` 的录制画布上 `page.draw(canvas)` —— 0.2.0 前两版就是这么干的 —— 但那
 * 等于**自己重写一遍框架的绘制流程**：页面在翻页容器里的位置、页面自身的竖滚量、
 * 背景图在滚动时怎么补偿，全都要自己算一遍 translate。算错一处就是「磨砂里的内容跟
 * 底下的内容对不上」，而且**滚得快时错得更多**（一帧的位移差被放大成一条白/黑边）。
 *
 * 这一层把「怎么画」原封不动交回框架：
 *
 * ```
 *   dispatchDraw(rec)   // rec = contentNode.beginRecording()
 *       → super.dispatchDraw(rec)   ← 框架自己画子视图（滚动、裁剪、背景补偿全部正确）
 *   contentNode.endRecording()
 *   canvas.drawRenderNode(contentNode)  ← 再原样贴回真画布，只在屏幕上出现一次
 * ```
 *
 * 于是 [contentNode] 里就是**和屏幕上逐像素一致**的内容，磨砂只要整块平移过来即可，
 * 不需要任何「减 scrollY」的手工坐标 —— 也就不可能再出现对不上、缺一条的情况。
 *
 * ## 代价
 *
 * 录制本身只是把各个子 View 的 [RenderNode] **引用**记进显示列表，不产生像素，也不多做
 * 一次 GPU 绘制：真画布上画的是这份显示列表本身。所以代价约等于多一层显示列表。
 *
 * 约束：**子视图里不能有 SurfaceView / TextureView**（它们不在显示列表里，会整块消失）。
 * 投屏画面（cast）是 pager 的兄弟节点，不在这一层里面。
 */
internal class BackdropBox(c: Context) : FrameLayout(c) {

    /** 当前这一帧的背景内容。内容变化由框架重建，引用它的磨砂层自动跟着变。 */
    val contentNode = RenderNode("nav-backdrop")

    /** 录制失败过的次数（只用来限流日志）。 */
    private var fails = 0

    override fun dispatchDraw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated || width <= 0 || height <= 0) {
            // 软件画布 / 还没量过：老老实实直接画，磨砂层那边会退回半透底色
            super.dispatchDraw(canvas)
            return
        }
        contentNode.setPosition(0, 0, width, height)
        val rec = try {
            contentNode.beginRecording()
        } catch (t: Throwable) {
            // 上一帧没收尾之类的瞬时冲突：这一帧直接画，别把整棵树带崩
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
            // 无论成败都要收尾：节点停在「录制中」会让后面所有绘制崩掉
            contentNode.endRecording()
        }
        if (ok) {
            canvas.drawRenderNode(contentNode)
        } else {
            // 录到一半失败时子视图可能一个都没真画出来，补一次直接绘制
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
