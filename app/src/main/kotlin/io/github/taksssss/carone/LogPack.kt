package io.github.taksssss.carone

import java.io.OutputStream
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 日志打包（调试面板「导出」）：按连接一个文件压成 zip，文件名带时间戳；纯 java.util.zip，可自测。 */
object LogPack {

    // 条目名仅允许 ASCII 白名单字符，保证 zip 在 Windows 资源管理器可直接打开
    private const val SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._-"

    /** 导出文件名，时间戳即导出时刻。 */
    @JvmStatic
    fun zipName(ms: Long): String = "carone-logs-" + stamp(ms) + ".zip"

    /** 时间戳 `yyyyMMdd-HHmmss`；每次 new Calendar，因为主线程和后台线程可能同时调用。 */
    @JvmStatic
    fun stamp(ms: Long): String {
        val c = Calendar.getInstance()
        c.timeInMillis = ms
        val sb = StringBuilder(16)
        pad(sb, c.get(Calendar.YEAR), 4)
        pad(sb, c.get(Calendar.MONTH) + 1, 2)
        pad(sb, c.get(Calendar.DAY_OF_MONTH), 2)
        sb.append('-')
        pad(sb, c.get(Calendar.HOUR_OF_DAY), 2)
        pad(sb, c.get(Calendar.MINUTE), 2)
        pad(sb, c.get(Calendar.SECOND), 2)
        return sb.toString()
    }

    /**
     * 历史连接条目名 `session-NN-yyyyMMdd-HHmmss.log`。
     * @param seq 序号，越新越大（1 = 最旧）
     * @param orig 磁盘原名
     */
    @JvmStatic
    fun historyName(seq: Int, orig: String): String {
        val base = if (orig.startsWith("session-")) orig.substring("session-".length) else orig
        return "session-" + (if (seq < 10) "0$seq" else seq.toString()) + "-" + base
    }

    /** zip 内的一个条目：条目名 + 内容。 */
    class Item(@JvmField val name: String, @JvmField val body: ByteArray)

    /** 把条目压进 out；条目名经 [safe] 过滤，重名自动加后缀（ZipOutputStream 遇重名会抛异常）。 */
    @JvmStatic
    fun zip(out: OutputStream, items: List<Item>) {
        val zos = ZipOutputStream(out, Charsets.UTF_8)
        val used = HashSet<String>()
        for (item in items) {
            val name = unique(safe(item.name), used)
            zos.putNextEntry(ZipEntry(name))
            zos.write(item.body)
            zos.closeEntry()
        }
        zos.finish()
        zos.flush()
    }

    /** 非白名单字符换成 `_`（斜杠也换：zip 里是目录分隔符）。 */
    @JvmStatic
    fun safe(name: String): String {
        val sb = StringBuilder(name.length)
        for (ch in name) {
            sb.append(if (SAFE.indexOf(ch) >= 0) ch else '_')
        }
        return if (sb.length == 0) "entry.txt" else sb.toString()
    }

    /** 重名时加 `-2`/`-3` 后缀，插在扩展名前。 */
    @JvmStatic
    fun unique(name: String, used: MutableSet<String>): String {
        if (used.add(name)) {
            return name
        }
        val dot = name.lastIndexOf('.')
        val head = if (dot > 0) name.substring(0, dot) else name
        val tail = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            val candidate = head + "-" + n + tail
            if (used.add(candidate)) {
                return candidate
            }
            n++
        }
    }

    private fun pad(sb: StringBuilder, v: Int, width: Int) {
        val s = v.toString()
        for (i in s.length until width) {
            sb.append('0')
        }
        sb.append(s)
    }
}
