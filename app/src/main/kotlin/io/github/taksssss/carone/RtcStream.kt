package io.github.taksssss.carone

import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 浏览器画面的 WebRTC 直通轨道：对端 H.264 不重编码，直接打成 RTP 发送。
 * H.264 丢 P 帧会一路花到下一个 IDR，队列要么完整送出、要么整段丢、等下一个关键帧。
 * 关闸后不主动要 IDR（CarLife 协议无此命令），只能等对端自己发。
 */
internal class RtcStream(
    private val profile: String,
    private val parameters: ByteArray,
    private val onOffer: (String) -> Unit,
    private val onConnected: () -> Unit,
    private val onLost: (String) -> Unit
) {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "carone-rtc").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val queue = ArrayDeque<Frame>()
    private var queueBytes = 0L

    /** 闸门：只放行关键帧；连上后从第一个 IDR 开始发。 */
    private var keyOnly = true
    private var scheduled = false
    private var handle = 0L
    private var native: RtcNative? = null
    private var ptsOrigin = 0L
    private var sent = 0L
    private var dropped = 0L

    /** 对端是否连上（native 的 connected 事件）。 */
    @Volatile
    var connected = false
        private set

    /** 已发帧数（诊断用）。 */
    fun sentFrames(): Long = sent

    private class Frame(val data: ByteArray, val key: Boolean, val ptsUs: Long)

    fun start() {
        execute {
            native = RtcNative { kind, value ->
                execute {
                    when (kind) {
                        "offer" -> onOffer(value)
                        "connected" -> {
                            connected = true
                            synchronized(lock) {
                                queue.clear()
                                queueBytes = 0
                                keyOnly = true
                            }
                            AppLog.i("RTC", "Direct stream connected (" + profile + ")")
                            onConnected()
                        }
                        "disconnected" -> {
                            if (connected) {
                                AppLog.w("RTC", "Direct stream disconnected, waiting for it to recover")
                            }
                            connected = false
                            synchronized(lock) {
                                queue.clear()
                                queueBytes = 0
                                keyOnly = true
                            }
                            onLost("disconnected")
                        }
                        "failed" -> onLost("failed")
                        "keyframe" -> {
                            // 对端 PLI：直传档无法强制出帧，只能等下一个 IDR。
                            AppLog.i("RTC", "The receiver asked for a key frame (waiting for the next IDR)")
                        }
                    }
                }
            }
            handle = native!!.create(profile, false)
            native!!.begin(handle)
        }
    }

    fun answer(sdp: String) = execute { if (handle != 0L) native?.answer(handle, sdp) }

    /** 收到一帧压缩帧：VIDEO 读线程调用，只入队，发送在 worker。 */
    fun frame(au: ByteArray, key: Boolean, ptsUs: Long) {
        if (closed.get() || !connected) {
            return
        }
        synchronized(lock) {
            if (closed.get()) {
                return
            }
            if (keyOnly && !key) {
                return
            }
            keyOnly = false
            if (queue.size >= MAX_FRAMES || queueBytes + au.size > MAX_BYTES) {
                // 整段丢，从下一个 IDR 重新开始。
                dropped += queue.size.toLong()
                queue.clear()
                queueBytes = 0
                keyOnly = true
                if (!key) {
                    return
                }
            }
            queue.addLast(Frame(au, key, ptsUs))
            queueBytes += au.size
            if (!scheduled) {
                scheduled = true
                execute(::drain)
            }
        }
    }

    private fun drain() {
        // 一批最多 6 帧，避免饿死其它任务。
        repeat(6) {
            val next = synchronized(lock) {
                if (closed.get()) {
                    scheduled = false
                    return
                }
                val f = queue.pollFirst() ?: run {
                    scheduled = false
                    return
                }
                queueBytes -= f.data.size
                f
            }
            if (ptsOrigin == 0L) {
                ptsOrigin = next.ptsUs
            }
            val ts90 = (next.ptsUs - ptsOrigin) * 90 / 1000
            val n = native
            val ok = try {
                n?.send(handle, next.data, if (next.key) parameters else null, ts90) == true
            } catch (t: Throwable) {
                AppLog.w("RTC", "Sending a frame failed: " + t.javaClass.simpleName)
                false
            }
            if (ok) {
                sent++
            } else {
                synchronized(lock) {
                    queue.clear()
                    queueBytes = 0
                    keyOnly = true
                }
                dropped++
                AppLog.w("RTC", "Send rejected, dropping to the next IDR")
            }
        }
        execute(::drain)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        connected = false
        synchronized(lock) {
            queue.clear()
            queueBytes = 0
        }
        try {
            worker.execute {
                if (handle != 0L) {
                    native?.destroy(handle)
                    handle = 0L
                }
                native = null
            }
        } catch (t: Throwable) {
            val ignored = t
        }
        worker.shutdown()
        AppLog.i("RTC", "Direct stream closed (sent " + sent + " frames, dropped " + dropped + ")")
    }

    private fun execute(task: () -> Unit) {
        if (closed.get()) {
            return
        }
        try {
            worker.execute {
                if (!closed.get()) {
                    try {
                        task()
                    } catch (t: Throwable) {
                        AppLog.w("RTC", "Direct stream task failed: " + t.javaClass.simpleName
                                + (t.message?.let { ": " + it } ?: ""))
                        onLost("exception")
                    }
                }
            }
        } catch (t: RejectedExecutionException) {
        }
    }

    companion object {
        /** 6 帧 ≈ 200ms，再多就是延迟。 */
        private const val MAX_FRAMES = 6

        /** 2MiB：一帧 1080p 关键帧可能 200KB，别让队列吃内存。 */
        private const val MAX_BYTES = 2L * 1024 * 1024
    }
}
