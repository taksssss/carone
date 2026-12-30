package com.taksssss.carone

import java.math.BigInteger
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.Base64

/**
 * ACME 需要的 JOSE / PKCS#10 原语，移植自 OpenXPlay-Relay（AGPL-3.0）。
 *
 * 原版用 BouncyCastle 处理 ASN.1；CarOne 无第三方依赖，改为手写最小 DER 编解码：
 * 只需要 INTEGER / BIT STRING / SEQUENCE / SET / OID / OCTET STRING 几种基本类型，
 * 签名与密钥生成仍用平台 java.security（SHA256withECDSA / EC secp256r1）。
 */
internal object AcmeCrypto {

    fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64Url(text: String): String = base64Url(text.toByteArray(Charsets.UTF_8))

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** 大端定长 [size] 字节：去掉符号字节，短值左侧补零。 */
    fun unsigned(value: BigInteger, size: Int = 32): ByteArray {
        val bytes = value.toByteArray()
        val start = bytes.indexOfFirst { it != 0.toByte() }.let { if (it < 0) bytes.size else it }
        val significant = bytes.copyOfRange(start, bytes.size)
        require(significant.size <= size) { "Value does not fit" }
        return ByteArray(size - significant.size) + significant
    }

    /** RFC 7638 成员顺序固定、无空白，正是 thumbprint 的输入。 */
    fun jwk(key: ECPublicKey): String {
        val x = base64Url(unsigned(key.w.affineX))
        val y = base64Url(unsigned(key.w.affineY))
        return """{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}"""
    }

    fun thumbprint(key: ECPublicKey): String =
        base64Url(sha256(jwk(key).toByteArray(Charsets.US_ASCII)))

    fun keyAuthorization(token: String, key: ECPublicKey): String = "$token.${thumbprint(key)}"

    /** dns-01 TXT 值：base64url(SHA-256(key authorization))。 */
    fun dnsValue(keyAuthorization: String): String =
        base64Url(sha256(keyAuthorization.toByteArray(Charsets.US_ASCII)))

