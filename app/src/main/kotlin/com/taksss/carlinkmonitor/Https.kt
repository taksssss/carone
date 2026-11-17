package com.taksss.carlinkmonitor

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * 浏览器模式的可选 HTTPS 通道。
 *
 * **为什么需要它**：Chromium 只在 **secure context** 里提供 `VideoDecoder`
 * （WebCodecs）。MSE 那条路我们能控制的东西已经用尽了（时间轴、容器、队列都验证过），
 * 而 WebCodecs 是一条完全不同的解码路径：没有 fMP4 容器、没有 `trun`/`tfdt`，
 * 直接把 Annex-B 一个访问单元一个 `EncodedVideoChunk` 喂给解码器，坏数据会通过
 * `error` 回调**明确报错**（而不是安静地花屏）。
 *
 * **代价**：证书是自签的，浏览器第一次会拦一下「您的连接不是私密连接」，
 * 点「高级 → 继续前往」即可（同一设备同一地址只需一次）。
 *
 * 现在**只有这一条通道**（V216 删了明文 8088 与 MSE）：用 `http://` 打开时，
 * 同一个端口按首字节识别出明文请求，回一条 307 跳到这里（见 `WebBridge`）。
 *
 * 证书是编译期写死的（2048 位 RSA、10 年、CN=CarLinkMonitor、SAN 含 127.0.0.1）。
 * 私钥就在 APK 里 —— 它只用来给「本机局域网里的一个调试页面」加密，
 * 不承担任何身份保证，别拿去别处用。
 */
internal object Https {

    /** 证书（DER，base64）。 */
    private const val CERT_B64 =
        "MIIDLzCCAhegAwIBAgIUeWpPu+J6pUtOajUFNZt2o+7RCNowDQYJKoZIhvcNAQELBQAwGTEXMBUGA1UEAwwOQ2FyTGlu" +
        "a01vbml0b3IwHhcNMjYxMTE1MDQyODM1WhcNMzYxMTEyMDQyODM1WjAZMRcwFQYDVQQDDA5DYXJMaW5rTW9uaXRvcjCC" +
        "ASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBANSNEib7+xB0RRVghKcW3pSSCU1ZT7UxzpRXIU8z9VFWof5nPGUP" +
        "P5NTGd+b9c11cdJrvE6uBzcyUGxnJEYCGAoAcNIfl/PS48aX7kiJgkMn76QQ7IKpLjKBY/1WqiPImm4NR+79ZXf2gKQV" +
        "bXdLOZfgh0xl57HWH/bEXsVfVU5e1J9/e86B9VnTquLvBsW+zYzhhCa9+l18QK99uYdOuBL/a3LWCx3UBzxjAa1j7RwB" +
        "/SXQOUTs1L44saaqRWX2hqYbT+oBTSfpUHMZkJJ7kxIAfQY+4IqKxPOeNSVU4N7Z8KXCn7cg0RmFuT7vZq6cCC+cesfa" +
        "w52ymMIm6UjiKdUCAwEAAaNvMG0wHQYDVR0OBBYEFFdWOCtIWwHDvQoYzqzUyLAlNG2GMB8GA1UdIwQYMBaAFFdWOCtI" +
        "WwHDvQoYzqzUyLAlNG2GMA8GA1UdEwEB/wQFMAMBAf8wGgYDVR0RBBMwEYcEfwAAAYIJbG9jYWxob3N0MA0GCSqGSIb3" +
        "DQEBCwUAA4IBAQCzaaNcoglrFvN0EBP12t6lIO5xUpq5C9vVyUiWZydUaNwUh39REtOBQ6s+OfeAkgf3C1habQEFWQEX" +
        "PoYW8o1kGallxkPeMBcqp4euYuiViWbTyZtMuOw2Qw40sHGZ7GBHb3sEBPzAbvjjYtfng89nu6jNbSZ/V2DhI6M7eWQq" +
        "Gz3nDsl3KbWDUmVXnh35LBZkU0OLOOxAUE2WWi08PvaxUykEKQuZqX56qJsIusVAyZ7cGbIZ27PNWbSHPcJQc+BlidEO" +
        "I13Pf6vf9QE1wMVkRmuncMPnGjrWiLHm1IjL0CMD6jm3n+HCLlRea0Ny3NYmf2qK0oncT8D6RYzkCUFL"

