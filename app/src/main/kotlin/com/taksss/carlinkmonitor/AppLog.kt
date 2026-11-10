package com.taksss.carlinkmonitor

import android.util.Log
import java.io.File
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.TimeZone

/**
 * 统一日志：控制台 + 界面 + 内存环形缓冲（便于导出排障）。
 *
 * 「记录」**默认是开的**：缓冲、落盘、界面推送一直在跑（见 [record]），与调试开关无关。
 * 调试开关只决定「界面上显示多少东西」（HUD / 调试栏 / 那条胶囊提示），不影响记录本身 ——
 * 用户在没开调试的时候遇上问题，日志照样在手，导出就能看。
 *
 * 开销很小：写盘在后台线程、每秒批量刷一次，单个文件上限 1MB、一次连接一个文件、
 * 磁盘上最多留 5 个；缓冲是内存里定长的环形队列。logcat 那行永远在。
 * 崩溃报告由 [Crash] 独立落盘，不受这道闸影响。
 */
object AppLog {

    fun interface Listener {
        fun onLine(line: String)
    }

    /**
     * logcat 的 TAG。
     *
     * 与应用名对齐。过滤命令：
     * `adb logcat -s CarLinkMonitor`
     */
    private const val TAG = "CarLinkMonitor"
    private const val CAPACITY = 2000
    private val BUFFER = ArrayList<String>()
    private val LOCK = Any()

    @Volatile
    private var listener: Listener? = null

    /**
     * 待落盘的日志行。
     *
     * **为什么日志要落盘**：日志缓冲只在内存里，进程被系统杀掉（低内存 / 原生崩溃）
     * 时它跟着一起消失 —— 曾经「导航卡顿一下之后闪退」就是这样：复制出来的日志
     * 停在半行，**没有任何异常**，因为进程根本没机会写它。落盘之后，下次打开就能看到
     * 上一次运行的最后几行，至少能确定「死在哪一步」。
     */
    private val PENDING = ArrayDeque<String>()

    @Volatile
    private var sinkFile: File? = null

    /** 落盘目录（`filesDir/logs`）。由 [openSink] 设一次，之后轮转都在这里面换文件。 */
    @Volatile
    private var logDir: File? = null

    /**
     * 写盘互斥：**换文件、清空、导出前的强制刷盘都要拿这把锁**。
     *
     * 只有 [sinkLoop] 会自己写盘吗？不是 —— 现在有三处会写：1 秒一次的后台批刷、
     * 「换文件前先把队列里剩下的行落到旧文件」、以及「导出/清空前先刷一遍」。
     * 三者不加锁就会把同一批行写两遍，或者在新文件里看到上一段的尾巴。
     */
    private val SINK_LOCK = Any()

    /**
     * 一次连接一个日志文件，磁盘上最多留这么多个（含正在写的那个）。
     *
     * 为什么按「次连接」分段、而不是按「次启动」：排障时的问题几乎都发生在**某一次连接**
     * 里（协商分辨率、确认框点不动、重连黑屏）。5 次连接并排放着，横向对照才看得出
     * 哪一步不一样 —— 按启动分段时，一次开机连了七八次就只剩最后一次了。
     *
     * 启动到连接之间的那几行（Env / 解码引擎 / 通道构造）算进**本次连接文件的开头**，
     * 那本来就是需要的上下文。
     */
    const val SESSION_FILES = 5

    /** 落盘文件名的前缀。**纯 ASCII**：这个文件会被打进 zip 拿到 PC 上看。 */
    private const val SESSION_PREFIX = "session-"

    /**
     * 内存缓冲里「本次连接」的起点。0 表示从头开始（清空之后也归零）。
     *
     * 面板默认只渲染这一截：上一次连接的几千行不会把这一次挤出去。
     */
    @Volatile
    private var sessionMark = 0

    /** 本进程内第几次连接。0 = 还没连过（面板这时只能显示全部）。 */
    @Volatile
    private var sessionNo = 0

    /**
     * **平时不记录运行日志**：只有打开调试模式才记，其余时候仅保留崩溃现场。
     *
     * 这道闸只挡 [emit] 里 logcat 之后的全部动作：内存环、落盘队列、界面推送。
     * logcat 永远打（`adb logcat -s CarLinkMonitor` 排障不受影响），只是不进缓冲、不写文件。
     *
     * 崩溃记录不走这里：[Crash] 自己写 last-crash.txt / stage.txt，和调试开关无关，
     * 「只有崩溃才记录」那条由它保证 —— 所以这道闸关着，崩溃现场照样在。
     *
     * 三处会改这道闸：[DbgApp.onCreate] 按偏好最早设一次（进程内最早时机）、
     * [DbgActivity.boot] 拿到 Prefs 后校准一次、[DbgActivity.setDebugMode] 开关切换时同步。
     */
    @Volatile
    private var record: Boolean = true

