package com.taksssss.carone

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仪表投屏的 H.264 重编码器：解码帧 → OES 纹理 → 编码器 Surface → Annex-B。
 *
 * 为什么必须重编码：手机送来的是车机原生分辨率 / 60fps，仪表吃 848×480@20
 * Baseline；直通过去仪表解不了。GL 纹理直连编码器输入面，省掉 CPU 的 RGB→YUV 转换。
 * EGL 上下文非线程安全：初始化、送帧、取帧、释放全在同一条 carone-cluster-enc 线程。
 */
internal class ClusterEncoder(
    private val profile: ClusterProfile,
    private val log: (String) -> Unit
) {
    private val thread = HandlerThread("carone-cluster-enc").apply { start() }
    val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private val ready = CountDownLatch(1)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var codec: MediaCodec? = null
    private var texture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    private var program = 0
    private var textureId = 0
    private var posLoc = 0
    private var transformLoc = 0
    private var samplerLoc = 0
    private var startFailed: Throwable? = null

    private val vertices = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val transform = FloatArray(16)

    private var csd = ByteArray(0)
    private val partial = java.io.ByteArrayOutputStream()
    private var partialPts = -1L
    private val info = MediaCodec.BufferInfo()
    private var firstPts = -1L
    private var encoded = 0L
    private var lastSyncAt = 0L

    /** 交给本机解码器的输出面；为空表示编码器没起来。 */
    fun surface(): Surface? = decoderSurface?.takeIf { !closed.get() }

    fun isRunning(): Boolean = !closed.get() && startFailed == null && ready.count == 0L

    /** 一帧编码输出：Annex-B、是否关键帧、从 0 起的毫秒时间戳。回调跑在编码线程。 */
    fun interface Sink {
        fun onFrame(data: ByteArray, key: Boolean, timestampMs: Long)
    }

    private var sink: Sink? = null

    /** [sink] 在编码线程被调用，里面做封包与发送，别再切线程。 */
    fun start(sink: Sink): Boolean {
        if (closed.get()) {
            return false
        }
        if (surface() != null && startFailed == null) {
            return true
        }
        this.sink = sink
        handler.post {
            try {
                initialize()
            } catch (t: Throwable) {
                startFailed = t
                releaseGl()
                log("编码器初始化失败：" + t.javaClass.simpleName + (t.message?.let { ": " + it } ?: ""))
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
        // 帧到齐之后由纹理回调驱动 render，全部在 handler 线程。
        texture?.setOnFrameAvailableListener({ render(SystemClockUs()) }, handler)
        log("编码器就绪：" + profile.width + "×" + profile.height + " / " + profile.fps +
            "fps / " + profile.bitrate / 1000 + "kbps " + profile.codec.tag)
        return true
    }

    private fun SystemClockUs(): Long = android.os.SystemClock.elapsedRealtimeNanos() / 1000

    private fun initialize() {
        val fmt = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, profile.width, profile.height
        )
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrate)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (Build.VERSION.SDK_INT >= 29) {
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        val level = profile.avcLevel()
        fmt.setInteger(
            MediaFormat.KEY_LEVEL,
            if (level == 30) MediaCodecInfo.CodecProfileLevel.AVCLevel3
            else if (level == 31) MediaCodecInfo.CodecProfileLevel.AVCLevel31
            else MediaCodecInfo.CodecProfileLevel.AVCLevel4
        )
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(fmt)
            ?: throw IllegalStateException("没有 Surface H.264 编码器")
        val c = MediaCodec.createByCodecName(name)
        try {
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = c.createInputSurface()
            c.start()
            codec = c
            setupGl(input)
            log("编码器 " + name + "；每 0.5 秒请求一次关键帧")
        } catch (t: Throwable) {
            try {
                c.release()
            } catch (ignored: Throwable) {
                // configure 失败时 codec 可能已不可释放，忽略即可。
            }
            throw t
        }
    }

    private fun setupGl(input: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val attrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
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
        window = EGL14.eglCreateWindowSurface(display, cfg, input, intArrayOf(EGL14.EGL_NONE), 0)
        check(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context)) {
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
        samplerLoc = GLES20.glGetUniformLocation(program, "image")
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

    /** 纹理有新帧时在同一线程调用：画进编码器输入面，取出编码结果交给 Sink。 */
    private fun render(ptsUs: Long) {
        if (closed.get() || startFailed != null) {
            return
        }
        val st = texture ?: return
        val c = codec ?: return
        val ds = decoderSurface
        if (ds == null || !ds.isValid) {
            return
        }
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now >= lastSyncAt) {
                val b = Bundle()
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                c.setParameters(b)
                lastSyncAt = now + 500
            }
            st.updateTexImage()
            st.getTransformMatrix(transform)
            GLES20.glViewport(0, 0, profile.width, profile.height)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(transformLoc, 1, false, transform, 0)
            GLES20.glUniform1i(samplerLoc, 0)
            vertices.position(0)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 8, vertices)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(display, window, ptsUs)
            EGL14.eglSwapBuffers(display, window)
        } catch (t: Throwable) {
            log("GL 送帧失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            return
        }
        drain(c)
    }

    private fun drain(c: MediaCodec) {
        while (true) {
            val idx = c.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val actual = c.outputFormat
                var next = ByteArray(0)
                for (k in arrayOf("csd-0", "csd-1")) {
                    if (actual.containsKey(k)) {
                        val bb = actual.getByteBuffer(k)
                        if (bb != null) {
                            next = ClusterProtocol.join(next, ClusterProtocol.annexB(bytes(bb)))
                        }
                    }
                }
                csd = next
                continue
            }
            if (idx < 0) {
                continue
            }
            var data: ByteArray
            val b = c.getOutputBuffer(idx)
            if (b == null || info.size == 0) {
                c.releaseOutputBuffer(idx, false)
                continue
            }
            try {
                b.position(info.offset)
                b.limit(info.offset + info.size)
                data = bytes(b)
            } finally {
                c.releaseOutputBuffer(idx, false)
            }
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                csd = ClusterProtocol.annexB(data)
                continue
            }
            if (partial.size() > 0 && partialPts != info.presentationTimeUs) {
                partial.reset()
            }
            partialPts = info.presentationTimeUs
            var key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            partial.write(data, 0, data.size)
            if ((info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0) {
                continue
            }
            data = ClusterProtocol.annexB(partial.toByteArray())
            partial.reset()
            key = key || ClusterProtocol.hasNal(data, 5)
            if (key && (!ClusterProtocol.hasNal(data, 7) || !ClusterProtocol.hasNal(data, 8))) {
                data = ClusterProtocol.join(csd, data)
            }
            if (firstPts < 0) {
                firstPts = info.presentationTimeUs
            }
            val ts = Math.max(0, (info.presentationTimeUs - firstPts) / 1000)
            encoded++
            val s = sink
            try {
                s?.onFrame(data, key, ts)
            } catch (t: Throwable) {
                log("送帧到仪表失败：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            }
        }
    }

    fun encodedFrames(): Long = encoded

    private fun bytes(src: ByteBuffer): ByteArray {
        val dup = src.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    /** 让编码器下一帧出 IDR（仪表刚连上 / 丢包时需要）。 */
    fun requestKeyframe() {
        val c = codec ?: return
        handler.post {
            try {
                val b = Bundle()
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                c.setParameters(b)
            } catch (t: Throwable) {
                log("请求关键帧失败：" + t.javaClass.simpleName)
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        sink = null
        handler.post {
            val c = codec
            codec = null
            if (c != null) {
                try {
                    c.stop()
                } catch (ignored: Throwable) {
                    // 编码器已进终态时 stop 会抛，释放仍要继续。
                }
                try {
                    c.release()
                } catch (ignored: Throwable) {
                    // 同上，释放失败不影响退出。
                }
            }
            releaseGl()
            thread.quitSafely()
        }
        log("编码器停止，共编码 $encoded 帧")
    }

    private fun releaseGl() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            if (context != EGL14.EGL_NO_CONTEXT && window != EGL14.EGL_NO_SURFACE &&
                EGL14.eglMakeCurrent(display, window, window, context)
            ) {
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                }
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, window)
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
            }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        window = EGL14.EGL_NO_SURFACE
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
