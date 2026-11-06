# 车联小屏 · CarLinkMonitor

把手机自己变成「车机」：以虚拟 HU（head unit）的身份接在 **百度 CarLife+** 与本机之间，
把 Car+ 编好送出的 H.264 画面全屏显示出来，并把触摸坐标反向注入回去。

真车机在手边时用它对照 Car+ 的行为；不在车上时，它就是一块「手机里的车机副屏」。
不修改 Car+ 的任何代码，全部通信都走 `127.0.0.1` 回环，不联网、不代理外部流量。

- 包名 `com.taksss.carlinkmonitor`，minSdk 33 / targetSdk 36
- 46 个 Kotlin 文件、约 2.2 万行，零 Gradle、零 androidx 依赖
- 依赖只有 media3（ExoPlayer）—— 用作第二种解码/渲染路线

## 功能

| | |
|---|---|
| 七通道接入 | CMD / VIDEO / MEDIA / TTS / VR / TOUCH / DATA，全部在本机回环上按 CarLife 协议收发 |
| 连接模式 | **自动连接**（拉起车机端后连本机端口）/ **手动连接**（自己点一下，本机和局域网两头都找） |
| 分辨率协商 | 按屏幕原生尺寸报 `0x18007`，可选「最长边 1920」缩放档；遇到对端自有档位自动跟随（避免车机反复弹「需要确认修改分辨率」） |
| 双解码路线 | 本地 MediaCodec（低延迟）/ media3 ExoPlayer（更顺），可在设置里切换 |
| 音频直通 | MEDIA 通道的 PCM 写进 AudioTrack；导航播报单独切出来，在应用层混进同一条流 |
| 触摸注入 | 单指按下/移动/抬起，坐标按视频像素域映射 |
| 状态栏保活 | 前台服务 + 常驻通知（重连 / 退出），会话在后台继续 |
| 画中画 | 返回桌面或按 Home 时缩成浮窗接着播 |
| 调试面板 | 七通道字节计数、帧率遥测、编码参数、日志会话留档与一键导出 zip |

界面分四页：首页（连接状态与三项投屏设置）、投屏页（全屏画面 + 调试栏）、设置、关于。
外观按 ColorOS 17 的 Coui 设计令牌实现（卡片 28dp、页面边距 18dp、行高 56dp、56dp 实时磨砂胶囊底栏）。

## 运行条件

- Android 13（API 33）及以上，需要 `INTERNET` 权限（本机回环与局域网监听都用它）
- **自动连接模式**：需要 ColorOS 的「Car+ 车联」（`com.oplus.ocar`）与「CarLife+」（`com.baidu.carlife.oppo`）
- **手动连接模式**：**当前手机充当车机端** —— 在当前手机或局域网内其他手机中，打开车联，
  并选「百度CarLife+」通道的「无线连接」。这一档不碰 `com.oplus.ocar`，其他品牌的手机 / 平板
  也能当手机侧
- 不需要 root，不要任何存储/定位/蓝牙权限

**有一种「点一下」谁也替不了**：车机端（Car+）的七条端口不是它一起来就开的，要你在它的界面里
点一次「连接」，7240 才开始监听。本应用能做的是把车机端叫到前台、在旁边等着，
一旦端口开了就自动连上（日志里 `CMD connected`）。所以「开始连接」之后如果界面停在
「等待车机端」，去车机端界面点那一下就行 —— 应用会自己接上，回来就是画面。

界面与提示里一律叫**车机端**（就是 ColorOS 那个 Car+ 车联，`com.oplus.ocar`）：
「在车机端设置里关掉…」「去车机端界面点一下连接」。

手动连接则是你自己点「开始连接」之后才去找：先看本机 127.0.0.1（自己连自己这一档），
再看网关和整个局域网里有没有别的设备开着 7240，两边都没有就接着找。

### 连接模式

CarLife 的两个角色端口是分开的，**手机侧监听、车机侧连接**：

```
通道     手机侧（MD）  车机侧（HU）
CMD      7240         7200
VIDEO    8240         8200
MEDIA    9240         9200
TTS      9241         9201
VR       9242         9202
TOUCH    9340         9300
```

USB 场景里那串 `adb forward tcp:7200 tcp:7240` 就是这个意思：车机连自己的 7200，
经 adb 落到手机的 7240 上。本应用是**车机侧**，所以两种模式的差别只在「谁来触发」，
不在于连谁：

```
自动连接（默认）  你点一次「开始连接」（或打开应用即连接）就自动跑：拉起 CarlifeActivity，
                  连 127.0.0.1 上 Car+ 开好的端口
手动连接          你点「开始连接」之后才动：本机回环 + 局域网一起找，找到哪一个连哪一个
```

**手动连接能连两种东西，但要做的事是同一件**：在当前手机或局域网内其他手机中，打开车联，
并选「百度CarLife+」通道的「无线连接」。

