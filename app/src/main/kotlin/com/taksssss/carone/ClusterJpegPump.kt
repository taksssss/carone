package com.taksssss.carone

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
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仪表投屏 · JPEG 取帧器：解码帧 → OES 纹理 → glReadPixels → Bitmap → JPEG。
 *
 * 台铃 4.3 寸只吃 JPEG，编码器那条 H.264 路帮不上；这一路跟 ImagePump 同源，
 * 但输出交给 [publish]（PXC 会话）而不是浏览器。GL 全部在一条线程上。
 */
internal class ClusterJpegPump(
    private val profile: ClusterProfile,
    private val log: (String) -> Unit,
    private val publish: (ByteArray) -> Boolean
) {
    private val thread = HandlerThread("carone-cluster-jpeg").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private val ready = CountDownLatch(1)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var buffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    private var program = 0
    private var textureId = 0
    private var posLoc = 0
    private var transformLoc = 0
    private var startFailed: Throwable? = null

    private val pixels = ByteBuffer.allocateDirect(profile.width * profile.height * 4)
        .order(ByteOrder.nativeOrder())
    private val vertices = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val transform = FloatArray(16)
    private val out = ByteArrayOutputStream(profile.width * profile.height / 8)
    private val intervalMs = ClusterProfile.intervalMs(profile.fps)
    private var lastAt = 0L
    private var scheduled = false
    private var frames = 0L

    fun surface(): Surface? = decoderSurface?.takeIf { !closed.get() }

    fun isRunning(): Boolean = !closed.get() && startFailed == null && ready.count == 0L

    fun start(): Boolean {
        if (closed.get()) {
            return false
        }
        if (surface() != null) {
            return startFailed == null
        }
        handler.post {
            try {
                initialize()
            } catch (t: Throwable) {
                startFailed = t
                releaseGl()
                log("JPEG 取帧器初始化失败：" + t.javaClass.simpleName)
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
        if (!ok || startFailed != null) {
            close()
            return false
        }
        texture?.setOnFrameAvailableListener({ onFrame() }, handler)
        log("JPEG 取帧器就绪：" + profile.width + "×" + profile.height + " / " +
            profile.fps + "fps / q" + profile.jpegQuality)
        return true
    }

    private fun initialize() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val attrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "no EGL config"
        }
        val cfg = configs[0] ?: error("no EGL config")
        context = EGL14.eglCreateContext(
            display, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no EGL context" }
        buffer = EGL14.eglCreatePbufferSurface(
            display, cfg,
            intArrayOf(EGL14.EGL_WIDTH, profile.width, EGL14.EGL_HEIGHT, profile.height, EGL14.EGL_NONE), 0
        )
        check(buffer != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, buffer, buffer, context)) {
            "eglMakeCurrent failed"
        }
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val vertex = shader(
            GLES20.GL_VERTEX_SHADER,
            "attribute vec2 p;uniform mat4 transform;varying vec2 uv;" +
                "void main(){gl_Position=vec4(p,0.,1.);" +
                "uv=(transform*vec4((p.x+1.)*.5,(1.-p.y)*.5,0.,1.)).xy;}"
        )
        val fragment = shader(
            GLES20.GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;uniform samplerExternalOES image;varying vec2 uv;" +
                "void main(){gl_FragColor=texture2D(image,uv);}"
        )
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "GL link: " + GLES20.glGetProgramInfoLog(program) }
        posLoc = GLES20.glGetAttribLocation(program, "p")
        transformLoc = GLES20.glGetUniformLocation(program, "transform")
        check(posLoc >= 0) { "no position attribute" }

        val st = SurfaceTexture(textureId)
        st.setDefaultBufferSize(profile.width, profile.height)
        texture = st
        decoderSurface = Surface(st)
    }

    private fun shader(type: Int, src: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, src)
        GLES20.glCompileShader(id)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "GL shader: " + GLES20.glGetShaderInfoLog(id) }
        return id
    }

    private fun onFrame() {
        if (closed.get() || scheduled) {
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val delay = intervalMs - (now - lastAt)
        if (delay > 0) {
            scheduled = true
            handler.postDelayed({ scheduled = false; onFrame() }, delay)
            return
        }
        lastAt = now
        drawAndPublish()
    }

    private fun drawAndPublish() {
        val st = texture ?: return
        val ds = decoderSurface ?: return
        if (!ds.isValid) {
            return
        }
        try {
            st.updateTexImage()
            st.getTransformMatrix(transform)
            GLES20.glViewport(0, 0, profile.width, profile.height)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(transformLoc, 1, false, transform, 0)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "image"), 0)
            vertices.position(0)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 8, vertices)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            pixels.clear()
            GLES20.glReadPixels(0, 0, profile.width, profile.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        } catch (t: Throwable) {
            log("JPEG 取帧失败：" + t.javaClass.simpleName)
            return
        }
        try {
            val bitmap = android.graphics.Bitmap.createBitmap(
                profile.width, profile.height, android.graphics.Bitmap.Config.ARGB_8888
            )
            try {
                bitmap.copyPixelsFromBuffer(pixels)
                out.reset()
                if (bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, profile.jpegQuality, out)) {
                    frames++
                    publish(out.toByteArray())
                }
            } finally {
                bitmap.recycle()
            }
        } catch (t: Throwable) {
            log("JPEG 压缩失败：" + t.javaClass.simpleName)
        }
    }

    fun encodedFrames(): Long = frames

    fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        handler.post {
            releaseGl()
            thread.quitSafely()
        }
    }

    private fun releaseGl() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (context != EGL14.EGL_NO_CONTEXT && buffer != EGL14.EGL_NO_SURFACE &&
                EGL14.eglMakeCurrent(display, buffer, buffer, context)
            ) {
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                }
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (buffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, buffer)
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
            }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        buffer = EGL14.EGL_NO_SURFACE
        try {
            texture?.release()
        } catch (ignored: Throwable) {
            // 纹理已释放时忽略。
        }
        texture = null
        try {
            decoderSurface?.release()
        } catch (ignored: Throwable) {
            // 输出面已释放时忽略。
        }
        decoderSurface = null
    }
}
