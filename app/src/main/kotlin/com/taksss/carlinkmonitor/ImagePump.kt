package com.taksss.carlinkmonitor

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把对端的 H.264 **在手机上解出来、压成 JPEG**，供明文页面（http）显示。
 *
 * ## 为什么明文页面要这一条
 *
 * 非安全上下文里浏览器不给 `VideoDecoder`，而车机浏览器（Tesla）又只能走 http。
 * 于是画面只能由手机解出来、再以图片的形式送过去：一张张独立解码的 JPEG，
 * 没有帧间依赖，丢一张就是丢一张，不会像 H.264 那样「丢一帧花到下一个 IDR」。
 * 这个思路来自 wheelplay（GPLv3）的离屏输出，本文件是照它的做法重写的实现。
 *
 * ## 为什么走 GL 读回，而不是 ImageReader + YUV 转换
 *
 * 第一版是「`ImageReader` 拿 YUV_420_888 → 手工拼 NV21 → `YuvImage.compressToJpeg`」。
 * 能跑，但每帧要把 200 多万个色度字节**逐个**搬一遍（拼 NV21 必须交换 U/V），
 * 1920×1200 下这一件事本身就吃掉十几毫秒，15fps 的预算直接去了一半。
 *
 * 现在这条路是：解码器解到 OES 纹理 → GL 画到一个 pbuffer → `glReadPixels` 一次
 * 整块拷进 `Bitmap` → `Bitmap.compress(JPEG)`。颜色转换、旋转、翻转全在 GPU 上做完，
 * 读回是一次整块内存拷贝。
 *
 * ## 线程与背压
 *
 * 所有 GL 操作都在这条 `HandlerThread` 上：EGL 上下文不是线程安全的，而
 * `SurfaceTexture.updateTexImage()` 必须在持有上下文的线程上调用。
 * 压图也在同一条线程 —— 它慢下来时，纹理不再被消费，解码器的输出缓冲自然被占住，
 * 这就是背压：宁可少几帧，也不让延迟越堆越长。
 */
