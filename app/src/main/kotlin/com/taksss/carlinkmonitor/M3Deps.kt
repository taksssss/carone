package com.taksss.carlinkmonitor

import java.lang.reflect.Modifier

/**
 * media3（ExoPlayer）依赖自检 —— 在真正启用 M3 引擎之前，先把「运行期才会炸的类」
 * 点一遍名。
 *
 * **为什么需要这个类**：这个工程不用 Gradle，media3 的 jar 是手工摊在
 * `libs/jar/` 里的。漏掉一个**传递依赖**时，编译和 dex 都不会报错 ——
 * 因为它只在你真正走到那条代码路径时才被加载。1.3 版本就是这么栽的：
 * `ExoPlayer:Playback` 线程里 `AsynchronousMediaCodecCallback` 要
 * `androidx.collection.CircularIntArray`，那个 jar 没打进来，
 * 于是「画面还没出来就直接闪退」，报告还只能等下次打开才看得到。
 *
 * 所以现在改了策略：**启动时先点名，缺一个就退回本地 MediaCodec**。
 * 宁可少一条硬解通路，也不要整进程被 `NoClassDefFoundError` 带走。
 */
object M3Deps {

    /**
     * 我们这条通路（ExoPlayer → MediaCodecVideoRenderer → MediaCodec）真正会加载的类。
     *
     * 顺序按「加载先后」排：越靠前越容易先炸。每个都标注了它属于哪个依赖 ——
     * 下次再缺，看 [missing] 的名字就知道该补哪个 jar。
     */
    private val CRITICAL = arrayOf(
        // media3-exoplayer / media3-common
        "androidx.media3.common.util.Util",
        "androidx.media3.common.Format",
        "androidx.media3.exoplayer.ExoPlayer",
        "androidx.media3.exoplayer.DefaultRenderersFactory",
        "androidx.media3.exoplayer.source.SampleQueue",
        "androidx.media3.exoplayer.source.SinglePeriodTimeline",
        "androidx.media3.exoplayer.mediacodec.MediaCodecRenderer",
        // 视频渲染器是显式父类（为了塞 KEY_LOW_LATENCY），这条链上的类缺一个就是
        // 「类加载失败」而不是「降级」
        "androidx.media3.exoplayer.video.MediaCodecVideoRenderer",
        "androidx.media3.exoplayer.video.VideoFrameReleaseControl",
        // 硬解实际建解码器的地方（1.3 就是死在这一族里）
        "androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecAdapter",
        "androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecCallback",
        // androidx.collection —— CircularIntArray 只在兜底路径里出现，最容易被漏掉
        "androidx.collection.CircularIntArray",
        // guava 33 + failureaccess：AbstractFuture 的父类就在 failureaccess 里
        "com.google.common.collect.ImmutableList",
        "com.google.common.util.concurrent.ListenableFuture",
        "com.google.common.util.concurrent.internal.InternalFutureFailureAccess",
        "com.google.common.util.concurrent.internal.InternalFutures",
        // 从 media3 1.11 起，它的内部实现混进了 Kotlin 写的新代码（非空判断、枚举集合），
        // kotlin-stdlib 从「可选」变成「必须有」，缺了就是 NoClassDefFoundError: kotlin/Unit
        "kotlin.Unit",
        "kotlin.enums.EnumEntries",
        // 这个注解由 annotation-experimental 提供，media3 的 Kotlin 类直接引用了它
        "androidx.annotation.RequiresOptIn"
    )

    @Volatile
    private var checked = false

    @Volatile
    private var missing = ""

    /**
     * 点名一次（结果缓存）。返回 `true` 表示可以放心用 media3。
     *
     * 注意用 `Class.forName(name, true, loader)`：第二个参数 true 会顺带
     * 触发静态初始化，能提前暴露「类在、但它依赖的类不在」这种二级缺件。
     */
    @JvmStatic
    fun ok(): Boolean {
        if (!checked) {
            check()
        }
        return missing.isEmpty()
    }

