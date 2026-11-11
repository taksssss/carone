package com.taksss.carlinkmonitor

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极简 protobuf 编码器（只够 CMD 通道用）。
 *
 * Car+ 的特征配置消息号是 0x18052（手机侧叫 `98386 HU_FEATURE_CONFIG`），结构是：
 * ```
 * message FeatureConfig {
 *   uint32 count = 1;                 // 08 02
 *   repeated Entry entries = 2;       // 12 <len>
 * }
 * message Entry {
 *   string key = 1;                   // 0A <len> "CONTENT_ENCRYPTION"
 *   uint32 value = 2;                 // 10 01
 * }
 * ```
 * 最简的建链只发 `{"CONTENT_ENCRYPTION": 1}`；本应用还多带一条
 * `DISABLE_RESOLUTION_OPTION = 1`（关掉引擎的分辨率分档，见 [featureConfig]）。
 */
object Pb {

    /** 生成 0x18052 的载荷。 */
    @JvmStatic
    fun capability(caps: Map<String, Int>?): ByteArray {
        val src = caps ?: LinkedHashMap()
        val out = ByteArrayOutputStream()
        writeVarint(out, tag(1, 0).toLong())
        writeVarint(out, src.size.toLong())
        for ((key, value) in src) {
            val entry = entry(key, value)
            writeVarint(out, tag(2, 2).toLong())
            writeVarint(out, entry.size.toLong())
            out.write(entry, 0, entry.size)
        }
        return out.toByteArray()
    }

    /** 默认能力集：与 0.8.2 一致，只声明内容加密。 */
    @JvmStatic
    fun defaultCapability(): ByteArray = capability(1)

    /**
     * 握手用的完整特征配置。
     *
     * 手机侧把 `0x18052` 当 `98386 HU_FEATURE_CONFIG` 解析，键名与语义都能对上一个
     * 真实开关表（参考实现 `CarPToCarL` 逆向 `FeatureConfigManager.excute()` 实证）：
     *
     * - `CONTENT_ENCRYPTION=1`：我们这条链路走 RSA/AES，必须声明；
     * - `DISABLE_RESOLUTION_OPTION=1`：**分辨率的关键**。引擎据此把
     *   `useVehicleResolution` 置 true，**不再按宽度把 `0x18007` 报的尺寸分档**，
     *   直接用我们给的 `宽×高` 编码。不开它，报 2768 会被压成 1920×1080（比例一起丢），
     *   开了之后 2760×1256 这种非 16 倍数的原生尺寸也能原样通过。
     *
     * 只加这一项。参考实现另外还发 `CONNECT_TYPE=5` / `I_FRAME_INTERVAL=20` /
     * `MEDIA_LYRIC_SUPPORT=1`：前两项会影响引擎的档位与 I 帧密度（它自己的注释写
     * 「CONNECT_TYPE=5 实测恒定 20fps」），跟分辨率无关，没必要一次动两个变量；
     * 歌词支持要 Car+ 真推歌词才有意义，与本应用无关。
     */
    @JvmStatic
    fun featureConfig(encryption: Int): ByteArray {
        val m = LinkedHashMap<String, Int>()
        m["CONTENT_ENCRYPTION"] = encryption
        m["DISABLE_RESOLUTION_OPTION"] = 1
        return capability(m)
    }

    /**
     * CONTENT_ENCRYPTION 能力上报。
     *
     * @param flag 1 = 内容加密（0.8.2 实测字节），0 = 明文
     */
    @JvmStatic
    fun capability(flag: Int): ByteArray {
        val m = LinkedHashMap<String, Int>()
        m["CONTENT_ENCRYPTION"] = flag
        // 首字段是「能力条目数」，它与 Envelope 的 count=1 一致；map 里的值随 flag 变化
        return capability(m)
    }

    private fun entry(key: String, value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val k = key.toByteArray(Charsets.UTF_8)
        writeVarint(out, tag(1, 2).toLong())
        writeVarint(out, k.size.toLong())
        out.write(k, 0, k.size)
        writeVarint(out, tag(2, 0).toLong())
        writeVarint(out, value.toLong())
        return out.toByteArray()
    }

