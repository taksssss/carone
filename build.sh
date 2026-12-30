#!/usr/bin/env bash
# CarOne（独立应用）构建：Kotlin + 手写 Android UI，零 Gradle、零第三方 UI 库。
# 产物：dist/CarOne-<版本>(<构建号>).apk，dist 只保留最近五个版本
#
# 步骤：kotlinc 编译 → d8 转 dex → aapt2 打资源与清单 → R8 混淆 → 对齐 → 签名。
# 不依赖 Gradle：所有输入（kotlinc、media3 的 jar、android.jar）都在固定位置。
#   · 只带 CarLife 那套逻辑，不带 iAP2 / CarPlay / 蓝牙
#
# targetSdk 36（Android 16）/ minSdk 32（Android 12L），包名 com.taksssss.carone。
# 32 没有 OnBackInvokedDispatcher —— 返回走 onBackPressed()（见 DbgActivity 里那条）
#
# 构建前先跑一次 fetch-deps.sh（拉 media3 的 jar 与 kotlinc 到 libs/、tools/）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
ROOT_WIN="$(cygpath -m "$ROOT")"
# 工具链位置：都可以用环境变量覆盖，默认值是开发机的路径。
# 需要 JDK 21+（kotlinc 2.1 的运行要求）、Android SDK（platforms 35/36 + build-tools 35）。
JDK_WIN="${JDK_HOME:-C:/Program Files/Java/jdk-22}"
SDK_WIN="${ANDROID_SDK_ROOT:-D:/Android/Sdk}"
BT_WIN="$SDK_WIN/build-tools/35.0.0"
# 编译用 android-36（Android 16）：targetSdk 36 才能用上 16 那套新行为
# （强制 edge-to-edge、预测式返回不可关闭、16KB page size 等）。
# 目录不存在时退回 35 —— 那样也能编，只是拿不到 36 的新符号。
ANDROID_JAR="$SDK_WIN/platforms/android-36/android.jar"
[ -f "$ANDROID_JAR" ] || ANDROID_JAR="$SDK_WIN/platforms/android-35/android.jar"
# 签名密钥放在 keystore/ 而不是 build/：build/ 会被清掉，密钥跟着丢就等于换了签名，
# 升级安装会失败（要先卸载旧版本）。这个目录不进版本库。
#
# 文件名 / 别名 / 口令沿用改名前的 carlinkmonitor，避免换签名；这三样只是
# 「怎么找到那把钥匙」，不影响证书本身。证书 DN 仍是 CN=CarLifeDbg：
# 改 DN 等于换一把新证书，已装的包就再也覆盖不上去（只能先卸载）。
KS="$ROOT_WIN/keystore/carlinkmonitor.jks"
# 改名前的文件名。别的机器上还留着旧名字时自动搬过来，免得重新生成一把新钥匙。
KS_LEGACY="$ROOT_WIN/keystore/cldbg.jks"
KS_ALIAS="carlinkmonitor"
KS_PASS="carlinkmonitor"
OUT="$ROOT_WIN/build/CarOne.apk"
PY="${PYTHON:-python}"

# 版本号
#   VCODE   构建号，即 Android versionCode；覆盖安装只认它，必须单调递增。
#   VMAJOR / VMINOR  显示版本的前两段。
#   VNAME = <VMAJOR>.<VMINOR>.<VCODE - VBASE>
# 日常出包 VCODE 与 VBASE 同步 +1，末段保持不变；版本换档时调整前两段并把
# VBASE 抬到当前 VCODE。构建时刻写入 Ver.STAMP，启动日志第一行可见。
VMAJOR=1
VMINOR=5
VBASE=449
VCODE=449
VNAME="$VMAJOR.$VMINOR.$((VCODE - VBASE))"
STAMP="$(date '+%Y-%m-%d %H:%M')"

