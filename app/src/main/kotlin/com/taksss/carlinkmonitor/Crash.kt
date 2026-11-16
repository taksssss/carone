package com.taksss.carlinkmonitor

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃自证 —— 把「崩在哪一行」和「崩之前走到哪一步」一起写进文件。
 *
 * **为什么必须自己抓**：这个调试器是横屏全屏的，一旦启动即闪退，用户既看不到日志面板、
 * 也没法接 adb（ColorOS 上开 USB 调试还得先解账号锁）。于是「闪退」变成一句无法追问的话。
 * 所以装一个 [Thread.UncaughtExceptionHandler]：
 *
 * 1. 崩溃线程的名字、完整堆栈（含 cause 链）落盘；
 * 2. 连同 [stage] 记下的「最后一个成功阶段」一起写 —— 光有堆栈不够，
 *    得知道是崩在 Application、onCreate、还是建链阶段；
 * 3. 下一次打开应用时自动贴到日志面板最上面，一键复制。
 *
 * 落两个位置：应用内部 `files/last-crash.txt`（一定可写，界面用这个），
 * 外部私有 `Android/data/<包名>/files/last-crash.txt`（方便文件管理器翻）。
 *
 * 注意：写完仍然交回系统默认处理器，**闪退行为不变** —— 只是现场被留下来。
 */
object Crash {

    private const val TAG = "CRASH"
    private const val CRASH_FILE = "last-crash.txt"
    private const val STAGE_FILE = "stage.txt"

    /** 已经展示过的那份报告的时间戳（见 [alreadySeen]）。 */
    private const val SEEN_FILE = "crash-seen.txt"

    /** 崩溃文本上限：防止异常在 toString 里再抛、把文件写到几十 MB。 */
    private const val MAX_BYTES = 96 * 1024

