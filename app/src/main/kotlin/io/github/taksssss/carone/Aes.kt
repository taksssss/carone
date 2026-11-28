package io.github.taksssss.carone

import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * CMD 内容加密：AES/ECB/PKCS5Padding，密钥 16/24/32 字节。
 * 自 0x1806e（MD_ENCRYPT_READY）起生效，加密作用于整个 body。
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
        // 密钥可能包装成 ASCII hex 或 base64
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
        // 兜底：取前 16 字节（如 384 字节的 SRP 共享密钥）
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

    /** NoPadding 整块解密：媒体流可能按 16 字节硬切，认能解出 H.264 起始码的结果。 */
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