1. **本机自己** —— 车联就在这台设备上，你自己打开它、选无线连接即可。
   网段里一台别的设备都没有时，会自动连本机回环（日志 `connecting to this device itself`）。
2. **另一台设备** —— 在那台机器上打开它自带的车联，同样选「百度CarLife+」通道的「无线连接」。

**手动连接不碰 `com.oplus.ocar`**：它可能是别的系统（另一台手机 / 平板根本没有 Car+），
所以这一档既不拉起 Car+，也不等它。你打开车联，端口起来了，扫描下一遍就会命中。

连另一台设备的**部署方式**：

1. 另一台设备打开个人热点（频段选 2.4GHz 兼容性更好），本机连上这个热点
2. 在那台设备上打开车联，选「百度CarLife+」通道的「无线连接」
3. 本机点「开始连接」

地址不需要手填：连着对方热点时默认网关就是它，本机先探网关，再扫一遍本机所在的
`/24`（只探 7240，48 路并发，约 1.5 秒）。扫描结果写在日志的 `Scanned N addresses on port 7240`
那一行。

扫不到就隔两秒再扫一遍，一直找下去，直到用户自己停 —— 手机侧的 CarLife 只会监听、不会反向
连车机，所以守着自己的端口等是白等。

本机没有 `com.oplus.ocar` 时，首次连接会直接问要不要切到「手动连接」（只问一次，之后可在设置里改）。

## 构建

工程**不用 Gradle**，构建链是一串手写的 shell + JVM 工具：

```
kotlinc 编译 → d8 转 dex → aapt2 打资源与清单 → R8 混淆 → zipalign → apksigner 签名
```

需要 JDK 21+、Android SDK（platforms 35/36、build-tools 35）、Python 3、bash（Windows 上是 Git Bash）。

```bash
# 1) 拉依赖：media3 的 jar + Kotlin 编译器本体（约 70MB，只需一次）
./fetch-deps.sh

# 2) 出包
./build.sh
#    → dist/CarLinkMonitor-0.2.0.apk

# 只编译、不打包（改完代码先跑这个）
./check.sh

# PC 端纯逻辑自测（不碰 Android 运行时，365 项断言）
./build-test.sh
```

工具链位置都可以用环境变量覆盖，默认值是开发机的路径：

```bash
export JDK_HOME="C:/Program Files/Java/jdk-22"
export ANDROID_SDK_ROOT="D:/Android/Sdk"
export PYTHON=python
```

**签名**：`build.sh` 首次运行会在 `keystore/cldbg.jks` 生成密钥（该目录不进版本库）。
要沿用已有签名，把原来的 jks 放到这个位置即可 —— Android 不认换过签名的包，
覆盖安装会失败，只能先卸载旧版（版本号相同也会失败）。**这个文件请自行备份**，
它不在版本库里，删了就只能换签名。

**版本号**：改 `build.sh` 里 `VCODE` 一行，末段 +1（`VNAME = <VMAJOR>.<VMINOR>.<VCODE - VBASE>`）。
`VCODE` 同时是 Android 的 versionCode，覆盖安装只认它，必须单调递增 —— 开新的次版本时
`VMINOR` +1、`VBASE` 抬到这一版的 `VCODE`，而不是把 `VCODE` 调小。
构建过程会改写 `Ver.kt`（写入版本名与构建时刻），所以出包后工作区会显示它有改动，属正常。

## 代码结构

```
app/src/main/
├── AndroidManifest.xml
├── kotlin/com/taksss/carlinkmonitor/
│   ├── CarlifePlusLink.kt     握手 + 七通道生命周期 + 分辨率协商（最长的一个文件）
│   ├── CarlifeChannel.kt      七条通道的端口/头长常量
│   ├── CarlifeFrame.kt        帧头编解码与分帧
│   ├── Pb.kt                  手写的 protobuf 读写（协议命令体全靠它）
│   ├── Aes.kt / RsaKey.kt     部分通道的载荷加密
│   ├── CarlifeTouch.kt        触摸/按键注入
│   ├── TouchMap.kt            屏幕坐标 → 视频像素坐标
│   ├── CarPlusLauncher.kt     拉起 Car+
│   ├── AvcStream.kt           Annex-B 分帧、SPS/PPS 补全、关键帧判定
│   ├── H264Sps.kt             SPS 解析（拿真实编码分辨率）
│   ├── H264Decoder.kt         本地 MediaCodec 路线
│   ├── M3Decoder.kt           media3 路线（+ M3VideoSource / PtsClock / SpeedTrim）
│   ├── LiveLoadControl.kt     自定义 LoadControl（m3 起播与追赶参数）
│   ├── CodecPicker.kt         解码器挑选
│   ├── EncodeSize.kt          编码分辨率口径（对齐、方向、兜底）
│   ├── CarlifeAudio.kt        MEDIA 通道 PCM → AudioTrack
│   ├── NavAudio.kt            导航播报通道
│   ├── NavMix.kt              播报与音乐在应用层混音
│   ├── WatchGate.kt           首帧看门狗门禁（纯逻辑）
│   ├── FpsHint.kt             帧率提示判据（纯逻辑）
│   ├── DbgActivity.kt         唯一的 Activity：四个页面、解码调度、日志、返回与画中画
│   ├── HomeScreen.kt / SettingsScreen.kt / AboutScreen.kt
│   ├── Pager.kt               自绘左右滑动容器
│   ├── Ui.kt                  Coui 设计令牌与控件工厂
│   ├── M3Icon.kt              自绘路径图标（含一个迷你 SVG path 解析器）
│   ├── KeepAliveService.kt    前台服务 + 常驻通知
│   ├── AppLog.kt / Crash.kt / LogPack.kt   日志与日志导出
│   └── Prefs.kt / Ver.kt      偏好与构建信息
└── res/                       启动图标（adaptive icon）与通知小图标
```

