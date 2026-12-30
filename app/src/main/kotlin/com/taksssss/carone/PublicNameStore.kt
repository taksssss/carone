package com.taksssss.carone

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.EncryptedPrivateKeyInfo
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.PBEParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.security.MessageDigest

/**
 * 可信 HTTPS 的私有存储：配置、Token、ACME 账号密钥、签发/导入的证书。
 *
 * 全部放在 no_backup/public-name/（不进备份、不进 SharedPreferences），
 * Token 永不出现在日志或界面回显里。文件写入用 0600 尽力保护。
 */
internal class PublicNameStore(private val baseDir: File) {
    private val dir: File = File(baseDir, "public-name")

    init {
        runCatching {
            if (!dir.isDirectory) dir.mkdirs()
        }
    }

    private fun file(name: String): File = File(dir, name)

    @Synchronized
    fun config(): PublicNameConfig? {
        val bytes = read(CONFIG, PublicNameFile.MAX_BYTES) ?: return null
        return try {
            (PublicNameFile.parse(bytes, partial = true) as? ConfigParse.Valid)?.config
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun save(config: PublicNameConfig) {
        write(CONFIG, PublicNameFile.encode(config))
    }

    @Synchronized
    fun remove() {
        for (name in listOf(CONFIG, ACCOUNT_KEY, ACCOUNT_PUBLIC, ACCOUNT, RECORD,
            CERT_CHAIN, CERT_KEY, OWN_CERT_CHAIN, OWN_CERT_KEY, REGISTERED)) {
            runCatching { file(name).delete() }
        }
        // 分服务商证书各一份，删除时一并清掉。
        for (key in listOf("duckdns", "dynv6")) {
            runCatching { file(certChainFile(key)).delete() }
            runCatching { file(certKeyFile(key)).delete() }
        }
    }

    /** ACME 账号密钥：首次生成并落盘，后续复用；没有配置时返回 null。 */
    @Synchronized
    fun accountKey(): KeyPair? {
        if (config() == null) return null
        val privateBytes = read(ACCOUNT_KEY, 4096)
        val publicBytes = read(ACCOUNT_PUBLIC, 4096)
        if (privateBytes != null && publicBytes != null) {
            try {
                val factory = KeyFactory.getInstance("EC")
                return KeyPair(
                    factory.generatePublic(X509EncodedKeySpec(publicBytes)),
                    factory.generatePrivate(PKCS8EncodedKeySpec(privateBytes))
                )
            } catch (_: Throwable) {
                // 损坏就重新生成并重新注册账号。
            } finally {
                privateBytes.fill(0)
            }
        }
        val pair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        write(ACCOUNT_KEY, pair.private.encoded)
        write(ACCOUNT_PUBLIC, pair.public.encoded)
        runCatching { file(ACCOUNT).delete() }
        return pair
    }

    @Synchronized
    fun accountUrl(directory: String): String? {
        val bytes = read(ACCOUNT, 4096) ?: return null
        return runCatching {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            if (json.optString("directory") == directory) json.optString("url").takeIf { it.isNotEmpty() }
            else null
        }.getOrNull()
    }

    @Synchronized
    fun saveAccountUrl(directory: String, url: String) {
        write(
            ACCOUNT,
            JSONObject().put("directory", directory).put("url", url).toString().toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * 当前配置服务商的免费域名证书。按服务商分文件保存，切换 DuckDNS/dynv6 时各用各家证书，
     * 不互相覆盖，减少来回切换时重新申请；旧版只有一份 cert.der 时兼容读回。
     */
    @Synchronized
    fun certificate(): Pair<List<X509Certificate>, PrivateKey>? {
        val key = PublicNamePolicy.certKey(config()?.provider)
        val pair = readCertFrom(certChainFile(key), certKeyFile(key))
        if (pair != null) return pair
        // 迁移兜底：旧版通用证书还没迁到分文件时，认它（下次 saveCertificate 会写到分文件）。
        return if (key != "default") readCertFrom(CERT_CHAIN, CERT_KEY) else null
    }

    /** 指定服务商的证书（供自测/迁移判断）。 */
    @Synchronized
    fun certificateOf(provider: DnsProviderId?): Pair<List<X509Certificate>, PrivateKey>? =
        readCertFrom(certChainFile(PublicNamePolicy.certKey(provider)),
            certKeyFile(PublicNamePolicy.certKey(provider)))

    @Synchronized
    fun saveCertificate(chain: List<X509Certificate>, key: PrivateKey) {
        val ck = PublicNamePolicy.certKey(config()?.provider)
        saveCertTo(certChainFile(ck), certKeyFile(ck), chain, key)
    }

    private fun certChainFile(key: String): String = if (key == "default") CERT_CHAIN else "cert-$key.der"
    private fun certKeyFile(key: String): String = if (key == "default") CERT_KEY else "cert-$key.key"

    /** 上次成功登记的域名指向 IP 与时间；IP 没变就不重复登记。 */
    @Synchronized
    fun lastRegistered(): Pair<String, Long> {
        val bytes = read(REGISTERED, 4096) ?: return "" to 0L
        return try {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            json.optString("ip", "") to json.optLong("at", 0L)
        } catch (_: Throwable) {
            "" to 0L
        }
    }

    @Synchronized
    fun saveRegistered(ip: String, at: Long) {
        write(REGISTERED,
            JSONObject().put("ip", ip).put("at", at).toString().toByteArray(Charsets.UTF_8))
    }

    private fun saveCertTo(chainFile: String, keyFile: String,
                           chain: List<X509Certificate>, key: PrivateKey) {
        val out = java.io.ByteArrayOutputStream()
        chain.forEach { out.write(it.encoded) }
        write(chainFile, out.toByteArray())
        write(keyFile, key.encoded)   // PKCS#8
    }

    /**
     * 自有域名的证书（用户自行上传）与免费域名的证书（ACME 在线申请）完全分开：
     * 各读各的文件，不互相覆盖，切换证书来源时不会串。
     */
    @Synchronized
    fun ownCertificate(): Pair<List<X509Certificate>, PrivateKey>? =
        readCertFrom(OWN_CERT_CHAIN, OWN_CERT_KEY)

    @Synchronized
    fun saveOwnCertificate(chain: List<X509Certificate>, key: PrivateKey) {
        saveCertTo(OWN_CERT_CHAIN, OWN_CERT_KEY, chain, key)
    }

    private fun readCertFrom(chainFile: String, keyFile: String): Pair<List<X509Certificate>, PrivateKey>? {
        val chainBytes = read(chainFile, 256 * 1024) ?: return null
        val keyBytes = read(keyFile, 64 * 1024) ?: return null
        return try {
            val chain = CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(chainBytes)).filterIsInstance<X509Certificate>()
            val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            if (chain.isEmpty()) null else chain to key
        } catch (_: Throwable) {
            try {
                val chain = CertificateFactory.getInstance("X.509")
                    .generateCertificates(ByteArrayInputStream(chainBytes)).filterIsInstance<X509Certificate>()
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                if (chain.isEmpty()) null else chain to key
            } catch (_: Throwable) {
                null
            }
        } finally {
            chainBytes.fill(0)
            keyBytes.fill(0)
        }
    }

    /** 导入 PEM：证书链 + 私钥。[password] 为空表示私钥未加密。 */
    @Synchronized
    fun importPem(certPem: String, keyPem: String, password: String = ""): Boolean {
        return try {
            val chain = CertificateFactory.getInstance("X.509")
                .generateCertificates(certPem.byteInputStream(Charsets.US_ASCII))
                .filterIsInstance<X509Certificate>()
            if (chain.isEmpty()) return false
            val key = parsePrivateKey(keyPem, password) ?: return false
            // 导入的 PEM 是自有域名的证书，存独立文件，不覆盖 ACME 申请的证书。
            saveOwnCertificate(chain, key)
            true
        } catch (t: Throwable) {
            AppLog.w("HTTPS", "Import PEM failed: " + t.javaClass.simpleName)
            false
        }
    }

    /**
     * 解析私钥 PEM。支持：未加密 PKCS#8 / EC / RSA PRIVATE KEY，
     * 以及带口令的 PKCS#8（ENCRYPTED PRIVATE KEY）和 OpenSSL 传统加密（DEK-Info）。
     */
    private fun parsePrivateKey(pem: String, password: String): PrivateKey? {
        // 加密分支解密后直接是 DER；未加密分支才做 base64 解码。
        val der: ByteArray = when {
            pem.contains("-----BEGIN ENCRYPTED PRIVATE KEY-----") -> {
                if (password.isEmpty()) return null
                decryptPkcs8(pem, password) ?: return null
            }
            pem.contains("Proc-Type: 4,ENCRYPTED") || pem.contains("DEK-Info:") -> {
                if (password.isEmpty()) return null
                decryptOpenSsl(pem, password) ?: return null
            }
            else -> {
                val cleaned = pem.replace(Regex("-----BEGIN [A-Z ]+PRIVATE KEY-----"), "")
                    .replace(Regex("-----END [A-Z ]+PRIVATE KEY-----"), "")
                    .replace(Regex("-----[A-Z ]+-----\\s*"), "")
                    .replace(Regex("\\s"), "")
                Base64.getDecoder().decode(cleaned)
            }
        }
        return runCatching { KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) }
            .getOrNull()
            ?: runCatching { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)) }
                .getOrNull()
            // OpenSSL 传统加密解出来的是 PKCS#1 DER，包一层 PKCS#8 再试。
            ?: runCatching {
                val pkcs1 = wrapPkcs1AsPkcs8(der)
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs1))
            }.getOrNull()
    }

    /** 把 PKCS#1 RSA DER 包成 PKCS#8 PrivateKeyInfo。 */
    private fun wrapPkcs1AsPkcs8(pkcs1: ByteArray): ByteArray {
        // AlgorithmIdentifier: SEQUENCE { OID rsaEncryption, NULL }
        val alg = byteArrayOf(
            0x30.toByte(), 0x0d.toByte(),
            0x06.toByte(), 0x09.toByte(), 0x2a.toByte(), 0x86.toByte(), 0x48.toByte(),
            0x86.toByte(), 0xf7.toByte(), 0x0d.toByte(), 0x01.toByte(), 0x01.toByte(), 0x01.toByte(),
            0x05.toByte(), 0x00.toByte()
        )
        val version = byteArrayOf(0x02.toByte(), 0x01.toByte(), 0x00.toByte())
        val inner = byteArrayOf(0x04.toByte()) + derLen(pkcs1.size) + pkcs1
        val body = version + alg + inner
        return byteArrayOf(0x30.toByte()) + derLen(body.size) + body
    }

    private fun derLen(n: Int): ByteArray {
        if (n < 0x80) return byteArrayOf(n.toByte())
        val bytes = ArrayList<Byte>()
        var v = n
        while (v > 0) {
            bytes.add(0, (v and 0xff).toByte())
            v = v shr 8
        }
        return byteArrayOf((0x80 or bytes.size).toByte()) + bytes.toByteArray()
    }

    /** PKCS#8 加密私钥（BEGIN ENCRYPTED PRIVATE KEY），口令用 PBE 派生。 */
    private fun decryptPkcs8(pem: String, password: String): ByteArray? {
        val body = pem.substringAfter("-----BEGIN ENCRYPTED PRIVATE KEY-----")
            .substringBefore("-----END ENCRYPTED PRIVATE KEY-----")
            .replace(Regex("\\s"), "")
        val der = Base64.getDecoder().decode(body)
        val info = EncryptedPrivateKeyInfo(der)
        val cipher = Cipher.getInstance(info.algName)
        // salt / 迭代次数在 algParameters 里（PBES2 等），从 PBEParameterSpec 取。
        val pbe = info.algParameters?.getParameterSpec(PBEParameterSpec::class.java)
        val pwd = if (pbe != null) {
            PBEKeySpec(password.toCharArray(), pbe.salt, pbe.iterationCount)
        } else {
            // 少数字段直接内嵌在算法参数里时，用空盐兜底试一次。
            PBEKeySpec(password.toCharArray())
        }
        val secret = SecretKeyFactory.getInstance(info.algName).generateSecret(pwd)
        cipher.init(Cipher.DECRYPT_MODE, secret, info.algParameters)
        return cipher.doFinal(info.encryptedData)
    }

    /**
     * OpenSSL 传统加密私钥：DEK-Info 指明算法与 IV。不同 openssl 版本的口令派生不一样
     * （1.x 用 EVP_BytesToKey(MD5)，3.x 可能是 PBKDF2），逐个尝试，用 DER 的 SEQUENCE
     * 首字节校验成功。
     */
    private fun decryptOpenSsl(pem: String, password: String): ByteArray? {
        val dek = Regex("DEK-Info:\\s*([^,\\r\\n]+),([0-9A-Fa-f]+)").find(pem) ?: return null
        val (cipherName, ivHex) = dek.groupValues[1].trim() to dek.groupValues[2]
        val transformation: String
        val algName: String
        val keyLen: Int
        when (cipherName.uppercase(java.util.Locale.ROOT)) {
            "AES-256-CBC" -> { transformation = "AES/CBC/PKCS5Padding"; algName = "AES"; keyLen = 32 }
            "AES-192-CBC" -> { transformation = "AES/CBC/PKCS5Padding"; algName = "AES"; keyLen = 24 }
            "AES-128-CBC" -> { transformation = "AES/CBC/PKCS5Padding"; algName = "AES"; keyLen = 16 }
            "DES-EDE3-CBC" -> { transformation = "DESede/CBC/PKCS5Padding"; algName = "DESede"; keyLen = 24 }
            else -> return null
        }
        val iv = hexBytes(ivHex)
        val body = pem.lines()
            .filter { !it.startsWith("-----") && !it.contains(":") }
            .joinToString("")
        val encrypted = try {
            Base64.getDecoder().decode(body)
        } catch (_: Throwable) {
            return null
        }
        // 各种派生 × 迭代组合，解出 ASN.1 SEQUENCE（0x30）即认为口令正确。
        val candidates = ArrayList<Pair<ByteArray, ByteArray>>()
        for (md in arrayOf("MD5", "SHA1", "SHA256")) {
            candidates.add(evpBytesToKey(password, iv, keyLen, iv.size, md))
            for (iter in arrayOf(1, 2048, 10000)) {
                candidates.add(pbkdf2(password, iv, keyLen + iv.size, iter, md).let {
                    it.copyOfRange(0, keyLen) to it.copyOfRange(keyLen, keyLen + iv.size)
                })
            }
        }
        for ((key, derivedIv) in candidates) {
            val plain = try {
                val cipher = Cipher.getInstance(transformation)
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, algName), IvParameterSpec(derivedIv))
                cipher.doFinal(encrypted)
            } catch (_: Throwable) {
                null
            }
            if (plain != null && plain.isNotEmpty() && (plain[0].toInt() and 0xff) == 0x30) return plain
        }
        return null
    }

    private fun pbkdf2(password: String, salt: ByteArray, len: Int, iter: Int, digest: String): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, iter, len * 8)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA" + digest.removePrefix("SHA"))
        return factory.generateSecret(spec).encoded
    }

    /** EVP_BytesToKey：OpenSSL 传统加密的密钥派生。 */
    private fun evpBytesToKey(
        password: String, salt: ByteArray, keyLen: Int, ivLen: Int, digest: String = "MD5"
    ): Pair<ByteArray, ByteArray> {
        val md = MessageDigest.getInstance(digest)
        val pwd = password.toByteArray(Charsets.UTF_8)
        var d = ByteArray(0)
        val out = ByteArray(keyLen + ivLen)
        var filled = 0
        while (filled < out.size) {
            md.reset()
            md.update(d)
            md.update(pwd)
            md.update(salt)
            d = md.digest()
            val n = minOf(d.size, out.size - filled)
            System.arraycopy(d, 0, out, filled, n)
            filled += n
        }
        return out.copyOfRange(0, keyLen) to out.copyOfRange(keyLen, keyLen + ivLen)
    }

    private fun hexBytes(s: String): ByteArray {
        val clean = s.trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16).toByte()
        }
        return out
    }

    private fun read(name: String, limit: Int): ByteArray? {
        val f = file(name)
        if (!f.isFile || f.length() > limit) return null
        return f.readBytes()
    }

    private fun write(name: String, bytes: ByteArray) {
        val f = file(name)
        // 父目录在应用私有区（no_backup 下、0700），文件默认仅本应用可见。
        FileOutputStream(f, false).use { it.write(bytes) }
    }

    /** 记录：最近的下单时间与续期状态（限额保护用）。 */
    @Synchronized
    fun recentOrders(): List<Long> {
        val bytes = read(RECORD, 64 * 1024) ?: return emptyList()
        return try {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            val array = json.optJSONArray("orders") ?: return emptyList()
            (0 until array.length()).map { array.getJSONObject(it).optLong("at") }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @Synchronized
    fun noteOrder(at: Long) {
        val orders = (recentOrders() + at).takeLast(MAX_ORDERS)
        val array = org.json.JSONArray()
        orders.forEach { array.put(JSONObject().put("at", it)) }
        write(RECORD, JSONObject().put("orders", array).toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        private const val CONFIG = "config.json"
        private const val ACCOUNT_KEY = "account.key"
        private const val ACCOUNT_PUBLIC = "account.pub"
        private const val ACCOUNT = "account.json"
        private const val RECORD = "record.json"
        private const val REGISTERED = "registered.json"
        private const val CERT_CHAIN = "cert.der"
        private const val CERT_KEY = "cert.key"
        private const val OWN_CERT_CHAIN = "own-cert.der"
        private const val OWN_CERT_KEY = "own-cert.key"
        private const val MAX_ORDERS = 32
    }
}