    /**
     * 开/关日志记录（缓冲 + 落盘 + 界面推送）。logcat 不受影响。
     *
     * 正常情况下**没人会关它**：默认就是开的，调试开关也不再改这里。
     * 留着这个开关是给「真的需要彻底静音」的场合兜底。
     */
    @JvmStatic
    fun setRecord(on: Boolean) {
        record = on
    }

    /** 现在是不是在记录（日志面板上那颗按钮据此显示「停止记录 / 开始记录」）。 */
    @JvmStatic
    fun recording(): Boolean = record

    /** 落盘文件上限：超过就整个重开，只留最近的（够看现场就行，不占空间）。 */
    private const val SINK_MAX_BYTES = 1024L * 1024L

    /**
     * 开始把日志同步写进 `dir/logs/session-<时间>.log`，并起一条后台刷盘线程。
     *
     * 写盘放在后台线程、每秒批量刷一次：日志调用发生在七条 socket 读线程上，
     * 在那里做文件 I/O 会把收流拖慢（音频会 «卡顿»，正是我们要查的现象之一）。
     *
     * @return 这一次用的文件（建不出来返回 null，不影响主流程）
     */
    @JvmStatic
    fun openSink(dir: File?): File? {
        logDir = dir
        val f = synchronized(SINK_LOCK) {
            newFileLocked(dir).also { sinkFile = it }
        }
        // 线程只起一条：以前每次 startFileSink 都 new 一条，轮转之后会变成
        // 「一次连接多条线程抢着写」—— 刷盘是攒批的，多线程只会让批次互相插队。
        val t = Thread(::sinkLoop, "applog-sink")
        t.isDaemon = true
        t.start()
        return f
    }

    /**
     * 换一个新文件，旧的立刻收尾。
     *
     * 顺序是有讲究的：**先把待落盘队列刷进旧文件，再切**。反过来的话，连接前最后
     * 那一秒的行（往往正好是「按了连接」这句）会落进新文件，旧文件反而像是断在半句上。
     *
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
            // 以前这里 sinkFile 为 null 就直接 return —— 现在 openSink 之后才可能有文件，
            // 清空/导出之间也可能短暂没文件，**不能退**，否则日志从此不再落盘。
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

    /** 立刻刷盘：导出、清空、换文件之前都要先来一下（否则最近 1 秒的行不在文件里）。 */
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

    /**
     * 只留最近 [SESSION_FILES] 个文件（含 [cur]）。
     *
     * 空文件直接删：开着调试但一次都没连过时，每次启动都会建一个只有几行、
     * 甚至一行的文件（调试关着时连缓冲都不写），它们会把 5 个名额占满。
     */
    private fun pruneLocked(cur: File?) {
        val all = logDir?.listFiles() ?: return
        // 按**路径**比，不按引用比：listFiles() 造出来的 File 和 cur 不是同一个对象，
        // 用 `!==` 会把「正在写的这个」也算成候选，然后按 5-1 的名额把最老的一个
        // （其实就少留了一个）删掉 —— 表面上只是少一个文件，查起来会以为是段位错乱。
        val curPath = cur?.absolutePath
        fun isCur(f: File) = curPath != null && curPath == f.absolutePath
        for (f in all) {
            if (f.isFile && !isCur(f) && f.length() == 0L) {
                f.delete()
            }
        }
        val rest = all.filter { it.isFile && !isCur(it) }.sortedByDescending { it.lastModified() }
        // cur 自己占一个名额，剩下的只留前 SESSION_FILES-1 个
        for (i in (SESSION_FILES - 1) until rest.size) {
            rest[i].delete()
        }
    }

