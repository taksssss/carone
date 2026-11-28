package io.github.taksssss.carone

/**
 * 极简 STUN（RFC 5389）binding 报文编解码，纯逻辑可自测。
 * 回车机的 NAT 映射地址（XOR-MAPPED-ADDRESS）作为 srflx 候选，打通跨网段 WebRTC。
 * 只实现 binding，不处理鉴权 / CHANGE-REQUEST / 其他属性。
 */
object Stun {

    /** RFC 5389 magic cookie，固定值。 */
    const val MAGIC = 0x2112A442

    /** Binding request 的 type（网络序两个字节）。 */
    const val TYPE_BINDING_REQUEST = 0x0001

    /** Binding success response 的 type。 */
    const val TYPE_BINDING_SUCCESS = 0x0101

    /** XOR-MAPPED-ADDRESS 属性 type。 */
    const val ATTR_XOR_MAPPED = 0x0020

    /** 报文头 20 字节：type2 + length2 + cookie4 + transaction-id12。 */
    const val HEADER_SIZE = 20

    /** 是否是一条 binding request：长度够、type 对、magic cookie 对。 */
    @JvmStatic
    fun isBindingRequest(data: ByteArray?): Boolean {
        if (data == null || data.size < HEADER_SIZE) {
            return false
        }
        val type = ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
        if (type != TYPE_BINDING_REQUEST) {
            return false
        }
        return magicAt(data)
    }

    /** 校验 magic cookie 是否在偏移 4。 */
    @JvmStatic
    fun magicAt(data: ByteArray): Boolean {
        if (data.size < 8) {
            return false
        }
        return (data[4].toInt() and 0xff) == 0x21
                && (data[5].toInt() and 0xff) == 0x12
                && (data[6].toInt() and 0xff) == 0xa4
                && (data[7].toInt() and 0xff) == 0x42
    }

    /** 4 字节 IPv4（InetAddress.address，可能是负数 byte）转成无符号 Int。 */
    @JvmStatic
    fun ipv4ToInt(bytes: ByteArray): Int {
        if (bytes.size < 4) {
            return 0
        }
        var v = (bytes[0].toInt() and 0xff) shl 24
        v = v or ((bytes[1].toInt() and 0xff) shl 16)
        v = v or ((bytes[2].toInt() and 0xff) shl 8)
        v = v or (bytes[3].toInt() and 0xff)
        return v
    }

    /** XOR-MAPPED-ADDRESS 的 value（8 字节）：端口与 magic 高 16 位异或，地址与整个 magic 异或。 */
    @JvmStatic
    fun xorMappedValue(ip: Int, port: Int): ByteArray {
        val xport = (port and 0xffff) xor (MAGIC ushr 16)
        val xaddr = ip xor MAGIC
        return byteArrayOf(
            0x00, 0x01, // reserved, family=IPv4
            ((xport shr 8) and 0xff).toByte(),
            (xport and 0xff).toByte(),
            ((xaddr shr 24) and 0xff).toByte(),
            ((xaddr shr 16) and 0xff).toByte(),
            ((xaddr shr 8) and 0xff).toByte(),
            (xaddr and 0xff).toByte()
        )
    }

    /** 由 request 生成 success response：回显 transaction-id + XOR-MAPPED-ADDRESS；非法请求返回 null。 */
    @JvmStatic
    fun bindingResponse(request: ByteArray?, ip: Int, port: Int): ByteArray? {
        if (!isBindingRequest(request)) {
            return null
        }
        val src = request ?: return null
        val value = xorMappedValue(ip, port)
        val out = ByteArray(HEADER_SIZE + 4 + value.size)
        out[0] = ((TYPE_BINDING_SUCCESS shr 8) and 0xff).toByte()
        out[1] = (TYPE_BINDING_SUCCESS and 0xff).toByte()
        val attrLen = 4 + value.size
        out[2] = ((attrLen shr 8) and 0xff).toByte()
        out[3] = (attrLen and 0xff).toByte()
        out[4] = 0x21
        out[5] = 0x12
        out[6] = 0xa4.toByte()
        out[7] = 0x42
        // transaction-id 原样回显（偏移 8..19）
        System.arraycopy(src, 8, out, 8, 12)
        // XOR-MAPPED-ADDRESS 属性头（偏移 20..23）+ value
        out[20] = 0x00
        out[21] = 0x20
        out[22] = ((value.size shr 8) and 0xff).toByte()
        out[23] = (value.size and 0xff).toByte()
        System.arraycopy(value, 0, out, 24, value.size)
        return out
    }
}
