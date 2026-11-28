# CLAUDE.md

给贡献者（含 AI 助手）的项目上下文：动手前先读这一页，了解本仓库刻意维持的取舍与结论。

## 项目是什么

**CarOne**：把 Android 设备变成 CarLife **车机端（HU）**：支持本机自连，画面投屏至本机应用或浏览器。手机端的画面源可能是官方百度 CarLife+，也可能是各品牌自带车联经 CarLife+ 通道送出的画面：OPPO / 一加 / 真我 → Car+ 车联（com.oplus.ocar），小米 / 红米 → CarWith（com.miui.carlink / com.carwith.launcher），vivo / iQOO → Jovi InCar（com.vivo.carlauncher），荣耀 → 荣耀车联（com.hihonor.auto）。画面源可以在同一部手机（本机自连），也可以在局域网内另一部手机（桥接）。

角色术语（全项目统一）：**本应用 = 车机端**；手机上运行、产生画面的车联 App（Car+ 车联 / CarWith / Jovi InCar / 荣耀车联 / 百度 CarLife+）= **手机端**。界面文案里"车联 App"一律指后者，不要与车机端混淆。

- 包名 `io.github.taksssss.carone`，minSdk 32 / targetSdk 36，Kotlin 73 个文件约 3.6 万行
- **零 Gradle、零 androidx** → 没有 R 类，取资源一律 `resources.getIdentifier`
- 唯一第三方依赖 media3（备用解码路线），jar 由 `fetch-deps.sh` 下载，不入库

## 构建与自测

```bash
./fetch-deps.sh     # 首次：拉 media3 jar + kotlinc 本体（约 70MB，不入库）
./check.sh          # 只编译：73 kt → 179 classes，最快的反馈
./build-test.sh     # PC 端纯逻辑自测：661 项断言（不碰 Android 运行时）
./build.sh          # 出包：aapt2 → R8 → zipalign → apksigner，产物落 dist/
```

出包前先把 `build/classes`、`build/dex` `mv` 到 `build/_old/`（脚本按小批删，一次删掉上千个 .class 会撞上系统保护）。

**版本号**：`build.sh` 里的 `VCODE` 是 Android versionCode，出包必须单调递增；`VNAME` 由 `VMAJOR.VMINOR.(VCODE-VBASE)` 算出。当前发布版本 1.0.0。`Ver.kt` 由 `build.sh` 覆盖生成，不要手改。

## 代码地图

| 文件 | 职责 |
|---|---|
| `DbgActivity.kt` | 唯一的 Activity：页面切换、投屏页、触摸、帧率提示、调试栏（最长的文件，改动集中在这里） |
| `CarlifePlusLink.kt` | 七条 TCP 通道、帧解析、握手、尺寸协商、组件拉起与强杀 |
| `CarlifeFrame.kt` / `CarlifeChannel.kt` | 12 字节帧头（flag + 3B 长度 + 4B 时间戳 + type + id）与端口表 |
| `CarlifeAudio.kt` | 媒体音频：队列、自适应变速排水、通话保护、AudioTrack 健康看门狗 |
| `NavAudio.kt` / `NavMix.kt` / `Resample.kt` / `PcmProbe.kt` | 导航播报：重采样、混音让路、噪声判定 |
| `CarlifeTouch.kt` | 触摸回注（复合动作通道 `0x68001`，多指靠字段 4/5） |
| `HomeScreen.kt` / `SettingsScreen.kt` / `AboutScreen.kt` / `Ui.kt` | 三页界面（仿 Coui，不是 Material 3） |
| `Frosted.kt` / `Backdrop.kt` | 底栏实时磨砂（显示列表录制 + 常量平移） |
| `EncodeSize.kt` | 编码分辨率换算（对齐 2、缩放长边 1920） |
| `FpsHint.kt` | 帧率提示判据（纯逻辑，自测覆盖） |
| `Prefs.kt` / `AppLog.kt` | 偏好存储（setter 一律 `commit()`）/ 落盘日志 |

## 刻意不用 Android 主流栈（别改）

这份工程是手搓的：没有 Gradle、没有 androidx、没有 Compose、没有 Hilt / Room / DataStore。
看到「现代 Android 架构」建议时先读这一节，每一条的不采用都有具体理由：

