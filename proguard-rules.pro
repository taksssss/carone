# R8 混淆规则（CarOne）。0.1 之后第五轮起，build.sh 的 dex 步骤从 D8 换成 R8：
# 压缩 + 混淆 + 优化一步到位，映射表输出到 build/mapping.txt（崩溃报告 retrace 用）。
#
# standalone R8 **不解析 manifest**（AGP 才会自动生成四大件的 keep），
# 所以这里所有「按名字找到」的类都要自己写。
#
# 规则分四类，改之前先看清是哪类：
#   ① manifest 组件       —— 动了直接开不了机
#   ② 反射入口            —— M3Deps 按类名/方法名点名，动了静默降级
#   ③ 枚举/native/行号     —— 标准保留项
#   ④ -dontwarn           —— 桌面 JDK 视角下不存在的类，只告警不中断

# ------------------------------------------------------------ ① manifest 组件
# manifest 里写的是全类名，系统按名字实例化 —— 重命名 = 开机即崩。
-keep class io.github.taksssss.carone.DbgApp
-keep class io.github.taksssss.carone.DbgActivity
# KeepAliveService 同上：通知按钮的 PendingIntent 里写的是它的全类名
# （Intent(ctx, KeepAliveService::class.java)），改名 = 点按钮就
# ActivityNotFoundException。下面的 * extends android.app.Service 通配
# 本来也能兜住，显式写一条是防止以后有人收窄那条通配。
-keep class io.github.taksssss.carone.KeepAliveService

# 兜底：以后再加 Activity/Service/Receiver/Provider 不用回来改这里。
# View 那条是给将来可能出现的自定义 View（XML  inflate 走两参构造）留的。
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Application
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# ------------------------------------------------------------ ② 反射入口
# M3Deps.CRITICAL 里那一串按名字 Class.forName 的类：名字一动，
# 启动自检就误判「缺件」→ 静默退回本地解码器（画面还在，但硬解通路丢了，
# 日志里只有一行 Dependency check failed，很难查）。
-keep class androidx.media3.** { *; }
-keep class androidx.collection.** { *; }
-keep class androidx.annotation.** { *; }

# LiveLoadControl：M3Deps.loadControlHoles 按类名反射拿到它，再按
# LoadControl 接口的方法名逐个 getMethod 解析。类名或方法名被改，
# 每个方法都报 "not implemented"，一样是静默退回本地解码。
-keep class io.github.taksssss.carone.LiveLoadControl { *; }

# guava 的 AbstractFuture 静态初始化里按字段名反射
# （getDeclaredField("value"/"listeners"/"waiters") 拿 Unsafe 偏移）。
# Android 上 Unsafe 不可用会兜底到 SafeAtomicHelper，但兜底路径也依赖
# 这些字段名一致，整类保留最省心。
-keep class com.google.common.util.concurrent.** { *; }

# M3Deps.CRITICAL / m3Version / loadControlHoles 按名字点名的**其余**类。
# 0.1 之后第五轮加 R8 后实测漏了三个：com.google.common.collect.ImmutableList
# （上面只保了 util.concurrent，collect 包没保）、kotlin.Unit、
# kotlin.enums.EnumEntries（stdlib 在 R8 眼里也是输入 jar，一样会被改名/删掉）
# —— dex 里三个原名全部消失，启动自检立刻报「media3 依赖不全」。
# 这条清单是 M3Deps.kt 的镜像：**改 CRITICAL 时这里同步加**。
# （MediaLibraryInfo / LoadControl 被上面的 androidx.media3.** 覆盖，不重复写。）
-keep class androidx.media3.common.util.Util
-keep class androidx.media3.common.Format
-keep class androidx.media3.exoplayer.ExoPlayer
-keep class androidx.media3.exoplayer.DefaultRenderersFactory
-keep class androidx.media3.exoplayer.source.SampleQueue
-keep class androidx.media3.exoplayer.source.SinglePeriodTimeline
-keep class androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
-keep class androidx.media3.exoplayer.video.MediaCodecVideoRenderer
-keep class androidx.media3.exoplayer.video.VideoFrameReleaseControl
-keep class androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecAdapter
-keep class androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecCallback
-keep class androidx.collection.CircularIntArray
-keep class com.google.common.collect.ImmutableList
-keep class com.google.common.util.concurrent.ListenableFuture
-keep class com.google.common.util.concurrent.internal.InternalFutureFailureAccess
-keep class com.google.common.util.concurrent.internal.InternalFutures
-keep class kotlin.Unit
-keep class kotlin.enums.EnumEntries
-keep class androidx.annotation.RequiresOptIn

# ------------------------------------------------------------ ③ 标准保留项
# 枚举：values()/valueOf() 同时防 R8 full mode 的「枚举拆箱」。
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# native 方法：JNI 按名字找，改了就是 UnsatisfiedLinkError。
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 崩溃报告可读性：保行号和源文件名。映射表在 build/mapping.txt，
# 日志里看到 a.b.c() 这类混淆名时拿它 retrace。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ------------------------------------------------------------ ④ 缺类只告警
# 这些类在输入 jar 里不存在，R8 每条 missing class 都会 warning，不加就直接
# 编译失败（D8 不查缺类，所以以前遇不到；R8 full mode 会）。逐个说明：
#  - org.jetbrains.annotations.**：kotlinc 给每个空判断都挂 @Nullable/@NotNull，
#    但它的 jar（org.jetbrains:annotations）没被 fetch-deps.sh 拉下来。
#    注解 CLASS 保留期、运行时不读，缺了无害。
#  - kotlin.annotations.jvm.**：media3-common 的 @NonNullApi 元注解引用，
#    同样不在 stdlib jar 里，无害。
#  - androidx.media3.**：media3 的 R 类（androidx.media3.exoplayer.R$string 等）
#    是 AGP 构建时才生成的库资源表，standalone 构建没有；引用它的是
#    DownloadNotificationHelper 那条下载通知路径，本应用不用下载功能，
#    代码留着也不会走到。
-dontwarn java.lang.management.**
-dontwarn sun.misc.Unsafe
-dontwarn javax.annotation.**
-dontwarn javax.lang.model.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.annotations.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlin.annotations.jvm.**
-dontwarn androidx.media3.**

# ------------------------------------------------------------ ⑤ WebRTC 直通轨道
# JNI 按「包名 + 类名 + 方法名」找符号（`Java_io_github_taksssss_carone_RtcNative_*`），
# 类被改名之后 native 侧就找不到它了 —— 症状是 `UnsatisfiedLinkError`，一开画面就崩。
-keep class io.github.taksssss.carone.RtcNative { *; }
-keepclasseswithmembernames class io.github.taksssss.carone.RtcNative { native <methods>; }

# ------------------------------------------------------------ ⑥ WebRTC —— 旧实现已移除
# 0.3.2 把明文链路改成了 JPEG 图片流，WebRTC 整条删除（连同 12MB 的 .so）。
# 类都不在输入里了，keep 会变成「匹配不到任何东西」的噪音，一并删掉。
#
# 哪天要恢复：把 webrtc 的 jar 与 .so 放回 libs/，再把这几条加回来：
#   -keep class org.webrtc.** { *; }
#   -keep class org.jni_zero.** { *; }        # 少了它一启动就 ClassNotFoundException
#   -keep class org.webrtc.audio.** { *; }
#   -dontwarn org.jni_zero.**
#   -dontwarn org.webrtc.**
# WebRTC 的 jar 里带 androidx.annotation 的注解引用（编译期罢了，运行时不读）。
# 本工程刻意不引 androidx，所以这里的缺类只告警不报错。
-dontwarn androidx.annotation.**