    /** 缺的类（逗号分隔，空串表示齐了）。 */
    @JvmStatic
    fun missing(): String {
        if (!checked) {
            check()
        }
        return missing
    }

    /**
     * media3 的版本号（`MediaLibraryInfo.VERSION`）。
     *
     * 用反射而不是直接引用：`VERSION` 是编译期常量，直接写会被内联成字面量，
     * 那样这行日志就永远停在编译时的版本上；反射读的是运行时真正加载到的那个类。
     * 而 [M3Deps] 本身是「探测 media3 在不在」的类，绝不能因为 media3 缺失而先炸。
     */
    private fun m3Version(): String = try {
        val c = Class.forName("androidx.media3.common.MediaLibraryInfo")
        c.getField("VERSION").get(null)?.toString() ?: "?"
    } catch (e: Throwable) {
        "?"
    }

    @Synchronized
    private fun check() {
        if (checked) {
            return
        }
        val cl = M3Deps::class.java.classLoader
        val bad = ArrayList<String>()
        for (n in CRITICAL) {
            try {
                Class.forName(n, true, cl)
            } catch (e: Throwable) {
                bad.add(n + " (" + e.javaClass.simpleName + ")")
            }
        }
        val holes = loadControlHoles(cl)
        if (holes.isNotEmpty()) {
            bad.add(holes)
        }
        missing = bad.joinToString(", ")
        checked = true
        if (missing.isEmpty()) {
            AppLog.i(
                "M3", "Dependency check passed (" + CRITICAL.size + " key classes present; " +
                    "LoadControl fully overridden; media3 " + m3Version() + ")"
            )
        } else {
            AppLog.e(
                "M3", "Dependency check failed, falling back to the local decoder: $missing", null
            )
        }
    }

    /**
     * 检查 [LiveLoadControl] 有没有方法仍然落在 `LoadControl` 的 default 上。
     *
     * 这件事必须在**启动时**做，而不是等播放线程替我们发现：
     * `LoadControl` 的 default 实现几乎全是
     * `throw new IllegalStateException("xxx not implemented")`，
     * 而其中两个的触发时机非常阴险 ——
     *
     * - `getBackBufferDurationUs`：`new ExoPlayer.Builder().build()` 里就炸，
     *   至少还是我们能 catch 的主线程；
     * - `onTracksSelected`：要等 **MediaPeriod 就绪、开始选轨**才调用，
     *   那时 ExoPlayer 的播放线程已经在跑，异常只会变成
     *   `ERROR_CODE_FAILED_RUNTIME_CHECK` —— 表现是「画面刚要说有，就退回本地解码」，
     *   日志里还看不到原因（1.8 之前就是这样）。
     *
     * 所以这里在启动阶段用反射把每个方法「解析一遍」，落到接口上的就当缺件处理：
     * 直接退回本地解码，至少画面是通的，而且日志会点名是哪个方法。
     *
     * @return 空串表示全覆盖；否则是「方法名(原因)」列表
     */
    private fun loadControlHoles(cl: ClassLoader): String {
        val sb = StringBuilder()
        try {
            val iface = Class.forName("androidx.media3.exoplayer.LoadControl", false, cl)
            val impl = Class.forName("com.taksss.carlinkmonitor.LiveLoadControl", false, cl)
            for (m in iface.declaredMethods) {
                val mod = m.modifiers
                if (m.isSynthetic() || Modifier.isStatic(mod)) {
                    continue
                }
                var why: String? = null
                try {
                    val got = impl.getMethod(m.name, *m.parameterTypes)
                    if (got.declaringClass == iface) {
                        why = "falls through to the throwing default"
                    }
                } catch (e: NoSuchMethodException) {
                    why = "not implemented"
                }
                if (why != null) {
                    if (sb.isNotEmpty()) {
                        sb.append(", ")
                    }
                    sb.append("LoadControl.").append(m.name).append(" (").append(why).append(")")
                }
            }
        } catch (e: Throwable) {
            // 类都加载不了的话，前面的 CRITICAL 点名已经覆盖了，这里不重复报
            return ""
        }
        return sb.toString()
    }
}