| 常见建议 | 这里为什么不 |
|---|---|
| Gradle + AGP | 构建链是三个 shell 脚本，一台开发机上十秒出包；引入 Gradle 要拉 GB 级依赖，而本工程只有一个 module |
| Jetpack Compose | 界面是 5 个自定义 View（Home / Settings / About / Pager / Frosted），全部手写绘制。上 Compose 要 androidx + 编译器插件，「零依赖」这条就破了，而这个项目最值钱的就是可预测性 |
| ViewModel + StateFlow | 只有一个 Activity，状态就是它的字段；后台最多十来个固定循环，裸 Thread + 显式锁比协程栈更直观（也没有 coroutines 依赖） |
| Hilt / Koin | 依赖关系是线性的单例，手工 new 更好读 |
| Room / DataStore | 没有数据库，只有 SharedPreferences；DataStore 要 androidx + 协程 |
| `stringResource` / 资源表 | 没有 R 类（资源走 `resources.getIdentifier`），且这是单语言单人工具 —— 文案直接写在代码里，靠注释交代语境 |
| `SharedPreferences.apply()` | 本工程**一律 `commit()`**：早期用 apply 丢过一次设置项，宁可同步写这几十字节 |

## Kotlin 风格约定

- **不用 `!!`**。成员变量判空后仍然可空，取成局部 `val` 再用（`val v = x ?: return`）。这是本项目唯一的强制风格项，`grep '!!'` 应当只在注释里出现。
- 后台线程与长生命周期回调里**必须兜住 `Throwable`**：未捕获异常会杀掉整个进程。空 catch 必须写一行注释说明「为什么可以忽略」，`catch (ignored: Throwable)` 的命名就是这个意思。
- 线程必须命名（`carone-*`），调线程优先级进 `setThreadPriority`。看日志时靠名字定位。
- 公开函数与类写 KDoc，但**写「为什么」不写「是什么」** —— 代码已经说了它做什么，注释要留下的是「为什么不是另一种做法」，这一仓库的注释密度就是这么来的。
- 字符串拼接的 `+` 留在行尾（见下）。

## 关键不变量（改动前务必确认）
- **本应用永远是车机端（HU）**，连出去；不要再写「bind 7240 等对端连入」（两边互等、60 秒零帧）。
- **手机端的车联 App 不会自己开端口**：OPPO Car+ 车联、小米 CarWith 由本应用拉起后会自动连接；vivo Jovi InCar、荣耀车联跳到厂商页面后仍需用户在手机端点「连接」。等 7240 开始监听，本应用才接得上。该 App 在界面上一律叫「车联 App」（它是手机端），本应用自己才是「车机端」；日志里可留 `Car+`。
- 触摸：整笔从 `ACTION_DOWN` 起就走复合通道；多指是**一条消息带两个坐标**（字段 4/5）；收尾必须先 `POINTER_UP` 再 `ACTION_UP`；MOVE 带索引会被整条丢弃。
- 越界效果**只用系统 Stretch Overscroll**，自定义回弹试过七轮全失败（`OverScroller` 到边速度已归零）。
- 音频恢复路径**不许用「越不行等越久」的退避** —— 等待会被看门狗读成故障，指数级自激。
- 看门狗判「轨坏了」之前先排除：欠载、换过轨、正在静默、正在预热。这四种情况下播放头慢都有解释。
- 播报期间主轨**一格都不许变速**（播报是按实时送来的，变速会把它吃掉）。
- 视频丢一帧 P 帧就花到下一张 IDR（最长 4 秒），所以花屏＝我们自己丢的，别去查解码器。
- 界面文案写**用户能照做的路径**（「设置 → 显示设置 → 帧率设置」），别写「对端」「协议」。
- Kotlin 字符串拼接的 `+` **必须留在行尾**，换行后以 `+` 开头会被解析成一元加号。

## 提交与分支

- 提交信息用 Conventional Commits：`type(scope): 主题`，正文写「为什么改 / 改了什么 / 解决了什么」
- `type` 取 `feat` `fix` `docs` `chore` `refactor` `ci` `test` `perf`
- 分支 `type/短横线描述`；`main` 是主分支
- 一次提交只说一件事；文档改动单独一个 `docs:` 提交
- 签名密钥 `keystore/`、`libs/`、`tools/kotlinc/`、`build/`、`dist/` 都在 `.gitignore` 里，**永远不要入库**
