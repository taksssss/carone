#!/usr/bin/env bash
# 拉取构建所需的全部第三方依赖（本工程不用 Gradle，依赖得自己摊开成 jar）。
#
#   libs/jar/          media3（ExoPlayer）及其传递依赖 —— 编译期 classpath
#   tools/kotlinc/lib/ Kotlin 编译器本体与依赖 —— kotlinc 跑在 JVM 上，靠这堆 jar 启动
#
# clone 之后跑一次即可；两个目录都已存在完整文件时本脚本什么都不做。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
V="1.11.1"
GM="https://dl.google.com/dl/android/maven2"
MC="https://repo1.maven.org/maven2"

mkdir -p "$ROOT/libs/raw" "$ROOT/libs/jar"

echo "==> media3 $V"
for m in media3-exoplayer media3-common media3-decoder media3-container \
         media3-extractor media3-datasource media3-database; do
  out="$ROOT/libs/raw/$m-$V.aar"
  if [ ! -f "$out" ]; then
    echo "    下载 $m"
    curl -sS -f --max-time 120 -o "$out" "$GM/androidx/media3/$m/$V/$m-$V.aar"
  fi
  unzip -o -q "$out" classes.jar -d "$ROOT/libs/raw/.x"
  mv "$ROOT/libs/raw/.x/classes.jar" "$ROOT/libs/jar/$m-$V.jar"
done
rm -rf "$ROOT/libs/raw/.x"

echo "==> 传递依赖"
# androidx.collection：AsynchronousMediaCodecCallback 里用了 CircularIntArray。
# 漏了它 → ExoPlayer 播放线程 NoClassDefFoundError，一开播就崩。
[ -f "$ROOT/libs/jar/collection-1.2.0.jar" ] || \
  curl -sS -f --max-time 120 -o "$ROOT/libs/jar/collection-1.2.0.jar" \
    "$GM/androidx/collection/collection/1.2.0/collection-1.2.0.jar"
# failureaccess：guava 的 AbstractFuture 直接继承它，缺了整条 ListenableFuture 通路都炸。
[ -f "$ROOT/libs/jar/failureaccess-1.0.2.jar" ] || \
  curl -sS -f --max-time 120 -o "$ROOT/libs/jar/failureaccess-1.0.2.jar" \
    "$MC/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar"
[ -f "$ROOT/libs/jar/j2objc-annotations-2.8.jar" ] || \
  curl -sS -f --max-time 120 -o "$ROOT/libs/jar/j2objc-annotations-2.8.jar" \
    "$MC/com/google/j2objc/j2objc-annotations/2.8/j2objc-annotations-2.8.jar"
# exifinterface：media3-datasource 的 BitmapUtil 里 new 了它。我们不放图片，
# 但「可达」就够了 —— 少一个悬在头上的 NoClassDefFoundError。
if [ ! -f "$ROOT/libs/jar/exifinterface-1.3.7.jar" ]; then
  curl -sS -f --max-time 120 -o "$ROOT/libs/raw/exifinterface-1.3.7.aar" \
    "$GM/androidx/exifinterface/exifinterface/1.3.7/exifinterface-1.3.7.aar"
  unzip -o -q "$ROOT/libs/raw/exifinterface-1.3.7.aar" classes.jar -d "$ROOT/libs/raw/.x"
  mv "$ROOT/libs/raw/.x/classes.jar" "$ROOT/libs/jar/exifinterface-1.3.7.jar"
  rm -rf "$ROOT/libs/raw/.x"
fi

echo "==> 其余依赖"
[ -f "$ROOT/libs/jar/guava-33.3.1-android.jar" ] || \
  curl -sS -f --max-time 180 -o "$ROOT/libs/jar/guava-33.3.1-android.jar" \
    "$MC/com/google/guava/guava/33.3.1-android/guava-33.3.1-android.jar"
# annotation 1.9：media3 1.11 用到了 RequiresOptIn 一族注解（1.7 没有）
[ -f "$ROOT/libs/jar/annotation-jvm-1.9.1.jar" ] || \
  curl -sS -f --max-time 120 -o "$ROOT/libs/jar/annotation-jvm-1.9.1.jar" \
    "$GM/androidx/annotation/annotation-jvm/1.9.1/annotation-jvm-1.9.1.jar"
# annotation-experimental：androidx.annotation.RequiresOptIn 就在这里定义。
# 它不是 annotation 模块的成员，找错地方会白跑一趟。
if [ ! -f "$ROOT/libs/jar/annotation-experimental-1.5.1.jar" ]; then
  curl -sS -f --max-time 120 -o "$ROOT/libs/raw/annotation-experimental-1.5.1.aar" \
    "$GM/androidx/annotation/annotation-experimental/1.5.1/annotation-experimental-1.5.1.aar"
  unzip -o -q "$ROOT/libs/raw/annotation-experimental-1.5.1.aar" classes.jar -d "$ROOT/libs/raw/.x"
  mv "$ROOT/libs/raw/.x/classes.jar" "$ROOT/libs/jar/annotation-experimental-1.5.1.jar"
  rm -rf "$ROOT/libs/raw/.x"