    /**
     * 0x18028 —— 模块控制（`{1:条数, 2:重复{1:模块号, 2:状态}}`），全部置 [on]。
     *
     * 对应 `0x10026`（MD 模块状态表）的回应：对端把每个模块的状态发过来（0 = 没开），
     * 我们把它们逐条置 1 回过去。字段顺序和 `0x10026` 完全一致，所以可以用同一个
     * 解析器（`CarlifePlusLink.parseMdModules`）读回来核对。
     */
    @JvmStatic
    fun moduleControl(ids: List<Int>, on: Int = 1): ByteArray {
        val out = ByteArrayOutputStream(8 + ids.size * 6)
        writeVarint(out, tag(1, 0).toLong())
        writeVarint(out, ids.size.toLong())
        for (id in ids) {
            val sub = ByteArrayOutputStream(4)
            writeVarint(sub, tag(1, 0).toLong())
            writeVarint(sub, id.toLong())
            writeVarint(sub, tag(2, 0).toLong())
            writeVarint(sub, on.toLong())
            val b = sub.toByteArray()
            writeVarint(out, tag(2, 2).toLong())
            writeVarint(out, b.size.toLong())
            out.write(b, 0, b.size)
        }
        return out.toByteArray()
    }

    /**
     * 视频格式：`08 <w> 10 <h> 18 <fps>`（三个 uint32 字段）。
     *
     * 对应 0.8.2 的 `o0.j(int,int,int)`：写 field1=宽、field2=高、field3=帧率，
     * 三个值都必须 > 0，否则对方按 `invalid video format` 处理。
     * 这是 0x10008（VIDEO_INIT_DONE）唯一必需的载荷。
     */
    @JvmStatic
    fun videoFormat(width: Int, height: Int, fps: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val w = width.coerceIn(1, 0x1000)
        val h = height.coerceIn(1, 0x1000)
        val f = fps.coerceIn(1, 0xf0)
        writeVarint(out, tag(1, 0).toLong())
        writeVarint(out, w.toLong())
        writeVarint(out, tag(2, 0).toLong())
        writeVarint(out, h.toLong())
        writeVarint(out, tag(3, 0).toLong())
        writeVarint(out, f.toLong())
        return out.toByteArray()
    }

    /**
     * 0x18007 的载荷 —— `CarlifeVideoEncoderInfo`（9 个字段，我们只用前 3 个 + 可选第 9 个）。
     *
     * ```
     * 1 width | 2 height | 3 frameRate
     * 4 saveAreaWidth | 5 saveAreaHeight | 6 saveAreaX | 7 saveAreaY
     * 8 drawUIOutsideSafeArea (bool) | 9 needAdapterScreen (bool)
     * ```
     *
     * 默认**只发前三个**（`08 w 10 h 18 fps`，8 字节明文）。
     *
     * 第 9 个字段 `needAdapterScreen` 的现场记录：
     *
     * | 这一位 | 现场 |
     * |---|---|
     * | 不发（默认） | 触控正常 |
     * | `48 01`（开） | **触控整块失效**，明文/密文都一样 |
     *
     * 解释得通：打开这一位等于告诉引擎「你自己那档渲染，然后适配到我的画布」，
     * 它认的**输入坐标系**于是变成它自己那档；我们仍按 2768×1272 发触点，
     * 每一笔都落在它不认的坐标上 —— 表现就是「画面在动、点什么都没反应」。
     * 所以这一位固定关闭。
     *
     * 安全区（4~7）我们拿不到真值，乱猜只会让它算错，不写。
     */
    @JvmStatic
    fun videoEncoderInit(width: Int, height: Int, fps: Int): ByteArray =
        videoEncoderInit(width, height, fps, false)

