package io.github.taksssss.carone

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
 * 崩溃自证：崩溃线程名、完整堆栈（含 cause 链）和 [stage] 记录的最后阶段一起落盘。
 * 写内部 files/last-crash.txt 与外部私有目录各一份，下次启动贴到日志面板。
 * 写完交回系统默认处理器，闪退行为不变。
 */
object Crash {

    private const val TAG = "CRASH"
    private const val CRASH_FILE = "last-crash.txt"
    private const val STAGE_FILE = "stage.txt"

    private const val SEEN_FILE = "crash-seen.txt"

    /** 报告大小上限，防止异常在 toString 里再抛。 */
    private const val MAX_BYTES = 96 * 1024

    /** 在 Application.onCreate 里尽早安装一次。 */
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
                // 绝不能盖住原始崩溃。
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** 记录最近一个成功阶段；只在关键节点调用，别塞进循环。 */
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

    /** 报告是否已展示过：按首行 time 指纹判定，只贴一次；不删文件。 */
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

    /** 点「知道了」之后清掉，别每次启动都弹。 */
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
