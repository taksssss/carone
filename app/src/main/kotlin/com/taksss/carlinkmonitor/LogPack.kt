package com.taksss.carlinkmonitor

import java.io.OutputStream
import java.util.Calendar
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 日志打包（调试模式 → 面板「导出」）。
 *
 * 为什么是「打包成 zip」而不是又一个「复制成一大坨文本」：一次连接动辄几千行、
 * 一百多 KB，五次连接就是近千 KB —— 走剪贴板／聊天窗口粘贴，手机那边先卡住，
 * 到了 PC 端还要在一堆会话中间翻。zip 是一次成型的东西：解压出来按连接一个文件，
 * 文件名自带时间戳，2 分钟就能对着两份日志比出差异。
 *
 * **纯逻辑**（只用 java.util.zip，不碰 Android）：所以它能进 build-test.sh 的
 * LOGIC 名单，在 JDK 上真的压一遍再解回来核对 —— 打包代码出错是最难察觉的一类，
 * 现场等的是日志，结果拿到一个 200 字节的空包。
 */
object LogPack {

    /** 条目名只允许这些字符：zip 要在 Windows 资源管理器里双击打开。 */
    private const val SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._-"

    /** `carlinkmonitor-logs-20261029-155008.zip` —— 文件名就是导出时刻，不用再问「这是哪次的」。 */
    @JvmStatic
    fun zipName(ms: Long): String = "carlinkmonitor-logs-" + stamp(ms) + ".zip"

    /**
     * 时间戳 `20261029-155008`。
     *
     * 每次 new 一个 Calendar：它可变、也不线程安全，而这个方法会被主线程（点导出）
     * 和后台线程（打包）同时调到，共用一个实例迟早拿到别人的日期。
     */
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
     * 历史连接的条目名：`session-05-20261029-153001.log`。
     *
     * @param seq 序号，**越新越大**（1 = 最旧的那次）。排序交给名字，解压完自然按连接先后排。
     * @param orig 磁盘上的原名（`session-20261029-153001.log`）
     */
    @JvmStatic
    fun historyName(seq: Int, orig: String): String {
        val base = if (orig.startsWith("session-")) orig.substring("session-".length) else orig
        return "session-" + (if (seq < 10) "0$seq" else seq.toString()) + "-" + base
    }

    /**
     * zip 里的一个文件。
     *
     * 特意做成一个具名类而不是 `Pair`：Java 侧的自测要直接 new 出来（`new LogPack.Item(…)`），
     * 而 `kotlin.Pair` 在 Java 里既要 import 又要写两个泛型参数，读起来全是噪声。
     */
    class Item(@JvmField val name: String, @JvmField val body: ByteArray)

    /**
     * 把 `items`（条目名 + 内容）压进 `out`。
     *
     * 两个细节：
     *  - **条目名统一过一遍 [safe]**：中文/空格/斜杠在 zip 里都可能让 PC 端解出一堆
     *    乱码目录，而日志内容本身是 UTF-8，名字保持 ASCII 最省事；
     *  - **重名自动加后缀**：同一毫秒建的两个会话文件会撞名，而 `ZipOutputStream`
     *    遇到重名直接抛异常 —— 那种时候整个包就都没了。
     */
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

    /** 非 ASCII / 非白名单字符一律换成 `_`（斜杠也换：zip 里它是目录分隔符）。 */
    @JvmStatic
    fun safe(name: String): String {
        val sb = StringBuilder(name.length)
        for (ch in name) {
            sb.append(if (SAFE.indexOf(ch) >= 0) ch else '_')
        }
        return if (sb.length == 0) "entry.txt" else sb.toString()
    }

    /** 重名时变成 `a-2.log` / `a-3.log`（后缀插在扩展名前面）。 */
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
