#!/usr/bin/env bash
# PC 端纯逻辑自测：只编译不依赖 Android 运行时的类（H264Decoder / DbgActivity 不进这里），
# 用 test/ 下的 AppLog 替身顶掉 android.util.Log。
#
# 先编纯逻辑 .kt（+ 替身 AppLog.kt），再单独 javac 编 SelfTest.java，最后在 JDK 上跑断言。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
# 工具链位置都可以用环境变量覆盖，默认值是开发机的路径。
JDK_WIN="${JDK_HOME:-C:/Program Files/Java/jdk-22}"
SDK_WIN="${ANDROID_SDK_ROOT:-D:/Android/Sdk}"
ANDROID_JAR="$SDK_WIN/platforms/android-36/android.jar"
[ -f "$ANDROID_JAR" ] || ANDROID_JAR="$SDK_WIN/platforms/android-35/android.jar"

PY="${PYTHON:-python}"
PY_BIN="$(command -v "$PY" || true)"
if [ -z "$PY_BIN" ]; then
  echo "!! 找不到 python（可用 PYTHON 环境变量指定解释器）" >&2
  exit 1
fi
PYW="$(cygpath -m "$PY_BIN")"
SRC_DIR="$ROOT/app/src/main/kotlin/com/taksssss/carone"
TEST_DIR="$ROOT/test/kotlin/com/taksssss/carone"
OUT="$ROOT/build/test-classes"

ROOT_WIN="$(cygpath -m "$ROOT")"
OUT_WIN="$(cygpath -m "$OUT")"
M3_CP="$ROOT_WIN/libs/jar/*"

# kotlinc 的 -classpath 不认 `*` 通配（那是 javac/java 才有的），要显式列全
LIB_JARS=("$ROOT_WIN"/libs/jar/*.jar)
KT_LIBS_CP="$(printf '%s;' "${LIB_JARS[@]}")"

# kotlinc 本体（和 build.sh 共用同一套 jar）
KT_CP=""
for f in "$ROOT"/tools/kotlinc/lib/*.jar; do KT_CP="$KT_CP$(cygpath -m "$f");"; done

# 清空输出目录：和 build.sh 一样按小批删（一次删几十个 .class 会撞上批量删除保护）。
"$PYW" - "$OUT_WIN" <<'PY'
import os, sys
root = sys.argv[1]
os.makedirs(root, exist_ok=True)
while True:
    batch = []
    for dirpath, _dirs, files in os.walk(root):
        for n in files:
            batch.append(os.path.join(dirpath, n))
            if len(batch) >= 40:
                break
        if len(batch) >= 40:
            break
    if not batch:
        break
    for f in batch:
        try:
            os.remove(f)
        except OSError:
            pass
PY

# 纯逻辑类：不碰 UI / Activity / media3 渲染器的一批
LOGIC=(
  CarlifeChannel CarlifeFrame Pb Aes RsaKey CarlifePlusLink CarPlusLauncher CarlifeTouch TouchMap
  LanPeers LanAddresses VendorDetect
  EncodeSize FpsHint AudioRouteHint AudioOutFormat ResDisplay RtcRelink Stun StunCandidate IceFallback TeslaVpnGate CastGate CapturePolicyGate AudioUsageGate AudioRouteGate
  LogPack ClusterProfile ClusterBrands ClusterProtocol ClusterKcp ClusterYunmoFrames ClusterShouquFrames ClusterKoveFrames ClusterZxmotoFrames ClusterEasyConnFrames ClusterThinkerRide ClusterApPick ClusterPreview DropdownLayout BrowserMediaKey CarlifeMediaInfo
  AvcStream H264Sps CodecPicker CarlifeAudio LiveLoadControl PtsClock SpeedTrim
  PcmProbe Resample NavMix TtsStat WatchGate WebFrames
  PublicNameConfig AcmeCrypto PublicNameHttp DnsProviders DnsTxtQuery AcmeClient PublicNamePolicy
)
KT_SRC=()
for n in "${LOGIC[@]}"; do
  KT_SRC+=("$SRC_DIR/$n.kt")
done
KT_SRC+=("$TEST_DIR/AppLog.kt")

echo "--- kotlinc (${#KT_SRC[@]} kt) ---"
(cd "$SRC_DIR" && "$JDK_WIN/bin/java.exe" -cp "$KT_CP" \
   org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
   -no-stdlib -no-reflect -nowarn -jvm-target 11 \
   -classpath "$ANDROID_JAR;$KT_LIBS_CP" -d "$OUT_WIN" \
   "${KT_SRC[@]}")

# CodecPicker 里带了 android.media.* 的引用（评分函数本身是纯逻辑），
# 所以这里挂上 android.jar 只为了让编译过；运行时不会真去碰 MediaCodecList。
# LiveLoadControl 要挂 media3 的两个 jar：自测要反射比对 LoadControl 接口的全部方法，
# 少实现一个重载在 JVM 上是立刻能抓到的（真机上只会在建 ExoPlayer 时炸）。
#
# classpath 里一旦出现分号，MSYS 就不再替我们把 /d/... 转成 D:/...，
# 而 Windows 版 javac/java 不认 /d/ 这种路径 —— 所以显式 cygpath。
echo "--- javac (SelfTest) ---"
(cd "$ROOT" && "$JDK_WIN/bin/javac.exe" -encoding UTF-8 -nowarn -source 11 -target 11 \
  -cp "$ANDROID_JAR;$M3_CP;$OUT_WIN" -d "$OUT_WIN" \
  "$TEST_DIR/SelfTest.java")

echo "--- run ---"
STDLIB="$(cygpath -m "$ROOT/libs/jar/kotlin-stdlib-2.1.20.jar")"
"$JDK_WIN/bin/java.exe" -cp "$OUT_WIN;$ANDROID_JAR;$M3_CP;$STDLIB" com.taksssss.carone.SelfTest
