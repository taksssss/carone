<div align="center">

<h1 align="center"><img src="docs/title-carone.svg" width="160" alt="CarOne"></h1>

**把 Android 设备变成 CarLife 车机端：支持本机自连，画面投屏至本机应用或浏览器。**

![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg) ![Platform](https://img.shields.io/badge/platform-Android%2012%2B-3ddc84.svg) ![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7f52ff.svg)

[更新记录](CHANGELOG.md) · [快速开始](#快速开始) · [许可](#许可)

<img src="docs/screenshots/home.png" width="200" alt="首页">  <img src="docs/screenshots/settings.png" width="200" alt="设置">  <img src="docs/screenshots/about.png" width="200" alt="关于">

</div>

---

## 支持范围

CarOne 是 **CarLife 车机端（HU）**，画面来自手机端的 CarLife 手机端 App。只要对方走百度 CarLife+ 通道，无论哪个品牌都能接：

| 画面源                 | 手机端 App                         |
| ---------------------- | ---------------------------------- |
| **OPPO / 一加 / 真我** | Car+ 车联（com.oplus.ocar）        |
| **小米 / 红米**        | CarWith（com.miui.carlink）        |
| **vivo / iQOO**        | Jovi InCar（com.vivo.carlauncher） |
| **荣耀**               | 荣耀车联（com.hihonor.auto）       |

以上各品牌车联均经百度 CarLife+ 通道传输画面；也可直接用官方百度 CarLife+。

同一份画面源可以在**同一部手机**上（本机自连），也可以在**局域网内另一部手机**上（桥接）。前者即"手机既是车机端也是画面源"，后者由车机端接收另一部手机的画面。

---

## 主要功能

- **分辨率协商**：按屏幕原生尺寸报 `0x18007`，可选最长边 1920 缩放档，遇对端自有档位自动跟随
- **双解码路线**：本地 MediaCodec（默认，跟手）/ media3 ExoPlayer（更顺），设置里切换
- **音频**：输出跟随系统媒体路由，固定 48kHz / 双声道 / 16bit，播报与音乐分开混音
- **触摸回注**：把车机端的触摸送回手机端
- **浏览器投屏**：车机浏览器直接打开地址看画面，适合特斯拉等屏蔽私有网络的车机
- **保活**：前台服务 + 常驻通知，画中画，后台继续播
- **调试**：七通道字节计数、帧率遥测、编码参数、日志会话留档与一键导出

---

## 快速开始

### 1. 准备工具链

需要 JDK 21+、Android SDK（platforms 35/36、build-tools 35）、Python 3、bash。工具链路径可用 `JDK_HOME` / `ANDROID_SDK_ROOT` / `PYTHON` 覆盖。

```bash
./fetch-deps.sh   # 首次：拉 media3 与 Kotlin 编译器（约 70MB，不入库）
```

### 2. 编译与自测

```bash
./check.sh        # 只编译，几秒出结果
./build-test.sh   # PC 端纯逻辑自测（661 项断言）
./build.sh        # 出包 → dist/CarOne-<版本>.apk
```

出包前把 `build/classes`、`build/dex`、`test-classes` 移到 `build/_old/`（脚本按小批删，一次删掉上千个 `.class` 会撞上系统批量删除保护）。

`build.sh` 首次运行生成 `keystore/carlinkmonitor.jks`（不进版本库，文件名沿用改名前的标识以免换签名）。换签名会导致覆盖安装失败，请自行备份该文件。

### 3. 连接手机端

在车机端点「开始连接」。OPPO Car+ 车联、小米 CarWith 支持自动拉起，跳转后会自动连接；vivo Jovi InCar、荣耀车联跳转后还需要在手机端点一次「连接」，才会开端口。端口一开，车机端会自动接上。详见[连接](#连接)。

---

## 连接

**角色先厘清**：CarOne = 车机端（HU），接收画面；手机上的车联 App（Car+ 车联 / CarWith / Jovi InCar / 荣耀车联，或百度 CarLife+）= CarLife 手机端，产生画面并开端口。本项目的界面与提示里，"车联 App" 一律指后者，不要把两者混为一谈。

车机端连出去、手机端监听，七条通道端口：

| 通道  | 车机端（本应用） | 手机端（车联 App） | 内容                  |
| ----- | ---------------- | ------------------ | --------------------- |
| CMD   | 7200             | 7240               | 握手、命令、心跳      |
| VIDEO | 8200             | 8240               | H.264（AES/ECB 密文） |
| MEDIA | 9200             | 9240               | 媒体 PCM              |
| TTS   | 9201             | 9241               | 播报 PCM              |
| VR    | 9202             | 9242               | 语音识别              |
| TOUCH | 9300             | 9340               | 触摸 / 按键           |
| DATA  | —                | 9440               | 辅助数据              |

点「开始连接」后，OPPO Car+ 车联与小米 CarWith 会自动拉起并连接；vivo Jovi InCar 与荣耀车联跳到厂商页面后，要在手机端点一次「连接」。7240 开始监听后本应用自动接上。本机自连与局域网桥接走的是同一套端口，桥接时把"车联 App 所在的那部手机"换成局域网地址即可。

浏览器投屏在「车机适配」里开启 Tesla 兼容：打开手机热点让车机连上，车机浏览器访问 `http://6.6.6.6:5678`，地址与端口都可在设置里改。

---

## 兼容性说明

- 只实现百度 CarLife+ 协议（各品牌车联经它传输画面），不含 CarPlay / iAP2 / 蓝牙发现
- 触摸目前为单指；非标准 Android 工程，Android Studio 只能当普通目录看
- R8 混淆后崩溃栈要用 `build/mapping.txt` retrace
- 分辨率 / 帧率 / 触摸参数按实测调，换 ROM 或车联版本可能要重调

---

## 构建

| 工具                  | 用途                                                          |
| --------------------- | ------------------------------------------------------------- |
| JDK 21+               | Kotlin / Java 编译                                            |
| Android SDK           | aapt2 / apksigner / zipalign；platforms 35/36、build-tools 35 |
| Python 3、bash        | 构建与自测脚本                                                |
| media3、Kotlin 编译器 | 由 `fetch-deps.sh` 下载，不入库                               |

包名 `com.taksssss.carone`，minSdk 32 / targetSdk 36；零 Gradle、零 androidx，73 个 Kotlin 文件、约 3.6 万行。构建链是手写 shell + JVM 工具。

```bash
./fetch-deps.sh && ./check.sh && ./build-test.sh && ./build.sh
```

产物落在 `dist/`。签名密钥首次构建时生成，务必备份（见[快速开始](#快速开始)）。

---

## 仓库结构与文档

| 路径          | 内容                                                                               |
| ------------- | ---------------------------------------------------------------------------------- |
| `carone/`     | 全部 Kotlin 源码，在 `app/src/main/kotlin/com/taksssss/` 下                        |
| `test/`       | PC 端纯逻辑自测；`build-test.sh` 只编 `LOGIC` 数组点名的类，新增可自测类需同步加入 |
| `native/rtc/` | WebRTC 直通的原生代码                                                              |
| `*.sh`        | 根目录的构建与自测链：`build.sh` / `check.sh` / `build-test.sh` / `fetch-deps.sh`  |

- [`CHANGELOG.md`](CHANGELOG.md) — 版本变更
- [`CLAUDE.md`](CLAUDE.md) — 项目约定与关键不变量（贡献者请先读）

---

## 致谢

- [WheelPlay](https://github.com/fython/wheelplay) — 浏览器与 WebRTC 直通的主要参考
- [CarWithin](https://github.com/xmz28/CarWithin) — 仪表投屏（车型档位、云摩/首驱/凯越/EasyConn 协议）移植自其 android-v1.0.10 分支，协议源码为 AGPL-3.0-only，版权归原作者及贡献者所有（详见相关源文件 SPDX 注释）；Yunmo 协议上游为 MOTO-HUB（Copyright 2026 Vincenzo Buonomano and contributors）
- [OpenXPlay-Relay](https://github.com/OpenXPlay/OpenXPlay-Relay) — 可信 HTTPS 与 ACME DNS-01 的实现参考，AGPL-3.0
- [Coui](https://github.com/suqi8/coui) — 界面设计参考
- media3 / ExoPlayer — 备用解码路线；libdatachannel / MbedTLS / libSRTP — 构建原生库时拉取

---

## 许可

[GPL-3.0](./LICENSE)。CarLife 协议实现参考公开资料与实机抓包，与百度、各车联厂商无关，非官方组件。