    /**
     * @param adapterScreen 第 9 个字段 `needAdapterScreen`。
     *
     * 默认 false（= 只发前三个字段）。参考实现的默认值虽然是 true，但现场结果是
     * **触控整块失效**：这一位打开后引擎改成「先按自己那档渲染、再适配到我们报的
     * 画布」，它认的输入坐标系也跟着变成它自己那档，而触点仍按 2768×1272 发，
     * 每一笔都落在它不认的坐标上。所以固定关闭。
     */
    @JvmStatic
    fun videoEncoderInit(width: Int, height: Int, fps: Int, adapterScreen: Boolean): ByteArray {
        val out = ByteArrayOutputStream(20)
        val w = width.coerceIn(1, 0x1000)
        val h = height.coerceIn(1, 0x1000)
        val f = fps.coerceIn(1, 0xf0)
        writeVarint(out, tag(1, 0).toLong())
        writeVarint(out, w.toLong())
        writeVarint(out, tag(2, 0).toLong())
        writeVarint(out, h.toLong())
        writeVarint(out, tag(3, 0).toLong())
        writeVarint(out, f.toLong())
        if (adapterScreen) {
            // field 9 = needAdapterScreen，true
            writeVarint(out, tag(9, 0).toLong())
            writeVarint(out, 1L)
        }
        return out.toByteArray()
    }

    /**
     * 0x18001 —— 车机侧的开场包，**整条 CarLife+ 会话的钥匙**。
     *
     * 来源 `k4.smali:2946`：
     * ```
     *   invoke-static {v3, v13}, Lo0;->i(II)[B      // v3 = 4, v13 = 0
     *   const v8, 0x18001
     *   invoke-direct {v1, v8, v7}, Lk4;->w(I[B)V
     * ```
     * `o0.i(protocolVersion, flag)` 写的是两个 uint32 字段，
     * 所以字节是 `08 04 10 00`（正好 4 字节，与 0.8.4 日志
     * `TX CMD 0x18001 body=4` 完全一致）。
     *
     * 这一包发出去的 100ms 内，对端就会吐出 `0x10002 / 0x1001b / 0x10018 /
     * 0x10004`（见 0.8.4 日志 15:52:16.819 → .922）。我们之前一直发 0x18052，
     * 对端等的其实不是它，所以七条连接全程零字节。
     */
    @JvmStatic
    fun hello(): ByteArray {
        val out = ByteArrayOutputStream(4)
        writeVarint(out, tag(1, 0).toLong())
        writeVarint(out, 4L)
        writeVarint(out, tag(2, 0).toLong())
        writeVarint(out, 0L)
        return out.toByteArray()
    }

    /**
     * 0x1804a —— 手机证明校验结果。`o0.e(boolean)` 只写一个 bool 字段，
     * `true` → `08 01`（2 字节，与日志 `body=2` 一致）。
     */
    @JvmStatic
    fun boolField(field: Int, value: Boolean): ByteArray {
        val out = ByteArrayOutputStream(2)
        writeVarint(out, tag(field, 0).toLong())
        writeVarint(out, if (value) 1L else 0L)
        return out.toByteArray()
    }

    /**
     * 0x18003 —— 车机自己的设备信息，对应 SDK 里的 `CarlifeDeviceInfo`。
     *
     * 字段语义**不是猜的**，来自随车机端 APK 附带的 `CarlifeDeviceInfoProto.proto`：
     * ```
     *   1 os            4 brand        5 cpu_abi      9 fingerprint   13 manufacturer
     *   14 model        19 release     20 sdk        21 sdk_int       24 carlifeversion
     * ```
     * 之前我们只发 1/4/14/20，还把 `sdk`（该填 "37" 这种 API 级别字符串）填成了
     * "8.4.0"，而决定「车机版本」的 **field 24 carlifeversion 一个字节都没发**。
     * 手机端因此判不出我们有 CarLife 能力，回 `0x1004b {1:0}`（授权失败），
     * 11 秒后关掉全部通道 —— 现场日志就是这个形状。
     *
     * 只发「非空且有意义」的那几个：缺省字段 protobuf 会当成空串，填太多反而
     * 多几处可能被判伪的地方。
     */
    @JvmStatic
    fun deviceInfo(
        os: String,
        brand: String,
        model: String,
        sdk: String,
        sdkInt: Int,
        carlifeVersion: String
    ): ByteArray {
        val out = ByteArrayOutputStream(64)
        strField(out, 1, os)
        strField(out, 4, brand)
        strField(out, 14, model)
        strField(out, 20, sdk)
        writeVarint(out, tag(21, 0).toLong())
        writeVarint(out, sdkInt.toLong())
        strField(out, 24, carlifeVersion)
        return out.toByteArray()
    }

