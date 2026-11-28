package io.github.taksssss.carone

import android.util.Log
import java.io.File
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.TimeZone

/**
 * 统一日志：logcat + 界面 + 内存环形缓冲 + 落盘（便于导出排障）。
 * 记录默认开且与调试开关无关；写盘在后台线程每秒批量刷一次，单文件上限 1MB、一次连接一文件、磁盘最多留 5 个。
 * 崩溃报告由 [Crash] 独立落盘，不受这道闸影响。
 */
object AppLog {

    fun interface Listener {
        fun onLine(line: String)
    }

    /** logcat TAG；过滤命令：adb logcat -s CarOne */
    private const val TAG = "CarOne"
    private const val CAPACITY = 2000
    private val BUFFER = ArrayList<String>()
    private val LOCK = Any()

    @Volatile
    private var listener: Listener? = null

    /** 待落盘日志行；落盘是为了进程被杀后还能从文件看到最后几行。 */
    private val PENDING = ArrayDeque<String>()

    @Volatile
    private var sinkFile: File? = null

    /** 落盘目录，由 [openSink] 设一次。 */
    @Volatile
    private var logDir: File? = null

    /** 写盘互斥：换文件、清空、导出前强制刷盘共用。 */
    private val SINK_LOCK = Any()

    /**
     * 一次连接一个日志文件，磁盘最多留这么多个（含正在写的）；按连接分段便于横向对照排障。
     * 启动到连接之间的几行算进本次连接文件开头。
     */
    const val SESSION_FILES = 5

    /** 落盘文件名前缀，纯 ASCII（会打进 zip 拿到 PC 上看）。 */
    private const val SESSION_PREFIX = "session-"

    /** 内存缓冲里「本次连接」的起点，0 = 从头开始。 */
    @Volatile
    private var sessionMark = 0

    /** 本进程第几次连接，0 = 还没连过。 */
    @Volatile
    private var sessionNo = 0

    /**
     * 是否记录运行日志，默认开；只挡 [emit] 里 logcat 之后的缓冲、落盘、界面推送。
     * logcat 永远打；崩溃记录由 [Crash] 自己写，与这道闸无关。
     */
    @Volatile
    private var record: Boolean = true

    /** 开/关日志记录（缓冲 + 落盘 + 界面推送），logcat 不受影响。 */
    @JvmStatic
    fun setRecord(on: Boolean) {
        record = on
    }

    /** 当前是否在记录。 */
    @JvmStatic
    fun recording(): Boolean = record

    /** 落盘文件上限（字节），超过就整个重开。 */
    private const val SINK_MAX_BYTES = 1024L * 1024L

    /**
     * 开始把日志写进 `dir/logs/session-<时间>.log`，并起一条后台刷盘线程（每秒批量刷）。
     * @return 本次用的文件（建不出来返回 null，不影响主流程）
     */
    @JvmStatic
    fun openSink(dir: File?): File? {
        logDir = dir
        val f = synchronized(SINK_LOCK) {
            newFileLocked(dir).also { sinkFile = it }
        }
        // 只起一条线程：多线程会让批次插队、轮转后抢着写。
        val t = Thread(::sinkLoop, "applog-sink")
        t.isDaemon = true
        t.start()
        return f
    }

    /**
     * 换新文件，旧的立刻收尾：先刷待落盘队列进旧文件再切，避免最后几行落进新文件。
     * @return 新文件；没有落盘目录时返回 null
     */
    @JvmStatic
    fun rotateSink(): File? = synchronized(SINK_LOCK) {
        flushLocked()
        val f = newFileLocked(logDir)
        sinkFile = f
        pruneLocked(f)
        f
    }

    private fun sinkLoop() {
        while (true) {
            try {
                Thread.sleep(1000)
            } catch (e: InterruptedException) {
                return
            }
            // sinkFile 为 null 时不能退出：清空/导出之间可能短暂没文件。
            synchronized(SINK_LOCK) { flushLocked() }
        }
    }

    /** 把队列里攒的行写进当前文件（调用方须持有 [SINK_LOCK]）。 */
    private fun flushLocked() {
        val f = sinkFile ?: return
        val batch = synchronized(PENDING) {
            if (PENDING.isEmpty()) null else ArrayList(PENDING).also { PENDING.clear() }
        } ?: return
        write(f, batch)
    }

    /** 立刻刷盘：导出、清空、换文件之前调用。 */
    @JvmStatic
    fun flushNow() {
        synchronized(SINK_LOCK) { flushLocked() }
    }