`test/` 下是 PC 端自测：`build-test.sh` 只编 `LOGIC` 数组点名的纯逻辑类，
所以**新增可自测的类要同时加进那个数组**。

## 协议要点

排障时最常查的几条，都是实机对出来的结论：

**七条通道**（端口、头长写在 `CarlifeChannel.kt`）：

| 通道 | 端口 | 内容 |
|---|---|---|
| CMD | 7240 | 握手、命令、心跳。唯一会重试并在失败时中止的通道 |
| VIDEO | 8240 | H.264（Annex-B，body 是 AES/ECB 密文） |
| MEDIA | 9240 | 音乐/媒体 PCM |
| TTS | 9241 | 播报 PCM |
| VR | 9242 | 语音识别 |
| TOUCH | 9340 | 8 字节头 + 触摸/按键事件 |
| DATA | 9440 | 辅助数据。失败只记 warn，不中止 |

**分辨率**：`0x18007` 是 HU 声明尺寸的唯一出口，只影响下一次握手。真正的闸门在
`0x18052` 的特征配置里 —— `DISABLE_RESOLUTION_OPTION=1` 会让引擎改用「车机分辨率」，
把宽压回 1920。对齐只需要偶数（YUV 4:2:0 的色度要求），8 对齐会白丢最多 6 个像素。

首页「投屏画面」那一行点开选尺寸档：

| 档位 | 报出去的尺寸 | 什么时候用 |
|---|---|---|
| 缩放分辨率 | 同一比例，最长边压到 1920（1920×880） | **默认**（没选过就是它），排第一 |
| 屏幕分辨率 | 屏幕原生（如 2772×1272），不限制长宽 | 要全分辨率就选它，选过一直沿用 |
| 随车联设置 | 车机端自己的档位（学到的那一对） | 它不接受我们报的尺寸时自动切 |

**`0x18007` 只发前三个字段**（8 字节）。第 9 位 `needAdapterScreen` 一开就废触控：
引擎按自己那一档渲染再适配，输入坐标系跟着变，表现是「画面在动、点什么都没反应」。

**分帧**靠 `first_mb_in_slice == 0` 判「新的一张图」，不看块边界 —— 一个块里可以塞两张图，
一张图也可以跨块。

**触摸坐标是视频像素域**，不是屏幕坐标；尺寸取 SPS > `0x10008` > 请求值三级回退。
缺 UP 事件会让引擎的事件闩卡住，所以 DOWN 之前若上一笔手势还没结束，要先补一个 UP。

**`0x10008` / `0x10026` 的 body 是密文**，必须先解密再解析。

## 已知限制

- 只实现 CarLife+ 这一套协议，不含 CarPlay / iAP2 / 蓝牙发现。
- 非标准 Android 工程：没有 Gradle 与 `build.gradle`，Android Studio 打开只能当普通目录看，
  没有资源索引与自动补全。
- 开了 R8 混淆，崩溃栈要拿 `build/mapping.txt` 做 retrace 才能读。
- ColorOS 的模糊/凝光走 `com.oplus.view` 下的 boot classpath 私有 API，第三方拿不到；
  底栏是实色胶囊 + 投影，没有磨砂。
- 分辨率、帧率、触摸这几处的参数都是按实测行为调的，换 ROM 或换 Car+ 版本可能要重调。
- 单指触摸；协议本身也只带单触点。
- 手动连接模式连的是普通 CarLife 手机端（非 Car+），握手时序可能与 Car+ 有细微差别，
  真机没覆盖到的机型要留日志。

## 开发日志

`docs/DEVLOG.md` 是逐轮开发记录（91 章），保留了每一次改动的原因、现场日志片段
和被推翻的推断。上面的「协议要点」都是从那里提炼出来的结论。

面向使用者的版本变更写在 `CHANGELOG.txt`（一行一条）：0.1.0 是首个对外版本（全功能），
0.2.0 增加了手动连接与「投屏画面」三档，并优化了开头音频与帧率提示。

## 许可

MIT，见 `LICENSE`。协议实现参考公开资料与实机抓包，与百度、OPPO 无关，非官方组件。
