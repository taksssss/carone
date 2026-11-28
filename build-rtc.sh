#!/usr/bin/env bash
# 编译浏览器模式用的 WebRTC 原生库（libwheelplay-rtc.so）。
#
# 为什么是原生的：浏览器要的是 WebRTC，而我们要**把对端的 H.264 原样塞进去**
# （不重编码）。libwebrtc 的 Java 层不暴露这个入口，所以用 libdatachannel +
# mbedTLS + libSRTP 自己做一条直通轨道 —— 这部分来自 wheelplay（GPLv3），
# 出处与依赖许可见 README.md 的「致谢」。
#
# 用法：./build-rtc.sh
#   产物：libs/jni/lib/arm64-v8a/libwheelplay-rtc.so（会被 build.sh 打进 APK）
#   第一次跑要拉 mbedtls / libdatachannel 的源码，约 5 分钟；之后是增量编译。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
ROOT_WIN="$(cygpath -m "$ROOT")"
NDK="${ANDROID_NDK_ROOT:-D:/Android/Sdk/ndk/27.2.12479018}"
ABI="${ABI:-arm64-v8a}"
API="${API:-32}"

if [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
  echo "!! 找不到 NDK：$NDK" >&2
  echo "   设一下 ANDROID_NDK_ROOT，或者把上面那行的默认值改成你的路径" >&2
  exit 1
fi

BUILD="$ROOT_WIN/native/rtc/build"
echo "==> 配置（$ABI / android-$API）"
cmake -B "$BUILD" -S "$ROOT_WIN/native/rtc" -GNinja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API" \
  -DCMAKE_BUILD_TYPE=Release

echo "==> 编译"
cmake --build "$BUILD" -j"${JOBS:-8}"

STRIP="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-strip.exe"
[ -x "$STRIP" ] || STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

OUT="$ROOT/libs/jni/lib/$ABI"
mkdir -p "$OUT"
echo "==> 剥符号"
"$STRIP" --strip-unneeded -o "$OUT/libwheelplay-rtc.so" "$BUILD/libwheelplay-rtc.so"
ls -la "$OUT/libwheelplay-rtc.so"
echo "==> 完成。现在跑 ./build.sh 会把它打进 APK 的 lib/$ABI/"
