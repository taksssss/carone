package io.github.taksssss.carone

import java.lang.reflect.Modifier

/** media3 依赖自检：启动时点名关键类，缺任一传递依赖即退回本地解码，避免运行期闪退。 */
object M3Deps {

    /** 这条通路真正会加载的类，按加载先后排列。 */
    private val CRITICAL = arrayOf(
        // media3-exoplayer / media3-common
        "androidx.media3.common.util.Util",
        "androidx.media3.common.Format",
        "androidx.media3.exoplayer.ExoPlayer",
        "androidx.media3.exoplayer.DefaultRenderersFactory",
        "androidx.media3.exoplayer.source.SampleQueue",
        "androidx.media3.exoplayer.source.SinglePeriodTimeline",
        "androidx.media3.exoplayer.mediacodec.MediaCodecRenderer",
        "androidx.media3.exoplayer.video.MediaCodecVideoRenderer",
        "androidx.media3.exoplayer.video.VideoFrameReleaseControl",
        "androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecAdapter",
        "androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecCallback",
        // androidx.collection（兜底路径，最易漏）
        "androidx.collection.CircularIntArray",
        // guava + failureaccess
        "com.google.common.collect.ImmutableList",
        "com.google.common.util.concurrent.ListenableFuture",
        "com.google.common.util.concurrent.internal.InternalFutureFailureAccess",
        "com.google.common.util.concurrent.internal.InternalFutures",
        // kotlin-stdlib：media3 1.11 起必须有
        "kotlin.Unit",
        "kotlin.enums.EnumEntries",
        // annotation-experimental
        "androidx.annotation.RequiresOptIn"
    )

    @Volatile
    private var checked = false

    @Volatile
    private var missing = ""

    /**
     * 点名一次（结果缓存）；true 表示可放心用 media3。
     * Class.forName 的 initialize=true 触发静态初始化，提前暴露二级缺件。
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

    /** 反射读运行时 media3 版本：VERSION 是编译期常量，直接引用会被内联。 */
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
     * 用反射检查 LiveLoadControl 是否有方法仍落在会抛异常的 LoadControl 默认实现上。
     * @return 空串表示全覆盖，否则为「方法名(原因)」列表
     */
    private fun loadControlHoles(cl: ClassLoader): String {
        val sb = StringBuilder()
        try {
            val iface = Class.forName("androidx.media3.exoplayer.LoadControl", false, cl)
            val impl = Class.forName("io.github.taksssss.carone.LiveLoadControl", false, cl)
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
            return ""
        }
        return sb.toString()
    }
}
