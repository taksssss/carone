package com.taksss.carlinkmonitor

import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 浏览器画面的 **WebRTC 直通轨道**：对端的 H.264 不重编码，直接打成 RTP 发出去。
 *
 * ## 为什么不再自己编一遍
 *
 * 之前那条是「解码器解到 OES 纹理 → 硬件编码器再编一次 → WebRTC」。现场实测
 * `outbound-rtp fps=13`，而源是 30fps —— 多一次重编码纯属自找卡顿，还多背 12MB 的
 * libwebrtc。现在用的是 wheelplay 的做法（libdatachannel 直通），帧率就是源的帧率。
 *
 * ## 队列与恢复
 *
 * 参考链是 H.264 的命门：丢一张 P 图，后面每一张都贴错参考，一路花到下一个 IDR。
 * 所以队列**要么完整送出，要么整段丢掉、等下一个关键帧**：
 *
 * - 队列有帧数上限和字节上限，超了就 `clear()` 并把闸门关上（`keyOnly`）；
 * - native 的 `send()` 返回 false（发送侧拥塞）时同样清队列、关闸门；
 * - 闸门关着的时候只放行关键帧，放行即打开。
 *
 * 关闸门之后**不会主动向对端要 IDR** —— CarLife 协议里没有这条命令（xcertplay 能要，
 * 我们这边只能等它自己发，实测 3~15 秒一次）。
 */
internal class RtcStream(
    private val profile: String,
    private val parameters: ByteArray,
    private val onOffer: (String) -> Unit,
    private val onConnected: () -> Unit,
    private val onLost: (String) -> Unit
) {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "carlinkmonitor-rtc").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val queue = ArrayDeque<Frame>()
    private var queueBytes = 0L

    /**
     * 闸门：**从关键帧起步**。
     *
     * 刚连上时不能直接把 P 帧发过去 —— 浏览器那边没有参考帧，收到也是丢。
     * 一开始就关着，等第一个 IDR 再把闸门打开。
     */
    private var keyOnly = true
    private var scheduled = false
    private var handle = 0L
    private var native: RtcNative? = null
    private var ptsOrigin = 0L
    private var sent = 0L
    private var dropped = 0L

    /** 对端真的连上了没有（native 的 `connected` 事件）。 */
    @Volatile
    var connected = false
        private set

    /** 已经发出去多少帧（诊断用）。 */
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
                            // 从下一个 IDR 开始发（收到 P 帧也解不出来）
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
                            // CarLife 没有「给个关键帧」这条命令：只能等对端自己发 IDR
                            AppLog.i("RTC", "The receiver asked for a key frame (waiting for the next IDR)")
                        }
                    }
                }
            }
            handle = native!!.create(profile)
            native!!.begin(handle)
        }
    }

    fun answer(sdp: String) = execute { if (handle != 0L) native?.answer(handle, sdp) }

    /**
     * 收到一帧压缩帧。
     *
     * 从 VIDEO 通道的读线程调用，只入队 —— 真正的发送在 [worker] 上。
     */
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
                // 整段丢：半截 GOP 送过去只会让对端一路花，不如从下一个 IDR 重新开始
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
        // 一批最多 6 帧：别让 answer / close 这类任务被生产端饿死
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
                // 发送侧拥塞：同样整段丢、等关键帧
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
            // 线程池已经关了：native 资源留给进程退出时回收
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
            // 已经关了，忽略
        }
    }

    companion object {
        /** 队列上限：6 帧 ≈ 200ms，再多就是延迟不是画质。 */
        private const val MAX_FRAMES = 6

        /** 字节上限 2MiB：一帧 1080p 关键帧可能 200KB，别让队列把内存吃掉。 */
        private const val MAX_BYTES = 2L * 1024 * 1024
    }
}
