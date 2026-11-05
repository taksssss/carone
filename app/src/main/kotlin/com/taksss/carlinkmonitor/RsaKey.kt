package com.taksss.carlinkmonitor

import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.crypto.Cipher

/**
 * 握手用的临时 RSA 密钥对 —— `0x1806b` / `0x1006c` 这一对的本地半边。
 *
 * 0.8.4 的日志把这条链讲得很清楚：
 * ```
 * RX CMD 0x1006a body=0          ← 手机要公钥
 * TX CMD 0x1806b body=395        ← 我们回 X.509 公钥的 base64（392 字符 + protobuf 头）
 * RX CMD 0x1006c body=347        ← 手机用这把公钥加密内容密钥回给我们
 * TX CMD 0x1806d body=0          ← 我们确认收到
 * RX CMD 0x1006e body=0          ← 手机宣布加密就绪
 * TX CMD 0x18007 body=16 encrypted=true   ← 从这里起内容走 AES/ECB/PKCS5Padding
 * ```
 *
 * **395 与 347 这两个长度本身就是证据**：2048 位 RSA 的 X.509 公钥 base64 是
 * 392 字符（+3 字节 protobuf 头 = 395）；256 字节密文 base64 是 344 字符
 * （+3 字节头 = 347）。所以密钥是 2048 位，填充是 PKCS#1 v1.5，密文用 base64 包装。
 *
 * 也就是说内容加密的密钥是**我们自己生成的**，手机把它加密后传回来 ——
 * 不存在「破解别人密钥」这一步，整条链是标准 RSA 密钥交换。
 */
class RsaKey private constructor(private val pair: KeyPair) {

    /** X.509 公钥的 base64（无换行），正是 0x1806b 的字段 1。 */
    fun publicBase64(): String = Base64.getEncoder().encodeToString(pair.public.encoded)

    fun publicAlgorithm(): String {
        val pub = pair.public
        return pub.algorithm + "/" + pub.format + "/" + (pub as RSAPublicKey).modulus.bitLength()
    }

    /**
     * 解开 0x1006c 里的内容密钥。
     *
     * 对端（CarLife 手机端）用我们的公钥加密一个 AES 密钥，密文按 base64 塞进 protobuf
     * 的字段 1。所以先按 protobuf 取出字段 1 的字符串，再 base64 解码，再 RSA 解密。
     *
     * 同时兼容「字段 1 里直接放原始密文」的情况（长度 256 时按裸密文处理）。
     */
    fun decryptSeed(body: ByteArray?): ByteArray? {
        if (body == null || body.isEmpty()) {
            return null
        }
        var cipher = extractField1(body)
        if (cipher == null || cipher.size != BITS / 8) {
            cipher = body
        }
        return try {
            val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            c.init(Cipher.DECRYPT_MODE, pair.private)
            val plain = c.doFinal(cipher)
            AppLog.i("RSA", "0x1006c decrypted: " + plain.size + "B -> " + hex(plain, 40))
            plain
        } catch (e: Throwable) {
            AppLog.w(
                "RSA", "0x1006c decryption failed (" + e.javaClass.simpleName +
                    "), ciphertext " + cipher.size + "B head " + hex(cipher, 8)
            )
            null
        }
    }

    companion object {
        private const val BITS = 2048

        /** 生成一把 2048 位临时密钥。失败时返回 null（握手会在 0x1006a 处停下并记录原因）。 */
        @JvmStatic
        fun generate(): RsaKey? = try {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(BITS, SecureRandom())
            RsaKey(kpg.generateKeyPair())
        } catch (e: Throwable) {
            AppLog.e("RSA", "Key pair generation failed", e)
            null
        }

        /** 从 protobuf 里取字段 1（wire type 2）；取不到返回 null。 */
        private fun extractField1(body: ByteArray): ByteArray? {
            try {
                var i = 0
                while (i < body.size) {
                    val tag = readVarint(body, i)
                    i += varintLen(tag)
                    val field = (tag ushr 3).toInt()
                    val wire = (tag and 7L).toInt()
                    if (wire == 2) {
                        val len = readVarint(body, i)
                        i += varintLen(len)
                        if (len < 0 || i + len > body.size) {
                            return null
                        }
                        if (field == 1) {
                            val raw = ByteArray(len.toInt())
                            System.arraycopy(body, i, raw, 0, raw.size)
                            return decodeMaybeBase64(raw)
                        }
                        i += len.toInt()
                    } else if (wire == 0) {
                        val v = readVarint(body, i)
                        i += varintLen(v)
                    } else {
                        return null
                    }
                }
            } catch (ignored: Throwable) {
            }
            return null
        }

        /** 字段 1 可能是 base64 文本，也可能是裸密文，两种都试。 */
        private fun decodeMaybeBase64(raw: ByteArray): ByteArray {
            if (raw.size == BITS / 8) {
                return raw
            }
            return try {
                Base64.getDecoder().decode(String(raw, StandardCharsets.US_ASCII).trim())
            } catch (e: Throwable) {
                raw
            }
        }

        private fun readVarint(b: ByteArray, off: Int): Long {
            var v = 0L
            var shift = 0
            var i = off
            while (i < b.size && shift < 64) {
                val x = b[i].toInt() and 0xff
                v = v or ((x and 0x7f).toLong() shl shift)
                if ((x and 0x80) == 0) {
                    return v
                }
                shift += 7
                i++
            }
            return v
        }

        private fun varintLen(v0: Long): Int {
            var v = v0
            var n = 1
            while ((v and 0x7fL.inv()) != 0L) {
                v = v ushr 7
                n++
            }
            return n
        }

        private fun hex(b: ByteArray, n: Int): String {
            val sb = StringBuilder()
            for (i in 0 until minOf(n, b.size)) {
                sb.append(String.format("%02x", b[i].toInt() and 0xff))
            }
            return sb.toString()
        }
    }
}