    /**
     * 0x18003 —— 车机自身的元信息，`k4$f.c()` 写四个字符串字段：
     * `field 1 / 4 / 14 / 20`（14 与 20 的 tag 是两字节 varint）。
     *
     * 0.8.4 明确声明它发的是「自己的实验性接收端身份」，不是盗用车厂身份，
     * 所以对端并不校验这些字符串的真实归属，只要求非空且长度 ≤ 1024。
     */
    @JvmStatic
    fun receiverInfo(f1: String?, f4: String?, f14: String?, f20: String?): ByteArray {
        val out = ByteArrayOutputStream(40)
        strField(out, 1, f1)
        strField(out, 4, f4)
        strField(out, 14, f14)
        strField(out, 20, f20)
        return out.toByteArray()
    }

    /**
     * 0x18027 —— `CarlifeStatisticsInfo`（本应用用作「通道 + 统计信息」）。
     *
     * ```
     *   1 cuid            2 versionName     3 versionCode
     *   4 channel         5 connectCount    6 connectSuccessCount   7 connectTime
     * ```
     *
     * **field 4 是车机渠道号**（形如 `20011100`），不是随便一个字符串：
     * 手机端 `handleMessage` 的 0x18027 分支会拿它去 `CarlifeUtil.setVehicleChannel()`，
     * 再经 `VehicleChannelUtils.checkChannel()` 参与授权判定 —— `checkChannel` 只放行
     * 匹配 `2\d{7}` 且不等于 `20000000`（AFTERMARKET，售后渠道）的值。
     *
     * 以前这里第 4 字段填的是 `127.0.0.1`（当时以为是个地址），格式就不对。
     */
    @JvmStatic
    fun channelInfo(f1: String?, f2: String?, f3: Int, f4: String?): ByteArray {
        val out = ByteArrayOutputStream(72)
        strField(out, 1, f1)
        strField(out, 2, f2)
        writeVarint(out, tag(3, 0).toLong())
        writeVarint(out, f3.toLong())
        strField(out, 4, f4)
        writeVarint(out, tag(5, 0).toLong())
        writeVarint(out, 1L)
        writeVarint(out, tag(6, 0).toLong())
        writeVarint(out, 0L)
        writeVarint(out, tag(7, 0).toLong())
        writeVarint(out, 0L)
        return out.toByteArray()
    }

    /**
     * 0x18048 —— MD_INFO 的应答，**必须是 38 字节**，不能是空包。
     *
     * 来源 `y3.smali:812 f(J)`（CarPlus 的 MD 阶段状态机）：
     * ```
     *   const/16 p1, 0x10                 // 16 字节随机数
     *   new-array p2, p1, [B
     *   SecureRandom.nextBytes(p2)        // 填入
     *   ... 逐字节转小写 hex（"0123456789abcdef"）→ 32 字符，存到 y3.f
     *   new StringBuilder() → append("2.0;") → append(hex32)
     *   g5$a.e(1, "2.0;" + hex32)         // field 1 = string
     *   new y3$b(sessionId, 0x18048, ..., bytes)
     * ```
     * 字符串 `"2.0;"` 4 字符 + 32 字符 hex = **36**，加 protobuf 头
     * （tag `0A` + 长度 `24`）= **38** 字节 —— 与 0.8.4 日志
     * `TX 0x18048 body=38` 完全一致。
     *
     * **为什么空包会卡死**：这个字符串不是装饰，它是车机侧的一次性 nonce。
     * `y3.b()` 处理 `0x10049` 时，会把它和 MD_INFO 里 field 4/14/20
     * 三个串一起送进验签：
     * ```
     *   z4.d(y3.f, mdInfo.f4, mdInfo.f14, mdInfo.f20, proof)
     * ```
     * 我们发空包 → 对端拿不到 nonce → 不进入证明阶段，转而发
     * `0x10026`（7 条通道 status=0，即「MD 未就绪」）然后干等。
     */
    @JvmStatic
    fun mdInfoAck(version: String?): ByteArray = strFieldBytes(1, version)