    private fun write(f: File, batch: MutableList<String>) {
        var w: java.io.Writer? = null
        try {
            if (f.length() > SINK_MAX_BYTES) {
                java.io.FileOutputStream(f, false).close()
                batch.add(0, "... (file size cap reached, earlier lines were dropped) ...")
            }
            val out = OutputStreamWriter(java.io.FileOutputStream(f, true), Charsets.UTF_8)
            w = out
            for (s in batch) {
                out.write(s)
                out.write('\n'.code)
            }
        } catch (ignored: Throwable) {
        } finally {
            try {
                w?.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun newFileLocked(dir: File?): File? {
        if (dir == null) {
            return null
        }
        return try {
            if (!dir.exists() && !dir.mkdirs()) {
                return null
            }
            val f = File(dir, SESSION_PREFIX + fileStamp(System.currentTimeMillis()) + ".log")
            java.io.FileOutputStream(f, false).close()     // 从空文件开始
            f
        } catch (ignored: Throwable) {
            null
        }
    }

    /** 只留最近 [SESSION_FILES] 个文件（含 [cur]）；空文件直接删，免得占满名额。 */
    private fun pruneLocked(cur: File?) {
        val all = logDir?.listFiles() ?: return
        // 按路径比，不按引用比：listFiles() 造出的 File 与 cur 不是同一对象。
        val curPath = cur?.absolutePath
        fun isCur(f: File) = curPath != null && curPath == f.absolutePath
        for (f in all) {
            if (f.isFile && !isCur(f) && f.length() == 0L) {
                f.delete()
            }
        }
        val rest = all.filter { it.isFile && !isCur(it) }.sortedByDescending { it.lastModified() }
        // cur 自己占一个名额，剩下的只留前 SESSION_FILES-1 个。
        for (i in (SESSION_FILES - 1) until rest.size) {
            rest[i].delete()
        }
    }

    /** 磁盘上的连接日志，最新的在前。 */
    @JvmStatic
    fun sessionFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        return (dir.listFiles() ?: return emptyList())
            .filter { it.isFile }
            .sortedByDescending { it.lastModified() }
    }

    /** 目录里最近写过的非空文件 —— 下次启动读「上次运行的尾巴」用。 */
    @JvmStatic
    fun newestFile(dir: File?): File? {
        if (dir == null) {
            return null
        }
        return (dir.listFiles() ?: return null)
            .filter { it.isFile && it.length() > 0 }
            .maxByOrNull { it.lastModified() }
    }

    /**
     * 标记一次新连接开始：面板从此只显示之后的行，落盘也换新文件。须在连接动作第一行调用。
     * @return 本进程第几次连接（1 开始）
     */
    @JvmStatic
    fun beginSession(): Int {
        sessionNo++
        synchronized(LOCK) { sessionMark = BUFFER.size }
        // 第一次连接不换文件：openSink 已建好当期文件，启动到第一次连保持完整。
        if (sessionNo > 1) {
            rotateSink()
        }
        return sessionNo
    }

    @JvmStatic
    fun hasSession(): Boolean = sessionNo > 0

    /** 本进程第几次连接，0 = 还没连过。 */
    @JvmStatic
    fun sessionNumber(): Int = sessionNo

    /** 本次连接的全部日志（导出用）。 */
    @JvmStatic
    fun sessionText(): String = sessionTail(CAPACITY)

    /**
     * 清空内存缓冲 + 磁盘所有连接日志，然后立刻换空文件继续写（不能置 sinkFile=null，否则静默停止落盘）。
     * @return 删掉的文件个数
     */
    @JvmStatic
    fun clearAll(): Int {
        // 先清内存再动文件，两把锁不许嵌套，否则会与 beginSession 形成反向加锁顺序。
        synchronized(LOCK) {
            BUFFER.clear()
            sessionMark = 0
        }
        synchronized(PENDING) { PENDING.clear() }
        var removed = 0
        synchronized(SINK_LOCK) {
            flushLocked()
            val files = logDir?.listFiles()
            if (files != null) {
                for (f in files) {
                    if (f.isFile && f.delete()) {
                        removed++
                    }
                }
            }
            sinkFile = newFileLocked(logDir)
        }
        return removed
    }

    /** 文件名时间戳 `20261029-155008`；每次 new Calendar（可变且非线程安全）。 */
    private fun fileStamp(ms: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = ms
        val sb = StringBuilder(16)
        pad(sb, c.get(java.util.Calendar.YEAR).toLong(), 4)
        pad(sb, (c.get(java.util.Calendar.MONTH) + 1).toLong(), 2)
        pad(sb, c.get(java.util.Calendar.DAY_OF_MONTH).toLong(), 2)
        sb.append('-')
        pad(sb, c.get(java.util.Calendar.HOUR_OF_DAY).toLong(), 2)
        pad(sb, c.get(java.util.Calendar.MINUTE).toLong(), 2)
        pad(sb, c.get(java.util.Calendar.SECOND).toLong(), 2)
        return sb.toString()
    }

    /**
     * 读上次运行留下的日志尾部（最多 maxChars 字符）。
     * @return 没有文件/读不出来返回 null
     */
    @JvmStatic
    fun tailOf(f: File?, maxChars: Int): String? {
        if (f == null || !f.exists() || f.length() == 0L) {
            return null
        }
        var raf: RandomAccessFile? = null
        return try {
            raf = RandomAccessFile(f, "r")
            val len = raf.length()
            val from = maxOf(0L, len - maxChars)
            val buf = ByteArray((len - from).toInt())
            raf.seek(from)
            raf.readFully(buf)
            val s = String(buf, Charsets.UTF_8)
            val nl = s.indexOf('\n')            // 丢掉第一行（多半被截断在半句上）
            if (nl >= 0 && nl + 1 < s.length) s.substring(nl + 1) else s
        } catch (e: Throwable) {
            null
        } finally {
            try {
                raf?.close()
            } catch (ignored: Throwable) {
            }
        }
    }

    @JvmStatic
    fun setListener(l: Listener?) {
        listener = l
    }

    @JvmStatic
    fun i(tag: String, msg: String) {
        emit("I", tag, msg, null)
    }

    @JvmStatic
    fun w(tag: String, msg: String) {
        emit("W", tag, msg, null)
    }

    @JvmStatic
    fun e(tag: String, msg: String, t: Throwable?) {
        emit("E", tag, msg, t)
    }

    @JvmStatic
    fun dump(): String = synchronized(LOCK) {
        val sb = StringBuilder()
        for (s in BUFFER) {
            sb.append(s).append('\n')
        }
        sb.toString()
    }

    /** 最近 n 行。 */
    @JvmStatic
    fun tail(n: Int): String = slice(0, n)

    /** 本次连接的最近 n 行 —— 面板默认视图，起点是 [beginSession] 的标记。 */
    @JvmStatic
    fun sessionTail(n: Int): String = slice(sessionMark, n)

    private fun slice(from0: Int, n: Int): String = synchronized(LOCK) {
        val from = maxOf(from0, BUFFER.size - maxOf(1, n))
        val sb = StringBuilder()
        for (index in maxOf(0, from) until BUFFER.size) {
            sb.append(BUFFER[index]).append('\n')
        }
        sb.toString()
    }

    /** 内存里现有多少行。 */
    @JvmStatic
    fun size(): Int = synchronized(LOCK) { BUFFER.size }

    @JvmStatic
    fun clear() {
        synchronized(LOCK) { BUFFER.clear() }
    }

    private fun emit(level: String, tag: String, msg: String, t: Throwable?) {
        val line = stamp() + " " + level + "/" + tag + ": " + msg +
            (if (t == null) "" else " (" + chainHead(t) + ")")
        when (level) {
            "E" -> Log.e(TAG, line, t)
            "W" -> Log.w(TAG, line)
            else -> Log.i(TAG, line)
        }
        // 闸门默认开：只有显式 setRecord(false) 才退化成只留 logcat。
        if (!record) return
        synchronized(LOCK) {
            BUFFER.add(line)
            // 异常只打类名看不出来源，把前 12 层栈帧和 cause 链也塞进缓冲（界面和复制都能看到）。
            if (t != null) {
                var c: Throwable? = t
                var depth = 0
                while (c != null && depth < 4) {
                    if (depth > 0) {
                        BUFFER.add(
                            "    Caused by: " + c.javaClass.name +
                                (if (c.message == null) "" else ": " + c.message)
                        )
                    }
                    val st = c.stackTrace
                    val n = minOf(st.size, 12)
                    for (index in 0 until n) {
                        BUFFER.add("      at " + st[index])
                    }
                    if (st.size > n) {
                        BUFFER.add("      ... " + st.size + " levels in total")
                    }
                    if (c.cause === c) {
                        break
                    }
                    c = c.cause
                    depth++
                }
            }
            while (BUFFER.size > CAPACITY) {
                BUFFER.removeAt(0)
                // 标记是下标，缓冲从头丢一行它就得跟着退一格。
                if (sessionMark > 0) {
                    sessionMark--
                }
            }
        }
        listener?.onLine(line)
        // 落盘队列同样限长，进程被杀时最多丢 400 行。
        synchronized(PENDING) {
            PENDING.add(line)
            while (PENDING.size > 400) {
                PENDING.pollFirst()
            }
        }
    }

    /** 把异常链压成一行：`外层类: 消息 ← 内层类: 消息`，最多 4 层。 */
    private fun chainHead(t: Throwable): String {
        val sb = StringBuilder(64)
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth < 4) {
            if (depth > 0) {
                sb.append(" <- ")
            }
            sb.append(c.javaClass.simpleName)
            val m = c.message
            if (!m.isNullOrEmpty()) {
                sb.append(": ").append(if (m.length > 80) m.substring(0, 80) + "..." else m)
            }
            if (c.cause === c) {
                break
            }
            c = c.cause
            depth++
        }
        return sb.toString()
    }

    /** 时间戳 `HH:mm:ss.SSS`；用纯算术而非 SimpleDateFormat（后者非线程安全）。 */
    private fun stamp(): String {
        val now = System.currentTimeMillis()
        val local = now + TimeZone.getDefault().getOffset(now)
        var day = local % 86400000L
        if (day < 0) {
            day += 86400000L
        }
        val sb = StringBuilder(12)
        pad(sb, day / 3600000L, 2)
        sb.append(':')
        pad(sb, (day / 60000L) % 60L, 2)
        sb.append(':')
        pad(sb, (day / 1000L) % 60L, 2)
        sb.append('.')
        pad(sb, day % 1000L, 3)
        return sb.toString()
    }

    private fun pad(sb: StringBuilder, v: Long, width: Int) {
        val s = v.toString()
        for (i in s.length until width) {
            sb.append('0')
        }
        sb.append(s)
    }
}
