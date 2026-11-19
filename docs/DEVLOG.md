# 开发日志

`CarLinkMonitor`（车联小屏）的逐轮开发记录，共 86 章。

> **这份文档是过程留档，不是使用说明。** 项目是什么、怎么编译、协议要点，
> 见根目录的 [`README.md`](../README.md)。这里保留的是每一次改动的原因、当时的
> 现场日志、被推翻的推断，以及「为什么最后选了这条路」—— 排查同类问题时，
> 这些比结论本身更有用。
>
> 章节按时间顺序排列，前后会有互相推翻的结论（比如分辨率对齐在 8 和 2 之间来回过
> 两趟）。**以文中标注「定案 / 结论」的段落为准**，中间的尝试过程只作参考。

---

## 1. 它做什么

以「车机侧」的身份连上本机 Car+ 的七条 CarLife 通道，把 H.264 直接解到屏幕上，
再把手指的滑动按 CarLife TOUCH 协议回写回去 —— **画面能看、能点、能滑**。

```
                  ┌──────────── 本应用 (carlinkmonitor) ────────────┐
  手指 ↓          │                                                  │
  SurfaceView ←  MediaCodec  ←  AvcStream   ←  AES 解密  ←  VIDEO:8240
                                    ↑                              │
                                H264Sps                            │
  TOUCH:9340  ──→ CarlifeTouch ──→ 屏幕坐标 → 视频像素换算 ──→ 手指 ↑
```

七条通道（Car+ 侧作为服务端监听 `127.0.0.1`）：

| 通道 | 端口 | 头长 | 用途 |
| --- | --- | --- | --- |
| CMD | 7240 | 8B | 握手 / 能力上报 |
| VIDEO | 8240 | 12B | H.264（AES/ECB 密文） |
| MEDIA | 9240 | 12B | 主音频 |
| TTS | 9241 | 12B | TTS |
| VR | 9242 | 12B | 语音识别 |
| TOUCH | 9340 | 8B | 触摸回传（**我们发**） |
| DATA | 9440 | 8B | 数据 |

不改组件、不冒充包名、不要 root / LSPosed / Shizuku。

---

## 2. 怎么用

1. 装 `CarLinkMonitor-*.apk`，点开。开启「打开应用自动连接」时立刻开始轮询 CMD 端口（**不设超时**），半秒后自动把 Car+ 叫到前台建链；关掉时点一次「开始连接」是一样的动作。
2. 点右上角 **「去 Car+」** → 进入 Car+ 的 `CarlifeActivity`。
3. 在 Car+ 界面里点一次 **「连接」** —— 七个端口这时才起来，本应用会在后台自动连上
   并跑完握手（日志 `CMD 0x18009` 之前会先压着，见第 4 节）。
4. 按返回键切回本应用 —— Surface 重建的瞬间才回 `0x18009`，第一个 IDR 直接落在屏幕上。

画面出来后：**直接在画面上滑动就是操作车联**（点按 / 拖拽 / 长按拖都走同一条 TOUCH 通道）。

顶栏按钮：

| 按钮 | 作用 |
| --- | --- |
| 去 Car+ | 拉起 `com.oplus.ocar/.CarlifeActivity` |
| 解码:本地 / 解码:M3 | 切换解码引擎（**默认本地**；切过去/切回来都会重放最近的 IDR，不再黑屏） |
| 显示:适应 / 填充 | 适应 = 等比内接留黑边；填充 = 等比放大盖满（可能裁切） |
| 重连 | 断开旧会话 → **拉起 Car+ 让它重新发起连接** → 1.5s 后我们再连上去 |
| 测音 | 播 400ms 1kHz 正弦：听到说明输出链路好，没声音就是 PCM 数据的问题 |
| 日志 | 弹出最近 400 行运行日志，可一键复制 |
| 退出 | 先断开 CarLife（半关 + 等对端收尾）再退出，并打一行会话汇总 |
| 断流 | 看门狗判死后自动重连（1.12 起）；连不上再点「重连」拉起 Car+ |

HUD（左上角，等宽字体）：

```
通道 7/7　握手 完成　协商 1920x1080@30
画面 1256x2620　块 812　帧 214
解码 212　丢 2　28fps　视频 3.4MB　触摸 156
```

---

## 3. 什么时候算「对」

对照日志（tag `OcarPlay`，`adb logcat -s OcarPlay`）：

```
DBG: ★ CarLife 通道调试器启动　1.0-1545 · 2026-10-20 15:50
DBG: 环境：Car+ 15.2.1(15201) / 车联组件 com.baidu.carlife.oppo 8.5.2(8502)　设备 OPPO … Android 14(API 34)
CarLife+: ✓ CMD:7240 (header=8B) … ✓ VIDEO:8240 (header=12B) …
CMD: TX 0x18001 开场 (4B) 08041000
CMD: RX 0x10004 [MD_INFO] body=341B …
CMD: TX 0x18048 MD_INFO 应答（nonce=2.0;…） body=38B
CMD: RX 0x10049 [手机证明] …  → TX 0x1804a / 0x18003 / 0x18027 / 0x18052
AES: 内容密钥就绪：16B
CMD: RX 0x10008 [VIDEO_INIT_DONE] body=8B
CMD: 画面还没就绪 —— 暂缓回 0x18009 …
---------------------------------- 切回本应用 ------------------
DEC: 解码器已启动第 1 次：1256x2620
CMD: TX 0x18009 VIDEO_ACK（画面已就绪） body=0 encrypted
AES: ★ VIDEO 通道确认是 AES/ECB 密文
AVC: 缓存 SPS 41B → 缓存 PPS 9B
DEC: ★ 第一帧已经画到屏幕上
DBG: SPS 报出画面 1256x2620（触摸坐标按这个换算）
DBG: TOUCH DOWN → (628,1310) 第 1 次
```

判据只有三条：`DEC: ★ 第一帧已经画到屏幕上`、HUD 的 `帧`/`解码` 在涨、`TOUCH` 有输出。

---

## 4. 三个关键设计（都是踩过坑才有的）

### 4.1 `0x18009` 是编码器的点火开关，必须压到画面就绪

握手最后一步 `RX 0x10008`（VIDEO_INIT_DONE），我们回 `0x18009`，手机侧<b>这时才开始编码</b>
并吐第一个 IDR。如果此刻 Surface 不存在（用户还在 Car+ 界面里），IDR 就被丢掉，
切回来是一片黑，只能干等下一个 IDR。

所以 `CarlifePlusLink.setHoldVideoAck(true)` 会先把 `0x10008` 存下来，
Surface 一起（`setHoldVideoAck(false)`）才补发 ACK。另有 6 秒兜底：
压太久对端可能判超时，超时就照常 ACK 并在日志里说明。

### 4.2 分帧只能靠 `first_mb_in_slice`

一帧会被切成好几块发过来，**几块的 ts 完全相同**（它是 Unix 秒）：

```
RX: VIDEO id=0x20001 len=8256 ts=1792480110
RX: VIDEO id=0x20001 len=5152 ts=1792480110
RX: VIDEO id=0x20001 len=4960 ts=1792480110
```

按块收口 = 把一帧当三帧；按 ts 收口 = 一秒三十帧拼成一帧。真正的边界是 slice 头里的
`first_mb_in_slice == 0`（一张新图的第一个宏块）。`AvcStream` 就是这么切的。

### 4.3 触摸坐标是「视频像素」，不是 0..1，也不是 0..8191

反编译 `io.carplus.rootless.secured.f6` 得到：

```
DOWN → 0x68002 / MOVE → 0x68004 / UP → 0x68003
body = protobuf { 1: x, 2: y }        // x/y 是视频像素，0 <= x < width
```

而且画面是等比居中显示的，所以必须按**画面层的实时矩形**换算，拿整屏换算会在黑边处整体偏移。
`TouchMap` 负责这件事；`CarlifeTouch` 是报文唯一来源。

另外：`down` 有状态，重复 `down` 对端会抛 `duplicate down`，所以手势必须 DOWN→MOVE→UP 配对；
MOVE 限到 60Hz，再密只会把 TOUCH 通道灌满。

---

## 5. 兼容性

| 项 | 值 / 说明 |
| --- | --- |
| minSdk | 33（Android 13）—— 1.28 起。`OnBackInvokedDispatcher` / 动态取色都要 33 以上才够用 |
| targetSdk | 36（Android 16）—— 1.28 起。代价见第 25 章：强制 edge-to-edge、返回键必须走新接口 |
| Android 13 | 预测式返回可注册 `OnBackInvokedCallback`，但没有 `onBackProgressed` —— 只做淡入淡出 |
| Android 14+ | `android.window.OnBackAnimationCallback` 可用，返回手势跟手缩放位移（缩到 94%、位移 28dp、变暗 25%） |
| Android 14 | 无前台服务、无动态广播、无 PendingIntent，`exported` 已显式声明 |
| Android 15 | 强制 edge-to-edge 之前就已全屏；1.28 起自己吃 `systemBars \| displayCutout` inset |
| Android 16/17 | 大屏（smallestWidth ≥ 600dp）上系统会**忽略** `screenOrientation` 锁定，这是平台行为、应用层绕不过去；本页布局等比居中，竖屏下功能正常，只是方向不再强制 |
| native 库 | **没有**。纯 Java + `MediaCodec`，不受 16KB page size 要求影响 |
| 权限 | 只要 `INTERNET` / `ACCESS_NETWORK_STATE` / `WAKE_LOCK` / `QUERY_ALL_PACKAGES` |

`QUERY_ALL_PACKAGES` 是给 `getPackageInfo("com.oplus.ocar")` 用的 —— Android 11 起
不声明包可见性，装着的包也会被报成「未安装」。侧载自用无妨。

---

## 6. 构建

```bash
cd ocarp-cldbg
bash build-test.sh   # PC 端纯逻辑自测：88 项
bash build.sh        # 出 APK，并复制到 ../CarLinkMonitor-<版本>.apk
```

`build.sh` 会做三件「版本可见」的事，避免再出现「装的还是旧包、日志看不出差别」：

1. `Ver.VERSION` / `Ver.STAMP` 写进代码，启动日志第一行就打印；
2. 桌面图标名同步成 `车联小屏 <版本>`；
3. 产物同时落在 `build/CarLinkMonitor.apk` 和工程根目录 `CarLinkMonitor-<版本>.apk`。

改版本号只动 `build.sh` 顶部的 `VCODE` / `VNAME` 两行。

---

## 7. 文件

| 文件 | 职责 |
| --- | --- |
| `DbgActivity` | 唯一的界面：横屏全屏、Surface、HUD、顶栏、日志面板、触摸回写 |
| `CarlifePlusLink` | 七通道建链 + 握手状态机 + VIDEO 自适应解密 + 压/放 `0x18009` |
| `CarlifeChannel` | 端口 / 头长 / 消息号常量 |
| `CarlifeFrame` | 8B 与 12B 两种头的统一读写 |
| `CarlifeTouch` | TOUCH 报文（三个消息号 + body） |
| `TouchMap` | 屏幕坐标 ↔ 视频坐标，适应/填充两种摆法 |
| `AvcStream` | H.264 拼帧（`first_mb_in_slice` 切 AU）+ 归一化 + SPS/PPS 缓存 |
| `H264Sps` | 从 SPS 读真实分辨率（含 high profile、裁剪） |
| `H264Decoder` | 手写 MediaCodec 硬解到 Surface（本地引擎），入队不阻塞读线程，开失败退避重试 |
| `M3Decoder` / `M3VideoSource` | media3（ExoPlayer）硬解引擎：自定义 MediaSource 把 AU 灌进 SampleQueue |
| `PtsClock` | 到达时刻 → PTS 的换算（含「停顿抹平」，1.9 加） |
| `SpeedTrim` | 实测延迟超出物理下限时，用播放速度追赶（不丢帧，1.10 加） |
| `LowLatencyVideoRenderer` | media3 视频渲染器的车联版：注入 `KEY_LOW_LATENCY`，回访 5ms（1.10 加） |
| `PcmProbe` | PCM 体检：静音 / 正常 / 密文的判定（1.12 加） |
| `M3Deps` | media3 启动自检：14 个关键类点名，缺件就退回本地解码（1.4 加） |
| `tools/refcheck.py` / `tools/reachcheck.py` | 手工依赖的排障脚本：谁缺了、从入口走不走得到（1.4 加） |
| `CarlifeAudio` | MEDIA 通道 PCM → AudioTrack（参数来自加密的 0x30001） |
| `CodecPicker` | 选解码器：硬件 → Codec2 → 厂商，策略照搬 media3 的 `MediaCodecUtil` |
| `Crash` / `DbgApp` | 崩溃自证：未捕获异常写 `files/last-crash.txt`，下次打开自动贴出 |
| `Pb` / `Aes` / `RsaKey` | protobuf 编码器 / AES-ECB / 握手临时 RSA |
| `CarPlusLauncher` | 拉起 `com.oplus.ocar/.CarlifeActivity` |
| `AppLog` | 环形日志（控制台 + 内存 2000 行 + `tail(n)`；1.42 起平时只打 logcat，调试开才记） |
| `Ver` | 构建信息（build.sh 每次覆盖生成） |
| `Ui` / `M3Icon` / `M3Switch` / `FlowRow` | 纯代码 M3 样式层：色板 / 形状 / 行与卡片；底栏与行首图标全部 24dp 网格手画（1.43 起行也可带图标） |
| `res/` | 1.43 前为空、aapt2 只 link manifest；1.43 起只有启动图标（adaptive icon 三层 + monochrome） |

前 12 个文件与 `ocarp-play` 主工程同源（包名不同），改动请两边同步 ——
分叉的理由只有一个：调试器要「一直等 Car+」和「压住 `0x18009`」，主工程不需要。

---

## 8. 1.2 的两处硬伤修复

**（1）一按屏幕就闪退。** `send()` 原来同步 `write()` socket，而触摸事件在 UI 线程 ——
`NetworkOnMainThreadException` 直接把进程带走（1.1-1608 实机崩溃）。现在
`CarlifeFrame.toBytes()` 只编码，`CarlifePlusLink.Sink` 每通道一条写线程负责真正的
`write()`，UI 线程只入队；队列满时优先丢 MOVE，绝不丢 DOWN/UP 和控制应答。
同一条路上还埋着第二颗雷：`setHoldVideoAck(false)` 在 `surfaceCreated`（主线程）里补发
`0x18009`，同样会崩 —— 一并被异步写覆盖。

**（2）硬解变成真的硬解。** 不再用 `createDecoderByType` 让系统随手给，而是 `CodecPicker`
按「硬件 + Codec2 + 厂商」排序后 `createByCodecName`，日志与 HUD 都写明选中了哪个：
`硬解 c2.qti.avc.decoder（硬）`。没硬件解码器时会显式告警，不会再悄悄退回软解。

如果只想确认这两点：安装后看启动日志里 `DEC: 解码器候选` 那几行 + 屏幕上那行 `硬解 …`。

---

## 9. 1.3：触摸加密、音频、media3

| 问题 | 原因 | 修法 |
| --- | --- | --- |
| 滑了没反应 | 会话加密后**所有**出去 body 都要 AES，我们只给 CMD 加了密，TOUCH 是明文 → 对端解出垃圾、静默丢弃 | `sendTouch()` 按会话密钥 `AES/ECB/PKCS5Padding`（1.4 起固定密文，「密/明」开关已删） |
| 没声音 | MEDIA 通道一直在推 44100/2ch/16bit PCM（176KB/s），我们只计数没播 | `CarlifeAudio`：解 `0x30001` 参数帧 + `0x30006` 明文 PCM 进 AudioTrack |
| （要求）用 media3 硬解 | — | 拉入 media3 1.5.1，写 `M3VideoSource`（自定义 MediaSource）+ `M3Decoder`；顶栏 `解码:M3/本地` 一键切换 |

**依赖**：`libs/jar/` 下的 14 个 jar（6 个 media3 + media3-database + guava + failureaccess +
collection + annotation-jvm + exifinterface + j2objc，见 §10.1），
由 `fetch-deps.sh` 一次拉齐；`build.sh` 自动把它们加进 javac classpath 和 d8 输入。
APK 从 57KB 涨到 2.3MB —— 用户明确表示体积不重要。

**media3 三条坑**（写的时候撞出来的）：`onPrepared` 只能在播放线程回调（读线程调会被
ExoPlayer 甩「wrong thread」）；Format 必须先于样本入队；PTS 要用本机单调时钟并把首帧归零，
否则 CarLife 的「Unix 秒时间戳」会让播放器一直等。

---

## 10. 1.4：media3 那一记 `NoClassDefFoundError`，以及三处体验修复

实机（OnePlus PLK110 / Android 17）崩溃报告：

```
java.lang.NoClassDefFoundError: Failed resolution of: Landroidx/collection/CircularIntArray;
  at androidx.media3.exoplayer.mediacodec.AsynchronousMediaCodecCallback.<init>(:93)
  at …MediaCodecRenderer.initCodec(:1227)
  ← 线程 ExoPlayer:Playback
```

**根因不是代码，是依赖。** 这个工程不用 Gradle，media3 的 jar 是手工摊进 `libs/jar/` 的：
`media3-exoplayer` 的 POM 要 `androidx.collection:collection`，但它是**传递依赖**，
`fetch-deps.sh` 只拉了 6 个 media3 AAR + guava + annotation ——
`javac` 不报、`d8` 不报，直到播放线程第一次建解码器才炸。
而这条线程是 ExoPlayer 自己 new 的 `HandlerThread`，我们的 try/catch 连影子都摸不到，
表现就是「画面刚要说有，进程没了」。

### 10.1 补齐的依赖（现在 14 个 jar）

| jar | 谁在用 | 缺了会怎样 |
| --- | --- | --- |
| `collection-1.2.0` | `AsynchronousMediaCodecCallback` 里的 `CircularIntArray` | **本次崩溃本体** |
| `failureaccess-1.0.2` | guava 的 `AbstractFuture` 直接继承它 | 任何 `ListenableFuture` 一加载就炸 |
| `media3-database-1.5.1` | `CacheDataSource` / `SimpleCache` | 现在不用缓存，属于填补 |
| `exifinterface-1.3.7` | `datasource.BitmapUtil`（可达但不走） | 悬着的雷，顺手拆掉 |
| `j2objc-annotations-2.8` | guava 的注解 | 只是消噪声 |

### 10.2 两道闸，防止同类问题再把进程带走

1. **`M3Deps` 启动点名**：真正启用 media3 之前，`Class.forName(…, true, …)` 把这条通路上
   14 个关键类（含 `CircularIntArray`、`InternalFutureFailureAccess`）逐个加载一遍。
   缺一个就**自动退回本地 MediaCodec**，日志里写明缺哪个类 —— 少一条硬解通路，
   好过整个进程没了。
2. **崩溃后自动降级**：上次的 `last-crash.txt` 里只要出现 `androidx.media3` / `ExoPlayer`
   痕迹，本次启动就默认用本地解码（再点「解码:本地」即可切回 M3 再试），
   不会陷入「一开就闪退」的死循环。
   运行期 media3 报 `PlaybackException` 也一样：`fallbackToLocal()` 当场换引擎继续出画面。

### 10.3 另外三处

| 问题 | 修法 |
| --- | --- |
| 复制不到崩溃部分 | 崩溃报告原先只拼在面板 `TextView` 里，`AppLog` 缓冲没有它，`copyLog()` 自然拷不到。现在单独存 `crashReport`，复制时按 `════ 上次运行时崩溃 ════ … ════ 本次日志 ════` 拼好，并在提示里回显字数 |
| 「触摸:密/明」开关多余 | 对端只认密文，固定 AES；按钮删掉（留着只会让人怀疑加密） |
| 版本名和构建时间对不上 | `VNAME="1.4-$(date '+%H%M')"`，后四位就是构建时刻，和应用名、`Ver.STAMP` 三者永远一致 |

### 10.4 两个排障脚本（`tools/`）

手摊依赖这套东西，靠人眼是看不全的，所以留了两个只读脚本：

```bash
# 它列「哪些被引用的类没有任何 jar 提供」，按包聚合
python tools/refcheck.py android.jar libs/jar/*.jar

# 它只关心「从我们的入口出发能不能走到一个不存在的类」—— 走得到，就是下一个闪退
python tools/reachcheck.py com.taksss.carlinkmonitor.DbgActivity build/classes libs/jar/*.jar android.jar
```

1.4-0015 的结果：`refcheck` 只剩 `androidx.media3.exoplayer.R`（只被离线下载通知引用）；
`reachcheck` 从 `DbgActivity` 出发走到 3273 个类，**没有可达的缺失类**。

---

## 11. 1.4-0039：黑屏 —— 我们自己把帧丢光了

1.4-0019 不闪退了，但屏幕全黑。日志里这三行放在一起就是答案：

```
31.154 I/M3: Format 就绪：1920x1080　csd 18B/4B
31.154 E/M3: 入队失败（8231B） (NullPointerException)
31.159 I/M3: MediaPeriod 就绪 → 交给 ExoPlayer 起播
31.232 I/M3: ★ media3 选中的解码器：c2.qti.avc.decoder（初始化 43ms）
```

解码器**建好了**（43ms，硬解），但**一帧输入都没有** —— 解码器空转，当然黑屏。

### 根因：Format 与 push 之间那一线

`setVideoFormat()` 只是把 `Format` 存进 `M3VideoSource.format`，真正写进 `SampleQueue`
要等播放线程跑 `requestReady()` 里的 `q.format(f)`。这中间的几毫秒里，VIDEO 读线程
`push()` 看到「`format != null`」就放行，直接 `sampleData / sampleMetadata` —— 而队列自己的
`upstreamFormat` 还是 null，`SampleQueue.commitSample()` 里
`checkNotNull(upstreamFormat)` 抛 NPE，帧全被丢掉。

`Push 线程` 比 `播放线程` 快了 0 毫秒，代价是整块屏幕。

### 修法：闸门跟着队列走，而且和 format 同一把锁

- 新增 `queueFormatted`，`push()` 只认它；`q.format(f)` 成功之后、**在持有 `lock` 的情况下**
  才置 true，紧接着在同一段临界区里把 `pending` 里的早到帧补进去。
- 这样「队列有 Format」和「允许推帧」是不可分割的一步，中间没有任何窗口。
- PTS 也改成「入队成功才推进」：失败的那帧不再虚占时间轴。
- 队列积压超过 90 帧（约 3 秒）就丢新帧 —— 直播不能反压 socket，一压连 TOUCH 都跟着慢。

### 顺手补的观测能力

| 加的东西 | 为什么 |
| --- | --- |
| `M3: ★ 第一帧进队列（…B，IDR=true，队列 N 帧）` | 黑屏时第一个要看的指标就是它有没有出现 |
| HUD 的 `M3 … 入队 N 排队 M 丢 K` | 一眼分清「没喂进去」和「喂了不解」 |
| `AppLog` 异常带 12 层堆栈 | 之前只能看到 `入队失败(NullPointerException)` 六个字母，等于没有现场 |
| 入队失败只记前 3 次 | 30fps 下失败一次会刷 30 行，日志全被淹 |

### 关于「换 32 位」

这个 APK 里没有任何 `.so`，是纯 Java + 平台 `MediaCodec`/`c2.qti.avc.decoder`
（系统侧的 64 位服务）。所谓「64 位 media3 有问题」在这里不成立：
日志已经证明 64 位通路上硬解解码器初始化成功，问题在喂帧，不在位数。

---

## 12. 1.5：延迟从四秒降到两百毫秒 —— 两个参数

画面通了之后的下一个抱怨是「M3 更清晰，但延迟很高」。查下来跟网络、跟编码都无关，
是 media3 的两个默认值 —— 它们是给**点播**调的，直接搬给直播就是灾难。

### 12.1 延迟的构成

PTS 是「帧到达本机的时刻」算出来的（见 §8），所以有一条恒等式：

```
用户感知延迟 ≈ 队列里压着的帧数 ÷ 帧率  ＋  编码端  ＋  网络  ＋  显示
                └──── 我们说了算 ────┘      └──── 不归我们管 ────┘
```

队列里压着 90 帧就晚 3 秒，压着 2 帧就晚 67ms。延迟会**永久**停在那个值上，
因为 PTS 恒定、生产与消费同速，积压不会自己消化掉。

### 12.2 两个作恶的参数

| 位置 | 默认值 | 后果 |
| --- | --- | --- |
| `DefaultLoadControl.bufferForPlaybackMs` | **2500ms** | 起播前必须攒满 2.5 秒，第一帧就要等这么久 |
| `M3VideoSource.MAX_BACKLOG` | 90 帧（3 秒） | 缓冲上限，等于给延迟封了个 3 秒的下限 |

加起来正好是「划一下要等四五秒」的手感。

### 12.3 改法：`LiveLoadControl`

新写了一个 `LiveLoadControl implements LoadControl`，三个值全部重设：

```java
new LiveLoadControl(/* maxBufferMs= */ 300, /* startBufferMs= */ 0)
```

- `shouldStartPlayback` 用 **0**：队列里有第一帧就起播，不再等 2.5 秒。
- `shouldContinueLoading` 用 **300ms**：压够 0.3 秒就说「不要了」。
- `getBackBufferDurationUs()` 固定 **0**：让 ExoPlayer 每次脏检查都调
  `MediaPeriod.discardBuffer(currentPosition, false)`，**PTS 已经早于播放位置**的未读样本
  会被 `SampleQueue.discardTo` 直接丢掉 —— 这是不用我们自己碰队列就能追上实时的唯一通路。
  反过来，把它设成正数等于告诉播放器「播过的还要留着回看」，直播回看没有意义，只会堆内存和延迟。

`MAX_BACKLOG` 90 → **8 帧**（266ms），`MAX_PENDING` 60 → 40。
超限仍然是丢**新**帧（不反压 socket），队列会被解码器抽干，延迟随即回落；
代价是解码跟不上时跳帧 —— 直播本来就该这么处理，而不是攒着慢慢放。

### 12.4 顺手加的观测

HUD 的 M3 那一行多了 `滞后 xxxms`：

```
M3 c2.qti.avc.decoder　播放中　入队 1520　排队 2　滞后 96ms
```

这个数是 `此刻墙钟 − 队列里最老一帧的 PTS`，也就是「用户能感知的延迟里我们负责的那一段」。
排障时的读法：

- **滞后一直 800ms 以上** → 还在攒帧，检查 `MAX_BACKLOG` 与实际帧率是否匹配
- **排队 0~2、滞后很小，但手感仍慢** → 问题在编码端或触摸上行，不在渲染这一侧
- **滞后在跳，排队偶尔冲到 8** → 解码器跟不上（高热降频），此时画面会跳帧但延迟不涨

---

## 13. 1.6：media3 1.5.1 → 1.11.1

升级是用户直接要求（1.5.1 太旧）。这不是换个版本号的事 —— 中间隔了六个大版本，
接口、依赖、语言（Java → 部分 Kotlin）全变了。踩到的四处按顺序记：

### 13.1 `LoadControl` 的抽象方法换了签名

```diff
- Allocator getAllocator();
+ Allocator getAllocator(PlayerId playerId);          // 1.11 里这是唯一的抽象方法
  boolean shouldContinuePreloading(Timeline, MediaPeriodId, long);
+ boolean shouldContinuePreloading(PlayerId, Timeline, MediaPeriodId, long);
```

javac 会直接报「LiveLoadControl 不是抽象的，并且未覆盖 getAllocator(PlayerId)」。
这类变化编译期就能拦住，属于运气好的那一类。

### 13.2 接口的 default 实现是「抛异常」，不是「兜底值」

1.5 和 1.11 都是这个设计，只是上一版没踩到：

```
E/M3: ExoPlayer 建不起来 (IllegalStateException: getBackBufferDurationUs not implemented)
  at LoadControl.getBackBufferDurationUs(LoadControl.java:280)
  at ExoPlayerImplInternal.<init>(ExoPlayerImplInternal.java:281)
```

`getBackBufferDurationUs()`、`shouldStartPlayback(Parameters)`、`shouldContinueLoading(Parameters)`
这些 default 全是 `throw new IllegalStateException(...)`，而且 `Parameters` 版本**不会**
转发给旧签名。所以要么每个重载都实现，要么别碰 `LoadControl` 这个接口。

为此在自测里加了一条钉子（`[10] LoadControl 覆盖完整性`）：反射遍历
`LoadControl` 的全部**有返回值**方法，逐个确认 `LiveLoadControl` 自己声明了它。
换 media3 版本时如果接口新增方法，这条会第一个红，而不是等到真机闪退。
（void 的生命周期钩子 `onPrepared` / `onTracksSelected` 不算 —— 它们的 default 是空实现。）

### 13.3 1.11 里混进了 Kotlin

`refcheck` 扫出唯一一个「没人提供的类」是 `kotlin.enums.EnumEntriesKt`。
media3 的 POM 里<b>没有</b> kotlin-stdlib —— 那条依赖只写在 Gradle metadata 里，
手工摊 jar 的人一定会漏。补了 `kotlin-stdlib-1.9.24`（1.7MB）。

### 13.4 `RequiresOptIn` 不在 `annotation` 里

`androidx.annotation.RequiresOptIn` 由 **annotation-experimental** 提供，不是 `annotation`。
把 annotation 从 1.7.1 升到 1.9.1 并没有解决它，得单独拉 `annotation-experimental-1.5.1`。

### 13.5 顺带修的一个脚本坑

`build-test.sh` 里把两个 jar 拼进 `-cp` 之后立刻不认路：

```
错误: 程序包androidx.media3.common不存在
```

原因是 classpath 里一旦出现 `;`，MSYS 就不再替我们把 `$ROOT`（`/d/Softwares/...`）
转成 `D:/Softwares/...`，而 Windows 版 javac/java 只认后者。
`build.sh` 早就用了 `ROOT_WIN="$(cygpath -m "$ROOT")"`，`build-test.sh` 漏了这一步。
现在两处都用 `cygpath -m`，并且自测的 classpath 直接用 `libs/jar/*` 通配符。

### 13.6 结果

| 项 | 1.5.1 | 1.11.1 |
| --- | --- | --- |
| APK | 2.31 MB | 3.17 MB（多出来的主要是 kotlin-stdlib） |
| 依赖 jar | 14 | 17 |
| 可达类 | 3274 | 4044（无缺失） |
| 自测 | 88 项 | 93 项 |
| 启动日志 | — | `依赖自检通过（17 个关键类都在；media3 1.11.1）` |

最后那行是新加的：`M3Deps` 通过反射读 `MediaLibraryInfo.VERSION`（不直接引用常量，
否则会被 javac 内联成编译时的字面量，日后永远显示旧版本）。

---

## 14. 1.7：`Unexpected runtime error` —— SampleQueue 被两个线程同时动

media3 1.11.1 上去之后，画面刚要有，播放线程就抛：

```
I/M3: MediaPeriod 就绪 → 交给 ExoPlayer 起播
I/M3: ★ 第一帧进队列（8457B，IDR=true）
E/M3: 播放器报错 ERROR_CODE_FAILED_RUNTIME_CHECK：Unexpected runtime error
```

**注意它连解码器都没建**（没有 `★ media3 选中的解码器` 那一行）—— 也就是说，
错误发生在「第一次从队列读样本」的时候，而不是解码环节。

### 14.1 `FAILED_RUNTIME_CHECK` 是怎么来的

`ExoPlayerImplInternal.handleMessage` 的兜底 catch：

```java
} catch (RuntimeException e) {
  int errorCode = (e instanceof IllegalStateException || e instanceof IllegalArgumentException)
      ? PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
      : PlaybackException.ERROR_CODE_UNSPECIFIED;
  ExoPlaybackException error = ExoPlaybackException.createForUnexpected(e, errorCode);
```

它只说「运行时检查失败」，**真正的原因在 cause 里，而我们把 cause 丢了**
（`AppLog` 只打了最外层类名）。

### 14.2 根因：`SampleQueue` 不是线程安全的，我们却从两个线程喂它

```
VIDEO 读线程 ── push() ──► q.sampleData() / q.sampleMetadata()
播放线程    ── render() ──► q.read() / q.discardTo()
```

media3 的设计前提是「一个队列只有一个主人」：`SampleQueue` 内部有
`Allocator` 分配块、`readPosition` / `length`、`sharedSampleMetadata` 区间表，
而它的断言偏偏都是 `checkArgument`：

| 位置 | 断言 | 并发下会怎样 |
| --- | --- | --- |
| `commitSample` | `offsets[prev] + sizes[prev] <= offset`（样本不许重叠） | 读线程刚 `discardDownstreamTo` 把 `totalBytesWritten` 往前推，写线程算出的 `absoluteOffset = total - size` 就可能落在上一帧中间 → `IllegalArgumentException` |
| `discardSamples` | `0 <= count && count <= length - readPosition` | 两边同时改 `length` / `readPosition`，计数当场对不上 |

这正好解释了两件事：错误码是 `FAILED_RUNTIME_CHECK`（`IllegalArgumentException` 专属），
以及它出现的时间点（第一帧刚进队列、渲染器刚开始读的那 60ms）。

### 14.3 修法：队列只归播放线程

`M3VideoSource` 里多了一层 `staging`：

```
VIDEO 读线程 ──push()──► staging（最多 8 帧，超了丢最老的）
                            │
播放线程 isReady()/readData()/getBufferedPositionUs() ──pump()──► SampleQueue
```

- `push()` 只往 `staging` 里放，**一个字节都不碰队列**；
- `pump()` 在播放线程上把 staging 搬进队列，队列压到 8 帧就先停下；
- `SampleQueue` 的所有调用（`format` / `sampleData` / `sampleMetadata` / `read` /
  `discardTo` / 索引查询）现在全部来自播放线程，`backlog()` / `lagMs()` 也加了
  「不是播放线程就返回 0」的守卫 —— HUD 在主线程跑，主线程就是播放线程，所以照常显示。

顺带两个同源的隐患一起清掉：

| 位置 | 原来的写法 | 为什么不行 |
| --- | --- | --- |
| `M3VideoSource.Period.prepare` | 同步 `requestReady()` → `cb.onPrepared(this)` | 此刻站在 `ExoPlayerImplInternal` 调 `prepare()` 的栈里，回调会重入 `MediaPeriodHolder` 的半初始化状态。改成 `PLAYBACK.post(...)` |
| `LiveLoadControl.onPrepared/onStopped` | `allocator.reset()` | 官方 `DefaultLoadControl` 只在自己的 loading 状态上 reset，**分配器一个字节都不动** —— 因为它是 `SampleQueue` 正在用的内存池，`reset()` 等于把空闲块全释放掉。现在只有 `onReleased()` 才 reset |

### 14.4 让下一个 `Unexpected runtime error` 自带现场

`AppLog` 现在会把 **cause 链**（最多 4 层）连同栈帧一起写进缓冲：

```
E/M3: 播放器报错 ERROR_CODE_FAILED_RUNTIME_CHECK：Unexpected runtime error
      (PlaybackException: Unexpected runtime error ← ExoPlaybackException: Unexpected runtime error ← IllegalArgumentException: …)
      at …ExoPlayerImplInternal.handleMessage(…)
    Caused by: androidx.media3.exoplayer.ExoPlaybackException: Unexpected runtime error
      at …
    Caused by: java.lang.IllegalArgumentException: …
      at …SampleQueue.commitSample(SampleQueue.java:872)     ← 现在这一行会出现在日志里
```

另外 `Stream.readData` 自己 catch 一次、记下完整栈再原样抛回去 ——
异常仍然会让上层降级到本地解码（画面不会断），但排障时能看到是哪一行。

### 14.5 顺手修的 `describeMdChannels` 越界

上次日志里还有一条：

```
E/CMD: 应答 0x10026 失败 (ArrayIndexOutOfBoundsException: length=48; index=-134490410)
```

这是「解析对端通道状态表」这个纯日志函数把 `onCmdFrame` 带崩了。
长度字段用 `int` 拼、位移超过 31 位时 Java 的 `<<` 按 `shift & 31` 处理，拼出负数长度，
`Math.min(b.length, i + len)` 取到负数，`i = end` 之后下一次 `b[i]` 就越界。
现在长度一律按 `long` 拼、超界就停手 —— 解析失败最多少一行日志，不允许影响协议处理。

### 14.6 结果

| 项 | 1.6 | 1.7 |
| --- | --- | --- |
| `SampleQueue` 访问线程 | 2 个 | 1 个（播放线程） |
| 异常日志 | 只到最外层 | cause 链 4 层 + 每层 12 帧栈 |
| `onPrepared` 时 reset 分配器 | 是（错） | 否 |
| 自测 | 93 | 93（全绿） |
| 可达类 | 4044 | 4044（无缺失） |

---

## 15. 1.8：`onTracksSelected not implemented` —— 换掉「逐个实现接口」这条路

```
I/M3: ★ 第一帧进队列（8252B，IDR=true，PTS=0）
I/M3: MediaPeriod 就绪 → 交给 ExoPlayer 起播
E/M3: 播放器报错 ERROR_CODE_FAILED_RUNTIME_CHECK：Unexpected runtime error
    Caused by: java.lang.IllegalStateException: onTracksSelected not implemented
      at LoadControl.onTracksSelected(LoadControl.java:177)
      at ExoPlayerImplInternal.updateLoadControlTrackSelection(ExoPlayerImplInternal.java:3824)
      at ExoPlayerImplInternal.handleLoadingPeriodPrepared(ExoPlayerImplInternal.java:3451)
```

### 15.1 为什么又炸在 default 上

上一版（1.7）的修法是「把这个接口的每个方法都实现一遍」。这次漏的是
`onTracksSelected` —— 它有 **4 个重载**，而我只想到生命周期钩子是空实现，
在自测里**主动把 void 方法排除在外**了（理由是「空实现的钩子不实现也没事」）。
这个理由是错的：接口里 void 的 default 同样是
`throw new IllegalStateException("onTracksSelected not implemented")`。

更麻烦的是它的触发时机：`handleLoadingPeriodPrepared` → `updateLoadControlTrackSelection`，
也就是「**period 就绪、开始选轨**」那一刻 —— 前面 Format、第一帧、MediaPeriod 全绿，
一到要出画就翻车。

关于这次要不要退回 1.5.1：不用退。1.5.1 能跑不是因为那个版本更"对"，
而是因为当时的调用路径恰好没碰到这几条重载；1.11 的调用链更长、
参数化重载（`Parameters` / `PlayerId`）更多，碰到的概率就更高。
**这不是版本问题，是「手工实现接口」这条路本身不成立**。

### 15.2 换路：继承官方实现，只覆写四个值

```java
public final class LiveLoadControl extends DefaultLoadControl { … }
```

`DefaultLoadControl` 是公开非 final 的类，它自己就是这个接口的权威实现。
继承之后：

| 谁负责 | 内容 |
| --- | --- |
| 官方实现（继承来的） | `onPrepared` / `onTracksSelected`(×2) / `onStopped` / `onReleased` / `getAllocator` / `shouldContinuePreloading` |
| 我们覆写（只 4 个） | `shouldStartPlayback`（门槛 0）、`shouldContinueLoading`（上限 300ms）、`getBackBufferDurationUs`（0）、`retainBackBufferFromKeyframe`（false）|

由于 `super(...)` 只能是一次构造器调用（不能传一个已经 build 好的对象，那样是包装不是继承），
这里直接调官方的 `protected` 14 参构造器，参数顺序按 `DefaultLoadControl` 的字段顺序。

**接口里剩下的旧签名重载**（无参 `onPrepared/onStopped/onReleased`、3 个不带 `PlayerId`
的 `onTracksSelected`、`shouldStartPlayback(Timeline,…)`）ExoPlayer 内部不会调用，
但它们的 default 也是抛异常的，所以仍然显式写成空实现 ——
这样「本类没有任何方法落在会抛异常的 default 上」是一个**可以断言**的事实，而不是猜测。

### 15.3 自测 [10] 改判据

原来：「有返回值的方法必须由我们自己声明」。
现在：「**任何方法都不允许解析到 `LoadControl` 自身**」：

```java
Method impl = LiveLoadControl.class.getMethod(m.getName(), m.getParameterTypes());
if (impl.getDeclaringClass().equals(LoadControl.class)) → 漏
```

判定的落点是「解析到最后是谁」，所以继承来的官方实现算通过、接口 default 算失败，
不再依赖「有值/无值」这种人为分类。改完这一条立刻点出 7 个漏项
（3 个 `onTracksSelected` + 4 个无参钩子 + 我漏写的 `shouldStartPlayback(Timeline,…)`），
补完后 93 项全绿。

### 15.4 启动时就检查，不要等播放线程

`M3Deps` 新增 `loadControlHoles()`：启动自检阶段用反射把 `LoadControl` 的每个方法
在 `LiveLoadControl` 上解析一遍，落到接口的就算缺件 → **直接退回本地解码**，
日志写明是哪个方法。好处是把「出画瞬间崩、还得靠 fallback 救回来」
提前成「启动时一行日志 + 画面照常」。

成功时那行日志也带上证据：

```
I/M3: 依赖自检通过（17 个关键类都在；LoadControl 全覆盖；media3 1.11.1）
```

### 15.5 顺手做的排查

把 media3 所有 jar 里含 `not implemented` 的字符串全扫了一遍，确认这类「会抛异常的 default」
只集中在 `LoadControl` 一族（外加 `MediaSource.prepareSource(caller, TransferListener, PlayerId)`
和 `ChannelMixingMatrix` 两处与我们无关的）。`MediaSource` 那条：真正的调用路径是
`BaseMediaSource.prepareSource(caller, playerId, bandwidthMeter)`（final，官方实现），
日志里 `MediaPeriod 就绪` 已经证明它跑通了。

| 项 | 1.7 | 1.8 |
| --- | --- | --- |
| LoadControl 实现方式 | implements，逐个手写 | extends DefaultLoadControl |
| 落在抛异常 default 上的方法 | 7 个 | 0 个 |
| 自测 | 93（其中 [10] 判据过松） | 93（判据收紧后仍全绿） |
| 启动自检 | 17 个类 | 17 个类 + LoadControl 全覆盖 |

## 16. 1.9：划一下等一秒 —— PTS 时间轴被「静止画面」吃了

1.8 之后画面一切正常，但**手感晚约一秒**：手指划过，车机要等将近一秒才动。
日志里没有任何错误，HUD 的「滞后」也不大。问题不在帧率、不在缓冲深度，
在**时间轴本身**。

### 16.1 现场

日志里的视频流量长这样（同一段 8 秒）：

| 时段 | 视频字节 | 说明 |
| --- | --- | --- |
| 34.9 → 36.3（1.3s） | +16KB | 屏幕静止，对端几乎不发帧 |
| 36.3 → 37.6（1.3s） | +757KB | 屏幕在动，约 30fps |
| 38.2 起（触摸后） | 900KB/s 连续 | 30fps × 30KB/帧 |

也就是说：**画面一静止，队列就被读空**。这不是异常，是车联的正常形态。

### 16.2 为什么「队列空了」会变成「永久晚一秒」

1. 队列空 → 渲染器没输入 → `isReady()` false → ExoPlayer 判定 `BUFFERING`；
2. `ExoPlayerImplInternal` 在 3→2 的状态切换里 `stopRenderers()`，里面
   `mediaClock.stop()` 把播放位置**冻结**（`StandaloneMediaClock.stop()` 先存 position 再停）；
3. 下一帧到了，2→3 又 `mediaClock.start()`，位置从冻结处**接着走**，而墙钟已经过去 1.3 秒；
4. 我们的 PTS 是「墙钟 − 起点」，于是这一帧的 PTS 天然比位置**超前 1.3 秒**，
   `MediaCodecVideoRenderer` 就老老实实等满 1.3 秒；
5. 位置按 1x 走、PTS 也按 1x 走 → 差值恒定 → **从此每一帧都晚 1.3 秒，永不恢复**。

`ExoPlayerImplInternal` 里这三处我用 javap 逐条对过：
`updatePlaybackPositions()` 取 `mediaClock.syncAndGetPositionUs()`；`setState(2)` 分支
`stopRenderers()`；`setState(3)` 分支 `mediaClock.start()`。

### 16.3 修法：相邻 PTS 的间距必须封顶

抽了个纯逻辑类 `PtsClock`（PC 自测第 [11] 组钉着）：

```
间距 ≤ 150ms   → PTS 照墙钟走（30fps 就是 33ms 一格，实时节奏不变）
间距 > 150ms   → 认为中间停过：抹掉这段空白，新帧只比上一帧晚 8ms
```

抹掉的量累积在 `skewUs` 里，对之后所有帧一致生效，所以不会二次漂移。
8ms 是 `SampleQueue` 要求的「严格单调」与「别白等」之间的平衡点。

顺带两处：

* `push()` 里加一行 `PLAYBACK.post(this::pump)` —— 帧一到就往队列搬，
  不再等 ExoPlayer 自己来问（它在 `BUFFERING` 里的唤醒间隔并不总是 10ms）。
* HUD 的 fps 以前取本地解码器的计数器，media3 引擎下恒为 0，现在按「真正上屏的帧数」算。

### 16.4 顺手把延迟变成可测的数字

以前只有一个「滞后」= 队列里压了多少，那是**我们这一侧的积压**，不是用户感知的延迟。
1.9 用 `setVideoFrameMetadataListener` 拿真实数据：

```
I/M3: 出画延迟 96ms（帧到达→上屏）　近 30 帧均值 104ms　队列 2 帧　抹掉 1292ms/停 1 次
```

PTS 是我们自己发的 → 凭 PTS 回查这帧的到达时刻 → 差值就是「socket → 屏幕」。
环形表 128 格，读写都在播放线程，不加锁。

这一行能直接分工：

| 出画延迟 | 队列帧数 | 结论 |
| --- | --- | --- |
| 小（<150ms） | 小 | 我们这边没问题，剩下的在编码端/网络 |
| 大 | 大 | 解码跟不上在攒帧 → 该降 `MAX_BACKLOG` |
| 大 | 小 | 时间轴又有偏移 → 看「抹掉」那一项 |

| 项 | 1.8 | 1.9 |
| --- | --- | --- |
| 静止→运动后的延迟 | 约 1 秒，永久 | 一帧以内 |
| PTS 规则 | 等于到达时刻 | 间距封顶 150ms |
| 延迟可视 | 只有队列滞后 | 出画延迟 + 队列 + 抹平量 |
| 自测 | 93 项 | 100 项（新增 [11] PTS 时间轴） |

## 17. 1.10：比本地解码还慢半拍 —— 差在 MediaFormat 的三行

1.9 之后「划一下等一秒」没有了，但把它跟本地解码（`H264Decoder`）并排比，还是慢半拍；
画面反而更顺。这两件事同时成立，说明**时间轴已经对了，慢在解码器本身**。

### 17.1 两条通路的唯一差别

把两边的 `configure()` 参数摆在一起，差别只有三行：

| 参数 | 本地解码（`H264Decoder`） | media3 默认 |
| --- | --- | --- |
| `KEY_LOW_LATENCY` | `1` | 不设 |
| `KEY_PRIORITY` | `0`（实时） | 不设 |
| 出帧方式 | 解完立刻 `releaseOutputBuffer(idx, true)` | 等 PTS 到点才 `release` |
| 主循环回访 | 自己的循环，有帧就取 | `doSomeWork` 每 10ms 一次 |

`KEY_LOW_LATENCY`（API 30+）对 Qualcomm 的 c2 解码器意味着「输出缓冲深度压到最小、
不等整帧队列排满」—— 体感通常就是三五十毫秒。media3 **不会**主动设它，因为它的默认
目标是大吞吐的点播；车联要的恰好相反。这不是调参技巧，是两条通路的定位不同。

「画面更顺」也解释得通：media3 按 PTS 节奏出帧（1.9 之后 PTS = 真实到达间隔），
所以 30fps 就是稳稳 33ms 一格；本地解码是「解完立刻丢上屏」，网络抖动会直接反映成顿挫。

### 17.2 改法一：给 media3 一个「车联版」视频渲染器

`LowLatencyVideoRenderer` 继承 `MediaCodecVideoRenderer`，只覆写两处：

```java
getMediaFormat(...)            // super 的返回值末尾追加 LOW_LATENCY=1 / PRIORITY=0
getDurationToProgressUs(...)   // 10000 → 5000，主循环回访更勤
```

* `getMediaFormat` 是 `protected`，正是注入解码参数的官方口子；**必须**在
  `super.getMediaFormat(...)` 的结果上追加，绝不重建 —— 少一个 csd 就是
  「解码器建起来了、一帧都出不来」（1.4-0039 的翻版）。
* 两个 `setInteger` 都包在 `try` 里：个别 ColorOS 版本的 codec 见到不认识的 key 会在
  `configure()` 里抛 `IllegalArgumentException`。低延迟是锦上添花，出画面才是底线。
* 工厂也从 `DefaultRenderersFactory` 继承，`buildVideoRenderers` 只塞我们这一个 ——
  不再让默认实现按扩展模式建一串，也不在同一帧里悄悄换软解（软解兜底交给整个引擎的
  `fallbackToLocal`，更好排查）。

### 17.3 改法二：剩下的偏移用「播放速度」追，不能用 PTS

起播时还有一截偏移：第一帧 PTS=0，而解码器初始化 + 首帧上屏要三四百毫秒，这期间队列
压了十几帧，播放位置还停在 0 —— 之后每一帧都得等「超前量」才轮到，跟帧间距无关。

**不能靠往回砍 PTS 来补**。`MediaCodecVideoRenderer#shouldDropOutputBuffer` 的字节码里
判据是 `earlyUs < -30000`，砍过头的那几帧会变成「过期帧」被 `skipOutputBuffer` 整批丢掉，
直播里丢帧比慢半拍难受得多。正确做法是让播放器稍快一点走：`PlaybackParameters.speed`
改变的是媒体时钟走速，队列被抽干得快 20%，而 **PTS 间距一点没动**，全程每帧按时上屏。

`SpeedTrim`（纯逻辑，自测第 [12] 组钉着）三段式：

```
over ≤ 30ms          → 1.00x（追上就松油门）
30ms < over ≤ 70ms   → 保持（滞回，每次改动都要动 codec operating rate）
over > 70ms          → 1.05x ~ 1.20x（约 1.2 秒追完）
```

上限只到 1.20x：1.3x 的「快进感」眼睛能抓到，而车联最怕画面看着不对劲。物理下限
（解码 + 合成的固有开销）追不掉也不该追，所以 `floorMs` 用「观测到的最小延迟」自学，
并按 4 秒 +4ms 缓慢老化，免得被某次好运永久钉死。

### 17.4 顺带两处

* `MAX_BACKLOG` 8 → 4 帧：队列只负责把读线程和播放线程解耦，不需要囤。
* HUD 的 M3 行改为 `出画 / 积压 / 队 / 抹平 / 追赶`，`追赶 1.xx x` 只在真追的时候出现。

| 项 | 1.9 | 1.10 |
| --- | --- | --- |
| 解码参数 | media3 默认 | `LOW_LATENCY=1` + `PRIORITY=0` |
| 主循环回访 | 10ms | 5ms |
| 队列上限 | 8 帧 | 4 帧 |
| 起播/稳态偏移 | 只能等 | `SpeedTrim` 1.05~1.20x 追平（不丢帧） |
| 自测 | 100 项 | 115 项（新增 [12] 速度追赶 15 项） |

## 18. 1.11：退出/重连之后连不上 —— 我们走得太急

1.10 把延迟压到了本地解码的水平（实测 `出画延迟 113~123ms`、队列 0 帧），
接下来暴露的是**收尾**问题：退出应用或点「重连」之后，Car+ 里一直显示「运行中」，
再连要么被拒、要么连上了却一个字节都不来。

### 18.1 原来是怎么退的

`stop()` 只有一句：`sockets.get(ch).close()`。我们这边瞬间干净，但这是**单方面挂断**：

```
我们 close()  → 内核发 FIN（若发送缓冲里还有数据，可能直接 RST）
对端（CarLife）→ 它的 VIDEO 编码线程正每秒写三四十帧，可能正卡在 write() 里
              → 它把这当成「异常掉线」，会话状态未必回落到空闲
              → Car+ 界面停在「运行中」，而 CarLife 只允许一条会话
              → 下一次连接被拒 / 握手不推进
```

顺带两个更细的问题：

* **退出走的是最脏的那条路**：`退出` 按钮直接 `finish()`，真正的关闭只发生在
  `onDestroy()` 里 —— 进程随时可能被系统回收，socket 甚至来不及关。
* **手势可能停在「按住」**：拖动过程中按返回键，对端收不到 `UP`，重连后画面不跟手，
  看起来像触摸坏了。

### 18.2 改法：先停发 → 再半关 → 等对面收尾 → 最后才 close

`CarlifePlusLink.disconnect(why)` 三步，顺序不能换：

```java
① 停发     sink.shutdown()            // 7 条发送线程关掉，不会再有半帧写出去
② 半关     socket.shutdownOutput()    // 只关写方向，发 FIN；读方向还开着
③ 收尾     sleep(300) → close()        // 读线程把对端剩下的字节和它的 FIN 读完
```

`shutdownOutput()` 和 `close()` 的区别就是这一版的全部要点：前者是「我说完了，你收尾吧」，
后者是「我不听了」—— 对端对这两种情况的处理完全不同，前者才会让它把会话正常结束。

配套三处：

* **读线程在收尾期间继续读**（`while (running || draining)`），否则它一发现 `running=false`
  就跳出循环把 socket 关了，第 ③ 步就白等；
* **`peerEof` 计数器**：每看到一条通道的对端 EOF 就 +1，断开日志直接给出证据；
* **`退出`/返回键/`重连` 都走这条路径**：`quit()` 在后台线程里断开完再 `finish()`，
  `reconnect()` 断开后等 400ms 让组件把状态回落，再重新建链。

断开时的日志长这样（这就是验收标准）：

```
I/CarLife+: 主动断开（退出）：停发 → 半关 7/7 条，等对端收尾
W/CarLife+: CMD 对端正常关闭（收到 1024B）
...
I/CarLife+: 断开完成：半关 7/7，对端 EOF 7/7，用时 318ms
```

`EOF 7/7` 是关键：它说明对面也走了。如果只有 2/7，日志会给一条警告并且**不假装成功**：

```
W/CarLife+: 对端没在半关后关掉连接（EOF 2/7）：CarLife 组件可能仍认为会话在跑
            —— 去 Car+ 里点一次「断开」，再回来重连
```

### 18.3 顺手补的一处

`releaseGesture()`：断开前如果手势还没抬起，先补一个 `TOUCH UP`（带最后那个坐标），
并留 40ms 让它写出去，然后才开始断开。否则对端会一直停在「按住」。

| 项 | 1.10 | 1.11 |
| --- | --- | --- |
| 退出 | 直接 `finish()`，关闭在 `onDestroy` 里 | 后台断开（半关 + 收尾）后再 `finish()` |
| 返回键 | 系统默认 `finish()` | 与「退出」按钮同一条路 |
| 重连 | `stop()` 后立刻重连 | 断开 → 等 400ms → 重连 |
| 断开方式 | `close()`（单方面挂断） | `shutdownOutput()` → 收尾 → `close()` |
| 可观测性 | 无 | `半关 n/7，对端 EOF m/7，用时 x ms` |
| 拖动中断开 | 对端停在「按住」 | 自动补 `TOUCH UP` |
| 自测 | 115 项 | 115 项（本次改动全在 I/O 收尾，纯逻辑无新增） |

## 19. 1.12：三分钟准时卡住 —— 我们把自己掐死了

1.11 之后收尾干净了，剩下的两个问题看着不相关：**「一段时间后卡住不动」**和
**「两个通道都没声音」**。第一个是同一个常量造成的，第二个要先有眼睛才谈得上修。

### 19.1 现场：字节还在流，会话却被判结束

日志尾部是这样的（时间连续、没有任何错误）：

```
18:34:24.525 I/RX-RAW: MEDIA 累计 29347580B
18:34:24.629 I/RX-RAW: MEDIA 累计 29364012B
18:34:24.713 I/RX-RAW: MEDIA 累计 29380444B
18:34:24.819 I/RX-RAW: MEDIA 累计 29396876B
18:34:24.858 W/CarLife+: 第 1 轮会话结束（RX 总计 92519885B　…）
18:34:24.858 I/CarLife+: 全部结束：RX 总计 92519885B　…
18:34:24.858 I/CarLife+: 已按单轮模式退出。要再试一轮：点「重连」
```

**关键反常**：没有任何一条「对端正常关闭」。如果是车机断的，七条通道会各打印一行
`CMD 对端正常关闭（收到 …B）`。这里一条都没有 —— 说明是**我们自己结束的**。

### 19.2 根因：把「最长等待」当成了「会话寿命」

```java
private void waitAllClosed(int e) {
    long deadline = System.currentTimeMillis() + 180_000L;   // ← 罪魁
    while (running && e == epoch && !sockets.isEmpty()
            && System.currentTimeMillis() < deadline) { sleep(500); }
}
```

这段的初衷是「对端一直不说话就别干等」。但它同时给**每一轮正常会话**设了寿命上限：
到第 180 秒，`sockets` 还好好地开着，循环却因为 `now < deadline` 退出，接着
`sessionRounds = 1` 让整个链路收摊。用户看到的就是「过一会儿画面冻在最后一帧」。

数字也对得上：`MEDIA=29396876B ÷ 176400B/s（44.1k×2×16）≈ 166 秒`，加上握手约 14 秒，
正好落在 180 秒 —— 这不是「随机卡住」，是**三分钟准时卡一次**。

### 19.3 改法一：看门狗以「有没有字节」为准，不以时间为准

```java
while (running && e == epoch && !sockets.isEmpty()) {
    sleep(500);
    if (总字节增长了)            idleAt = now;          // 有动静就续命，不封顶
    else if (now-idleAt >= 45s)  return "对端 45 秒无任何字节";
    if (VIDEO 字节增长了)         videoAt = now;
    else if (握手完了 && now-videoAt >= 30s) return "视频流 30 秒无新数据";
}
```

两条判据分工明确：

| 现象 | 判据 | 为什么不会误杀 |
| --- | --- | --- |
| 对端整个卡死 | 45 秒**零字节** | 静止画面下仍有零星帧（日志实证 1.3s/16KB） |
| 声音还在、画面冻住 | VIDEO 30 秒无新字节 | 其他通道仍在流动，只看 VIDEO 才能抓到 |
| 用户主动退出 | `running == false` | 立刻退出，不留痕 |

### 19.4 改法二：会话结束就自动重连，但用数据判断「被拒」

1.11 的 `sessionRounds = 1` 有个理由：「连续自动重连会被 Car+ 判成重复建链」。
那条证据（第 3 轮只活 2 秒）其实是**我们没优雅断开**时的现象，1.11 的半关收尾已经解决
了它。所以 1.12 改成不限轮次，但加两条刹车：

* 退避：1.5s → 3s → 5s，不会一秒钟连十次；
* **快速死亡**：连续 3 轮存活都不到 10 秒，才判定「Car+ 在拒绝重复建链」并停手，
  提示用户去 Car+ 点一次「断开」。判据来自数据，不是预设。

重连前必须清状态，否则第二轮「连上了但一个字节都不回」：

```java
resetRoundState();   // handshakeDone / aesKey / rsa / videoFormat / seenIds / firstRxAt …
```

其中 `handshakeDone` 最要命：`onCmdFrame` 的判据是 `handshakeDone == false`，
留着 true 的话第二轮所有 CMD 帧都会被整段跳过。

`Listener` 也加了个 `onRoundEnd(round, why)`：`DbgActivity` 收到后**重置解码器**。
不清的话新一轮的视频会续在旧 `AvcStream` 的时间轴上（那里还等着下半帧），
画面就停在最后一帧 —— 看起来和「卡住」一模一样。

### 19.5 声音：先分清「没播」和「没声」

音频链路的可疑点太多（音量、路由、焦点、AudioTrack 写没写成、数据本身），
盲猜没意义，所以加了一个纯逻辑体检器 `PcmProbe`（自测第 [13] 组，20 项）。

它只看两个统计量就能定性：

| 数据 | rms | 结论 |
| --- | --- | --- |
| 全 0 | 0 | 对端发的是静音，跟播放器无关 |
| 音乐/人声（幅度 8000 的正弦为 5657） | 500~8000 | 正常 |
| 均匀随机字节（AES 密文） | ≈18918 | 忘了解密 |

密文那条判据是核心：AES 输出的每个字节都均匀分布，rms 恒定落在 18000 上下；
而**再响的音乐也过不了 10000**。这比「看峰值是否贴着满量程」可靠得多。

同时把三样系统状态搬到 HUD 和日志里（都在我们代码之外，却最常背锅）：

```
音频 44100x2x16　块 7157　播 29.4MB　音量 9/15　扬声器（可用 扬声器/蓝牙A2DP）　播放中
　　峰 3120 rms 640 静音 42% → 正常
```

* **音量 `0/15`** → 声音确实播出去了，只是被静音；
* **输出 = 蓝牙A2DP 而车机没连** → 声音跑到蓝牙去了；
* **体检 → 全静音** → 对端没发声音；
* **体检 → 疑似密文** → 我们漏了一处解密。

另外顺手三件：`PERFORMANCE_MODE_LOW_LATENCY`（车联要跟着手走，不要音乐厅）、
`requestAudioFocus`（OEM 有时会把没申请焦点的媒体压掉）、以及 TTS/VR 通道
（9241/9242）的**首帧记录** —— 那两个通道的音视频我们还没解，「media 有声音但播报没有」
是预期行为，先记下它到底有没有数据。

| 项 | 1.11 | 1.12 |
| --- | --- | --- |
| 会话寿命 | 180 秒硬上限（≈3 分钟准时卡） | 不限；只看有没有字节 |
| 断流恢复 | 只能手动点「重连」 | 自动重连（退避 + 快速死亡判定） |
| 画面冻住但声音还在 | 不会发现 | VIDEO 30 秒无新字节即重连 |
| 重连后解码器 | 手动重连才重置 | `onRoundEnd` 自动重置 |
| 音频诊断 | 只有「块 N / 播 X MB」 | 体检（静音/正常/密文）+ 音量 + 路由 + 焦点 |
| 自测 | 115 项 | 135 项（新增 [13] PCM 体检 20 项） |

## 20. 1.13：黑屏、静音、重连 —— 三处「状态没跟着对象走」

这一轮报上来六条，其中三处黑屏/静音其实同一个病根：**对象换了，状态没跟过去**。

### 20.1 切引擎 / 切后台回来黑屏：Format 落在被扔掉的对象上

```java
// 1.12 的顺序（错的）
if (videoKnown) m3.setVideoFormat(...);   // 交给当前 source
m3.start(surfaceView);                    // 里面 source = new M3VideoSource()  ← 换掉了
```

`M3Decoder.start()` 第一件事就是 `source = new M3VideoSource()`。所以上一行喂的 Format
落在那只马上被丢弃的对象上，新 source 的 `format` 一直是 `null` →
`queueFormatted` 永远不打开 → **所有帧被挡在 staging，一帧都进不了队列**。
日志里不会有一条错误（没有失败，只是安静地什么都不做），屏幕全黑。

触发条件正好是「Surface 重建」的那两条路径：切引擎、切出去再回来。

修法是把格式记在**引擎**上，而不是 source 上：

```java
setVideoFormat()  → 存 fmtW/fmtH/sps/pps，再转发给当前 source
start()           → 新建 source 之后立刻 applySavedFormat()
```

### 20.2 黑屏的第二层：拼帧器卡在半帧上

`AvcStream` 把「一块块切片」拼成完整 AU。如果切引擎的那一刻它正卡在「一帧三块、
只收到两块」，下一条流的下半帧就会被接在这半帧后面 —— 之后**每一帧的边界都错位**，
解码器永远等不到完整帧。表现同样是「黑屏，而且不会自愈」。

新增 `AvcStream.reset()`：丢半帧、**保留 SPS/PPS**（切后台不换流，对端不会重发参数集），
在 `surfaceCreated` 与 `switchEngine` 里各清一次。

再加一条兜底：`AvcStream` 顺便缓存最近一个 IDR。新解码器建起来后先把这一帧重放一次，
屏幕立刻有东西，不用等对端下一个关键帧（本地解码与 media3 都只认关键帧起步）。
同时把 IDR 间隔打进日志 —— 它直接决定「切回来要黑多久」：

```
I/DBG: IDR #2（距上一个 1000ms）
W/DBG: Surface 重建 后 1500ms 仍未出画：IDR 共 0 个，还一个都没收到 —— 视频流还没到关键帧
```

### 20.3 m3 比本地慢：追平判据从一开始就没触发过

1.10 引入的速度追赶，判据是「实测延迟 − 自学的物理下限」：

```
over = avg(120ms) - max(60ms, floorMs=60ms) = 60ms
60 < DEADBAND(70) → 保持 1.00x     ← 永远停在这一行
```

下限的起手值 60ms、实测 120ms，差值正正好落在死区里，所以**一次都没追过**。
日志一直很安静，延迟也就一直稳稳比本地高一百多毫秒。

1.13 换成直接问「时间轴落后多少」——`lagMs()` = 墙钟 − 队列里最老一帧的 PTS：

```java
lag  = lagMs();                 // 播放位置落后实时多少毫秒，一个数说清
over = max(0, lag - 40);        // 留 40ms 给解码抖动，追到 0 会频繁 BUFFERING
```

同时把追赶上限从 1.2x 提到 2.0x、时间常数 1200ms → 700ms：300ms 的起播积压现在
半秒内吃掉，而不是一秒半。2.0x 只在积压很大时短暂出现，30fps 画面里基本看不出来。
队列上限也收到 3 帧（≈100ms）。

### 20.4 默认引擎改成本地解码

本地解码没有时间轴、没有渲染器排队，解完立刻 `releaseOutputBuffer(true)` ——
它是这条链路的基准线。默认值就该是快的那个，media3 留给「解码:本地」按钮做 A/B。

### 20.5 重连 = 拉起 Car+

七个端口是 Car+ 作为手机侧自己 bind 的。会话在它那边变成「异常结束」后，光靠我们
重试 `connect()` 只会一直等到超时（它不重建 listener，端口就是死的）。

现在的重连路径：`断开（半关 + 收尾）→ 拉起 Car+ CarlifeActivity → 1.5s 后我们连上去`。
拉起 Car+ 会把本应用压到后台、Surface 会销毁 —— 这正是 20.1 / 20.2 必须一起修的原因。

### 20.6 声音：先判「数据是明文还是密文」，再判「声卡有没有在放」

1.12 的体检只报「静音 / 正常 / 密文」，但密文那一档只是警告，没有真的去解密。1.13 补上：

```java
rms < 12000                    → 明文（正常音频不会那么"白"）
AES 解密成功 且 rms 明显更低    → 密文 → 之后每块先解密再播
连判 3 块、2 票为准             // 明文块有 1/256 概率恰好通过 PKCS5，单票会被带偏
```

另外补两个「以前看不见」的量：

* **播放头**（`getPlaybackHeadPosition`）：`write()` 成功只说明 memcpy 成功，
  播放头才说明声卡真的在消费。写入涨、播放头不动 = 设备独占 / 路由错误。
* **测音按钮**：播 400ms 1kHz 正弦，绕开 CarLife 数据。听到 → 输出链路没问题，
  问题在 PCM 数据；听不到 → 别再查数据了，先查音量、蓝牙占用、车机音频通道。

HUD 的音频行现在是：

```
音频 44100x2x16　块 7157　写 29.4MB　声卡 1234567帧　播放　音量 9/15　扬声器（…）
　　峰 3120 rms 640 静音 42% → 正常
```

| 项 | 1.12 | 1.13 |
| --- | --- | --- |
| 默认引擎 | media3 | 本地 MediaCodec（按钮切 M3） |
| 切引擎/回前台 | 黑屏（Format 丢失 + 半帧） | 重放最近 IDR，立刻出画 |
| m3 追赶判据 | 延迟 − 自学下限（死区内，从不触发） | 时间轴落后量（`lagMs`） |
| m3 追赶上限 | 1.20x / 1200ms | 2.00x / 700ms |
| 重连 | 断开后自己重连 | 断开 → 拉起 Car+ → 再连 |
| PCM 密文 | 只警告 | 自动判定并解密 |
| 音频诊断 | 写入量 + 体检 | 再加播放头 + 测音按钮 |
| 自测 | 135 项 | 135 项（本轮改动全在 Android 侧的状态传递） |

## 21. 1.14：黑屏的根在拼帧错位，静音的根在「输出被重路由」

上一轮（1.13）修的是「状态没跟着对象走」，这一轮拿到的日志把两件事钉死了。

### 21.1 决定性证据：解码器起来了，然后<b>一帧都不吐，也不报错</b>

用户切出去再回来，日志是这么一段（00:25:24.5）：

```
I/DBG: Surface 就绪，启动解码（本地 MediaCodec，当前估 1920x1088）
I/DEC: 解码线程已启动（1920x1080，等第一个 AU）
I/DBG: 重放最近的 IDR（203255B）叫醒新解码器
I/DEC: 带上 SPS/PPS（18B/4B）
I/DEC: 解码器已启动第 2 次：c2.qti.avc.decoder（硬件硬解）　1920x1080
        ← 之后整整 8 秒，VIDEO 通道还在进字节，解码器再也没有「输出格式」「第一帧」
W/DBG: Surface 重建 后 1501ms 仍未出画：IDR 共 6 个，距上一个 698ms
```

没有异常、没有 `ERROR_CODE`、`write` 也没失败 —— 硬解<b>接受了输入，什么都不吐</b>。
这种「沉默的坏」在硬解上有两个常见来源：喂进去的码流本身是坏的，或者它挂在一块
已经作废的 Surface 上。而 203KB 的「IDR」就是第一个线索：正常一帧 10~200KB，
这个数字说明拼帧器把十几张图攒成了一「帧」。

### 21.2 拼帧为什么会错位：两个错叠加

**错一：块边界被当成了帧边界。** 旧实现靠「这一块的第一个 VCL 是不是 first_mb=0」
判断新图开始。只要有一块是「上一张图的尾巴 + 下一张图的头」，它就既收不了口、
又不会切错 —— 于是攒下去，攒到某一块恰好以新图开头才整段吐出去。吐出去的是一坨
「多张图 + 边界错位」的字节：硬解能接受，但一帧都解不出来。

**错二：跨线程改状态。** `AvcStream.reset()` 是在主线程（`surfaceCreated` /
`switchEngine`）调的，而 `feed()` 在 VIDEO 通道的读线程上跑。`buf.reset()` 恰好撞上
`buf.write()` 中间，就会留下「buf 里有数据、`has` 却是 false」的状态 —— **之后每一帧
都由上一张的尾巴 + 这一张的头拼成，永远好不了**。这就是「切引擎后定住」。

修法是把「帧边界」从块边界里彻底解耦：

```java
feed(chunk) {
    if (块本身以新图开头) flushAll();      // 正常路径：立刻收口，不多等一块（省 33ms）
    buf.write(chunk);
    split();                              // 在缓冲区里找图起点，把完整的图逐张吐出去
}
```

`split()` 只看码流本身：扫 NAL，遇到「VCL 且 first_mb_in_slice == 0」就是一个图起点，
参数集/SEI 紧贴在图前面时起点算在它们上面（AU 自带 SPS/PPS）。缓冲区开头那截「半张图」
直接丢掉 —— 半张图喂给硬解不是花屏，而是让它<b>再也不吐帧</b>。

`reset()` 改名 `requestResync()`：只设一个 volatile 标记，真正的清空动作发生在
`feed()` 里（也就是读线程上），跨线程竞争没有了。

### 21.3 硬解自己会喊救命（三层）

| 层 | 做什么 | 日志 |
| --- | --- | --- |
| 记关键帧 | 解码器自己缓存最近一个 IDR，任何一次重建都先喂它 | `重放缓存的关键帧（…B）叫醒解码器` |
| 看门狗 | 最近 400ms 还在喂帧，却 1.5s 没有一帧出画 → 就地重建 + 重放关键帧 | `解码卡住：1500ms 没有一帧出画（已喂 812 帧…）—— 重建解码器` |
| 换 Surface | 连续重启还是不出画 → 换一块全新的 SurfaceView（硬解挂在作废的 BufferQueue 上时，重配置同一块队列是没用的） | `换一块新的 SurfaceView 重来：…` |

顺带把切引擎的主线程停顿从 800ms 降到 300ms（`join` 超时），
media3 那边也加了「推了帧 3 秒不出画 → 自动退回本地」——两条引擎都不会再定死在黑屏上。

### 21.4 声音：数据是有的、声卡也在走，问题在「送到哪儿去了」

日志里的三个数：

```
I/AUD: AudioTrack 已开：48000Hz 2声道 16bit … 音量 50/160　输出 ?（可用 听筒/扬声器）
I/AUD: 音频体检：峰 5410 rms 663 静音 61% → 正常　写 2.8MB　声卡 716688 帧　播放
```

`写 2.8MB / 声卡 716688 帧`（15 秒音频，正好实时）说明**整条软件链路是通的**：
数据是真的、AudioTrack 在消费。剩下的可能只有三种，1.14 各打一枪：

1. **输出被重路由**：`输出 ?` 表示 `getRoutedDevice()` 给不出设备。车联组件常把手机
   切进「通话/车载」模式，媒体流被挪到听筒或一条没有实际输出的通路上 —— 播放头照样走，
   就是没人听得见。→ 现在 `setPreferredDevice(内建扬声器)` 明确钉死，并打出实际设备。
2. **低延迟通路静音**：`PERFORMANCE_MODE_LOW_LATENCY` 在部分 ROM 上会把轨切到
   MMAP/无中断通路，「播放头在走、一点声音都没有」。→ 去掉，回到普通通路 + 46ms 缓冲。
3. **焦点被抢后系统压静音**：日志里两次 `音频焦点变化：丢失`。→ 丢失就立刻重抢
   （限速 1.2s、上限 5 次），HUD 里直接显示焦点状态。

还有一个容易被忽略的事实：**对端送来的是「音量之后」的音频**（CarLife 抓的是混音输出），
所以手机媒体音量 31%（50/160）意味着波形只有满量程的三成 —— 车上听着就像没声音。
现在音量低于 60% 会在日志里直说。

诊断手段也补齐了：

* **测音改走主轨**（插到队列头）：验的不再是「系统输出通不通」，而是<b>我们这条轨</b>；
* **最近 5 秒窗口体检**：累计值一旦响过一次就永远显示「正常」，窗口才回答「现在有没有声音」；
* **播放头看门狗**：写入在涨、播放头不动 → 3 个周期后自动重建 AudioTrack；
* 体检行加了 `欠载 N`（`getUnderrunCount`）和 `系统认为音乐在播 是/否`。

### 21.5 这一轮改了什么

| 项 | 1.13 | 1.14 |
| --- | --- | --- |
| 拼帧边界 | 由「块的第一个 VCL」决定 | 由码流里的图起点决定，与块边界无关 |
| 半帧处理 | 主线程直接 `buf.reset()`（有竞争） | `requestResync()` 标记，读线程执行 |
| 解码器卡死 | 无感知，黑屏到底 | 1.5s 看门狗 → 重建 + 重放关键帧 |
| Surface 作废 | 无感知 | 连续 2 次重启无输出 → 换新 SurfaceView |
| 切引擎停顿 | 主线程最多 800ms | 300ms |
| m3 定住 | 只能手动切回 | 3 秒不出画自动退回本地 |
| 音频输出 | 交给系统默认路由 | 钉内建扬声器 + 实际设备进日志 |
| 音频通路 | LOW_LATENCY（MMAP 可能静音） | 普通通路 |
| 音频焦点 | 丢了就丢了 | 自动重抢（限速限量） |
| 音频诊断 | 累计体检 | 累计 + 5 秒窗口 + 欠载 + 播放头看门狗 |
| 测音 | 独立轨 | 走主轨（队头） |
| 自测 | 135 项 | 146 项（新增 11 项：块边界解耦 / resync 丢半帧） |

### 21.6 实机验收：看这几行

```
I/DEC: 解码器已启动第 N 次：c2.qti.avc.decoder（硬件硬解）　1920x1080
I/DEC: 重放缓存的关键帧（…B）叫醒解码器
I/DEC: ★ 第一帧已经画到屏幕上          ← 切后台回来 / 切引擎之后必须再出现一次
I/AVC: 丢掉帧头前的 …B 残余（不是完整图…） ← 出现也正常，说明重新对齐了
W/DEC: 解码卡住：…                    ← 出现说明看门狗抓到了，紧接着应恢复出画
W/DBG: 换一块新的 SurfaceView 重来：…   ← 最后的兜底，之后应立刻有画面

I/AUD: 输出钉到内建扬声器（id …）：已生效
I/AUD: 实际输出设备：扬声器 id …
I/AUD: 测音结果：声卡走了 … 帧（300ms 应约 14400 帧）→ 播出去了…
I/AUD: 最近 5 秒：峰 … rms … 静音 …%
```

## 22. 1.15：别再重建解码器 —— 黑屏的根在「缓存的关键帧本身是坏的」

声音在 1.14 就解决了（`输出钉到内建扬声器` + 去 LOW_LATENCY + 焦点重抢，日志里
`声卡 716688 帧` 早就说明软件链路是通的）。这一轮只剩画面，而这一轮的日志把病灶钉死了。

### 22.1 决定性对比：同一个「重放关键帧」，一次成、六次全灭

```
00:55:05.249 I/DEC: 重放缓存的关键帧（8287B）叫醒解码器
00:55:05.295 I/DEC: 输出格式 1920x1088 crop=1920x1080
00:55:05.298 I/DEC: ★ 第一帧已经画到屏幕上            ← 成

00:55:11.312 重放缓存的关键帧（192384B）→ 之后：没有输出格式，没有一帧，没有异常
00:55:12.884 重放缓存的关键帧（191113B）→ 同上
00:55:14.192 media3 拿的是同一段（M3: 推入 3，出画 0）
00:55:14.440 换回本地（191113B）→ 同上
00:55:16.055 / 17.648 / 17.726 又重放三次 → 同上
```

六次重建里，本地解码换了 5 个实例、media3 换了 1 个、SurfaceView 还换过 1 块，
**没有任何一次出画**。三条结论只能同时成立：

1. 不是解码器坏了 —— 换个实例还是不出；
2. 不是 Surface 坏了 —— 换块新的还是不出；
3. 是**喂进去的字节**坏了，而且每次重建都先喂同一段坏字节。

### 22.2 那段字节为什么坏：`isIdr` 是个太松的判据

`lastIdr` 原来是这么存的：

```java
if (isIdr(norm)) lastIdr = norm;      // isIdr = 「这段里有没有 type 5」
```

于是一段「上一张 P 图的尾巴 + 下一张 IDR 的头」也会被当成关键帧缓存起来 —— 它的
**第一张图是 P 图**。拿它去叫醒新解码器，硬解最先收到的是一张没有参考帧的 P 图：
不抛异常、不报 `ERROR_CODE`、`write` 也不失败，只是从此**一帧都不吐**。
每次重建都重放它，于是每次重建都必黑 —— 日志里那六次就是这个循环。

顺带说明为什么 8287B 那次能成：那是会话第一帧，自带 SPS/PPS，是干净的 AU。

### 22.3 三处改动

**① 换 Surface 不再重建解码器。** 切后台、改布局都只是 Surface 被销毁又重建，
解码器根本没必要死。现在 `surfaceDestroyed` 只做 `detachSurface()`（输出丢在解码器里，
参考帧和喂帧进度都留着），回来 `setOutputSurface(新 Surface)` 改接一下，
下一帧解码完就直接出画 —— 不重放、不等 IDR、没有重建，也就不可能再黑。

```java
// 1.14
surfaceDestroyed → stopDecoders() → 回来 startDecoder() → 重放旧关键帧 → 黑
// 1.15
surfaceDestroyed → detachSurface() → 回来 attachSurface() → 下一帧直接出画
```

**② 缓存的关键帧必须是「以 IDR 开头」的干净 AU。** 判据从「里面含 IDR」换成
「第一个 VCL NAL 就是 IDR」，并且缓存时自动补上 SPS/PPS 前缀（换引擎后另一套 csd 靠不住）。

**③ 新解码器起步加闸门。** `openNow()` 之后 `needKey = true`，`submit()` 里
非关键帧一律不进解码器（计数、打日志，不喂）。加上 `AvcStream.awaitKeyframe()` 在拼帧层
再拦一道：换解码器时先把缓存扔掉，只等对端下一个 IDR（CarLife 大约 1~2 秒一个）。
多等 1 秒，换的是「不会把硬解喂死」。

### 22.4 黑屏自救阶梯

1.14 的问题是「黑了就一直重建」，每次重建都重放同一段可疑字节。现在按阶梯来，
**每一级只换一个变量**：

| 级 | 动作 | 日志 |
| --- | --- | --- |
| 0 | 正常 | — |
| 1 | 扔掉缓存的关键帧 + 重新对齐 + 闸门只放行 IDR | `自救 1/2：扔掉缓存的关键帧…` |
| 2 | 换一块全新的 SurfaceView（渲染队列作废时唯一有效的手段） | `换一块新的 SurfaceView 重来` |

各级都失败就老实写着「等关键帧」，不再假装在救。

### 22.5 其他

* 看门狗判据从「最近有帧入队」改成「最近真的喂进解码器」（`lastFedAt`）：
  闸门关着等 IDR 时队列里一堆 P 帧在被丢掉，按入队时间判会把解码器翻来覆去重建，
  正好和「等一个新 IDR」打架；
* 重建时清空帧队列 —— 里面全是没参考帧的 P 帧，喂了只会添乱；
* `Surface 销毁` 时不再压住 VIDEO 的 ACK：压住只会让对端攒一大坨，回来一次灌下来，
  那种突发正是拼帧错位的温床。现在流不断，回来就是「活着」。

### 22.6 这一轮改了什么

| 项 | 1.14 | 1.15 |
| --- | --- | --- |
| 切后台回来 | 杀解码器 → 重建 → 重放旧帧 | `setOutputSurface` 改接，解码器不停 |
| 关键帧缓存判据 | 里面含 IDR | 第一个 VCL 就是 IDR + 自带 SPS/PPS |
| 缓存不合格时 | 照样重放 | 丢掉，等对端新的 |
| 新解码器起步 | 队列里剩什么喂什么 | 闸门：非关键帧不进解码器 |
| 重放失败之后 | 无限重放同一段 | 阶梯自救（换关键帧 → 换 Surface） |
| 看门狗判据 | 最近有帧入队 | 最近真的喂进解码器 |
| 重建时帧队列 | 保留 | 清空 |
| Surface 销毁 | 压住 VIDEO ACK | 不压，流不断 |
| 日志 | 「重放最近的 IDR（…B）」 | 加 `NAL 类型／几张图`，一眼看出是不是拼错了 |
| 自测 | 146 项 | 168 项（新增 22 项：关键帧判据 / 闸门 / 缓存卫生） |

### 22.7 实机验收：看这几行

```
I/DEC: 解码器一直没停：输出已改接到新 Surface（不重建、不重放、不等 IDR）  ← 切后台回来应有的
I/DEC: ★ 第一帧已经画到屏幕上                                            ← 应该出现第二次
I/DEC: 解码器已启动第 N 次：c2.qti.avc.decoder（硬件硬解）…（只放行关键帧，P 帧在闸门外丢掉）
I/DEC: 首个关键帧已进解码器（…B，7,8,5（3 个 NAL／1 张图），此前丢掉 N 帧）
I/DEC: 重放缓存的关键帧（…B，7,8,5（3 个 NAL／1 张图））叫醒解码器
W/DEC: 缓存的关键帧不合格（不是以 IDR 开头，…）→ 丢掉，等对端新的
W/DBG: 自救 1/2：扔掉缓存的关键帧 + 重新对齐，只等对端新的 IDR
```

**如果还是黑**，看 `首个关键帧已进解码器（…B，…（N 个 NAL／M 张图））` 这一行：
`M` 大于 1 就说明那段字节确实是多张图拼出来的，问题还在拼帧；`M` 等于 1 却仍不出画，
那就是这段 H.264 本身硬解不吃，得换一条路（比如把这段存下来离线验）。

## 23. 1.16：四条现象拼在一起，本地解码的死因是「喂进去的关键帧没有参数集」

用户这次给了四份日志 + 一条音频问题，刚好把四个组合都覆盖了：

| # | 场景 | 结果 | 日志里的关键行 |
| --- | --- | --- | --- |
| 1 | 本地解码 · 切出去回来 | 异常（黑） | `01:37:45.332 Surface 没了：保持运行…` → `01:37:45.400 取输出缓冲失败 (Released state)` → 之后 12 次重建全灭 |
| 2 | media3 · 切出去回来 | 正常 | —（m3 本来就 stop + 重建，这条路是通的） |
| 3 | 本地 → media3 | 异常 | `01:37:24.422 解码引擎 → 本地 MediaCodec`，随后喂 185527B 裸 IDR，一帧不出 |
| 4 | media3 → 本地 | 异常 | 同上，同一个死法 |
| 5 | 启动后自动播放音乐 | 失效，手动播正常 | `01:38:02.501 AudioTrack 已开 … 焦点 已拿到`（会话都还没建就先抢了焦点） |

### 23.1 决定性对比：成功的只有一种字节，失败的是另一种

把整份日志里「喂进解码器的关键帧」和「有没有出画」对上，规律干净得不像巧合：

```
成功  01:37:38.777  首个关键帧（8252B，7,8,5（3 个 NAL／1 张图）） → 输出格式 → ★ 第一帧
成功  01:38:06.226  首个关键帧（8287B，7,8,5（3 个 NAL／1 张图）） → 输出格式 → ★ 第一帧
失败  01:37:24.464  首个关键帧（185527B，5（1 个 NAL／1 张图））     → 什么都没有
失败  01:37:34.496  首个关键帧（44324B， 5（1 个 NAL／1 张图））     → 什么都没有
失败  01:37:46.168  首个关键帧（182181B，5（1 个 NAL／1 张图））     → 什么都没有
失败  01:37:49.178  首个关键帧（182809B，5（1 个 NAL／1 张图））     → 什么都没有
失败  01:37:50.754/52.191/54.277/55.816/57.473/59.021/59.131 …
                    全是「只有 5」的单个 NAL                          → 一个都没出
```

**出画的每一次，AU 都自带 SPS+PPS；没出画的每一次，AU 都只有一张裸 IDR。**
原因也清楚：对端只在「视频初始化后的第一帧」把参数集塞在流里，之后每个 IDR 都是裸的
type 5 —— 那是给「已经在跑的解码器」续参考帧用的，不是给新解码器的起步帧。
而 1.15 每次重建/换引擎都重放这种裸 IDR，于是每次都黑，重建十二次就黑十二次。
这就是「切出去回来」「切引擎」三个组合同一个病的根。

顺带说明 m3 为什么看着「更耐」：media3 在 `start()` 时会把 csd-0/csd-1 交给解码器，
第一帧裸 IDR 也常常吃得下；而我们的手写路径每次都自己新建 MediaCodec + 重放，
踩的是同一个坑，只是更频繁。

### 23.2 修法一：叫醒解码器的关键帧，一律自带 SPS/PPS

`AvcStream.prependParams(au, sps, pps)`：AU 里没有参数集就在最前面补一对（SPS 在前、
PPS 在后；重复一个 SPS 是合法的，顺序颠倒不是）。三个落点都用它：

* `AvcStream.rememberKey()` —— 缓存关键帧时补；
* `AvcStream.keyWithParams()` —— 界面层重放时再补一次（参数集可能比帧晚到）；
* `H264Decoder.feed()` / `kick()` —— 解码器自己那份缓存也补。

于是「重放最近的关键帧」这行日志会从 `5（1 个 NAL／1 张图）` 变成
`7,8,5（3 个 NAL／1 张图）` —— 和历史上唯一成功的那两次同一种字节。**这一行就是验收点。**

### 23.3 修法二：不再指望「解码器活着换 Surface」

1.15 的思路是 `setOutputSurface` 改接，理论更省，但真机上 Surface 一销毁 Codec2 组件
本身就进了终态：

```
01:37:45.332 I/DEC: Surface 没了：解码器保持运行（不重建），输出先丢弃，回来直接改接
01:37:45.400 E/DEC: 取输出缓冲失败（重建解码器）(IllegalStateException: Invalid to call at
                    Released state; only valid in executing state)
01:37:45.420 W/DEC: 解码器 stop 失败（多半已进入错误态）
```

现在老实收尾：`onSurfaceGone()` → `stop()`，回来重建 + 重放**带参数集**的关键帧。
另外补了两处生命周期卫生：

* **线程代际（gen）**：`start()`/`stop()` 都 `gen++`，解码线程只认自己那一代。
  以前 `stop()` 的 join 只给 300ms，卡在 configure 里就超时，于是 `stop()` 在主线程
  把 codec 还给系统 —— 而解码线程还在 `dequeueOutputBuffer` 里，下一次调用就抛上面
  那条 `Released state`；它自己再重建一个，同一块 Surface 上就有两根线程各解一半帧。
  现在线程没退出就**不还**，交给它自己收尾。
* **重建退避**：连续失败超过 5 次，重建间隔压到 3 秒。1.15 是 15 秒建 12 个解码器 ——
  那种频率除了耗硬解实例池，没有任何好处。

### 23.4 修法三：自救阶梯最后一级改成换 media3

原来是「换 SurfaceView」，实机证明没用（换块新 Surface 也黑）。现在：

| 级 | 动作 | 依据 |
| --- | --- | --- |
| 1 | 扔掉缓存关键帧 + 重新对齐，只等对端新的 IDR | 缓存可能是坏的 |
| 2 | 换一块全新 SurfaceView | 渲染队列作废 |
| 3 | **换 media3 接手** | 用户实测「m3 切出去回来正常」，它是被验证能走的路 |

三级走完最多 4.5 秒，一定有画面（m3 要是也不行，日志会直说）。本地引擎仍是默认
（用户之前要求「默认本地」），但它再也卡不死在黑屏上了。

### 23.5 m3 慢半拍的真正原因：调速一次都没生效过

日志里每秒几十条：

```
W/M3: 设置播放速度 1.2828571 失败：java.lang.IllegalStateException:
      Player is accessed on the wrong thread.
      Current thread: 'ExoPlayer:Playback'   Expected thread: 'main'
```

`setSpeedSink` 是从 `onFrameAboutToBeRendered` 里调的，那跑在 ExoPlayer 的播放线程上，
而 `Player` 只允许在创建它的线程（主线程）访问 —— 于是「按时间轴落后量加速追平」这套
从 1.12 起写的逻辑，**一次都没真正执行过**，m3 一直比本地多那几十毫秒就来自这里。
现在投递到 `player.getApplicationLooper()`，并合并连发（播放线程每帧都可能改一次，
只有最新值有意义）。修完 m3 的追赶才真正开始工作。

### 23.6 自动播放音乐失效：我们在会话建立前就把焦点抢走了

```
01:38:02.294 AUD: 音频输出线程已启动（等 MEDIA 的参数帧 0x30001…）
01:38:02.501 AUD: AudioTrack 已开 … 焦点 已拿到        ← 这时候还没连上 CarLife
01:38:06.207 首个视频块（会话这才开始）
```

`AUDIOFOCUS_GAIN` 是在开轨那一刻就拿的，而开轨早于会话建立、更早于车机那边「连上自动
播放音乐」。别的应用一旦看到焦点被别人永久持有，自动播放就被按停在暂停态 —— 手动点
播放才恢复（它会把焦点抢回去，日志里 `焦点被抢，重新申请焦点` 就是这么来的），
而 1.14 的「丢焦点就重抢，1.2 秒一次、最多 5 次」又和它来回打架。

现在的策略：

* **焦点延后到「真的收到有声的 PCM」再申请**（`maybeFocus`）；
* 一直只有静音块时，收数据满 8 秒也会把焦点要下来（防 ROM「没焦点就压静音」）；
* **永久丢失（LOSS）就老实让出去**，不再自动重抢 —— 让别人的音乐正常播；
* 短暂的 `LOSS_TRANSIENT / CAN_DUCK` 不管：系统会自动还回来；
* 抢不到也不硬撑：8 秒一次、一轮会话最多 3 次，HUD 里直接写焦点状态。

### 23.7 这一轮改了什么

| 项 | 1.15 | 1.16 |
| --- | --- | --- |
| 重放/叫醒用的关键帧 | 裸 IDR（`5`） | 自动补 SPS+PPS（`7,8,5`），三处落点统一 |
| 切后台回来（本地） | `setOutputSurface` 改接（真机必死） | `stop()` 收尾 + 重建 + 带参数集重放 |
| `stop()` 与解码线程 | join 超时就主线程释放 → `Released state` | 线程代际隔离，线程没退就不还 |
| 重建频率 | 15 秒 12 次 | 连败 5 次后退避到 3 秒一次 |
| 黑屏自救第 3 级 | 换 SurfaceView（无效） | 换 media3（实机验证可用） |
| m3 调速 | 播放线程上调 Player，全部失败 | 投 main looper，合并连发 |
| 音频焦点 | 开轨就抢、丢了必抢 | 有声才抢、永久丢失就让出去 |
| 自测 | 168 项 | 180 项（新增 12 项：参数集前缀 / 顺序 / 幂等 / keyWithParams） |

### 23.8 实机验收：看这几行

```
I/DBG: 重放最近的关键帧（…B，7,8,5（3 个 NAL／1 张图））叫醒新解码器   ← 必须是 7,8,5
I/DEC: 首个关键帧已进解码器（…B，7,8,5（3 个 NAL／1 张图），此前丢掉 N 帧）
I/DEC: 输出格式 1920x1088 crop=1920x1080
I/DEC: ★ 第一帧已经画到屏幕上                                        ← 切回来之后应再出现

I/M3: 播放速度 1.12x（时间轴落后 …ms…）        ← 正常出现，且不再有 wrong thread 的 W/M3
W/DBG: 本地解码连续不出画，换 media3 接手：…   ← 只有真救不回来时才会看到

I/AUD: 收到有声的 PCM，这才申请焦点（第 1 次）
I/AUD: 焦点被别人拿走：先让出去（这样别的音乐应用才能正常播）
```

**如果本地切回来还是黑**，就看那一行 `首个关键帧已进解码器（…，???（N 个 NAL／M 张图））`：

* `7,8,5` 却仍不出画 → 参数集前缀不是病因，那段 H.264 本身硬解不吃（下一步该拿这段
  码流离线验，或者直接默认 m3）；
* 还是 `5` → 说明补参数集那条路没走到（`sps/pps` 为 null），看 `带上 SPS/PPS` 那行有没有。

## 24. 1.17：裸 IDR 不只毁重放；切 M3 立刻回落是计时器跨了会话；自动播放被我们自己的焦点打断

三份日志各自钉死一件事，没有一条是靠猜的。

### 24.1 「裸 IDR」不只毁重放 —— 它毁的是每一条通路

1.16 把参数集补在了「缓存/重放」这条路（`rememberKey` / `keyWithParams` / `kick`）。
日志说明**另外两条路还是裸的**，而且它们才是日常起播的路径：

```
02:03:55.007 I/AVC: 等到关键帧了（189532B，其间丢掉 57 帧），开始重新喂解码器
02:03:55.010 I/DEC: 首个关键帧已进解码器（189532B，5（1 个 NAL／1 张图））   ← 裸 IDR，过了闸门
02:03:55.012 W/DEC: 解码卡住：2488ms 没有一帧出画（已喂 1 帧，已出 0）      ← 一帧都不吐
02:03:55.050 I/DEC: 解码器已启动第 5 次
02:03:55.055 I/DEC: 首个关键帧已进解码器（189562B，7,8,5（3 个 NAL／1 张图））
02:03:55.068 I/DEC: ★ 第一帧已经画到屏幕上                                 ← 补上参数集立刻出画
```

media3 那边是同一个死法，只是日志更简短：

```
02:03:59.035 I/M3: ★ 第一帧进队列（188880B，IDR=true，PTS=0）
            → 之后 6 秒推入 81 帧、出画 0
02:04:04.936 W/DBG: media3 失败，自动退回本地解码：…（推入 81，出画 0）
```

所以补参数集这件事**必须做在两条通路唯一共同的上游**：`AvcStream.emitOne()`。
现在只要一张图是「以 IDR 开头」，出闸时一律带上 SPS+PPS（幂等，本来就有就不重复塞）。
于是本地解码器、media3、重放缓存、`keyWithParams()` 拿到的都是同一种自洽的 AU。

> 代价：每个 IDR 多 22B，1~2 秒一次，完全可以忽略。
> 顺带一个好处：`首个关键帧已进解码器（…，???）` 这一行从此永远该是 `7,8,5` —— 它变成了自检。

### 24.2 「本地切 M3 立刻被弹回本地」：计时器跨了会话

```
02:04:29.759 I/DBG: 解码引擎 → media3/ExoPlayer
02:04:29.948 I/M3: ★ 第一帧进队列（185653B，IDR=true，PTS=0）
02:04:29.964 W/DBG: media3 失败，自动退回本地解码：media3 3 秒没有新帧上屏（推入 2，出画 0）
```

切过来才 **205ms**，却被判「3 秒没出画」。原因是那个 `m3StuckSince` 属于**上一次**
m3 会话（停在 02:04:12 附近），中点一算就超时；中间的 `rendered/pushed` 计数也是旧的。

修法两处：

* `M3Decoder.startedAt()` 标识会话，统计循环发现会话变了就把三个计数与计时器全部归零；
* 只有「真的推过帧（`mp > 0`）且关键帧闸门已经打开」才判 stuck —— 还在等 IDR 的时候
  根本没字节到 m3 手上，判它卡住毫无意义（那种情况归 `watchFirstFrame` 的阶梯管）。

### 24.3 「连上自动播放，播了一下就停」：是我们把车机自己的音乐按停了

日志里最刺眼的是两个**一动不动**的数字：

```
02:03:47.171 I/AUD: …　写 616KB　声卡 157696 帧　播放
02:04:32.668 I/AUD: …　写 616KB　声卡 157696 帧　播放      ← 45 秒，一个字节没变
02:03:47.171 I/AUD: 最近 5 秒：峰 0 rms 0 静音 100% → 无采样
```

616KB ≈ 3.5 秒音频。也就是说：**连上后音乐播了约 3.5 秒，对端就再没发过一个字节**。
这不是播放器的问题，是 MEDIA 通道断了。

1.16 的焦策略正是元凶 —— `maybeFocus()`：「收到有声的 PCM 就申请焦点」，
而且等满 8 秒还没声时**无条件**申请。车联场景下声音的主体是车机那边的播放器：

```
车机自动播放 → 我们收到有声 PCM（3.5 秒）→ 我们申请 AUDIOFOCUS_GAIN
             → 车机播放器收到 AUDIOFOCUS_LOSS → 暂停 → MEDIA 通道静默
```

1.14 是「开轨就抢」（那时音乐还没开始，抢了也没人被打断，所以声音是好的）；
1.16 改成「中途抢」，正好卡在音乐刚响的那一刻 —— 这就是「播了一下就停」。

1.17 的策略：**默认一个音频焦点都不申请**。

* 我们只是把车机送来的混音转放出去，抢焦点除了打断别人没有收益；
* HUD 增加「要焦点」按钮，只在「数据是好的、声卡也在走、就是听不见」时手动点一次
  —— 专治那种「没焦点就把媒体压静音」的 ROM；
* 新增告警把方向分开：`MEDIA 通道已经 N 秒没有新 PCM（写入量停在 …）：是对端停了，
  不是我们播不出声`。以后再遇到「没声音」，第一眼就知道该查哪边。

### 24.4 这一轮改了什么

| 项 | 1.16 | 1.17 |
| --- | --- | --- |
| 关键帧参数集 | 只补「缓存/重放」那条路 | 补在 `AvcStream.emitOne`：每条通路都拿到 `7,8,5` |
| 闸门放行的第一帧 | 裸 IDR（一帧不出） | 自带 SPS/PPS |
| media3 队列首帧 | 裸 IDR（推入 81 出画 0） | 自带 SPS/PPS |
| m3 3 秒兜底计时 | 跨会话复用（切过来 205ms 就判死） | 按 `startedAt()` 分会话归零 |
| m3 判 stuck 的条件 | 无条件 | `pushed > 0` 且闸门已开 |
| 音频焦点 | 收到有声 PCM 就抢（8 秒后无条件） | 默认不抢；HUD「要焦点」手动 |
| 「没声音」定位 | 靠体检数字自己看 | 新增「对端不再发 PCM」的明确告警 |
| 自测 | 180 项 | 187 项（新增 [16] 7 项：每张 IDR 自带参数集 / 幂等 / P 帧不多一个字节） |

### 24.5 实机验收：三行就够

```
I/AVC: 等到关键帧了（…B，其间丢掉 N 帧），开始重新喂解码器
I/DEC: 首个关键帧已进解码器（…B，7,8,5（3 个 NAL／1 张图））      ← 必须是 7,8,5
I/DEC: ★ 第一帧已经画到屏幕上

I/M3: ★ 第一帧进队列（…B，IDR=true，PTS=0）                      ← 之后应出现出画延迟
I/M3: 出画延迟 …ms（帧到达→上屏）                                  ← 不再出现「推入 N 出画 0」
（不应该再看到）W/DBG: media3 失败，自动退回本地解码

I/AUD: 音频体检：…　写 …KB　声卡 … 帧
（不该再看到）W/AUD: MEDIA 通道已经 N 秒没有新 PCM
（不该再看到）I/AUD: 音频焦点变化：丢失 / 手动申请音频焦点
```

如果画面还是偶发黑，看 `首个关键帧已进解码器（…，???）`：
`7,8,5` 仍不出画 → 这段码流本身硬解不吃（下一步该离线验流）；
不是 `7,8,5` → 说明 `sps/pps` 那一刻还没解析出来，把这行日志发我即可。

---

## 25. 1.28：targetSdk 36、真 M3 控件，以及「切回来画面卡住」

这一版没有新的解码问题，八项全是「界面该像个正经应用」+ 一个真 bug。
先把那个 bug 说了。

### 25.1 「从其他 APP 切回去，画面卡住」—— 对端在送，我们没画

用户给的日志只有三行有效：

```
I/DEC: ★ first frame drawn                          ← 首帧正常
D/CCodec: Video size unknown, touch input ignored until SPS/PPS arrives
I/TTS: TTS channel has 0 bytes
```

`Video size unknown` 不是黑屏的原因本身，但它暴露了一件事：我们认定「视频尺寸已知」
的唯一途径是**码流里带 SPS**。而 SPS 只在一段码流的开头出现一次 —— Car+ 那边一直
在推持续码流，`onResume` 不重连，就再也不会有 SPS 过来。于是：

* `videoKnown` 一直是 `false` → 触摸换算没有基准 → 手指划过没反应；
* 更糟的是 `rebuildSurface` 之后没有任何判断依据，只能等 `watchFirstFrame` 的阶梯超时。

第一处修法：**尺寸从解码器回传，而不是从码流猜**。`M3Decoder.Listener` 新增
`onVideoSize(int,int)`，在 `onVideoSizeChanged(VideoSize)` 里回调，`DbgActivity`
拿到就 `videoKnown = true` 并顺手 `prefs.setLastCast(w,h)`（正好也是需求 6）。

但「尺寸已知」只解决触摸。真正的「卡住」需要判据。原来只有 `watchFirstFrame`
（首帧永远不来时才动），回前台卡住是**首帧早就来过**的情形，它管不到。新加一个巡检：

```java
// onResume 之后 1.5 秒看一次
long r0 = renderedTotal();
int  c0 = chunkSeen;
boolean sessionChanged = m3.startedAt() != session0;   // Surface 重建/换播放器 → 基线作废
// 对端仍送帧（chunkSeen 增长 ≥ 3）但出画数不涨 → 这条链路已经哑了
if (!sessionChanged && chunkSeen - c0 >= 3 && renderedTotal() == r0) restartVideo("resume");
```

`session0` 那行是必须的。第一版没它，结果每次切回来都误判 —— 因为巡检期间正好
发生了 Surface 重建，`renderedTotal()` 是从新的解码器起算的，跟旧基线比永远是
「没出画」。这种「基线跨会话复用」的坑 1.17 已经踩过一次（m3 的 3 秒兜底计时），
同样的错不该犯第二遍。

`restartVideo(why)` 把该做的四件事按顺序排好，别漏：

```
stopDecoders() → requestResync() + clearIdr() + awaitKeyframe()
→ 没有有效 Surface ? rebuildSurface : (showCurtain() + startDecoder(h,false) + watchFirstFrame)
```

日志里出现 `W/CAST: Picture frozen after returning to the foreground` 就是走了这条路。

### 25.2 targetSdk 36 带来的两笔账

**账一：edge-to-edge 变成强制的。** `setStatusBarColor` / `setNavigationBarColor`
从 API 35 起对 targetSdk 35+ 就是 no-op，36 上更彻底。窗口默认铺满全屏，状态栏底下
就是你的内容。所以：

* `getWindow().setDecorFitsSystemWindows(false)` 显式声明「我自己管」；
* 首页和设置页构造时调 `Ui.padForSystemBars(this)`，把 `systemBars | displayCutout`
  的 inset **加到**现有 padding 上（不是覆盖 —— 这些页面本来就有 padding）；
* 投屏页不处理：`SurfaceView` 的像素不在窗口合成里，铺满就对了。

顺手把 `FLAG_FULLSCREEN` 删了。在强制 edge-to-edge 下它是多余的，而且会跟
`WindowInsets` 打架，导致 inset 永远是 0。

**账二：返回键不再走 `onBackPressed`。** targetSdk 33+ 且清单里
`android:enableOnBackInvokedCallback="true"` 时，系统只认 `OnBackInvokedDispatcher`，
`onBackPressed()` 一次都不会被调用 —— 这个不写清单就是默认 `true`，很多人以为
「没改过所以还是老路径」，实际从 33 起就已经是新的了。

```java
if (Build.VERSION.SDK_INT >= 34) {          // 有 onBackProgressed，能跟手
    getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
        PRIORITY_DEFAULT, (OnBackAnimationCallback) new OnBackAnimationCallback() {
            public void onBackStarted(BackEvent e)            { beginBackSwipe(e); }
            public void onBackProgressed(BackEvent e)         { progressBackSwipe(e); }
            public void onBackCancelled()                     { endBackSwipe(false); }
            public void onBackInvoked()                       { endBackSwipe(true); }
        });
} else {                                    // 33：只有 invoked，做个淡出
    dispatcher.registerOnBackInvokedCallback(PRIORITY_DEFAULT, this::handleBack);
}
```

跟手参数（`p` 是 0→1 的进度，`BackEvent.getProgress()`）：

| 量 | 公式 | 依据 |
| --- | --- | --- |
| 缩放 | `1 - 0.06p` | 系统给「页面退到后面」的量级就是几百分点，多了像弹窗 |
| 位移 | `dir * 28dp * p` | 跟手方向由 `getSwipeEdge()` 决定（0=左缘，1=右缘） |
| 变暗 | `alpha = 1 - 0.25p` | 深色界面下压暗比缩放更明显，两个一起用刚好 |

取消时 180ms 回弹，曲线 `cubic-bezier(0.2, 0, 0, 1)`（M3 的标准缓动）。
**首页不做跟手** —— 首页返回等于退出应用，系统自己有关闭动画，我们再叠一层就是双重动效。

### 25.3 返回弹层：去掉小字，退出就是退出

原来每项底下都有一行说明，用户明确不要。改成和「比例提示」同款的 `Ui.actions(...)`：

```java
Ui.actions(this, "投屏中", null,
        new String[]{"重连", "退出", "继续投屏"},
        new Runnable[]{this::reconnect, this::quit, () -> { }}, 2);
```

`body` 传 `null` 就不画正文。`primaryIndex=2` 让「继续投屏」拿到主色 —— 破坏性操作
（退出）不该是默认焦点。

`quit()` 原来是 `finish()`，1.28 起 `finishAndRemoveTask()`：`finish()` 只销毁 Activity，
任务栈里还会留一张卡，用户从最近任务切回来看到的是个空壳。加 500ms 兜底是因为
`lk.disconnect()` 要等对端收尾，个别 ROM 上能拖一秒以上 —— 用户已经按了返回，
界面不该吊在那儿等：

```java
ui.postDelayed(() -> { if (!isFinishing()) finishAndRemoveTask(); }, 500);
```

剩下的交给 `onDestroy` 里的 `link.stop()`（进程退出时 socket 一定会关，只是少一次
「礼貌的半关」）。

### 25.4 「互联通道音频」提示：一个计数器就够了

原理很直接：如果声音是**手机本地播放**的，那我们这条 MEDIA 通道上就不该有 PCM。
反过来，只要 `bytesIn` 在涨，就说明音频被 Car+ 塞进了互联通道 —— 传过来再由我们
二次解码，音质必然不如手机直接出声。

`bytesIn()` 只统计 MEDIA 通道的 `0x30006` PCM 负载（不含头、不含其他通道），
阈值取 **64KB ≈ 2 秒**：太短会被握手/试音误触发，太长用户已经听出不对了才提示。

```
每 500ms（stats Runnable 里）：bytesIn() >= 64KB && !hideAudioHint && resumed && page==CAST
  → pendingAudioWarn（等当前对话框关掉再弹，避免叠窗）
  → 弹一次，saidAudioWarn=true
```

「不再提醒」落 `Prefs.hideAudioHint`，设置页也有对应开关（`audioRow`），
用户可以自己关掉再打开 —— 只给一次性弹窗、不给撤销入口是不礼貌的。

文案直说结论，不解释协议：**「声音正在经互联通道传输，由本机二次解码。到 Car+ 里
关掉『互联通道音频』，改用手机直接出声，音质会更好。」**

### 25.5 手写 M3 控件：本包没有 `res/`

这个工程从头到尾没有 `res/` 目录（`aapt2` 只吃 manifest 和 `--min-api`），
所以 `MaterialSwitch` / `MaterialAutoCompleteTextView` 一个都用不上。1.27 的开关是
拿 `android.widget.Switch` 凑的，长得像 Holo。1.28 全部手绘：

**`M3Switch`（新文件）** —— `View` 子类，几何按 M3 规范：

| 状态 | 轨道 | 拇指 |
| --- | --- | --- |
| 关 | 52×32dp，`surface-container-highest` 填充 + 2dp `outline` 描边 | 16dp，`outline` 色，左边距 8dp |
| 开 | 52×32dp，`primary` 填充，无描边 | 24dp，`on-primary` 色，右边距 4dp |

动画 180ms `cubic-bezier(0.2,0,0,1)`，颜色用 `ArgbEvaluator` 插值。
一个细节：`getWidth() == 0` 时（还没 layout）`setChecked` 直接到位、不播动画，
否则列表刚建好会看到一排开关从关弹到开。无障碍上 `className` 报成
`android.widget.Switch` 并设 `checkable`/`checked`，读屏软件才不会念成「按钮」。

**下拉框** —— `Ui.dropdown(anchor, items, select, pick)` 返回一个 `PopupWindow`：
宽度跟锚点行**等宽**、`surface-container` 底 + 16dp 圆角 + elevation、行高 48dp、
选中项右侧打勾、下方放不下自动上翻（`showAsDropDown` 自己会算，但得传对 anchor 的
y 偏移）。设置页的「方向 / 适配 / 解码」三项和首页的两项都换成它，底部弹层
（`Ui.sheet`）整个删掉了。

选项名顺手把取舍写进去，别让用户猜：**「本地解码（低延迟，偶尔不顺）」** /
**「media3（更稳，延迟略高）」**。

### 25.6 首页那行分辨率

两个问题一起改：

* **写的是「车机屏」，实际是手机屏** —— 我们解码的是 Car+ 从手机抓的画面，尺寸就是
  手机屏幕尺寸，跟车机没关系。改叫「手机屏幕」。
* **「上次」要能看出来** —— 断开状态下显示上一次连接的分辨率，但要让人知道那是历史值。
  值文字用 `Ui.DIM`（暗一档）而不是正文色，后缀标 `· 上次`：

  `castResText()` 在实时值拿不到时回退 `prefs.lastCastW/H` →
  `"1920×1080 · 16:9 · 上次"`。`setLastCast` 在两处 `videoKnown = true` 之后调用，
  一处是 SPS 解析出来，一处是 25.1 新加的 `onVideoSize` 回调。

### 25.7 日志里的中文（第二遍）

1.27 已经把日志**正文**英文化了，但漏了三类：

| 漏的地方 | 例子 | 现在 |
| --- | --- | --- |
| 实参 | `enterCast("首帧")`、`disconnect("退出")`、`setFit(v, "设置页")` | `"first frame"` / `"quit"` / `"settings"`（18 处） |
| 崩溃报告字段 | `时间:` `线程:` `设备:` `构建:` | `time` / `thread` / `device` / `build` |
| 诊断文本 | `定长 1024B，前两字节在变 → 像裸 PCM 包` | `fixed length 1024B, first 2 bytes vary -> looks like raw PCM packets` |

诊断文本散在 `NavAudio` / `TtsStat` / `WatchGate` / `PcmProbe` / `CarlifeAudio` /
`CarlifePlusLink` 里，加上自测里 16 处断言文本 —— 断言是比对字符串的，文本一改
自测就红，所以必须同步。这一轮扫完 `AppLog` 全链路，中文 0 条，自测 **266 项全绿**。

> 保留中文的只有**用户可见文案**（界面、对话框、提示）。日志是给排障用的，
> 混两种语言在 `adb logcat` 里查起来很费劲。

### 25.8 这一轮改了什么

| 项 | 1.27 | 1.28 |
| --- | --- | --- |
| minSdk / targetSdk | 29 / 35 | **33 / 36** |
| 返回键 | `onBackPressed()` | `OnBackInvokedDispatcher`，14+ 跟手 |
| 返回弹层 | 底部弹层，每项带小字 | M3 对话框，无正文，破坏性操作不占主位 |
| 退出应用 | `finish()` | `finishAndRemoveTask()` + 500ms 兜底 |
| 视频尺寸 | 只从码流 SPS 读 | 加 `onVideoSize` 回调（解码器报真实尺寸） |
| 回前台卡住 | 无判据 | 巡检：对端在送 + 不出画 → `restartVideo` |
| 音频提示 | 无 | `bytesIn ≥ 64KB` 触发，可「不再提醒」 |
| 设置项控件 | 底部弹层 | M3 exposed dropdown |
| 开关 | `android.widget.Switch` | 手绘 `M3Switch`（52×32，M3 几何） |
| 强调色 | 固定 `#ADC6FF` | API 31+ 动态取色（`system_accent1_*`） |
| 首页标签 | 「车机屏」 | 「手机屏幕」 |
| 上次分辨率 | 不显示 | 暗色显示 `… · 上次` |
| 日志中文 | 有残留 | 0 条（含崩溃报告、自测断言） |
| 自测 | 187 项 | **266 项** |

动态取色只替换 `primary` 一族（20/30/80/90 四档），中性色仍用手调的 —— 系统的
neutral 档位跨度太大，凑不出 M3 那种 `surface / surface-container-low / -high /
-highest` 的细腻阶梯，硬套会一片糊。

### 25.9 实机验收

八项都要真机过一遍，尤其第 3、4、6 项：

```
① 投屏中按返回 → 对话框只有三个选项、没有小字；点「退出」→ 最近任务里没有残留卡片
② 手机放音乐 → 约 2 秒后弹「互联通道音频」提示；勾「不再提醒」后重启不再弹；
   设置页的开关能重新打开
③ Android 16 上：首页标题不被状态栏压住、底部不被导航条压住；投屏页仍然铺满（有黑边是比例问题，不是 inset）
④ Android 14+ 从屏幕边缘滑入 → 页面跟着手指缩、取消能回弹；Android 13 只淡出
⑤ 设置页滚到最底、点最后一项 → 下拉框自动上翻，不超出屏幕
⑥ 从别的 App 切回来（多切几次）→ 画面继续动、能点能滑
   日志：W/CAST: Picture frozen after returning to the foreground   （偶发，正常）
        不该出现：连续多次 restartVideo 或黑屏不动
⑦ 断开状态下首页第二行显示「1920×1080 · 16:9 · 上次」（暗色），连上后变成正常亮度
⑧ 全程 logcat 过滤本包 → 无中文（界面文案除外）
```

---

## 26. 1.29：改名「车联小屏」、包名去掉 io.github，以及提示语该给谁看

四项需求，一项是纯改名、一项是协议里的一行字符串、一项是把「谁会看到提示」重新划一遍，
第四项是上一轮没扫干净的日志中文。

### 26.1 改名与换包名（这不是升级，是并装）

| 项 | 1.28 | 1.29 |
| --- | --- | --- |
| 应用名 | 车联监看器 | **车联小屏** |
| 包名 | `io.github.taksss.carlinkmonitor` | **`com.taksss.carlinkmonitor`** |
| 源码目录 | `app/src/main/java/io/github/taksss/carlinkmonitor/` | `app/src/main/java/com/taksss/carlinkmonitor/` |
| APK | `CarLinkMonitor-<ver>.apk` | `CarLinkMini-<ver>.apk` |

包名一改，对系统来说这就是**另一个应用**：`adb install` 不会覆盖 1.28，
桌面上会并排出现两个图标，SharedPreferences 与崩溃日志目录也是全新的。
所以装之前先把旧的卸掉：

```bash
adb uninstall io.github.taksss.carlinkmonitor   # 1.26–1.28
adb uninstall dev.ocar.cldbg                    # 1.25 及更早
```

改动本身是机械的，但**漏一处就编译不过**，所以把清单列在这儿，下次再改包名照单抓：

1. `app/src/main/java/...` 与 `test/java/...` 两处目录（`find . -name '*.java'` 编译时
   不看目录，但 `package` 声明必须和输出结构对上，混着放以后排查很烦）；
2. 39 个 `.java` 的 `package com.taksss.carlinkmonitor;`；
3. `AndroidManifest.xml` 的 `package=` 与两处 `android:name="…DbgApp" / "…DbgActivity"`
   （写的是全限定名，不是 `.DbgApp`）；
4. `build.sh` 里写 `Ver.java` 的那条路径、`build-test.sh` 的 `SRC_DIR` 与两个 test 源文件、
   以及主类名 `com.taksss.carlinkmonitor.SelfTest`；
5. `M3Deps` 里反射 `LiveLoadControl` 的字符串 —— 这一处**最容易漏**，因为它不在
   任何编译错误里出现，只会在真机上「media3 LoadControl 覆盖不全」时才炸。

> 注意：`sed 's/io\.github\.…/…/'` 只能替换点号写法，`io/github/taksss/…` 这种斜杠路径
> 它一个都碰不到。第一次改完编译报「找不到 Ver.java」，就是这条造成的。

### 26.2 CarLife 侧的设备名

Car+ 的已连接设备列表里显示的不是桌面图标名，而是握手时我们上报的两个字段：

| 报文 | 字段 | 1.28 | 1.29 |
| --- | --- | --- | --- |
| `0x18003` receiverInfo | field 1（设备名） | `OcarPlay` | **`车联小屏`** |
| `0x18003` | field 14 | `ocarplay-local-receiver` | `carlink-mini-receiver` |
| `0x18027` channelInfo | field 1（通道名） | `ocarplay-receiver` | `carlink-mini-receiver` |

能放心换成中文，是因为对端对这两个字符串**只校验「非空且 ≤ 1024 字节」**，不校验归属
（0.8.4 自己也声明它是「实验性接收端身份」，见 `Pb.receiverInfo` 的注释）。
UTF-8 下「车联小屏」是 12 字节，离上限很远。

`field 14` / 通道名保持纯 ASCII：它们可能被对端拼进 URI 或当作标识符比大小，
中文在那种场合容易出意外，而它们又不会显示给用户看。**改的只是给人看的那两个。**

日志里现在能直接看到上报了什么：

```
I/CMD: TX 0x18003 receiver info (name=车联小屏) body=41B plaintext
I/CMD: TX 0x18027 uuid / channel body=72B plaintext
```

### 26.3 「没开调试模式就别再提示了」

原来的问题是**半个 HUD**：HUD 面板和按钮栏都跟着调试开关走，唯独底部那条提示胶囊
不管开关，永远在闪。用户看到的就是「我明明把调试关了，怎么还有东西在冒出来」。

修法不是简单加个 `if (debug)`，而是先把提示分成两类 —— 这个区分很重要，
一刀切会让「解码失败」变成一块沉默的黑屏：

| 方法 | 受调试开关约束 | 时长 | 用途 | 例子 |
| --- | --- | --- | --- | --- |
| `hint()` | **是** | 3.5s | 过程说明、自愈动作 | 「正在等第一个关键帧…」「已换一块新 Surface 重来」 |
| `alert()` | **否** | 6s | 用户必须知道的失败 | 「解码失败：…」「本机没有 Car+」 |
| `notifyUser()` | 否（转 `alert`） | 6s | 用户自己按出来的回话 | 「解码方式已切到 media3」 |

`notifyUser` 原来在投屏页走 `hint`，现在改走 `alert` —— 否则「在 Car+ 里点一次连接」
这种**用户主动操作后的指引**会被调试开关一起吞掉，那才是真 bug。

`alert` 停留 6 秒（`hint` 是 3.5 秒）：失败信息说得太短等于没说。不在投屏页时
自动退回 toast，不会因为不在投屏页就把话丢掉。

还有一处容易漏：胶囊的 `TextView` 建出来时默认是 `VISIBLE`，构造时就
`setText("正在连接本机 CarLife…")` —— 光给 `hint()` 加判断没用，那一行照样出现。
所以创建时就要

```java
hint.setVisibility(prefs != null && prefs.debug() ? View.VISIBLE : View.GONE);
```

并且关掉调试的瞬间要把已经挂在屏幕上的那条收走（连同 `hideHint` 的延时一起取消），
否则它会赖到计时器到点才消失，看起来像「关不掉」。

### 26.4 日志中文，第三遍：这次扫到了 `reply()` 里面

上一轮说「AppLog 全链路 0 条中文」是**结论下早了**。真正漏的是那些
**参数里带中文、日志在函数内部拼**的地方 —— 按 `AppLog.` 搜一个都搜不到：

```java
private void reply(int msgId, byte[] body, String what) {
    …
    AppLog.i("CMD", (ok ? "TX" : "TX failed") + " 0x" + … + " " + what + " body=…");
}
```

于是 `reply(MSG_RECEIVER_INFO, …, "车机元信息")` 这行在 logcat 里就是中文。
同类还有 `flushVideoInit(why)`、`watch()` 的返回原因、`labelOf()` 的报文别名、
`describeProof` / `describeMdChannels` 的括号说明、`CodecPicker` 的候选表、
`CarlifeAudio` 的 `focusText` / `volumeText`（它们会被拼进 AUD 那几行）、
`AvcStream.nalTypes` 的「N 个 NAL／M 张图」、`H264Sps` 的异常消息、`AppLog` 的截断标记。

这一轮全部换成英文，并且给「什么该是中文」画了一条明确的线：

| 去处 | 语言 | 理由 |
| --- | --- | --- |
| `AppLog` / 崩溃报告 / 自测断言 | **英文** | 排障时和 `adb logcat` 混排，两种语言没法扫 |
| 首页状态卡（`notifyState`） | 中文 | 是界面，用户天天看 |
| 设置页、对话框、`alert` 提示 | 中文 | 同上 |
| 调试 HUD 的**标签** | 中文 | 是屏幕，不是日志（值可以是英文，如 `route bluetooth a2dp`） |
| 调试 `hint` 胶囊 | 中文 | 调试开关打开才出现，是给人读的过程说明 |

顺带修了 `AvcStream.nalTypes` 的英文单复数：`"1 NALs / 1 pictures"` 很扎眼，
而这行是判断关键帧健康度的第一眼依据。现在是 `1 NAL / 1 picture`、
`3 NALs / 1 picture`、`4 NALs / 3 pictures` —— 自测里 5 处断言同步更新。

### 26.5 这一轮改了什么

| 项 | 1.28 | 1.29 |
| --- | --- | --- |
| 应用名 | 车联监看器 | 车联小屏 |
| 包名 | `io.github.taksss.carlinkmonitor` | `com.taksss.carlinkmonitor` |
| CarLife 侧设备名 | `OcarPlay` | 车联小屏 |
| 投屏页提示胶囊 | 一直显示 | 仅调试模式；失败另走 `alert`（不受开关影响） |
| 关调试后残留提示 | 会赖到计时器到点 | 立即收走 |
| 日志中文 | `reply()` 参数等约 60 处 | 0 处（含 HUD 数值字段） |
| `nalTypes` 单复数 | `1 NALs / 1 pictures` | `1 NAL / 1 picture` |
| 版本 | 1.28-0352 / code 31 | 1.29-0902 / code 32 |
| 自测 | 266 项 | 266 项（断言随文本同步） |

### 26.6 实机验收

```
① 桌面图标写着「车联小屏 1.29-0902」；设置页最底「版本」显示 1.29
② 装之前先卸旧包 —— 装完桌面上只剩一个图标（不是两个）
③ 连上后到 Car+ 的已连接设备里看 → 名字是「车联小屏」
④ 关掉调试模式 → 投屏页除了画面什么都没有；进出几次也不再冒提示
   拔掉 Car+ 再点开始连接 → 仍然会提示「本机没有 Car+」（这是 alert，不受开关影响）
⑤ 打开调试模式 → 提示胶囊照常出现，HUD 与按钮栏也在
⑥ logcat 过滤本包全程无中文（界面文案除外）；TX 0x18003 那行带 name=车联小屏
```

---

## 27. 1.30：全量 Kotlin、亮暗双主题、首页返回桌面的跟手动画

这一轮是**语言换代 + 观感补齐**：源码从 37 个 `.java` 全部改写成 `.kt`，
界面从「只有深色」变成「亮/暗两套 M3 色板」，并补上三处原来没有的交互与提示。

### 27.1 零 Gradle 的 Kotlin 构建链

不想为了一个 3 MB 的小 App 装 Android Studio + Gradle，所以编译器随工程走：

```
tools/kotlinc/lib/            ← kotlin-compiler-embeddable-2.1.20.jar + 9 个依赖
  kotlin-compiler-embeddable-2.1.20.jar
  kotlin-stdlib-2.1.20.jar
  kotlin-script-runtime / kotlin-reflect / kotlin-daemon-embeddable
  trove4j-1.0.20181211 / annotations-13.0
  kotlinx-coroutines-core-jvm-1.9.0.jar
libs/jar/kotlin-stdlib-2.1.20.jar   ← 打进 APK 的那份，必须与编译器同版本
```

`build.sh` 六步没变，只是第 2 步从 `javac` 换成 `kotlinc`：

```
[1/6] 清理        build/classes、build/dex
[2/6] kotlinc     K2JVMCompiler -jvm-target 11 → build/classes
[3/6] javac       过渡期残留的 .java；全迁完后自动跳过（现在恒为「全部源码已是 Kotlin」）
[4/6] dex         d8 --min-api 33
[5/6] 打包        aapt2 link（无 res/，纯 manifest）
[6/6] 对齐/签名    zipalign + apksigner
```

有三个坑值得记：

1. **`-no-stdlib` 必须同时把 stdlib 放进 `-classpath`** —— 否则报
   `cannot access built-in declaration 'kotlin.String'`，看着像路径问题，其实是
   「关掉了自带的 stdlib 又没给它另一份」。
2. **`-classpath` 不认 `*` 通配** —— 那是 `javac`/`java` 的特性。用 `*` 会得到
   `InvalidPathException: Illegal char <*>`。脚本里得把 jar 一个个拼出来。
3. **协程解析器缺了会报 `ClassNotFoundException: CoroutineScope`** —— 编译器内部
   用了协程，`kotlinx-coroutines-core-jvm` 必须补齐，否则任何编译都起不来。

迁移期用的是**双向混编**：把还没迁的 `.java` 一起喂给 `kotlinc`，它只用来
**解析符号**、不产出 class（真正的 class 由第 3 步 `javac` 出）。这样 Kotlin
可以立刻引用 Java 类，不必等全部改完才能编译 —— 37 个文件就是这样一批批
迁完的，中间每一步都能跑。

### 27.2 迁移里踩到的 Kotlin 坑

| 现象 | 原因 | 解法 |
| --- | --- | --- |
| `'Companion object' is prohibited here` | `inner class` 里不能声明伴生对象 | 常量提到外层的 `Companion` |
| `'setTheme' hides member of supertype 'Activity'` | 与 `Activity.setTheme(int)` 重名 | 改名 `applyThemeMode()` |
| `jvmField cannot be applied to a property with a custom accessor` | 属性带 `private set` | 去掉 `@JvmField`，只留 getter |
| `argument type mismatch: 'Prefs?' but 'Prefs' expected` | 字段声明成可空，调用点没收敛 | 每个方法开头 `val p = prefs ?: return` |
| Java 侧 `catch (IOException)` 报「try 里没有抛出」 | Kotlin 没有受检异常 | 加 `@Throws(IOException::class)` |
| `unresolved reference 'unaryPlus'` | `(t - a).toString() + "…" + fed` 里的 `Long` 被当成一元 `+` | 改字符串模板 `"${t - a}ms …"` |
| `'public' function exposes its 'public/*package*/' parameter type` | 参数类型比函数更内敛 | 把参数类型也改成 `internal` |

**可空性是渐进收窄的**：`ByteArray?` 只在 Java 调用点需要（Java 那边传得进 null），
Kotlin 内部该非空就非空 —— `findNal` / `isIdr` 保留 `ByteArray?` 但内部早返回，
其余全部收紧。这样编译器帮着挡掉一整类空指针，而不是把 `?` 一路传染下去。

静态成员过渡期必须带 `@JvmStatic` / `@JvmField`：`AvcStream.prependParams/isIdr/nals`、
`H264Decoder.splitNals`、`CarlifePlusLink.hex/describeMdChannels/parseVideoFormat/isAnnexB`、
`CarlifeAudio.parseConfig/human` —— 否则剩下的 Java 调用点找不到它们。
全迁完之后这些注解无害，就都留着了（`AppLog`、`Prefs` 的常量同理）。

### 27.3 亮/暗双主题

原来颜色是一堆 `static final int`，写死深色。现在全部改成 `@JvmField var`，
由 `Ui.applyTheme(c, mode)` **整组重写** —— 因为「换主题」不是改一个色值，
而是换一整套 tonal palette：

| 角色 | 暗色（M3 dark） | 亮色（M3 light） |
| --- | --- | --- |
| SURFACE | `#111318` | `#FDFBFF` |
| CONTAINER | `#1D2024` | `#F1ECF4` |
| CONTAINER_HIGH | `#282A2F` | `#EBE6EE` |
| PRIMARY | `#ADC6FF`（tone 80） | `#415F91`（tone 40） |
| ON_PRIMARY | `#002E69` | `#FFFFFF` |
| ON_SURFACE | `#E2E2E9` | `#1A1B20` |
| OUTLINE | `#8E9099` | `#74777F` |
| 状态叠层 STATE_12 | `0x1FFFFFFF`（白） | `0x1F000000`（黑） |

三条硬规则：

1. **状态叠层方向必须跟着主题翻**。dark 里 hover/pressed 是「往白提亮」，
   light 里是「往黑压暗」。这一条错了，亮色下按钮按下去会发白、看着像禁用。
2. **换主题只能重建界面**。颜色是在构造 View 时读走的（`Ui.card()` 里直接
   `bg(CONTAINER_HIGH, …)`），改字段不会重绘已存在的 View。所以 `applyThemeMode()`
   走「写 prefs → 改色板 → `rebuildUi()` → `showPage()`」。会话、解码器、Surface
   都不在这个范围里，重建只是重新摆一遍视图，不重连。
3. **`rebuildUi()` 前要先摘掉旧 SurfaceView 的回调**。不摘的话它的
   `surfaceDestroyed` 会晚一步把 `surfaceReady` 打回 false，把刚建好的新 Surface
   状态搅乱 —— 表现就是「换主题之后黑屏」。

跟随系统靠 `onConfigurationChanged` 检测 `Ui.dark` 是否翻转（`uiMode & NIGHT_MASK`），
翻了才重建；手动锁成亮或暗时不跟随系统。

设置页新增「外观」分组：`主题`（跟随系统 / 亮色 / 暗色），排在「连接」之后。

### 27.4 首页返回桌面也要跟手

1.28 只给**页内返回**（投屏 → 首页、设置 → 首页）做了预测式返回跟手。
1.30 把首页往桌面退也接上了，而且幅度刻意做大 —— 退出应用是个「更大的动作」，
幅度一样反而显得没反应。

| 参数 | 页内返回 | 首页 → 桌面 |
| --- | --- | --- |
| 缩放 `SWIPE_SCALE` | 0.06 | **0.14** |
| 位移 `SWIPE_TRAVEL`（占屏宽） | 28dp | **0.38** |
| 淡出 `SWIPE_FADE` | 0.25 | **0.5** |

API 34+ 走 `android.window.OnBackAnimationCallback` 的四个回调
（`onBackStarted` / `onBackProgressed` / `onBackCancelled` / `onBackInvoked`），
进度 `p ∈ [0,1]` 实时映射到 `scaleX/scaleY/translationX/alpha`。
API 33 只注册普通 `OnBackInvokedCallback`，没有进度回调 —— 那就退化成直接执行，
不装作有动画。

### 27.5 帧率不足要提示

画面是**本机解码播放**的，帧率完全由 Car+ 那侧的编码决定。一台手机上同时跑
CarLife 编码和这里的解码，30 帧会比 60 帧明显发涩，而 Car+ 的「设置 → 投屏」
里就能改。

判据取**握手协商出来的帧率**（`0x10008` 的 field 3，即 `videoFormat()[2]`），
不靠实测 fps 猜 —— 实测要等好几秒才稳，而且受解码卡顿干扰，容易误报。

```
读到 f = fmt[2]
  f <= 0        → 不提示（对端没报，不知道）
  f >= 60       → 不提示
  hideFpsHint() → 不提示（用户勾过「以后不再提示」）
  不在投屏页/后台 → 记 pendingFpsWarn，回前台再弹
  否则          → alert：「投屏只有 30 帧 …… 到 Car+ 的『设置 → 投屏』里改成 60 帧」
```

弹窗挂 `postDelayed` 900~1800ms：要等第一帧出来再弹，否则提示会盖在黑屏上，
用户第一眼看到的是对话框而不是画面。

### 27.6 返回菜单：重连 / 首页 / 退出

投屏页按返回，原来第三个按钮是「继续投屏」（等于取消）。这轮换成「首页」：

| 按钮 | 动作 |
| --- | --- |
| 重连 | `restartSession()`，不动页面 |
| **首页** | `backToHome()`，连接保持、解码器保持 |
| 退出 | `finishAndRemoveTask()`，真退出 |

「继续投屏」和「取消」是同义词，占一个位置没有信息量；「首页」则是用户
真正会想要的那个动作 —— 画面不对但连接还在时，先回首页看一眼状态，
比直接断开重连代价小得多。

### 27.7 自动连接默认关闭

`Prefs.autoConnect()` 的默认值从 `true` 改成 `false`。

理由不是洁癖：装完第一次打开就自动去连 `127.0.0.1` 的七个端口，如果 Car+ 没开，
用户看到的是「等待 Car+」而不是「点一下试试」。而且这个包常被用来对比新旧版本，
每次启动都抢端口反而碍事。设置页里仍然可以打开。

### 27.8 M3 组件补齐

本包**没有 `res/` 目录**，所有控件都是纯代码画的。这轮补了三个：

| 组件 | 用途 |
| --- | --- |
| `Ui.outlinedButton()` | 次级动作（对话框的否定项）。1px `OUTLINE` 描边 + 透明底，与 filled 按钮形成主次 |
| `Ui.statusDot()` | 8dp 圆点，首页三态（断开灰 / 等待黄 / 已连绿） |
| `Ui.chip()` | 小号信息标签（分辨率、帧率这类只读值） |

形状 token 也统一了：`SHAPE_SMALL=8` / `MEDIUM=12` / `LARGE=16` / `XL=28`、
卡片 `CARD_RADIUS=20`、行高 `ROW_HEIGHT=56`、页边距 `PAGE_MARGIN=16`。
数字散落在各处时，同一个「卡片」在不同页面圆角不一样，原因就是这么来的。

对话框按钮顺序按 M3：**肯定动作在右**。而「告知类」的对话框（分辨率不一致、
帧率不足）默认动作是「保持当前」，所以它用 filled 放右边，改设置的那个用 text 放左边 ——
只是告知，不该催着用户去改。

### 27.9 这一轮改了什么

| 项 | 1.29 | 1.30 |
| --- | --- | --- |
| 源码语言 | 37 个 `.java` | **37 个 `.kt`，0 个 `.java`** |
| 构建链 | javac | kotlinc（自带编译器，仍零 Gradle） |
| 主题 | 只有深色（写死色值） | 亮/暗两套 M3 色板，跟随系统 + 可锁定 |
| 首页返回 | 直接 finish | 预测式返回跟手（0.14 缩放 / 0.38 位移） |
| 返回菜单按钮 | 重连 / 继续投屏 / 退出 | 重连 / **首页** / 退出 |
| 自动连接 | 默认开 | **默认关** |
| 帧率提示 | 无 | < 60 帧时提示去 Car+ 改（可永久关闭） |
| M3 组件 | filled button / row / switch / dropdown | 补 outlined button、status dot、chip + 形状 token |
| APK 体积 | 3.2 MB | 3.3 MB（+stdlib 与 Kotlin 合成类） |
| 版本 | 1.29-0902 / code 32 | 1.30-1116 / code 33 |
| 自测 | 266 项 | 266 项全绿（逻辑等价性由它保证） |

### 27.10 怎么确认迁移没改坏行为

`bash build-test.sh` —— 266 项断言，专治「改写时手一滑把协议字节改了」：

```
$ bash build-test.sh
--- kotlinc (21 kt) ---
--- javac (SelfTest) ---
--- run ---
== 结果：266 通过 / 0 失败 ==
```

它跑的是纯逻辑那 20 个类（帧封装、七通道常量、握手报文、视频 ACK 升降档、
H.264 分帧、触摸映射、AES 密钥、解码器评分、音频参数、PTS 时间轴、速度追赶、
丢帧策略、音频队列），全部脱离 Android 运行时。`SelfTest.java` 是这轮唯一
保留下来的 Java 文件 —— 它是测试夹具不是产品代码，且断言原文就是按 Java 写的，
逐条改写成 Kotlin 只会引入风险、不会增加保障。

所以验收顺序是：**先 266 项全绿，再打包**。字节级行为由自测钉住，
剩下的是观感问题，观感只能上机看。

### 27.11 实机验收

```
① 桌面图标「车联小屏 1.30-1116」；设置页最底版本显示 1.30
② 1.29 可以直接覆盖安装；从 1.28 及更早升上来要先卸旧包
③ 设置 → 外观 → 主题：切「亮色」整屏变亮（不是只有文字变色），切「暗色」变回来
   切「跟随系统」后去系统设置里开关深色模式 → 界面跟着翻，且不重连
④ 首页按返回 → 整页往右缩、淡出（幅度明显比投屏页返回大）；中途松手会弹回
⑤ 投屏页按返回 → 三个按钮是「重连 / 首页 / 退出」，没有「继续投屏」
   点「首页」→ 回到首页，连接还在（状态仍是「已连接」），再点「进入投屏」能回去
⑥ 全新安装（清数据）→ 打开后**不会**自动连接，首页按钮是「开始连接」
⑦ Car+ 里把投屏帧率调成 30 → 连上后 1~2 秒弹「投屏只有 30 帧」；勾「以后不再提示」
   重连后不再弹；调回 60 帧后也不再弹
```

---

## 28. 1.31：层叠式返回、按钮化的提示，以及四处手感问题

这一版没有新功能，全是**上机之后才暴露的问题**：返回动画的手感、提示框的操作成本、
三处布局/时序的边界情况，外加一批文案与命名。

### 28.1 返回动画：从「缩放淡出」换成层叠

1.28–1.30 的跟手返回是「整层缩小 + 往右让开 + 淡出」。看起来是页面变淡消失，
不像一张卡被抽走 —— 少了两个关键特征：**圆角**和**阴影**。

现在按 Edge / Chrome 那套层叠效果重做：

```kotlin
// 拖动开始时装上圆角轮廓，clipToOutline 会把这一层裁成圆角卡片
v.clipToOutline = true
v.outlineProvider = object : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, swipeRound)
    }
}
```

三档幅度，因为这三件事本来就不是一个量级：

| 场景 | 圆角 | 缩放 | 让开 | 抬起（阴影） |
| --- | --- | --- | --- | --- |
| 首页 → 桌面 | 20dp | 1 → 0.90 | 16% 屏宽 | 16dp |
| 设置 → 首页 | 14dp | 1 → 0.94 | 10% 屏宽 | 10dp |
| 投屏 → 菜单 | 10dp | 1 → 0.97 | 2% 屏宽 | 6dp |

三个实现细节：

1. **圆角必须每帧 `invalidateOutline()`**。`swipeRound` 是随进度变的，不主动失效的话
   系统还在用拖动开始那一刻的轮廓，圆角会「卡住不动」。
2. **阴影靠 `elevation`**。圆角轮廓 + 抬高 = 卡片的投影也是圆角的，才像浮起来；
   方形轮廓配抬高只会像窗口边缘多了层灰。
3. **`ViewPropertyAnimator` 没有 `elevation()`**（这一版 android.jar 里解析不到），
   所以弹回动画结束时一次性归零 —— 200ms 里跟着卡片回落，看不出跳变。

**「设置 → 首页」能真看到下一层**：三层的添加顺序是 `cast → home → settings`
（见 `buildUi`），所以拖动开始时把平时 GONE 的首页临时打开，它天然就在设置页**下面**，
缩小让开时露出来的是真实的首页，而不是一块窗口底色。松手取消要负责把它重新藏回去。

首页退到桌面这一路没有「下一层」可露 —— 桌面在应用窗口后面，我们看不见也画不出来，
所以那一档靠圆角 + 阴影 + 缩小来交代「这是一张卡」。

### 28.2 提示框：把勾选框换成按钮

原来三个提示（分辨率 / 帧率 / 音频）都是「勾选框 + 知道了」。问题是：

- 要**两步**（先勾、再按确定），而用户真正想做的往往是「别再来烦我」；
- 勾选框夹在正文和按钮中间，看起来像**第二个动作**，但它其实是个修饰符；
- 一个对话框里同时有「勾选框」和「按钮」，视觉上分不清哪个是主操作。

现在勾选框整个去掉，改成按钮列表 —— 点「不再提醒」既关框又记住选择，一步到位：

| 提示 | 按钮（左 → 右） |
| --- | --- |
| 分辨率不一致 | 不再提醒 / 改成拉伸（或适应） / **保持适应**（filled） |
| 帧率建议 | 不再提醒 / **知道了**（filled） |
| 音频走互联通道 | 不再提醒 / **知道了**（filled） |

`Ui.alert()` 的签名也跟着换了，从 `(checkText, checkOut, negText, onNeg, posText, onPos, negPrimary)`
七个参数变成 `(labels, runs, primaryIndex)` 三个 —— 和 `Ui.actions()` 完全一致，
两个对话框走同一套按钮渲染。

### 28.3 帧率提示以前为什么从不出现

1.30 的判据是「协商帧率 < 60 才弹」。而 `parseVideoFormat()` 里有一句：

```kotlin
return intArrayOf(out[1], out[2], max(1, out[3]))
```

`max(1, ...)` 把「对端没报帧率」变成 **1**，于是：

- 对端上报 60 → `f >= 60` → 不弹（**绝大多数情况走这条**）
- 对端没报   → `f == 1` → 理论上会弹「投屏只有 1 帧」（一句没人看得懂的话）

也就是说这个提示要么不出现，要么出现时是荒谬的。用户从来没见到过它。

现在改成**首次连上后无条件提示一次**，拿不到协商值就不提具体数字：

```
f = 协商帧率（0x10008 的 field 3）
  f ∈ [1,59]  → 标题「投屏只有 $f 帧」，正文带「现在是 $f 帧，滑动会发涩」
  其它        → 标题「投屏帧率建议」，正文说「帧率越高，滑动越顺」
```

理由：画面是**本机解码**的，一台手机上同时跑编码和解码，30 与 60 的差别比原生投屏更明显。
这条建议本身值得说一次 —— 用户不知道 Car+ 里还有这个开关，就永远不会去调。

### 28.4 竖屏「自动」方向会先横屏再竖屏

```kotlin
// 1.30
val wide = !videoKnown || videoW >= videoH        // 尺寸未知 → 先横屏等

// 1.31
val w = if (videoKnown && videoW > 0) videoW else (link?.videoFormat()?.getOrNull(0) ?: 0)
val h = if (videoKnown && videoH > 0) videoH else (link?.videoFormat()?.getOrNull(1) ?: 0)
val wide = w > 0 && h > 0 && w >= h               // 未知 → 按竖屏等
```

两个改动：

1. **未知时不再默认横屏**。手机本来就是竖着拿的，猜竖屏命中率高得多；
   否则竖屏内容会「先横过去、再竖回来」，转两次。
2. **优先用握手协商的分辨率**（`0x10008`），而不是只等首帧的 `onVideoSize`。
   协商通常在第一帧之前就完成，这样多数情况下一次都不用转。

### 28.5 首次连接画面可能没铺满

`applyLayerSize()` 里有一句早退：

```kotlin
if (cur.width == size[0] && cur.height == size[1]) return
```

「尺寸没变就别再 requestLayout」本身是对的（否则会和 `surfaceChanged` 打成回环），
但它漏了一种情况：**layout 参数已经等于目标值，而 Surface 缓冲区还停在旧尺寸**。
首次连接时很容易撞上 —— 结果是画面按小一号贴在左上角、右下留一块黑。

修法是给它一个 `force` 开关，在三个关键时刻强制重下一次：

```kotlin
onFirstFrame  →  applyLayerSize(force = true)      // 首帧：尺寸刚确定
              →  postDelayed(150ms)                 // 布局稳定后
              →  postDelayed(500ms)                 // 系统栏收起、可视区变大之后
onVideoSize   →  applyLayerSize(force = true)
```

重新下发布局参数会触发 Surface 重新 resize。

### 28.6 亮色下调试按钮看不见 / 竖屏按钮被裁掉

两个都是投屏页顶部那排调试按钮的问题。

**字色跟了主题，底色没跟。** `smallButton()` 的底色写死 `0xE61D2024`（深色），
字色却用 `Ui.TEXT` —— 亮色主题下 `Ui.TEXT` 是 `#1A1B20`，深字压深底，等于隐形。
这排按钮浮在**视频画面**上，而画面绝大多数时候是黑的，跟主题没关系，
所以底色和字色都应该写死（新增 `ON_VIDEO_TEXT = #E2E2E9`）。
同一个 bug 也影响 `hint` 胶囊，一并改了。

**十个按钮在 360dp 里放不下。** 原来 `LinearLayout` 横向排列、`gravity = END`，
放不下就直接溢出到屏幕外，右边缘被裁掉、后面几个按钮根本点不到。现在套一层横向滚动：

```kotlin
val barScroll = HorizontalScrollView(this)
barScroll.isHorizontalScrollBarEnabled = false
barScroll.overScrollMode = View.OVER_SCROLL_NEVER
barScroll.isFillViewport = true        // 放得下时撑满，gravity END 让按钮靠右
barScroll.addView(bar, WRAP_CONTENT, WRAP_CONTENT)
```

`fillViewport` 是关键：内容比屏窄时它会用 viewport 宽度重新 measure 子视图，
所以 `gravity = END` 依然生效；内容比屏宽时保持自身宽度，可以横向滑。

代价：调试模式下顶部 46dp 高的条带会吃掉触摸（横向滚动要消费手势）。
调试模式本来就是给排障用的，这个取舍可以接受。

### 28.7 文案与命名

| 项 | 1.30 | 1.31 |
| --- | --- | --- |
| 首页副标题 | 「车联小屏」+「本机 CarLife 投屏」 | 只剩「车联小屏」 |
| 屏幕方向选项 | 自动（按投屏画面比例）/ 横屏 / 竖屏 | 自动 / 横屏 / 竖屏 |
| 画面适配选项 | 适应（留黑边）/ 拉伸（铺满，可能变形） | 适应 / 拉伸 |
| 返回菜单 | 重连 / 首页 / 退出（重连高亮） | **首页 / 重连 / 退出**（退出高亮） |
| APK 文件名 | `CarLinkMini-<ver>.apk` | **`CarLinkMonitor-<ver>.apk`** |

副标题删掉的理由：应用名已经说了是什么，那行只是换个说法重复一遍。
括号说明删掉的理由：下拉菜单是用来**选**的，不是用来**读**的 —— 解释留给文档。

返回菜单的顺序按「离得最近的去处 → 最重的动作」排：回首页最轻（不断链，只是切页面），
放最左；退出最重，放最右并给 filled 高亮。

### 28.8 这一轮改了什么

| 项 | 1.30 | 1.31 |
| --- | --- | --- |
| 返回动画 | 缩放 + 淡出 | **层叠**：圆角卡片 + 阴影 + 让开 |
| 设置 → 首页 | 看不到下一层 | 把首页垫在下面，**真层叠** |
| 提示框 | 勾选框 + 知道了 | **按钮列表**（含「不再提醒」） |
| 帧率提示 | < 60 才弹（实际从不弹） | 首次连上必弹一次 |
| 竖屏「自动」方向 | 先横屏再竖屏 | 一次都不转（优先用协商分辨率） |
| 首帧画面 | 可能没铺满 | 三处强制重算 |
| 亮色下调试按钮 | 深字压深底 | 固定浅字 `#E2E2E9` |
| 竖屏调试按钮栏 | 溢出被裁 | 横向滚动 + 边缘渐隐 |
| 版本 | 1.30-1116 / code 33 | 1.31-1153 / code 34 |
| 自测 | 266 项 | 266 项全绿 |

### 28.9 实机验收

```
① 设置页按返回 → 页面缩成圆角卡片、带阴影往右让开，能看见下面真实的首页
   拖到一半松手 → 弹回原位，首页重新藏起来
② 首页按返回 → 同样的层叠感，幅度更大（缩 10%、让开 16%）
③ 亮色主题下开调试模式 → 顶部按钮和底部提示胶囊的字都看得清
④ 竖屏 + 调试模式 → 顶部按钮能往左滑，右边缘是渐隐的，十个都能点到
⑤ 设置 → 屏幕方向 / 画面适配的下拉 → 只有「自动 / 横屏 / 竖屏」「适应 / 拉伸」
⑥ 竖屏内容 + 方向选「自动」→ 进投屏只转一次（甚至一次都不转），不再先横后竖
⑦ 首次连接 → 画面铺满（该留黑边的比例仍按「适应」留）
⑧ 首次连上 1~2 秒后必弹一次帧率建议；点「不再提醒」后重连不再弹
⑨ 分辨率 / 音频提示里都没有勾选框了，「不再提醒」是独立按钮
⑩ 首页标题下面没有小字了；APK 文件名是 CarLinkMonitor-1.31-<时刻>.apk
```

---

## 29. 1.32：双层跟手、按钮竖排、提示不再"说一次就没了"

六项需求，五项是 1.31 那轮改动留下的尾巴 —— 都是上机点几下就能发现的。

### 29.1 跟手返回：下面那层也得动

1.31 已经给返回加上了圆角、阴影和位移，但**只有上面那层在动**，下面那层完全静止。
结果是眼睛读到的还是"页面缩小"，不是"一叠卡"。而且收尾靠淡出 —— 卡片是"被抽走"，
不是"化掉"。

1.32 补的是**相对位移**：

```
上面那层：1 → 缩小、抬起、往手势方向让开
下面那层：0.92 → 1.0，压暗 25% → 0
```

一退一进，两层之间才有视差。三档幅度也跟着放大（退出应用是最大的动作）：

| 场景 | 圆角 | 缩放 | 让开 | 抬起 | 淡出 |
| --- | --- | --- | --- | --- | --- |
| 首页 → 桌面 | 22dp | 1 → 0.86 | **42%** 屏宽 | 22dp | 15% |
| 设置 → 首页 | 18dp | 1 → 0.90 | **30%** 屏宽 | 18dp | 0（不淡出） |
| 投屏 → 菜单 | 12dp | 1 → 0.96 | 6% 屏宽 | 8dp | 0 |

两个实现要点：

1. **下面那层只在开始手势时"临时打开"**（设置页退时首页平时是 GONE 的）。
   三层在 root 里的顺序是 `cast → home → settings`，所以让首页可见，它天然就在设置页下面，
   缩小让开时露出的是**真实的首页**，不是一块窗口底色。松手取消要负责重新藏回去。
2. **确认返回时要把形变立即归零**。紧接着 `showPage()` 会把这一层变成当前页，
   带着 0.94 的缩放停在屏幕上就是一个"缩着的首页"。

首页退到桌面这一路没有下一层可露（桌面在应用窗口后面，我们看不见也画不出来），
所以那一档靠"更大的位移 + 更大的圆角 + 阴影"来交代"整张卡离开了"。

### 29.2 提示为什么"说一次就再也不提"

`saidResWarn` / `saidFpsWarn` 这两个"本轮已提示"标记，1.31 只在 `startConnect()` 里清：

```kotlin
// 1.31
private fun startConnect() {
    saidResWarn = false
    saidFpsWarn = false
    ...
}
```

而"重连"走的是另一条路：

```
reconnect() → restartSession() → resetStream() + startSession()
```

**完全绕过了 startConnect**。于是点过一次"知道了"之后，怎么重连都不会再提 ——
看起来像"只弹一次"，其实是标记没人清。

现在把清理搬进 `resetStream()`：每一条建链路径（首次、重连、自动重连的每一轮）都会经过它。
语义也顺势简化成一句话 —— **只要没点过"不再提醒"，每轮连接都再说一次**。

还有一个更直接的 bug：比例提示里"改成拉伸"那颗按钮：

```kotlin
// 1.31
Runnable {
    p.setHideResHint(true)          // ← 顺手把提示永久关了
    setFit(...)
}
```

用户只是想把画面拉满，并没有说"别再烦我"，但这一下等于替他做了"永不提示"的决定。
1.32 起只有"不再提醒"那颗按钮写 `hideResHint`；"改成…"只切显示方式，并在 `setFit()`
里把 `saidResWarn` 重新开闸（当轮不重复弹，下一轮连接再提）。

### 29.3 竖屏里"保持适应"被折成两行

对话框三个按钮：不再提醒 / 改成拉伸 / 保持适应。竖屏 360dp 放不下，而按钮用的是
`TextView` 的默认换行 —— 于是"保持适应"变成"保持/适应"两行，看着像两个按钮叠在一起。

两处一起改：

1. **按钮文字不折行**（`isSingleLine = true` + `maxLines = 1`）。折行是布局该解决的问题，
   不该让文字自己断开。
2. **放不下就改竖排**。`Ui.actionBar()` 先按"一行文字"量出每个按钮的自然宽度
   （`MeasureSpec.UNSPECIFIED`），加起来超过可用宽度就改成 `LinearLayout.VERTICAL`，
   每个按钮 `MATCH_PARENT`，主要动作落在**最下面** —— 和横排"主要动作在最右"是同一套阅读顺序。

**为什么不用横向滚动**：对话框里的按钮是要被看见的。藏在屏幕外、要用户先滑一下才发现，
等于没有这个按钮。竖排多占两行高度，但每个都点得到。

### 29.4 竖屏调试按钮：换行，不是横滑

1.31 给十个调试按钮套了 `HorizontalScrollView` + `fillViewport`。逻辑上"放不下可以滑"，
实测观感是**右边缘被裁**：滚动视图初始停在最左边，用户看到的是
「去 Car+ / 解码 / 显示 / 重连」，后面六个（含「退出」）在屏幕外，既看不出能滑，也不知道还有。

1.32 换成新写的 `FlowRow`（`FlowRow.kt`，约 120 行）：从左到右排，满了换下一行，
每行整体右对齐。竖屏下十个按钮排成三行，34dp 高 + 6dp 间距，全都在屏幕上。

顺带把 HUD 和按钮条装进一个竖直 `LinearLayout`：按钮变三行时 HUD 自动往下让，
不再被按钮压住（原来两者都钉在 `TOP`，谁在上面纯看添加顺序）。

`FlowRow` 的测量和布局用一个 `pack(avail)` 打包函数，保证两次算出来的分行完全一致 ——
测量和布局各算一遍是自定义 ViewGroup 最容易踩的坑（宽度变了行数不一样，就会串位）。

### 29.5 首页副标题回来了

1.31 把"本机 CarLife 投屏"这行删了，理由是"应用名已经说了是什么"。上机之后发现：
首页只剩一个名字，看不出这个 App 到底干嘛的 —— 车联相关的东西名字都长得差不多。

1.32 恢复，文案改成 **「本地车联监看器」**。"本地"两个字是关键：画面在**本机**解码播放，
不推到车机，这是它和常规投屏的根本区别。

### 29.6 发给百度组件的车机名称

`0x18003`（receiverInfo）有四个字符串字段。参考实现（`cpc` 的 `k4$f.c()`）填的是
「平台 / 厂商 / 机型 / SDK」：

```smali
const-string v3, "Android"                  # field 1
sget-object v4, Landroid/os/Build;->MANUFACTURER:Ljava/lang/String;   # field 4
sget-object v5, Landroid/os/Build;->MODEL:Ljava/lang/String;          # field 14
invoke-static {v1}, Ljava/lang/String;->valueOf(I)Ljava/lang/String;  # field 20 = SDK_INT
```

也就是说**四个字段都可能是"设备名"的候选**，而百度组件到底是哪一位渲染成车机名称，
从它的 smali 里看不出来（整个包被混淆成 `a.smali`、`a0.smali`…）。

1.29–1.31 只改了 field 1，所以对面还显示「百度CarLife+」（组件自己的默认值）。
1.32 起**四个字段全填「车联小屏」**：读哪个都对。对端只校验"非空且 ≤1024 字节"
（见 `Pb.receiverInfo`），中文没有风险。

> 如果这样还是显示「百度CarLife+」，那就是百度组件自己的品牌字串（工具栏标题之类），
> 跟我们发过去的身份无关 —— 那需要截图确认具体位置再说。

### 29.7 这一轮改了什么

| 项 | 1.31 | 1.32 |
| --- | --- | --- |
| 跟手返回 | 只有上层动，靠淡出收尾 | **双层**：下层 0.92 → 1、压暗 25% → 0 |
| 首页返回幅度 | 20dp / 10% / 16% | 22dp / 14% / **42%** 屏宽 |
| 提示频率 | 只在 `startConnect` 清标记，重连后不再提 | 每轮连接都提，直到按「不再提醒」 |
| 比例提示"改成…" | 顺手写 `hideResHint`（永久关） | 只切适配方式，不关提示 |
| 对话框按钮 | 文字会折行 | 不折行；放不下自动竖排 |
| 竖屏调试按钮 | 横向滚动，右侧被裁 | **换行**（`FlowRow`），十个全可见 |
| HUD 位置 | 与按钮同在 TOP，会重叠 | 装进竖直容器，跟着按钮往下 |
| 首页副标题 | 无 | **「本地车联监看器」** |
| 百度组件收到的车机名 | 只有 field 1 | **四个字段全填**「车联小屏」 |
| 版本 | 1.31-1153 / code 34 | 1.32-1424 / code 35 |
| 自测 | 266 项 | 266 项全绿 |

### 29.8 实机验收

```
① 设置页按返回 → 上层缩成圆角卡往右让开，下面露出首页、且首页在"顶上来"
   （不是一块静止的背景）；拖一半松手 → 两层一起弹回
② 首页按返回 → 位移明显更大（近乎半屏），卡片是"被抽走"不是"淡掉"
③ 竖屏连上后弹「投屏比例和手机不一致」→ 三个按钮**竖着排**，「保持适应」不折行
   点「改成拉伸」→ 画面变拉伸；断开重连 → 提示**还在**
   点「不再提醒」→ 重连后不再出现
④ 帧率提示同理：点「知道了」后重连还会再弹；点「不再提醒」才彻底不弹
⑤ 竖屏开调试模式 → 十个按钮排成三行全部可见，能点到「退出」；HUD 在按钮下面
⑥ 首页标题下出现小字「本地车联监看器」
⑦ Car+ 里看已连接设备名 → 显示「车联小屏」而不是「百度CarLife+」
```

---

## 30. 1.33：调试栏收进右上角、画面不全屏的根因、几处文案

十项需求，其中**六项是上机点出来的小毛病**。这一轮最值钱的不是改了哪几行，
而是把「画面不全屏」这条查到了**结构性原因**上 —— 它不是某一次改坏，
而是「谁负责把 Surface 摆对」这件事一直没有兜底。

### 30.1 调试栏：去掉「去 Car+」，横屏收成右上角一块

**去掉「去 Car+」**。它唯一的作用是让 Car+ 重新 bind 那七个端口，而那一步
`reconnect()` 里本来就会自动做（`断开 → 拉起 Car+ → 重连`）。摆在投屏页上的后果
只有一个：误点之后 Car+ 顶到前台，自己的画面被藏起来，看着像「应用挂了」。
顺带那排按钮从十个变九个。

**横屏排布**。1.32 的 `FlowRow` 是 `MATCH_PARENT` 宽度 + 每行右对齐：竖屏（360dp）
它折成三行没问题，横屏（800+dp）九个按钮正好**一行排满整屏**，像一条横幅压在画面上，
这是「难看」的来源。

现在给 `FlowRow` 加一个 `maxWidth`（调试栏取 420dp），它只影响**换行位置**、
不压窄按钮；整块宽度又改成 `WRAP_CONTENT` + `gravity = END`：

```kotlin
bar.maxWidth = dp(420)
val barLp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
barLp.gravity = Gravity.END
topBox.addView(bar, barLp)
```

```
横屏 420dp 上限  →  折成两行，整块贴在右上角，只占屏幕右侧一条
竖屏 344dp 可用  →  没到上限，等于不生效（仍然是能排几排几排）
```

`FlowRow` 里那条限制写在 `availWidth()`：

```kotlin
val cap = if (maxWidth > 0) maxWidth - paddingLeft - paddingRight else Int.MAX_VALUE
return min(parentAvail, cap)
```

### 30.2 「画面不全屏」：三个入口，一个根因

用户报的三条现象其实是同一件事：

```
① 连上之后关掉调试模式       → 顶部那块（HUD + 按钮）消失
② 首次连接                   → 从首页切到投屏页，Surface 才刚创建
③ 从设置页打开几个提醒开关再回来 → 投屏层 GONE → VISIBLE
```

三者的共同点是：**投屏层（或它的容器）重新走了一次布局，但 SurfaceView 那块
子 surface 的几何没跟上**。表现是画面按旧尺寸缩在中间/一角，四周一圈黑。

为什么以前抓不到：`applyLayerSize()` 的早退条件是「layoutParams 已经等于目标值」。
而**子 surface 的几何和 layoutParams 是两回事** —— 参数对、缓冲区没 resize，
这条早退就永远修不上。1.31 给首帧加了 `force` 三连，但那只覆盖「首帧」那一个时刻；
关调试、切页面这些时刻一个 `force` 都没有。

1.33 的做法是**三层保险**：

| 层 | 触发点 | 干什么 |
| --- | --- | --- |
| 早退条件 | 每次 `applyLayerSize()` | 投屏层尺寸变了（`layerParentW/H` 对不上）也重下 |
| 事件驱动 | 切到投屏页 / 开关调试模式 / `onResume` / 窗口重新拿到焦点 / 换适配方式 / 方向变化 / 视频尺寸变化 | 一律 `force = true`，其中切页面与开关调试各再补一次 120ms 后的 |
| 常驻巡检 | `stats` 每 500ms | `healLayerSize()` 拿 **View 真实宽高** 和「按当前适配方式应该多大」对账，不一致就重下（1 秒最多修一次） |

第三层是关键。前两层都要求「有个回调正好在那时候发生」，而用户报的这几个时刻
**没有任何回调**。巡检只有两个整型比较，正常时零开销：

```kotlin
private fun healLayerSize() {
    val want = TouchMap.layerSize(r.width, r.height, vw, vh, fitMode)
    val paramsBad = lp.width != want[0] || lp.height != want[1]
    val laidBad   = sv.width != want[0] || sv.height != want[1]   // ← 真正能抓住的那一半
    if (!paramsBad && !laidBad) return
    ...
    applyLayerSize(force = true)
}
```

顺手把几处「明明尺寸变了却用非 force」的调用全部改正：`onVideoSize`（两个引擎）、
SPS 解析、`onConfigurationChanged`、`setFit`、首帧后那两次延时重摆。

> 一句话总结：**别指望某一个回调把画面摆对，让它每半秒自己对一次账。**

### 30.3 首页不放日志，竖屏日志让开状态栏

首页只回答「连不连得上」这一个问题，底部那个「打开运行日志」按钮跟它无关 ——
去掉（排障入口在设置页的「调试」分组，那里还要先开「调试模式」）。

日志面板本身是 `MATCH_PARENT` 的整屏浮层，内边距 14/12dp。在投屏页没问题
（系统栏被我们藏了，inset = 0），但从**首页/设置页**打开时状态栏是显示的，
面板顶上那排「复制 / 关闭」正好压在时间和电量下面 —— 半截被盖住，还少一截可点区。

修法是把 `systemBars` 的 inset 加进内边距（`Ui.padForSystemBars(panel)`）：
它在投屏页上算出来是 0，所以同一句代码在两边都正确。

### 30.4 文案：帧率路径、音频那一条

**帧率提示**（1.31 起首连必弹一次）改两处：

```
旧  画面是在本机解码播放的，帧率由 Car+ 那边的编码帧率决定。
    ⏎
    帧率越高，滑动越顺。
    ⏎
    到 Car+ 的「设置 → 投屏」里把帧率改成 60 帧，画面会顺很多。

新  画面是在本机解码播放的，帧率由 Car+ 那边的编码帧率决定。帧率越高，滑动越顺。
    ⏎
    到 Car+ 的「设置 → 显示设置 → 帧率设置」里改成 60 帧，画面会顺很多。
```

「帧率越高，滑动越顺」解释的是上一句（帧率由 Car+ 决定），**跟在后面是同一句话**；
单独占一段只会把正文撑成五行，在竖屏的小框里全是换行。
路径也按 Car+ 的实际菜单写全了三级：**设置 → 显示设置 → 帧率设置**。

**音频提示**第一句改成「**CarLife 正在把音频传到应用再解码播放。**」
原来的「传到本机再由这里解码播放」里，「本机」「这里」两个词说的是同一件事，
读起来绕。

### 30.5 关于手机上那个「百度CarLife+」弹窗

1.32 把 `0x18003`（receiverInfo）的四个字段全填了「车联小屏」，实机确认：
**CarLife 界面里显示的车机名已经是我们给的值**；但**跟系统发起连接时手机端的那个弹窗**
仍然写「百度CarLife+」—— 那是百度组件自己的应用名/品牌字串，位于它自己进程的
通知/Activity 标题里，`receiverInfo` 这条协议改不到它。

结论：**这个不动**。它既不影响连接，也不影响显示，只是弹窗标题用了组件自己的名字。

### 30.6 侧滑跟手：我们做的事就是「官方那条路」

用户给的那份说明是对的 —— ColorOS 的侧滑跟手就是 Android 的**预测式返回**
（Predictive Back），应用不需要针对 ColorOS 写任何东西。对照一下就清楚：

| 文档说的 | 本包（1.28 起） |
| --- | --- |
| `androidx.activity` ≥ 1.6.0 + `OnBackPressedCallback` | 不用 AndroidX：**直接注册平台接口** `OnBackInvokedDispatcher`（androidx 那层就是它的包装），没有依赖可升 |
| 弃用 `onBackPressed()` / `KEYCODE_BACK` | 已迁；`onBackPressed()` 只是 33 以下/旧 ROM 的兜底 |
| `handleOnBackProgressed` 拿手势进度 | `OnBackAnimationCallback.onBackProgressed` → 按 `e.progress` 驱动层叠形变 |
| Manifest 里 `enableOnBackInvokedCallback` | 已是 `true`（36 上本来也不可关） |
| 临时用 `false` 关掉 | 不用 —— 33 上自动退化成普通 `OnBackInvokedCallback`（无跟手，行为一致） |

**不需要改代码**。1.32 加的双层视差（上层 1 → 0.86/0.90/0.96，下层 0.92 → 1.0、
压暗 25% → 0）就是「自定义跟手」那一档，本来就要靠进度回调自己画 —— 系统不会替应用
画页面内部，只会画窗口之间的过场。

### 30.7 这一轮改了什么

| 项 | 1.32 | 1.33 |
| --- | --- | --- |
| 调试栏按钮 | 十个，含「去 Car+」 | **九个**，去掉「去 Car+」 |
| 横屏调试栏 | 一整行横贯屏幕顶部 | **限宽 420dp，收成右上角一块** |
| 首页日志入口 | 调试模式开启时出现「打开运行日志」 | **去掉**（入口只在设置 → 调试） |
| 日志面板 | 顶部压状态栏 | **让开状态栏**（加 systemBars inset） |
| 画面不全屏 | 只在首帧 force 三次 | **容器变化 / 六个事件 / 每 500ms 对账** |
| 帧率提示路径 | 设置 → 投屏 | **设置 → 显示设置 → 帧率设置** |
| 帧率提示正文 | 「帧率越高，滑动越顺」单独一段 | **并入上一句** |
| 音频提示 | 「传到本机再由这里解码播放」 | **「传到应用再解码播放」** |
| 百度弹窗「百度CarLife+」 | 试图靠 receiverInfo 改 | **不改**（组件自己的品牌串） |
| 侧滑 | 双层跟手 | 不变（核对过：已是官方预测式返回那条路） |
| 版本 | 1.32-1424 / code 35 | 1.33-1521 / code 36 |
| 自测 | 266 项 | 266 项全绿 |

### 30.8 实机验收

```
① 投屏页开调试模式 → 九个按钮，没有「去 Car+」
② 横屏 + 调试模式 → 按钮不横贯整屏，折成两行贴在右上角
③ 竖屏 + 调试模式 → 仍排成三行，全都点得到
④ 连上之后进设置关掉「调试模式」再回投屏 → 画面铺满（拉伸档下必须满屏，无黑边）
⑤ 首次连接 → 一进投屏页就是满屏，不用等第二次
⑥ 设置里把「投屏分辨率提示 / 帧率提示」打开，回投屏 → 画面仍满屏
⑦ 首页底部没有「打开运行日志」；设置 → 调试里还能打开
⑧ 首页开日志 → 顶部「复制 / 关闭」在状态栏下面，不被时间和电量盖住
⑨ 首连后弹帧率提示：正文三行以内，「帧率越高，滑动越顺」和上一句连在一起；
   路径写的是「设置 → 显示设置 → 帧率设置」
⑩ 音频提示第一句是「CarLife 正在把音频传到应用再解码播放。」
⑪ 首页 / 设置页从边缘侧滑 → 卡片跟手让开，下方那层顶上来（与 1.32 一致）
```

---

## 31. 1.34：把「首页退桌面」的返回动画还给系统

用户上机反馈三条，都发生在 ColorOS 17（Android 16）上：

```
① 侧滑跟手的圆角不对
② 从设置页侧滑回来会闪黑
③ 侧滑退到桌面，背景是一整片黑
```

对着参考包 `OcarPlay-0.8.51.apk` 一比就清楚了 —— 它是对的，而它**一个返回 API 都没注册**。
把它的 dex 扫了一遍：`OnBackInvokedDispatcher` / `OnBackAnimationCallback` / `BackEvent` /
`clipToOutline` / `ViewOutlineProvider` 全部为零，`onBackPressed` 也没有。
也就是说它的侧滑观感**完全是系统给的**：窗口缩成圆角卡片、带阴影、背后露出桌面壁纸。

### 31.1 根因：我们自绘的那套，把系统那套顶掉了

Android 官方的「添加对预测性返回手势的支持」里有一句关键的话：

> 如果您的应用使用 `PRIORITY_DEFAULT` 或 `PRIORITY_OVERLAY` 启用 `OnBackPressedCallback`
> 或 `OnBackInvokedCallback`，则**预测性返回动画不会运行**，并且您必须处理返回事件。

反过来读就是：**只要挂了消费型回调，系统就退出这个舞台**。于是我们 1.30 起自绘的
「首页缩小 14%、加 22dp 圆角、往右飞 42% 屏宽」，实际是在系统本该画的那张卡片上，
又叠了一张自己画的 —— 而它让开之后露出的，是 `root` 那块写死的 `Color.BLACK`。

三条现象一条对一条：

| 现象 | 真实原因 |
| --- | --- |
| 圆角不对 | 看到的是**我们的 22dp 圆角**，不是系统按窗口尺寸算的圆角；而且层已经缩到 0.86，视觉半径只有 19dp |
| 桌面是黑的 | 卡片让开后露出来的是 `root.setBackgroundColor(Color.BLACK)`，不是桌面 —— 我们画不出窗口外面的东西 |
| 设置回来闪黑 | 见 31.3：跟手演完之后 `showPage()` 又播了一次 `alpha 0 → 1` 的入场淡入 |

**这笔账在自绘这条路上是还不掉的**：窗口之外（桌面）我们根本画不到，
除非把窗口做成 translucent —— 而投屏层的 `SurfaceView` 在透明窗口里会出别的问题，不值。

### 31.2 修法：按页面换「谁处理这次返回」

`OnBackInvokedDispatcher` 上其实有第二种优先级，Android 16 新增：

```kotlin
public static final int PRIORITY_DEFAULT = 0;
public static final int PRIORITY_OVERLAY = 1000000;
public static final int PRIORITY_SYSTEM_NAVIGATION_OBSERVER = -2;   // API 36
```

`PRIORITY_SYSTEM_NAVIGATION_OBSERVER` 的语义是**观察者**：它收到返回通知，但**不消费**事件 ——
系统照常播 back-to-home 动画并收掉 Activity。文档原话：

> On Android 16 and higher: Use `OnBackInvokedCallback` with
> `PRIORITY_SYSTEM_NAVIGATION_OBSERVER`. This creates an observer callback that
> doesn't consume the back event... while still allowing the back-to-home animation to play.

于是 `syncBackCallback()` 按页面来回换：

```
首页（日志面板没盖着）  →  注销消费型，注册 observer   →  系统动画 + 系统收尾
设置页 / 投屏页 / 日志面板盖着  →  注销 observer，注册消费型  →  我们自己画跟手
```

```kotlin
private fun syncBackCallback() {
    val wantSystem = page == PAGE_HOME && !logPanelOpen() && Build.VERSION.SDK_INT >= 36
    if (want == backMode) return          // 已经在位就别重复挂
    ... 先 unregister 旧的那条，再 register 新的 ...
}
```

调用点：`installBackHandler()`、`showPage()`、`showLog()`、`handleBack()` 关面板之后、
`setDebugMode()` 关调试之后、`onResume()`（系统可能重置过开关）。

33~35 上没有这个优先级，`backSwipeLayer()` 仍然返回 `homeLayer` 自己画 —— 拿不到系统动画时，
总比「拖半天不动、松手直接消失」强。

### 31.3 闪黑：跟手演完又淡入一次

`endBackSwipe(false)` 之后紧接着 `handleBack()` → `showPage(PAGE_HOME)`，
而 `showPage` 里对「换页」无条件播 `enterAnimation()`：`alpha = 0f` → 180ms 淡入。

那 180ms 里首页其实还没画上去，露出来的是 root 的底色 —— 深色主题下就是纯黑。
1.33 起 root 还是写死的 `Color.BLACK`，于是「设置侧滑回来闪一下黑」稳定复现。

两处都改了：

```kotlin
// 1) 跟手已经把这个过渡演完了，别再来一次淡入
suppressEnterAnim = page == PAGE_SETTINGS      // endBackSwipe() 里置位
if (prev != p && !suppressEnterAnim) enterAnimation(...)   // showPage() 里消费

// 2) root 底色跟着页面走：投屏页黑（画面外面本来就该黑），其余两页跟主题
root?.setBackgroundColor(if (p == PAGE_CAST) Color.BLACK else Ui.SURFACE)
```

### 31.4 投屏页不设圆角：SurfaceView 裁不住

`clipToOutline` 裁的是 **View 树**；投屏层里那颗 `SurfaceView` 有自己的 Surface，
由 SurfaceFlinger 单独合成，父级的轮廓管不到它。装上去的结果是：
外层卡片是圆角、里面那块画面还是直角，四个角像被啃掉一块。

所以 `beginBackSwipe()` / `progressBackSwipe()` 都加了条件 —— **只有设置页装圆角**：

```kotlin
if (page == PAGE_SETTINGS) {
    v.clipToOutline = true
    v.outlineProvider = swipeOutline
}
swipeRound = if (page == PAGE_SETTINGS) dp(corner) * p else 0f
```

投屏页那边只保留位移（4% 缩放、6% 让开、8dp 抬起），松手弹「重连 / 首页 / 退出」。

### 31.5 这一轮改了什么

| 项 | 1.33 | 1.34 |
| --- | --- | --- |
| 首页退桌面 | 自绘：22dp / 14% / 42% / 22dp | **系统窗口动画**（observer，不消费事件） |
| 圆角 | 我们画的 22dp | **系统给的** |
| 退桌面背景 | `root` 的纯黑 | **桌面壁纸** |
| 设置页跟手 | 自绘层叠 18dp | 不变（系统不播，不打架） |
| 设置页返回 | 跟手 + 再淡入一次 → 闪黑 | **跳过淡入** |
| 投屏页跟手 | 圆角 12dp（裁不掉画面） | **不设圆角**，只位移 |
| root 底色 | 写死 `Color.BLACK` | 投屏页黑 / 其余 `Ui.SURFACE` |
| 返回回调 | 一条 `PRIORITY_DEFAULT` 常驻 | **两条按页面切换** |
| 版本 | 1.33-1521 / code 36 | 1.34-1604 / code 37 |
| 自测 | 266 项 | 266 项全绿 |

### 31.6 实机验收

```
① 首页从边缘侧滑 → 整窗缩成圆角卡片、带阴影，背后是桌面壁纸（不是黑），松手回桌面
② 首页侧滑拖到一半松手反悔 → 卡片弹回原位，无黑边
③ 首页 → 设置 → 从设置页侧滑返回 → 首页跟手顶上来，全程不闪黑
④ 设置页侧滑时圆角是 18dp 的卡片，四周露出的不是纯黑
⑤ 投屏页侧滑 → 画面跟着小幅让开，四个角没有「被啃掉」的直角；松手弹菜单
⑥ 投屏中在首页侧滑退桌面 → 系统动画正常，回桌面后连接已断开
⑦ 首页开日志面板 → 返回先关面板（不退出）；关掉后再返回 → 又是系统动画
```

> 一句话总结：**窗口之外的东西我们画不了，那就别抢系统那支笔。**

---

## 32. 1.35：设置页的层叠照「返回桌面」重做、调试栏真的贴在右上角

两条需求，一条是观感（设置页进出的跟手与圆角），一条是布局（调试按钮的位置）。
第一条挖出来的还是 **1.34 那次没改干净的地方**：首页那一档交给系统之后，
设置页这一档仍然沿用了 1.32 的比例和做法，而它和系统那套根本不是同一个东西。

### 32.1 病根：下面那层是半透明的，让开时露出的是窗口底色

1.32 为了让「层叠」看得出来，给**下面那层**（首页）做了两件事：

```kotlin
u.scaleX = UNDER_SCALE     // 0.92 → 1
u.alpha  = UNDER_DIM       // 0.75 → 1        ← 这一行是祸根
```

`alpha = 0.75` 的意思是「首页 25% 透明」。透明透出去的是什么？是**窗口自己的底色**
（`root`，深色主题下是 `#1A1B20`，跟纯黑差不多）。于是设置页缩到 0.9 让开时，
四周那一圈露出来的是「被压暗的首页 + 窗口底色」，观感就是**一圈黑**；
而 0.92 → 1 这个缩放又让那圈黑在卡片还没动的时候就已经存在了。

加上圆角是从 `0` **渐变到 18dp** 的 —— 拖动的头 20%（大概 20dp 的手指行程）里几乎看不到圆角，
用户摸到的第一感觉就是「圆角不对」。系统的预测式返回不是这样：**手指一动，窗口就是一张
满圆角的卡片**。

三条对照：

| 用户说的 | 1.34 的实际做法 | 系统（OcarPlay 的观感） |
| --- | --- | --- |
| 圆角不对 | 0 → 18dp 渐变，层还缩到 0.9（视觉 16dp） | 一拖就是满圆角，跟着缩放 |
| 一圈黑 | 下面那层 alpha 0.75，透出窗口底色 | 后面那层铺满、不透明 |
| 跟手不对 | 位移 30% 屏宽，像「推走」 | 几乎不位移，主要靠缩 |

### 32.2 新比例：跟「侧滑返回桌面」一个量级

```kotlin
private const val CARD_ROUND_DP = 20    // 圆角，一拖就是满的
private const val CARD_SHRINK   = 0.10f // 1 → 0.90
private const val CARD_TRAVEL   = 0.10f // 10% 层宽
private const val CARD_LIFT_DP  = 16    // 抬起（阴影）
private const val SHADOW_DIM    = 0.14f // 下面那层被压暗的浓度
```

```kotlin
// progressBackSwipe()
if (page == PAGE_SETTINGS) {
    v.scaleX = 1f - CARD_SHRINK * p
    v.scaleY = v.scaleX
    v.translationX = dir * v.width * CARD_TRAVEL * p
    v.elevation = dp(CARD_LIFT_DP).toFloat() * p
    v.alpha = 1f
    underShadow?.alpha = swipeShadowStart * (1f - p)    // 只褪叠影
    return
}
```

**下面那层不再动**：不缩放、不改 alpha，永远铺满。`scaleX`/`alpha` 在 `beginBackSwipe()`
里被显式压回 `1f` —— 这样即使上一轮留下过形变也不会带进来。

### 32.3 压暗改走「夹层」

不能调首页的 alpha，那就**在它上面盖一层黑**。三层在 `root` 里的顺序改成：

```
cast  →  home  →  underShadow  →  settings
```

`underShadow` 是一块 `MATCH_PARENT` 的纯黑 `View`，只动 `alpha`（0 ↔ 0.14）：

```kotlin
val sh = View(this)
sh.setBackgroundColor(Color.BLACK)
sh.alpha = 0f
sh.visibility = View.GONE
underShadow = sh
rt.addView(sh, MATCH_PARENT × MATCH_PARENT)   // 在 home 之后、settings 之前
```

它被设置页完全盖住，只有设置页让开的那一瞬间才露出来 —— 这正是「下面那层被压着」的视觉。
而因为它是**不透明的黑叠在不透明的首页之上**，透出来的仍然是首页，不会透到窗口底色。

### 32.4 进入也要是层叠，不能淡入

1.34 的入场是 `alpha 0 → 1` + 8dp。问题有两层：

1. 淡入的头几帧，新页面还没画上去，露的是窗口底色 —— 这就是「闪黑」；
2. 只有新页在动、旧页原地不动，读不出「层级」。

现在跟退出配成一对：

```
进入   新页从下方 28dp 升上来（带淡入）+ 首页压暗到 0.14
退出   设置页缩成 0.90 圆角卡片让开 + 首页从压暗里亮回来
```

```kotlin
private fun enterAnimation(layer: View?, fromBelow: Boolean = true) { ... }

private fun setUnderLayerPushed(pushed: Boolean, dur: Long) {
    val s = underShadow ?: return
    s.animate().cancel()
    if (pushed) { s.visibility = VISIBLE; s.animate().alpha(SHADOW_DIM).setDuration(dur).start() }
    else        { s.animate().alpha(0f).setDuration(dur).withEndAction { s.visibility = GONE }.start() }
}
```

`fromBelow = false` 专门给「从设置页退回首页」用：首页本来就在下面画着，
再淡入一遍就是 1.34 那个闪黑。

配套改的一行在 `showPage()`：

```kotlin
// 1.34：p == PAGE_HOME → VISIBLE，其余 GONE  →  设置页下面什么都没有
homeLayer?.visibility = if (p == PAGE_CAST) View.GONE else View.VISIBLE
```

首页在「首页」和「设置页」两种状态下都保持可见（只是被盖住），层叠才有东西可露。

### 32.5 松手不再「瞬间复位」

1.34 的 `endBackSwipe(false)` 是：先把形变全部复位，再 `handleBack()` 切页。
卡片明明已经缩到 0.9、手一松却先弹回满屏再消失，中间那一下很跳。

现在提交时**接着往同一边把卡片抽走**，走完再切页：

```kotlin
v.animate().scaleX(0.86f).scaleY(0.86f)
    .translationX(swipeDir * v.width * 0.42f)
    .alpha(0f).setDuration(200)
    .withEndAction { resetSwipeLook(v); backCommitting = false; handleBack() }
```

两个配套细节：

* **`backCommitting` 闸门**。收走那 200ms 里如果又触发一次返回，`handleBack()` 会多跑一遍 ——
  从设置页回首页之后又退一次，直接退出应用。所以 `endBackSwipe` 改成返回 `Boolean`
  （true = 「这次我接了，演完自己切页」），`onBackInvoked` 只看返回值：
  ```kotlin
  if (!endBackSwipe(false)) handleBack()
  ```
* **圆角要单独补间**。圆角不是 View 属性，是 `swipeOutline` 每帧读 `swipeRound` 画出来的，
  `ViewPropertyAnimator` 管不到。取消手势时用 `ValueAnimator` 把它从当前值降到 0，
  否则会「卡片弹回原位但还是圆的，最后一下突然变直角」。

### 32.6 调试按钮：钉在真右上角

1.34 的顶栏是个竖直 `LinearLayout`：HUD 一行在上，按钮块在下。于是按钮块**永远**落在
「HUD 那条水平线之下」的右侧 —— 用户看到的就是「不在右上角」。而预览页没画 HUD，
对比下来更明显。

换成 `FrameLayout`，两块各贴一个角：

```kotlin
val topBox = FrameLayout(this)
topBox.clipChildren = false          // 竖屏时 HUD 要挪到按钮块下面，会超出这块高度

topBox.addView(hd,  LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
topBox.addView(bar, LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))
bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncTopArea() }
```

窄屏（360dp）里九个按钮折成三行，本身就横跨整行，一定会压到 HUD。这时候让 HUD 退到
按钮块**下面** —— 它只是参数，按钮点得到才是硬要求：

```kotlin
private fun syncTopArea() {
    val clash = hd.width + bar.width + dp(12) > area.width
    hd.animate().translationY(if (clash) bar.height.toFloat() else 0f).setDuration(140).start()
}
```

横屏（800+dp）两块放得下，就是并排：HUD 左上、按钮右上，同一行。

### 32.7 这一轮改了什么

| 项 | 1.34 | 1.35 |
| --- | --- | --- |
| 设置页跟手缩放 | 缩 10%、让开 30% 屏宽 | **缩 10%、让开 10%**（系统量级） |
| 设置页圆角 | 0 → 18dp 渐变 | **一拖就满 20dp** |
| 下面那层缩放 | 0.92 → 1 | **不动**（恒 1） |
| 下面那层压暗 | `alpha 0.75 → 1`（透窗口底色） | **独立黑夹层 0.14 → 0** |
| 设置页下方露出 | 被压暗的首页 + 一圈黑 | **完整的首页** |
| 进入设置页 | alpha 0 → 1 淡入 + 8dp | **从下 28dp 升起 + 首页压暗** |
| 从设置页回首页 | 淡入（`suppressEnterAnim` 兜） | **不淡入，只褪压暗** |
| 松手提交 | 瞬间复位再切页 | **接着抽走（200ms）再切页** |
| 重复返回 | 可能连退两次 | `backCommitting` 闸门 |
| 圆角弹回 | 一次性归零 | `ValueAnimator` 补间 |
| 调试按钮块 | 竖直容器里、HUD 下面一行 | **FrameLayout 贴 TOP\|END（真右上角）** |
| 窄屏 HUD | 被按钮压住 | **自动让到按钮块下方** |
| 版本 | 1.34-1604 / code 37 | 1.35-1635 / code 38 |
| 自测 | 266 项 | 266 项全绿 |

### 32.8 实机验收

```
① 首页 → 设置 → 从设置页侧滑：卡片一拖就是圆角，四周露出的是首页（不是黑）
② 侧滑拖到一半反悔：卡片弹回、圆角跟着收回，全程无黑边
③ 侧滑一路拖到底松手：卡片往同一边被抽走，接上首页，中间不弹回、不闪黑
④ 重复快速侧滑两次：只退一页（不会直接退出应用）
⑤ 首页点「设置」进入：设置页从下方升上来，首页被压暗；退出时反向
⑥ 投屏页开调试：横屏时 HUD 在左上、九个按钮在右上，同一行
⑦ 竖屏开调试：按钮块贴右上，HUD 自动移到按钮块下方，两者不重叠
⑧ 旋转屏幕：HUD 与按钮块的相对位置跟着重算
⑨ 首页从边缘侧滑退桌面：仍是系统的圆角卡片 + 桌面壁纸（1.34 的行为不变）
```

---

## 33. 1.36：设置页照 OcarPlay 的样子「整页让开」

用户给了一张 OcarPlay 的实机截图（正在从设置页侧滑回首页），说「应该是这种效果」。
对着截图量了一下比例，1.35 那一版差得不是一星半点。

### 33.1 截图里量出来的三个数

```
卡片左边缘              屏宽的 37% 左右（手指大概也拖了这么远）
圆角                    弧长换算约 26dp
卡片与后面那页         几乎同尺寸 —— 没有明显缩小
```

1.35 给的是「缩 10% + 位移 10%」。位移 10% 意味着**拖到底卡片也只让开 36dp**，
露出来的那一条根本读不出「下面是首页」，观感上就是「页面抖了一下」。这是这一版
唯一要改的东西。

### 33.2 新比例

```kotlin
private const val CARD_ROUND_DP = 26
private const val CARD_SHRINK  = 0.04f    // 1 → 0.96，几乎不缩
private const val CARD_TRAVEL  = 0.45f    // 45% 层宽，跟着手指把整页推走
private const val CARD_LIFT_DP = 22
private const val SHADOW_DIM   = 0.12f
private const val ENTER_MS     = 260L
```

`translationX = dir * width * CARD_TRAVEL * progress` —— **和手指 1:1**。
进度 1 时卡片露出 45% 屏宽，松手再由收走动画补完最后一段。

### 33.3 松手：整页滑出，不再「缩着淡出」

1.35 的收走是 `scale 0.86 + 位移 42% + alpha → 0`。缩着淡出读起来是「化掉」，
不是「一张纸被抽走」。现在：

```kotlin
v.animate()
    .scaleX(0.94f).scaleY(0.94f)
    .translationX(swipeDir * v.width * 1.02f)   // 整页出屏
    .alpha(1f)                                  // 不淡出
    .setDuration(260)
    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
```

`alpha` 保持 1 很关键：卡片是滑出去的，离开视野靠的是位移，不是透明。

### 33.4 进入设置页 = 倒放

同一组常量的反向运动：设置页从右侧 `45% 层宽` 滑进来、圆角从 `26dp` 收到 0、
首页在后面被压暗。仍然**不用淡入** —— 淡入的头几帧新页还没画上去，露的是窗口底色。

```kotlin
layer.translationX = w * CARD_TRAVEL
swipeRound = dp(CARD_ROUND_DP)
layer.animate().translationX(0f).setDuration(ENTER_MS)
fadeSwipeRound(layer, swipeRound, 0f, ENTER_MS)
```

两个配套修正：

* **手指一动就掐掉进场动画**。`beginBackSwipe()` 里先 `v.animate().cancel()`，
  再 `roundAnim?.cancel()` —— 进场动画和跟手抢的是同一组属性，不掐掉的话手指
  一动就被自己的补间拽回去。
* **圆角补间单独管**。圆角不是 View 属性，是 `swipeOutline` 每帧读 `swipeRound`
  画出来的；`roundAnim` 存着那个 `ValueAnimator`，`resetSwipeLook()` 里一并取消，
  免得「已经复位成直角、又被那个补间拉回圆角」。

### 33.5 这一轮改了什么

| 项 | 1.35 | 1.36 |
| --- | --- | --- |
| 跟随位移 | 10% 层宽（≈36dp） | **45% 层宽（≈160dp）** |
| 缩放 | 1 → 0.90 | **1 → 0.96** |
| 圆角 | 20dp | **26dp** |
| 抬起 | 16dp | **22dp** |
| 松手 | 缩 0.86 + 让开 42% + 淡出 | **整页滑出屏幕（102%），不淡出** |
| 进入设置页 | 从下方 28dp 升起 | **从右侧 45% 滑进来、圆角收到 0** |
| 进场途中上手 | 两套动画抢属性 | `beginBackSwipe()` 里先掐掉 |
| 版本 | 1.35-1635 / code 38 | 1.36-1650 / code 39 |
| 自测 | 266 项 | 266 项全绿 |

### 33.6 实机验收

```
① 设置页侧滑：整页跟着手指往右走，拖到底时露出将近半屏首页
② 圆角：手指刚动就已经是 26dp 的圆角，不是从直角渐变
③ 卡片左侧有一条投影，后面那页看得清、不发黑
④ 松手（过临界）→ 整页继续滑出屏幕，接上首页，中间不弹回
⑤ 松手（没过临界）→ 弹回原位，圆角一路收回到直角
⑥ 首页点「设置」→ 设置页从右侧滑进来，首页同时压暗；退出时反向
⑦ 进入动画还没播完就上手侧滑 → 不打架，直接接管
⑧ 首页侧滑退桌面：仍是系统动画（1.34 的行为不变）
```

## 34. 1.37：层叠的另一半 —— 下面那层也要跟着走

用户看完 1.36 的实机后一句话点破：「不管左侧返回还是右侧返回，上层页面往右走，
**下层页面也缓慢往右并逐渐从暗变亮**。很多应用都是这个标准效果。」

1.36 把「卡片让开」做对了，但只做了一半：让开之后露出来的那块图是**钉死**的。

### 34.1 1.36 差在哪

```
下层 scale=1 / alpha=1 / translationX=0     ← 三个属性全程不动
只把 underShadow 的 alpha 从 0.12 褪到 0    ← 唯一的「变化」
```

读起来是「上层一张纸滑走，下面那块图钉在原地」。有位移、没有视差，眼睛就不认
这是两层。另外两处：

* **方向跟着起手边缘**。`swipeDir = if (swipeEdge == EDGE_RIGHT) -1 else 1` ——
  右侧起手时整页往**左**飞。系统 back 的语义是「内容往右退出」，和手指从哪边
  起手无关（iOS 也一样）。两个方向都试过的用户一眼就看出来「不对」。
* **非手势返回是硬跳**。顶栏「‹ 返回」和返回键都走 `showPage(PAGE_HOME)`，
  没有动画，直接换页。

### 34.2 标准模型

```
               静止位         跟手（进度 p）              进度 1
上层 设置页      0        →   +CARD_TRAVEL  × w × p   →  +0.45w
下层 首页      -0.30w     →   -0.30w × (1-p)          →   0
叠影 alpha      0.12      →   0.12 × (1-p)            →   0
```

```kotlin
private const val CARD_TRAVEL = 0.45f   // 上层：45% 层宽，跟手 1:1
private const val UNDER_TRAVEL = 0.30f  // 下层：视差，跟着挪 30%
```

比值 `0.30 : 0.45 = 2 : 3`。给成和上层一样，两页就是硬贴在一起平移（没有层）；
给成 0，就是 1.36 的「钉死」。0.3 这个量级是 iOS 侧滑返回、也是绝大多数
Material 应用的手感。

**静止位为什么能是 `-0.30w`**：设置页整屏盖着它，这个位置平时根本看不见。
一上手就从这儿往右归位，起点天然就是它 —— 所以没有「起手跳一下」。
它由**进入设置页的动画**放到那儿（见 34.5），不是跟手时才摆上去的。

### 34.3 为什么不会露出空隙

下层跟着右移，直觉上会担心左侧漏出一条底色。算一下：

```
下层右边界 = w - 0.30w·(1-p)
上层左边界 = 0.45w·p
差值       = w·(0.55 - 0.25p)  ≥ 0.30w        （p ∈ [0,1]）
```

恒为正，且最坏情况还富余 30% 屏宽。**上层的左边缘永远追不上下层的右边缘**，
所以让开的那一块里始终有下层的像素。

### 34.4 `underShadow` 必须跟着一起走

它是一块独立的 `MATCH_PARENT` 纯黑 `View`，夹在首页与设置页之间（调下层 alpha
会把窗口底色透出来，1.32 那一圈黑就是这么来的）。它**不代表**首页的位置，只是
贴在上面的一层膜 —— 所以下层一移，它必须同步 `translationX`，否则上层让开后
左侧露出来的是「一块没跟着动的黑」。

四处都要同步：`beginBackSwipe` / `progressBackSwipe` / `endBackSwipe`（两端）/
`enterAnimation`。

### 34.5 三条路径，同一套参数

| 路径 | 做法 |
| --- | --- |
| 手势返回 | `begin` 把下层摆到 `-0.30w` → `progress` 按 `(1-p)` 归位 → `end` 接着归到 0 |
| 顶栏「‹ 返回」/ 返回键 | 新增 `leaveSettings()`：设置页支圆角滑出 102%，首页 `-0.30w → 0`，叠影褪 0 |
| 进入设置页 | `enterAnimation()` 倒放：设置页 `0.45w → 0`，首页 `0 → -0.30w`，叠影 `0 → 0.12` |

`leaveSettings()` 里把 `suppressEnterAnim = true` 再 `showPage(PAGE_HOME)` ——
动画已经演完，`showPage` 再淡入一次就是那 200ms 的闪黑。

### 34.6 这一轮改了什么

| 项 | 1.36 | 1.37 |
| --- | --- | --- |
| 下层位移 | 0（钉死） | **`-0.30w → 0` 视差** |
| 下层明暗 | 只褪叠影 | **褪叠影 + 跟着一起位移**（从暗到亮） |
| 方向 | 跟 `swipeEdge` 取正负 | **恒向右**（与系统语义一致） |
| 非手势返回 | `showPage` 硬跳 | **`leaveSettings()` 完整播放** |
| 静止位 | 无（下层在 0） | **`-0.30w`**（被盖住，看不见） |
| 版本 | 1.36-1650 / code 39 | 1.37 / code 40 |
| 自测 | 266 项 | 266 项全绿 |

### 34.7 实机验收

```
① 设置页侧滑（左边起手）：整页往右走，首页也慢慢往右跟上来，同时由暗变亮
② 设置页侧滑（右边起手）：**同一个方向** —— 整页仍是往右走，不是往左飞
③ 拖到底：两页都在动，上层让开近半屏，露出的首页是「活的」（跟手、亮着）
④ 松手确认：上层滑出，下层正好落到 0，切页那一刻不跳
⑤ 松手反悔：下层退回 -30% 的位置重新变暗，上层弹回
⑥ 进设置页：设置页从右侧滑入，首页同时往左退半步并变暗 —— 与退出严格互逆
⑦ 点「‹ 返回」/ 按返回键：与手势同一条曲线，不再硬跳
⑧ 首页退桌面：仍是系统动画（1.34 起的行为不变）
```

---

## 35. 1.38：照 Android 设计规范重构 UI、修 HUD、设置改底栏导航

三条需求：① 照着 `android-design-guidelines` 技能（106 条规则 / 10 类）重构整个 UI；
② 调试模式横屏刚进入时左上角参数正常，切到首页再回去就异常，竖屏一直都异常、显示不全；
③ 设置页改到底栏导航。

### 35.1 底栏导航（M3 §2.1）

设置从「首页右上角的一颗文字按钮」变成底栏的一项。规范要求底栏 **3~5 个目的地**，
于是把设置页最底下那组「关于」拆成第三页 —— 正好三个，顺带把设置页缩短三分之一。

```
首页(HomeScreen) ─┐
设置(SettingsScreen) ─┼─ 都是「盖在首页上的一层」，层叠返回原样保留
关于(AboutScreen) ─┘
投屏页：不是底栏目的地，底栏整块藏起来（画面必须吃满整屏）
```

新增 `M3Icon.kt`：**手画的 24dp 矢量**。这个 APK 没有 `res/`（见 build.sh），
拿不到 `@drawable/ic_*`，`android.R.drawable.*` 还是 Holo 时代的造型。
照 Material Symbols 的几何在 24×24 网格上画，选中实心（`Path.op` 差集挖空）、
未选中描边（R2.3）。

`Ui.navigationBar()` 的规格：高 80dp、指示器 64×32 圆角 16（secondaryContainer，
R2.4）、图标 24dp、标签 12sp medium 常显（R2.2）、item 触摸目标 ≥48dp（R6.5）、
底色 surface-container 不画分割线。

`showPage` / `onNavPick` / `openSub` / `leaveSub`：三个目的地共用同一套转场 ——
进设置 / 关于仍是「从右侧滑入 + 首页压暗」，回首页仍是层叠退场。
**不做 tab 之间的瞬间切换**：这两页本来就是压在首页上的，直接换会丢掉层级。

### 35.2 HUD「竖屏显示不全 / 切页后错位」

两个独立根因，都对着一处代码（`syncTopArea`）：

| 现象 | 根因 | 修法 |
| --- | --- | --- |
| 竖屏参数显示不全 | HUD 是 `WRAP_CONTENT` 的**单行**等宽字，竖屏 360dp 放不下最长那几行（分辨率 / 帧率 / 键位），顶出屏幕右边被裁 | `maxWidth = 屏宽 - 24dp` + `maxLines = 12`，宁可折两行不被吃掉 |
| 竖屏显示不全（另一半） | HUD 是用 `translationY` 挪到按钮块下面的，FrameLayout 量高度**只看布局框、不算位移**，多出来那一截被裁 | 冲突时把 `topArea.minimumHeight` 撑到 `bar.height + hud.height` |
| 横屏切首页再回来错位 | 切页那一帧宽高还是上一页的（全是 0），旧代码直接 `return`，HUD 停在上一次的位移上 | 宽高无效时 `post` 一次下一帧重算（`topRetry` 防自咬）；`showPage` / `applyDebugVisibility` / `onConfigurationChanged` 三处都补 `post` + 200ms 兜底 |

另外 `applyDebugVisibility` 打开调试时先把 `translationY` 归零再重判 ——
上一轮在竖屏让过位，这一轮横屏就该回到 0。

### 35.3 M3 规范对齐

| 项 | 之前 | 现在 |
| --- | --- | --- |
| 触摸目标 | 文字按钮 32dp、底栏无 | 一律 ≥48dp（`minimumHeight` + 胶囊圆角跟着 48 走） |
| 字号 | 首页标题 26sp、按钮 15sp、提示 13sp、箭头 18sp —— 全不在 M3 的 15 档里 | 归位到 24 / 22 / 16 / 14 / 12 五档，`SP_*` 常量集中管理 |
| 页头 | 首页 26sp、设置页 22sp + 返回箭头，两页两套 | `Ui.pageHeader()`：64dp、headlineSmall 24 + bodyMedium 14，三页同一规格 |
| 无障碍 | 状态色点、进度条会被 TalkBack 念「图片」 | `importantForAccessibility = NO`（语义由文字承担，R6.1） |
| 图标 | 无 | `M3Icon`（filled / outlined 双态） |

调试栏那九个浮层按钮**视觉仍是 34dp**（做太高会挡住画面，用户也明确嫌过它占地方），
但热区扩到 48dp：`FlowRow.dispatchTouchEvent` 自己做命中测试，向上下各扩 7dp、
左右各扩 5dp —— 12dp 的缝刚好被两份 7dp 铺满，相邻两行不互偷。
没用系统的 `TouchDelegate`：它的公开构造一次只带一个矩形 + 一个目标，
九个按钮要九个热区，而 `addHitRect` 在公开 SDK 里是 @hide。

### 35.4 实机验收

```
① 底栏三页可切，选中项 filled 图标 + 指示器 + 强调色三样一起变
② 进设置 / 关于：从右侧滑入、首页压暗；回首页：层叠退场、首页由暗变亮
③ 投屏页：底栏整块不见，画面吃满整屏
④ 横屏调试：HUD 左上角、按钮块右上角；窄屏时 HUD 退到按钮块下面且**完整可见**
⑤ 竖屏调试：参数折行后完整可见，不再被屏幕右边裁掉
⑥ 横屏进投屏 → 回首页 → 再进投屏：HUD 位置正确，不停在上一轮的位移上
⑦ 调试按钮：视觉仍紧凑，但边缘那一圈也点得响（48dp 热区）
⑧ 首页退桌面：仍是系统动画
```

---

## 36. 1.39：Tab 化（左右滑动）、新色板、层叠返回退役

用户六条：① 三个页面支持左右滑动；② 点击动画跟左右滑动切换的动画一致；
③ 暗色模式未选中的底栏图标看不清；④ 界面已经改成 tab 了，取消层叠式返回动画；
⑤ 删除「恢复所有提示」按钮；⑥ 根据新的 skill 重新选择应用配色（亮 + 暗）。

### 36.1 架构：从「页压页」到「平级 tab」

```
1.38 及以前                          1.39
root(FrameLayout)                   root(FrameLayout)
├─ cast(投屏层)                     ├─ cast(投屏层)      GONE ⇄ VISIBLE
├─ home    ┐ 三层叠着，              ├─ pager(自绘)      MATCH，里面三页并排
├─ shadow  │ 谁盖谁靠 z-order        │   ├─ 首页(0)
├─ settings┘                        │   ├─ 设置(1)
├─ about                            │   └─ 关于(2)
└─ navbar(底栏)                     └─ navbar(底栏)      常驻，投屏页整块隐藏
```

新增 `Pager.kt`（约 250 行）：**自绘横向翻页容器**。这个包没有 Gradle、
没有 androidx 依赖（build.sh 是 kotlinc + d8 直接出包），引不进 ViewPager2，
所以只做它最核心的那部分：

| 能力 | 实现 |
| --- | --- |
| 三页并排 | `onMeasure` 按容器尺寸 EXACTLY 量每个子视图；`onLayout` 把第 i 个摆到 `i×宽` |
| 跟手拖 | `onInterceptTouchEvent` 方向判定（横移超 slop **且大于**竖移才抢，判给竖滚就再不翻案）；`scrollTo(起点 − dx)` |
| 甩动 | `VelocityTracker`，超过 `scaledMinimumFlingVelocity` 按速度方向翻页，否则吸附到最近一页 |
| 落页 | `animateTo()`：260ms `PathInterpolator(.2,0,0,1)`，**点击 / 甩动 / 返回确认三条路共用** |
| 预测式返回 | `backProgress(p)` 直接把进度写成 scrollX；`settleBack()` 反悔弹回（规范 R2.13） |
| 旋转 | `onSizeChanged` 按新页宽重排 scrollX |

`ValueAnimator` 的结束回调自己补了一个 `doOnEnd` —— framework 没有
`withEndAction`，而且必须区分「正常结束」和「被 cancel」（cancel 之后系统也会调
一次 `onAnimationEnd`，不区分会把错误页码报出去）。

**层叠返回整套删除**：`enterAnimation` / `setUnderLayerPushed` / `beginBackSwipe` /
`progressBackSwipe` / `endBackSwipe` / `leaveSub` / `fadeSwipeRound` / `resetSwipeLook` /
`underRestX` / `underBackLayer` / `backSwipeLayer` / `swipeOutline` / `underShadow`，
以及 `CARD_ROUND_DP` / `CARD_SHRINK` / `CARD_TRAVEL` / `CARD_LIFT_DP` / `UNDER_TRAVEL` /
`SHADOW_DIM` / `ENTER_MS` 七个常量。它本来是为了解决「页压页」的层级问题，
而 tab 就是平级的 —— 再留着就是两层动画语言并存。

返回的分流（`handleBack`）：

```
日志面板开着 → 关面板
投屏页       → 弹「重连 / 首页 / 退出」（保留 4% 缩放 + 6% 位移的小幅跟手）
设置 / 关于  → pager.animateTo(0)，与点底栏「首页」同一条曲线
首页         → quit()（36+ 由系统播预测式返回动画，PRIORITY_SYSTEM_NAVIGATION_OBSERVER）
```

### 36.2 底栏：暗色未选中图标看不清

**根因不是颜色，是结构**：图标被 `addView` 进了指示器（`ind`），而未选中时
指示器是 `INVISIBLE` —— INVISIBLE 不测量不绘制，**子视图跟着一起消失**。
于是未选中项只剩一颗标签，暗色底下栏看起来就是「三个标签 + 一颗图标」。

修法：指示器与图标改成**兄弟层**（`slot` FrameLayout 里并排绝对居中），
图标常驻，药丸只管自己的底色。选中色同时按 M3 规范归位：

| | 1.38 | 1.39（M3 §2.1） |
| --- | --- | --- |
| 选中图标 | primary | **onSecondaryContainer**（它压在 secondaryContainer 药丸上） |
| 选中标签 | primary | **onSurface** |
| 未选中图标 / 标签 | onSurfaceVariant | onSurfaceVariant（#C3C6D6 压 #20232D，对比度 9.2:1） |

### 36.3 配色：Material Theme Builder 从种子色生成

按规范 R1.10（色调板必须从种子色生成，不允许手挑色调），用官方
`material-color-utilities`（pip 安装，Material Theme Builder 的同款算法）
以 **种子色 #0B57D0**（车联场景的 Azure 蓝）+ **TONAL_SPOT** 风格
（M3 默认）生成亮 / 暗两套完整方案。动态取色（Material You，Android 12+）
仍是默认，这套静态色板兜底（R1.1 / R1.11）。

| 角色 | 亮（tone 40 起） | 暗（tone 80 起） |
| --- | --- | --- |
| surface | #FAF8FF | #10131C |
| surface-container | #E9EAF8 | #20232D |
| primary | #0042A6 | #B2C5FF |
| on-primary | #FFFFFF | #002059 |
| primary-container | #5D8DFF | #0063EF |
| secondary-container | #8F8EB4 | #69698D |
| on-surface | #181B25 | #ECEDFB |
| on-surface-variant | #434654 | #C3C6D6 |
| outline / variant | #616472 / #8E91A0 | #979AAA / #686C7A |
| error | #98000A | #FFB4AB |
| success（自定义） | #0B6D3E / 容器 #9EF5BA | #83D89F / 容器 #00522C |
| warning（自定义） | #8B5000 / 容器 #FFDCBE | #FFB871 / 容器 #6A3C00 |

对比度体检（脚本实测）：暗色 onSurface/surface = 15.97、onSurfaceVariant/
surfaceContainer = 9.23、onSecondaryContainer/secondaryContainer = 5.24；
亮色对应 16.31 / 7.84 /（按同法达标）。状态层（8% / 12%）也按新色板的
on-surface / primary 重新算，不再是写死的白。

### 36.4 删除「恢复所有提示」

关于页排障分组只留「运行日志」。「恢复全部提示」删掉 —— 设置页的三颗
「允许…提示」开关本来就是它的逐项版本，同一个能力不需要两个入口。
`AboutScreen.Actions.onResetHints` / `DbgActivity.resetHints()` / `refreshAbout()` 一并删除。

### 36.5 实机验收

```
① 三页左右滑动：跟手 1:1，甩动翻页，慢拖吸附最近一页
② 竖滚不被抢：页面里的 ScrollView 正常上下滚（方向判定只给横移）
③ 点底栏与滑动是同一动画：同 260ms、同曲线
④ 暗色底栏：三个图标都在，未选中是描边 + onSurfaceVariant
⑤ 返回（设置/关于）：滑回首页，和点「首页」一模一样；反悔弹回
⑥ 返回（投屏页）：小幅跟手 + 「重连 / 首页 / 退出」弹窗
⑦ 首页返回：仍是系统预测式返回动画
⑧ 亮/暗两套色板：切换主题后整套重算，无残色
⑨ 投屏页：底栏隐藏、画面吃满整屏；回来 HUD 不错位
```

---

## 37. 1.40：四条实机反馈修复

1.39 装真机后收回四条反馈，全部落在这一章。没有新功能，四个都是
「看起来对、用起来错」的账。

### 37.1 横屏点一下调试按钮，HUD 跑到左侧中间

根因是 `syncTopArea()` 的 clash 判据：

```
旧：clash = HUD宽 + 按钮块宽 + 12dp > 顶栏宽  →  撞了就整体下移
```

横屏顶栏 800+dp、按钮块限宽 420dp，本该并排放得下。但 HUD 的宽度是
**跟着文字长的** —— 点一下按钮，参数刷新一次，最长行（分辨率 / 帧率 /
键位）能顶到近 700dp —— 于是这一次点击就把 clash 判成真，HUD 被
`translationY` 挪到按钮块下面（约 92dp），正是「左侧中间」。

按宽度分流（`area.width >= dp(600)` 算横屏）：

```
横屏：HUD 限宽 = 顶栏宽 - 按钮块宽 - 12dp，放不下就折行，永远并排、不下移
竖屏：维持旧行为 —— 按钮块折成多行横跨整行，HUD 退到按钮块下面
       （那是参数，按钮点得到才是硬要求）
```

### 37.2 底栏药丸跟着翻页平移

1.39 的选中态是「落定后 visibility 硬切」，滑动途中底栏是死的。
1.40 把 Pager 的滚动位置引出给底栏：

```
Pager.onScrollChanged → onPageScrolled(pos: Float)   // 单位：页，浮点
NavBar.scrollTo(pos)                                 // 三颗药丸 translationX = (pos-i)*页宽
NavBar.select(i)                                     // 落定时把没选中的收成 alpha 0
```

三颗药丸全是同一个 `secondaryContainer`，**重叠区域同色、看不出缝** ——
视觉上就是一颗药丸从一页中心滑到另一页中心，alpha 全程 1 不参与插值。
（所以 `select()` 里不能再靠 `INVISIBLE` 切显隐：INVISIBLE 连测量带绘制
一起省，跟手平移根本出不来 —— 这正是 1.38 底栏图标的同一个坑。）

三条路共用这一套：手指拖（scrollTo 逐帧）、点底栏（`animateTo` 每帧
scrollTo）、返回滑回首页（`backProgress` 写 scrollX）—— 所以点一下底栏
看到的也是同一条平移动画，不是另写的一套。

### 37.3 投屏页返回去掉跟手动画

1.39 投屏页返回有跟手缩放（`beginCastBack / progressCastBack / endCastBack`，
缩 4% + 右移 6%）。但这次返回的产物是「重连 / 首页 / 退出」菜单 ——
菜单本身就是反馈，手势期间缩放画面纯属多余（用户原话：「因为有选择
菜单」）。整套删除，松手直接弹菜单；子页的跟手（pager 挪动）保留，
那是真的在换页。

### 37.4 首页侧滑返回桌面，不再断开 CarLife

1.34~1.39 首页返回挂 `PRIORITY_SYSTEM_NAVIGATION_OBSERVER`：系统播
back-to-home 动画、**然后 finish Activity** → `onDestroy` → `link.stop()`
→ CarLife 断开。观察器不消费事件，拦不住这个 finish；而用户从首页
侧滑返回桌面只是「想回桌面」—— 按 Home 键明明不断，两条路行为不一致。

```
旧：首页返回 → observer → 系统动画 → finish → onDestroy → 断链
新：首页返回 → 消费型回调 → moveTaskToBack(true) → 回桌面，链路原样活着
```

`moveTaskToBack` 和按 Home 键是同一条路：`onPause` 只压视频 ack、
`onStop` 什么都不做，socket 原样活着；从桌面点图标回来直接接着用。
`linkWanted` 保持 true，万一后台里对端把会话收了，回前台时
`openCarPlusIfIdle()` 会补拉 Car+。系统照样播 home 转场动画。

「退出应用」只剩投屏页返回菜单里那一个入口（`quit()`，先礼貌半关再
`finishAndRemoveTask`）。observer 相关字段与函数一并删除。

### 37.5 实机验收

```
① 横屏调试模式：连点任意按钮（解码/显示/重连/测音…），HUD 钉在左上不动
② 竖屏调试模式：HUD 仍让到按钮块下方，参数完整
③ 左右滑页：底栏药丸跟手平移；点底栏：同一条平移动画
④ 投屏页返回：画面不动，松手弹「重连 / 首页 / 退出」
⑤ 首页侧滑返回桌面：有转场动画，回桌面后链路不断（日志无 Disconnect）
⑥ 从桌面点图标回来：直接接着用，不重新拉起 Car+（链路还活着）
⑦ 真退出：投屏页 → 返回 → 「退出」，礼貌断开后任务卡消失
⑧ 设置/关于返回：仍是 pager 跟手滑回首页，反悔弹回
```

---

## 38. 1.41：五条实机反馈修复

1.40 装真机后收回五条反馈。除第一条是布局方向，其余四条都在
「返回 / 底栏 / 断链」这三根弦上。

### 38.1 竖屏调试：参数在上，按钮在下

竖屏（约 360dp）按钮块折成多行、横跨整行，一定压到 HUD。1.41 以前的让位
方向是 **HUD 下移**（参数让按钮），用户要的是反过来：

```
旧：HUD translationY 挪到按钮块下面 —— 视觉「按钮在上、参数在下」
新：HUD 钉死第一行，按钮块 topMargin 退到 HUD 下面 —— 「参数在上、按钮在下」
```

参数是给人读的，就该在视线第一落点；按钮下移后照样点得到。
让位走 **topMargin** 而不是 translationY：margin 是布局的一部分，
FlowRow 的热区放大（touchExpandX/Y）按子 View 实际位置算，不认位移 ——
用 translationY 挪按钮块，热区会停在原地，点下去会错位。

### 38.2 底栏药丸：从「每 item 一颗」改成「共享一颗」

1.40 的药丸是每个 item 里塞一颗、滑动时三颗各挪各的。问题：药丸滑到两个
item 中间时，**目标 item 的图标是后绘制的兄弟子树，会把药丸盖住**
（用户报「中间时会被遮挡」）—— ViewGroup 按 child 顺序绘制，
translationX 挪不出这个顺序。

```
旧：navbar(LinearLayout) → item[i](slot[ind_i, icon_i], label_i)
新：navbar(FrameLayout)  → row(item[i](slot[icon_i], label_i))
                        → indicator（最后 addView，绘制压所有图标之上）
```

indicator 默认居中（= 中间 item 中心），滑动时只改 translationX：
`(pos - 中项下标) × item宽`。一个 View 天然连续，没有重叠缝；
最后绘制，途中谁也盖不住它。select() 只切图标 / 标签颜色，
药丸位置归 scrollTo 管（首次摆位也走它）。

### 38.3 返回回调按「跟不跟手」拆成两条

用户报「上次只取消了全屏返回首页的跟手，没取消首页返回桌面的」。
1.40 把所有页面合成一条 `OnBackAnimationCallback`，首页 / 投屏页的
onBackProgressed 里是空操作 —— 按 Android 规范系统确实不再动窗口，
但**个别 ROM 对「注册了动画回调却不画」有兜底**，会补播默认跟手。

```
设置/关于 → 动画回调：progress 喂 pager，页面跟手挪（规范 R2.13）
其余一切  → 普通回调：连 progress 事件都不派发，跟手在系统侧没有载体
```

首页 moveTaskToBack 回桌面、投屏页松手弹菜单、面板盖着时关面板，
全部落在普通回调上。投屏页的 beginCastBack/progressCastBack/endCastBack
早在 1.40 删除，这里把最后一条可能触发跟手的路也堵死。

### 38.4 链路提升到进程级：Activity 没了也不断

用户报「首页返回桌面还是会断联」。moveTaskToBack 本身不断链，但链路是
**Activity 实例字段**，onCreate 新建、onDestroy 无条件 stop —— 个别 ROM
在返回桌面时顺手 finish Activity（或系统杀后台），CarLife 照断。

```
onCreate：sharedLink 有活的就接盘（七条通道、会话状态原样继承），没有才新建
onDestroy：quitting（用户点了「退出」）才 stop；否则只 setListener(null)，
           对象留在进程里，下一个 Activity 原样接着用
```

中间窗口期（躺在桌面上）链路没有 UI 消费帧，但 socket 活着；
从桌面点图标回来，新 Activity 重建 decoder / audio 并接回同一条 link。
「退出应用」仍然只有投屏页返回菜单那一个入口（quit → stop + 任务卡移除）。

### 38.5 手机分辨率的显示顺序跟随投屏方向

比例提示弹窗里「手机 1272×2772」和「投屏 1920×1080」一顺一逆并排读着乱。
getRealMetrics 给的是当前屏幕方向的原始值，竖持手机就是高×宽。

```
landscape = videoW >= videoH
横投屏 → 手机按 宽×高 写（2772×1272）；竖投屏 → 高×宽
```

ratioText 本来按 max/min 判方向，不用动；日志同步按这个顺序输出。

### 38.6 实机验收

```
① 竖屏调试：参数在第一行，按钮块在参数下方，点击不错位（热区跟着 margin 走）
② 横屏调试：HUD 与按钮块并排；点任意按钮 HUD 不动
③ 滑页全程：药丸连续滑过两个 item 中间，不被任何图标遮挡
④ 点底栏：同一条平移动画
⑤ 首页返回桌面：手势期间窗口完全静止（无跟手、无缩放），松手回桌面不断链
⑥ 从桌面点图标回来：直接接着用，日志有 "Reusing the process-wide session"
⑦ 投屏页返回：窗口不动，松手弹「重连 / 首页 / 退出」
⑧ 比例提示：投屏 1920×1080 时手机显示 2772×1272（横排）
⑨ 真退出：投屏页 → 返回 →「退出」，礼貌断开 + 任务卡消失
```

## 39. 1.42：五条实机反馈修复 —— 返回体系重做

1.41 装真机后又收回五条，全部集中在「返回」与「底栏」两根弦上，
外加一条「日志该不该记」。这一版的根因是一个**跨了六个版本的误会**：
我们一直以为「注册自己的回调」和「系统播动画」是二选一，其实官方给过第三条路。

### 39.1 首页回桌面：`moveTaskToBackCallback` —— 官方早留好的那扇门

用户报「首页返回桌面的跟手动画还是没有」。1.34~1.39 用非消费型观察器
（`PRIORITY_SYSTEM_NAVIGATION_OBSERVER`）拿过动画，但那个回调**会 finish
Activity**（1.41 开头分析过）；1.41 改成自己的动画回调，动画彻底没了 ——
注册回调后系统不播默认动画，而我们的回调在首页又不画。

预测式返回的三档机制（官方文档确认）：

```
不注册回调            → 系统播默认返回动画 + finish Activity
注册 PRIORITY_DEFAULT → 系统动画不运行，应用必须自己画（R2.13 的 progress 插值）
注册观察器(API 36)    → 系统播动画 + finish，仅通知应用
```

三条路都堵死。直到翻 AOSP 源码才发现 Android 16（API 36）新增的
`android.window.SystemOnBackInvokedCallbacks.moveTaskToBackCallback(activity)`：

```
注册它（PRIORITY_DEFAULT）→ 系统播「退桌面」那套预测式动画，
                           然后 moveTaskToBack —— 不 finish！
```

源码注释写着「should never be invoked directly」（只能注册用），
它是 `@FlaggedApi`，flag 没开的 ROM 上调用抛异常 —— try/catch 兜住，
拿不到就走降级（我们的回调 moveTaskToBack，无动画但目的地对、链路不断）。

### 39.2 子页返回跑去桌面：ColorOS 上动态注册不生效

用户报「设置、关于的返回也是返回到桌面，而不是首页」——1.41 的按页
unregister/register 在用户机型上**没挂上**：切到设置页后 dispatcher 上
什么都没有，系统按默认处理 = finish + 回桌面。

证据链：1.40 投屏页的动画回调、1.41 首页的普通回调，**启动时注册的都有效**；
唯一需要动态注册的 home↔子页切换，恰好就是报障路径。结论：
动态注册在该 ROM 上不可靠，回调必须**启动时注册一次、永不注销**。

1.42 的返回架构（三条路的目的地都只由已注册的回调决定）：

```
启动时注册一次，永不注销：
  我们的回调（动画回调 API 34+）—— 子页 / 投屏页 / 日志面板
首页额外叠上来（随页面挂/摘，只动这一条）：
  系统回调 moveTaskToBackCallback —— 首页回桌面（跟手动画 + 不 finish）
```

同优先级后注册的是 dispatch 目标，所以首页「叠」系统回调即成为目标；
离开首页摘掉它，我们的常驻回调立刻重新成为目标。所有失败模式都收敛到
正确目的地：系统回调拿不到 → 首页降级 moveTaskToBack；摘除失败 →
补注册我们的（双保险）。`onResume` 里也补一次 sync —— 个别 ROM
会在应用切回前台时重置 dispatcher 上的开关。

### 39.3 底栏药丸垫到图标背后 + 启动摆位

1.41 为治「中间被遮挡」把药丸改成 navbar 最后一个 addView（绘制压住一切），
用户报「不遮挡了，但看不到图标了」—— ViewGroup 的绘制顺序就是 child 顺序，
压住药丸的同时也压住了图标。M3 规范的结构本来就是**图标压在指示器上**：

```
旧（1.41）：navbar → row(items...) → indicator（最后 addView，盖住图标）
新（1.42）：navbar → indicator（第一个 addView，垫在 row 背后） → row(items...)
```

另修「打开 APP 后，指示器会指到中间的设置」：药丸默认居中 = 中项中心，
而首次 select() 在 width==0 时跳过摆位。补一个 `addOnLayoutChangeListener`，
布局完成后按当前页摆一次。

### 39.4 关于页删「运行日志」，日志改成只在调试模式记录

关于页去掉「运行日志」行（排障面板统一收在设置页「调试」卡片里），
`AboutScreen.Actions` 随之清空。

用户原话：「平时只有打开调试模式才记录运行日志，否则只有应用崩溃时才记录」。
给 `AppLog` 加一道 `record` 闸，只挡 logcat 之后的全部动作
（内存环 / 落盘队列 / 界面推送），logcat 永远打（adb 排障不受影响）：

```
DbgApp.onCreate   → 读偏好最早设一次（进程内最早时机）
DbgActivity.boot  → 拿到 Prefs 后校准
setDebugMode(v)   → 开关切换时同步（打开那一刻开始记）
```

崩溃记录不走这道闸：[Crash] 自己写 last-crash.txt / stage.txt，
与调试开关无关 ——「只有崩溃才记录」由它保证。

### 39.5 实机验收

```
① 首页返回桌面：跟手预测动画（窗口跟着手指缩），松手回桌面
② 回桌面不断链：从桌面点图标回来直接接着用，日志有 "Reusing the process-wide session"
③ 设置/关于返回：页面跟手滑回首页（松手滑到底 / 反悔弹回），不到桌面
④ 投屏页返回：窗口不动，松手弹「重连 / 首页 / 退出」
⑤ 日志面板盖着时返回：只关面板，页面不动
⑥ 滑页全程：图标从药丸上掠过（M3 常态），药丸连续不被遮挡
⑦ 冷启动：药丸指在当前页（首页），不指中间的设置
⑧ 关于页：没有「运行日志」行；设置页「调试」卡片里还在
⑨ 调试关：日志面板空、落盘文件不写；adb logcat -s CarLinkMini 仍有输出
⑩ 调试开：从这一刻起记；崩溃后打开面板，崩溃报告照常置顶
```

## 40. 1.43：关于页加「关注」、应用有了自己的启动图标

两个功能需求：把抖音 / 小红书账号挂到关于页（点了能跳转），再给应用画一个
「符合功能、现代化」的图标。后者是这两个版本里唯一动 `res/` 的改动 ——
这个包从建立起就是零资源（见 build.sh），启动图标一直是系统默认块。

### 40.1 关于页「关 注」：为什么落点是搜索页

账号只有「抖音号 / 小红书号」这种短 ID。两个平台的主页深链都要平台内部的
sec_uid / user_id，短 ID 构造不出来。**搜索页是唯一拿短 ID就能定位到账号的去处**：

```
抖音     https://www.douyin.com/search/得闲聊数码      （com.ss.android.ugc.aweme）
小红书   https://www.xiaohongshu.com/search_result?keyword=得闲聊数码
                                                      （com.xingin.xhs）
```

点击先 `setPackage` 钉包名（装了就落在 App 内置页面里，不经浏览器），
没装再让系统挑浏览器。manifest 里有 QUERY_ALL_PACKAGES，包可见性不构成约束。
行内把号显示全（`得闲聊数码 · 2223882182`），搜到了也好核对是不是本人。

### 40.2 行首图标：M3Icon 加两个 kind，Ui.row 加一个参数

音符（抖音）与书（小红书）照 M3Icon 既有的 24dp 网格手画 —— 和底栏三颗
同一套笔触（圆帽圆角、filled/outlined 两态）。行首图标支持加在 `Ui.row`
的 `icon` 参数上，**位置有讲究**：

```
row(c, title, sub, value, chevron, icon = null, click = null)
                                   ↑icon 必须在 click 之前
```

`click` 几乎总是以尾部 lambda 传入，而尾部 lambda 绑的是**最后一个参数** ——
1.43 把 icon 加在 click 后面，六个调用点当场全红（lambda 塞给了 icon）。
顺序倒过来后老调用点零修改。

### 40.3 启动图标：adaptive icon，三层

应用第一次有自己的图标（之前 manifest 没声明 `android:icon`）。
minSdk 33 → adaptive icon 全量支持，不需要给老版本备 PNG 兜底：

```
res/drawable/ic_launcher_background.xml   蓝渐变底（种子色 #0B57D0 打底，左上收亮）
res/drawable/ic_launcher_foreground.xml   白色圆角小屏 + evenOdd 挖出的侧视小车 + 信号弧
res/drawable/ic_launcher_monochrome.xml   同几何单色版（主题图标层，系统重染）
res/mipmap-anydpi-v26/ic_launcher{,_round}.xml   adaptive-icon 容器
```

设计取「**车在屏中**」：白色圆角方块是那块小屏（车机的画面落在本机屏幕上），
屏上挖一辆侧视小车，右上角两道同心弧是信号 —— 车联小屏四个字都在图里。
两个实现细节：

- **小车（含两个轮拱）必须画成一条子路径**：轮拱直接长在底边上（底边走到
  轮位时起一道向上的半圆弧）。早期用圆做 evenOdd 孔，圆的下半截浮在车身外，
  平白多出两个白疙瘩。
- **图形收在中心 66dp 安全区**（108 画布的 32..76，四边各留 11），
  只有信号弧探到右上角 —— 圆形罩下被切掉的也只是一小截，主体不坏。

### 40.4 构建：aapt2 不认 `-S`

给 `aapt2 link` 加 `-S res` 直接被打出用法帮助 —— **`-S` 是老 aapt 的参数**，
aapt2 的规矩是先 compile 成编译单元、link 时用 `-R` 指过去：

```
aapt2 compile --dir app/src/main/res -o build/res.zip
aapt2 link -R build/res.zip --manifest ... -o unsigned.apk ...
```

`aapt2 dump badging` 现在能读到 `application-icon-160: res/mipmap-anydpi-v26/ic_launcher.xml`，
说明图标真的挂上了。

### 40.5 实机验收

```
① 桌面图标：蓝色方砖（ColorOS 方圆形罩），白屏 + 小车 + 信号弧，小尺寸下车形仍可辨
② 主题图标：系统里开「主题图标」，本应用图标跟着变单色，不留彩色方砖
③ 关于页：「关 注」分组有两行，行首音符 / 书图标，副标题是「昵称 · 账号」
④ 点抖音行：装了抖音 → 落在抖音里搜「得闲聊数码」；没装 → 浏览器打开搜索页
⑤ 点小红书行：同理（com.xingin.xhs）
⑥ 两个 App 都没装：弹提示「没能打开××」，不闪退
⑦ 升级安装：覆盖 1.42（同包名同签名），图标从默认块变新图标
```

## 41. 1.44：七条反馈 —— 图标重画、社交主页补满、画中播放

1.43 的「搜索页落点」和「小屏外框图标」都被这一轮反馈推翻：用户直接给了三个平台的
真实主页链接，图标也从「渐变 + 外框」改成「纯色 + 无外框 + 车联播放器」。
外加两条交互改动：**返回桌面缩成画中画接着播**、**设置 / 关于侧滑直接回桌面**。

### 41.1 启动图标：纯色、去外框、收进全圆安全区

1.43 那版是「蓝渐变底 + 白色圆角小屏外框，屏里挖小车」。三条反馈逐一拆：

- **底色纯色即可** —— 背景层从三段渐变改回纯色 `#0B57D0`（MTB 种子色）。
- **不要套一圈** —— 白色小屏外框整圈去掉，小车直接压在纯色底上。
- **考虑对全圆的截取适配** —— 自适应图标 108dp 画布，圆形罩安全区是中心 66dp
  直径，即半径 33 的圆。所有内容收在以 (54,54) 为圆心、半径 33 的圆内
  （实测最远点 31.4 < 33），圆罩 / 方圆罩都切不坏主体。
- **要体现出是车联播放器** —— 新图形：侧视小车（车头朝右），**侧窗按 evenOdd
  挖成一个播放三角**，车和播放器两个意思一个图形说完；白胎蓝毂双轮压在车身
  底边上，右上角两道同心弧是信号（「联」）。

两个几何细节：

- **轮毂直接画背景蓝 #0B57D0**，叠在背景层上看起来就是镂空的 —— 比 evenOdd
  孔稳。轮子的下半截在车身外，做成孔会多出两个蓝疙瘩。
- **monochrome 层没法用蓝毂表示镂空**，轮子改成描边圆环（单色世界里一个环
  就是胎）；车身 + 播放三角仍是 evenOdd。

### 41.2 社交入口：真实主页、去 uid、补酷安

1.43 的搜索页方案是因为拿不到主页深链；这一轮用户直接把三条链接给了：

```
抖音    https://www.iesdouyin.com/share/user/MS4wLjABAAAAT1O314XZ-gbhkc5Vx_10HKTFSBfRCVyJhI9YdFaf204
小红书  https://www.xiaohongshu.com/user/profile/5ba6282c6b58b733daff0893
酷安    https://www.coolapk.com/u/423329      （新增，账号「得閒」）
```

- 抖音走 **iesdouyin 分享链**（不是 douyin.com 主页链）—— 抖音 App 对
  `douyin.com/user/...` 常常不认，分享链是官方给的、装了 App 必落 App 的形态。
- **uid 全部去掉**：副标题只留账号名（得闲聊数码 / 得闲聊数码 / 得閒），
  1.43 行内的 2223882182 / 416602104 是给搜索页核对用的，跳真实主页后没意义。
- openSocial 仍是先 `setPackage` 钉包名（酷安 `com.coolapk.market`），没装让
  系统挑浏览器；失败弹提示不闪退（1.43 的行为保留）。

### 41.3 行首图标：三家官方标志的迷你复刻

「找正确风格的图标」—— 不手拍了，照官方来。三个平台的标志都从**官方渠道
实锤**（App Store 官方图标 artworkUrl512 放大 + favicon 解码 + simple-icons
同源数据交叉验证）：

| 平台 | 官方构图 | 取色 |
|------|----------|------|
| 抖音 | 黑底 #0B0B17 + 白音符 + 青 #25F4EE 残影（左上）+ 红 #FE2C55 残影（右下） | 残影偏移照官方 App 图标量的（24 网格约 ±1.2） |
| 小红书 | 品牌红 #FF2442 方底 + 白字「小红书」 | App Store 图标放大确认就是这三个字 |
| 酷安 | 品牌绿 #12B768 方底 + 白「CA」 | 酷安 2025 年 V16 起从旧蓝底白字换成了绿底 CA |

行内版的适配：

- **抖音去掉黑底**（行内不铺满，底色跟着卡片主题走）：主音符亮色底用近黑
  `#0B0B17`、暗色底反白，青红两层残影不动 —— 残影只在音符外沿露一道边，
  正是官方那个「RGB 错位」的效果。残影顺序不能反：先青后红，主音符最后盖上。
- **小红书 / 酷安亮暗同一色** —— 红方块、绿方块在白卡片和深卡片上都跳，
  不用分；字用系统粗体缩到 6.6sp / 11sp，方块本身才是识别点。

### 41.4 实现：M3Icon 三个 kind + 自写 SVG 路径解析器

```
M3Icon.DOUYIN / XIAOHONGSHU / COOLAPK = 4 / 5 / 6     （1.43 的 MUSIC / BOOK 删除）
brandBox(色)   24 网格铺满的圆角方（r=5.5），小红书 / 酷安共用
text Paint     DEFAULT_BOLD + CENTER，baseline = 12 - (ascent+descent)/2
DOUYIN_NOTE    官方 pathData 常量（simple-icons 同源，抖音 / TikTok 共用一个字形）
```

这个包没有 Gradle / androidx，拿不到 `androidx.core.graphics.PathParser`，
`android.util.PathParser` 又是隐藏 API —— **自己写了一个一百行的解析器**
（`SvgPath`）：M/L/H/V/C/S/Q/T/Z，绝对 + 相对。两个坑：

- **Q/T 和 C/S 各有各的控制点反射**：T 要反射的是 Q 的二次控制点，不能和三
  次的混用一套追踪变量（抖音音符里 S 接在 C 后、T 接在 Q 后，都出现了）。
  用两套（qCtrlX/qCtrlY/qOk 与 ctrlX/ctrlY/ctrlOk），并在 M/L/H/V/Z 处理器
  里把 qOk 一并清掉（新子路径开始时的反射控制点是脏的）。
- 不支持 A/a（抛异常）—— 用不到；解析算法先用 Python 参考实现渲染验证过。

### 41.5 返回桌面画中画：会话活着就缩成浮窗接着播

需求原话「会话活着时返回 = 缩成浮窗接着播」。manifest 加
`android:supportsPictureInPicture="true"`；configChanges 已覆盖 PiP 尺寸变化，
不重建 Activity。判定与流程：

```
castingLive() = (link?.connectedCount() ?: 0) > 0     —— 用 connectedCount 不用 videoStarted
                                                          （连上但还没出画面也算活着）

返回手势（handleBack）──┐
                       ├→ castingLive() && page != PAGE_CAST → enterPip(why)
Home 键（onUserLeaveHint）┘        否则 → 系统回调 / moveTaskToBack

enterPip：不切页，先播收缩动画（画面还是用户当前那一页）→ enterPictureInPictureMode
         比例 Rational(videoW, videoH)，没解出画面兜底 16:9
         拿不到 PiP（ROM 不开 / 参数被拒 / API<26）→ 降级 backToDesktop，目的地照样是桌面
onPictureInPictureModeChanged(true)：才切 PAGE_CAST + 藏 hud/castBar/hint（24dp 窗口放
         调试 overlay 只会糊成一片）；展开时恢复 prePipPage + applyDebugVisibility +
         applyLayerSize(force) 重算 Surface 几何
inPip 期间：applyOrientation / syncSystemBars 直接 return（横竖屏和系统栏都不折腾）
PiP 中再返回：moveTaskToBack 回桌面，会话不断
```

两个容易漏的点：

- **会话死活跳变要补挂返回回调**（自查发现的设计缺口）：连上会话后 dispatcher
  上还挂着系统回调，返回就不会进画中画。onState / onRoundEnd 里记
  `wasLive = castingLive()`，ui.post 里发现跳变就补调 `syncBackCallback()`。
- **`leavingByUs` 守卫**：onUserLeaveHint 分不清「用户按 Home」和「我们跳去
  别家 App」。openSocial 置位、onResume/onPause 清除 —— 点「关注」行打开
  抖音不算回桌面，不缩窗。

### 41.6 设置 / 关于侧滑直接回桌面（推翻 1.42 的分流）

1.42 的设计是「子页跟手滑回首页、首页才回桌面」。这一轮反馈要求设置页 / 关于页
**侧滑也直接返回桌面**。路由表重排：

```
syncBackCallback: want = (!castingLive() && page != PAGE_CAST && !logPanelOpen()) ? 2 : 1
                  └ 2 = 系统回调 moveTaskToBackCallback 挂上当 dispatch 目标
                    1 = 只有我们的回调（会话活着 → 画中画；投屏页 → 菜单；日志面板 → 关面板）
```

- **没会话的首页 / 设置 / 关于** → 系统 `moveTaskToBackCallback`（API 36+）：
  预测式返回动画 + moveTaskToBack，**不 finish**（1.41 的教训：finish 会走
  onDestroy 断掉 CarLife）。拿不到系统回调（API<36 / flag 没开）降级
  moveTaskToBack，目的地照样对。
- **投屏页保留「重连 / 首页 / 退出」菜单** —— 非调试模式下投屏页一个按钮都
  没有，菜单是唯一出口，不进画中画。

ColorOS 上按页动态注册回调不生效（1.41 事故），所以我们的回调仍是**启动时
注册一次、永不注销**，动态只动系统回调那条；同优先级下后注册的才是 dispatch
目标，摘除失败时补注册可救回。

### 41.7 构建与实机验收

build.sh：VCODE 47 / VNAME 1.44-1326。check.sh 编译通过（108 classes）、
build-test.sh 266 项全过（纯逻辑类，UI / 资源改动不影响）。aapt badging 读到
`res/mipmap-anydpi-v26/ic_launcher.xml`，xmltree 确认
`supportsPictureInPicture=true`，dexdump 确认 `SvgPath` /
`enterPictureInPictureMode(PictureInPictureParams)` / `onUserLeaveHint` 均在包内。

```
① 桌面图标：纯色蓝底（无外框），侧视小车 + 播放三角侧窗 + 双轮 + 信号弧；
   圆罩 / 方圆罩 / 主题图标三种形态下主体完整（最远点 31.4 < 安全区 33）
② 关于页「关 注」三行：抖音（音符带青红残影）/ 小红书（红方）/ 酷安（绿方 CA），
   副标题只有账号名，无 uid
③ 点三行：分别落抖音 / 小红书 / 酷安 App 内置主页；没装走浏览器打开同链
④ 会话活着时返回：收缩动画 → 右下角画中画浮窗（跟着画面比例），接着播
⑤ 浮窗中点「×」或再返回：回桌面，会话不断；点浮窗展开：回到离开前的页面
⑥ 没会话时设置页 / 关于页侧滑：直接回桌面（系统预测式动画，不 finish）
⑦ 投屏页返回：仍弹「重连 / 首页 / 退出」，不进画中画
⑧ 点「关注」跳抖音后按 Home：正常回桌面，不缩窗（leavingByUs 守卫）
```

## 42. 1.45：六条反馈 —— 设置去重、分辨率顺序、统一图标、抖音短链修好

这一轮的开头是用户报的状态「已经连接上，首页显示已连接，正在等第一帧画面」——
看起来正常，但它暴露出一个**滞后显示**：第一帧早就上屏了，首页那句话还挂着。
其余五条都是具体的：设置页去重、首页顺序、分辨率顺序、图标统一、抖音跳不动。

### 42.1 设置页删掉重复的三项

从 1.38 拆出「关于」页开始，设置页就带着「打开应用自动连接 / 屏幕方向 / 画面适配」
这三行，而首页也有同样三行。同一个设置两个入口，实际后果不是「方便」，是
**改完一边回另一边看着没变**（那一页没 refresh，或者用户以为改的是另一个开关）。

1.45 把它们从设置页整组删掉，只留首页一个入口：

```
设置页  外观（主题）→ 投屏（解码方式）→ 调试 → 提示
首页    状态卡 → 连 接（自动连接）→ 屏 幕（投屏画面 / 手机屏幕）→ 投 屏（方向 / 适配）
```

- `SettingsScreen.Actions` 相应去掉 `onAutoConnect / onOrientation / onFit`，
  `autoRow / orientRow / fitRow` 三个字段和 `refresh()` 里的三行一并删除。
- **「解码方式」留在设置页**：它是纯本机实现细节（本地解码 / media3），
  首页讲的是「连成什么样」，不该出现第三个开关。

### 42.2 首页「连 接」前移到「屏 幕」之前

上一条的连带：三项里最常动的「自动连接」在首页原本是**第三组、页面最底下**。
删掉设置页那行之后它就是唯一入口，藏在页尾等于藏起来。

移到「屏 幕」之前 —— 因为它回答的是「要不要连」，而下面两块讲的是「连成什么样」。
现在的顺序正好是用户的操作顺序：看状态 → 点按钮 → 决定要不要自动连 → 看分辨率 → 调方向。

### 42.3 未连接时分辨率的宽高顺序

断开之后首页回到竖屏，`screenSize()` 报的是 `1264×2780`（竖着），而上面那行
「投屏画面」是上次的 `1920×1080`（横着）。两行并排，一个竖一个横，看着像两台
不同的设备 —— 明明说的是同一块屏。

修法是把「手机屏幕」的宽高**摆成和上次投屏同一个序**（数值不变，只换写的顺序）：

```kotlin
val lw = prefs?.lastCastW() ?: 0
val lh = prefs?.lastCastH() ?: 0
if (lw > 0 && lh > 0 && (lw > lh) != (w > h)) {          // 横竖不一致就换序
    val t = w; w = h; h = t
}
```

- 未连接（竖屏）：`1264×2780` → 显示 **2780×1264 · 20:9**，和上次的 `1920×1080 · 16:9` 同向。
- 已连接（横屏）：`screenSize()` 本来就是 `2780×1264`，这段等于不做事。
- 没有上次记录（首次安装）：不换 —— 没参照就不该瞎猜。
- `ratioText` 本身取 `max/min`，比例字符串不受顺序影响。

### 42.4 「正在等第一帧画面」不再说谎

`refreshHome()` 只在状态变化时跑，帧数涨了不会触发它。于是「已连接 → 进投屏 →
返回首页」这条路上，那句话会一直挂着，而画面其实已经跑了几分钟。

```kotlin
val framed = renderedTotal() > 0                     // 两个引擎的已上屏帧数之和
"已连接" + when {
    !framed                 -> "正在等第一帧画面"
    videoW > 0 && videoH > 0 -> "画面已就绪 · 1920×1080"
    else                     -> "画面已就绪"
}
```

`renderedTotal()` 是现成的（本地解码 + media3 两路相加，切换引擎时不互相抵消），
不用新加状态位。

### 42.5 社交图标改成同一套（Arcticons）

1.44 的行首图标是「三家官方标志的迷你复刻」—— 一枚彩色实心、两枚色块白字。
技术上没错，视觉上一行里像三张不同来源的截图。用户的原话是
「用统一风格图标，尽量是其他人设计好的统一风格的那种」。

先找现成的统一集（自己画就不叫「别人设计好的」了）：

| 来源 | 结果 |
|------|------|
| Remix Icon / Material Symbols | 只有 tiktok，没有小红书 / 酷安 |
| iconfont 检索 API | 需要登录态，直接挡住 |
| Iconify 聚合（`api.iconify.design`） | 逐集探测 douyin / xiaohongshu / coolapk |
| **Arcticons** | **三家全收**：`tiktok` / `xiaohongshu-rednote` / `coolapk` |

Arcticons 是开源的 Android 启动器图标集（一万五千多枚，同一套笔触），三枚都是
**48 网格线描 + `currentColor` + round cap/join** —— 正是「同一套设计语言」。
颜色不写死，直接跟行文字走（`tint`），**亮暗自动适配**，比 1.44 分档处理省事。

两个工程问题：

- **路径里有圆弧（A/a），而自写的 `SvgPath` 不支持**。不去动解析器（它现在
  稳定、有 Python 参考实现对拍过），改成**离线拆分**：`build/arcflat.py`
  把 A/a 拆成三次贝塞尔、顺手把 48 网格缩到 24 网格，产物是纯 M/L/C/Z 常量。
  校验：真弧采样点对转换后折线的最大偏差 **0.0029（48 网格）**，
  与 90° 弧单段三次贝塞尔的径向误差理论量级一致。
  （中途测到 0.045 是校验脚本自己的 off-by-one —— 密集采样漏了最后一个顶点。）
- **描边固定 1.4**（24 网格）：比底栏三颗（1.7 / 2.1）细一档。小红书的字形里
  是「小红书」三个字的线描，照底栏的粗笔画会糊成一片。

`M3Icon` 里三个 kind 合并成一条通路：

```kotlin
private val douyinPath: Path by lazy { SvgPath.build(SOCIAL_DOUYIN) }
fun drawSocial(canvas, path) { stroke.strokeWidth = 1.4f; canvas.drawPath(path, stroke) }
```

### 42.6 抖音跳转失败：短链 + App scheme 双保险

1.44 用的是 `iesdouyin.com/share/user/<sec_uid>` 长链，`setPackage("抖音")` 时打不开
（抖音不认这个 host），退回浏览器又常常只停在分享落地页 —— 用户看到的就是「跳转失败」。
用户给的形态是别人的分享链：`https://v.douyin.com/HoWf0eP3Dhc/`。

改成**按候选顺序挨个试**，第一个真起来的算数：

```kotlin
openSocial(arrayOf(DOUYIN_SCHEME, DOUYIN_URL), "com.ss.android.ugc.aweme", "抖音")

DOUYIN_SCHEME = snssdk1128://user/profile/<sec_uid>   装了抖音就直落本人主页，
                                                      不经过浏览器、也不依赖 AppLink 授权
DOUYIN_URL    = https://v.douyin.com/HoWf0eP3Dhc/     没装 App 走浏览器
```

每条候选都先带包名试一次、再不带包名试一次（系统 AppLink / 浏览器挑一个）。
1.44 是「一条 URL + 两层 catch」，现在摊平成数组 —— 加平台只要加一行。
全部失败才弹「没能打开××」，`leavingByUs` 也在这时才复位。

### 42.7 构建与实机验收

build.sh：VCODE 48 / VNAME 1.45-1523。check.sh 编译通过（108 classes）、
build-test.sh 266 项全过。aapt 读到 versionCode 48 / `ic_launcher.xml`，
xmltree 确认 `supportsPictureInPicture=true` 仍在。

```
① 设置页：只剩 外观 / 投屏（解码方式）/ 调试 / 提示 —— 没有自动连接、没有屏幕方向、
   没有画面适配
② 首页顺序：状态卡 → 连 接 → 屏 幕 → 投 屏（自动连接在屏幕信息之前）
③ 断开状态下首页两行分辨率同向：投屏画面 1920×1080 · 16:9 · 上次 /
   手机屏幕 2780×1264 · 20:9（不是竖着的 1264×2780）
④ 连上并出画面后返回首页：副标题是「画面已就绪 · 1920×1080」，不是「正在等第一帧画面」
⑤ 关于页三行图标同一套线描（同一粗细、round cap），亮暗都跟行文字同色
⑥ 点抖音：装了抖音直落主页；没装 → 浏览器打开 v.douyin.com 短链
⑦ 点小红书 / 酷安：仍然直达各自主页（这条 1.44 已经是对的，回归确认）
```


## 43. 1.46：启动图标定稿 —— C 方向 + ColorOS 17

1.44 那颗图标是「侧视小车 + 播放三角侧窗」，讲的是"车联播放器"。这一轮用户给了
现用图标（CarLife 通道那枚：蓝底 + 白 C 环 + 悬在缺口里的细青弧），要求
**在它的基础上加播放**，并从三个方向里选了 **C**，同时指出两件事：

1. **播放三角没居中**；
2. **改成 ColorOS 17 风格**。

之后又返工两轮：三角位置从"外框居中"改到用户自己挑的"重心居中"（尖头圆角回到 3.5），
材质从 ColorOS 光场渐变换成**玻璃**。下面按最终状态写，中间量的数都留着 —— 那些才是
"为什么最后是这个摆法"的依据。

### 43.1 先把原标的几何量出来

不量就没有"基础"。512px 原图做极坐标扫描（每个角度记录白色 / 青色的径向范围）：

```
白 C 环   内径 0.40 / 外径 0.66 / 跨度 250°（缺口 110°，正对右侧）
青  弧    半径 0.53~0.67 / 厚 0.14（约环厚一半）/ 跨度 100°，正悬在缺口里
配色      蓝 #348CF6 / 白 / 青 #03E3CB
```

换算到 108 网格（中心 54、安全圆半径 33）：**环中线 26.5、厚 13**。
这组数字就是后面所有版本的骨架。

顺带读出一个原本没注意的事实：原标里「C 环」和「青弧」是**两件分开的东西**，
中间有道缝，而且青弧只有环厚的一半、外缘比环还多探出一点。

这条缝一度被当成了设计机会 —— 1.46 前几版把两段平头对接，做成"接上了 = 接通了"
的一整圈。方向没错，但**代价是把原标的两个特征一起弄丢了**：右段变粗（和环一样 12），
环也不再是 C。所以最后按用户的要求退回来：右段照原标断开，而且必须比环窄。
见 43.7。

### 43.2 三角到底偏在哪

1.46 第一版按 `顶点 66 / 底边 42` 摆，以为外框就是 42~66、中心正好落在 54。
**错就错在这里：顶点坐标 ≠ 画出来的外框。** 圆角会把尖端倒掉一截。

apex 那个角是 53.1°（两条边都指向 42,42 / 42,66），倒圆 3.5 时切点沿边退
`3.5 / tan(26.57°) = 7.0`，而 Q 段的真实极值点在 `0.25·P0 + 0.5·V + 0.25·P2`
—— 比顶点还短 4.71：

```
顶点 66.00 / 底 42.00 → 真实外框 42.00 ~ 62.87
                        中心 52.43（偏左 1.57）、重心 49.92
                        左空 8.50 / 右空 11.63（环内缘半径 20.5 → 33.5 / 74.5）
```

右边空出一道、三角往左靠，就是"没对齐"的来源。改法是按**画出来的外框**居中，
用 `KEY_DX` 把整枚键右推，dx 由二分求解（`align_key.py`），不是手调：

| 尖头圆角 / 底边圆角 | dx | 真实外框 | 中心 | 左右留白 |
|---|---|---|---|---|
| 3.5 / 3.5 | 1.565 | 43.57~64.43 | 54.00 | 10.06 / 10.07 |
| 1.6 / 3.5 | 0.716 | 42.72~65.28 | 54.00 | 9.22 / 9.22 |
| 0.9 / 3.5 | 0.402 | 42.40~65.60 | 54.00 | 9.48 / 9.48 |

**但 1.46 定稿走的不是外框居中。** 试过之后用户挑的是「尖头留 3.5 + 重心居中」：

```
尖头 3.5 / 底 3.5，dx = 4.0791
真实外框 46.08 ~ 66.95（中心 56.51）、重心 54.00
左空 12.58 / 右空 7.55
```

为什么是重心居中心 —— 三角有重量，外框摆正了视觉上仍然偏左。往外框居中再往右让，
逐档 0.4 做了 5 档（54.4 / 54.8 / 55.2 / 55.6 / 56.0）给他挑，最后落在重心居中。
这是能接受的上限：再往右右空就跌破 7，三角会贴上环的内缘。

尖头也回到 3.5。中间试过收到 1.6（理由是"3.5 会在 53° 的角上倒掉 4.71、占宽度 22%，
钝得像被咬掉一口"），但用户看完实图还是要圆的 —— 圆角 3.5 的播放键更接近系统图标的笔触，
不像素材库里的裸三角。

量它别靠眼睛 —— `measure_key.py` 把 Q 段采样成折线，再用包围盒和鞋带公式算重心；
`align_key.py` 出一张验收页（红线是环心，黄框是真实外框，还带一根能拖的滑杆）；
`pick5.py` 出五档横移候选（可点击选中）。

### 43.3 玻璃材质怎么做

先查了两代 ColorOS 的说法，不靠印象：

| 版本 | 关键词 | 对图标意味着什么 |
|------|--------|------------------|
| ColorOS 16 | 光场设计 | 扁平基础上加材质与光：渐变、光晕、层次，但不做极限拟物 |
| ColorOS 17 | 流体设计 / 凝光视效 / 光感描边 | 全域液态与磨砂玻璃、统一大圆角，**给所有桌面图标加一层柔光轮廓** |

"磨砂玻璃"正好和 17 的语言对上，所以 1.46 定稿把材质从"光场渐变"换成了玻璃。

玻璃分三段搭，全部用 vector 能画的东西（**vector 没有模糊，没有 filter**）：

```
背景层（ic_launcher_background）
① 色场：对角渐变 #4E9CFA → #0F4FC6 + 底部压深 #0A2E7A
② 三团光：左上冷白 #D6ECFF（r=26，收到角落）、右上青 #66E8FF、底部回弹 #9AD2FF
③ 玻璃片：72dp squircle 盖一层白（顶 9% / 中 1.5% / 底 6.5%）
④ 表面反光：上半部一道垂直淡出到 0 的白（顶 11%），玻璃拟态最认得出的一笔
⑤ 迎光边：squircle 边线，顶 44% → 腰 4% → 底 12%
⑥ 光感描边：贴边 10% 白（ColorOS 17 给所有桌面图标加的那层）

前景层（ic_launcher_foreground）
⑦ 投影：整组下落 1.5 的 15% 深蓝（青弧单独一条，下落 1.2 / 13%）
⑧ 白 C 环主体：250° 弧 + 对角渐变到 #DAE9F9，**alpha 0.94**（让底下的蓝透 6%）
⑨ 透射：环上再叠一层蓝渐变（11% / 9% / 13%），方向和背景一致
⑩ 高光带：24 段圆弧，贴环外侧转折处（r+3.1），1.6 宽，alpha 按 sin^1.45 连续变化
⑪ 青弧：100° 细弧（厚 6.5，中线 30.0），青渐变 #5CF6E2 → #00BFAB
⑫ 青弧外侧辉光：两条比弧外缘更靠外的细弧（2.6 / 1.2 宽），只向外发
⑬ 外缘明暗线：只走白段，上半留白、下半压深蓝（玻璃管背光那一侧）
⑭ 键：白 → #CFE6FB 对角渐变，不加描边
```

三个关键判断：

- **玻璃片放背景层，不放前景。** 自适应图标的前景会跟桌面滑动做视差，玻璃片要是进了
  前景，滑一下就跟着跑，玻璃从色场上滑开了。前景只留环和键。
- **白环上叠加白高光是无效的。** 一开始给环加"内缘暗线 + 外缘亮线 + 环孔溢光 + 高光带"，
  结果环里套出两个环中环。白上加白什么都看不出来，**立体感只能靠暗**。
- **环的 alpha 不能低于 0.9。** 0.94 是"冰白"和"纸白"的分界；再低小尺寸会糊进背景。

另外整组图形收 **0.88**，占 72dp 可见区的 **79%**。1.44 那版顶到 96%，
ColorOS 的罩形要留呼吸。

### 43.4 十个坑（都栽过一次）

**① 预览必须按 72dp 裁，不是 108。**
自适应图标是 108 画布、**中间 72 可见**、四周 18 是 bleed。第一版预览按 108 全画布
加 CSS 圆角，结果"光感描边"看起来像悬在里面的一个方框 —— 因为描边画在 18~90 的
squircle 上，而预览的罩是 108 的。改成 `viewBox="18 18 72 72"` 之后，描边正好贴边。

**② 两段弧平头对接会留一道浅色接缝。**
白 250° + 青 110° 两段弧各自抗锯齿，接缝处两条半透明边叠起来比环本身浅一档。
彩色层不明显，**单色层（同一个黑）一眼就能看到像被划了两刀**。
当时的解法是整圈用**一条闭合路径**（结尾 `Z` 让首尾变成 linejoin）打底、青段盖上去。
后来右段改回断开（43.7），整圈打底也就不用了 —— 但那道"接缝比环浅"的现象是真的，
它解释了一个更普遍的问题：**同色两块拼在一起，接缝永远比本体浅，只有整体一条路径才对。**

**③ vector 画不了模糊，光效得用手法换。**
凝光扩散是"两层低透明度描边贴着环叠出来"，投影是"同一组路径偏移 + 透明度"。
硬边缘在 60px 以下看不出来，48 以上反而比真模糊更利落。

**④ 凝光描边不能比环宽太多。**
一开始用 26 / 18 宽（环厚只有 12），结果**向外溢到环外 44px、向内漏进环心**，
蓝底上多出一道直边和一片绿雾，看着像"环心被切了一刀"。玻璃版收到 15 / 13.2。

**⑤ 量外框时，直边要先走到切点再画 Q。**
`measure_key.rtri_pts` 第一版漏了"从上一角的 leave 直走到本角的 enter"这一步，
直接从 leave 起算 Q 的控制点起点 —— 顶点那段 Q 被算短 1.6，于是第一版结论
（外框到 61.29、偏左 2.35）也是错的。修正后是 62.87 / 1.57。**诊断工具自己也会错。**

**⑥ 玻璃片必须放背景层。**
自适应图标的前景层会跟桌面滑动做视差（±10dp 级别）。玻璃片一开始画在前景，
滑动时它跟着跑，色场留在原地 —— 玻璃从底上滑开了。挪进 background 之后稳定。

**⑦ 白环加"亮"是没用的，还会加成环中环。**
环上曾经同时有：外缘亮线 + 内缘暗线 + 环孔溢光 + 高光带。白上加白看不出层次，
四条线各自在环边画出一个小圈，远看像三层甜甜圈。**立体感只能靠暗**：外缘上半留白、
下半压深蓝，一条线管两个方向；再把其余三条删掉。

**⑧ 整圈描边会做成"相框"。**
玻璃片的边缘本来用 1.6 外描边 + 2.6 内壁，两个同心圆角方框套在图标里，
像装了个相框，玻璃感全没了。改成只有上半一道迎光边（顶 44% → 腰 4% → 底 12%）。

**⑨ 高光带的两个端点会露馅。**
- 一条整弧用 butt cap 收尾，两端是**两刀硬切口**，在白环上像高光带被人剪断了一截。
- 改成 5 段（0.10 / 0.44 / 0.68 / 0.44 / 0.10）之后变成**一串亮度不同的白块**。
- 正解是 24 段 + `alpha = 0.72 · sin(πt)^1.45` 连续变化，相邻段差 ~0.07，接缝落进
  抗锯齿里看不见；指数取 1.45（不是 0.75）是为了让两端真正归零，否则首段还有 14% 的白，
  留下一个小端头。

**⑩ 表面反光带的渐变要在边界归零。**
反光带是 `top_band(42)`（squircle 从 18 到 42 那一段）。第一版渐变是斜的
（18,18 → 52,46），到 y=42 的边界上 alpha 还剩 60%，带子被**硬切了一刀**。
渐变方向必须垂直于边界（18,18 → 18,42），这样才收得到 0。

### 43.5 一份几何，两处产出

`icon-directions-1.46/gen_coloros.py` 一次算出几何，同时写：

```
icon-directions-1.46/c-coloros.svg                        预览母版（带 defs 渐变）
app/src/main/res/drawable/ic_launcher_background.xml     底：渐变 + 柔光 + 描边
app/src/main/res/drawable/ic_launcher_foreground.xml     图形：白 C 环 + 细青弧 + 键 + 光效
app/src/main/res/drawable/ic_launcher_monochrome.xml     单色：两条弧（12 / 6.5）+ 键
```

配套的验收工具（都在 `icon-directions-1.46/`）：

```
measure_key.py    量 Q 段采样后的真实外框 / 重心，二分求 dx
align_key.py      → key-align.html   红=环心 54，黄=真实外框，四档横移 + 三档尖头 + 滑杆
pick5.py          → pick5.html       五档横移候选（54.4~56.0），可点击选中
render_icon.py    → icon-512.png / icon-1024.png（透明四角）/ icon-sheet.png（浅+深桌面 × 五档尺寸）
```

好处是预览和装机永远是同一份 —— 不会出现"预览好看、装上不一样"。
色值只在脚本顶部定义一次（`BG_A` / `BG_B` / `CYAN_TOP` / `GLASS` …），改一行两边都变。

脚本内部用的是**图层描述 + 双渲染器**：`bg_layers()` / `fg_layers()` 返回一串图层
（fill / stroke + 纯色或渐变 + alpha + translate），`render_svg()` 和 `render_xml()`
各吐一份。这样 SVG 预览和 Android vector 不可能漂 —— 只有一处几何、一处色值。

**坑**：`render_icon.py` 早先调 `align_key.icon(dx)` 渲染，而那个函数默认圆角还是 3.5，
于是渲出来的图一直是钝尖、怎么量都对不上 —— 最终产物只准从 `gen_coloros.build_svg()`
出，别在半路自己重新拼一遍。

### 43.6 构建与实机验收

1.46 定稿（玻璃版）**只更新了三个 drawable，还没有出 APK** —— 用户要求"先给图标，
满意再生成 APP"。资源已用 aapt2 单独验过：

```
aapt2 compile --dir app/src/main/res -o /tmp/res.zip   → exit 0
```

渐变用的是 `<gradient>` 的 `<item offset/color>` 写法（不是 startColor/centerColor/endColor），
因为环主体有 4 个 stop、反光带需要精确 offset。aapt2 认这套，link 之后会额外生成
`$ic_launcher_background__0.xml` / `$ic_launcher_foreground__0.xml` —— 那是它为
「矢量渐变」打的 API 24+ 变体。

出包时 build.sh：VCODE 49 / VNAME 1.46-HHMM。实机看这七条：

```
① 图标是"一块蓝玻璃"，不是平涂蓝：左上有一团光，底部更深
② 玻璃表面有一道反光：图标上半部往下淡出的一道白
③ 环像玻璃管：左上偏白、右下偏冷，环的外缘有一道细高光
④ 右段青弧**是断开的**：两端各留 5° 的蓝缝，而且只有白环一半粗（6.5 vs 12）
⑤ 播放键外框 46.08~66.95（中心 56.51），重心压在环心 —— 左空明显比右空大
⑥ 图标四角有明显留白（图形占 79%），边缘有一道很淡的柔光轮廓（贴边，不是内缩的框）
⑦ 开「主题图标」：变成单色 C 环 + 细青弧 + 键，还是断的，没有彩色方砖
```

第 ④ 条是 1.46 最后一轮返工的重点：右段照原标**断开**、并且**窄一半**。

第 ⑤ 条是最容易被当成 bug 的：三角**看着偏右**是对的。外框中心 56.51，
但重心在 54 —— 播放键的三角形左边是底边、右面是尖，同样的外框位置，重心天然偏左，
所以必须整体往右让，视觉上才正。

### 43.7 右段退回原标：断开、并且窄一半

装上 1.46 之后用户提了一条：**"右侧那一段跟原来的 CarLife 图标保持一致，做成断开的，
整个弧的比例也做成跟原图一致，右侧的偏窄。"**

这句话把前几版的一个判断推翻了。之前把白 C 环 250° 和右段 110° 平头对接成整圈，
理由是"接上了 = 接通了"，画面也更完整。但它同时改掉了原标的两个特征：

| | 原标 | 接成整圈那版 | 现在 |
|---|---|---|---|
| 右段厚度 | 0.140（环厚 0.260 的 54%） | 12（= 环厚） | **6.5（= 环厚 54%）** |
| 右段跨度 | 100°（缺口 110°） | 110°（填满缺口） | **100°** |
| 与环的关系 | 悬在缺口里，两端各留 5° | 无缝，同一圈 | **两端各留 5°** |
| 外缘 | 0.675（比环的 0.66 多探出一点） | 与环齐平 | **33.25（环比 32.5）** |

换算方式：把原标的环外径 0.66 对齐到 108 网格的 `R_OUT = 32.5`，倍率 `k = 49.24`，
于是青弧中线 `(0.535+0.675)/2 × k = 30.0`、厚度 `0.14 × k = 6.9`（取 6.5，
让厚度比 54% 和白环 12 对得上）。

断开之后有两个地方必须跟着拆：

**① 整圈打底不能用了。** `full_ring()` 是为了消掉两段弧的接缝，现在要的就是缝，
白段改回 `arc(26.5, 55, 305)` 一条 250° 弧，两端 butt（径向平切，和原标挖扇形的口子一致）。

**② 青弧的所有光效都得按它自己的尺寸重算。** 这一条踩了两个坑：

- **凝光不能用全宽描边。** 沿用环的参数（比弧宽 2.8 / 0.9）时，描边会在弧的**两侧
  各漏一条亮边**，细弧被包成"白边青条"，和原标那种干净的细弧完全两回事。改成
  **只向外发**：垫两条半径 33.55 的细弧（2.6 / 1.2 宽），弧本体把内侧盖掉，
  露出来的只有外面那一线。
- **高光要按弧宽的比例收。** 原来给环用的"切面高光"是 1.25 宽 / 60% 白，套在 6.5 宽
  的弧上等于一条横贯弧面的白带 —— 沿中线采样能直接读到 `#91EEE3`（青底被刷白）。
  收到 0.9 / 26% 才只剩下一点管道感。

顺带做了张 `compare_orig.py` → `compare.png` 的对照页：左边按原标比例重画的扁平版、
中间新图标、右边两者叠加（红线是新图标的弧心线）。**叠加那一格用来验比例**——
红线要是没落在蓝弧正中，就说明半径或厚度算错了，不用靠眼睛猜。

单色层也跟着拆成两条 path（12 / 6.5 两个 strokeWidth）。合并成一条会同时丢掉
粗细对比和中间那道缝 —— 主题图标一开，图标就退化成"C 加一个点"。

### 43.8 比例全部重来：原图实测，不再目测

用户把**原图本体**发过来了（512 方块，`GX.png`），一句话："你搞错原图比例了。"
对着原图逐像素量完，43.7 那张表里的数全是从截图里看出来的，三处都不对：

| | 1.46 那版 | 原图实测 | 差 |
|---|---|---|---|
| 环厚 / 环外径 | 0.369（12 / 32.5） | **0.3975**（67.4 / 169.7） | 环更厚、孔更小 |
| 环内 / 环外 | 0.631 | **0.6025** | 孔还要再小一点 |
| 青弧跨度 | 100° | **80.4°**（±40.2°） | 短了近 1/5 |
| 青弧与环的缝 | 5° | **10.3°** | 缝宽一倍 |
| 青弧相对位置 | 中线 30.0，外缘比环多探 0.75 | **内缘 = 环中线，外缘 = 环外缘（齐平）** | 它只占环厚的外一半 |
| 图形占位 | 79%（72 可见区） | **66.3%** | 整体小一圈 |

量法（`icon-directions-1.46/measure_ref.py`）：图心做极点，0.1 px 步长扫半径，
0.05° 步长扫角度。三条关系是原标的设计，不是巧合 ——

- 青弧**内缘半径 = 白环中线半径**（136.03 vs 135.96）
- 青弧**外缘半径 = 白环外缘半径**（169.73 vs 169.73，差 0.3%）
- 青弧厚度 = 环厚 × **0.4997**（一丝不差的一半）

换句话说：原标的右段就是"环厚的外一半"被切出来一段，所以它看着细、但绝不越出
环的外轮廓。1.46 把它当"独立的一条细弧"摆（还让它探出环外 0.75），方向就错了。

**测量的坑**：白环边缘的抗锯齿（白 ↔ 蓝 35% 混合 ≈ `#7AB4FA`）会被"青"的判据
吃掉，弧两端凭空多出 10°。青的判据必须卡 `b < 235`，否则量出来的跨度是 100° 而不是 80°。

重算到 108 网格（可见区 72、半宽 36）：

```
R_OUT  = 0.6628 × 36 = 23.86      R_IN  = R_OUT × 0.6025 = 14.38
W_RING = 9.48                     R_RING = 19.12
W_CYAN = W_RING × 0.4997 = 4.74   R_CYAN = R_OUT - W_CYAN/2 = 21.49
A_WHITE = (50.5, 309.5)           A_CYAN = (320, 400)      两端各缝 10.5°
```

`gen_coloros.py` 里不再写死任何"看着差不多"的数：`K_IN / K_CYAN_W / MARK_OF_TILE`
三个比例常量直接从 `ref-geom.json` 抄，其余全部推出来。整体一缩（32.5 → 23.86），
所有细部尺寸（投影下潜 1.5、高光带宽 1.6、外缘线 1.0、凝光 2.6/1.2）都要乘
`DS = R_OUT/32.5`，否则高光和投影会显得糊一档。播放键也跟着孔径等比（键宽 =
1.1707 × 环内半径），尖头圆角因此从 3.5 变成 2.45 —— **相对圆度不变**，形状不会走样。

**验比例的方法换成数据对齐**：新图标 512 预览正好是 72 可见区 → 512（`k = 512/72`），
于是把 `gen_coloros` 的半径直接乘 k 画在原图的副本上，线压在原图边沿上就说明比例对。
`compare_ref.py` → `compare-ref.png`，最后那张 11 项的对照表逐项列出新值 / 原图实测。

三个坑：

- **别用 HTML + Chrome 拼对照页。** 三栏图 + 表格用 flex 排，宽度一溢出就被窗口
  截掉（`1400` 的窗口装 `1432` 的内容，右边那一列直接看不见）。改成 PIL 直接算坐标，
  画布尺寸也算得准。
- **PIL 的 `arc` 角度和 SVG 反着。** PIL 0° 在 3 点、顺时针增角；SVG 是逆时针正角。
  照着 SVG 的角度写 `arc(-a1, -a2)` 会画出大半圈。单色层预览最后还是用真矢量渲。
- **`%` 又撞中文。** 模板里写 `66.3%` 后面跟着中文括号，`%` 格式化直接抛
  `unsupported format character '（'`。所有百分号都得写成 `%%`。

### 43.9 材质换成 Material 扁平，端头改圆角，并按自适应图标规范校正尺寸

用户："整体比例保持不变，边缘可以改成圆角。使用 Material 设计风格，符合自适应图标规则。"

这条把 1.46/1.47 的玻璃材质整个退役了。不是风格偏好问题 —— 自适应图标文档里有一句硬规定：
**"使用边缘清晰的图标。图层不得在图标轮廓周围有蒙版或背景阴影。"** 1.47 那套投影、凝光、
外缘亮线全部违反这条。Material 的产品图标语言本身也是"扁平、几何、纯色"，两边指向同一个做法。

现在前景层只剩三个实心形状：白 C 环、青弧、环心的播放键，纯色、无渐变、无阴影。

**① 尺寸：47.72 → 48.00dp。** 文档另一句："使用至少为 48x48 dp 的徽标。它不得超过
66x66 dp。" 原标占位 66.28% 换算过来是 47.72dp，差 0.28dp 卡在门槛下面。取 48.00dp 整
（放大 0.6%，肉眼不可见）。**比例关系一个都没动**：环内/环外 0.6025、青厚/环厚 0.4997、
缺口 101°、青弧 80.4°、两端缝 10.3° 全部照旧。

| | 1.47 | 1.48 |
|---|---|---|
| 环外径 | 23.86（47.72dp） | **24.00（48.00dp）** |
| 环内径 / 环厚 | 14.38 / 9.48 | 14.46 / 9.54 |
| 青弧中线 / 厚 | 21.49 / 4.74 | 21.62 / 4.77 |
| 材质 | 玻璃（色场 + 玻璃片 + 浮雕 9 层） | **纯色 3 层** |
| 端头 | 径向平切（原标） | **平切面 + 四角倒圆 2.48** |

**② 圆角怎么做：先试 round cap，结论是不能用。** Material 的线性图形是 round cap，直接
换上去看着最"标准"，但它会把端头变成半径 W/2 的半圆，沿切线吃掉 W/(2R) 的弧长 —— 环厚
9.54、中线 19.23 时每端 14.2°。后果是白 C 的**外缘**提前 14° 收掉，视觉上缺口从 101°
变成 129°，"比例不变"直接破功。（我先把端点按 14.2° 内缩补偿过，包围盒确实没变，但
外轮廓变了 —— 比例不是包围盒。）

改用 `sector()`：环形扇区，两端保留径向平切面，只把四个角倒圆。倒圆用 Q 近似（和播放键
同一套手法），起点切向沿圆周、终点切向沿径向，所以接缝处是 C1 连续的，看不出一刀。

半径是并排比出来的（`variants.py` → `endcap-variants.png`，五档 × 300px / 端头 3× /
48px 实机）：

| 档 | 效果 |
|---|---|
| 直角（原标） | 干净，但和 Material 的柔和感不搭 |
| 0.14 × 带宽 | 几乎看不出圆，等于没改 |
| **0.26 × 带宽（定稿）** | **端面还剩 4.58，四角明显但端头还是平的 —— 圆角矩形的收口** |
| 0.34 × 带宽 | 端面缩到 2.9，端头开始像**小旗子** |
| round cap | 半圆端头，但吃掉 14.2° 外缘，比例失守 |

还有一个细节：内外角**同半径**。Material 的角半径规矩是外角 2dp / 内角 0.5dp（4:1），
那是给实心字形的四角用的；套到 9.54 宽的笔画端头上，外角吃 2.48、内角只吃 0.24，
端头会歪成"旗子"。同半径才左右对称。

**③ 三层资源各管一件事。**

- `background`：一条纯色 path 铺满 108。**不画圆角** —— 圆角是启动器 mask 的事，
  自己画了换机器（圆罩/方圆罩/方罩）就露一圈蓝边。
- `foreground`：三个实心 path，端面倒圆已烘进 path（不是 stroke，没有 cap 概念了）。
- `monochrome`：**前景层的黑色副本**，同一份 `fg_layers()` 只换颜色。1.47 时它是手写的
  独立 path，那种写法迟早跟彩色版漂；现在形状不可能不一致。

**④ 规则自查图** `mask_check.py` → `adaptive-check.png`：像启动器那样把 108 画布整张渲出来、
从中间裁 72、再套四种罩（圆 / 方圆 / 圆角矩形 / 方），旁边一格标 72 可见区边界、66 安全圆、
48 徽标框，下面列 8 条规范逐项对照。这比嘴上说"符合规范"有用。

三个新坑：

- **CSS 里的 `%` 也会炸。** `width:100%!important` 在 `%` 格式化的模板里抛
  `unsupported format character '!'`。这类整页 HTML 干脆别用 `%`，改 `str.replace` 占位符。
- **Consolas 没有中文。** 表格里拿等宽字体渲染中文，出来一排豆腐块。
- **整页 HTML 截图会被窗口缩放。** 1360×720 的页面截出 1080×576，量出来的一切都错。
  每格单独渲一张、再用 PIL 拼版，尺寸才可控。


### 43.10 图内光影回来了，配色换成 Google 色阶

用户："根据 Google Play 图标规范，可以在图片内设计阴影和光线。配色也改得更谷歌风格。"

1.48 把光影全砍掉，依据是自适应图标文档那句「图层不得在图标轮廓周围有蒙版或背景阴影」。
这句话没错，但它管的是**图层轮廓外围** —— 整枚图标投在桌面上的影子 / 蒙版。Google **Play**
的图标规范反过来说得很明白：**「您可以在图片内设计阴影和光线。」** 两句不冲突，1.48 是我
把范围读宽了。于是这轮把光和影以"图内"的形式加回来。

**① 边界：所有光影都必须落在 108 画布以内。** 最远的一笔是图形影子，R_OUT + 1.45 =
25.45dp，离中心还不到半个画布（36dp），离 66 安全圆（33dp）也还有 7.5dp 余量。它是
"图形落在这块蓝上的影子"，不是"图标落在桌面上的影子"。

**② 背景层：不是纯色了，是"这块蓝被左上来的光洗过"。**

| 层 | 内容 | 为什么 |
|---|---|---|
| ① | Blue 600 铺满 108 | 兜底。后面几层都是半透明渐变，有一层实底才保证任何位置都没有透明像素 |
| ② | 对角 linear：Blue 500 →(0.47) Blue 600 → Blue 700 | 左上受光、右下入暗，重心就往左上走 |
| ③ | 左上 radial 光斑：Blue 100，中心 34%，r=76 | 光要**集中**，铺满就等于平涂（1.47 踩过） |
| ④ | 右下 linear：SHADOW 26% → 0 | 角落里再压一道，让图形显得浮着 |

圆角依然不画。**Play 的 512 素材必须是完整正方形**（Play 按 20% 动态加圆角），启动器那边
另有 mask —— 自己画一次，两边都会多出一圈蓝边。

**③ 前景层：图形先投影，再上渐变。**

- 影子 = 整组形状位移复制，两级：远 `1.45dp / 9.5%`、近 `0.70dp / 13.5%`，色 `#0B3D91`
  （深蓝，不是黑 —— 黑会把这套蓝压脏）。VectorDrawable 没有模糊，只能靠两层低透明度叠出
  "贴着浓、往外淡"。远层先画、近层后画，最后才是实体形状，所以影子只出现在图形外圈的
  1.45dp 里，不会落到别的实体上。
- 白 C 环走对角：`#FFFFFF → #E8F0FE(Blue 50) → #D2E3FC(Blue 100)`。白在蓝底上"变灰"会脏，
  变蓝才对 —— 这是这一层唯一需要判断的事。
- 绿弧整个落在右侧（-40°~+40°），所以走**竖直**渐变：Green A200 → A400 → A700。
- 播放键同理：纯白 → Blue 50。

配色全部取自 Google Blue 600/500/700/100/50 与 Material Green A200/A400/A700，没有一个是
"看着差不多"调的。青弧之所以换成绿：Google 自己的双色组合就是 蓝 + 白 + 绿，而 1.48 那个
青 `#00E3CB` 在 Google 蓝上既不属蓝也不属绿。顺带算了下对比度 —— 品牌绿 `#34A853` 对
`#1A73E8` 只有 1.47:1，细弧（4.77dp）会糊成一团；`#00E676` 是 2.70:1，撑得住。

**④ 影子轻重是并排比出来的**（`lighting_variants.py` → `lighting-variants.png`，四档各出
480px + 96px + 48px）：

| 档 | 480px | 48px |
|---|---|---|
| A 无影子 | 干净，但图形像贴死的 | 没区别 |
| B 淡（1.10/0.55） | 几乎看不出 | 没区别 |
| **C 当前（1.45/0.70，9.5%/13.5%）** | **能看出浮起，又不脏** | **影子基本消失，不糊** |
| D 重（1.85/0.95） | 像贴纸，白环左下有一圈明显的暗边 | 环外开始有脏边 |

**⑤ Play 的 512 素材换规矩了。** 之前的 `render_icon.py` 给 512 那张套了
`border-radius:22.5%` —— 那是当年为了"看着像图标"。按 Play 规范这张根本不能上传：素材必须
是完整正方形、不留透明、不能自己画圆角。现在拆成两张：

- `icon-512.png` = **Play 上传用**：满方、不圆角、不透明（`render_icon.py` 里自带 `verify_play()`
  量像素：四角 alpha 全 255、尺寸 512×512、角上 RGB 报出来）
- `icon-1024.png` = 圆角预览，只用来看

三个新坑：

- **`xmlns:aapt` 忘了声明 → `aapt2 compile` 报 `unbound prefix`。** 用到
  `<aapt:attr name="android:fillColor">` 就必须在 `<vector>` 上补
  `xmlns:aapt="http://schemas.android.com/aapt"`，报错行号指向的是 path 那行，容易以为路径写错。
- **`<path android:alpha>` 根本不是合法属性。** 那是 `<group>` 的。写上不报错（aapt2 也不拦），
  运行时被静默忽略 —— 预览里影子是 9.5% 的淡蓝，装机后变成一整块实心深蓝把图形盖住。
  现在透明度**一律折进颜色的 alpha 通道**（`#180B3D91` = 9.4%），SVG 和 XML 两个渲染器
  出来的才是同一张图。
- **注释里也有 `%`。** 模板串里写「Play 那 20% 动态圆角」，`%` + 空格直接抛
  `unsupported format character`。注释里的百分号也得 `%%`。

顺带确认了两件容易漏的事：`minSdk 33` → 渐变（API 24+ 的 `aapt:attr`）可以放心用，不需要
纯色兜底；`monochrome` 层必须 `shadow=False`（主题图标按 alpha 重染，带影子会平白多出一圈
半透明灰边），但仍然共用同一份 `fg_layers()` 几何。


### 43.11 影子换成 45° 长影（Play 上 Excel 那套）

用户发来一张 Play 商店里的 Excel 图标："45 度向右下角的大面积阴影，像这种风格。"

这跟 1.49 的 1.45dp 软影是两种语言：软影是"图形微微浮起"，长影是"图形钉在底上、光从左上
斜打下来"。既然要照抄风格，先把参考图量了（`measure_shadow_ref.py`），四个结论：

| 量什么 | 结果 |
|---|---|
| 底色 | `#119E59`，四角采样完全一致 —— **纯平，没有渐变** |
| 影子贴边处 | `#00793B` ≈ 底色 × 0.72（相当于黑 28%），比想象中深得多 |
| 衰减 | 向外 15px 掉到峰值的 1/3，然后拖一条 50px 的淡尾，到方块边缘还剩 ~10% |
| 边界 | **硬边**，45° 斜线看得见（不是模糊投影） |
| 形内部 | 格子之间是干净的底色 —— **影子只按外轮廓投，孔洞不进影** |

最后一条决定了做法：影子不是"每个形状各自位移"，而是**外轮廓整体扫出来的**。我们的外轮廓
正好是一个半径 24 的圆（绿弧外缘与白环外缘齐平），环孔、两道缝、播放键全在圆里面 —— 所以
一个**圆盘**扫出来就对了，XML 里只有一条 path。

**① 长影的几何**：可见影子 = 圆盘沿 (1,1) 扫到画布边。轮廓是

```
白 C 上端(309.5°) → 顺时针沿圆弧过 0°/90° → 135° 切点 → 45° 直线打到画布底边
→ 沿画布右下角 → 45° 直线回到起笔点
```

两条 45° 线是 `x−y = const`，出入口坐标直接算，不用解方程（`long_shadow_path()`）。

**② 两个坑，都靠大图才看出来**：

- **上边界不能用 45° 切点（315°）起笔。** 那个点落在白 C 的缺口里、什么都没有，影子会在绿弧
  上方凭空伸出一个尖角 —— 760px 下 2.3dp = 24px，很显眼。改成从**轮廓真正结束的地方**（白 C
  上端 309.5°）起笔，差这 5.5°，尖角就藏到白 C 的端面后面去了。下边界不用改：135° 那个点上
  白 C 有料。
- **沿轴渐变的前 24dp 必须是平的。** 贴着圆的那一圈要整圈一样浓；直接让渐变从圆心开始掉，
  "图形正下方"和"图形正右方"会一深一浅，一看就假。所以 stops 是
  `0 → 24dp 全平`，然后 29 / 34 / 40dp 三个点定曲线，到 72 可见区的右下角剩 `LONG_FAR`。

**③ 影子色必须比底色暗得多。** 1.49 的 `#0B3D91` 压在 `#1557B0` 上只暗 13%，做成大面积会
"看不见"。换 `#031A40`、峰值 0.42，实测贴边处 `#1866CF` vs 底色 `#1A73E8` → 暗 25%，
和参考图的 0.766 基本对上（沿轴实测：s=26 `#1656AD` → s=50 `#186BD8`，衰减曲线也对）。

**④ 底色试了三种**（`shadow_variants.py` → `shadow-variants.png`，含参考图同尺度对照）：

| 底 | 结论 |
|---|---|
| lit（1.49 的对角渐变 + 光斑 + 右下压深） | 和影子的 45° 硬边打架，右下角两重变暗，发浑 |
| **glow（纯平 + 只留左上光斑）** | **定稿** —— 一个光源配一道影，逻辑干净 |
| flat（纯平，照参考图） | 最像参考图，但丢了上一轮"图内光"的要求 |

顺带把 lit 那版的右下压深从 26% 压到 10%（`BG_VIGNETTE`）：长影已经负责变暗，两个都开着
就是糊。

**⑤ 顺带修的旧账**：`icon-512.png` 改成 Play 上传规格（满方、不圆角、不透明），圆角版另出
`icon-1024.png` 只看。资源 4.7KB / 4 条 path，`monochrome` 不带影子（`shadow=False`），
aapt2 compile + link 均 exit 0。**APK 仍未出**。



### 43.11　影子变浅，并且三个部件各自有影

用户：「阴影浅一点，另外，两个圆弧以及播放按钮都要有阴影。」

#### 走了两条错路，记在这里省下一次

**错路一：以为"逐部件长影"可以用分层扫掠批量做。**
想法很省事 —— 把每个形状沿 45° 复制 N 份、同色叠上去，并集天然就是扫掠，管它什么形状。
环扇区那种内弧是凹的布尔并集确实算不出来，这招本来是解药。

但它有个致命前提：**一个点被几层盖住，取决于沿 45° 回溯能穿过多厚的料**。
白环厚 9.54dp（沿 45° 折合 13.5dp），铺 52dp 时约 10 层覆盖 → 浓度 7.6%；
绿弧只有 4.77dp（折合 5.5dp），铺同样的 52dp 只有 5.5/52 的层 → 累计 **3.7%**，
画出来等于没有。分色诊断一查，绿色像素 **0** 个。

要让它浓，影长就得缩到 5dp —— 那就不是长影了。**这条路对细部件走不通**，放弃。

**错路二：以为层数够了就没台阶。**
第一版用 18 层、层距 u^1.7（前密后疏）。浅底诊断图上一圈一圈的同心弧清清楚楚 ——
近处挤成一堆、远处平均 3.5dp 一层，每层 alpha 差 2.6/255 不算什么，但**边界本身**就是一条
可见的等值线。改均匀层距 + 40 层才消掉。贴边影从 4 层 → 8 层 → **12 层**同理。

#### 最终结构：两层影叠加

```
整体长影（1 条 path + 45° 渐变）   ← 负责"大面积、扫到画布边"
每部件：贴边影 12 层 → 实体        ← 负责"贴着边缘的那几 dp"
```

- **整体长影**：仍是 `long_shadow_path(R_OUT)` 那条圆盘扫掠，`LONG_PEAK` 从 0.42 **降到 0.18**。
  它按外轮廓的一个圆算，环孔里不填（圆盘扫掠被实体盖住的部分不算），所以孔的内缘是干净的。
- **贴边影**：逐部件、各自 12 层，`1-(1-a)^12 = 峰值`：
  | 部件 | 长度 | 峰值 | 为什么 |
  |---|---|---|---|
  | 白环 | 7.0 dp | 0.23 | 基准 |
  | 绿弧 | 8.5 dp | 0.28 | 只有 4.77dp 宽，同浓度的影在它两侧显得更弱 |
  | 播放键 | 5.0 dp | 0.24 | 键边缘到孔缘只剩 6dp，再长就翻到白环上 |
- **顺序必须是「影A → 实体A → 影B → 实体B」**。实体先画就会把后画的影盖掉 ——
  绿弧的影要落在缺口的地上（白环实体之后），这个顺序不能省。
- 合成后的浓度：贴边 0.37 → 7dp 外 0.18 → 画布角 0.05。上一版是通篇 0.42，
  所以贴边略浅、远处明显浅 —— 这才叫"浅一点"。

#### 新的坑

**① 分层扫掠的浓度由"形状厚度"决定，不由层数决定。**
数学上 `c = 1-(1-peak)^(穿透/L)`，N 只影响平滑度。薄片状的部件再怎么叠也叠不浓。

**② `render_svg_doc()` 只返回片段，不带 `<svg>` 根。**
诊断脚本直接把它当完整 SVG 塞进 HTML，浏览器整个丢弃，出来两张纯白图 ——
一度以为是影子没生成。要么自己包 `<svg viewBox>`，要么走 `build_svg()`。

**③ 分色诊断会骗人。** 三个部件的影涂成红绿蓝，重叠处颜色互染，"绿色出现在左边"这种
读数很可能是混合色的误判。可靠做法是**一次只画一个部件**（`shadow-parts.png`），
位置对不对一眼就看出来。

**④ 贴边影要在实际尺寸验收，不能在 1024 上验收。**
12 层铺 8.5dp，在 1024px 放大图上仍能数出细纹；到 240px / 120px 就完全没有，
48px 只剩一道暗边。**验收以 240 为准**，1024 只用来看材质。

资源：前景 **17.3KB / 40 条 path**（3×12 贴边层 + 3 实体 + 1 整体影），
`monochrome` 仍然 `shadow=False`。aapt2 compile + link 均 exit 0。**APK 仍未出。**

### 43.12　影子只跟着有圆弧的地方走；抖音换一把钥匙；列表行加长按

三件事，前一件推翻上一版的影子结构，后两件是 Go 之前的老毛病。

#### 一、影子：圆盘扫掠减去两道缝

用户：「基本上差不多了，只是右下角没圆弧的地方应该没阴影。」

上一版（43.11）是「圆盘影 + 每部件 12 层贴边影」。问题出在圆盘：C 的缺口里那两条
**10.3° 的缝**是真的没料（白 C 上端→绿弧、绿弧→白 C 下端），圆盘看不见缝，
照样把整片扫到画布角 —— 于是"没有圆弧的地面"上浮着一片影。

中间试砸了两次，记下来：

**① 逐部件各自扫，更糟。** 白环自身带着左侧 180°，它沿 45° 扫出来会**穿过圆心**
再拉到右下 —— θ=45° 的射线和 225° 的白环共线，缺口里照样有影。而且分两块、
边缘带台阶（离散副本的包络）。

**② 拿"环带扇区的扫掠"去挖，挖反了。** `long_shadow_path` 描述的是「圆盘往外的那片
斜坡」，它**不含圆盘内部**（内部是图形自己的地盘）。缝的环带里靠内那半落在 base 之外，
evenOdd 里"挖"就变成了"加"：缝的 r=16~23 反而比 r>24 更暗，图上像一道划痕。
判据很简单 —— 渲一张纯影图，沿 45° 量像素，`#031A40` 出现在哪里就是故障点。

**最终结构**（`outline_shadow_path`，一条 path + evenOdd）：

```
圆盘扫掠（精确弧 + 45° 直线）           <- 整块斜坡
  − 白 C 上端→绿弧 的弧带（弧 ⊕ 45° 线段）
  − 绿弧下端→白 C 下端 的弧带
```

- 挖除区从**外缘弧**（r=24）起，不是从环带扇区起 —— 弧是 1D 的，它扫出来就是一条
  两端各接一条 45° 线的带（`arc_sweep_path`），整条都落在 base 里，减法才成立。
- 边界对得上：base 的上边界本来就从白 C 上端（309.5°）起笔，缝的上沿与它重合；
  下缝那条带挖出来就是一道干净的直边，没有锯齿。
- 验算：沿 45° 从 r=14 量到 r=46，颜色 `#267AE9 → #1A73E8`，与背景一致 —— 缝里彻底干净。

浓度顺手降了一档（peak 0.30 → **0.24**，远端 0.05 → 0.04）；播放键仍在环孔里留
5dp 的贴边影（键缘到孔缘只剩 6dp）。资源从 17.3KB / 40 条 path 降到 **10.0KB / 16 层**。

顺带试过「把环孔也挖掉」（透气、键的影更立得住），但孔边会留一圈硬边、跟两道缝的
挖除区在缺口里交叉成十字，反而碎 —— 留了个 `OUTLINE_DIG_HOLE` 开关，默认关。

#### 二、抖音跳转：换数字 uid 那条 scheme

用户：「抖音跳转不过去，试试 `snssdk1128://user/profile/2223882182?refer=web`。」

从 1.43 起用的是 sec_uid 形式（`.../profile/MS4wLjABAAAA...`）。现在按用户给的形式
排第一条，sec_uid 与短链依次兜底（不同抖音版本认的形式不一样）：

```kotlin
arrayOf(DOUYIN_SCHEME_UID, DOUYIN_SCHEME, DOUYIN_URL)
```

`openSocial` 对每条都先 `setPackage` 再裸发，所以三条实际是六次尝试。

#### 三、列表行：长按等价于点击 + 有界涟漪

用户：「点击或者长按文字，加入涟漪效果。」

- **有界涟漪**（`Ui.rippleIn`）：原来的 `RippleDrawable` mask 传 null，按住后滑出边界，
  涟漪会铺满整个矩形、盖到相邻行上。现在 mask 用同一个圆角形状，涟漪只在自己那一行里。
- **长按等价于点击**：长按本来就会让涟漪亮到松手，但松手什么都不发生，手感是断的。
  现在 `setOnLongClickListener` 里直接调同一个 `click`；长按会消费掉 UP 的 click，
  所以不会跳两次。
- 只改了 `Ui.row`（所有可点行：设置页、关于页的抖音/小红书/酷安）。开关行不接长按 ——
  开关的"长按"没有第二个语义。

### 43.13　绿弧端头贴合白 C 的圆角；环孔内壁补上影子

两条反馈：「左弧线最右段跟右弧线最左段的圆角没考虑进去，导致空了一小段」、
「左弧线内侧也要有阴影」。

#### 一、"空了一小段"是量出来的，不是看出来的

先把缝的角宽按半径扫了一遍，一秒就看清了：

| 半径 | 白 C 的料止于 | 绿弧的料始于 | 缝（°） |
|---|---|---|---|
| 14.5 | 301.08 | 323.47 | 22.39 |
| 20.5 | 309.50 | 320.00 | **10.50** |
| 23.5 | 302.88 | 323.12 | 20.24 |

设计缝宽 10.5°，实际只有 r = 20.5~21.5 这 **1dp 宽**的一段成立，两头张成 22° ——
一个喇叭口。原因是一个简单的加法：

```
白 C 端头倒圆 → 外缘提前 DRO_W = asin(2.48/21.52) = 6.62°
绿弧端头倒圆 → 外缘提前 DRO_C = asin(1.24/22.76) = 3.12°
6.62 + 3.12 = 9.74° ≈ 整条缝的 10.5°
```

两道圆角"背对背"，加起来正好把缝吃掉。**这是"圆角"这个决定的必然结果**，
不是哪一步算错了 —— 但它必须补回来，否则看起来就是"两块料中间少了一截"。

#### 二、补法：让绿弧的端面斜过来，贴着白 C 的圆角

试过的三条路：

- **① 把绿弧拉长**（a1 从 320° 挪到 310°）。外缘缝回到 10.5° 了，但端面处只剩
  0.76° ≈ 0.27dp，视觉上两块粘在一起；而且跨度从 80° 变成 95°，比例就动了。
- **② 缩小倒圆半径**。两头共吃 9.74°，缩到 0.14 档（1.34dp）也只降到 4.03°，
  缝还是 14.5°；而且 0.26 这个值是五档并排比出来的，回头改它代价更大。
- **③ 端面斜过来（定稿）**：外缘往外伸、内缘往里收，斜率由"等距线"决定。
  **跨度基本不变**（外 84.3°、内 77.5°、平均 80.9°，原图 80.4°）——
  这不是"把弧拉长"，只是把端面转了个角度。

等距线的算法要注意**白 C 端头是两段拼起来的**，两段法向不同：

| 段 | 半径范围 | 法向 | 等距线的求法 |
|---|---|---|---|
| 端面（径向直线） | 16.94 ~ 21.52 | 切向 | 角度 + `gap / r` |
| 外角圆角（圆弧） | 21.52 ~ 24 | **径向** | 同一个圆心、半径 `RO_W + gap` 的**同心弧**，与 r 圆求交 |

拿 `gap / r` 去套圆角段会差 5° 以上 —— 圆角那段本身是径向走向的，
角向位移大半变成了切向，投影到法向就没剩多少。这一条试错花了两次。

`gap` 取 **3.94dp**，是原图两个直角端面之间的**法向**距离（`21.6 × sin 10.5°`），
不是角度。按法向给，通道才是等宽的；按角度给，圆角附近必然宽。

新函数 `arc_band()`：环形带 + **斜端面** + 四个角小倒圆（`rf = 0.70`）。
倒圆只用来磨尖，它会把外缘最远点各退回 `degrees(rf/r_out)`，所以 0.70 是上限 ——
按 `K_RO` 的 1.24 来会吃 3.1°，通道在端头附近又张开一次。

#### 三、环孔内壁的影

「左弧线内侧也要有阴影」。先想清楚它该是什么形状：

> 光从左上进来，缺口在**右侧** → 光根本照不进孔。
> 于是孔里**每一点**沿 -45° 回溯都会先撞到孔壁 —— 整片背光。

所以它**不是**"内弧扫出来的带"（那样会得到一条从左内壁拉到画布角的带子，
而孔外那截会叠在整体长影上变成一条暗道），而是**整个孔圆盘 + 一条 45° 轴渐变**：

```
孔内贴内壁实测（r = 13.5，背景 #2379E9）
  θ=225°（左上）  #2A66B7   暗 26%   ← 最浓
  θ=180°（左）    #276AC3   暗 21%
  θ=270°（上）    #2B6BC3   暗 21%
  θ=0°（右）      #277AE5   暗 2%    ← 挨着缺口，本来就该亮
```

`HOLE_PEAK = 0.32`，`stops = 0 / 30% / 62% / 100% → 1 / 0.50 / 0.15 / 0`。
它和整体长影**不重叠**：长影那条是圆盘**向外**的斜坡（`long_shadow_path`），
本来就不含圆盘内部 —— 之前孔里是纯背景色。

#### 四、连带改的地方

- `gap_wedges()` 的挖除区原来用 `A_WHITE / A_CYAN`（309.5 / 320），那是**倒圆之前**
  的端面位置。现在白 C 的外缘止于 302.88、绿弧的外缘起于 317.85，挖除区必须跟着走，
  否则缝里靠外那一段会漏挖、留一条影。
- `long_shadow_path(..., a_up=W_UP_OUT)`：长影的起笔角同样从 309.5 改成 302.88。
- 单色层走的是同一个 `fg_layers(shadow=False)`，所以绿弧的新形状自动跟着。

资源：前景 **11.3KB**，`aapt2 compile` + `link` 均 exit 0。**APK 仍未出。**

---

### 43.14　45° 长影改成「三个部件各自按真实轮廓扫」

用户第三次否掉影子：

> 「全错了啊……你自己分析这三个部分，45度去找边缘，左弧内部以及上部的阴影不对，
> 左弧右下角因为有圆角，你要找圆角右边缘，自己去分析啊。」

先把 1.52 那套（圆盘扫掠 − 两道缝）错在哪儿说清楚 —— 两处，都是结构性的：

1. **圆盘不是形状。** 圆盘的内边界是 r=24 的圆弧，它从 302.88° 顺时针经 0°/90°
   走到 135°，走的是**右下半边**；长影的内边界必须是形状的**迎光轮廓**
   （左上那半，`n·d<0` 的点）。所以白 C 的上部、内壁（环孔那一侧）根本不长影 ——
   用户说的"左弧内部以及上部"正是这里。
2. **缝被整条挖掉了。** 可缝里本来就该有影：白 C 上端、绿弧下端的影沿 45°
   就该扫进缝里。挖干净之后缝是一条亮缝，像被剪了两刀。

"45 度去找边缘"的严格含义就是 Minkowski 和 `P ⊕ [0, L·d]`：
每个轮廓点沿 (1,1) 能追到哪儿，影就到哪儿。白 C 右下外角那个圆角把外缘止点
从 309.5° 提前到 302.88° —— 影子就从这条弧的**右边缘**起笔，这是用户第三次强调的点。

#### 三次尝试，两次错在"想用一个闭合多边形表达并集"

**① 按轮廓逐边四边形** —— `(p, q, q+d, p+d)`，一条边一个 subpath，nonzero 并集。
边界是对的（`∂P ⊕ d` 精确），但 `∂P ⊕ d` 比 `P ⊕ d` **少一块**：形状内部那部分
扫不过去。渲出来右下角一道 45° 白槽 —— `_sh_full.png` 里 bbox 内 **5363** 个纯白像素，
手算绕向 `(81.2, 80.2)` 处 winding = 0，而 `(78, 77)` 是 1。

**② 逐点平移后整体闭合 / 按 `n·d` 切段** —— 前者在变号处必然折返一次，
nonzero 环绕数在那里归零，渲出一条白线（从白 C 上端直拉到画布角）；
后者各段绕向随轮廓位置变化，nonzero 正负相消，只剩"轮廓被加粗一圈"，什么都没扫出去。

**③ 副本法（定稿）** —— 把**形状本身**挪 `L·d` 复制一堆副本，全部拼进同一条 path。
不需要判 `n·d` 的符号，也不需要算解析边界：扫掠内部自然被前几个副本填满，
迎光轮廓、缝里的影、四个圆角全都自动正确。能拼一条 path 的前提是
`sector()` 与 `arc_band()` 绕向一致（内弧正走、外弧反走），否则环与弧在缝里的
重叠会正负相消。

#### 间距不能想当然

`OUTLINE_STEP` 一开始沿用 1.51 的 1.8dp。副本并集**永远 ⊆ 真扫掠**，
缺的是离散化内凹，深度 ≈ `h²/(8R)`，R 是当地曲率半径：

| 位置 | R | h=1.8 | h=0.9 |
|---|---|---|---|
| 白 C 外缘 | 24.00 | 0.017dp | 0.004dp |
| 白 C 端头倒圆 | 2.48 | 0.163dp | 0.041dp |
| 绿弧端头倒圆 | 0.70 | **0.580dp**（1024 下 5.5px，边界能数出台阶） | 0.145dp |

按最坏曲率定 `h = 0.9`：59 份副本 / 118 条 subpath / 28.4KB。

#### 验收（1024px，按 viewBox 18 18 72 72 换算后采样）

| 点（108 网格） | 颜色 | 判读 |
|---|---|---|
| 环外·正上 (54,26) | `#3D88EC` | 无影 ✓ 迎光侧 |
| 环外·正左 (28,54) | `#3382EA` | 无影 ✓ |
| 环外·正下 (54,82) | `#1960BF` | 有影 ✓ 背光侧 |
| 环孔·左上内壁 (44,44) | `#2E6DC3` | 有影 ✓（1.52 是纯背景） |
| 环孔·右下 (62,62) | `#1C5FBA` | 有影，且更暗是底色 vignette，不是影变浓 |
| 影·正右 (84,54) | `#1A61BF` | 与正下方**同浓度** |
| 影·正下 (54,86) | `#1960C0` | ← 前 24dp 平的判据，轴一歪这里就差一档 |

#### 连带改的地方

- `arc_band(...)` 加 `dx / dy`。偏移必须在**生成坐标**时加：往 pathData 字符串里
  加偏移会把 `A` 命令的 rx/ry/rot 一起改掉。
- 删掉 `ring_outline_pts` / `band_outline_pts` / `sweep_path` / `_signed_area` /
  `gap_wedges` / `arc_sweep_path` / `hole_shadow_layer` / `circle_path` /
  `_dirv` / `_arc_pt`，以及 `HOLE_PEAK` / `HOLE_STOPS` / `OUTLINE_DIG_HOLE`。
  **环孔不需要单独一层**：白环前十几个副本（沿 45° 走 10dp 就盖住 r<14.46 的孔）
  已经把孔填满，那层是"圆盘减缝"路线的补丁，路线一换就没有立足点。
- 播放键保留 5dp 贴边影：它自己的长影会一路扫到画布角，在孔里再压一层，读起来脏。
  贴边影的作用是"键浮在孔上"，不是投影。

资源：前景 **36.5KB**（影子 28.4KB），`aapt2 compile` + `link` 均 exit 0。

**出包（1.47）**：`VCODE 49 → 50`、`VNAME 1.46 → 1.47`。
`CarLinkMonitor-1.47-0103.apk`，3,347,701 字节，`versionCode=50 / versionName=1.47-0103`。
装机后 APK 里能看到 `ic_launcher_foreground.xml`（32.4KB 二进制）/ `background` /
`monochrome` + 四段渐变子 drawable + `mipmap-anydpi-v26/ic_launcher{,_round}.xml`。

## 44. 1.48：桌面快捷方式与大图标、抖音改走网页长链、撤掉长按

起因是一条提问：「能否适配 ColorOS 的大图标？还是需要 ColorOS 本身适配？像微软 To Do
这种是可以的。」顺着查下去，牵扯出快捷方式、label 长度、以及抖音跳转的老问题。

### 44.1 大图标是桌面画的，应用侧只剩一件事能做

ColorOS 16 的 Flux 桌面：长按图标 → 拖**扩展角标**（或底部边缘）→ 1×2 / 2×1 / 2×2，
放大后点图标里的 **+** 还能塞应用快捷方式。只有这三档，没有连续缩放。

**应用侧没有任何申报接口** —— 没有 meta-data、没有单独的大图标资源位，桌面从
PackageManager 拿到的还是同一个 Icon。所以「适配大图标」在 Android 上没有对应的口子。

能不能好看，只取决于桌面**能不能重新渲染**这个图标：

| 图标形态 | 桌面放大到 2×2 时 |
|---|---|
| 自适应图标（我们，1.43 起） | 两层都能拿到，按新尺寸重画，任意尺寸清晰 |
| 单层位图 | 只能放大位图；糊了改走「圆形居中 + 背景模糊」兜底 |

一加社区对没适配应用的吐槽原话就是「拉伸后他图标中间就是个圆形然后背景就采用模糊
处理」，正好是第二种。我们 1.43 起就是满方自适应（背景铺满 108、前景 48dp 在 66
安全圈内），所以这一层**不用改**。

预览：`icon-directions-1.46/large_icon_preview.py` → `large-icon-preview.png`。
1×2 与 2×1 是「背景层铺满 + 前景按短边等比居中」，**不拉伸** —— 拉伸会把 C 环压成
椭圆，任何桌面都不会这么画。

### 44.2 三条 static shortcut

既然大图标的 + 是给快捷方式留的位置，2×2 里除了一个变大的图标什么都没有就没意义了。
加三条：**开始连接 / 设置 / 关于**。

- `res/xml/shortcuts.xml` + `<meta-data android:name="android.app.shortcuts">`。
  全应用只有一个 Activity，三条都 `targetClass` 直指它，靠 extra
  `ocar.shortcut` 区分落点（`connect` / `settings` / `about`），不必再声明 alias。
- **`android:shortcutShortLabel` 必须是字符串资源引用**，不能写内联字面量 ——
  为此新建了 `res/values/strings.xml`（工程此前没有 values 目录，label 一直写在 manifest 里）。
- `DbgActivity.onCreate` 里 `boot()` **之后**才 `applyShortcut(intent)`（showPage 要摸
  pager / navBar，它们是在 buildUi 里建的），且内部再 `ui.post` 一帧：pager 还没过第一次
  layout，`setPage` 在宽度 0 时会跳过。
- **`launchMode="singleTop"` + `onNewIntent`**。不接 onNewIntent，快捷方式只在冷启动
  那一次生效；而 standard 模式下应用在后台时点快捷方式会再起一个实例，旧实例只是 stop
  没有 destroy —— 解码器、七通道监听、日志落盘全成了两份。singleTop 只在「栈顶是自己」
  时复用，不像 singleTask 那样重写任务栈，画中画与返回路由都不受影响（manifest 里那条
  「不要 singleTask」的结论仍然成立）。
- 图标用 **Material Symbols**（`settings-outline-rounded` / `info-outline-rounded` /
  `play-arrow-rounded`，Apache 2.0，24 网格），单色 `#FF1A73E8`。**第一版手画过「三条
  推子」当设置**，24dp 下三横三竖糊成一张网，弃用。
- 预览：`preview_shortcuts.py` → `shortcut-icons.png`（浅色 / 深色两行）。这里踩了一个
  坑：Android 的 `#AARRGGBB` 塞进 SVG 会被读成 `#RRGGBBAA`，`#FF1A73E8` 变成不透明的
  品红 —— 预览里第一眼以为画错了色，其实是转换脚本的问题，XML 本身一直是对的。

### 44.3 label 去掉版本号

`车联小屏 1.47-0103` → `车联小屏`。大图标下名字显示得更大、更容易被截断，而版本号在
关于页由 `Ver.VERSION` 显示，本来就不该占位置。

### 44.4 撤掉长按（1.52 加的）

1.52 把列表行的长按绑成了「等价点击」，本轮用户判定「不搭」，撤掉。现在长按什么都不做，
就是 Material 列表行的默认语义。

**点击涟漪保留** —— `rippleIn()` 的有界 mask 解决的是「按住后滑出边界，涟漪铺满整个矩形
甚至盖到相邻行」，跟长按无关。

### 44.5 抖音：跳过去主页是空的

1.52 排第一的 `snssdk1128://user/profile/2223882182?refer=web` 能唤起 App，但落地页空白。
原因不是 scheme 写错，是**抖音把 uid 加密了**：对外只暴露 `sec_uid`，外部拿数字 id 拼的
profile 路由它能认、却取不到内容。抖音开放平台论坛上是同一个症状，官方给的解法是走
`get-user-profile` 接口拿带签名的跳转串 —— 那需要 access_token 和服务端，我们这个应用没有。

换成 **`https://www.douyin.com/user/<sec_uid>`**（1.48 起排第一），三条理由：

1. **不依赖短链**。`v.douyin.com/<code>/` 是分享体系发的码；这个长链是账号本身的地址。
2. **两端都能落**。装了抖音时 `www.douyin.com` 被它的 App Links 接管、直接进 App 内主页；
   没装就是浏览器打开同一个主页，不会停在分享落地页。
3. 短链 302 的目标是 `iesdouyin.com/share/user/...` —— 正是 1.45 记录的「setPackage 时
   抖音不认的 host」，也就是说短链在 App 里根本进不去。

**短链接会不会失效**：本轮实测**仍然有效**（302 → iesdouyin 分享页，`sec_uid` 参数与我们
写死的一致）。但它属于分享体系：账号改名/改设置、原分享被删、平台回收，都可能让它失效，
而这个失效我们这边完全看不见。所以降为最后一道兜底，不再当主力。

`sec_uid` 抽成 `DOUYIN_SEC_UID` 常量，`DOUYIN_WEB` / `DOUYIN_SCHEME` 都由它派生，只维护一个值。
最终顺序：`DOUYIN_WEB` → `snssdk1128://user/profile/<sec_uid>` → 数字 uid 的 scheme → 短链。

**`openSocial` 改成两轮**（先全部钉包名，再全部裸发）。原来是「每条各试两次」：

```kotlin
for (u in uris) if (tryOpen(u, pkg) || tryOpen(u, null)) return   // 旧
for (u in uris) if (tryOpen(u, pkg)) return                       // 新：第一轮
for (u in uris) if (tryOpen(u, null)) return                      // 新：第二轮
```

旧写法里，第一条候选只要被**浏览器**接住，后面几条 App scheme 就永远轮不到 —— 加了网页
长链之后这个缺陷会直接吞掉整条抖音兜底链。

### 44.6 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- `aapt2 compile` + `link` 均 exit 0；`aapt2 dump xmltree` 能把三条 shortcut 的
  `shortcutId` / `extra` 逐条读出来。
- 三枚快捷方式图标深色浅色都过了一眼：`shortcut-icons.png`。

**APK 未出（VCODE 待 +1）。** 下一节出包。

## 45. 0.1 出包：版本号重新起算

用户一句「出包，版本号0.1」—— 版本号从 1.4x 这条线上**重新从 0.1 起算**。

### 45.1 三处一起改

| 位置 | 改前 | 改后 |
|---|---|---|
| `build.sh` `VCODE` | 50 | **51** |
| `build.sh` `VNAME` | `1.47-$(date '+%H%M')` | **`0.1`**（不再带时刻后缀） |
| 产物文件名 | `CarLinkMonitor-1.47-0103.apk` | `CarLinkMonitor-0.1.apk` |

构建时刻没有丢：`Ver.STAMP` 仍精确到分钟，写在关于页和启动日志第一行。之所以敢把
`-HHMM` 从版本名里去掉，是因为 1.48 起桌面图标名不再带版本号（44.3），版本名只出现在
APK 文件名和关于页；同一天出多个 0.1 的情况靠 STAMP 区分就够了。

### 45.2 一个必须同时改的坑：build.sh 会把版本号写回图标名

`build.sh` 第 2 步原本是「版本号进应用名 —— 桌面图标名自己会变，一眼就能确认装没装对」：

```python
s2 = re.sub(r'android:label="车联小屏[^"]*"',
            'android:label="车联小屏 %s"' % vname, s)     # 旧
```

44.3 刚把 label 改成只留「车联小屏」，但**这一步会在每次构建时把它重新拼回
「车联小屏 0.1」** —— 手动改 manifest 是徒劳的，下一次出包就被覆盖。所以这一步改成
**幂等归一化**：

```python
s2 = re.sub(r'android:label="车联小屏[^"]*"', 'android:label="车联小屏"', s)
```

无论上一个包在 manifest 里留下什么后缀，都压回「车联小屏」。步骤编号和 `[1/6]` 的顺序
不变，只是语义从「写入」变成「纠正」。

**教训**：版本号出现在几个地方，就得在同一处收口。只改 manifest 不改脚本，等于没改。

### 45.3 出包结果

```
package: name='com.taksss.carlinkmonitor' versionCode='51' versionName='0.1'
application-label:'车联小屏'
launchable-activity: name='com.taksss.carlinkmonitor.DbgActivity'
```

- 产物 **`CarLinkMonitor-0.1.apk`**，**3,352,091 B**，已复制到仓库根。
- `apksigner verify` 通过，证书 SHA-256 `bc748e46…56a3b` —— 与 1.47 **同一把签名**，
  可以直接覆盖安装。
- `aapt2 dump xmltree res/xml/shortcuts.xml`：三条 `shortcutId` = `connect` / `settings`
  / `about`，`shortcutShortLabel` 全是资源引用（`@0x7f0300xx`，即 44.2 说的硬要求），
  `targetClass` 都是 `DbgActivity`。
- 资源体积：`ic_launcher_foreground.xml` **32,428 B**（影子 28.4KB）、`background` 764 B、
  `monochrome` 1,380 B，另有三段渐变子 drawable + 三枚 `ic_sc_*.xml`（780 / 1,956 / 1,028 B）。
- R8 那一串 `kotlinx-metadata-jvm cannot write metadata for future compiler versions`
  是**警告不是错误**：R8 版本比 kotlinc 2.1.20 旧，读不了 2.1 版 metadata，只在
  「保留元数据」的时刻发出提醒，产物照常生成、dex 正常合并。1.47 出包时同样有，不影响。

### 45.4 装机后要看的三件事

1. **图标名**是「车联小屏」（不带版本号），长按能出来三条快捷方式；ColorOS 16 Flux
   桌面可以把它拖成 1×2 / 2×1 / 2×2，放大后点 **+** 能塞进去这三条。
2. **抖音**：现在第一顺位是 `https://www.douyin.com/user/<sec_uid>`，装了抖音应当被
   App Links 直接接进 App 内主页（不再空白）；没装才是浏览器。
3. **长按列表行**不再有任何反应（1.52 的等价点击已撤），但**点击**的涟漪还在，
   且按住后滑出边界不会溢到相邻行。

## 46. 0.1 之后：撤涟漪、撤快捷方式、重修抖音、固化调试开关

0.1 装机后一轮四条反馈，其中三条是**回退** —— 都是上一两版为「桌面大图标」和
「列表手感」加的东西，实测不搭。

### 46.1 抖音：点了没任何反应（真 bug）

现象比 1.47 那次更严重：1.47 是「跳过去主页空白」，0.1 是「根本没反应」。

**根因在 `setPackage` 用在了 https 上。** 1.48 把 `https://www.douyin.com/user/<sec_uid>`
排第一，而 `openSocial` 的两轮都会给它钉包名：

```kotlin
for (u in uris) if (tryOpen(u, pkg)) return    // pkg = com.ss.android.ugc.aweme
```

`startActivity` **是成功的** —— 抖音确实声明了 `www.douyin.com` 的 App Links，
`tryOpen` 返回 true，我们以为跳成了。但 App 收下这个 intent 之后并不认这种链接形态，
页面什么都不加载。用户看到的就是「没反应」，而我们这边连错误分支都没进。

**修法：第一轮只给 App scheme 钉包名，https 一律裸发。**

```kotlin
for (u in uris) if (!u.startsWith("http") && tryOpen(u, pkg)) return   // 钉
for (u in uris) if (tryOpen(u, null)) return                          // 裸发
```

钉包名只适合 `snssdk1128://` 这种**私有 scheme** —— 那本来就是 App 自己声明的路由。
https 要交给系统的 App Link 机制去挑：抖音在、且用户允许它打开支持的链接，就进 App；
否则落浏览器。两种结果用户都能看到内容，不会再出现「收了 intent 但不干活」。

候选顺序跟着调整：`snssdk1128://user/profile/<sec_uid>`（钉包名）→ https 长链（裸发）
→ 数字 uid 的 scheme → 短链。`openSocial` 的注释里写清了为什么，免得下轮又改回去。

### 46.2 撤掉列表行的涟漪（1.52 加的）

`Ui.row` 里 `row.background = rippleIn(...)` 整行删掉，`rippleIn()` 函数本身也没有
调用者了，一并删除。**点击仍然可用**（`isClickable` / `setOnClickListener` 都在），
只是不再有水波纹 —— 这就是 Material 列表行的默认语义，长按也是。

没动的地方：`switchRow` 的 `ripple()`、底栏 item、picker 弹窗、按钮的 `ripple()` /
`pillBg()` —— 那些是按压状态层，不是 1.52 引入的列表行涟漪。

### 46.3 撤掉桌面快捷方式与 ColorOS 大图标适配（1.48 加的）

删的东西：

| 文件 / 代码 | 说明 |
|---|---|
| `res/xml/shortcuts.xml` | 三条 static shortcut 定义 |
| `res/values/strings.xml` | 专门为 `shortcutShortLabel`（必须是资源引用）建的，连目录一起删 |
| `res/drawable/ic_sc_{connect,settings,about}.xml` | 三枚 Material Symbols 图标 |
| manifest `<meta-data android:name="android.app.shortcuts">` | 声明 |
| manifest `android:launchMode="singleTop"` | 只为快捷方式加的，回到 standard |
| `DbgActivity.onNewIntent` / `applyShortcut` / `EXTRA_SHORTCUT` / `SHORTCUT_*` | 落点逻辑 |
| `icon-directions-1.46/large_icon_preview.py`、`preview_shortcuts.py` 及两张 png | 预览脚本 |

删 `applyShortcut` 时踩了一次自己的坑：`old_string` 只覆盖到 `when` 的第一条分支，
剩下的 `}` 留在原处，把 `boot()` 撑成了两个 —— kotlinc 直接语法错。**删函数要么
整段删干净，要么先删调用再删定义**，不要按"改到哪算哪"来。

`res/` 下 `xml/` 和 `values/` 两个目录都空了，`rmdir` 掉 —— 留空目录没有意义。

**大图标本身不需要我们做什么**（44.1 查过：应用侧没有接口，只取决于图标能不能被
重新渲染，而我们是满方自适应图标）。撤掉的只是为它配套的快捷方式。

### 46.4 调试模式：默认关，用户打开后不自动关

代码里本来就没有"自动置回 false"的调用（`setDebug(false)` 只有一个调用点：设置页
开关），但有两处**会让它看起来像自己关了**，一并加固：

1. **`setDebug` 改用 `commit()`**。`apply()` 是异步落盘：刚打开调试模式就被系统杀掉
   （或用户立刻划掉），这次写入可能没落到文件里，下次启动读到的还是 false ——
   表现就是「打开过的调试模式自己关了」。一次开关的写入量微不足道，同步等这一下更稳。
   工程里其它偏好保持 `apply()`，不动。
2. **偏好文件名只有一个真相来源**。`DbgApp` 原来自己
   `getSharedPreferences("cldbg-prefs", ...)` 硬编码，而 `Prefs.FILE` 也写着一份。
   一旦哪边改了名，Application 读到的永远是默认值 false，Activity 里那次校准读的
   又是对的 —— 现象会变成「时好时坏」，比稳定复现更难查。现在 `DbgApp` 走
   `Prefs.debugOf(this)`，`FILE` 从 `private` 改成 `const val`。

规则写进 `Prefs.debug()` / `DbgActivity.setDebugMode` 的注释：**唯一的写入点是用户
在设置里切的那个开关**，重启、断开、切页、进画中画都不关。

### 46.5 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- `aapt2 compile` + `link` 均 exit 0；`dump badging` 里
  `application-label:'车联小屏'`，`dump xmltree res/xml/shortcuts.xml` 报
  `failed to find file` —— 资源确认已不在包里。
- 全工程 grep `@xml/shortcuts` / `@string/` / `ic_sc_` / `shortcuts` 无残留引用。

**APK 未出。** 抖音那个改动要装机验证（装了抖音 → 点「抖音」应直接进 App 内主页；
没装或禁了 AppLink → 落浏览器），确认后再出 0.2。

## 47. 0.1 之后第二轮：抖音回到 1.47 的打头项、提示开关跟随、多指操控

装机后又一轮三条。前两条是 bug，第三条是功能。

### 47.1 抖音：回到 1.47 那条能进 App 的候选

用户实测对比很干脆：**「1.47 点击抖音会进入 APP，0.1 没任何反应」**。

这反过来印证了 46.1 的判断：0.1 把 `https://www.douyin.com/user/<sec_uid>` 排第一、
还给它 `setPackage("com.ss.android.ugc.aweme")`，`startActivity` 是**成功**的
（抖音声明了 `www.douyin.com` 的 App Links），所以 `tryOpen` 返回 true、后面的候选
一条都没轮到 —— 而 App 收下 intent 之后并不认这种链接形态，页面什么都不加载。
**失败被伪装成了成功**，这才是它比 1.47 的「主页空白」更难查的原因。

1.47 排第一的是**数字 uid 的 scheme**（`snssdk1128://user/profile/2223882182?refer=web`），
用户确认它能进 App。所以顺序回到它打头：

```
① snssdk1128://user/profile/<数字 uid>?refer=web   钉包名   ← 1.47 实测能进 App
② snssdk1128://user/profile/<sec_uid>             钉包名
③ https://www.douyin.com/user/<sec_uid>           裸发     ← AppLink / 浏览器
④ https://v.douyin.com/HoWf0eP3Dhc/               裸发     ← 最后兜底
```

`openSocial` 保持 46.1 的规则：**第一轮只给非 http 候选钉包名，https 一律裸发**。
钉包名只适合私有 scheme；https 交给系统的 App Link 机制去挑落点。

进 App 之后主页是不是空的仍由抖音自己决定（它把 uid 加密了，只对外暴露 sec_uid）——
至少"能进去"，兜底链也能落到浏览器看到内容。

### 47.2 三个提示开关不跟随「不再提醒」

**现象**：投屏时点了提示弹窗上的「不再提醒」，再进设置页，那三个开关还停在旧值。

**根因**：`showPage()` 只对 `PAGE_HOME` 调了 `refreshHome()`，**没有对
`PAGE_SETTINGS` 调 `settings?.refresh(p)`**。设置页是常驻 layer，切回来不会重建，
界面上就一直是上一次刷新的值。而 `SettingsScreen.refresh()` 本身写得没错
（`setToggle(hintRow.toggle, !p.hideResHint())` 三个都在），三个弹窗的「不再提醒」
按钮写 prefs 也都没错 —— 差的只是"什么时候刷"。

**修法**：`showPage` 里补一段，进设置页就按当前 prefs 重画：

```kotlin
if (p == PAGE_SETTINGS) {
    prefs?.let { settings?.refresh(it) }
}
```

这类"常驻 layer + 外部可改的状态"都要在**进入时**刷，不能指望构造时那一次。
`refresh()` 里有 `binding` 标志防回环，重复调是安全的。

### 47.3 多指操控

先说硬限制，它决定了实现形状：**CarLife 的 TOUCH 协议只有一个触点**。

`CarlifeTouch.body()` 是 protobuf `{ 1: x, 2: y }` —— 两个 int32 字段，**没有
pointer id**；车机侧的状态机还是「DOWN 之后才允许 MOVE/UP，重复 DOWN 抛
`duplicate down`」（反编译依据 `io.carplus.rootless.secured.f6`）。所以多指**不可能
原样透传**：既没有第二个点可以发，同时发两个 DOWN 车机直接抛异常。

唯一可行的是**识别多指手势、翻成单指事件序列**。落地四种：

| 手势 | 判定 | 发出去的事件 |
|---|---|---|
| 双指轻点 | 位移 < 24dp 且时长 < 500ms | `DOWN` + `UP`（中点） |
| 双指长按 | 位移 < 24dp 且时长 ≥ 500ms | `DOWN`，停 500ms 再 `UP` |
| 双指滑动 | 中点位移 ≥ 24dp | `DOWN` + 一串 `MOVE` + `UP`，**实时转发** |
| 三指及以上 | 忽略 | 什么都不发 |

几个设计取舍：

- **触点取两指中点**，不是某一根手指 —— 双手指操作时中点比任何单指都稳。
- **滑动态一旦判定就立刻补发 DOWN**，后面的 MOVE 实时转发（仍走 16ms 节流）。
  要是不实时，滑动会"抬手才动"，手感是断的。
- **点/长按整段都不发**，等抬手按形态补完整一串。否则 DOWN 先出去、手指再抖两下，
  车机上就变成一次拖拽。
- **第二指落下会取消正在进行的单指手势**（补一个 UP）。协议只有一个触点，
  不能让两个并发"按住"同时存在。
- 阈值按 dp 给（`MULTI_SLIDE_DP = 24f`），比单指的点击容差宽松：双指同时按住时
  手指的微小抖动更容易攒出位移，卡太紧会把长按误判成滑动。
- 断开连接时 `releaseGesture()` 也管多指滑动态 —— 那同样占着一个"按下"的触点，
  不补 UP 的话对端会一直停在按住，重连后表现为"画面不跟手"。

没做设置开关：多指与单指是同一套语义的两种触发方式，不改变车机能做的事，
先默认生效；真有人不习惯再收进设置。

### 47.4 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 编译期踩了一个小坑：工程里的 `dp(v: Int)` 吃 Int 不吃 Float，而 `dist()` 返回
  Float —— 阈值直接用 `resources.displayMetrics.density * MULTI_SLIDE_DP` 算成
  Float，省掉一次转换。

**APK 未出。** 这一轮要装机看的：① 点「抖音」能不能进 App；② 投屏时点「不再提醒」
再进设置页，三个开关是否跟着变；③ 双指轻点 / 长按 / 滑动在车机上是否各自成立。

## 48. 0.1 之后第三轮：偏好同步落盘、撤多指、抖音随新包再验

用户拿着 0.1（VCODE 51）又报三条。查构建记录先发现一个事实：**46、47 两轮的修复
全在源码里，一个都没进过包** —— 用户装机测的一直是 01:50 那个 0.1。三条反馈因此
全部对上旧包的状态，逐条对完再改。

### 48.1 调试模式 / 三个提醒：退出再打开就还原

**现象**：设置里打开调试模式、关掉三个提示，退出 App 再打开，调试变回关、
三个提示变回开 ——「就算我在退出去已经关掉了」。

**根因**：`SharedPreferences` 的 `apply()` 只**同步改内存**，落盘扔给后台线程。
用户改完设置立刻退出（返回桌面 / 划掉 Recent），后台那次写可能还没发生进程就没了，
下次启动读到的还是旧值。0.1 包里 `setDebug` 用的正是 `apply()`（改 `commit()` 是
02:23 才进的源码，没进包），三个 `setHide*Hint` 从 1.42 起也一直是 `apply()`。
四个开关恰好都是「用户切完就退出」的场景，所以四条一起还原。

**修法**：`Prefs` 里**所有** setter 一律 `commit()` 同步落盘，理由写进类文档。
这些写入都发生在一次点击上，量微不足道；同步等这一下换来「改完就一定在」。

### 48.2 抖音：还是没反应 —— 因为修复没进包

0.1 包的候选顺序是「https 长链排第一 + 全量钉包名」，`startActivity` 成功但抖音
不认那种链接形态 —— 失败被伪装成成功，后续候选一条都轮不到（46.1 / 47.1 已分析）。
47.1 定稿的顺序（数字 uid 的 scheme 打头、只给非 http 钉包名）与 1.47 用户实测
「能进 App」的行为一致，但那个改动只活在源码里。这一轮随新包出，装机再验。

若仍无反应：设置里打开调试模式 → 点抖音 → 运行日志里能看到四条候选各自的尝试
记录（`AppLog` 的记录闸跟着调试开关走），按日志定位是哪一条静默成功。

### 48.3 多指：撤掉，恢复 1.47 的单指处理

用户原话：**「既然多指触控无效，直接不用做任何处理。」**

47.3 那套手势翻译整体删除 —— `multiActive` 等六个状态、`centroid()` / `dist()` /
`finishMulti()`、`MULTI_SLIDE_DP` / `MULTI_LONG_MS`、`ACTION_POINTER_DOWN/UP` 两个
分支、`releaseGesture()` 里的多指段，全部回退到 1.47 的三段式：`onRootTouch` 只认
`ACTION_DOWN/MOVE/UP/CANCEL`，第二根手指起的所有事件走 `else` 被忽略。

「协议只有一个触点」的结论仍然成立，只是不再投入；哪天车机侧真支持了再捡回来。

### 48.4 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 52**（VNAME 仍 `0.1`，构建时刻看 `Ver.STAMP`）。
- 装机验证清单：① 设置里开调试模式、关三个提示 → 退出重开，四个值都应保持；
  ② 点「抖音」应能进 App；③ 单指点击 / 滑动 / 长按手感回归 1.47。

## 49. 0.1 之后第四轮：开关不闪了、抖音不落空白页、分辨率行字色统一

VCODE 52 装机后一轮三条。前两条是上一轮修复的「后半截」—— 值终于存住了、
抖音终于能进了，但各差一口气。

### 49.1 按钮状态：先显示默认，再闪一下到正确

**现象**：偏好重启后能保持了（48.1 的 commit() 生效），但每次进设置页 /
开屏，开关先显示默认状态（调试关、三个提示开），再「拨」一下到正确状态。

**根因是双重**的：

1. **行用硬编码默认值构建**。`SettingsScreen` / `HomeScreen` 的 init 里，
   `switchRow(..., false)`、`switchRow(..., true)`、`row(..., "跟随系统")`
   全是写死的默认值，构造完事再靠 `refresh(p)` 改过来。
2. **`refresh()` 里的 `setChecked` 会播动画**。`M3Switch.setChecked(v)` 默认
   `notify=true`，且**上屏后**（width != 0）走 `animateTo()` —— 180ms 的
   拇指拨动动画。页面已经布局完再 refresh，用户看到的就是开关自己「拨一下」。

`M3Switch` 里本来就有对策（`width == 0` 时直接到位不播动画），但 refresh 的
时机常常在首帧布局之后，兜不到这条。

**修法：构造函数收下 `Prefs`，行按真实值构建。**

```kotlin
internal class SettingsScreen(c: Context, p: Prefs, private val a: Actions)
internal class HomeScreen(c: Context, p: Prefs, private val a: Actions)
```

`debugRow = Ui.switchRow(c, "调试模式", null, p.debug())`、三个提示行
`!p.hideXxxHint()`、主题 / 解码两行直接填 `Prefs.themeName(...)` /
`Prefs.decoderName(...)`；首页的自动连接 / 屏幕方向 / 画面适配同理。
`Ui.switchRow` 设初值走的是 `setChecked(checked, false)`（不回调、不上屏
不播动画），所以构造期填真值是干净的。`refresh()` 保留 —— 它现在只应对
「弹窗上点了不再提醒再进设置页」这种外部改动，常见路径下 `setToggle` 比一遍
`isChecked()` 发现没差，整个函数空转。

### 49.2 抖音：能跳了，但跳过去是空的

VCODE 52 把数字 uid 的 scheme 排第一（47.1 按 1.47「能进 App」回退的），
用户实测结论：**能跳转，落地页空白**。这和 44.5 的记录完全一致 ——
抖音把 uid 加密了，对外只暴露 sec_uid，外部拿数字 id 拼的 profile 路由
它能认、却取不到内容。三轮实测（1.47 / 1.52 / 0.1）同一个结果，不是偶发。

**数字 uid 的 scheme 移出候选列表**，顺序改为：

```
① snssdk1128://user/profile/<sec_uid>   钉包名（第一轮）
② snssdk1128://user/profile/<sec_uid>   裸发（第二轮）  ← 1.45 实测直落主页走的就是这条
③ https://www.douyin.com/user/<sec_uid> 裸发            ← App Link / 浏览器
④ https://v.douyin.com/HoWf0eP3Dhc/     裸发            ← 分享短链兜底
```

1.45 的验收记录「点抖音：装了抖音直落主页」就是 sec_uid scheme **裸发**
走通的 —— 钉包名时抖音没有匹配的 activity，`startActivity` 抛异常，
`openSocial` 第一轮失败后第二轮裸发，系统才把它送进抖音。两轮结构正好
两种落点都覆盖。空白页比打不开更糟（用户原话「跳过去是空的」），
所以不再为了「至少能进 App」保留数字 uid 那条；要真正落内容得走开放平台
get-user-profile 的带签名跳转串（access_token + 服务端），这个应用没有。

### 49.3 手机屏幕行：字色跟其他行不一样

**现象**：首页「屏 幕」分组里，手机屏幕那行的分辨率文字颜色 / 粗细
看起来和别的行不一样。

**根因**：`HomeScreen.setResolutions()` 给两行的值**单独设了字色** ——
非「上次」的设成 `Ui.TEXT`（比行默认亮一档），「上次」的留 `Ui.DIM`。
而 `Ui.row` 构造时所有行的值本来都是 `DIM`。字重其实是全站一致的
（`label(..., medium)` 同一个参数），差的只有颜色。

**修法**：去掉两处 `setTextColor` 覆盖，一律用行默认的 DIM，和其他行
一模一样。「上次」的信息文字里已经带了（`· 上次` 后缀），不靠颜色也分得清。

### 49.4 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 53**（VNAME 仍 `0.1`，构建时刻看 `Ver.STAMP`）。
- 装机验证清单：① 开屏 / 进设置页，开关与值应一次到位、不再拨动；
  ② 点「抖音」应落在抖音内的本人主页（不是空白页）；
  ③ 首页两行分辨率文字与其余行同色。

## 50. 0.1 之后第五轮：出包前先混淆（R8）、抖音收敛成单条用户短链

VCODE 53 装机后一轮两条。

### 50.1 抖音：全部候选实测落空，改用用户指定的短链

前四轮挨个试过的候选，没有一条能让用户看到内容：

| 候选 | 结果 |
|------|------|
| sec_uid 的 scheme（钉包名） | 抖音没有匹配的 activity，抛异常 |
| sec_uid 的 scheme（裸发） | 能进 App，落地页空 |
| https 长链（App Link 接管） | 落地页空 |
| 数字 uid 的 scheme | 能唤起抖音，落地页空白（三轮实测一致） |

用户这轮直接指定 `https://v.douyin.com/jedVEHFUkuA/`。候选数组收敛成**单元素**，
走 `openSocial` 第二轮裸发（https 不进第一轮钉包名，见 46.1 的分析），
由系统 App Link 决定送进抖音还是浏览器。其余三条常量留档在
`DbgActivity` 的伴生对象里，文档各自注明「不在候选列表」，
要恢复改 `onDouyin` 的数组即可。

### 50.2 出包前加混淆：dex 步骤从 D8 换成 R8

用户要求「先对代码进行混淆再生成 apk」。工程没有 Gradle，但
build-tools 35 的 `d8.jar` 里同时带着 `com.android.tools.r8.R8` 入口类 ——
不用额外下载工具链。`build.sh` 第 4 步换成：

```bash
java -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 \
  --min-api 33 --release \
  --lib "$ANDROID_JAR" \
  --pg-conf proguard-rules.pro \
  --pg-map-output build/mapping.txt \
  --output build/dex build/app.jar libs/jar/*.jar
```

一次到位三件事：压缩（不可达代码整段删）、混淆（类/字段/方法改名）、
优化（full mode 全套）。APK 从 3,347,701 B 降到 **1,357,045 B**。

**standalone R8 不解析 manifest**（AGP 才会自动生成四大件的 keep），
所以 `proguard-rules.pro`（工程根，随仓库走）分四类手写：

1. **manifest 组件** —— `DbgApp` / `DbgActivity` 按全类名钉死
   （manifest 里写的就是全类名，系统按名字实例化，重命名 = 开机即崩），
   再加四大件和 View 构造器的通配兜底；
2. **反射入口** —— 重点是 `M3Deps`：它启动时按名字 `Class.forName`
   点名一整串 media3 / collection / guava / kotlin 类，名字一动就误判「缺件」，
   静默退回本地解码器（日志只有一行 Dependency check failed，极难查）；
   `LiveLoadControl` 被它按「类名 + 方法名」反射解析，整类保留；
   guava 的 `AbstractFuture` 静态初始化按字段名反射，`com.google.common.util.concurrent.**`
   整包保留；
3. **标准保留项** —— 枚举 `values()/valueOf()`（同时防 full mode 的枚举拆箱）、
   native 方法、`SourceFile,LineNumberTable`（保行号，崩溃日志才排得动）；
4. **`-dontwarn`** —— 输入 jar 里不存在的类。D8 不查缺类所以以前遇不到，
   R8 full mode 每条 missing class 都直接失败。实际踩到三个：
   `org.jetbrains.annotations.*`（fetch-deps.sh 没拉 org.jetbrains:annotations，
   CLASS 保留期运行时不读，无害）、`kotlin.annotations.jvm.UnderMigration`
   （media3 的 @NonNullApi 元注解引用，stdlib jar 里没有）、
   `androidx.media3.**`（media3 的库 R 类要 AGP 才生成，引用它的是下载通知
   那条本应用不用的路径）。

**映射表**：`--pg-map-output build/mapping.txt`（本轮 10.4MB），
日志里出现 `a.b.c()` 这类混淆名时拿它 retrace 还原。build.sh 会检查它存在，
缺失只告警不中断。

### 50.3 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**（自测跑在混淆前的 classes 上，覆盖不到
  混淆产物 —— 运行期风险以装机验证为准）。
- 出包 **VCODE 54**（VNAME 仍 `0.1`）。
-  dex 核验：`DbgActivity` / `DbgApp` / `LiveLoadControl` / media3 关键类名保留；
  `Ui` / `Prefs` 等已改名；新短链在 dex 里、旧短链已不在。
- 装机验证清单：① 能正常启动、进投屏（混淆后首要确认开机和三页切换）；
  ② 设置里选「Media3 硬解」时启动自检通过（日志 `Dependency check passed`，
  没有退回本地解码）；③ 点「抖音」落短链指向的页面。

## 51. 0.1 之后第六轮：源码目录 java → kotlin，重出 VCODE 55

没有功能改动的一轮，把 Java 时代的目录名收拾干净：

- `app/src/main/java/` → `app/src/main/kotlin/`（41 个 `.kt`，0 个 `.java`）
- `test/java/` → `test/kotlin/`（仍混着一个 `SelfTest.java` 入口，javac 不挑目录名）

Kotlin 约定 Kotlin-only 工程的源码根是 `src/main/kotlin/`。这次改动零功能影响：
kotlinc 不要求目录结构与包名对应、R8 规则按包名匹配、manifest 的 package 声明
独立于目录——重命名前后产物大小逐字节一致（1,357,045 B）就是证明。

跟随改动的路径引用 5 处：`check.sh` 的 `SRC_DIR`、`build.sh` 的 Ver.kt 注入路径
与 `SRC_DIR`、`build-test.sh` 的源码/测试目录变量。结构说明同步；
1986 / 2000 两处是历史章节记录，保留原样。

`build.sh` 第 [3/6] 步与 `check.sh` 的 javac 过渡分支现在彻底空转（注释里本就
写了「全迁完自然空转」），未删除，下轮可清理。

验收：`check.sh` 108 classes；`build-test.sh` 266 通过 / 0 失败；`build.sh`
全链路通过，出包 **VCODE 55**（VNAME 仍 `0.1`）。

## 52. 0.1 之后第七轮：补 R8 点名类keep（media3 自检误报）、小红书加 scheme 候选

VCODE 55 装机后两条，都冲着上一轮加的 R8 来。

### 52.1 「media3 依赖不全」——R8 把点名类改名了

**现象**：设置里把解码方式切成 media3，弹「media3 依赖不全，只能用本地解码」。
加混淆之前的版本没有这个问题。

**根因**：`M3Deps` 的依赖自检是**按类名 `Class.forName` 点名**——`CRITICAL` 里 18 个类
加 `m3Version()` 的 `MediaLibraryInfo`、`loadControlHoles()` 的 `LoadControl`。
上一轮写 `proguard-rules.pro` 时按包名保了 `androidx.media3.**` /
`androidx.collection.**` / `androidx.annotation.**` /
`com.google.common.util.concurrent.**`，但 `CRITICAL` 里有**三个类不在这些包里**：

| 类 | 属于 | 上一轮的规则 |
|----|------|------------|
| `com.google.common.collect.ImmutableList` | guava **collect** 包 | 只保了 util.**concurrent**，collect 没保 |
| `kotlin.Unit` | kotlin-stdlib | stdlib 也是 R8 的输入 jar，同样被改名/删掉 |
| `kotlin.enums.EnumEntries` | kotlin-stdlib | 同上 |

实测三个原名在 dex 里全部消失（引用跟着一起改，所以**运行不崩**，只是按名点不到）
——`forName` 三个全失败 → 自检误报「依赖不全」→ 拒绝切 media3。
这正是 50.2 标的风险「名字一动就误判缺件」，只是当时漏了这三个。

**修法**：`proguard-rules.pro` 里补一份 **`M3Deps.CRITICAL` 的镜像清单**，
18 个类逐个 `-keep`（大部分已被包级规则覆盖，显式写全防止以后调包级规则时再漏），
注释里写明「改 CRITICAL 时这里同步加」。

### 52.2 小红书跳转失效——设备侧深链失效，加 scheme 候选

**现象**：同一条 https 链接「之前正常、这个版本失效」。

**先排除自家问题**：URL 字符串、`onXiaohongshu` 调用链、混淆映射表全部核验完好
（映射里 `onXiaohongshu():2003 -> onClick`，R8 只是把接口调用内联进点击 lambda），
`openSocial` 两轮逻辑与加 R8 之前逐字一致。也就是说**代码侧行为和上一个好用的
版本没有区别**，失效发生在设备侧：小红书 App 升级后不再认
`www.xiaohongshu.com/user/profile/<id>` 这种 App Link 形态——和 44.5 抖音空白页
同一类问题（App 收了 intent 但不认链接，页面什么都不加载，失败被伪装成成功）。

**修法**：加一条 App 私有 scheme 候选排在 https 前面：

```
① xhsdiscover://user/<user_id>   钉包名（第一轮）   ← 走 App 自己的深链路由，绕开 App Link
② xhsdiscover://user/<user_id>   裸发（第二轮）
③ https://www.xiaohongshu.com/user/profile/<user_id>  裸发   ← 原候选，兜底
```

scheme 钉不上（无匹配 activity）就落回原来的 https，最坏情况等于现状。

**若仍失效**：设置里打开调试模式 → 点小红书 → 运行日志里 `Open 小红书 -> …` 能看到
两条候选各自的走向（`no handler for …` 是哪一轮没人接），拿日志来定位。

### 52.3 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 56**（VNAME 仍 `0.1`）。
- dex 核验：`Lcom/google/common/collect/ImmutableList;`、`Lkotlin/Unit;`、
  `Lkotlin/enums/EnumEntries;` 三个原名回归；`xhsdiscover://user/…` 新候选在。
- 装机验证清单：① 设置里切 media3 应直接切过去、不再弹「依赖不全」；
  ② 投屏用 media3 出画正常；③ 点「小红书」进 App 内本人主页。

## 53. 0.1 之后第八轮：没开调试就不提醒「去 Car+ 点连接」

VCODE 56 装机后一条：**没开调试的话，不需要提醒在 Car+ 里点一次「连接」。**

### 53.1 根因：操作指引走了「不受开关约束」的那条路

`goCarPlus()` 拉起 Car+ 成功后提示「在 Car+ 里点一次『连接』，然后按返回键
切回本应用」，走的是 `notifyUser()` → `alert()`。而工程里两条提示出路
分工是明确的：

| 出路 | 语义 | 调试关时 |
|------|------|---------|
| `hint()` | 过程说明 / 操作指引，排障语境 | 不显示（1.29 起） |
| `notifyUser()` → `alert()` | **失败**，必须让人知道 | 照显示（toast 兜底） |

这条「去点一次连接」是拉起成功后的**下一句操作指引**，不是失败 ——
Car+ 已经被拉到前台，正式用户看到它出现就够了，「去点连接」是排障
语境下才需要的。1.29 定 hint 只跟调试开关走时，它被留在了 alert 侧。

### 53.2 修法

```kotlin
if (CarPlusLauncher.launch(this)) {
    hint("在 Car+ 里点一次「连接」，然后按返回键切回本应用")   // ← 原 notifyUser
} else {
    notifyUser("拉起 Car+ 失败，日志里有原因")                 // 失败，保持
}
```

`goCarPlus()` 是三条路的汇点（首页「去 Car+」按钮、自动连接自动拉起、
重连），改一处全覆盖。同一函数里另外两条 ——「本机没有 Car+」和
「拉起 Car+ 失败」—— 是失败，继续走 `notifyUser()`，调试关时也照提示。
`notifyUser` 的注释同步改成「只有失败走这里」，免得以后再把指引挂上去。

### 53.3 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 57**（VNAME 仍 `0.1`）。
- 装机验证：① 调试关时点「开始连接」/走重连，Car+ 被拉到前台，
  不再弹「去点一次连接」；② 调试开时该指引照旧在投屏页胶囊里出现；
  ③ 没装 Car+ 时「本机没有 Car+」提示不受影响。

## 54. 0.1 之后第九轮：关于页补「构建」行，让每包自证身份

VCODE 57 交付后，用户**原话重报**了第 53 章刚修的那条：「没开调试模式的话，
点击连接后不需要弹出 在 Car+ 里点一次『连接』……的通知」。

### 54.1 先证明修复就在交付的包里

全工程扫一遍，这句话只有一处出口（`goCarPlus()` 成功分支），53 章已从
`notifyUser()` 改成 `hint()`；`hint()` 首行就是 `if (prefs?.debug() != true) return`，
调试关时**任何页面都不会显示**（首页连 toast 兜底都没有——`hint` 不像 `alert`
那样回落 toast）。时间链佐证：源码 20:27 改定 → class 20:36 编译 →
APK 20:37 打包，交付的 VCODE 57 确实含修复。结论：用户看到的是 ≤56 旧包
的行为（那条路在首页是 toast 弹出）。

### 54.2 为什么会反复拿旧包说新事：版本不可分辨

`Ver.VERSION` 恒为 `0.1`，关于页版本行只有这两个字；构建时刻 `Ver.STAMP`
只出现在三个地方——崩溃报告、启动日志（`★ CarLink Monitor started, build …`）、
`DbgApp` 的进程起始日志，**全都要求调试模式开着才看得到**。于是
VCODE 56 / 57 在用户眼里长得一模一样，装了旧包也无从知晓。

### 54.3 修法：关于页加「构 建」一行

```kotlin
ver.addView(Ui.row(c, "版本", null, Ver.VERSION, false, click = null).view)
Ui.divider(ver, c)
ver.addView(Ui.row(c, "构建", null, Ver.STAMP, false, click = null).view)
```

`STAMP` 精确到分钟、每包唯一；关于页是调试关着也能看到它的唯一界面。
以后报问题先对这一刻：版本行对 VNAME，构建行对「我交付时说的时间」。

### 54.4 验收

- `check.sh`：41 kt → **108 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 58**（VNAME 仍 `0.1`）。
- 装机验证：① 关于页「构 建」行显示 `2026-10-25 20:xx`（与本轮交付时刻一致）；
  ② 确认装的是新包后，调试关 + 点「开始连接」：Car+ 照旧被拉到前台，
  但不再弹「去点一次连接」——若仍弹，拿关于页构建行的时间来对。

## 55. 0.1 之后第十轮：状态栏保活、连接状态提示、重连/退出按钮

用户原话：**「增加状态栏保活，提示连接状态，同时带重连、退出按钮。」**

### 55.1 为什么需要它：进程被掐一次，七条 TCP 全没

CarLife 会话自 1.41 起是**进程级**的（`sharedLink`）：按 Home 回桌面、
Activity 被系统收走，链路都不断。但只要进程被 ColorOS 当「后台应用」
掐一次，一切归零。前台服务 + 常驻通知是应用层唯一能正大光明赖着不走的
办法 —— 系统会永远把这个进程当成「用户看得见的东西」养着。

新增 `KeepAliveService`（前台服务），通知内容：

```
┌──────────────────────────────────────┐
│ [icon] 投屏中 · 1920×1080 · 16:9      │   ← 标题就是连接状态
│        点通知回到应用                 │   ← 副标题
│        [ 重连 ]  [ 退出 ]             │   ← 两个按钮
└──────────────────────────────────────┘
```

状态文案跟着链路走（`onState` / `onRoundEnd` / `reconnect` 实时同步）：
「等待 Car+ 连接」→「正在连接 3/7」→「投屏中 · 1920×1080 · 16:9」，
自动重连时「自动重连中 · <原因>」。分辨率只在 SPS 真给过尺寸时才进标题
—— 协商值和「上次」会被误读成当前画面大小。

### 55.2 Service 与 Activity 的分工：Service 不碰链路

链路、解码器、UI 全在 `DbgActivity` 上，Service **只管通知**：

- 状态由 Activity 推过来（`update()`），Service 只画文字；
- 「重连 / 退出」点击后：Activity 活着就经弱引用直达
  （`notifyReconnect()` / `notifyExit()`）；被收走了才走兜底 ——
  重连 = 带 extra 拉起 Activity（`onNewIntent` 里接），
  退出 = 服务自己断掉进程级链路（`DbgActivity.dropLinkForExit()`）。

弱引用挂载点在 `onStart`，**故意不在 `onStop` 摘**：按 Home 回桌面时
Activity 只是停下，通知按钮还该直达它（`quit()` 在后台也能
`finishAndRemoveTask()`）；只有 `onDestroy` 才摘，让后续点击走兜底。

启动/停止规则跟着「用户到底要不要连着」走：

| 时机 | 动作 |
|------|------|
| `startSession()`（点开始连接 / 自动连接 / 重连复位） | 启动保活 |
| `quit()`（退出）/ `stopConnect()`（主动断开） | 停止 + 撤通知 |
| `onDestroy` 且 `quitting` | 双保险撤通知 |
| 按 Home / Activity 被收走 | **不动**（这正是保活的意义） |

### 55.3 踩到的坑

1. **没有 R 类**。这个工程没有 AGP，kotlinc 期不存在 `R` ——
   `R.drawable.ic_notify` 直接 unresolved，还连带把整条 builder 链
   全变成 error type。改用 `resources.getIdentifier("ic_notify", …)`
   按名字查资源表拿真 id，`applicationInfo.icon` 兜底。
2. **前台服务类型**。targetSdk 36 要求 `startForeground` 带类型，
   Android 14 起与 manifest 声明不一致直接抛。选 `mediaPlayback`
   —— `dataSync` 在 Android 15+ 有每日 6 小时累计上限，超时挂起；
   mediaPlayback 没有，且语义就是「后台持续解码播放视频」。
3. **兜底退出不撤通知 = 划不掉的孤条**。`setOngoing(true)` 的通知
   不会随 `stopSelf()` 消失，`onExit` 兜底路径必须显式
   `stopForeground(STOP_FOREGROUND_REMOVE)`。
4. **通知小图标与启动图标同源**。`build/gen_notify_icon.py` 读
   `ic_launcher_monochrome.xml` 的三条 path，用 VectorDrawable 的
   group 变换（scale 0.62 + translate 20.52）缩到 24dp 网格 ——
   外径 14.9dp，不动 pathData 里的任何数字（弧命令标志位也不会被误改）。
5. **通知运行时权限**。Android 13+ 没有 `POST_NOTIFICATIONS` 常驻通知
   不显示（服务照跑），`onCreate` 里弹一次系统申请，用户不给也不强求。

### 55.4 验收

- `check.sh`：42 kt → **110 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 59**（VNAME 仍 `0.1`）。
- dex 核验：`KeepAliveService` 类名保留（manifest 实例化，
  proguard-rules.pro 已加显式 keep）。
- 装机验证清单：① 点「开始连接」后状态栏出现常驻通知，文案随
  连接进度变（等待 → n/7 → 投屏中 · 分辨率）；② 按 Home 回桌面，
  投屏继续、通知在；③ 点通知「重连」应断开旧会话并重新拉起 Car+；
  ④ 点「退出」应断链、关应用、通知消失；⑤ 不想要通知时在系统设置里
  关掉本应用通知权限即可，功能不受影响。

---

## 56. 0.1 之后第十一轮：通知的「重连 / 退出」与界面按钮同源，退出即通知消失

用户原话：

> 下拉通知的重连、退出作用保持跟APP内的一致，也就是点重连就发起重连，
> 点退出就退出APP。通知跟随APP退出而消失。

第 55 章交付的通知是「能显示、能点」，但**点了不生效**。根因不在按钮
本身，而在「界面把 handle 交给服务」那一步失败了。

### 56.1 根因：挂载点挂在一个还不存在的实例上

原来 `DbgActivity.onStart` 里：

```kotlin
fun attachHost(a: DbgActivity) {
    instance?.host = WeakReference(a)   // ← instance 此刻是 null
}
```

`startForegroundService` 只是把 Intent **排进主线程消息队列**；Service 的
`onCreate` 要等当前这条 Activity 消息（onCreate→onStart→onResume）整段处理
完才会执行。于是 `onStart` 里挂载时 `instance` 必然还是 null，`instance?.`
把这次挂载静默吃掉了 —— **宿主引用永远是 null**。

后果正好是用户看到的两条：

| 通知按钮 | 实际走的路径 | 用户看到 |
|---------|------------|---------|
| 重连 | 兜底：`startActivity` 带 extra 拉起 Activity（后台启动可能被 ROM 拦） | 没反应 / 隔一会儿才回到应用 |
| 退出 | 兜底：`dropLinkForExit()` 断链、撤通知，**但不执行 `finishAndRemoveTask`** | 链路断了、通知没了，**应用界面还开着** |

### 56.2 修法

1. **挂载点搬到伴生对象**。`host` 从实例字段改成 `companion object` 里的
   静态槽位，`attachHost` / `detachHost` 不再依赖 `instance` —— 先挂上，
   服务什么时候创建都能读到。
2. **按钮 = 界面按钮的同一个入口**，Service 里不做第二套语义：

   | 通知按钮 | Service 派发 | 界面按钮 |
   |---------|-------------|---------|
   | 重连 | `notifyReconnect()` → `reconnect()` | `smallButton("重连") { reconnect() }` |
   | 退出 | `notifyExit()` → `quit()` | `smallButton("退出") { quit() }` |

   退出这条尤其重要：`quit()` 里才有 `releaseGesture()`、半关等待、
   `finishAndRemoveTask()`、`KeepAliveService.stop(this)` 这一整套。
3. **`alive` 标志**。弱引用的 referent 在 Activity `onDestroy` 之后、
   被 GC 之前仍能 `get()` 出非 null —— 往那儿派发，`quit()` / `reconnect()`
   一样落空。新增 `DbgActivity.alive`（onCreate 置 true、onDestroy 开头置
   false），服务只认「活着」的宿主：

   ```kotlin
   private fun liveHost(): DbgActivity? {
       val a = host?.get() ?: return null
       return if (a.alive) a else null
   }
   ```
4. **退出兜底也清任务卡**。界面真没了时，`dropLinkForExit()` 之后再用
   `ActivityManager.appTasks` 逐个 `finishAndRemoveTask()` —— 「退出」就应该
   从最近任务里消失，不留一个点开白屏的空壳。
5. **`wanted` 闸门**。`stop()` 置 false、`start()/update()` 置 true，
   `onStartCommand` 开头丢掉「已经停过之后才到的残留 Intent」。没有这道闸，
   退出瞬间还在队列里的 `ACTION_UPDATE` 会把服务重新拉起来，状态栏就又冒出
   一条划不掉的孤条 —— 这是「退出后通知还在」的第二条成因。
6. **`quit()` 的 `link == null` 早退分支补 `stop()`**。这条分支绕开了
   quit 主体，以前会留着一条「已断开」的常驻通知。
7. **状态推送收成唯一入口 `pushKeepAlive()`**。退出 / 主动断开是「先撤通知、
   再后台断链」，而断链过程里链路仍会回调 `onState("已断开")` —— 那一下如果
   照常推过去，`update()` 会把 `wanted` 置回 true，刚撤掉的通知立刻复活。
   现在 `quitting || !linkWanted` 时一律不上屏；`update()` 在「实例还在但
   `wanted == false`」时也只丢弃、不复活。

### 56.3 通知为什么必然跟着退出消失

`setOngoing(true)` 的前台通知**不会因为 `stopSelf()` 自己走**，必须显式
`stopForeground(STOP_FOREGROUND_REMOVE)`。现在这条路径收敛成一处：

```
界面「退出」 ─┐
             ├→ quit() → KeepAliveService.stop(this)
通知「退出」 ─┘              ├ wanted = false        （挡住残留 Intent）
                            ├ stopForeground(REMOVE)（撤掉常驻通知）
                            └ stopSelf + stopService（服务真退）
                            ↓
                     onDestroy: alive = false → detachHost
                     （quitting 时再 stop 一次，幂等）
```

「主动断开」（`stopConnect`）走同一条 `stop()`；按 Home 回桌面**不走**，
链路与通知都保留 —— 那正是保活的意义。

### 56.4 验收

- `check.sh`：42 kt → **110 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 60**（VNAME 仍 `0.1`，1,361,213 B）。
- dex 核验：`Ignore stale start` / `finish app tasks failed` /
  `Notification exit: dropping` 均在包内；三大组件全类名保留；
  `DbgActivity.class` 常量池含 `pushKeepAlive` / `alive`，
  `KeepAliveService.class` 含 `liveHost` / `wanted`。
- 装机清单：① 投屏中下拉通知，点「重连」→ 应断开旧会话、拉起 Car+、
  通知标题变「重连中…」再变回「投屏中 · 分辨率」；② 点「退出」→
  断链、应用关闭、**通知立刻消失**；③ 按 Home 回桌面 → 链路与通知都在；
  ④ 应用已从后台被系统收走时点「退出」→ 通知消失、最近任务里无残留空壳。

---

## 57. 0.1 之后第十二轮：抖音换主页长链、通知去进度、退出后通知必须消失

用户三条：

> 抖音链接改成 https://www.douyin.com/user/MS4wLjABAAAAT1O314XZ-gbhkc5Vx_10HKTFSBfRCVyJhI9YdFaf204
> 应用退出后，那个通知还在显示。另外，通知显示的进度跟APP进度不一致，干脆不显示进度好了。

### 57.1 抖音：短链 → 主页长链

`DOUYIN_URL` 从 `https://v.douyin.com/jedVEHFUkuA/` 换成
`https://www.douyin.com/user/<sec_uid>`（= 常量 `DOUYIN_WEB`，由
`DOUYIN_SEC_UID` 派生，账号本身不变就不会失效）。短链改名 `DOUYIN_SHORT`
留档 —— R8 会把没人引用的常量删掉，要换回来改 `DOUYIN_URL` 一行即可。

https 候选仍然只走 `openSocial` 的第二轮**裸发**（第一轮只给非 http 钉包名，
见 46.1）：送进抖音还是浏览器由系统 App Link 决定，钉包名会把「App 不认这个
链接形态」伪装成成功。

### 57.2 通知不再显示进度

原来的标题带 `正在连接 3/7`、副标题带 `3/7 通道`、投屏中还叠分辨率。问题是
**通知的刷新走系统通道**（LOW 渠道还会被合并/延后），和界面上的计数天然不同步，
两个数字对不上反而让人以为连接出问题。

现在只报阶段，一律不带数字：

| 状态 | 标题 | 副标题 |
|------|------|--------|
| 等待 Car+ | `等待 Car+ 连接` | `点通知回到应用` |
| 建链中 | `正在连接…` | 同上 |
| 已连满 | `投屏中` | 同上 |
| 重连中 | `重连中…`（按钮字变「重连中…」） | 同上 |
| 已断开 | `已断开` | 同上 |

### 57.3 退出后通知残留：三条加固

1. **`onTaskRemoved()`** —— 用户从最近任务划掉卡片时回调（服务还活着才会来）。
   在用户心里这就是「退出应用」：断链 + 撤前台 + cancel + stopSelf。这个信号
   比在 `onDestroy` 里猜 `isFinishing` 干净得多 —— 个别 ROM 在「返回桌面」时
   也会 finish Activity，用 `isFinishing` 判会把 1.41 修好的「回桌面不断链」
   又搞坏。
2. **`stop()` 里加 `NotificationManager.cancel(NOTIF_ID)`**。状态更新走的是
   `notify()` 而不是每次都 `startForeground`，个别 ROM 会留下一个「不与前台
   服务绑定」的副本，只撤前台撤不掉 —— 这正是「应用退出了通知还在」。
3. **`onDestroy` 再兜一次**：`stopForeground(REMOVE)` + `cancel`，覆盖
   「实例被系统回收、没走 stop()」的路径。

### 57.4 什么情况通知该留、什么情况该走

| 用户动作 | 链路 | 通知 |
|---------|------|------|
| 点「退出」（界面或通知按钮） | 断 | **消失** |
| 从最近任务划掉卡片 | 断 | **消失** |
| 主动「断开」连接 | 断 | **消失** |
| 按 Home / 返回回桌面 | 不断（保活） | **保留** |
| 进画中画 | 不断 | **保留** |

最后两行是保活的本意：投屏要在后台继续跑，通知就是那个「正在投屏」的可见凭证。

### 57.5 验收

- `check.sh`：42 kt → **110 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 61**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- dex 核验：`https://www.douyin.com/user/MS4wLjABAAAA…RCVyJhI9YdFaf204`
  完整在包内；`Task removed by user` / `stop requested: foreground removed`
  在包内；短链已被 R8 作为未引用常量删除（留档在源码）。

---

## 58. 0.1 之后第十三轮：抖音改回短链、设置页加「画中画」开关

用户两条：

> 还是改回之前的短链接吧，长链接点击会跳转浏览器，短链接跳转抖音APP。
> 另外，设置中加入画中画的开关，默认打开，放投屏那一类。

### 58.1 抖音：长链退回短链（实测结论）

上一轮换成 `https://www.douyin.com/user/<sec_uid>` 后，用户实测**会跳浏览器**；
短链 `https://v.douyin.com/jedVEHFUkuA/` 才落进抖音 App。

原因在 App Link 的注册方式：短链是**分享体系发的码**，抖音为它注册了跳转规则；
账号主页的长链是普通 https 页面，装了 Chrome 的机器上由浏览器的 intent-filter
抢走 —— `openSocial` 第二轮是**裸发**（不钉包名），系统挑谁都算「成功」，
我们这边无法干预。要钉包名又会把「抖音不认这个链接」伪装成成功，更糟。

所以 `DOUYIN_URL` 恢复到 `DOUYIN_SHORT`，长链 `DOUYIN_WEB` 继续留档。

**编译期坑**：`const val DOUYIN_URL = DOUYIN_SHORT` 要求 `DOUYIN_SHORT`
**先声明** —— Kotlin 的 const 初始化不能向后引用另一个 const，写反了直接报
`variable 'DOUYIN_SHORT' must be initialized`（不是运行期才炸）。

### 58.2 设置 → 投 屏 → 画中画（默认开）

新增 `Prefs.pip()` / `setPip()`（键 `pip`，默认 `true`，照例 `commit()` 同步落盘），
设置页「投 屏」分组里排在「解码方式」下面一行 `Ui.switchRow`。

关掉之后的行为（三处守卫，缺一不可）：

| 位置 | 开（默认） | 关 |
|------|-----------|-----|
| `enterPip()` | 缩成浮窗 | 直接 `backToDesktop()`，会话不断 |
| `onUserLeaveHint()`（Home/多任务） | 进浮窗 | 什么都不做，正常退后台 |
| `syncBackCallback()`（返回手势路由） | 会话活着 → 我们接管转 PiP | 改为交给系统回调 → **纯回桌面 + 预测式返回动画** |

第三条是这次顺手改的：只把 `enterPip` 挡掉的话，返回仍由我们接管、走
`moveTaskToBack`，没有预测式动画，手感和别的应用不一样。既然画中画关了
「回桌面」就是唯一归宿，不如直接让系统回调去播那个动画。

`pipOn()` 在 `prefs` 未就绪时返回 **true** —— 不能因为一次时序问题让老用户
突然失去浮窗（保持 1.44 以来的行为）。

### 58.3 验收

- `check.sh`：42 kt → **110 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 62**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- dex 核验：短链 `https://v.douyin.com/jedVEHFUkuA/` 在包内；长链
  `https://www.douyin.com/user/` 已被 R8 当未引用常量删掉（符合预期）；
  设置行「画中画」、日志 `Picture-in-picture:` / `PiP disabled in settings` 在包内。
- 装机清单：① 关于页点抖音 → 应直接进抖音 App（不再跳浏览器）；
  ② 设置 → 投 屏 → 看到「画中画」且默认开着；③ 关掉它，投屏中按返回/Home →
  直接回桌面、不出现浮窗，通知仍在、链路仍在；④ 再打开它，行为恢复浮窗。

---

## 59. 0.1 之后第十四轮：通道从七条改成六条（删掉 9440）

用户对照公开资料复核后指出：

> 根据其他公开资料，只有 6 通道，将 9440 去掉。
>
> | 端口 | 通道 | 帧头 |
> |------|------|------|
> | 7240 | CMD（握手/控制） | 8 字节 |
> | 8240 | VIDEO（H.264 裸流） | 12 字节 |
> | 9240 | MEDIA（媒体 PCM） | 12 字节 |
> | 9241 | TTS（导航语音 PCM） | 12 字节 |
> | 9242 | VR（语音识别，暂不消费） | 12 字节 |
> | 9340 | CTRL（触摸/硬按键） | 8 字节 |
>
> ⚠️ 不存在 9440 端口；7241~7244 也不存在（早期资料猜测，已从实现移除）。

### 59.1 这条「多出来的通道」造成的实际症状

9440 从来没连上过（Connection refused），但当时的实现是**只对 CMD 的失败做
重试与中止**，其余通道连不上只打一条 warn 就往下走 —— 所以流程看起来完全正常，
坏的是**计数**：

| 位置 | 原来算出来的 | 真实情况 |
|------|------------|---------|
| 首页进度条 | 七段（`CarlifeChannel.entries.size`） | 永远差最后一段不亮 |
| 状态副标题 | 「已连 6/7」 | 通道早就齐了 |
| 断开日志 | `half-closed 6/7, peer EOF 6/7` | 分母本身就是错的 |
| **「投屏中」判定** | `connected >= total` → 6 >= 7 永假 | **状态永远停在「正在连接」** |

最后一行才是重点：因为 `all` 永远为假，`onState` 里那条
`connected >= total` 的分支从来没走进过，界面上「投屏中」这个状态
实际上是不可达的。删掉这条幽灵通道，`entries.size` 变成 6，六条全连上
才真的等于「全部就位」。

### 59.2 改法：删声明，其余全靠 `entries.size` 自动跟随

```kotlin
enum class CarlifeChannel(port, headerSize, maxBody) {
    CMD(7240, 8, 0x7fff),
    VIDEO(8240, 12, 0x200000),
    MEDIA(9240, 12, 0x200000),
    TTS(9241, 12, 0x200000),
    VR(9242, 12, 0x200000),
    TOUCH(9340, 8, 0x7fff);      // ← 原来是 TOUCH(...);  DATA(9440, 8, 0x7fff)
}
```

**只有枚举里那一行需要删**。计数、进度条、文案、断开统计全部由
`CarlifeChannel.entries.size` / `CHANNEL_COUNT` 派生：

```
CarlifeChannel.entries.size
  └─ CarlifePlusLink.CHANNEL_COUNT
       ├─ notifyState(…, ok, CHANNEL_COUNT) → 「已连接 n/t」
       ├─ 断开日志 half-closed n/t / peer EOF n/t
       ├─ DbgActivity：状态副标题「已连 n/t」、日志、通道满判定
       └─ HomeScreen.setChannels()：进度条段数（Array(total)）
```

这正是当初把端口写进枚举、而不是散落成 `const val PORT_DATA = 9440` 的理由 ——
删一条通道是**一行**的事，不是十处 grep。

同时把散在 10 个文件里「七通道 / 七条 socket / 七个监听端口」的注释
统一改成「六」，免得下次读代码的人再被旧注释误导。

### 59.3 自测同步

`SelfTest.testChannels()` 里两条断言原本把 9440 钉在案上：

```java
check("七条通道齐全", CarlifeChannel.values().length == 7);
check("按端口能反查", CarlifeChannel.ofPort(9440) == CarlifeChannel.DATA);
```

改成：

```java
check("六条通道齐全", CarlifeChannel.values().length == 6);
check("按端口能反查", CarlifeChannel.ofPort(9340) == CarlifeChannel.TOUCH);
check("9440 不存在（早期资料的猜测端口）", CarlifeChannel.ofPort(9440) == null);
```

**反查断言换成 TOUCH 而不是直接删掉**：`ofPort()` 是这条链上唯一还按端口
反查的地方，删了就没覆盖了。另外补一条正向断言「9440 必须查不到」——
把「不该存在」这件事也钉进自测，比只写在注释里可靠。

### 59.4 验收

- `check.sh`：42 kt → **110 classes**，OK。
- `build-test.sh`：**267 通过 / 0 失败**（新增 1 条 9440 断言）。
- 出包 **VCODE 63**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- 产物核验（`javap -c` 反查编译产物，dex 里端口是 int 常量、grep 字符串无效）：
  `CarlifeChannel` 的静态初始化是 `bipush 6` + `7240 / 8240 / 9240 / 9241 /
  9242 / 9340` 六个端口，**没有 9440**，也没有 `DATA` 常量字段。

---

## 60. 0.1 之后第十五轮：整体回退第 59 章，恢复七通道（保留 9440）

用户：

> 撤销上个版本的所有改动，还是改回 7 通道的说法，多出来的 9440 不影响，
> APP 正常运行的。

### 60.1 回退范围

第 59 章把 9440（DATA）从枚举里删掉了，连带着把「七」的文案全改成「六」、
把自测里两条断言也改成了六条。这一轮**整体回退**：

| 位置 | 59 章（六条） | 现在（回到七条） |
|------|-------------|----------------|
| `CarlifeChannel` | 六个常量，`TOUCH` 收尾分号 | `TOUCH(9340,…)` + `DATA(9440, 8, 0x7fff)` |
| 类头注释 | 「本机六通道」+ 删 9440 的说明 | 「本机七通道」，端口清单含 `DATA 0x24e0` |
| `CarlifeFrame` | 「8 字节头（CMD / TOUCH）」 | 恢复 `（CMD / TOUCH / DATA）` |
| 各文件零散注释 | 六条 socket / 六条通道 / 六个端口 … | 全部恢复成「七」 |
| `SelfTest.testChannels` | `length == 6`，`ofPort(9340)`，额外一条 `ofPort(9440) == null` | `length == 7`，`ofPort(9440) == DATA`，删掉那条 null 断言 |

回退后自测从 267 项回到 **266 项**（多出来那条就是第 59 章加的 9440 断言）。

### 60.2 为什么留着 9440 是对的

这一条**不影响主流程**，因为连接是「尽力而为」的：

```kotlin
for (ch in CarlifeChannel.entries) {
    if (ch == CarlifeChannel.CMD || !running) continue
    if (connect(ch, true)) ok++ else AppLog.w("CarLife+", "$ch failed to connect")
}
```

只有 **CMD** 的失败会重试并最终中止（它是握手的唯一出入口）；其余通道失败只打一条
warn 就继续。所以 9440 连得上就多一条通道，连不上也只是日志里多一行 warn ——
用户实测「APP 正常运行」。

### 60.3 留下的那条注释

`CarlifeChannel` 类头留了一段说明，写明「公开资料有时只提到六条，但 9440 保留、
不要再删一遍」，附上这一轮的回退记录。理由很实际：删它要连带改枚举、自测断言和
十来个文件里的计数文案，而收益是零 —— 下次再有「资料说只有六条」的念头时，
这段注释能省掉一整轮返工。

### 60.4 验收

- `check.sh`：42 kt → **110 classes**，OK。
- `build-test.sh`：**266 通过 / 0 失败**。
- 出包 **VCODE 64**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- 产物核验（`javap -c`，dex 里端口是 int 常量，grep 字符串无效）：
  静态初始化 `bipush 7`，端口 `7240 / 8240 / 9240 / 9241 / 9242 / 9340 / 9440`，
  `DATA` 常量字段回来了。

---

## 61. 0.1 之后第十六轮：编码分辨率按 hypercar 的档位吸附（0x18007 不再写死 1920×1080）

用户：

> 看一下 hypercar 是如何将车机端分辨率写为 CarLife 默认分辨率的，并将它迁移到我们这边。
> 不需要增加选项，因为用户可以手动改成其他分辨率，自适应跟拉伸还是有用的。

### 61.1 hypercar 的做法（读源码得到的结论）

它扮演 HU（车机），分辨率从**车机 `/info`** 拿，然后走三步：

```
/info displays[0] {width,height}
  → 按宽高比吸附到 CarLife 档位        rust-core/src/airplay.rs:275-303
       aspect >= 2.4 → 1920×720（24:9）
       否则          → 1920×1080（16:9）
  → 规整：宽封顶 1920、宽高向 16 取整    rust-core/src/carlife.rs:1441 safe_carlife_encoder_size
  → VIDEO_ENCODER_INIT 0x18007 下发     rust-core/src/carlife.rs:900-925
  → 手机在 0x10008 回报**实际**尺寸，以它为准（画布 / 触摸坐标都跟着换）
```

关键实测结论（它文档里写死的）：公版 CarLife **只吃这两种比例**，中间值会被它自己
乱夹 —— 请求 `2400×1080` 得到的是 `1920×720`（比例从 2.22 掉到 2.67，画面横向压扁）。
所以「尽量贴住屏幕」是错的，**先吸附到档位，剩下的比例差交给显示端**才对。

### 61.2 我们这边对应的位置

我们扮演车机侧，声明分辨率的唯一出口就是 `0x18007`
（= CarLife 的 `VIDEO_ENCODER_INIT`，载荷 `{1:宽, 2:高, 3:帧率}`）。原来是：

```kotlin
reply(MSG_ENCRYPT_READY, Pb.videoFormat(1920, 1080, 30), "encrypt ready + video format")
```

写死 1920×1080 等于假定「车机屏幕永远是 16:9」。我们没有真车机，**车机屏就是这台手机
的屏**（现场是 2780×1264，2.20:1），所以按它的真实宽高比吸附才对得上。

新增 `EncodeSize.kt`（纯逻辑，可单独自测），`CarlifePlusLink` 加一个可设的
`encodeSize`，由 `DbgActivity.onCreate` 把 `screenSize()` 交进去：

```
screenSize() getRealMetrics            // 竖着量也行，内部按长边/短边算比例
  → EncodeSize.snap(w, h)              // 2.4 分界，两档吸附
  → CarlifePlusLink.setCarScreen()     // 记一条日志：屏幕 → 档位（含 was …）
  → 0x18007 载荷用这个值
```

### 61.3 与 hypercar 故意不同的两处

| 点 | hypercar | 我们 | 为什么 |
|---|---|---|---|
| 16 对齐 | `safe_carlife_encoder_size` 把 `1080` 取整成 `1088` | 档位常量**原样发出** | 1080 正是 CarLife 自己的默认值；编码器本来就按 1088 补边再裁（我们的解码日志一直是 `输出格式 1920x1088 crop=1920x1080`）。改成 1088 只会让比例从 1.778 飘到 1.765，换不来稳定性 |
| 尺寸来源 | 车机 `/info` | 本机 `getRealMetrics()` | 我们没有真车机，自己就是车机 |

16 对齐那条规则没删、写进注释留档：将来若要声明**非档位**尺寸（比如用户自定义），
`744/16 = 46.5` 这类值会让 `MediaCodec.configure()` 静默失败（握手全过、8240 一帧不出）。

### 61.4 顺带补上「以实际值为准」的日志

`0x10008` 里手机报的是**它实际采用的**尺寸，可能被编码器夹过。原来只打一行
`Peer video format …`，现在会比对请求值：

```
Peer video format 1920x1080@30, as requested (the real size still comes from SPS)
Peer video format 1920x720@30  - we asked 1920x1080, the peer clamped it
```

不一致时画面尺寸/触摸坐标都跟着实际值走，没有这条日志就只剩「比例怎么突然变了」。

### 61.5 没有新增任何设置项

按用户要求：不加选项。想换分辨率仍然走**手动**那条路（Car+ 自己的设置），
档位吸附只负责「默认该报什么」。两个档位之间剩下的比例差，由投屏页的
**自适应 / 拉伸**吸收 —— 那两颗按钮本来就干这个。

本机的实际结果（可对照日志）：屏幕 `2780×1264`（2.20:1 < 2.4）→ **16:9 档
1920×1080**，与改动前同值；只有 ≥2.4:1 的宽屏才会变成 24:9 档 `1920×720`。

### 61.6 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**274 通过 / 0 失败**（新增 8 条档位断言；`EncodeSize` 加进
  `LOGIC` 列表，否则自测编译器不认识它）。
- 出包 **VCODE 65**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- dex 核验：`Encoder size for 0x18007` / `16:9 档` / `24:9 档` /
  `the peer clamped it` 均在包内。
- 装机清单：① 连接时日志应有
  `Encoder size for 0x18007: screen 1264x2780 (aspect 2.20) -> 1920×1080（16:9 档）`；
  ② 接着是 `Peer video format 1920x1080@30, as requested`（若显示
  `the peer clamped it` 说明 Car+ 又夹了一次，把那行发我）；
  ③ 画面比例与之前一致，自适应/拉伸照旧可用。

---

## 62. 0.1 之后第十七轮：0x18007 直接报屏幕原生尺寸（不再吸附 1920 档位）

用户：

> 现在不是公版 CarLife，实测 HyperCar 运行后，默认分辨率是屏幕分辨率。

### 62.1 上一轮的前提被实测否掉了

第 61 章照 hypercar 的旧结论实现「按宽高比吸附到两档」：

```
aspect ≥ 2.4 → 1920×720（24:9）
否则          → 1920×1080（16:9）
```

那条结论成立的前提是**公版 CarLife 只吃这两档、中间值会被它自己夹歪**。但现场的
Car+ 不是公版：hypercar 在它上面跑起来，**默认输出的就是屏幕分辨率**，并没有被夹回
1920。也就是说我们是在替对端「提前自我限制」—— 在 2780×1264 的屏上主动声明
1920×1080，纯属白丢一截清晰度，对端完全吃得下。

### 62.2 改法：只做朝向归一 + 偶数对齐

`EncodeSize` 删掉档位常量与 `ULTRA_ASPECT` 分界，`snap()` 现在只有三步：

```
snap(sw, sh)
  ├ 拿不到屏幕（< 320×240）→ 兜底 1920×1080（= 改动前的行为）
  ├ 朝向归一   max → 宽，min → 高（竖屏 1264×2780 也认）
  └ 偶数对齐   down 取偶（4:2:0 要求宽高偶数，向下不越界）
```

本机结果：`1264×2780` → **`2780×1264`**，与屏幕 1:1。

**不做 16 对齐**（hypercar 的 `safe_carlife_encoder_size` 会做，`1080 → 1088`）：
我们是车机侧，真正配置编码器的是 Car+ 自己，声明值只是「我希望多大」，它内部该补边
就补边（我们的解码日志一直是 `输出格式 1920x1088 crop=1920x1080`）。替它提前取整只会
让比例漂一点，换不来稳定性。

只留一个 `MAX_EDGE = 4096` 的兜底：超了按比例缩回（手机屏不可能到，纯挡异常入参）。

### 62.3 日志

```
Encoder size for 0x18007: screen 1264x2780 (aspect 2.20) -> 2780×1264（2.20:1） [native]
```

- `[native]` 表示原样透传；`[even-aligned]` 表示被偶数对齐改过（奇数屏宽才会出现）
- 后面接 `0x10008` 的比对：`Peer video format 2780x1264@30, as requested`；
  若出现 `the peer clamped it`，说明 Car+ 那边还有二次夹取，那行日志发回来

### 62.4 比例差还是交给显示端

用户明确不加设置项。声明值与屏幕一致时画面 1:1；若用户自己在 Car+ 里改成别的
分辨率，比例差由投屏页的**自适应 / 拉伸**吸收。

### 62.5 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**276 通过 / 0 失败**（10 条新断言：2780×1264 / 2560×1080 /
  2732×794 原样透传、竖屏归一、奇数向下取偶、1080 不被写成 1088、4096 上限、
  小值抬下限、拿不到屏幕兜底）。
- 出包 **VCODE 66**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- dex 核验：`Encoder size for 0x18007` / `[native]` / `[even-aligned]` /
  `the peer clamped it` 在包内；`16:9 档`、`24:9 档` 已随吸附逻辑一起消失
  （符合预期，R8 无引用即删）。
- 装机清单：① 日志应为 `-> 2780×1264（2.20:1） [native]`；
  ② 紧接着 `Peer video format 2780x1264@30, as requested`；
  ③ 画面比上一版更清晰（不再被我们自己压到 1080p），自适应/拉伸照旧可用。

---

## 63. 0.1 之后第十八轮：补上 hypercar 的 16 宏块对齐 + 解密 0x10008 看清对端实际值

用户（附完整连接日志）：

> 屏幕分辨率是 2772x1272，但打开后，Car+ 的分辨率设置，还是显示 1920*1080（默认）。

### 63.1 日志给出的三个事实

```
11:05:57.966 I/CMD: Encoder size for 0x18007: screen 1272x2772 (aspect 2.18) -> 2772×1272（2.18:1） [native] [was 1920x1080]
11:06:00.372 I/CMD: TX 0x18007 encrypt ready + video format 2772x1272@30 body=16B encrypted
11:06:00.549 I/DBG: SPS reports 1920x1080 (touch coordinates are mapped onto it)
11:06:00.598 I/DEC: Output format 1920x1088 crop=1920x1080
```

1. 我们**确实**把 `2772×1272` 发出去了（载荷 16B 密文，明文 8B）；
2. 手机端回的 SPS 仍是 `1920x1080`，解码输出 `1920x1088 crop=1920x1080`；
3. `0x10008`（VIDEO_INIT_DONE）的 body 是 **16B 密文**，我们一直当明文解析 →
   `parseVideoFormat` 返回 null → **「手机实际采用多大」这条信息从来没显示过**，
   只能靠 SPS 反推。

### 63.2 漏了 hypercar 的一半

第 61 章读了 hypercar 的 `rust-core/src/carlife.rs`，只搬了 `airplay.rs` 那段
「按宽高比吸附档位」，**漏掉了同一个文件里的 `safe_carlife_encoder_size`**：

```rust
const CARLIFE_ENCODER_MAX_WIDTH: u32 = 1920;   // 公版 CarLife 实测只支持 1920 宽（2026-10-28）

fn safe_carlife_encoder_size(w, h) -> (u32, u32) {
    // 宽度封顶 1920、等比缩回
    // 向最近的 16 取整（+8 再整除）
    sw = ((((sw + 8) / 16) * 16).clamp(320, MAX_W)).max(320);
    sh = ((((sh + 8) / 16) * 16).clamp(240, MAX_H)).max(240);
}
```

它注释里的理由很直白：**`2560×744`（744/16 = 46.5）这类非宏块整数会让手机端
`MediaCodec` 静默失败 / 不采纳**。

第 66 版（VCODE 66）我们发的是 `2772×1272` —— 宽 173.25 个宏块、高 79.5 个。
正好踩在这条上。这也解释了为什么**之前一直没暴露**：VCODE 65 及更早发的是
`1920×1080`，与 Car+ 自己的默认值恰好相同，看起来「生效了」其实根本没验证过。

### 63.3 本轮改动

1. **`EncodeSize` 补 16 宏块对齐**（与 hypercar 逐位一致的 `(v + 8) / 16 * 16`）：

   ```
   snap(1272, 2772) → 2768×1280     （宽 173 宏块、高 80 宏块）
   ```

   仍然**不封顶 1920 宽** —— 现场是 Car+ 不是公版 CarLife，2K 屏上主动降到
   1080 宽是纯损失。若真超出对端能力，它会回报实际值，我们照实际值走。

2. **解密 `0x10008`**（新增 `cmdPlain()`）：加密从 `0x18007` 起生效（我们发过
   `0x18052 CONTENT_ENCRYPTION=1`），所以手机的 `0x1004b` / `0x10008` 回包都是
   AES/ECB 密文。现在先解密再解字段，日志里终于能看到：

   ```
   Peer video format 2768x1280@30, as requested (the real size still comes from SPS)
   Peer video format 1920x1080@30 - we asked 2768x1280, the peer clamped it
   ```

   解不出来时打一条 warn 并回落到 SPS，不再静默。

3. **`0x18007` 明文 hex 单独打一行**：加密后日志里只剩「16B encrypted」，
   想核对载荷本身（字段号 / varint 编码）没有别的入口。

   ```
   0x18007 plaintext 08d01510 800a181e8f8f... = {1:2768, 2:1280, 3:30}
   ```

4. **`0x1004b`（eligibility）也解密打印**：它一直是个加密短包，内容是资格/权限位，
   之前当二进制丢掉了。

### 63.4 关于「hypercar 上默认就是屏幕分辨率」

把 hypercar 的代码从头到尾捋了一遍，它**没有任何**写 Car+ 配置的动作（没有
`shared_prefs`、没有 `wm size`、没有 `settings put`），分辨率只有一条出口：
`0x18007`。而这条出口上的值会被它自己的 `safe_carlife_encoder_size` 夹到
**≤1920 宽**、并向 16 对齐。

也就是说按代码它请求的是 `1920×1088` 这个量级，不会超过 1920。所以「hypercar
默认屏幕分辨率」这条，需要确认一下具体是在哪里看到的（它自己的设置页 / Car+ 的
分辨率设置 / 画面观感），否则两边的口径可能对不上。

**能确认的一点**：Car+ 的分辨率设置项如果本身是个用户偏好（默认 1920×1080），
我们作为 HU 只能「请求」，改不了它的设置 —— 那需要读写别的应用的私有配置，
非 root 做不到。

### 63.5 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**275 通过 / 0 失败**。
- 出包 **VCODE 67**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- dex 核验：`[16-aligned]` / `0x18007 plaintext` / `eligibility, decrypted` /
  `has no usable {w,h,fps} after decrypting` 在包内；`[even-aligned]` 已随偶数
  对齐一起消失。
- 装机后重点看这四行（发我即可定位）：

  ```
  Encoder size for 0x18007: screen 1272x2772 (aspect 2.18) -> 2768×1280（2.16:1） [16-aligned]
  0x18007 plaintext 08d0151080 ... = {1:2768, 2:1280, 3:30}
  Peer video format ...（这一版才有）
  SPS reports ...
  ```

## 64. 0.1 之后第十九轮：1920 宽是 Car+ 的硬上限 → 改成「1920 内等比换算」（本机 1920×880）

用户（附完整连接日志）：

> 还是不行。是在 Car+ 的设置页看到的，也就是 CarLife 段拿到 CarPlay 报的分辨率了。

（上一轮的现场是 `2768×1280` 已被 16 对齐、也确实发出去了，但 `0x10008` 回
`1920×1080`、SPS 也是 `1920×1080`。）

### 64.1 先把 hypercar 那条链路读清楚

用户猜测「hypercar 通过 CarPlay 通道拿到车机分辨率，再写进 CarLife 手机端」。
逐行读完 `D:/Softwares/Documents/GitHub/hypercar`，结论是**一半对**：

| 环节 | 真实实现 |
|---|---|
| 尺寸从哪来 | `airplay.rs` 处理接收端 `GET/POST /info` 时取 `displays[0].width/height`（真车就是车机自己的屏），写完打一条 `分辨率来源 = 车机下发` |
| 怎么传给 CarLife | 同一个 `Arc<Mutex<(u32,u32)>>` 句柄：`engine.rs` 里注释「与 CarLife 层共用：/info 报到车机真实尺寸后写入，手机回报实际值后再覆盖」，握手 Phase 5 在 `carlife.rs` 里取它发 `0x18007` |
| 有没有写手机端 | **没有**。线协议里 HU 侧没有「屏幕尺寸」字段（`proto_hu_info_payload` 的 `CarlifeDeviceInfo` 只有 os/manufacturer/model/release/btaddress/btname）；全仓无 `shared_prefs` / `wm size` / `settings put` |
| CarPlay 通道本身 | 只用于 `displays[].uuid`、`features` 位图、HID 触摸空间（触摸坐标要从 HID 像素空间换算到编码空间），**不承载尺寸协商** |

所以「跨协议搬尺寸」是真的，但**没有任何一步能把尺寸写进 Car+ 的配置**——HU 只有
`0x18007` 一个出口。

### 64.2 而且 hypercar 自己也认了这条上限

它 2026-10-28 的提交把上限从 2560 改回 1920：

```rust
const CARLIFE_ENCODER_MAX_WIDTH: u32 = 1920;   // 公版 CarLife 实测只支持 1920 宽（2026-10-28）
```

`airplay.rs` 那一段也从「透传原生尺寸」改成「吸附两档」（比例 ≥2.4 → `1920×720`，
否则 → `1920×1080`），`docs/NEGOTIATION-GAPS.md` 里留着两次实测：

- 26.4：`VIDEO_ENCODER_INIT 2400x1080` → **夹到 1920×1080**（`prepareCast 1920x1080@320dpi`）「这属正常」；
- 835 行：请求 `2560x752` → **压到 1920x720**。

它 App 里「实际分辨率以车机 /info 回报为准——连上后会自动改成车机原生尺寸」这句话
是吸附改动**之前的旧文案**，代码已经不这么做。用户「hypercar 上默认就是屏幕分辨率」
的印象，大概率来自这句或 10-28 之前的版本。

另外查到它还有一条**完全不同的通道**（`app/.../CarLifeCastHostBinder.kt`）：冒充
`com.baidu.carlife.mixing.aidl.ICarLifeCastManager` 宿主，回答 CarLife 的
`carlife_encode_format` 询问（`Bundle{width,height,i-frame-interval}`）。但那是小米
CarWith 那条路（现已归档），且它在本包里硬编码 `1920×1080`；公版 CarLife / Car+
自渲染模式根本不会 bind 这个宿主。**我们这条 TCP 路线用不上它，也不值得为它去改
启动方式**（要额外带 `bindPackageName`/`bindClassName` 拉起 Car+，风险远大于收益）。

### 64.3 本轮改动：把比例缩进 1920，而不是把尺寸推过 1920

既然 `宽 > 1920` 的请求会被**整档回落默认**（比例一起丢），那就由我们先缩：

```
snap(2772, 1272) → 1920×880     宽封顶 1920，高按屏幕比例算（880 = 55 宏块）
snap(2560, 1080) → 1920×816
snap(1920, 1080) → 1920×1080    本来就在 1920 内 → 原样（标准档不凑成 1088）
snap(1280, 720)  → 1280×720     小屏不放大
snap(0, 0)       → 1920×1080    兜底不变
```

三个细节：

1. **等比用原始屏幕算，不用对齐后的值**：`1272 × 1920 / 2772 = 881`（对齐后是 880），
   先缩放再对齐，比例误差 0.1%，肉眼不可见；
2. **标准档不参与 16 对齐**：`1080` 不是 16 的倍数，但它是所有编码器都认的档，
   凑成 `1088` 只会凭空多 8 行黑边 —— 新增 `isStandardHeight()` 挡住这一步；
3. **仍然不做「用户能在 App 里改分辨率」的设置项**（用户明确不要）：比例差要改就
   去 Car+ 里手动改，我们只保证「请求的比例跟屏幕一致」。

日志跟着改（`[16-aligned]` 之外多一档）：

```
Encoder size for 0x18007: screen 1272x2772 (aspect 2.18) -> 1920×880（2.18:1） [width-capped 1920] [was 1920x1080]
0x18007 plaintext 08800f10f006181e = {1:1920, 2:880, 3:30}
Peer video format 1920x880@30, as requested (the real size still comes from SPS)
SPS reports 1920x880
```

### 64.4 这一版要验证什么

1. `0x10008` 回的是 `1920×880` 还是又被打回 `1920×1080`？
   - 回 `1920×880` → 说明 Car+ 只卡**宽度**，高度自由 → 画面 1:1、无拉伸，收工；
   - 仍回 `1920×1080` → 说明它只认 `1080 / 720` 两个标准档 → 这条路到头了，只能
     在投屏页做等比显示（上下留黑边）或接受拉伸，届时再定。
2. Car+ 设置页那行「分辨率」会不会跟着变成 `1920×880`（能变说明它显示的是
   **HU 请求值**，不变说明显示的是它自己那档偏好）。

### 64.5 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**278 通过 / 0 失败**（`testEncodeSize` 从 8 条断言扩到 11 条：
  `1920×880`、比例误差 <1%、`2560×1080 → 1920×816`、`1920×1080`/`1280×720` 原样）。
- 出包 **VCODE 68**（VNAME 仍 `0.1`，构建时间见关于页「构 建」行）。
- dex 核验：`width-capped` 在包内（`isStandardHeight` 被 R8 改名，属正常）。
- 装机后重点看三行：

  ```
  Encoder size for 0x18007: screen 1272x2772 (aspect 2.18) -> 1920×880（2.18:1） [width-capped 1920]
  0x18007 plaintext 08800f10f006181e = {1:1920, 2:880, 3:30}
  Peer video format ... / SPS reports ...
  ```

## 65. 0.1 之后第二十轮：1920 不是上限，缺的是 0x18052 里的 DISABLE_RESOLUTION_OPTION

用户（附 CarPToCarL 的完整运行日志）：

> 前面说错了，要参考的是 https://github.com/jjuugk/CarPToCarL 这个项目才对，可以自适应分辨率。

前面三章（62/63/64）全在同一个错误前提上打转——「宽超 1920 就被 Car+ 压回默认」。
**这个前提是错的**：1920 不是协议上限，而是引擎「按宽度分档」的结果，而那个分档开关
在握手时的一条特征配置里，我们一直只填了加密位。

### 65.1 CarPToCarL 的日志说明了什么

它的现场（2760×1256 的车机屏 = 比亚迪 DiPlay）：

```
CARLIFE: 主动推送 98386 特征配置（CONNECT_TYPE=5，I 帧间隔=20 帧，
         DISABLE_RESOLUTION_OPTION=1 分辨率直通，MEDIA_LYRIC_SUPPORT=1 歌词）
CARLIFE: 主动推送 98311 视频编码初始化 2760x1256@60
CARLIFE: 手机确认编码参数 2760x1256@60（申请 60fps），启动推流
CARLIFE: 码流真实分辨率 2760x1256（原 0 x 0，谈好档位 2760x1256）
```

三个关键事实：

1. **`98386` 就是我们的 `0x18052`**（98386 = 0x18052），同一个 proto：`{1:count, 2:repeated{1:key,2:value}}`；
2. 里面必须带 **`DISABLE_RESOLUTION_OPTION=1`**。它注释写得很直白：
   逆向手机引擎 `FeatureConfigManager.excute()` 证实这一项会把 `useVehicleResolution` 置 true，
   引擎**不再按宽度把 98311 报的尺寸分档**，直接用 `宽×高` 编码（不开时 1412 会被压成 1280×720）；
3. **2760 和 1256 都不是 16 的倍数**，照样被原样采纳 —— 我们第 63 章从 hypercar 抄来的
   「16 宏块对齐是硬要求」也是错的，那条只是 hypercar 自己不放心加的保险。

所以第 64 章那句「1920 是硬上限，只能把比例缩进 1920」属于误判：我们发 1920×880 能被采纳，
不是因为 1920 是上限，而是**我们自己把宽写成了 1920**。

### 65.2 本轮改动

**① `0x18052` 从「只报加密」改成真正的特征配置**（`Pb.featureConfig()`）：

```kotlin
m["CONTENT_ENCRYPTION"]      = 1
m["DISABLE_RESOLUTION_OPTION"] = 1   // ← 本轮的关键
```

只加这一项，**不加**参考实现里的另外三条，理由写在代码注释里：

| 参考项 | 我们不加的原因 |
|---|---|
| `CONNECT_TYPE=5` | 它自己的注释写「实测 5 恒定 20fps」，是影响**帧率档位**的，与分辨率无关，不该和本轮变量混在一起 |
| `I_FRAME_INTERVAL=20` | 只影响 I 帧密度（码率/自愈速度），原生分辨率下密 I 帧反而增负担 |
| `MEDIA_LYRIC_SUPPORT=1` | 歌词要 Car+ 真推歌词才有意义，不是本轮目标 |

顺带把 `sendCapability(flag)` 也切到同一个构造函数 —— 这条路径以前能「只发加密位」，
将来谁调用它就会把分辨率开关丢掉，属于埋雷。

**② `0x18007` 改回报屏幕原生尺寸**（`EncodeSize`）。现在只剩两个动作：

```
朝向归一（长边当宽） → 8 对齐（向下）
snap(2772, 1272) → 2768×1272    本机；2772 = 4×693，不是 8 的倍数，向下丢 4 像素
snap(2760, 1256) → 2760×1256    本来就是 8 的倍数 → 原样
snap(1920, 1080) → 1920×1080    标准档不动
snap(0, 0)       → 1920×1080    兜底
```

**为什么留 8 对齐、废掉 16**：参考实现证明 16 不是协议要求；而 8 只丢最多 7 像素
（相对 2772 是 0.25%），能避开个别 MediaCodec 对非 8 倍数宽度的挑剔。`MAX_W=1920`、
`align16`、`isStandardHeight` 全部删除，不再有人能把宽偷偷压回去。

### 65.3 这一版要验证什么

装机后看四行（顺序即握手顺序）：

```
0x18052 plaintext 080212 16 0a12 "CONTENT_ENCRYPTION" 1001 121d 0a19 "DISABLE_RESOLUTION_OPTION" 1001  (57B)
Encoder size for 0x18007: screen 1272x2772 (aspect 2.18) -> 2768×1272（2.18:1） [8-aligned]
0x18007 plaintext 08d01510f809181e = {1:2768, 2:1272, 3:30}
Peer video format 2768x1272@30, as requested  /  SPS reports …
```

- `0x10008` 回 `2768×1272`、SPS 也是 → 通了：画面 1:1、零拉伸，Car+ 设置页那行也应变成 2768×1272；
- 仍回 `1920×1080` → 说明压它的不是引擎的档位表，而是**厂商 mix 适配层**
  （`MediaFormatUtils.setVendorEncoderParams` → `carlife_encode_format`；本机是 OPPO/一加，
  参考实现 `CarLifeCastHostBinder` 里那条 `ICarLifeCastManager` 就是同一层东西，包里硬编码 1920×1080）。
  到那一步才需要动投屏页的等比/拉伸取舍，在此之前别再动 HU 侧。

### 65.4 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**283 通过 / 0 失败**（`testEncodeSize` 断言改为「不封顶 1920 / 8 对齐 /
  2760×1256 原样」；`testCapability` 新增 4 条盯 `DISABLE_RESOLUTION_OPTION` 与条目数）。
- 出包 **VCODE 69**（VNAME 仍 `0.1`）。
- dex 核验：`DISABLE_RESOLUTION_OPTION` 在包内 ×2，`width-capped` 已消失（旧分支删除生效）。

## 66. 0.1 之后第二十一轮：改分辨率后的三处死锁（等待 / 触摸 / 竖屏）+ 对齐降到偶数

用户（附 VCODE 69 的成功日志：`Peer video format 2768x1272@30, as requested`、
`SPS reports 2768x1272`、首帧上屏，分辨率这条线**已经通了**）：

> 1、车联界面手动更改分辨率，车联小屏只会等待，而手机端由于没连蓝牙，不会主动触发重连
> 2、手动触发重连后，车机端显示需要确认修改分辨率，但触控失效了
> 也就是如果车联用的是默认档位，就用手机分辨率，如果是手动档位的话，就用本来的
> 3、屏幕方向选竖屏的话，默认档位协商分辨率也变成竖屏

外加一条上一轮的追问：**为什么要求是 8 的倍数？**

### 66.1 先回答「8 的倍数」

答案是：**协议里没有这个要求，那 8 是我自己加的保险，而且我给它的证据站不住。**

| 粒度 | 真实依据 | 结论 |
|---|---|---|
| 16（宏块） | H.264 宏块 16×16，但边缘靠 padding + SPS `frame_crop` 裁 | **不需要**。反证就在手边：`1920×1080` 的 1080 ÷ 16 = 67.5，全球投屏都在用 |
| 8 | 少数硬编码器内部按 8×8 搬块，个别老分支会出绿边 | 经验性保险，**没有规范依据** |
| 2 | YUV 4:2:0 的色度平面宽高是亮度的一半，**奇数会出半像素 / 色度错位** | 唯一有真实依据的一条 |

第 65 章拿 CarPToCarL 的 `2760×1256` 否掉 16 对齐时**把话说满了**：`2760 = 8×345`、
`1256 = 8×157`，两个数恰好都是 8 的倍数 —— 那条证据只能证明「16 不是要求」，
证明不了「8 不是要求」。而 8 对齐在本机的代价是 2772 → 2768，每帧白少 4 列。

所以 [EncodeSize] 的对齐粒度改成 **`ALIGN = 2`**：保住唯一有真实依据的 4:2:0 约束，
本机 2772 是偶数 → **一个像素都不丢**。

### 66.2 问题 1：Car+ 改完分辨率就不监听了，我们只会干等

根因不在我们这边：**在 Car+ 里手动改分辨率，它会把 CarLife 服务收掉，然后等车机来连**
（真实场景里手机靠蓝牙发现车机、主动发起会话）。我们这条 127.0.0.1 回环没有蓝牙，
它就永远不 bind 那七条端口 —— 我们的重连循环只能一直打印
`CMD port not up yet, still waiting (attempt N)`，界面上就是「等待 Car+ 监听端口…」。

修法：两个方向都补上。

1. **重连时主动催 Car+**。`CarlifePlusLink.connectAll` 等不到端口时按 1.4s / 5.6s / 17s / 42s
   回调新的 `Listener.onNeedCarPlus(round, attempt)`；界面层收到就 `startActivity`
   把 Car+ 拉起来（它一起来就会重新 bind 端口），**节流 6 秒**，避免反复抢前台。
2. **断流判定收紧**。`VIDEO_STALL_MS` 从 30s → 20s：Car+ 若只是把推流收掉、socket 还活着，
   20 秒就能自愈；实测最长 IDR 间隔约 11 秒，仍有一倍余量，不会把「画面真的静止」误判。

```
Round 3: nobody is listening on the CarLife ports (attempt 8) — bringing Car+ back to the foreground so it re-binds them
```

### 66.3 问题 2：确认框点不到 —— 触摸只认 SPS，而那时根本没有 SPS

这是本轮最关键的一条，链路是这样的：

```
我们发 0x18007(2772×1272) → Car+ 发现和它自己的设置不一致 → 弹「需要确认修改分辨率」
→ 用户点之前它一个视频帧都不发 → videoKnown 永远是 false
→ onRootTouch 里 `if (!videoKnown) { 丢弃 }` → 那一指被整段吃掉 → 确认框永远点不到
```

修法：**画面尺寸不再只有 SPS 一个来源**，新增 `pictureSize()` 三级回退：

```
SPS（最准） > 0x10008 协商值（握手就有） > 我们请求的 0x18007 值
```

`TouchMap.toVideo` 是**线性**映射，只要画面层矩形对，触点按相对位置就能命中，
所以握手值完全够用。同时把画面层（`applyLayerSize` / `healLayerSize`）和画中画比例
（`pipRatio`）全部切到同一个 `pictureSize()` —— 之前它们各自用
`if (videoKnown) videoW else 16`，会和触摸算出两套坐标，点在画面中央的按钮可能落到别处。

### 66.4 「默认档位用手机分辨率，手动档位用本来的」

Car+ 的分辨率设置有两档语义，我们无法读它的 SharedPreferences，但可以从**结果**反推：

```
默认档位 → 采纳我们报的尺寸（0x10008 / SPS 都等于请求值）
手动档位 → 坚持它自己的（回的尺寸 ≠ 请求值，并弹确认框）
```

于是加 `peerOwnFormat` 学习：

- `onVideoInit`（`0x10008`）与 SPS 到达时都调 `notePeerSize(w, h)`；
- `w×h` 与 `snap(屏幕)` 不一致 → 记为「对端自有档位」，**下一次握手直接报它**，
  于是不再冲突、不再弹确认框（日志：`Car+ has its own resolution profile, following it ...`）；
- 一致 → 清掉记忆（说明它是默认档位，跟着我们走）；
- 用户按「开始连接」/「重连」时调 `relearnSize()` **清掉记忆重新试探** —— 他的动作
  通常意味着「我刚在 Car+ 里改过设置」，包括把分辨率改回默认档位（不重新试探就会一直
  沿用旧档位、白丢分辨率）。

### 66.5 问题 3：竖屏档要报竖的

`EncodeSize.snap` 以前有一句「朝向归一：长边当宽」，本机 1272×2772 会被报成 2768×1272。
横着用时没事，但**设置里的「屏幕方向」选竖屏**时投屏页是竖的（1272×2772），
手机却按横屏编 —— 竖着看就是裁切 / 变形。

改法：**方向由调用方决定，snap 只做上下限 + 偶数对齐**。新增
`DbgActivity.encodeScreenSize()`：取物理长/短边 → 按设置档位排宽高顺序
（横屏 → 长×短，竖屏 → 短×长，自动 → 跟随当前窗口方向）。三处触发：

```
onCreate（建 Activity）
onConfigurationChanged（转向后）
设置里改「屏幕方向」（select 完立刻算，不等 requestedOrientation 生效）
```

```
Encoder size for 0x18007: screen 2772x1272 (aspect 2.18, landscape) -> 2772×1272（2.18:1） [native]
Encoder size for 0x18007: screen 1272x2772 (aspect 2.18, portrait) -> 1272×2772（0.46:1） [native]
```

### 66.6 这一版要验证什么

1. **Car+ 里把分辨率从默认改成某个手动档位**：
   - 小屏应在 20 秒内自己进入重连（不用你手动点），并且日志出现
     `nobody is listening on the CarLife ports ... re-binds them`；
   - 车机上弹「需要确认修改分辨率」后，**这一次点得动**；
   - 点「取消」保持它的档位后，下一轮握手日志应是
     `Car+ has its own resolution profile, following it ...` 且**不再弹框**。
2. **把 Car+ 改回默认档位 → 按一次「重连」**：应回到 `[native]` 并报手机屏幕尺寸
   （日志 `Re-probing the encoder size: forgetting the peer's own profile 1920x1080 ...`）。
3. **设置 → 投屏 → 屏幕方向 → 竖屏**：`0x18007` 应变成 `{1:1272, 2:2772}`（明文 hex
   `08f80910d415181e`），画面竖向铺满、不裁不变形。

### 66.7 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**286 通过 / 0 失败**（`testEncodeSize` 扩到 15 条：横/竖都不翻转、
  `ALIGN == 2`、`2773×1273 → 2772×1272`、`2760×1256` 原样、`1080×1920` 原样）。
- 出包 **VCODE 70**（VNAME 仍 `0.1`）。
- dex 核验：`peer-own profile` / `even-aligned` / `own resolution profile` /
  `nobody is listening on the CarLife ports` / `Picture size unknown` 各 1 处，
  旧的 `8-aligned` 已归零。

## 67. 0.1 之后第二十二轮：确认框吃掉的是**整块**触摸，不是坐标偏了

用户（附 VCODE 70 的完整日志）：

> 可以自动重连了，重连之后画面有在动，但还是点不了确认修改分辨率的按钮。
> CarPtoCarL 修改后没出现这个问题。

追问后得到两个关键回答，这一轮的方向完全是靠它们定下来的：

1. 那个「需要确认修改分辨率」的框 **就在投屏画面里**（不是手机系统弹窗，也不是切到
   Car+ 才看得到）；
2. 投屏时点画面里**其它任何地方**（Car+ 的图标、按钮）也**全都没反应**。

第 2 条把「坐标算偏了一点」整条排除掉了：偏了会是「点歪」，不会「全死」。

### 67.1 日志里能确认的事

```
TOUCH DOWN -> (83,2738) event #1
TOUCH UP   -> (83,2738) event #2
TOUCH DOWN -> (69,2707) event #3
…
```

- 报文是发出去的（DOWN/UP/MOVE 都有，AES 密文，`encrypted`）；
- 坐标落在画面内（画面 1272×2772，y=2738 是底部，正好是对话框按钮常待的位置），
  映射没偏 —— 画面层、触摸、PiP 三者共用 `pictureSize()`；
- SPS 也是 1272×2772，`0x10008` 回的是 `as requested`，说明编码器确实听我们的。

所以是**对端收到了却不执行**：Car+ 自己的模态提示把注入的触摸整段吞掉。
参考实现 `CarPToCarL` 里正好有一条旁证 —— `TouchInjectGuard`（Car+ 进程内的
触摸注入守卫）在旧方案里是要专门 hook 掉才能让车机点得动的。我们这条路免 root、
免 hook，撞上的就是这道门。

### 67.2 本轮三处改动（都是探针，不是猜结论）

**① 硬按键 `0x68008`（调试栏「返回键」按钮）。**
引擎里按键走 `dispatchKeyEvent`，跟触摸的 `dispatchTouchEvent` 不是一条路。Android
的对话框默认 BACK 即取消 —— 如果按一下框就没了，就等于确认「只有触摸被挡」，
下一轮就能顺着这条路做成自动关闭。

```kotlin
// CarlifeTouch.kt
const val MSG_HARD_KEY = 0x68008          // CarlifeCarHardKeyCode { int32 keycode = 1 }
fun hardKeyBody(code: Int) = 08 <varint>  // BACK=4 → 0804
// CarlifePlusLink.sendHardKey(code)       // 同 9340 通道，同样走 AES
```

**② 触摸基准开关（调试栏「触摸:画面 / 触摸:1920」）。**
`DISABLE_RESOLUTION_OPTION` 只保证**编码器**用我们报的尺寸，引擎自己那套输入坐标系
（`getTouchXOffset()` 里的 `mContainerWidth/Height`）有没有跟着改，协议里看不出来。
这一键把触点缩进 1920×1080 再发：切过去突然点得动，就说明容器没跟着走，那我们把
坐标换算过去即可；还是不动，就说明是模态/守卫，跟坐标系无关。默认仍是「画面」。

**③ 手势死锁兜底 + 全量日志。**
参考实现踩过的坑：引擎 `onActionDownEvent` 里一旦缺过 UP，`eventIng` 会永远是 true，
之后每次 DOWN 都被丢掉 —— 表现正是「点一下之后整块屏再也点不动」。所以我们：

- 新 DOWN 到来时若上一笔还没收尾，**先补一个 UP**（日志
  `Previous touch had no UP: compensating UP`）；
- 触点越界一律钳到 `[0, 画面尺寸-1]`；
- DOWN/UP **一条不漏**地打日志，MOVE 每 10 条一条，并带上 `raw=` / `box=` / `pic=`，
  下次再出问题一眼能看出是「没发」「发错坐标」还是「发了不执行」。

### 67.3 装机后请按这个顺序试（两分钟）

1. 复现出那个框，点调试栏的**「返回键」**：
   - 框消失 → 按键这条路通，下一轮做「检测到模态就自动发 BACK」；
   - 没反应 → 输入通道整体被挡，只能绕开（见下）。
2. 若第 1 步没反应，点**「触摸:1920」**再点画面：
   - 点得动 → 是坐标系问题（容器没跟着 0x18007 走），我把换算固化即可；
   - 还是不动 → 确认是模态守卫，那就只剩「不让它弹框」这一条路：
     在 Car+ 里把分辨率改回**默认档位**再重连，如果框不再出现且触摸恢复，
     说明这个框是「我们报的尺寸 ≠ Car+ 自己那档」触发的。

### 67.4 验收

- `check.sh`：43 kt → **111 classes**，OK。
- `build-test.sh`：**289 通过 / 0 失败**（新增 `MSG_HARD_KEY == 0x68008`、
  `hardKeyBody(BACK) == 0804`、`hardKeyBody(HOME) == 0803` 三条）。
- 出包 **VCODE 71**（VNAME 仍 `0.1`）。
- dex 核验：`Previous touch had no UP` / `Touch basis ->` / `hard key code=` 各 1 处。

## 68. 0.1 之后第二十三轮：调试日志按「连接」分段、默认只看这一次、导出 zip、可清空

用户：

> 同时优化调试模式，默认显示最近连接后的日志，最多保存最近 5 次连接的日志，
> 增加导出按钮，点导出后打包成zip文件，另外增加清空按钮。

四条需求其实是同一件事的四个面：**日志要能「按一次连接」拿出来**。以前是一个
`cldbg-last.log` 从头写到尾，一次开机连七八次全搅在一起；面板又是个快照，打开
那一刻之后的新行不再进来 —— 想看清「这次连接走到哪一步」，只能靠反复开关面板猜。

### 68.1 一次连接 = 一段日志（落盘）

`AppLog` 从「一次启动一个文件」改成「**一次连接一个文件**」：

```
filesDir/logs/session-20261029-155008.log   ← 每次 startSession 换一个
..
最多 5 个（含正在写的那个），更早的按修改时间删掉
```

- 分段点只有一处：`DbgActivity.startSession()` 的第一行 `AppLog.beginSession()`。
  手动连接、`reconnect()`、自动重连全都汇到它，所以不需要在别处补。
- **第一次连接不换文件**：启动时 `openSink` 已经建好当期文件，把「启动 → Env →
  解码引擎 → 第一次连接」留在同一个文件里才是完整现场；第 2 次起才各换一个。
- 换文件之前**先把待落盘队列刷进旧文件**（`flushLocked()` 在 `rotateSink()` 里）。
  反过来的话，点「连接」前后那一秒的行会落进新文件，旧文件看着像断在半句上。
- 空文件不计名额：开着调试但一次没连过时，每次启动都会建一个只有几行的文件，
  不清理的话 5 个名额很快被它们占满（`pruneLocked` 先删空文件再按时间保留）。
- 「上次运行没正常退出」的尾巴照旧：启动时读 `logs/` 里**最近一个非空**文件的尾部
  （`newestFile`），只认非空是为了避开「开机就崩、留下一个空文件」那种情况。

### 68.2 面板默认只看「本次连接」，并且活着刷新

| | 以前 | 现在 |
|---|---|---|
| 内容 | 全部缓冲的最后 400 行 | **本次连接那一段**（`AppLog.sessionTail`） |
| 时机 | 打开时拍一张快照 | 打开期间**每秒重画**（`logTicker`，1 s） |
| 标题 | 固定「运行日志（最近 400 行）」 | 可点：「本次连接 ▾」⇄「全部日志 ▴」 |

三个细节：

- **`sessionMark` 要跟着缓冲一起退**：缓冲到 2000 行从头部丢，标记是个下标，必须
  `sessionMark--`。否则连久了标记被顶出去，面板从错位的地方开始切。
- **只在「用户本来就在底部」时才跟到底**：往上翻着看的时候被拽回底部是最恼人的。
  判定用 `sv.canScrollVertically(1)`，没在底部就还原原来的 `scrollY`。
- **文本没变就 return**：每秒重排一次 400 行在车机屏上是看得见的抖。

标题那个小箭头是给「连了五六次之后想回头看看第一次协商成什么」留的出口 ——
默认视图必须是本次连接，但不能没有退路。

### 68.3 导出：一个 zip 就够复现

按钮顺序 `复制 / 导出 / 清空 / 关闭`。包里装的是：

| 条目 | 内容 |
|---|---|
| `info.txt` | 版本 / 构建时刻 / 机型 / 分辨率 / 我们请求的编码尺寸 / 对端实际给的 / 设置项 / **这份包的说明** |
| `run-full.log` | 本次运行从头到尾（含本次连接完整时序） |
| `current-session.log` | 本次连接那一段（面板默认显示的就是它） |
| `session-05-…` | 磁盘上的历史连接，序号越大越新，最多 5 个 |
| `last-crash.txt` | 上次崩溃的堆栈（有才写） |

- 打包在后台线程（`cldbg-export`），5 个 1 MB 的日志读 + 压缩在主线程上就是一次白屏；
- `AppLog.flushNow()` 先刷一遍盘，否则「按导出前最后 1 秒」的内容只在内存里；
- 落点**首选系统「下载」**（`MediaStore.Downloads` → `下载/CarLinkMini/`）：Android 11+
  之后 `Android/data/…` 从 PC 的 MTP 里根本进不去，落那儿等于导出到没人能找到的地方。
  车机上 MediaStore 被 ROM 拦掉时退回 `getExternalFilesDir/export`（至少 adb pull 拿得到）；
- 结果用 **toast** 回话而不是投屏页那条胶囊：**面板是整块盖在最上面的**，胶囊在它下面，
  用户在面板里根本看不见。

`LogPack` 这一层是**纯逻辑**（只用 `java.util.zip`），所以进了 `build-test.sh` 的
LOGIC 名单：真压一遍再解回来核对条目名、UTF-8 内容、重名处理。打包出错的后果比没有
日志更严重 —— 用户只点一次导出。

条目名一律过 `safe()`（只留 `A-Za-z0-9._-`，斜杠也换掉）：中文/空格在 zip 里会让
PC 端解出一堆乱码目录，而**日志内容本身是 UTF-8，名字保持 ASCII 最省事**。

### 68.4 清空：内存 + 磁盘一起清

用户点「清空」的意思是「接下来这一段干净地从零开始」。只清内存的话，下一次导出照样
把前几次连接的日志打进去 —— 那种「清空了还在」比不给按钮更糟。所以：
`AppLog.clearAll()` 删掉 `logs/` 下全部文件，再换一个空文件继续写（**不能只把
`sinkFile` 置 null**，刷盘线程会因此失去落点，之后一行都不再进文件，「清空」变成了
「静默关闭落盘」）。面板顶部那段崩溃报告 / 上次运行尾巴也一起清掉。

### 68.5 这一轮踩到的三处

**① 刷盘线程不能「拿不到文件就 return」。** 原来 `sinkLoop` 第一行是
`val f = sinkFile ?: return` —— 换文件 / 清空之间只要有那么一瞬没文件，线程就自己
退了，日志从此只进内存。改成 `continue` 语义（`flushLocked()` 内部判空）。

**② 两把锁不许嵌套成反向顺序。** `emit()` 是 `LOCK → PENDING`，刷盘是
`SINK_LOCK → PENDING`。清空如果写成 `SINK_LOCK → LOCK`，就和
`beginSession()`（先 `LOCK` 记标记、再 `SINK_LOCK` 换文件）形成反向加锁顺序 ——
赶上一次重连同时一次清空就能互锁死。现在 `clearAll()` 先清内存、再单独拿
`SINK_LOCK` 动文件，**锁不嵌套**。

**③ 升级后的第一份旧日志不能丢。** 1.47 及更早只有一个 `cldbg-last.log`，
它恰恰是「上一次怎么死的」唯一现场，而升级后第一次排查要看的就是它。
`migrateLegacyLog()` 把它搬进 `logs/session-legacy.log` 当一条历史（搬不动就删，
不留半个别扭状态）。

### 68.6 验收

- `check.sh`：44 kt → **116 classes**，OK。
- `build-test.sh`：**304 通过 / 0 失败**（新增 `[24] 日志打包` 15 条：zip 名格式、
  序号补零、条目名 ASCII 化、斜杠不残留、重名 `a-2.log`/`a-3.log`、`PK\003\004` 头、
  解回后条目数 / 名字 / UTF-8 内容 / `dup-2.log` 内容不串）。
- 出包 **VCODE 72**（VNAME 仍 `0.1`），构建 `2026-10-29 16:26`。
- dex 核验：`current-session.log` / `carlink-logs-` / `CarLinkMini` / `本次连接` /
  `全部日志` / `已导出` 均在（`LogPack` 类名被 R8 改名，正常 —— 它不是反射入口）。

### 68.7 装机后怎么验证

1. 打开调试 → 连一次 → 面板标题应是 **「本次连接 ▾」**，内容从 `★ CarLink Monitor
   started, build …` 那行开始；
2. 点标题 → 变 **「全部日志 ▴」**，能看到连接之前那几行 Env；
3. 断线重连 2~3 次，再点「导出」→ toast 报 `下载/CarLinkMini/carlink-logs-….zip`；
4. 解压应看到 `info.txt` + `run-full.log` + `current-session.log` + 若干
   `session-0N-*.log`（**最多 5 个**，即「最近 5 次连接」）；
5. 点「清空」→ toast「已清空（含 N 个历史文件）」，面板立刻只剩一行
   `Logs cleared by the user`；再导出，包里不该还有旧连接。

## 69. 0.1 之后第二十四轮：触摸从「密文」改回「明文」、98311 补第 9 个字段、对齐回到 8

用户：

> 新版本直接显示不全了，之前版本还是全的。触控还是没反应。
> 返回键没反应，正常分辨率可触摸时也没反应。
> 正常分辨率时，刚进去的过渡画面也被拉伸了，之前版本正常。

三句话对应三处独立的问题。这一轮全部去参考实现 `CarPToCarL`（jjuugk）里找了对照 ——
它能做到的，我们没做到的地方基本都是「少发了一个字段」或「多发了一层加密」。

### 69.1 触摸：9340 不走 AES，我们一直在发密文

这是「整块屏点不动」的根因，也是「连 `0x68008` 硬键都没反应」的原因 ——
两者都走 9340。

| | 我们（VCODE 72 及以前） | 参考实现 CarPToCarL |
|---|---|---|
| `0x18052` 里的 `CONTENT_ENCRYPTION` | `1` | **根本不发这一项** |
| 9340 的 body | AES/ECB/PKCS5 加密后发（6B → 16B） | `packCommand(type, payload)` **直接明文** |
| 手机端怎么收 | —— | 当 `ConnectSocket` 收，按 `CarlifeCmdMessage` **直接解 protobuf** |

那条「会话进了加密阶段，所有出去的 body 都是密文」的结论，是从 CMD 通道的
`e1.b(channel, msgId, body)` 推出来的，**只对 CMD 成立**。9340 是另一条路。
6 字节的 `08 xx 10 xx` 加密成 16 字节后，对端按 protobuf 解，填充块被当成字段标签，
整帧丢弃 —— 日志里看起来「报文一条不落地发出去了」，屏幕上却一动不动。

改法：`CarlifePlusLink.touchEncrypt` 默认 `false`；调试栏那颗按钮从
「触摸:画面/触摸:1920」换成「**触摸:明文 / 触摸:密文**」，切一下下一笔触摸就换，
万一哪天对端真的要求加密，一键就能对照回来。

顺带补上参考实现在这一步的另一半：**回 `0x18028` 模块控制**。

```
0x10026（MD 模块状态）到达 → body 是密文 → cmdPlain() 解开
  → {1:条数, 2:重复{1:模块号, 2:状态}}
  → 只要有一条 status=0，就按「全部置 1」回 0x18028
```

我们以前只是把它**当明文**打一行日志（于是永远只有一句 `unknown wire=7@0`，
看着像「对端什么都没说」）。不回这一包，对端就认为这些模块没开 —— 视频照推
（编码器不归它管），输入这一类模块级能力可能整体不生效。

### 69.2 98311 只发 3 个字段 → 比例不对时被拉伸/裁切

`0x18007` 的载荷是 `CarlifeVideoEncoderInfo`，**9 个字段**：

```
1 width | 2 height | 3 frameRate
4 saveAreaWidth | 5 saveAreaHeight | 6 saveAreaX | 7 saveAreaY
8 drawUIOutsideSafeArea | 9 needAdapterScreen      ← 我们要的就是第 9 个
```

我们一直只发前三个（明文 8 字节：`08 d4 15 10 f8 09 18 1e`，日志里那句
「body=16B encrypted」是**加密后**的长度）。第 9 个字段的语义是：

> 请引擎在「车机画面比例 ≠ 引擎自己那一档的比例」时做**等比适配（letterbox）**，
> 而不是拉伸/裁切。

参考实现里它的默认值就是 `true`，注释写得很直白：「车机屏几乎都不是 16:9」。
也就是说：引擎内部是按它自己那档（常常 1920×1080）渲染，再铺到我们报的画布上；
不打开这一位，它就把 16:9 的内容**拉/裁**成 2.18:1。用户报的「显示不全」「过渡画面
被拉伸」正是这两件事。

现在明文 10 字节：`08 d0 15 10 f8 09 18 1e` + `48 01`（field 9 = 1；加密后 32 字节）。
安全区（4~7）不发 —— 我们拿不到真实值，乱猜只会让它算错；`field 8` 保持不写。

### 69.3 对齐 2 → 8：这次是现场否掉的

VCODE 70 我把对齐从 8 改成 2，理由写的是「8 没有规范依据，只有 4:2:0 的偶数有」。
那句话本身没错，但它**回答不了现场**：

| 版本 | 0x18007 报的宽 | 现场 |
|---|---|---|
| VCODE 69 | 2768（8 对齐） | 画面是**全的** |
| VCODE 72 | 2772（2 对齐） | **显示不全 + 过渡画面被拉伸** |

同一条屏、同一个 Car+。也就是说多出来的那 4 列不是「我们自己补的边」，
而是**引擎没打算给我们的区域**。参考实现报的 2760×1256 也正好都是 8 的倍数。
所以回到 `ALIGN = 8`，本机 2772 → 2768，白丢 4 列换画面正确，这笔账划算。

### 69.4 首帧：先摆层，再撤黑幕

`onFirstFrame()` 里原来是 `hideCurtain()` → `applyLayerSize(force = true)`。
中间那一帧的画面层还是上一轮/协商值的比例（常见 16:9），首帧却是新尺寸 ——
「过渡画面被拉伸一下才归位」有一半来自这里。现在改成先 `applyLayerSize`，
再 `post { hideCurtain() }`（post 到下一帧，让 Surface 的 resize 先落地）。

### 69.5 退路：一颗「尺寸:原生 / 尺寸:1920」按钮

调试栏新增。只影响**下一次握手**（重发 `0x18007` 会把对端编码器重置掉），
所以点完还要点一次「重连」。它的作用只有一个：**万一原生这条路还是不对，
用户不必等下一版** —— 一键回到 VCODE 67 的 1920×1080，画面立刻是「完整的」那个样子，
同时告诉我们问题出在尺寸协商还是别处。

### 69.6 验收与验证顺序

- `check.sh`：44 kt → **116 classes**，OK。
- `build-test.sh`：**320 通过 / 0 失败**（新增 `[25] 98311 的 9 个字段` 7 条、
  `[26] 0x18028 模块控制` 9 条；`testEncodeSize` 的断言全部换成 8 对齐）。
- 出包 **VCODE 73**（VNAME 仍 `0.1`），构建 `2026-10-29 16:54`。
- dex 核验：`needAdapterScreen=1` / `module control, all` / `Touch cipher ->` /
  `触摸:明文` / `尺寸:原生` 均在。

装机后按这个顺序看：

1. **触摸能不能点**（这轮的头号目标）。日志里 `TOUCH DOWN ... plain` 才是明文；
   若还是 `encrypted`，按一下「触摸:密文」再按回来（切一下会重新下发开关）。
2. **画面是不是完整的**。日志应有 `0x18007 plaintext 08d01510f809181e4801 =
   {1:2768, 2:1272, 3:30, 9:needAdapterScreen=1}`（宽 2768，末尾 `4801`）。
3. **过渡画面还拉不拉**。首帧之后不应再有一次比例跳变。
4. 若上面任一条不对，点「尺寸:1920」+「重连」回到老行为，把这四行日志发过来。

### 69.7 这一轮没做的事

- **没有加「多指」**。协议上 0x68001 复合动作才带指针索引，单点消息（0x68002/3/4）
  的负载只有 x/y。等单点确认可用之后再谈双指。
- **没有动 `DISABLE_RESOLUTION_OPTION`**。它仍然必须开着，否则宽会被压回 1920；
  这一轮的三个修复都与它无关。

## 70. 0.1 之后第二十五轮：退回 VCODE 69 那套被验证过的编码/触摸配置

用户：

> 新版本直接触控失效了。在问这个问题之前的版本，除了切分辨率之后触控异常，其他都正常。

这是本轮唯一需要认真的判据：**VCODE 73 把「本来能点」的东西弄坏了**。所以这一轮
不是继续找新原因，而是**做减法** —— 把 73 里两处「按参考实现推出来的改动」退回去，
回到用户亲口确认「其他都正常」的那个配置上。

### 70.1 先把账记清楚：哪一版是什么配置

| 版本 | 0x18007 报的宽 | 第 9 位 | 9340 发什么 | 现场触控 |
|---|---|---|---|---|
| 69 | **2768**（8 对齐） | 不发 | AES 密文 | **正常**（切分辨率后才异常） |
| 70 | 2772（偶数对齐） | 不发 | AES 密文 | 用户反馈「点不了确认框」 |
| 71 | 2772 | 不发 | AES 密文 | 同上 + 返回键也无反应 |
| 72 | 2772 | 不发 | AES 密文 | 「正常分辨率可触摸时也没反应」 |
| 73 | 2768 | **`48 01`（开）** | **明文** | **整块失效**；切回密文一样 |

用户在 73 的日志里把两种都试过了（`17:47:09` 起明文，`17:47:21` 切密文，`17:47:26`
切回明文，共 100 多笔），**全都没有反应**。所以：

- 「9340 发密文被整帧丢弃」这个结论**不成立** —— 明文并没有让触控回来；
- 剩下唯一的差异就是 73 新加的第 9 位 `needAdapterScreen`。

这一位的语义是「引擎按自己那一档渲染，再适配到我们报的画布」。打开它之后，
**引擎认的输入坐标系也跟着变成它自己那档**，而我们仍按 2768×1272 发触点 ——
每一笔都落在它不认的位置上。表现正是「画面在动、点什么都没反应」。

这条推理仍然没有直接证据（拿不到引擎侧的输入坐标），但方向是确定的：
**把 73 的两处改动同时退回去**，回到 69 的字节。所以 `ALIGN` 保持 8（2768），
第 9 位默认不写，触摸默认密文 —— 于是 0x18007 的载荷又变回 8 字节
`08 d0 15 10 f8 09 18 1e`，与 VCODE 69 逐字节一致。

### 70.2 两处改动都留成按钮，不用再等我出包

调试栏现在有两颗对照按钮，**点完都要「重连」才生效**（0x18007 只在下一次握手发）：

| 按钮 | 默认 | 打开后 |
|---|---|---|
| `触摸:密文 / 触摸:明文` | 密文 | 立刻生效（下一笔就换），不需要重连 |
| `适配:关 / 适配:开` | 关 | 写 `48 01`；**已知会让触控失效**，只为复现「画面拉伸」那一半 |

这样万一哪天结论又翻了，你自己切一下就能验证，不必再等一个版本。

### 70.3 0x10026 终于被读到了（但仍然只看不动）

上一轮加的「解密 0x10026 → 回 0x18028 模块控制」其实**一次都没执行过**：
读循环里那道闸门是 `if (ch == CMD && !handshakeDone)`，而这条通知正好在
`0x18009` 发出、`handshakeDone` 置位之后到达 —— 73 的日志里它只留下一行裸帧，
后面什么都没有。

现在给 `0x10026` 一个例外（握手之后也处理），但**只解密 + 打日志，不发 0x18028**：
VCODE 70 完全没回这一包而触控是好的，说明「模块没开」不是触控失效的原因；
在这个节骨眼上补发一个从未在这台 Car+ 上验证过的包，只会多一个变量。
日志会写成这样，方便下一轮再判断：

```
0x10026 = MD channel state: 7 entries [1=0 2=0 …] (decrypted from 48B) - the peer counts
these as off; the reference would answer 0x18028 (we do not, VCODE 70 had touch working without it)
```

### 70.4 车机上那个点不动的「需要确认修改分辨率」

用户给的规则很明确：

```
Car+ 用默认档位 → 听车机的，用 0x18007 里报的屏幕分辨率
Car+ 用手动档位 → 坚持它自己那个，并在车机上弹「需要确认修改分辨率」
```

手动档位时我们只能跟着它走。所以这一轮把「跟着走」做完整：

1. **学到就记下来**：`0x10008` 或 SPS 回的尺寸 ≠ 我们的请求 → `peerOwnFormat`；
2. **记下来就存进偏好**（`Prefs.peerW/peerH`）：以前只在内存里，进程被杀就得重学，
   而重学的代价是车机上再弹一次那个**点不动的框**；
3. **学到新档位后自动重握一次**：车机上那个框出现时，触摸是进不去的，唯一不需要
   用户点它的办法就是「带着新尺寸再握一次手」。所以学到后 1.8 秒发起一次自动重连 ——
   这一次**不清记忆**（`reconnectImpl(relearn=false)`），第二次握手的请求正好等于
   对端想要的尺寸，框不会再出现。每个「用户主动连接」周期只做一次（`autoRelearnLeft`），
   防止档位抖动时来回重连；
4. **用户按「开始连接」= 他改过设置** → `relearnSize()` 清掉记忆重新按屏幕试探，
   如果他改回了默认档位，就能重新拿到原生分辨率。

### 70.5 验收

- `check.sh`：44 kt → **116 classes**，OK。
- `build-test.sh`：**328 通过 / 0 失败**。`[25]` 改成「默认只发前三个字段」10 条
  （默认 8 字节、打开后 10 字节且前 8 字节不变）；`[26]` 只验证解析（不再要求回包）；
  新增 `[27] 对端自有档位` 6 条：默认报 2768 → 记下 1920×1080 后改报它 →
  `relearnSize()` 回 2768 → `w=0` 当忘掉 → 屏幕未知时也不会把尺寸报成 0。
- 出包 **VCODE 74**（VNAME 仍 `0.1`），构建 `2026-10-29 18:01`。
- dex 核验：`needAdapterScreen` / `适配:关` / `适配:开` / `Remembered peer profile` /
  `re-handshaking once with` 均在。

### 70.6 装机后按这个顺序看

1. **直接点画面**（别改任何设置）。日志里应是 `TOUCH DOWN ... encrypted`，
   而且手指点下去画面要动。这一条不对，就先别往下看，把日志发回来。
2. 日志里 `0x18007 plaintext 08d01510f809181e = {1:2768, 2:1272, 3:30}`
   —— **8 字节、末尾没有 `4801`**，这才是 VCODE 69 的配置。
3. 去 Car+ 改一次分辨率（手动档位）→ 车机上大概率还会弹一次框（这一次躲不掉），
   然后应该看到 `The peer has its own profile: re-handshaking once with …`，
   紧接着自动重连；**第二次连上之后框不该再出现**，画面按对端那档显示。
4. 之后再断线、重开应用，日志里应有 `Remembered peer profile … from the last run`，
   即不会再弹框。

## 71. 0.1 之后第二十六轮：调试栏瘦身、方向只剩两档、「开始连接」不再丢掉档位记忆

用户这一轮给了 8 条，其中 6 条是「调试栏里那几颗按钮没用」，1 条是方向档，
1 条是「关掉 APP 再连又回到自适应分辨率」。

> 新版本切换分辨率会先闪到异常界面，然后再闪一下又正常，不需要点确认分辨率修改界面。

这句先用一句话确认下来：**那是设计中的行为** —— 第一次握手必然要拿屏幕尺寸去撞一次
Car+，撞上手动档位它会弹「需要确认修改分辨率」，我们随即学到它的尺寸、再握一次手，
第二次就正常。这一轮只把中间那段等待从 **1.8s 缩到 0.7s**（闪得更短），没有动机制。

### 71.1 关掉 APP 再连又回到自适应：`startConnect()` 清多了

上一轮把学到的「Car+ 自有档位」持久化进 `Prefs.peerW/peerH`，`onCreate` 里也装回去了，
但 `startConnect()` 仍然调 `lk.relearnSize()` —— 它把这个记忆**清空**。于是：

```
关掉进程 → 重开 → 点「开始连接」→ 记忆被清 → 又报屏幕原生
   → Car+ 手动档位弹框「需要确认修改分辨率」→ 再学一次 → 再握一次手
```

用户看到的就是「关闭 APP 后，重连会恢复自适应分辨率」，以及开头那句「闪一下」。

现在分工写清楚，两个入口不再干同一件事：

| 入口 | 是否忘掉对端档位 | 什么时候用 |
|---|---|---|
| 开始连接 | **不**（沿用记忆） | 日常；关掉进程再打开也不丢 |
| 重连 | 是（`relearnSize()`） | 刚在 Car+ 里改过设置（含改回默认档） |
| 对端收掉会话 | 不，但补一次自动重握名额 | 在 Car+ 里切分辨率时 |

配套三处：

- **对端这次编出来的正好是我们请求的尺寸**（`notePeerSize` 早退分支）→ 说明它回到了
  **默认档位**，把记忆清掉，而且**持久化的那一份也清**（`onPeerProfile(0, 0)`）。
  只清内存的话，下次冷启动又把旧档位装回来；而 Car+ 在默认档位下对任何请求都点头，
  于是永远停在那个人工档位上 —— 看起来就是「怎么都回不到自适应」。
- **`onRoundEnd` 补一次重握名额**。切换分辨率时 Car+ 会先收掉会话，新一轮如果撞上
  手动档位，就靠「学到尺寸后再握一次」把那个点不动的框躲过去；以前名额只有用户按
  连接/重连时才给，切分辨率这条路上早就用光了。
- **换方向 = 重新谈一次**（`pickOrientation` 调 `relearnSize()`）。这一条是被写完之后
  又推翻的：本来我给 `setCarScreen` 加了「记忆里的档位方向与当前方向不一致就不照搬」，
  想过一下发现那是**死锁**——Car+ 手动档位下不采纳我们的请求，不弹框确认它一帧都不发，
  于是「用户选了竖屏、Car+ 停在一个横向手动档位」就变成：我们按竖屏报 → 它弹框 →
  我们学到它的横向档位 → 按方向守卫又不用 → 再报竖屏 → 框永远在，触控也永远死。
  所以 **跟对端档位必须压过方向偏好**；想按方向重谈，就走「换方向」或「重连」这两条
  会清记忆的路。日志里会多一句
  `[peer profile is 1920×1080, other orientation than the setting]`，一眼能看出是谁让的步。

### 71.2 调试栏：删四颗，加一颗

| 按钮 | 处理 | 原因（用户原话 / 现场） |
|---|---|---|
| 触摸:密文/明文 | 删 | 「明文会直接无法触摸」—— 9340 只在密文下能点，没有第二选项 |
| 适配:关/开 | 删 | 「没任何作用」，而且一开就废触控（VCODE 73 实测） |
| 尺寸:原生/1920 | 删 | 「没啥用」—— 原生这条路 VCODE 74 已经通了 |
| 返回键 | 删 | 「不生效，没作用」（`0x68008` 在 Car+ 上没有任何反应） |
| **断开** | **加** | 「断开连接并返回首页」 |
| 显示:适应/拉伸 | 留 | 唯一一个真的会改变画面的开关 |
| 解码:M3/本地、重连、测音、要焦点、播报、日志、首页、退出 | 留 | 排障时都用得上 |

三处原来靠按钮改的值现在写死在代码里，注释里指回本文与 `CarlifePlusLink` 的对应段：

```kotlin
lk.setTouchEncrypt(true)          // 9340 只认密文
lk.setNeedAdapterScreen(false)    // 第 9 位一开就废触控
// encodeScreenSize() 不再有 force1080 分支
```

「断开」走的是首页那颗「停止等待」的同一条路（`stopConnect()`）：撤保活通知、停解码器、
清画面尺寸、`showPage(PAGE_HOME)`。**不退出进程** —— 想彻底退出还有「退出」。

### 71.3 屏幕方向：「自动」删掉，默认横屏

`Prefs.ORIENT_AUTO` 整个删除。它的毛病不在判断逻辑，而在**时机** —— 要等画面宽高
才知道朝哪边转，于是投屏页先进去、再转一次，用户看到「先横过去、再竖回来」。

```
旧：0=自动  1=横屏  2=竖屏     ← 数字是历史存值，不能改
新：        1=横屏（默认）2=竖屏
```

`orientation()` 读出来只有两种情况：**是 2 就竖屏，其它一律横屏**。旧版本存过 0
（自动）的用户自动落到横屏，不需要写迁移代码 —— 这也是为什么常量值保持 1/2 不动。

顺手把首页「手机屏幕」那一行改成直接问 `encodeScreenSize()`：1.45 那套「按上一次投屏的
横竖关系把宽高翻一下」的启发式在方向已经明确之后就没意义了，留着只会显示一个和设置
不一致的数字。

### 71.4 验收

- `check.sh`：44 kt → **116 classes**，OK。
- `build-test.sh`：**330 通过 / 0 失败**（`[27]` 新增两条：对端档位优先于方向档、
  换方向后重新试探回到屏幕原生）。
- 出包 **VCODE 75**（VNAME 仍 `0.1`），构建 `2026-10-29 23:28`。
- dex 核验：`断开` / `横屏` / `竖屏` / `other orientation than the setting` /
  `dropping the remembered peer profile` 均在；`触摸:明文` / `适配:开` / `尺寸:1920`
  已消失。

### 71.5 装机后看这几行

1. 打开 → 连一次 → 进投屏。**投屏页应该是横的**（方向档默认横屏）。
2. 日志 `0x18007 plaintext 08d01510f809181e = {1:2768, 2:1272, 3:30}` —— 横屏时报
   `长边×短边`（本机屏幕 2772×1272，8 对齐后 2768×1272）；选竖屏则反过来
   `08f80910d015181e = {1:1272, 2:2768, 3:30}`。
3. 关掉 APP（划掉最近任务）再打开、再连：日志里应有
   `Remembered peer profile … from the last run`，**不该**再闪「需要确认修改分辨率」。
   若确实闪了，说明记忆里那一份是旧的（Car+ 改过）—— 长按调试栏的「重连」让它重新试探
   （第 72 章：普通重连已经不清记忆了）。
4. 调试栏只剩：解码 / 显示 / 重连 / 断开 / 测音 / 要焦点 / 播报 / 日志 / 首页 / 退出。
5. 投屏页点「断开」→ 应立刻回到首页、通知栏那条「投屏中」也一起消失。

## 72. 0.1 之后第二十七轮：「重连」和首页连接合成一条路、日志面板不再跳回顶部

两条都是「上一轮改出来的副作用」，一句话总结：**记忆又被清掉了**、**滚动的时机算错了**。

> 1、调试界面点重连，会跟首页连接不一样，又会跟之前一样，强制变成手机分辨率了
> 2、日志界面，有新日志到达在最底下，但界面会跳到最上面，看不到新日志

### 72.1 调试栏的「重连」为什么和首页连的不一样

上一轮（第 71 章）把两个入口写成了**两个不同口径**：

```kotlin
startConnect()  → syncEncodeSize()            // 沿用记忆里的对端档位
reconnect()     → reconnectImpl(true)
                  └─ lk.relearnSize()         // 把记忆清掉，重新按屏幕谈
```

`relearnSize()` 清的正是「Car+ 自有档位」（持久化的 `Prefs.peerW/peerH` 也一起清）。
记忆一空，下一次握手报的就是**手机屏幕原生尺寸**，而 Car+ 在手动档位下不采纳这个请求 ——
于是车机上闪一下「需要确认修改分辨率」，分辨率被拉回手机那块屏。用户看到的现象就是
「调试界面点重连，强制变成手机分辨率」。

当初给「重连」清记忆的理由是「用户按重连大概意味着他刚在 Car+ 里动过设置」。
这个假设代价太大：**日常的重连（出问题想重来一次）远多于改设置**，而每次重连都要
重新撞一次档位。所以这一轮把口径合并：

| 入口 | 是否忘掉对端档位 | 什么时候用 |
|---|---|---|
| 开始连接 | 不（沿用记忆） | 日常 |
| **重连**（调试栏 / 状态栏通知 / 自动重连） | **不**（沿用记忆） | 日常；出问题重来一次 |
| **长按**「重连」（调试栏） | 是 → `relearnSize()` | 刚在 Car+ 里改过分辨率（含改回默认档） |
| 换屏幕方向（设置页） | 是 → `relearnSize()` | 换方向本来就换一套尺寸 |

`reconnectImpl(relearn)` 的形参保留着，但**所有正常入口都传 false**，只有长按这一条传
true。不加第五颗按钮 —— 这一栏已经删过四颗「偶尔有用」的按钮（第 71 章），而长按不会误触：

```kotlin
val rb = smallButton("重连") { reconnect() }
rb.setOnLongClickListener {
    hint("忘记对端档位，按屏幕尺寸重新协商一次分辨率…")
    reconnect(relearn = true)
    true
}
```

顺手把 `autoRelearnLeft = 1` 从 `if (relearn)` 里挪出来：**无论清不清记忆**，这一轮都可能
学到对端的新档位（比如用户把手动档从 A 换到 B），学到之后得有名额去「重握一次」，
否则车机上那个点不动的确认框就留在那儿了。

### 72.2 日志面板：滚动时机算错了，然后被自己的判断锁死在顶部

`refreshLog()` 每秒跑一次。旧代码：

```kotlin
val follow = scrollDown || !sv.canScrollVertically(1)   // 换文本之前算 —— 这一步是对的
val keep = sv.scrollY
lt.text = text                                          // ← 换了文本，新高度还没量出来
sv.post { if (follow) sv.fullScroll(FOCUS_DOWN) else sv.scrollTo(0, keep) }
```

问题就出在那个 `sv.post`：它跑在**下一次布局之前**。面板第一次打开时，TextView 的旧高度
还是 0，`fullScroll(FOCUS_DOWN)` 于是把 scrollY 滚到 **0**；等布局把内容撑高，scrollY
还停在 0 —— 屏幕上就是「新日志在最底下，界面停在最上面」。

更坏的是它**会自己锁死**：从这一刻起 `canScrollVertically(1)` 恒为 true，
下一轮 `follow` 就永远算成「用户正在往上翻着看」，再也不会跟到底。所以这个 bug 一旦
出现就是永久的，只有重新开关面板才会好（而重新打开又立刻踩同一个坑）。

修法：**把滚动挂到「这次文本换完之后的那一次布局落定」**

```kotlin
val fix = object : View.OnLayoutChangeListener { ... 滚到 follow ? 底 : keep ... }
lt.addOnLayoutChangeListener(fix)        // 布局完成 → 用新高度算，滚对
lt.postDelayed({ ...同一件事... }, 50)    // 兜底：文本高度恰好没变时布局不会来
```

两个名额用 `logScrollFix === fix` 互斥，谁先跑谁干活，晚到的什么都不做；
下一次换文本前先把上一个监听摘掉（`removeOnLayoutChangeListener`），不会越叠越多。

### 72.3 验收

- `check.sh`：44 kt → **117 classes**，OK。
- `build-test.sh`：**330 通过 / 0 失败**（两条都是 UI 时序，纯逻辑自测覆盖不到）。
- 出包 **VCODE 76**（VNAME 仍 `0.1`），构建 `2026-10-29 23:55`。
- dex 核验：`Reconnect keeps the learned peer profile`、`Re-probing the encoder size`、
  `忘记对端档位` 均在；旧串 `Auto-reconnect keeps the learned peer profile` 已消失。

### 72.4 装机后看这几处

1. 连上之后进投屏，**点调试栏那颗「重连」**：画面重新起来后分辨率应与重连前一致
   （手动档位下仍是 Car+ 那个档），不再变成手机那块屏、也不再闪确认框。
   日志里应有 `Reconnect keeps the learned peer profile ...`。
2. 状态栏通知上的「重连」同理（走的是同一个方法）。
3. **长按**「重连」才会看到 `Re-probing the encoder size: forgetting the peer's own profile ...` ——
   这一条会真的按屏幕重新谈一次，车机上可能闪一次确认框，属于预期。
4. 打开日志面板，让它一直挂着：新行出现时**跟着往下滚**；手指往上翻之后停在原处
   （不会再被拽回底部，也不会跳回顶部）。

## 73. 0.1 之后第二十八轮：把「按屏幕尺寸协商」这个选择放回界面上

> 现在又有一个问题，用户更改到其他分辨率的话，屏幕分辨率的选项又没了，切不回来。

这是第 72 章修「重连别清记忆」时留下的另一半账单：**记忆一旦学成，就没有常态可见的
退出路径了**。能清掉它的只剩两个动作 —— 长按调试栏「重连」、在设置里把方向重选一次 ——
两个都是「用户得先知道有这么件事」的隐藏入口。于是「跟随 Car+ 档位」变成了单向门：
进去容易（自动学），出来只能靠猜。

### 73.1 入口：首页「手机屏幕」那一行

不新增行、不新增按钮（这一栏和设置页都已经被删怕了），直接把首页「屏 幕」卡片里的
**「手机屏幕」行做成可点**（右侧加 `›`，就是全站列表行同一个可点的样子）：

```
屏 幕
  投屏画面        1920×1080 · 16:9
  手机屏幕        2768×1272 · 2.18:1        ›   ← 点这里
```

点开是一个两选一的下拉框，**当前处在哪一项**由「记忆里有没有对端档位」决定：

| 选项 | 选中它会发生什么 |
|---|---|
| 按屏幕尺寸协商（2768×1272） | 忘掉学到的对端档位（内存 + `Prefs.peerW/peerH`），把屏幕尺寸重新写进 `0x18007`；**正连着就立刻重谈一次**（走 `reconnect(relearn = true)`，和长按重连同一条路） |
| 跟随 Car+ 档位（1920×1080） | 只是把当前记着的值念给用户听。跟随是**学来的结果**，不是开关 —— 见下 |

### 73.2 为什么「跟随 Car+」不能做成常驻开关

因为 Car+ 在**手动档位**下不采纳我们的请求：不弹框确认，它一帧都不发，而那个「需要确认
修改分辨率」的框我们点不动（第 70 章那条死锁）。所以「按屏幕尺寸」只能是**试一次** ——
试完由对端告诉我们它是哪种档位：

```
选「按屏幕尺寸协商」
  ├─ Car+ 是默认档 → 它采纳屏幕尺寸 → notePeerSize 早退，记忆清空 → 一直按屏幕
  └─ Car+ 是手动档 → 它不采纳 → 我们学到它的尺寸 → 自动重握一次 → 又回到「跟随 Car+」
```

也正是这个原因，界面上给的那句提示是「若 Car+ 仍是手动档位，它会退回自己那一档，属正常」。
真正的「切回屏幕分辨率」动作发生在 **Car+ 那边**：只要在 Car+ 里把手动档改回默认，
再点一次这一行，就永久回到屏幕尺寸了。

### 73.3 代码

- `CarlifePlusLink.peerProfile()`（新）：返回记忆的**副本**，没有就是 `{0, 0}`。
  界面层拿它判断下拉框哪一项是当前值；给副本是为了外面怎么改都不影响 `peerOwnFormat`。
- `HomeScreen.Actions.onPickResolution(anchor)`（新）：`screenResRow` 从
  `Ui.row(..., chevron = false, click = null)` 改成 `chevron = true` + 这个回调。
- `DbgActivity.pickResolution(anchor)`（新）：拼两项文案、按 `peerProfile()` 定当前值，
  选「按屏幕」时 `relearnSize()` → `syncEncodeSize()` →（正连着）`reconnect(relearn = true)`。

### 73.4 验收

- `check.sh`：44 kt → **117 classes**，OK。
- `build-test.sh`：**334 通过 / 0 失败**（`[27]` 新增 4 条：没学到时 `peerProfile` 是 0×0、
  学到后念得出、返回的是副本、选「按屏幕」后清空）。
- 出包 **VCODE 77**（VNAME 仍 `0.1`），构建 `2026-10-30 00:17`。
- dex 核验：`按屏幕尺寸协商` / `跟随 Car+ 档位` / `Resolution source -> screen` 均在。

### 73.5 装机后这样验

1. 先在 Car+ 里把分辨率改成某个手动档位 → 连一次 → 我们学到它（日志
   `Peer encodes … Car+ has its own resolution profile`）。
2. 首页「手机屏幕」那一行右侧应出现 `›`；点开，勾选在「跟随 Car+ 档位」上。
3. 在 Car+ 里把分辨率改回**默认** → 再点这一行 → 选「按屏幕尺寸协商（2768×1272）」。
4. 应看到：日志 `Resolution source -> screen …, forgot the peer profile …` →
   `Re-probing the encoder size` → 重连后 `0x18007 plaintext 08d01510f809181e`，
   画面按 2768×1272 上屏，日志里不再出现 `Car+ has its own resolution profile`。
5. 若第 3 步之后 Car+ 仍弹「需要确认修改分辨率」并退回自己那一档，说明它还在手动档位 ——
   这是对端的选择，不是我们的记忆没清（日志里那一行 `Resolution source -> screen` 就是证据）。

## 74. 0.1 之后第二十九轮：帧率提示改成「检测到才弹」

> 20/30帧的提示也通过检测来提示，而不是直接提示。

分辨率提示一直是「比过比例、差 3% 以上才弹」，帧率提示却从 1.31 起变成了
**每次连上无条件弹一次**（当时的理由：判据太严导致它从不出现，用户根本不知道
Car+ 里有帧率设置项）。代价是 60 帧的用户每次连上都挨一次劝 —— 这条这一轮改回去。

### 74.1 判据：只认握手协商出来的帧率

```
f = 0x10008 的 field 3（videoFormat()[2]）
  f <= 1    → 不提示（0 = 还没有值；1 = 对端没报，parseVideoFormat 的 max(1, …) 兜底）
  2..59     → 提示「投屏只有 f 帧」+ 去 Car+ 改成 60 的路径
  f >= 60   → 不提示
```

`f <= 1` 这一条是**必须留的**：`parseVideoFormat()` 里 `max(1, out[3])` 会把「对端没报
帧率」兜成 1，1.30 那版就是照着这个 1 弹了一句「投屏只有 1 帧」—— 用户看了只会觉得
这个应用在胡说（见 28.3）。现在 1 和 0 一样按「不知道」处理。

**为什么不用实测 fps**：要连跑好几秒才稳，静止画面下编码端本来就不发帧，专门误报
（27.5 记过同一条）。实测值仍然每秒算，只写进日志：

```
Frame-rate hint skipped: negotiated 60 fps, measured 58 fps - 帧率够用，不提示
Frame-rate hint: negotiated 30 fps (measured 29 fps) - low, telling the user where to raise it
```

### 74.2 顺手修掉一个会「永久吞掉提示」的时序

协商格式（`0x10008`）比首帧晚一点点到。以前 `maybeWarnFps()` 在首帧后 1.6s 跑，
若那一刻 `videoFormat()` 还是 null，它会拿 `f = 0` 判成「不用提示」并把 `saidFpsWarn`
置上 —— 这一轮就再也不会提示了（30 帧的用户也等不到）。现在：

```kotlin
val fmt = link?.videoFormat()
if (fmt == null) {                      // 还不知道，先别下结论
    if (fpsProbeTries < 4) { fpsProbeTries++; ui.postDelayed({ maybeWarnFps() }, 1200) }
    return                              // 注意：不置 saidFpsWarn
}
```

`fpsProbeTries` 在 `resetStream()` 里跟着 `saidFpsWarn` 一起归零，重连/新一轮都重新数。

### 74.3 判据抽成纯逻辑，锁进自测

`FpsHint`（新文件，`object` + `@JvmStatic`，已加进 `build-test.sh` 的 `LOGIC`）：

```kotlin
FpsHint.decision(f)  → SKIP_UNKNOWN / SKIP_ENOUGH / WARN
FpsHint.describe(d)  → 日志里那句中文说明
```

这条判据前后改过三次，每次栽的都不是文案而是「什么才算检测到」，所以这一轮不再靠
注释记着，而是让自测盯着它。

### 74.4 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**343 通过 / 0 失败**（新增 `[28]` 九条：60/120 不弹、1 与 0 与负数
  不弹、20/30/59 弹、三种结论都有说明文案）。
- 出包 **VCODE 78**（VNAME 仍 `0.1`），构建 `2026-10-30 01:32`。
- dex 核验：`Frame-rate hint skipped: negotiated`、`帧率不足，提示用户去 Car+ 改` 均在；
  旧串 `投屏帧率建议` 已消失（只剩「投屏只有 N 帧」一种标题）。

### 74.5 装机后这样验

1. Car+ 帧率是 60 时连上 → **不该再弹**帧率提示；日志里有一行
   `Frame-rate hint skipped: negotiated 60 fps …`。
2. Car+ 里把帧率改成 30 → 重连 → 进投屏约 1~2 秒后弹「投屏只有 30 帧」，
   正文里路径是「设置 → 显示设置 → 帧率设置」。
3. 设置里关掉「帧率不足提示」→ 30 帧也不再弹（日志 `the user turned it off`）。

## 75. 0.1 之后第三十轮：帧率判据改成「实测峰值优先」、日志面板跳顶的真凶抓到了

> 判断条件太苛刻了，出画面一小段时间内，只要有超过30帧的画面，就认为已经设置为60帧。
> 另外，日志刷新还是有问题，新日志到达之后，界面还是会直接跳到最上面。
> 改成本身在最底的话，就跟随日志持续显示；不在底的话，就不动。

### 75.1 帧率提示：先看实测，再参考协商值

VCODE 78 把判据收到「只认协商帧率」之后，出现了新的误报：**协商报 30、画面其实很顺**
（对端手上是 60 帧档，只是握手回包里那个 field 3 写着 30）—— 提示照弹。用户的判断标准
比我们宽松：他只看画面。

```
fps = 出画面后 3 秒观察窗口内实测到的最高帧率（每 500ms 采一次，只留峰值）
  峰值 > 30   → 认定对端配的是 60 帧档，不提示（哪怕协商说 20/30/没报）
  峰值 <= 30  → 回头看协商值：<= 1 不提示（没报）、2..59 提示、>= 60 不提示
```

**关键在「峰值」，不是在「峰值低就说明卡」**：静止画面下编码端本来就不发帧，测到 5 帧
说明不了任何问题（见 27.5）。所以这条证据是**单向的** —— 高过 30 一定
不提示；没高过才轮到协商值说话。窗口 3 秒是因为解码器从「刚起来」到满帧就要一两秒，
太早下结论正好把 60 帧档判成 30 帧（V78 的用户抱怨就是这个）。

判据本体在 `FpsHint.decision(negotiated, measuredPeak)`，四种结论：
`SKIP_UNKNOWN` / `SKIP_ENOUGH` / `SKIP_MEASURED` / `WARN`，`describe()` 给日志一句话。

### 75.2 日志跳顶：不是滚动时机，是 TextView 自己在滚

VCODE 76 认定了「滚动时机算错」（用 `sv.post` 跑在布局之前），改完用户仍然报同样的现象 ——
说明**那次不是主因**。真正的原因在面板构建那一行：

```kotlin
lt.setTextIsSelectable(true)      // ← 真凶
```

`setTextIsSelectable(true)` 会把这个 TextView 变成带 `Editor` 的可聚焦控件。每次
`setText()` 之后，它自己会调 `bringPointIntoView` 把「选择起点」带进可见区 ——
而新文本的选择起点永远是**第 0 个字**。这个请求一路走到外层 `ScrollView` 的
`requestChildRectangleOnScreen`，结果就是**滚到顶部**。

它最阴的地方是**发生在我们的滚动之后**：`OnLayoutChangeListener` 里刚把视图滚到底，
TextView 接着把光标带进视野，把 scrollY 归零。所以只调「滚动的时机」永远按不住。
这一行删除，改用头上的「复制」按钮（整段一次拿走）。

### 75.3 顺手把滚动的三处判据也收紧

| 位置 | 旧 | 新 |
|---|---|---|
| 是否贴底 | `!sv.canScrollVertically(1)`（离底 1px 就答「没贴底」→ 永不跟随） | `scrollY >= maxScroll - 8dp`，[logAtBottom] |
| 滚到底的方式 | `fullScroll(FOCUS_DOWN)`（也走 `requestChildRectangleOnScreen`） | 自己按 `child.height + margins - sv.height` 算目标再 `scrollTo` |
| 事后确认 | 无 | 100ms 后再看一眼：若「本来要跟随、用户这几百毫秒没自己滚、当前不在底部」→ 纠回底部（日志留一行 `Log panel drifted to …`） |

「用户自己滚过」用滚动监听 + 120ms 时间窗区分（我们自己的 `scrollTo` 也走监听，得排除）。
这样「往上翻着看的时候被拽回底部」的老毛病不会回来。

### 75.4 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**350 通过 / 0 失败**（`[28]` 扩到 16 条：协商 30 但峰值 45 → 不提示、
  峰值正好 30 → 仍提示、峰值 31 → 不提示、峰值低于协商值不反向判……）。
- 出包 **VCODE 79**（VNAME 仍 `0.1`）。
- dex 核验：`实测画面超过 30 帧`、`Log panel drifted to` 均在；`setTextIsSelectable` 已不再调用。

### 75.5 装机后这样验

1. Car+ 手上是 60 帧档但协商值报 30 的情况：进投屏后**不该再弹**帧率提示，
   日志 `Frame-rate hint skipped: negotiated 30 fps, measured peak 5x fps - 实测画面超过 30 帧…`。
2. Car+ 真的设成 30 帧：进投屏约 3~5 秒后弹「投屏只有 30 帧」（观察窗口走完才判）。
3. 日志面板一直挂着：新行出现时跟着往下滚，**不再跳回顶部**；
   手指往上翻之后停在原处，新行进来也不动；翻回底部又恢复跟随。
4. 长按日志文本不再能选中（这是 75.2 的代价），复制用头上的「复制」按钮。

## 76. 0.1 之后第三十一轮：帧率提示说清 20 / 30 档、分辨率来源挪到「投屏画面」

> 还有可能是20帧，区分20/30。
> 另外，将手机屏幕那两个选项放到投屏画面那里去。

### 76.1 提示里那个数字：改成「档位」而不是协商值

Car+ 的帧率设置是 **20 / 30 / 60** 三档。VCODE 79 的提示标题写的是协商值（`0x10008`
的 field 3），而协商值恰恰是最不可信的那个数 —— 上一轮用户报的「协商报 30、画面按 60
在跑」就是证明；反过来它同样可能报 30 而实际是 20 帧档。

所以新增 `FpsHint.tier(negotiated, measuredPeak)`，**实测优先，协商值只在完全测不到时兜底**：

```
实测峰值 > 30        → 60 帧档
实测峰值 25..30      → 30 帧档
实测峰值 1..24       → 20 帧档
实测峰值 = 0（静止）  → 退回协商值，按同一口径分（> 24 → 30，2..24 → 20，<= 1 → 不知道）
```

分界选 **24**：20 帧档跑不到 25，30 帧档偶尔掉到 25 也不会被误归到 20。提示文案变成
「投屏只有 20 帧」/「投屏只有 30 帧」，正文里的数字跟着走，`Prefs.lastFps` 也存档位。

判据本身（弹不弹）没变：峰值 > 30 不弹、协商 ≥ 60 不弹、协商没报不弹、其余才弹。
`tier` 只决定「弹的时候说几帧」。

### 76.2 分辨率来源：从「手机屏幕」行挪到「投屏画面」行

```
屏 幕
  投屏画面      1920×1080 · 16:9      ›   ← 点这里：按屏幕尺寸协商 / 跟随 Car+ 档位
  手机屏幕      2768×1272 · 2.18:1
```

VCODE 77 先挂在了「手机屏幕」那一行（当时只想找个常态可见的地方）。这个选择实际决定的是
**我们向 Car+ 声明哪个编码尺寸**，落点就是那块投屏画面，所以挪到「投屏画面」行更贴题。
「手机屏幕」行退回纯展示（无 `›`、不可点）。

下拉框内容、当前值判定、选完之后的动作全都没变（仍走 `pickResolution`）：
选「按屏幕尺寸协商」= `relearnSize()` + 同步 `0x18007` +（正连着）立刻重谈一次。

### 76.3 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**361 通过 / 0 失败**（`[28]` 扩到 27 条，新增 11 条档位判定：
  20/20→20、30/30→30、30/18→20、20/28→30、峰值 24→20、25→30、45→60、
  没测到时退回协商值 60/30/20、都没有→不知道）。
- 出包 **VCODE 80**（VNAME 仍 `0.1`）。

### 76.4 装机后这样验

1. Car+ 设成 **20 帧** → 进投屏约 3~5 秒后弹「投屏只有 **20** 帧」。
2. Car+ 设成 **30 帧** → 弹「投屏只有 **30** 帧」。
3. Car+ 设成 60 帧 → 不弹（日志 `measured peak 5x fps - 实测画面超过 30 帧`）。
4. 首页「投屏画面」那一行右侧有 `›`，「手机屏幕」行没有；点「投屏画面」能选
   「按屏幕尺寸协商 / 跟随 Car+ 档位」，选完行为与 VCODE 77 一致。

## 77. 0.1 之后第三十二轮：「跟随车联设定」改名、并且真的能选回去

> 跟随Car+档位改一下，改成跟随车联设定。还有解决一点根据屏幕协商就显示还没学到的问题，
> 本身已经记住一个了。

### 77.1 改名

界面上把「跟随 Car+ 档位」改成 **「跟随车联设定」**（下拉项、提示语、注释一起改）。
日志里的 `Car+` 保留 —— 那是给排障看的具体对端名字，不是给用户读的。

### 77.2 「还没学到」为什么会冒出来

`relearnSize()` 以前把持久化的 `peerW / peerH` **一起删掉**。而它是「按屏幕尺寸协商」
这条路的入口，于是：

```
用户在跟着 1920×1080（已持久化）
  → 点「投屏画面」选「按屏幕尺寸协商」
      → relearnSize() 清内存 + 清偏好
  → 再点开同一个下拉框
      → 「跟随车联设定（还没学到）」   ← 明明上一秒还在跟着它
```

这不只是显示难看：**记忆一删，「跟随」这条路就没有目标了**，用户想切回去只能指望
Car+ 再弹一次确认框让我们重新学一遍。

### 77.3 把「记住的档位」和「当前是否在用它」拆开

| 存什么 | 含义 | 什么时候变 |
|---|---|---|
| `Prefs.peerW / peerH` | 最近学到的对车联档位（**历史值，只被新值覆盖**） | 学到新档位时写 |
| `Prefs.peerActive` | 当前是否拿它去协商 | 学到 / 用户手动选「跟随」= true；「按屏幕」= false |

- `setPeerProfile(w, h)`：w/h > 0 → 存两个值 + `active = true`；`w = 0` → **只**把
  `active` 置 false，尺寸留着（原来是连尺寸一起删）。
- `CarlifePlusLink.relearnSize()`：仍然清内存里的 `peerOwnFormat`，但回调语义变成
  「停止跟随」而不是「忘掉」；而且**无条件**回调 —— 持久化的那份可能和内存不一致
  （进程刚重建），漏这一次就会残留 `active = true`，下次开进程又把旧档位装回去。
- 启动装载（`onCreate`）：`peerW/H > 0 && peerActive()` 才装进链路。

### 77.4 下拉框现在是个真的双向开关

```
按屏幕尺寸协商（2768×1272）      ← 选它：停止跟随，重新报屏幕（正连着立刻重谈）
跟随车联设定（1920×1080）        ← 选它：把这对尺寸重新装进链路并按它重谈一次
```

- 第二项的数字取自 `Prefs.peerW/H`（历史值），所以「按屏幕」之后**仍然显示 1920×1080**，
  不再是「还没学到」；真的一次都没学过时才显示「还没学到」。
- 勾选在哪一项看 `link.peerProfile()`（内存里当前生效的那一对）。
- 选「跟随」会 `setPeerProfile` → `syncEncodeSize()` →（正连着）`reconnect()`，
  重连走的是**不清记忆**的那条路 —— 正是要带着这个尺寸再谈一次。

### 77.5 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**364 通过 / 0 失败**（`[27]` 加 3 条：选「按屏幕」后报的是屏幕尺寸、
  选回去后 `peerProfile` 与 `0x18007` 又都是 1920×1080）。
- 出包 **VCODE 81**（VNAME 仍 `0.1`）。
- dex 核验：`跟随车联设定` 在、旧串 `跟随 Car+ 档位` 已消失。

### 77.6 装机后这样验

1. 先连一次让 app 学到档位（例如 1920×1080）→ 首页「投屏画面」点开，
   第二项应写着「跟随车联设定（1920×1080）」，且勾在它上面。
2. 选「按屏幕尺寸协商」→ 画面重谈成屏幕尺寸；**再点开**，第二项仍然是
   「跟随车联设定（1920×1080）」（不再是「还没学到」）。
3. 选回「跟随车联设定（1920×1080）」→ 日志 `Resolution source -> peer profile 1920x1080,
   back from the screen size`，画面按它重谈。

## 78. 0.1 之后第三十三轮：对齐只求偶数、版本名带上构建号

> 分辨率对齐到偶数即可。
> 版本号改为0.1.0.xx，xx为VCODE。

### 78.1 对齐粒度 8 → 2（`EncodeSize.ALIGN`）

这条在 8 和 2 之间来回走过两趟，账目重列一遍：

| 版本 | 粒度 | 现场 |
|---|---|---|
| VCODE 69 | 8 | 报 2768×1272 → 画面全 |
| VCODE 70 | 2 | 改成 2，理由「8 没有规范依据」 |
| VCODE 72 | 2 | 报 2772×1272 → 用户报「显示不全 + 过渡画面被拉伸」 |
| VCODE 73 | 8 | 按「8 才不缺列」回滚 |
| **VCODE 82** | **2** | 用户要求「对齐到偶数即可」 |

VCODE 72 那次的归因（「多出来的 4 列是引擎没打算给我们的区域」）**一直只是推断**，
没有独立证据；而 8 对齐确确实实会白丢最多 6 个像素。唯一有规范依据的下限是
YUV 4:2:0 的**偶数对齐**，所以这一轮按用户要求收在 2：

```
snap(2772, 1272) → 2772×1272   本来就是偶数，一个像素不丢（VCODE 73~81 是 2768）
snap(1272, 2772) → 1272×2772   竖屏同理
snap(2773, 1273) → 2772×1272   只有奇数才少 1 列
```

**留下的观察点**：若再出现「画面显示不全 / 过渡画面被拉伸」，先看日志里
`0x18007 plaintext …` 报的值和 `Peer video format …`（SPS）回的值是不是同一个数 ——
是的话说明对端采纳了 2772，问题不在我们报的尺寸；不是的话再考虑回 8。

### 78.2 版本名：`0.1.0.<VCODE>`

`build.sh` 里 `VNAME` 不再手写，直接由 `VCODE` 派生：

```bash
VCODE=82
VNAME="0.1.0.$VCODE"      # → 0.1.0.82
```

- `versionName` / `Ver.VERSION`（关于页 + 启动日志）/ 包名文件名 `CarLinkMonitor-0.1.0.82.apk`
  三处同源，**装机后一眼能确认是哪一版**，不用再比对构建时刻。
- 以后只改 `VCODE` 一行；`VCODE` 仍然是 versionCode，必须单调递增，否则覆盖安装会失败。
- 顺带说明：`CarLinkMonitor-0.1.apk` 这个文件名到此为止，新包一律带四段版本号，
  根目录里旧的 `0.1` 可以删。

### 78.3 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**365 通过 / 0 失败**（对齐相关的断言全部改成偶数口径：
  2772 原样保留、2773→2772、`ALIGN == 2`、`fit(2760,1256)` 不动 8 的倍数）。
- 出包 **VCODE 82 / VNAME 0.1.0.82**，`aapt2 dump badging` 回读：
  `versionCode='82' versionName='0.1.0.82'`、`application-label:'车联小屏'`。

### 78.4 装机后这样验

1. 安装页/关于页应显示 **0.1.0.82**。
2. 进投屏，日志里 `Encoder size for 0x18007: 2772x1272 (even-aligned, …)`、
   `0x18007 plaintext 08 d4 15 10 f8 09 18 1e`（2772 的 varint 是 `d4 15`）。
3. 画面四边是否仍然完整 —— 这是这一轮唯一要盯的东西（对齐从 8 放宽到 2）。

## 79. 0.1 之后第三十四轮：CarLinkMini 的痕迹全部改成 CarLinkMonitor

> 将CarLinkMini的痕迹同步修改为CarLinkMonitor

`CarLinkMini` 是 1.29 那个包的名字（`CarLinkMini-1.29-0902.apk`），后来改名成
CarLinkMonitor，代码里的类名、包名、图标名都跟着换了，但有五处**字符串**留了下来 ——
它们不影响功能，所以几轮都没被发现，直到在导出目录里一眼看到它。

### 79.1 改了哪五处

| 位置 | 旧 | 新 | 用户会在哪儿看到 |
|---|---|---|---|
| `DbgActivity.saveZip` 的下载子目录 | `下载/CarLinkMini/` | `下载/CarLinkMonitor/` | 文件管理器「下载」里的文件夹名 |
| 导出提示文案 | `下载/CarLinkMini/xxx.zip` | `下载/CarLinkMonitor/xxx.zip` | 导出成功后的 toast / 提示 |
| `LogPack.zipName` 前缀 | `carlink-logs-…zip` | `carlinkmonitor-logs-…zip` | 导出的 zip 文件名 |
| `AppLog.TAG` | `CarLinkMini` | `CarLinkMonitor` | `adb logcat -s CarLinkMonitor` |
| `CarlifePlusLink.RECEIVER_ID` | `carlink-mini-receiver` | `carlinkmonitor-receiver` | 0x18027 的通道名（Car+ 侧看到的标识） |

前四处纯粹是「名字没跟上改名」。第五处是协议里 `0x18027` 的 field 1（通道名）：
对端只校验「非空且 ≤ 1024 字节」，不解析内容，跟 `RECEIVER_NAME = "车联小屏"` 同一类。
换成新名字只是让 Car+ 那边显示一致的标识，不改变任何字节结构。

### 79.2 两处**故意没动**的地方

- **`build/` 下的旧产物**：`build/_old/` 是历史 class/dex 的快照，改它们没有意义。
- **已经导出过的日志**：`下载/CarLinkMini/` 里那份是旧包留下的真实记录，
  重命名会让人误以为它是新包导出的。新包只往 `下载/CarLinkMonitor/` 写，
  旧目录可以自己删。

### 79.3 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**365 通过 / 0 失败**（自测里那条 zip 名正则同步改成
  `carlinkmonitor-logs-\d{8}-\d{6}\.zip`）。
- 全工程搜 `CarLinkMini` / `carlink-mini`（排除 `build/`）**零命中**。
- 出包 **0.1.0.83**。

### 79.4 装机后这样验

1. 调试 → 日志 → 导出：提示应是 `已导出 下载/CarLinkMonitor/carlinkmonitor-logs-<时间>.zip`。
2. 文件管理器进「下载」：新目录叫 `CarLinkMonitor`，旧的 `CarLinkMini` 里只有老文件。
3. `adb logcat -s CarLinkMonitor` 能看到日志（用旧 TAG 名就抓不到了）。

## 80. 0.1.0（第三十五轮）：换主题留在当前页 + 交叉淡出、解码方式改名、版本号回到 0.1.0

> 更换主题后，会跳回首页，保持在当前页面即可，同时加入主题切换动画。
> 去掉解码方式中，本地解码跟media3解码括号中的说明，media3改为Media3解码。
> 版本号改为0.1.0，从0.1.0开始迭代。

### 80.1 「换主题跳回首页」不是切页逻辑的错，是**宽度还没量出来**

上一轮的 `applyThemeMode()` 是这么收尾的：

```kotlin
rebuildUi()                 // 内部：buildUi() → showPage(PAGE_HOME)
showPage(PAGE_SETTINGS)     // 补回设置页
```

看着没毛病，但 `showPage(PAGE_SETTINGS)` 执行的那一刻，**新建的 Pager 还没被量过**
（`width == 0`）。`Pager.setPage()` 里是：

```kotlin
scrollTo(t * width, 0)      // t=1, width=0 → scrollTo(0, 0)
```

于是内部页码记的是「设置」，`scrollX` 却还是 0 —— 而 `scrollX == 0` 就是首页那一屏。
用户看到的就是「换个主题，人被打回首页」。同理，系统深浅色切换那条路
（`onConfigurationChanged` → `rebuildUi(); showPage(page)`）也是坏的：`page` 在
`buildUi()` 里已经被改成首页了，那次「补」等于补了个首页。

修法是把「留在哪一页」这件事交给 `rebuildUi` 自己：

```kotlin
private fun rebuildUi(fade: Boolean = false) {
    val keep = page                      // ① 重建之前先记下当前页
    ...
    buildUi()                            // ② 内部仍会落首页（首次启动要的）
    if (keep != PAGE_HOME) {
        showPage(keep)                   // ③ 立刻把状态摆回去（底栏、可见性、系统栏）
        root?.post { if (page == keep) showPage(keep) }          // ④ 布局给出宽度后
        root?.postDelayed({ if (page == keep) showPage(keep) }, 60)  // ⑤ 兜底一次
    }
}
```

第 ③ 步管「状态」，第 ④⑤ 步管「`scrollX` 真正落到那一页」——分开做才稳，因为
`showPage` 里还有 `syncSystemBars / applyOrientation / applyDebugVisibility` 这些
不看宽度的动作。`page == keep` 那个判断是防用户在这几十毫秒里自己划走了。

### 80.2 主题切换动画：把旧界面拍成一张图，压在新界面上面淡走

颜色是**构造 View 时读走**的，所以换色板只能重建整个视图树 —— 这是设计决定的，
做不了「逐 View 渐变色」那种过渡。能做的、也是最省事的：**交叉淡出**。

```kotlin
val snap = snapshot()        // 重建之前：root.draw(Canvas(bitmap))
buildUi()                    // 重建（新色板）
fadeOutSnapshot(snap)        // 旧图铺满 root，alpha 1 → 0，260ms
```

- 曲线用 `PathInterpolator(0.2f, 0f, 0f, 1f)`（M3 标准缓动），时长 260ms 和底栏翻页
  一致 —— 同一个界面里两个大动作同一条节奏，看着才是一套动效。
- 快照画不出来（宽高为 0、`Bitmap.createBitmap` 失败）就返回 null，退化成「直接换色」，
  不影响功能。
- **SurfaceView 的内容不在软件画布里**，所以投屏页上这张快照是黑的。但换主题只发生在
  首页 / 设置页（那两页投屏层是 `GONE`），系统深浅色切换时若正停在投屏页，
  淡出的就是一块黑 → 也不难看。
- 动画结束后 `removeView` + `bitmap.recycle()`，不留在视图树里。

### 80.3 解码方式：去掉括号、media3 → Media3解码

```diff
- 本地解码（低延迟，偶尔不顺）
- media3（更顺，延迟略高）
+ 本地解码
+ Media3解码
```

设置页那一行显示的也是 `Prefs.decoderName()`，一并改（原来写的是小写 `media3`，
现在统一成 `Media3解码`）。切完之后的提示语也从 `engineName()`（`media3/ExoPlayer`、
`本地 MediaCodec` 这种引擎名）换成 `Prefs.decoderName()` —— 用户看到的应该是他刚选的那一项。

日志里的 `media3` / `本地 MediaCodec` **保留**：那是排障时拿来对源码的引擎名，不是界面文案。

### 80.4 版本号：`0.1.0` 起重新迭代

```bash
VBASE=84                     # 「0.1.0」那一版的 VCODE，别再动它
VCODE=84
VNAME="0.1.$((VCODE - VBASE))"   # → 0.1.0
```

- 显示版本回到三段：**0.1.0 → 0.1.1 → 0.1.2 …**，每出一版末位 +1。
- 仍然只改 `VCODE` 一行；`VNAME` 由它算出来，不会忘。
- `VCODE` 还是 versionCode（现 84），**必须单调递增**，否则覆盖安装会失败 ——
  它和显示版本从此不是一回事了（0.1.1 对应的 VCODE 是 85）。
- APK 文件名跟着变成 `CarLinkMonitor-0.1.0.apk`。

### 80.5 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**365 通过 / 0 失败**（本轮三条都是 UI 时序/文案，纯逻辑自测覆盖不到）。
- 出包 **0.1.0**（VCODE 84）。
- dex 核验：`Media3解码` 在；旧串 `本地解码（低延迟，偶尔不顺）`、`media3（更顺，延迟略高）` 已消失。

### 80.6 装机后这样验

1. 设置页 → 换一次主题：**人还留在设置页**，并且能看到一次 260ms 的淡出过渡
   （不是「啪」一下换色，也不是闪一下首页）。日志 `Theme -> … rebuilding the UI in place (fade)`。
2. 系统里切一次深/浅色（跟随系统那一档）：同样留在当前页。
3. 设置 → 解码方式：两项是「本地解码」「Media3解码」，没有括号；设置行显示同步。
4. 关于页版本显示 **0.1.0**。

---

## 81. 0.1.1：整体换成 ColorOS 17 的 Coui 设计规范

用户这一轮只给了一句话：「全面改成 ColorOS 17 的 Coui 设计规范」。依据是四张
ColorOS「快捷指令」的截图 + 那个 APK（`Shortcuts.apk`）—— 反编译后能直接读到它
整套 `coui_*` 令牌，所以下面每个数字都有出处，不是照着截图「看着差不多」调的。

### 81.1 从 APK 里读到的（资源名没混淆）

| 令牌 | 值 | 用在哪 |
|---|---|---|
| `coui_round_corner_xxxl` | 28dp | 卡片圆角 |
| `coui_title_text_size` / `coui_textview_text_size` | 20 / 15sp | 标题 / 正文 |
| `summary_text_size` / `color_navigation_item_default_text_size` | 12 / 10sp | 副标题 / 底栏 |
| `card_title_font_color` | `#FF000000` / night `#FFFFFFFF` | 主文字 |
| `card_one_instruction_description_color` | `#8C000000`（55% 黑） | 次文字 |
| `couiBlueFifthNormal` / `Red60` | `#FF00BD13` / `#FFDB382C` | 绿 / 红 |
| `one_key_loading_progressbar_bg` | `#FFF2F2F4` | 页面底 |

截图取样（1272×2772、密度 3.0）对得上：页面底 `#F0F1F3`、卡片 `#FFFFFF`、
暗色页 `#000000` / 卡片 `#1A1A1A`、底栏胶囊暗色 `#1C1C1C`、图标蓝 `#0065FF`、
开关 `#0080FF`、绿 `#00BD13`、红 `#DB3829`；卡片圆角拟合 r≈83.5px ≈ 27.8dp；
页面边距 56px、卡片间隙 57px（≈18.7dp）。

### 81.2 与 M3 的三条硬差别（改的就是这三条）

```
颜色   中性灰底 + 纯白卡片（暗色纯黑 + #1A1A1A），一支固定蓝 #0066FF，
       **不再跟随系统动态取色** —— Coui 是品牌色，不是 Material You
形状   卡片 20 → 28dp；按钮全圆角；底栏从「贴底 80dp 色带」改成「悬浮胶囊」
字体   分组标题 12sp 灰色字距 label → **15sp 实色中粗**；行标题升到中粗
```

### 81.3 改了哪些地方

- `Ui.applyTheme()`：两套色板整组重写（暗色是**真黑**，不是深灰）。
  `PRIMARY` 亮暗同值 `#0066FF`；新增 `SWITCH_ON #0080FF`、`TRACK_OFF`
  （亮 `#D9DADC` / 暗 `#3A3A3A`）。
- `applyDynamicColor()` **停用**（空实现，保留调用点）：Coui 不跟壁纸取色。
- `CARD_RADIUS 20 → 28`、`PAGE_MARGIN 16 → 18`；新增 `NAV_HEIGHT 66` /
  `NAV_MARGIN 24` / `NAV_BOTTOM 12`。
- `section()`：15sp / 中粗 / 实色，去掉字距与 22dp 的大间隔（改 20/8）。
- `row()` / `switchRow()`：左右内边距 18dp；行标题中粗；行值改正文色不加粗；
  箭头色 `OUTLINE`；开关行的高亮不再自带 12dp 圆角（圆角交给卡片）。
- `primaryButton()`：54dp 高、17sp、白字；`pill()` 文案 15sp。
- `navigationBar()`：**重写**。外层透明 FrameLayout 负责 24dp 左右边距、12dp + 手势条
  inset 的下边距（投影画在它的留白里，所以 `clipChildren=false`），内层胶囊
  `#FFFFFF`/`#1C1C1C`、圆角 33dp、`elevation 10dp`。**没有选中药丸**了——
  Coui 只靠「图标变实心 + 标签变黑加粗」区分。`NavBar.scrollTo()` 变成空实现，
  `Pager` 的每帧回调保留（不动上层代码）。
- `M3Switch`：50×30 轨道、24dp 白拇指、3dp 边距、**关态不描边**、开态 `#0080FF`。
- 首页状态卡：四档（灰/黄/绿/红）**统一成中性卡**，颜色只出现在圆点与状态词上——
  整块染色的容器是 iOS 的做法，与参考应用对不上。状态大字 26sp 加粗。
- 首页「投屏画面」的值改成强调蓝（它是可点进去改的那一行）。
- `DbgActivity`：日志面板底、调试提示条、投屏浮层按钮的深色从 `#1D2024/#111318`
  统一到 `#141414/#1C1C1C`；`ON_VIDEO_TEXT` 改 `#F2F2F2`。

### 81.4 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**365 通过 / 0 失败**（本轮全是样式，纯逻辑自测覆盖不到）。
- 出包 **0.1.1**（VCODE 85）。
- dex 核验：`0.1.1` 在；旧的种子色注释 `#0B57D0` 已从产物里消失。

### 81.5 装机后这样验

1. 首页：底栏是**悬浮胶囊**（左右各留 24dp、有投影），选中项图标实心、标签加粗。
2. 亮色下卡片是纯白、页面底是浅灰（分层靠色差，卡片没有描边也没有阴影）。
3. 设置页的分组标题（外 观 / 投 屏 / 调 试 / 提 示）是**黑色 15sp 中粗**，不再是灰色小字。
4. 开关：开着是 `#0080FF` 胶囊 + 白色圆钮，关着是浅灰胶囊（**没有描边**）。
5. 首页四种连接状态都还在，但卡片底不再变黄/变绿/变红 —— 只有圆点和状态词变色。

---

## 82. 0.1.2：修好底栏投影 + 按 COUI 库的常量表校正底栏

用户报「底栏上边缘阴影没了」，并给了组件库地址 <https://suqi8.github.io/coui/>。
这个库（`suqi8/coui`，ColorOS 风格的 Compose Multiplatform 组件库）文档里带完整的
`Defaults` 常量表，正好把 0.1.1 里几个「照截图估」的数字替换成有出处的值。

### 82.1 阴影为什么只剩下面一半

```
投影由父容器裁   View 的 elevation 投影先画到视图外，再由父容器的边界裁掉溢出部分
0.1.1 的结构     外层 FrameLayout 的 padding 是「上 0 / 下 12dp」，胶囊顶在外层上边界
结果             向上扩散的那半圈投影全部落在容器外 → 上边缘一条干净的硬边
```

修法：外层上内边距给 **14dp**（`NAV_SHADOW_ROOM`），投影有落脚处。这个内边距不影响
胶囊位置（外层是 `Gravity.BOTTOM` + `WRAP`，胶囊底边离屏幕底仍是 12dp + 手势条 inset），
只是把外层的上边界抬高，多出来那块是透明的、不拦触摸（外层不 clickable，事件穿透）。

投影高度取 **8dp**（`NAV_LIFT`）。COUI 的 `FloatingToolbarDefaults` 默认 4dp、
`FloatingNavigationBarDefaults.ShadowElevation` 只有 1dp —— 那是给「贴着内容」的
浮条用的，我们这条要压在三页内容之上，4dp 在浅灰底上看不出来，取 8。

**暗色另加一圈 1dp 描边**（`NAV_EDGE #2E2E2E`）：elevation 的投影永远是黑色，
而暗色页面底是 `#000000`，黑投影落在纯黑上等于没有 —— 这是物理上的必然，不是参数
没调对。COUI 的悬浮组件也留了 `showDivider`（环绕细线）这个口子，默认 false，
系统在暗色下补细边。所以：亮色靠投影，暗色靠描边，两边都能「浮起来」。

### 82.2 从库常量表换掉的四个数

| 项 | 0.1.1 | 0.1.2 | 出处 |
|---|---|---|---|
| 左右外边距 | 24dp | **36dp** | `FloatingNavigationBarDefaults.HorizontalOutSidePadding` |
| 圆角 | 33dp（高度一半） | **24dp** | `FloatingToolbarDefaults.CornerRadius` |
| 图标 | 24dp | **28dp** | `FloatingNavigationBarDefaults.IconSize` |
| 条目间距 | 无（均分） | **12dp** | `FloatingNavigationBarDefaults.ItemSpacing` |
| 栏内左右内边距 | 0 | **12dp** | `FloatingNavigationBarDefaults.HorizontalPadding` |

条目间距的做法是「相邻两个各让 6dp」，首尾不再额外让，等于中间 12dp、两端贴栏内
12dp 的内边距 —— 边缘不会比中间更挤。

`FloatingNavigationBar` 在库里**只有图标没有文字**（它没有 `mode` 参数，而普通
`NavigationBar` 才有 `IconAndText`）。这里保留「图标 + 10~11sp 标签」，因为「首页 /
设置 / 关于」三个纯图标在车机场景不够自解释；其余几何按库走。

### 82.3 验收

- `check.sh`：45 kt → 118 classes，OK。
- `build-test.sh`：**365 通过 / 0 失败**。
- 出包 **0.1.2**（VCODE 86）。

### 82.4 装机后这样验

1. 底栏四周的投影是**完整一圈**（重点是上边缘，之前只有左右和下面有）。
2. 底栏左右离屏幕边各 36dp，比之前宽了一圈。
3. 圆角是 24dp（比 0.1.1 的「全胶囊」略方一点，这是库的默认值）。
4. 暗色下投影看不见是正常的，边上一圈 1dp 浅灰细线才是它「浮起来」的依据。

---

## 83. 0.1.3：底栏几何按实测重算 + 分类标题归位 + ColorOS 17「流体设计」三件套

用户这一轮四条：
```
1 底栏宽度、圆角不对
2 连接、屏幕、投屏之类的字体颜色不对
3 能否使用 ColorOS 17 的流体动效、柔性反馈、凝光视效
4 Shortcuts.apk 都支持 ColorOS 17 的新特性
```

### 83.1 底栏：把 0.1.2 照库常量算的那几个数推翻

上一轮按 COUI 文档的 `FloatingNavigationBarDefaults` 取了 36dp 外边距 / 24dp 圆角 /
28dp 图标 —— **那是库的默认值，不是这个应用的实际值**。这一轮直接量截图
（1272×2772、密度 3.0）：

| 量到的 | 值 | 0.1.2 是 | 结论 |
|---|---|---|---|
| 胶囊高 | 170px → **56.7dp** | 66 | 高了一整档 |
| 胶囊宽 | 870px → **290dp** | 352（屏宽−2×36） | 宽了一大截 |
| 圆角 | **半高（全胶囊）** | 24dp | 24 在 66 高上还行，在 56 高上会显得「不够圆」 |
| 图标 | 60px 上下 → 20~24dp | 28 | 偏大，标签被挤 |
| 标签 | 44px 字高 → **11sp** | 11 | 对 |

所以宽度不是「屏幕宽减固定外边距」，而是**内容自己撑出来再居中**：
`12 + 88×3 + 12 = 288dp`，正好对得上 290。窄屏（< 360dp）才退回
「屏幕宽 − 72dp」兜底。高度 56 = 上下 6 + 图标 24 + 间隙 2 + 标签 15。

### 83.2 分类标题：0.1.1 改错了，改回来

COUI 的 `SmallTitle` 常量表写得很清楚：

```
字号   12sp
字重   medium
颜色   onBackgroundVariant（= 我们的 DIM）
内边距 水平 32dp / 垂直 8dp，最小高度 16dp
```

0.1.1 把它做成了「15sp 实色中粗」—— 那是**参考应用编辑页里条件块的标题**
（`如果` / `就`，截图实测 #171717、44px 字高），不是分类标题。用户的原话正是
「连接、屏幕、投屏之类的字体颜色不对」。现在改回 12sp / DIM / 左缩进 32dp。

### 83.3 流体设计三件套（新增 `Motion.kt`）

ColorOS 17（2026-09 ODC26）把「流畅」拆成三个可命名的东西，官方英文名是
**Living Flow Design**：Luminous Effect / Fluid Motion / Flexible Feedback。
原生 View 上分别落到：

| | 做了什么 | 代码 |
|---|---|---|
| **柔性反馈** | 按下 80ms 收压到 0.955，松手 300ms 弹簧回位（过冲 5.9%，只弹一次） | `Ui.feedback(v)` |
| **凝光视效** | 按下处浮起一片跟手白光（`RadialGradient` 画在 `foreground`），拖动跟着走，松手 120ms 淡掉 | `Ui.GlowDrawable` |
| **流体动效** | 整页元素按阅读顺序错峰 38ms 从下方 14dp 浮上来；底栏选中的图标半正弦脉冲放大到 1.06 再落回 | `Ui.staggerIn` / `Ui.pulse` |

挂载点：所有可点列表行（含开关行）、三个按钮、底栏三个 item。

**弹簧不是 `OvershootInterpolator`**：系统的那个是三次曲线，过冲像被「推」过去；
ColorOS 的松手回弹是物理弹簧 —— 起手快、末段轻、只过冲一次。这里用二阶欠阻尼系统
的阶跃响应 `1 − e^(−at)·cos(bt)`，a=10 / b=9.5。`spring(1)` 归一化到正好 1，
否则动画会停在 1.001 上留下半像素的位移。

曲线参数全部进了自测（`[29]`，21 条断言）：两端归位、过冲有且只有一次、
幅度 < 1.10、最后 10% 单调收向 1、越界输入被夹住、错峰有 190ms 上限。

### 83.4 验收

- `check.sh`：46 kt → **121 classes**，OK。
- `build-test.sh`：**386 通过 / 0 失败**（新增 `[29]` 21 条）。
- 出包 **0.1.3**（VCODE 87）。

### 83.5 装机后这样验

1. 底栏：**窄了也矮了**（290×56，居中），两端是完全的半圆。
2. 「连接 / 屏幕 / 投屏」变成**灰色小字**（12sp），不再是黑色粗体。
3. 手指按住任何一行/按钮：整块轻微收一下，手指位置浮起一片白光，松手弹回来。
4. 从设置页切回首页再进来：卡片是**依次**浮上来的，不是一起出现。
5. 点底栏换页：选中图标会「跳」一下（放大 6% 再落回）。

---

## 84. 0.1.4：宽度按比例 + 真·磨砂玻璃（附「为什么第三方做不出系统模糊」的证据）

用户这一轮两条：

```
1 底栏宽度没有对齐目标应用，还是太宽了
2 几种 ColorOS 17 原生特效都没有，半透明柔性玻璃底栏也没，
  可以看看 Shortcut.apk 是怎么实现的，还是说只有系统应用可以用？
```

### 84.1 宽度：之前是「固定 dp」，换台机器就胖一圈

0.1.3 算的是**内容宽**：三个 88dp 的 item + 栏内 24dp = 288dp。这套算法在 424dp 宽的
机器上正好等于实测的 291dp，所以「看着没问题」；可它**不随屏宽变**：

| 屏宽 | 288dp 占屏 | 目标应用占屏 |
|---|---|---|
| 424dp | 67.9% | 68.6% |
| 393dp | **73.3%** | 68.6% |
| 360dp | **80.0%** | 68.6% |

所以「对齐」的正解是**比例**：`屏宽 × 0.686`（实测 873px ÷ 1272px），再夹在
「三个 item 各 68dp」的下限与「屏宽减 24dp×2」的上限之间。任何屏宽都同一比例，
左右留白也同比例。

### 84.2 玻璃：Shortcuts.apk 用的是 OPLUS 私有 API，第三方拿不到

把那个包的四张 dex 扫了一遍（字符串表 + 方法名），它确实有真玻璃，但用的是这些：

```
Lcom/oplus/view/OplusViewBackgroundRenderEffect;    ← 底栏/AppBar 的背景模糊本体
Lcom/oplus/graphics/OplusRenderEffect;
Lcom/oplus/graphics/OplusBlurParam;
checkOPlusViewBackgroundRenderEffectSupport          ← 它自己都要先探测一遍
supportsOplusViewBackgroundRenderEffect
applyGradientBlurRenderEffect / clearBlurRenderEffect
```

以及 25 处 `SpringAnimation` / `SpringForce` / `DynamicAnimation`（物理弹簧，不是插值器）、
9 处 `MotionEffect`（OplusView 的按压动效）。

`com.oplus.view.*` 在 `oplus-framework.jar` 里，属于 **boot classpath 的 hidden API** ——
第三方 `Class.forName` 都可能直接抛，就算拿得到也随时会被 ROM 的 hidden API 策略拦掉。
这就是它为什么写着 `checkOPlusViewBackgroundRenderEffectSupport()`：**连系统应用都要探测**。
AOSP 侧同理：`android.graphics.BackgroundBlurDrawable` 是 `@hide`；
公开的 `Window.FLAG_BLUR_BEHIND` 模糊的是**整个窗口背后**（桌面、别的应用），
不是「窗口里某一层」。

结论：**是的，基本只有系统签名 / 白名单应用能用。** 但等价的效果用公开 API 做得到：

```
1  把底栏背后那一层（Pager）用 View.draw(canvas) 画进一张小位图
2  1/4 降采样（290×56dp → 约 218×42 像素）
3  两遍分离式盒式模糊（Blur.boxBlur）
4  贴回底栏当背景，再叠 85% 的玻璃色 + 上缘 1~2dp 高光
```

滚动时每 80ms 采一次（`Glass.SAMPLE_INTERVAL_MS`），一张 218×42 的图两遍盒式模糊是
几百微秒的量级，不上 GPU 也不会掉帧。代价是**快照滞后**：内容在玻璃下面滚动时，
模糊图案最多落后 80ms —— 磨砂之后基本看不出来，能看出来的只有「它不再是纯色」。

另外把两页的底部留白从 116dp 收到 **88dp**：留太多，内容永远穿不过底栏，玻璃底下
永远是纯色，磨砂就白做了。

`Glass.oplusBlurSupported()` 会在启动时探一次私有类，并把结果打进日志
（`Glass nav bar: oplus system blur=false (system-app only), using self-drawn 4x snapshot…`）——
装机后翻日志就能确认这台机器到底给不给这个口子。

### 84.3 三个特效「看不见」的真实原因

不是没跑，是**在亮色主题下等于没画**：

| | 0.1.3 的问题 | 0.1.4 |
|---|---|---|
| 凝光 | 光斑是 15% **白**，叠在白卡片上还是白 | 亮色改用**强调蓝**，能看见 |
| 选中 | 半正弦 1→1.06→1，像呼吸灯 | 改成**先压到 0.86 再弹到 1.06**（受力→回弹两段） |
| 玻璃 | 实色白 + 描边 | 半透明 + 磨砂快照 + 上缘高光 |

`Motion.selectedScale` 的三段（1 → 0.86 → 过冲 → 1）进了自测：起点终点必须正好 1、
最低必须正好 0.86、过冲必须 >1.03 且 <1.10（顶得不够像没动，顶过了像坏了）。

### 84.4 验收

- `check.sh`：48 kt → **125 classes**，OK。
- `build-test.sh`：**396 通过 / 0 失败**（`[29]` 从 21 条扩到 32 条，新增 11 条模糊/动效断言）。
- 出包 **0.1.4**（VCODE 88）。
- dex 核验：`Glass nav bar`、`oplus system blur`、`com.oplus.view.OplusViewBackgroundRenderEffect` 都在。

### 84.5 装机后这样验

1. 底栏**比 0.1.3 窄一圈**（占屏 68.6%，任何屏都一样）。
2. 首页往下滚，卡片会从**底栏后面**穿过去 —— 此时底栏是**磨砂**的，能看出颜色但看不清字。
3. 底栏顶端有一条**亮边**（玻璃的边），暗色下还有一圈极细的浅灰轮廓。
4. 按住任意一行：整块收一下，手指底下泛**蓝色**的光（暗色下是白光），松手弹回。
5. 点底栏换页：图标先缩一下再弹起来。
6. 日志里搜 `Glass nav bar` 能看到这台机器是否开放了系统模糊。

## 85. 0.1.5：实现不了就不做——删掉全部「等效实现」，顺手把行高压回去

0.1.4 的结论是「系统模糊拿不到」，但当时的处理是**自己画一个像的**：把 Pager 画进位图、
降采样、盒式模糊，再叠半透明色和高光；顺带手写了凝光（径向渐变）、收压回弹（弹簧曲线）、
错峰浮入、选中三段缩放。用户装机后的结论只有一句：

> 实现不了就不实现，不要做等效实现，去掉已经做了的等效实现。

那就全删。这一版界面**回到纯 Material**：按压只有 RippleDrawable 的一层状态色，底栏是
实色胶囊 + elevation 投影，进页面不做入场动画。

### 85.1 删除清单

| 删掉的东西 | 原来在哪 | 现在 |
|---|---|---|
| `Glass.kt`（`GlassDrawable` + `Sampler` + OPLUS 探测） | 底栏背景 | 文件删除 |
| `Blur.kt`（`boxBlur` + 自测） | 玻璃快照 | 文件删除 |
| `Motion.kt`（`spring` / `pressScale` / `selectedScale` / `stagger` / `glowAlpha`） | 所有动画曲线 | 文件删除 |
| `Ui.GlowDrawable` + `Ui.feedback()` | 每一行、每个按钮、底栏每个 item | 删掉，行改回 `ripple(0, 0f)` |
| `Ui.staggerIn()` + `pulse()` | 首页 / 设置页构造时、底栏切页时 | 删掉，`select()` 只改图标与字重 |
| `DbgActivity` 里的采样器与滚动监听 | 建底栏之后 | 删掉（连 `viewTreeObserver` 那次注册一起） |

底栏背景改成：

```kotlin
background = if (dark) stroke(CONTAINER, NAV_RADIUS, NAV_EDGE, 1f, a)
             else    bg(CONTAINER, NAV_RADIUS, a)
elevation  = dp(a, NAV_LIFT)          // 8dp，没变
```

暗色那圈 1dp 描边留着 —— 黑投影落在纯黑页面上等于没有，这条和「玻璃」无关，
是在纯黑底上把胶囊轮廓拉出来的最低成本（对应 COUI 的 `showDivider`）。

### 85.2 行高：真凶是开关自己被撑到了 48dp

用户的原话是「选项高度太高了」。先把截图量清楚（两张都是 1272×2772）：

| 量到的东西 | 像素 | 反推 |
|---|---|---|
| 卡片左边缘 | 62px | 18dp × **3.5** ≈ 63px |
| 分隔线左端内缩 | 64px | 行内边距 18dp × 3.5 ✓ |
| 单行卡（主题） | 238px | 68dp = 6 + 56 + 6 |
| 两行卡（解码 + 画中画） | 491px | 140dp = 6 + 56 + **72** + 6 + 分隔线 |
| 开关轨道宽 | ≈177px | 50dp × 3.5 ✓ |

密度是 **3.5**（1272 / 3.5 = 363dp 宽 —— 用户把「显示大小」调大了一档，所以
以前按密度 3.0 反推的那几个数全偏小 14%）。上面这几行全部对得上代码，**唯一对不上的
就是开关那一行：72dp，比普通行高 16dp**。参考应用同位置是 58dp / 116dp。差 24dp，
来源有两处：

1. **`M3Switch.onMeasure` 把高度硬撑到 48dp**（「触摸区至少 48」）。开关行所以是
   48 + 12 + 12 = 72dp，比普通行高 16dp，一页里大半是开关行，整页看着就是「每一行都胖」。
   现在测量高度 = 轨道 30dp；48dp 的可点范围由**整行**给（`row.setOnClickListener`，
   行本身 56dp）。→ 开关行 = 56dp，与普通行同高。
2. **卡片上下各 6dp 内边距**（当年为了「行的高亮不溢到圆角外」）。现在改成 0，
   用 `clipToOutline = true` 按卡的圆角裁掉行的方角按压色 —— 这才是圆角卡片的标准做法。

顺带把分组标题的间距从 20/8 收到 **16/6**：卡到卡的空白从 40dp 降到 26dp。

### 85.3 按压色：那片蓝雾是「凝光」，不是水波纹

截图里「主题」整行泛着淡蓝、边缘还挺整齐 —— 那不是 ripple，是 `GlowDrawable`：
光斑半径取的是 `max(w, h) * 0.62`，而行的 w 就是整行宽，**一行被完整罩住**，
亮色主题下又特意用了强调蓝（0.1.4 为了让凝光「看得见」这么改的）。于是每一次按下
都像给这一行刷了一层蓝底。

现在按压色只有 `STATE_12`：亮色 `#1F000000` ≈ 12% 黑（白卡上 ≈ `#E1E1E1`，
参考应用实测那行是 `#E0E0E0`），暗色 `#1FFFFFFF`。底栏 item 本来就是这个色，没动。

### 85.4 验收

- `check.sh`：45 kt → **118 classes**，OK。
- `build-test.sh`：**365 通过 / 0 失败**（`[29]` 的 31 条动效/模糊断言随实现一起删了 ——
  没有实现就没有可测的性质，留着就是测一个不存在的模块）。
- 出包 **0.1.5**（VCODE 89）。
- dex 核验：`Lcom/taksss/carlinkmonitor/Glass;`、`Blur;`、`Motion;`、
  `OplusViewBackgroundRenderEffect`、`Glass nav bar` 全部**查无此项**。

### 85.5 装机后这样验

1. 设置页从「外观」滚到「提示」：每一行一样高（56dp），开关行不再比别的行胖。
2. 按住任意一行：只有一层中性灰的水波纹，**没有蓝色光斑、也不跟着手指走**。
3. 底栏是**实色**胶囊：内容从下面滚过去时不会被糊，字也透不过来。
4. 切换底栏 tab：图标瞬间换实心、标签变粗，没有缩放动画。
5. 首页 / 设置页打开时不再「依次浮上来」，直接就是终态。

## 86. 定稿：显示版本回到 0.1.0（versionCode 89）

用户对 0.1.5 的结论是「这个版本可以了」，随后要求「版本号改为 0.1.0」。

没有改任何代码——只把 `build.sh` 里的基准点挪了一格：

```sh
VBASE=89          # 原来是 84
VCODE=89          # 不动
VNAME="0.1.$((VCODE - VBASE))"   # → 0.1.0
```

为什么不是把 VCODE 改回 84：**VCODE 是 versionCode，覆盖安装只认它**，倒退就装不上了。
所以「重置显示版本」的做法永远是**把 VBASE 抬到当前 VCODE**，而不是把 VCODE 降下去。
`0.1.1`~`0.1.5` 这五个号作废，下次改动从 `0.1.1` 重新开始（VCODE 90）。

旧的那一版 0.1.0（VCODE 84，界面改造前）改名归档为 `CarLinkMonitor-0.1.0.84.apk`，
沿用更早 `0.1.0.82` / `0.1.0.83` 的「重名就补 vcode」惯例，不覆盖。

### 86.1 验收

| 项 | 结果 |
|---|---|
| `aapt2 dump badging` | `versionCode='89' versionName='0.1.0'` |
| `application-label` | 车联小屏（不含版本，见第 43 章） |
| dex 里的 `Ver.VERSION` | `0.1.0`（`0.1.5` 查无此项） |
| `Ver.STAMP` | `2026-11-05 20:46` |
| 产物 | `CarLinkMonitor-0.1.0.apk`（1,373,501 字节，与 0.1.5 同大小 —— 只换了版本字符串） |

## 87. 0.2.0~0.2.4：连接模式从「守端口」纠回「去连手机侧」，并把「还差一步」说清楚

第 86 章之后的一周都在连接这一件事上打转，记下来免得再走一遍。

### 87.1 0.2.0：把方向做反了

需求是「加一个连接模式，用于其他品牌的手机 / 平板」。当时的实现是**本机 bind 七条端口、
等对端连进来**（`acceptAll` / `bindServers`）。现场日志立刻否掉了它：

```
60s 只建立了一条 VIDEO，收到 3.4MB，一帧都解析不出来
```

3.4MB 不是 CarLife 的帧格式，说明那头根本不是按协议在说话。回去查 CarLife-MD-Lib 的端口表
和 USB 场景里的 `adb forward tcp:7200 tcp:7240` 才确认：**手机侧（MD）监听 7240 / 8240 / …，
车机侧（HU）监听 7200 / 8200 / …**。本应用永远是 HU，所以它该做的事是**连出去**。

### 87.2 0.2.1 / 0.2.2：方向纠正，删掉整条监听路径

- 0.2.1 改成主动连接 + 局域网扫描（`LanPeers`：先探网关，再扫本机 /24 的 7240）
- 0.2.2 用户明确「对方不会主动连入」→ `acceptAll` / `bindServers` / `acceptOne` /
  `closeServers` / `servers` / `acceptedSession` 全部删除，扫不到就等两秒再扫。
  握手起手式也只剩一种（车机侧先发 `0x18001`）

### 87.3 0.2.3：改名字

「连接对端」在界面上没人看得懂（「对端」是协议视角的词），统一改成**「手动连接」**；
说明也从讲机制改成讲动作：打开车联 → 选「百度CarLife+ 无线连接」。

### 87.4 0.2.4：自动连接连不上，根因不在我们这边

用户报「从 0.2.2 开始自动连接都连不上」。对着日志逐行核过：**自动模式那条路从 0.1.0
到 0.2.3 一个字节都没改过**（`git diff` 只有对端分支在动）。现场日志说明卡在哪：

```
15:25:32 Car+ launched (CarlifeActivity)
15:25:33 Nothing listens on 7240 yet: Car+ has not started its CarLife service
15:26:49 CMD port not up yet, still waiting (attempt 10)
15:27:00 attempt 25 — bringing Car+ back to the foreground so it re-binds them
```

`LanPeers.listening(7240)`（抢 bind 一次）证明 7240 上**确实没人监听**，所以不是地址族问题。
真正的规矩在第 2 章就写过、后来被「Activity 一起来就会 bind」这句乐观的注释盖掉了：

> **Car+ 的七条端口不是它一起来就开的，要你在它的界面里点一次「连接」。**

这一下点击第三方替不了（没有无障碍、没有 root）。0.2.3 之前，这句指引走 `hint()`，
只在调试模式显示；正式用的时候就剩一个「等待 Car+」的静止界面 —— 用户当然觉得是坏了。

修法不是改链路，而是**把这句必须知道的话说到用户面前**：

- `goCarPlus()` 拉起 Car+ 后置 `carPlusLaunched`
- 用户空手回来（`onResume` 且通道数 0）→ `askCarPlusStep()` 弹一次「还差一步」，
  正文只讲两件事：点哪一下、点完会发生什么；按钮「去 Car+」/「知道了」
- 每轮连接只讲一遍（`carPlusAsked`，`startConnect` / `stopConnect` 清）

### 87.5 0.2.4：手动连接也能「自己连自己」

用户指出：手动模式不只是连另一台手机，**也应该能像自动模式那样连本机自己，只是要手动点**。

原来的实现把这个可能性从两头堵死了：

1. `LanPeers.candidates()` 会跳过本机地址 —— 扫网段永远扫不到自己；
2. 手动模式里 `onNeedCarPlus` 直接 `return` —— 不拉 Car+，端口就永远不会开。

改法：

```
每一遍：探 127.0.0.1:7240（本机回环）→ 探网关 → 扫本机 /24
        选择规则 PeerPick.choose(lanHits 优先，一台都没有才用本机回环)
        什么都没找到 → onNeedCarPlus 拉 Car+，两秒后再来一遍
```

`PeerPick` 单独抽成纯逻辑并进自测（第 29 段，7 条）：网段里真有另一台设备时连它
（用户大概率是特意把车联开在那边的），一台都没有才连本机自己。

顺带删掉 0.2.3 加的那条误导日志（「本机自己在监听 → 手动连接要的是另一台设备」）：
那句话在 0.2.4 里已经是错的了。

### 87.6 验收

| 项 | 结果 |
|---|---|
| `build-test.sh` | 372 通过 / 0 失败（新增 PeerPick 7 条） |
| `aapt2 dump badging` | `versionCode='94' versionName='0.2.4'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | 「还差一步」「正在连接本机 Car+」「connecting to this device itself」在；0.2.3 那条误导日志已消失 |

## 88. 0.2.5：别在连上之后弹「还差一步」，手动连接彻底不碰 Car+

0.2.4 上线第一天的两条反馈，都是「做过头了」。

### 88.1 「还差一步」弹在了已经连上的时候

用户从 Car+ 回来时确实点了「连接」，只是链路还在重试。原来的判定是：

```
onResume 那一刻 connectedCount == 0  →  排一个 500ms 的弹窗
```

500ms 之后才弹，但**弹之前不复查**。实测从回到前台到 CMD 连上要 1.5 秒左右
（`Connecting ... round 1` 到 `CMD connected (attempt 3)`），于是弹窗正好卡在
「端口已经起来、连接还没完成」的那一秒钟里 —— 看起来就是「明明连上了还瞎弹」。

改法两条：

- 延迟 500ms → **3000ms**，留够一个完整重试周期
- `askCarPlusStep()` 首部**复查** `castingLive()`（通道数 > 0 就直接返回）

顺带把这一档的手动连接分支删掉：那一档根本不碰 Car+，弹「去 Car+ 点连接」只是添乱。

### 88.2 手动连接不该拉起 `com.oplus.ocar`

0.2.4 为了「手动也能连自己」，在手动模式里也回调 `onNeedCarPlus` 去拉 Car+。用户指出
这是错的：**手动连接是给其他系统（另一台手机 / 平板）用的**，那些机器上根本没有 Car+；
就算要在本机自己身上连，也该由用户自己打开车联，而不是被我们顶一个 Car+ 到前台。

于是这一档回到「只找不动手」：

```
onNeedCarPlus          手动模式直接 return（并写一条日志说明这是有意的）
connectAll 扫描循环     不再回调 onNeedCarPlus（一轮两秒，回调过去只会刷日志）
openCarPlusIfIdle      本来就有 peerMode 判断，不变
```

「连本机自己」这条路仍然在：每一遍照样先探 `127.0.0.1:7240`，端口一开就命中 ——
区别只在「端口由谁打开」：自动模式我们拉 Car+，手动模式用户自己打开车联。

### 88.3 文案统一到「车联设备 / 打开车联选无线连接」

「对端」「对方设备」这些词在界面上没人看得懂，一律换成动作：

| 位置 | 旧 | 新 |
|---|---|---|
| 无 Car+ 的提窗 | 「如果要连接其他品牌的手机或平板…」 | 「如果要连接其他品牌的手机，或者让本机充当车机端，可以切到「手动连接」」 |
| 切到手动连接 | 分两条讲「本机自己 / 另一台设备」 | 「本机自己跟另一台设备，都是打开车联，选「百度CarLife+ 无线连接」」 |
| 首页运行中 | 「正在找设备 / 本机和局域网里都还没有开着的车联端口」 | 「正在找车联设备 / 打开车联，选「百度CarLife+ 无线连接」」 |
| 链路扫描 | 「正在局域网里找对方设备…」 | 「正在找车联设备…」 |
| 连接状态 | 「正在找对方设备」 | 「正在找车联设备」 |

### 88.4 验收

| 项 | 结果 |
|---|---|
| `build-test.sh` | 380 通过 / 0 失败（含 88.5 新增的 8 条缩放用例） |
| `aapt2 dump badging` | `versionCode='95' versionName='0.2.5'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | 新文案全在；`正在局域网里找对方设备`、`对方设备`、`正在找设备` 均已消失 |

### 88.5 「投屏画面」新增一档：按屏幕尺寸缩放（最长边 1920）

需求：手动连接另一台设备时，把 2772×1272 这种车机屏尺寸原样报过去，对端要按它编码、
再走无线传回来 —— 很多机器吃不消。所以加一档「缩放」，保持宽高比把最长边压到 1920。

```
EncodeSize.scaleToLongEdge(2772, 1272, 1920) → 1920×880   横屏（长边是宽）
EncodeSize.scaleToLongEdge(1272, 2772, 1920) → 880×1920   竖屏（长边是高）
EncodeSize.scaleToLongEdge(1920, 1080, 1920) → 1920×1080  本来就没超，原样
```

三项的含义：

| 下拉项 | 报给 0x18007 的尺寸 |
|---|---|
| 按屏幕尺寸协商 | 屏幕原生（2772×1272） |
| 按屏幕尺寸缩放 | 同上，最长边压到 1920 |
| 跟随车联设定 | 对端自己的档位（学到的那一对） |

**默认值按「这一轮连的是谁」推断**，而不是写死：

```
自动连接（本机 Car+）        → 协商，不限制长宽
手动连接 + 扫到局域网另一台   → 缩放，最长边 1920
手动连接 + 扫到本机回环       → 协商（用户自己打开的车联，同样是本机）
```

推断放在 `CarlifePlusLink.sizeMode()` 里 —— 只有链路知道这一轮连的是谁（`peerHost`）。
用户一旦自己选过，就永远沿用他的选择（`Prefs.sizeMode()` 存 `-1/0/1`，`-1` = 没选过）。

实现上有一处顺序很关键：手动模式扫描命中、`host = peer` 之后要**立刻重算一次尺寸**
（`applyEncodeSize("peer resolved to …")`），因为「连到本机还是别的设备」会翻转默认档。
这一步必须发生在 `connect(CMD)` 之前，否则这次握手就用了错的尺寸。

档位常量放在 `EncodeSize` 而不是 `Prefs`：`build-test.sh` 只编纯逻辑类，而 `Prefs`
依赖 Android 的 `SharedPreferences` —— 放 `Prefs` 里自测当场编不过（第一次就撞上了）。

自测 +8 条（第 5 段 EncodeSize 扩容），共 380 通过 / 0 失败。

## 89. 0.2.6：删掉「还差一步」、默认一律缩放、三处「看着像坏了」的体感问题

这一轮的六条都是从真机使用里来的，没有一条是协议问题。

### 89.1 「还差一步」整条删除

0.2.4 加、0.2.5 改成「延迟 3 秒 + 弹前复查通道数」的弹窗，0.2.6 **整条删掉**。用户的原话是
「去掉还差一步的提醒，因为它完全是错的」—— 它错在判据本身：`connectedCount == 0` 既可能
是「没点连接」，也可能是「点了、正在重试」，从应用这一侧根本分不出来。而那句必须知道的话
（在 Car+ 里点一次「连接」）本来就摆在首页状态和保活通知上，再弹一个对话框只是让人以为
出错了。

删掉的东西：`askCarPlusStep()`、`carPlusLaunched` / `carPlusAsked`、`onResume` 里那条
`postDelayed`。`goCarPlus()` 保留，「点一次连接」改走 `hint()`（调试模式才显示）。

### 89.2 开头几秒音频卡顿：不在空轨上 play()

现场表现：刚连上时音频一顿一顿，把音乐暂停再播放就恢复正常。

音频线程原来的顺序是「一有 Activity 就建轨 → 立刻 `play()` → 等 MEDIA 通道来数据」。
中间那段时间声卡是空的，HAL 早就进了 standby；等第一块 PCM 写进去，声卡要从 standby
重新起振，开头就是断续的。两条改动：

```
建轨时机   没有 PCM 就不建（`rebuild` 标志留到有数据的那一轮），不再「空轨挂着」
起播时机   先写半个缓冲，写够再 play()（primeLeft），声卡一起来就有货
```

日志锚点：`AudioTrack opened: … | priming` 之后跟一条
`Pre-filled 18.4KB (~107ms) before starting, so the device does not begin empty`。

### 89.3 帧率提示：等画面真的开始再计时

原来从「进投屏页 1.6 秒」起算 3 秒窗口。换分辨率重连之后，对端要先吐一个新的 IDR
（现场 IDR 间隔 4 秒左右），这 3 秒整段落在「一帧没上屏」上：峰值 0，协商值 30 →
判定「投屏只有 30 帧」。用户看到的正是「明明不卡却提示帧率低」。

现在窗口的起点是**真有帧上屏**（`renderedFrames() > 0`），再多等 1.2 秒预热
（`FPS_WARMUP_MS`，那一段媒体3正在 `catching up 1.30x`），然后才取样。

### 89.4 选「缩放」之后自己跳到「跟随车联设置」

根因是一个基准取错。`notePeerSize()` / `0x10008` 判「对端有没有改我们的尺寸」时，
基准写的是 `snap(屏幕尺寸)`。缩放到 1920 那一档下，我们请的是 `1920×1358`、对端老老实实
编 `1920×1358`，它和屏幕 `3392×2399` 不等 —— 于是被当成「对端有自己的档位」记了下来，
下拉框下一秒就跳到「跟随车联设置」。**而且这一记还会触发一次自动重握**（`onPeerProfile`
里 700ms 后重连），所以顺带解释了「切换分辨率重连后很久才出画面」：明明连好了，又被打断重来。

改法：两处判据统一走 `requestedSize()`（= 本次真正报出去的那一对），不再拿屏幕当基准。

### 89.5 三项文字，以及默认值改成缩放

文字改成「说什么就是什么」，括号里是选完之后画面真的多大：

```
本机屏幕（2772×1272）
本机屏幕缩放到 1920（1920×880）
跟随车联设置（1920×1358）/（还没学到）
```

默认值不再按「连的是谁」推断（0.2.5 的写法：连本机就全分辨率、连局域网另一台才缩放），
**一律缩放**。理由是全分辨率出问题的代价（编码端吃力、无线带宽、对端压不住）远大于
画面小一点；真要全分辨率，在「投屏画面」里选一次「本机屏幕」，之后一直沿用。

### 89.6 手动连接的说明

按用户给定的话术统一，并收成**全应用唯一一份**（`DbgActivity.MANUAL_MODE_BODY`，
切换模式弹窗 / 首页状态 / 保活通知都引它）：

> 当前手机充当车机端。
>
> 在当前手机或局域网内其他手机中，打开车联，并选「百度CarLife+」通道的「无线连接」。

### 89.7 验收

| 项 | 结果 |
|---|---|
| `build-test.sh` | 381 通过 / 0 失败（第 27 段改默认值期望，+1 条缩放/还原往返） |
| `aapt2 dump badging` | `versionCode='96' versionName='0.2.6'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | 新话术在；`还差一步`、`按屏幕尺寸协商`、`按屏幕尺寸缩放（`、`打开车联，选「百度CarLife+ 无线连接」` 均已消失 |

## 90. 0.2.7：三个尺寸档改名、缩放排第一并当默认，界面里的 Car+ 一律叫「车机端」

### 90.1 名字与顺序

原来三项写成「本机屏幕（2772×1272）」/「本机屏幕缩放到 1920（1920×880）」/「跟随车联设置（…）」——
光念一遍就占满一行。改成两三个字的短名字，括号里仍然只给「选完之后画面多大」：

```
缩放分辨率（1920×880）      ← 默认，排第一
屏幕分辨率（2772×1272）
随车联设置（1920×1358）/（还没学到）
```

下拉框顺序 = 默认在前：`items = [缩放, 屏幕, 随车联]`，`cur` 跟着改（0 缩放 / 1 屏幕 / 2 随车联），
选中判定 `wantScaled = idx == 0`。中间曾有一版把「屏幕分辨率」放第一并当默认，用户当天要求改回来。

### 90.2 默认档回到缩放

`CarlifePlusLink.defaultSizeMode()` 回到 `SIZE_SCALED`。默认值这一版来回改过两次
（先屏幕、后缩放），结论记死：**默认缩放、排第一**。用户自己选过的（`Prefs.sizeMode()` = 0/1）
永远沿用他的选择，默认值只影响「没选过」。

### 90.3 界面里的 Car+ 一律改叫「车机端」

用户视角里那个 App 就是「车机端」，所以所有**给人看的字**都改了，日志里的英文一个没动：

```
等待 Car+ 监听端口…              → 等待车机端监听端口…
去 Car+ 界面点一下连接            → 去车机端界面点一下连接
在 Car+ 的互联设置里关掉…         → 在车机端设置里关掉…
本机没有 Car+（com.oplus.ocar）   → 本机没有车机端（com.oplus.ocar）
拉起 Car+ 失败                    → 拉起车机端失败
```

`AppLog` 的 tag「Car+」、`Car+ has its own resolution profile` 这类英文日志全部保留 ——
排障时它们是搜索锚点，改了等于让历史日志对不上。dex 抽查：中文串里 `Car+` 已归零，英文日志仍在。

### 90.4 验收

| 项 | 结果 |
|---|---|
| `build-test.sh` | 381 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='97' versionName='0.2.7'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | 「缩放分辨率」「屏幕分辨率」「随车联设置」在；「本机屏幕」「跟随车联设置」已归零；中文串里的 `Car+` 已归零 |

## 91. 0.2.0 定稿：版本号重置、关于页去掉构建时间、手动连接说明收尾，并补 CHANGELOG

### 91.1 显示版本回到 0.2.0

和 0.1.0 定稿（第 86 章）同一套做法 —— 只挪基准点，`VCODE` 一个数都不动：

```sh
VBASE=97          # 原来是 90
VCODE=97          # 不动（= versionCode，覆盖安装只认它，不许倒退）
VNAME="0.2.$((VCODE - VBASE))"   # → 0.2.0
```

于是 0.2.1~0.2.7 这七个内部号作废，下次改动从 **0.2.1（VCODE 98）** 重新开始。

### 91.2 关于页删掉「构建」行

`Ver.STAMP` 原来单占一行，用来在调试关着时分清「装的是哪个包」。版本号现在到第三段了、
每投一次都换，这一行就成了噪音。删掉之后关于页只剩：版本 / 设备 / 系统。

`Ver.STAMP` 本身保留 —— 启动日志第一行和导出的 `info.txt` 还带着它，真要对包去那里看。

### 91.3 手动连接说明去掉最后一句

`MANUAL_MODE_BODY` 收成两句（身份 + 动作），删掉「本机会自己找过去，不用填地址。」：

> 当前手机充当车机端。
>
> 在当前手机或局域网内其他手机中，打开车联，并选「百度CarLife+」通道的「无线连接」。

理由：手动连接本来就不需要用户填地址，界面里也没有任何一个输入框 —— 说「不用填地址」
等于先把一个不存在的选项摆出来。切换弹窗、首页状态、保活通知共用这一份，改一处全改。

### 91.4 `CHANGELOG.txt`

给使用者看的版本变更（DEVLOG 是给开发看的，太长）。两条：

- **0.1.0（VCODE 89）** 初始版本：七通道、自动连接、0x18007 分辨率协商、双解码路线、
  音频直通 + 播报混音、触摸回注、保活通知、画中画、调试与日志导出、四页 Coui 界面、
  三条「检测到才弹」的提示
- **0.2.0（VCODE 97）** 新增 手动连接 / 投屏画面三档 / 跟随车机端档位；
  优化 关于页去构建行、等待指引说到眼前、音频起播预热、帧率提示起算点、界面文案统一「车机端」；
  修复 缩放档自己跳回随车联设置、连上后仍弹「还差一步」、手动连接误拉车机端

### 91.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 46 kt → 120 classes，OK |
| `build-test.sh` | 381 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='97' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | 「本机会自己找过去」「不用填地址」归零；「构建」归零；`0.2.7` 查无此项 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,377,597 字节） |

## 92. 0.2.0 再修：帧率提示改成「先证明画面在动」，CHANGELOG 收成一行一条

### 92.1 为什么固定窗口一定会误报

用户两次反馈「偶尔还是误报」，这次把根因说清了：**手机端发的是变率流（VFR）**，
画面不动就不发帧；而刚连上车联那几秒，车联首页刷出来之后是**定住的**。
于是「这一秒只有 2 帧」这个数字同时对应两种完全不同的状态：

```
60 帧档 + 静止画面   → 一秒 2 帧     ← 链路很好，没什么可抱怨
30 帧档 + 画面在动   → 一秒 30 帧    ← 这才是要提示的
30 帧档 + 静止画面   → 一秒 2~30 帧  ← 分不出来
```

固定 3 秒窗口遇到前两种必错其一：窗口整段落在静止画面上就只能看到 2 帧，
配上协商值 30 就判成「投屏只有 30 帧」。0.2.6 把窗口起点挪到「第一帧上屏 + 1.2s」
只是把窗口挪了位置，没有改变「静止画面也在取样」这个缺陷。

### 92.2 新判据：证据制

`FpsHint` 加了一条「先证明画面真的在动」：

```kotlin
if (measuredPeak > MEASURED_ENOUGH) return SKIP_MEASURED   // 峰值 > 30 → 60 帧档
if (negotiated <= 1)              return SKIP_UNKNOWN      // 没报 → 不提
if (negotiated >= 60)             return SKIP_ENOUGH       // 本来就够 → 不提
if (activeSamples < ACTIVE_SAMPLES) return SKIP_STILL      // 画面还没动 → 继续等
return WARN
```

- `ACTIVE_MIN = 8`：一秒 8 帧以下只说明画面是静的（VFR 下 0~5 很正常），不当证据
- `ACTIVE_SAMPLES = 8`：500ms 采一次，攒够 8 次 ≈ **4 秒的动画面**才承认「这条流确实跑在这个帧率上」
- `SKIP_STILL` 是**唯一可以反悔的结论**：调用方看到它就继续采样，不置 `saidFpsWarn`

`maybeWarnFps` 因此不再是「窗口跑完就下结论」，而是一个转到有结论为止的循环：
一帧没上屏就等（新的 IDR 现场 4 秒）→ 第一帧后跳 1200ms 预热 → 没动过就继续等 →
峰值超 30 或不超 30 才收工。兜底上限 `FPS_OBSERVE_MAX_MS = 120s`：用户连上后一直不碰屏幕、
画面全程静止，那就安静放弃，别每 500ms 空转下去。

顺带补了一个去重：这个循环有五个入口（进投屏页、切引擎、回前台、切页、新一轮），
两个 tick 同时跑会把「在动」的采样点数两遍 —— 4 秒的证据 2 秒就攒够，
等于又变回急着下结论。`scheduleFps()` + `fpsTickPending` 保证同一时刻只有一个 tick 在排队。

### 92.3 帧率是手机端的事

提示正文改成「帧率取决于**手机端**发出的编码帧率」「到**手机端**的『设置 → 显示设置 → 帧率设置』」。
本机只是解码播放，帧率快慢跟本机的解码能力无关 —— 写「车机端」会把用户引到错误的地方去找设置。
`FpsHint.describe()` 里的日志同理改成「手机端没报帧率 / 提示用户去手机端改」。

（界面里那个 App 仍叫「车机端」，那是上一轮定的命名；这里指的是**发画面的那台设备**，两回事。）

### 92.4 CHANGELOG 收成一行一条

原来的 0.2.0 段落是「三段 + 每条两三行解释」，读完像 DEVLOG。改成：

```
【新增】手动连接模式
【新增】缩放分辨率（默认）/ 屏幕分辨率 / 随车联设置 三档可选
【新增】跟随车机端自己的分辨率档位
【优化】开头音频卡顿
【优化】帧率不足提示更准：先等画面动起来再判，不再把静止画面当卡顿
【优化】关于页去掉构建时间
【优化】界面文案统一：那个应用一律叫「车机端」，帧率提示指向「手机端」
```

同时**删掉了原来那段「【修复】」**：那三条（缩放档自己跳随车联设置、连上后还弹「还差一步」、
手动连接误拉车机端）都是 0.2.x 开发过程中引入又修掉的，0.1.0 里根本不存在 ——
写进用户看的变更记录等于凭空给 0.1.0 安了三个 bug。0.1.0 段落也统一成一行一条。

### 92.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 46 kt → 120 classes，OK |
| `build-test.sh` | **388 通过 / 0 失败**（新增 7 条帧率证据制用例） |
| `aapt2 dump badging` | `versionCode='97' versionName='0.2.0'`（按用户要求不抬版本） |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | 「帧率取决于手机端发出的编码帧率」在、旧的「车机端发出的编码帧率」归零；「画面还没动起来，证据不足，继续等」在 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,381,693 字节） |

## 93. 0.2.0：底栏压到 48dp，并做成半透磨砂

### 93.1 高度 56 → 48

用户反馈「现在有点太高了」。原 56 是从截图反推的（170px ÷ 3 = 56.7），不是规范值，
所以这次直接按观感压到 **48**（Android 底栏的通用档）：

```
外层   投影留白 14 + 胶囊 48 + 离底 12
栏内   图标 24 + 间距 2 + 标签 11sp(≈13) = 39，上下各留 4.5
```

`NAV_RADIUS` 本来就写成 `NAV_HEIGHT / 2f`，圆角自动从 28 变成 24，不用另改。
两处跟着动：

- item 的内边距 6dp → **3dp**（48 装不下 6+24+2+13+6）
- item 的 `gravity` 从 `CENTER_HORIZONTAL` 改成 **`CENTER`**：剩下的几个 dp 让上下平分，
  靠顶对齐会把内容全堆在上面、底下耷拉一条空的

### 93.2 半透磨砂：自己抓，但抓得很小

系统没有给第三方「模糊自己身下那块背景」的能力：
`Window.setBackgroundBlurRadius` 模糊的是**窗口之外**，`RenderEffect` 模糊的是**自己的内容**。
所以只能自己抓（`Frosted.kt`）：

```
1. 把胶囊正下方那一块从 Pager 上抓下来，画进一张 1/6 的小图
2. 在小图上做两趟可分离盒式模糊（145×28 像素，亚毫秒）
3. 放大铺回胶囊 → 盖一层半透 tint → 画一圈 1dp 描边
```

三处关键取舍，正好对着 0.1.4 那版被撤掉的原因：

| 问题 | 0.1.4 | 现在 |
|---|---|---|
| 每帧重绘整页 | 滚动时糊成一片 + 掉帧 | `dirty`（滚动/换页）或 400ms 才重抓，两次之间至少隔 32ms |
| 抓整页 | 成本高 | `clipRect` 到胶囊那一条，ViewGroup 会把不相交的子视图快速跳过 |
| 方形位图盖圆角 | 四角露直角 | `clipPath` 裁成胶囊；描边在裁剪之外另画（否则被自己切掉） |

抓不到（还没布局、页面不可见）时画 `baseColor`（半透白/黑）兜底，不会露底。
颜色：亮色 base `#F2FFFFFF` + tint `35% 白`；暗色 base `#F21A1A1A` + tint `30% 黑`，
描边沿用 `NAV_EDGE`（亮 `#E7E8EA` / 暗 `#2E2E2E`），所以暗色下投影看不见也有轮廓。

**换页不会触发滚动回调**（翻页是平移），所以在 `NavBar.select()` 里补一次 `markDirty()` ——
否则滑到下一页之后，胶囊里还是上一页的磨砂。

### 93.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 47 kt → 122 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='97' versionName='0.2.0'`（用户要求：说 0.3.0 之前不抬版本） |
| dex 抽查 | `Frosted capture failed` 在（新类进包） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk` |

## 94. 0.2.0：底栏高度还原 56，离底收窄，磨砂换成 GPU 实时模糊

### 94.1 上一轮改错了地方

用户原话是「底栏有点太高了」，上一轮理解成**胶囊本身太高**，把 `NAV_HEIGHT` 从 56 压到 48。
这一轮说清了：是**离屏幕底部太远**，高度要还原。

真正的原因在 inset：

```kotlin
insets.getInsets(navigationBars() or systemGestures())   // 取两者的并集（各自取大）
```

`systemGestures` 描述的是「系统要吃掉多大一块做手势识别」，ColorOS 上二三十 dp 起步 ——
拿它来当留白等于凭空多垫一截。三条加起来就是用户看到的「悬在半空」：

```
NAV_BOTTOM 12 + max(navigationBars, systemGestures) ≈ 12 + 30 ~ 48 = 40~60dp
```

改成只用 `navigationBars`（真实导航条高度）+ `NAV_BOTTOM` 6dp，并留 4dp 下限
（有些 ROM 在手势导航下把 navigationBars 报成 0，不给下限胶囊会被手势条压住一半）。
落一次日志 `Nav bar insets: navigationBars=… systemGestures=… bottom=…`，下轮有数字可调。

`NAV_HEIGHT` 回到 **56**、item 内边距 3→4dp、圆角跟着 `NAV_HEIGHT / 2` 自动回到 28。

### 94.2 磨砂：从「抓图 + CPU 模糊」换成「显示列表 + GPU 模糊」

上一版是抓 1/6 小图再做盒式模糊，用户的评价是「太假」而且「只在首页有效、不像实时的」。
三条都对得上：抓的是 `bd.draw(softwareCanvas)` 的**重绘**结果（不是屏幕上真正的那一帧），
1/6 降采样 + 3×3 盒式模糊必然糊成一坨色块，而且只有滚动监听打点时才更新。

这一版照 COUI 的 `coui-blur`（`layerBackdrop` + `textureBlur`）重写：

```
beginRecording() → pager.draw(canvas) 录进去 → endRecording() → setRenderEffect(blur)
绘制：clipPath(胶囊) → drawRenderNode(node) → 盖 tint → 描边
```

四个要点：

| 事项 | 做法 |
|---|---|
| 内容为什么是实时的 | 录进去的是各子 View 的 **RenderNode 引用**，不是像素；子 View 内容一变，引用跟着变 |
| 模糊谁来算 | `RenderEffect.createBlurEffect(20dp, 20dp, CLAMP)`，每帧在 GPU 上现算 |
| 边缘为什么不会发黑 | 本 View 比胶囊四周各**大出 2.2 倍模糊半径**，模糊取样够得到真实内容，再裁回胶囊 |
| 什么时候要重录 | **只有几何变了**（滚动 / 换页 / 布局）：子 View 的位置是录制那一刻定下来的 |

「只在首页有效」也顺带解决：背板不再是「抓首页那一条」，而是三页共用的翻页容器的显示列表。

tint 顺手从 95% 降到约 57%（`0x91`）：上一版几乎不透光，糊得再准也看不出来。
拿不到模糊（软件画布、`RenderEffect` 抛异常）就退回半透底色，日志 `Frosted …failed`。

### 94.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 47 kt → **121 classes**，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='97' versionName='0.2.0'`（版本号按用户要求不动） |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | `nav-frost` / `createBlurEffect` / `drawRenderNode` / `Nav bar insets` 都在（新路径进包） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk` |

## 95. 0.2.0：磨砂在三页都生效（只录当前这一页），玻璃自己也要看得出是玻璃

### 95.1 「只在首页生效」的两种可能，一起治

用户反馈：底栏高度和磨砂的质感都对了，但磨砂**只在首页生效，设置页和关于页没有**。
现场没法复现（没有设备连机），所以按两种成因同时下手，任一命中都能修好：

```
A. 录错了内容   录的是整个翻页容器，靠它自己的 scrollX 把当前页挪进视野 ——
                「哪一页在视野里」这件事藏在 dispatchDraw 的裁剪里，
                录出来的显示列表在三页之间可能根本没有区别（永远等于第一页）
B. 没东西可糊   设置页、关于页大半屏是白卡，白卡糊出来还是白，再盖一层半透白
                → 和一块实色板一模一样，看着就是「不生效」
```

### 95.2 A：自己算出「现在可见的是哪一页」，只画它

`Frosted.visibleIndex()` 直接看翻页容器里哪个子视图和视野相交最多（拖动途中是
各占一半，取面积大的那个），然后 `record()` 只画这一页，并按它在屏幕上的真实位置摆好：

```kotlin
c.clipRect(0, 0, width, height)                                  // 录制范围收到背板这一块
c.translate(dx + child.left - bd.scrollX, dy + child.top - bd.scrollY)
child.draw(c)                                                    // 只画当前页
```

- 换页 = 换了要画的子视图 → `onDraw` 里的 `page != recPage` 一定成立 → 必定重录，
  不再依赖任何「代理信号」（select / 滚动回调）是否送达
- 顺手把录制范围 clip 到背板：背板只有胶囊那么大，整页录进显示列表不但白录，
  模糊（作用于整个节点位图）也会跟着变贵

同时补了两个健壮性问题：

| 问题 | 之前 | 现在 |
|---|---|---|
| 录制偶发异常 | 连续 3 次就 `broken` **永久**退回实色，整场不再出现 | 退避重试（250ms → 2s），成功一次计数清零 |
| 换页日志 | 无 | `Frosted: recording page N of 3 (scrollX=…)`，只在换页时打一行 |

这行日志是下一轮的抓手：如果切到设置页后它还是 `page 0`，说明问题不在录制，
而在「重录没被触发」，那就去查信号源。

### 95.3 B：玻璃自身要能看出来

模糊只是「背景的复制」，背景是白卡时它天然看不出来。所以补三样：

```
tint     0x91 → 0x7A（亮）/ 0x8A（暗）：从 57% 降到 48%，背后的形状透得出来
饱和     RenderEffect 链上加一档 1.6 —— 糊完是一片灰白时不提饱和等于没糊
渐变     半透色改成「上亮下暗」的竖渐变（上下差 10%）
         真实玻璃总是上方吃光；背后什么都没有时，这是唯一还能看出「一块玻璃」的东西
```

饱和用 `RenderEffect.createChainEffect(sat, blur)`：outer 作用在 inner 的结果上，
所以是「先模糊、再提饱和」。渐变着色器按「高度 + 颜色」缓存，不是每帧新建。

另外把关于页的底部留白从 120 收到 88 —— 120 是底栏还叫 80dp 时的数，现在胶囊
上方会空出一条明显的色带，磨砂下面什么都照不到。

### 95.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 47 kt → 122 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='97' versionName='0.2.0'`（用户要求：说 0.3.0 之前不抬版本） |
| dex 抽查 | `Frosted: recording page` / `createChainEffect` / `createColorFilterEffect` / `setSaturation` 都在 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,381,693 字节） |

## 96. 0.2.0：磨砂「对不上」= 直接 draw 一个 View 时不施加它自己的滚动

### 96.1 现场

用户：磨砂现在**跟着翻页变了**（上一轮修好了「只有首页」），但**磨砂里的内容跟底下的内容对不上**，
上一版（整页容器那版）是对得上的。同时明确：显示版本仍 0.2.0，**versionCode 可以变**。

### 96.2 根因：`draw(Canvas)` 不管视图自己的滚动

AOSP 里子视图的滚动量是在**父容器**那一步施加的：

```java
// View.draw(Canvas, ViewGroup parent, long time) —— 软件路径
if (offsetForScroll) canvas.translate(mLeft - sx, mTop - sy);   // sx/sy = 子视图自身的 mScrollX/mScrollY
// 硬件路径则把 -scrollX/-scrollY 录进它自己的显示列表（updateDisplayListIfDirty 开头）
```

而单参数的 `view.draw(Canvas)` 只做「背景 → onDraw → dispatchDraw → 前景」，**不含这一步**。
于是两件事同时成立：

```
上一版 bd.draw(c)     只画 Pager → Pager 的 scrollX 丢了 → 三页都映成首页（但内层 ScrollView
                     的滚动因为它自己有显示列表，是准的 → 所以那一版「能对上」）
这一版 child.draw(c)  只画页面 → 页面的 scrollX/scrollY 丢了 → 页面竖着滑过之后，
                     磨砂里映的还是没滑的那一版 → 「对不上」
```

三个页面都是 `ScrollView`（`HomeScreen : ScrollView`），所以这个漏洞必然踩到，不是偶发。

### 96.3 改法：坐标自己算全，一页不落

```kotlin
// 整页坐标系先对齐到屏幕（减 Pager 自己的滚动）
c.translate((pagerWinX - myWinX - bd.scrollX), (pagerWinY - myWinY - bd.scrollY))
for (每一页 p in 与视野相交的页) {          // 拖动过半时是两页
    c.save()
    c.translate(p.left - p.scrollX, p.top - p.scrollY)   // 页面自己的滚动也要减
    p.draw(c)
    c.restoreToCount(save)
}
```

- **减 `p.scrollX/Y`**：补上父容器本该做的那一步，页面滑到哪就映哪（上一版漏的就是它）
- **不再只画「占多数那一页」**：拖动途中屏幕上本来就看得到两页，只画一页会在分界处映错内容
- 逐页 `save/restore`，页与页之间不串变换

### 96.4 判「要不要重录」改成逐帧比几何指纹

前两版分别栽在「换页没触发重录」和「滚动没触发重录」上，都是把正确性押在回调送达上。
这次改成 `buildKey()`：把「两处窗口位置 + Pager 的 scroll + 每一页的 left/top/scroll/size」
拼成一组整数，每次 `onDraw` 重新算一遍，跟上次录进去的那一组逐项比 —— 任何一个数变了就重录。

`OnScrollChangedListener` / `OnGlobalLayoutListener` 还留着，但只当**早点叫醒本 View 重画**用：
漏收一次只是晚一帧，不会长期错位。

日志同步换成 `Frosted: recording page(s) 0,1 of 3 (scrollX=604, page scroll=0:0,1:0)`，
下次再有对不上的情况，这一行能直接看出「录了哪几页、各自的竖滚量是多少」。

### 96.5 versionCode 与显示版本解耦

用户要求：说 0.3.0 之前显示版本保持 0.2.0，但 versionCode 可以往上走。
`VNAME` 只由 `VCODE - VBASE` 决定，所以**两个数一起抬**：

```sh
VBASE=98
VCODE=98      # → versionCode 98 / versionName 0.2.0
```

### 96.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 47 kt → 122 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='98' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | `recording page(s) ` / `page scroll=` 在（新逻辑进包） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,381,693 字节） |

---

## 第 97 章 磨砂不再自己算坐标 —— 快速滑动时那条白/黑条

### 97.1 现象

> 滑动速度很慢的话就正常，稍微一快上面或者下面就会出现一整条白色/黑色条。

慢滑正常、快滑出条、位置在上缘或下缘、颜色正好是胶囊自己的底色（浅色 `0xF2FFFFFF`
→ 白条，暗色 `0xF21A1A1A` → 黑条）。这三条指向同一件事：**磨砂节点里有一块没画到的地方**，
露出来的就是垫在它下面的那层实色胶囊。

### 97.2 前两版错在哪

前两版是自己在录制画布上把页面画一遍：

```kotlin
c.translate(dx, dy - bd.scrollY)       // 翻页容器的位置 + 它自己的 scroll
c.translate(ch.left - ch.scrollX, ch.top - ch.scrollY)   // 每页自己再减一遍
ch.draw(c)
```

这等于**把框架的绘制流程重写了一遍**：页面在翻页容器里的位置、页面自身的竖滚量、
页面背景在滚动时怎么补偿（`View.drawBackground` 自己会 `+scroll`），全得手工对上。
只要有一个量跟框架真正画那一帧差一点（差一帧、差一次 `computeScroll`），磨砂里的内容
就跟底下错位；**滚得越快，一帧的位移差越大**，错位就从「看不见的 1~2px」变成
「肉眼可见的一条」。而错位露出来的那块没有内容，就是胶囊底色 —— 白条 / 黑条。

前几次修补都在调这几个 `translate` 的加减（92~96 章），方向从一开始就错了：
**问题不是「算式差一项」，而是「不该由我们算」。**

### 97.3 这一版：把「怎么画」交回框架

新增 `Backdrop.kt` 里的 `BackdropBox`，三页的翻页容器套在它里面：

```kotlin
override fun dispatchDraw(canvas: Canvas) {
    contentNode.setPosition(0, 0, width, height)
    val rec = contentNode.beginRecording()
    try {
        super.dispatchDraw(rec)          // ← 框架自己画子视图：滚动/裁剪/背景补偿全对
    } finally {
        contentNode.endRecording()
    }
    canvas.drawRenderNode(contentNode)   // 再原样贴回真画布，只在屏幕上出现一次
}
```

`Frosted` 那边只剩下一件事：把这张显示列表**整块平移**进来。

```kotlin
c.translate((there[0] - me[0]).toFloat(), (there[1] - me[1]).toFloat())
c.drawRenderNode(src.contentNode)
```

平移量是「背景容器的窗口位置 − 本 View 的窗口位置」—— 一个**常量**：滚动不变、翻页不变、
换页不变。于是：

| | 前一版 | 这一版 |
|---|---|---|
| 谁算页面的位置/滚动 | 自己 | 框架 |
| 滚动时要重录吗 | 每帧重录（还怕漏回调） | 内容本身不变，只是重画 |
| 快滑会不会错位 | 会，越快越大 | 不可能：录的就是屏幕上那张显示列表 |

`buildKey()` / `sameKey()` / 逐页 `translate` / `pageScroll()` 日志全部删掉 —— 没有坐标要
比对了。日志只剩一行失败告警：`Backdrop record failed (n): …`。

约束写进注释：**这一层里不能有 SurfaceView / TextureView**（它们不进显示列表，会整块消失）。
投屏画面 `cast` 本来就挂在 pager 的兄弟节点上，正好在框外。

### 97.4 顺带堵掉另一个白/黑条来源

磨砂现在映的就是屏幕上的内容，那「边缘一条白/黑」还有另一个可能来源：Android 12+ 的
**overscroll 拉伸**（快速滑到顶/底时内容被拉开、边缘露出窗口底色）。磨砂忠实映过去，
看起来就像磨砂自己冒了条。

三页都关掉：`overScrollMode = OVER_SCROLL_NEVER`。整页本来就是自己的底色，回弹不遮挡任何
东西，关掉没有观感损失。

### 97.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='99' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | `BackdropBox` / `nav-backdrop` 在（新逻辑进包） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,381,693 字节） |

待真机确认：① 快速上下滑，看底栏上/下缘还有没有条；② 翻页拖到两页中间、边拖边竖滑；
③ 慢滑时磨砂内容与屏幕上完全一致（这一版是「同一张显示列表」，理论上一像素都不差）。

---

## 第 98 章 默认解码换成 media3 —— 拿几十毫秒换掉大部分花屏

### 98.1 起因

> 默认解码改成 Media3，降低花屏概率。

花屏的成因在这条链路上很清楚：视频是手机侧**实时编码**出来的 H.264，走 Wi-Fi 回环进来，
丢包 / 丢帧躲不掉。一帧丢了，后面几帧里凡是「参考了它」的 P 帧就解不全 —— 画面上就是
一块块花的、糊的、错位的方块，得等下一个 IDR 才自愈。

两种解码引擎对「解不全的帧」的态度完全不同：

| | 本地 MediaCodec | media3 ExoPlayer |
|---|---|---|
| 谁来喂 | 我们自己一帧一帧 `queueInputBuffer` | 自己的 `MediaCodecVideoRenderer` |
| 有没有时间轴 | 没有，解完立刻 `releaseOutputBuffer` 上屏 | 有，按 PTS 排队 |
| 遇到残缺帧 | 照解，解出来什么就上什么 | 有丢帧追赶/渲染器排队，会跳过明显不对的 |
| 延迟 | 最低 | 多一层排队，几十毫秒 |

本地解码是「最快」的基准线，但它对残帧零容错 —— 这也是花屏最容易被看见的地方。
media3 那一层排队本来是我们不太想要的成本，现在反过来变成了它的价值：**用几十毫秒换掉
大部分花屏，划算。**

### 98.2 改了什么

改动只有一处是真正有语义的，就是 `Prefs.decoder()` 的默认值：

```kotlin
fun decoder(): Int =
    if (sp.getInt("decoder", DECODER_M3) == DECODER_M3) DECODER_M3 else DECODER_LOCAL
//                                ^^^^^^^^^^^ 原来这里是 DECODER_LOCAL
```

配套的三处：

1. `Prefs.decoder()` 的注释整段重写，把「为什么默认换」写清楚（原来写的是「默认本地，
   延迟最低」——那句话现在只剩后半句成立）。
2. `DbgActivity.pickDecoder()` 里下拉框的初始选中项：`prefs?.decoder() ?: 0` →
   `?: Prefs.DECODER_M3`。这个 `?:` 只在 prefs 还没建好的极端情况下走到，但写成 `0`
   就会让下拉框在那一瞬间指错项。
3. `pickDecoder` 上方的方法注释、以及装配处的「（默认本地）」注释同步改掉。

**没有加迁移代码，是有意的**：`Prefs` 里这个键只有在用户**手动点过下拉框**时才会写入，
没点过就一直是默认值。所以「键不存在 → 现在是 media3」正好等于「没选过的人跟着新默认走」；
而「键存在 = 0」说明用户确实手动选了本地解码，会继续留在本地。两边都对。

### 98.3 兜底还是三条，一条没少

默认值换成 media3 之后，原来那几条「装不上就退回去」的路径更重要了：

| 情况 | 行为 |
|---|---|
| `M3Deps.ok()` 为假（四条依赖缺） | 本轮退回本地，日志 `media3 selected in settings but dependencies are missing: …` |
| 上一次崩溃栈里有 media3 的痕迹 | 本轮退回本地，日志 `Last crash happened inside media3 …` |
| 用户手动选「Media3解码」但依赖不全 | 直接拒绝并提示，不写设置（`setDecoder` 开头那道判断） |

也就是说 media3 装不上时，用户看到的是「能用但可能花屏的本地解码」，而不是黑屏 ——
默认值换了，但**不会因为默认值换而把人卡死**。

### 98.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='100' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,381,693 字节） |

待真机确认：① 设置页「解码方式」默认显示 **Media3解码**；② 投屏一段时间里花屏是否明显
变少；③ 启动日志里的引擎名应该是 media3（`Decoder engine -> …` / 装配处的
`decoder=Media3解码`）。

---

## 第 99 章 通话挂断后「无声 + 卡顿」—— 通话不是噪音，是一次路由重算

### 99.1 用户报的现象与日志

> 通话挂断后，音频无声、卡顿。

日志包（`carlinkmonitor-logs-20261107-125824.zip`，OnePlus PLK110 / Android 17 / 0.2.0）
里那通电话只持续了 3.2 秒，但它留下的痕迹全在：

```
12:56:30.330 I/DBG: Surface destroyed: media3 has to restart     ← 通话界面把我们盖住了
12:56:30.839 W/AUD: Audio mode changed: NORMAL -> IN_CALL
12:56:32.161 I/DBG: Surface ready, starting decoder …             ← 回来
12:56:33.996 W/AUD: Audio mode changed: IN_CALL -> NORMAL
12:56:35.863 I/AUD: … mode NORMAL … | dropped 42                  ← 第一次出现丢帧
12:56:35.863 I/AUD: Last 5 seconds: peak 2990 rms 108 silent 99% -> mostly silent
```

把 `device`（播放头，48k）按 5 秒一档排开，能直接看到那条轨在通话期间被**限速**了：

| 时刻 | 播放头 | 5 秒前进 | 折算 |
|---|---|---|---|
| 12:56:25.392 | 6,155,904 | 192,024 | 35.2k/s（≈73%） |
| 12:56:30.840 | 6,347,928 | 103,788 | **20.7k/s（≈43%）** |
| 12:56:35.863 | 6,451,716 | 259,580 | 50.7k/s（正常） |
| 12:56:40.979 | 6,711,296 | 239,616 | 47.9k/s（正常） |

`48k 的轨一秒只走 20.7k 帧` → 写线程堵在 `write()` 里 → 队列（96 块 ≈ 2 秒）堆满 →
`dropped` 从 0 涨到 42（≈0.9 秒的音频被扔掉）。**这就是「卡顿」**：挂断后接着播的是
「半截旧音频 + 一个 0.9 秒的空洞」。

「无声」是另一回事，而且日志证明**不是我们没数据**：

```
12:57:30.522 I/AUD: Tone test: 300ms 1kHz … queued on the main track | volume 101/160
                              | output speaker (available earpiece/speaker) | playing
12:57:31.249 I/AUD: Tone test result: the device consumed 46128 frames … -> it played
```

那几条健康行里 `written` 在涨、播放头在走、`rms 6300`、`system thinks music is playing yes`
——唯一还在解释「听不见」的，只剩**输出链路被通话改过、没有恢复**。

### 99.2 根因

两件事，一个来源：

1. **通话期间不该继续喂**。媒体流在通话时被系统衰减、重路由，声卡消费速度砍半；
   我们照旧每 21ms 喂一块，只会把队列堆满再一块块丢，挂断后听到的是残片 + 空洞。
2. **通话结束后没人重建输出**。这条轨被系统按「通话」重算过路由与音量策略，回到
   `NORMAL` 之后它**不一定会自己恢复** —— 播放头在走、`write()` 全成功、`routedDevice`
   还写着 speaker，就是没有声音。这正是代码注释里早就写下的那种现场
   （「写了几兆、播放头在走、就是没声」），只是以前没有触发它的时机。

### 99.3 改法：把通话当成一次「输出链路事件」

`CarlifeAudio` 里新增一对边沿处理 `onCallChanged(now)`，由 `refreshDiagnostics` 里
`isCallMode(mode)` 的变化触发（`IN_CALL` / `IN_COMMUNICATION` / `RINGTONE` / `4` 都算通话）：

| 边沿 | 动作 |
|---|---|
| 进入通话 | `inCall = true`；清空队列；`feed()` 只记账不入队（`callSkipped++`） |
| 离开通话 | `inCall = false`；清空队列；`rebuild = true` → 下一块 PCM 到来时 **release + 新建一条 AudioTrack** |

新建轨这一步是关键：`open()` 会重新 `setPreferredDevice(内建扬声器)`、重设 `setVolume(1f)`、
重新预热 46ms —— 等于让系统把路由和音量策略重新算一遍，而不是赌旧轨自己醒过来。
防抖 1.2 秒，避免「铃声 → 通话 → 正常」来回抖时反复 release/build。

配套四个小改动：

- **`headBase`**：`headFrames()` 取的是当前轨的播放头，换轨就归零 —— 日志里 `device` 会
  突然倒退。现在把已经 release 掉的轨走过的帧数累加进基数，跨重建仍然单调。
  （`checkHead` / 测音都拿它做差值，单调才不会误判。）
- **队列溢出终于会说话**：以前 `dropped++` 是静默的，用户听见「咔」一下、日志里什么都没有。
  现在第一次溢出就打 `Audio queue overflowed (cap 96 blocks) …`。
- **通话期间跳过播放头看门狗**：那段时间「字节在涨、头不走」是系统限速，不是轨坏了，
  不该触发重建。
- **`reopen(reason)`**：Surface 重新挂上来时（`surfaceGoneAt` 距今 > 1.5 秒，说明真的离开过
  前台，不是 `rebuildSurface` 那种几十毫秒的换 View）顺手把音频输出也重开一条 —— 通话
  在我们处于后台时结束时，靠这条兜住。

### 99.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='101' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | `Call started (` / `Call ended (` / `Re-opening the audio output` / `Audio queue overflowed` 均在 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk` |

下次复现时日志里应该看到这一对：

```
W/AUD: Call started (IN_CALL): stop feeding PCM and drop the N queued blocks …
W/AUD: Call ended (NORMAL): rebuilding the AudioTrack … (skipped N blocks while the call was up)
```

然后 `AudioTrack opened: 48000Hz 2ch 16bit …` 紧跟其后，`device` 一栏继续单调上涨、
`dropped` 不再增长。若「无声」还在，那就不是轨的问题 —— 该看 `volume` / `output` 那两栏了。

---

## 第 100 章 通话之后没声音 —— 上一版修错了地方

### 100.1 这一版日志说的三件事

用户带回 13:30:51–13:31:09 的日志（一加 PLK110 / Android 17 / 0.2.0 / versionCode 101），
里面那通电话 3 秒，之后「还是不行」，但**暂停音乐再播放就恢复**。先把日志能证明的三件事列清：

```
13:30:56.691 W/AUD: Call started (IN_CALL): … drop the 62 queued blocks
13:30:59.775 W/AUD: Call ended (NORMAL): rebuilding the AudioTrack … (skipped 206 blocks)
13:30:59.892 I/AUD: Output pinned to the built-in speaker (id 3): applied
13:30:59.894 I/AUD: AudioTrack opened: 48000Hz 2ch 16bit … | volume 81/160 | output speaker
13:31:05.171 I/AUD: Audio health: peak 31155 rms 5831 silent 15% | written 15.9MB |
                   device 4171776 frames | playing | underruns 0 | volume 81/160 |
                   output speaker (available earpiece/speaker) | mode NORMAL
13:31:05.172 I/AUD: Last 5 seconds: peak 28786 rms 4135 silent 22% -> normal
```

| 我们怀疑的 | 日志里的实情 |
|---|---|
| 数据是静音 / 对端不发了 | 发送速率 47.6 块/秒（**正好实时**），`rms 4135`、`peak 28786`，是正常音乐 |
| 声卡不走 / 轨卡死 | `device` 5 秒走 238592 帧 = 47k/s，`underruns 0` |
| 音量被调到 0 / 被 mute | `volume 81/160`，而且**通话前也是 81**，`isStreamMute` 为假 |
| 路由跑到听筒/蓝牙 | `output speaker` + `Actual output device: speaker id 3` |

四样全健康，声音却出不来 —— 说明**我们的那一层是通的，问题在它下游**：系统把
`USAGE_MEDIA` 这条通路留在「通话」那套策略里了。而用户手动「暂停再播放」之所以能救回来，
是因为那一下让**对端**（同一个手机上的播放器）重新成为了「当前媒体」，系统才把策略重算一遍。

### 100.2 上一版错在哪

0.2.0 第一次实现（第 99 章）做的是：通话期间不喂 PCM，**挂断后立刻** release + 新建一条轨。
真机上 `IN_CALL -> NORMAL` 是 `13:30:59.775`，新轨建好是 `13:30:59.894` —— **119ms 之后**。

问题有两层：

1. **建早了**。`AudioManager.mode` 变回 NORMAL 只代表通话应用把模式还回来了；Telecom 撤链路、
   音频策略把「通话版」路由与音量拆掉，还要再走几百毫秒。落在拆链路窗口里新建的播放器，
   拿到的是「通话中的媒体策略」—— 于是它一出生就是「播放头在走、写入成功、就是没声音」。
2. **通话期间那条旧轨一直留着**。它被限速、被重路由，等于让「通话那份策略」在整个通话期间
   都挂着我们；挂断后再从它身上换轨，换出来的还是同一个策略上下文。

（顺带说明为什么更早的版本（0.1.x / v100，完全没有重建）也是同一个症状：那条轨从通话里活下来，
被 mute 之后没有任何东西去把它叫醒。）

### 100.3 这一版做了什么

| 时机 | 动作 |
|---|---|
| 进入通话 | 停喂 PCM、清队列，**立刻把 AudioTrack 交还给系统**（release）。通话期间我们名下干干净净，不留一条被通话改过的流 |
| 挂断后 | 先静默 `CALL_SETTLE_MS = 1200ms`（这期间 PCM 只记账不入队），等拆链路走完 |
| 静默期满 | 见到下一块 PCM 时才新建轨 → 这次是在**通话结束之后**创建的播放器，拿到的是普通媒体策略 |
| 新轨开播后 12 秒 | 每 3 秒把 `setVolume(1f)` 重写一遍；路由若不在内建扬声器就重新钉回去（每次打一行日志） |

为什么要「静默期满才建」而不是「挂断就建、建完再等」：轨是在 `open()` 那一刻被系统归类的，
晚一秒建就等于晚一秒归类。而这段静默本来也听不见，1.2 秒没有代价。

### 100.4 新增两个能定性的日志

**一、对端是不是在重复送同一块数据**（`noteSameBlock`）：

```
W/AUD: The peer has sent the same PCM block 60 times in a row (1276ms of identical samples,
       rms 5231): its audio source is stuck, not our output - stopping and restarting playback
       on the peer side is what clears this
```

这条能一刀切开「我们放不出来」和「对端在重复送旧内容」。后者波形统计完全正常
（rms、峰值都像音乐），光看 `Audio health` 那一行永远发现不了，但听感就是卡住的一小段 ——
而「暂停再播放就恢复」正是这种故障的典型解法。全零块不算（那属于 PcmProbe 的「对端没在放」）。

**二、输出路由是否在通话后跑偏**：

```
W/AUD: The output drifted off the built-in speaker after the call (now earpiece):
       pinning it back to the speaker
```

### 100.5 手动兜底：长按「测音」

调试栏的「测音」现在**长按 = 重开音频输出**（release + 新建）。以前的兜底是去手机那边
把音乐暂停再播放，现在不用切出去，长按一下就行。日志里是
`Re-opening the audio output: manual button (long-press 测音)`。

### 100.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='102' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | `Call teardown looks done` / `Post-call output is up` / `the same PCM block` / `drifted off the built-in speaker` 均在 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

下次复现按这个顺序看日志：

```
W/AUD: Call started (…): … hand the AudioTrack back to the system
W/AUD: Call ended (…): staying silent for 1200ms so the phone framework can finish …
I/AUD: Call teardown looks done: opening a fresh AudioTrack now …
I/AUD: AudioTrack opened: … (这一行的时间戳必须比“Call ended”晚 ≥1.2 秒)
W/AUD: Post-call output is up: for the next 12000ms the volume and the speaker pin are …
```

- 有 **Post-call output is up** 但仍然听不见 → 不是轨、不是路由、不是音量，只剩系统那一层，
  下一步就是查「对端有没有在重复送同一块数据」（`the same PCM block`）这一条；
- 两条 `the same PCM block` 都没出现、声音也回来了 → 就是「建早了」；
- 出现 `the same PCM block` → 别在我们这边找了，问题在手机侧播放器/编码线程。

---

## 第 101 章 挂断后哑了「好几秒」—— 边沿发现晚了 3 秒，不是静默期太长

### 101.1 用户报的

> 第二次通话后还是会卡顿，第一次通话挂断停几秒之后声音正常了，看能否缩短没声音的时间。

「停几秒」这三个字把上一版的账算清楚了：静默期只设了 1.2 秒，凭什么是「几秒」？

### 101.2 真凶：通话边沿挂在 3 秒一次的体检上

上一版（v102）判定「通话开始了 / 结束了」是在 `refreshDiagnostics()` 里做的，而它被
`diagTick()` 门控成 **每 3 秒跑一次**：

```kotlin
if (now - lastDiagAt >= 3000) {      // ← 通话边沿就藏在这个 if 里面
    refreshDiagnostics()             //   里面才管 mode 变化 → onCallChanged()
}
```

于是挂断那一刻，我们要等下一次体检才看得见它：**平均晚 1.5 秒、最坏晚 3 秒**，
再加 1.2 秒静默期、120ms 预热 —— 最坏 4.3 秒。用户耳朵里的「几秒」就是这么来的，
跟静默期设多长关系不大。

### 101.3 改法一：边沿每 120ms 看一次

新增 `modeTick(now)`，每 120ms 读一次 `AudioManager.mode`（一次很便宜的本地调用），
它独立负责三件事：`modeText`、`Audio mode changed` 那行日志、`onCallChanged()`。
`refreshDiagnostics()` 里的那段整块删掉，注释写明为什么不能放回去。

顺带把静默期从 1200ms 压到 **400ms**：拆链路的主要部分在几百毫秒内就走完了，
真建早了还有下一道看门狗兜（见 101.4）。

到点之后也不再「无条件建」：先过一道 `mediaReady()`（`mode == NORMAL` 且媒体流没被静音），
不满足就再等 150ms 重试。另设硬上限 `CALL_SETTLE_MAX = 2500ms` —— 过了这个点就带病建轨，
**绝不因为某个标志不复位而把声音永久哑掉**。

拿掉这两段之后，挂断到出声 ≈ 400 + 20 + 120 ≈ **0.55 秒**。

### 101.4 改法二：第二次通话「卡顿」的机器指纹 —— 只按 43% 消费

第一次通话修好了（哑几秒后恢复），第二次是**卡顿**。这两件事其实是同一个故障的两种面孔：
新轨如果还挂在「通话那份策略」上，

| 表现 | 机制 |
|---|---|
| 没声音 | 媒体流被策略静音（播放头照样走、写入照样成功、路由写着 speaker） |
| 卡顿 | 声卡只按 **43%** 的速度消费 → 队列 2 秒堆满 → 一块块丢 → 断断续续 |

43% 这个数字不是猜的：上一版日志里通话期间那条 48k 的轨，5 秒只走了 103788 帧，
折算 20.7k/s，正好是实时的 43%。

新增 `outputHealthTick(now)`，2 秒一档，只看两个量：

```
winSec   这一档的墙钟时长
headSec  这一档声卡走了多少秒（playbackHeadPosition / rate）
inSec    这一档从网络收到多少秒的音频（只用来确认「源端确实在实时送」）

源端在送（inSec ≥ 60% 墙钟），而 headSec < 0.7 × winSec  →  输出被按住了
```

分母必须是**墙钟**，不能拿 `dIn` 当分母：对端在 Wi-Fi 抖动之后会补发一串
（一波 1.5 倍实时的突发），拿它当分母会把健康的轨算成 0.67，平白重建一次、多一次咔哒。

同时把「队列溢出」也当成同一个故障的另一个面孔：一档里丢掉 ≥8 块（≈170ms）也算
「消化不了」。触发后：

| 时机 | 动作 |
|---|---|
| 通话后 15 秒内（观察期） | **再静默更久**（400 → 1300 → 2200ms）重建，最多 3 次 —— 说明上一把还是建早了 |
| 其他时候 | 立刻重建（冷却 10 秒，且这条路本来就有 `checkHead` 兜「头完全不走」） |

### 101.5 日志多了三行，每行都能定位一个结论

```
I/AUD: Audio mode changed: IN_CALL -> NORMAL (…)          ← 现在最迟 120ms 内出现
I/AUD: Call teardown looks done: opening a fresh AudioTrack now
       (waited 421ms since the call ended, dropped 20 blocks meanwhile, attempt 1)
W/AUD: Post-call output is up: the sound was away for 545ms after the call ended; …
W/AUD: Post-call output still cannot keep up (it only consumed 47% of real time,
       dropped 12 queued blocks): going quiet for 1300ms and building the AudioTrack
       again (attempt 2 of 4)
```

第二行的 `waited …ms` 就是**挂断到开轨**的实际静默时长；第三行的 `was away …ms`
是挂断到真正出声的完整时长。这两个数直接回答「还能不能再短」。

### 101.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 388 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='103' versionName='0.2.0'` |
| 签名 | `bc748e46…`（沿用原密钥，可覆盖安装） |
| dex 抽查 | `Post-call output still cannot keep up` / `it only consumed ` / `Call teardown looks done` 均在 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上要看的：① 挂断后 `Post-call output is up … was away NNNms` 的 NNN 是不是 500~700 级别；
② 连续两通电话，第二通之后有没有 `Post-call output still cannot keep up` —— 有就说明
「建早了」这条路还能再往后推；③ 没有这行、声音也正常，那就彻底好了。

---

## 第 102 章 连接模式第一档改叫「OPPO、一加、真我」

### 102.1 起因

> 将连接模式的自动连接改为 OPPO、一加、真我，以便后续增加其他品牌的兼容。

第 87 章那一轮把「连接对端」改叫「手动连接」，是因为「对端」是协议视角的词。现在轮到另一头：
「自动连接」这个名字其实也不准 —— 它**不是什么手机都能自动连**，能不能用只取决于本机有没有
`com.oplus.ocar`（ColorOS 的 Car+ 车联）。用户在一台别的品牌手机上看到「自动连接」，第一反应
必然是「那怎么连不上」，而真正的原因（我这台没有这个组件）藏在一个他从没听过的包名里。

改成按品牌写，一句话就把适用范围说清了：**OPPO、一加、真我**都带这个组件
（realme UI 的底子就是 ColorOS）；别的品牌请走「手动连接」。

### 102.2 除了改字符串，还留了扩展位

只改一个显示名不算「便于后续增加其他品牌」，所以顺手把三处耦合拆开了：

| 位置 | 以前 | 现在 |
|---|---|---|
| 常量 | `MODE_AUTO = 0` | `MODE_OPLUS = 0`（名字说的是「哪一家的通路」，不是「自动与否」） |
| 下拉框 | 手写 `arrayOf("自动连接", "手动连接")` + `if (idx == 1) PEER else AUTO` | `Prefs.connModes()` 给出档位数组，名字由 `connModeName()` 逐个取，下标换成值用 `modes[idx]` |
| 日志 | `Connection mode -> 自动连接` | `Connection mode -> oplus`（`connModeTag()`） |

第二行是关键：以前「下拉框第几项 = 哪个常量」只写在 `pickConnMode` 那个 if 里，加一档就得记得
去改，忘了就是「选了小米、跑的是 OPPO」这种事故。现在档位数组在 `Prefs` 里排好，界面照着它
生成，加品牌只动一处。

日志换成英文短标识（`oplus` / `manual`）也是为这个：界面文案以后一定会随品牌调整，甚至可能
再改词，但排障时 grep 的那一串不该跟着变。

### 102.3 界面上的四句话都跟着改了

| 位置 | 现在的文案 |
|---|---|
| 设置 → 连接模式 | `OPPO、一加、真我` |
| 下拉框 | `OPPO、一加、真我` / `手动连接` |
| 切换成功 | `已切到「OPPO、一加、真我」：会拉起车机端再连本机端口` |
| 没有 Car+ 的提窗 | `本机没有 com.oplus.ocar，「OPPO、一加、真我」这一档用不了。` |
| 首页状态下的说明 | `本机没找到车机端（com.oplus.ocar）——「OPPO、一加、真我」这一档走不通。` |

全部用 `Prefs.connModeName()` 拼，没有一处再硬编码品牌名 —— 下次名字再动，改一个函数就够。

### 102.4 以后加品牌要动哪四处

1. `Prefs` 里加常量（**往后排**，别改已有数字，用户存的选择会指错档）；
2. `connMode()` 的白名单放行新值（现在是 `when`，不是 `if`，未知值一律回默认档）；
3. `connModeName()` 补一个分支、`connModeTag()` 补一个日志标识；
4. `connModes()` 把新值排进数组。

链路那边不用动：`CarlifePlusLink.setPeerMode()` 只关心「是不是手动」。真正要新增的只有
「拉起哪一家的车联组件」——那一步在 `CarPlusLauncher`，将来按档位传包名即可。

### 102.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 394 通过 / 0 失败 |
| `aapt2 dump badging` | `versionCode='105' versionName='0.2.0'` |
| dex 抽查 | `OPPO、一加、真我` 在；`自动连接` **不在**（界面文案已清干净） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk` |

---

## 第 103 章 60 帧撑不住就说出来 —— 「建议改回 30 帧」

### 103.1 起因

> 同时优化帧率测试，部分低端型号可能调了 60 帧也还是比较卡，实际不超过 30 帧，
> 那就建议切回 30 帧，减轻负担。

这是一条**方向相反**的建议：以前的帧率提示只会劝人「往上调」（20 → 30 → 60），
而低端机上正确的动作是「调低」。

### 103.2 旧判据正好把这种情形豁免掉了

第 98 章那版的判据里有一条：

```kotlin
if (negotiated >= 60) {
    return SKIP_ENOUGH          // 协商 60 就不提示
}
```

写它的时候想的是「已经调到顶了，没什么可建议的」。但真实情况是：**协商 60 只代表手机端
配了 60，不代表这台设备跑得动**。低端机上标称 60、实际只有 20 几帧，比老老实实跑 30 更卡、
更费电，而这条 `SKIP_ENOUGH` 让判据对这种机器一句话都不说。

同一个「峰值 ≤ 30」，两种完全相反的病因：

| 协商值 | 实测峰值 | 病因 | 该说的话 |
|---|---|---|---|
| 20 / 30 | ≤ 30 | 档位本来就低 | **往上调**（`WARN`） |
| 60 / 120 | ≤ 30 | 这台设备撑不住这个档 | **调回 30**（`ADVISE_30`） |

所以协商值没有消失，它的作用从「豁免」变成了「决定建议的方向」。

### 103.3 新判据

```kotlin
if (measuredPeak > MEASURED_ENOUGH) return SKIP_MEASURED   // 真的跑过 30 帧以上
if (negotiated <= 1)                return SKIP_UNKNOWN    // 对端没报
if (activeSamples < ACTIVE_SAMPLES) return SKIP_STILL      // 画面没动过，证据不足
if (measuredPeak <= 0)              return SKIP_UNKNOWN    // 动过却一帧没测到：数据自相矛盾
return if (negotiated >= 60) ADVISE_30 else WARN
```

三条边界值得写下来：

- **峰值 > 30 一律不提示**，与协商值无关。偶尔能冲到 35 就说明这台机器扛得住 60 档的峰值，
  劝他降档只是折腾。
- **`ADVISE_30` 也必须先攒够「画面在动」的证据**。第 98 章那条误报的教训在这里同样成立：
  刚连上车联首页是定住的，那几秒峰值 0，不能因为「协商 60、实测 0」就去劝人降档。
- **`measuredPeak <= 0` 且证据够**是自相矛盾的输入（真动过，峰值不可能为 0）。不当结论，
  宁可少说一句，也不凭一个说不通的数字去改用户设置。

新加的那个结论 `SKIP_ENOUGH` 已经没人返回，删掉了 —— 留着只会让人以为「协商 60 就跳过」。

### 103.4 提示长什么样

标题与以前那种「投屏只有 N 帧」不同，直接给动作：

```
建议改成 30 帧

手机端已经把帧率设成 60 帧，但这台手机实测峰值只有 27 帧 —— 这一档它跑不满，
掉了帧反而更卡，也更费电。

到手机端的「设置 → 显示设置 → 帧率设置」里改成 30 帧：
稳在 30 帧比「标称 60、实际 27」顺得多。
```

- 正文里两个数字都是实测值（`f` 是协商值、`fpsPeak` 是实测峰值），不写「档位」那种抽象词；
- 路径还是写全（设置 → 显示设置 → 帧率设置），这一句在两种提示里共用；
- 按钮还是「不再提醒 / 知道了」，同一个开关（设置页「帧率不足提示」）管两种提示 ——
  用户关掉的是「这件事别再烦我」，不是「别告诉我可以降档」。

日志锚点：

```
I/DBG: Frame-rate hint: negotiated 60 fps but the measured peak is only 27 fps over 12 active
       samples - this device cannot hold that tier, suggesting 30 fps instead
```

### 103.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 394 通过 / 0 失败（新增 8 条判据用例，改写 4 条） |
| 新增用例 | 协商 60 峰值 28 → 劝降 / 峰值 30 边界 → 劝降 / 峰值 31 → 不提示 / 协商 59 峰值 28 → 仍是往上调 / 证据不足 → 先等 |
| `aapt2 dump badging` | `versionCode='105' versionName='0.2.0'` |
| dex 抽查 | `建议改成 30 帧` / `cannot hold that tier` 在 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk` |

真机上要看的：低端机把帧率调到 60 → 滑动几秒（让判据攒到「在动」的证据）→ 应该出现
「建议改成 30 帧」；调回 30 之后再连，则不该再出现这条（协商值变了，走的是 `WARN` 分支，
而 30 帧档实测本来就 30，除非它连 25 都跑不到）。

---

## 第 104 章 帧率检测放宽到 20 秒 —— 4 秒的窗口撑不住 60 帧档的起步

### 104.1 反馈

「检测帧数时间放宽到 10 秒甚至 20 秒，现在太容易误报了。」

第 103 章刚把判据从「固定窗口」改成「先攒够 8 个在动的采样点」，以为够了 ——
其实还是急。两个原因叠在一起：

```
采样间隔 500ms，而 fps 每秒才刷新一次  → 同一个数值被记两次，
                                        「8 个采样点」实际只覆盖 2 秒左右
60 帧档不是匀速的                      → 起步那一两拍（解码器追时间轴、
                                        对端刚补完丢包）peak 只有 20 几，
                                        2 秒的窗口正好整段落在低的那一边
```

于是「60 帧档明明跑得动」被读成「撑不住 60」，用户按提示把手机改成 30 帧 ——
**照着改完更卡了**。这比不提示恶劣得多。

### 104.2 改法：时间闸门 + 更长的动画面

`FpsHint` 加了一个**最短观测时间**，`decision()` 多一个参数 `observedMs`：

```kotlin
const val OBSERVE_MIN_MS = 20000L   // 预热结束后至少看 20 秒
const val ACTIVE_SAMPLES = 10       // 其中至少 10 秒是「真的在动」

if (measuredPeak > MEASURED_ENOUGH) return SKIP_MEASURED  // 早认出来，不用等
if (negotiated <= 1)                return SKIP_UNKNOWN
if (observedMs < OBSERVE_MIN_MS)    return SKIP_EARLY     // ★ 新的中间状态
if (activeSamples < ACTIVE_SAMPLES) return SKIP_STILL
if (measuredPeak <= 0)              return SKIP_UNKNOWN
return if (negotiated >= 60) ADVISE_30 else WARN
```

两条要点：

1. **时间闸门放在「在动」之前**。画面动得再勤也不提前下结论 —— 判据要的是
   「足够长的窗口里峰值始终没超过 30」，不是一个短窗口里恰好没超过。
2. **`SKIP_EARLY` 和 `SKIP_STILL` 一样可以反悔**。调用方共用 `FpsHint.isPending()`，
   看到它就继续采样、**不置** `saidFpsWarn`。分开两个码只为日志能分清
   「时间没到」还是「画面没动」。

`FPS_SAMPLE_MS` 从 500 改成 **1000**，对齐 `fps` 的刷新周期 —— 原来的 500ms 是让
「采样点数 ≠ 秒数」的那个 bug。改完之后 `ACTIVE_SAMPLES` 这个数字就是秒数，
读代码时不用再心算。

代价写清楚：真卡的场景提示要晚 20 秒才弹。可以接受 —— 这个提示不是急救，
说错一次（用户改了设置反而更卡）远贵于晚说一会儿。

### 104.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **402 通过 / 0 失败**（新增 8 条时间闸门用例） |
| 新增用例 | 观测 5 秒不判 / 差 1ms 不判 / 满 20 秒才判 WARN 与 ADVISE_30 / 峰值 45 不等时间 / 没报帧率不等时间 / 时间够但没动够仍 SKIP_STILL / `isPending` 六种输入 |
| `aapt2 dump badging` | `versionCode='106' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上要看的：连上后**前 20 秒内不该出现任何帧率提示**；60 帧档正常滑动 20 秒以上
也不该出现（只要峰值碰过 31）；真跑不到 30 帧的机器，20 秒后该出现「建议改成 30 帧」。

日志锚点从 `over 12 active samples` 换成带观测时长的形式：

```
I/DBG: Frame-rate hint: negotiated 60 fps but the measured peak is only 27 fps over 10 active
       samples - this device cannot hold that tier, suggesting 30 fps instead
I/DBG: Frame-rate hint skipped: 观测时间还不够，证据不足，继续等 even after 120s
       (peak 25 fps, 3 active samples, observed 120s)
```

---

## 第 105 章 降发热：把「什么都没干也在跑」的那几处关掉

### 105.1 五处，三种性质

用户问的是「还有哪些地方可以降低发热」。全项目扫下来，真正能省的不是解码本身
（硬解 1080p 就该那么热），而是**什么都没干时仍在按时醒来的那几处**：

| 位置 | 原来 | 现在 |
|---|---|---|
| `stats` 里的 HUD 文本 | 每 500ms 拼一整段 StringBuilder，**只在最后一行**判断「HUD 可不可见」 | 不可见时整段不拼 |
| `stats` 心跳 | 一律 500ms，进后台也不停 | 前台 500ms / 后台 **2000ms** |
| `FLAG_KEEP_SCREEN_ON` | `boot()` 里无条件加，**首页、设置页也永不熄屏** | 跟着 `showPage()` 走，只有投屏页加 |
| 渲染器主循环 | `getDurationToProgressUs` 写死 **5ms**（200Hz） | 30 帧档 10ms，60 帧档 5ms |
| `M3VideoSource.push()` | 每来一帧就 `PLAYBACK.post { pump() }` | 已有在飞的就合并 |

### 105.2 那条注释和实现说的不是一回事

`stats` 里原本就写着：

```kotlin
// 调试模式关掉时 HUD 根本不可见 —— 别每 500ms 拼一大段字符串再 setText
if (hud != null && hud!!.visibility == View.VISIBLE) {
    hud!!.text = sb.toString()
}
```

写得没错，但它只挡住了 `setText`。`sb` 在 90 行之前就开始 `append` 了 —— 三十多次拼接、
几个 `String.format`、`bytes()` 换算，全都照跑。而 HUD 默认是 GONE（调试模式默认关），
也就是说这条 2Hz 的心跳**绝大多数时间在为一个看不见的 TextView 干活**。

现在整段进 `if (hd != null && hd.visibility == View.VISIBLE)`，一次都不白拼。

### 105.3 后台 2 秒：三件事的急迫程度不一样

`stats` 每轮做三件事，前台必须快、后台可以慢：

```
HUD 文本      → 只在可见时拼，前台 2Hz 正好
画面层对账    → 只在投屏页做（healLayerSize 自己判断），且是「不一致才动手」
media3 兜底   → 判定窗口 3 秒，2 秒采样最多晚 2 秒发现
```

以前一律 `postDelayed(this, 500)`，`onStop` 也不停 —— 退到后台、锁屏之后仍然每秒把
CPU 叫醒两次。加了个 `tickMs()`：

```kotlin
private fun tickMs(): Long = if (resumed) STATS_TICK_MS else STATS_TICK_BG_MS
```

`resumed` 是现成的（onResume/onPause 置位），不新增状态。

### 105.4 屏幕常亮跟着页面走

`boot()` 里那句 `window.addFlags(FLAG_KEEP_SCREEN_ON)` 是「整个 Activity 永不熄屏」。
问题是首页、设置页、关于页都不需要 —— 车机上就是「没人看也一直亮着」，而亮屏是整机
最大的一口电（比解码还大）。

改成 `showPage()` 里按页切换，`keepScreenOn(on)` 只做 add/clear 两件事。
PiP 不受影响：浮窗里页面还是投屏页，照样常亮。

### 105.5 播放线程的 5ms

`LowLatencyVideoRenderer` 里 `PROGRESS_US = 5000`：`MediaCodecVideoRenderer` 每
`getDurationToProgressUs()` 才回访一次「有没有帧该上屏」，**没帧也照样醒**。
30 帧档一帧 33ms，5ms 的粒度等于每帧空转 6 次。

现在按帧率分档，一帧探三次：

```kotlin
PROGRESS_LOW_FPS_US  = 10_000L   // 30 帧及以下
PROGRESS_HIGH_FPS_US = 5_000L    // 60 帧以上（和原来一样）
```

帧率从哪来？原来是 `Format.setFrameRate(30f)` **写死**的 —— 60 帧档也只能按 30 的节奏
采样。这一轮顺手改成照协商值填（`0x10008` field 3 经 `M3Decoder` 传进 `M3VideoSource`），
对端没报才退回 30。

代价：最坏多等 5ms 上屏。人眼分不出来，而播放线程的唤醒次数直接减半。

### 105.6 `push()` 的合并

```kotlin
if (pumpPosted.compareAndSet(false, true)) {
    PLAYBACK.post { pumpPosted.set(false); pump() }
}
```

`pump()` 的语义本来就是「把 staging 搬空」—— 连发两次和一次没有区别，只是多一次跨线程
唤醒和多一次锁。60fps 下这是每秒 60 次的浪费。

### 105.7 选项提示符：`›` 与 `⇅` 不是一件事

顺手按 ColorOS 那套（「安全性   WPA2-Personal  ⌃⌄」）改了列表行尾的选择符。原来所有
可点行都画 `›`，但它们的动作其实分两种：

```
›            点进去是另一页        → 运行日志、外链（保持原样）
上下双箭头    点开就地弹出候选      → 连接模式、主题、解码方式、分辨率、方向、适配
```

`M3Icon` 加了 `UNFOLD`（Material Symbols 的 `unfold_more`，两个朝外的 V，只描边不填充，
笔宽固定 1.6 —— 选择符不是底栏图标，没有选中态）。`Ui.row()` 加了 `picker: Boolean`，
为 true 时画它、否则还是 `›`；颜色用 `DIM`（和行值同色，比 `OUTLINE` 浅一档，
跟参照图一致）。

### 105.8 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | 402 通过 / 0 失败（判据没动，全部沿用） |
| `aapt2 dump badging` | `versionCode='107' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk` |

真机上要看的：

- 停在首页/设置页放着不动 → 系统该按自己的超时熄屏（原来是永不熄）
- 进投屏页 → 屏不黑；回首页 → 又能熄
- `adb shell top -H -p <pid>`：`ExoPlayer:Playback` 的 CPU 占比应比上一版低，
  30 帧档尤其明显
- 日志 `M3: Decoder options: LOW_LATENCY=1 PRIORITY=0 wakeup=10ms (stream 30.0fps)`
- 设置页「连接模式 / 主题 / 解码方式」、首页「投屏画面 / 屏幕方向 / 画面适配」
  行尾应是上下双箭头；「运行日志」还是 `›`

---

## 第 106 章 切回来那一下：一秒的 IN_CALL 不是通话，回弹不能用系统的 stretch

### 106.1 三条反馈

```
1. 优化「音频正在走互联通道」这条提醒 —— 声音要走车机蓝牙的话，一定要关掉
2. 三页都加回弹：拖到顶/底还能继续拉，松手弹回（Coui 风格）
3. 最近一次从 APP 外切回 APP 内，音频卡顿异常（附日志包）
```

第 3 条日志能读出来的事实（`run-full.log`，时间戳连续无缺口）：

| 时刻 | 事件 |
|---|---|
| 03:00:49 | `Surface is gone`，切到后台 |
| 03:00:51 | 对端发 `0x10026 = MD channel state: 1 entries [3=0]` —— **音频模块被标记为关** |
| 03:00:56 起 | `No new PCM on the MEDIA channel for 11s/21s/…/102s: the peer stopped sending` |
| 03:01:47 | 回到前台，`Surface ready` + `Re-opening the audio output: came back after 58476ms` |
| 03:01:47 → 03:03:02 | **画面正常，声音一直没有**（`written` 卡在 4.5MB，`blocks` 卡在 1144） |
| 03:03:02 | 对端发 `[3=1]`，`AudioTrack opened`，声音回来 |
| 03:03:08 | `Audio mode changed: NORMAL -> IN_CALL`，0.9 秒后又变回 NORMAL |
| 03:03:16 | 又一次，0.9 秒 |

两个独立的问题叠在一起：

1. **对端把音频模块关了就不自己开**。参考实现（`CarPToCarL`）收到 status=0 会回
   `0x18028` 把模块置 1；我们一直「只解密 + 打日志」，注释里也写着「not answered:
   touch works without it」。触控确实不需要它，但**音频需要** —— 这就是「切回来
   音乐没声，去车机上点一下才响」。
2. **0.9 秒的 IN_CALL 被当成真通话**。以前一看见 `IN_CALL` 就 `enterCall()`：清队列、
   `releaseTrack()`、静默 400ms、再建一条。一次抖动换来 1.2 秒无声 + 丢掉 42 块
   （另一段丢了 36 块），用户听到的就是「卡顿」。

### 106.2 音频：先按住 1.2 秒再看

`modeTick()` 里的边沿判断改成一个三段状态机：

```kotlin
if (callNow) {
    if (inCall) return
    if (callPendingAt == 0L) {          // 第一次看见：只记时间，什么都不拆
        callPendingAt = now
        log("Audio mode says in call …: holding the output for 1200ms")
        return
    }
    if (now - callPendingAt < CALL_GHOST_MS) return
    enterCall()                          // 撑过 1.2 秒 = 真通话，照旧拆
    return
}
if (inCall) { leaveCall(); return }
if (callPendingAt != 0L) {               // 抖动：什么都不动
    log("Call flicker (900ms, now NORMAL): the output was left alone")
}
```

真通话的路径一个字没改（`enterCall` / `leaveCall` 只是把原来 `onCallChanged` 的两个
分支拆成两个函数）：进通话仍然立刻交还音轨，挂断仍然静默 400ms 后新建 —— 那两条是
第 101~103 章换来的，不能动。

抖动期间只是「系统借用了一下通话通路」，媒体流被衰减但没被重路由，松开就恢复；
代价只有那 0.9 秒的音量压低，没有拆轨、没有空档、不丢块。

第二条是回前台补一包：

```kotlin
// CarlifePlusLink
private var mdOffIds: List<Int> = emptyList()      // 0x10026 里 status=0 的模块号

fun askMdModulesOn(reason: String) {                // 只在 Surface 重新挂上时调
    if (!handshakeDone || mdOffIds.isEmpty()) return
    val off = mdOffIds
    mdOffIds = emptyList()                          // 发一次就清，不来回乒乓
    reply(MSG_MODULE_CONTROL, Pb.moduleControl(off), "module control: turn on $off ($reason)")
}
```

**不在后台补**：切出去之后对端关模块是它在省电，我们跟着安静；等 Surface 回来那一刻
再要一次。`mdOffIds` 每次 `0x10026` 都重新算，所以对端真把模块打开之后不会再发。

### 106.3 三页回弹：系统那套会把内容拉变形

`OVER_SCROLL_ALWAYS` 在 Android 12+ 是 stretch effect —— **内容自身被拉伸**，拉到顶/底
时窗口边缘露出一条底色（浅色白条、暗色黑条），底栏磨砂会把这条一起映进去。第 97 章
就是因为这个把三页设成了 `OVER_SCROLL_NEVER`。

所以回弹自己做，新建 `BouncyScrollView`（三页都改成继承它）：

```
拖到边界后继续拖 → raw 累加 → 位移 = maxPull × |raw| / (|raw| + maxPull) → 平移内容
松手            → 260ms、M3 emphasized decelerate 回到 0
```

- **只平移，不拉伸**：露出来的是页面自己的底色（`Ui.pageBg`），不是窗口底色，不会
  再出现那条白/黑条。
- **阻尼是渐近的**：越拉越硬，最多 132dp —— 「还能继续拉，但拉不了太多」。
- **只在自己滚不动的那一侧响应**；起手方向不对就整次让给 `ScrollView`（连惯性都不打断）。
- 平移只改子 View 的显示列表，`Frosted` 不会因此重绘 —— 所以每次位移都
  `rootView.invalidate()` 一次，把磨砂带进同一帧（拉动时本来每帧都在重绘）。
- 第二根手指落下 / `ACTION_CANCEL` 都退回给 `ScrollView`，不跟翻页手势抢。

### 106.4 提醒文案

原来只说「在车机端设置里关掉互联通道音频，让手机自己出声即可」。用户要的是**先讲清楚
为什么必须关**：

```
CarLife 正在把音频传到应用里再解码播放：多一次编码和传输，音质会比手机直接播放差一档。

想让声音走车机（车机蓝牙 / 车机喇叭），一定要先在车机端设置里关掉「互联通道音频」。
两路同时开着，会出现声音重复、断续，车机音量键按了也没反应。

关掉之后声音由手机自己输出，投屏画面不受影响。
```

设置页那个开关也补了副标题「声音走车机蓝牙时务必关掉互联通道音频」—— 提醒被关掉之后，
这里是唯一还能看到这句话的地方。

### 106.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → **125 classes**（新增 `BouncyScrollView`），OK |
| `build-test.sh` | **402 通过 / 0 失败**（判据逻辑未动） |
| `aapt2 dump badging` | `versionCode='108' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |
| dex 抽查 | `Call flicker` / `module control: turn on` / `走车机蓝牙时务必关掉互联通道音频` 各 1 处 |

真机上要看的：

1. 切出去 1 分钟再回来 —— 声音应该**立刻**跟上（日志里出现 `TX 0x18028 module control:
   turn on [3]`，随后 `AudioTrack opened`），不用再去车机上点一下。
2. 有通知音/语音提示擦过时，日志应是 `Call flicker (Nms …)`，**不该**有 `Call started`。
3. 三页拖到顶/底还能再拉一截，松手弹回，边缘**不该**再出现白/黑条；底栏磨砂跟着一起动。

---

## 第 107 章 回弹的手感，问题全在物理模型上

### 107.1 反馈与文案

两条要求：

1. 「关掉『互联通道传输音频』，只写声音走车机蓝牙通道即可，不用说喇叭啥的。两路同时开着那几句直接删掉。」
2. 「新版本上下滑动手感很奇怪，优化一下，可以参考公有方案。」

文案是减法，一句话就改完了：

```
想让声音走车机蓝牙，一定要先在车机端设置里关掉「互联通道传输音频」。
```

原来那句「（车机蓝牙 / 车机喇叭）」和「两路同时开着，会出现声音重复、断续，
车机音量键按了也没反应」整句删掉。设置页开关的副标题同步改成
「走车机蓝牙时请关掉互联通道传输音频」。

### 107.2 手感为什么怪：四条，全在模型上

第 106 章的 `BouncyScrollView` 能拉能弹，但那是「能跑」不是「好用」。
逐条对下来，四个问题彼此独立、又叠加在一起：

| # | 原来的写法 | 用户感受到的 |
|---|---|---|
| 1 | 阻尼 `d = L·a/(a+L)`，起手导数 = **1** | 前半段一像素不衰减（完全跟手），到 a=L 时斜率只剩 0.25 —— **中间有个拐点**，像「先随便拉、忽然被拉住」 |
| 2 | 回弹用 `emphasized decelerate`（`PathInterpolator(0.2, 0, 0, 1)`） | 这条曲线**起点切线水平**（v=0），松手后先顿一下再冲回去，看着慢半拍 |
| 3 | 回弹是 `ValueAnimator.ofFloat(from, 0)`，固定 260ms | 轻拉一下和死命拉一截，**同一个节奏**。手快的时候内容追不上手，手慢的时候又弹得太急 |
| 4 | `ACTION_DOWN` 里 `translationY = 0`、`raw = 0` | 回弹途中再按下去，内容**瞬间跳回原位**再重新跟手 |
| 5 | 接管要等 `abs(ev.y - downY) > slop`，接管时 `raw` 从 0 开始 | 前 8dp 白走，**起手有死区** |

前三条是主要的。第 1 条尤其致命：`d = L·a/(a+L)` 是教科书上最常见的阻尼写法，
但它的导数在 a=0 处是 1，也就是说「第一像素完全跟手」—— 这正好和真实弹性相反。
真实橡皮筋从第一毫米起就在储能，手感应该是「一开始就打折」。

### 107.3 改法：iOS rubber band + 临界阻尼弹簧

**阻力**换成 `UIScrollView` 那条公式（`c = 0.55`，这里取 0.6）：

```
d = (1 - 1/(|a|·k/L + 1))·L        k = RUBBER = 0.6,  L = LIMIT_DP = 160
```

差别只在起手那一项：`d'(0) = k = 0.6`，手指走 1px 内容走 0.6px。
从第一下起就有阻力，全程平滑，没有拐点；`a → ∞` 时 `d → L` 但永不到达，
所以「还能继续拉，只是越来越拉不动」。

**回弹**换成临界阻尼弹簧，逐帧积分：

```kotlin
val acc = -ω²·x - 2ω·x'
v += acc * dt
x += v * dt          // ω = 18 rad/s，约 170ms 收敛到 5%
```

用 `postOnAnimation` 自己积分，而不是 `ValueAnimator` —— 因为这里需要**带初速**的
运动。ValueAnimator 只能给一条固定的位移-时间曲线，无论松手多快都走同一条，
轻拉和猛拉看起来一模一样。自己积分才能把松手的 `yVelocity` 直接当初始条件喂进去：
手快就弹得快，手慢就轻轻飘回去；临界阻尼（阻尼比 1）不振荡，不会弹过头。

其余两条小改：

- **中途按下**：`ACTION_DOWN` 不再把 `dispPx` 归零，而是 `raw = undisp(dispPx)`
  反算出对应的手指位移 —— 从当前偏移接着走，不跳变。
- **起手**：超 slop 接管时把 `(abs(moved) - slop) * dir` 补进 `raw`，
  消掉那个 8dp 死区。
- 顺带：拉到一半往回推过起点后，把这次手势交还给 ScrollView 继续滚（留一个 slop
  的缓冲带防抖），不用抬手重来。

`undisp` 是 `disp` 的反函数，推导一遍：

```
d/L = u/(u+1),  u = |a|·k/L   →   u = (d/L)/(1 - d/L)
|a| = u·L/k = d / (1 - d/L) / k
```

### 107.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **402 通过 / 0 失败**（这一章只动触摸与文案，判据逻辑没碰） |
| dex 抽查 | `互联通道传输音频` 2 处、`车机喇叭` / `两路同时开着` 均为 **0 处**（旧文案已清干净） |
| `aapt2 dump badging` | `versionCode='109' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上要看的手感：

1. 首页/设置页拉到顶再往下拖 —— 从**第一像素**起就该有阻力，不该有「先松后紧」的拐点。
2. 快速下拉然后松手 —— 内容应该顺着手的劲儿**立刻**往回走（不是先顿一下），
   并且拉得越狠回得越快。
3. 回弹还没走完就再按下去 —— 内容应该**停在当前位置**接着跟手，不该跳回原位。
4. 拉到一半往反方向推过起点 —— 应该直接开始正常滚动，不用抬手。
5. 三页拖到顶/底，边缘**不该**出现白条或黑条，底栏磨砂要跟着一起动。

---

## 第 108 章 回弹改成「只观察、不碰触摸」，顺手修掉 main 线程崩溃

### 108.1 两件现场反馈

1. 崩溃报告（main 线程，`last stage DbgActivity.onCreate: done`）：

```
java.lang.IllegalArgumentException: invalid pointerIndex -1 for MotionEvent
    { action=POINTER_UP(0), ... pointerCount=2 }
    at android.view.MotionEvent.getY(MotionEvent.java:3042)
    at android.widget.ScrollView.onTouchEvent(ScrollView.java:1006)
    at com.taksss.carlinkmonitor.BouncyScrollView.onTouchEvent(SourceFile:381)
```

2. 「刚点到的时候会乱跳一下。整个下划体验很差，考虑整个方案换了。」

### 108.2 崩溃是我们喂假事件喂出来的

第 107 章那版在 `onTouchEvent` 里**接管**手势：判方向、给父类塞一个伪造的
`ACTION_CANCEL`（`sendCancelToSuper`）、然后 `return true` 把后续事件吞掉。

于是事件流变成了这样：

```
ACTION_DOWN       → 传给 super（ScrollView 记下 mActivePointerId = 0）
ACTION_POINTER_DOWN → 被我们吞掉（super 没见过第二根手指）
ACTION_POINTER_UP(0) → 我们没拦，落到 super.onTouchEvent
                     → ScrollView 认为 id 0 还在，去 findPointerIndex(0)
                     → 事件里 index 0 已经被 release，返回 -1
                     → getY(-1) → IllegalArgumentException
```

一句话：**ScrollView 的指针状态和一个它没参与过的事件流对不上了**。
这类 bug 没法靠「多判几个 if」补救 —— 只要还在接管事件，就有第二个、第三个
这样的分支。所以这个方案整个不要了。

### 108.3 新方案：一个事件都不拦、不伪造

`dispatchTouchEvent` 只做一件事：**在 `super` 前后各读一次 `scrollY`**，然后原样
`return super.dispatchTouchEvent(ev)`。

```
before = scrollY
handled = super.dispatchTouchEvent(ev)     ← ScrollView 正常处理（含多指、slop、fling）
after  = scrollY

手指想要滚多少   wanted = -dy
它实际滚了多少   moved  = after - before
没滚到的部分     over   = wanted - moved   ← 这就是越界量
```

`over` 只在真贴边时才算数（`canScrollVertically`），其余情况 ScrollView 自己就吃干净了。
拿到 `over` 之后只用 `translationY` 把内容补位 —— **`translationY` 是绘制属性，
不参与触摸命中**（框架会用 `getMatrix()` 逆变换，点哪儿还是哪儿）。

这一换，四个老问题一起没了：

| 老问题 | 为什么没了 |
|---|---|
| 多指崩溃 | 事件流始终是原生的那条，`mActivePointerId` 不会被搞乱 |
| 刚按下乱跳 | `ACTION_DOWN` 只做 `raw = undisp(translationY)`，一个像素都不改 |
| 起手 8dp 死区 | 贴边时 `moved == 0` 就把整段 `dy` 算进拉伸，没有 slop 门槛 |
| 反向推先瞬移 | 见下 |

**反向推的顺序**（这次专门处理）：拉伸还在的时候往回拖，ScrollView 会开始正常滚动，
但那截拉伸还没还回去。做法是「**先吃拉伸，再滚动**」：

```kotlin
if (raw > 0f && moved > 0f) {
    val eat = minOf(raw, moved)      // 这次滚动量先拿去还拉伸
    raw -= eat
    scrollTo(scrollX, scrollY - eat) // 多滚的那部分退回去
}
```

也就是内容会停在原地、拉伸一点点收掉，收完了才开始真正滚动 —— 和 iOS 的顺序一致，
不会出现「推回去内容先瞬移一段再滚」。

### 108.4 顺手加的保险

`dispatchTouchEvent` 是高到不能再高的热路径，观察逻辑本身纯属装饰。整段包进
`try/catch`：真抛了什么就 `raw = 0` + `translationY = 0`（退回没有回弹的普通
ScrollView），日志只在前三次打 `BouncyScrollView: bounce ignored this gesture`。

宁可没有回弹，也不能因为一个装饰效果把整个界面带走。

### 108.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **402 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='110' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上要确认：

1. **两根手指一起划过列表**（就是崩的那一下）—— 不该再弹崩溃页。
2. 在顶部往下拖、拖到一半再推回去 —— 内容应该先停在原地把拉伸收掉，再开始滚动。
3. 回弹还没走完就按下去 —— 停在当前位置接着跟手，不跳。
4. 三页拖到顶/底，边缘不该出现白条或黑条。

---

## 第 109 章 多指触摸：不是漏发，是单点通道装不下第二根手指

### 109.1 先说结论

以前双指缩放完全没反应，不是忘了转发第二根手指，而是 **协议上发不出去**：

```
0x68002 DOWN   ┐
0x68004 MOVE   ├── 负载 CarlifeTouchSinglePoint { x, y }   ← 只有两个字段
0x68003 UP     ┘                                           没有「第几个指针」
```

无论怎么拼，单点通道只能表达**一个**触点。参考实现 `CarPToCarL` 曾经的做法是
`if (slot != 0) return true` —— 直接把第二根吞掉，也不是偷懒。

### 109.2 双指走复合动作通道

`0x68001` 的负载是 `CarlifeTouchAction { action, x, y }`，`action` 就是**原始
`MotionEvent` 动作码**，指针索引按 Android 的约定放在高字节：

| 事件 | action | 值 |
|---|---|---|
| 第一根按下 | `ACTION_DOWN` | 0（仍走单点通道） |
| 第二根按下 | `ACTION_POINTER_DOWN \| (1 << 8)` | 261 |
| 移动 | `ACTION_MOVE` | 2 |
| 第二根抬起 | `ACTION_POINTER_UP \| (1 << 8)` | 262 |
| 最后一根抬起 | `ACTION_UP` | 1 |

官方 HU SDK 的「新触摸方式」就是这么发的：

```java
// TouchListenerManager.mNewListener
sendAction(event.getX(), event.getY(), event.getAction());
```

`event.getAction()` 对 `ACTION_POINTER_DOWN/UP` 天然带着索引位。我们比官方样例多做
一步：**坐标取该手指自己的**（官方样例取的是 `getX()`，也就是指针 0 的位置）。

### 109.3 状态机：切换点只有一个

```
只有一个手指   → 全程单点通道（一行未改：双指就算仍然不通，也不影响点击和拖动）
第二根按下     → multiActive = true，发 POINTER_DOWN | (idx << 8)
之后           → MOVE 每个动了的指针各一条（带它自己的坐标）
                 抬指发 POINTER_UP | (idx << 8)
                 最后一根抬起才发 ACTION_UP
```

三条必须守住的规矩：

1. **两条通道各维护一套指针状态，混用会互相覆盖**。所以 `multiActive` 只在一个地方
   置 true（`onPointerDown`），只在一个地方清掉（`closeMultiTouch`）。
2. **第一根手指的状态要从单点通道继承**。它已经在引擎那边按在 `(lastPx, lastPy)`，
   切通道时如果当成「没按着」，引擎就得凭空多出一个触点。
3. **收尾顺序固定为「先 POINTER_UP，再 ACTION_UP」**。反了会让引擎留下一个永远
   不放开的幽灵触点（它内部的 `eventIng` 卡在 true，之后每一次 DOWN 都被丢掉 ——
   表现就是「点一下之后整块屏点不动」）。同一套顺序也用在两处补 UP：
   断开连接前、以及「上一笔缺抬起又来了新 DOWN」时。

还有一个细节：**MOVE 必须每个动了的指针各发一条**。协议一条消息只装得下一个坐标，
两根手指同时动只发一条的话，引擎那边永远只有一根手指在动，缩放手势会被读成单指拖拽。

### 109.4 黑边

第二根手指落在黑边上时**直接忽略这一根**，整笔仍按单指处理。否则它的坐标会被
`coerceIn` 钳到画面边缘，缩放起点一上手就是错的 —— 表现为「一碰就跳到最大」。

### 109.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **411 通过 / 0 失败**（新增 9 条多指报文用例） |
| 新增用例 | `0x68001` 号、动作码与 `MotionEvent` 一致、`withPointer(5,1)==261`、`withPointer(6,1)==262`、索引 0 不脏化（仍为 5）、261 的 varint（`0x85 0x02`）、完整 body、负数坐标钳到 0 |
| `aapt2 dump badging` | `versionCode='111' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上按顺序看日志：

```
TOUCH multi: pointer 1 down at (x,y), this whole gesture switches to the composite
             channel 0x68001 - single-point packets cannot express a second pointer
TOUCH POINTER_DOWN#1 action=261 -> (x,y) event #NNN
TOUCH MOVE#0 action=2 -> (x,y) event #NNN
TOUCH MOVE#1 action=2 -> (x,y) event #NNN
TOUCH multi gesture closed after N moves -> ACTION_UP, back on the single-point channel
```

若四段都有、但地图仍不缩放：说明引擎的复合动作处理不认指针索引（参考文档里
也留了这条退路）。那时改成「整笔手势都从复合通道的 ACTION_DOWN 起始」即可 ——
`multiActive` 的开关点只有一个，改动面很小。

---

## 第 110 章 多指还是不生效：中途切通道不行，得从 ACTION_DOWN 就在复合通道上

### 110.1 现场日志：我们全对，对端没反应

第 109 章的包在真机上抓到这样一段：

```
TOUCH DOWN -> (1208,610) ... event #264            ← 单点通道 0x68002
TOUCH multi: pointer 1 down at (681,558), this whole gesture switches to
             the composite channel 0x68001
TOUCH POINTER_DOWN#1 action=261 -> (681,558)       ← 复合通道
TOUCH MOVE#0 action=2 -> (1236,587)
TOUCH MOVE#1 action=2 -> (655,562)                 ← 两指对向移动，确实在捏
TOUCH POINTER_UP#1 action=262 -> (683,533)
TOUCH UP action=1 -> (1214,534)
TOUCH multi gesture closed after 65 moves -> ACTION_UP
```

发送侧一条不缺：指针 1 按下、两根手指各自的 MOVE、抬起、收尾，全在。画面**一点反应都没有**。

参考文档里其实已经写了这条判读：

> 若 1～4 都正常但地图仍不缩放：说明引擎的复合动作处理不支持指针索引，
> 需要换策略（例如**整笔手势都从复合通道的 `ACTION_DOWN` 起始**，而不是中途切换）。

我们当时选的正是「中途切换」，于是踩在这个坑上。

### 110.2 为什么中途切不行

复合动作通道在对端是**另一套状态机**（和单点通道并列）。它需要一次 `ACTION_DOWN`
来「开笔」（内部会置 `eventIng` 之类的标记）。我们这一笔的 `ACTION_DOWN` 发在了
单点通道上，复合通道里等于**从来没有按下去过**，紧接着来的 `POINTER_DOWN | 1<<8`
就成了「还没开始就按第二根」—— 被丢弃，而且后面所有 MOVE 都被当成无主事件。

这也解释了为什么日志看起来一切正常：我们该发的都发了，只是发在一条对端还没开笔的
通道上。

### 110.3 改法：整笔走复合动作

```kotlin
// ACTION_DOWN 那一刻就把通道定死，整笔不再变
val composite = prefs?.touchMode() != Prefs.TOUCH_SINGLE

if (composite) {
    multiActive = true
    val p = pointOf(e, 0, ...)
    ptrPx[0] = p[0]; ptrPy[0] = p[1]      // 第一根已经「按下」，后面 MOVE#0 才对得上
    lastPx = p[0];  lastPy = p[1]
    sendAction(CarlifeTouch.ACTION_DOWN, p[0], p[1], "DOWN")
} else {
    send(CarlifeTouch.MSG_DOWN, x, y, ...)  // 老的单点通道，一个字节没动
}
```

这也正是官方 HU SDK 的做法 —— `TouchListenerManager.mNewListener` 每一笔都从
`ACTION_DOWN` 走 `sendAction(...)`，从来没有「先单点、后复合」这种切换。

**单指也一起走复合通道**。这不是副作用，是必须的：一条通道一旦开笔就不能换，
想让双指在第二根按下时无缝接上，第一根就得在同一套状态机里。

`multiActive` 的含义也跟着变了：以前是「这笔记经切到复合通道」，现在是「这一笔在
复合通道上」，`ACTION_DOWN` 时置位，`closeMultiTouch` 清掉。

### 110.4 退路：加「触摸方式」

整笔改走复合通道这件事有个前提 —— 对端的 CarLife 引擎得认 `0x68001`。官方 SDK 用它
发所有触摸，所以理应认；但万一某台设备的引擎版本不认，**连单指点击都会失效**。

所以设置页加了一档：

```
设置 → 投 屏 → 触摸方式：[多指] / [单指（兼容）]
```

- **多指**（默认）：整笔走 `0x68001`，双指能缩放。
- **单指（兼容）**：整笔走 `0x68002/3/4`，行为和加多指之前**完全一样**。

真遇上「点不动」也不至于被锁死在投屏页：投屏页按**返回键**会弹我们自己的菜单
（重连 / 首页 / 退出）—— 那是应用内的 Dialog，不走车联触摸通道，一定能点。
进首页 → 底栏「设置」→ 触摸方式 → 单指。

日志锚点：

```
TOUCH format -> 多指 (composite channel 0x68001: the whole gesture, pinch included)
TOUCH format -> 单指（兼容） (single-point channel 0x68002/3/4: no pointer field, so no pinch)
```

### 110.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **411 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='112' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上看两件事：

1. **单指点击、拖动是否照旧**（这是这次改动最大的风险点 —— 如果单指坏了，说明这台
   引擎不认复合通道，去设置切「单指（兼容）」）。
2. 双指缩放是否生效。生效的话日志里第一行会变成 `TOUCH DOWN action=0`（复合通道），
   后面照旧 `POINTER_DOWN#1 action=261` / `MOVE#0` / `MOVE#1` / `POINTER_UP#1` / `action=1`。

---

## 第 111 章 双指变成旋转：MOVE 不带指针索引，对端把两根手指的坐标灌进了同一个触点

### 111.1 现场

第 110 章的包，单指正常、双指也被认出来了，但**缩放变成了旋转**（原话：「多指是缩放而不是旋转，
现在好像变成旋转了」）。日志里那笔手势是这样的：

```
TOUCH DOWN action=0 -> (1326,656)                 ← 手指 A
TOUCH POINTER_DOWN#1 action=261 -> (1380,499)     ← 手指 B
TOUCH MOVE#1 action=2 -> (1377,489)
TOUCH MOVE#1 action=2 -> (1375,470)
TOUCH MOVE#1 action=2 -> (1375,444)
TOUCH MOVE#0 action=2 -> (1325,658)               ← A 基本没动
TOUCH MOVE#1 action=2 -> (1379,423)
```

坐标全对：A 停在原点附近，B 一路往上（499 → 423），这是一次标准的捏合。

### 111.2 那为什么会转

看 `action` 那一列 —— 全是 `2`。`ACTION_MOVE` 里**没有指针索引**，一条消息也只装得下
一个坐标。对端收到时只有两个选择：

```
(a) 按高字节的指针索引分配     ← 我们没给
(b) 全部按「当前指针」（最近一次 POINTER_DOWN 的那根）处理
```

第 109/110 章发的是 (a) 的信息量、指望 (b) 的行为 —— 结果是 (b)：

```
t1: 指针 1 ← (1377,489)     B 的位置
t2: 指针 1 ← (1375,470)     B 的位置
t3: 指针 1 ← (1325,658)     A 的位置！指针 1 被拽到 A 那儿
t4: 指针 1 ← (1379,423)     B 的位置，又被拽回来
```

触点 1 在 A、B 之间来回跳，而触点 0 钉在按下点不动 —— 两个触点的连线**角度**每帧剧烈变化，
**距离**才是用户真正想改的那个量。引擎按标准多指算法算出来的就是「旋转」。

### 111.3 改法：两条保险一起上

```kotlin
// 1. MOVE 带上指针索引（单指时 index 0 → 值仍是 2，单指行为一个字节没变）
sendAction(CarlifeTouch.withPointer(CarlifeTouch.ACTION_MOVE, primary), ...)

// 2. 每帧只发一根手指：最近按下、而且还按着的那一根
var primary = 0
for (i in 0 until n) if (ptrPx[i] >= 0) primary = i
```

两条各自对付一种对端实现：

| 对端怎么分配 MOVE | 只发一根 + 带索引 |
|---|---|
| 按索引分配 | 正确（指针 1 连续更新） |
| 按「当前指针」 | 正确（只灌一根，不会再被另一根的坐标打断） |

为什么敢「每帧只发一根」：捏合时通常是一根基本不动、另一根移动（现场正是如此：
A 只挪了 2px，B 走了 76px），只发动的那根完全够画出缩放。代价写清楚 ——
两根同时平移时只有一根在走。**宁可少一点平移，也不能转起来。**

顺带一个细节：手指抬起后 Android 会重排索引（原来的 index 1 变成 index 0），
`primary` 要夹回 `0` 才不会越界，代码里那个 `if (primary >= n) primary = 0` 就是干这个的。

### 111.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **414 通过 / 0 失败**（新增 3 条：单指 MOVE 索引 0 仍是 2、索引 1 是 258、带索引的 body） |
| `aapt2 dump badging` | `versionCode='113' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：双指应该变成**缩放**（不再转），日志里 `MOVE#1 action=258`（而不是 `action=2`）。

**如果双指变成完全不动**：说明这台引擎直接拒绝了带索引的 `ACTION_MOVE`（它只认
0/1/2/5/6）。那时把 `withPointer(...)` 去掉、只保留「每帧一根」即可 —— 单点通道那套
行为还在，改动只有一行。

---

## 第 112 章 两次对照把 MOVE 的写法钉死了：action 必须是 2，且每帧只发一根

### 112.1 两次现场，两个相反的现象

| 版本 | MOVE 怎么发 | 现场表现 |
|---|---|---|
| 第 110 章 | `action=2`，**两根手指各一条** | 能动能缩，但**在旋转** |
| 第 111 章 | `action=258`（`2 | 1<<8`），**只发一根** | **完全不动**，不会放大缩小 |

第 111 章是照着「MOVE 带上指针索引」这个想法改的 —— 方向对，但踩到另一件事：

```
TOUCH MOVE#1 action=258 -> (1483,437)     ← 一条都没漏，画面纹丝不动
```

对端对 `ACTION_MOVE` 的 action 是**严格匹配 0/1/2/5/6** 的，高位带索引整条丢掉。
（而 `261` / `262` 能被接受，是因为 `POINTER_DOWN/UP` 本来就靠高位表达索引，
对端对这两个值有单独解析。）

也就是说：**索引能用于 POINTER_DOWN/UP，不能用于 MOVE**。

### 112.2 那「旋转」怎么解

第 110 章之所以转，是因为两根手指的 MOVE 都发、而 MOVE 里没有归属信息，对端只能
全按「当前指针」处理 —— 两个坐标轮流灌进同一个触点，它在两根手指之间跳，角度就乱了。

去掉「两根都发」这一半，问题自己就没了：

```kotlin
// action 回到 2；每帧只发「最近按下且还按着」的那一根
sendAction(CarlifeTouch.ACTION_MOVE, p[0], p[1], "MOVE#" + primary)
```

对端不管把这条 MOVE 算在哪根手指上，那个触点的位置都是**连续的**，另一根钉在按下点
不动 —— 两点连线长度在变、角度不变，标准多指算法算出来就是缩放。

### 112.3 代价

两根手指同时平移时只有一根在走（另一根停在按下点）→ 双指拖动会偏向一边。
**这是有意的取舍：宁可少一点平移，也不能转起来。**

真要补平移，只能指望对端认 MOVE 上的索引 —— 现场已经证明它不认。

### 112.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **413 通过 / 0 失败**（两条用例改成「MOVE 必须是不带索引的 2」+「body 仍是 {1:2,2:x,3:y}」） |
| `aapt2 dump badging` | `versionCode='114' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上双指应该**能缩放了**，日志里 `MOVE#1 action=2`（不再是 258）。

**如果还是完全不动**：那说明 `261` 也没真正建立起第二个触点（双指只被"识别"到一次）。
下一步试「POINTER_DOWN 用不带索引的 5」—— 让对端自己分配下一个空闲指针。
该改的还是只有那一行。

---

## 第 113 章 反编译官方车机端：多指是「一条消息带两个坐标」，不是「每根手指发一条」

### 113.1 前几版为什么一直不对

三轮都在同一个坑里绕，回头看清了很简单：

| 版本 | 做法 | 结果 |
|---|---|---|
| 第 109/110 章 | 两根手指各发一条 `ACTION_MOVE` | 对端只有**一个**触点在动，坐标在两根手指之间跳 → 旋转 |
| 第 111 章 | 给 MOVE 加指针索引（258） | 对端严格匹配 0/1/2/5/6，整条丢弃 → 不动 |
| 第 112 章 | 只发一根 | 一个触点，缩放算不出来 → 不动 |

三次都在「怎么把第二根手指塞进去」上想办法，却从来没确认过**协议里到底有没有放第二个坐标的位置**。

### 113.2 proto 文件直接给了答案

用户提供的 `百度CarLife_v2026.01.31.1511` 车机端 APK 里，**`.proto` 源文件是跟着打进去的**：

```
apk/CarlifeTouchActionProto.proto
apk/CarlifeTouchSinglePointProto.proto
...
```

```proto
message CarlifeTouchAction {
    required int32 action   = 1;
    required int32 x        = 2;
    required int32 y        = 3;
    optional int32 pointerx = 4;     // ★ 一直都在
    optional int32 pointery = 5;     // ★ 一直都在
}
```

一条消息里有**两组坐标**。我们从头到尾只填了 `x,y`，`pointerx,pointery` 一次都没写过 ——
对端当然永远只有一个触点。

### 113.3 反编译确认官方怎么填

`classes.dex` 里构造这个报文的是 `Lh8/b.b()`（单例 `Lh8/b.a()` 持有 `Lh8/a` 配置），
177 条指令，还原成 Java 是：

```java
CarlifeTouchAction.Builder b = CarlifeTouchAction.newBuilder();
b.setAction(event.getAction());                          // 原值：261 / 262 / 2 / 0 / 1
b.setX((int) (event.getX() * videoInfo.getWidth() / view.getWidth()));   // 指针 0
b.setY((int) (event.getY() * videoInfo.getHeight() / view.getHeight()));
if (event.getPointerCount() > 1) {                       // ★ 只有这一句是多指
    b.setPointerx((int) (event.getX(1) * videoInfo.getWidth() / view.getWidth()));
    b.setPointery((int) (event.getY(1) * videoInfo.getHeight() / view.getHeight()));
}
CarLifeMessage msg = CarLifeMessage.obtain(b.build()).payload(...).setTag(System.currentTimeMillis());
CarLife.receiver().postMessage(msg);
```

三个要点，和我们前几版正好都对不上：

1. **`action` 用 `event.getAction()` 原值** —— `POINTER_DOWN/UP` 天然带索引（261/262），
   MOVE 是 2。所以我们第 111 章给 MOVE 加 258 是错的，第 112 章回到 2 是对的。
2. **第二根手指塞进同一条消息** —— 不需要「每根手指各发一条」，更不需要「只发一根」。
3. **只处理 index 0 和 index 1** —— 协议里就一组 `pointerx/pointery`，三指以上表达不了。

### 113.4 改法

`CarlifeTouch.actionBody()` 加了两个可选字段：

```kotlin
fun actionBody(action: Int, x: Int, y: Int, px: Int = -1, py: Int = -1): ByteArray
// {1: action, 2: x, 3: y, 4: pointerx, 5: pointery}   px/py < 0 时不写
```

`DbgActivity` 里合成一个入口 `sendTouchAction(e, ...)`：

```kotlin
p0 = pointOf(e, 0, ...)                      // 指针 0
if (e.pointerCount > 1) p1 = pointOf(e, 1, ...)   // 指针 1，没有就不填
lk.sendTouch(MSG_ACTION, actionBody(e.action, p0[0], p0[1], p1x, p1y))
```

DOWN / POINTER_DOWN / MOVE / POINTER_UP / UP 五个分支全走它，`action` 直接用 `e.action`。
之前那些 `ptrPx/ptrPy` 指针表、`primary` 选主指针、`onPointerDown/Up`、`sendMultiMove`
全部删掉 —— 不需要了。

日志也换了，一眼能看到两个触点：

```
TOUCH POINTER_DOWN action=261 p0=(1380,651) p1=(1397,455) pointers=2 event #4
TOUCH MOVE        action=2   p0=(1380,651) p1=(1394,440) pointers=2 event #5
TOUCH UP          action=1   p0=(1380,651)              pointers=1 event #63
```

### 113.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败**（新增 3 条：单指不带 4/5 字段、双指带 4/5 的完整 body、只填 pointerx 不写坏） |
| `aapt2 dump badging` | `versionCode='115' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上双指应该能缩放了，日志里每条双指事件都带 `p1=(…)` 和 `pointers=2`。
**如果缩放方向反了**（靠拢变大、远离变小），那是 `x/y` 和 `pointerx/pointery` 的角色问题，
把两者对调即可 —— 但按官方实现，`x,y` 就是指针 0。

---

## 第 114 章 触底轻震 —— 回弹本来两头都有，缺的是"到头了"的反馈

### 114.1 现状核对

「上下滑动也加触底回弹」这句先核对了一遍：第 108 章的 `BouncyScrollView` 里，
`blocked` 的判据是

```kotlin
val blocked = (dy > 0f && !canScrollVertically(-1)) ||   // 已经在顶，还往下拖
              (dy < 0f && !canScrollVertically(1))       // 已经在底，还往上拖
```

两端都在，首页 / 设置页 / 关于页也都继承它。所以回弹不缺，缺的是**到达的瞬间没有反馈** ——
手指往下拖、内容跟着走，但用户不确定"这是拉到头了"还是"刚好这一屏就这么长"。

这一章补的就是这一下。

### 114.2 怎么震

```kotlin
// 拉伸量过 12dp 才震：贴着边轻轻蹭一下不该响
if (!bumped && abs(raw) >= bumpAt) {
    bumped = true
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}
```

三个分寸：

| 选择 | 理由 |
|---|---|
| `CLOCK_TICK` | 最轻的一档。`LONG_PRESS` / `VIRTUAL_KEY` 是"按键/长按"的语义，多数 ROM 上又响又长，滑到底震一下像误触 |
| 阈值 12dp | 拉伸量要过这个值才震。不设阈值的话，手指擦过边界也会响，一屏里能响四五次 |
| 一次手势一次 | `bumped` 在 `ACTION_DOWN` 复位。不这么做的话来回拉会一直嗡 |

`performHapticFeedback` 自己会遵守系统的「触摸震动」开关，不需要我们再读 `Settings.System`。
外面还包了一层 `try/catch`：没有振动马达、ROM 不支持 hw 反馈，都只是静默失败，
滚动不能因为一个装饰效果受影响。

### 114.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败**（这一章只动触摸反馈，判据逻辑没碰） |
| `aapt2 dump badging` | `versionCode='116' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：三页拉到顶 / 底都会有一记轻震，**一次手势只响一次**；系统设置里关掉「触摸震动」
就不响。如果觉得太轻或太重，改 `CLOCK_TICK` 这一处即可（`KEYBOARD_TAP` 略重，
`TEXT_HANDLE_MOVE` 更轻）。

---

## 第 115 章 甩到边界也要弹一下；顺手把「触摸方式」这一档删掉

### 115.1 设置页的手感为什么最差

三页里只有设置页内容够长，能真正**甩**起来。而"甩"和"拖"走的是两条完全不同的路径：

```
用手指拖到边界继续拖    → BouncyScrollView 的 step() 把多出来的位移变成 translationY
                          （看得见拉伸 → 松手弹回）
快速甩出去撞到边界      → ScrollView 自己的 fling 在滚，撞到边界就停
                          （overScrollMode = NEVER，越界滚动根本不会发生）
```

所以设置页快速下滑到底时：一路滑、到底硬停，一点缓冲都没有 —— 用户描述成
「没有惯性，要持续到顶到底才有回弹」，说的就是这件事。首页/关于页内容短，一拉就到底，
走的是第一条路径，所以感觉正常。

### 115.2 补上：惯性撞边界的那一下

`ScrollView` 的 fling 撞到边界那一刻，`onScrollChanged` 会收到「`scrollY` 刚好变成 0」
或者「`scrollY` 刚好到最大值」。在这里给弹簧一个**朝外的初速**，临界阻尼就会先冲出去一小截
再弹回来 —— 和手指拖出来的回弹是同一条曲线。

```kotlin
override fun onScrollChanged(l, t, oldl, oldt) {
    val d = t - oldt
    if (tracking || springing || d == 0) return     // 手指还按着 / 正在弹，别插手
    if (t == 0 && oldt > 0) flingBounce(1f)         // 撞到顶部
    else if (t > oldt && t > 0 && !canScrollVertically(1)) flingBounce(-1f)  // 撞到底部
}

private fun flingBounce(dir: Float) {
    if (!bumped) { bumped = true; bump() }          // 也算"到头了"，同样轻震一次
    val speed = lastDelta.toFloat().coerceIn(8f, 60f) * 70f
    dispPx = 0f
    raw = 0f
    startSpring(dir * speed)                        // 初速 → 冲出去 → 弹回
}
```

`lastDelta` 是上一帧 `scrollY` 变了多少。手指抬起之后没有 `MotionEvent` 可读速度了，
只能从滚动本身倒推 —— 甩得越猛，上一帧滚得越多，弹得越远。

量级：`lastDelta` 常见尾巴 8~60px，×70 ≈ 560~4200px/s；临界阻尼下最大位移
`v/(ω·e)` ≈ 11~86px（约 3~25dp），正好"看得出来但不夸张"。

两个不能碰的情况：`tracking`（手指还按着，归 `step()` 管）和 `springing`（已经在弹，
再叠加会翻倍）。

### 115.3 删掉「触摸方式」

第 110 章加那一档是为了「万一引擎不认复合通道，至少能退回单点」。第 113 章反编译官方
车机端之后，这个疑虑没有了 —— 官方自己就用 `0x68001` 发**所有**触摸（单指也走它），
我们只是照着做。留着两档反而多一个会让人犹豫的选项，也留着一条"用户切错了以为触摸坏了"的路。

删掉的东西：

| 位置 | 删了什么 |
|---|---|
| `Prefs` | `touchMode()/setTouchMode()`、`TOUCH_MULTI/TOUCH_SINGLE`、`touchModes()/touchModeName()` |
| `SettingsScreen` | 「触摸方式」那一行、`onTouchMode` 回调 |
| `DbgActivity` | `pickTouchMode()/setTouchMode()`、`onRootTouch` 里的 `composite` 分支、已经没人调用的单点 `send()` |

`onRootTouch` 现在只有一条路：所有动作都走 `sendTouchAction()`。
落过盘的旧值（`touchMode` 这个 key）不再读，留在 `SharedPreferences` 里没有影响。

### 115.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| dex 抽查 | `触摸方式` / `单指（兼容）` / `touchMode` 均 **0 处** |
| `aapt2 dump badging` | `versionCode='117' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：设置页快速下滑到底、快速上推到顶，都应该有一下「冲出去再弹回」并且轻震；
手指慢慢拖到边界的回弹不变。

---

## 第 116 章 惯性回弹"冲不出去"：速度取错了帧

### 116.1 反馈

> 「惯性回弹还是有问题，先像继续冲出去再回弹才对，现在不会像慢慢上拉那样冲上去。」

第 115 章给弹簧喂的是**上一帧的滚动量**：

```kotlin
val speed = lastDelta.toFloat().coerceIn(8f, 60f) * 70f
```

这条思路本身没错（手指抬起后没有 `MotionEvent` 可读速度，只能从 `scrollY` 的变化倒推），
但取错了帧。甩动是一条**先快后慢**的曲线，`ScrollView` 的 fling 到边界那一刻已经减速到
最低点 —— 最后一帧常常只滚了 1~2px，被 `coerceIn(8f, …)` 抬到 8px，换算出来 560px/s，
最大位移 560/(18·e) ≈ 11px ≈ **3dp**。肉眼根本看不见。

手指慢慢拖到边界时能拉到 40dp 以上，所以对比之下就是"不会冲上去"。

### 116.2 改法：追峰值，不取残速

```kotlin
val dt = now - lastScrollAt
if (dt in 1..40) {
    // 本帧瞬时速度，和「上次的 0.9 倍」取大 —— 峰值必须往前追
    flingSpeed = maxOf(abs(d) * 1000f / dt, flingSpeed * 0.9f)
} else {
    flingSpeed = 0f          // 中间断过（手指按住 / 换手势），重新起算
}
```

`0.9` 的衰减系数让包络在 10 帧内掉到 35%：既能跨过最后一两帧的减速，又不会把
几秒前的旧速度一直带着。`ACTION_DOWN` 时清零点。

### 116.3 同时：惯性这一下用更慢的弹簧

```
手指松手      ω = 18  → 冲出段 1/ω ≈ 55ms，整段约 170ms（利落）
惯性撞边界    ω = 12  → 冲出段 1/ω ≈ 83ms，整段约 250ms（看得清两拍）
```

`startSpring(initialV, w)` 多收一个角频率，默认还是 `OMEGA`，只有 `flingBounce` 传
`OMEGA_FLING`。这样手指拖出来的回弹一点没变慢，只有甩到底那一下变得"有铺垫"。

幅度也重新算过（最大位移 = `v / (ω·e)`，ω=12）：

| 速度 | 位移 | 场景 |
|---|---|---|
| 2200 px/s | 67px ≈ 19dp | 轻轻一甩 |
| 5200 px/s | 160px ≈ 46dp | 用力甩，和手拖到边界的拉伸量级相当 |

### 116.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='118' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：设置页用力甩到底，应该能看到内容**先冲出去一截（约 40dp）、停一下、再弹回**，
并且轻震一次；轻轻甩则只弹一点。手指拖到边界的回弹节奏不变。

---

## 第 117 章 甩得挺快却不弹：`canScrollVertically` 差了一两像素

### 117.1 反馈

> 「冲出去幅度可以稍微大一点，另外，还是有出现明明上滑下滑速度还挺快，但没冲出去的情况。」

幅度好办（调参数），"偶尔不弹"才是真问题。

### 117.2 为什么是"偶尔"

底部那条判据原来是：

```kotlin
} else if (t > oldt && t > 0 && !canScrollVertically(1)) {
```

`canScrollVertically(1)` 不是拿 `mScrollY` 和"真正能滚到的最大值"比，而是走
`computeVerticalScrollRange()` − `computeVerticalScrollExtent()` —— 这两个值都是拼出来的
（前者靠内容高 + padding，后者靠视口高 − padding），和 `mScrollY` 实际能到的那个值
**差一两像素是常事**。

于是就会出现：fling 明明已经停在最底了，`mScrollY` 到位，可
`canScrollVertically(1)` 还是返回 `true` —— 那一帧不算"撞边界"，一次都不弹。

顶部那条用的是 `t == 0`，`0` 是个精确值，所以顶部很少出问题，底部经常漏。这也和用户的
描述对得上（"上滑下滑都有，但主要是往下甩"）。

### 117.3 改法：贴边即算

```kotlin
val maxY = maxScrollY()                       // 内容高 + padding − 视口高
val atTop = t <= EDGE_SLACK && oldt > EDGE_SLACK
val atBottom = t > oldt && t > 0 &&
        (t >= maxY - EDGE_SLACK || !canScrollVertically(1))
```

两头都改成「距边 2px 以内**或者** `canScrollVertically` 说不能再滚」，两个条件取或 ——
`canScrollVertically` 说自己到头了、或者我们自己算的 `maxY` 说到了，任意一个成立就弹。
`EDGE_SLACK = 2` 把那一两像素的误差吃掉。

`ScrollView` 没有公开「最大滚动距离」，`maxScrollY()` 就按它的算法拼：
内容高 + 上下 padding − 视口高（`clipToPadding = false`，padding 区也能滚上来）。

### 117.4 幅度也放大了

| | 之前 | 现在 |
|---|---|---|
| 初速区间 | 2200 ~ 5200 px/s | **2800 ~ 6800 px/s** |
| 最大位移（ω=12） | 19 ~ 46dp | **25 ~ 60dp** |

用力甩时冲出量比手指拖到边界的拉伸还猛一点，符合"惯性甩出去"的直觉。

### 117.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='119' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上**连续快速甩十几次**（上和下都试），每次到底都应该冲出去一截；不该再出现
"这次没弹"的情况。

---

## 第 118 章 越界回弹换成 COUI 那套参数

### 118.1 COUI 给的是什么

COUI 的越界回弹是 Compose 的 `OverscrollEffect`（`Modifier.overScrollVertical()` /
`COUIOverscrollFactory`）。这个项目没有 Compose、没有 Gradle，引不进它的 API ——
**但物理是同一套，参数可以直接抄**。

文档里能拿到的两个关键值：

```kotlin
overScrollVertical(
    scrollEasing = { distance, range -> DefaultParabolaScrollEasing(distance, range) },
    springStiff = 280f,   // 回弹弹性系数
    springDamp = 1f,      // 回弹阻尼系数
)
```

`parabolaScrollEasing` 的原文（Compose 版，从 miuix/coui 同源实现里取的）：

```kotlin
fun parabolaScrollEasing(currentOffset: Float, newOffset: Float, p: Float = 25f, density: Float = 4f): Float {
    val realP = p * density
    val distance = abs(currentOffset + newOffset / 2)
    val ratio = (realP / sqrt(realP * distance.coerceAtLeast(Float.MIN_VALUE)))
                    .coerceIn(Float.MIN_VALUE, 1f)
    val nonLinearRatio = ratio * (1 - exp(-distance / realP))
    return if (sign(currentOffset) == sign(newOffset)) currentOffset + newOffset * nonLinearRatio
           else currentOffset + newOffset
}
```

注意它是**增量式**的：入参是「当前已越界多少」+「这一小段手指位移」，算的是**这一段**
该兑现多少，而不是「总位移套一个函数」。所以曲线和拉过多少次无关，来回推也不会突变 ——
反向时（两个入参异号）直接 1:1 跟手，先把拉伸收掉。

### 118.2 落地：`disp/undisp` 换成 `ease`

第 107 章那套是解析式的 iOS rubber band：`raw` 存手指位移，`disp(raw)` 映射成像素。
COUI 是增量式的，于是干脆把 `raw` 的含义改掉：

```
之前  raw = 手指累计位移（未阻尼）    applyPull 里 disp(raw)
现在  raw = 实际平移量（已阻尼）      applyPull 里直接用 raw
```

`disp()` / `undisp()` 两个函数删掉，换成一个 `ease(current, delta)`；`ACTION_DOWN`
里原本的 `undisp(translationY)` 直接变成 `translationY`（本来就是像素）。

`ease` 里还多了一句 `coerceIn(-maxPull, maxPull)`：COUI 的公式理论上不封顶，实际手感
到 180dp 就硬了，加个保险（正常甩动碰不到）。

### 118.3 弹簧：ω = √280 ≈ 16.73

`springStiff = 280f / springDamp = 1f` 翻成我们这套方程：

```
x'' = -ω²x - 2ζωx'      stiffness = ω²,  dampingRatio ζ = damp / (2√stiffness)
ω = √280 ≈ 16.73        ζ = 1（临界阻尼）
```

所以 `OMEGA` 从 18 改成 **16.734**。之前为了"冲出段看得见"单独给惯性用的 `OMEGA_FLING = 12`
也删掉了 —— COUI 只有一套参数，不再分两档。

ω 变大后同样的初速产生的位移变小（`v/(ω·e)`），惯性那一下的初速区间跟着从 2800~6800
提到 **4000~9500**，保证冲出量还是 25~60dp。

### 118.4 `p` 为什么用 15 而不是 25

COUI 默认 `p = 25`。按它的公式在这个尺寸的屏上模拟（手指每次移动 15px 累加）：

| 手指位移 | p = 25 | p = 15 |
|---|---|---|
| 150px | 内容动 **7dp** | 内容动 **15dp** |
| 300px | 28dp | **41dp** |
| 450px | 54dp | 63dp |

`p = 25` 起手太黏（手指走了 43dp，内容才动 7dp），长列表拉起来像"拉不动"。
`p = 15` 的量级和之前 iOS rubber band 基本一致，但曲线形状是 COUI 的（起手更黏、后段更硬）。

这是个可调参数，想完全贴 COUI 默认手感把 `P_DP` 改回 25 即可，别处不用动。

### 118.5 震动：最轻那一档

```kotlin
val kind = if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
           else HapticFeedbackConstants.CLOCK_TICK
```

`SEGMENT_FREQUENT_TICK`（API 34）是给滑动选择器那种**连续刻点**用的，是系统里最轻最短
的一档；`CLOCK_TICK` 留作老系统兜底。比它重的 `KEYBOARD_TAP` / `VIRTUAL_KEY` 在这个场景
会像误触。

### 118.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='120' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上三页拉到顶/底：起手应该比之前更"黏"一点（COUI 的特性），拉到一定距离后明显变硬；
松手回弹的节奏跟着 280/1.0 走（约 180ms 收敛）。震动应该是很轻的一下。

---

## 第 119 章 惯性回弹"先抖一下"：初速和滚动速度衔接不上

### 119.1 反馈

> 「惯性触底有问题，会先抖一下。还有震感还是比系统触底强很多，刚加震动那个版本是正常的。」

两条，一条是我们的物理，一条是我上一章"想当然"改错了档位。

### 119.2 抖的原因：第一帧位移跳变

第 118 章是给弹簧喂**初速**：

```kotlin
startSpring(dir * speed)   // speed 最大 9500 px/s
```

单看没问题 —— 临界阻尼从「位移 0 + 初速 v」出发，位移曲线是连续的。问题在**它和谁的
连续性对齐**：

```
上一帧   ScrollView 的 fling 还在滚，一帧 30~40px
这一帧   撞到 max，fling 结束（OverScroller 是精确停在边界的，速度已经归零）
         → 我们的弹簧从 0 位移、9500px/s 初速起步
         → 第一帧直接跳 v·dt ≈ 152px
```

152px 对上一帧的 30px —— 画面在 16ms 内多走了 120px，看着就是"先闪一下再弹"。

根子在于 **Android 的 fling 到边界时速度已经是 0**（不像 iOS 是带着速度越界），所以
"用滚动速度当初速"这件事在这条路径上永远会有一个台阶。

### 119.3 改法：两段弹簧，每段都从零速起步

```
第一段  位移 0 → target，初速 0，ω = OMEGA_OUT(22)   约 180ms，自然加速冲出去
第二段  位移 target → 0，初速 0，ω = OMEGA(16.73)    约 180ms，弹回原位
```

位移在两段交界处是连续的（第一段停在 target，第二段从 target 出发），**不存在跳变**。

实现上给弹簧加了个 `springTarget`：

```kotlin
val acc = -w * w * (dispPx - springTarget) - 2f * w * springV
...
if (abs(dispPx - springTarget) < 0.4f && abs(springV) < 40f) {
    if (springTarget != 0f) {       // 冲出段跑完
        springTarget = 0f           // 目标切回 0，接着跑第二段
        springV = 0f
        omega = OMEGA
        postOnAnimation(this)
        return
    }
    ...                              // 收尾
}
```

手指松手那条路径 `springTarget` 恒为 0，行为和之前完全一样。

冲出量改成按 dp 算（`20dp + 速度 × 0.006`，钳 20~60dp），速度只用来决定"冲多远"，
不再直接当初速 —— 台阶的根源就没了。

### 119.4 震动：`SEGMENT_FREQUENT_TICK` 并不是"最轻"

第 118 章我把震动换成了 API 34 的 `SEGMENT_FREQUENT_TICK`，理由是"名字听起来最轻
（滑动选择器的连续刻点）"。现场结论正好相反：

> 震感还是比系统触底强很多，刚加震动那个版本是正常的。

"刚加震动那个版本"就是第 114 章的 `CLOCK_TICK`。所以改回去，并在代码里写清楚这个
坑：**不要在 API 名字上推力度，要在真机上听**。ColorOS 对这两个常量的强度映射和
AOSP 的字面含义并不一致。

### 119.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='121' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上甩到边界：应该是**平滑地冲出去、再平滑地弹回来**，中间不闪；震动回到第 114 章
那个力度。

---

## 第 120 章 惯性回弹全部撤回：只留「手指拖到边界」这一条

### 120.1 三轮尝试，一个问题都没解决

想让"甩到边界"也像 iOS 那样冲出去再弹回（第 115~119 章），三轮都失败了：

| 版本 | 做法 | 现场 |
|---|---|---|
| 第 115 章 | 上一帧滚动量当初速 | 幅度只有 3dp，看不出冲出去 |
| 第 116 章 | 改取惯性速度**峰值**当初速 | 幅度够了，但第一帧位移从 30px 跳到 152px —— **先抖一下** |
| 第 117 章 | 放宽边界判定（`canScrollVertically` 差 1~2px） | 不再偶尔漏弹 |
| 第 118 章 | 换 COUI 的弹簧参数、加大幅度 | 抖动仍在 |
| 第 119 章 | 两段弹簧（0→target→0，都从零速起步） | 不抖了，但**冲出去、停住、再弹回**，中间那顿一下「刹车太诡异」 |

### 120.2 根子在哪

**Android 的 `OverScroller` 是精确停在边界的** —— fling 结束时 `scrollY` 正好等于 max，
那一点速度已经归零。iOS 是带着速度越界，所以它天生就有"继续冲出去"的位移。

我们要"撞上去"，就必须自己造一个速度，而**上一帧的真实位移是 0** ——
任何非零初速都会产生台阶，台阶小了看不出效果，台阶大了就是"抖"。

这条路在当前这套 `ScrollView` 上走不通。

### 120.3 决定：删掉

用户的原话：「还是改回之前最经典的拉伸效果好了，不要回弹了，回弹问题太多。」

于是整个惯性回弹全部移除：

```
删掉  onScrollChanged（撞边界检测）
删掉  flingBounce / startBounce
删掉  flingSpeed 速度包络、lastScrollAt
删掉  springTarget / OMEGA_OUT（两段弹簧）
删掉  maxScrollY / EDGE_SLACK
```

回到最简单的一版：

```
手指拖到边界继续拖  → 阻尼拉伸（iOS rubber band，d = (1 - 1/(a·0.6/L + 1))·L）
松手               → 临界阻尼弹簧滑回去（ω = 18，约 180ms）
甩到边界           → 直接停住，和系统列表一样
```

顺带把第 118 章换成 COUI `parabolaScrollEasing` 的阻尼也撤了 ——
那条曲线起手太黏（`p=25` 时手指走 150px 内容才动 7dp），而且要配合"增量式"写法
改掉整个 `raw` 语义，为了一次没成功的实验不值得留着。现在回到解析式的 iOS rubber band，
`raw` 还是"手指累计位移"，`disp(raw)` 一步到位。

### 120.4 留下来的两样东西

这两条是真修好的，保留：

- **触摸只观察不接管**（第 108 章）：`dispatchTouchEvent` 不拦不伪造事件，
  多指、slop、fling 全交给 ScrollView —— 修掉了 `invalid pointerIndex -1` 崩溃和"刚点就乱跳"。
- **触底轻震**（第 114 章）：`CLOCK_TICK`，拖到边界用劲时震一次，一次手势只响一次。

### 120.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 49 kt → 126 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='122' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：拖到顶/底有拉伸、松手滑回、到头轻震；甩到底就是停住，不再有任何多余动作。

---

## 第 121 章 自定义回弹整份删掉，回到系统的 Stretch Overscroll

### 121.1 要求

> 「顶部底部的回弹跟震动通通取消，只保留最基本的拉伸回弹（Stretch Overscroll）即可。」

第 120 章刚把「惯性回弹」撤掉，但**手指拖到边界**那条自定义拉伸还留着（阻尼 + 弹簧 +
轻震）。这一章把剩下这一半也交回系统 —— 自定义回弹一行不留，震动一起删掉。

### 121.2 删了什么

整份 `BouncyScrollView.kt`（377 行）删除，三页改回普通 `ScrollView`：

```kotlin
internal class HomeScreen(...) : ScrollView(c) {      // 原来是 BouncyScrollView(c)
    init {
        background = Ui.pageBg(c)
        isFillViewport = true
        overScrollMode = OVER_SCROLL_ALWAYS            // 系统拉伸，就这一条
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        Ui.padForSystemBars(this)
```

随着这个类一起消失的：

```
越界量计算（raw / disp / undisp）
临界阻尼弹簧（springV / springing / postOnAnimation 积分）
触摸观察逻辑（dispatchTouchEvent 里读前后 scrollY）
触底轻震（bump / bumpAt / bumped / performHapticFeedback）
```

`check.sh` 从 49 kt / 126 classes 回到 **48 kt / 123 classes**，dex 里
`BouncyScrollView` / `CLOCK_TICK` / `SEGMENT_FREQUENT_TICK` / `bumpAt` 全部 **0 处**。

### 121.3 为什么这次敢用系统拉伸

第 97 章把三页设成 `OVER_SCROLL_NEVER`，理由是「拉伸会露一条窗口底色（浅色白条 /
暗色黑条）」。这个前提**现在不成立了**，两层底色都在：

```
根容器 rt        → Ui.SURFACE        （buildUi 里设的）
三页 ScrollView  → Ui.pageBg(c)      （也是 SURFACE，同一个颜色）
```

系统的 stretch effect 作用在 ScrollView 自己的渲染节点上，背景和内容一起被拉伸，
边缘就算露出来，看到的也是同一个 `SURFACE`。**没有对比就没有条。**

另外第 97 章那条白条的真正来源是「自己算页面 transform 导致的一帧位移差」，早就在
`BackdropBox` 那一版修掉了（见第 97 章）。当时顺手关掉 overscroll 属于"多关一刀"，
现在把这一刀还回去。

### 121.4 现在的行为

```
拖到顶/底继续拖   → 整页被拉伸一点点（系统动画，卡片跟着轻微变形）
松手             → 系统自己弹回（约 200ms）
甩到边界         → 直接停住，没有任何多余动作
到头             → 不震
```

关键是**没有任何我们自己写的动画参与**：拉伸量、回弹曲线、时长、阻尼全是平台行为。
以后再觉得手感不对，能调的只有 `overScrollMode` 这一个开关，不会再出现"改了一处、
另一处又坏"的连锁。

### 121.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| dex 抽查 | `BouncyScrollView` / `CLOCK_TICK` / `SEGMENT_FREQUENT_TICK` / `bumpAt` 均 **0 处**；多指日志 `p1=(` / `pointers=` 仍在 |
| `aapt2 dump badging` | `versionCode='123' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上：三页拖到顶/底有系统拉伸、松手自动弹回、**不震**；甩到边界直接停住；
边缘不该出现白条或黑条（两层底色同色）。底栏磨砂的显隐与对齐不受影响。

---

## 第 122 章 切回来那一下的音频卡顿：我们把还在正常播放的轨掐了

### 122.1 现场（用户报的是「偶现」）

「APP 切到外面再回来，偶现音频卡顿。」给的日志那一段只有一次 PiP，没有真正的后台切换，
所以卡顿没有被抓到 —— 但代码路径上是**无条件**的，只要离开超过 1.5 秒就一定会发生。

`Surface` 重新挂上那一刻（第 108 章之后的写法）：

```kotlin
val gone = surfaceGoneAt
if (gone > 0 && System.currentTimeMillis() - gone > 1500) {
    audio?.reopen("came back after ...ms without a surface")
}
```

`reopen()` 做的事是：

```kotlin
lock.withLock { queue.clear(); rebuild = true; arrival.signalAll() }
// 写线程下一次循环：releaseTrack() → open() → 攒半个缓冲 → play()
```

也就是**把这个还在正常播放的 AudioTrack 当面掐断**：

```
丢掉轨内缓冲    半个缓冲 ≈ 50~100ms
清空队列        最多 96 块 ≈ 2 秒还没写出去的内容，直接跳过
重建 + 预热     再来 46ms 才出声
```

听感就是「切回来音乐卡一下、还跳了一小段」。而这一切是**没有必要的** —— 后台期间
我们一直在写、播放头一直在走，那条轨本来就好的。

### 122.2 改法：先看证据再动手

新增 `headTick()`（每次循环读一次 `playbackHeadPosition`，前进就刷新时间戳），
以及 `onSurfaceBack()`：

```kotlin
val alive = track != null && started && lastHeadAliveAt != 0L &&
            now - lastHeadAliveAt <= HEAD_ALIVE_MS      // 1500ms

if (alive) {
    resetHealthWindow(now)
    reassertOutput(now)          // 重钉扬声器 + setVolume(1f)，无间隙
    return                       // ★ 一个字节都不动
}
reopen(...)                      // 它本来就没声：重建是唯一的办法
```

两条分支对应两种真实情况：

| 后台期间发生了什么 | 播放头 | 处理 |
|---|---|---|
| 对端一直在送，我们一直在放 | 一直在走 | **不动**，只把路由/音量重钉一遍 |
| 对端关了音频模块（`0x10026` 里 `3=0`） | 停了 | `reopen` + 已有的 `0x18028` 让对端重开 |

`reassertOutput()` 是本来给「通话后路由跑偏」写的，正好合用：它只写
`setVolume(1f)` 和 `setPreferredDevice(扬声器)`，没有任何间隙。后台切回来最常见的
残留问题（路由跑到听筒/一条没有输出的通路，播放头照样走但听不见）由它兜住，
不用为此拆轨。

`HEAD_ALIVE_MS = 1500`：正常轨一秒走一秒的帧，后台期间就算对端停流，缓冲里那点
也撑不到 1.5 秒 —— 阈值宽松但不会误判「死了」。

### 122.3 顺手：音频线程提到 AUDIO 优先级

音频线程原来跑在默认优先级（0），和解码器、UI、链路读线程一起排队。而「切回前台」
恰好是解码器最忙的一刻（日志里成串的 `Playback speed 1.30x ... catching up`）。
抢不到 CPU 就写不动，声卡欠载 —— 这也是「偶现」的一部分：只有那一下赶上重负载才响。

```kotlin
Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)   // -16
```

这条线程的全部工作就是按时把 PCM 交给声卡，给高优先级没有副作用。

### 122.4 另外两处文案

1. **设置页**「互联通道音频提示」下面那行小字删掉（`sub = null`）。
2. **提示弹窗**按用户要求重排：第一句就是动作，最后一句才补「走车机蓝牙一定要关」。

```
建议在车机端设置里关闭「互联通道传输音频」。

CarLife 把音频传到这里再解码播放，多一次编码和传输，音质会比手机直接播放差一档；
关掉之后声音由手机自己输出，投屏画面不受影响。

如果想让声音走车机蓝牙，这一项一定要关。
```

### 122.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| dex 抽查 | `Back in the foreground (` / `the output had stopped (head ` 各 1 处；旧小字「走车机蓝牙时请关掉互联通道传输音频」**0 处**；新文案两段各 1 处 |
| `aapt2 dump badging` | `versionCode='124' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上切出去 30 秒再回来，日志应该是这一行（而不是 `Re-opening the audio output`）：

```
I/AUD: Back in the foreground (came back after 31204ms without a surface): the output is
       still running (its head moved 40ms ago), so the AudioTrack is left alone ...
```

只有在后台期间播放头真的停了，才会看到 `the output had stopped (head idle for …ms)`。

---

## 第 123 章 音频处理整份删掉：本应用只搬画面，不碰声音

### 123.1 要求

> 「去掉所有音频处理代码，去掉设置页中的互联通道音频提示，改成强制提醒，也就是说用户一定要关掉
> 互联通道传输音频，不然就没声音，没有不再提醒的选项。车联小屏不处理任何音频数据，只检查是否有
> 音频数据到达。同步去掉调试页面音频相关内容，整个项目的音频处理相关部分都去掉。」

一句话：**这个应用不该有音频**。前面几轮一直在修音频（通话静默、后台重开、看门狗重建、
混音限幅……），修的都是自己造出来的问题 —— 而只要 CarLife 那边开着「互联通道传输音频」，
声音本来就会被搬到这条链路上，再在应用里放一遍只会更难听、更容易坏。

### 123.2 删掉的东西

六个文件整份删除，共 **3 825 行**：

| 文件 | 行数 | 原职责 |
|---|---|---|
| `CarlifeAudio.kt` | 1 783 | MEDIA 通道 PCM → AudioTrack（通话静默、看门狗、路由钉桩、焦点） |
| `NavMix.kt` | 292 | 导航播报在应用层混进音乐那条流 |
| `NavAudio.kt` | 226 | TTS 通道 → 独立播报轨 |
| `PcmProbe.kt` | 158 | PCM 统计（静音 / 正常 / 密文判定） |
| `Resample.kt` | 148 | 播报重采样（16k 单声道 → 48k 双声道） |
| `TtsStat.kt` | 218 | TTS 载荷取证（定长/变长、帧头） |

`DbgActivity` 里连带清掉的：

```
autoWarnTunnelAudio 以外的全部音频入口：onMedia/onTts 的解码与解密、sniffPcm（明文/密文投票）、
MEDIA/TTS 的一整套状态字段（pcmMode / pcmFrames / ttsBlocks / ttsStat / navMuted …）、
投屏页调试栏的「测音」「要焦点」「播报:开」三个按钮、HUD 里的音频与播报两块、
telemetry() 里的 TTS 通道诊断、resetStream() 里的音频复位、surfaceCreated 里的
audio.onSurfaceBack()
```

`CarlifePlusLink` 里的 `askMdModulesOn()`（回前台补 `0x18028` 让对端重开音频模块）也删了 ——
它存在的唯一理由是「我们要继续放音频」，现在反而**不该**把音频模块要回来：留着它只会让
对端持续往这条通道送没人播的 PCM。

`Prefs` 的 `hideAudioHint()` / `setHideAudioHint()`、设置页的「互联通道音频提示」整行、
`SettingsScreen.Actions.onAudioHint` 一并删除。

规模：`check.sh` **48 kt → 123 classes** 变成 **42 kt → 111 classes**；
包体从 1 385 789 B 降到 **1 365 309 B**。

### 123.3 留下的只有一个计数器

```kotlin
/** MEDIA 通道收到的音频字节数。不解码、不重采样、不混音、不播放，连内容都不看。 */
@Volatile private var mediaAudioBytes = 0L
@Volatile private var ttsAudioBytes = 0L

private fun onMedia(f: CarlifeFrame) {
    mediaAudioBytes += f.body.size          // 就这一行
}
```

判据从 `audio.bytesIn()` 换成 `mediaAudioBytes`，阈值仍是 64KB（16kHz 单声道 16bit ≈ 32KB/s，
「连续来了两秒」才算数，一声提示音不会误触）。

### 123.4 提醒改成强制的

没有「不再提醒」，只有「知道了」；而且**每一轮连接都会重新判**（`resetStream` 里
`saidAudioWarn = false`）—— 不提醒等于让用户一直没声音：

```
标题  请关闭互联通道传输音频
正文  车机的音频正在通过 CarLife 传过来，而本应用只投屏画面、不处理任何音频，
      所以现在是没有声音的。

      请到车机端设置里关闭「互联通道传输音频」，声音就会回到车机自己输出。

      如果想让声音走车机蓝牙，这一项一定要关。
按钮  知道了
```

### 123.5 测试也一起瘦身

`SelfTest` 里删掉 11 个纯音频用例（音频参数解析、PCM 体检 ×5、TTS 取证、重采样、
混音 ×3）与 `[9] [13] [19] [20] [21] [22] [23]` 七个分节：
**416 通过 → 333 通过 / 0 失败**。`build-test.sh` 的 `LOGIC` 数组同步去掉那五个类。

### 123.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 42 kt → **111 classes**，OK |
| `build-test.sh` | **333 通过 / 0 失败** |
| dex 抽查 | `CarlifeAudio` / `NavMix` / `PcmProbe` / `TtsStat` / `测音` / `要焦点` / `播报:开` / `互联通道音频提示` 全部 **0 处**；`请关闭互联通道传输音频` 1 处 |
| `aapt2 dump badging` | `versionCode='125' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,365,309 字节） |

> dex 里还能搜到 `AudioTrack` 字样 —— 那是 **media3/ExoPlayer 自带的音频渲染器类名**，
> 我们只是用它解视频。没有实例化、没有 `setAudioAttributes`，也不会去写声卡。

真机上要确认的就一件事：**投屏画面正常、声音完全由车机/手机自己出**。
第一次检测到互联通道在搬音频时会弹一次「请关闭互联通道传输音频」，关掉那一项之后
应该不再弹（因为不再有音频到达）。

---

## 第 124 章 提醒文案、手动连接那一闪、两行设置搬家

### 124.1 提醒文案：路径要能照着走

```
车机的音频正在通过 CarLife 传过来，而本应用只投屏画面、不处理任何音频，所以现在是没有声音的。

请到设置里找到「声音与小布助手」，关闭「互联通道传输音频」，然后重新连接。
```

上一版写的是「到车机端设置里关闭」，用户看到的是手机上的应用，不知道「车机端设置」在哪一层。
现在直接给路径：**设置 →「声音与小布助手」→「互联通道传输音频」**，并补上「然后重新连接」——
关掉之后这条通道本来就没数据了，但重连一次能让状态干净。

原来最后那句「如果想让声音走车机蓝牙，这一项一定要关」删掉了：那一句是「顺便提醒」，
和这条提示的主旨（你现在没声音）不是一件事，混在一起只会让人抓不住重点。

### 124.2 手动连接点「开始连接」，首页闪一下

`resetStream()` 的结尾原来是无条件把解码器重新挂上去：

```kotlin
// 解码器刚被停掉，Surface 还在 —— 必须重新挂上去，否则画面永远停住
if (sv != null && s != null && s.isValid) { startDecoder(sv.holder) }
```

问题在于**首页也能走到这里**（点「开始连接」→ `startConnect()` → `resetStream()`）。
首页的投屏层是 `GONE`，但那块 `SurfaceView` 的 `holder.surface` 仍然是 valid 的 ——
于是 ExoPlayer / MediaCodec 被接到一块「父容器不可见」的 Surface 上，框架照样给它分一块
缓冲区，而 SurfaceView 是**把窗口挖个洞贴上去**的，那一瞬间首页就会闪一下。

手动连接最容易看到：这条路上不会立刻跳到 Car+ 界面把这一下盖住（OPLUS 模式 500ms 后就把
车机端叫到前台了）。改法是加一道门：

```kotlin
if (page == PAGE_CAST) { …startDecoder(sv.holder)… }
```

投屏页本来就有 `surfaceCreated` / `ensureCastVideo()` 负责起解码器 —— 那里才是该起的地方。
`rebuildSurface()` 里早就有同样的注释（「首页/设置页的投屏层是 GONE，在那里重建 Surface
没有意义」），这次只是把同一条规矩补到 resetStream。

### 124.3 两行设置搬家

```
首页 屏 幕：投屏画面 / 手机屏幕 / 屏幕方向      ← 屏幕方向挪进来
设置 投 屏：连接模式 / 解码方式 / 画面适配 / 画中画   ← 画面适配挪进来
```

首页原来有一组「投 屏」，只剩「屏幕方向」和「画面适配」两行。把它们分开的判断很简单：
**屏幕方向决定「向对端报哪个方向的宽高」，和分辨率是同一件事**，所以跟「投屏画面 / 手机屏幕」
放一组；**画面适配是「画面怎么摆进这块屏」**，属于本机呈现细节，和解码方式同类，放设置页。
于是首页那一组整组撤掉，一行空卡片也不留。

接线跟着搬：`HomeScreen.Actions.onPickFit` 删掉，`SettingsScreen.Actions` 新增
`onPickFit`，`DbgActivity` 两个匿名对象各改一处，`pickFit()` 本体没动。

### 124.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 42 kt → 111 classes，OK |
| `build-test.sh` | **333 通过 / 0 失败** |
| dex 抽查 | `声音与小布助手` / `然后重新连接` 各 1 处；旧末句「如果想让声音走车机蓝牙，这一项一定要关。」**0 处** |
| `aapt2 dump badging` | `versionCode='126' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,365,309 字节） |

真机上三件事：① 手动连接点「开始连接」，首页不该再闪；② 首页「屏 幕」是三行，
设置页「投 屏」是四行，两处都能正常弹候选；③ 音频提示的文案能照着走到那个开关。

---

## 第 125 章 音频回来了，但只给局域网用；本机自连仍然强制关

### 125.1 为什么要恢复

> 「还是恢复音频处理代码，在局域网内其他设备连接时需要用到。相应调试模式代码也恢复。
> 但本机自己连自己的话还是强制切换。」

前两章把音频整份删掉了，理由是「本机自连时音频本来就在这台机器里，再解一遍纯属多余」。
这个理由只在**本机自连**时成立。换成局域网（手动连接另一台开着车联的手机）就反过来了：
声音从对端过来，这台机器不发声 —— 不在这里解码播放，就真的没有声音。

所以不是「恢复 / 不恢复」，而是**按连的是谁分流**。

### 125.2 判据用实际地址，不看设置里的模式

```kotlin
/** 当前连上的对端是不是本机自己（回环地址）。一条都没连上时按本机处理。 */
fun peerIsLocal(): Boolean   // CarlifePlusLink

private fun audioPlayback(): Boolean = link?.peerIsLocal() == false   // DbgActivity
```

不看 `Prefs.connMode()` 的原因：手动连接在「对端还没起来」时会先扫回环，那时候也是
**本机自连**，同样不该放音频。模式说的是「怎么找」，地址才是「连到了谁」。

两个入口各加一句：

```kotlin
private fun onMedia(f: CarlifeFrame) {
    if (!audioPlayback()) { mediaAudioBytes += f.body.size; return }   // 本机自连：只计数
    …原来的解码 + feed…
}

private fun onTts(f: CarlifeFrame) {
    if (!audioPlayback()) { ttsAudioBytes += body.size; return }
    …原来的播报…
}
```

本机自连时 `AudioTrack` 根本不会被建起来 —— 写线程是「有 PCM 才建轨」，而我们一块都不喂。

### 125.3 强制提醒（只在本机自连时弹）

```
标题  请关闭互联通道传输音频
正文  车机的音频正在通过 CarLife 传过来，而本应用只投屏画面、不处理任何音频，
      所以现在是没有声音的。

      请到设置里找到「声音与小布助手」，关闭「互联通道传输音频」，然后重新连接。
按钮  知道了                       ← 只有一个，没有「不再提醒」
```

`resetStream()` 里把 `saidAudioWarn` / `mediaAudioBytes` / `ttsAudioBytes` 一起清零 ——
**每轮连接重新判**，不提醒等于让用户一直没声音。局域网对端则直接跳过这条提醒
（那边音频是我们自己放的，没什么要说的）。

### 125.4 恢复的代码与「补回来的几块」

六个文件从版本库回到工作区（`CarlifeAudio` 1112 行 / `NavMix` 360 / `TtsStat` 246 /
`NavAudio` 224 / `PcmProbe` 181 / `Resample` 89），调试界面（测音 / 要焦点 / 播报开关、
HUD 的音频与播报两块、`telemetry()` 的 TTS 诊断）随 `DbgActivity` 一起恢复；
`CarlifePlusLink.askMdModulesOn()`（回前台补 `0x18028` 让对端重开音频模块）也补回来了 ——
局域网连接时它是「切后台回来没声音」的解药。

版本库里的音频类停在更早的一版，缺了后来那几轮真机修出来的东西，这次一并补上：

| 补回来的 | 作用 |
|---|---|
| `modeTick()` 每 120ms 轮询 `AudioManager.mode` | 通话边沿不能挂在 3 秒一次的体检上（挂断后哑 1.5~3 秒的真凶） |
| `CALL_GHOST_MS=1200` | 通知音 / 语音提示 / 切回前台都会短暂报 `IN_CALL`，先按住再决定，别一看见就拆轨 |
| `enterCall` / `leaveCall` + `CALL_SETTLE_MS=400` | 进通话立刻还轨，挂断静默 400ms 再建新轨（早建会继承通话那份 43% 的策略） |
| `outputHealthTick()` | 2 秒窗口、分母用墙钟：声卡只按 <70% 消费就重建，通话后再放宽等待重试 |
| `headBase` / `headTick` / `onSurfaceBack()` | 播放头跨轨单调；切回前台先看播放头还在不在走，活着就只重钉设备不拆轨 |
| `setThreadPriority(THREAD_PRIORITY_AUDIO)` | 切回前台解码器追时间轴那一下最容易饿死音频线程 |

### 125.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **123 classes**，OK |
| `build-test.sh` | **416 通过 / 0 失败**（音频用例随自测一起恢复） |
| dex 抽查 | `测音` 3 处、`Call flicker` / `Back in the foreground` / `请关闭互联通道传输音频` / `声音与小布助手` 各 1 处 |
| `aapt2 dump badging` | `versionCode='127' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上分两种情况：

1. **本机自连**（OPPO、一加、真我）—— 声音仍由车机/手机自己出；互联通道在搬音频时弹
   「请关闭互联通道传输音频」，关掉后不再弹。
2. **局域网连另一台设备**（手动连接）—— 声音由本应用解码播放；日志里会出现
   `AudioTrack opened: …`，`audioPlayback()` 分支走的是解码路径。切后台再回来应看到
   `Back in the foreground (…): the output is still running…`。

---

## 第 126 章 音频卡顿与花屏：两个都是「抖动缓冲太浅」同一种病

### 126.1 现场

设备 OPPO OPD2409 / Android 16，debug=on，Media3，声明 3392×2400、对端实发 1920×1358。
日志里两条独立的时间线，但根子是同一件事。

**音频**（`/AUD`）：

```
13:28:04  ... blocks 14422 ... dropped 278
13:28:09  ... blocks 14662 ... dropped 278
13:29:05  ... underruns 1                    ← 声卡在这之前空了一下
13:29:09  W The output cannot keep up with real time
          (it only consumed 67% of real time, dropped 52 queued blocks): rebuilding the AudioTrack
13:29:22  W The output cannot keep up with real time
          (it fell behind, dropped 48 queued blocks): rebuilding the AudioTrack
```

读法：

| 现象 | 含义 |
|---|---|
| `dropped` 每 10 秒涨 48~52 块（一块 ≈ 21ms → **一次丢掉约 1 秒**） | 队列顶满，`queue.pollFirst()` 把最旧的整段扔掉 |
| `underruns 1` | 声卡缓冲被吃空过一次 |
| 13 秒内两次 `rebuilding the AudioTrack` | 每次重建 = 一次可听见的空白 + 跳过一段 |

**视频**（`/M3`）：

```
dropped 115 → 151 → 169 → 176        每 20 秒涨约 25 帧，一直在丢
IDR #95 … #118                        间隔 3.2~4.8 秒
Playback speed 1.16x ~ 1.33x          长期在追
cut 41519ms over 30 stalls → 50033ms over 45 stalls
```

### 126.2 音频：两个缓冲都太浅，加一个误判

```
队列：96 块 ≈ 2.0 秒   （CarlifeAudio.MAX_QUEUE）
声卡：2 × minBuffer ≈ 120ms
```

Wi-Fi 一次突发就灌进来 50 多块，2 秒的队列立刻顶满 → 丢最旧 → **一次丢一秒**，
听感就是「隔一会儿卡一下」。声卡那 120ms 更浅，写线程被调度打断一下（系统正在解
1920×1358 的视频）就欠载 —— 日志里那次 `underruns 1` 紧接着就是「只走了 67%」。

更要命的是看门狗把「丢块」当成了故障证据：

```kotlin
if (!slow && dDrop < HEALTH_DROP_BLOCKS) return      // 丢 ≥8 块也触发重建
```

丢块是**我们自己的缓冲策略**，它不说明这条轨坏了。于是每次 Wi-Fi 突发 → 丢 48 块 →
看门狗重建一次 → 又一次空白。13:29:22 那条日志里 `it fell behind` 其实是瞎写的：
播放头一直跟着实时走，只是我们丢了自己的块。

**改法**

```
MAX_QUEUE    96 → 144     （2 秒 → 3 秒，吸收更大的突发）
声卡缓冲     2×min → 3×min（120ms → 约 180ms，吸收写线程的瞬时停顿）
看门狗      去掉「丢块」触发；且要**连续两个窗口**播放头都跟不上才重建
             （单个窗口偶尔慢一下很正常，误判一次就是一次听得见的空白）
```

### 126.3 视频花屏：丢一帧 P 帧，花到下一张 IDR

```
staging 上限：STAGING_READY = 8 帧 ≈ 270ms @30fps
SampleQueue ：MAX_BACKLOG  = 3 帧
```

`dropped` 一直涨，说明一直在丢。而这张流是**P 帧链**：丢一帧，后面所有帧的参考都错了，
硬件解码器会把错的地方画成花块 —— **直到下一张 IDR**，也就是最长 4 秒。

所以「花屏」不是解码器坏了，是我们自己把参考帧丢了。丢的原因是缓冲只有 270ms，
对端一突发就溢出。

**改法**

```
STAGING_READY  8 → 30    （≈1 秒的抖动缓冲）
MAX_BACKLOG    3 → 8     （≈266ms 的队列）
```

要说明一点：`STAGING_READY` **不是延迟**。pump 只往 SampleQueue 搬到 `MAX_BACKLOG` 为止，
staging 里多出来的部分只是「还没轮到搬」，它唯一的作用是吸收突发。真正抬高延迟的是
`MAX_BACKLOG`（3 → 8 帧，约 +166ms）；但花屏的代价远大于这点延迟，而且
SpeedTrim 会把积压吃掉（它就是为此存在的）。

### 126.4 新增：调试模式下的「本机音频」开关

需求是「打开调试模式的话，也允许本地设备通过车联小屏出声」。

投屏页调试栏加了一颗按钮 `本机音频:关 / 本机音频:开`（默认关），存 `Prefs.localAudio()`：

```kotlin
private fun audioPlayback(): Boolean =
    prefs?.localAudio() == true || link?.peerIsLocal() == false
```

打开之后本机自连也走解码播放，那条「请关闭互联通道传输音频」的强制提醒随之不再弹
（它判的就是 `audioPlayback()`）。日志锚点：

```
W/DBG: Local audio playback forced ON (debug): this device's own CarLife audio will be decoded
       and played here, and the tunnel-audio reminder is suppressed
```

### 126.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| dex 抽查 | `本机音频` 4 处、`localAudio` / `waiting for one more window` / `Local audio playback forced ON` 各 1 处 |
| `aapt2 dump badging` | `versionCode='128' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上要看的：

1. `AUD` 行里的 `dropped` 应该**不再持续增长**（突发时偶尔涨一点是正常的）；不该再出现
   `rebuilding the AudioTrack`（除非通话之后）。
2. `M3` 行里的 `dropped` 增长速度应明显变慢；花屏出现的频次和持续时间跟着下降。
3. 调试栏点「本机音频:开」后再连本机，`AUD` 会打出 `AudioTrack opened: …` 并且真的出声。

---

## 第 127 章 默认解码换回本地；日志默认一直记

### 127.1 花屏跟解码方式无关，那就选跟手的那个

上一章的日志把花屏的产地钉死了：**我们自己丢了一帧 P 帧**，参考链断到下一张 IDR
（3.2~4.8 秒）。换解码引擎不在这条因果链上 —— 本地解码和 media3 都会丢、都会花，
差别只是丢的时机。

当初把默认换成 media3，理由是「它有时间轴和渲染器排队，对残帧温和」。而 media3 的代价
在日志里是明摆着的：

```
Playback speed 1.16x ~ 1.33x        长期在追
cut 41519ms over 30 stalls → 50033ms over 45 stalls
```

它永远在「追上实时」的路上 —— 操作起来就是慢半拍。本地解码是解完立刻
`releaseOutputBuffer` 上屏：没有队列、没有追赶、没有抹平。

```kotlin
fun decoder(): Int =
    if (sp.getInt("decoder", DECODER_LOCAL) == DECODER_M3) DECODER_M3 else DECODER_LOCAL
```

media3 留在设置里（`本地解码 / Media3解码`），给「画面更顺、能容忍一点延迟」的场景。
**已经手工存过 media3 的那台设备不受影响**（存的键还在，仍按用户的选择走）。

### 127.2 日志：默认一直记，界面按需开

> 「如果日志开销不大的话，就算不打开调试模式，默认也打开日志记录，可运行日志界面关闭。」

开销确实不大，所以默认打开：

```
落盘   后台线程、每秒批量刷一次（不在 socket 读线程上做 I/O）
体积   单文件 1MB 上限，一次连接一个文件，磁盘上最多留 5 个
内存   定长环形缓冲 + 落盘队列限 400 行
```

改动就三处：

| 位置 | 原来 | 现在 |
|---|---|---|
| `AppLog.record` | `false` | **`true`** |
| `DbgApp.onCreate` | `setRecord(Prefs.debugOf(this))` | `setRecord(true)` |
| `DbgActivity.setDebugMode` | 跟着开关改闸门 | **不再动闸门** |

调试开关从此只决定「界面上显示多少东西」（HUD / 投屏页调试栏 / 那条胶囊提示），
记录本身一直在跑。运行日志面板照旧从「设置 → 运行日志」或投屏页调试栏打开、关掉
只是把面板收起来，不影响记录 —— 也正是这样才敢让用户平时不开调试。

好处很直接：**「平时不记录、出问题才想开」这条最容易丢现场的路被堵掉了。**
用户第二天来一句「昨天卡了一下」，日志还在磁盘上，导出就能看。

### 127.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='129' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,385,789 字节） |

真机上要看的：

1. 调试模式**关着**的时候连着用一会儿，再打开「设置 → 运行日志」——里面应该有刚才的记录
   （改之前是空的）。
2. 日志行里 `decoder=` 默认应该是 `本地解码`；设置页「解码方式」也显示本地解码。
3. 投屏页操作的手感应该比上一版跟手（没有 media3 那层追赶）。

---

## 第 128 章 声音慢两三秒：队列不能只靠「堆满再丢」

### 128.1 现场

14:09~14:11 的日志里，音频只剩两种行：

```
AUD: ... blocks 14422 ... dropped 278 ... underruns 1
AUD: ... blocks 14662 ... dropped 300 ...       ← 10 秒涨 22 块
播放头 head 一直在走，没有 rebuild
```

`underruns` 不再涨了（第 126 章的缓冲加深起了作用，卡顿频次下来了），但用户的主诉
换成了**延迟**：「声音延迟很大」。这两个数字其实是同一件事的两面：

| 现象 | 含义 |
|---|---|
| `dropped` 以 2~3 块/秒稳定上涨 | 队列**长期顶在上限**，因为 `push` 只在溢出时丢最旧 |
| 队列上限 144 块 × 21ms | **≈ 2.9 秒延迟**，用户听到的就是这个 |

对端送音频的速率比这条 44.1k 的轨快约 5%（它按自己那套时钟推流）。差出来的部分以前
只有一个去处：堆到队列上限、被 `pollFirst()` 丢掉一块。于是队列永远满、延迟永远等于
队列上限，还每隔一会儿「咔」一下。

**把队列做小是错的**：Wi-Fi 一突发还是溢出，卡顿立刻回来。真正的解法是让它**自己排出去**。

### 128.2 自适应排水：多出来的用一点点变速播掉

```kotlin
private fun tuneTempo(now: Long) {
    val ms = queuedMs()
    if (ms > LATENCY_HARD_MS) { …硬丢到目标… ; return }        // 兜底
    val want = when {
        ms > TARGET_MS + 500 -> 1.10f
        ms > TARGET_MS + 250 -> 1.06f
        ms > TARGET_MS + 100 -> 1.03f
        ms < TARGET_MS - 20  -> 1.00f
        else -> tempo                                            // 回差，别在阈值上反复切
    }
    tk.playbackParams = PlaybackParams().setSpeed(want)          // Sonic，不变调
}
```

三点说明：

1. **走 `AudioTrack.setPlaybackParams`**（Sonic 时间伸缩，**不变调**）。3%~10% 的加速
   人耳基本听不出，但它每秒能多吃掉 3%~10% 的输入 —— 对端快的那 5% 正好被吃掉，
   延迟会从 2.9 秒慢慢滑回 200ms 附近然后停住，不再堆积。
2. **只在「队列深了」时加速，浅了回原速**，目标附近留 20ms 回差。所以正常状态下
   它就是 1.00x，音高、节奏都不受影响。
3. **有个兜底**：超过 `LATENCY_HARD_MS = 2500` 就硬丢回目标。因为个别 ROM 不支持
   变速（`tempoBroken` 置位后不再尝试），那时候至少不能让延迟无限涨。

队列深度要能算成时间，所以加了 `queuedBytes` 记账（入队加、出队减、丢块减、`queue.clear()`
清零），`queuedMs() = queuedBytes / (rate × bytesPerFrame)`。

### 128.3 顺手把声卡缓冲调回来

第 126 章为了让「写线程被打断一下」不欠载，把设备缓冲从 2×min 提到 3×min。那是
**实打实的 120ms 延迟**，再加上队列目标深度就变成「明显慢半拍」。现在队列那边有自适应
排水兜着，欠载余量交回给队列：

```
设备缓冲   3 × min (≈360ms) → 2 × min (≈240ms)
目标深度   —                → 200ms
```

总延迟从「360 + 2900」压到「240 + 200 ≈ 440ms」，这才是能对上口型的水准。

### 128.4 日志面板：停止记录

> 「日志记录页面没有停止记录的按钮。」

第 127 章把记录改成默认常开后，面板上就没有闸了。加一颗按钮（`panelButton`，
标题随状态在「停止记录 / 开始记录」之间切换）：

```kotlin
AppLog.setRecord(!AppLog.recording())
(v as Button).text = if (AppLog.recording()) "停止记录" else "开始记录"
```

`AppLog.recording()` 是新加的一行 getter。**注意它和调试开关无关**：这颗按钮只控制
记录闸门，调试开关仍然只管界面显示多少东西。每次打开面板都会按当前状态重设一次文字
（在 `showLog()` 里），所以关掉再打开不会显示错。

### 128.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **416 通过 / 0 失败** |
| dex 抽查 | `停止记录` / `开始记录` 各 2 处、`Playback tempo ` / `Queued audio was ` 各 1 处 |
| `aapt2 dump badging` | `versionCode='130' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机要看的：

1. **延迟应该明显变小**：连上后第一分钟可能还有一点（队列在排），之后稳定在 400ms 上下。
   `AUD` 行会出现 `Playback tempo 1.0x -> 1.03x (queued 3xx ms …)`，几分钟后可能回落到 1.0x。
2. `dropped` 应该**基本不涨**了；涨也只在对端突发时涨一点。
3. 日志面板那颗按钮点一下变成「开始记录」、面板停止增长；再点回来继续记。

---

## 第 129 章 播报卡顿：三条独立的毛病叠在一起

### 129.1 现场

17:29~17:30 的日志里，播报（TTS → 混进主轨）这一段是这样的：

```
17:30:14.584  Navigation audio format 16000Hz 1ch 16bit -> resampled to 48000x2 and mixed
17:30:17.894  TTS block could not be decrypted but its level does not look like ciphertext
              (rms 12195): playing it as plaintext PCM instead of leaving a gap
17:30:24.377  W TTS block looks encrypted and cannot be decrypted (1040B, rms 18471), dropped
17:30:24.431  W … rms 18263, dropped
17:30:24.446  W … rms 18431, dropped
   …（连续 8 块，共 256ms）
17:30:24.684  Nav probe: … dropped 0B | mixed 733KB
```

再往上看一行很关键：

```
17:29:26.792  AudioTrack opened: 44100Hz 2ch 16bit
```

主轨是 **44100Hz**，而播报统一搬成 **48000Hz** 再混进去。

### 129.2 三个毛病，各解释一段听感

| # | 毛病 | 听感 |
|---|---|---|
| 1 | `rms >= 16000` 就当密文丢掉 | 一次丢 8 块 = **256ms 静音**，句子中间「断一下」 |
| 2 | 主轨在播报期间还在变速（`tempo 1.06~1.10x`） | 播报被多消费 6~10%，队列见底 → **句子被挖出一道道洞** |
| 3 | 48000→44100 每块各自重采样，相位每块归零 | 每秒四十几次、每次最多一个采样（22µs）的跳变 → **细碎沙沙 + 一顿一顿** |

**第 1 条**最冤：那 8 块的 rms 是 18471 → 18263 → 18431 → 17946 → 17934 → 17598 → 17105 → 16256，
**一路跟着语音包络往下走** —— 这是人声，不是密文。真密文的 rms 稳定在 18918 附近（均匀分布的标准差），
不会跟着句子起伏。

**第 2 条**是第 128 章引入变速排水时没想到的：播报是混在音乐那条轨里的，
而播报数据由对端**按实时**送来（16k 单声道每 32ms 一块）。主轨用 1.1 倍速往外写，
播报就被多消费 10%，几秒内队列见底 —— 每见底一次就是一次「取不到数据」的空洞。

**第 3 条**只有在主轨 ≠ 48000 时才出现，而这台设备恰好是 44100。

### 129.3 改法

**① 判据换成「相不相关」**（`PcmProbe.noiseLike`）：

```
人声 / 音乐   相邻样本几乎连续   E|s[n]-s[n-1]| / rms ≈ 0.1 ~ 0.4
白噪声 / 密文 相邻样本互不相关   ≈ 1.1
```

阈值 0.9。很响的播报块（rms 18471）过了这个判据 → **照播**；真密文仍是噪声 → 丢掉。
日志变成 `TTS block is uncorrelated noise (…)` 和 `… but it is not noise (adjacent samples are still correlated; rms …)`。

**② 播报期间主轨一格都不许变速**（`NavMix.speaking()` + `CarlifeAudio.tuneTempo`）：

```kotlin
if (navMix?.speaking() == true) {
    if (tempo != 1f) { tk.playbackParams = PlaybackParams().setSpeed(1f); tempo = 1f }
    return
}
```

`speaking()` = `queued > 0 || level > 0.001`，把句间停顿也算进去（那时音乐还在让路）。
音乐那点延迟晚几秒再追不吃亏；播报被吃掉 10% 就是听得见的洞。

**③ 重采样带相位延续**（`NavMix.pull`）：

```
之前  每块：Resample.convert(块, 48000 → 44100)    相位每块从 0 开始
现在  每块：按 rsPos + j*step 插值，块尾把小数位留给下一块
```

只有「数据不够这一块」的情况（播报刚起头、或被对端断了一下）才退回从 0 相位重来 ——
那一段本来就听不出连续性。

### 129.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **424 通过 / 0 失败**（新增 8 条：`noiseLike` 六条、44.1k 混音两条） |
| 新增用例 | 很响的正弦不算噪声（且 rms 确实 >16000，旧判据会丢它）/ 随机字节判成噪声 / 全 0 不算 / 太短保守判否 / 空指针不抛 / 44.1k 主轨每块都混进去 / 队列不被越吃越多 |
| `aapt2 dump badging` | `versionCode='131' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：播报应该**连续的、一句说完**，不再一顿一顿；`AUD` 行里出现
`Playback tempo 1.0x -> 1.0x` 这种情况不会再有，而是 `… -> 1.0x: a navigation prompt is being mixed`；
`Nav probe` 里的 `dropped` 应该基本不涨。

---

## 第 130 章 播报还是卡：病根是「一空就把音乐放开」+ 队列贴着 0 起播

### 130.1 上一版的对照实验结论

第 129 章改了三处（噪声判据、播报期禁变速、重采样相位）。这一版日志把三处的效果分得很清楚：

```
17:48:18.751  AudioTrack opened: 48000Hz 2ch        ← 这次主轨就是 48k，相位那条没参与
17:48:31.833  Nav probe: 1 blocks … pending 0B      ← 起播时队列是空的
17:48:34.463  TTS block is uncorrelated noise (rms 18853)   ← 新判据生效，但丢的确实是密文
17:48:36.838  Nav probe: … pending 30720B | mixed 190KB
17:48:43.915  Nav probe: … pending 0B  | mixed 190KB   ← 5 秒里 mixed 一点没涨
```

两条结论：

1. **噪声判据是对的**：被判掉的那些块 `rms 18853 / 18196 / 18503…` 且高度不相关，确实是解不开的密文。
   但它们只是每句 6 块左右，解释不了「一直卡」。
2. **主轨 48k、也没有变速**，所以第 129 章的另外两条这次都没参与 —— 病在别处。

### 130.2 病根：队列贴着 0，一空就把让路放开

对端按 **32ms 一块**送播报（`interval about 32ms`），而我们**来一块就播**：队列深度常年是 0。
主轨一块只有 20ms，所以「这块取完、下一块还没到」是每一块的常态。

而 `mixInto` 开头是这样的：

```kotlin
if (queued <= 0) {
    return release(dst, dstRate, dstCh, frame)   // ← 队列一空就把音乐放回去
}
```

`release()` 按 `RELEASE_MS = 250ms` 把让路收回去。于是每一块播报的间隙里：

```
音乐 0.30 倍（让路） → 间隙里 release 掉一截 → 下一块再花 6ms 淡回来 → 又让路 …
```

幅度每几十毫秒起伏一次，这就是「播报一顿一顿」。**它是老毛病**，第 129 章那三条只是没治到它。

### 130.3 改法两条

**① 短暂没数据 ≠ 播报结束**（`NavMix.mixInto`）

```kotlin
if (queued <= 0) {
    if (level <= 0) return 0
    silentFrames += dstFrames
    if (silentFrames > holdFrames(dstRate)) return release(...)   // 真的 600ms 没数据才放
    applyGain(dst, 0, dstFrames, frame, dstCh, level)             // 否则保持让路
    return 0
}
```

和「句间停顿」共用一条路：连续 `HOLD_MS = 600ms` 没有新数据才算说完。

**② 起播前先攒 64ms**（`NavMix.setPrefillMs`）

```kotlin
if (level <= 0 && queued < prefillBytes) return 0
```

对端送得和播得一样快（32ms/32ms），贴 0 起播就注定每块都见底。攒两块的余量再开口，
这点余量在稳态里会一直留着，挡掉网络抖动。代价是播报晚 64ms 出声。

> 这两条合起来的意思：**让路要稳、起播要有余量**。播报本身是「实时送来的一段流」，
> 我们按块取用，缓冲和迟滞就是它唯一的减震器。

### 130.4 顺带修掉的一个回归

第 129 章的噪声判据写成了 `PcmProbe.noiseLike(body, …)` —— 判的是**信封**（密文），
而不是准备播出去的 `data`。解密成功时 body 仍是密文，「是不是噪声」必然为真，
那些响度稍高的正常播报块就会被成批误杀。改成 `noiseLike(data, data.size)`。

### 130.5 通话挂断后音乐卡顿（用户同批反馈）

> 「通话挂断之后音乐又开始卡顿了，去掉音频处理前的版本明明已经修好了。」

通话那套逻辑（`modeTick` 120ms、`CALL_GHOST_MS`、400ms 静默、看门狗）都在。真正的差异在
**设备缓冲**：第 128 章为降延迟把它从 3×min 退回 2×min —— 而当初改 3×min 正是为了
「写线程被打断一下」的欠载。刚重建的轨（挂断后那条）恰恰是最容易被卡住的时刻。

三处改动：

| 改动 | 作用 |
|---|---|
| 通话结束后 15 秒内新建的轨，缓冲按 `3×min` | 那一段写线程最忙（重建 + 解码追时间轴），先给它余量 |
| 新建的轨 3 秒内不参与变速排水（`tempoFreezeUntil`） | 预热期动 `setPlaybackParams` 等于在 Sonic 还没跑起来时重配一次，听感就是「一顿一顿」 |
| 真观测到 `getUnderrunCount()` 增长 → `bufMul` 永久提到 3 | 见过就加深，不靠猜；日志 `The device ran dry N time(s): raising the output buffer…` |

### 130.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 123 classes，OK |
| `build-test.sh` | **428 通过 / 0 失败**（新增 4 条：短空保持让路、超过 HOLD 才放、起播前只到一块不开口、攒够才开口） |
| dex 抽查 | `raising the output buffer` / `is uncorrelated noise` / `a navigation prompt is being mixed` 各 1 处 |
| `aapt2 dump badging` | `versionCode='132' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：

1. 播报应该**一句说完**，不再一顿一顿；`Nav probe` 里 `pending` 不该再见到底部反复归零。
2. 通话挂断后音乐应该直接连续播放；日志里若出现 `The device ran dry …`，说明这台设备确实偶发欠载，
   缓冲会在下一条轨自动加深（之后不该再出现）。

---

## 第 131 章 三个真问题：播报音质、一闪而过的通话、换格式时被切掉的播报

### 131.1 现场（这一份日志同时含 44.1k 与 48k）

```
18:06:14.560  AudioTrack opened: 44100Hz 2ch, buffer 42432B (min 21216B)   ← 2×min
18:07:01.476  Playback tempo 1.0x -> 1.03x (queued 301ms)
18:07:02.276  W The device ran dry 1 time(s): raising the output buffer to 3x …
18:07:06.044  Nav probe: … pending 9748B | dropped 13KB | mixed 3.7MB
18:08:20.094  Nav probe: … pending 73728B | dropped 109KB                    ← 队列顶满，切掉 0.57s 播报
18:08:20.489  Audio format 48000Hz 2ch
18:08:20.559  AudioTrack opened: 48000Hz 2ch, buffer 69192B (min 23064B)     ← 3×min，上一章的加深生效了
18:09:01.579  I Output looks slow in this window (the head advanced only 61% of real time)
18:09:01.717  I Call flicker (1361ms, now NORMAL): the output was left alone
```

三条线，正好对上用户的三个主诉。

### 131.2 播报音质差：每 32ms 把时间轴掰正一次

用户的原话很关键：**「APP 里面把导航媒体统一调节后导航声音正常，分开后由车联小屏处理音质就差很多。」**
也就是说 16k 的播报源本身是有救的，是我们的处理把它做坏了。

`NavAudio.feed()` 里是这么转的：

```kotlin
Resample.convert(pcm, rate, channels, 48000, 2)      // 每块各转各的
```

播报按 32ms 一块送来，每块都从**相位 0** 开始插值。3 倍升采样下每块的最后一个输入帧
和下一块的第一个输入帧之间，时间轴被「掰正」一次 —— 每秒 31 次，每次差不超过一个采样
（16k 下 62µs）。**周期性**的相位跳变听起来就是一层细碎的沙沙 + 发闷，不是噪声也不是破音，
很难描述，用户就说「音质差很多」。

改法：新增 `Resample.Stream` —— **有状态的**流式重采样。

```
内部保留：交织的输入样本缓冲 + 小数读位置 pos + 最后 3 帧历史
每次 convert：把新块接在缓冲后面，从 pos 继续往后取，取完把已消费的裁掉、pos 扣掉对应整数
插值：Catmull-Rom 三次（用前后各一个采样定斜率）
```

线性插值在 3 倍升采样时高频掉得厉害、还会留下镜像；Catmull-Rom 便宜得多又明显好一档。
自测直接把「分块转」和「一次性转」对比：**帧数一致、逐点最大差 0** —— 说明分块已经和
「整段一次转完」等价。

### 131.3 通话「一闪而过」之后音乐卡：策略不解除

日志里没有真正的通话，只有一段 1361ms 的 `Call flicker`。用户说的「挂断后卡顿」就是它：

```
18:09:01.579  Output looks slow in this window (the head advanced only 61% of real time)
18:09:01.717  Call flicker (1361ms, now NORMAL): the output was left alone
```

系统的通话策略把这条媒体流按住（**只按 61% 的速率放**），而「闪一下又回 NORMAL」**不会**
把那个策略解掉 —— 这正是 `CALL_GHOST_MS` 那个「别一看见就拆轨」的设计带来的副作用：
我们没拆轨，于是这条被按住的轨就一直慢下去，队列越积越多，最后只能丢块（卡顿）。

改法：记下 `lastCallModeAt`（**抖动也算**），只要最近 15 秒里系统说过「在通话」，
看门狗看到播放头跟不上就**立刻重建**，不再等第二个窗口、也不看冷却时间：

```kotlin
val postCall = lastCallModeAt != 0L && now - lastCallModeAt < 15000
if (!postCall && ++slowWindows < 2) { …再等一个窗口… }
if (!postCall && now - lastHealthRebuildAt < HEALTH_COOLDOWN_MS) return
```

「等第二个窗口」这条去抖是为「写线程偶尔被打断」准备的，而通话策略是**持续**的按住，
等下去只会多卡 2 秒。

### 131.4 换格式时把播报整段切掉

```
18:08:20.094  Nav probe: … pending 73728B | dropped 109KB
```

`pending 73728B` 正好顶在 `CAP_BYTES`（400ms）上。主轨从 44.1k 换成 48k 那一下混音停了
一秒左右，播报还在按 32ms 一块进来，400ms 的容量立刻爆掉，**丢掉最旧的 109KB ≈ 0.57 秒播报**。

队列上限抬到 **1200ms**。瞬时停顿能兜住；真要是长时间不混音，丢的也是整整一大段，
不会像 400ms 那样「每满一次就切掉一截」。

### 131.5 关于「车联小屏混合后再播报」

本来就是这个结构：播报解出来后在应用层混进主轨（避免系统多一条流引起的路由/音量策略问题）。
真正的问题不在「谁来混」，而在**混之前那次重采样**——见 131.2。修好之后，
播报走的是「16k 源 → 连续相位 Catmull-Rom 升到 48k → 与音乐 duck 混音」，
音质应该和手机自己混的接近了。

### 131.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **124 classes**（新增 `Resample$Stream`） |
| `build-test.sh` | **432 通过 / 0 失败**（新增 4 条：分块与一次性帧数一致、×3、波形逐点一致、跨块无台阶） |
| dex 抽查 | `Resample$Stream` 被 R8 改名属正常；`Call flicker` 仍在 |
| `aapt2 dump badging` | `versionCode='133' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上要听的：

1. 播报的**音质**：不该再有那层沙沙/发闷；和手机自己混的差距应该很小了。
2. 通话一闪而过之后，音乐应在 2~3 秒内恢复连续（日志会出现
   `Post-call output still cannot keep up … building the AudioTrack again`）。
3. 主轨换格式那一下，播报不该出现「少了一整句」。

---

## 第 132 章 组件不肯收尾就由我们收；秒挂断的通话把流按住了

### 132.1 「组件未正确断开，之后连不上」——能处理，但只能到这一步

现场（18:51 那次）：

```
18:51:53.987  Connecting CarLife+ -> 127.0.0.1 (round 1)
18:51:55.392  Nothing listens on 7240 yet: Car+ has not started its CarLife service …
18:51:58.900  Round 1: nothing answers on the CarLife ports (attempt 8) — opening Car+
18:52:00.303  CMD port not up yet, still waiting (attempt 10)
18:52:04.359  Nothing listens on 7240 yet …
```

也就是：上一轮我们半关、等对端 EOF，它不回（`peer EOF 0/7`），于是它自己认为「还连着」，
不再重新监听那七个端口。之后无论怎么重连都等不到人。

**这属于谁的责任**：会话收尾一半是我们的（半关 + 等 EOF 那套我们做完了），另一半是
组件的 —— 端口是它 bind 的、状态机是它的来收。我们改不动它的代码，但**可以把它杀掉**：
`ActivityManager.killBackgroundProcesses("com.oplus.ocar")` 是**普通权限**
（`KILL_BACKGROUND_PROCESSES`），只能杀后台进程 —— 调用时它正好在后台。杀完下一轮
`launch()` 拉起的就是一个干净进程，会重新走「建七通道」。

三处接上：

| 位置 | 触发 | 动作 |
|---|---|---|
| `CarlifePlusLink.disconnect()` | 半关之后 `EOF < half` | 记一条 warn，然后强杀 |
| `DbgActivity.onNeedCarPlus()` | 第 25 次还没人监听（约 20 秒） | 强杀，再拉起 |
| `CarPlusLauncher.attach()` | 应用启动 | 存一份 application context（强杀不需要界面） |

这是应用能对别的 App 做的极限；再往下要 root。**如果强杀之后它还起不来**，那就只能是
组件自身坏了（或者用户在 Car+ 里手动点过「断开」需要重新进界面），日志里会有
`Killed the Car+ background process (…)` 一行可以确认到底有没有执行。

### 132.2 秒挂断之后卡顿：通话策略不随 NORMAL 解除

18:53:57 那次通话只持续了 1.8 秒：

```
18:53:57.513 W Audio mode changed: IN_CALL
18:53:57.636 W Audio mode changed: NORMAL
18:53:57.765 I Call flicker (1865ms, now NORMAL): the output was left alone
18:53:59.630 W Post-call output still cannot keep up (it only consumed 37% of real time, dropped 124 blocks)
18:54:01.647 W Post-call output still cannot keep up (it only consumed 25% of real time)
18:54:03.850 W The output cannot keep up (it only consumed 1% of real time): rebuilding
```

「久一点挂断就正常」是因为长通话走 `enterCall`/`leaveCall` 那条路，**轨被重建了**；
而秒挂断落在 `CALL_GHOST_MS` 窗口里，我们只打了个 `Call flicker`、轨留着 ——
那条轨已经被系统按到 37%/25%/1%，留着就是一直卡。

四处改：

1. **通话可能还在进行时不重建**（`callPendingAt != 0` 直接返回）—— 幽灵窗口里输出变慢是
   正常的，重建等于白拆一条，只会多一次空白。
2. **通话擦过的窗口用 1 秒观察窗**（正常是 2 秒）：策略是持续的按住，早点看出来。
3. **重建梯度拉长**：`400 → 2400 → 4400ms`，最多 4 次。系统的策略要过几秒才解除，
   连着重建只会多几次空白。
4. **抖动时先把路由和音量重钉一遍**（`reassertOutput`）：通话那一小会儿系统可能已经把
   这条流挪到听筒或一条没有输出的通路上 —— 播放头照走、没人听得见。这一步没有间隙，
   能救的情况就不用拆轨。

### 132.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 124 classes，OK |
| `build-test.sh` | **432 通过 / 0 失败**（`CarPlusLauncher` 加进自测编译清单 —— 链路里调它了） |
| 权限 | 清单里多了 `KILL_BACKGROUND_PROCESSES`（普通权限，安装即授予） |
| `aapt2 dump badging` | `versionCode='134' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上：

1. 「退出 / 断开」之后立刻再连：应该能自己起来（日志里 `Killed the Car+ background process`）。
2. 打一下秒挂断（响一声就挂）：音乐应在 1~3 秒内恢复连续，日志会看到
   `Post-call output still cannot keep up … going quiet for 2400ms`。

---

## 第 133 章 通话期间写线程被 write() 卡死 —— 那套 120ms 轮询根本没跑

### 133.1 现场

19:29 那次通话，日志把因果摆得很直：

```
19:29:07.357  Audio mode changed: IN_CALL
19:29:07.357  Audio mode says in call: holding the output for 1200ms before tearing it down
19:29:08.523  Audio health: … | mode IN_CALL | nav mixed 332KB        ← 写线程还在跑
19:29:09.638  Audio mode changed: NORMAL
19:29:10.094  Call flicker (2954ms, now NORMAL)                        ← 2.9 秒了还没 enterCall！
19:29:10.194  W Queued audio was 3072ms behind the picture: dropped 135 blocks
19:29:12.444  W Post-call output still cannot keep up (33%) … attempt 2 of 4
19:29:14.869  W Post-call output still cannot keep up (1%)  … attempt 3 of 4
```

两处矛盾一眼可见：

1. **明明按住 1200ms 就该 `enterCall` 拆轨，实际等了 2954ms 还在 `Call flicker`。**
2. **通话这 2.9 秒里队列堆到 3072ms 上限**，于是挂断瞬间丢掉 135 块 = 近 3 秒的旧音频。

### 133.2 原因：`write()` 阻塞，`modeTick` 一次都没跑到

`modeTick()` 挂在音频写线程的主循环里。而通话期间**系统会把这条媒体流暂停**：
`AudioTrack.write()` 是阻塞模式，缓冲填满之后它就一直卡在那儿不动 —— 主循环整段停住，
`modeTick` 自然一次也没跑到。

于是这一整套保护全部失效：

```
setCallPendingAt ← 最后一次成功轮询（07.357）
… write() 卡住 2.9 秒，中间没有任何 modeTick …
mode 回到 NORMAL → 循环恢复 → 只看到「已经恢复」，于是判定成 flicker
```

同一段时间里 `feed()`（链路线程）还在按实时把 PCM 塞进队列 —— 没人取，3 秒就顶到上限。
挂断后一口气丢掉 135 块，用户听到的是「卡一下 + 跳了一大段」。

### 133.3 改法：观察放到独立线程，收拾留给写线程

**① 独立观察线程**（`cldbg-callwatch`，`MODE_POLL_MS = 120ms`）：

```kotlin
while (running) {
    if (isCallMode(am.mode)) callSeenAt = System.currentTimeMillis()
    Thread.sleep(MODE_POLL_MS)
}
```

它**只记时间戳**、不碰轨道、不碰队列 —— 和声卡无关，所以永远不会被 `write()` 卡住。

**② 通话期间不入队**（`feed()`）：

```kotlin
if (callNowFresh(now)) { bytesIn += …; lastPcmAt = now; callSkipped++; return }
```

`callNowFresh` = 观察线程在 400ms 内看到过通话。这样队列在通话期间保持空的，
挂断时没有可丢的东西。

**③ 写线程解阻塞后自己收拾**：

```kotlin
if (callSeenAt != 0L && now - callSeenAt < 6000 && queuedMs() > 1200) {
    abandonForCall(now, "the queue had grown to …ms")
}
```

`abandonForCall()` = 清队列 + 还轨 + 静默 400ms + 重建。**与其排掉几秒旧音频，
不如换一条干净的轨** —— 旧音频本来就已经过期了。

写线程里的 `modeTick` 保留（它能跑到的时候还是它做主），两者关系是：
观察线程保证「知不知道」，写线程保证「动不了手时也别把状态弄坏」。

### 133.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 124 classes，OK |
| `build-test.sh` | **432 通过 / 0 失败**（这一章只动通话/入队时序，判据没碰） |
| dex 抽查 | `while the writer was blocked` / `cldbg-callwatch` / `draining that backlog` 各 1 处 |
| `aapt2 dump badging` | `versionCode='135' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上打完电话挂断，日志应该是这两行之一（而不是 `dropped 135 blocks`）：

```
W/AUD: A call came and went while the writer was blocked (the queue had grown to …ms):
       dropped N queued blocks and handed the AudioTrack back, staying silent for 400ms …
```

之后如果输出真被按住，还是会有 `Post-call output still cannot keep up … attempt 2 of 4`，
但**队列里不再积累 3 秒的旧音频**，所以即使重建也只是「空一下」，不会「跳一大段」。

---

## 第 134 章 挂断后十几秒没声音：静默期形同虚设 + 轨被系统暂停后没人再 play()

### 134.1 现场

20:11 那次，通话只有 600ms，之后是**二十秒的无声**：

```
20:11:09.457  A call came and went while the writer was blocked (the queue had grown to 2048ms):
              dropped 96 queued blocks … staying silent for 400ms before opening a fresh one
20:11:09.541  AudioTrack opened: 48000Hz …                     ← 声明「静默 400ms」，31ms 后就建了
20:11:10.351  Pre-filled 22KB (~120ms) before starting
20:11:10.275  Audio health: … | device 454656 frames | **stopped** | system thinks music is playing no
20:11:10.457  Post-call … consumed 15% … going quiet for 2400ms        → 31ms 后又是一条新轨
20:11:12.869  Post-call … consumed 0%  … going quiet for 4400ms        → 立即又建
20:11:17.300  Post-call … consumed 0%  … going quiet for 6400ms        → 立即又建
20:11:23.706  The output cannot keep up (0%) … rebuilding
20:11:28.725  Audio health: … device 694656 frames | **playing**      ← 终于有声了
```

用户的原话最准：**「媒体正常播放，但没有声音，很长一段媒体错过了。」** 播放头一直冻在
454656 / 462336，`playState = stopped` —— 数据在写、轨没在播。

### 134.2 两个错叠在一起

**① 静默期没有生效。** `leaveCall`/`abandonForCall` 说「安静 400/2400/4400ms 再建轨」，
但主循环里**建轨那一步排在静默判断之前**：

```
if (needBuild && pcm != null) { releaseTrack(); open() }     ← 先建
val nowLoop = …
if (inCall || settle || …) { continue }                       ← 后判断静默
```

队列里还有一块 PCM，所以每轮都「立刻重建」。日志里三次 `going quiet for Nms` 之后
31ms 就出现新的 `AudioTrack opened` 就是证据。结果是**在系统还没松手的那段时间里连着建了
三条轨**，每条都被按到 0%，然后我们判它坏、再建，一路空转。

**② 轨被系统暂停之后没人再 `play()`。** 通话期间系统会把这条媒体流暂停。我们自己
`play()` 过一次之后就假定它一直在播 —— 但 `playState` 已经变回 `stopped`，
而 `write()` 照样返回成功（写进缓冲而已），所以从数据侧完全看不出问题。
真正的信号只有两个：`playState` 和播放头。

### 134.3 改法

**① 建轨挪到静默期之后**：

```kotlin
modeTick(now); headTick(now)
if (inCall || callNowFresh(now) || now < settleUntil) { skip; continue }   // 先等
…abandon 检查…
if (needBuild && pcm != null) { rebuild = false; releaseTrack(); open() }  // 再建
```

静默期这才真的存在：系统松手之前一条轨都不建，也就不会白拆三条。

**② 轨没在播就补一次 `play()`**（`outputHealthTick`）：

```kotlin
if (tk != null && started && tk.playState != AudioTrack.PLAYSTATE_PLAYING) {
    tk.play()          // 对已经播着的轨是空操作，对停住的轨就是救它一把
}
```

日志锚点（只打一次）：

```
W/AUD: The AudioTrack was not playing any more (state 1) although we are writing to it:
       asked it to play again - after a call the system pauses our stream and nothing else
       un-pauses it
```

**③ 重建梯度改成等系统松手**：`400 → 5400 → 10400 → 15400ms`（`CALL_SETTLE_STEP = 5000`）。
现场是**14 秒**之后系统才松手，之前每 2~4 秒重建一次等于白折腾，还多几次空白。

### 134.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → 124 classes，OK |
| `build-test.sh` | **432 通过 / 0 失败** |
| dex 抽查 | `was not playing any more` / `asked it to play again` 各 1 处 |
| `aapt2 dump badging` | `versionCode='136' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机上挂断电话后：`Audio health` 里应该在几秒内出现 `playing`，并且能看到
`device N frames` 持续增长。如果出现 `was not playing any more … asked it to play again`
而声音随之上来，就说明抓到的正是「系统把流暂停了、没人恢复」这一条。

---

## 第 135 章 不是「挂断后没声音」，是「切后台回来空转了 18 秒」——递增静默把自己喂成了死循环

### 135.1 现场：同一份日志里，真通话没问题，切后台却塌了

V136 装上去之后用户回「还是不行」，附 20:38~20:40 的日志。先把它拆成两段看：

```
（A）切后台再回来，根本没有电话
20:38:18.532  Surface is gone: decoder shut down
20:38:19.485  Cast page has no valid Surface after 9764ms, rebuilding it (#1)
20:38:19.637  Audio mode changed: IN_CALL
20:38:19.987  Audio mode changed: NORMAL
20:38:20.083  Call flicker (1322ms, now NORMAL): the output was left alone
20:38:20.158  Playback tempo 1.0x -> 1.1x (queued 1109ms)
20:38:20.791  The device ran dry 1 time(s): raising the output buffer to 3x ...
20:38:20.791  Post-call output still cannot keep up (it only consumed 62% of real time):
              going quiet for 5400ms and building the AudioTrack again (attempt 2 of 4)
20:38:26.314  AudioTrack opened ... | Pre-filled 33KB (~180ms)
20:38:26.315  Post-call output still cannot keep up (it only consumed 1% of real time):
              going quiet for 10400ms ... (attempt 3 of 4)
20:38:36.717  Output looks slow in this window (the head advanced only 0%)
20:38:41.757  Audio health: ... playing | device 553984 frames ... ← 到这儿才恢复

（B）真的打了一通电话
20:39:54.711  IN_CALL → 20:39:55.091 Call started（丢 71 块、还轨）
20:39:57.305  Call ended: staying silent for 400ms
20:39:57.586  新轨建好 → 20:39:58 起 playing、device frames 持续增长 ← 3 秒恢复，正常
```

**上一版要修的那条（真通话挂断后十几秒没声音）其实已经好了**：(B) 里 `playState` 补 `play()`、
静默期之后再建轨都生效了。用户说「还是不行」指的是 (A)：切到别的 APP 再回来，
声音要等 **18 秒**才回来，中间两段纯静默 5.4 秒 + 10.4 秒。

### 135.2 四个错叠成一条链

**① 一闪而过的 IN_CALL 被当成「真通话之后」整整 15 秒。**
`modeTick` 的 flicker 分支明明写了「轨留着、只重钉路由」，却顺手把 `lastCallModeAt = now`；
而健康检查的 `postCall` 判据就是 `now - lastCallModeAt < 15000`。
于是 1322ms 的闪烁把这个设备塞进了「通话后特殊待遇」：1 秒窗口、不等第二个窗口、允许递增静默。
更险的是 `CALL_GHOST_MS = 1200`，这次只差 122ms 就会直接 `enterCall()` 把整条轨拆掉。

**② 播放头采样窗口跨过了「拆轨 + 静默 + 建轨」，必然算出 0%。**
`headFrames()` 靠 `headBase` 做成单调递增：旧轨走过 N 帧，`releaseTrack()` 把 N 累加进基数，
新轨从 0 开始 —— 所以**换轨那一刻 `dHead` 恒等于 0**。
而写线程在静默期里是 `continue`，`outputHealthTick()` 那几行根本没跑到，`healthAt` 停在静默之前。
静默一结束、轨刚建好，第一个 tick 面对的就是一个 5.4 秒长、横跨两条轨的窗口：

```
dHead ≈ 0, winSec ≈ 5.4  →  headSec = 0  →  "consumed 1%"
```

这个窗口测的不是任何一条轨，它测的是我们自己的静默期。

**③ 递增静默把假阳性变成自我实现的死循环。**
`CALL_SETTLE_MS + CALL_SETTLE_STEP * attempt`（第 134 章为「等系统松手」加的）：
第一次 5400ms → 测出 1% → 第二次 10400ms → 测出 0% → 还要 15400ms。
越跟不上就静默越久，静默越久测出来的百分比越低。**「跟不上」是静默本身造出来的。**
上一章那条「14 秒后系统才松手」的经验只在真通话里成立；被 flicker 借走之后，
它变成「一次误判 = 十几秒没声音」。

**④ 欠载窗口被当成「轨被系统按住」。**
20:38:20.791 同一秒里既有 `The device ran dry 1 time(s)` 又有 `consumed 62%`。
切回来要重建 Surface、重建解码器，写线程被抢 CPU 喂慢了 → 声卡吃空 → 播放头自然走不满。
**欠载恰恰证明系统没在压这条流**；拿它当「轨坏了」去拆，等于扔掉一条还在正常工作的轨。

### 135.3 改法（全在 `CarlifeAudio.kt`）

| # | 改动 | 理由 |
|---|---|---|
| 1 | 新增 `trackGen`，`open()` / `releaseTrack()` 各 +1；`resetHealthWindow()` 记 `healthGen`，窗口跨轨就整段作废 | ② |
| 2 | 静默期 `continue` 之前补 `resetHealthWindow(nowLoop)`；新轨预热期（`tempoFreezeUntil`）内不判健康 | ② |
| 3 | 删掉 `CALL_SETTLE_STEP`：重试只等固定 400ms **立刻重建**，`CALL_SETTLE_RETRIES` 3→2，试够就留着轨、只打一条节流日志 | ③ |
| 4 | 新增 `postCallAt`，**只由 `leaveCall()` / `abandonForCall()` 写**；健康窗口的 `postCall`、建轨的 3× 缓冲、`feed` 后的队列兜底全改看它，不再看 `lastCallModeAt` | ① |
| 5 | 窗口里 `underrunCount` 涨过（`dUnder > 0`）就不判「慢」，只留一条 INFO；`CALL_GHOST_MS` 1200→1800ms | ④ / ① |

关键代码：

```kotlin
// 采样窗口属于哪条轨？跨过换轨就作废
if (healthGen != trackGen) { resetHealthWindow(now); return }
...
if (dUnder > 0) {
    slowWindows = 0
    AppLog.i("AUD", "This window looks slow but the device ran dry ... the track is fine")
    return          // 我们没喂上，不是轨被按住
}
...
// 通话后重试：等 400ms 就重建，绝不递增静默
settleUntil = now + CALL_SETTLE_MS
```

一条设计原则记在这儿：**任何「越不行就等越久」的退避，都不能用在实时输出的恢复路径上** ——
等待本身会被看门狗当成故障证据，于是指数级地把自己喂下去。实时链路宁可带病播，也不能静音等。

### 135.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **124 classes**，OK |
| `build-test.sh` | **432 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='137' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机复现「切到别的 APP、停两三秒、切回来」，日志里应该**只剩**一行
`Call flicker (...ms): the output was left alone`，加上可能的
`This window looks slow but the device ran dry ... the track is fine`；
**不该再出现** `Post-call output still cannot keep up`、`going quiet for 5400/10400ms`。
如果还有 `Audio health` 连续多个窗口 `stopped`，下一步就是「检测到 stopped 直接重建轨、不再走健康窗口」。

---

## 第 136 章 帧率提示要等 21 秒；首页分辨率改完还显示「上次」

### 136.1 「弹窗太慢了，体验很奇怪」

V137 的判据是第 104 章定下的：预热 1.2 秒 + **观测满 20 秒** + 攒够 10 个「画面在动」的采样点，
三者齐了才允许下结论。真卡的时候，用户得先滑**二十多秒**才等到提示 ——
那时他早就滑完了，甚至已经切走了，弹窗和刚才那次卡顿对不上号，看着莫名其妙。

放宽到 20 秒是为压误报（4 秒窗口里随手划两下就够证据，60 帧档起步那几拍会被判低）。
但那是**用时间换准确**，方向选错了：真正该利用的是「**起步低只是开头一两拍，它会自己爬上去**」。

### 136.2 改法：连续低才留证据，一冲高就清零

新增 `FpsHint.quickVerdict(negotiated, lowSamples, lowActive)`：

```
   某个采样 > 30 帧        → 这条流能跑 60 帧档：lowSamples / lowActive 双双清零
   否则                    → lowSamples++（其中画面在动的还算 lowActive 一个）
   lowSamples ≥ 5 且 lowActive ≥ 4  → 立刻出结论（约 7 秒）
   快判说「还早 / 动得不够」        → 退回 decision() 的 20 秒 + 10 个动画面（兜底）
```

为什么「连续」比「看够 20 秒」更准：

| 情形 | 20 秒窗口 | 连续 5 秒 |
|---|---|---|
| 60 帧档起步低一两拍，随后冲上 55 | 靠 20 秒里那一处高帧率救回来 | 第 3 秒就清零，同样不报 |
| 60 帧档对着静止画面（VFR 0~3 帧） | 靠 activeSamples 挡住 | 靠 `lowActive` 挡住（5 个里要 4 个在动） |
| 真的只有 25 帧 | 21 秒后才说话 | **7 秒** |

保留 20 秒那条路是有用的：它兜住「动一秒停一秒」——那种画面永远攒不出连续窗口，
但用户确实每次滑动都在卡。两条路并行，快的那条先出结论，慢的那条只在快判攒不出来时生效。

配套把预热期 `FPS_WARMUP_MS` 从 1.2 秒抬到 2 秒：判据改成「连续 5 秒」之后，起步那几拍
不再由 20 秒的长窗口去吸收，只能靠预热先避开 —— 多等 0.8 秒（总共约 7 秒出声）换掉一次误报。

日志里现在会标明这条提示是哪条路判出来的，下次有人问「为什么弹这么早」，一行就有答案：

```
I/DBG: Frame-rate hint: negotiated 30 fps (measured peak 28 fps over 6 active samples,
       tier 30, quick scan: 5 samples in a row below 60 fps, 4 of them moving) - low, ...
```

### 136.3 首页「投屏画面」：改完档立刻显示，而不是「上次」

同一个页面上，上面是「投屏画面」这个选择项，下面是它的结果行。原来的行为是：
**没连上时**结果行固定读 `Prefs.lastCastW/H`（上一次实测的尺寸），还带「上次」后缀。
于是用户把档从「缩放分辨率」改成「屏幕分辨率」，只要没连上，结果行一动不动 ——
看上去就是「改了没生效」。

现在结果行分三种状态：

```
   正在投     → 实测尺寸（SPS 报的，最可信）
   已协商     → 约 W×H（0x10008 协商值）
   没连上     → 按当前档位 + 当前屏幕 + 方向算出来的尺寸 + 「下次」
```

「没连上」这一档问 `plannedCastSize()`：优先取 `CarlifePlusLink.encodeSize()`
（它已经把「随车联设置」那一档的对端档位算进去了，和真正写进 `0x18007` 的值必定一致），
链路还没建起来时按设置自己算一遍，算法与 `requestedSize()` 逐字一致。

三处补 `updateHomeRes()`：改尺寸档（前两项 / 随车联设置）、改屏幕方向（原来那次刷新
发生在 `syncEncodeSize()` **之前**，两行里的尺寸还是旧方向的）。

### 136.4 两处回退（V139）：不要「下次」后缀，20/30 帧合成一条提醒

**① 「下次」后缀去掉。** 上一版把没连接时的那一行写成 `1920×880 · 2.18:1 · 下次`，
本意是说明「这是将要用的大小」，但这一行要回答的只是「多大」—— 多两个字反而要多读一遍，
而且「没连着」这个状态对每个用户都一样，后缀没有信息量。现在三种状态都只报尺寸：

```
   正在投 → 1920×880 · 2.18:1
   已协商 → 约 1920×880 · 2.18:1
   没连上 → 1920×880 · 2.18:1      ← 按档位算出来的，改档立刻变
```

**② 20 帧档和 30 帧档共用一条提醒。** 原来标题是 `"投屏只有 $shown 帧"`，
20 帧档弹「投屏只有 20 帧」、30 帧档弹「投屏只有 30 帧」—— 说的是同一件事
（这条流没到 60），却变成两个看起来不同的弹窗，用户记住的是「有两种提示」。
现在标题固定为 **「投屏帧率偏低」**，具体多少帧放到正文第一句（`现在是 20 帧，滑动会发涩。`）。

`ADVISE_30`（协商 60 但跑不到 30，劝**调回** 30）仍然是独立的一条 —— 那一句的动作方向
和这条相反，混在一起必然有人照着做反（第 103 章的定案）。

### 136.5 首页「屏 幕」组只留一行（V141）

那张卡原来是两行：「投屏画面」（可点，改尺寸档）+「手机屏幕」（本机屏多大）。第二行删掉：

- **本机屏尺寸是常量**，永远不变 —— 它不承载任何「刚刚发生了什么」的信息；
- **同一个数字已经在选项里**：点开「投屏画面」，「屏幕分辨率（1264×2780）」就写着它；
- 两行并排还容易被读成「投屏现在这么大 / 手机屏那么大」的对比，实际上一行是**将要报的**、
  一行是**硬件尺寸**，比不到一起去。

删完之后这一组是「投屏画面 / 屏幕方向」两行一个分割线，语义反而更清楚：都是「这块画面怎么投」。

同时**这一行不再显示比例**：

```
   以前  1920×880 · 2.18:1
   现在  1920×880
```

这一个值的宽度就那么点，`1920×880 · 2.18:1` 在窄屏上会被挤成两段；而比例是个心算得出来的
派生值（`1920/880≈2.18`），要看的话点开选项，三个候选里都写着完整尺寸。全站这一行现在只有
两种形态：`1920×880`（当前/将要用的）和 `约 1920×880`（协商值）。连极早期那个「拿不到屏幕、
退回上次实测值」的兜底也去掉了 `· 上次` 后缀 —— 后缀本来就是在解释「这个数从哪来」，
而这一行只需要回答「多大」。

### 136.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **124 classes**，OK |
| `build-test.sh` | **438 通过 / 0 失败**（新增 6 条快判断言，含「快判窗口必须显著短于 20 秒」） |
| dex 抽查 | `投屏画面` 就位；`手机屏幕` / `· 上次` / `· 下次` / `投屏只有 ` 全部归零 |
| `aapt2 dump badging` | `versionCode='141' versionName='0.2.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,389,885 字节） |

真机验收：连上后滑动五六秒，帧率低的话**七八秒内**就该弹出来（原来是二十多秒），
标题固定是「投屏帧率偏低」；首页「屏 幕」组只剩「投屏画面 / 屏幕方向」两行，
「投屏画面」的值只写 `1920×880` 这样的尺寸、不带比例和后缀，改档当场变。

---

## 第 137 章 把 `cldbg` 这个旧名字收干净

### 137.1 残留清单

应用早就叫 carlinkmonitor 了（包名 `com.taksss.carlinkmonitor`），但 `cldbg` / `carlifedbg`
还散在四个层次里，用户每次看崩溃报告、翻进程列表都会撞见：

```
   源码   8 个线程名（cldbg-stop / cldbg-callwatch / cldbg-export …）
   磁盘   cldbg-prefs（偏好文件）、cldbg-running.marker（崩溃标记）、cldbg-last.log（旧日志）
   签名   keystore/cldbg.jks、alias=cldbg、口令 carlifedbg、DN 里的 CN=CarLifeDbg
   文档   README 的签名说明、CLAUDE.md 的线程命名约定
```

### 137.2 分三类处理，因为代价完全不同

**① 纯命名 —— 全改。**
八个线程名换前缀 `carlinkmonitor-`。日志本身不写线程名（只出现在崩溃报告与调试器里），
所以对日志体积没有影响。

**② 磁盘文件名 —— 改名，但必须迁移。**
这三个名字都是**已经写在用户机器上**的：

| 旧名 | 直接改名会怎样 | 处理 |
|---|---|---|
| `cldbg-prefs` | 老用户的连接模式、尺寸档、音量**全部回到默认** | 新文件为空时把旧文件整份搬过来，再清空旧的 |
| `cldbg-running.marker` | 升级后第一次启动**漏报「上次是被杀掉的」** | 两个名字都认，认完删掉旧的那份 |
| `cldbg-last.log` | —— | **故意不改**：它存在的意义就是找出改名前的那个文件 |

`Prefs.migrateLegacy()` 的判据是「新文件里一条都没有」，不是「新文件不存在」——
SharedPreferences 的 XML 是异步落盘的，拿文件存在性判断会漏。`Prefs.debugOf()` 那条
静态入口也要触发一次迁移：它比任何 `Prefs` 实例都早，不迁移的话 `Application` 读到空文件，
表现是「升级后调试开关自己关了」。

**③ 签名 —— 改文件名 / 别名 / 口令，绝不碰 DN。**

```
   keystore/cldbg.jks        → keystore/carlinkmonitor.jks    （纯改名）
   -alias cldbg              → -alias carlinkmonitor           （keytool -changealias）
   -storepass carlifedbg     → -storepass carlinkmonitor       （keytool -storepasswd）
   -dname "CN=CarLifeDbg…"   → 原样保留
```

前三样只是「怎么找到那把钥匙」，**证书本身没变**，所以已经装着的包照样能覆盖安装 ——
出包后 `apksigner --print-certs` 依旧是 `bc748e46…`，验证过。DN 是证书的内容，
改它等于换一把新证书，所有已装用户都必须先卸载，这一条不能为了「名字好看」去动。

`build.sh` 里另加了兜底：`keystore/cldbg.jks` 还在（备份恢复、别的机器没改名）就自动
`mv` 成新名字 —— 否则脚本发现新名字不存在，会**重新生成一把密钥**，等于悄悄换了签名。

### 137.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **124 classes**，OK |
| `build-test.sh` | **438 通过 / 0 失败** |
| dex 抽查 | `carlinkmonitor-prefs` / `carlinkmonitor-running.marker` / `carlinkmonitor-callwatch` 就位 |
| 迁移常量 | `cldbg-prefs` / `cldbg-running.marker` / `cldbg-last.log` 仍在（就是用来找旧文件的） |
| 签名 | `bc748e46…` **未变**，可直接覆盖安装 |
| 产物 | `dist/CarLinkMonitor-0.2.0.apk`（1,393,987 字节） |

升级后第一次启动，日志里应出现一行 `Preferences migrated from the old file name`，
设置项（连接模式、尺寸档、音量、调试开关）都还在原位。

---

## 第 138 章 「车机版本未经 CarLife 授权」——握手少发了 0x18048 的时间，还发晚了

### 138.1 三版都在猜，因为一直在看自己的日志

前三版（V145 改 0x18003 的取值、V146 补 field 24、V147 把所有未分类 CMD 摊开）
都是同一个思路：**从我们自己的日志里找哪一位不对**。但授权是手机端判的，
我们自己的日志只能证明「我发了什么」，证明不了「它期待什么」。

真正的证据在那台能正常工作的三方车机端里：它跑在同一台手机上，连同一部
CarLife，从 17:14 到 17:15 稳定解码 `1024×576 @ 20fps`。它有一份完整的
`com.baidu.carlife.sdk`（未混淆），`CarlifeDeviceInfoProto.proto` 之类的定义
就在旁边。

### 138.2 反编译得到的确定事实

```
ServiceTypes 的常量表（static_values 直接解出来）
    MSG_CMD_HU_AUTH_REQUEST   = 0x18048
    MSG_CMD_MD_AUTH_RESPONSE  = 0x10049      ← onReceiveMessage 的 sparse-switch
    MSG_CMD_MD_AUTH_RESULT    = 0x1004b        解出来的 key→目标一一对上

ConnectionEstablishHandler 的三个方法
    sendHuInfo()           → 0x18003  CarlifeDeviceInfo
    sendAuthRequest()      → 0x18048  CarlifeAuthenRequest{randomValue}
    handleMDInfo(0x10004)  → sendHuInfo(); sendAuthRequest();   ← 就是这个顺序
    handleAuthResponse(0x10049) → 只打日志，**什么都不回**
    handleAuthResult(0x1004b)   → true 就 onConnectionEstablished，false 就失败
```

`sendAuthRequest` 里 `randomValue` 的构造：

```
connectTime = 格式化(now, "yyyy-MM-dd-HH-mm-ss")
randomValue = "2.0;" + connectTime        // 2.0;2026-11-11-17-14-25
TimerUtils.schedule(mAuthenticationTimeTask, 30000)
```

而 `handleAuthResponse` 打完日志算出来的东西叫 `mdInfoAuthen`：

```
mdInfoAuthen = deviceInfo.brand + deviceInfo.model + deviceInfo.sdk + connectTime
```

**同一个 connectTime**，一边塞进 randomValue 发给手机，一边留着自己算。
手机端也一样：它从 randomValue 里解出时间，拼成同样的串当成授权信息。

### 138.3 我们错在哪

```
参考实现：  0x10004 → TX 0x18003 → TX 0x18048(2.0;<时间>) → RX 0x10049 → RX 0x1004b{1:1}
我们：      0x10004 → TX 0x18048(2.0;<32hex>) → RX 0x10049 → TX 0x18003/0x1804a/0x18027
                     → … → TX 0x18007 → RX 0x1004b{1:0} → 11 秒后对端关全部通道
```

两处错，方向一致：

1. **randomValue 给的是 32 位 hex，不是连接时间。** 手机端解析不出时间，
   拼出来的授权信息对不上 → `authenResult=false`。
   这串 38 字节的 hex 是从 Car+ 0.8.4 的日志抄来的 —— 那条链路的手机端
   不校验时间，所以一直「看起来是对的」。
2. **0x18003 发晚了。** 参考实现在 `0x10004` 里连发两条，先设备信息再授权请求；
   我们照 Car+ 的日志排在 `0x10049` 之后。手机端算授权信息时手上根本没有
   brand / model / sdk。

一句话：**授权信息 = 设备信息 + 连接时间，两样都必须在 0x18048 之前送到，
而且时间要是能被解析的格式。**

### 138.4 改法（只动对端模式，Car+ 那条链路一个字节没改）

```kotlin
RX_MD_INFO -> {                       // 0x10004
    if (peerMode) sendDeviceInfo()    // 0x18003 提前到这里
    val v = if (peerMode) Pb.newAuthRandom() else Pb.newMdVersion()
    reply(MSG_MD_INFO_ACK, Pb.mdInfoAck(v))   // 0x18048
}
RX_PROOF -> {                          // 0x10049
    if (!peerMode) sendDeviceInfo()    // Car+ 保持原来的位置
    …
}
```

`Pb.newAuthRandom()` 就是 `"2.0;" + yyyy-MM-dd-HH-mm-ss`（23 字符，整包 25 字节），
`Pb.newMdVersion()`（38 字节 hex）原样留给 Car+。两种格式并存不是偷懒：
Car+ 接受 hex，真 CarLife 只认时间，而这两条链路用的是同一个消息号。

顺手把 `0x1004b` 的日志改成直接报结论：

```
I/CMD: 0x1004b authenResult = PASSED {1:1}  raw(2B)=0801
W/CMD: The phone refused this device (authenResult=false): check that 0x18003 went
       out before 0x18048 and that the randomValue carries a parseable connect time
```

以后再出这个问题，一眼就能看出是「被拒」还是「没收到」。

### 138.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **124 classes**，OK |
| `build-test.sh` | **452 通过 / 0 失败**（新增 4 条钉住两种 randomValue 的格式与长度） |
| dex 抽查 | `yyyy-MM-dd-HH-mm-ss` / `auth request randomValue=` / `authenResult = ` 各就位 |
| `aapt2 dump badging` | `versionCode='148' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机验收看这一行：`0x1004b authenResult = PASSED`。若仍是 `REFUSED`，
下一步是把 `0x18003` 补成参考实现的完整字段集（os / board / bootloader /
cpu_abi / device / display / fingerprint / hardware / host / cid / manufacturer /
product / serial / codename / incremental / release），现在只发了 1 / 4 / 14 / 20 / 21 / 24。

---

## 第 139 章 换成看「判定方」的代码：0x18027 的第四字段是车机渠道号

### 139.1 前三版看错了地方

「未经 CarLife 授权」是**手机端**判的，我们却一直在自己这边找（改 0x18003 的取值、
补 field 24、把所有未分类 CMD 打出来）。日志只能证明「我发了什么」，
证明不了「它期待什么」。

这一轮换方向：手机端的 CarLife（`com.baidu.carlife.oppo`，8.8.4）就在设备上，
`pm path` 能拿到路径，`adb pull` 直接取出 45MB 的 APK。同样有
`CarlifeStatisticsInfoProto.proto` 这类完整定义，而且**类名没混淆**。

### 139.2 判定链条（反编译 + 逐层调用点确认）

```
0x1004b 的唯一发送者
  PrivateKeyManager.sendMDAuthenResult(bool)      ← setServiceType(65611) = 0x1004B
    ↑ 只被 CarlifeConnectHsgHandler.sendMDAuthenResult() 调用
      ok = VehicleChannelUtils.checkChannel(CommonParams.vehicleChannel.getVehicleChannel())
           && SignatureVerification.packageSignatureCheck(context)
```

两条判据分别是什么：

**① `packageSignatureCheck`** —— 防重打包，与车机端无关：

```java
if (vehicleChannel == VEHICLE_CHANNEL_DAIMLER) return true;   // 奔驰渠道免检
if (CarlifeUtil.isDebug()) return true;
return isLegalpackage();     // 读 com.baidu.carlife.oppo 的签名，比对硬编码证书
```

把硬编码的那串 DER 取出来算 SHA-256，正好等于设备上 CarLife 的签名摘要
（`509e03e3…`）—— 所以这条**是通的**，不是它挡的。

**② `checkChannel(channel)`** —— 车机渠道号：

```java
if (channel == null) return 0;
if (isEmpty(channel)) return 0;          // 空 → 非法
if (!channel.matches("2\\d{7}")) return 0; // 格式不对 → 非法
if ("20000000".equals(channel)) return 0;  // AFTERMARKET（售后渠道）→ 非法
return 1;
```

渠道号是从哪来的？`0x18027` 的 handler：

```java
CarlifeUtil.setVehicleChannel(stat.getChannel());   // ← 0x18027 第四个字段
```

`setVehicleChannel` 先把 `CommonParams.vehicleChannel` 置成 `VEHICLE_CHANNEL_NORMAL`，
再拿传进来的值去枚举里找，匹配才覆盖。

### 139.3 我们的错

`0x18027` 是 **`CarlifeStatisticsInfo`**：

```
1 cuid   2 versionName   3 versionCode   4 channel   5/6/7 统计计数
```

我们一直在第 4 个字段发 `"127.0.0.1"` —— 当初把它当成「通道地址」了。
`127.0.0.1` 既不匹配 `2\d{7}`，也不是任何车型渠道号，于是这一环拿不到有效渠道。

顺带把第 2 字段从「每次随机的 UUID」换成版本名 `4.1.9.3`（与 0x18003 的
`carlifeversion` 保持一致），第 1 字段仍是稳定的 cuid。

### 139.4 还有一条没走通的线索

`handleMessage` 里 0x18027 分支后面还有：

```java
if (!ConnectManager.isNewVehicleVersion()) sendMDAuthenResult();
```

而 `isNewVehicleVersion` 由 `CarlifeProtocolVersionInfoManager.updateVehicleVersion`
设置：`major == 4` 或 `(major == 3 && minor == 2)` 算「新车机」。我们发的是
`08 04 10 00`（major=4），按这条推断本该跳过旧路径 —— 但实测仍然收到
`{1:0}`，说明要么这个判断不在这条链上，要么还有第三个入口。

**反编译的边界要说清楚**：这台连着 adb 的设备是 PKB110，用户测试的是 PLK110，
两台的 CarLife 未必同版本；`sendMDAuthenResult` 里的寄存器级布尔组合
（`if-nez` 的目标寄存器在 `21t` 格式里是 8 位，我按 4 位读过）也只还原到
「两条判据都通过才发 true」这一层。要钉死还差一份**手机端 logcat**：
`setVehicleChannel = `、`package signature check fail`、`handlePiracyBox=`
这几行会直接把答案写出来。

### 139.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 48 kt → **124 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败**（新增 3 条钉住渠道号格式与字段位置） |
| dex 抽查 | `20011100` / `statistics info (channel=` 就位 |
| `aapt2 dump badging` | `versionCode='149' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机结果：**V149 通过，`0x1004b authenResult = PASSED`**，手动模式连真 CarLife 不再弹
「未经授权」。也就是说卡点就是 `0x18027` 第 4 字段 —— 渠道号。139.4 那条
`isNewVehicleVersion` 的线索没有被用到，留在这里备查。

---

## 第 140 章 浏览器模式：车机用自带的浏览器看画面、点触摸

### 140.1 为什么是 MJPEG，不是 WebRTC

wheelplay 用的是 WebRTC（native libdatachannel + mbedTLS），30fps 低延迟。那套东西
在这里过不去：本工程零 Gradle、零 androidx、手写构建链，引一个 native 库等于把
`build.sh` 换成 Gradle + AGP，而编译与出包只要 10 秒正是这个工程最值钱的地方。

能在零依赖下做到「任何车机浏览器都直接支持」的只有一条：

```
multipart/x-mixed-replace  ——  <img src="/stream"> 就能连续换帧
```

代价要写清楚：1080p / 质量 55 / 10fps 大约 2~5Mbps，看界面、点按钮够用，
**看视频不够**。这是零依赖的上限，不是实现得不好。真需要高帧率时，第 2 步是把
解码器输出改喂 WebRTC 的自定义 `VideoFrame`（SurfaceTexture → EGL），
那时候才需要动构建链。

### 140.2 帧从哪来：PixelCopy，而不是换解码目标

解码器现在把帧直接解到 `SurfaceView` 的 Surface 上（零拷贝）。要拿像素有两条路：

```
① 给解码器换一块 ImageReader 的 Surface —— 但「换 Surface」正是第 132~135 章
   反复花屏/等 IDR 的老坑，不值得为一个附加功能去动主链路
② PixelCopy 从现有的 Surface 拷一份出来 —— 不碰解码器，代价是每帧一次
   GPU→CPU 拷贝 + 一次 JPEG 编码
```

选 ②。三条约束压住开销：

- 默认 **10fps / 宽度上限 1280 / 质量 55**，三项都能单独调（`Prefs`）
- **上一帧没编完就直接丢这一帧**，绝不排队 —— 排队等于延迟越来越大，
  而 MJPEG 是「最新一帧就是最有用的那一帧」
- 抓帧在主线程（`PixelCopy` 要求带 Looper），编码在 `carlinkmonitor-webjpeg`
  单线程里做，不占 UI 线程；缩放复用同一张目标位图，避免每秒十次大对象分配

### 140.3 触摸怎么回传

页面把浏览器里的坐标按 `object-fit: contain` 的黑边扣掉，归一化成 0..1 再发：

```
GET /touch?a=0|1|2&x=0.51&y=0.42      0=按下 1=抬起 2=移动
```

服务端换算成画面坐标后走**同一条**触摸通道（`CarlifeTouch.actionBody` +
`link.sendTouch(0x68001)`），所以双指、坐标换算、加密全都和本机投屏页一致，
不需要第二套逻辑。移动事件在页面里按 50ms 节流。

页面用最老的写法（ES3 + `new Image().src`）：车机浏览器可能是五六年前的 WebView，
`fetch`、`pointerdown`、模板字符串未必有。

### 140.4 界面

- 首页「屏 幕」组最上面多一行 **「输出方式」**：投屏画面 / 浏览器。
  放最上面是因为它决定这块画面**去哪儿**，下面两行决定它**多大、朝哪**。
- 切到浏览器后本机不再显示投屏画面，投屏页换成一块黑底状态卡：
  **访问地址**（`http://<本机局域网地址>:8099`）、一行说明、一行实时状态
  （几个浏览器连着 / 当前帧率 / 已推送多少帧）。
- 服务地址取本机**局域网**地址，不是 127.0.0.1 —— 浏览器跑在另一台设备上。

### 140.5 生命周期上的三个坑

1. `onDestroy` 必须 `stopBrowser()`：它有一条 listening socket + 一条编码线程，
   留着就是泄漏端口，下次进来 `bind` 直接失败（`EADDRINUSE`）。
2. 帧泵绑的是**当前那块** SurfaceView。换分辨率、切后台回来都会整块换掉，
   旧引用指向 `isValid == false` 的 surface，抓帧会一直静默失败 —— 所以
   `showPage(PAGE_CAST)` 里每次都重挂一次。
3. 启动时如果上次是浏览器模式，`showPage(PAGE_HOME)` 之后要补一次
   `syncBrowserMode()`：帧泵要绑的 SurfaceView 是建界面时才创建的。

### 140.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **131 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过（JS 语法） |
| dex 抽查 | `multipart/x-mixed-replace` / `carlinkmonitor-web-accept` / `/touch?a=` / `输出方式` 各就位 |
| `aapt2 dump badging` | `versionCode='150' versionName='0.3.0'`（`INTERNET` 权限已在） |

真机验收：首页把「输出方式」改成浏览器 → 弹窗给出地址 → 车机浏览器打开它，
应能看到画面并点得动；投屏页状态卡上的「fps / 帧已推送」会一直涨。

---

## 第 141 章 上 WebRTC 之前，先把 aar 塞进没有 Gradle 的构建链

### 141.1 为什么必须换掉 MJPEG

第 140 章那条路的开销是固定的两道：`PixelCopy` 把像素从 GPU 拷到 CPU，再
`Bitmap.compress(JPEG)` 压一遍。1920×880 下每帧这两步就要几十毫秒，10fps 是它的
天花板 —— 调参数只会让画质/带宽变差，不会让帧率变高。

WebRTC 把这两道全省了：解码器的输出可以直接进 `SurfaceTexture`（OES 纹理），
WebRTC 拿着纹理喂**硬件** H.264 编码器，全程不出 GPU。

### 141.2 难点不在 WebRTC，在「没有 Gradle」

```
libs/raw/webrtc-150.7871.04.aar   49MB（四个 ABI + classes.jar + res）
  ├─ classes.jar                → libs/jar/webrtc-150.jar     （编译期 classpath）
  └─ jni/arm64-v8a/*.so  12MB   → libs/jni/lib/arm64-v8a/     （打进 APK）
```

三处都要动，缺一处就是「能编译、装上去跑不起来」：

**① classpath** —— `libs/jar/*.jar` 本来就被 `check.sh`/`build.sh` 通配进去了，
丢进去即可。

**② 打进 APK** —— `aapt2 link` 只吃 res 和 manifest，**不认 `lib/`**。所以 link
之后要用 `jar uf` 把 `lib/` 追加进 zip。用 `jar` 不用 `zip`：Windows 上 git-bash
未必带 zip，而 JDK 一定有（构建本来就依赖 JDK）。

**③ keep 规则** —— `org.webrtc` 的 Java 层和 native 层是**按名字互找**的：
native 侧靠 `Java_org_webrtc_...` 的 JNI 命名，Java 侧靠 `@CalledByNative` 注解。
R8 把类改名成 a/b/c 之后两边对不上，症状极具迷惑性 ——
`initialize()` 成功，一 `createPeerConnectionFactory()` 就崩，崩溃栈全是 a.b.c。
所以 `-keep class org.webrtc.** { *; }`。

### 141.3 两件要先验证的事

**16KB 页**：targetSdk 36 在 Android 15+ 上拒绝加载按 4KB 对齐的 .so。用
`llvm-readelf -l` 看 LOAD 段的 `align` —— 这份是 `0x4000`，合格。

**签名**：`jar uf` 改的是 unsigned.apk（签名之前），签名步骤在最后，所以输出仍是
`bc748e46…`，可覆盖安装。包从 1.4MB 变成 7.4MB（12MB 的 .so 压完约 6MB）。

### 141.4 顺手修掉日志暴露的触摸 bug

19:11 那份日志里有一串：

```
I/WEB: Browser touch DOWN at (1254,595) of 1920x880
I/WEB: Browser touch UP   at (0,0)      of 1920x880     ← 手指跳到左上角再松开
```

`touchend` 事件没有 `clientX`，页面里 `pos()` 算出 NaN，`toFixed(4)` 出来是
`"NaN"`，服务端 `toFloatOrNull()` 本该丢掉，但 `coerceIn(0f,1f)` 对 NaN 是恒等，
最后 `(NaN * 1920).toInt()` = **0**。表现就是每次抬起前画面里多一次「划到左上角」。

改法：抬起一律用**最后一次已知坐标**（`lx/ly`），页面与 Kotlin 侧各加一道拦截。

### 141.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **132 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| APK 内容 | `lib/arm64-v8a/libjingle_peerconnection_so.so`（12,266,048B）在包里 |
| .so 页对齐 | LOAD `align=0x4000`（16KB），满足 targetSdk 36 |
| R8 | `org/webrtc/PeerConnectionFactory`、`SurfaceTextureHelper`、`VideoFrame` 均在 |
| 签名 | `bc748e46…` 未变 |
| 产物 | `dist/CarLinkMonitor-0.3.0.apk`（7,452,067 字节，versionCode 151） |

下一步（第 142 章）才是真正的 RTC 链路：解码器输出改喂 `SurfaceTextureHelper`
（只在浏览器模式下换，投屏模式仍解到 SurfaceView，不碰主链路）→ `VideoSource`
→ `VideoTrack` → `PeerConnection`；信令复用现有的 HTTP 服务（POST offer，
返回 answer），ICE 只靠 host candidate（同一局域网，不需要 STUN/TURN）；
页面 `RTCPeerConnection` 建立失败时退回 MJPEG。

---

## 第 142 章 一开就闪退：R8 把 jni_zero 当注解删了

### 142.1 现场

```
F .carlinkmonitor: Pending exception java.lang.ClassNotFoundException: org.jni_zero.JniZero
F libc          : Fatal signal 6 (SIGABRT) ... in tid 5883 (.carlinkmonitor)
F DEBUG         : Abort message: 'JNI DETECTED ERROR IN APPLICATION: java_class == null'
```

**不是 Java 异常，是 abort。** `org.webrtc` 的类在 `PeerConnectionFactory.initialize()`
里通过 JNI 去拿 `org.jni_zero.JniZero` 的 class，拿不到就把进程 abort 掉 ——
`try/catch` 兜不住，所以看到的是「一打开就闪退」，日志里连一行应用日志都没有。

### 142.2 为什么会被删

`org.jni_zero` 的 22 个类**本来就打在 webrtc 的 classes.jar 里**，但本工程没有任何
代码直接引用它们（它们只被 webrtc 的 JNI 层按名字用），R8 静态分析判为不可达 ——
大部分还是注解，整包删掉。「编译通过、安装成功、启动即死」正是这一类错误的典型表象。

第 141 章只写了 `-keep class org.webrtc.** { *; }`，漏了它的兄弟包：

```
-keep class org.jni_zero.** { *; }
```

### 142.3 顺手加一道前置检查

JNI abort 不可捕获，意味着「R8 删错东西」这种事故永远只能靠装到手机上才发现。
所以在 `Rtc.ensure()` 里先用 `Class.forName` 探一下这两个类：

```kotlin
if (!probe("org.jni_zero.JniZero") || !probe("org.jni_zero.JniZeroJni")) {
    lastError = "org.jni_zero was stripped by R8 (check proguard-rules.pro)"
    return false
}
```

这样下次同样的错误会变成一行日志 + 浏览器模式自动退回 MJPEG，而不是闪退。

### 142.4 同一轮里的三处行为调整

**① 浏览器模式下处理音频。** 画面送去车机浏览器了，声音没有别的去处（车机浏览器
那点 WebAudio 撑不起这条路）。`audioPlayback()` 加一条：

```kotlin
prefs?.localAudio() == true || prefs?.browserMode() == true || link?.peerIsLocal() == false
```

顺带也消掉了「本机自连 + 浏览器模式」时那条强制提醒 —— 既然真的在本机播了，
就不该再叫用户去关「互联通道传输音频」。

**② 浏览器模式下首页/投屏页保持竖屏。** 投屏页这时候只剩一张状态卡，没有要横过来的
内容，而用户正在自己手机上看地址。`applyOrientation()` 的判据加 `p.browserMode()`。

**③ 访问地址按网络形态给。** 以前一律给 wlan 地址，热点场景下是错的
（热点开着时 wlan 往往还连着上级路由，两个地址都在）：

```
单机（车联也在这台手机上）  → 127.0.0.1
开着热点（车机连我们的热点）→ AP 那块地址，如 192.168.43.1
同一局域网                 → 本机 wlan 地址，如 192.168.1.23
```

`LanPeers.hotspotV4()`：先按接口名找（`ap0` / `wlan1` / `swlan0` / `softap0`，各家叫法不一），
名字都不像再退回 `192.168.43.x` 网段。判据顺序不能反 —— 先取局域网地址就会给错。
状态卡上的地址每秒跟着刷新：热点是随时开关的，地址变了要立刻反映，否则用户照着
旧地址打不开还以为服务挂了。

### 142.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **132 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| dex | `org/jni_zero/JniZero`、`JniZeroJni` 均在（上一版是 0） |
| `aapt2 dump badging` | `versionCode='153' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机验收：装上直接启动不应再闪退；开一次浏览器模式，日志里应是
`I/RTC: WebRTC ready`。之后才是第 142 章之后要做的真正 RTC 链路。

---

## 第 143 章 浏览器模式第二轮：真 WebRTC、声音过通道、滑不动、地址

用户实测反馈四条，全部在这一章处理：

```
① 帧率还是很低            → MJPEG 的天花板，换真 WebRTC（解码器 → 纹理 → 硬件编码）
② 音频该送到浏览器        → 单路解码 + 输出抽头 + 本机静音
③ 浏览器里只能点不能滑    → touch-action:none + 指针捕获 + 触摸改走 WebSocket
④ 连了 WiFi 还显示 127.0.0.1 → 地址判据写反了（Car+ 恒为本机）
```

### 143.1 帧率：MJPEG 那道墙是固定的

第 140 章选 MJPEG 时就把上限写进了注释：`PixelCopy` 把像素从 GPU 拷到 CPU，
再 `Bitmap.compress(JPEG)` 压一遍。1920×880 下这两步就是几十毫秒 ——
**10fps 是它的天花板，调参数只会让画质/带宽变差**。用户实测「帧率还是很低」，
正好撞在这面墙上。

换成全程不过 CPU 的路径：

```
MediaCodec ──► Surface(SurfaceTexture) ──► OES 纹理
                                            │
                                  VideoFrame（150 的 startListening 直接给）
                                            │
                            WebRTC 硬件 H.264 编码器（吃纹理）
```

细节与坑：

- **不给主链路换 Surface**：浏览器模式下本机本来就不显示画面，所以只在那种模式下
  把解码器的输出面换成纹理；投屏模式照旧解到 SurfaceView（零拷贝直显）。
  第 132~135 章反复验证过「中途换 Surface 要重新等 IDR、还可能花屏」。
- **分辨率用两次**：解码器启动前必须已经有输出面，所以先用 `plannedCastSize()`
  （协商值，连接前就有）建纹理，等 SPS 到了再 `setTextureSize` 校正到真实值。
- **帧必须 release**：`SurfaceTextureHelper` 的纹理是池化的（就那一两块），
  `onFrameCaptured` 内部会 retain，之后必须 `frame.release()` —— 不还回去的表现是
  「画面动两下就定住」，非常像编码器坏了。
- 依赖已经进包（第 141 章），这次只是把媒体链路接上。

### 143.2 声音：一路解码，两处输出

原来的做法是「浏览器模式下本机也播」（V153），声音留在手机喇叭上 —— 而车机那边
一点声音都没有。用户要的正好相反。

直接「推原始 PCM 给页面」有个隐患：导航播报是通过 `NavMix` **混进主轨**的，
在 `feed()` 那一端取就拿不到播报，结果「浏览器模式下车机听不到导航」。

改成在**混音之后**抽一份：

```kotlin
// CarlifeAudio 写线程里，navMix.mixInto(...) 之后、write() 之前
tap?.invoke(buf, 0, buf.size)     // 里面只是 WebBridge.pushAudio(入队)
```

配套两件事：

- `audioPlayback()` 在浏览器模式下仍为 true（不解码就没东西可送），
  区别只在「出来的声音去哪儿」。
- 浏览器模式 + 「本机音频」关闭 → `AudioTrack.setVolume(0f)`：**静音但不拆轨**。
  拆掉就没有解码、没有混音，也就没东西可送。用户打开「本机音频」就两处一起响。

页面侧用 Web Audio 播：`createScriptProcessor`（车机 WebView 基本没有 AudioWorklet），
自己维护一个 32768 的环形缓冲，攒超 250ms 就丢到 250ms（宁可断一下也不能越拖越晚）；
采样率和 `AudioContext` 不一致时用线性插值重采样（`phase/step`）。

**AudioContext 只能在用户手势里启动**，所以页面第一次被点/摸才建它，然后发 `S`
告诉服务端「可以推音频了」—— 没人听的时候一个字节都不占带宽。

### 143.3 只能点不能滑：三处一起坏

现场日志里每条触摸都是 `DOWN` 紧接 `UP`、坐标几乎不动、**一条 MOVE 都没有**：

```
19:53:07.935 DOWN at (66,823)  19:53:08.022 UP at (66,823)
```

三个原因叠在一起：

1. **没有 `touch-action`**。浏览器一旦判断这是「拖动滚动」，就会停止派发
   `pointermove`，改发 `pointercancel` —— 手指一动就被打断，于是只剩「一次点击」。
   页面加上 `touch-action:none`（含 `-ms-touch-action`）才是这块地归我们。
2. **没有指针捕获**。手指滑出元素（或滑过黑边）之后 move 就不来了。`pointerdown`
   里 `setPointerCapture` 一次即可。
3. **触摸走的是一个个 GET**。`new Image().src` 每条事件一条 TCP 连接，
   一秒几十条；现场还出现过 `UP` 比下一次 `DOWN` 更晚到（日志 28.603 / 28.604）——
   对端看到的就是一次错乱的点击。

改法：触摸改走 WebSocket 的一条长连接（`T <action> <x> <y>`，空格分隔不套 JSON），
天然有序、没有建连开销。HTTP 的 `/touch` 保留作兜底（没有 WebSocket 的老浏览器）。

顺带把移动事件打成汇总行（每 30 条一行），下一轮靠它区分「页面没发移动」
和「发了但对端不认」。

### 143.4 地址：判据写反了

原来的第一判据是「车联连的是 127.0.0.1 → 就给 127.0.0.1」。

**这个前提是错的**：Car+ 永远跑在同一台手机上（`peerIsLocal()` 恒为 true），
而浏览器跑在**另一台设备**上，回环地址对它毫无意义。所以只要开着 Car+，
地址永远是 `127.0.0.1` —— 与「有没有连 WiFi」无关。

正确顺序按「这个地址给谁用」排：

```
开着热点（车机连我们的热点）  → AP 那块地址，如 192.168.43.1
同一局域网                   → 本机 wlan 地址，如 192.168.1.23
一个网卡都没有（极罕见）      → 127.0.0.1
```

热点优先：热点开着时往往还连着上级路由，两个地址都在，而车机只可能走热点那侧。
地址不止一个时**全部列出来**（状态卡多行 + 弹窗里也列），用户照着能连通的那条试。

### 143.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| dex 抽查 | `multipart/x-mixed-replace` / `touch-action:none` / `CFG ` / `Audio to browser: ` / `Browser drag: ` 各就位 |
| APK | `lib/arm64-v8a/libjingle_peerconnection_so.so`（12,266,048B）在包里 |
| `aapt2 dump badging` | `versionCode='154' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |
| 产物 | `dist/CarLinkMonitor-0.3.0.apk`（7,468,451 字节） |

真机验收（按顺序看）：

1. 状态卡应显示 **`WebRTC（硬件编码）· 已连上`**；显示 `MJPEG（兜底）` 就说明
   RTC 没建起来 —— 日志里 `RTC` 开头那几行会写原因。
2. 画面帧率应该跟着编码器走（不再有 10fps 的上限）；`RTC Video path ready: WxH` 之后
   不应出现 `Encoding a frame failed`。
3. 车机上滑动应该能滚起来，日志里出现 `Browser drag: 30 moves so far, at (x,y)`。
4. 声音：车机浏览器第一次点画面后开始播；本机喇叭静音（除非「本机音频」开着）。
   日志每 5 秒一行 `Audio to browser: NKB sent, K page(s) playing`。
5. 地址：连 WiFi 就应该是 `192.168.x.x`，开热点就是 `192.168.43.x`。

---

## 第 144 章 五条反馈：静音被撤掉、RTC 被自己的检查关掉、音频成串发

这一轮的日志（2026-11-14 00:37~00:48）里有一行决定性的证据：

```
00:37:24.860 W/RTC: WebRTC unusable: org.jni_zero was stripped by R8 (check proguard-rules.pro)
00:37:24.861 I/WEB: Frame pump started: 10fps, max width 1280, jpeg quality 55
```

**RTC 一次都没启动过。** 所以「帧率还是很低、画面很模糊」不是 WebRTC 不好用，
而是它压根没上场，一直在跑 1280 宽、质量 55 的 MJPEG。

### 144.1 是检查把自己关掉了

第 142 章为了防 JNI abort 加了前置检查，探两个类：

```kotlin
if (!probe("org.jni_zero.JniZero") || !probe("org.jni_zero.JniZeroJni")) { ... 关掉 RTC ... }
```

第二个类是错的。把 webrtc-sdk 的 `classes.jar` 摊开列一遍：

```
22 个 org/jni_zero/*.class，有 JniZero、有 JniZero$Natives
没有 JniZeroJni
```

`strings libjingle_peerconnection_so.so | grep Java_org_jni_zero` 也是**零命中** ——
so 里根本没有它的 JNI 符号。也就是说这个类在运行时不需要，探它必然失败，
于是「防崩溃的检查」把功能整个关掉了 4 个版本。

教训：**检查不能比事实更严格**。防御性检查只在「失败=一定会坏」时才该拦人；
探一个可能不存在的符号，拦掉的是能用的东西。

现在只探 `JniZero`，并且失败时把**真实异常**打出来（以前不管什么原因都说「被 R8 删了」，
这一条本身就是误导）。

### 144.2 顺带补两道保险

- **`rtc-init.marker`**：起 RTC 之前落一个文件、起来之后删掉。JNI abort 不可捕获，
  真撞上会导致「一开 App 就闪退」的死循环；有标记就下一轮不碰 RTC，先把应用保住。
- **answer 失败要真的退回 MJPEG**：以前只是让页面去拉 `/stream`，可那时解码器
  解在纹理上，SurfaceView 是黑的 —— 抓帧抓到的还是黑。现在会 `rtcGaveUp = true`、
  重建解码器到 SurfaceView、再把帧泵挂上。
- MJPEG 兜底的默认值从 1280/55 提到 **1920/70**：跑不动时 FramePump 自己会丢帧，
  不会积压；而「模糊」是立刻能看见的，比少几帧难接受得多。

### 144.3 手机还在响：静音被 reassert 撤掉了

`setMuted` 明明打了 `Local output muted` 的日志，但音频体检一直写着
`output speaker ... playing`。原因是每秒一次的 `reassertOutput()`：

```kotlin
tk.setVolume(1f)          // ← 「音量归位」，把静音撤了
```

它本来是防「路由/音量被别人改乱」的，但写死 1f 就与静音冲突。改成
`if (muted) 0f else 1f`。这类「状态复位函数忘掉新增的状态位」很难靠读代码发现，
现场证据是「日志说静音了、声卡还在唱」。

### 144.4 音频一阵一阵：写线程攒批

`Ws.writeLoop` 原来是「队列空了才 flush」，本意是让小包攒一批再发。但音频每 20ms
就有一块，队列**永远不空** —— 数据全堆在 16KB 的缓冲里，等它终于 flush 出去时
是一大坨突发，页面那边就是「一会儿没声、一会儿涌进来」。改成每帧 flush。

页面侧两处：

```
起播前先攒 120ms 再开始输出（ScriptProcessor 一要数据就得立刻给，缓冲空着只能填 0）
缓冲上限 250ms → 500ms（超了才丢）
```

### 144.5 锁屏后画面停住：解码器被 Surface 的葬礼带走了

锁屏会让 SurfaceView 的 Surface 销毁，`surfaceDestroyed` 里照惯例调
`decoder.onSurfaceGone()`。可浏览器模式下解码器解的是 **RTC 的纹理**，
跟那块 SurfaceView 没有关系 —— 收掉它是纯误伤，于是「画面定格、声音还在走」。

两处按浏览器模式跳过：

- `surfaceDestroyed`：`decodeOnRtc` 时只记一行日志，不动解码器
- `ensureCastVideo`：SurfaceView 只是块占位，别为「没有有效 Surface」重建它

### 144.6 手机上的触摸不再回传

浏览器模式下画面在车机上，本机这块屏不是输入源。`onRootTouch` 直接返回，
否则手机点一下、车机点一下，两路输入打到对端就是两次不相关的 DOWN。

### 144.7 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| dex 抽查 | `rtc-init.marker` / `Surface destroyed, but the decoder` / `Browser mode now uses MJPEG` 各就位 |
| `aapt2 dump badging` | `versionCode='156' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

**这一版最关键的一行日志**：`I/RTC: WebRTC ready (hardware H.264 encoder available)`。
出现了才说明 RTC 终于上场；如果出现的是 `WebRTC unusable:` 或 `PeerConnectionFactory
failed`，把那几行发我 —— 它们的措辞已经能把「类缺失 / native 加载失败 / 工厂创建失败」
三者分开。若出现 `Skipping WebRTC: the previous attempt aborted the process here`，
说明上一次真撞上了 JNI abort（标记文件挡住了死循环），需要换个思路而不是继续硬试。

---

## 第 145 章 RTC 第一次真正上场，然后被我多释放了一次

第 144 章修掉探针之后，真机日志终于出现这两行：

```
01:08:30.193 I/RTC: WebRTC ready (hardware H.264 encoder available)
01:08:30.197 I/RTC: Video path ready: 2772x1272 (decoder renders into an OES texture, encoder eats it directly)
```

然后立刻崩了：

```
java.lang.IllegalStateException: release() called on an object with refcount < 1
    at org.webrtc.RefCountDelegate.release
    at org.webrtc.TextureBufferImpl.release
    at org.webrtc.VideoFrame.release
    at org.webrtc.SurfaceTextureHelper.tryDeliverTextureFrame(SurfaceTextureHelper.java:117)
```

### 145.1 谁该释放这一帧

栈已经把答案写出来了：崩在 `tryDeliverTextureFrame` **里面**，不是我们的代码里。
说明 `startListening(VideoSink)` 这条 API 是**由 SurfaceTextureHelper 自己**
在交付之后释放那一帧的；我在 sink 里按老样例又 `release()` 了一次，
refcount 从 1 直接穿到 0 再穿到 -1。

第 143 章的注释里我写的是「必须 release，否则纹理池化会耗尽」——**那个结论对于
这个 API 是反的**。纹理池化它自己管，我们要做的只是别多手。

```kotlin
private fun onCaptured(frame: VideoFrame?) {
    ...
    vs.capturerObserver.onFrameCaptured(frame)
    // 到此为止。不要再 frame.release()
}
```

### 145.2 顺带看见的一件事

`Video path ready: 2772x1272` —— 编码器是按**原生分辨率**编的（这台机器协商到
2772×1272，不再是 1920×880）。像素量是 1080p 的 1.7 倍，编码/解码开销都跟着涨；
如果真机上帧率上不去而画面很清晰，第一件要试的是把「投屏画面」档位调回缩放分辨率
（1920 档），那是整条链路最省的做法，不需要改代码。

### 145.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| `aapt2 dump badging` | `versionCode='157' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看三件事：

1. 不再闪退，且 `Video path ready` 之后有画面（浏览器里）。
2. 状态卡显示 `WebRTC（硬件编码）· 已连上`。
3. 帧率：若「清晰但卡」，把首页「投屏画面」改成缩放分辨率档再试一次 ——
   2772 宽的编码量是 1920 档的 1.7 倍。

---

## 第 146 章 画面一动就糊、音频一顿一顿、全屏按钮、清日志要连崩溃报告

### 146.1 静态清晰、一动就一片方块 = 码率

这个现象本身就是诊断：静止画面帧间几乎不变，编码器几乎不用花码率，所以很清楚；
一有动作，需要的码率是几十倍，而 WebRTC 的 `RtpParameters` 默认**既不给上限也不给下限**，
带宽估计（BWE）在局域网里没有拥塞信号，会长时间停在一两兆 —— 1920×880 在这个码率下，
运动区域必然糊成一片方块。

```kotlin
for (enc in p.encodings) {
    enc.maxBitrateBps = 12_000_000
    enc.minBitrateBps = 2_500_000
    enc.maxFramerate = 30
}
sender.parameters = p          // 在 setLocalDescription 之后设，那时 encodings 才有内容
```

同一局域网单路视频，12M 上限只是「允许它用」，2.5M 下限是「别先牺牲画质」。

### 146.2 「Decoder stalled」是误判，而且越救越糟

现场日志里解码器一路重建到第 10 次：

```
01:22:15.174 W/DEC: Decoder stalled: 2665ms without a single frame (fed 7238, rendered 7231) - recreating it
01:22:15.235 I/DEC: Decoder started for the 10th time
```

判据是「最近还在喂帧，却 1.5 秒一帧都没出」。它的前提是**输出面随时能吃** ——
投屏到 SurfaceView 时成立。但浏览器模式解到 WebRTC 的纹理上：编码器一慢，
`releaseOutputBuffer(render = true)` 就被 BufferQueue 顶住，解码线程跟着停，
看门狗把这读成「解码器坏了」，重建 → 等新 IDR → 那段当然更没帧 → 再判坏。

真正的瓶颈在编码器，重建解码器只会让它更糟。所以加了开关，浏览器模式下关掉：

```kotlin
decoder?.stallWatch = !decodeOnRtc
```

顺带解释了另一个现象：`ICE DISCONNECTED`。RTP 断了十几秒，ICE 的连通性检查
（RFC 7675 的 consent freshness）会判定失败 —— 画面停住的根因和掉线是同一个。

### 146.3 浏览器音频卡顿：ScriptProcessor 跑在主线程上

`createScriptProcessor` 的回调在主线程。这个页面同时在解 H.264、做合成 ——
主线程一忙，音频回调就迟到，听到的就是一顿一顿。

改成「攒一块 → `createBufferSource` 排到未来某个时刻」：

```js
var t = nextAt;
if (t < actx.currentTime + 0.02) t = actx.currentTime + 0.2;   // 起播/欠载留 200ms
src.start(t);
nextAt = t + buf.duration;
```

排进去之后由音频线程自己走，主线程卡 100ms 也不影响已经排好的那几块。
块大小取 4096 采样（48k 下 ≈85ms），一秒十几块，够省。

### 146.4 全屏按钮

车机浏览器多半挂着地址栏/标签栏，占掉一条屏幕。右上角加一枚「全屏」按钮：

```
闲置 4 秒 → 透明度降到 0.25（不遮挡画面，但也不会找不到）
按下     → 不把这次点击传回手机（stopPropagation）
click    → 切全屏 / 退出
```

切换**只挂在 `click` 上**：`pointerdown` 也切的话，一次点击会「进全屏 + 立刻退出」。
API 各家前缀不一（`requestFullscreen` / `webkitRequestFullscreen` / `msRequestFullscreen`），
一个都没有就静默不动，不影响看画面。

### 146.5 清空日志要连崩溃报告一起删

用户点「清空」之后，下次启动面板最上面还是那句「上次运行时崩溃」—— 因为只清了内存里的
`crashReport`，磁盘上的 `last-crash.txt` 还在，`Crash.readLast()` 每次启动都读它。

现在 `clearLogs()` 里连 `Crash.clearLast()` 和 `stage.txt` 一起清。
阶段文件也要清：它是崩溃报告的「死在哪一步」，留着会被下一次报告接上去，
变成一条对不上的现场。

### 146.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| dex 抽查 | `Video bitrate window ` / `createBufferSource` / `崩溃报告已清空` 各就位 |
| `aapt2 dump badging` | `versionCode='159' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. 日志里应有 `RTC: Video bitrate window 2500-12000kbps, up to 30fps`；动起来的画面
   不该再是一片方块。
2. 不该再出现 `Decoder stalled` —— 出现了就说明 `stallWatch` 没被关掉。
3. 声音连续；`Audio to browser` 继续涨、`1 page(s) playing`。
4. 右上角「全屏」按钮，点一次进全屏，再点一次退出。
5. 点一次日志面板的「清空」，重启 App，不该再弹「上次运行时崩溃」。

---

## 第 147 章 刚连上那十几秒为什么卡：发了没有候选的 SDP

### 147.1 证据

```
01:42:55.144 RTC: ICE CHECKING
01:43:00.960 RTC: ICE CLOSED          ← 5.8 秒后失败
01:43:00.979 RTC: ICE CHECKING
01:43:13.787 RTC: ICE CLOSED          ← 又失败一次
01:43:13.806 RTC: ICE CHECKING
01:43:14.133 RTC: ICE CONNECTED       ← 第三次 0.3 秒就连上
```

前两次都是「发出去、等 5 秒、超时」，第三次 0.3 秒就通。差别只可能在一个地方：
前两份 answer 里**没有 `a=candidate`**。

`answer()` 原来等 `iceGatheringState == COMPLETE`，最多 1.5 秒；等不到就直接把
当前 `localDescription` 发回去 —— 而那时 SDP 里一个候选都没有。
浏览器拿到一份没有候选的 answer，只能等 ICE 超时（约 5 秒）再报失败。

用户感觉到的就是「刚连上很卡，过一会儿又流畅」：不是编码慢，是**前两轮根本没画面**。

### 147.2 改法

```kotlin
var out = waitCandidates(conn)              // 2.5 秒上限（原来是 1.5）
if (countCandidates(out) == 0) {            // 数 a=candidate: 的行数
    Thread.sleep(400); out = conn.localDescription?.description
}
if (countCandidates(out) == 0) {            // 还是没有 → 明确失败
    lastError = "no ICE candidate (network not ready?)"
    return null
}
```

宁可当场失败，也不要发一份注定连不上的 SDP。页面对失败的处理也改了：
**250ms 后重试，最多 3 次，再退 MJPEG**；只有「已经出过画再断」才整页 reload ——
刷新会把 `AudioContext` 一起丢掉，声音得重新点一次才回来。

日志里现在会写候选数：`Answer ready (2914B, 3 candidate(s), gathering COMPLETE)`。

### 147.3 只服务一个浏览器

`RtcVideo` 只有一条视频轨、一个 `PeerConnection`，第二个页面连上来会在 `answer()`
开头把第一个 `closePeer()` —— 两边都黑。现在加了占用标记：

```
第一个页面发出 answer   → videoClient = 这一路
后来者发 H              → videoClient 已被占 && 不是自己 → 回 BUSY
占用的那一路断开        → videoClient = null
```

页面收到 `BUSY` 会每隔 1.5 秒重试三次（应对自己是刷新重连的情况），仍然不行就显示：

```
已有一个浏览器在播放。
同一时刻只能一个页面观看：多一路就要多编码一次、多占一倍带宽。
请先关闭那个页面，再刷新这里。
```

**关于「后面的只看」**：做不到「不额外消耗」。第二个观众 = 第二条 `PeerConnection`
= 第二次 H.264 编码 = 一倍 CPU 与带宽。真要省，只能让第二个页面走 MJPEG，而 MJPEG
要靠 `PixelCopy` 抓 SurfaceView —— 浏览器模式下解码器解在纹理上，那块 SurfaceView
是黑的，抓不到。所以只能明确拒绝，而不是假装支持。

### 147.4 浏览器模式下调试模式点了没反应

调试栏（HUD + 按钮块）是投屏层里**先**加进去的，浏览器状态卡后加，于是把顶栏盖住了。
`showBrowserOverlay()` 里加一句 `topArea?.bringToFront()` —— 参数和按钮永远压在卡片之上。

### 147.5 全屏

- **自动进**：加载时先试一次（多数浏览器会因为「没有用户手势」拒绝，静默失败），
  真正的机会是第一次触摸 —— `onDown` 里再试一次，那是合法手势。
- **进去之后不显示按钮**：浏览器自己会带退出方式（返回手势 / Esc / 悬浮条），
  再压一个「退出」在画面角上纯属多余。
- 没进去时按钮常驻右上角，闲置 4 秒淡到 0.25。

### 147.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| dex 抽查 | `no ICE candidate (network not ready?)` / `Rejecting a second browser` / `同一时刻只能一个页面观看` 各就位 |
| `aapt2 dump badging` | `versionCode='160' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. `Answer ready (…, N candidate(s))` —— N 应该是 2 以上；出现
   `Answer has no candidate, refusing to send it` 就是网络真的没就绪。
2. 刚打开页面的十几秒里不该再有「连两次失败才成功」。
3. 第二个浏览器打开会看到那句拒绝文案（不是黑屏）。
4. 浏览器模式下调试栏的按钮点得动了。
5. 打开页面就自动全屏（或第一次触摸后自动全屏），全屏里没有「退出」按钮。

---

## 第 148 章 手机还在响、黑屏、要点按钮、地址要标来源

### 148.1 手机喇叭还响：静音根本没被调用过

日志里 `Audio health` 一路是 `output speaker … playing`、`device 5306880 frames`，
而全篇**没有一句 `Local output muted`** —— 说明 `setMuted(true)` 压根没跑到。

原因：`syncBrowserMode()` 在启动时被 `ui.post` 调度，那时 `audio` 还是 null
（音频实例在会话初始化里建，晚一步），`audio?.setMuted(...)` 就静默成了空操作。
而后来轨建起来时，`muted` 字段还是默认的 false。

改法：**在音频实例刚建好那一刻**按当前模式落一次状态：

```kotlin
au.setMuted(prefs?.browserMode() == true && prefs?.localAudio() != true)
```

（第 144 章修的是「`reassertOutput` 把静音撤掉」，这次是「静音从来没设上」——
两次都表现为「日志显示在播、手机在响」，但原因完全不同。）

### 148.2 「本地浏览器打开，音频无限重复」

多开一个标签页时，第二个页面虽然被 `BUSY` 挡住不放画面，**却照样在收音频**：
`pushAudio` 只判 `soundOn`，不看它是不是那个正在看的页面。两份同一路 PCM
差几十毫秒先后播出来，听感就是「声音在反复重放」。

现在音频**只发给正在看的那一路**：

```kotlin
if (owner != null && w !== owner) continue      // owner = videoClient
if (!w.soundOn || w.blocked) continue
```

被 BUSY 挡下的那一路也直接置 `blocked`，连声音都不给。

### 148.3 黑屏：切 MJPEG 切到了一块黑

浏览器模式下解码器解在 RTC 纹理上，`SurfaceView` 是黑的。页面在任何失败路径上
`startMjpeg()`（`v.src='/stream'`）拿到的自然全是黑帧 —— 这就是「有时候黑屏」。

改成「先换管线，再换页面」：

```
页面重试 3 次都失败 → 发 MJ 给服务端
服务端 browserFallbackToMjpeg()：解码器挪回 SurfaceView + 起帧泵
服务端那边 answer 失败 → 直接回 MJ（同一时刻已经切好了）
页面收到 MJ → 1.5 秒后 startMjpeg()
```

关键是**服务端必须先把解码器的输出面换回来**，否则切过去还是黑。这一条以前只在
`onRtcOffer` 返回 null 时做过，连接中途失败时没做 —— 所以「有时黑屏」。

### 148.4 一通操作：断开 / 重连 / 退出

车机上没有「刷新页面」这种东西，出问题得能就地操作。页面底部加了三个胶囊按钮，
和全屏按钮一样闲置就淡下去（0.28 → 0.92）：

```
断开   关 PeerConnection、关 WS，停在这一帧之前的状态 + 提示
重连   重新开 WS、重新握手、重新建 PeerConnection
退出   断开并把画面藏起来，然后试一次 window.close()
```

三个按钮都 `stopPropagation`，不会把点击当成对手机的触摸。

### 148.5 地址要标来源

原来只给一串 IP，用户不知道该选哪条。现在每条后面标来源：

```
http://192.168.31.205:8099（局域网）
http://192.168.43.1:8099（热点）
```

判据按**网段**而不是接口名（各家 ROM 叫法不同）：
`192.168.43.x / 42.x / 172.20.10.x / 192.168.137.x` 是常见软 AP 段，
`10.x / 192.168.x / 172.x` 归局域网，其余标「本机网卡」。

### 148.6 一开始还是卡：先把「卡在哪」测出来

连接已经很快了（`ICE CONNECTED` 在 answer 后 40ms），但用户仍觉得开头卡。
这次不猜了，加了每 5 秒一行出站统计：

```
RTC: outbound-rtp fps=18 target=800kbps limit=bandwidth sent=1024KB
```

- `fps` 上不去 + `limit=cpu` → 编码器是瓶颈
- `fps` 正常 + `target` 很低 → 码率还没爬上来
- `target` 高 + `limit=bandwidth` → 对端在丢包

另外把 `applyBitrate` 在 **ICE 连通后再设一次**：引擎在通道没通时会忽略一次
`SetParameters`，这是「一开始糊、过后自己好」的常见原因。

（参考 WheelPlay：它把「连通后强制请求关键帧」当成一等公民
`connected -> source.requestKeyframe(force = true)`，并且有独立的退避重试策略
`5/10/20/30s`。我们的做法是在页面侧重试三次，服务端侧不再自己乱试 ——
因为每次重试都要重建解码器链路，代价比它还高。）

### 148.7 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 50 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| dex 抽查 | `Local output ` / `browser mode plays on the car side` / `热点` / `重连` 各就位 |
| `aapt2 dump badging` | `versionCode='161' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. 进浏览器模式后日志必须有一行 `AUD: Local output muted`，且手机不响。
2. 底部三个按钮：断开 → 提示；重连 → 恢复；退出 → 画面消失。
3. 地址列表带（局域网）/（热点）。
4. 黑屏若再出现，页面应显示提示而不是一块黑，并自动切到兼容模式。
5. 下一份日志里会有 `RTC: outbound-rtp fps=… target=… limit=…` —— 开局卡的原因就在这一行。

---

## 第 149 章 三个按钮搬回车上、全屏比例对不上、本机网页的回声

三条都是用户一句话点出来的，但根因分属三个不同的层：**交互归位**、**协商尺寸**、**谁该出声**。

### 149.1 断开 / 重连 / 退出：从网页搬到车机那块屏

上一版把三个按钮做在页面右下角。用户的反馈只有一句：「三个按钮显示在手机端，不是网页端。」

这句话背后是两件已经踩过的坑：

1. **车机浏览器里的点击会被我们吃掉一次**。页面上任何 pointerdown 都会进 `onDown`，
   按 `T 0 x y` 发给手机 —— 等于"点了一下手机屏幕"，可能正好点掉了车机端自己的某个按钮。
   上一版靠 `stopPropagation` 兜，但那是在"按钮和触摸区叠在一起"这个先天缺陷上打补丁。
2. **半透明小圆角在车机浏览器里不好点**。那些圆角是给手指设计的，车机那块屏经常是
   电阻屏或很钝的电容屏。

搬过去之后一行 `broadcast` 就够：服务端给每条 WS 发一个短指令。

```
BYE   页面停下画面（关 PeerConnection、藏 video），并回执 IDLE 让出唯一播放位
GO    页面整页重载（重连本来就是"出问题了"才按的，整页重来最干净）
QUIT  页面停下画面并试一次 window.close()
```

**`IDLE` 回执是必须的**：`videoClient` 只在连接断开时才清，页面收到 `BYE` 却还连着 WS，
不主动让位的话下一个页面连上来会被 `BUSY` 挡住 —— 而用户看到的是"明明断开了，新的却连不上"。

`QUIT` 之后还顺手改了一件事：`exitBrowserMode()` 先 `broadcast` 再**延迟 300ms** 才 `stopBrowser()`。
`broadcast` 只是入队，`stopBrowser()` 会立刻关 socket 并清队列，紧挨着调那条 `QUIT` 永远发不出去。

### 149.2 全屏之后比例对不上：把"车机屏幕"换成浏览器视口

浏览器模式的画面是手机的镜像，铺在浏览器窗口里：

```
手机屏幕   1080×2400   → 2.22:1（瘦长）
浏览器全屏 1920×1080   → 1.78:1
```

按 `object-fit:contain` 铺，上下各留一条黑边 —— 在车机那块大屏上，黑边能吃三分之一。
以前这里没有任何处理，因为"编码尺寸"看起来是手机端的事。

**实际上 `0x18007` 是我们报的**，只是这个值一直取的是车机屏幕尺寸（[encodeScreenSize]）。
浏览器模式下"我们看到的屏幕"就是浏览器视口，所以：

```kotlin
// encodeScreenSize()
val ba = browserAspect
if (prefs?.browserMode() == true && ba[0] > 0 && ba[1] > 0) {
    return EncodeSize.fit(ba[0], ba[1])
}
```

方向也**不按「屏幕方向」重排** —— 浏览器是横着开还是竖着开它自己知道，照它给的宽高报。

页面那边分两步，刻意不合并：

- **常态**：`VW <w> <h> 0`，只记下来。视口比例差 2% 以内直接返回（地址栏收起、
  状态栏弹出都会让视口变几十像素，每次都重算的话首页那一行会跟着跳）。
- **用户按了「按屏幕比例重设」**：`VW <w> <h> 1`，真的重连一次。理由是 `0x18007`
  **不补发**（补发会重建对端编码器，表现为帧刚来就断，见第 141 章的教训）。

重设路径里有个顺序陷阱：`relearnSize()` 内部会用 `screenSize`（真实屏幕）重算一遍并
`setCarScreen` —— 所以必须**先** `relearnSize()` + 落盘清档位，**再** `syncEncodeSize()`
覆盖回来，最后 `reconnect(false)`。传 `true` 的话 `reconnectImpl` 会再调一次 `relearnSize()`，
把刚设好的比例又冲掉。

### 149.3 比例提示：全屏后才检测，5% 以内不打扰

```
画面 1920×880（2.18:1）与浏览器 1080×1920（0.56:1）比例不同，上下会留黑边。
                                [按屏幕比例重设]  [不再提醒]
```

- 只在 `mode` 非空（已经出画）时比，否则拿的是默认 1920×880，纯误报。
- 阈值取**相对差 5%**：`2.18 vs 1.78` 是 22%，`1.78 vs 1.85` 只有 4%，后者肉眼看不出来。
- 同一个视口只提示一次（`aspShown` 记的是 `1080x1920` 这样的 key），
  全屏切换 / 转屏换了视口还能再提一次；比例一旦对上就把 key 清掉。
- 「不再提醒」落 `localStorage`（`cmNoAspectTip`），车机浏览器把这个存下来没问题。

### 149.4 本机打开网页：同一对喇叭播两遍，听起来是回声

用户的描述很准：「网页声音会混进车联，又从网页出来，导致循环播放。」

原因是两套播放器在抢同一对喇叭：

```
AudioTrack（CarlifeAudio）      ── 解码 + 混音 → 车机喇叭
页面 Web Audio（PCM over WS）   ── 同一份 PCM → 车机喇叭（差几十毫秒）
```

以前 `syncBrowserMode()` 里是「浏览器模式一开就静音车机那一路」—— 这个判据建立在
**"页面上一定会出声"** 的假设上。本机打开网页时这个假设不成立（页面就在车机里，
声音本来就该由车机那条 AudioTrack 直接出），于是：

- 页面在放 → 回声
- 页面不放（如果只是把车机静音）→ 一点声音都没有

改成**按来源地址分流**：

```kotlin
// WebBridge.serve()
val loop = sock.inetAddress?.isLoopbackAddress == true
```

回环来的客户端 `localClient = true`，然后：

| 位置 | 行为 |
|---|---|
| `pushAudio` | 跳过 `localClient` —— 一个字节都不发 |
| `CFG` 第 6 位 | 回 `1`，页面据此**不建 AudioContext**、不发 `S` |
| `remoteClients()` | 只数非本机的（`!localClient && !blocked`） |
| 调试栏状态 | 补一句「本机打开，声音由车机直接播放」 |

静音的判据也顺势从"浏览器模式开"换成"**有没有远端页面**"（`syncLocalAudioMute()`）：

```
有远端页面   → 静音车机（两边同时放，差几十毫秒 = 回声）
只有本机页面 → 不静音（页面根本不出声，静音了就没声音了）
没人在看     → 不静音
```

回调点：页面的 `S`/`S0`、页面断开、调试栏「本机音频」开关、浮层每秒 tick 兜底。
`CarlifeAudio.setMuted` 自带"没变就不动"，所以每秒调一次不会刷日志。

### 149.5 顺手清掉的两处重复代码

- `WebBridge.onText` 里 `s == "MJ"` 整段重复了两遍（同一个分支写两次，后者永远走不到）。
- `DbgActivity.onCreate` 里 `au.setMuted(...)` 连同三行注释重复了两遍；
  调试栏「本机音频」里也是。都是前几轮脚本被执行两次留下的，这次一并对齐。

### 149.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 52 kt → **138 classes**，OK |
| `build-test.sh` | **455 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 9 项全过（见下） |
| dex 抽查 | `Browser viewport` / `按屏幕比例重设` / `本机打开，声音由车机直接播放` / `已让浏览器停下画面` 各就位 |
| `aapt2 dump badging` | `versionCode='162' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

页面这类东西没法靠 `node --check` 验行为，所以搭了个极简 DOM/WS 桩（`.tmp/pageharness.js`，
不入库）把 `PAGE` 里的脚本真跑一遍：

```
[OK] 页面连上后先发 H
[OK] 上报视口 VW 1080 1920 0
[OK] 比例不一致时弹出提示条 / 文案带两组尺寸
[OK] 「不再提醒」后隐藏且落盘
[OK] BYE 后停止画面、回执 IDLE
[OK] GO 触发整页重载
[OK] 本机打开时不请求音频（不发 S）
[OK] 比例一致时不打扰
```

真机看点：

1. **本机打开网页时没有回声**，日志里应该有
   `LOCAL: Browser viewport 1080x1920 …` 而**没有** `Page started audio playback`；
   车机上不该出现 `AUD: Local output muted`（页面不出声，车机就没必要静音）。
2. 车机浏览器**全屏之后**看底部：比例差够大时应当出现提示条；
   点「按屏幕比例重设」→ 日志出现 `Browser viewport … (re-fit and reconnect)` → 重连后
   画面上下应该顶满（对端若用自己的档位会退回原比例，日志里会有 `[peer-own profile]`）。
3. 浮层底部三个按钮：断开 → 页面停在「已在车机上断开」；重连 → 页面重载；
   退出 → 回到投屏画面并回首页。
4. **远端**浏览器（手机上打开那个地址）仍然出声，此时车机那一路必须是静音的 ——
   日志里有 `AUD: Local output muted`。

---

## 第 150 章 362×624：一个 dp 值被当成像素用，连带翻掉了上一章的三个决定

用户这次给了日志包，`info.txt` 第一屏就有一行不对：

```
screen      1272x2261  560dpi
native      1272x2772
requested   362x624  (what we put in 0x18007)
received    1920x880
```

`requested 362x624` —— 车机屏 1272×2772 物理像素，按 density 3.5 算正好 363×792 dp。
**第 149 章把浏览器的 `window.innerWidth/innerHeight` 直接当编码尺寸写进了 `0x18007`。**
CSS 像素是 dp，不是物理像素，小了一个 density。

手机端拿到 362×624 这种明显不对的请求，只能无视它、按自己的档位编（`received 1920x880`）。
也就是说「按浏览器比例重设」这个功能从上线起就没有一次真正生效过 —— 但它看起来又像生效了，
因为页面上的提示条照常弹出、`hint` 照常报「已按浏览器比例设成 362×624」。

教训跟第 144 章那条一样：**检查不能比事实更严格，也不能比事实更宽松**。这里是我们自己
把一个数量级错了的值当成了「协商结果」写进日志，谁都没去核对 `362` 和 `1272/3.5` 的关系。

### 150.1 只用比例，长度一律对齐 1920

修法不是「乘 density」—— 那会把浏览器窗口的像素密度和车机屏幕的 density 混在一起，
车机浏览器的 DPR 又是另一个数。**只取比例，长度自己定**：

```
长边  1920（= 「缩放分辨率」那一档，唯一不会把车机拖垮的量级）
短边  1920 × 视口短边 / 视口长边
方向  跟车机的「屏幕方向」设置走 —— 不看视口方向
```

方向这一步是用户第 3 条要求的正面回答：**浏览器里横竖屏要和手机端设置一致**。
上一版为了让「比例对上」把方向也交给了视口，结果竖着开的浏览器 + 横屏设置 = 1920×3413
这种没人敢编的尺寸地方也没有。

于是 `encodeScreenSize()` 退回原样（只认车机屏幕 + 方向设置），
`browserViewport` 只留作日志与建议值，**不再参与编码尺寸** —— 触摸映射也就不会再
跟着一个错误值漂移（`pictureSize()` 在没收到 SPS 时会拿 `encodeSize()` 兜底）。

### 150.2 车机不出声：把「谁在放」换回「模式」

第 149 章为了让本机打开的网页不回声，做了一套按来源地址的分流：本机页面不出声、
车机出声。用户的下一句是「浏览器模式，车联小屏不要再出声音了」——

他要的不是分工，是**浏览器模式下车机一律静音，声音只从浏览器出**。
两条路都对，但只有后者在所有场景下自洽（本机打开时代码里不会再出现「两边都不出声」）：

```kotlin
au.setMuted(p.browserMode() && p.localAudio() != true)
```

`tap` 也不再按来源过滤，PCM 全给 `videoClient`。上一版加的 `localClient` /
`remoteClients()` / `onBrowserAudioChanged()` 一并删掉 —— 留着就是两套判据互相打架。

### 150.3 三个按钮：不要自创语义，跟调试栏一样

上一版给的是页面级动作（`BYE` / `GO` / `QUIT`：停画面、重载、关页）。
用户要的是「跟之前调试模式里面的保持一致」，也就是调试栏那三颗：

| 按钮 | 调什么 |
|---|---|
| 断开 | `stopConnect()` → 断链、停解码器、回首页 |
| 重连 | `reconnect()` |
| 退出 | `quit()` → 断链 + `finishAndRemoveTask()` |

`broadcast` 保留，但降级成「顺带告诉页面一声」：不告诉的话浏览器会停在最后一帧，
用户分不清是断了还是卡了。**页面上的按钮因此彻底不需要了**，「退出」也不必再自己
维护一个 `exitBrowserMode()`。

### 150.4 比例提示：只认全屏，加一个「忽略」

四条都收紧了：

- **只在全屏时判断**。不全屏时视口还被地址栏占着，算出来更难看；而且用户此刻在挑地址，
  弹这条纯碍事。
- **一次加载只提一次**（`aspShown` 记视口 key）。转屏 / 重新进全屏换了视口才允许再提。
- **方向相反时不给尺寸建议**，直接说根因：
  ```
  画面 1920×880 与浏览器 1080×1920 方向相反，上下会留大片黑边。
  把车机上「屏幕方向」改成跟这个浏览器一致，重连后才铺得满。
  ```
  这种情况下建议尺寸恰好等于当前画面（因为方向由设置决定），说了等于没说。
- 三个选项：`切换比例并重连` / `忽略` / `不再提醒`。忽略只关这一次（同一视口不再提），
  不再提醒落 `localStorage('cmNoAspectTip')`。

服务端把建议尺寸用新指令 `SUG <w> <h>` 回给页面 —— 页面算不出来，它不知道「屏幕方向」
这个设置。`SUG` 到达时也顺手重算一次提示：个别车机 WebView 根本不发
`fullscreenchange`，只靠那个事件会永远等不到提示。

### 150.5 地址：照 wheelplay 抄判据，默认只给一条

用户第 5 条：「跟 wheelplay 保持一致，默认只显示一个 IP 地址，且 IP 类型、来源判断对齐它。」

去读了它的 `common/web/LanAddresses.kt`，判据是两层：

```
1. framework 的 transport 是权威   ConnectivityManager.getAllNetworks() + hasTransport
2. 接口名只补 framework 不报的那几类  热点 / USB / P2P 在 allNetworks 里没有条目
```

优先级（数值越小越先给）：

```
ETHERNET/WIFI 10 → HOTSPOT 20 → USB 30 → OTHER 50 → P2P 60 → VPN 90 → CELLULAR 100
```

**Wi-Fi 排在热点前面**，跟直觉相反 —— 这是刻意的：同时开着热点又连着上级路由时，
先给「本机所在那个局域网」的地址，因为车机浏览器绝大多数时候和本机在同一个 Wi-Fi 里。

我们之前的判据是「`192.168.43.x` 就是热点、`192.168.x` 就是局域网」，把某个 ROM 的
默认网段当成了事实：热点换段、厂商改默认段、用户改网关，判断就全错，而且错的方向
恰好是「给了一个车机连不上的地址」。这套**整段删掉**（`LanPeers.hotspotV4()` 也一起删，
免得两套判据下次又打起来）。

新增 `LanAddresses.kt`：

```
discover(context)  过滤 isUp / 非回环 / Inet4Address / isSiteLocalAddress，再 rank()
rank()             priority → active 网卡 → 接口名 → 地址（后三项只为顺序稳定）
classify(name,t)   VPN 先判（transport 可能是 WIFI/CELLULAR），再 p2p，再 transport，
                   最后才是接口名前缀
```

界面上**默认只显示一条**（`http://192.168.31.23:8099（Wi-Fi · wlan0）`），
点一下才列出全部候选 —— 多行地址在车机上照着敲，多一行就多一次选错的机会。

### 150.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败**（+16 条地址判据） |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 12 项全过 |
| dex 抽查 | `Wi-Fi 直连` / `SUG ` / `切换比例并重连` / `方向相反` / `声音由浏览器播放` 各就位（`LanAddresses` 被 R8 改名，正常） |
| `aapt2 dump badging` | `versionCode='163' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. **本机不再出声**：日志里必须有 `AUD: Local output muted`（浏览器模式一开就有），
   声音从浏览器出。
2. `0x18007` 报的值应该是 `1920×880` 这一档，**不该再出现 362x624 这种数字**
   （`info.txt` 的 `requested` 那行就是证据）。
3. 全屏之后比例差够大才弹提示；「忽略」关一次，`不再提醒` 之后不再弹。
   `切换比例并重连` 会走 `Browser viewport … (re-fit and reconnect)` + `Re-deriving the encoder size`。
4. 浮层底部三颗按钮 = 调试栏那三颗（断开回首页、重连重新握手、退出关掉应用）。
5. 地址只剩一条；点一下能看到全部候选，顺序应该是 Wi-Fi 在前、热点在后。

---

## 第 151 章 黑屏是 ICE 一次都没连上；静音是我不该给调试开关留例外

### 151.1 先看那串 ICE 状态

```
11:54:06.578 I/RTC: Decoder output -> WebRTC texture (true)
11:54:11.444 I/RTC: ICE CHECKING
11:54:11.591 I/RTC: Answer ready (2691B, 3 candidate(s), gathering COMPLETE)
11:54:16.449 I/RTC: outbound-rtp fps=null target=0kbps limit=bandwidth sent=0KB
11:54:26.590 I/RTC: ICE FAILED          ← 15 秒超时
11:54:28.959 I/RTC: Answer ready (2796B, 4 candidate(s), gathering COMPLETE)
11:54:43.994 I/RTC: ICE FAILED          ← 又是 15 秒
```

对比 10:43 那次能出画的会话：

```
10:43:31.689 I/RTC: ICE CHECKING
10:43:31.734 I/RTC: Answer ready (2582B, 2 candidate(s), gathering COMPLETE)
10:43:31.749 I/RTC: ICE CONNECTED       ← 15 毫秒
```

**CHECKING → FAILED，从来到不了 CONNECTED。** `sent=0KB` 也一直不动 —— 编码器根本没被
要求发数据，所以浏览器那侧是一片黑（不是"花了""卡了"，是一个字节都没到）。

### 151.2 我们只做了单向的候选

第 147 章修的是「answer 里没有 `a=candidate` 就别发」——那只保证**浏览器知道我们在哪**。
反方向一直是赌：赌页面那份 offer 里带了自己的候选。

这次日志里 answer 有 3~5 个候选（我们这边 gathering 是好的），但 ICE 还是不通，
那就只剩一种解释：**我们不知道浏览器在哪** —— offer 里一个候选都没有，或者候选是
`<uuid>.local` 这种我们解析不了的名字。

于是补上反方向：

```
页面  pc.onicecandidate → ws.send('IC <mid>|<mline>|<candidate>')
服务端 addCandidate()   → 建好 PeerConnection 之前先排队，建好后 flush
```

排队是必须的：页面 gather 完就立刻逐条发，而 offer 还在等 `waitIce` ——
候选比 offer 先到是常态。（这一点第一版还写错了：`answer()` 开头就 `closePeer()`，
而 `closePeer()` 会清队列，等于把刚接住的候选全扔了。现在的顺序是「先接住快照 →
closePeer → 建 PC → 放回快照 → flush」。）

同时把 `waitIce` 的上限从 2 秒压到 600 毫秒：候选改成逐条送以后，"集齐再发"没有意义，
那 2 秒纯粹是用户点开浏览器后的黑屏时间。

### 151.3 把 mDNS 写进日志，别再靠猜

如果候选真是 `<uuid>.local`，native WebRTC 解析不了（`rtc_use_mdns` 在 Android SDK 里
默认不开），那这条路**只能**退回 MJPEG。但这一版没有任何证据能区分「没有候选」和
「候选是 mDNS」，所以加了这一行：

```
RTC: Offer received (3128B, 3 candidate(s) inside)
RTC:   peer candidate: candidate:1 1 udp 2122260223 192.168.31.23 51234 typ host ...
```

下次日志里看到 `xxxx.local` 就锁定是它，看到真实 IP 就是别的原因。**先能判断，再动手改。**

### 151.4 黑屏半分钟：失败要快

`FAILED` 之前那段 15 秒是 ICE 自己的超时，页面干等；三次重试就是 45 秒以上黑屏。
现在三层一起收：

```
页面看门狗   4 秒没出画就自己判失败（局域网正常建链是几十毫秒）
服务端        ICE FAILED 立刻 broadcast("ERR ice-failed")，别让页面等超时
重试次数      3 次 → 1 次，然后直接切 MJPEG
```

界面上的差别是「黑 3 秒」还是「黑半分钟」。退到 MJPEG 之后至少能看到画面（10fps），
它在浏览器模式下必须由服务端先把解码器挪回 SurfaceView（`browserFallbackToMjpeg()`，
第 148 章的教训），这条没动。

`FAILED` 和 `DISCONNECTED` 也分开了：后者可能只是切后台抖一下，拿它去切 MJPEG
会把本来能恢复的画面扔掉 —— 只有 FAILED 是不可逆的。

### 151.5 静音：不给调试开关留例外

用户连着两轮说同一件事，第二次说得很准：「**不是静音车机端，是静音手机端**」。

日志证明这台设备一直在出声（`AudioTrack opened … output speaker`、`playing`），
而且**没有** `AUD: Local output muted` —— 说明 `setMuted(true)` 根本没被调用。

原因是判据里那个例外：`browserMode() && localAudio() != true`。`localAudio` 是调试栏
「本机音频」那颗开关，用户以前调试时打开过、持久化留成了 true，于是浏览器模式下
"要不要静音"永远算成 false。日志被清过一次，那颗按钮的点击记录也就没了 ——
**一个调试开关能静默改变正式行为，这本身就是错的**。

改成：

```kotlin
au.setMuted(p.browserMode())      // 浏览器模式一律静音，没有例外
```

「本机音频」只在投屏模式（浏览器模式关着）下有意义；在浏览器模式下点它会给出
明确提示「这台设备始终静音，声音从浏览器出」，而不是让用户以为点开了就该有声音。

### 151.6 地址：一条 + 可点

功能上一版就有了（点击弹全部候选），但用户看不到 —— 那一行地址长得跟普通文字一样。
这次给它加下划线（`Paint.UNDERLINE_TEXT_FLAG`），提示区也写一行「点地址可看全部候选」。
**没有视觉线索的交互等于没有。**

### 151.7 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 12 项全过 |
| dex 抽查 | `peer candidate` / `Offer received` / `Remote candidate added` / `ice-failed` / `点地址可看全部候选` 各就位 |
| `aapt2 dump badging` | `versionCode='164' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点（下一份日志按这个顺序看）：

1. `AUD: Local output muted` 必须出现 —— 出现就说明这台设备真的不出声了。
2. `RTC: Offer received (…, N candidate(s) inside)` 和随后的 `peer candidate:` 那几行：
   - `N = 0` → 页面的 gathering 没跑，靠 trickle 补；
   - 地址是 `xxxx.local` → mDNS，RTC 这条路走不通，只能 MJPEG（那时我们应该在
     `ICE FAILED` 后 3 秒内切过去，屏幕上能看到画面）；
   - 地址是真实 IP → 那就不是候选的问题，继续往上查。
3. `Remote candidate added`：页面 trickle 过来的候选有没有被加进去。
4. 最好情况：`ICE CONNECTED` + `outbound-rtp fps=… sent=…KB` 一起出现。
5. 最坏情况：`ICE FAILED` → `画面连接失败，正在切换到兼容模式` → 有画面（MJPEG）。

---

## 第 152 章 候选拿到了，地址却是 172.19.0.1

上一章加的诊断行这次就派上用场了：

```
13:10:11.367 I/RTC: Offer received (5223B, 1 candidate(s) inside)
13:10:11.367 I/RTC:   peer candidate: candidate:… udp 2113937151 172.19.0.1 48148 typ host …
13:10:11.376 I/RTC: Remote candidate added from the queue: … 172.19.0.1 …
13:10:11.510 I/RTC: Answer ready (2616B, 2 candidate(s), gathering COMPLETE)
13:10:16.391 I/RTC: outbound-rtp fps=null target=0kbps sent=0KB
13:10:33.109 I/RTC: ICE FAILED
```

**双向候选生效了**（offer 里有 1 条、trickle 也加进去了），但 ICE 还是 15 秒超时。
原因写在那条候选里：`172.19.0.1`。

这不是车机的局域网地址，也不是回环 —— 这是**虚拟网卡（VPN / TUN）的网关地址**，
典型来源是设备上装着的代理软件（Clash 一类的 TUN 模式）。浏览器整条流量走 TUN，
它报出来的 host candidate 就是 TUN 网关；而我们的 UDP 从普通网卡发出去，
两边永远碰不到一起。**这不是代码能修的，是网络路径被 VPN 截了。**

所以这一版的取向变了：**别再死等**。

### 152.1 十秒收工，退回 MJPEG

ICE 自己的超时是 15 秒，页面再重试一次又是 15 秒 —— 用户看到的是黑屏半分钟。
局域网里 ICE 正常是几十毫秒，10 秒还没连上就是连不上了：

```kotlin
// ensureRtcVideo() 里，start() 成功之后
ui.postDelayed({
    if (rtcVideo === r && r.isRunning() && r.connectedAt <= 0L) {
        browserFallbackToMjpeg()      // 解码器挪回 SurfaceView + 起帧泵
        web?.broadcast("MJ")          // 页面立刻切过去
    }
}, RTC_GIVE_UP_MS)                    // 10 秒
```

页面收到 `MJ` 之后把 `rtcTries` 拉到 99 并关掉 PeerConnection —— **不许再抢回 RTC**。
现场就是这样：服务端被 ICE 反复失败逼退到 MJPEG，页面又自己试一次 RTC，再黑十几秒，
来回拉锯。

MJPEG 只有 10fps，但至少是画面。**能看 > 好看。**

给用户的行动建议也写在这里：车机（或跑本应用的那台设备）如果开着代理/VPN，
WebRTC 的 UDP 基本走不通；关掉代理再开浏览器模式，或者接受 MJPEG。

### 152.2 静音这条要能自证

上一版的判据已经是 `setMuted(browserMode())`，日志里却看不到 `Local output muted`
—— 用户中途清过一次日志，那条证据被一起清掉了。**一个状态只能在"变化的那一刻"
打日志，靠它自证是不可靠的。**

所以把状态挪进每秒一行的健康日志：

```
AUD: Audio health: … | volume 49/160 | local output MUTED | underruns 0 …
```

下一份日志只要看这一行：`MUTED` 就说明这台设备真的不出声了。
如果那时用户**还是**听到声音，那就是 CarLife 手机端（Car+）在自己播 ——
那是对端行为，车机侧没有协议手段关掉它（`0x18028` 只关模块，不关对端本地播放），
只能从手机那边关。这条边界必须说清楚，否则会一直当成我们的 bug 修。

### 152.3 比例按钮：别自己算尺寸，直接换档

上一版按浏览器视口算「建议尺寸」（长边 1920）。这次日志里它算出了
`suggest 1920×1920（1.00:1）` —— 视口是 914×1252（竖的）、设置是横屏，
`vh/vw = 1.37`，短边算出来 2630，被夹到 1920，于是**建议了一个正方形**。

用户的说法更直接：「切换比例的时候，直接改缩放分辨率跟屏幕分辨率。」

对，编码尺寸本来就只有这两档是现场验证过的（`EncodeSize`）。按视口现算一个
「1920×1298」发过去，手机端照样按自己的档位压回来 —— 白重连一次，画面没变，
用户只会觉得按钮没用。

所以：

```
删掉  browserSuggestSize() / applyBrowserViewport() / refitToBrowserSize() / SUG 指令
新增  页面按钮「缩放分辨率」「屏幕分辨率」→ 发 `SZ 0` / `SZ 1`
      服务端 applyBrowserSizeMode() 走与首页 pickResolution 完全相同的路径
```

`VW` 保留，但只写一行日志（视口多大、比例多少），不再参与任何计算。

### 152.4 地址：还是全列出来

「只显示一条 + 点击看全部」又失败了一次：用户反馈「还是只显示一个 IP 地址，
需要像之前那样显示全」。那一行不通时，第二条的存在感等于零。

改回多行（一行一个，带 `（Wi-Fi · wlan0）` 这样的来源）。地址通常 1~3 条，
多两行不影响什么 —— **能让用户一眼挑到能通的那条，比"界面干净"重要。**

### 152.5 首页加一颗按钮

「输出方式」藏在下拉里，得先知道它在那儿。首页「屏幕」组下面加一颗胶囊按钮：

```
未开启：浏览器模式        点击 → 开启 + 弹窗给出全部地址
已开启：关闭浏览器模式    点击 → 回到投屏画面
```

它和下拉里那一项写的是同一个 `Prefs.browserMode()`，两条入口不会打架。

### 152.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | **14 项**全过（含 `SZ 0` / `SZ 1`） |
| dex 抽查 | `local output ` / `Browser asked for the ` / `No ICE connection in ` / `关闭浏览器模式` 各就位 |
| `aapt2 dump badging` | `versionCode='165' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. `Audio health: … | local output MUTED` —— 有这一行就说明本机真静音了。
   如果没有这一行、或者有声音，把日志发回来（那是另一条链）。
2. 黑屏时长：最坏 10 秒后应该自己切到 MJPEG 出画（`No ICE connection in 10s`）。
   如果 10 秒后仍是黑的，说明 `browserFallbackToMjpeg()` 这条换面路径有问题。
3. 全屏后比例提示里点「缩放分辨率」/「屏幕分辨率」→ 日志出现
   `Browser asked for the scaled/screen size mode` + `Re-deriving the encoder size`。
4. 首页那颗「浏览器模式」按钮：开着时点一下回投屏画面；关闭时点一下给地址。

---

## 第 153 章 「WebRTC 又不生效」其实是被自己上一轮的放弃标记卡住了

用户三条反馈里，中间那条最要命：「这个版本 webrtc 又不生效了」。日志里连一行
`I/RTC:` 都没有 —— 只有：

```
13:33:22.091 I/WEB: Browser mode: WebRTC ready
13:33:22.091 I/WEB: Frame pump started: 10fps, max width 1920, jpeg quality 70
```

`WebRTC ready`（工厂建好了）和 `Frame pump started`（MJPEG 管线起来了）同时发生，
中间没有任何 `Video path ready`、也没有 `Cannot use WebRTC` —— 说明
`ensureRtcVideo()` 在 `r.start()` **之前**就 return null 了。

三个 return null 的分支里，`browserMode` 是 true、`useM3` 是 false（日志里没有
任何 media3 相关行）。只剩下一个：

```kotlin
if (useM3 || rtcGaveUp) { return null }
```

**`rtcGaveUp` 是第 148 章加的「本轮会话别再碰 RTC」标记，而它只在 `stopBrowser()`
里清。** 浏览器模式下「重连」「断开」「切页面」都不走 `stopBrowser()` —— 于是一旦
有一次 ICE 失败（上一次会话的 `172.19.0.1` 就是），这个标记就跟着进程活到下次冷启动，
期间所有重连都只能得到 MJPEG。用户看到的就是「上一版 WebRTC 还能试，这一版彻底不生效」。

修法：**用户主动重连 / 主动断开就是「按新的条件再谈一次」**，两处都把标记清掉
（`reconnectImpl` / `stopConnect`），清完立刻 `syncBrowserMode()` 重建 RTC 通道。
并且 `ensureRtcVideo()` 的每个 return null 都补一行日志 —— 这条路径曾经**静默**返回
null，排查时只能靠猜，那是最坏的一种失败方式。

### 153.1 首页那颗按钮放错地方了

用户说的是「在 3 个按钮的基础上新增一个」——**浏览器浮层底部那三颗**（断开 / 重连 /
退出），不是首页。他加的其实是第四颗「首页」（调试栏里那颗的对应物：链路不动、
浏览会话也不停，只是回去看首页）。

首页那颗按钮与它的 `Actions.onToggleBrowser`、`setBrowserMode()` 一起删掉。
浮层现在是：**首页 · 断开 · 重连 · 退出**，行为与调试栏一一对应。

### 153.2 两档的基准 = 浏览器**全屏**的物理像素

`屏幕分辨率` / `缩放分辨率` 原来是按「跑本应用那台设备的屏幕」算的 —— 在浏览器模式
下这没有意义，画面是铺在浏览器窗口里的。

现在页面报自己有多大：

```js
var dpr = window.devicePixelRatio || 1;
ws.send('VW ' + (innerWidth*dpr|0) + ' ' + (innerHeight*dpr|0) + ' ' + (fsElement()?1:0));
```

- **乘 dpr**：CSS 像素是 dp，第 150 章就是栽在这里（`362x624`）。
- **只有 full=1 才被采纳**：不全屏时地址栏、标签栏还占着几百像素，拿它当基准，
  投屏画面会比窗口小一圈。

服务端收到就把它当成「车机屏幕有多大」（`browserFull`），`encodeScreenSize()` 在
浏览器模式下直接返回它，于是两档自动跟着走：

```
屏幕分辨率    EncodeSize.fit(全屏尺寸)                  例：1292×914
缩放分辨率    长边压到 1920，比例不变                    例：1920×1358
```

方向不重排 —— 全屏的宽高就是实际朝向。**这里不自动重连**：`0x18007` 不补发，
用户点页面上那两个档位按钮时才重连，那一步会把新值带过去。

### 153.3 静音这条已经能自证了

上一版塞进健康行的 `local output MUTED` 这次出现了：

```
AUD: Audio health: … | volume 49/160 | local output MUTED | output speaker …
```

**本机这一路确实是 0 音量在跑。** 用户仍听到的声音来自 CarLife 手机端（Car+）的
本地播放 —— 那是对端行为，车机侧没有协议手段关掉（`0x18028` 只关模块，不关对端
本地外放）。这条边界写在这里，免得下一轮又当成我们的 bug 去改。

### 153.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 14 项全过 |
| dex 抽查 | `WebRTC video path skipped` / `Browser video path: ` / `Browser fullscreen ` / `another chance this session` 各就位 |
| `aapt2 dump badging` | `versionCode='166' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. `WEB: Browser video path: WebRTC` —— 这一行是判断「RTC 到底起没起」的最快入口；
   如果是 `MJPEG (rtcVideo=null)`，紧跟着的 `I/RTC: WebRTC video path skipped: …`
   会说明是被哪个条件挡的。
2. 点一次「重连」之后应该出现 `RTC: Reconnect: WebRTC gets another chance this session`。
3. 浏览器**全屏**之后，日志里会出现 `Browser fullscreen WxH (…:1) is now the encoder basis -> …`；
   这时点页面上的「屏幕分辨率」或「缩放分辨率」，`0x18007` 报的就该是这两个值之一。
4. 浮层底部应该是四颗：首页 · 断开 · 重连 · 退出。

---

## 第 154 章 静音失效的真凶：新建音轨时那句「以防万一」的 setVolume(1f)

用户这句话说得很重：「浏览器模式，手机端还是还是还是有声音啊！」——而且上一份日志里
`local output MUTED` 明明一直在打。状态是静音的、声音也一直在，说明**被静音的不是
它实际用的那条轨**。

翻 `CarlifeAudio` 建轨那段，找到了：

```kotlin
val tk = bb.build()
if (muted) {
    tk.setVolume(0f)          // ← 按状态静音
}
track = tk
trackGen++
try {
    // 以防上一次重建时被谁设过 0（AudioTrack 的音量是每实例的）
    tk.setVolume(1f)          // ← 又设回满音量
} catch (ignored: Throwable) {
}
```

**`AudioTrack` 的音量是每个实例各自的**，新 build 出来的实例本来就是 1.0，
不存在「上一次设过 0」这种情况。所以那句唯一的实际作用，就是把刚按 `muted`
设好的 0f 覆盖回 1.0。

于是：
- `setMuted(true)` 只对**当时已存在**的 track 生效；
- 浏览器模式下 `muted` 在建轨**之前**就为 true → 建轨时先 0f 再 1f → **满音量**；
- 健康日志打的是 `muted` 这个标记，不是轨的实际音量 → 日志一直显示 `MUTED`。

这条 bug 从我第一次加静音就在，每次重建轨（通话后、换音频格式）都会再中一次。
这也解释了为什么前两轮把判据从「有远端页面」改成「浏览器模式一律静音」毫无效果 ——
判据一直是对的，是**执行**被覆盖了。

修法就是删掉那句（`if (muted) setVolume(0f)` 保留在 build 之后），并写清楚为什么
不能再加回来。

### 154.1 其余四条

- **四个按钮都不要强调色**：`重连` 原来是 primary，改回普通（四颗长得一样，
  靠位置区分就够，强调色在车机上反而抢眼）。
- **地址默认一条、点击展开其余**：`browserUrls()` 按 `browserUrlExpanded` 只取
  `all.take(1)`（wheelplay 就是排好序取第一个），下面补一行「点这里看全部 N 个地址」，
  点一下展开、再点收起。上一版直接全列，把状态卡撑得很高。
- **首屏灰色遮罩**：浏览器的自动播放策略要一次用户手势才肯放画面和声音，在此之前
  用户看到的就是「黑屏 + 没声音」。现在铺一层 62% 黑底写明「点击画面开始投屏」，
  点完它自己消失，并顺手进全屏、解锁 AudioContext。
- **改分辨率后黑屏**：根因是 RTC 在 VPN 环境下必然失败，而「改分辨率 → 重连」
  会盲目重建 RTC，于是又黑 10 秒。现在 `rtcFailCount` 记住本次运行失败次数：
  一次失败还允许重连再试；**两次之后重连不再重建 RTC**，稳稳留在 MJPEG
  （`stopBrowser()` 时清零，切输出方式或冷启动会重新尝试）。

MJPEG 的默认帧率从 10 提到 15：采集端是「上一帧没编完就丢」，调高不会把机器拖垮，
简单画面（列表、导航）能真跑到 15，复杂画面自动掉回 10 左右。

### 154.2 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 14 项全过 |
| dex 抽查 | `点击画面开始投屏` / `点这里看全部` / `已改用兼容模式约 10 帧` 各就位 |
| `aapt2 dump badging` | `versionCode='167' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. **浏览器模式下手机这台设备应该彻底没声音了**（这是第 154 章修的那条）。
   如果还有，那就只能是 CarLife 手机端 App 自己在放，届时把日志发我。
2. 改分辨率不再黑：点「缩放分辨率/屏幕分辨率」后画面最多断一下，直接回来
   （`RTC: Reconnect: WebRTC already failed N times this run, staying on MJPEG`）。
3. 首屏应该先看到一层灰底「点击画面开始投屏」。
4. 地址默认一条，点它变成全部（再点收起）。

---

## 第 155 章 热点下 WebRTC 不生效：上一次会话把解码器交给了 media3

日志第一屏就写着答案：

```
16:53:11.041 W/RTC: WebRTC video path skipped: media3 is driving the decoder
16:53:11.041 I/WEB: Frame pump started: 15fps, max width 1920, jpeg quality 70
16:53:11.041 I/WEB: Browser video path: MJPEG (rtcVideo=null)
...
16:53:15.973 I/RTC: Video path ready: 1920x1356 ...      ← 4 秒后又能建了
16:53:26.567 I/RTC: ICE CONNECTED                        ← 热点下 ICE 其实是通的
```

两个结论，都跟「热点」无关：

1. **热点本身没问题** —— 16:53:26 `ICE CONNECTED`，之后 `outbound-rtp fps=48/36/50`。
2. **真正的拦路虎是 `useM3`**。`ensureRtcVideo()` 的第一道门是 `if (useM3) return null`，
   而 `useM3` 会被 `fallbackToM3()`（本地解码连续不出帧时的自救）置上，**一旦置上就
   陪着这个进程活到下次冷启动**（用户设置里明明是「本地解码」）。

媒体3 这条路的输出面在 ExoPlayer 手里，我们拿不到 —— 也就没有帧能喂给 WebRTC。
所以「浏览器模式」和「media3 引擎」是互斥的，而代码里没人告诉它们这件事。

修法两条：

```kotlin
// fallbackToM3()：浏览器模式下不许自动切
if (prefs?.browserMode() == true) {
    AppLog.w(TAG, "Not switching to media3 in browser mode (it would kill WebRTC): $why")
    return
}

// ensureRtcVideo()：已经有 useM3 的话，先切回本地
if (useM3) {
    fallbackToLocal("browser mode: WebRTC needs the decoder's surface")
    if (useM3) return null
}
```

### 155.1 1280 这一档，以及「浏览器模式默认 1280」

`EncodeSize` 加 `SIZE_SCALED_1280 = 2` / `SCALE_LONG_EDGE_1280 = 1280`，
「投屏画面」下拉从三项变四项：

```
缩放分辨率（1920 长边，1920×880）
缩放分辨率（1280 长边，1280×586）
屏幕分辨率（…）
随车联设置（…）
```

**默认档按模式走**（`CarlifePlusLink.defaultSizeMode()`）：

```
浏览器模式 → 1280 长边    窗口本来就比车机屏小一圈，1920 在那个窗口里看不出差别，带宽翻倍
其它模式   → 1920 长边    维持原来的「缩放分辨率」默认
```

用户自己选过就不看默认 —— 这是 `sizePref != SIZE_UNSET` 的语义。

页面上的「缩放分辨率」按钮在浏览器模式下也映射到 1280：点了不该从 1280 跳到 1920
（画面没变清楚，带宽先翻倍）。

### 155.2 「刚连上有点卡」

同一条日志里能看到完整曲线：

```
16:53:11   MJPEG 先顶 4 秒（useM3 拦着 RTC）
16:53:16.872  第一张 IDR 到手（开局要等对端下一个关键帧）
16:53:31   fps=13.0  target=4789kbps
16:53:36   fps=48.0  target=6065kbps
16:53:51   fps=37.0  target=12000kbps
```

三件事叠在一起：先是 MJPEG 顶了几秒、然后等 IDR、最后带宽估计从 4.8M 爬到 12M。
第 1 条这版已经掐掉了（浏览器模式不会再有 media3），后两条是 WebRTC 的固有节奏：
`applyBitrate` 在 ICE CONNECTED 后会再设一次，剩下的交给 BWE 自己爬。

### 155.3 遮罩：画面要一直在动，只有声音和全屏需要那一下

上一版的遮罩是 62% 黑底 + 居中大字 —— 用户的原话是「画面不需要点击才会动，
声音跟全屏需要」。说得对：`<video muted>` 本来就允许自动播放，被挡住的是
AudioContext 和全屏申请。

所以改成：

```
透明度  0.62 → 0.22（画面在下面看得清清楚楚）
位置    居中大字 → 底部一枚胶囊
文案    「点一下开启声音和全屏 / 画面会照常播放，声音要一次点击才能放」
```

点完它自己消失，同时 `fsAuto()` + `unlockAudio()` —— 一次手势把两件事都办了。

### 155.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 14 项全过 |
| dex 抽查 | `needs the decoder` / `Not switching to media3 in browser mode` / `缩放分辨率（1280 长边` / `点一下开启声音和全屏` 各就位 |
| `aapt2 dump badging` | `versionCode='168' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

真机看点：

1. 浏览器模式开局就应该看到 `I/RTC: Video path ready` + `Browser video path: WebRTC`，
   **不该**再出现 `media3 is driving the decoder`。
2. 热点连接时 ICE 应该连上（`ICE CONNECTED` → `outbound-rtp fps=…`）。
3. 「投屏画面」下拉现在是四项；浏览器模式下默认那一项是「1280 长边」。
4. 首屏遮罩很淡，能看到画面在动，只提示「点一下开启声音和全屏」。

---

## 第 156 章 撤掉 1280、把开关搬到页面上、HEVC 这条先说清楚

### 156.1 1280 整档撤掉

上一版加的第二档缩放（1280）用户不要，整段回退：`SIZE_SCALED_1280` /
`SCALE_LONG_EDGE_1280` 常量、`Prefs` 的校验分支、`CarlifePlusLink.setBrowserHint()`
与它的两处调用、下拉里的第四项，全部删掉。「投屏画面」回到三项、默认仍是缩放 1920。

### 156.2 HEVC：这条路现在走不通，但可以量出来是卡在哪

`0x18007` 只有三个字段（宽、高、fps）加一个 `needAdapterScreen`，**没有编解码协商位**；
对端编的就是 H.264。WebRTC 那边 webrtc-sdk 150 也没有开 H.265 的编码路径。
所以「换成 H.265」这一版做不了 —— 给一个选了没反应的开关，比不给更糟。

用户的真实疑问其实是「不清楚卡在浏览器还是 APP 编码」，这个能回答，而且不用猜：

```
服务端日志  RTC: outbound-rtp fps=44   ← 编出来、发出去多少
页面实测    面板里的「实测帧率」        ← 浏览器真正解出来并送去显示多少
```

页面面板里的帧率用 `vv.getVideoPlaybackQuality().totalVideoFrames` 的增量算
（MJPEG 时数 `onload` 次数）—— 这是**真正被解码并送显示**的帧数，比任何 stats 都实在。

- 两边接近（比如 44 对 40+）→ 瓶颈不在编码，画面就是那个帧率
- 服务端高、页面低 → 浏览器解不动（解码能力/渲染），该降分辨率或换 MJPEG
- 两边都低 → 链路或对端编码

### 156.3 开关搬到页面上

右上角加一个 ⚙，展开四个只读/可点项：

```
自动全屏    开 / 关          （localStorage 记住）
视频通道    自动 / 只用 MJPEG （存 localStorage，切换后整页重来）
编码格式    H.264            （只读：对端定的，没有协商位）
实测帧率    — fps            （见 156.2）
```

「只用 MJPEG」选上后，页面连上时先给服务端发 `MJ`（让解码器挪回 SurfaceView），
再拉 `/stream` —— 不走 RTC，省掉那条必然失败的建链。

### 156.4 全屏还要再点一次

`requestFullscreen` 要的是「用户激活」，而部分车机 WebView 只认 `click`，
不认 `pointerdown`。上一版遮罩把 `tapStart` 挂在 pointerdown 上，结果就是
「点了有声音、全屏还得再点一次」。

现在遮罩只挂 `click`（pointerdown 仅用来 `stopPropagation`，防止把这一下转发给手机）。

### 156.5 44.1kHz 这条先记着

`NavMix` 那条播报链路里已经按 `dstRate` 做重采样（`step = 48000/dstRate`），
主轨本身也是按对端报的采样率建轨（日志 `Audio format 48000Hz` → 建 48000 的轨）。
「44.1kHz 声音异常」需要更具体的现象才能定位：变速（音调变高/变低）＝采样率错配，
杂音/爆音＝位深或声道错配，断续＝缓冲不足。下一份日志里请看
`Audio format 44100Hz …` 之后紧跟的 `AudioTrack opened: …` 两条是否一致。

### 156.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **471 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过 |
| 页面行为桩 | 14 项全过 |
| dex 抽查 | `实测帧率` / `只用 MJPEG` / `自动全屏` / `H.264` 各就位 |
| `aapt2 dump badging` | `versionCode='169' versionName='0.3.0'` |
| 签名 | `bc748e46…`（可覆盖安装） |

---

## 第 157 章 花屏是我们自己丢出来的：一张 P 图 = 后面全部帧的参考

用户两份日志，一份 0.2.0（11-12 21:39）、一份 0.3.0（11-15 01:17）。第二份里
`I/DEC:` 一行都没有、也没有任何 W/E —— 但那恰恰说明**丢帧这条路不打印日志**，
只能从计数器看到。第一份里留下了铁证：

```
21:33:09.938 W/DEC: No input buffer available, frame dropped (occurrence 1)
21:33:10.010 W/DEC: No input buffer available, frame dropped (occurrence 2)
21:33:35.108 W/DEC: No input buffer available, frame dropped (occurrence 3)
21:33:34.985 W/DEC: Decoder stalled: 11267ms without a single frame
                    (fed 82, rendered 81, dropped 19) - recreating it
```

`dropped 19`：82 帧里丢了 19 帧。而第二份日志里 IDR 的间隔是 **3303 / 4433 / 5449ms**。

### 157.1 为什么丢一帧 P 图会花好几秒

H.264 的 P 图只编码「和参考帧的差别」。丢掉中间任意一张，后面每一张的残差都会
被贴到一个**错的**参考上：硬解不会报错、不会丢帧、也不会重启，它就是照着错的
参考画下去 —— 屏幕上一块块绿/灰/花的脏区，**一直到下一个 IDR 才自愈**。
IDR 间隔 3~5 秒，所以「卡一下」的观感是「花好几秒」。

这就是为什么这条 bug 修了三次都没修干净：每次都在改缓冲深度（8 → 30 → 30 帧），
而**丢帧的行为本身**一直没变。

### 157.2 三条丢帧路径，全部改掉

```kotlin
// ① 队列满：原来是 queue.pollFirst()
if (queue.size >= MAX_QUEUE) {
    val n = queue.size
    queue.clear()            // 整段丢
    needKey = true           // 关闸，只放行下一个 IDR
    dropped += ...
}

// ② 拿不到输入缓冲：原来直接 dropped++
var idx = c.dequeueInputBuffer(8_000)
if (idx < 0) {
    repeat(2) { drain(c); idx = c.dequeueInputBuffer(8_000) }   // 先取输出腾地方
}
if (idx < 0) dropToKey("no input buffer after 3 tries")          // 真卡住才整段丢

// ③ 单帧大于输入缓冲：按 NAL 拆开喂时补 BUFFER_FLAG_PARTIAL_FRAME
```

`MAX_QUEUE` 同时从 8 提到 24（≈0.8 秒）：它只用来吸网络突发，正常解码时队列本来就是空的。

### 157.3 「要么全解，要么只丢显示」—— 真正省帧的地方在输出侧

队列满的根本原因是「解码跟不上到货」。但**没必要为了追帧去丢输入**：
同一批里解码器吐出好几张时，只让**最新那张上屏**就够了：

```kotlin
if (pending >= 0) {
    c.releaseOutputBuffer(pending, false)   // 只丢显示
    skipped++                               // 参考还在，后面照样解得对
}
pending = idx
...
c.releaseOutputBuffer(pending, true)        // 一批里最后一张上屏
```

`releaseOutputBuffer(idx, false)` 只是不进 BufferQueue，那帧**已经完整解码**、
参考帧也在。所以画面只是「跳一下」，绝不会花。HUD 里现在有两个数：

```
解码 12345　丢 0　跳 37　29fps
```

`跳` 是正常的（追帧时的显示丢帧），`丢` 必须是 0。

### 157.4 拼帧层的两处「半张图」

`AvcStream` 里丢掉半张图之后原来只是「从下一个图起点继续」—— 而紧接着那张图
参考的正是被丢掉的那半张。两处都补了关闸：

```
requestResync()  → dropPending() + awaitKey = true
split() 里丢掉 leading residue → awaitKey = true
```

自测里对应的那条断言也从「从下一个图起点重新开始（1 个 VCL）」改成
「参考链断过之后 P 图不许放行」。

### 157.5 media3 那条路同样改了

`M3VideoSource` 的 `staging.pollFirst()` 是同一个毛病。改成「整段丢 + 关闸等 IDR」，
并且把闸门状态通过 `awaitingKey()` 透到 `M3Decoder`，免得界面层那套
「3 秒没新帧就判卡死、切回本地解码」的看门狗把它误判成卡死。

### 157.6 让下一次不用再猜

新增每 15 秒一行：

```
VID: fed 8123 | rendered 8090 | skipped 33 | dropped 0 | resync 0 | decoder opens 1 | 29fps
```

判读：

| 现象 | 结论 |
|---|---|
| 花了，`resync` 在涨 | 是我们丢的（这版应该不再出现） |
| 花了，`resync` 一直是 0、`dropped` 也是 0 | 不是我们的解码链路 → 看对端编码/链路 |
| `skipped` 一直涨、fps 上不去 | 解码跟不上：降档位（屏幕分辨率 → 缩放分辨率） |
| `decoder opens` 一直涨 | 解码器在反复重建，先查 Surface 与引擎切换 |

### 157.7 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **474 通过 / 0 失败**（新增 3 条：断链后 P 图不放行 / 闸门状态 / 关键帧后放行） |
| dex 抽查 | `dropped the rest of this GOP` / `VID: fed ` / `waiting for the next key frame` 各就位 |
| `aapt2 dump badging` | `versionCode='170' versionName='0.3.0'` |
| 签名 | `aec0b047…`（与 0.2.0 同一个 keystore，可覆盖安装） |

真机看点：

1. HUD 的「丢」应该常年是 **0**，追帧时「跳」会涨 —— 这是正常的。
2. 花屏如果还出现，先看 `VID:` 那行的 `resync` 是不是 0。
3. 弱网/大动作场景下画面会**定格一下**（等下一个 IDR）而不是花掉 —— 这是这版
   刻意的取舍：宁可停一帧，也不给一张脏的图。

---

## 第 158 章 浏览器声音：主线程逐点重采样 + 永远在追的 nextAt

日志先把「刚连上就卡」的账算清了 —— 那是上一章我自己的锅：

```
02:26:16.999 I/DEC: First key frame handed to the decoder (10289B ...)
02:26:17.025 W/DEC: Backlog full (24 frames waiting): dropped the rest of this GOP
02:26:19.109 I/DEC: First key frame handed to the decoder (140294B, 30 frames dropped before)
```

`needKey` 的闸门原来放在 `submit()`（解码线程），于是等关键帧的那两秒里，对端补发的
P 图**照样往队列里排**，24 帧的队列一眨眼就满，直接触发「整段丢弃」的重同步 ——
白等一个 IDR。闸门挪到 `feed()` 入口，这些帧连队都不排，刚连上不再黑两秒。

### 158.1 声音的三个毛病，一个根

页面原来的播放方式：主线程攒 4096 个采样 → **逐点**做重采样 → `createBufferSource`
排到 `nextAt` 播。三个后果都能听出来：

| 现象 | 原因 |
|---|---|
| 一卡一卡、有爆音 | 逐点换算跑在**主线程**上，而这个页面同时在收 WS、跑触摸、MJPEG 时还在解图 |
| 声音越来越滞后于画面 | `nextAt` 被主线程拖慢一次，后面每一块都排得更晚，延迟只增不减 |
| 跑十几分钟后开始跳/漏 | 没有时钟漂移修正，手机和浏览器两边晶振差几十 ppm |

### 158.2 换成 AudioWorklet 环形缓冲播放器

按 xcertplay（wheelplay）WebDisplays 那套改写：

```
主线程：整块 ArrayBuffer 直接 transfer 给音频线程（一个采样都不碰）
音频线程：Float32 环形缓冲 + 目标水位 80ms
          欠载过一次 → 目标加到 120/160/…最多 300ms
          水位偏差 → ±1% 变速（不是跳采样，听不出来）
          超过 600ms  → 直接跳到目标水位（切后台回来不补放旧声音）
```

目标水位与变速系数都照抄它的 `MIN=0.08 / MAX=0.3 / STEP=0.04 / LIMIT=0.6`、
`speed = 1 + clamp(error*0.05, ±0.01)` —— 这几个数是它现场调出来的，没必要重调。

`AudioWorklet` 起不来时（老 WebView）退回原来那套排期逻辑，至少还有声音。

另外补了 `dropAudio()`：断开、退出、`ws.onclose` 都把环形缓冲清掉 ——
不然下一次连上会先把上一次的旧声音放出来。

### 158.3 xcertplay 的 WebDisplays：读了，暂时不全搬

它比我们多走了一步：**不解码、不重编码**，把手机的压缩帧原样转给浏览器，浏览器用
WebCodecs 解。我们这边是「解到纹理 → WebRTC 再编一次」，一次多余的重编码就是车机上
那 10~13fps 的来源（同一份日志里 `outbound-rtp fps=13.0`，而渲染端是 21fps）。

全搬要三样东西，都卡在现在的工程约束上：

1. **HTTPS** —— WebCodecs 只在 secure context 可用。它自带 `web-display-tls.p12`
   起 HTTPS，浏览器要先点一次「继续访问」。我们这套是明文 HTTP，一加证书，
   用户每次换设备都要过一遍警告页。
2. **NanoHTTPD / NanoWSD** —— 它的服务端建在这两个库上。这个工程没有 Gradle、
   没有第三方依赖，只能用 `libs/jar` 里塞 jar 的方式引，等于给一个手写 HTTP
   服务的项目再叠一层。
3. **fMP4 封装** —— 不开 WebCodecs 就得走 MSE，页面里要现写 fMP4 分片（它写了 60 行）。

所以这一版只搬了**不需要动传输层**的那一半（音频播放器），视频那条留到下一轮 ——
要不要为它引入 HTTPS，得你点头。真要搬，顺序是：先 MSE（不需要证书，浏览器兼容性
最好，代价是 200~300ms 延迟）→ 再 WebCodecs（要证书，延迟能压到 100ms 以内）。

### 158.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **474 通过 / 0 失败** |
| 内嵌页面 | `node --check` 通过；行为桩 14 项全过（含 BYE/GO/SZ） |
| dex 抽查 | `carlink-audio` / `registerProcessor` / `audioWorklet` 各就位 |
| `aapt2 dump badging` | `versionCode='171' versionName='0.3.0'` |

真机看点：

1. 刚连上应该**不再黑两秒**：`Backlog full` 那条日志应该消失。
2. 声音：连续放十几分钟不该越来越滞后；点遮罩开始出声后不该有「一顿一顿」。
3. 若页面里 `AudioWorklet` 不可用，日志会走老路，声音质量回到上一版 —— 那时告诉我，
   我改成「MSE 优先」的路线。

---

## 第 159 章 浏览器画面：不再重编码，也不再解本机的码

上一条留下的判断是「浏览器这条路多了一次硬件重编码」。这一章把它拆掉。

### 159.1 为什么重编码是死路

同一份日志里两个数字放一起就够了：

```
02:26:20.942 I/RTC: outbound-rtp fps=13.0 target=5247kbps
02:26:29.901 I/DBG: VID: fed 796 | rendered 747 | ... 21fps
```

解码端 21fps，编码端 13fps —— **瓶颈在重编码**，不在链路也不在解码器。
而重编码唯一的作用是「让浏览器能通过 WebRTC 收到画面」，可我们要的画面本来就是
对端编好的那一份。所以最省的那一步是**一个字都不改地转出去**。

### 159.2 现在的链路

```
手机（对端） → VIDEO 通道 → AvcStream（拼帧） → WebSocket → 浏览器 MediaSource
                                    ↓
                        （本机不再解码、不再编码、不再抓帧）
```

- 服务端 `pushVideo(au, key)`：AU 原样入队，二进制帧 `[2][flags][annex-b]`
- 参数集 `pushVideoConfig(w,h,sps,pps)`：`[1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]`，
  新页面连上（`H`）时自动补发一份
- 页面：`toAvcc()` 把 Annex-B 改写成 4 字节长度前缀 → 封装成 fMP4 分片 → `appendBuffer`
- 音频帧也带上类型头（`[0][pad]`，补成 2 字节是为了让页面用 `Int16Array(buf,2)` 直接套在 PCM 上，不复制）

`startBrowser()` 里那句 `Rtc.ensure()` / `ensureRtcVideo()` 一起删了 —— 不再加载
webrtc 的 so、不再建 PeerConnection、不再有 ICE（VPN 环境下必挂的那条路整个不存在了）。

### 159.3 视频队列的丢法

视频不能像音频那样「丢最旧的」：丢一张 P 图，页面解出来就是花屏（第 157 章的老账）。
所以 `Ws.sendVideo` 有自己的预算：

```
字节预算 3MB / 180 帧；超了 → 队列清空 + videoKeyOnly = true + 发一条 VRESET
页面收到 VRESET → 清 MediaSource，等下一个关键帧重新起步
```

### 159.4 MJPEG 整条删掉

页面里的 `startMjpeg` / `/stream` 拉流 / `MJ` 指令 / 面板里的「视频通道」全删了。
目标浏览器都是 Chromium 内核，MSE 一定支持；真不支持时页面会说清
「这个浏览器没有 Media Source，放不了画面」——比给一条 10fps 的糊图强。

服务端 `FramePump` 也不再启动（`startBrowser()` 里那句 `attachPump()` 拿掉），
少一条 PixelCopy + JPEG 的常驻线程。

### 159.5 44.1kHz：把归一化挪到我们这边

用户的原话是「音频还是只有 48kHz 的正常」。播放器本身是按源采样率算的，
但「源采样率」这个变量一旦和对端实际送来的不一致，声音就会变调/变速 ——
而这种错在车机上没法现场判断。

所以 tap 出去之前先归一化（`tapNormalize`）：不是 48k/立体声就用
`Resample.Stream` 转成 48k/立体声；已经是就**原样透传**（不复制、不重采样）。
页面拿到的永远是 48000，`step = 1`，页面上不再有任何重采样。

### 159.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **474 通过 / 0 失败** |
| fMP4 封装测试（`.tmp/mse_test.js`，新） | **21 通过 / 0 失败** —— 递归校验每个 box 的长度自洽、avcC 布局、AVCC 改写 |
| 页面行为桩（`.tmp/pageharness.js`，扩写） | **15 项全过** —— 桩里补了 MediaSource/SourceBuffer，现在真的会走「参数集 → init → 关键帧 → updateend → 出画 → 比例提示」 |
| dex 抽查 | `MediaSource` / `avc1.` / `VRESET` / `H.264 直传` 各就位 |
| `aapt2 dump badging` | `versionCode='172' versionName='0.3.0'` |

真机看点：

1. 日志里不会再出现 `outbound-rtp` —— 那意味着这条路真的不编码了。
2. 画面延迟应该明显下降（少了一次解码 + 一次编码）；帧率跟着对端走（通常 30）。
3. 万一浏览器不支持 MSE，页面会直接说明原因，不再有 10fps 的糊图。
4. 44.1kHz 的对端：日志里会出现一行 `Browser audio: 44100Hz/2ch -> 48000Hz/2ch`。

---

## 第 160 章 浏览器里跑着上一版的页面

现象：升级之后打开浏览器，**只有声音没有画面**，还弹了一句「正在切换到兼容模式」。
可「兼容模式（MJPEG）」在 159 章已经从页面里删干净了 —— 出现这句话本身就说明
**页面不是这一版**。

### 160.1 为什么会跑到上一版

页面是本应用内存里的一段字符串，浏览器打开的是**它自己保存的那份文档**。
App 更新（覆盖安装）只会重启我们的进程，浏览器里那个标签页不会重载 —— 它继续跑
更新前的脚本，重连上来之后：

```
老页面:  ws.send('RTC <offer>')   →  新服务端：这条已删，不理
         ↓ 4 秒看门狗
         老页面: ws.send('MJ')     →  新服务端：也不理
         ↓
         老页面: startMjpeg()      →  /stream 没有帧泵了 → 黑着
```

声音照常有，因为 `CFG` 的音频格式没变、`S` 也照发。

**这是「页面与 App 必须同版本」这件事第一次真的咬人。** 之前每次改页面都顺手改了
协议，但只要用户刷新一次就好；这次是用户根本没刷新。

### 160.2 让老页面自己重载

新服务端遇到这两条**只可能来自老页面**的消息，就回一条 `GO`：

```kotlin
s.startsWith("RTC ") || s == "MJ" -> {
    AppLog.w("WEB", "This page is from an older build (it still speaks RTC/MJPEG); asking it to reload")
    sendText("GO")
}
```

`GO` 是老页面认识的指令（车机上「重连」按钮发的那条），它的处理就是 `location.reload()`
—— 重载之后拿到的自然是新页面。**旧协议成了「我该升级了」的信号**，不用额外握手。

页面的响应头本来就有 `Cache-Control: no-store`，所以手动刷新也一定拿到新版本。

### 160.3 顺手修的两个真问题

**① 参数集只发一次太脆。** 原来只在「尺寸变化」时发一次 `pushVideoConfig`，
页面要是在那之后才连上（或者建 MSE 失败重试一次），就再也拿不到参数集 ——
表现正好也是「有声音没画面」。现在**每张关键帧都补发一次**（几秒一次、几十字节），
页面侧对完全相同的一份参数集是幂等的（`sameBytes` 比对，不会重建 MSE）。

**② 解码器保持器空转。** `ensureCastVideo()` 每 700ms 判一次「解码器没在跑」然后
叫 `startDecoder()`；浏览器模式下本来就**没有解码器**，于是它每 700ms 叫一次、
`startDecoder()` 每 700ms 打印一行 `forwarding compressed frames` ——
日志里那一串就是它。现在 `browserPass()` 时直接退出。

### 160.4 下次分得清「没送出去」和「送出去解不开」

新增每 15 秒一行：

```
WEB: VIDEO forward: seen 812 | sent 812 | nobody 0 | queue-dropped 0 | key frames 24
```

| 读数 | 意思 |
|---|---|
| `seen` 在涨、`sent` 不涨、`nobody` 在涨 | 没有页面占着播放位（BUSY / 已退出） |
| `sent` 在涨但画面黑 | 送出去了，问题在页面（MSE / 参数集 / 浏览器） |
| `queue-dropped` 在涨 | 浏览器收得慢，队列整段丢了（等关键帧重来） |

另外 `Video config -> 1920x1080 (sps 18B, pps 4B)` 只在尺寸变化时打一次，
一眼能看出参数集有没有解析出来。

### 160.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **145 classes**，OK |
| `build-test.sh` | **474 通过 / 0 失败** |
| fMP4 结构测试 | **21 通过 / 0 失败** |
| 页面行为桩 | **15 项全过** |
| dex 抽查 | `older build` / `VIDEO forward` / `Video config ->` 各就位 |
| `aapt2 dump badging` | `versionCode='173' versionName='0.3.0'` |

真机看点：

1. 如果日志里出现 `This page is from an older build`，那页面会自己刷新一次，画面随后就来。
2. 15 秒一行的 `VIDEO forward` 里 `nobody` 应该是 0；不是 0 就是播放位没人占。
3. 升级后**手动刷新一次浏览器页面**永远是最稳的 —— 这一版之后不刷新也能自愈。

---

## 第 161 章 参数集帧少算一个字节，于是每张关键帧都被吞掉了

用户：「网页端没任何图像」。日志里有两行把这件事钉死了：

```
04:21:03.458 I/WEB: VIDEO forward: seen 2561 | sent 2265 | nobody 296 | queue-dropped 0 | key frames 0
04:21:09.693 E/DBG: Failed to process one access unit (93628B)
      (ArrayIndexOutOfBoundsException: src.length=4 srcPos=0 dst.length=30 dstPos=27 length=4
```

### 161.1 算术题

我写的参数集帧是 `[1][w:2][h:2][spsLen:2][sps][ppsLen:2][pps]`：

```
类型 1 + 宽高 4 + sps 长度 2 = 7
sps 占 7 .. 7+sps
pps 长度 2 → 7+sps .. 8+sps
pps 占 9+sps .. 9+sps+pps
总共需要 9 + sps + pps
```

而分配的是 `ByteArray(8 + sps.size + pps.size)` —— **少了一个字节**。
SPS 13B、PPS 4B 时数组 25 字节，`dstPos=27 length=4` 自然越界。

### 161.2 为什么它「安静」

`onAccessUnit` 外面有一层 `catch (Throwable) { AppLog.e("Failed to process one access unit") }`
—— 它本来是为了「一个 AU 出问题别把 VIDEO 读线程搞死」，这次正好把参数集拼接的
越界吞掉了，而且**连带着把同一张关键帧的 `pushVideo` 也跳过了**。

于是现象极其整齐：

- `seen` 一直在涨（P 帧照收）
- `sent` 也涨（P 帧照发）
- **`key frames 0`**：每张 IDR 都在拼参数集那一步炸掉
- 页面永远拿不到 SPS/PPS → 建不了 init segment → 黑着

`key frames 0` 这个读数是我上一章刚加的，这次直接指到了现场 —— 值得。

### 161.3 修法：把纯字节拼接抽出来，对着字节断言

新增 `WebFrames.kt`：`videoConfig()` / `videoFrame()` 两个纯函数，尺寸常量
`CONFIG_OVERHEAD=9` / `VIDEO_OVERHEAD=2`。`build-test` 里加了 15 条断言：

```
参数集帧总长 = 9 + sps + pps
类型字节 = 1、宽高是大端、SPS/PPS 长度字段、PPS 字节末尾不越界
255 字节的 SPS 也装得下
视频帧：总长 / 类型 / 关键帧标志 / payload 原样 / 太短或没参数集直接拒绝
```

这类「错一个字节就安静失效」的代码不该靠整机试。

另外把参数集那段**单独 try/catch**：它再出问题也不许连累同一张关键帧。

### 161.4 页面侧：闸门清早了

`onVideoFrame` 原来在「拿到关键帧」时就把 `vKeyOnly` 清掉，然后才判断
`mse` 有没有建好。可是 config 和那一帧是**同一批**发过去的：`startMse()` 里
`sourceopen` 是异步的，这一帧到达时 `mse.buffer` 还是 null → 关键帧被丢掉，
闸门却已经开了 → 后面从 P 图开始喂 → MediaSource 把这个片段整个丢掉 → 黑屏不报错。

改成：**只有真的把关键帧收下（进队列或进缓冲）才清闸**。

### 161.5 顺手把「MJPEG 兜底」的残骸清了

`ensureRtcVideo()` 里挂着「10 秒没连上就切 MJPEG」的定时器。它本该在浏览器模式下
根本不被调用，但进程刚起来那一瞬 `web` 还是 null、`browserPass()` 为假，
`startDecoder()` 就真的走了 RTC 那条 —— 于是车机上弹出一句
「已改用兼容模式约 10 帧」：**那句话对应的管线早就删了**。

两处收紧：

```kotlin
// ensureRtcVideo：浏览器模式一律不建（连定时器都不会挂上）
if (prefs?.browserMode() == true) return null

// browserFallbackToMjpeg：只留一行日志，不动管线、不弹提示
private fun browserFallbackToMjpeg() {
    AppLog.w("WEB", "RTC asked for the MJPEG fallback, but that pipeline is gone - ignored")
}
```

### 161.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败**（+15 条 WebFrames 断言） |
| fMP4 结构测试 | **21 通过 / 0 失败** |
| 页面行为桩 | **15 项全过** |
| `aapt2 dump badging` | `versionCode='174' versionName='0.3.0'` |

真机看点：

1. 15 秒那行里 **`key frames` 必须跟着 IDR 一起涨** —— 它一直 0 就还是参数集没送出去。
2. `Video config -> 1920x1080 (sps 18B, pps 4B)` 应该出现一次。
3. 车机上**不该再出现**「已改用兼容模式」这句话（那条管线已经不存在了）。

---

## 第 162 章 「一直显示 MJPEG 兜底」——那行字是浮层自己写的

用户说的是「车联小屏 APP，浏览器模式的页面，还是一直显示 MJPEG（兜底）」。
先纠正一个自己绕进去的判断：**这行字不是页面写的，是 App 浮层写的。**

```kotlin
t.text = if (rtcVideo?.isRunning() == true) "… WebRTC（硬件编码）…"
         else "… MJPEG（兜底）· … fps · … 帧已推送"
```

收缩到「压缩帧直传」之后 `rtcVideo` 永远是 null，于是这个 `else` 分支**永远**在执行 ——
浮层上就一直挂着「MJPEG（兜底）」，而实际上画面走的是页面里的 MediaSource。
**兜底早就没有了，是那行字还在说它存在。**

现在浮层写真实情况：

```
浏览器 1 个连接 · 压缩帧直传（页面解码）· 已送 2814 帧（关键帧 47）
还没有浏览器连上来 · 在上面那条地址打开
```

### 162.1 顺手把「旧页面」这条彻底堵死

上一章靠「页面发 `RTC`/`MJ` 就回 `GO`」来识别旧页面。但旧页面在
`window.RTCPeerConnection` 缺失时会**直接** `startMjpeg()`，一条消息都不发 ——
那种页面识别不到。

这一版加了个握手：

```
新页面：ws.send('H2')
服务端：收到裸 'H'（老版本只发这个）→ 回 'GO' → 老页面 location.reload()
        收到 'H2' → 正常发 CFG + 视频参数集
```

这样**任何**旧页面（不管它走哪条分支）都会被要求重载一次。

### 162.2 MSE 花屏：seek 和删缓冲都必须落在关键帧上

新版本浏览器里偶尔花屏，原因在两个地方都犯了同一个错 —— **拿时间当坐标乱跳**：

```js
if(lag>0.8) vv.currentTime = end-0.15;              // 可能落在 P 图上
if(currentTime-b.start(0)>8) buffer.remove(0, currentTime-4);  // 可能切掉正在用的 IDR
```

MSE 从 P 图开始解，浏览器只能从**它前面那个关键帧**重新解码；而那个关键帧要是刚被
我们删掉了，就只能一路花到下一个 IDR（3~5 秒）。

现在把每个关键帧的时间轴位置记下来（`mse.keys`），两个动作都只认它：

```js
// 跳：跳到「不晚于 end-0.15 的最后一个关键帧」
// 删：只删到「不晚于 currentTime-2 的最后一个关键帧」，绝不伸进正在播的 GOP
```

### 162.3 44.1 ↔ 48 切换时的卡顿：量出来是 1.1 秒的断音

日志里「Audio to browser」是个累计字节数，直接做差就能算：

```
04:38:01 10147KB   +880KB/5s（正常）
04:38:03.665  Audio format 44100Hz —— 切了
04:38:06 10821KB   +674KB/5s  ← 少了 206KB ≈ 1.17 秒的音频
```

也就是说**换格式那一下，音频断了一秒多**。原因在 `CarlifeAudio`：换格式会
`queue.clear()` + 重建 AudioTrack，而 `tap`（送给浏览器的那一路）是从同一个循环里
调用的 —— 循环在重建，tap 就断供；建不起来时还有一句 `Thread.sleep(800)` 兜底。

两条改动：

1. 换格式后的**第一次重试只等 150ms**（`quickRetry`），那条路上失败通常只是设备还没
   松手，等 800ms 纯属自己制造断音。
2. 给 tap 加了停顿统计：超过 300ms 就打一行
   `Browser audio: the tap paused for Nms (format switch / track rebuild?)` ——
   下次再卡，日志里直接给数。

### 162.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败** |
| fMP4 结构测试 | **21 通过 / 0 失败** |
| 页面行为桩 | **15 项全过**（含 H2 握手） |
| dex 抽查 | `Old page handshake` / `压缩帧直传（页面解码）` / `the tap paused for` 各就位 |
| `aapt2 dump badging` | `versionCode='175' versionName='0.3.0'` |

真机看点：

1. 浮层那行应该是「压缩帧直传（页面解码）· 已送 N 帧（关键帧 M）」，不该再出现 MJPEG。
2. 日志里出现 `Old page handshake ("H")` 就说明浏览器里那个标签页是旧的，它会自己刷。
3. 切 44.1/48 时如果还有卡顿，看 `the tap paused for Nms` 那行给了多少。

---

## 第 163 章 疯狂花屏：时间轴快了 6 倍，一帧只算 5 毫秒

用户这句评价信息量很大：「疯狂花屏，除此之外，画质比之前 webrtc 更好，也更流畅」。
—— 画质和流畅度都对，说明**链路和编码是对的**，坏的是**时间轴**。

### 163.1 一行代码，6.6 倍速

```js
var dur = mse.lastAt ? Math.max(5, Math.min(100, Math.round((now-mse.lastAt)/10))) : 33;
```

`/10` 是从 xcertplay 那边抄过来的习惯：它那边拿的是 **`arrivalUs`（微秒）**，
转 90kHz 时间刻度确实是 `/1000*90 ≈ /11`。而我们这里是 `Date.now()`，**毫秒**：

```
33ms 的帧间隔 → 33/10 → 3 → 被 Math.max(5,…) 夹到 5
时间轴按 5ms/帧 前进，真实是 33ms/帧 → 快 6.6 倍
```

后果是连锁的：`dts` 一路狂奔，写进 `tfdt`/`trun` 的时间戳远远超过真实时间 →
`buffered.end` 看起来永远在播放头前面很远 → 追直播边缘那段不停 seek →
每片新数据落点都在播放头「过去」→ Chrome 反复重缓冲、从最近的随机访问点重解 →
屏幕上一块块乱跳。**这就是「疯狂」花屏。**

修：`dur` 直接用毫秒，夹在 5..100；抽成 `frameDurationMs(now,last)` 并加 5 条断言
（`.tmp/mse_test.js` 现在 26 项）。

### 163.2 再给时间轴加一层平滑

单帧间隔本身有抖动（视频帧是从 WS 队列里成批出来的，可能连着来三帧再停 100ms）。
直接把原始值写进时间轴，它就是一条锯齿线 —— 播放头和真实数据持续错位。

```js
mse.fdur = mse.fdur ? (mse.fdur*0.85 + raw*0.15) : raw;   // 指数平滑
```

时间轴由「一阶平滑后的平均帧时长」推进，抖动被磨平，fps 变化又能跟上。

### 163.3 追直播边缘：seek 目标改回缓冲末端

上一版为了「只落在关键帧上」，把 seek 目标改成了 `lastKeyBefore(end-0.15)` ——
而关键帧间隔 3~5 秒，这等于**往回跳好几秒**，画面反复重播。其实没必要：
MSE 从缓冲里的任意位置起播，浏览器自己会退回它前面那个关键帧解码，而那个关键帧
我们**没有删**（删只删到 `currentTime-2` 之前的关键帧，见上一章）。

所以 seek 目标回到 `end-0.15`；只有「删缓冲」这条还坚持落在关键帧上。
倍速追帧也从 1.15x 收到 1.08x（1.15x 在视觉上已经能看出「快进」）。

### 163.4 换采样率的卡顿：量出来是 1.5 秒的真空

日志里 tap 的停顿统计直接把数给出来了：

```
05:00:38.830  Audio format 48000Hz 2ch 16bit
05:00:38.871  AudioTrack opened: 48000Hz 2ch 16bit   ← 建轨只用了 41ms
05:00:38.871  Browser audio: the tap paused for 1642ms
...
05:00:47.687  Audio format 44100Hz
05:00:47.720  Browser audio: the tap paused for 1496ms
```

**建轨 41ms，但 tap 空了 1.6 秒** —— 而且两次停顿都**结束在**格式日志那一刻，
说明停顿是从格式切换**之前**就开始的：对端（手机）在换采样率前后会停发一秒多，
不是我们的循环卡住。

那为什么「卡几秒才恢复」？页面那边的环形缓冲：先欠载（target 被抬高到最多 300ms），
接着对端补发的突发把缓冲灌一下（超过 LIMIT 就跳水位），播放头在两个状态之间来回摆
几秒才稳住。

修法不是调参数，而是**给它一个明确的断点**：

```
服务端  格式变了（configure 返回 true）        → resetPageAudio("audio format -> 44100Hz 2ch")
        tap 停顿超过 600ms                    → resetPageAudio("tap was silent for Nms")
页面    收到 ARESET → dropAudio()（AudioWorklet 环形缓冲清零、target 回 80ms、playing=false）
```

清干净之后是「一次 80ms 的重新起播」，而不是「带着半截旧数据追几秒」。
同时环形缓冲的溢出阈值 `LIMIT` 从 0.6s 放到 **1.5s**：换格式这段空档本来就有一秒多，
0.6s 会让它每次都跳一次水位（听感是「咔」一下 + 后面几秒不自然）。

### 163.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败** |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败**（新增 5 条 `frameDurationMs`） |
| 页面行为桩 | **16 项全过**（新增 ARESET） |
| dex 抽查 | `ARESET` / `reset their audio buffer` / `tap was silent for` 各就位 |
| `aapt2 dump badging` | `versionCode='176' versionName='0.3.0'` |

真机看点：

1. 花屏应该消失。若还有零星花，看 `VIDEO forward` 那行的 `queue-dropped` 是否在涨
   （涨＝浏览器收得慢，我们的队列整段丢了）。
2. 换采样率时日志会出现 `Asked 1 page(s) to reset their audio buffer (audio format -> …)`，
   之后应当**直接正常**，而不是卡几秒。
3. 画面不该再出现「快进/回放」的跳跃感（seek 目标已改回缓冲末端）。

---

## 第 164 章 音频不再经过声卡；画面开始自证

### 164.1 音频：把「声卡」从这条路上彻底摘掉

用户的原话是「切换采样率后本身会暂停一下，但音频还是卡顿，之后手动暂停音乐才恢复正常」。
日志把两件事分开了：

```
05:18:38.928  Audio format 44100Hz
05:18:38.957  AudioTrack opened: 44100Hz …       ← 建轨 29ms
05:18:38.957  the tap paused for 1543ms          ← 但 tap 断了 1.5 秒
05:18:48.292  blocks 3234 (audible 3105, silent 127)   ← 5 秒里冒出 102 个「全零块」
```

前两条说明断音不是我们建轨慢，是**对端在停发**；后一条更要紧：换采样率之后，
收到的 PCM 里开始混进大量整块全零。而 `tap` 是**在播放循环里**调的 —— 那个循环的
节拍由声卡决定：换格式要重建 AudioTrack、欠载要加深缓冲、队列满了要丢块、
`queue.clear()` 之后要等新数据。每一个动作都会让 tap 断一下，页面那边听到的就是
断断续续；而对端再补发时又一次性涌进来，环形缓冲被灌爆再跳水位 —— 于是「卡好几秒」，
直到用户暂停音乐（= 对端把流重启）才回到干净状态。

**根子在于「谁给音频打拍子」。** 网络到达才是音频真正的节拍；声卡只是**消费者**之一。
所以浏览器模式下干脆不让音频进声卡：

```kotlin
// CarlifeAudio.feed()
if (tapOnly) {
    var out = pcm
    if (navMix != null && navMix.pending() > 0) {   // 播报得混进来
        out = pcm.copyOf()
        navMix.mixInto(out, rate, channels)
    }
    tap?.invoke(out, 0, out.size)
    return                                          // 不排队、不建轨、不 write
}
```

判据由界面层给（`Prefs.browserMode() && !localAudio()`，进出浏览器模式时切换）。
好处是一串的：

- 换采样率不再重建任何东西 —— `configure()` 只改三个字段，页面根本不参与
- 声卡欠载 / 队列满 / 缓冲加深这些「与声音无关的断点」全部消失
- 少一条常驻的 `write()`，也少那份 CPU 和发热
- 页面拿到的是**满速、连续**的 PCM，抖动全交给它的环形缓冲（80ms 水位兜着）

「本机音频」那颗调试开关仍然有效：打开时 `tapOnly=false`，两处一起响。

### 164.2 画面：先承认上一章没修对

上一章把 `(now-lastAt)/10` 改成毫秒，以为花屏是时间轴快 6.6 倍。这一版日志证明
**改完还是花** —— 那个 bug 是真的（时间轴确实错），但不是唯一的、也不是主因。

这一章从日志里挖到一个此前一直忽略的事实：

```
05:17:42.229  IDR #36 (3230ms since the previous one)
05:18:21.211  IDR #58 (7568ms since the previous one)
05:18:36.518  IDR #59 (15307ms since the previous one)
```

**对端的 IDR 间隔是 3～15 秒**（不是我以为的 2 秒）。这意味着：参考链只要断一次
（少一帧 P、被 seek 到没有关键帧的位置、缓冲被删到 GOP 中间），画面就要**花 3～15 秒**
才自愈。所以这条路上「偶尔丢一帧」的代价被放大了十倍，任何一点小疏漏都会表现成
「疯狂花屏」。

据此收紧了四处，每一处都能独立造成一次断链：

1. **不再用倍速追帧**。上一版 `lag>0.3` 就 1.08x —— 数据是按真实时间到货的，
   加速只会把缓冲抽干 → 欠载 → 停一下 → 再抽干。现在**恒 1.0x**。
2. **seek 门槛 0.8s → 2.0s**，目标离末端 0.3s。正常延迟本来就在 0.3~0.8 秒，
   0.8s 那条线会让它每隔几秒跳一次，每次都从关键帧重解。
3. **删缓冲**从「当前播放位置前 2 秒」改成「前 10 秒且播放超过 20 秒才删」——
   之前那条线薄得能切进正在播的那个 GOP。
4. **`QuotaExceededError` 不再重建 MSE**。以前 append 抛异常就 `resetPlayback()`，
   那是一次黑屏 + 从头再来；现在只把老数据从关键帧处切掉再重试。
5. 追加缓冲一次最多 1.2MB（一个 6MB 的 `appendBuffer` 要做一次大拷贝，
   主线程卡住的几百毫秒里后面的帧全在排队）。

### 164.3 让画面自己报数

这一章真正的收获是**不再靠猜**。页面每 2 秒把一行自检发给服务端，服务端写进日志：

```
WEB: Page video: ready=1 ap=214 stall=3 seek=0 quota=0 reset=0 q=0 vw=1920 t=41.23 d=1234/2 buf=38.10-42.90/1
```

| 字段 | 意思是 | 怎么读 |
|---|---|---|
| `ap` | 追加次数 | 30fps 时每 2 秒该涨 60 左右 |
| `stall` | `waiting` 事件数 | 涨 = 缓冲被抽干（我们放太快或数据没到） |
| `seek` | 我们主动跳了几次 | 涨 = 时间轴/延迟在飘 |
| `quota` | 缓冲满 | 涨 = 页面追不上，在丢老数据 |
| `reset` | 重建 MSE 次数 | 涨 = 出过致命错（黑一下） |
| `vw` | `videoWidth` | 0 = **一帧都没解出来**（参数集/init 的问题） |
| `d=总/丢` | 解码器吐了多少、丢了多少 | 丢在涨 = 解码器跟不上，与链路无关 |
| `buf=a-b/n` | 缓冲区间 | `n>1` = 时间轴中间有洞（关键！） |

`buf` 的分段数是最直接的判据：**如果 `n>1`，说明我们自己把时间轴戳出了洞**，
播放头跨洞时必然卡一下，而跨过去之后的第一个 P 图没有参考 —— 花到下一个 IDR。
这一行下次就能回答「花屏到底是我们造的还是对端造的」。

JSON 里另外加了 `config N`（参数集推了几次）：它必须跟着关键帧涨，
否则页面拿不到 SPS/PPS。

### 164.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败** |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败** |
| 页面行为桩 | **16 项全过** |
| `aapt2 dump badging` | `versionCode='177' versionName='0.3.0'` |

真机看点：

1. 换采样率时**声卡那一路应该完全没动静**（`AudioTrack opened` 这条日志会消失，
   因为浏览器模式下根本不建轨）；页面听到的只是那 1.5 秒的对端停顿。
2. 日志里每 2 秒一行 `Page video:` —— 花屏时看 `buf` 的分段数和 `d=` 的丢帧数，
   这两个数能一次分清「我们造的花」还是「解码器/对端的花」。

---

## 第 165 章 页面一直是旧的 —— 握手带上构建戳

### 165.1 上一章的视频改动根本没跑过

这一版日志里**一行 `Page video:` 都没有**。那行是上一章刚加的自检，每 2 秒一条 ——
它不在，只有一个解释：**浏览器里跑的不是这一版的页面**。

再对一下时间线就更清楚了：`info.txt` 写着 build `05:28`（= 上一版），而上一版对
画面的三处收紧（恒 1.0x、seek 门槛 2.0s、删缓冲只在播放超过 20 秒时）全在**页面脚本**里。
也就是说，用户看到的「花屏概率低了」完全是音频那条改动带来的，
**画面那三处一次都没生效**。

这不是第一次栽在这上面（第 160 章、第 162 章各一次）。前两次靠「页面发不发
`RTC`/`MJ`」「发不发 `H`」来猜，都只能覆盖一部分旧页面。

### 165.2 这次改成对版本号

页面脚本里写死自己的构建戳（编译期插值），握手时带上来：

```js
ws.onopen=function(){ started=1; ws.send('H2 ${Ver.STAMP}'); };
```

服务端拿它和本 APK 的 `Ver.STAMP` 比，不一致就回 `GO`（页面收到 `GO` 就是
`location.reload()`）：

```kotlin
s.startsWith("H2") -> {
    val pageBuild = s.substring(2).trim()
    if (pageBuild != Ver.STAMP) {
        AppLog.w("WEB", "Page build \"…\" != app build \"…\", asking it to reload")
        sendText("GO")
        return
    }
```

从此**每次覆盖安装，浏览器里的页面都会自己重载一次**，日志里也留下了证据。
这类「代码改了、跑的还是旧脚本」的问题不会再出现。

### 165.3 顺手清掉「每次 Surface 重建都重同步一次拼帧器」

日志开头有三行：

```
05:39:23.811 I/AVC: Dropped a half frame, resyncing at the next key frame
05:39:25.003 I/AVC: Dropped a half frame, resyncing at the next key frame
05:39:26.456 I/AVC: Dropped a half frame, resyncing at the next key frame
     → 之后 Key frame arrived (dropped 28 / 38 frames meanwhile)
```

`requestResync()` 挂在「Surface ready」「重建 SurfaceView」「切引擎」「停链路」这些
路径上 —— 全部是**本机解码器**的顾虑。浏览器模式下本机根本没有解码器，页面是按
「关键帧 → P 帧」自己起播的；在这里丢半张图 + 关闸，只会让页面白等 1~2 秒
（实测丢掉 28~38 帧）。

现在统一走 `resyncFraming()`：浏览器模式直接 return。

### 165.4 大帧少拷一次

`sendVideo` 原来是「`WebFrames` 拼 2+N → `frameOf` 再整段拷进 头+N」，
一张 1080p 大帧要白拷两三百 KB。画面动得快的时候帧率和大帧同时上来，这类拷贝是
唯一可能让我们**读得比对方发得慢**的东西 —— 而读慢了对方就会自己丢帧，
它丢一帧 = 我们这边花到下一个 IDR。

现在直接拼成一条完整 WS 帧（头 + 类型字节 + 关键帧标志 + AU），一次分配。
视频队列预算也放宽到 6MB / 300 帧（大动作时一帧能到几百 KB）。

### 165.5 时间线证据（对端行为）

```
05:39:24.549  seen 27   sent 27   queue-dropped 0  key frames 1
05:39:39.565  seen 639  sent 639  queue-dropped 0  key frames 12
05:39:54.593  seen 1135 sent 1135 queue-dropped 0  key frames 21
```

`seen == sent`，一帧没丢；15 秒 500~600 帧（33~40fps）；IDR 间隔 1~4.4 秒。
**发送侧是干净的** —— 所以花屏如果还在，只可能出在页面（解码/时间轴）或对端编码。
下一份日志里的 `Page video:` 那行（`stall` / `d=总/丢` / `buf` 分段数）就能分开。

### 165.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败** |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败** |
| 页面行为桩 | **16 项全过**（握手断言改为「带构建戳」） |
| dex 抽查 | `H2 2026-11-15 …`（插值生效）/ `!= app build` / `max AU ` 各就位 |
| `aapt2 dump badging` | `versionCode='179' versionName='0.3.0'` |

真机看点：

1. 升级后第一次打开浏览器页面，日志里应当出现一次
   `Page build "…" != app build "…", asking it to reload` —— 那是它自己在换代。
2. 之后每 2 秒应当有一行 `Page video:`。**这一行出现，才说明页面真的换上了。**
3. 画面动得快时若还花，看那行里的 `buf=a-b/n`：`n>1` = 时间轴有洞；
   `d=总/丢` 的丢弃数在涨 = 车机浏览器解码器跟不上。

---

## 第 166 章 `T ` 是触摸协议 —— 自检行被自己的分支吃掉了

### 166.1 两轮日志白丢

上一章加了页面自检（每 2 秒一行），结果连续两版日志里**一行都没有**，
而我一直在怀疑「页面是不是旧的」。真相难看得多：

```
页面发： T ready=1 ap=214 stall=3 …      ← 我起的前缀
服务端： s.startsWith("T ") -> { 触摸！ }  ← 早就存在的触摸协议
         T <action> <x> <y>
         p[1].toIntOrNull()  ->  "ready=1" 不是数字 -> return
```

**触摸协议就是 `T <action> <x> <y>`，我用了同一个前缀。** 于是每一条自检都被当成
触摸去解析，解析失败就静默返回 —— 日志里什么都不留，连一句警告都没有。

这条坑的代价很直接：上一章的三处画面收紧到底有没有生效、花屏是谁造出来的，
全都没有数据，只能继续猜。

### 166.2 三处改动

1. **前缀换成 `P `**（page stat）。触摸仍是 `T `，两者不再有任何交集。
2. **不依赖定时器**：`setInterval` 在个别车机 WebView 上会被压到一分钟一次。
   现在 `updateLiveEdge()`（每来一帧都会走）里也带个 2 秒闸门调一次 —— 只要画面在动，
   自检就一定跟着来。
3. **认不出的消息一律打日志**（前 20 条）：

```kotlin
else -> {
    if (unknownTexts++ < 20) {
        AppLog.w("WEB", "Unrecognised message from the page: " + s.take(60)…)
    }
}
```

   页面的指令都是「前缀 + 参数」，撞车或拼错从外面完全看不出来。有这一行，
   这类问题五分钟就能发现，而不是两轮。

### 166.3 顺手给视频通道加大接收缓冲

「画面变化快就容易花」这个现象，除了对端编码本身，还有一个我们能动的环节：

一路 1080p 在快速变化时能到 40fps / 十几 Mbps，而我们每帧还要拼帧、拼 WS 帧、入队。
只要这个读线程偶发被拖慢几十毫秒，**内核接收缓冲一满，对端的 write() 就阻塞** ——
而它对「写不出去」的处理是**丢掉这一帧继续跑**（实时优先）。它丢一帧，我们这边就
一路花到下一个 IDR（实测 IDR 间隔 1～4.4 秒）。

所以把 VIDEO 通道的 `SO_RCVBUF` 显式设成 **4MB**（其它通道 512KB）：
这些抖动交给内核吃掉，对端根本感觉不到。

### 166.4 这一版日志里的客观数据

```
06:00:07  seen 2727 | sent 2623 | nobody 104 | queue-dropped 0 | key frames 45 | max AU 106703B
06:00:08  Video config -> 1920x1356 (sps 18B, pps 4B)
```

- 发送侧仍然干净：`queue-dropped 0`，一帧不丢
- **最大 AU 只有 106KB**（快速变化时也没爆）
- 40fps、IDR 1～4.4 秒

所以「花屏」在数据面上暂时找不到我们丢帧的证据 —— 这也正是为什么必须先把
页面自检修通：`stall` / `d=总/丢` / `buf` 分段数能直接分清是解码器跟不上、
时间轴被戳出洞，还是根本没有这些问题（那就只能是对端编码）。

### 166.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败** |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败** |
| 页面行为桩 | **17 项全过**（新增「每 2 秒报一行 `P …`」） |
| dex 抽查 | `P ready=` / `Unrecognised message from the page` 各就位 |
| `aapt2 dump badging` | `versionCode='180' versionName='0.3.0'` |

真机看点：

1. 装上后应当**每 2 秒**出现一行 `WEB: Page video: ready=1 ap=… stall=… d=…/… buf=a-b/n`。
   这行出现，说明自检终于通了。
2. 如果还有 `Unrecognised message from the page: …`，那条就是页面在发而服务端不认的东西。
3. 花屏时把 `buf` 的分段数（`n`）和 `d=` 的丢帧数一起看。

---

## 第 167 章 自检终于通了：管道是干净的，那问题就在数据里

### 167.1 第一次拿到页面侧的真实数字

```
11:30:53  Page video: ready=1 ap=790 stall=16 seek=0 quota=0 reset=0 q=0 vw=1920 t=27.20 d=807/15 buf=15.05-27.60/1
11:31:05  Page video: ready=1 ap=1084 stall=23 seek=0 quota=0 reset=0 q=0 vw=1920 t=39.17 d=1092/25 buf=27.25-39.42/1
```

逐个读：

| 字段 | 实测 | 结论 |
|---|---|---|
| `buf=…/1` | 永远只有 **1 段** | 时间轴没有被戳出洞 —— 我们没制造断链 |
| `reset` | **0** | 没有重建过 MSE（不是黑屏重来） |
| `quota` | **0** | 缓冲从没满过 |
| `seek` | **0** | 从没跳过（说明延迟一直稳定，没有积压） |
| `q` | **0** | 追加队列一直是空的（页面追得上） |
| `vw` | 1920 | 解码器正常出画 |
| `d=` | 1092 帧 / 丢 25 帧 | 渲染器丢了 2.3% 的帧（微卡，不是花屏） |
| `stall` | 16 → 23（40 秒涨 7 次） | 偶发欠载 |

**这张表说明：容器、时间轴、追加节奏、缓冲区全都是健康的。** 花屏不是这些环节造出来的。

### 167.2 和 xcertplay 逐行对比

用户让看看 xcertplay 怎么做的。翻出它的 `carplay-display.html`，把关键几段抄出来对照：

**fMP4 封装：一模一样。** 它就是我们的来源 ——

```js
const moof=offset=>box('moof',full('mfhd',0,0,u32(sequence)),
  box('traf',full('tfhd',0,0x020000,u32(1)),full('tfdt',1,0,u64(decodeTime)),
    full('trun',0,0x000701,u32(1),u32(offset),u32(duration),u32(data.length),
      u32(keyFrame?0x02000000:0x01010000))));
return concat([moof(moof(0).length+8),box('mdat',data)]);
```

**时间轴：同一套算法，单位不同。** 它 `(arrivalUs-lastArrival)*0.09`（微秒→90kHz），
夹 [450, 9000] 即 5~100ms；我们用毫秒直接夹 5~100ms。等价。

真正的差别有三处：

1. **它优先用 WebCodecs**（`VideoDecoder` + `optimizeForLatency`），MSE 只是退路。
   WebCodecs 要 **secure context**（HTTPS），它自带一张 p12 证书。
2. **它能向车机「要一个关键帧」**：解码器出错时 `send('k')`，缓冲攒到 24MB 时 `send('K')`，
   队列超过 60 片时清空 + `send('k')`。它的服务端能按需产出随机访问帧。
3. 它的追帧用变速（`lag>0.3 ? 1.5x : lag>0.12 ? 1.15x : 1`），我们上一版改成了恒 1.0x。

第 3 条我们试过两种取向了；第 2 条要求**对端能按需产生 IDR**，而 CarLife 这边没有
可用的「请求关键帧」指令（`0x18007` 是唯一的视频配置出口，重发会重建对端编码器）。

### 167.3 这一版改了一处只有我们才有的差异

`AvcStream.emitOne` 给**每一张 IDR 都补了一份 SPS/PPS**（历史原因：裸 type 5 喂给
本地 MediaCodec，它一帧都不吐）。浏览器那条路不需要这份 —— 参数集已经在 init segment
的 `avcC` 里了，样本里再夹一份，解码器就要**在每个 IDR 上重新解析一遍参数集**，
而有的实现会顺手重建解码器：画面「每隔几秒闪一下 / 花一块」。

现在加 `AvcStream.sinkWantsParams`：本地解码 true（必须带），浏览器模式 false。

另外给 `VIDEO forward` 那行加了**对端实际码率**：

```
seen 1415 | sent 1112 | ... | max AU 125280B | 8123kbps
```

画面动得快时如果这个数被顶在一个固定上限（比如稳定在 8Mbps 附近不动），说明**对端在
按固定码率压**，画面糊/花就是编码端的选择 —— 那就不是我们这条链路能修的。

### 167.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **489 通过 / 0 失败** |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败** |
| 页面行为桩 | **17 项全过** |
| `aapt2 dump badging` | `versionCode='181' versionName='0.3.0'` |

真机看点：

1. `VIDEO forward` 那行的 `kbps`：静止时多少、快速拖动时多少。顶死在某个值上就是
   对端在压码率。
2. `Page video` 那行如果出现 `buf=a-b/2` 或 `reset` 涨，那才是我们造的。
3. 如果去掉样本里的 SPS/PPS 之后花屏消失，结论就非常明确：问题在「参数集重复出现」。

---

## 第 168 章 一动就花：B 图被按解码顺序显示了

### 168.1 先把「管道」的嫌疑彻底排掉

这一版日志里的自检（第一次真正拿到）：

```
11:49:26  ready=1 ap=2220 stall=20 seek=0 quota=0 reset=0 q=0 vw=1920 t=67.81 d=2236/29 buf=56.53-67.89/1
11:49:30  ready=1 ap=2264 stall=21 seek=0 quota=0 reset=0 q=0 vw=1920 t=71.71 d=2279/30 buf=60.35-71.74/1
```

`buf` 永远只有 1 段、`reset`/`quota`/`seek`/`q` 全 0、`d` 只丢 1.3% —— 时间轴、追加节奏、
缓冲区**全都健康**。同时 `VIDEO forward` 的码率也出来了：

```
seen 1954 | sent 1710 | queue-dropped 0 | key frames 28 | max AU 130408B | 3027kbps
seen 1254 | sent 1010 | queue-dropped 0 | key frames 17 | max AU 124899B | 1233kbps
```

1.2～3 Mbps、1920×880 —— 一动就糊是必然的，但**糊不等于花**。而症状是「花」。

### 168.2 B 图：PTS 等于 DTS 就全乱了

我们这套 fMP4 每个样本的 **PTS 就是 DTS**（`trun` 里没写 `sample_composition_time_offset`）。
这对 I/P 图没问题：解码顺序就是显示顺序。**但 B 图不是** —— 它的显示时间早于它自己
的解码时间，必须靠 `ctts` 里的偏移还原。

而我们没写 `ctts`。于是 B 图**按解码顺序显示**：上一张、下一张交错着出来，画面就是
「一块块错位/撕裂」。而 B 图**只在有动作时才会产生**（静态画面编码器只用 P 图）——
这正好对上「静态没事、一动就花」。

顺带解释了为什么 xcertplay 没这个问题：CarPlay 的流基本不用 B 图。

### 168.3 修法：非参考的 B 图直接不送

H.264 里 **`nal_ref_idc == 0` 的图永远不会被别的图参考**。把这类 B 图直接丢掉：

```
剩下的 I/P 图：解码顺序 == 显示顺序 → 画面干净
代价：这类帧被省掉，运动稍微不那么顺（30fps 里少掉几张 B 图）
```

判据两个都要：`slice_type % 5 == 1`（B）且 `nal_ref_idc == 0`。

- `AvcStream.sliceType()`：读切片的第二个 ue（第一个是 `first_mb_in_slice`）
- `AvcStream.isBSlice(au, requireNonRef)` / `isNonRefBSlice(au)`
- `AvcStream.dropNonRefB`：浏览器模式打开，本地解码关闭（本地 MediaCodec 自己能处理 B 图）
- 自测新增 9 条：P/B/I/IDR 的 slice_type、非参考 B 识别、被参考的 B 不许丢、参数集不算 B

日志里同时给出 **`B seen N / dropped M`**：

- `seen` 涨、`dropped` 跟着涨 → 就是对端在用 B 图，这版把它挡住了
- `seen` 涨、`dropped` 不涨 → 对端用的是**参考 B 图**（丢不得），那种只能靠 `ctts`，
  我们这套容器没有
- 两个都是 0 → 对端根本不用 B 图，花屏另有原因

另外 `Video config` 那行加上了 **profile**（`sps[1]`）：66/77 = Baseline/Main（几乎不可能有 B），
100 = High（很可能有 B 图）。这一位直接把「有没有 B 图」这件事变成可读的。

### 168.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **146 classes**，OK |
| `build-test.sh` | **498 通过 / 0 失败**（+9 条 B 图断言） |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败** |
| 页面行为桩 | **17 项全过** |
| `aapt2 dump badging` | `versionCode='182' versionName='0.3.0'` |

真机看点（三条按顺序看）：

1. `Video config -> 1920x880 (… profile 100)` —— profile 是 66/77 就没有 B 图，
   那这版不会有任何变化，得换方向。
2. `VIDEO forward: … | B seen 120 / dropped 120` —— 两个数一起涨，说明判断正确；
   花屏应该随之消失。
3. 如果 `B seen` 不涨、画面照旧花，那就是对端的编码质量问题（1.2~3Mbps 在 1920×880
   上做快速运动），这一层我们能动的只有分辨率/帧率。

---

## 第 169 章 换一条路：HTTPS + WebCodecs，把 fMP4 整个拿掉

### 169.1 为什么要换

MSE 那条路上，「我们能控的」已经**全部验证过是健康的**：

```
buf=56.53-67.89/1   ← 时间轴单段，没有洞
reset=0 quota=0 seek=0 q=0
d=2236/29           ← 渲染器只丢 1.3%
seen == sent        ← 一个字节都没有丢
```

剩下的不确定性只有两段，而且都不在我们手里：**我们拼的 fMP4 容器**、
**Chrome 的 MP4 解复用器**。fMP4 是手写的（虽然和 xcertplay 逐字节一致），
容器里任何一处「差一点」都是安静地花屏 —— 没有报错、没有计数器能看出来。

所以换成 **WebCodecs**：一个访问单元一个 `EncodedVideoChunk`，**Annex-B 原样进去**，
没有 `moof/trun/tfdt`、没有 `avcC`、没有解复用器。这条路上：

- 数据坏了，`VideoDecoder` 会通过 **`error` 回调明确报错**（MSE 是安静地花）
- `decodeQueueSize` 直接告诉你解码器跟不跟得上
- 时间戳是我们自己给的 `timestamp`，不用再拼 `tfdt`

### 169.2 代价：必须 HTTPS

Chromium 只在 **secure context** 里提供 `VideoDecoder`。所以加了一条 HTTPS 监听：

```
HTTP   8099   → 页面走 MSE（不变，老的用法照旧）
HTTPS  8100   → 页面走 WebCodecs（端口 +1）
```

证书是编译期写进去的（2048 位 RSA / 10 年 / CN=CarLinkMonitor / SAN 含 127.0.0.1），
`Https.kt` 里两份 base64：X.509（DER）和 PKCS#8 私钥。**不用 PKCS#12 文件** ——
它的加密算法各家实现不一致，而「展开 DER 再内存装配 KeyStore」只用
`KeyFactory` + `CertificateFactory`，没有任何算法协商（第 150 章那种「看着对、实际不生效」
的坑能少一个是一个）。

浏览器第一次会拦一下「您的连接不是私密连接」，点「高级 → 继续前往」，
同一设备同一地址只需一次。

### 169.3 页面怎么选

```js
function wcSupported(){ return !!(window.isSecureContext && window.VideoDecoder && ...); }
function startVideo(){ if(wcSupported() && startWebCodecs()) return; startMse(); }
```

`isConfigSupported` 返回不支持就自动退回 MSE —— 两条路并存，不是替换。

WebCodecs 那条路的几个关键点：

- `avc: {format:'annexb'}`：直接把 Annex-B 喂进去，**不做 `toAvcc`**
- `needKey` 门闸：没接上关键帧之前一张 P 图都不喂
- `decodeQueueSize > 8` → 丢掉这一串、等下一个关键帧（`wcdrop` 计数）。
  这和 MSE 不同：MSE 里丢一张是「花到下一个 IDR」，这里等待**是干净的**
- 出错只置 `needKey`，**不重建解码器**（重建要重新等关键帧，代价更大）
- 画面画到 `<canvas>`（和 `<video>` 用同一套 CSS：绝对定位 + `object-fit:contain`）

### 169.4 自检行多了几个数

```
P dec=wc ready=0 ap=0 stall=0 ... vw=1920 ... buf=none wcfr=2410 wcerr=0 wcdrop=3
```

| 字段 | 怎么读 |
|---|---|
| `dec=wc` / `dec=mse` | 走的是哪条解码路径 |
| `wcfr` | WebCodecs 真正画到画布上的帧数 |
| `wcerr` | **解码器报错次数**。涨 = 送进去的访问单元是坏的（那就是数据问题，不是容器） |
| `wcdrop` | 因为我们主动「等关键帧」丢掉的帧 |

**这三个数能把「容器问题」和「源问题」彻底分开**：换成 WebCodecs 之后画面干净了 →
问题在我们拼的 fMP4；画面照旧花而 `wcerr` 为 0 → 源就是这么糊/这么烂；
`wcerr` 一直涨 → 源里就有坏数据。

### 169.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **147 classes**，OK |
| `build-test.sh` | **498 通过 / 0 失败** |
| fMP4 / 时间轴测试 | **26 通过 / 0 失败** |
| 页面行为桩（MSE 路） | **17 项全过**（新增「非 secure 不走 WebCodecs」） |
| 页面行为桩（安全上下文） | **18 项全过**（`SECURE=1`：选了 WebCodecs、帧真的画到画布上） |
| `aapt2 dump badging` | `versionCode='183' versionName='0.3.0'` |

真机怎么看：

1. 首页那条地址下面会多一行 **`https://<ip>:8100（WebCodecs，首次会提示证书）`**。
2. 用它打开 → 证书提示点「高级 → 继续前往」→ 页面右上角 ⚙ 里「编码格式」那行
   会显示 `H.264 · WebCodecs`。
3. 日志里 `P dec=wc … wcfr=… wcerr=… wcdrop=…`。

## 第 170 章 169 那条路真机连不上：WebSocket 写死了 `ws://`

出包 183 后回头核产物，dex 里 `VideoDecoder` / `dec=wc` / `isSecureContext` 都在，
版本号和签名也对，**但页面里有一行把整条 HTTPS 路掐死了**：

```js
try{ ws=new WebSocket('ws://'+location.host+'/ws'); }
```

从 `https://<ip>:8100` 打开时，两个彼此独立的理由都让它必失败：

1. Chromium 把 https 页面里的 `ws://` 当**混合内容**，连接根本发不出去；
2. 就算发出去，`+1` 那个端口挂的是 `SSLServerSocket`，明文握手过去直接被掐断。

结果：页面能打开、遮罩能点，但永远在「连不上车机，正在重试…」里转圈，
一帧数据都收不到 —— 169 章写的真机判据一条都读不到。上一轮的页面桩没抓到，
因为 `FakeWS` 只记录 url、不断言 scheme，`location.protocol` 甚至没造。

### 170.1 修法

```js
function wsScheme(){ return location.protocol==='https:' ? 'wss://' : 'ws://'; }
ws=new WebSocket(wsScheme()+location.host+'/ws');
```

两条监听跑的是**同一套协议**（同一个 PAGE、同一个 `/ws` 升级处理），所以只换
scheme，host / 端口都不动。从 https 打开时 `wss://<ip>:8100/ws` 走的还是那条
TLS 监听，证书例外与主页面同 host 同端口，天然一致。

顺带三处加固：

- `wcSupported()` **不再拿 `isSecureContext` 当闸门**，只认 `VideoDecoder` 有没有挂在
  window 上。自签证书被「高级 → 继续前往」放行之后，各家 Chromium 对
  `isSecureContext` 的判定并不一致；真不支持时 `isConfigSupported` 会失败并退回 MSE，
  不会因为多放行一步而白屏。
- 自检行加 `sec=` / `ws=`，现场一眼看出「浏览器给没给安全上下文、WebSocket 走的哪种」。
- `wss` 连续断 3 次给一句能照做的话（先回证书页点继续、或改用 http 地址），
  不再只写「正在重试」。

### 170.2 证书那头也核了一遍

`Https.kt` 里两份 base64 展开成 DER：X.509 与 PKCS#8 私钥的 modulus 一致
（MD5 `e996eff0…`），有效期 2026-11-15 → 2036-11-12，`CN=CarLinkMonitor`，
SAN 只有 `127.0.0.1` / `localhost`。用局域网 IP 访问会**同时**报「证书不受信任」
和「名称不匹配」，两者都能在警告页点「高级 → 继续前往」放行；这是静态证书
没法预知每台车机 IP 的必然代价。没做运行时签证书 —— Android 上要自己拼 X.509，
比这一行麻烦得多，而且是另一个坑。

### 170.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **147 classes** |
| `build-test.sh` | **498 通过 / 0 失败** |
| `.tmp/mse_test.js` | **26 / 0**（顺手修抽取边界：WebCodecs 那段插进 `toAvcc`..`onVideoFrame` 之间后，eval 会把 `document.getElementById` 一起执行） |
| 页面桩（HTTP） | **20 / 0**（新增 ws URL 断言、`sec/ws` 自检断言） |
| 页面桩（`SECURE=1`） | **21 / 0**（`wss://127.0.0.1:8100/ws`、`P dec=wc`、帧画到 canvas） |
| TLS 数据 | 证书 / 私钥 modulus 匹配、未过期 |

出包 184（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名仍是原来那把，可直接覆盖安装。

真机判据（这次终于能读到了）：

- 用 `https://<ip>:8100` 打开 → 自检行应是 `P dec=wc sec=? ws=wss … wcfr=…`；
  `wcfr` 涨 = 真的在解码，画面干净就说明问题在 168 章那个手写 fMP4 容器。
- `dec=mse` 且 `sec=0`：浏览器没给安全上下文（证书例外没被认），换台浏览器或把证书
  导入信任；这一版不会白屏，会自动退回 MSE。
- 一直「连不上车机」且 `ws=wss`：证书例外没覆盖到 WebSocket，按页面提示重进。

## 第 171 章 只剩一条 HTTPS 8099；刷新后「有声音没画面」是 Promise 回调吞了异常

### 171.1 先定案：花屏就是 fMP4 容器

现场日志（V184，OnePlus PLK110 / Android 17）跑满两分钟：

```
P dec=wc sec=1 ws=wss ... wcfr=2254 wcerr=0 wcdrop=3
VIDEO forward: seen 4967 | sent 4631 | nobody 336 | queue-dropped 0 | key frames 79
```

`dec=wc`、`wcerr=0`、`wcfr` 一路稳定涨，**画面不花**。168 章那些修法（B 图、时间轴、
参数集去重）都是在同一段手写 fMP4 上打磨；换掉容器之后一次都不花。这条结论到此为止，
MSE / fMP4 那条代码只留作 WebCodecs 起不来时的退路，不再继续投入。

### 171.2 刷新之后：有声音、没画面、一直「正在连接…」

时序（日志 `13:38:34` 起）：

```
34.233 The browser that was playing disconnected      ← 旧 WS 断开
35.593 Page started audio playback (48000/2/16)      ← 新页面连上、声音正常
36.253 P dec=wc ... vw=300 wcfr=0 wcerr=0 wcdrop=0   ← 解码器「显示启用」但一帧没吐
38.255 P dec=wc ... vw=300 wcfr=0 ...                ← 依旧
40.038 The browser that was playing disconnected     ← 又断一次
```

`vw=300` 是 `<canvas>` 的默认宽度 —— `output` 回调一次都没进。而 `dec=wc` 只是
`decMode` 被设成了那个字符串，并不代表 `VideoDecoder` 真建起来了。

真凶在 `startWebCodecs()`：

```js
try{
  VideoDecoder.isConfigSupported(settings).then(function(r){
    ...
    var dec=new VideoDecoder({...});
    dec.configure(settings);      // ← 刷新时这里最容易抛
    my.dec=dec;
  }, function(){ wc=null; decMode=''; startMse(); });
}catch(e){ wc=null; decMode=''; return false; }
```

**外层 try/catch 管不到 Promise 回调里的异常**（另一个调用栈），`.then(ok, fail)` 的
`fail` 也只接 `isConfigSupported` 自己的失败，接不住 `ok` 里抛的错。刷新页面时旧标签页
的硬件解码器实例还没被浏览器回收，新页面紧接着 `configure` 就抛了 —— 于是 `wc`
永远停在「`dec=null`、`decMode='wc'`」，`wcPush()` 开头 `if(!dec) return` 把每一帧
静默丢掉，既没有 `wcfr` 也没有 `wcerr`。

「正在连接…」是 `CFG` 分支里 `if(!vcfg)` 写的那句，只有 `output` 回调才会把它藏掉，
所以用户看到的就是「声音照常、画面空着、提示一直不消失」。

修法：

- 改 `.then(...).catch(...)`，并在回调内部**自己包一层 try/catch**；
- 统一出口 `wcFail()`：关掉半成品 → 600ms 后重建（最多 2 次）→ 仍不行就 `startMse()`
  （MSE 在 HTTPS 页面上照样能用，至少能出画）；
- `reportStat()` 加 5 秒无输出兜底，覆盖所有没想到的卡死；
- 页面卸载时 `pagehide` 显式 `stopWc()`，把硬件解码器还回去，从源头减少刷新冲突；
- 自检行加 `wcr=`（重建次数），现场一眼看出有没有走过这条路。

行为桩新增 `WCFAIL=1`：让假 `VideoDecoder.configure()` 抛错，断言页面**不会**停在
`dec=wc wcfr=0`、且 `wcr` 涨起来。三种场景（无 VideoDecoder / WebCodecs / configure 抛错）
全过。

### 171.3 偶尔卡顿：丢帧阈值太激进

日志里 `wcdrop` 两分钟涨了 3 次，每涨一次就是「丢掉整串、白等一个 IDR」，正是用户
感受到的那几下顿挫。当初这条是照 MSE 抄的：**MSE 那边我们自己做时间轴，堆积会花屏**；
WebCodecs 没有时间轴，队列堆积只是延迟，不会因为多送一张就花。

所以 `decodeQueueSize > 8` 改成 `> 24`（约 0.8 秒），再加两轮滞回避开瞬时抖动。
`VRESET` / 服务端的整段丢弃逻辑不动 —— 那是链路真跟不上时的最后一道闸。

### 171.4 按反馈收成一条通道

用户要求「去掉 http 版本，https 监听 8099」。删掉：

- `start()` 里的明文 `acceptOn(null)` 线程、`acceptOn` 的可空分支、
  `secureServer` 字段、`SECURE_PORT_OFFSET`、首页那条 http 地址与「端口 +1」提示；
- 现在 `DEFAULT_PORT = 8099` **直接就是 TLS 监听**，页面 WebSocket 恒为
  `wss://<ip>:8099/ws`。证书例外与主页面同 host 同端口，不会再有混合内容问题。

首页地址统一成 `https://<ip>:8099（来源）`，下面加一行
「首次打开点「高级 → 继续前往」（自签证书）」。TLS 建不起来时浏览器模式**不启动**
并打一行日志 —— 宁可明确失败，也不要悄悄退回那个会花屏的明文页面。

顺手清掉两处：`onText` 的 `when` 里重复了两遍的 `RTC / MJ` 分支（第二遍永远不可达）；
`H2` 里旧 `videoClient` 已经 `!isAlive()` 时直接让新页面接管 —— 刷新时旧 Ws 常常还挂着，
否则会走 `BUSY → 页面发 H → 我们回 GO → 整页重载` 的死循环。

### 171.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **147 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩（无 VideoDecoder / WebCodecs / configure 抛错） | **21 / 22 / 12 项，全部 0 失败** |
| 页面桩断言 | `wss://127.0.0.1:8099/ws`、`pagehide` 不抛、`wcr` 会涨 |

出包 186（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。
收尾时把 `wsScheme()` 也写死成 `wss://` —— 170 章那个「按 `location.protocol` 选」的
分支在只剩一条通道之后就是死代码，留着只会让人以为明文那条还在。

真机再看一次刷新：正常应是刷新后 5 秒内 `wcfr` 重新涨、`wcr=0`；
若 `wcr>=1` 说明解码器重建过但最终出画了；`wcdrop` 应基本为 0。

---

## 第 172 章 又花屏了：不是解码器坏了，是把「正在等 IDR」当成了「解码器死了」

### 172.1 现场日志：这一轮根本没走 WebCodecs

用户报「连接速度慢、不流畅、又花屏」，日志 `2026-11-15 14:50`：

```
14:50:03.254 P dec=none ... wcr=3              ← 按连接之前就已烧完三次重试退到 MSE
14:50:13.437 Video config -> 1920x926 (sps 18B, pps 4B, profile 66)
14:50:15.523 P dec=wc ... vw=300 wcfr=0 wcerr=0 wcdrop=0 wcr=0
14:50:19.524 P dec=none ... wcr=1
14:50:21.523 P dec=wc ... wcfr=0 wcr=1
14:50:25.524 P dec=none ... wcr=2
14:50:27.523 P dec=wc ... wcfr=0 wcr=2
14:50:31.525 P dec=none ... wcr=3
14:50:33.523 P dec=none ready=1 vw=1920       ← 退到 MSE 才出画
14:51:09.523 P dec=none ... t=34.02 d=680/50 stall=42 buf=23.42-34.68/1
```

`wcr` 每约 5.5 秒涨一次，正好是「5 秒兜底 + 600ms 重试」的周期；`wcerr=0`
说明解码器一次错都没报。按 CONNECT 到出画 **28 秒**，其中约 18 秒耗在这三次
误杀上。最后 `dec=none` 是 MSE —— 花屏、`stall=42`、丢帧 50 都是老 fMP4 那条路
回来了，不是 WebCodecs 又坏了。171 章「换容器就不花屏」的结论仍然成立。

### 172.2 真凶：兜底和 IDR 间隔撞上了

171 章为修「刷新后有声音没画面」加了这么一句：

```js
if(wc && wc.fr===0 && Date.now()-wcSince>5000){ wcFail('no output in 5s'); }
```

但 `wcPush()` 有 `needKey` 门闸：解码器建好后**必须等下一个 IDR** 才能喂第一帧，
而 164 章实测对端 IDR 间隔 3~15 秒（这份日志约 3~6 秒一个）。也就是说「建好
5 秒一帧没吐」在这条链路上是**正常状态**，不是故障。兜底把它杀掉，重建时又把
`needKey` 置回 1 重新等；运气不好每次都卡在下一个 IDR 到来之前 —— 三次之后
必然走 `startMse()`。

`wcr=3` 出现在按下 CONNECT 之前，说明这个死循环在上一次连接就已经跑完一轮。
另一个隐患：`VideoDecoder.isConfigSupported()` 在部分车机 WebView 上会挂起不
resolve，`my.dec` 一直是 null，期间到达的每一帧（包括 IDR）都被 `wcPush` 开头
`if(!dec) return` 静默丢掉，表现同样是 `wcfr=0 wcerr=0`。

### 172.3 修法

页面：

- **同步建解码器**：去掉 `isConfigSupported().then()`，直接 `new VideoDecoder()` +
  `configure()`，用同步 `try/catch` 判断支不支持。没有 Promise 就没有挂起，也没有
  「decMode=wc 但 dec=null」的半死状态。
- **兜底改成看「喂进去过没有」**：新增 `fed / firstFed`，只有
  `fed>3 && fr===0 && 距首次喂帧 >8s` 才判死。等 IDR 期间 `fed=0`，永不触发。
- 自检行加 `wcfed=`；`wcFail()` 把原因用 `W ` 文本发回车机日志（以前只有
  `console.log`，现场一个字都看不到）；`ws.onclose` 里「改用 http 地址」的过期
  提示删掉 —— 明文通道 171 章就没了。
- `wcPush` 的 `decodeQueueSize>24` 保护，在解码器建好后的 2.5 秒里放宽到 400：
  握手补发整段 GOP 时几百帧一次性到货，队列堆高是**预期**的，不能让丢帧保护
  把回放自己打断、页面又白等下一个 IDR。

服务端（首帧不再白等 IDR）：

- 缓存「最近一个 IDR 起的**完整** GOP」，上限 240 帧 / 3MB；超了整段作废、
  等下一个 IDR 重来（回放半截 GOP 等于从 P 图起步，必花）。
- `H2` 接管时紧接着参数集把整段补发。接管、取样、入队都在 `gopLock` 内一次做完，
  `pushVideo` 也在同一把锁里「缓存 + 入队」，不会有实时帧插到回放前面。
- 回放走独立的 `replay` 队列（优先级在 audio 之后、video 之前）：config 必须先到、
  回放必须排在实时帧前。不能塞 audio 队列，那条有 12 帧的 backlog 上限。
- `videoWsFrame()` 只拼一次完整 WS 帧，发送与缓存共用同一份字节 —— 比 166 章
  修完那次还少一次大帧拷贝。
- 停止浏览器模式、或 SPS 真的变了，缓存立即作废；每张 IDR 补发的同一份参数集
  按字节比较，不会误清。

### 172.4 wheelplay / xcertplay 方案：结论是不回退 WebRTC

用户提「既然有 https 了，之前的 wheelplay 方案也可以考虑」。把 `.tmp/xc/` 里
xcertplay WebDisplays 的工厂类与页面再看一遍，它的形态是：

```
一个 HTTPS/WSS 端点（注释原话：HTTPS so browsers expose WebCodecs）
  → VideoDecoder 优先，非 secure context 退 MSE
  → 页面一连上就 requestKeyFrame(force)，立刻拿到 IDR
```

**我们已经走在同一条路上**：HTTPS 8099 + WebCodecs 优先 + MSE 退路，唯一缺的就是
「接上立刻有 IDR」。CarLife 协议没有 `requestKeyFrame` 这条命令，所以用 GOP 缓存
补发做等价替代 —— 172.3 那一段就是把这个差异补上了。

至于 140 章记的 wheelplay WebRTC（native libdatachannel + mbedTLS）：那条要本机
「解码 → SurfaceTexture → 硬件 H.264 再编一次」，现场实测 `outbound-rtp fps=13`
（解码端明明 21fps），还叠着热点/ICE 单向、`org.jni_zero` 被 R8 裁掉直接 JNI abort、
49MB aar 这些坑。**HTTPS 解决不了重编码帧率和 ICE 连通**，反而多一次编码。
直传压缩帧之后手机连解码都不用做，没有理由倒回去。

### 172.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **147 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩：无 VideoDecoder / WebCodecs / configure 抛错 / 等 IDR 9 秒 | **22 / 23 / 14 / 14 项，0 失败** |
| 反向验证 | 把旧的 5 秒兜底注入回去，「等 IDR」场景立刻报 `wcr=1` + `W no_output_after_0_chunks`，与现场日志一致 |

出包 188（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。
收尾又补了回放窗口的队列阈值与注释里残留的明文 WS 字面量，所以最终包是 188。

真机判据：握手日志里应出现 `Replayed N cached frames`；`P dec=wc ... wcfr` 在
**1 秒内**开始涨、`wcr=0`、`wcfed` 跟着涨；不再出现 `dec=none`。若仍有 `W ` 行，
日志里现在会直接写出原因。

---

## 第 173 章 重载后「喂了帧却一帧不吐」：WebCodecs 一直没拿到参数集

用户报三件事：**浏览器端出画面速度特别慢、花屏、显示到一半提示连接中断**。
日志包 `carlinkmonitor-logs-20261115-165843.zip`（build `2026-11-15 15:11`，即 188）。

### 173.1 先看日志：这次 WebCodecs 本来是好的

```
16:56:50.446 Video config -> 1920x1356 (sps 18B, pps 4B, profile 66)
16:56:51.598 P dec=wc ... wcfr=23  wcfed=23  wcerr=0 wcdrop=0 wcr=3
16:57:25.574 P dec=wc ... wcfr=1498 wcfed=1498 wcerr=0 wcdrop=0 wcr=3
16:57:27.575 P dec=wc ... wcfr=1530 wcfed=1530 wcerr=0 wcdrop=0 wcr=3
16:57:27.714 The browser that was playing disconnected
16:57:27.892 Replayed 55 cached frames (a full GOP from the last IDR)
16:57:29.853 P dec=wc ... wcfr=0 wcfed=77  wcerr=0 vw=300 wcr=0
16:57:35.792 P dec=wc ... wcfr=0 wcfed=177 wcerr=0 vw=300 wcr=0
16:57:37.772 W Page video decoder: no_output_after_216_chunks  → dec=none wcr=1
16:57:47.821 ... no_output_after_226_chunks → dec=none wcr=2
16:57:57.774 ... no_output_after_394_chunks → dec=none wcr=3
16:57:59.140 P dec=none ready=1 ... vw=1920   ← 32 秒后由 MSE 出画
16:58:19 / 16:58:29 / 16:58:39  reset=1/2/3, d=…/3（丢帧）  ← 花屏
```

`wcr` 从 3 归 0 说明页面在 16:57:27 整页重载了（用户看到的「连接中断」就是这一下）。
重载前 WebCodecs 吐了 1530 帧、零错误；重载后服务端按 172 章补发了 **55 帧完整
GOP**，`wcfed` 一路涨到 216，`wcfr` 却是 0、`wcerr` 也是 0、`vw=300`（canvas 默认宽度）。
**解码器把 chunk 全收下了，一张都没吐，还不报错** —— 然后被「喂过帧却不吐帧」的
判死逻辑杀掉三次，退回手写 fMP4 的 MSE，于是花屏 + 反复 reset + 慢。

### 173.2 根因：参数集只给了 MSE，没给 WebCodecs

`AvcStream` 里 `sinkWantsParams=false` 会把 AU 里的 SPS/PPS 剥掉，理由是「浏览器那边
参数集已经在 init segment 的 `avcC` 里了」。**这句话只对 MSE 成立**：MSE 有
`initSegment()` 塞 `avcC`；WebCodecs 没有 init segment，我们 169 章写的
`configure()` 只给了 `codec` 和 `avc:{format:'annexb'}`，**从没给过 `description`**。

`AvcStream.kt` 第 391 行的老注释早就把症状写死了：

> 对端只在「视频初始化的第一帧」把参数集塞进流里，之后每个 IDR 都是裸的 type 5。
> 喂 `7,8,5` 的每一次都立刻出画，喂裸 `5` 的每一次都是「接受输入、一帧不吐、不报错」。

所以：首次连接碰上流起始那张自带参数集的 IDR → 正常出画 1530 帧；**重载后补发的
缓存 GOP 第一帧是裸 IDR** → 一帧不吐。172 章的 GOP 补发把「白等 IDR」解决了，却
把「补发的 IDR 解不开」暴露出来 —— 这是两件事。

再看 `.tmp/xc/carplay-display.html`（xcertplay WebDisplays）：

```js
const settings={codec:config.string, description:config.description,
                optimizeForLatency:true};
```

它的服务端在连上时把参数集（`avcC` / `hvcC`）单独发给页面，页面用它当
`description`。**172 章说「只差 requestKeyFrame」漏了这一处**：我们连参数集都没给
WebCodecs。

### 173.3 改了什么

**页面（主修）**
- `startWebCodecs()` 改成 xcertplay 的配法：`description: vcfg.avcc` + 默认 `avc`
  格式（4 字节长度前缀），`wcPush()` 用现成的 `toAvcc()` 转 Annex-B → AVCC。
  `vcfg.avcc` 本来就是标准 `AVCDecoderConfigurationRecord`（`lengthSizeMinusOne=3`），
  与 `toAvcc()` 的 4 字节前缀一致。
- 保留两级降级：老 WebView 不接受 `description` 时同步 `close()` 再按
  `{codec, avc:{format:'annexb'}}` 重建一次，AU 原样喂；两次都抛才 `wcFail()`。
  这样 172 章那条能出画的路没有丢。
- 判死等待 8 秒 → **3 秒**（`fed>8 && fr===0`），真坏时从干等 24 秒缩到约 10 秒；
  `W ` 原因里带上 `fmt=avcc/annexb`，现场一眼看出走的是哪条路。
- 断线重连两个隐藏 bug：
  - `onVideoConfig()` 收到**一模一样**的参数集时以前直接 `return`，可 `onclose` 已经
    `stopWc()/stopMse()` 了 → 页面再也不会 `startVideo()`，只剩声音。改成
    `if(!wc && !mse) startVideo();`。
  - `stopWc()` 把 canvas 设成 `none` 却没把 `vShown` 置 0 → 重连后解码器照常吐帧，
    但「首帧才显示画布」的分支不再执行，画面一直藏着。补 `vShown=0`。
- `ws.onclose` 重连 1500ms → 600ms；文案改成「画面正在恢复 / 正在连接车机」，
  不再像断了就回不来。

**服务端**
- 握手补发的参数集新增 `sendBinaryFirst()` 走 `ctrl` 队列：以前走 `audio`，那条有
  12 帧 backlog 上限、写循环里还排在音频之后 —— 解码器的前提被拖在十几帧 PCM 后面。
  现在 `CFG` → config → 回放 GOP → 实时帧，顺序确定。
- `DbgActivity.watchFirstFrame()` 在浏览器模式直接 return。本机根本不解码，
  `renderedTotal()` 恒为 0，看门狗会把「没有上屏帧」当黑屏，一路走
  `retryWithFreshKey()` 清掉缓存 IDR、stop/start 解码器、弹「黑屏自救」，
  白等一个 IDR 还把日志刷得像解码器坏了（16:56:51 / 16:56:53 / 16:56:54 那三行）。

**注释**：`AvcStream.sinkWantsParams`、`wcSupported()`、`wcFail()` 与页面里「端口 +1」
等过时说明同步到现状，避免下轮又被自己的注释带偏。

### 173.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **147 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩六种场景 | **22 / 23 / 14 / 14 / 17 / 24 项，0 失败** |
| 新增 `BARE_IDR=1`（重载后只收到裸 IDR） | `description` 到位、`chunk` 是 AVCC 前缀、`wcfr>0`、`wcr=0`、无 `W ` 行 |
| 新增 `RECONNECT=1`（断线自动重连） | 自动重开 WS + 再握手、重建 WebCodecs 出画、画布重新显示 |
| 反向验证 ① | 去掉 `description` → `BARE_IDR` 立刻报 `wcfr=0`、`wcr=1`、`W no_output_after_13_chunks`，与现场一致 |
| 反向验证 ② | 去掉 `vShown=0` 和 `onVideoConfig` 的重建分支 → `RECONNECT` 报 `dec=none`、画布 `display=none` |

出包 189（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

真机判据：重载 / 刷新 / 切后台回来之后，`P dec=wc ... wcfr` 应在 **1 秒内**重新涨、
`wcr=0`、不出现 `dec=none` 和 `W ` 行；`W ` 若还在，现在会写出 `fmt=avcc`。

---

## 第 174 章 依旧花屏：解码器悄悄废掉之后，没人重建它

### 174.1 现场

装的是 189（构建戳 `2026-11-15 23:45`），用户只回了三个字「依旧花屏」。
日志包覆盖 23:49:44~23:51:15，这一轮和前面几轮**完全不一样**：

```
23:50:09.762  Replayed 59 cached frames (a full GOP from the last IDR)
23:50:11.775  P dec=wc ... wcfr=97  wcfed=99  wcerr=0 wcdrop=0 wcr=0
23:50:13.727  P dec=wc ... wcfr=97  wcfed=101 wcerr=1 wcdrop=0 wcr=0
23:50:15.748  P dec=wc ... wcfr=97  wcfed=101 wcerr=1 ...      ← 一直不涨
...（每 2 秒一行，全是 97 / 101）
23:50:33.723  P dec=wc ... wcfr=97  wcfed=101 wcerr=1 ...      ← 整整 20 秒
23:50:34.858  The browser that was playing disconnected
23:50:35.004  Replayed 52 cached frames ...
23:50:36.970  P dec=wc ... wcfr=77  wcfed=78  wcerr=0 wcr=0
23:51:14.971  P dec=wc ... wcfr=1431 wcfed=1449 wcerr=0 wcdrop=0 wcr=0
```

- **WebCodecs 全程都没退**：`dec=wc`、`wcr=0`、没有一行 `W `，更没有 `dec=none`；
  `reset=0`、`q=0`、`buf=none`，MSE 那条路一次都没启动。
- **服务端一帧没丢**：`VIDEO forward: seen 2558 | sent 1896 | nobody 662 |
  queue-dropped 0 | key frames 32 | max AU 145324B | 3168kbps`，没有 `VRESET`。
- 也就是说：**不是容器、不是丢帧、不是等 IDR、不是参数集**（169~173 章那几个
  根因这次全都不成立）。真机上 20 秒里服务端送了 827 帧、14 个 IDR，页面
  `wcfed` 却连一帧都没再喂进去。

### 174.2 根因：`error` 之后解码器已经不能再用，但我们只让它「等下一个 IDR」

`wcCallbacks.error` 从 169 章起就是一句 `my.needKey=1` —— 当初的理由是
「解码器报错 = 这一串参考链断了，等下一个关键帧重新起步，不重建」。
这在**参考链断**的时候成立，在**解码器实例本身废了**的时候不成立：

Chromium 的 `VideoDecoder` 进入 `error` 回调之后会变成不可 `decode()` 的状态，
之后每次 `decode()` 都抛 `InvalidStateError`。而 `wcPush` 的 `catch` 也只是
`needKey=1`。于是形成闭环：

```
error → needKey=1 → 收到 IDR → 清 needKey → decode() 抛 → catch 再置 needKey=1
     → 下一个 IDR …… wcfed 永远不涨，wcfr 停在 97
```

`reportStat` 那个「喂过帧却一帧不吐」的判死条件写着 **`wc.fr===0`**。本次
已经出画 97 帧，`fr>0`，看门狗一次都没触发 —— 页面就一直挂在最后一张
（可能是损坏的）画面上。用户看到的「花屏」实际上是**解码器悄悄废掉之后
画布停住的残影/撕裂**，直到 23:50:34 那条 WS 断开、重连回放才恢复；
恢复之后 `wcfr` 一路涨到 1431、`wcerr=0`，也印证了解码器和源数据本身是好的。

次因：`cctx=cvEl.getContext('2d',{alpha:false, desynchronized:true})`。
低延迟 2D canvas 会直接把内容交给合成器，与硬件 `VideoFrame` 的
`drawImage` + 立即 `frame.close()` 组合时，Chromium 上会出现块状残影/撕裂，
而且解码器一声不响 —— 与「画面花但 `wcerr=0`」正好对上。

### 174.3 改了什么

**页面（`WebBridge.PAGE`）**
- `error` 回调不再只置 `needKey`：把 `e.message` 用 `W decoder_error:...`
  回传车机日志，然后**直接 `wcFail()` 重建**（带 `dead` 标记防重入）。
- `wcPush` 的 `catch` 里连续 3 次 `decode()` 抛异常也触发重建；`toAvcc`
  连续 3 次找不到起始码同样上报。整个函数改用局部 `my`：重建可能在
  `error` 回调里同步发生，那时全局 `wc` 已是 null，再写 `wc.xxx` 只会
  抛一个更深的 `TypeError`。
- `reportStat` 补「**已经出过画却停滞**」判据：`fr>0` 且 `lastFr` 超过 8 秒
  没更新、同时 `lastFed` 在最近 3 秒内还在涨 → `W stalled_after_N_frames`
  并重建。两个附加条件把 172 章「等 IDR 是正常状态」（`fr=0`、`lastFed` 不涨）
  完整排除，不会重蹈覆辙。
- `wcFail()` 重建成功后发 **`RQ`**；服务端在 `gopLock` 内把缓存的那段完整
  GOP 再补发一遍，首帧就是 IDR。重建不必白等 1~4 秒的下一个关键帧，
  和 172 章握手补发是同一套机制。
- 第一帧出画时把全局 `wcRetry` 清零：以前它是累加的，长会话里只要累计
  三次抖动，之后任何一次重建都会直接退到花屏的 MSE。
- 去掉 `desynchronized:true`；拿不到 2D 上下文时不再吞异常，而是回报
  `W no_2d_context`（旧代码 `fr` 照涨、画面不动，连停滞看门狗都会被骗过）。
- 自检行新增 `fmt=avcc/annexb` 与 `wclast=<距上次出画秒数>`，现场能一眼
  分辨「在等 IDR」和「卡死了」。

**服务端（`WebBridge.onText`）**
- 新增 `RQ` 分支：只对正在播放的那一路、且 `gopOpen` 时取样并
  `enqueueReplay()`，日志写 `Replayed N cached frames for a decoder restart`。
  取样与 `pushVideo` 共用 `gopLock`，实时帧不会插到回放前面。

### 174.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **147 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩八种场景 | **22 / 23 / 14 / 14 / 17 / 24 / 18 / 18 项，0 失败** |
| 新增 `DECODER_ERROR=1` | 报错 → `W decoder_error:...` → `RQ` → 第二个解码器实例出画、预算清零 |
| 新增 `STALL=1` | 出画后不吐帧 → `W stalled_after_3_frames` → `RQ` → 重新出画 |
| 反向验证 ① | 注入旧 `error` 处理 + 去掉停滞判据 → `DECODER_ERROR` 报 `wcfr=3 wcfed=3 wcerr=1 wcr=0`，与现场一字不差 |
| 反向验证 ② | 同一次注入下 `STALL` 报 `wcfr=3 wcfed=25 wclast=11.5`、`instances=1`，永久卡死 |

出包 190（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

真机判据：看 `P ... wclast=` 应该一直是小数值（画面在动）；万一解码器再出问题，
车机日志会出现 `W decoder_error:...` / `W stalled_after_...` 紧接着
`Replayed N cached frames for a decoder restart`，然后 `wcfr` 重新涨、
`wcr=0`（出画后预算清零）。**这一行 `W ` 的内容就是下一轮要找的根**：
如果报的是解码器错误，说明某一帧 AU 数据有问题；如果一直没 `W ` 却还是花，
问题就在渲染层，把 `P ... fmt=` 那几行发我。

---

## 第 175 章 浏览器部分推倒重来：一个页面、两条解码路、一处恢复

### 175.1 为什么推倒

190 之前的每一轮都在「就地打补丁」：缺参数集就补参数集，解码器死了就在 error
里重建，画面停滞就在自检里加一条判据。补到后来页面脚本 1440 行、`WebBridge`
2680 行，同一条恢复逻辑散在四五处（`needKey` / `wcFail` / `recover` /
`startVideo` / `onVideoConfig` 都各自决定「接下来怎么办」），谁都能把谁的状态
改掉。现场表现就是这么来的：有时能自愈，有时永久冻在最后一帧，而且两种都
不报错。

这一章按用户要求**整块重写**，目标不是再修一个 bug，而是让「坏掉」这件事
只有一种走法。

### 175.2 新的结构

```
 BrowserPage.kt     ← 页面（HTML/CSS/JS 全内联），约 1000 行
   ├─ 连接     一条 WebSocket；断线 0.5s 起、最多 3s 退避重连
   ├─ 输入     T <action> <x> <y>，归一化坐标，同一路会话
   ├─ 音频     AudioWorklet 环形缓冲（80ms 水位，±1% 变速），老浏览器退排期播放
   └─ 视频     两条解码路，统一接口 push(key, au) / stop()
        ├─ WebCodecs   description(avcC) + AVCC 样本，画到 <canvas>
        └─ 缓冲播放     MediaSource + 自封装 fMP4，画到 <video>

 WebBridge.kt       ← 服务端（1250 行，原来 2680）
   ├─ 按顺序发送   ctrl → audio → replay → video
   ├─ GOP 缓存     最近一个 IDR 起的完整 GOP（240 帧 / 3MB）
   └─ RQ 补发      页面要就立刻补，不用等对端下一个 IDR
```

页面发送的协议变成 `H3 <构建戳>`（旧页面发 `H2`，服务端回 `GO` 让它重载），
其余消息（`T` / `S` / `RQ` / `SZ` / `VW` / `P` / `W` / `IDLE`）含义不变。

### 175.3 三条硬规则

**① 所有异常只有一个出口**：`recover(reason)`。它做的事固定四步 ——
`W <原因>` 回传车机日志 → 关掉解码器 → 指数退避后重建 → 发 `RQ` 要一段
完整 GOP。`error` 回调、`decode()` 抛错、`toAvcc` 找不到起始码、解码队列
堆积、已出画却停滞，全部走这里，**没有第二条路**。

**② 判据只认「真的在喂帧」**：

| 现象 | 判据 | 结论 |
|---|---|---|
| 喂了 10 帧以上、一帧不吐、已喂 2.5 秒 | `fed>10 && fr===0 && t-firstFed>2500` | 解码器没起来 |
| 出过画、还在喂、1.8 秒没有新帧 | `fr>0 && t-lastOut>1800 && t-lastFed<1200` | 解码器哑了 |
| 等关键帧超过 2.5 秒 | `needKey && t-lastKeyAsk>2500` | **不是故障**，补 `RQ` |

第二条正是 174 章漏掉的那个：当时条件是 `fr===0`，而现场已经出画 97 帧。

**③ 恢复不靠「等下一个 IDR」**：服务端一直缓存最近一段完整 GOP，页面的
`RQ` 会把它整段补发（首帧就是 IDR）。`enqueueReplay()` 同时把
「只等关键帧」的闸门放开 —— 回放本身就是一条完整的参考链，否则页面刚靠
回放起步、实时流的 P 图又被丢掉，只能干等 1~4 秒。

### 175.4 顺带修掉的三处真问题

- **缓冲播放的播放进度只在队列排空时才更新**。真实流里帧一直进来、队列
  几乎不空，`fr/lastOut` 永远不动 → 被「停滞」判据反复重启（桩里 100% 复现）。
  现在由看门狗每 500ms 采样一次 `currentTime`。
- **缓冲播放一帧一个 `appendBuffer`**。直播流下每次 `updateend` 的固定开销
  就把队列顶到 40 帧。改成一次合并最多 32 帧 / 512KB 再 append。
- **音频在用户点击之前就要声音**。自动播放策略下 `AudioContext` 是
  `suspended`，这时让服务端开音频只会把 PCM 灌进一个不出声的环形缓冲。
  现在 `askSound()` 只在 `state==='running'` 时才发 `S`，点击时补一次。
- 顺带：`decodeQueueSize` 阈值 60（约一秒）才整段重来；重建退避
  180ms 起、最多 3s；连续 6 次失败在页面上写清楚「换个浏览器或重开本页」，
  不再每 180ms 砸一次硬件解码器。

### 175.5 验收

页面桩也重写了：现在它**扮演服务端**（回 `CFG`、参数集、GOP、`RQ`），
并且跟着虚拟时钟一起推帧 —— 之前那版不推帧，`dlast` 必然增长，判据根本
测不到。

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **148 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩八种场景 | **21 / 23 / 20 / 23 / 26 / 25 / 23 / 23 项，0 失败** |
| 场景覆盖 | 缓冲播放、WebCodecs、configure 全抛、只给 P 图、解码器报错、解码器哑掉、断线重连、裸 IDR |
| 反向验证 ① 去掉 `description` | `draw=0`、`fr=0`、`rst=3`、`fmt=annexb` —— 与 173 章现场一致 |
| 反向验证 ② `error` 只置 `needKey` | `fr=3 fed=3 err=6 rst=0`、`instances=1` |
| 反向验证 ③ 去掉停滞判据 | `fr=3 fed=87 dlast=10.3 rst=0` —— 与 174 章现场一致 |
| 反向验证 ④ `onclose` 不停解码器 | `instances=1`（重连后没换解码器） |

出包 191（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 175.6 真机判据

看 `P dec=... fr=... fed=... err=... rst=... q=... kf=... fmt=... dlast=...`：

- `dlast` 应该一直是 **0.x**（画面在动）。停在几秒不动 = 真的卡住了。
- `rst` 应该 **0**。涨一次说明走了一次恢复，日志里同一行为会多出一条
  `W <原因>` 和 `Replayed N cached frames for a decoder restart`。
- `fmt=avcc` 是正路（带参数集）；变成 `annexb` 说明落到了降级配置。
- `dec=mse` 说明这台浏览器没有 `VideoDecoder`，走的是缓冲播放（能看，但延迟略高）。

---

## 第 176 章 花屏的真正候选：我们喂给页面的字节，和喂给本机解码器的不是同一份

### 176.1 这次日志说明了什么

装的是 191（构建戳 `2026-11-16 00:48`），用户「还是花屏」。日志里：

```
01:14:43  P dec=wc fr=75  fed=77  err=0 rst=0 fmt=avcc dlast=0.1 shown=1
01:15:10  P dec=wc fr=1052 fed=1069 err=0 rst=0 fmt=avcc dlast=0.0
01:15:14  W/WEB: Page video decoder: stalled:1116
01:15:15  P dec=wc fr=43  fed=45  err=0 rst=1
01:15:18  W/WEB: Page video decoder: stalled:80
01:15:20  P dec=wc fr=85  fed=87  err=0 rst=2
```

- **字节全进去了**：`VIDEO forward: seen 1195 | sent 540 | nobody 655 | queue-dropped 0`，
  页面 `fed=595 = sent 540 + replay 55` —— 服务端送的每一帧都进了解码器，没有丢。
- **解码器没报错**：`err=0`，一千多帧。
- **两次重启是我们自己干的**：`W stalled:1116` / `W stalled:80`。判据是
  「已出画、还在喂、3 秒没新帧」—— 但它是在解码器**正在工作**时把它砸掉重建，
  重建又要回放一段旧 GOP，观众看到的就是一顿 ＋ 跳回旧帧。
- 拼帧层干净：没有 `Dropped a half frame`、没有 `Still waiting for a key frame`。
- 源流：1920x880、profile 66、AU 最大 200KB、约 3~4Mbps、IDR 每 3~4 秒。

结论：**不是丢帧、不是等 IDR、不是容器**。要么喂进去的字节和本机解码器吃的不一样，
要么「解出来之后画到屏幕上」这一步坏了。

### 176.2 一处确定的差异：浏览器那份样本被剥掉了 SPS/PPS

`DbgActivity` 一直在做这件事：

```kotlin
avc?.sinkWantsParams = !webNow   // 浏览器 false、本机 true
```

也就是说：**本机解码器吃的是「每张 IDR 都自带 SPS/PPS」的 AU，浏览器吃的是原始裸 IDR**，
参数集靠页面 `configure({description})` 另外给。这条差异从 169 章一直存在，
173 章只在「一帧不吐」时才发现它的一半影响（缺 description 会静默不出画）。

既然两路是同一路流，就没有理由喂两份不同的字节 —— 本机解出来是干净的，浏览器按
同样方式喂也应该干净。**于是把浏览器那份改回自带参数集**（`sinkWantsParams = true`
写死），页面也改成**首选 Annex-B 原样喂**（服务端已经给了参数集，不需要
`toAvcc` 再转一道），只有实现不认 Annex-B 时才退到 `description + AVCC`。

### 176.3 另一处：渲染从 2D canvas 换成 WebGL

`drawImage(VideoFrame)` 到 2D canvas，在 Android 的 Chromium 上要走一次 GPU 拷贝；
硬件解码帧是私有格式，个别驱动上这次拷贝会失败或只拷贝一半 —— 表现就是
**花屏/绿块，而解码器一声不响**（`err=0`、帧数照涨）。这和日志完全对得上。

现在用 WebGL：`texImage2D(TEXTURE_2D, ..., VideoFrame)` + 一个全屏 quad。
这是各家播放器实际在用的路径，拷贝时机由 GL 队列管，不会「画到一半被回收」。
拿不到 WebGL 才退 2D canvas；两样都失败就 `W paint-failed` 并重建，
不再「假装画了」。

### 176.4 顺手去掉的两个自伤

- **解码队列超过 60 帧就重建解码器** → 改成只丢新帧 + 要一段 GOP。重建会砸掉硬件
  实例、把正在解的那串全作废，日志里两次 `W stalled:` 就是这么来的。
- **停机判据 1.8 秒**太紧（对端一卡就中），放到 3 秒，并要求「最近 1.5 秒还在喂」。
- 帧率显示在换解码器实例时会算成 `fps=-722`，改成负值显示 0。

### 176.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **148 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩九种场景 | **21 / 24 / 24 / 20 / 24 / 27 / 26 / 24 / 24 项，0 失败**（含 `GL=1` 与 `BARE_IDR=1`） |
| 新增断言 | 首选 `fmt=annexb`；样本原样带起始码；**关键帧自带 SPS/PPS（7,8,5）** |
| 反向验证 | 把关键帧的 SPS/PPS 去掉 → `draw=0`、`fr=0`、`rst=3`、`fmt=annexb`（复现「安静地不吐帧」） |

出包 192（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 176.6 真机判据

- `fmt=annexb` 是现在的正路（服务端给参数集，页面原样喂）；出现 `fmt=avcc`
  说明这台浏览器不认 Annex-B，退到了 description 那条。
- `rst` 应保持 **0**。再出现 `W stalled:`，说明是真的「在喂却不吐」，
  那时把同一时刻的前后 20 行发我 —— 现在它已经不会自己重启了。
- 如果还是花，且 `rst=0`、`err=0`、`dlast` 正常，那就只剩「渲染」这一层：
  看页面里有没有 `W gl-failed:`；有就是这台车机的 GL 驱动不吃 `texImage2D(VideoFrame)`，
  下一步换 `createImageBitmap(frame)` 中转（那会多一次拷贝，但不依赖驱动）。

---

## 第 177 章 六个现场问题 + 多浏览器同时操控

192 之后画面终于干净了，剩下的是使用体验上的六件事，外加一个新需求。逐条记，
因为其中三条的成因都不是"看起来那样"。

### 177.1 PC 全屏后遮罩不消失

遮罩的收起写在 `#tap` 的 `click` 里。手机上点击 → click 正常触发；**PC 上点击会先
`pointerdown` → 进全屏 → 全屏切换把随后的 click 吞掉**，于是遮罩一直挂着。
改成在 `pointerdown` 里就 `hideTap()`（`click` 里保留，纯键盘/无障碍路径还能用）。

### 177.2 浏览器模式还在按手机屏判比例

`maybeWarnResolution()` 一直拿 `screenSize()`（手机屏）和投屏画面比 —— 浏览器模式
下手机屏根本不参与显示，结论和眼前画面无关。改成：浏览器模式用 `browserFull`
（页面上报的全屏物理尺寸）比；**还没上报就干脆不比**（宁可不说，也别乱说）。
文案与标题也跟着区分「浏览器 / 手机」。

### 177.3 改了分辨率，页面一直「连接中」

`markShown()` 以前是 `if(shown) return;` —— 只在**第一次**出画时收提示。
切分辨率会换 SPS → 服务端重发参数集 → 页面重建解码器 → 再显示一次「等待画面…」，
而这时 `shown` 早就是 1 了，于是这行提示**再也不消失**。改成无条件收。

顺带说明：这个问题是 176 章「每张 IDR 都带 SPS/PPS」之后才暴露的 ——
以前浏览器样本里没有 SPS，服务端 `H264Sps.findInAnnexB()` 判不出尺寸变化，压根
不会重发参数集，所以「改分辨率」在页面上看起来是"没反应"而不是"卡住"。

### 177.4 比例条挪到顶端 + 齿轮里的「比例提醒」

底端会被全屏提示/系统手势条压住，挪到 `top:8px`，右侧留 96px 给全屏按钮和齿轮。
「不再提醒」写进 localStorage 后原本无法反悔，现在齿轮里多一行 **比例提醒 开/关**，
点一下就能恢复（同时清掉 localStorage 的键并立刻重新判一次）。

### 177.5 双指缩放

- 双指捏合放大 1~4 倍，以两指中点为锚；双指拖动平移（自动夹在边界内）。
- 双击放大到 2 倍 / 再双击复位。
- **只影响浏览器这侧的显示，不转发给手机**：缩放期间不把双指当单指拖动发给对端，
  进入缩放时把已经发出去的单指 DOWN 补一个 UP（否则对端一直按着）。
- 坐标换算跟着改：`pos()` 先减平移、再除缩放，然后才按 `object-fit:contain` 折算，
  所以放大之后点哪儿还是哪儿。

### 177.6 http 自动跳到 https

8099 上只讲 TLS，浏览器里输 `http://<ip>:8099` 会直接握手失败、一片空白。
新起一条**明文监听（端口 +1，即 8100）**，读到任何请求就 `302` 到
`https://<host>:8099/`。Host 头取不到时用本地地址兜底；单连接 2 秒超时，
一个客户端出错不影响后面的。起不来只打日志，不影响主链路。

### 177.7 多浏览器同时打开、同时操控

以前是"一路占位 + 第二路 BUSY"：`pushVideo` 只发给 `videoClient`，音频也按 owner
过滤。现在全部拆掉：

- `pushVideo`：同一个 AU **发给所有页面**。每个 `Ws` 有自己的队列、字节预算和
  「只等关键帧」闸门，慢的那个只丢自己的帧，不拖累别人。
- `pushAudio`：所有 `soundOn` 的页面都收，各自缓冲各自播。
- `pushVideoConfig`：参数集变化时发给所有页面。
- 握手：不再回 `BUSY`，每个新页面都拿到 `CFG` + 参数集 + 最近一段完整 GOP。
- `RQ`：任何一路都可以要 GOP（以前只认"占位"的那一路）。
- `IDLE`：只影响自己，别的窗口照常。

日志里会多一行 `Page joined (now N browser(s) connected)`。

### 177.8 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **148 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩九种场景 | **28 / 31 / 31 / 34 / 33 / 32 / 27 / 31 / 31 项，0 失败** |
| 新增断言 | 按下即收遮罩；换参数集后提示收起；齿轮可重开比例提醒；双指放大且不误发触摸 |
| 反向验证 | （沿用 176 的）去掉关键帧 SPS/PPS → `draw=0 / fr=0 / rst=3` |

出包 193（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 177.9 真机判据

- 多开两个标签页：两边都应出画、都能点；日志出现两行 `Page joined`。
- PC 浏览器点一下：遮罩收起、进全屏；齿轮里「比例提醒」能开关。
- 改分辨率：页面会短暂显示「等待画面…」，**1 秒内自己消失**。
- 浏览器里输 `http://<ip>:8099` 仍然打不开（那是 TLS 端口）；输
  `http://<ip>:8100` 会跳到 https。

---

## 第 178 章 明文端口 8088、PC 点击、平板手势、双指转发与滚轮

### 178.1 8088：明文入口开了，但上面跑的是缓冲播放，不是 WebRTC

用户要求「http 用 8088，用 webrtc」。**8088 已经开了**：它服务的是同一个页面、
同一套协议，只是没有 TLS；非安全上下文里浏览器不给 `VideoDecoder`，页面会自动
退到缓冲播放（MediaSource）。

**没有接 WebRTC**，理由写在这儿备查：

- 那条路要把 175 章拆掉的东西整条装回来 —— 浏览器模式重新**本机解码**（否则没有
  帧源）、解码到纹理、再**硬件 H.264 编一次**、加 ICE/DTLS/SRTP 信令。
- 实测数据在 140 章：`outbound-rtp fps=13`，而解码端是 21fps；热点/VPN 下
  ICE 候选单向，直接建不起来。
- 现在 8099 上的 WebCodecs 是**直传不解码**（手机连解码都不做），画质和延迟都
  比"解→编→传"好一个档次。8088 上退一步用缓冲播放，是代价最小的兼容方案。

如果确认要 WebRTC，我按「恢复 RtcVideo + 页面 RTC 分支 + 浏览器模式重新开本机解码」
单独做一轮，但请先接受 13fps 这个上限。

### 178.2 PC 上按钮要双击

两个原因叠在一起：

1. 遮罩 `#tap` 盖在最上面（z-index 20），第一次点击落在它身上；
2. `onDown` 里 `preventDefault()` 把随后的 `click` 一起吞了。

改：遮罩 `pointer-events:none`（它只是提示，不该拦点击），并在 `onDown` 里用
`uiTarget()` 判断落点是不是 `#fs/#gear/#cfg/#asp` —— 是就直接 return，**不
preventDefault、不发触摸**，让按钮自己的 click 正常触发。

### 178.3 平板：遮罩消失了，但没全屏、也没声音

平板上 `pointerdown` 期间很多浏览器不允许 `AudioContext.resume()`，
`requestFullscreen()` 也只认 `click`。以前只在 `pointerdown` 做这两件事，
遮罩是我们自己收的（所以"看起来有反应"），全屏和声音都没成。

改：新增 `firstGesture()`，`pointerdown` 和 `document.click` 都调一次（成功过的
内部是 no-op）；`resume()` 的 Promise resolve 之后才 `askSound()`，并挂
`onstatechange` 兜底；`fsRequest()` 在拿不到任何全屏 API 时（iOS Safari 只允许
`<video>` 全屏）明确提示「请用浏览器菜单里的全屏」，而不是默默失败。

### 178.4 双指：改成转发，不再缩放本页

上一版把双指做成了本页 transform 放大 —— 方向错了。用户要的是**像本机投屏那样
缩放地图**，也就是两根手指要原样转给手机。

协议里本来就有：复合动作 `0x68001` 的 body 带 `pointerx/pointery`，动作码用
Android 的约定（`POINTER_DOWN|1<<8` = 261、`POINTER_UP|1<<8` = 262）。页面现在：

- 单指 → `T <a> <x> <y>`（不变）；
- 第二根按下 → `T2 261 x1 y1 x2 y2`；
- 双指移动 → `T2 2 x1 y1 x2 y2`（16ms 节流）；
- 抬起其中一根 → `T2 262 ...`，剩下那根重新发一次 `T 0` 接上。

服务端 `T2` 解析后交给 `Listener.onBrowserTouch2()`（接口给了默认实现，旧实现
不用改），`DbgActivity` 用 `CarlifeTouch.actionBody(code, x, y, px, py)` 发出去
—— 和本机投屏走的是同一条路、同一套动作码。**本页的 transform 缩放整套删掉。**

### 178.5 鼠标滚轮

手机应用不认"滚轮"，所以翻译成**一次上下滑动**：按下 → 若干次移动 → 抬起。
一格约 12% 画面高度，方向按 `deltaY`（向下滚 = 手指上移）；停手 140ms 才算一笔
结束，连续滚动会续着同一笔（有惯性）。手指正按着时忽略滚轮，避免两笔手势打架；
`pagehide` 时补一个 UP，别把 DOWN 留在对端。

监听必须 `{passive:false}`，否则 `preventDefault` 会被浏览器忽略、页面跟着滚。

### 178.6 清理

- 删掉本页缩放那一整套（`applyZoom/clampPan/zoomTo/zoomReset/pinch`）；
- 删掉已经没有入口的 `tapStart`（遮罩不再接收事件）；
- 删掉服务端 8100 的 302 跳转（被 8088 的明文页面取代），连带
  `redirectServer` / `acceptRedirects`；
- 页面里早已不存在的 `#v`（MJPEG 用的 img）确认没有残留引用。

### 178.7 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **149 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩九种场景 | **31 / 34 / 34 / 37 / 36 / 34 / 30 / 34 / 34 项，0 失败** |
| 新增断言 | 遮罩按下即收；换参数集后提示收起；齿轮可重开比例提醒；双指走 T2 且**本页无 transform**；滚轮先按下再推进且方向正确 |

出包 194（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 178.8 真机判据

- PC：比例条/设置/全屏**单击**就响应。
- 平板：点一下 → 遮罩消失、进全屏、有声音；若浏览器不支持网页全屏，会看到
  「请用浏览器菜单里的全屏」。
- 双指在浏览器里**不会**把画面拉大，而是让手机上的地图自己缩放；日志里是
  `Browser two-finger action=261/2/262`。
- 滚轮上下滚 → 手机上对应内容跟着滚。
- 8088：`http://<ip>:8088` 能打开，走缓冲播放（`P dec=mse`）。

---

## 第 179 章 明文页面改走 WebRTC；滚轮改平滑

### 179.1 为什么明文要 WebRTC

8088 是明文入口，非安全上下文里浏览器不给 `VideoDecoder`，只剩 MediaSource 那一条
路 —— 而那条路要我们自己负责 fMP4 封装、时间轴、关键帧，176 章我们已经知道它的
后果：花屏。WebRTC 把「拆包 → 抖动缓冲 → 解码 → 上屏」整段交给浏览器自己的媒体
管线，手机这边只负责编码，天然绕开了我们最不可靠的那一段。

于是链路变成：

```
https://ip:8099   WebCodecs（直传，手机不解码）        ← 首选
http://ip:8088    WebRTC（手机解码到 OES 纹理 → 编码） ← 明文/老浏览器
                  失败 → 缓冲播放（MediaSource）
```

### 179.2 接法

**页面**（`BrowserPage.startRtcSink`）：
`RTCPeerConnection({iceServers:[]})` → `addTransceiver('video',{recvonly})` →
`createOffer` → 等候选收齐（800ms 兜底）→ `RTC <sdp>`；收到 `ANS <sdp>` 就
`setRemoteDescription`，`ontrack` 把 `srcObject` 挂到 `<video>` 上。
ICE 变 `failed/disconnected/closed` → 自己 `rtcStop()` 并退 `startMse()`
（有画面比没画面强）。`ERR ...` 同理。

**服务端**：`RTC <offer>` → `Listener.onRtcOffer(offer)` → 回 `ANS <answer>`；
拿不到就回 `ERR rtc-unavailable`。原来这条分支只会回 `GO`（当成老页面）。

**手机端**：`onRtcOffer` 里先把 `rtcWanted` 置真，**让本机解码跑起来**
（`startDecoder` 里那句「浏览器模式一律不解码」现在多了 `&& !rtcWanted`），
解码器输出面用 `rtcVideo.surface()`（OES 纹理），编码器直接吃纹理。
`onAccessUnit` 在转发之外**再喂一次本机解码器**，只在这时发生。
`ensureRtcVideo()` 里那条「10 秒连不上就切 MJPEG」改成「告诉页面，让它退缓冲播放」
—— MJPEG 那条管线 172 章就删了，切过去只会得到黑屏。

### 179.3 「WebRTC 能不能裸传 H.264」

**可以，但要自己写编码器。** `libs/jar/webrtc-150.jar` 里 `org.webrtc.VideoEncoder`
是公开接口（`initEncode/encode/release/createNativeVideoEncoder`）。做法是：

1. 自定义 `VideoEncoderFactory`，返回一个 Java 编码器；
2. `createNativeVideoEncoder()` 返回 `0` —— libwebrtc 就会走 Java 实现，不再调 native；
3. `encode(frame, info)` 里**不看像素**，把手上那份现成的 H.264 AU 塞进
   `EncodedImage`（Annex-B，带 SPS/PPS 的 IDR 标 `FrameType.KEY`），用
   `frame.getTimestampNs()` 当时间戳，回调 `onEncodedFrame`。

这样 RTP 包里的就是**对端原来那一路 H.264**，不解码、不重编码，画质和延迟与
https 那条直传一致。风险在于这套 Java 编码器路径依赖 libwebrtc 的 wrapper 行为
（丢帧/请求关键帧/码率分配都要自己兜），而且必须真机验证，所以这一版**没有做**。
先跑通「解码 → 硬件编码 → RTP」，确认局域网稳定，再决定要不要换成裸传。

### 179.4 滚轮改平滑

上一版每个滚轮事件直接跳 12% 画面高度，看起来是一跳一跳的。现在：

- 滚轮只改**目标位置**，每 16ms 用缓动走剩余距离的 30%（起步快、收尾软）；
- 一格约 **6%** 画面高度（原来的一半，慢一点更好跟）；
- 停手后等 180ms、且已经走到目标才抬起手指。

顺手修了一个真 bug：原来负责收尾的计时器在「还在缓动」时直接 return，之后**再也
没人负责抬起手指** —— 对端会一直按着，后续点击全废。现在收尾由
`wheelScheduleEnd()` 自己重排，走到目标后再等 120ms 结束。

### 179.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **149 classes** |
| `build-test.sh` | **498 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩九种场景 | **32 / 35 / 35 / 38 / 37 / 35 / 31 / 35 / 35 项，0 失败** |
| 明文探针（`.tmp/probe_rtc.js`） | 页面在 `http` 下确实发出 `RTC v=0 fake-offer`，无异常 |
| 新增断言 | 滚轮先按下、平滑推进（多次 MOVE、y 单调）、最后一定抬手 |

出包 195（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 179.6 真机判据

- `http://<ip>:8088`：页面先发 `RTC <offer>`，日志里出现
  `RTC offer from the page` 与 `Browser video: ...`；`P dec=rtc`、
  齿轮里显示「H.264 · WebRTC」。
- 若 ICE 不通：日志 `No ICE connection in 10s, telling the page to fall back`，
  页面自动转 `dec=mse`（能看，但就是老样子）。
- `https://ip:8099` 完全不受影响，仍然是 `dec=wc`。
- 滚轮：屏幕内容平滑滚动，松手后不会「黏住」（日志里每笔最后一条是 `T 1`）。

### 179.7 差点又白做一次：R8 把整条 RTC 路径当死代码删了

第一版接完、编译通过、页面也真的发出了 `RTC <offer>`，但出包后抽查 dex：

```
Local decoder -> WebRTC texture      MISS
Cannot start WebRTC                  MISS
Feeding the local decoder for WebRTC MISS
```

代码写了、编译过了、**没进包**。原因是可证明的死代码：

1. `Rtc.ensure()` 从 175 章起就没有调用点了 → `Rtc.factory()` 恒为 null；
2. R8 顺着 `factory == null` 一路推下去，判定 `startRtcForBrowser()` **必然返回 null**；
3. 于是整段被删，连日志字符串一起没了。

表现会是「http 页面仍旧退到缓冲播放、仍旧花屏」，而日志里看不出任何异常 ——
这种"改了个寂寞"比改错更难查。

修法：在 `startRtcForBrowser()` 开头补 `Rtc.ensure(this)`（工厂初始化回来了，
字段不再可证明为常量），并**把 RTC 的启动从 `startDecoder()` 的 else 分支移到
`onRtcOffer()` 直接调用** —— 那条 else 分支同样挂在 `decodeOnRtc` 上，也一并被裁掉了。

复核方式固定下来：**出包后必须在 dex 里抽查关键字面量**，不能只看编译通过。

```
$ python -c "b=open('classes.dex','rb').read(); print(b.find(b'Local decoder -> WebRTC texture'))"
2893499
```

---

## 第 180 章 浏览器模式那块屏改成「页面」；两套尺寸档分开存

### 180.1 浏览器模式不再弹「投屏比例和手机不一致」

这个框的前提是「本机在显示投屏画面」。浏览器模式下本机一个像素都不显示，画面在
车机浏览器里，比例对不对由**页面上那条顶端提示**负责（它按浏览器全屏物理尺寸算，
还能「不再提醒」）。在这里拿手机屏去和画面比，结论和眼前看到的东西无关。

`maybeWarnResolution()` 现在在 `browserPass()` 时直接返回（留一行
`Aspect: browser mode, the page shows its own hint`）。顺带把函数里那条
`inBrowser` 分支删掉 —— 它已经是死代码，留着只会让人以为还有第二种判法。

### 180.2 投屏画面 / 浏览器，各存一套尺寸档

以前只有一个 `sizeMode`。问题是这两件事要报的根本不是同一个尺寸：

```
投屏画面   报「这台手机的屏多大」（方向按设置排好）
浏览器     报「车机浏览器全屏时多大」（页面 VW 上报的物理像素）
```

共用一个值之后，在浏览器里选过一次「屏幕分辨率」，回到投屏画面就跟着变 ——
而 1920×880 和 1264×2780 谁都不是对方想要的那个。

新增 `Prefs.browserSizeMode()` / `setBrowserSizeMode()`（键 `browserSizeMode`），
`DbgActivity` 里两个入口 `sizeModePref()` / `saveSizeMode()` 按 `browserMode()`
取和写。切模式时把该模式那一套装回链路（`link.setSizeMode(sizeModePref())`），
`0x18007` 不补发，所以只影响下一次握手 —— 和这条链路上其它尺寸改动一致。

### 180.3 崩溃提示只在崩过之后的那一次启动里出现

`showLastCrash()` 在 `onCreate` 里调。而 Activity 会因为旋转、切深浅色、从浏览器
模式回首页反复 `onCreate` —— 于是「上次运行时崩溃」那段被贴了一遍又一遍，看起来
像每次打开都在崩。

新增 `Crash.alreadySeen()` / `markSeen()`：把报告第一行（`time ...`）记进
`files/crash-seen.txt`，同一份只展示一次。**不删 `last-crash.txt`**：它还要留给
`media3TookUsDown()` 判断上一轮是不是 media3 把进程带走的。点「知道了」仍然走
`clearLast()`（连报告一起删）。

### 180.4 浏览器模式那块屏改成一个「页面」

原来是黑底 + 居中白字 + 底部四颗浮层按钮。浏览器模式下这块屏只是「去哪儿打开」，
它本来就该是首页那样的一页，而不是投屏画面那样的沉浸层。现在：

```
页底色 + 页头（浏览器模式 / 在车机的浏览器里打开下面的地址）
卡 1  浏览器连接 · 画面通路
卡 2  地址（点一下展开全部）+ 自签证书怎么放行
卡 3  说明（本机不显示画面、声音由浏览器出、免证书入口）
四颗按钮 首页 / 断开 / 重连 / 退出（平分一行，都不加强调色）
```

用 `Ui.pageBg / pageHeader / card / row / section / pill`，所以**亮暗两套跟着主题
自动走**（这些色都是 `Ui.theme()` 按主题刷过的静态值）。滚动用系统 Stretch
Overscroll，和首页一致。

顺手修掉一个会让页面在换主题后彻底变黑的 bug：`rebuildUi()` 会 `buildUi()`
整套重建，但 `browserOverlay / browserUrlText / browserStatText` 还指着旧 View，
`showBrowserOverlay()` 于是把**一个不在视图树上的 View** 设成可见 —— 屏幕一片黑。
现在 `buildUi()` 一开始就把这几个引用清空。

状态那两行也从一整行长文案（「浏览器 1 个连接 · 压缩帧直传（页面解码）· 已送 1896 帧」）
拆成「浏览器连接 = 1 个」「画面通路 = 压缩帧直传」：右侧的值只有一行的宽度，
长文案会被挤爆；帧数每 15 秒本来就有一行 `VIDEO forward` 日志。

### 180.5 浏览器模式下侧边返回直接回首页

这块屏现在是页面，四个动作都在页面上，没有再弹「投屏中 / 首页 · 重连 · 退出」
三选一的必要。`handleBack()` 在 `PAGE_CAST && browserPass()` 时直接
`backToHome()`（不断链，浏览器会话也照常）。投屏画面那条路不变。

### 180.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **149 classes** |
| `build-test.sh` | **498 / 0** |
| 页面脚本 | 未改（`BrowserPage.kt` 一字未动），九种场景沿用 179 章结果 |

出包 196（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 180.7 真机判据

- 切到浏览器模式：**不弹**「投屏比例和手机不一致」；那块屏是首页那样的浅/深色页面。
- 浏览器里改「屏幕分辨率」→ 回投屏画面，后者的尺寸档**不跟着变**（两套分开）。
- 故意崩一次（或让上一次崩溃报告留着）→ 只在下一次打开时贴一次；旋转一次屏幕，
  不再重复出现。
- 浏览器模式下侧滑返回 → 直接回首页，不弹三选一。

---

## 第 181 章 浏览器页当普通页面：系统栏、跟手返回、置底按钮；浏览器模式不缩窗

### 181.1 系统栏不再隐藏

那块屏已经是一个页面（地址 + 说明 + 四个按钮），却还按投屏页的规矩把状态栏/导航栏
藏起来 —— 页头被顶到状态栏底下，看着像「一张没画完的卡片」。

`syncSystemBars()` 现在按 `page == PAGE_CAST && !browserMode` 判：浏览器模式照常
`showSystemBars()`，其余仍是投屏页那套隐藏。`showPage(PAGE_CAST)` 的根底色也跟着分：
浏览器模式用 `Ui.SURFACE`（亮色主题下不该闪一块黑），投屏画面仍是黑。

页面骨架顺带改成 `FrameLayout`（滚动区 + 置底按钮），`Ui.padForSystemBars()` 加在
这一层上 —— 内容与底部按钮一起让开状态栏 / 导航栏。

### 181.2 底部四颗按钮置底

以前它们排在滚动内容的末尾：内容一长就要滚到底才看得见「退出」。现在：

```
FrameLayout
 ├─ ScrollView（三张卡，底部留 96dp）
 └─ 竖排 dock（顶部 0.7dp 分隔线 + 四颗平分一行的胶囊）  ← Gravity.BOTTOM
```

`dock` 铺页面底色，内容从下面滚过去时被挡住，不会透出半行字。

### 181.3 侧滑返回首页，跟手动画

`OnBackAnimationCallback.onBackProgressed` 以前什么都不做（子页返回早就改成回桌面了）。
浏览器模式这块屏不一样：它确实有「上一页」——首页。于是：

1. `onBackStarted`：把这块页面 `draw()` 成一张位图（`beginBackFollow`）；
2. 同时把首页那一摞（`pager` + 底栏）显示出来 —— 它本来就压在投屏层**上面**，
   显示出来就是「下一页」；
3. `onBackProgressed`：位图 `translationX = progress * width`，跟着手指走；
4. `onBackInvoked`：扔掉位图、`backToHome()`；`onBackCancelled`：位图弹回 0，
   首页重新收起来。

**为什么不直接平移页面本身**：页面下面是投屏层，SurfaceView 在自己的合成层上，
平移一个 View 露出来的是黑色，不是首页。截图这一层是唯一能「露出真实首页」的做法
（换主题淡出用的也是同一招，见 `snapshot()`）。

API 34 以下的 `OnBackAnimationCallback` 不存在，退回普通回调：`handleBack()` 里
浏览器模式仍然是直接 `backToHome()`（没有跟手，目的地一样）。

### 181.4 浏览器模式不再显示画中画

那块屏上没有画面（画面在车机浏览器里），缩成浮窗只会得到一张写着地址的小卡片，
而用户真正在看的是车机那一页。`pipOn()` 现在多一个条件：浏览器模式下恒为 false。
于是：

- Home 键 / 侧滑离开应用 → `backToDesktop()`，不缩窗；
- 会话、常驻通知、浏览器服务全都照常（断链只由「断开 / 退出」触发）；
- `syncBackCallback()` 的 `desktopOnly` 也跟着变真，首页那条路还能拿到系统预测式返回。

### 181.5 车联有手动分辨率时，切到「随车联设置」而不是回到缩放

页面上的「缩放分辨率 / 屏幕分辨率」以前一律先 `setPeerProfile(0,0)` + `relearnSize()`，
把学到的对端档位扔掉。可是 Car+ 在手动档位下**不采纳**我们的请求，还会弹
「需要确认修改分辨率」—— 那个框整块画面都点不动。

现在 `applyBrowserSizeMode()` 先看有没有记着的对端档位（`knownPeerProfile()`：
内存优先、其次持久化）：有就**跟随它**（`setPeerProfile` + 档位回到 `SIZE_UNSET`），
提示「车联已设定分辨率，已切到随车联设置（W×H）」；只有没有对端档位时才按用户选的
缩放/屏幕走。`browserSizeMode` 也一并回到「没选过」，下次进来不会又变成缩放。

### 181.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **149 classes** |
| `build-test.sh` | **498 / 0** |
| 页面脚本 | 未改（`BrowserPage.kt` 一字未动） |

出包 197（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变，可覆盖安装。

### 181.7 真机判据

- 浏览器模式：**状态栏/导航栏在**，页头顶在状态栏下面；四颗按钮钉在底部，滚到哪儿都在。
- 侧滑：页面跟着手指右移，后面就是首页；松手落回首页，中途放弃会弹回原位。
  日志多一行 `Back gesture on the browser page: following the finger back to home`。
- 按 Home 键：直接回桌面，**不出现浮窗**；日志 `PiP off (browser mode has no picture)`。
- 浏览器里点「缩放/屏幕分辨率」时若车联自己设过分辨率：提示变成「已切到随车联设置
  （W×H）」，不会再把请求压回 1920。

---

## 第 182 章 重启后不再退回手机分辨率；预测式返回；首页转场；首页退出键；minSdk 32

### 182.1 重启后又变回手机分辨率

浏览器要报的尺寸来自页面的 `VW`（全屏物理像素），可页面是**连上之后**才上报的，
而握手比它早。所以每次冷启动的第一次握手只能拿 `screenSize()`（手机屏）去谈 ——
用户看到的就是「每次重启，浏览器投屏分辨率又变回手机分辨率」。

现在把上一次的全屏尺寸落到偏好里（`browserW` / `browserH`，只在 `full=1` 时写），
启动时在建链之前装回 `browserFull`。于是重启后的第一次握手报的仍然是浏览器那一套；
页面连上后若尺寸变了，照旧覆盖。

### 182.2 预测式返回动画

原来跟手只有「页面平移」：底下的首页是硬生生按原尺寸出现的，和系统那套观感对不上。
现在按 Material 预测式返回的数值补上：

```
这一页     translationX: 0 → 宽     alpha: 1 → 0.88     四角收圆 18dp
上一页     scale: 0.92 → 1          alpha: 0.55 → 1
```

取消手势时两条都反向播回去（160ms），不会「啪」一下复位。
`android:enableOnBackInvokedCallback="true"` 本来就在清单里，所以 13+ 上
`onBackStarted/Progressed` 都是系统喂给我们的（不是自己拦手势）。

### 182.3 底部按钮样式 + 「首页」转场

四颗按钮以前一模一样，全是一个中性胶囊 —— 一屏四个出口，看不出哪个是「回去」。
现在分三档（见 `addBrowserAction`）：

```
首页   tonal（primary container 底 + on-primary-container 字）
断开/重连  中性容器色
退出   中性底 + 错误色文字
```

首页那颗还走**转场**：不再硬切，而是复用侧滑那套 —— 页面截图 220ms 滑出去，
首页同时从 0.92 长回原尺寸，落定后才真正 `backToHome()`。

### 182.4 首页「进入投屏」右边加「退出」

连上之后首页主按钮是「进入投屏」，想退出得先进投屏页、按返回、再从三个选项里挑
「退出」—— 三步。现在主按钮右边多一颗「退出」（中性底 + 错误色字，84×54），
只在这个状态下出现；「开始连接 / 停止等待」时它不出现（那两种状态下退出和
「停止等待」是一回事，多一颗只会让人犹豫按哪个）。

### 182.5 minSdk 33 → 32

`manifest` 的 `<uses-sdk>` 与 `build.sh` 的三处（d8 `--min-api`、aapt2 两处
`--min-sdk-version`）一起改成 32。

32 上没有 `OnBackInvokedDispatcher`：`installBackHandler()` 里那次注册会抛
`NoSuchMethodError`，被现有 `catch (Throwable)` 接住（`backMode = 0`），返回落到
`onBackPressed()` —— 那个方法本来就在，直接进 `handleBack()`，目的地与 13+ 一致
（首页/设置/投屏页的分流全一样），只是没有跟手动画。

### 182.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **151 classes** |
| `build-test.sh` | **498 / 0** |
| `BrowserPage.kt` | 未改（1404 行 JS，语法检查通过） |

出包 198（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），minSdk 32，签名不变。

### 182.7 真机判据

- 浏览器模式连上一次（页面报过全屏尺寸）→ 杀掉进程重开 → 第一次握手的
  `Encoder size for 0x18007` 里报的仍是浏览器那一套（日志会带 `[scaled to 1920]`
  或原生尺寸），不再出现手机屏的尺寸。
- 侧滑：这一页缩小 + 右移 + 四角收圆，后面首页从 0.92 长到 1；松手落定、放弃弹回。
- 底部按钮：首页是浅蓝底、退出是红字；点首页有 220ms 的滑出转场。
- 首页连上后：「进入投屏」右边出现「退出」；没连上时它不出现。
- Android 12 机器：能装能开，返回键行为与 13+ 一致（没有跟手动画）。

---

## 第 183 章 返回动画改成标准预测式；退出键上色；两套分辨率各自切换；证书的账

### 183.1 上一版返回动画的三个错

现场反馈是「下层内容应该从左侧往中间推，而且现在最底层又透了浏览器模式的内容」。

上一版（182 章）做的是：这一页平移 + 淡出，首页从 0.92 放大 + 由半透明变实。
三处都不对：

1. **首页从 0.92 长大** —— 那是「打开一页」的观感，不是「返回上一页」。标准预测式
   返回里，上一页是**从左侧偏一点的位置往中间推**。
2. **首页 alpha 从 0.55 起** —— 半透明的首页会把底下的投屏层透出来。用户看到的
   「最底层透了浏览器画面」就是它。
3. **投屏层没收起** —— 首页缩到 0.92 时四周那圈缝隙里，露的正是浏览器那一页。

现在的数值：

```
这一页（截图）   translationX: 0 → 宽     scale: 1 → 0.96    四角收圆 18dp    alpha 恒 1
首页             translationX: -22% 宽 → 0   scale: 0.94 → 1   alpha 恒 1
投屏层           跟手期间 INVISIBLE（取消时放回、提交时由 showPage 收掉）
```

位移是按比例算的，所以任何进度下「首页的右边缘」都盖在「截图的左边缘」左边，
两者始终重叠 —— 中间不会漏出一条黑缝。

### 183.2 退出键

- **首页那颗**：底从 `CONTAINER_HIGH` 改成 `CONTAINER_HIGHEST`。前者**就是卡片的底色**，
  等于没有底，看着像"一行红字飘在卡上"。宽度 84 → 76dp，主按钮多一点空间。
- **浏览器页那颗**：从「中性底 + 红字」改成**错误容器**（`ERROR_CONTAINER` 底 +
  `ON_ERROR_CONTAINER` 字）—— 深色页面里只把字染红几乎看不出来。

### 183.3 两套分辨率各自切换

尺寸档本来就分两份存（182 章），但**首页那一行没跟着换**：切到浏览器之后，
它还在讲投屏那一套（甚至拿上一轮投屏的实测 `videoW/H` 冒充）。现在：

- `updateHomeRes()` 成为唯一入口，标题也一起换：浏览器模式 → 「浏览器画面」，
  投屏 → 「投屏画面」；
- `castResText()` 在浏览器模式下**跳过**投屏的实测尺寸与协商值，直接走
  `plannedCastSize()`（以浏览器全屏尺寸为基准算出来的那一对）；
- `syncBrowserMode()` 两个分支（进浏览器 / 退投屏）都补了 `syncEncodeSize()` +
  `updateHomeRes()`，切换那一刻链路上的目标尺寸和界面上显示的数字一起变。

### 183.4 免费证书：能不能躲掉那个提示

结论先写在这里，回答「能不能申请免费证书、能不能续期、续期后别的设备会不会再提醒」：

**不能给私有 IP 发。** Let's Encrypt / ZeroSSL 这些免费 CA 只认**公网可解析的名字**
（DNS-01 / HTTP-01 验证），CAB 规范也禁止给 RFC1918 地址发证书。2025 年 LE 开放的
IP 证书同样只覆盖公网 IP，而且有效期只有 6 天。所以 `https://192.168.1.23:8099`
这条路走不通，除非：

1. **买个域名 + DNS-01**：`car.example.com` 的 A 记录指向内网 IP，验证走 DNS TXT，
   证书发得下来，浏览器不会再提示。代价是手机端要跑 ACME 客户端（要托管 DNS API
   凭据，风险不小），或者手动把证书 + 私钥塞进 APK / 设置里；
2. **在客户端装根证书**（mkcert 那套）：车机浏览器基本不让装 CA，不可行；
3. 维持现状：自签 + 首次点「高级 → 继续前往」。**反正只有第一次**。

**续期**：真证书 90 天一次；同域名、同 CA 续期不会让浏览器再提示（它只认链和名字）。
**但换掉自签证书会让所有设备再提示一次** —— 浏览器是按「主机:端口 + 证书指纹」
记例外的，指纹一变就等于新站。所以现在的做法是**一张写死到 2036 年的自签证书**，
尽量不改它（真换了就要重新点一次）。

### 183.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **151 classes** |
| `build-test.sh` | **498 / 0** |
| `BrowserPage.kt` | 未改 |

出包 199（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 183.6 真机判据

- 侧滑：这一页右移 + 略微缩小、四角收圆，**首页从左边推过来**；背景不再透出浏览器画面。
- 松手落定回首页；中途放弃，首页缩回原位、这一页滑回来。
- 首页那颗「退出」有明显的底（比卡片亮一档），不是纯红字。
- 切到浏览器：首页那一行标题变「浏览器画面」、数字变成浏览器基准的尺寸；
  切回投屏：标题和数字一起变回投屏那一套。

---

## 第 184 章 跟手动画收尾：圆角、压暗、松手补完、进入与 inset

这一章把上一版（183）跟手动画里"看着不对"的五处一次改掉。共同点：**动画的每一帧
必须由同一个函数算**，否则手势、松手补完、取消回弹三条路会各走各的。

### 184.1 圆角跟着进度长

183 版给截图设了固定 18dp 圆角 —— 起手第一帧就四角收圆，整屏变成"一张浮起来的卡片"，
不像系统那套。标准做法是**位移到哪儿、圆角长到哪儿**：

```
圆角 = 18dp × progress      （起手 0，滑到底 18dp）
```

`outlineProvider` 每次读 `backShotRadius`，进度更新时 `invalidateOutline()`。

### 184.2 底层由暗到亮

183 版让首页从 0.94 长到 1 —— 位置对了，但"出现"这件事没有层次：它是一下子就亮着的。
标准预测式返回里，被露出来的那一页压着一层暗色，**随着推入由暗转亮**。新增一层
`backScrim`（纯黑 View，压在首页之上、截图之下）：

```
alpha = 0.45 × (1 - progress)      （起手 45% 暗，落定全亮）
```

### 184.3 松手后补完，不是一下子出来

183 版 `onBackInvoked` 直接扔掉截图 + 切页：从 60% 一把跳到结束，看着像闪了一下。
现在松手 / 取消都走 `settleBackFollow()`：按**剩余距离**算时长（220ms 走完全程，
最少 90ms），用同一条曲线把进度补到 0 或 1，落定后才收尾（回首页 / 放回投屏层）。

### 184.4 进浏览器页是反过来的

以前 `showPage(PAGE_CAST)` 是硬切。现在进入时放一遍**反向**动画：这一页从屏幕右侧
推进来（260ms，同一条曲线）。只在"从别的页进来"时放 —— 旋转、换主题引起的
`showPage` 不算进入，跟着滑一下反而怪。

### 184.5 那几个字跑到状态栏上面去了

那块页面是**切页之后才 addView 上去**的：窗口的 inset 早在切页时就派发完了，
新子树不主动要一次就永远拿不到 —— `setOnApplyWindowInsetsListener` 不会自己触发。
于是 `Ui.padForSystemBars()` 一次都没跑，页头顶在状态栏上。

```kotlin
ov.requestApplyInsets()        // 挂上去之后主动要一次
ov.post { if (ov.paddingTop == 0) applyBrowserPageInsets(ov) }   // 兜底：直接问窗口要
```

`applyBrowserPageInsets()` 读 `rootWindowInsets` 的 systemBars + displayCutout，
直接写进内边距。正常路径仍然走监听器（旋转、刘海变化会自己更新），兜底只在
"首次派发丢了"时补一刀。

### 184.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **153 classes** |
| `build-test.sh` | **498 / 0** |
| `BrowserPage.kt` | 未改 |

出包 200（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 184.7 真机判据

- 侧滑起手那一帧是**整屏直角**，滑动过程中四角才慢慢收圆；首页从左边推入、由暗转亮。
- 在 60% 处松手：画面会**继续滑完**再回首页（约 90~130ms），不是瞬间切过去。
- 中途放弃：首页缩回、这一页滑回来，也没有跳。
- 从首页点进浏览器模式：这一页从右侧推进来。
- 浏览器页的标题与首页标题**左对齐、同在状态栏下方**（不再压到状态栏上）。

---

## 第 185 章 圆角取屏幕的；按钮搬到首页；投屏页返回回首页；切模式别丢视口

### 185.1 侧滑圆角 = 屏幕圆角

上一版写死 18dp。手机上屏幕四角本身就有圆角（0.5~1cm），滑出去的页面对着
18dp 的弧看起来明显「不贴边」。改成运行时取：

```kotlin
display.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius   // API 31+
```

取不到（个别 ROM 不支持）才退回 28dp（和卡片同档）。缓存一次，别每帧问系统。

### 185.2 进入动画放慢

260ms 一眨眼就没了，看不出是「推进来」。改 380ms，曲线不变。

### 185.3 浏览器页的四颗按钮搬到首页

浏览器页现在只剩「地址 + 状态 + 说明」三张卡 —— 一块页面摆四个动作，既压内容，
又要和维护另一套按钮逻辑。首页在连上之后出现一排**等宽**的次要动作：

```
[        进入投屏（主按钮，独占一行）        ]
[   断开   ] [   重连   ] [   退出   ]
```

三颗都是 `CONTAINER_HIGHEST` 底（卡片是 `CONTAINER_HIGH`，同色等于没底）、
54dp 等高、平分一行；只有「退出」用错误色字。没连上时整排收起 —— 那时主按钮是
「开始连接 / 停止等待」，摆出来只会让人犹豫按哪个。

### 185.4 投屏页的返回也直接回首页

以前投屏页按返回弹「首页 / 重连 / 退出」三选一。现在这三件事首页上都有按钮，
再弹一次只是多一步；而且浏览器模式那边本来就是直接回首页，两条路终于一致了。
`confirmExitCast()` 一并删掉。

### 185.5 切输出方式时视口尺寸不能丢

`syncBrowserMode()` 退出浏览器模式时会把内存里的 `browserFull` 清零（车机那边的
窗口可能变过）。但切回来时没有从偏好装回去 —— 于是那一刻 `encodeScreenSize()`
退回手机屏，「浏览器画面的分辨率」就变成手机分辨率了。

现在切进浏览器分支时先补一次：

```kotlin
if (browserFull[0] <= 0) prefs.browserW/H -> browserFull
```

紧接着才 `setSizeMode(sizeModePref())` + `syncEncodeSize()` + `updateHomeRes()`，
所以首页那一行的标题和数字是同一次刷新的结果。

### 185.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **152 classes**（删了浏览器页按钮那套） |
| `build-test.sh` | **498 / 0** |
| `BrowserPage.kt` | 未改 |

出包 201（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 185.7 真机判据

- 侧滑到底时那一页的四角弧度和屏幕四角一致（不再是写死的 18dp）。
- 从首页点进浏览器模式：推进来慢一档（380ms），看得出是「滑进来」。
- 浏览器页只剩三张卡；断开 / 重连 / 退出都在首页那一排。
- 投屏页按返回直接回首页，不再弹三选一。
- 投屏 ↔ 浏览器来回切：首页「浏览器画面 / 投屏画面」那一行的数字每次都跟着换，
  不会变成手机分辨率。

---

## 第 186 章 圆角改问窗口要；进浏览器页改成返回的逆过程；次要动作改文字按钮

### 186.1 圆角还是不对：换一个来源

上一版问的是 `Display.getRoundedCorner()` —— 那是**整块屏幕**的圆角。窗口可能还有
自己的圆角（刘海、挖孔、系统给的窗口边界），两者在部分 ROM 上差一截；而系统播
"窗口收缩"动画时用的是**窗口**那一份，所以用户看到的是"首页返回桌面的圆角对，
侧滑的不对"。

现在：`rootWindowInsets.getRoundedCorner(TOP_LEFT)` 优先 → `Display` 兜底 → 28dp 兜底，
并把最终取到的值和来源打进日志：

```
WEB  Back corner radius = 132px (window)
```

（作者只有一台机器，圆角再不对时这行就是唯一线索：`window` / `display` / `fallback-28dp`。）

### 186.2 进浏览器页 = 返回的逆过程

上一版只让这一页从右边推进来，首页在 `showPage` 里瞬间消失 —— 看着不像"盖上去"。
现在是**完全对称**的两段：

```
这一页     translationX: 宽 → 0
首页       translationX: 0 → -22% 宽     scale: 1 → 0.94
压暗层     alpha: 0 → 0.45
```

实现上仍然用截图：`pager` 压在投屏层上面，真要让这一页盖住它就得改层级，而改层级会
连累底栏和日志面板。两张截图都挂在 `root` 最上层，先后关系由添加顺序决定：

```
[homeShot]  [dim]  [pageShot]     ← pageShot 最后加，自然压在首页之上
```

首页那张必须在 `showPage` **切页之前**拍（切完它就 GONE 了），所以拍照片放在
`showPage` 开头。第一次进浏览器模式时 overlay 还没量过宽度，动画会等一帧再来
（`enterAnimWaiting`，只等一次）。

### 186.3 次要动作改成文字按钮

上一版做成三颗等高的深色胶囊（`CONTAINER_HIGHEST` 底），压在状态卡上像三块砖 ——
卡片本身已经是 `CONTAINER_HIGH`，再叠一层明度差很大的块，视觉重量直接盖过主按钮。

现在用 `Ui.textButton`：**不铺底色**，只有一层按压涟漪，48dp 高、等分一行。
断开 / 重连用强调蓝（表示"可以按"），退出用错误色（唯一的破坏性动作）。

### 186.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **153 classes** |
| `build-test.sh` | **498 / 0** |
| `BrowserPage.kt` | 未改 |

出包 202（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 186.5 真机判据

- 侧滑到底时四角弧度与"首页返回桌面"那套动画一致；日志里有
  `Back corner radius = …px (window|display|fallback-28dp)`。
- 从首页进浏览器模式：这一页从右推进来，**首页同时往左退、逐渐变暗**；380ms，
  和侧滑返回正好是对称的两段。
- 首页连上后那排次要动作是蓝色/红色的**文字**，不再是三块深色胶囊。

---

## 第 187 章 圆角不再渐变；次要动作挪到主按钮上方；学到 ≠ 跟随

### 187.1 圆角直接就是屏幕圆角

上一版让圆角从 0 长到屏幕圆角（`radius × progress`）。起手那几帧能明显看出四角在
"长出来"，反而假 —— 系统的窗口收缩动画里，圆角是**一开始就在**的。现在直接给终值。

### 187.2 三颗次要动作挪到主按钮上面

顺序改成「断开 / 重连 / 退出」在上、「进入投屏」在下：主按钮是这一页的目标，
放在最下面最好按；三颗次要动作降一档放在它上面，误触也不会把会话断掉。

### 187.3 学到 ≠ 跟随（这次是真的分开了）

现场日志把因果链写得很清楚：

```
07:48:15.593  0x18007 plaintext {1:926, 2:1920}        ← 报出去的是竖的 926x1920
07:48:15.794  Peer video format 926x1920 - we asked 1920x880
07:48:19.995  Encoder size -> 926×1920 [peer-own profile] [other orientation]
```

`926×1920` 是**竖**的，而用户的设置是横屏 + 缩放分辨率（1920×880）。它是上一轮
`notePeerSize` 学到的（对端把自己夹成竖的），学到的同时又调
`prefs.setPeerProfile(w,h)` 把「正在跟随」这一位置真了 —— 于是下次冷启动直接报它，
下拉框也写成「随车联设置」。用户看到的就是「明明没手动改过分辨率，画面自己跳去跟随车机」。

三处一起改：

1. **`notePeerSize` 不再接管**：没在跟随时，学到的尺寸只通过新的
   `Listener.onPeerSize()` 记进偏好（`Prefs.setPeerSize`，**不动 `peerActive`**），
   下拉框里能看到「随车联设置（W×H）」，但下次握手仍按用户的档位请求。
   已经在跟随的情况下，学到新尺寸才更新（那是用户自己选的跟随）。
2. **方向相反的对端档位直接不认**：`setCarScreen` / `notePeerSize` 都加了这一条 ——
   把 `926×1920`（竖）当成「对端手动档位」，去顶掉横屏设置，本来就是错的。
   遇到就丢掉记忆并打日志。
3. **`knownPeerProfile()` 必须看 `peerActive`**：`peerW/H` 是历史值（学到过就一直留着，
   好让下拉框列得出来），只看 w/h 的话早就不跟随的那一对会冒充「正在跟随」。

自测同步更新：那条「对端档位优先于方向档」的断言改成新行为，另外补了 7 条
（学到不接管 / 跟随时才更新 / 竖向尺寸不接管 / 重复学到不清跟随）。

### 187.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **153 classes** |
| `build-test.sh` | **505 / 0**（新增 7 条） |
| `BrowserPage.kt` | 未改 |

出包 203（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 187.5 真机判据

- 侧滑起手那一帧四角就是圆角，不再"长出来"。
- 首页连上后：断开 / 重连 / 退出 在主按钮**上面**，「进入投屏」在最下面。
- 投屏 ↔ 浏览器来回切：那一行始终是「缩放到 1920 / 屏幕分辨率」里的某一个，
  不会自己变成「随车联设置」。日志里若出现
  `other orientation, remembering it for the menu only` 就是它被正确忽略了。

---

## 第 188 章 换输出方式就重连；四个动作折两行；比例提醒怎么避开浏览器的全屏提示

### 188.1 换输出方式后自动重连

以前改「输出方式」只把该模式那一套尺寸装回链路，然后就不管了 —— 可 `0x18007`
**不补发**（补发会重建对端编码器），所以下一次握手才生效。用户看到的是
「切了没反应，得自己再按一次重连」。

而且不只是尺寸：通路本身也换了（投屏画面 = 本机解码上屏，浏览器 = 压缩帧直传），
这也要靠一次新的握手才干净。所以 `pickOutputMode()` 在 `syncBrowserMode()` 之后，
若会话在线（`castingLive()`）就直接 `reconnect()`，提示也改成
「正在用新的分辨率重新连接…」。

### 188.2 四个动作折成两行

```
[  进入投屏  ][  重连  ]      ← 一实心 + 一描边，都是"往下走"
[ 断开 ][ 退出 ]              ← 两个文字按钮，都是"结束这件事"
```

一行四颗的问题不是好看不好看：一行里四个等宽按钮，每个只剩 80dp 左右，
「进入投屏」四个字会被挤到折行；而且四颗轻重不分，拇指容易按到隔壁 ——
按错「退出」就是会话没了。折两行之后主路径和收尾分开，误触面也分开了。

「重连」用 `Ui.outlinedButton`（和主按钮等高 54dp、描边），所以第一行两个按钮
是同一档的两种样式；第二行两个文字按钮轻一档。整个动作区仍然只在「已连上」时出现。

### 188.3 比例提醒避开全屏提示：三层，因为没法探测

浏览器的全屏提示**画在页面之外**（Chrome 顶部「按 Esc 退出全屏」、部分车机 WebView
和 Windows 版在底部），`z-index` 再高也压不过它，也没有任何 API 能知道它此刻在哪、
占多高。所以只能三层叠加：

1. **位置默认放在 20%**。实测顶部提示占 0~10%、底部提示占 86~100%，中间这一带是空的。
2. **晚 2.6 秒再显示**（`ASP_DELAY`）。各家提示停留都在 2 秒内，等它走了再出现，
   就不会出现"提示条和浏览器提示挤在一起"。
3. **整条可以上下拖**，位置按百分比存进 `localStorage`（`cmAspTop`）。哪台设备的
   提示位置不一样，用户自己拖开一次，下次沿用。

拖动只对提示文字生效：按在 `.b`（缩放/屏幕/忽略/不再提醒）上不拖 —— 那几下是点击。
`#asp` 加 `touch-action:none`，否则拖动时页面会跟着滚。文案前面那个 `⋮⋮` 就是
「这个能上下拖」的暗示（手机上没有 cursor 可看）。

### 188.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **153 classes** |
| `build-test.sh` | **505 / 0** |
| `.tmp/mse_test.js` | **26 / 0** |
| 页面桩九种场景 | **33 / 36 / 36 / 39 / 38 / 36 / 32 / 36 / 36 项，0 失败** |
| 新增断言 | 全屏刚切换时**先不弹**（避开浏览器提示）；等提示消失后才出现 |
| 反向验证 | 把「延后显示」换回立刻显示 → 该断言立刻 FAIL（`display=block`） |

出包 204（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 188.5 真机判据

- 投屏 ↔ 浏览器来回切：日志出现 `Output mode changed: reconnecting so the new
  size/channel takes effect`，随后是新一次握手；尺寸是**该模式那一套**。
- 首页连上后：第一行「进入投屏 + 重连」、第二行「断开 + 退出」。
- 全屏后比例提醒**不会立刻弹**，约 2.6 秒后出现在上四分之一处；
  按住提示文字可以上下拖，拖动后关掉页面再进，位置还在原处。

---

## 第 189 章 两行按钮的返工：主按钮不该被一起收起，四颗要长得一样

### 189.1 未连接时主按钮不见了

188 章把四个动作装进一个 `acts` 容器、末尾写了 `acts.visibility = View.GONE`，
`setState` 里也是按 `acts` 整块开合 —— 而主按钮就在这个容器里。于是没连上时
「开始连接 / 停止等待」**跟着一起消失**，首页那一块什么都不剩下。

修法：容器常驻，**只收另外三颗**。

```kotlin
reconBtn.visibility = View.GONE     // 初始
rowEnd.visibility = View.GONE
// setState 里也只翻这两个 —— 主按钮永远在
```

主按钮在第一行是 `weight=1`，重连收起后它自然占满整行，所以未连接时仍是
原来那条整宽按钮，不需要第二套布局。

### 189.2 四颗按钮统一成一种样式

188 章是「第一行实心 + 描边、第二行两个纯文字」—— 三个样子拼在一起，
看着像从别处搬来的按钮。现在统一成 `actionPill()`：

```
54dp 胶囊 · 15sp 中等字重 · 居中 · 内边距一致 · 同一种涟漪
  进入投屏   PRIMARY 底 / ON_PRIMARY 字            实心强调
  重连       PRIMARY_CONTAINER 底 / ON_PRIMARY_CONTAINER 字   强调淡底
  断开       CONTAINER_HIGHEST 底 / TEXT 字         中性
  退出       ERROR_CONTAINER 底 / ON_ERROR_CONTAINER 字        错误淡底
```

形状完全一样，只靠底色分层 —— 既看得出主次，又不会显得是四种控件。
顺手删掉已经没人用的 `secondaryAction()`（纯文字按钮那套）和
`Ui.outlinedButton` 的引用。

### 189.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **153 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩（默认） | **33 / 0**（本次没动页面） |

出包 205（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 189.4 真机判据

- **没连上**：首页只有一条整宽的「开始连接」，下面不再有别的按钮，也不是空白。
- 连上后：两行四颗，**形状尺寸完全一致**，颜色从实心蓝 → 淡蓝 → 灰 → 淡红。
- 断开/退出之后回到「开始连接」状态，三颗按钮同时收起，主按钮重新占满整行。

---

## 第 190 章 按钮配色收一档；去掉输出方式的括号与弹框；地址写清「怎么连得上」；补 0.3.0 的 CHANGELOG

### 190.1 三个次要动作统一底色

上一版四个按钮虽然形状一样，但底色是「实心蓝 / 强调淡底 / 中性 / 错误淡底」四种 ——
一屏四个色块，反而看不出哪个是哪个。现在：

```
进入投屏   PRIMARY 底 / ON_PRIMARY 字        唯一的实心按钮
重连       CONTAINER_HIGHEST / TEXT          ┐
断开       CONTAINER_HIGHEST / TEXT          ├ 三颗同色，只靠文字区分
退出       CONTAINER_HIGHEST / ERROR 字      ┘
```

「退出」只把**字**染成错误色：它是唯一会结束会话的动作，靠颜色提醒就够了，
不用再换一整块底。

### 190.2 「输出方式」选项去掉括号

`投屏画面（本机显示）` / `浏览器（车机浏览器打开）` 两句话在下拉框里把宽度撑了一倍，
而正常使用时根本不需要解释。现在只留 `投屏画面` / `浏览器`。

### 190.3 浏览器模式的提示框全去掉

两处都删了：

- 选中「浏览器」时那个 `alert("浏览器模式已开启……在车机的浏览器里打开：<地址>")`；
- 再点一次「浏览器」（选的还是当前那个）时那个只报地址的 `alert`。

地址、证书怎么放行、本机不出画面这些，浏览器页上三张卡写得比弹窗清楚；
切换本身由那条短提示交代「已切到浏览器模式，正在用新的分辨率重新连接…」。
顺带删掉 `browserUrl()` —— 它只有那两处弹框在用。

### 190.4 地址后面写清「什么时候连得上」

光给一个 IP 没用：`192.168.43.1` 是「车机连本机热点」才能用，`10.8.x.x`（VPN）
是连不上，用户看不出来。现在每条地址下面跟一句话（wheelplay 也是这么提示的）：

| 网络类型 | 文案 |
|---|---|
| Wi-Fi | 同一 Wi-Fi 下通常可用 |
| 网线 | 同一网线下通常可用 |
| 热点 | 车机连本机热点时可用 |
| USB / P2P | USB 网络共享时可用（少见）/ Wi-Fi 直连时可用 |
| 其它 | 不一定能连上 |
| VPN / 移动网络 | 多半连不上（VPN 地址）/ 连不上（移动网络） |

显示成两行：

```
https://192.168.1.23:8099
  同一 Wi-Fi 下通常可用（wlan0）
```

证书那行也补了一句「地址打不开：先确认车机和这台手机在同一个 Wi-Fi，
或者车机连的是本机热点」—— 这是现场最常见的两类原因。

### 190.5 免证书入口与第一行地址同源

「免证书入口」原来写在下面的说明卡里，用的是构建那一刻的 `browserHost()` ——
而地址行每秒都在刷（热点随时开关）。于是热点刚开/关的那一秒，上面是
`192.168.1.23`、下面是 `192.168.43.1`，一个通一个不通。

现在两处由 `refreshBrowserAddresses()` 用**同一次**地址发现结果一起刷：

```kotlin
val all = browserEntriesNow()          // 只发现一次
browserUrlText  = browserUrls(all)
browserPlainText = "免证书入口 http://" + all.first().address + ":8088（和上面同一个地址…）"
```

顺手把它从说明卡搬到**地址卡里**（`cert` 下面、分隔线之后）：它和上面那条是同一个
IP，放一起才能一眼看出「原来还有一条不用点证书的」。点展开、进页面、每秒定时
三个刷新点全部改走这个入口。

### 190.6 CHANGELOG 补上 0.3.0

`CHANGELOG.md` 之前只到 0.2.0。这次补 `## [0.3.0] - 2026-11-17`，按
「新增 / 优化 / 修复」写 0.2.0 以来的**净变化**（浏览器模式、多浏览器、滚轮与双指、
两套分辨率、切输出方式重连、Android 12，以及花屏/刷新无画面/要点两次这类修复），
每条几个字，技术细节留在 DEVLOG。

### 190.7 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩（默认） | **33 / 0**（本次没动页面） |

出包 206（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 190.8 真机判据

- 首页连上后：四颗按钮**同形状**，其中后三颗**同一个底色**，「退出」只是红字。
- 点「输出方式」：下拉里只有 `投屏画面` / `浏览器`，切换后**不弹框**。
- 浏览器页地址下面多一行「同一 Wi-Fi 下通常可用（wlan0）」这类说明；
  换成热点时它变成「车机连本机热点时可用」。

---

## 第 191 章 改完分辨率立刻上屏：补发 0x18007，不等重连

### 191.1 以前为什么要等

`0x18007` 只在握手时发一次，代码里一直写着「已发出去的不补发」—— 理由是早期教训：
重发会让对端重建编码器（`VIDEO_ENCODER_INIT` 重建 GL / 渲染源），当年在 hypercar 上
表现为「帧刚来就断」。所以改尺寸档只能写成「下一次握手生效」，用户要么手动重连，
要么等自动重连那 5~10 秒（断开 → 等对端收尾 → 重新授权 → 等新 IDR）。

### 191.2 改成会话中途补发

用户的要求是「改完立刻上屏，不要等重连」。能做到这一点的机制其实一直都在：
**补发一次 `0x18007`，对端就会按新尺寸重建编码器**，随后发新 SPS + IDR，
本机 `onVideoSize` 跟着 `applyLayerSize / applyOrientation` —— 几秒内画面就是新的，
链路不断、不用重新授权。

```kotlin
// CarlifePlusLink
fun resendEncoderSize(): Boolean {
    if (sockets.isEmpty()) return false
    val size = encodeSize
    val fmt = Pb.videoEncoderInit(size[0], size[1], VIDEO_FPS, needAdapterScreen)
    reply(MSG_ENCRYPT_READY, fmt, "resend video format …")
    return true
}
```

四处入口全部改成 `applyNewEncodeSize(note)`：首页的缩放 / 屏幕 / 随车联三档，
以及浏览器页面的缩放 / 屏幕 / 随车联三档。它做的事固定：

```
syncEncodeSize() → updateHomeRes() → 目标尺寸 == 当前流尺寸？是就不发
                                    → 否则补发 0x18007 → 5 秒后看实际尺寸变没变
```

### 191.3 两个兜底

- **对端不理我们**（Car+ 手动档位下不采纳请求）：5 秒后 `actualStreamSize()`
  还是老值，就退回 `reconnect()` —— 那条路至少会把「需要确认修改分辨率」走完。
- **连续改档**：`sizeApplyGen` 每次 +1，旧的那次检查看到代号变了就直接退出，
  不会把刚发出去的新请求误判成「没生效」。

另外「目标尺寸 == 当前流尺寸」时**一次都不发**：切回「随车联设置」正是这种情况
（对端一直在按它编），没必要惊动它。

### 191.4 页面文案

`aspPick()` 从「已选择缩放分辨率，重连后生效」改成「正在切到缩放分辨率…」——
现在确实不用重连，那句旧文案会让人以为还得自己断一次。

### 191.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 默认 33 / SECURE 36 / RECONNECT 36 / BARE_IDR 36，全 0 失败 |

出包 208（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 191.6 真机判据

- 首页改分辨率：**不断流**，1~3 秒内画面变成新尺寸；日志出现
  `Size switch: asked for WxH (stream was …), no reconnect needed`，
  随后 `Encoder size switch took: WxH`。没有 `Reconnect` 那一串。
- 若对端不吃这一套：日志 `The peer ignored the new size …, falling back to a reconnect`，
  然后自动重连（和以前一样，只是多等了 5 秒）。
- 浏览器页面点缩放 / 屏幕分辨率：提示变成「正在切到…」，页面自己重建解码器并继续出画，
  不再需要手动断开。

### 191.7 首页那一行「改了立刻变」

用户真正指的是**首页「投屏画面 / 浏览器画面」那一行显示的数字**：改完分辨率，
选项变了、这一行还是上一轮的值（它先取实测 `videoW/H` 和协商值 `videoFormat()`），
要等重连/对端换完才更新 —— 看着像没生效。

现在 `applyNewEncodeSize()` 一进来就打一个 10 秒的标记 `sizePendingUntil`，
`castResText()` 看到它是未来时间就**先显示按新档位算出来的目标值**（带「约」）：

```
改档瞬间   1920×880      ← 新档位的目标值
对端换完   1920×880      ← 真实值（对端可能夹过尺寸，数字会再对一次）
```

**不加「约」**：这一行在全站只有一种形态 `1920×880`。数值是目标还是实测，
对用户没有意义 —— 他要知道的就是「多大」，多一个字只会多读一遍。

标记必须在 `updateHomeRes()` **之前**打上 —— 顺序反了第一次刷新还是旧数字，
又变成「改了没反应」。四处收尾会把它清掉：补发失败、同尺寸跳过、
5 秒后判据确认到位（那时改回显示真实值），**以及切换输出方式**
（`syncBrowserMode()` 开头）：换模式是「换一套设置重新谈」，不是「改了档等它生效」，
不清的话切过去那几秒这一行会显示旧模式的目标值，看着莫名其妙。

---

## 第 192 章 切回来就先显示对的数字；改名；帧率提示只认 20 秒；重连提速

这一章四件事，前两件是体验，后两件都有现场日志撑着。

### 192.1 从浏览器切回本地投屏：先显示，再修正

`syncBrowserMode()` 切回来时把新流的实测尺寸（`videoW/H`）留给了上一轮 —— 那一行要等
新会话出画才变，用户看到的是「切了但数字没动」。

现在切模式时**重开一个 15 秒的窗口**（`sizePendingUntil`），窗口里 `castResText()`
走 `plannedCastSize()`，而它按 `sizeModePref()` 取**当前模式**那一套 —— 所以切过去的
那一刻显示的就是新模式的数字。真值到了（`onVideoSize`）自动修正；不对也由它修正，
不需要谁去关窗口。

注意这里和 191.7 的做法相反：那一次是「切模式清窗口」，结果切过去反而显示上一个
模式留下的实测值。差别在于**清还是重开**：清掉就走实测（旧值），重开才走目标（新值）。

### 192.2 改名：本地投屏 / 投屏画面

按用户定的叫法，输出方式两个选项变成：

```
本地投屏   本机显示（原来的「投屏画面」）
投屏画面   在车机浏览器里看（原来的「浏览器」）
```

首页那一行的标题、`home.setOutput()`、下拉项三处一起改。浏览器页里的「浏览器模式」
是页面名，不动。

### 192.3 帧率提示：只认 20 秒 + 峰值

138 章加过「连续低 5 秒就快判」的捷径（约 7 秒出声）。现场反馈是误判太多 ——
换分辨率重连后等 IDR 那几拍、车联首页刚起来那几秒、用户正好停在静止画面上，
都能凑出 5 个「连续低」的样本。

现在运行时不再用快判，只走 `FpsHint.decision()`：**看满 20 秒 + 攒够 10 个「画面在动」
的采样 + 峰值始终 ≤ 30** 才提示。峰值一旦超过 30 立刻放弃，不再回头。

`fpsLowStreak / fpsLowActive` 仍然在算，只写进日志（`pathNote`），方便下次有人问
「为什么弹这一条」。`FpsHint.quickVerdict()` 保留（有自测），将来要恢复可以直接接回去。

### 192.4 重连提速：日志里的三段白等

现场日志（`session-02`）把「切分辨率到出画」拆得很清楚：

```
18:52:47.761  Size switch: asked for 2772x1272 (stream was 1920x880)   ← 补发 0x18007
18:52:52.761  The peer ignored the new size …, falling back to a reconnect   ← 白等 5s
18:52:53.068  Disconnect complete (peer EOF 0/7), took 301ms           ← 等 FIN 300ms
18:52:53.476  Car+ launched, connecting again in about 1.5s            ← 硬等 1.5s
18:52:55.001  ★ CarLink Monitor started                                ← 新会话
```

**对端根本不认补发**（补发之后流一直是 1920×880，只有重连才按新尺寸编）。于是三处
一起改：

| 原来 | 现在 | 省 |
|---|---|---|
| 补发后等 5 秒判「没生效」 | 2.5 秒 | 2.5s |
| 每次改档都先补发再等 | 记住 `peerIgnoresResend`，第二次起直接重连 | 2.5s |
| 断开时等对端 FIN 300ms | 200ms（这条链路从来是 `EOF 0/7`，纯等） | 0.1s |
| 拉起 Car+ 后硬等 1.5 秒 | 0.9 秒（实测 0.4~0.9 秒已 bind 好，失败还有轮次重试） | 0.6s |

另外 `onVideoSize` 里补了一条：改档后**新 SPS 一到就认定成功**（1 秒内），不必等满
判据，同时把 `peerIgnoresResend` 翻回来。

改完的预期：第一次改档约 4.5 秒，之后每次约 2 秒（原来固定 7.7 秒）。

### 192.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 33 / 0（本次没动页面） |

出包 212（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 192.6 真机判据

- 浏览器 → 本地投屏：切过去那一瞬间，那一行就是**本地投屏的**尺寸，不等出画。
- 输出方式下拉里是「本地投屏 / 投屏画面」。
- 帧率提示：连上后 20 秒内不弹；期间只要峰值超过 30 就再也不弹。
- 改分辨率：第一次约 4.5 秒出画，日志里第二行是
  `this peer ignored the resend before, reconnecting directly`；之后每次约 2 秒。

---

## 第 193 章 名字回归、地址卡改列表、开关持久化、重连排队

### 193.1 名字：输出方式两个，标题一个

192 章把两处都改了名，改错了。用户定的是：

```
输出方式   本地投屏 / 浏览器
投屏画面   首页那一行的标题，**两种输出方式都叫「投屏画面」**
```

道理也顺：那一行讲的是「投出去的画面多大」，跟走哪条路无关；随模式变名的只有
「输出方式」自己。所以 `pickOutputMode` 的 items 回到 `本地投屏 / 浏览器`，
`updateHomeRes()` 里的 `setResTitle` 传固定值 `投屏画面`。

### 193.2 地址卡：一个多行 TextView 拆成列表

原来几条地址挤在一段多行文本里：

```
https://192.168.1.23:8099
  同一 Wi-Fi 下通常可用（wlan0）     ← 前面两个空格当缩进
https://10.8.0.2:8099
  多半连不上（VPN 地址）（tun0）
查看全部 3 个地址
```

三个问题：分不清哪句说明属于哪个 IP；说明前面那两个空格看着像缩进错了；
「查看全部」和地址是同一串等宽字、同一个蓝色，像是地址的一部分。

现在地址区是一个竖排列表，**每个条目两个 TextView**（地址 + 说明），条目之间一条
灰线（`Ui.divider`）；说明**顶格**，不再有前导空格；「查看全部 N 个地址 / 收起」
单独一行、`ON_SURFACE_VARIANT` 弱一档的颜色、非等宽字体。

`browserUrls()` 那个拼字符串的函数整个删掉，改成 `addrUrlView()` / `addrHintView()`
两个建视图的函数 + `refreshBrowserAddresses()` 里按 key 增量重建。

顺带一处文案：移动网络的 `"连不上（移动网络）"` → `"通常连不上（移动网络）"`。

### 193.3 「自动全屏」存到浏览器本地

`autoFs` 以前只活在内存里：关掉之后刷新页面又变回「开」，用户看到的是
「这个开关不生效」。现在和比例提醒一样存 localStorage（键 `cmAutoFs`，值为 `0`/`1`），
初始化时读回来。三个开关现在都在本地：`cmAutoFs` / `cmNoAspectTip` / `cmAspTop`。

### 193.4 偶现「切回本地投屏没断开重连」

`reconnect()` 开头是 `if (reconnecting) return` —— 上一轮还没走完（切输出方式、
改分辨率、自动重连都可能挨着触发），这一次请求就被**丢掉**了，现场表现就是
「切了但画面还是浏览器的，得再点一次」。

现在排队：`reconnectQueued` + `reconnectQueuedRelearn` 记下来，
`restartSession()` 收尾（`reconnecting = false` 之后）调 `runQueuedReconnect()`
补一次，推迟 600ms —— 刚建链就断开容易被对端判成重复建链。

### 193.5 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 33 / 36 / 36，全 0 失败 |

出包 213（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变。

### 193.6 真机判据

- 输出方式下拉：`本地投屏 / 浏览器`；首页那一行标题**始终**是「投屏画面」。
- 地址卡：每条地址下面一行说明**顶格**，多条之间有灰线；「查看全部 / 收起」是灰字，
  点地址块或点它都能展开。
- 齿轮里关掉「自动全屏」→ 刷新页面仍是关。
- 浏览器 → 本地投屏：即使上一次重连还没收尾，也会补一次（日志
  `Reconnect is already running: queued another one after it` →
  `Running the queued reconnect`）。

---

## 第 194 章 删掉 WebRTC：7.16 MB → 1.38 MB

### 194.1 体积构成

`unzip -l` 一排序就很清楚：

| 内容 | 大小 | 说明 |
|---|---|---|
| `lib/arm64-v8a/libjingle_peerconnection_so.so` | 11.7 MB（压缩后 5.64） | **占 APK 79%** |
| `classes.dex` | 3.56 MB | 其中 media3 + guava 有 2740 个类，我们自己的代码 130 个 |
| 其余 | 几十 KB | 图标、证书、manifest |

实测只去掉 `.so`：**7.16 MB → 1.52 MB**。

### 194.2 为什么删它

它只服务 **http 8088 的 WebRTC** 那一条路。而现场日志里这条路从来没通过：

```
W/RTC: WebRTC video path skipped: no PeerConnectionFactory (init failed)
```

每轮会话都是这一行，然后 8088 退到 MediaSource 缓冲播放。也就是说 5.64 MB 换来的是
「一个从没跑起来的兜底」，而且它要的那套东西还很重：浏览器模式重新开本机解码 →
解到 OES 纹理 → 硬件 H.264 再编一次 → ICE/DTLS/SRTP 信令（140 章实测 13fps）。

删掉之后：8088 只剩缓冲播放（MSE），8099 的 WebCodecs 主路完全不受影响。
**media3 保留**（用户明确要求）—— 它是「media3 解码」这个可选模式用的。

### 194.3 删了什么

```
Rtc.kt / RtcVideo.kt                     两个文件整删（-1.3k 行）
DbgActivity    rtcVideo / rtcWanted / decodeOnRtc / rtcGaveUp / rtcFailCount
               startRtcForBrowser() / ensureRtcVideo()
               startDecoder 里的「解到 RTC 纹理」分支、surfaceDestroyed 里的豁免
               onRtcOffer / rtcReady / onRtcCandidate 的实现
WebBridge      Listener 里三个 RTC 方法、`RTC <offer>` → `ANS`，
               现在老页面发 RTC 一律回 GO（让它重载成新页面）
BrowserPage    整个 WebRTC 分块（var rtc / rtcStop / startRtcSink）、ANS/ERR 分支
build.sh       塞 .so 那一步（附了恢复方法）
fetch-deps.sh  不再拉 webrtc 的 aar
proguard       4 条 org.webrtc / org.jni_zero 的 keep（注释里留了恢复清单）
```

`stateJson()` 里的 `"rtc"` 字段保留、恒为 0：诊断脚本按它判断「有没有这条路」，
删字段会让老脚本报错。

### 194.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 54 kt → **148 classes**（原来 56 kt / 154） |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 33 / 36 / 36，全 0 失败 |
| **APK** | **1.38 MB**（原 7.16 MB，-81%） |

出包 215（`VCODE` / `VBASE` 同时 +1，`0.3.0` 不变），签名不变（`aec0b047…`），
APK 里已经没有 `lib/` 目录。

### 194.5 代价与真机判据

- http 8088 现在只有缓冲播放：`P dec=mse`。那条路的画质/延迟就是 MSE 的水平，
  想干净就走 https 8099（WebCodecs）。
- 如果车机浏览器上 8088 之前**真的**看到过流畅的 WebRTC 画面，说明这条路本身能通，
  那删掉是错的 —— 把 `.so` 与 jar 放回 `libs/`，按 `proguard-rules.pro` 末尾注释
  恢复 keep，再按 `build.sh` 里那段恢复打包即可。

## 第 195 章 去掉整条 http 链路、307 跳转与端口 5678

### 195.1 缓冲播放的下场只有一个字：花

V215 删掉 WebRTC 之后，http 8088 上只剩一条路：页面把压缩帧**自己封成 fMP4**，
交给 MediaSource 缓冲播放。它的设计意图是「没有 WebCodecs 的浏览器也得能看」，
现场的结论是**看不了**：

- 花屏。MSE 那条路的每一帧都要经过 `toAvcc` 重排 + `moof/mdat` 重新封装，
  一个 box 长度算错、或者一帧被 `appendBuffer` 之后没等到 `updateend` 就追加下一段，
  解码器不会报错 —— 它只是把这一串丢掉，画面上就是「花一下、跳一下」。
- 延迟。`updateLiveEdge` 把播放点钉在缓冲末尾前 0.35 秒，一次落后 1.5 秒以上就
  硬 seek —— 每次 seek 都是一次可见的跳跃。

这两条都不是「调参能好」的毛病：它是「把一条本来直传的流重新打包一遍」的固有代价。
于是这轮把它整条删掉，**连端口一起删**。

### 195.2 删了什么

```
WebBridge   plainServer / PLAIN_PORT(8088) / acceptOn(factory==null) 那条线程
            publish() / frame / frameSeq / lock（MJPEG 的「最新一帧」）
            streamLoop() / BOUNDARY（/stream，multipart JPEG）
            Listener.hasFrame() / Listener.onNeedMjpegFallback()（都已无人调用）
BrowserPage toAvcc 之外的所有容器代码：box/fullBox/uint/u8..u64/zero/ascii/concat
            initSegment / mediaSegment / frameDurationMs
            startMse / msePush / mseDuration / drainMse / onAppend / updateLiveEdge
            <video id="vv"> 元素、vv 变量、vvKeyOk
            tick() 里的 mse 分支、statLine() 里的 buf 字段
DbgActivity attachPump()（帧泵，从未被调用）/ pump 字段 / browserFallbackToMjpeg()
            「免证书入口 http://…」那一行
FramePump.kt   整个文件（PixelCopy → JPEG，只服务 MJPEG，-196 行）
Prefs          browserMaxWidth / browserFps / browserQuality（只喂帧泵）
```

`decodeSink` 现在只剩一条：**没有 `VideoDecoder` 就说明白**。

> 这里没有「尽力兼容」的余地。以前遇到没有 WebCodecs 的浏览器，代码会悄悄退到
> 缓冲播放 —— 用户看到的是花屏，而不是「这个浏览器不行」。黑屏说清楚原因，
> 比花屏好查得多。所以 `noCodec()` 会 `warn('no-webcodecs')` 回传到车机日志，
> 同时在画面上写「请用较新的 Chrome / Edge」。`sinkDead` 挡住 `onFrame` 每帧
> 重试一次 `new VideoDecoder`（那是把主线程拖死的写法）。

### 195.3 同一端口要接两种开头

用户接着提了两条：「http 访问 8099 也 307 到 https」「端口改 5678」。

只开一个端口，就不可能「http 和 https 各听一条」。所以改成**在 accept 之后看首字节**：

```
首字节 0x16（TLS handshake）→ 交给 TLS 层，照常握手
其余（'G' 'P' 'H' …）        → 明文 HTTP，读请求头，回 307 + Location
```

坑在「读了首字节怎么还回去」：`Socket.getInputStream()` 不支持 mark，直接读掉这
一个字节，TLS 层就从第二个字节开始算，握手必失败。

正确的 API 是 `SSLSocketFactory.createSocket(Socket, InputStream, boolean)`（Java 9
的重载）—— 它接受一个「已经读过几个字节的输入流」，正好是我们要的语义，把
`PushbackInputStream` 递进去就行。两个事实：

1. **kotlinc 解析不到这个方法**（android.jar 里它是 Java 9 API，而编译目标是
   Java 11 字节码）。所以走一次反射拿 `Method`，拿到就用。
2. **它要到 Android 13 / API 33 才存在**。API 32 上反射拿不到 → 返回 null →
   调用方退回「不看首字节、一律按 TLS」的老路径：`http://` 仍然握手失败，
   但和 V215 之前的表现一样，不算退步。这条退化会打一行日志，别让人以为 307 生效了。

307 的 `Location` 用请求里的 `Host` 头（只取主机部分，IPv6 走 `[...]` 分支），
缺了才退回对端地址。**不用 301/302**：301 会被浏览器永久缓存，换端口、换证书之后
用户再打开那个旧地址就再也回不到正确的地方了。

### 195.4 顺手补上的两个线程问题

- **嗅探放在连接线程里**，不在 accept 线程。在 accept 线程读首字节，一个连上不发数据的
  客户端就把后面所有浏览器挡在门外。
- **`clients` 里存的是 accept 那个原始 socket，而 `serve()` 拿到的是 TLS 包装对象** ——
  以前 `serve` 的 `finally` 里 `clients.remove(sock)` 对 TLS 连接**永远摘不掉**，
  列表只增不减（`clientCount()` 会虚高，UI 上就是「浏览器连接 3 个」但其实一个都没在）。
  现在摘除统一由 `openConnection` 的 `finally` 对 `raw` 做。
- 握手与嗅探都带超时（嗅探 3 秒、握手 5 秒），握完立刻把 `soTimeout` 清回 0 ——
  WebSocket 是长连接，空闲时不该被判超时。

### 195.5 端口 5678

`DEFAULT_PORT = 8099 → 5678`。仍然避开 CarLife 自己那七个口
（7240/8240/9240/9241/9242/9340/9440）。端口只影响浏览器地址栏里那一串：
页面、WSS、握手协议都不认端口号。

### 195.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 53 kt → **146 classes**（删 FramePump 后 -1 个文件） |
| `build-test.sh` | **505 / 0** |
| 页面桩（九种场景） | 36 / 36 / 39 / 38 / 36 / 36 / 15 / 15 / 36，全 0 失败 |
| `.tmp/avcc_test.js` | **12 / 0**（原 `mse_test.js` 26 项：fMP4 那 14 项随代码一起删） |
| APK | 1.44 MB（V216） |

页面桩新增的两条反向断言（就是「证明删干净了」）：

- `不再有 MSE 退路（一次 append 都不该发生）` —— 桩里保留了 `MediaSource` 全局，
  页面如果还在偷偷建它，`mseAppends` 会涨，测试立刻失败。
- 没有 `VideoDecoder` 时 `/dec=none/` + 画面提示含 `WebCodecs`，
  而不是像以前那样 `/dec=mse/` 装出画面。

### 195.7 真机要看的三件事

1. `https://<ip>:5678` 正常出画（`P dec=wc`）。
2. `http://<ip>:5678` 跳到 https；日志里出现 `Plain HTTP on 5678 redirected to …`。
   没有这行、而是出现 `This Android has no TLS-over-consumed-socket API` —— 那台设备
   是 Android 12，307 这条能力不存在（https 本身不受影响）。
3. 拔掉浏览器标签页之后，首页「浏览器连接」那个数要回到实际值（195.4 那条泄漏）。

### 195.8 第一版两个错误都出现，是因为监听器建错了

现场第一版：`https` → `ERR_TOO_MANY_REDIRECTS`，`http` → `ERR_EMPTY_RESPONSE`。
两个错误看着像两件事，其实是**同一个错**：`ss = ctx.serverSocketFactory.createServerSocket()`
拿到的是 **SSLServerSocket**。

它 accept() 回来的 socket 已经是 TLS 了，`getInputStream()` 读出来的是**解密后的明文**。
于是：

- 浏览器用 https 打开 → 我们读到 `GET / HTTP/1.1` 的首字节 `'G'`（0x47），
  判定「这是明文」→ 回 307 → 浏览器再走 https → 又是 `'G'` → 又是 307 …
  **ERR_TOO_MANY_REDIRECTS**（Location 指向自己）。
- 浏览器用 http 打开 → 这条连接落到 SSLServerSocket 上，握手必然失败 →
  连接被关掉，一个字节都没发出去 → **ERR_EMPTY_RESPONSE**。

修法两处：

```kotlin
ss = ServerSocket()              // 普通监听，accept 出来的是裸 socket
ss.bind(InetSocketAddress("0.0.0.0", port))
...
tls.useClientMode = false        // createSocket(Socket,…) 包出来的默认是 client mode
tls.startHandshake()
```

第二条同样要命：`createSocket(Socket, InputStream, boolean)` / `createSocket(Socket, String, int, boolean)`
包出来的 socket **默认是 client mode**，不显式设成服务端，我们会先朝浏览器发一个
ClientHello，握手同样失败。以前用 SSLServerSocket 时这一点被它内部处理掉了，
所以换成手工包装之后必须自己写。

> **怎么快速认出这一类错**：`ERR_TOO_MANY_REDIRECTS` 说明「跳转目标又给了同样的跳转」，
> 先怀疑**判断条件恒为真**（这里：读到的永远不是 0x16）；`ERR_EMPTY_RESPONSE`
> 说明「连接被接受但什么都没回」，先怀疑**在错误的协议层上等数据**（这里：在 TLS socket 上等明文）。

验证手段：`createSocket(Socket, InputStream, boolean)` 的语义（读过 1 字节再 unread 后传进去，
握手能不能成、那 1 字节会不会丢）用一个 30 行的 JDK 单文件测试确认过 ——
`consumed-stream WORKS`，握手成功且首字节没丢。所以 `PushbackInputStream` 这条写法本身是对的。

### 195.9 最后一步：TLS 用 SSLEngine 自己包

V218 的两处修正（普通 ServerSocket + 只在 client mode 时才设服务端模式）让 307 生效了
（现场日志：`Plain HTTP on 5678 redirected to https://192.168.5.206:5678/`），但 https
仍然 `ERR_CONNECTION_RESET` —— 而且我们什么都没记下来，因为异常在
`catch (t: Throwable) { val ignored = t }` 里被吞了。**这条日志缺失本身就是 bug。**

真正的原因在 `SSLSocketFactory.createSocket(Socket, InputStream, boolean)`：

| 环境 | 行为 |
|---|---|
| JDK 22 / SunJSSE | 从 consumed 流继续读，读掉的首字节不丢（30 行单文件测试验证：`consumed-stream WORKS`） |
| OnePlus / Android 17 / Conscrypt | 同样调用，握手直接失败 → 我们关连接 → 浏览器 `ERR_CONNECTION_RESET` |

与其赌「Conscrypt 到底怎么理解 consumed」，不如**不依赖它**：用 `SSLEngine` 手工包装，
输入缓冲完全在自己手里。顺带两个好处：

1. 不再需要 API 33 —— Android 12 也能收到 307（原来那条「老系统只能只认 TLS」的退化没了）。
2. 首字节想怎么回灌就怎么回灌，不再有「读了就还不回去」的约束。

新增 [TlsPipe]（约 260 行），要点三条，都是踩过才知道的：

- **`wrap()` 之后必须 `flip()` 再写**。第一版 `writeRaw(netOut)` 直接写在写模式上，
  `remaining()` 是「缓冲区剩余空间」而不是数据长度，结果一个字节都没发出去，
  客户端等到超时后 reset —— 和现场症状一模一样。
- **握手要一直 `wrap` 到状态不再是 `NEED_WRAP`**。一次握手会产出好几条记录
  （ServerHello / EncryptedExtensions / Certificate / CertificateVerify / Finished），
  一次 `wrap` 只写一条。日志里连着三次 `NEED_WRAP` 就是这个原因。
- **`BUFFER_OVERFLOW` 不是错误**。视频的一帧能有几十 KB，而 `netOut` 只有
  `packetBufferSize`（约 16KB）：溢出就扩容继续，**绝不能当成失败**。
- 并发：`engine` 不是线程安全的，而 WebSocket 一读一写两条线程同时用它。
  所有 engine 操作 + 净缓冲读写都在一把锁里，**但从 socket 读密文在锁外** ——
  否则读线程阻塞在网络上时会把写线程（推视频帧）一起卡死。

验证方式：把同一套逻辑先用 Java 写一遍（`.tmp/tlstest/SslEngineBridge.java`），
用 curl 打：`http → 307`、`https → 200`，再推 300KB（分 15 块、跨 packetBuffer 边界、
同时另起一个读线程）→ 客户端收到 300000 字节且内容完好。

顺便把 `catch` 里的静默改成 `AppLog.w`，并给握手成功加一行
`TLS handshake done with <ip>` —— 以后这条链路上任何一步断了，日志里都看得见。

### 195.9 最后一步：TLS 用 SSLEngine 自己包

V218 的两处修正（普通 ServerSocket + 只在 client mode 时才设服务端模式）让 307 生效了
（现场日志：`Plain HTTP on 5678 redirected to https://192.168.5.206:5678/`），但 https
仍然 `ERR_CONNECTION_RESET` —— 而且我们什么都没记下来，因为异常在
`catch (t: Throwable) { val ignored = t }` 里被吞了。**这条日志缺失本身就是 bug。**

真正的原因在 `SSLSocketFactory.createSocket(Socket, InputStream, boolean)`：

| 环境 | 行为 |
|---|---|
| JDK 22 / SunJSSE | 从 consumed 流继续读，读掉的首字节不丢（30 行单文件测试验证：`consumed-stream WORKS`） |
| OnePlus / Android 17 / Conscrypt | 同样调用，握手直接失败 → 我们关连接 → 浏览器 `ERR_CONNECTION_RESET` |

与其赌「Conscrypt 到底怎么理解 consumed」，不如**不依赖它**：用 `SSLEngine` 手工包装，
输入缓冲完全在自己手里。顺带两个好处：

1. 不再需要 API 33 —— Android 12 也能收到 307（原来那条「老系统只能只认 TLS」的退化没了）。
2. 首字节想怎么回灌就怎么回灌，不再有「读了就还不回去」的约束。

新增 [TlsPipe]（约 260 行），要点三条，都是踩过才知道的：

- **`wrap()` 之后必须 `flip()` 再写**。第一版 `writeRaw(netOut)` 直接写在写模式上，
  `remaining()` 是「缓冲区剩余空间」而不是数据长度，结果一个字节都没发出去，
  客户端等到超时后 reset —— 和现场症状一模一样。
- **握手要一直 `wrap` 到状态不再是 `NEED_WRAP`**。一次握手会产出好几条记录
  （ServerHello / EncryptedExtensions / Certificate / CertificateVerify / Finished），
  一次 `wrap` 只写一条。日志里连着三次 `NEED_WRAP` 就是这个原因。
- **`BUFFER_OVERFLOW` 不是错误**。视频的一帧能有几十 KB，而 `netOut` 只有
  `packetBufferSize`（约 16KB）：溢出就扩容继续，**绝不能当成失败**。
- 并发：`engine` 不是线程安全的，而 WebSocket 一读一写两条线程同时用它。
  所有 engine 操作 + 净缓冲读写都在一把锁里，**但从 socket 读密文在锁外** ——
  否则读线程阻塞在网络上时会把写线程（推视频帧）一起卡死。

验证方式：把同一套逻辑先用 Java 写一遍（`.tmp/tlstest/SslEngineBridge.java`），
用 curl 打：`http → 307`、`https → 200`，再推 300KB（分 15 块、跨 packetBuffer 边界、
同时另起一个读线程）→ 客户端收到 300000 字节且内容完好。

顺便把 `catch` 里的静默改成 `AppLog.w`，并给握手成功加一行
`TLS handshake done with <ip>` —— 以后这条链路上任何一步断了，日志里都看得见。

### 195.10 定稿：TLS 交回平台，外面只加一层字节分流

195.9 的 SSLEngine 在真机上握不了手 —— 一批连接成功、另一批报
`SSLHandshakeException: protocol error`，页面始终连不上。**手写 TLS 这条路到此为止。**

三种尝试的对比：

| 做法 | https | http→307 |
|---|---|---|
| SSLServerSocket 直接监听 | ✅ V215 一直正常 | ❌ 握手失败，拿不到明文 |
| 普通 ServerSocket + `createSocket(consumed)` | ❌ Conscrypt 握手失败 | ✅ |
| 普通 ServerSocket + 自己驱动 SSLEngine | ❌ 一半 `protocol error` | ✅ |
| **普通 ServerSocket + 回环转发**（现在） | ✅ 平台实现 | ✅ |

结构：

```
0.0.0.0:5678   普通 ServerSocket   — 只读一个字节做判断，不碰 TLS
   ├─ 0x16 → 把这个字节写给 127.0.0.1:<随机端口>，然后两个方向纯搬字节
   └─ 其它 → 回 307 跳到 https://<同地址>:5678
127.0.0.1:<随机端口>   SSLServerSocket（平台实现，就是 V215 那条路）
```

代价是每条浏览器连接多两个转发线程和一跳回环（同一对 socket 之间的 `read`/`write`，
微秒级）。换来的是 https 回到久经验证的路径上 —— **TLS 不该自己写**。

实现细节：

- 内部 TLS 监听 `createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))` ——
  **只绑回环**，端口每次启动随机，外面连不到它。
- 转发时先把嗅探读掉的那一字节写给内部连接，之后每帧就是 `read` → `write`。
- 任一方向 EOF / 抛异常就把**两个 socket 一起关**，另一个方向的 `read` 立刻退出 ——
  否则会留下一条永远阻塞的线程。
- `clients` 列表只记外部连接（`openConnection` 增删），内部 socket 归 `serve` 管。

验证（`.tmp/tlstest/RelayBridge.java`，同一套逻辑的 JDK 版）：`http → 307`、
`https → 200` 且 300000 字节内容完好，连打两次都正常。

### 195.10 定稿：TLS 交回平台，外面只加一层字节分流

195.9 的 SSLEngine 在真机上握不了手 —— 一批连接成功、另一批报
`SSLHandshakeException: protocol error`，页面始终连不上。**手写 TLS 这条路到此为止。**

三种尝试的对比：

| 做法 | https | http→307 |
|---|---|---|
| SSLServerSocket 直接监听 | ✅ V215 一直正常 | ❌ 握手失败，拿不到明文 |
| 普通 ServerSocket + `createSocket(consumed)` | ❌ Conscrypt 握手失败 | ✅ |
| 普通 ServerSocket + 自己驱动 SSLEngine | ❌ 一半 `protocol error` | ✅ |
| **普通 ServerSocket + 回环转发**（现在） | ✅ 平台实现 | ✅ |

结构：

```
0.0.0.0:5678   普通 ServerSocket   — 只读一个字节做判断，不碰 TLS
   ├─ 0x16 → 把这个字节写给 127.0.0.1:<随机端口>，然后两个方向纯搬字节
   └─ 其它 → 回 307 跳到 https://<同地址>:5678
127.0.0.1:<随机端口>   SSLServerSocket（平台实现，就是 V215 那条路）
```

代价是每条浏览器连接多两个转发线程和一跳回环（同一对 socket 之间的 `read`/`write`，
微秒级）。换来的是 https 回到久经验证的路径上 —— **TLS 不该自己写**。

实现细节：

- 内部 TLS 监听 `createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))` ——
  **只绑回环**，端口每次启动随机，外面连不到它。
- 转发时先把嗅探读掉的那一字节写给内部连接，之后每帧就是 `read` → `write`。
- 任一方向 EOF / 抛异常就把**两个 socket 一起关**，另一个方向的 `read` 立刻退出 ——
  否则会留下一条永远阻塞的线程。
- `clients` 列表只记外部连接（`openConnection` 增删），内部 socket 归 `serve` 管。

验证（`.tmp/tlstest/RelayBridge.java`，同一套逻辑的 JDK 版）：`http → 307`、
`https → 200` 且 300000 字节内容完好，连打两次都正常。

## 第 196 章 Tesla 兼容（免 Root）：让 6.6.6.6 变成「本机地址」

### 196.1 要解决的是什么

有的车机浏览器被限制成只能访问一个固定地址（Tesla 上是 `6.6.6.6`）。手机在热点
网段里是 `192.168.5.x`，车机照着 `6.6.6.6` 打过来，包的目地址在手机网卡上根本不存在，
内核直接丢掉 —— 页面上就是「打不开」。

wheelplay（`docs/TESLA_HTTP.md`）的解法很巧：**不转发，只让内核认为这个地址归我们**。

### 196.2 机制：VpnService 加地址，但不读包

```kotlin
Builder()
    .allowFamily(AF_INET).allowFamily(AF_INET6)
    .allowBypass()
    .addAddress("6.6.6.6", 32)
    .addRoute("6.6.6.6", 32)
    .establish()
```

- tun 上**不挂任何读线程**、不给默认路由 —— 没有任何流量真的被 VPN 转出去；
- 但 `6.6.6.6` 成了本机地址，发往它的连接会走**本地投递**，落到监听 `0.0.0.0:5678`
  的 socket 上。所以业务代码一行都不用改。
- 再建第二个 tun（`192.168.229.229/32`）是跟 wheelplay 学的：Android 一个用户只允许
  一个「活动 VPN」，后建的会把前一个挤下去，但**地址仍留在接口上**。放一个占位接口，
  我们那个 anchor 就不会被别的 VPN 抢走语义。
- 两个 FD 都保留（`anchor` + `anchor.dup()`）：系统在切 VPN 时可能关掉其中一个，
  留两份才稳。地址是否真的生效靠 `NetworkInterface` 实测（**故意不判 `isUp`**，
  anchor 接口本来就是 DOWN 的）。

全部走公开 API，不需要 root、不需要 `su`/`ip`。

### 196.3 顺带必须解决的一件事：JavaScript 拿不到 WebCodecs

`6.6.6.6` 是 http 源，Chromium 在**非安全上下文**里不提供 `VideoDecoder`。也就是说
地址通了、页面开了，画面还是黑的 —— 这不是可选项，是和地址同一等的事。

所以这条链路补了一条 **JPEG 通道**：

```
手机本机解码到 SurfaceView → FramePump(PixelCopy) → JPEG
   → WebSocket 二进制 [3][jpeg] → 页面 createImageBitmap → 画到 canvas
```

- **只有 Tesla 兼容打开时才本机解码**（`startDecoder` 里 `teslaActive()` 判定）：
  那条链路必须有画面才能抓帧，代价是 CPU。关掉就回到「只转发、零解码」。
- 页面在 `startSink()` 里发现没有 `VideoDecoder` 就 `send('JPG')`，服务端把这个
  客户端标记成 `wantJpeg`：**H.264 不再发给它**（`pushVideo` 里跳过），只推 JPEG。
- 每个页面只留**最新一帧**（`jpegLatest`），车机网速跟不上时宁可跳帧，不能让队列涨。
- 帧率/质量沿用 `Prefs.browserFps/browserMaxWidth/browserQuality`（15fps / 1920 / 70），
  这三个键在 V216 删掉 MJPEG 时一起删了，这一版恢复。

### 196.4 明文直服：同一个端口上的第二种服务

Tesla 不认自签证书，只能走 http。所以 5678 上多了一条分支：

```
首字节 0x16  → 转发给内部 SSLServerSocket（https，WebCodecs）
其余（GET …）→ plainServing ? 直接以明文服务 : 307 到 https
```

`plainServing` 只在 Tesla 兼容真的生效时（开关 + 地址实测在）才为 true，其余时候
普通浏览器打 http 仍然是 307 跳转。

### 196.5 已知边界（都写进了界面说明和日志）

- 占用本用户的 VPN 槽位，不能和真正的 VPN 同时用（系统限制）。
- `6.6.6.6` 是公网地址形式：地址/路由一旦被系统回收，客户端的包可能发往上游。
  所以界面状态看的是「地址实测在不在」，不是「开关是不是开的」。
- 部分 ROM 会在热点侧丢弃发往非本网段地址的包 —— 那种机器上本模式无效。
- JPEG 那条链路帧率就是 10~15fps，看导航、点按钮够用，看视频不如 https 那条。

### 196.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **150 classes**（+TeslaVpnService，+恢复的 FramePump） |
| `build-test.sh` | **505 / 0** |
| 页面桩（九种场景） | 36 / 36 / 39 / 38 / 36 / 36 / 36 / 36 / 14，全 0 失败 |
| APK | 1.451 MB（V221，+4KB） |

页面桩里改了两条断言：没有 WebCodecs 时不再是「什么都不建」，而是 `/dec=jpg/`
且必须发出 `JPG`；MSE 那条「一次 append 都不该发生」的原样留着。

真机待验：授权 → 6.6.6.6 出现在接口上 → 车机打开 `http://6.6.6.6:5678` 能出画、
能触摸、有声音；关闭后 https 那条不受影响。

### 196.7 实测推翻了「必须走 JPEG」这条假设

196.3 写了「`6.6.6.6` 是 http 源，Chromium 不给 WebCodecs，所以必须上 JPEG」。
**实测是错的**：Tesla 车机浏览器接受那张自签证书（点一次「高级 → 继续前往」），
于是 `https://6.6.6.6:5678` 就是一条安全上下文 —— `VideoDecoder` 照常可用。

所以 V222 把为它铺的两条路整条删掉了：

```
明文直服（plainServing）       删
FramePump + WS [3][jpeg]       删（FramePump.kt 再次删除，Prefs 三项一并删）
页面 startJpeg/onJpegFrame     删（回到「没有 WebCodecs 就明说」）
```

现在 Tesla 兼容**只做一件事**：把 `6.6.6.6` 变成手机的本机地址。页面、协议、
解码、触摸全和普通 https 入口一模一样 —— 这也是为什么它值得做：
花在「兼容」上的代码只有 [TeslaVpnService] 一个文件。

界面按 wheelplay 的说明改成三步：打开手机热点（可点，跳系统热点设置）→
车机连这个热点 → 车机浏览器打开 `https://6.6.6.6:5678`（首次点「继续前往」）。
地址卡里**热点那一条的 IP 直接换成 `6.6.6.6`**（没有热点条目就补在最前面），
因为对车机来说那就是它唯一能用的地址。

### 196.8 地址、端口都可改；Tesla 模式下地址只给一条

三件小事，都是「用起来才发现」的：

1. **6.6.6.6 不能写死**。有的车机认别的固定地址，有的家庭网络里 6.6.6.6 已经被
   路由/运营商占了（那是公网地址段）。改成可填：`Prefs.teslaAddress()`，默认
   还是 6.6.6.6。校验只收 IPv4 单播，并且**必须排除 `192.168.229.229`** ——
   那是我们自己占位 tun 用的地址，撞上等于把占位接口变成业务入口。
   改完要**先 stop 再 start**：tun 上的地址是一次性建立的，不能就地改。

2. **端口不能写死**。5678 只是「避开 CarLife 那七个口」的默认值，用户机器上可能
   已经被别的服务占了。地址卡末尾加一行「端口」，校验 1024~65535 且不许占用
   7240/8240/9240/9241/9242/9340/9440。改完 `restartBrowserServer()`：
   `WebBridge` 的端口是构造参数，只能重建监听（旧端口上的页面会断开，提示里写明）。

3. **Tesla 模式下地址只显示一条**。车机只认那一个地址，多列几条只会让人犹豫。
   现在默认就是 `https://<地址>:<端口>` 这一条，点「查看全部」才把局域网地址铺开。

顺手把「（免 Root）」从界面上拿掉了 —— 只有一个模式，说「免 Root」反而像还有
另一个要 Root 的。代码注释里那句「不需要 root」留着，因为它是解释而不是名字。

出包 223。

### 196.9 三个「改了不生效」的现场问题

**① 改端口之后那一行不动，要退出再进来才变。**

根因不在刷新逻辑，在 **tick 没了**：

```
stopBrowser()  →  ui.removeCallbacks(browserTick)
startBrowser() →  （之前什么都不做）
```

换端口走的是「stopBrowser + startBrowser」重建监听，于是每秒 tick 就此停摆 ——
端口值、Tesla 状态、地址列表**全都不再刷新**。`startBrowser()` 末尾补上
`removeCallbacks + post`，tick 跟着服务一起回来。

**② 改 Tesla 访问地址，VPN 没重启，一直显示「正在配置」。**

原来是 `TeslaVpnService.stop(this)` 紧跟 `start(this, ip)`：两条 `startService` 会被
系统合并，`stopSelf()` 还没落地新 intent 就到了，`apply()` 里看到 `anchor != null`
就直接跳过建立 —— 新地址自然不生效，`hasAddress()` 一直 false。

现在**只发一次 start**，由 `apply(addr)` 自己判断「地址变了就拆了重建」：

```kotlin
if (anchor == null || address != addr) closeAll()
```

tun 上的地址是一次性建立的，就地改只会保留旧值。

**③ 输入框是系统样式，和这个应用里所有 28dp 圆角卡片不搭。**

`AlertDialog` 换成自己画的弹层：遮罩 + `Ui.card()`（同款圆角/底色）+ 标题 + 透明
背景的 `EditText` + 分割线 + `Ui.textButton` 的「取消/确定」。键盘在视图挂上之后
再弹，点空白关闭。只有这一处输入，值得多这 40 行。

## 第 197 章 0.3.1：把 WebRTC 恢复回来（Tesla 只能走明文）

### 197.1 为什么又把它请回来

0.3.0 里 Tesla 兼容是「https + WebCodecs」，前提是车机浏览器能点「高级 → 继续前往」
接受自签证书。**实车那条路不存在**：Tesla 的证书错误页没有「继续」，所以它只能走
明文 http；而明文是非安全上下文，`VideoDecoder` 拿不到 —— 页面必然黑屏。

非安全上下文里能出画面的只剩三条：MSE（V216 删）、JPEG（V222 删）、WebRTC。
前两条要么花屏要么 10~15fps，所以把 WebRTC 请回来。

> 代价说清楚：`libjingle_peerconnection_so.so` 12.2MB（压缩后约 6MB），
> APK 1.45MB → 7.5MB。换来的是明文链路能到 30fps，且不需要域名和证书。

### 197.2 恢复清单

```
fetch-deps.sh     重新拉 io.github.webrtc-sdk:android:150.7871.04 的 aar
build.sh          jar uf unsigned.apk -C libs/jni lib（aapt2 不处理 lib/）
proguard-rules    4 条 keep：org.webrtc.** / org.jni_zero.** / org.webrtc.audio.** + dontwarn
Rtc.kt            进程级 PeerConnectionFactory 单例（136 行，原样取回）
RtcVideo.kt       解码器输出 → SurfaceTexture → 硬件编码 → SRTP（620 行，原样取回）
WebBridge         Listener.onRtcOffer + `RTC <offer>` → `ANS <answer>` / `ERR`
DbgActivity       rtcVideo/rtcWanted/decodeOnRtc/rtcGaveUp、startRtcForBrowser、
                  startDecoder 的「解到 OES 纹理」分支、surfaceDestroyed 豁免
BrowserPage       <video> 元素 + startRtcSink + ANS/ERR 分支 + `ws://` 协议跟随
```

新增的一处（0.3.0 没有的）：**明文直服** `plainServing` —— Tesla 兼容打开时，
5678 上的明文请求直接以明文服务，不再 307 到 https。

### 197.3 两个必须记住的坑

**① 幂等判断被注释骗过一次。**

恢复 build.sh 的 `.so` 段和 proguard 的 keep 时，脚本用的是
`if 'libs/jni/lib' not in s` / `if '-keep class org.webrtc.**' not in s` ——
而这两串**本来就写在注释里**（「哪天要恢复就加这几条」），于是判断永远为真、
补丁直接跳过。结果是：包能出、dex 里 `org.webrtc` 也在（Rtc.kt 直接引用了工厂类），
但 `.so` 没进 APK、`org.jni_zero` 被 R8 删掉 —— 一跑就是 `initialize` 失败。

现在改成**匹配带前缀的整段**（`#   -keep class ...` 带注释号那一版），
并且出包后必须验：`unzip -l` 里有 `lib/arm64-v8a/libjingle_peerconnection_so.so`，
`strings classes.dex | grep org/jni_zero` 有命中。

**② R8 会删掉「可证明失败」的整条路径（179 章的老账）。**

`Rtc.ensure()` 只在 `startRtcForBrowser()` 里被调用，而后者只从 `onRtcOffer()`
（页面的活路径）进来。如果只把它挂在 `startDecoder()` 的 else 分支上，R8 会推成
「永远不可达」，连日志字符串一起删 —— 现场表现是「日志里一行 RTC 都没有」。

### 197.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 10 种场景全 0 失败；**新增 `PLAIN=1`**：http 页面 → `/dec=rtc/` 且必须发出 `RTC <sdp>` |
| APK | **7.51MB**（0.3.1 / V230），`lib/arm64-v8a/libjingle_peerconnection_so.so` 12.2MB |

真机待验（Tesla 或任意车机浏览器，明文）：授权 → 打开 `http://6.6.6.6:5678` →
页面进入 WebRTC，日志出现 `RTC offer from the page` 与 `Answer ready (…candidate…)`；
`P dec=rtc`。若 answer 里候选为 0，日志会写 `no ICE candidate`，那是热点隔离/防火墙，
不是我们的 bug。

## 第 198 章 「画面一直在闪」= 页面在无限重载

### 198.1 日志里那一行就是答案

现场的日志每隔 350ms 一行，整页都是它：

```
00:05:52.087 W/WEB: A page is still asking for WebRTC; asking it to reload
00:05:52.416 W/WEB: A page is still asking for WebRTC; asking it to reload
...（一直持续）
```

**「页面在问 WebRTC」被当成「老页面在问已经删掉的功能」回了一句 `GO`。**

0.3.1 把 WebRTC 请回来时，恢复的是新写的那个分支：

```kotlin
s.startsWith("RTC ") -> {          // ← 真正干活的那份
    sendText("ANS " + ans)
}
```

但 V216 删 WebRTC 时留下的那一份**还在它前面**：

```kotlin
s.startsWith("RTC ") -> {          // ← 先命中的是它
    AppLog.w("WEB", "A page is still asking for WebRTC; asking it to reload")
    sendText("GO")
}
```

`when` 只取**第一个**命中的分支，于是每个 `RTC <offer>` 都得到 `GO` —— 页面
`location.reload()` → 重连 → 又发 offer → 又收 `GO`……一直循环。表现就是画面
不停重建、闪。

修法就是把前面那份删掉，并在 `check.sh` 里加一道闸门：这条链路**必须恰好一处**
`s.startsWith("RTC ")`，多一处就拒绝编译。

> 为什么编译期没拦住：`check.sh` 用 `-nowarn`。就算 Kotlin 对重复条件有提醒，
> 也被吞掉了 —— 而「同一条件写两遍」在 `when` 里是**静默走第一个**，不是错误。
> 所以这类问题只能靠别的手段守：要么不看 `-nowarn`，要么显式检查。

### 198.2 新选项：HTTP 自动跳转 HTTPS

地址卡里新增一行（端口下面）：

| 状态 | 行为 |
|---|---|
| 开（默认） | 同端口收到明文 `GET` → 回 307 跳到 `https://` |
| 关 | 明文请求直接以明文服务；非安全上下文没有 WebCodecs，页面自己改走 WebRTC |

**Tesla 兼容打开时这一项被强制关掉且点不动**（行透明度 0.45，副标题写「Tesla 兼容
只跑明文，此项已自动关闭」）：Tesla 那条链路只跑明文，一跳转车机就一个页面都开不了。
存的仍然是用户自己的选择，关掉 Tesla 之后自动恢复。

实现上只改一个判据：

```kotlin
private fun plainWanted(): Boolean = teslaActive() || prefs?.httpRedirect() == false
```

`WebBridge.plainServing` 是每条连接进来时读的开关，所以**不用重建监听** ——
改完下一跳就生效（重建会让车机上开着的页面全断）。日志会写一行
`Plain HTTP is now served as-is / redirected to https`。

### 198.3 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes**，新增「重复条件」闸门（反向验证过：注入第二条 `RTC ` 分支 → 拒绝编译） |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 10 种场景全 0 失败（含 `PLAIN=1`） |
| `.tmp/avcc_test.js` | 12 / 0 |
| dex | `A page is still asking for WebRTC` 已为 0；`RTC offer from the page`、`HTTP 自动跳转 HTTPS` 都在；`.so` 在包内 |
| APK | 7.51 MB（0.3.1 / V231） |

## 第 199 章 「有声音没图像」：解码器一份字节都没收到

### 199.1 日志里三行就能定位

```
00:44:53.295 I/DEC: No replayable key frame at hand - waiting for the next IDR (all P-frames dropped)
00:44:58.353 I/RTC: outbound-rtp fps=null target=0kbps limit=none sent=0KB
00:45:02.441 I/WEB: Page video: dec=rtc fr=0 fed=0 err=0 ...
```

- `sent=0KB`：**编码器一帧都没发出去**。
- `dec=rtc` 但 `fr=0`：页面那条轨是通的（`ontrack` 也触发了），只是没东西可解。
- 解码器停在「等第一个 IDR」，而日志里 00:45:00.285 明明有 `IDR #33`。

三者一对照，唯一可能的解释是：**那帧 IDR 根本没进解码器**。

### 199.2 根因：转发路径 `return` 得太早

`onAccessUnit()` 在浏览器模式下是这样的：

```kotlin
if (browserPass()) {
    ...
    web?.pushVideo(au, key)
    return          // ← 到这儿就结束了
}
decoder?.feed(au)
```

0.3.1 恢复 WebRTC 时，只在 `startDecoder()` 里接上了「解到 OES 纹理」那一半，
**喂帧这一半漏了**。于是解码器被建起来、挂在纹理上、然后一帧都收不到 ——
编码器自然什么也编不出来。声音走的是另一条路（WS 音频），所以「有声音没图像」。

修法就是在那个 `return` 之前补一段：

```kotlin
if (decodeOnRtc && rtcVideo?.isRunning() == true) {
    decoder?.setCodecConfig(sps, pps)
    decoder?.feed(au)
}
```

转发那一份照发 —— https 页面（WebCodecs）和 WebRTC 可以同时在看。

### 199.3 ICE `disconnected` 不该立刻拆会话

现场还有一处：`ICE CONNECTED` 之后一秒就是 `ICE DISCONNECTED`，页面随即把整轮
协商扔掉、重新发 offer。wheelplay 的 `docs/WEBRTC_RECOVERY.md` 把这个说得很清楚：

> 浏览器 / 原生连接进入 `disconnected` —— 保留会话，等待容忍时间；重新连接后请求关键帧。

所以页面的状态机按它的口径重写：

| 状态 | 以前 | 现在 |
|---|---|---|
| `disconnected` | 立刻 `rtcStop()`，整轮协商作废 | **保住会话**，给 10 秒自己回来；回来就清计时 |
| `failed` / `closed` | 同上 | 拆掉重来一次（上限 2 次） |
| 连上 10 秒没有第一帧 | 无判据，一直等 | 拆掉重来一次 |

两个实现细节：

- **`rtcStop()` 必须先把 `rtc` 置空再 `pc.close()`**。`close()` 会触发 `closed`
  状态回调，而那里的判据是 `rtc!==pc` —— 不先置空，我们自己关连接会被当成
  「对端断开」，绕成死循环（`ice-closed → rtcDrop → rtcStop → ice-closed`）。
- **首帧只判「从来没出过帧」**。静态画面本来就不产生新帧，用「多久没新帧」判会
  把静止的导航界面误杀 —— 这一点 wheelplay 也专门写了。

### 199.4 断连时把 Tesla 的 VPN 还回去

那个 VPN 只为了让 `6.6.6.6` 成为本机地址，**投屏断了它就没有意义**，留着还占着
系统里唯一的 VPN 槽位（状态栏一直挂着钥匙图标，别的 VPN 也用不了）。

三个触发点，都是「真的断开了」：

```
stopConnect()          用户按「断开」
quit()                 退出应用
onRoundEnd() && !linkWanted   对端收尾做完、且我们本来就不想再连
```

**自动重连那条路不关**（`linkWanted` 仍为真）：那时车机上的页面还开着，关掉 VPN
等于把它一起断掉。关的时候连开关一起拨回去，下次要用再打一次。

### 199.5 Tesla 那条地址显示 http

车机浏览器进不了 https（证书错误页没有「继续前往」），所以：

- 地址卡里 Tesla 那一条渲染成 `http://6.6.6.6:5678`，说明写「Tesla 兼容的地址
  （明文，不用点证书）」—— 写成 https 等于给了一个打不开的地址。
- Tesla 卡片的三步说明也跟着改，第 ③ 步不再是「点高级 → 继续前往」。
- `LanAddresses.Entry` 新增 `plain` 字段（默认 false）；Kotlin 的默认参数不会给
  Java 生成重载，所以另加了一个四参构造给 `SelfTest` 用。

### 199.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 56 kt → **154 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 10 种场景全 0 失败；`PLAIN=1` 新增三条：断开不拆会话 / 不立刻重新协商 / 恢复后仍在 WebRTC（13 → 16 项） |
| APK | 7.51 MB（0.3.1 / V232） |

真机待验：Tesla 兼容 → 车机 `http://6.6.6.6:5678` → 日志应有
`First key frame handed to the decoder`、`outbound-rtp ... sent=NNKB`，齿轮里
`dec=rtc fr>0`；短暂断一下 Wi-Fi 再回来，画面应自己恢复而不是重新协商。

## 第 200 章 0.3.2：两个端口分开 + 明文改走 JPEG 图片流

### 200.1 端口为什么必须分开

以前 http 和 https 挤在同一个 5678 上，靠「读首字节」分流：`0x16` 走 TLS，
其余当明文。这个方案能跑，但它逼着 https 那条**自己包 TLS**（`TlsPipe` / SSLEngine），
而真机上的结论是清楚的：一半连接 `SSLHandshakeException: protocol error`。

0.3.2 直接分成两个监听：

```
0.0.0.0:5679   普通 ServerSocket → 原样转给 127.0.0.1:<随机> 的内部 SSLServerSocket（平台 TLS）
0.0.0.0:5678   普通 ServerSocket → plainServing ? 明文直服 : 307 到 https://<host>:5679
```

https 端口上仍然保留「首字节嗅探 + 回环转发」—— 因为车机可能把 `http://ip:5679`
也打过来，那时回一条 307 就完了。**明文那条不碰任何 TLS**，两个口各说各的语言。

切换规则没变：

| 情况 | 明文口的行为 |
|---|---|
| 默认（自动跳转开） | 307 → `https://<host>:5679<path>` |
| 用户关掉自动跳转 | 明文直服 |
| Tesla 兼容生效 | 强制明文直服（开关自动关闭） |

界面上多了「HTTPS 端口」「HTTP 端口」两行，**两个值不许相同**（撞上就是后绑的那个
监听失败，页面会莫名其妙打不开）。

### 200.2 明文画面：从 WebRTC 换成 JPEG 图片流

现场反馈很直接：wheelplay 的 http 比我们的流畅太多，而它的做法是把画面当成
**一张张独立的 JPEG** 发过去。

所以这条链路整个换掉：

```
对端 H.264 → 本机 MediaCodec 解码 → ImageReader(YUV_420_888)
   → NV21 → YuvImage.compressToJpeg → WS 二进制 [3][seq:4][w:2][h:2][jpeg]
   → 页面 <img src=blob:> 显示 → ACK `A <seq>`
```

几条设计上的取舍：

- **图片而不是视频**：没有帧间依赖，丢一张就是丢一张，不会像 H.264 那样「丢一帧
  花到下一个 IDR」。代价是码率高，所以帧率压在 15fps（wheelplay 的默认值）。
- **ACK 窗口 = 2**：服务端最多两张没被确认的图在路上。车机慢的时候是「跳帧」，
  不是「越看越晚」——这一点和 WebRTC 的拥塞队列是同一个道理，但图片简单得多。
- **编码在单独的回调里做，但和抓帧同一条线程**：`ImageReader` 的回调里只做
  「拷成 NV21」，`compressToJpeg` 也在这条线程上 —— 编码慢的时候天然给解码器
  背压（3 块缓冲填满就停），比再开一条队列更省内存，也不会越积越多。
- **两张 `<img>` 轮换**：下一张解码完成再切上去，避免中间闪一下白底。
  解码交给浏览器自己的图片解码器，不用 `createImageBitmap`（那件事在 190 章
  花屏过十几轮）。
- **H.264 一帧都不发给图片页面**：`pushVideo` 里直接跳过 `wantImage` 的客户端，
  省带宽也省页面主线程。https 页面（WebCodecs）照旧收压缩帧。

### 200.3 WebRTC 整条删除

图片流一上，WebRTC 就没有存在理由了（它当初只是为了「明文页面也要 30fps」）：

```
Rtc.kt / RtcVideo.kt            删
libs/jar/webrtc-150.jar         删（6.3MB）
libs/jni/lib/arm64-v8a/*.so     删（12.2MB 未压缩）
build.sh 里塞 .so 的那一段      删
proguard 的 4 条 org.webrtc keep 删（注释里保留了恢复方法）
fetch-deps.sh 拉 aar 的那一段   删
Listener.onRtcOffer             删
页面里 startRtcSink / ANS / ERR / ICE 状态机  删
```

**APK 从 7.51MB 回到 1.46MB。**

### 200.4 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 55 kt → **149 classes**（删了 Rtc/RtcVideo，加了 ImagePump） |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 10 场景全 0 失败；`PLAIN=1` 从 16 项改成 17 项：断言 `/dec=img/`、发出 `IMG`、不再发 `RTC`、收到图后 `A <seq>`、`<img>` 真的显示出来 |
| APK | **1.46 MB**（0.3.2 / V234），包内已无 `libjingle` |

真机待验：

1. `https://<ip>:5679` 照常出画（`dec=wc`）。
2. `http://<ip>:5678` 在「自动跳转」开着时 307 到 https；关掉后直接出画（`dec=img`）。
3. 日志里应出现 `Plain HTTP listening on 5678 (separate from https 5679)`、
   `Image pump ready: 1920x1200 @ 15fps, JPEG q70`、`Frames: encoded N, skipped M`。
4. Tesla 兼容打开 → 车机 `http://6.6.6.6:5678` → 画面应是 15fps 的 JPEG，声音、
   触摸都正常。

### 200.5 抓帧从 ImageReader 换成 GL 读回

第一版是 `ImageReader(YUV_420_888) → 手工拼 NV21 → YuvImage.compressToJpeg`。
它的代价藏在「拼 NV21」里：NV21 要求 V 在前 U 在后，而解码器给的半平面是 U 在前，
只能逐像素交换 —— 1920×1200 一帧 115 万次两字节写，实测把 15fps 的预算吃掉一半。

改成 GL 读回（做法同 wheelplay 的离屏输出）：

```
解码器 → SurfaceTexture(OES) → GL 画到 pbuffer
       → glReadPixels 一次整块拷进 Bitmap(ARGB_8888) → compress(JPEG)
```

- 颜色转换、旋转、上下翻转全在 GPU 里做完（顶点着色器把 y 翻过来，
  否则 `glReadPixels` 从下往上读，压出来的 JPEG 是倒的）。
- 读回是一次 native 整块拷贝，比逐像素拼 NV21 便宜一个数量级。
- `updateTexImage()` 必须在持有 EGL 上下文的线程上调用，所以 GL 操作、节流、
  压图全在一条 `HandlerThread` 上：它慢下来时纹理不再被消费，解码器的输出缓冲
  自然被占住 —— 这就是背压，宁可少几帧，也不让延迟越堆越长。

另外把停泵顺序改成「先停解码器，再拆泵」：反过来的话解码器还在往一块已经
release 的 Surface 上写，线程没人管，会一路抛 `IllegalStateException`。

> 这一块的做法参考了 wheelplay（GPLv3）的 `OffscreenVideoOutput`，本项目后续也以
> GPLv3 开源，许可兼容；实现是按我们的接口重写的，没有引入它的其它模块。

## 第 201 章 0.3.3：画面改用 WebRTC 直通（H.264 不重编码）

### 201.1 JPEG 那条路为什么不行

上一版明文页面发的是「手机解出来、压成 JPEG、页面用 `<img>` 显示」。能出画，
但两个问题绕不过去：

- **花屏**：JPEG 本身不会花，花的是「我们抓帧的那条链」——GL 读回 + 压缩这条
  流水线一旦有一帧半截（`glReadPixels` 与 `updateTexImage` 抢同一块纹理），
  画面上就是一片错位。
- **帧率与带宽**：1920×1200 每帧 150~250KB，15fps 就是 2~3MB/s，而且每一帧都是
  完整的重新编码。

wheelplay 的 http 之所以顺，是因为它**根本没有解码再编码**：对端的 H.264 被原样
打成 RTP 发出去，浏览器用自己的媒体管线解 —— 帧率等于源的帧率。

### 201.2 新增原生库：libwheelplay-rtc.so

libwebrtc 的 Java 层不暴露「把 Annex-B 直接送进 RTP」的入口，所以这条路用
libdatachannel + mbedTLS + libSRTP 自己做：

```
native/rtc/             ← 来自 wheelplay（GPLv3），JNI 包名改成 com.taksss.carlinkmonitor
build-rtc.sh            ← cmake + NDK 27 编译，产物进 libs/jni/lib/arm64-v8a/
build.sh                ← jar uf unsigned.apk -C libs/jni lib（aapt2 不认 lib/）
proguard                ← keep RtcNative（JNI 按包名+类名找符号，改名就 UnsatisfiedLinkError）
```

第一次编译要拉 mbedtls 与 libdatachannel 的源码（约 5 分钟），之后是增量。
剥符号后 4.0MB，打进 APK 后整包 1.46MB → **2.93MB**。

### 201.3 信令：服务端发 offer、页面回 answer

```
页面  RTS                       → 我这条画面想走 WebRTC
服务端 RTO <offer>              → （native 生成，profile-level-id 从 SPS 的 1~3 字节来）
页面  RTA <answer>              → 设置远端、回 answer
页面  RTR                       → 首帧真的出来了
服务端 RTX                      → 这条没了（页面降级到图片 / WebCodecs）
页面  RTF                       → 我这端不行（首帧超时、建不起来），请拆轨道
```

**参数集没到就不要建轨道**：`profile-level-id` 与 SPS/PPS 都从 SPS 来，缺了 native
起不来 —— 这时回 `RTN`，页面 800ms 后再要一次。

### 201.4 帧的投喂与「从关键帧起步」

`pushVideo()` 里同一份 AU 现在有两个去处：

```
web.pushVideo(au, key)  → https 页面（WebCodecs 直传）
rtcStream.frame(au,key) → WebRTC 直通（原样，不重编码）
```

`RtcStream` 的队列纪律和其它链路一致：**要么完整送出，要么整段丢掉等 IDR**。

- 刚 `connected` 时闸门是关的（`keyOnly = true`）—— 浏览器收到 P 帧也解不出来，
  白白占带宽；等第一个 IDR 再开。
- 队列 6 帧 / 2MiB 上限，超了清空并关闸门；native `send()` 返回 false（拥塞）同样处理。
- 走 WebRTC 的页面**不再收 H.264**（`wantRtc`），省一份带宽。

### 201.5 三层降级

页面现在按这个顺序选画面通路：

```
WebRTC  →  WebCodecs（https，有 VideoDecoder 时）  →  JPEG 图片（http）
```

- WebRTC 起不来（没有 `RTCPeerConnection` / 首帧 10 秒没到 / 车机拆了轨道）→ `rtcFail()`
  → 立刻换下一条。
- `RTX` 是**车机先说的**：这时把 `rtcTries` 用光，不再回头重试（否则会和车机来回要）。

### 201.6 验收

| 项 | 结果 |
|---|---|
| `check.sh` | 57 kt → **156 classes** |
| `build-test.sh` | **505 / 0** |
| 页面桩 | 11 场景全 0 失败；新增 `RTC=1`：断言发出 `RTS`、`dec=rtc`、收到 `RTO` 后回 `RTA`、收到 `RTX` 不再重试 |
| 原生库 | `libwheelplay-rtc.so` 4.03MB（strip 后），JNI 符号 `Java_com_taksss_carlinkmonitor_RtcNative_*` |
| APK | **2.93MB**（0.3.3 / V237） |

真机待验（这是本轮唯一没验过的部分，重点看日志）：

1. `RTC: Direct stream connected (profile-level-id=…)` 出现 → ICE/DTLS 通了。
2. `RTC: Direct stream closed (sent N frames, dropped M)` 关闭时 N 应该接近
   「秒数 × 30」，M 应该很小。
3. 页面齿轮里 `解码方式 = H.264 · WebRTC`。
4. 如果一直等不到画面：看有没有 `RTC: Send rejected` 或 `Direct stream lost`，
   那说明 UDP 被挡（热点客户端隔离）—— 退到图片模式还能看。

### 201.7 现场两个症状，同一个根因：answer 里没有候选

V237 装车的结果：**http 直接退回 JPEG，https 有声音、画面定在一帧**。日志只有四行：

```
I/WEB: WebRTC track starting (profile 428032)
I/WEB: The page is showing the WebRTC stream      ← 页面在 ontrack 里就报了 ready
W/WEB: WebRTC track lost (failed)                 ← 100ms 后 native 说失败
I/RTC: Direct stream closed (sent 0 frames, dropped 0)
```

对 wheelplay 的页面一比就看出两处必须照抄的东西：

**① answer 要等 ICE 候选收齐再发。**

车轮那一侧（libdatachannel）**不走 trickle**：它只在 gathering 完成时把 offer 发一次，
收到 answer 就直接 `setRemoteDescription`。所以浏览器如果 `setLocalDescription`
之后立刻回 answer，那条 answer 里**一个候选都没有** —— 相当于告诉对端「我们在一个
不存在的地址上见面」，ICE 立刻 failed，native 报 `failed`。

```js
if (pc.iceGatheringState === 'complete') reply();
else pc.onicegatheringstatechange = () => { if (pc.iceGatheringState === 'complete') reply(); };
```

**② DTLS 角色要让浏览器当 server。**

wheelplay 的注释写得很直白：

> Use the browser as DTLS server: Mbed TLS 3.6 cannot reassemble a fragmented
> ClientHello from newer Chrome versions.

也就是把 answer 里的 `a=setup:active` 改成 `a=setup:passive`。不改的话，新版 Chrome
的 ClientHello 一分片，mbedTLS 拼不起来，握手当场失败 —— 症状同样是「answer 发出去
100 毫秒后 failed」。

**③ `RTR` 不能在 `ontrack` 里发。**

`ontrack` 只说明「轨道谈成了」，这时可能一帧都没解出来。现在改成
`requestVideoFrameCallback` 的第一帧回调才发 `RTR`（没有这个 API 就等 400ms）。
车机靠它判断「这条通没通」，早报等于骗自己。

### 201.8 https 定在一帧：车机把 H.264 停了就再没还回去

第二个症状和 WebRTC 无关，是我自己写的状态机漏了一处：

```
页面 RTS  → 服务端 wantRtc = true（此后不再给这一路发 H.264）
RTC 失败  → 页面降级到 WebCodecs（https 有 VideoDecoder）
          → 但服务端还记着 wantRtc=true，一帧都不发
          → 画面定在握手时收到的那一帧，声音照常
```

修法：`resumeCompressed()` —— 失败时把 `wantRtc` 清掉，并且**把缓存的 GOP 整段补给它**，
否则页面要干等下一个 IDR（3~15 秒）。两个入口都调：页面主动 `RTF`、服务端自己
`onLost`（先发 `RTX` 再 resume）。

顺带把重试收紧：`rtcFail()` 里直接 `rtcTries = 2`，**一次不成就降级**。每轮 RTC 都是
一整套 offer/answer/ICE，连试两次只会把黑屏时间拉长一倍；要重试就刷新页面。

### 201.9 这一轮的验收

| 项 | 结果 |
|---|---|
| `check.sh` | 156 classes |
| `build-test.sh` | 505 / 0 |
| 页面桩 | 11 场景全 0 失败（`RTC=1` 里补了「等候选收齐」的桩：`iceGatheringState='complete'`） |
| APK | 2.93MB（0.3.3 / V239） |

真机上这次要看到的三行（按顺序）：

```
I/WEB: WebRTC track starting (profile …)
I/RTC: Direct stream connected (…)
I/RTC: Direct stream closed (sent N frames, dropped M)     ← N 应该 ≈ 秒数 × 30
```

如果还是 `track lost (failed)`，那说明两条修法之外还有一层（比如热点把 UDP 挡了），
下一轮我会把 native 的 ICE/DTLS 状态也打到日志里 —— 现在它只在 connected/failed 时报一声。

### 201.10 通道优先级反过来：https 用 WebCodecs，http 才用 WebRTC

上一版把「先试 WebRTC」写成了所有链路的统一顺序，于是 https 也走了 WebRTC。
但这两条路的取舍是相反的：

| 入口 | 更好的那条 | 为什么 |
|---|---|---|
| https（安全上下文） | **WebCodecs 直传** | 手机只转发压缩帧，页面自己解：没有 ICE/DTLS、没有抖动缓冲，延迟最低 |
| http（非安全上下文） | **WebRTC 直通** | 页面拿不到 `VideoDecoder`，只能靠浏览器自己的媒体管线 |

所以 `startSink()` 现在是：

```js
if (window.VideoDecoder && window.EncodedVideoChunk && startWc()) return;  // https 优先
if (startRtcSink()) return;                                               // http 走 WebRTC
if (!window.VideoDecoder && startImageSink()) return;                     // 最后兜底图片
```

页面桩里补了一条反向断言：**即使浏览器支持 `RTCPeerConnection`，只要它也有
`VideoDecoder`，就不许去要 `RTS`**（`SECURE=1 RTC=1` 场景）。

### 201.11 齿轮里的「实测帧率」一直是 `—`

`tick()` 是靠 `sink.fr` 的增量算帧率的，而 WebRTC 那条路的 `sink` 没有 `fr`
（帧在浏览器自己的媒体管线里，我们拿不到回调）—— 于是永远是 `—`。

现在用 `requestVideoFrameCallback` 数帧：它每「真的显示一帧」回调一次，是**唯一**
能反映实际出画帧率的信号（`decodeVideoFrame` 之类只能说明解出来了，不代表画上去了）。
回调里顺手把 `RTR` 也发了 —— 首帧才报 ready，和这条是同一个判据。

顺带把日志里的 `dec=rtc fr=0` 也一起修好了：那个数就是页面 `statLine()` 报的 `fr`。

### 201.12 一个还没解释的现象（记下来）

日志里 08:06:13.788 出现 `Direct stream disconnected`（已发 262 帧，约 8.7 秒），
紧接着 `The browser that was playing disconnected` + `Page joined (now 1 browser(s))`
—— **页面的 WebSocket 重连了一次**，于是又是新的页面会话、又发了一次 `RTS`。

WS 是被浏览器关的（`readLoop` 正常结束，不是我们 close）。暂时没有定论，可能是：

- 车机浏览器在那一下重载了页面（内存/渲染进程回收）；
- 热点上的一次链路抖动把 TCP 打断了。

下一轮如果复现，先看页面 `onclose` 里我们记的 `wsTries` 涨到几，以及同一时刻
有没有别的（音频/触摸）也跟着断。