    /** 生成 `"2.0;" + 32 位小写 hex`（36 字节），整包 38 字节。 */
    @JvmStatic
    fun newMdVersion(): String {
        val r = ByteArray(16)
        SecureRandom().nextBytes(r)
        val sb = StringBuilder(36)
        sb.append("2.0;")
        for (b in r) {
            sb.append(Character.forDigit((b.toInt() shr 4) and 0xf, 16))
                .append(Character.forDigit(b.toInt() and 0xf, 16))
        }
        return sb.toString()
    }

    /**
     * 同一条 `0x18048` 的另一种 randomValue —— **真 CarLife 认的是这个**。
     *
     * 官方车机端 SDK 的 `ConnectionEstablishHandler.sendAuthRequest` 里写的是：
     * ```
     *   connectTime = 格式化(now, "yyyy-MM-dd-HH-mm-ss")
     *   randomValue = "2.0;" + connectTime
     * ```
     * 也就是 `2.0;2026-11-11-17-14-25`（23 字符，整包 25 字节），而不是
     * [newMdVersion] 那串 32 位 hex。
     *
     * 差别不只是长度：手机端拿到这个串之后要算出 `AuthenticationStep2.2 mdInfoAuthen`
     * —— 它把 `brand + model + sdk + connectTime` 拼起来当成授权信息，其中的时间
     * 就是从 randomValue 里解出来的。给一串 hex，它解析不出时间，授权结果就是
     * `0x1004b {1:0}`（`CarlifeAuthenResult{authenResult=false}`），十几秒后断开
     * 并提示「车机版本未经 CarLife 授权」。
     *
     * Car+（`com.oplus.ocar`）那条链路接受 38 字节的 hex 版本，所以两种都留着，
     * 由调用方按连接模式挑。
     */
    @JvmStatic
    fun newAuthRandom(now: Long = System.currentTimeMillis()): String {
        val f = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US)
        return "2.0;" + f.format(Date(now))
    }

    /**
     * 0x1806b —— 我方 RSA 公钥，`o0.h(String)`：单字符串字段，
     * 内容是 X.509 公钥的 base64（2048 位 → 392 字符 → 整包 395 字节，
     * 与日志 `body=395` 一致）。
     */
    @JvmStatic
    fun rsaKey(base64: String?): ByteArray {
        val out = ByteArrayOutputStream(400)
        strField(out, 1, base64)
        return out.toByteArray()
    }

    /** 单个字符串字段（wire type 2）。 */
    @JvmStatic
    fun strFieldBytes(field: Int, value: String?): ByteArray {
        val out = ByteArrayOutputStream(32)
        strField(out, field, value)
        return out.toByteArray()
    }

    private fun strField(out: ByteArrayOutputStream, field: Int, value: String?) {
        val b = (value ?: "").toByteArray(Charsets.UTF_8)
        writeVarint(out, tag(field, 2).toLong())
        writeVarint(out, b.size.toLong())
        out.write(b, 0, b.size)
    }

    /** 单个 uint32 字段（field 1）的载荷，供只有「一个整数」的通知类消息用。 */
    @JvmStatic
    fun u32Field(field: Int, value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, tag(field, 0).toLong())
        writeVarint(out, value.toLong())
        return out.toByteArray()
    }

    private fun tag(field: Int, wireType: Int): Int = (field shl 3) or wireType

    @JvmStatic
    fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7fL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
    }

    /**
     * 把一段 protobuf **按字段**转成一行可读文本 —— 排障用，不参与协议。
     *
     * 手工解析的代价是必须先知道 schema，而有些消息我们恰恰不知道：
     * `0x1004b`（资格 / 权限位）以前只打 hex，一句「车机版本未经 CarLife 授权」
     * 就藏在那几个字节里，日志上看不出来是哪一位。
     *
     * 输出形如 `{1:0, 2:"2.0", 3:(1:7 2:3)}`：`{}` 是确定按 message 解出来的，
     * `()` 是「这段字节看起来也像 protobuf，试着一层」。猜错也无妨 —— 调用方拿到的是
     * 观察结果，不是用它做决定。
     *
     * @param limit 最多输出多少字符（超了截断并标注），避免一条日志刷屏
     */
    @JvmStatic
    @JvmOverloads
    fun dump(b: ByteArray?, limit: Int = 160): String {
        if (b == null || b.isEmpty()) {
            return "(empty)"
        }
        val sb = StringBuilder()
        if (!dumpInto(sb, b, 0, b.size, limit)) {
            return "raw " + CarlifePlusLink.hex(b, 0, minOf(b.size, 48))
        }
        if (sb.length > limit) {
            return sb.substring(0, limit) + "…(" + b.size + "B)"
        }
        return sb.toString()
    }

    /** @return false = 这段字节根本不是合法 protobuf，调用方退回打 hex */
    private fun dumpInto(sb: StringBuilder, b: ByteArray, from: Int, to: Int, limit: Int): Boolean {
        var i = from
        var first = true
        while (i < to) {
            if (sb.length > limit) {
                return true
            }
            val at = i
            // tag 本身也是 varint：字段号 ≥ 16 时它会占两个字节（0xA2 0x01 = field 20,
            // wire 2）。按单字节读的话，16 号以后的字段会整段错位 —— 0x18003 的
            // 「版本」正好在 field 20，于是整条消息被判成「不是 protobuf」。
            val tagRead = readVarint(b, i, to) ?: return false
            i = tagRead[1].toInt()
            val field = (tagRead[0] ushr 3).toInt()
            val wire = (tagRead[0] and 7L).toInt()
            if (field == 0) {
                return false
            }
            sb.append(if (first) "{" else " ")
            first = false
            sb.append(field).append(':')
            when (wire) {
                0 -> {
                    val r = readVarint(b, i, to) ?: return false
                    sb.append(r[0])
                    i = r[1].toInt()
                }
                1 -> {
                    if (i + 8 > to) {
                        return false
                    }
                    sb.append("fixed64@").append(at)
                    i += 8
                }
                2 -> {
                    val r = readVarint(b, i, to) ?: return false
                    val len = r[0]
                    i = r[1].toInt()
                    if (len < 0 || i + len > to) {
                        return false
                    }
                    val n = len.toInt()
                    val s = printable(b, i, n)
                    if (s != null) {
                        sb.append('"').append(s).append('"')
                    } else {
                        // 不像文本：试着一层（嵌套 message 很常见）。解不出来就打字节数，
                        // 免得把一段二进制糊成乱码。
                        val before = sb.length
                        if (!dumpInto(sb, b, i, i + n, limit) || sb.length <= before + 1) {
                            sb.setLength(before)
                            sb.append("{").append(n).append("B}")
                        }
                    }
                    i += n
                }
                5 -> {
                    if (i + 4 > to) {
                        return false
                    }
                    sb.append("fixed32@").append(at)
                    i += 4
                }
                else -> return false
            }
        }
        sb.append('}')
        return true
    }

    /**
     * 能当文本读就返回字符串，否则 null。
     *
     * 必须按 **UTF-8** 解码，不能逐字节 `toChar()`：车机名是中文，逐字节转出来的
     * 是一串乱码（`æè½¦`），拿它排障等于没打。解码出现替换字符就说明这不是文本，
     * 按二进制处理。
     */
    private fun printable(b: ByteArray, from: Int, len: Int): String? {
        if (len == 0) {
            return ""
        }
        for (k in 0 until len) {
            val c = b[from + k].toInt() and 0xff
            if (c == 0) {
                return null                      // NUL 不是文本
            }
            if (c < 0x20 || c == 0x7f) {
                return null                      // 控制字符：按二进制处理
            }
        }
        val s = String(b, from, len, Charsets.UTF_8)
        for (ch in s) {
            if (ch == '\uFFFD') {
                return null                      // 不是合法 UTF-8
            }
        }
        return s
    }

    /** 读一个 protobuf varint；越界或编码不完整返回 null。 */
    private fun readVarint(b: ByteArray, from: Int, to: Int): LongArray? {
        var v = 0L
        var shift = 0
        var i = from
        while (i < to && shift < 64) {
            val x = b[i++].toInt() and 0xff
            v = v or ((x and 0x7f).toLong() shl shift)
            if (x and 0x80 == 0) {
                return longArrayOf(v, i.toLong())
            }
            shift += 7
        }
        return null
    }
}
