package com.taksssss.carone

import java.util.ArrayList
import java.util.LinkedList

/**
 * 仪表投屏 7 寸的可靠 UDP 层（忠实移植自 CarWithin 的 Kcp.java，源头是 ikcp.c）。
 *
 * 线上格式与抓包一致：24 字节小端头 conv/cmd/frg/wnd/ts/sn/una/len，
 * cmd PUSH=81 上行、ACK=82 下行；重传、累积 ACK 和拥塞控制保持原算法，
 * 只保留发送侧需要的接口。纯 Kotlin/JDK，PC 自测可直接 new 出来跑。
 */
internal class ClusterKcp(
    private val conv: Long,
    private val output: (ByteArray, Int) -> Unit
) {
    private class Segment {
        var conv: Long = 0
        var cmd: Long = 0
        var frg: Long = 0
        var wnd: Long = 0
        var ts: Long = 0
        var sn: Long = 0
        var una: Long = 0
        var len: Long = 0
        var resendts: Long = 0
        var rto: Long = 0
        var fastack: Long = 0
        var xmit: Long = 0
        var data: ByteArray = ByteArray(0)
    }

    private var mtu = MTU_DEF
    private var mss = MTU_DEF - OVERHEAD
    private var state = 0
    private var sndUna: Long = 0
    private var sndNxt: Long = 0
    private var rcvNxt: Long = 0
    private var ssthresh: Long = THRESH_INIT.toLong()
    private var rxRttval = 0
    private var rxSrtt = 0
    private var rxRto = RTO_DEF
    private var rxMinRto = RTO_MIN
    private var sndWnd: Long = WND_SND.toLong()
    private var rcvWnd: Long = WND_RCV.toLong()
    private var rmtWnd: Long = WND_RCV.toLong()
    private var cwnd: Long = 0
    private var probe: Long = 0
    private var current: Long = 0
    private var interval: Long = 100
    private var tsFlush: Long = 100
    private var nodelay: Long = 0
    private var updated: Long = 0
    private var tsProbe: Long = 0
    private var probeWait: Long = 0
    private var incr: Long = 0
    private var fastresend = 0
    private var fastlimit = FASTACK_LIMIT
    private var nocwnd = false
    private var stream = false
    private var deadLink = DEADLINK

    private val sndQueue = LinkedList<Segment>()
    private val sndBuf = LinkedList<Segment>()
    private val rcvQueue = LinkedList<Segment>()
    private val rcvBuf = LinkedList<Segment>()
    private val acklist = ArrayList<LongArray>() // {sn, ts}
    private var buffer = ByteArray((MTU_DEF + OVERHEAD) * 3)

    private companion object {
        const val RTO_NDL = 30
        const val RTO_MIN = 100
        const val RTO_DEF = 200
        const val RTO_MAX = 60000
        const val CMD_PUSH = 81
        const val CMD_ACK = 82
        const val CMD_WASK = 83
        const val CMD_WINS = 84
        const val ASK_SEND = 1
        const val ASK_TELL = 2
        const val WND_SND = 32
        const val WND_RCV = 128
        const val MTU_DEF = 1400
        const val OVERHEAD = 24
        const val DEADLINK = 20
        const val THRESH_INIT = 2
        const val THRESH_MIN = 2
        const val PROBE_INIT = 7000
        const val PROBE_LIMIT = 120000
        const val FASTACK_LIMIT = 5
    }

    /** 32 位序列号差值按有符号 int 截断，Java 原样是 (int)(later-earlier)。 */
    private fun diff(later: Long, earlier: Long): Int = (later - earlier).toInt()

    private fun encode8u(p: ByteArray, off: Int, v: Int) {
        p[off] = v.toByte()
    }

    private fun encode16u(p: ByteArray, off: Int, v: Int) {
        p[off] = v.toByte()
        p[off + 1] = (v ushr 8).toByte()
    }

    private fun encode32u(p: ByteArray, off: Int, v: Long) {
        p[off] = v.toByte()
        p[off + 1] = (v ushr 8).toByte()
        p[off + 2] = (v ushr 16).toByte()
        p[off + 3] = (v ushr 24).toByte()
    }

    private fun decode8u(p: ByteArray, off: Int): Int = p[off].toInt() and 0xff

    private fun decode16u(p: ByteArray, off: Int): Int =
        (p[off].toInt() and 0xff) or ((p[off + 1].toInt() and 0xff) shl 8)

    private fun decode32u(p: ByteArray, off: Int): Long =
        (p[off].toLong() and 0xffL) or
            ((p[off + 1].toLong() and 0xffL) shl 8) or
            ((p[off + 2].toLong() and 0xffL) shl 16) or
            ((p[off + 3].toLong() and 0xffL) shl 24)

    /** Queue one application message (our private RTP packet) for reliable delivery. */
    fun send(data: ByteArray): Int {
        if (data.isEmpty()) {
            return -1
        }
        var offset = 0
        var size = data.size
        if (stream && !sndQueue.isEmpty()) {
            val last = sndQueue.getLast()
            if (last.len < mss.toLong()) {
                val capacity = (mss.toLong() - last.len).toInt()
                val extend = Math.min(size, capacity)
                val merged = ByteArray(last.len.toInt() + extend)
                System.arraycopy(last.data, 0, merged, 0, last.len.toInt())
                System.arraycopy(data, offset, merged, last.len.toInt(), extend)
                last.data = merged
                last.len = merged.size.toLong()
                last.frg = 0
                offset += extend
                size -= extend
            }
            if (size == 0) {
                return 0
            }
        }
        var count = if (size <= mss) 1 else (size + mss - 1) / mss
        if (count >= rcvWnd.toInt()) {
            return -2
        }
        if (count == 0) {
            count = 1
        }
        for (i in 0 until count) {
            val chunk = Math.min(size, mss)
            val seg = Segment()
            seg.data = ByteArray(chunk)
            System.arraycopy(data, offset, seg.data, 0, chunk)
            seg.len = chunk.toLong()
            seg.frg = if (stream) 0 else (count - i - 1).toLong()
            sndQueue.add(seg)
            offset += chunk
            size -= chunk
        }
        return 0
    }

    private fun updateAck(rtt: Int) {
        if (rxSrtt == 0) {
            rxSrtt = rtt
            rxRttval = rtt / 2
        } else {
            val delta = Math.abs(rtt - rxSrtt)
            rxRttval = (3 * rxRttval + delta) / 4
            rxSrtt = (7 * rxSrtt + rtt) / 8
            if (rxSrtt < 1) {
                rxSrtt = 1
            }
        }
        val rto = rxSrtt + Math.max(interval.toInt(), 4 * rxRttval)
        rxRto = Math.min(RTO_MAX, Math.max(rxMinRto, rto))
    }

    private fun shrinkBuf() {
        sndUna = if (sndBuf.isEmpty()) sndNxt else sndBuf.getFirst().sn
    }

    private fun parseAck(sn: Long) {
        if (diff(sn, sndUna) < 0 || diff(sn, sndNxt) >= 0) {
            return
        }
        for (i in sndBuf.indices) {
            val seg = sndBuf[i]
            if (sn == seg.sn) {
                sndBuf.removeAt(i)
                break
            }
            if (diff(sn, seg.sn) < 0) {
                break
            }
        }
    }

    private fun parseUna(una: Long) {
        sndBuf.removeIf { seg -> diff(una, seg.sn) > 0 }
    }

    private fun parseFastack(sn: Long, ts: Long) {
        if (diff(sn, sndUna) < 0 || diff(sn, sndNxt) >= 0) {
            return
        }
        for (seg in sndBuf) {
            if (diff(sn, seg.sn) < 0) {
                break
            } else if (sn != seg.sn && diff(seg.ts, ts) <= 0) {
                seg.fastack++
            }
        }
    }

    private fun ackPush(sn: Long, ts: Long) {
        acklist.add(longArrayOf(sn, ts))
    }

    private fun parseData(newseg: Segment) {
        val sn = newseg.sn
        if (diff(sn, rcvNxt + rcvWnd) >= 0 || diff(sn, rcvNxt) < 0) {
            return
        }
        var repeat = false
        var insert = rcvBuf.size
        for (i in rcvBuf.size - 1 downTo 0) {
            val seg = rcvBuf[i]
            if (seg.sn == sn) {
                repeat = true
                break
            }
            if (diff(sn, seg.sn) > 0) {
                insert = i + 1
                break
            }
            insert = i
        }
        if (!repeat) {
            rcvBuf.add(insert, newseg)
        }
        while (!rcvBuf.isEmpty()) {
            val seg = rcvBuf.getFirst()
            if (seg.sn == rcvNxt && rcvQueue.size.toLong() < rcvWnd) {
                rcvBuf.removeFirst()
                rcvQueue.add(seg)
                rcvNxt++
            } else {
                break
            }
        }
    }

    /** Feed a received UDP datagram (meter → phone on 5012), carrying ACK/UNA/window and any data. */
    fun input(data: ByteArray?): Int {
        val prevUna = sndUna
        var maxack: Long = 0
        var latestTs: Long = 0
        var flag = false
        if (data == null || data.size < OVERHEAD) {
            return -1
        }
        var offset = 0
        var size = data.size
        while (true) {
            if (size < OVERHEAD) {
                break
            }
            val c = decode32u(data, offset)
            if (c != conv) {
                return -1
            }
            val cmd = decode8u(data, offset + 4)
            val frg = decode8u(data, offset + 5)
            val wnd = decode16u(data, offset + 6)
            val ts = decode32u(data, offset + 8)
            val sn = decode32u(data, offset + 12)
            val una = decode32u(data, offset + 16)
            val len = decode32u(data, offset + 20)
            offset += OVERHEAD
            size -= OVERHEAD
            if (len > size.toLong() || len < 0) {
                return -2
            }
            if (cmd != CMD_PUSH && cmd != CMD_ACK && cmd != CMD_WASK && cmd != CMD_WINS) {
                return -3
            }
            rmtWnd = wnd.toLong()
            parseUna(una)
            shrinkBuf()
            if (cmd == CMD_ACK) {
                if (diff(current, ts) >= 0) {
                    updateAck(diff(current, ts))
                }
                parseAck(sn)
                shrinkBuf()
                if (!flag) {
                    flag = true
                    maxack = sn
                    latestTs = ts
                } else if (diff(sn, maxack) > 0) {
                    maxack = sn
                    latestTs = ts
                }
            } else if (cmd == CMD_PUSH) {
                if (diff(sn, rcvNxt + rcvWnd) < 0) {
                    ackPush(sn, ts)
                    if (diff(sn, rcvNxt) >= 0) {
                        val seg = Segment()
                        seg.conv = c
                        seg.cmd = cmd.toLong()
                        seg.frg = frg.toLong()
                        seg.wnd = wnd.toLong()
                        seg.ts = ts
                        seg.sn = sn
                        seg.una = una
                        seg.len = len
                        seg.data = ByteArray(len.toInt())
                        System.arraycopy(data, offset, seg.data, 0, len.toInt())
                        parseData(seg)
                    }
                }
            } else if (cmd == CMD_WASK) {
                probe = probe or ASK_TELL.toLong()
            }
            offset += len.toInt()
            size -= len.toInt()
        }
        if (flag) {
            parseFastack(maxack, latestTs)
        }
        if (diff(sndUna, prevUna) > 0 && cwnd < rmtWnd) {
            val mssl = mss.toLong()
            if (cwnd < ssthresh) {
                cwnd++
                incr += mssl
            } else {
                if (incr < mssl) {
                    incr = mssl
                }
                incr += (mssl * mssl) / incr + (mssl / 16)
                if ((cwnd + 1) * mssl <= incr) {
                    cwnd = (incr + mssl - 1) / (if (mssl > 0) mssl else 1)
                }
            }
            if (cwnd > rmtWnd) {
                cwnd = rmtWnd
                incr = rmtWnd * mssl
            }
        }
        return 0
    }

    private fun wndUnused(): Int =
        if (rcvQueue.size.toLong() < rcvWnd) (rcvWnd - rcvQueue.size).toInt() else 0

    fun flush() {
        if (updated == 0L) {
            return
        }
        val cur = current
        var change = 0
        var lost = false
        val seg = Segment()
        seg.conv = conv
        seg.cmd = CMD_ACK.toLong()
        seg.wnd = wndUnused().toLong()
        seg.una = rcvNxt

        var offset = 0
        // acks
        for (ack in acklist) {
            if (offset + OVERHEAD > mtu) {
                outputBuffer(offset)
                offset = 0
            }
            seg.sn = ack[0]
            seg.ts = ack[1]
            offset = encodeSeg(buffer, offset, seg)
        }
        acklist.clear()

        // window probe
        if (rmtWnd == 0L) {
            if (probeWait == 0L) {
                probeWait = PROBE_INIT.toLong()
                tsProbe = current + probeWait
            } else if (diff(current, tsProbe) >= 0) {
                if (probeWait < PROBE_INIT.toLong()) {
                    probeWait = PROBE_INIT.toLong()
                }
                probeWait += probeWait / 2
                if (probeWait > PROBE_LIMIT.toLong()) {
                    probeWait = PROBE_LIMIT.toLong()
                }
                tsProbe = current + probeWait
                probe = probe or ASK_SEND.toLong()
            }
        } else {
            tsProbe = 0
            probeWait = 0
        }
        if ((probe and ASK_SEND.toLong()) != 0L) {
            seg.cmd = CMD_WASK.toLong()
            if (offset + OVERHEAD > mtu) {
                outputBuffer(offset)
                offset = 0
            }
            offset = encodeSeg(buffer, offset, seg)
        }
        if ((probe and ASK_TELL.toLong()) != 0L) {
            seg.cmd = CMD_WINS.toLong()
            if (offset + OVERHEAD > mtu) {
                outputBuffer(offset)
                offset = 0
            }
            offset = encodeSeg(buffer, offset, seg)
        }
        probe = 0

        var cwndCap = Math.min(sndWnd, rmtWnd)
        if (!nocwnd) {
            cwndCap = Math.min(cwnd, cwndCap)
        }
        while (diff(sndNxt, sndUna + cwndCap) < 0) {
            if (sndQueue.isEmpty()) {
                break
            }
            val s = sndQueue.removeFirst()
            s.conv = conv
            s.cmd = CMD_PUSH.toLong()
            s.wnd = seg.wnd
            s.ts = cur
            s.sn = sndNxt++
            s.una = rcvNxt
            s.resendts = cur
            s.rto = rxRto.toLong()
            s.fastack = 0
            s.xmit = 0
            sndBuf.add(s)
        }

        val resent = if (fastresend > 0) fastresend else Int.MAX_VALUE
        val rtomin = if (nodelay == 0L) (rxRto shr 3).toLong() else 0L

        for (s in sndBuf) {
            var needsend = false
            if (s.xmit == 0L) {
                needsend = true
                s.xmit++
                s.rto = rxRto.toLong()
                s.resendts = cur + s.rto + rtomin
            } else if (diff(cur, s.resendts) >= 0) {
                needsend = true
                s.xmit++
                s.rto += if (nodelay == 0L) {
                    Math.max(s.rto, rxRto.toLong())
                } else {
                    (if (nodelay < 2) s.rto else rxRto.toLong()) / 2
                }
                s.resendts = cur + s.rto
                lost = true
            } else if (s.fastack >= resent.toLong() && (s.xmit <= fastlimit.toLong() || fastlimit <= 0)) {
                needsend = true
                s.xmit++
                s.fastack = 0
                s.resendts = cur + s.rto
                change++
            }
            if (needsend) {
                s.ts = cur
                s.wnd = seg.wnd
                s.una = rcvNxt
                val need = OVERHEAD + s.len.toInt()
                if (offset + need > mtu) {
                    outputBuffer(offset)
                    offset = 0
                }
                offset = encodeSeg(buffer, offset, s)
                if (s.len > 0) {
                    System.arraycopy(s.data, 0, buffer, offset, s.len.toInt())
                    offset += s.len.toInt()
                }
                if (s.xmit >= deadLink.toLong()) {
                    state = -1
                }
            }
        }
        if (offset > 0) {
            outputBuffer(offset)
        }

        if (change != 0) {
            val inflight = sndNxt - sndUna
            ssthresh = Math.max(inflight / 2, THRESH_MIN.toLong())
            cwnd = ssthresh + resent.toLong()
            incr = cwnd * mss.toLong()
        }
        if (lost) {
            ssthresh = Math.max(cwndCap / 2, THRESH_MIN.toLong())
            cwnd = 1
            incr = mss.toLong()
        }
        if (cwnd < 1) {
            cwnd = 1
            incr = mss.toLong()
        }
    }

    private fun encodeSeg(p: ByteArray, off: Int, s: Segment): Int {
        encode32u(p, off, s.conv)
        encode8u(p, off + 4, s.cmd.toInt())
        encode8u(p, off + 5, s.frg.toInt())
        encode16u(p, off + 6, s.wnd.toInt())
        encode32u(p, off + 8, s.ts)
        encode32u(p, off + 12, s.sn)
        encode32u(p, off + 16, s.una)
        encode32u(p, off + 20, s.len)
        return off + OVERHEAD
    }

    private fun outputBuffer(size: Int) {
        if (size == 0) {
            return
        }
        try {
            val packet = buffer.copyOf(size)
            output(packet, size)
        } catch (t: Throwable) {
            // 输出回调异常要暴露给调用方，包一层保持 Java 版的失败语义。
            throw RuntimeException(t)
        }
    }

    /** Java 版返回 void；这里顺手把下一个时钟返回给调用方，返回值不参与算法。 */
    fun update(now: Long): Long {
        current = now
        if (updated == 0L) {
            updated = 1
            tsFlush = current
        }
        var slap = diff(current, tsFlush)
        if (slap >= 10000 || slap < -10000) {
            tsFlush = current
            slap = 0
        }
        if (slap >= 0) {
            tsFlush += interval
            if (diff(current, tsFlush) >= 0) {
                tsFlush = current + interval
            }
            flush()
        }
        return check(now)
    }

    /** 用最近一次 update 的时刻查询下一次时钟，省去调用方再传一遍。 */
    fun check(): Long = check(current)

    fun check(currentMs: Long): Long {
        if (updated == 0L) {
            return currentMs
        }
        var tsFlushLocal = tsFlush
        if (diff(currentMs, tsFlushLocal) >= 10000 || diff(currentMs, tsFlushLocal) < -10000) {
            tsFlushLocal = currentMs
        }
        if (diff(currentMs, tsFlushLocal) >= 0) {
            return currentMs
        }
        val tmFlush = diff(tsFlushLocal, currentMs)
        var tmPacket = 0x7fffffffL
        for (s in sndBuf) {
            val d = diff(s.resendts, currentMs)
            if (d <= 0) {
                return currentMs
            }
            if (d < tmPacket) {
                tmPacket = d.toLong()
            }
        }
        var minimal = Math.min(tmPacket, tmFlush.toLong())
        if (minimal >= interval) {
            minimal = interval
        }
        return currentMs + minimal
    }

    /** Pull one reassembled application message (unused by the sender path, kept for completeness). */
    fun recv(): ByteArray? {
        if (rcvQueue.isEmpty()) {
            return null
        }
        val peeksize = peekSize()
        if (peeksize < 0) {
            return null
        }
        val out = ByteArray(peeksize)
        var pos = 0
        val recover = rcvQueue.size.toLong() >= rcvWnd
        while (!rcvQueue.isEmpty()) {
            val s = rcvQueue.removeFirst()
            System.arraycopy(s.data, 0, out, pos, s.len.toInt())
            pos += s.len.toInt()
            val last = s.frg == 0L
            if (last) {
                break
            }
        }
        while (!rcvBuf.isEmpty()) {
            val s = rcvBuf.getFirst()
            if (s.sn == rcvNxt && rcvQueue.size.toLong() < rcvWnd) {
                rcvBuf.removeFirst()
                rcvQueue.add(s)
                rcvNxt++
            } else {
                break
            }
        }
        if (rcvQueue.size.toLong() < rcvWnd && recover) {
            probe = probe or ASK_TELL.toLong()
        }
        return out
    }

    private fun peekSize(): Int {
        if (rcvQueue.isEmpty()) {
            return -1
        }
        val first = rcvQueue.getFirst()
        if (first.frg == 0L) {
            return first.len.toInt()
        }
        if (rcvQueue.size.toLong() < first.frg + 1) {
            return -1
        }
        var length = 0
        for (s in rcvQueue) {
            length += s.len.toInt()
            if (s.frg == 0L) {
                break
            }
        }
        return length
    }

    fun setNodelay(nodelayFlag: Int, intervalMs: Int, resend: Int, nc: Boolean) {
        nodelay = nodelayFlag.toLong()
        rxMinRto = if (nodelayFlag != 0) RTO_NDL else RTO_MIN
        interval = Math.max(10, Math.min(5000, intervalMs)).toLong()
        fastresend = resend
        nocwnd = nc
    }

    fun setWndSize(snd: Int, rcv: Int) {
        if (snd > 0) {
            sndWnd = snd.toLong()
        }
        if (rcv > 0) {
            rcvWnd = Math.max(rcv, WND_RCV).toLong()
        }
    }

    fun setMtu(value: Int) {
        if (value < OVERHEAD || value < 50) {
            return
        }
        mtu = value
        mss = value - OVERHEAD
        buffer = ByteArray((value + OVERHEAD) * 3)
    }

    fun setStream(value: Boolean) {
        stream = value
    }

    fun waitSnd(): Int = sndBuf.size + sndQueue.size

    fun getState(): Int = state

    fun getConv(): Long = conv

    fun getInterval(): Long = interval
}