    /** 在 `Application.onCreate` 里装一次，越早越好。 */
    @JvmStatic
    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val rep = report(app, t, e)
                Log.e(TAG, rep)
                save(app, rep)
            } catch (ignored: Throwable) {
                // 抓崩溃的代码自己崩了 —— 只能放弃，绝不能盖住原始崩溃
            }
            prev?.uncaughtException(t, e)
        }
    }

    /**
     * 记一个「已经走过的阶段」。
     *
     * 启动流程本来就是一条直线，每过一步盖一次章。真崩了，最后一次盖章就是嫌疑点。
     * 开销是一次几字节的写，只在关键节点调用，不要塞进循环。
     */
    @JvmStatic
    fun stage(ctx: Context?, what: String?) {
        if (ctx == null || what == null) {
            return
        }
        try {
            write(File(ctx.filesDir, STAGE_FILE), what, false)
        } catch (ignored: Throwable) {
        }
    }

    /** 上一次盖章的阶段名；没有则返回 `(none)`。 */
    @JvmStatic
    fun stageOf(ctx: Context?): String {
        val s = read(File(ctx?.filesDir ?: File("."), STAGE_FILE))
        return if (s.isNullOrEmpty()) "(none)" else s.trim()
    }

    /** 组装一份可读的崩溃报告（同时用于界面展示和落盘）。 */
    @JvmStatic
    fun report(ctx: Context?, t: Thread?, e: Throwable?): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        pw.println(
            "time " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
        )
        pw.println("thread " + (if (t == null) "?" else t.name + " (id=" + t.id + ")"))
        pw.println(
            "device " + Build.MANUFACTURER + " " + Build.MODEL +
                " / Android " + Build.VERSION.RELEASE +
                " (API " + Build.VERSION.SDK_INT + ")"
        )
        pw.println("build " + Ver.VERSION + " / " + Ver.STAMP)
        pw.println("last stage " + stageOf(ctx))
        pw.println()
        if (e == null) {
            pw.println("(no throwable attached)")
        } else {
            e.printStackTrace(pw)
            var c = e.cause
            var n = 0
            while (c != null && n++ < 4) {
                pw.println()
                pw.println("--- cause ---")
                c.printStackTrace(pw)
                c = c.cause
            }
        }
        pw.flush()
        return sw.toString()
    }

    /** 落盘（内部 + 外部私有目录各一份，哪个成功算哪个）。 */
    @JvmStatic
    fun save(ctx: Context?, text: String?) {
        if (ctx == null || text == null) {
            return
        }
        val cut = if (text.length > MAX_BYTES) text.substring(0, MAX_BYTES) else text
        try {
            write(File(ctx.filesDir, CRASH_FILE), cut, false)
        } catch (ignored: Throwable) {
        }
        try {
            val dir = ctx.getExternalFilesDir(null)
            if (dir != null) {
                write(File(dir, CRASH_FILE), cut, false)
            }
        } catch (ignored: Throwable) {
        }
    }

    /** 上一次的崩溃报告；没有则 null。 */
    @JvmStatic
    fun readLast(ctx: Context?): String? {
        if (ctx == null) {
            return null
        }
        val s = read(File(ctx.filesDir, CRASH_FILE))
        return if (s.isNullOrBlank()) null else s
    }

    /**
     * 这份报告是不是**已经给用户看过一次**了。
     *
     * 崩溃提示只在「崩过之后的那一次启动」里显示一遍：Activity 会因为旋转、
     * 切深浅色、从浏览器模式回首页而反复走 onCreate，早先那版每次都贴一遍 ——
     * 用户看到的是「崩溃提示永远挂在那儿」，还以为一直在崩。
     *
     * 判据用报告里的 `time ...` 那行（每次崩溃都不同）。**不删文件**：文件还要
     * 留给 [media3TookUsDown] 判断上一轮是不是 media3 把进程带走的。
     */
    @JvmStatic
    fun alreadySeen(ctx: Context?, text: String?): Boolean {
        if (ctx == null || text == null) {
            return false
        }
        val key = stampOf(text)
        if (key.isEmpty()) {
            return false
        }
        return key == read(File(ctx.filesDir, SEEN_FILE))?.trim()
    }

    /** 记下「这一份已经展示过了」。 */
    @JvmStatic
    fun markSeen(ctx: Context?, text: String?) {
        if (ctx == null || text == null) {
            return
        }
        val key = stampOf(text)
        if (key.isEmpty()) {
            return
        }
        try {
            write(File(ctx.filesDir, SEEN_FILE), key, false)
        } catch (ignored: Throwable) {
        }
    }

    /** 报告的指纹：第一行 `time ...`（同一份报告每次算出来都一样）。 */
    private fun stampOf(text: String): String {
        for (line in text.split('\n')) {
            if (line.startsWith("time ")) {
                return line.trim()
            }
        }
        return ""
    }

    /** 用户点「知道了」之后清掉，别每次启动都弹。 */
    @JvmStatic
    fun clearLast(ctx: Context?) {
        if (ctx == null) {
            return
        }
        try {
            File(ctx.filesDir, CRASH_FILE).delete()
        } catch (ignored: Throwable) {
        }
        try {
            ctx.getExternalFilesDir(null)?.let { File(it, CRASH_FILE).delete() }
        } catch (ignored: Throwable) {
        }
    }

    // ------------------------------------------------------------ 文件

    private fun write(f: File, text: String, append: Boolean) {
        val p = f.parentFile
        if (p != null && !p.exists()) {
            p.mkdirs()
        }
        val out = FileOutputStream(f, append)
        try {
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        } finally {
            try {
                out.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun read(f: File): String? {
        try {
            if (!f.isFile || f.length() <= 0) {
                return null
            }
            val input = FileInputStream(f)
            try {
                val bo = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var n: Int
                while (true) {
                    n = input.read(buf)
                    if (n <= 0) {
                        break
                    }
                    bo.write(buf, 0, n)
                    if (bo.size() > MAX_BYTES) {
                        break
                    }
                }
                return String(bo.toByteArray(), Charsets.UTF_8)
            } finally {
                try {
                    input.close()
                } catch (ignored: Throwable) {
                }
            }
        } catch (e: Throwable) {
            return null
        }
    }
}
