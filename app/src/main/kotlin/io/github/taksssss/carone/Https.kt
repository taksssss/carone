package io.github.taksssss.carone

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
 * 浏览器模式的可选 HTTPS 通道：Chromium 只在 secure context 提供 WebCodecs（VideoDecoder）。
 * 证书编译期写死（2048-bit RSA / 10 年 / CN=CarOne / SAN 含 127.0.0.1），仅供本机调试页使用。
 * http:// 请求由 WebBridge 在同一端口识别并 307 跳到这里。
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

    /** 建只含该证书/私钥的 SSLContext；直接用 DER 内存装配，不经 PKCS#12 文件（算法兼容性更稳）。 */
    fun context(): SSLContext? {
        return try {
            val cert: Certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(CERT_B64)))
            val key: PrivateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(KEY_B64)))
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(null, null)
            ks.setKeyEntry("carone", key, PASS, arrayOf(cert))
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

    private val PASS = "carone".toCharArray()
}
