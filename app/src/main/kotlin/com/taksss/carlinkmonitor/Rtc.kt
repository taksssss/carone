package com.taksss.carlinkmonitor

import android.content.Context
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory

/**
 * WebRTC 的进程级单例。
 *
 * `PeerConnectionFactory` 的创建代价很高（起 native 线程、加载
 * `libjingle_peerconnection_so.so`、初始化编码器工厂），**一个进程只建一次**，
 * 所有 `PeerConnection`、`VideoSource` 都从它派生。
 *
 * 这个工程原本宣称「零 androidx」，WebRTC 的 jar 里带了
 * `androidx.annotation.Nullable/NonNull` 的注解引用 —— 那只是编译期注解，
 * 运行时不需要，所以不引 androidx 也能用（真要 R8 抱怨就 `-dontwarn`）。
 *
 * 失败要能说清楚是哪一步：`initialize` 失败基本是 native 库没打进 APK 或 ABI 不匹配，
 * `createPeerConnectionFactory` 失败基本是硬件编码器不可用。两者在日志里分别是
 * 「native lib」与「factory」两个词，排障时先看这句。
 */
internal object Rtc {

    private var inited = false
    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null

    /** 上一次失败的原因（给界面显示，避免只留一行日志）。 */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * 建好（或确认建不起来）单例。返回 true 表示可以继续建 PeerConnection。
     *
     * 幂等：重复调用只做一次初始化。失败之后不会重试 —— 缺 native 库这种事
     * 重试一万次也一样，重试只会让每次点「输出方式」都卡一下。
     */
    fun ensure(ctx: Context): Boolean {
        if (inited) {
            return factory != null
        }
        synchronized(this) {
            if (inited) {
                return factory != null
            }
            inited = true
            // 先确认 JNI 生成器的几个类在。它们和 webrtc 的 jar 打在一起，但没有
            // 任何代码直接引用，R8 很容易当成无用注解删掉 —— 那种情况下
            // PeerConnectionFactory.initialize() 走 JNI 时找不到类，进程直接
            // SIGABRT（不可捕获），表现是「一打开就闪退」。用 Class.forName 先探一次，
            // 就能把它变成一条能看懂的日志。
            if (!probe("org.jni_zero.JniZero") || !probe("org.jni_zero.JniZeroJni")) {
                lastError = "org.jni_zero was stripped by R8 (check proguard-rules.pro)"
                AppLog.w("RTC", "WebRTC unusable: " + lastError)
                return false
            }
            try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions
                        .builder(ctx.applicationContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
            } catch (t: Throwable) {
                lastError = "native lib: " + t.javaClass.simpleName + " " + (t.message ?: "")
                AppLog.w("RTC", "WebRTC initialize failed (" + lastError
                        + ") - the .so is probably missing from the APK or the ABI is wrong")
                return false
            }
            try {
                val e = EglBase.create()
                egl = e
                factory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
                    .createPeerConnectionFactory()
                lastError = null
                AppLog.i("RTC", "WebRTC ready (hardware H.264 encoder available)")
            } catch (t: Throwable) {
                lastError = "factory: " + t.javaClass.simpleName + " " + (t.message ?: "")
                AppLog.w("RTC", "PeerConnectionFactory failed (" + lastError + ")")
                factory = null
                return false
            }
        }
        return factory != null
    }

    private fun probe(name: String): Boolean = try {
        Class.forName(name)
        true
    } catch (t: Throwable) {
        false
    }

    fun factory(): PeerConnectionFactory? = factory
    fun eglContext(): EglBase.Context? = egl?.eglBaseContext

    /** 退出浏览器模式时留着不释放：重建一次要一两秒，而模式开关是随手切的。 */
    fun isReady(): Boolean = factory != null
}
