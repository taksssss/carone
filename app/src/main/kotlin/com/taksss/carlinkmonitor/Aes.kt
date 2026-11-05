package com.taksss.carlinkmonitor

import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * CMD 内容加密 —— 0.8.4 日志原文：
 * `Local AES provider=BC; explicit AES/ECB/PKCS5Padding; actual peer READY still required`。
 *
 * 时序上，加密只在 `0x1806e`（MD_ENCRYPT_READY）之后生效：
 * ```
 * RX 0x1006c  ← 手机用我们 0x1806b 的公钥加密好的内容密钥
 * TX 0x1806d  ← 确认（明文）
 * RX 0x1006e  ← 手机宣布加密就绪
 * TX 0x18007  ← 从这里起 encrypted=true
 * ```
 * 日志里 `0x18007 body=16 encrypted=true`、`0x18009 body=0 encrypted=true`，
 * 说明加密作用在**整个 body**上（16 字节的 AES 密文 = 明文经 PKCS#5 填充后的整块）。
 *
 * 密钥必须是 16 / 24 / 32 字节。手机侧传来的可能带包装（base64 或 protobuf 字段），
 * 所以这里同时提供「按长度挑选」的入口。
 */
object Aes {

    private const val TRANSFORM = "AES/ECB/PKCS5Padding"

    /** 从解出来的明文里挑出合法的 AES 密钥长度；挑不到返回 null。 */
    @JvmStatic
    fun normalizeKey(raw: ByteArray?): ByteArray? {
        if (raw == null) {
            return null
        }
        if (raw.size == 16 || raw.size == 24 || raw.size == 32) {
            return raw
        }
        // 有些实现会把密钥写成 ASCII hex 或 base64，先试解码
        val s = String(raw, StandardCharsets.US_ASCII).trim()
        if (s.matches(Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{48}|[0-9a-fA-F]{64}"))) {
            return hexToBytes(s)
        }
        try {
            val b = Base64.getDecoder().decode(s)
            if (b.size == 16 || b.size == 24 || b.size == 32) {
                return b
            }
        } catch (ignored: Throwable) {
        }
        // 兜底：取前 16 字节（长度 384 的 SRP 共享密钥之类会走到这里）
        if (raw.size >= 16) {
            val k = ByteArray(16)
            System.arraycopy(raw, 0, k, 0, 16)
            AppLog.w("AES", "Key is " + raw.size + "B (not a standard length), using the first 16 bytes")
            return k
        }
        return null
    }

    @JvmStatic
    fun encrypt(key: ByteArray?, plain: ByteArray?): ByteArray? {
        if (key == null) {
            return plain
        }
        return try {
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            c.doFinal(plain ?: ByteArray(0))
        } catch (e: Throwable) {
            AppLog.e("AES", "Encryption failed", e)
            plain
        }
    }

    @JvmStatic
    fun decrypt(key: ByteArray?, cipher: ByteArray?): ByteArray? {
        if (key == null) {
            return cipher
        }
        return try {
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            c.doFinal(cipher ?: ByteArray(0))
        } catch (e: Throwable) {
            cipher
        }
    }

    /**
     * 不去填充的整块解密。
     *
     * 媒体流（VIDEO/MEDIA）和 CMD 不一定用同一套填充：如果发送端用 NoPadding
     * 按 16 字节块硬切，而我们按 PKCS5 解，末尾块会因 padding 非法整个抛异常。
     * 两条都试一遍，谁解出 H.264 起始码就认谁。
     */
    @JvmStatic
    fun decryptRaw(key: ByteArray?, cipher: ByteArray?): ByteArray? {
        if (key == null || cipher == null || cipher.isEmpty() || cipher.size % 16 != 0) {
            return null
        }
        return try {
            val c = Cipher.getInstance("AES/ECB/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            c.doFinal(cipher)
        } catch (e: Throwable) {
            null
        }
    }

    private fun hexToBytes(s: String): ByteArray {
        val b = ByteArray(s.length / 2)
        for (i in b.indices) {
            b[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return b
    }
}