    /** 磁盘上的连接日志，最新的在前（导出、面板「上次连接」都用这个顺序）。 */
    @JvmStatic
    fun sessionFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        return (dir.listFiles() ?: return emptyList())
            .filter { it.isFile }
            .sortedByDescending { it.lastModified() }
    }

    /**
     * 目录里最近写过的那个文件 —— 下次启动读「上次运行的尾巴」用。
     *
     * 只认**非空**的：上一轮如果是「开机 → 没连上就崩了」，会留下一个空的
     * 当前文件和一个有内容的上一轮文件，按名字/按修改时间都可能挑到空的那个。
     */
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
     * 标记「一次新连接开始」：面板从此默认只显示这之后的行，落盘也换新文件。
     *
     * 必须在**连接动作的第一行**调用（`DbgActivity.startSession` 的开头），
     * 这样「★ CarLink Monitor started」这类关键行才落在新的一段里。
     *
     * @return 本进程第几次连接（1 开始）
     */
    @JvmStatic
    fun beginSession(): Int {
        sessionNo++
        synchronized(LOCK) { sessionMark = BUFFER.size }
        // **第一次连接不换文件**：启动时 [openSink] 已经建好当期文件了，把「启动 → Env →
        // 解码引擎 → 第一次连接」留在同一个文件里才是完整现场。后面每一次连接再各自换一个。
        if (sessionNo > 1) {
            rotateSink()
        }
        return sessionNo
    }

    @JvmStatic
    fun hasSession(): Boolean = sessionNo > 0

    /** 本进程第几次连接（0 = 还没连过）。 */
    @JvmStatic
    fun sessionNumber(): Int = sessionNo

    /** 本次连接的全部日志（导出用）。 */
    @JvmStatic
    fun sessionText(): String = sessionTail(CAPACITY)

    /**
     * 清空：内存缓冲 + 磁盘上所有连接日志，然后立刻换一个空文件继续写。
     *
     * 不能只 `sinkFile = null` —— 刷盘线程会因此失去落点，之后一行都不再进文件，
     * 「清空」就变成了「静默关闭落盘」。
     *
     * @return 删掉的文件个数
     */
    @JvmStatic
    fun clearAll(): Int {
        // 先清内存、再动文件：两把锁**不许嵌套**。
        // emit() 的路径是 LOCK → PENDING，刷盘是 SINK_LOCK → PENDING —— 如果这里写成
        // SINK_LOCK → LOCK，就会和「beginSession 先拿 LOCK 再拿 SINK_LOCK」形成反向
        // 加锁顺序，赶上一次重连 + 一次清空就能把两个线程互锁死。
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

    /**
     * 文件名里的时间戳 `20261029-155008`。
     *
     * 每次新 new 一个 Calendar —— 它是可变对象、也不线程安全，本类的调用方横跨
     * 主线程与后台线程，共用一个实例迟早会拿到别人的日期。
     */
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
     * 读上一次运行留下的日志尾部（最多 `maxChars` 个字符）。
     *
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

    /** 最近 n 行。日志面板只显示尾部 —— 一屏塞 2000 行既卡又没人看。 */
    @JvmStatic
    fun tail(n: Int): String = slice(0, n)

    /**
     * **本次连接**的最近 n 行 —— 面板的默认视图。
     *
     * 起点是 [beginSession] 打的那个标记：上一次连接、上一次启动的几千行都不再参与，
     * 于是「这一次到底走到哪一步」不会被前面的内容挤掉。
     */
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

    /** 内存里现有多少行（zip 的 info.txt 会写它，判断「有没有东西可导」也看它）。 */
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
        // 闸门默认是开的：缓冲、落盘、界面推送一直跑（调试开关不管这里）。
        // 只有显式 [setRecord](false) 才会退化成「只留 logcat 一行」。
        if (!record) return
        synchronized(LOCK) {
            BUFFER.add(line)
            // 异常只打类名的话，现场等于没有 —— 「入队失败(NullPointerException)」这种行
            // 根本看不出是 media3 里哪一行炸的。这里把栈帧也塞进缓冲（界面和「复制」都能看到），
            // 只取前 12 层：再深也没人看，还占地方。
            //
            // 更要紧的是 **cause 链**：ExoPlayer 抛出来的 PlaybackException 只有一句
            // 「Unexpected runtime error」，真正的原因是它的 cause。1.6 那次
            // ERROR_CODE_FAILED_RUNTIME_CHECK 就是这么变成一个没有任何信息的黑盒的。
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
                // 标记是个下标，缓冲从头丢一行它就得跟着退一格 ——
                // 否则连接久了把标记顶出去，sessionTail 会从错位的地方开始切。
                if (sessionMark > 0) {
                    sessionMark--
                }
            }
        }
        listener?.onLine(line)
        // 落盘队列：同样的限长，进程被杀时最多丢 400 行
        synchronized(PENDING) {
            PENDING.add(line)
            while (PENDING.size > 400) {
                PENDING.pollFirst()
            }
        }
    }

    /**
     * 把异常链压成一行：`外层类: 消息 ← 内层类: 消息`。
     *
     * 只取类名与消息，最多 4 层 —— 一行日志里能看完的「为什么」，才是能用的「为什么」。
     */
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

    /**
     * 时间戳 `HH:mm:ss.SSS`。
     *
     * **为什么不用 SimpleDateFormat**：它**不是线程安全**的。本类的调用方横跨
     * 主线程和七条 socket 读线程，两个线程同时 `format()` 会抛
     * `ArrayIndexOutOfBoundsException` / `NumberFormatException` ——
     * 一行日志的前缀炸掉，异常就顺着调用栈把主线程带崩，在用户眼里就是「打开就闪退」。
     * 这里改成纯算术，任何线程调都不会出问题，也不用每次 new 对象。
     */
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
