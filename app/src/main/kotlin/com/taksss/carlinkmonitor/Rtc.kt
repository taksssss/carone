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
            // 先确认 JNI 生成器那个类在。它和 webrtc 的 jar 打在一起，但没有任何
            // 代码直接引用，R8 很容易当成无用注解删掉 —— 那种情况下
            // PeerConnectionFactory.initialize() 走 JNI 时找不到类，进程直接
            // SIGABRT（不可捕获），表现是「一打开就闪退」。用 Class.forName 先探一次，
            // 就能把它变成一条能看懂的日志。
            //
            // **只探 JniZero**：曾经还探过 `JniZeroJni`，结果从 V154 起 RTC 一直没生效 ——
            // 那个类在 webrtc-sdk 的 classes.jar 里**根本不存在**（so 里也没有对应的
            // JNI 符号，`Java_org_jni_zero_` 一条都没有），探它必然失败，于是整条
            // WebRTC 被自己的检查关掉了，画面一直退回 MJPEG。检查不能比事实更严格。
            if (!probe("org.jni_zero.JniZero")) {
                lastError = "org.jni_zero.JniZero was stripped by R8 (check proguard-rules.pro)"
                AppLog.w("RTC", "WebRTC unusable: " + lastError)
                return false
            }
            // ★ 起 RTC 之前先落一个标记文件，起来之后删掉。
            //
            // `PeerConnectionFactory.initialize()` 走 JNI，native 侧一旦 abort 就**不可捕获**
            // （V151 那次就是：ClassNotFoundException 之后整个进程 SIGABRT）。那种情况
            // 下次开机还会再撞一次，用户就永远开不了 App。这个标记让「上一次就死在这里」
            // 变得可识别：有标记就本轮不碰 RTC，把整个应用先保住。
            val marker = java.io.File(ctx.applicationContext.filesDir, MARKER)
            if (marker.exists()) {
                lastError = "the previous attempt aborted the process here"
                AppLog.w("RTC", "Skipping WebRTC: " + lastError
                        + " (delete " + MARKER + " in the app's files dir to retry)")
                return false
            }
            try {
                java.io.FileOutputStream(marker, false).close()
            } catch (ignored: Throwable) {
                // 写不了标记也不阻挡（最坏情况就是回到「撞了才会死」）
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
                marker.delete()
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
                marker.delete()
                AppLog.i("RTC", "WebRTC ready (hardware H.264 encoder available)")
            } catch (t: Throwable) {
                lastError = "factory: " + t.javaClass.simpleName + " " + (t.message ?: "")
                AppLog.w("RTC", "PeerConnectionFactory failed (" + lastError + ")")
                factory = null
                marker.delete()
                return false
            }
        }
        return factory != null
    }

    /** RTC 初始化过程中的存活标记；见 [ensure] 里的说明。 */
    private const val MARKER = "rtc-init.marker"

    private fun probe(name: String): Boolean = try {
        Class.forName(name)
        true
    } catch (t: Throwable) {
        // 把真实原因带上：只写「类没找到」会让人以为永远是被 R8 删了
        AppLog.w("RTC", "Cannot load " + name + ": " + t.javaClass.simpleName
                + " " + (t.message ?: ""))
        false
    }

    fun factory(): PeerConnectionFactory? = factory
    fun eglContext(): EglBase.Context? = egl?.eglBaseContext

    /** 退出浏览器模式时留着不释放：重建一次要一两秒，而模式开关是随手切的。 */
    fun isReady(): Boolean = factory != null
}