fi
# kotlin-stdlib：media3 1.11 里有 Kotlin 源码（kotlin.enums.EnumEntries 已跑在常用路径上），
# 但 POM 里不写它（那条依赖只存在于 Gradle metadata 里），只能手动补。
# 版本必须和 kotlinc 一致（2.1.20），否则编译能过、运行缺符号。
[ -f "$ROOT/libs/jar/kotlin-stdlib-2.1.20.jar" ] || \
  curl -sS -f --max-time 180 -o "$ROOT/libs/jar/kotlin-stdlib-2.1.20.jar" \
    "$MC/org/jetbrains/kotlin/kotlin-stdlib/2.1.20/kotlin-stdlib-2.1.20.jar"

ls -la "$ROOT/libs/jar" | awk '{printf "%10s  %s\n", $5, $9}'

# ---------------------------------------------------------------- Kotlin 编译器
KV="2.1.20"
mkdir -p "$ROOT/tools/kotlinc/lib"
echo "==> kotlinc $KV"
# kotlinc 只是 JVM 上的一个 main，这些 jar 就是它的 classpath。
# 键是 Maven 坐标路径，值是落地文件名。
fetch_kt() { # $1=坐标路径  $2=文件名
  [ -f "$ROOT/tools/kotlinc/lib/$2" ] && return 0
  curl -sS -f --max-time 300 -o "$ROOT/tools/kotlinc/lib/$2" \
    "$MC/$1/$2" || { echo "!! 拉取失败：$2" >&2; exit 1; }
}
fetch_kt "org/jetbrains/kotlin/kotlin-compiler-embeddable/$KV" "kotlin-compiler-embeddable-$KV.jar"
fetch_kt "org/jetbrains/kotlin/kotlin-daemon-embeddable/$KV"   "kotlin-daemon-embeddable-$KV.jar"
fetch_kt "org/jetbrains/kotlin/kotlin-reflect/$KV"             "kotlin-reflect-$KV.jar"
fetch_kt "org/jetbrains/kotlin/kotlin-script-runtime/$KV"      "kotlin-script-runtime-$KV.jar"
fetch_kt "org/jetbrains/kotlin/kotlin-stdlib/$KV"              "kotlin-stdlib-$KV.jar"
fetch_kt "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0" "kotlinx-coroutines-core-jvm-1.9.0.jar"
fetch_kt "org/jetbrains/kotlinx/kotlinx-coroutines-jdk8/1.9.0"     "kotlinx-coroutines-jdk8-1.9.0.jar"
fetch_kt "org/jetbrains/annotations/13.0"                      "annotations-13.0.jar"
fetch_kt "org/jetbrains/intellij/deps/trove4j/1.0.20200330"    "trove4j-1.0.20200330.jar"

WRV="150.7871.04"
echo "==> WebRTC $WRV（浏览器模式用）"
# 这是一份 aar：classes.jar 当编译期 classpath，jni/arm64-v8a/*.so 打进 APK 的 lib/。
# 只取 arm64：用户机是 arm64，全 ABI 会把包撑到 40MB+。
if [ ! -f "$ROOT/libs/jar/webrtc-150.jar" ] || [ ! -f "$ROOT/libs/jni/lib/arm64-v8a/libjingle_peerconnection_so.so" ]; then
  curl -sS -f --max-time 600 -o "$ROOT/libs/raw/webrtc-$WRV.aar" \
    "$MC/io/github/webrtc-sdk/android/$WRV/android-$WRV.aar" \
    || { echo "!! 拉取失败：webrtc aar" >&2; exit 1; }
  mkdir -p "$ROOT/libs/jni/lib/arm64-v8a"
  (cd "$ROOT/libs/raw" && unzip -oq "webrtc-$WRV.aar" \
     classes.jar jni/arm64-v8a/libjingle_peerconnection_so.so)
  mv "$ROOT/libs/raw/classes.jar" "$ROOT/libs/jar/webrtc-150.jar"
  mv "$ROOT/libs/raw/jni/arm64-v8a/libjingle_peerconnection_so.so" \
     "$ROOT/libs/jni/lib/arm64-v8a/"
fi

ls -la "$ROOT/tools/kotlinc/lib" | awk '{printf "%10s  %s\n", $5, $9}'
echo "==> 完成，现在可以跑 ./build.sh（需要 JDK 21+ 与 Android SDK build-tools 35）"