internal class ImagePump(
    private val width: Int,
    private val height: Int,
    fps: Int,
    private val quality: Int,
    private val publish: (ByteArray, Int, Int) -> Boolean
) {

    private val intervalMs = (1000L / fps.coerceIn(1, 30)).coerceAtLeast(1L)
    private val closed = AtomicBoolean(false)
    private val ready = CountDownLatch(1)

    private val thread = HandlerThread("carlinkmonitor-image-pump").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var buffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var program = 0
    private var textureId = 0
    private var bitmap: Bitmap? = null

    private lateinit var outSurface: Surface

    private val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
    private val vertices = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val matrix = FloatArray(16)
    private val out = ByteArrayOutputStream(width * height / 8)

    /** 上一次真正压图的时间（毫秒，elapsedRealtime）。 */
    private var lastAt = 0L
    private var dirty = false
    private var scheduled = false
    private var startFailed: Throwable? = null

    /** 只用于日志。 */
    private var encoded = 0L
    private var skipped = 0L

    /** 交给解码器的输出面。 */
    fun surface(): Surface? = if (::outSurface.isInitialized) outSurface else null

    fun isRunning(): Boolean = !closed.get() && ::outSurface.isInitialized && startFailed == null

    fun start(): Boolean {
        if (closed.get()) {
            return false
        }
        if (::outSurface.isInitialized) {
            return startFailed == null
        }
        handler.post {
            try {
                initialize()
            } catch (t: Throwable) {
                startFailed = t
                releaseGl()
                AppLog.w("IMG", "Cannot set up the GL reader: " + t.javaClass.simpleName
                        + (t.message?.let { ": " + it } ?: ""))
            } finally {
                ready.countDown()
            }
        }
        val ok = try {
            ready.await(5, TimeUnit.SECONDS)
        } catch (t: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!ok) {
            AppLog.w("IMG", "GL reader initialization timed out")
            close()
            return false
        }
        if (startFailed != null) {
            close()
            return false
        }
        AppLog.i("IMG", "Image pump ready: " + width + "x" + height
                + " @ " + (1000 / intervalMs) + "fps, JPEG q" + quality)
        return true
    }

    fun stop() {
        close()
    }

    private fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        handler.removeCallbacksAndMessages(null)
        // 先停生产端再放 GL：解码器还挂在这块 Surface 上
        if (::outSurface.isInitialized) {
            try {
                outSurface.release()
            } catch (t: Throwable) {
                val ignored = t
            }
        }
        handler.post {
            releaseGl()
            thread.quitSafely()
        }
        AppLog.i("IMG", "Image pump stopped (encoded " + encoded + ", skipped " + skipped + ")")
    }

    // ------------------------------------------------------------ GL

    private fun initialize() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val configs = arrayOfNulls<EGLConfig>(1)
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
                && count[0] > 0) { "no EGL config" }
        val cfg = configs[0] ?: error("no EGL config")
        context = EGL14.eglCreateContext(
            display, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no EGL context" }
        buffer = EGL14.eglCreatePbufferSurface(
            display, cfg,
            intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0
        )
        check(buffer != EGL14.EGL_NO_SURFACE) { "no pbuffer" }
        check(EGL14.eglMakeCurrent(display, buffer, buffer, context)) { "eglMakeCurrent failed" }

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // glReadPixels 从**下往上**读，所以顶点着色器里把 y 翻过来：
        // 这样 Bitmap 的第一行就是画面顶部，压出来的 JPEG 不会倒着。
        val vertex = shader(GLES20.GL_VERTEX_SHADER,
            """
            attribute vec2 p;
            uniform mat4 transform;
            varying vec2 uv;
            void main() {
              gl_Position = vec4(p, 0., 1.);
              uv = (transform * vec4((p.x + 1.) * .5, (1. - p.y) * .5, 0., 1.)).xy;
            }
            """.trimIndent())
        val fragment = shader(GLES20.GL_FRAGMENT_SHADER,
            """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES image;
            varying vec2 uv;
            void main() { gl_FragColor = texture2D(image, uv); }
            """.trimIndent())
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { GLES20.glGetProgramInfoLog(program) }

        bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        texture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        }
        outSurface = Surface(texture)
    }

    private fun shader(type: Int, source: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, source)
        GLES20.glCompileShader(id)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] != 0) { GLES20.glGetShaderInfoLog(id) }
        return id
    }

    /** 解码器送来一帧。**一定得 updateTexImage**，否则纹理一直是上一帧。 */
    private fun onFrameAvailable() {
        if (closed.get()) {
            return
        }
        try {
            texture?.updateTexImage()
        } catch (t: Throwable) {
            AppLog.w("IMG", "updateTexImage failed: " + t.javaClass.simpleName)
            return
        }
        dirty = true
        schedule()
    }

    /**
     * 按 [intervalMs] 节流：到点就画一帧、压一张图。
     *
     * 节流在这里而不是在解码器那边 —— 解码器该多快就多快，我们只决定「多久取一张」。
     */
    private fun schedule() {
        if (closed.get() || scheduled || !dirty) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        val wait = (lastAt + intervalMs - now).coerceAtLeast(0)
        scheduled = true
        handler.postDelayed(task, wait)
    }

    private val task = Runnable {
        scheduled = false
        if (closed.get() || !dirty) {
            return@Runnable
        }
        dirty = false
        lastAt = SystemClock.elapsedRealtime()
        draw()
    }

    private fun draw() {
        val tex = texture ?: return
        val frame = bitmap ?: return
        try {
            tex.getTransformMatrix(matrix)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "image"), 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "transform"),
                1, false, matrix, 0)
            val position = GLES20.glGetAttribLocation(program, "p")
            vertices.position(0)
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            pixels.clear()
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            pixels.rewind()
            frame.copyPixelsFromBuffer(pixels)

            out.reset()
            if (!frame.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                skipped++
                return
            }
            val jpeg = out.toByteArray()
            if (jpeg.size < 128) {
                skipped++
                return
            }
            encoded++
            publish(jpeg, width, height)
            if (encoded % 60L == 1L) {
                AppLog.i("IMG", "Frames: encoded " + encoded + ", skipped " + skipped
                        + ", last " + (jpeg.size / 1024) + "KB")
            }
        } catch (t: Throwable) {
            AppLog.w("IMG", "Frame output failed: " + t.javaClass.simpleName
                    + (t.message?.let { ": " + it } ?: ""))
        }
    }

    private fun releaseGl() {
        if (::outSurface.isInitialized) {
            try {
                outSurface.release()
            } catch (t: Throwable) {
                val ignored = t
            }
        }
        texture?.let {
            try {
                it.setOnFrameAvailableListener(null)
                it.release()
            } catch (t: Throwable) {
                val ignored = t
            }
        }
        texture = null
        bitmap?.recycle()
        bitmap = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (textureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = 0
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT)
            if (buffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, buffer)
                buffer = EGL14.EGL_NO_SURFACE
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
                context = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
        }
    }
}
