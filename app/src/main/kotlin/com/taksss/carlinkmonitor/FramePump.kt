package com.taksss.carlinkmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把解码后的画面抓成 JPEG，喂给 [WebBridge]。
 *
 * **为什么抓 SurfaceView 而不是直接拿解码器输出**：
 * 解码器现在把帧直接解到 `SurfaceView` 的 Surface 上（零拷贝，`H264Decoder`/`M3Decoder`
 * 都按这个前提写的）。要拿到像素，Android 给的现成手段就是 `PixelCopy` ——
 * 它从 Surface 的缓冲里拷一份出来，不需要给解码器换输出目标，也就不碰那条
 * 「换了 Surface 就花屏/等 IDR」的老链路（第 132~135 章踩过）。
 *
 * 代价是每帧一次 GPU→CPU 拷贝 + 一次 JPEG 编码。所以：
 * - 默认 10fps、宽度上限 1280、质量 55，这三项都是可调的（见 [Prefs]）
 * - 上一帧还没编完就直接丢这一帧，**绝不排队** —— 排队等于延迟越来越大
 *
 * 所有抓帧调用都在主线程（`PixelCopy` 要求带 Looper 的线程），编码在
 * `carlinkmonitor-webjpeg` 单线程里做，不占 UI 线程。
 */
class FramePump(
    private val fps: Int,
    private val maxWidth: Int,
    private val quality: Int,
    private val sink: (ByteArray) -> Unit
) {

    private val running = AtomicBoolean(false)

    /** 上一帧还在编码 —— 这一帧直接丢。 */
    private val encoding = AtomicBoolean(false)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "carlinkmonitor-webjpeg").also { it.isDaemon = true }
    }

    private var view: SurfaceView? = null
    private var src: Bitmap? = null
    private var dst: Bitmap? = null
    private var dstW = 0
    private var dstH = 0

    private var frames = 0L
    private var startedAt = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!running.get()) {
                return
            }
            grab()
            main.postDelayed(this, intervalMs())
        }
    }

    private fun intervalMs(): Long = (1000L / fps.coerceIn(1, 30)).coerceAtLeast(33L)

    fun start(v: SurfaceView) {
        if (running.getAndSet(true)) {
            return
        }
        view = v
        frames = 0
        startedAt = System.currentTimeMillis()
        main.post(tick)
        AppLog.i("WEB", "Frame pump started: " + fps + "fps, max width " + maxWidth
                + ", jpeg quality " + quality)
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        main.removeCallbacks(tick)
        view = null
        // 位图留给下一轮复用：重新分配一张 1920×880 的 ARGB 要 6.7MB，
        // 而浏览器模式开关的频率是按用户的耐心算的，不值得每次 GC 一次
    }

    /** 已推送的帧数（首页/调试栏用来判断「浏览器那边到底有没有画面」）。 */
    fun frames(): Long = frames

    fun fpsNow(): Int {
        val ms = System.currentTimeMillis() - startedAt
        if (ms <= 0 || frames <= 0) {
            return 0
        }
        return (frames * 1000 / ms).toInt()
    }

    // ------------------------------------------------------------------ 抓帧

    private fun grab() {
        val sv = view ?: return
        if (encoding.get()) {
            return
        }
        val surface = sv.holder.surface
        if (surface == null || !surface.isValid || sv.width <= 0 || sv.height <= 0) {
            return
        }
        val w = sv.width
        val h = sv.height
        var b = src
        if (b == null || b.width != w || b.height != h) {
            recycleQuietly(b)
            b = try {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            } catch (t: Throwable) {
                AppLog.w("WEB", "Cannot allocate " + w + "x" + h + " bitmap: "
                        + t.javaClass.simpleName + " - browser frames stay off")
                running.set(false)
                return
            }
            src = b
        }
        val target = b
        try {
            PixelCopy.request(sv, target, { result ->
                if (result == PixelCopy.SUCCESS) {
                    encode(target)
                }
            }, main)
        } catch (t: Throwable) {
            // Surface 正在重建（切页/换分辨率）时会抛，等下一次 tick 就好
            AppLog.w("WEB", "PixelCopy failed: " + t.javaClass.simpleName)
        }
    }

    private fun encode(bitmap: Bitmap) {
        encoding.set(true)
        worker.execute {
            try {
                val out = ByteArrayOutputStream(96 * 1024)
                val scaled = scale(bitmap)
                scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(20, 95), out)
                val bytes = out.toByteArray()
                if (bytes.isNotEmpty()) {
                    frames++
                    sink(bytes)
                }
            } catch (t: Throwable) {
                // 编码失败只影响这一帧：下一帧照常来
                AppLog.w("WEB", "JPEG encode failed: " + t.javaClass.simpleName)
            } finally {
                encoding.set(false)
            }
        }
    }

    /**
     * 缩到 [maxWidth] 以内。复用同一张目标位图 —— `createScaledBitmap` 每帧都会
     * 新建一张，10fps 下每秒 10 次大对象分配，GC 会把投屏的帧率一起拖下去。
     */
    private fun scale(srcBmp: Bitmap): Bitmap {
        val limit = maxWidth.coerceAtLeast(320)
        if (srcBmp.width <= limit) {
            return srcBmp
        }
        val sw = limit
        val sh = (srcBmp.height.toLong() * limit / srcBmp.width).toInt().coerceAtLeast(2)
        var d = dst
        if (d == null || dstW != sw || dstH != sh) {
            recycleQuietly(d)
            d = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            dst = d
            dstW = sw
            dstH = sh
        }
        val canvas = Canvas(d)
        canvas.drawBitmap(srcBmp, null, Rect(0, 0, sw, sh), Paint())
        return d
    }

    private fun recycleQuietly(b: Bitmap?) {
        if (b == null || b.isRecycled) {
            return
        }
        try {
            b.recycle()
        } catch (ignored: Throwable) {
            // 回收失败只是这一张晚点被 GC 收走，没有后果
        }
    }
}
