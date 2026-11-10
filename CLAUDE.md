# CLAUDE.md

给 AI 助手（以及未来的自己）的项目上下文。**改代码前先把这一页读完**，它能省掉
一整天重复踩坑的时间。逐轮的原因、现场日志与被推翻的推断在
[`docs/DEVLOG.md`](docs/DEVLOG.md)（136 章），这里只留结论。

## 项目是什么

**车联小屏（CarLinkMonitor）**：把一台 Android 手机当成「车机（HU）」，
以 HU 身份接在百度 CarLife+ 与本机之间，显示 Car+ 编好的 H.264 画面、把触摸反向注入。

- 包名 `com.taksss.carlinkmonitor`，minSdk 33 / targetSdk 36，Kotlin 48 个文件约 2.4 万行
- **零 Gradle、零 androidx** → 没有 R 类，取资源一律 `resources.getIdentifier`
- 唯一第三方依赖 media3（备用解码路线），jar 由 `fetch-deps.sh` 下载，不入库

## 构建与自测

```bash
./fetch-deps.sh     # 首次：拉 media3 jar + kotlinc 本体（约 70MB，不入库）
./check.sh          # 只编译：48 kt → 124 classes，最快的反馈
./build-test.sh     # PC 端纯逻辑自测：438 项断言（不碰 Android 运行时）
./build.sh          # 出包：aapt2 → R8 → zipalign → apksigner，产物落 dist/
```

出包前先把 `build/classes`、`build/dex` `mv` 到 `build/_old/`（脚本按小批删，
一次删掉上千个 .class 会撞上系统保护）。

**版本号**：`build.sh` 里的 `VCODE` / `VBASE` 必须**同时** +1，`VNAME = 0.2.(VCODE-VBASE)`。
0.2.0 期间每次出包都是 0.2.0，靠 versionCode 覆盖安装（当前 141）。
`Ver.kt` 由 `build.sh` 覆盖生成，不要手改。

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

## 硬约束（每一条都对应一次事故）

- **本应用永远是车机侧**，连出去；不要再写「bind 7240 等对端连入」（两边互等、60 秒零帧）。
- **Car+ 不会自己开端口**，界面上一律叫「车机端」，日志里可以留 `Car+`。
- 触摸：整笔从 `ACTION_DOWN` 起就走复合通道；多指是**一条消息带两个坐标**（字段 4/5）；
  收尾必须先 `POINTER_UP` 再 `ACTION_UP`；MOVE 带索引会被整条丢弃。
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
