package com.taksssss.carone

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极简 protobuf 编码器（只够 CMD 通道用）。
 * 0x18052（98386 HU_FEATURE_CONFIG）= FeatureConfig{count=1, entries=2}，Entry{key=1(string), value=2(uint32)}。
 * 建链至少发 CONTENT_ENCRYPTION=1；本应用另带 DISABLE_RESOLUTION_OPTION=1（关掉引擎分辨率分档）。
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

    /** 默认能力集：只声明内容加密。 */
    @JvmStatic
    fun defaultCapability(): ByteArray = capability(1)

    /**
     * 握手用完整特征配置：CONTENT_ENCRYPTION=1（RSA/AES 链路必须声明）+ DISABLE_RESOLUTION_OPTION=1。
     * 后者让引擎用给的 宽×高 直接编码，不再按宽度把 0x18007 报的尺寸分档（否则 2768 会被压成 1920×1080）。
     * 只加这两项；CONNECT_TYPE / I_FRAME_INTERVAL 与分辨率无关，歌词支持与本应用无关。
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
     * @param flag 1 = 内容加密，0 = 明文
     */
    @JvmStatic
    fun capability(flag: Int): ByteArray {
        val m = LinkedHashMap<String, Int>()
        m["CONTENT_ENCRYPTION"] = flag
        // 首字段是能力条目数。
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
     * 0x18028 模块控制：{1:条数, 2:重复{1:模块号, 2:状态}}，全部置 [on]。
     * 回应 0x10026（MD 模块状态表），字段顺序一致，可用同一解析器读回核对。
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

    /** 0x30005 MEDIA_SEEK_TO：{1:进度毫秒}，与 0x10036 的 progressBar 同字段。 */
    @JvmStatic
    fun mediaSeek(ms: Int): ByteArray {
        val out = ByteArrayOutputStream(6)
        writeVarint(out, tag(1, 0).toLong())
        writeVarint(out, ms.coerceAtLeast(0).toLong())
        return out.toByteArray()
    }

    /**
     * 视频格式：08 <w> 10 <h> 18 <fps>（三个 uint32，均须 > 0）。
     * 对应 o0.j(int,int,int)，是 0x10008（VIDEO_INIT_DONE）唯一必需的载荷。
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
     * 0x18007 的载荷 CarlifeVideoEncoderInfo：1 宽 / 2 高 / 3 帧率 / 4~7 安全区 / 8 安全区外画 UI / 9 needAdapterScreen。
     * 默认只发前三个；第 9 位固定关闭——打开后引擎按自己那档渲染，触点坐标系跟着变，导致触控整块失效。
     * 安全区（4~7）拿不到真值，不写。
     */
    @JvmStatic
    fun videoEncoderInit(width: Int, height: Int, fps: Int): ByteArray =
        videoEncoderInit(width, height, fps, false)

    /**
     * @param adapterScreen 第 9 个字段 needAdapterScreen；固定 false（true 会让触控失效，因为坐标系变成引擎自己那档）。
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
     * 0x18001 开场包：载荷 08 04 10 00（protocolVersion=4, flag=0），握手必须先发这一包。
     * 发出后 100ms 内对端吐 0x10002 / 0x1001b / 0x10018 / 0x10004。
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

    /** 0x1804a 手机证明校验结果：单 bool 字段，true → 08 01。 */
    @JvmStatic
    fun boolField(field: Int, value: Boolean): ByteArray {
        val out = ByteArrayOutputStream(2)
        writeVarint(out, tag(field, 0).toLong())
        writeVarint(out, if (value) 1L else 0L)
        return out.toByteArray()
    }

    /**
     * 0x18003 车机设备信息，字段来自随 APK 的 CarlifeDeviceInfoProto.proto：
     * 1 os / 4 brand / 5 cpu_abi / 9 fingerprint / 13 manufacturer / 14 model / 19 release / 20 sdk / 21 sdk_int / 24 carlifeversion。
     * 24 必须发（否则手机端判不出能力，回 0x1004b {1:0} 并在 11 秒后关通道）；只发非空且有意义的字段。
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
     * 0x18003 车机元信息：k4$f.c() 写 1 / 4 / 14 / 20 四个字符串字段（14、20 的 tag 占两字节）。
     * 对端只要求非空且长度 ≤ 1024，不校验归属。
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
     * 0x18027 通道 + 统计信息：1 cuid / 2 versionName / 3 versionCode / 4 channel / 5 connectCount / 6 connectSuccessCount / 7 connectTime。
     * field 4 是车机渠道号（形如 20011100）：参与授权判定，只放行匹配 2\d{7} 且不等于 20000000 的值。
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
     * 0x18048 MD_INFO 应答，必须是 38 字节：`"2.0;" + 32 位小写 hex`（16 字节随机数）。
     * 这是车机侧的一次性 nonce，MD 验签要用；空包会让对端发 0x10026（7 条通道 status=0）后干等。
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
     * 同一条 0x18048 的另一种 randomValue：真 CarLife 认这个 —— "2.0;" + yyyy-MM-dd-HH-mm-ss（整包 25 字节）。
     * 手机端从里面解出 connectTime 参与 mdInfoAuthen；给 hex 会解析不出时间，回 0x1004b {1:0} 并在十几秒后断开。
     * Car+（com.oplus.ocar）那条链路接受 38 字节 hex 版本，两种都留着由调用方按连接模式挑。
     */
    @JvmStatic
    fun newAuthRandom(now: Long = System.currentTimeMillis()): String {
        val f = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US)
        return "2.0;" + f.format(Date(now))
    }

    /** 0x1806b 我方 RSA 公钥：X.509 公钥的 base64（2048 位 → 整包 395 字节）。 */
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

    /** 单个 uint32 字段的载荷，供只有一个整数的通知类消息用。 */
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
     * 把 protobuf 按字段转成一行可读文本（排障用，不参与协议）：{} 确定按 message 解，() 是尝试一层。
     * @param limit 最多输出多少字符，避免刷屏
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
            // tag 本身是 varint：字段号 ≥ 16 占两字节，按单字节读会让 0x18003 的 field 20 整段错位。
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
                        // 不像文本：试着按嵌套 message 解一层，解不出来就打字节数。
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

    /** 能当文本读就返回字符串，否则 null；必须按 UTF-8 解码（逐字节 toChar 会得到乱码）。 */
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