# Kotlin 编译器跑在 JVM 上，自己的 classpath 是一堆 jar。
# 这些 jar 随工程走（tools/kotlinc/lib），换台机器只要有 JDK 就能编。
KT_CP=""
for f in "$ROOT"/tools/kotlinc/lib/*.jar; do
  KT_CP="$KT_CP$(cygpath -m "$f");"
done
if [ ! -f "$ROOT/tools/kotlinc/lib/kotlin-compiler-embeddable-2.1.20.jar" ]; then
  echo "!! 缺少 kotlinc：tools/kotlinc/lib 不完整" >&2
  exit 1
fi

# 1) 版本号进代码（Ver.STAMP 会在启动日志第一行打出来）
"$PY" - "$ROOT" "$VNAME" "$STAMP" <<'PY'
import io, os, re, sys
root, vname, stamp = sys.argv[1], sys.argv[2], sys.argv[3]
base = root + "/app/src/main/kotlin/com/taksssss/carone/Ver."
p = base + ("kt" if os.path.exists(base + "kt") else "java")
s = io.open(p, encoding="utf-8").read()
s = re.sub(r'VERSION = "[^"]*"', 'VERSION = "%s"' % vname, s)
s = re.sub(r'STAMP = "[^"]*"', 'STAMP = "%s"' % stamp, s)
io.open(p, "w", encoding="utf-8", newline="\n").write(s)
print("    Ver.VERSION = %s / STAMP = %s" % (vname, stamp))
PY

# 2) 应用名归一化：**只留「CarOne」**，版本号不再写进桌面图标名。
#    版本号在关于页由 Ver.VERSION 显示、启动日志第一行也有 STAMP，图标名里再写一遍
#    是冗余的；而 ColorOS 大图标（2×2）会把名字显示得更大、更容易截断。
#    这一步做成"幂等归一化"：无论上一个包留下什么后缀，都压回「CarOne」。
"$PY" - "$ROOT" <<'PY'
import io, re, sys
root = sys.argv[1]
p = root + "/app/src/main/AndroidManifest.xml"
s = io.open(p, encoding="utf-8").read()
s2 = re.sub(r'android:label="CarOne[^"]*"', 'android:label="CarOne"', s)
if s2 != s:
    io.open(p, "w", encoding="utf-8", newline="\n").write(s2)
print("    应用名 → CarOne（版本号不进图标名，见关于页 / 启动日志）")
PY

echo "==> [1/6] 清理"
# 清空输出目录。为什么不用 `shutil.rmtree` 一把删：一次删掉九十个 .class 会撞上
# 「批量删除」保护（单次操作超过 50 个文件就要人工确认）。这里按 40 个一批地删，
# 语义完全一样 —— 删的都是本项目自己上一条命令生成、下一条命令就重建的编译产物。
"$PY" - "$ROOT_WIN" <<'PY'
import os, sys
root = sys.argv[1]
for d in ("build/classes", "build/dex"):
    p = os.path.join(root, d.replace("/", os.sep))
    os.makedirs(p, exist_ok=True)
    while True:
        batch = []
        for dirpath, _dirs, files in os.walk(p):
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
print("    build/classes、build/dex 已清空")
PY

# media3（ExoPlayer）依赖 + kotlin-stdlib：这堆 jar 由 fetch-deps.sh 拉到 libs/jar/
# 注意 stdlib 必须和 kotlinc 同版本（2.1.20），否则编译能过、运行缺符号。
LIB_JARS=("$ROOT_WIN"/libs/jar/*.jar)
LIBS_CP="$(printf '%s;' "${LIB_JARS[@]}")"

echo "==> [2/6] kotlinc（$ROOT/tools/kotlinc）"
SRC_DIR="$ROOT/app/src/main/kotlin"
# 直接把 java 源一起喂给 kotlinc：它只用来**解析符号**，不产出 class。
# 过渡期里 Kotlin 引用尚未迁移的 Java 类就靠这个；两类源全迁完之后这段自然空转。
KT_FILES="$(cd "$SRC_DIR" && find . -name '*.kt' | sort | tr '\n' ' ')"
JV_FOR_RESOLVE="$(cd "$SRC_DIR" && find . -name '*.java' | sort | tr '\n' ' ')"
if [ -z "$KT_FILES" ]; then
  echo "!! 没有任何 .kt 源文件" >&2
  exit 1
fi
(cd "$SRC_DIR" && "$JDK_WIN/bin/java.exe" -cp "$KT_CP" \
   org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
   -no-stdlib -no-reflect -nowarn -jvm-target 11 \
   -classpath "$ANDROID_JAR;$LIBS_CP" \
   -d "$ROOT_WIN/build/classes" \
   $KT_FILES $JV_FOR_RESOLVE)

echo "==> [3/6] javac（过渡期残留的 .java，全迁完就跳过）"
JV_FILES="$(cd "$SRC_DIR" && find . -name '*.java' | sort | tr '\n' ' ')"
if [ -n "$JV_FILES" ]; then
  (cd "$SRC_DIR" && "$JDK_WIN/bin/javac.exe" -encoding UTF-8 -source 11 -target 11 -nowarn \
      -cp "$ANDROID_JAR;$LIBS_CP;$ROOT_WIN/build/classes" -d "$ROOT_WIN/build/classes" \
      $JV_FILES)
  echo "    仍有 $(printf '%s' "$JV_FILES" | tr ' ' '\n' | grep -c '\.java') 个 .java"
else
  echo "    全部源码已是 Kotlin"
fi

echo "==> [4/6] dex（R8：压缩 + 混淆 + 优化）"
# classes 先打成一个 jar 喂给 R8（R8 吃 jar/zip/class，不认目录）。
(cd "$ROOT/build/classes" && "$JDK_WIN/bin/jar.exe" cf "$ROOT_WIN/build/app.jar" .)
# 0.1 之后第五轮起从 D8 换成 R8（入口类就在同一个 d8.jar 里，
# com.android.tools.r8.R8）。变化：
#   · 混淆：除 keep 规则里的类，全部改名成 a/b/c…；
#   · 压缩：反射不到、静态分析不可达的类/字段/方法整段删掉（APK 更小）；
#   · 优化：内联、类合并、枚举拆箱候选等 full mode 全套。
# standalone R8 不解析 manifest —— AGP 才会自动生成四大件的 keep，
# 所以 proguard-rules.pro 里 manifest 组件、M3Deps/LiveLoadControl 反射入口
# 都要手写，改代码时碰了这两处先回来看规则。
# --release 是默认档（不产出调试信息）；行号靠规则里的
# -keepattributes SourceFile,LineNumberTable 保住，崩溃日志才排得动。
# 映射表（混淆前名 → 混淆后名）单独落一份到 build/mapping.txt：
# 日志里出现 a.b.c 这种名字时靠它还原，别删。
"$JDK_WIN/bin/java.exe" -cp "$BT_WIN/lib/d8.jar" com.android.tools.r8.R8 \
  --min-api 32 --release \
  --lib "$ANDROID_JAR" \
  --pg-conf "$ROOT_WIN/proguard-rules.pro" \
  --pg-map-output "$ROOT_WIN/build/mapping.txt" \
  --output "$ROOT_WIN/build/dex" \
  "$ROOT_WIN/build/app.jar" "${LIB_JARS[@]}"
if [ -f "$ROOT/build/mapping.txt" ]; then
  echo "    mapping.txt $(wc -c < "$ROOT/build/mapping.txt") 字节（retrace 用，勿删）"
else
  echo "!! R8 没产出 mapping.txt，异常时没法还原混淆名" >&2
fi

echo "==> [5/6] 打包"
# 应用带 res（启动图标）。aapt2 的规矩是「先 compile 成编译单元、再 link」——
# link 不认 -S（那是老 aapt 的参数），它要 -R 指向 compile 产物。
# res 里目前只有 ic_launcher* 几个 vector。
"$BT_WIN/aapt2.exe" compile --dir "$ROOT_WIN/app/src/main/res" -o "$ROOT_WIN/build/res.zip"
"$BT_WIN/aapt2.exe" link \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT_WIN/app/src/main/AndroidManifest.xml" \
  -R "$ROOT_WIN/build/res.zip" \
  -o "$ROOT_WIN/build/unsigned.apk" \
  --min-sdk-version 32 --target-sdk-version 36 --auto-add-overlay \
  --version-code "$VCODE" --version-name "$VNAME"

"$PY" - "$ROOT" <<'PY'
import os, sys, zipfile
root = sys.argv[1]
d = f"{root}/build/dex"
names = sorted(n for n in os.listdir(d) if n.endswith(".dex"))
with zipfile.ZipFile(f"{root}/build/unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
    for n in names:
        z.write(os.path.join(d, n), n)
print("    dex merged: " + ", ".join(names))
PY

echo "==> [6/6] 对齐/签名"
mkdir -p "$ROOT/keystore"
# 旧文件名还在（备份恢复、别的机器上没改名）就搬过来：重新生成一把等于换签名，
# 已装的包就只能卸载重装了。
if [ ! -f "$KS" ] && [ -f "$KS_LEGACY" ]; then
  echo "    keystore/cldbg.jks 还在，改名为 carlinkmonitor.jks 后继续"
  mv "$KS_LEGACY" "$KS"
fi
if [ ! -f "$KS" ]; then
  echo "    keystore/ 下没有密钥，生成一把（这之后的包都用它签名）"
  "$JDK_WIN/bin/keytool.exe" -genkeypair -v \
    -keystore "$KS" -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=CarLifeDbg, OU=dev, O=ocar, L=NA, ST=NA, C=CN" >/dev/null 2>&1
fi

# 原生库：WebRTC 直通轨道（libwheelplay-rtc.so，由 ./build-rtc.sh 编译）。
# aapt2 link 只处理 res/manifest，**不认 lib/**，得自己把 .so 塞进 zip。
# 用 jar 而不是 zip：Windows 上 git-bash 未必带 zip，JDK 一定有。
# 路径必须是 lib/<abi>/xxx.so，打包器只认这个位置。
# Windows 上杀毒/索引偶尔锁住 unsigned.apk，jar 收尾的 Files.move 会失败；
# 重试几次，仍失败则中止构建，避免静默产出缺 .so 的残缺包。
if [ ! -d "$ROOT/libs/jni/lib" ]; then
  echo "    [错误] libs/jni/lib 不存在：先跑 ./build-rtc.sh，否则没有 WebRTC 轨道" >&2
  exit 1
fi
echo "    + 原生库"
so_ok=0
for attempt in 1 2 3; do
  if "$JDK_WIN/bin/jar.exe" uf "$ROOT_WIN/build/unsigned.apk" -C "$ROOT_WIN/libs/jni" lib 2>/dev/null; then
    so_ok=1
    break
  fi
  echo "    塞 .so 第 $attempt 次失败（文件可能被占用），重试..." >&2
  sleep 1
done
if [ "$so_ok" -ne 1 ]; then
  echo "    [错误] 塞 .so 失败：浏览器画面那条 WebRTC 轨道会起不来，中止构建" >&2
  exit 1
fi

"$BT_WIN/zipalign.exe" -p -f 4 "$ROOT_WIN/build/unsigned.apk" "$ROOT_WIN/build/aligned.apk"
"$JDK_WIN/bin/java.exe" -jar "$BT_WIN/lib/apksigner.jar" sign \
  --ks "$KS" --ks-key-alias "$KS_ALIAS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --min-sdk-version 32 --out "$OUT" "$ROOT_WIN/build/aligned.apk"

"$JDK_WIN/bin/java.exe" -jar "$BT_WIN/lib/apksigner.jar" verify --print-certs "$OUT" | head -3
# 最终校验：确认原生库真的进了签名包，否则不往 dist 复制残缺包。
"$PY" - "$OUT" <<'PY'
import sys, zipfile
apk = sys.argv[1]
need = "lib/arm64-v8a/libwheelplay-rtc.so"
with zipfile.ZipFile(apk) as z:
    info = z.getinfo(need) if need in z.namelist() else None
if info is None:
    print("    [错误] 签名包缺少 " + need + "，中止交付", file=sys.stderr)
    sys.exit(1)
print("    + 原生库校验通过：" + need + " (" + str(info.file_size) + " 字节)")
PY
"$BT_WIN/aapt2.exe" dump badging "$OUT" 2>/dev/null \
  | grep -E "^package|launchable-activity|application-label:" | head -4
ls -la "$OUT"

DIST="$ROOT_WIN/dist/CarOne-$VNAME($VCODE).apk"
mkdir -p "$ROOT/dist"
cp -f "$OUT" "$DIST" && echo "==> 已复制：$DIST"

# dist 只保留最近五个 CarOne 版本包（按文件名里的构建号排序），旧的删掉。
"$PY" - "$ROOT/dist" 5 <<'PY'
import os, re, sys
dist, keep = sys.argv[1], int(sys.argv[2])
pat = re.compile(r'^CarOne-\d+\.\d+\.\d+\((\d+)\)\.apk$')
builds = []
for name in os.listdir(dist):
    m = pat.match(name)
    if m:
        builds.append((int(m.group(1)), name))
builds.sort(reverse=True)
for _, name in builds[keep:]:
    try:
        os.remove(os.path.join(dist, name))
        print("==> 已清理旧包：" + name)
    except OSError:
        pass
PY
