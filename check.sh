#!/usr/bin/env bash
# 只编译、不打包 —— 迁移期用来快速看编译错误（build.sh 全套要 dex + 签名，慢）。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
ROOT_WIN="$(cygpath -m "$ROOT")"
JDK_WIN="${JDK_HOME:-C:/Program Files/Java/jdk-22}"
SDK_WIN="${ANDROID_SDK_ROOT:-D:/Android/Sdk}"
ANDROID_JAR="$SDK_WIN/platforms/android-36/android.jar"
[ -f "$ANDROID_JAR" ] || ANDROID_JAR="$SDK_WIN/platforms/android-35/android.jar"
SRC_DIR="$ROOT/app/src/main/kotlin"
OUT="$ROOT_WIN/build/classes"

KT_CP=""
for f in "$ROOT"/tools/kotlinc/lib/*.jar; do KT_CP="$KT_CP$(cygpath -m "$f");"; done
LIB_JARS=("$ROOT_WIN"/libs/jar/*.jar)
LIBS_CP="$(printf '%s;' "${LIB_JARS[@]}")"

rm -rf "$ROOT/build/classes"
mkdir -p "$ROOT/build/classes"

KT_FILES="$(cd "$SRC_DIR" && find . -name '*.kt' | sort | tr '\n' ' ')"
JV_FILES="$(cd "$SRC_DIR" && find . -name '*.java' | sort | tr '\n' ' ')"

# ---- `when` 重复条件闸门 -------------------------------------------------
# Kotlin 的 `when` 只取**第一个**命中的分支，条件写重了后面那份永远不执行，
# 而且 -nowarn 会把编译器的提醒吞掉。0.3.1 就是这么坏的：V216 留下的
# 「老页面在问 WebRTC，回 GO 让它重载」挡在真正的 RTC 分支前面 —— 页面收到 GO
# 就重载、重载又发 offer、又收 GO，现场表现是「画面一直在闪」。
# 0.3.1 之后 WebRTC 整条删了（明文改走 JPEG 图片流），所以现在是「最多一处」。
DUP_RTC="$(grep -c 's.startsWith("RTC ")' "$ROOT/app/src/main/kotlin/io/github/taksssss/carone/WebBridge.kt" || true)"
if [ "${DUP_RTC:-0}" -gt 1 ]; then
  echo "!! WebBridge 里 s.startsWith(\"RTC \") 出现了 $DUP_RTC 次（最多 1 次）：" >&2
  echo "   条件重复时 when 只走第一个分支，后面的永远不执行。" >&2
  exit 1
fi

if [ -n "$KT_FILES" ]; then
  echo "--- kotlinc ($(printf '%s' "$KT_FILES" | wc -w) kt) ---"
  (cd "$SRC_DIR" && "$JDK_WIN/bin/java.exe" -cp "$KT_CP" \
     org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
     -no-stdlib -no-reflect -nowarn -jvm-target 11 \
     -classpath "$ANDROID_JAR;$LIBS_CP" -d "$OUT" \
     $KT_FILES $JV_FILES) || { echo "kotlinc FAILED"; exit 1; }
fi

if [ -n "$JV_FILES" ]; then
  echo "--- javac ($(printf '%s' "$JV_FILES" | wc -w) java) ---"
  (cd "$SRC_DIR" && "$JDK_WIN/bin/javac.exe" -encoding UTF-8 -source 11 -target 11 -nowarn \
     -cp "$ANDROID_JAR;$LIBS_CP;$OUT" -d "$OUT" $JV_FILES) || { echo "javac FAILED"; exit 1; }
fi
echo "==> OK  $(find "$ROOT/build/classes" -name '*.class' | wc -l) classes"