    /** ES256 的 JWS 签名是裸 r‖s（64B），平台给的是 DER，这里转换。 */
    fun es256(key: PrivateKey, data: ByteArray): ByteArray {
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(key); update(data); sign()
        }
        return rawSignature(der)
    }

    /** DER SEQUENCE{INTEGER r, INTEGER s} → 两个 32 字节拼起来。 */
    fun rawSignature(der: ByteArray): ByteArray {
        val reader = DerReader(der).sequence()
        val r = reader.integer()
        val s = reader.integer()
        require(!reader.hasRemaining()) { "Not an ECDSA signature" }
        return unsigned(r, 32) + unsigned(s, 32)
    }

    /**
     * PKCS#10 CSR：只把域名放进 SAN dNSName，SHA256withECDSA 签名。
     *
     * CertificationRequestInfo ::= SEQUENCE {
     *   version INTEGER (0), subject Name, subjectPKInfo SubjectPublicKeyInfo,
     *   attributes [0] IMPLICIT SET OF Attribute }
     * CertificationRequest ::= SEQUENCE { cri, sigAlg, signature BIT STRING }
     */
    fun csr(name: String, pair: KeyPair): ByteArray {
        // SAN ::= SEQUENCE { GeneralName dNSName [2] IA5String }
        val san = derSequence(derTag(0x82, name.toByteArray(Charsets.US_ASCII)))
        // Extension ::= SEQUENCE { extnId OID, critical BOOLEAN DEFAULT FALSE, extnValue OCTET STRING }
        val extension = derSequence(
            oid(2, 5, 29, 17),                       // subjectAlternativeName
            derOctetString(san)
        )
        // extensionRequest 的 AttributeValue 是 Extensions（SEQUENCE OF Extension），
        // 必须套这一层：SET { SEQUENCE { SEQUENCE { OID, OCTET STRING } } }。
        // 少了外层 SEQUENCE 时 Go 的 x509 解析会在 SET 里读到 OID 标签，
        // 报 "asn1: structure error: sequence tag mismatch"（Let's Encrypt 拒签）。
        val extensions = derSequence(extension)
        // Attribute ::= SEQUENCE { type OID, values SET OF }
        val attribute = derSequence(
            oid(1, 2, 840, 113549, 1, 9, 14),        // extensionRequest
            derSet(extensions)
        )
        // [0] IMPLICIT SET OF Attribute —— 把 SET 的标签 0x31 换成 0xA0。
        val attributes = derSet(attribute).copyOf().also { it[0] = 0xA0.toByte() }
        // CN 最长 64；超长域名只靠 SAN 识别（空 subject）。
        val subject = if (name.length <= 64) derSequence(
            derSet(derSequence(oid(2, 5, 4, 3), derUtf8(name)))
        ) else derSequence()
        val info = derSequence(
            derInteger(BigInteger.ZERO),
            subject,
            pair.public.encoded,                     // SubjectPublicKeyInfo 已是完整 DER
            attributes
        )
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private); update(info); sign()
        }
        // ecdsa-with-SHA256 的 OID 1.2.840.10045.4.3.2
        val alg = derSequence(oid(1, 2, 840, 10045, 4, 3, 2))
        return derSequence(info, alg, derBitString(signature))
    }

    /** RFC 9773 证书标识：base64url(AKI keyIdentifier) "." base64url(serial)。 */
    fun certId(certificate: X509Certificate): String? {
        val extension = certificate.getExtensionValue("2.5.29.35") ?: return null  // authorityKeyIdentifier
        val octets = try {
            val wrapper = DerReader(extension)
            wrapper.octetString()
        } catch (_: Throwable) { return null }
        val keyId = try {
            val seq = DerReader(octets).sequence()
            // KeyIdentifier 是 [0] IMPLICIT OCTET STRING（0x80）
            var found: ByteArray? = null
            while (seq.hasRemaining()) {
                val tlv = seq.tlv(0x80)
                if (tlv != null) { found = tlv; break }
                seq.skipAny()
            }
            found
        } catch (_: Throwable) { null } ?: return null
        return base64Url(keyId) + "." + base64Url(certificate.serialNumber.toByteArray())
    }

    /** PEM 证书链解析（可能多张）。 */
    fun parseChain(pem: String): List<X509Certificate> =
        CertificateFactory.getInstance("X.509")
            .generateCertificates(pem.byteInputStream(Charsets.US_ASCII))
            .filterIsInstance<X509Certificate>()

    /** name 是否在证书的 dNSName SAN 里。 */
    fun covers(certificate: X509Certificate, name: String): Boolean =
        certificate.subjectAlternativeNames.orEmpty().any {
            it.getOrNull(0) == 2 && (it.getOrNull(1) as? String).equals(name, true)
        }

    // ---------------- 最小 DER 编解码 ----------------

    private fun der(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLength(content.size) + content

    private fun derLength(size: Int): ByteArray = when {
        size < 128 -> byteArrayOf(size.toByte())
        size <= 255 -> byteArrayOf(0x81.toByte(), size.toByte())
        else -> byteArrayOf(0x82.toByte(), (size shr 8).toByte(), size.toByte())
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray = der(0x30, parts.concat())
    private fun derSet(vararg parts: ByteArray): ByteArray = der(0x31, parts.concat())
    private fun derTag(tag: Int, content: ByteArray): ByteArray = der(tag, content)
    private fun derOctetString(content: ByteArray): ByteArray = der(0x04, content)
    private fun derBitString(content: ByteArray): ByteArray = der(0x03, byteArrayOf(0) + content)
    private fun derUtf8(text: String): ByteArray = der(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derInteger(value: BigInteger): ByteArray {
        var bytes = value.toByteArray()
        // INTEGER 必须是最小补码；正数最高位为 1 时前面补 0。
        if (bytes.size > 1 && bytes[0] == 0.toByte() &&
            (bytes[1].toInt() and 0x80) == 0) {
            bytes = bytes.copyOfRange(1, bytes.size)
        }
        return der(0x02, bytes)
    }

    private fun oid(vararg arcs: Int): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        // 前两弧合成一个字节：40*first + second
        fun base128(value: Int) {
            val stack = ArrayDeque<Int>()
            var v = value
            stack.addFirst(v and 0x7F)
            v = v ushr 7
            while (v > 0) { stack.addFirst((v and 0x7F) or 0x80); v = v ushr 7 }
            while (stack.isNotEmpty()) body.write(stack.removeFirst())
        }
        base128(40 * arcs[0] + arcs[1])
        for (i in 2 until arcs.size) base128(arcs[i])
        return der(0x06, body.toByteArray())
    }

    private fun Array<out ByteArray>.concat(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (part in this) out.write(part)
        return out.toByteArray()
    }

    /** DER 读取器：只实现 ACME 需要的几种标签。 */
    private class DerReader(private val bytes: ByteArray) {
        private var at = 0
        fun hasRemaining(): Boolean = at < bytes.size

        fun skipAny() {
            if (!hasRemaining()) throw IndexOutOfBoundsException()
            at += 1
            val len = length()
            at += len
            if (at > bytes.size) throw IndexOutOfBoundsException()
        }

        fun tlv(expectedTag: Int): ByteArray? {
            if (!hasRemaining()) return null
            val tag = bytes[at].toInt() and 0xFF
            if (tag != expectedTag) return null
            at += 1
            val len = length()
            val start = at
            at += len
            if (at > bytes.size) throw IndexOutOfBoundsException()
            return bytes.copyOfRange(start, at)
        }

        fun sequence(): DerReader = DerReader(tlv(0x30) ?: throw IllegalArgumentException("no SEQUENCE"))
        fun integer(): BigInteger = BigInteger(tlv(0x02) ?: throw IllegalArgumentException("no INTEGER"))
        fun octetString(): ByteArray = tlv(0x04) ?: throw IllegalArgumentException("no OCTET STRING")

        private fun length(): Int {
            val first = bytes[at].toInt() and 0xFF
            at += 1
            return when {
                first < 128 -> first
                first == 0x81 -> { val v = bytes[at].toInt() and 0xFF; at += 1; v }
                first == 0x82 -> {
                    val v = ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
                    at += 2; v
                }
                else -> throw IllegalArgumentException("unsupported DER length")
            }
        }
    }
}
