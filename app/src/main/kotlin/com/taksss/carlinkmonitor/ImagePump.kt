package com.taksss.carlinkmonitor

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把对端的 H.264 **在手机上解出来、压成 JPEG**，供明文页面（http）显示。
 *
 * ## 为什么明文页面要这一条
 *
 * 非安全上下文里浏览器不给 `VideoDecoder`，而车机浏览器（Tesla）又只能走 http。
 * 于是画面只能由手机这边解出来、再以图片的形式送过去 —— 这就是 wheelplay 的做法：
 * 一张张独立解码的 JPEG，没有帧间依赖，丢一张就是丢一张，不会花屏。
 *
 * ## 为什么是 JPEG 而不是别的
 *
 * 我们把「画面」交给了浏览器自己的图片解码器：`<img src=blob:>`。它不需要
 * WebCodecs、不需要 MSE、不挑证书，任何车机浏览器都有。代价是每帧都要重新压一次，
 * 而且没有帧间预测，码率比 H.264 高 —— 但换来的是一条**到处都能跑**的链路。
 *
 * ## 线程与背压
 *
 * 解码器把帧解到 [surface] 上（一块 [ImageReader] 的 Surface），这里做两件事：
 *
 * 1. `ImageReader` 回调里把 YUV 拷成 NV21 —— **只拷贝，不编码**。编码几十毫秒，
 *    在回调里做会把解码器的输出缓冲全占住，整条视频链就跟着卡。
 * 2. 单独一条线程做 `YuvImage.compressToJpeg`，编完交给 [publish]。
 *
 * 满了就丢：同一时刻只处理一张，正在编码时到达的帧直接 `close()` 掉。
 * 图片是「最新一张才有意义」的东西，排队只会让延迟越堆越长。
 */
internal class ImagePump(
    private val width: Int,
    private val height: Int,
    fps: Int,
    private val quality: Int,
    private val publish: (ByteArray, Int, Int) -> Boolean
) {

    /** 两帧之间的最小间隔（毫秒）。对端 30fps，我们按 [fps] 抽。 */
    private val intervalMs = (1000 / fps.coerceIn(1, 30)).toLong()

    private val closed = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)

    private val thread = HandlerThread("carlinkmonitor-image-pump").apply { start() }
    private val handler = Handler(thread.looper)

    private var reader: ImageReader? = null
    private var lastAt = 0L

    /** 已编码/已丢弃的帧数，只用于日志。 */
    private var encoded = 0L
    private var skipped = 0L

    /** 交给解码器的输出面。 */
    fun surface(): Surface? = reader?.surface

    fun isRunning(): Boolean = !closed.get() && reader != null

    fun start(): Boolean {
        if (closed.get()) {
            return false
        }
        if (reader != null) {
            return true
        }
        return try {
            // 3 块缓冲：解码器写一块、我们读一块、留一块周转。
            // 再少就会让解码器在 releaseOutputBuffer 上等我们。
            val r = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
            r.setOnImageAvailableListener({ onImage(it) }, handler)
            reader = r
            AppLog.i("IMG", "Image pump ready: " + width + "x" + height
                    + " @ " + (1000 / intervalMs) + "fps, JPEG q" + quality)
            true
        } catch (t: Throwable) {
            AppLog.w("IMG", "Cannot create the image reader: " + t.javaClass.simpleName)
            close()
            false
        }
    }

    fun stop() {
        close()
    }

    private fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        reader?.let { r ->
            try {
                r.setOnImageAvailableListener(null, null)
                r.close()
            } catch (t: Throwable) {
                // 已经关掉了，不需要补救
                val ignored = t
            }
        }
        reader = null
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        AppLog.i("IMG", "Image pump stopped (encoded " + encoded + ", skipped " + skipped + ")")
    }

    /**
     * 解码器送来一张新图。
     *
     * 节流、拷贝、交给编码线程，三步都在同一个回调里 —— 但编码本身不在。
     */
    private fun onImage(r: ImageReader) {
        if (closed.get()) {
            return
        }
        val img = try {
            r.acquireLatestImage()
        } catch (t: Throwable) {
            // reader 已经关了
            return
        } ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            // 上一个回调还没编完：这一张直接丢（图片只保留最新，排队没有意义）
            if (busy.get() || now - lastAt < intervalMs) {
                skipped++
                return
            }
            lastAt = now
            val w = img.width
            val h = img.height
            if (w <= 0 || h <= 0 || w != width || h != height) {
                return
            }
            val nv21 = ByteArray(w * h * 3 / 2)
            toNv21(img, nv21)
            busy.set(true)
            handler.post { encodeAndPublish(nv21, w, h) }
        } catch (t: Throwable) {
            AppLog.w("IMG", "Grabbing a frame failed: " + t.javaClass.simpleName)
        } finally {
            try {
                img.close()
            } catch (t: Throwable) {
                val ignored = t
            }
        }
    }

    private fun encodeAndPublish(nv21: ByteArray, w: Int, h: Int) {
        try {
            if (closed.get()) {
                return
            }
            val out = ByteArrayOutputStream(nv21.size / 4)
            val yuv = YuvImage(nv21, ImageFormat.NV21, w, h, null)
            // 整帧都送：浏览器那边 object-fit: contain 会自己缩放，
            // 手机这边再缩一次要多一次 Bitmap 分配和拷贝
            yuv.compressToJpeg(Rect(0, 0, w, h), quality, out)
            val jpeg = out.toByteArray()
            if (jpeg.size < 128) {
                skipped++
                return
            }
            encoded++
            // publish 返回 false = 没有页面要图了，那就别再编（省电、省 CPU）
            publish(jpeg, w, h)
            if (encoded % 60L == 1L) {
                AppLog.i("IMG", "Frames: encoded " + encoded + ", skipped " + skipped
                        + ", last " + (jpeg.size / 1024) + "KB")
            }
        } catch (t: Throwable) {
            AppLog.w("IMG", "JPEG encoding failed: " + t.javaClass.simpleName)
        } finally {
            busy.set(false)
        }
    }

    /**
     * YUV_420_888 → NV21。
     *
     * `YuvImage` 只认 NV21，而解码器给的是三平面（半平面上 U、V 各自交错）。
     * 所以亮度整行拷贝，色度要按像素重新交错 —— 这是这台手机每帧唯一的纯 CPU 开销。
     */
    private fun toNv21(img: Image, dst: ByteArray) {
        val w = img.width
        val h = img.height
        val planes = img.planes
        val y = planes[0]
        val u = planes[1]
        val v = planes[2]

        // 亮度：整行整行地拷（rowStride 常常比 width 大，多出来的是填充）
        val yb = y.buffer
        var row = 0
        while (row < h) {
            yb.position(row * y.rowStride)
            yb.get(dst, row * w, w)
            row++
        }

        val cw = w / 2
        val ch = h / 2
        val ub = u.buffer
        val vb = v.buffer
        var o = w * h
        var r = 0
        val uStep = u.pixelStride
        val vStep = v.pixelStride
        while (r < ch) {
            var ui = r * u.rowStride
            var vi = r * v.rowStride
            var c = 0
            while (c < cw) {
                // NV21 = V 在前、U 在后
                dst[o++] = vb.get(vi)
                dst[o++] = ub.get(ui)
                ui += uStep
                vi += vStep
                c++
            }
            r++
        }
    }
}