    /** 私钥（PKCS#8 DER，base64）。 */
    private const val KEY_B64 =
        "MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKYwggSiAgEAAoIBAQDUjRIm+/sQdEUVYISnFt6UkglNWU+1Mc6UVyFPM/VR" +
        "VqH+ZzxlDz+TUxnfm/XNdXHSa7xOrgc3MlBsZyRGAhgKAHDSH5fz0uPGl+5IiYJDJ++kEOyCqS4ygWP9VqojyJpuDUfu" +
        "/WV39oCkFW13SzmX4IdMZeex1h/2xF7FX1VOXtSff3vOgfVZ06ri7wbFvs2M4YQmvfpdfECvfbmHTrgS/2ty1gsd1Ac8" +
        "YwGtY+0cAf0l0DlE7NS+OLGmqkVl9oamG0/qAU0n6VBzGZCSe5MSAH0GPuCKisTznjUlVODe2fClwp+3INEZhbk+72au" +
        "nAgvnHrH2sOdspjCJulI4inVAgMBAAECggEAA2cEXsmNqI2v6xUZ3SyIIMPgsGizq7Bx1d06MYYg+8MXAeydonbWxfE1" +
        "2rw9+E1pu8b740eKYodkkwOoqJKRLMclMdvjHGT9vpir2LnoyFHr67SrUIvMQJniePRJnMaHNafymkBbVDWxiU7gKyFy" +
        "Dny/4F4ePMdzHgm2hFLPxFrH9Q56yyDEDw8qIei5IG3QSpyCu6OAbvBLXgUz0KFzvudw3et2pwBW//JqFHT0obio+ts2" +
        "wID2Y/UHcoAxf7rJyL7xK66Y6f/WiRwK6XizUfGbuiTfKRjy26QPd0aTeYv5v4pCwtwcoKHng9NafNErbyVNfn6UNPoB" +
        "lwmJvwBhiQKBgQDsLfsVVPYpQV0CqNVOD/M5hZ5DcNkagmtAmcG+2dR2v8Qjq7hNxW3VPO/PQlKcql1HWfRQ/B1bTWCU" +
        "IZJgBFZVUG9lfEW9017ulCZOVPgW7EOsjAMe67Aog9Nj/RD/+MLtOFB8KFxSJekmYWqeAS3fRwuiCCel9JuyNUMUWUY9" +
        "zQKBgQDmY3Xq5EqeM3RvOs6IlIqYF+ePAVycZeZ8cHP4xCWrpwH9sKBLYAGoYWfDEt16fqCdRJ+L3merKOCOssr9AmMK" +
        "lncgJPLT8B/wdDENXYOd/Z0CUYnzxlF7NRq6izn0bmiwX+u16+SmI5MaKQ4xoGXScpBTEu8oQw5sxcGzfsdUKQKBgAHE" +
        "Dj6IlhaU4IcmkAG3aNAjSZ2jeFwUYYzoGWS96DLDGEpT/FrIgRu5Cun3yvpU48Gm0IbSe721BGXXImsJXUPiCBMwLK1Q" +
        "qUMLZIXtaLVzKsZdfaB7jqOe6LO0rq3bREnVw/RJsPcERYv96ngn9hnXRCT//pvlCkz4zPmX+Uh5AoGAKJ+5FyYSEjs4" +
        "eLSB3otytMbiSdEPp3RAZAjgKilMCyxzqWwPl7riD/K8/STCcOsLHzAOgfdBiGi4z/Cu4lYdaKyHbN+XAdABkcCrNZQb" +
        "tSwXF2WRUa7Sh0sh32rVWUhupUsEoRtrQfBb6+z5V77UtXsF/+AC07KfRIbKVQAx3aECgYAHZJD4JbyoJqd1UN+ylTtZ" +
        "t4hNPizYuARdslOLaUNIAOtn9NTo3Sf9o/XnfAEXsD/9xxx9u4m8GraMxG/G44IgfANM8csNbmZFJlgfrWMnnWcTx/oS" +
        "u5nKBbOHUoS4fJEWJS3VGCHDGkkD5Ufg02CvLCvBTv7e+OdXsliHs9GF7g=="

    /**
     * 建一个只含这一对证书/私钥的 [SSLContext]。
     *
     * 这里**不用 PKCS#12 文件**：PKCS#12 的加密算法各家实现不一致（Android 的 BC
     * 对 PBES2/AES 的支持随版本变），而「展开 PEM/DER 再内存装配」只用
     * `KeyFactory` + `CertificateFactory`，没有任何算法协商，稳定得多。
     */
    fun context(): SSLContext? {
        return try {
            val cert: Certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(CERT_B64)))
            val key: PrivateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(KEY_B64)))
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null, null)
            ks.setKeyEntry("carlinkmonitor", key, PASS, arrayOf(cert))
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, PASS)
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(kmf.keyManagers, null, null)
            ctx
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot build the TLS context (" + t.javaClass.simpleName
                    + ": " + t.message + "), the HTTPS channel stays off")
            null
        }
    }

    private val PASS = "carlinkmonitor".toCharArray()
}
