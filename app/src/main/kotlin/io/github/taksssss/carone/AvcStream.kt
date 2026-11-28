package io.github.taksssss.carone

import java.io.ByteArrayOutputStream

/**
 * H.264 拼帧：一帧会被切成多块发送，不能在第二块就收口；按码流里的图起点分帧。
 * 图起点 = VCL NAL（type 1/5）且 first_mb_in_slice == 0；时间戳是秒，分不出帧。
 * 块可能是 Annex-B / AVCC / 无起始码，依次尝试归一化，都不行则原样交给解码器。
 */
class AvcStream(private val sink: Sink?) {

    fun interface Sink {
        fun onAccessUnit(annexB: ByteArray, ts: Long, chunks: Int)
    }

    private val buf = ByteArrayOutputStream(256 * 1024)

    /** 每块结束位置（相对 buf 的绝对偏移，buf 前部丢弃时同步减）。 */
    private val chunkEnds = ArrayList<Int>()

    private var curTs = 0L
    private var absBase = 0L

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    /**
     * 最近一个 IDR 的完整 AU（含 SPS/PPS）：重建解码器后重放，避免干等对端下一个 IDR。
     */
    @Volatile
    private var lastIdr: ByteArray? = null

    /**
     * 换解码器/Surface 后打开：只放行关键帧，丢掉参考帧不存在的 P 帧。
     */
    @Volatile
    private var awaitKey = false
    private var keysWaited = 0

    /** 读线程写、界面线程读，必须 volatile（否则 HUD 一直显示 0）。 */
    @Volatile
    private var units = 0L

    @Volatile
    private var bytes = 0L

    /** 请求丢尾巴；任何线程可设，喂帧线程执行。 */
    @Volatile
    private var resync = false

    private var prefixNoted = 0
    private var avccNoted = 0
    private var rawNoted = 0
    private var forceNoted = 0
    private var leadNoted = 0
    private var splitNoted = 0

    /**
     * 下游 AU 是否自带 SPS/PPS：MediaCodec 必须带，浏览器 fMP4 不能带（参数集在 avcC 里）。
     */
    @Volatile
    var sinkWantsParams = true

    /**
     * 丢非参考 B 图：fMP4 的 PTS == DTS，B 图会按解码顺序显示，一动就花。
     * 只丢 nal_ref_idc == 0 的 B 图；参考 B 图丢不得，只能靠 ctts 还原（我们没有）。
     */
    @Volatile
    var dropNonRefB = false

    @Volatile
    private var bDropped = 0L

    /**
     * 见过的 B 图数（含参考 B）；seen 涨而 dropped 不涨说明是对端参考 B，丢不得。
     */
    @Volatile
    private var bSeen = 0L

    fun bDropped(): Long = bDropped

    fun bSeen(): Long = bSeen

    fun units(): Long = units

    fun bytes(): Long = bytes

    fun sps(): ByteArray? = sps

    fun pps(): ByteArray? = pps

    /** 最近一个 IDR（可能为 null）；切引擎/回前台后用它叫醒新解码器。 */
    fun lastIdr(): ByteArray? = lastIdr

    /**
     * 丢掉缓存关键帧：重放坏字节会把新解码器也带进「一帧不吐」的循环。
     */
    fun clearIdr() {
        lastIdr = null
    }

    /** 打开「只放行关键帧」的闸门（换解码器/换 Surface 之后调用）。 */
    fun awaitKeyframe() {
        keysWaited = 0
        awaitKey = true
    }

    /** 闸门是不是还关着（界面层用它决定要不要在提示栏里说「等关键帧」）。 */
    fun awaitingKey(): Boolean = awaitKey

    /** 已经为等关键帧丢掉了多少帧（0 表示闸门没起作用）。 */
    fun keysWaited(): Int = keysWaited

    /**
     * 喂一块。
     * @param ts 12 字节头里的时间戳（秒）；秒级精度分不出帧，只作辅助
     */
    fun feed(chunk: ByteArray?, ts: Long) {
        if (chunk == null || chunk.isEmpty()) {
            return
        }
        synchronized(this) {
            if (resync) {
                resync = false
                dropPending()
                // 丢半张图后关闸，从下一个关键帧重起步：半张图是后续所有 P 图的参考。
                awaitKey = true
                keysWaited = 0
                AppLog.i("AVC", "Dropped a half frame, resyncing at the next key frame (stream and parameter sets kept)")
            }
            if (buf.size() > 0 && startsNewPicture(chunk)) {
                // 这一块自己就是新图起点，缓冲里那张已收完：立即吐出，少等一块 = 少 33ms 延迟。
                flushAll()
            }
            buf.write(chunk, 0, chunk.size)
            bytes += chunk.size.toLong()
            chunkEnds.add(buf.size())
            curTs = ts
            rememberParameterSets(chunk)
            split()
        }
    }

    /** 收口当前帧（会话结束、切到停止时调用）。 */
    fun flush() {
        synchronized(this) { flushAll() }
    }

    /** 逐张吐出缓冲里完整的图（调用方保证完整）。 */
    private fun flushAll() {
        if (buf.size() <= 0) {
            return
        }
        val d = buf.toByteArray()
        val pics = pictureStarts(d)
        if (pics.isEmpty()) {
            dropPending()
            return
        }
        var from = pics[0]
        for (i in 1 until pics.size) {
            val to = pics[i]
            if (to > from) {
                emit(d, from, to, chunksUpTo(absBase + to))
                from = to
            }
        }
        emit(d, from, d.size, chunkEnds.size)
        dropPending()
    }

    /**
     * 请求丢半帧但保留 SPS/PPS：必须在喂帧线程执行，不能在调用方线程直接 reset 内部状态。
     */
    fun requestResync() {
        resync = true
    }

    /** @deprecated 语义同 [requestResync]，保留旧名字免得调用方漏改。 */
    @Deprecated("Use requestResync()")
    fun reset() {
        requestResync()
    }


    private fun dropPending() {
        absBase += buf.size()
        buf.reset()
        chunkEnds.clear()
    }

    /**
     * 在缓冲区里找图起点，逐张吐出完整的图，尾巴留着。
     * 图起点 = VCL type 1/5 且 first_mb=0；参数集/SEI 紧贴前面时起点算在最前那个 NAL。
     */
    private fun split() {
        val d = buf.toByteArray()
        val pics = pictureStarts(d)
        if (pics.size >= 2) {
            var from = pics[0]
            if (from > 0) {
                // 缓冲区开头是半张图的尾巴：丢掉，并关闸等下一张 IDR（后面那张 P 图参考的正是它）。
                if (leadNoted++ < 2) {
                    AppLog.i("AVC", "Discarded $from" + "B of residue before the picture start; "
                            + "waiting for the next key frame before feeding again")
                }
                awaitKey = true
                keysWaited = 0
            }
            for (i in 1 until pics.size) {
                val to = pics[i]
                if (to <= from) {
                    continue
                }
                emit(d, from, to, chunksUpTo(absBase + to))
                from = to
            }
            // 尾巴（最后一张还没收完的图）搬回缓冲区
            val keep = d.size - from
            absBase += from
            buf.reset()
            if (keep > 0) {
                buf.write(d, from, keep)
            }
            // 块边界跟着一起平移，否则下一轮算错块数。
            for (i in chunkEnds.indices) {
                chunkEnds[i] = chunkEnds[i] - from
            }
            return
        }
        if (buf.size() > MAX_PENDING) {
            if (forceNoted++ < 3) {
                AppLog.w("AVC", buf.size().toString() + "B buffered without finding the next picture start, "
                        + "flushing it as one frame (picture-start detection may have fallen behind)")
            }
            val all = buf.toByteArray()
            emit(all, 0, all.size, chunkEnds.size)
            dropPending()
        }
    }

    /** 结束位置 <= absEnd 的块数（顺便把它们从队列里摘掉）。 */
    private fun chunksUpTo(absEnd: Long): Int {
        var n = 0
        while (chunkEnds.isNotEmpty() && absBase + chunkEnds[0] <= absEnd) {
            chunkEnds.removeAt(0)
            n++
        }
        return n
    }

    /**
     * 吐出 d[from, to) 作为 AU；大段含多张图时拆开逐个发，合并 AU 会让硬解一帧不吐。
     */
    private fun emit(d: ByteArray, from: Int, to: Int, chunks: Int) {
        val len = to - from
        if (len < 4) {
            return
        }
        if (len >= BIG_AU) {
            val one = d.copyOfRange(from, to)
            val pics = pictureStarts(one)
            if (pics.size >= 2) {
                var prev = pics[0]
                for (i in 1 until pics.size) {
                    val at = pics[i]
                    if (at > prev) {
                        emitOne(one, prev, at, chunks)
                        prev = at
                    }
                }
                emitOne(one, prev, one.size, chunks)
                if (splitNoted++ < 3) {
                    AppLog.w("AVC", "This chunk actually holds " + pics.size + " pictures (" + len
                            + "B), feeding them separately (a merged chunk makes the hardware decoder "
                            + "output nothing)")
                }
                return
            }
        }
        emitOne(d, from, to, chunks)
    }

    private fun emitOne(d: ByteArray, from: Int, to: Int, chunks: Int) {
        val len = to - from
        if (len < 4) {
            return
        }
        val au = if (from == 0 && to == d.size) d else d.copyOfRange(from, to)
        val kind = kindOf(au)
        noteKind(kind)
        var norm: ByteArray = if (kind == 0) au else (normalize(au) ?: return)
        if (norm.size < 4) {
            return
        }
        // 必须是第一个 VCL 就是 IDR 才算干净关键帧，否则会缓存「P 尾巴 + IDR」。
        if (isBSlice(norm, false)) {
            bSeen++
            if (dropNonRefB) {
                if (isNonRefBSlice(norm)) {
                    bDropped++
                    return
                }
            }
        }
        val key = startsWithIdr(norm)
        if (key) {
            // 每张 IDR 都补自带 SPS/PPS：对端只在初始化第一帧带参数集，裸 type 5 会让解码器一帧不吐。
            // 拼帧层是两条通路共同上游，补一次下游全自洽。
            val withParams = prependParams(norm, sps, pps) ?: norm
            rememberKey(withParams)
            // 只在调用方要求时剥掉参数集（浏览器路要剥，本地路要留）。
            if (sinkWantsParams) {
                norm = withParams
            }
        }
        if (awaitKey) {
            if (!key) {
                keysWaited++
                if (keysWaited == 1 || keysWaited % 60 == 0) {
                    AppLog.i("AVC", "Still waiting for a key frame: dropped " + keysWaited
                            + " P-frames (without a reference frame they would only stall the decoder)")
                }
                return
            }
            awaitKey = false
            AppLog.i("AVC", "Key frame arrived (" + norm.size + "B, dropped " + keysWaited
                    + " frames meanwhile), feeding the decoder again")
        }
        units++
        sink?.onAccessUnit(norm, curTs, chunks)
    }

    /**
     * 存成叫醒新解码器的关键帧，自带 SPS/PPS（换引擎后 csd 是另一套对象）。
     */
    private fun rememberKey(au: ByteArray) {
        lastIdr = prependParams(au, sps, pps)
    }

    /** 缓存的关键帧，保证带 SPS/PPS。 */
    fun keyWithParams(): ByteArray? = lastIdr?.let { prependParams(it, sps, pps) }

    private fun rememberParameterSets(chunk: ByteArray) {
        if (sps == null) {
            val s = findNal(chunk, 7)
            if (s != null) {
                sps = s
                AppLog.i("AVC", "Cached SPS " + s.size + "B")
            }
        }
        if (pps == null) {
            val p = findNal(chunk, 8)
            if (p != null) {
                pps = p
                AppLog.i("AVC", "Cached PPS " + p.size + "B")
            }
        }
    }

    private fun noteKind(kind: Int) {
        if (kind == 1 && prefixNoted++ == 0) {
            AppLog.i("AVC", "Frame did not start with a start code, trimmed the leading bytes (logged once)")
        } else if (kind == 2 && avccNoted++ == 0) {
            AppLog.i("AVC", "Frame was AVCC formatted, converted to Annex-B")
        } else if (kind == 3 && rawNoted++ == 0) {
            AppLog.w("AVC", "Frame is neither Annex-B nor AVCC, passing it to the decoder as is (may show artefacts)")
        }
    }

    companion object {
        /** 单帧上限 8MB：超过即拼错，强制收口防吃光内存。 */
        private const val MAX_AU = 8 * 1024 * 1024

        /**
         * 攒到 1MB 还没等到第二张图就强制收口：正常一帧 10~200KB，无限攒 = 永不吐帧 = 黑屏。
         */
        private const val MAX_PENDING = 1024 * 1024

        /**
         * 大段门槛 48KB：超过多半是拼接边界漏了，再校验是否混了多张图。
         */
        private const val BIG_AU = 48 * 1024

        /**
         * 缓冲区里所有图起点（按出现顺序）：第一项是首图起点，第二项起才是安全切点。
         * 图起点 = VCL type 1/5 且 first_mb=0；参数集/SEI 紧贴前面时起点算在最前那个 NAL。
         */
        @JvmStatic
        fun pictureStarts(d: ByteArray): MutableList<Int> {
            val out = ArrayList<Int>()
            val ns = nals(d)
            if (ns.isEmpty()) {
                return out
            }
            var firstPic = -1
            var pendingNonVcl = -1
            for (r in ns) {
                val type = d[r[0]].toInt() and 0x1f
                val sc = startCodeOffset(d, r[0])
                if (type == 1 || type == 5) {
                    val newPic = firstMbInSlice(d, r[0], r[1]) == 0
                    val at = if (pendingNonVcl >= 0) pendingNonVcl else sc
                    if (firstPic < 0) {
                        // 开头的后继 slice 不算图起点，等到 first_mb=0 才吐，前面那截丢掉。
                        if (newPic) {
                            firstPic = at
                            out.add(at)
                        }
                    } else if (newPic && at > firstPic) {
                        out.add(at)
                    }
                    pendingNonVcl = -1
                } else if (pendingNonVcl < 0) {
                    // 非 VCL 先记着，可能是下一张图的开头。
                    pendingNonVcl = sc
                }
            }
            return out
        }

        /** NAL payload 起点之前的起始码偏移（3 或 4 字节）。 */
        @JvmStatic
        fun startCodeOffset(b: ByteArray, payload: Int): Int {
            if (payload >= 4 && b[payload - 4].toInt() == 0 && b[payload - 3].toInt() == 0
                && b[payload - 2].toInt() == 0 && b[payload - 1].toInt() == 1
            ) {
                return payload - 4
            }
            if (payload >= 3 && b[payload - 3].toInt() == 0 && b[payload - 2].toInt() == 0 && b[payload - 1].toInt() == 1) {
                return payload - 3
            }
            return payload
        }

        /**
         * 把 SPS/PPS 拼到 AU 前面（已带则原样返回）。
         * 必须 SPS 在前、PPS 在后：只补一半或顺序错了，解码器会忽略。
         * @param au Annex-B 的 AU
         * @param sps SPS（不含起始码）或 null
         * @param pps PPS（不含起始码）或 null
         */
        @JvmStatic
        fun prependParams(au: ByteArray?, sps: ByteArray?, pps: ByteArray?): ByteArray? {
            if (au == null || au.size < 5) {
                return au
            }
            val hasSps = findNal(au, 7) != null
            val hasPps = findNal(au, 8) != null
            if (hasSps && hasPps) {
                return au                     // 已经自洽，别重复塞
            }
            if (sps == null && pps == null) {
                return au
            }
            val extra = (if (sps == null) 0 else sps.size + 4) + (if (pps == null) 0 else pps.size + 4)
            val out = ByteArray(extra + au.size)
            var n = 0
            if (sps != null) {
                out[3] = 1                                    // 00 00 00 01
                System.arraycopy(sps, 0, out, 4, sps.size)
                n = 4 + sps.size
            }
            if (pps != null) {
                out[n + 3] = 1
                System.arraycopy(pps, 0, out, n + 4, pps.size)
                n += 4 + pps.size
            }
            System.arraycopy(au, 0, out, n, au.size)
            return out
        }

        /**
         * 是否以关键帧开头：第一个 VCL 就是 IDR（type 5），前面只允许参数集/SEI/AUD。
         */
        @JvmStatic
        fun startsWithIdr(au: ByteArray?): Boolean {
            if (au == null || au.size < 5) {
                return false
            }
            for (r in nals(au)) {
                val type = au[r[0]].toInt() and 0x1f
                if (type == 5) {
                    return true
                }
                if (type == 1) {
                    return false
                }
            }
            return false
        }

        /**
         * HEVC Annex-B 是否以 IRAP（NAL type 16~21）开头。
         * 高通 hevc 编码器关键帧不一定带 BUFFER_FLAG_KEY_FRAME，只能自己按 NAL type 判。
         * HEVC NAL header 2 字节，(byte0 >> 1) & 0x3f 为类型；VPS/SPS/PPS/SEI 跳过。
         */
        @JvmStatic
        fun startsWithHevcKeyframe(au: ByteArray?): Boolean {
            if (au == null || au.size < 7) {
                return false
            }
            for (r in nals(au)) {
                if (r[1] < 2) continue
                val type = (au[r[0]].toInt() shr 1) and 0x3f
                if (type == 32 || type == 33 || type == 34 || type == 39) continue // 参数集/SEI
                if (type == 0) continue // 未指定
                return type in 16..21
            }
            return false
        }

        /**
         * 前几个 NAL 类型 + 图数，如 "7,8,5,... (9 NALs / 3 pictures)"；供日志看 AU 是否干净。
         */
        @JvmStatic
        fun nalTypes(au: ByteArray?): String {
            if (au == null) {
                return "null"
            }
            val sb = StringBuilder()
            var n = 0
            var pics = 0
            for (r in nals(au)) {
                val type = au[r[0]].toInt() and 0x1f
                if (n < 6) {
                    if (n > 0) {
                        sb.append(',')
                    }
                    sb.append(type)
                }
                if ((type == 1 || type == 5) && firstMbInSlice(au, r[0], r[1]) == 0) {
                    pics++
                }
                n++
            }
            if (n > 6) {
                sb.append(",...")
            }
            // 单复数分开写，日志里一眼能看出关键帧是否健康。
            sb.append(" (").append(n).append(if (n == 1) " NAL / " else " NALs / ")
            sb.append(pics).append(if (pics == 1) " picture)" else " pictures)")
            return sb.toString()
        }

        /**
         * 粗判 IDR（nal_unit_type = 5）；不依赖 Android 类型，PC 自测也能用。
         */
        @JvmStatic
        fun isIdr(au: ByteArray?): Boolean {
            if (au == null) {
                return false
            }
            var i = 0
            while (i + 4 < au.size) {
                if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 1) {
                    if ((au[i + 3].toInt() and 0x1f) == 5) {
                        return true
                    }
                    i += 3
                } else if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 0 && au[i + 3].toInt() == 1) {
                    if (i + 4 < au.size && (au[i + 4].toInt() and 0x1f) == 5) {
                        return true
                    }
                    i += 4
                } else {
                    i++
                }
            }
            return false
        }

        /**
         * 这一块是否新图的开始：第一个 VCL 的 first_mb_in_slice == 0；没有 VCL 则不算。
         * 分帧看整段缓冲，不依赖此判据；日志和自测还在用。
         */
        @JvmStatic
        fun startsNewPicture(chunk: ByteArray): Boolean {
            for (r in nals(chunk)) {
                val off = r[0]
                val len = r[1]
                if (len < 1) {
                    continue
                }
                val type = chunk[off].toInt() and 0x1f
                if (type == 1 || type == 5) {
                    return firstMbInSlice(chunk, off, len) == 0
                }
            }
            return false
        }

        /**
         * 是否非参考 B 图：首个 VCL 为 type 1、nal_ref_idc == 0、slice_type % 5 == 1。
         */
        @JvmStatic
        fun isNonRefBSlice(au: ByteArray?): Boolean = isBSlice(au, true)

        /** 这张图是不是 B 图（`requireNonRef` = 还要 `nal_ref_idc == 0`）。 */
        @JvmStatic
        fun isBSlice(au: ByteArray?, requireNonRef: Boolean): Boolean {
            if (au == null) {
                return false
            }
            for (r in nals(au)) {
                val off = r[0]
                val len = r[1]
                if (len < 2) {
                    continue
                }
                val head = au[off].toInt() and 0xff
                val type = head and 0x1f
                if (type != 1) {
                    return false
                }
                if (requireNonRef && ((head ushr 5) and 3) != 0) {
                    return false
                }
                return sliceType(au, off, len) % 5 == 1
            }
            return false
        }

        /** 切片头里的 slice_type（0=P 1=B 2=I …）；读不出返回 -1。 */
        @JvmStatic
        fun sliceType(b: ByteArray, off: Int, len: Int): Int {
            // len 含 1 字节 NAL 头，至少还要 1 字节才读得出两个 ue。
            if (len < 2) {
                return -1
            }
            val rbsp = unescape(b, off + 1, minOf(off + len, off + 48))
            val bits = rbsp.size * 8
            var pos = 0
            fun bit(): Int {
                if (pos >= bits) {
                    return -1
                }
                val v = (rbsp[pos shr 3].toInt() shr (7 - (pos and 7))) and 1
                pos++
                return v
            }
            fun ue(): Int {
                var lz = 0
                while (true) {
                    val v = bit()
                    if (v < 0) {
                        return -1
                    }
                    if (v == 1) {
                        break
                    }
                    if (++lz > 31) {
                        return -1
                    }
                }
                var value = 0
                for (i in 0 until lz) {
                    val v = bit()
                    if (v < 0) {
                        return -1
                    }
                    value = (value shl 1) or v
                }
                return ((1L shl lz) - 1 + value).toInt()
            }
            if (ue() < 0) {
                return -1            // first_mb_in_slice
            }
            return ue()
        }

        /** NAL 里 first_mb_in_slice 的值；读不出返回 -1。 */
        @JvmStatic
        fun firstMbInSlice(b: ByteArray, off: Int, len: Int): Int {
            if (len < 2) {
                return -1
            }
            val rbsp = unescape(b, off + 1, minOf(off + len, off + 33))
            var pos = 0
            var lz = 0
            val bits = rbsp.size * 8
            while (pos < bits) {
                val v = (rbsp[pos shr 3].toInt() shr (7 - (pos and 7))) and 1
                pos++
                if (v == 1) {
                    break
                }
                if (++lz > 31) {
                    return -1
                }
            }
            if (pos >= bits) {
                return -1
            }
            var value = 0
            for (i in 0 until lz) {
                if (pos >= bits) {
                    return -1
                }
                value = (value shl 1) or ((rbsp[pos shr 3].toInt() shr (7 - (pos and 7))) and 1)
                pos++
            }
            return ((1L shl lz) - 1 + value).toInt()
        }

        /** 一段 Annex-B 里所有 NAL 的 {起点, 长度}（不含起始码）。 */
        @JvmStatic
        fun nals(b: ByteArray): MutableList<IntArray> {
            val out = ArrayList<IntArray>()
            var i = 0
            while (i + 3 < b.size) {
                val sc = indexOfStartCode(b, i)
                if (sc < 0) {
                    break
                }
                val payload = sc + if (b[sc + 2].toInt() == 1) 3 else 4
                val next = indexOfStartCode(b, payload)
                var end = if (next < 0) b.size else next
                while (end > payload && b[end - 1].toInt() == 0) {
                    end--
                }
                if (end > payload) {
                    out.add(intArrayOf(payload, end - payload))
                }
                if (next < 0) {
                    break
                }
                i = next
            }
            return out
        }

        @JvmStatic
        fun normalize(au: ByteArray): ByteArray {
            if (startsWithStartCode(au, 0)) {
                return au
            }
            val idx = indexOfStartCode(au, 0)
            if (idx > 0) {
                return au.copyOfRange(idx, au.size)
            }
            val avcc = avccToAnnexB(au)
            return avcc ?: au
        }

        /** 归一化方式：0=原生 Annex-B，1=裁了前导字节，2=AVCC 转换，3=原样放行。 */
        @JvmStatic
        fun kindOf(au: ByteArray): Int {
            if (startsWithStartCode(au, 0)) {
                return 0
            }
            if (indexOfStartCode(au, 0) > 0) {
                return 1
            }
            return if (avccToAnnexB(au) != null) 2 else 3
        }

        /** 从 off 开始找第一个 00 00 01（00 00 00 01 也命中），找不到返回 -1。 */
        @JvmStatic
        fun indexOfStartCode(b: ByteArray, off: Int): Int {
            var i = maxOf(0, off)
            while (i + 2 < b.size) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                    return i
                }
                i++
            }
            return -1
        }

        @JvmStatic
        fun startsWithStartCode(b: ByteArray?, off: Int): Boolean {
            if (b == null || off + 3 > b.size) {
                return false
            }
            if (b[off].toInt() == 0 && b[off + 1].toInt() == 0 && b[off + 2].toInt() == 1) {
                return true
            }
            return off + 4 <= b.size && b[off].toInt() == 0 && b[off + 1].toInt() == 0
                    && b[off + 2].toInt() == 0 && b[off + 3].toInt() == 1
        }

        /** AVCC（4 字节大端长度前缀）→ Annex-B；走不完返回 null。 */
        @JvmStatic
        fun avccToAnnexB(au: ByteArray): ByteArray? {
            var off = 0
            var count = 0
            val out = ByteArrayOutputStream(au.size + 64)
            while (off + 4 <= au.size) {
                val len = ((au[off].toLong() and 0xff) shl 24) or ((au[off + 1].toLong() and 0xff) shl 16) or
                        ((au[off + 2].toLong() and 0xff) shl 8) or (au[off + 3].toLong() and 0xff)
                off += 4
                if (len <= 0 || off + len > au.size) {
                    return null
                }
                out.write(0)
                out.write(0)
                out.write(0)
                out.write(1)
                out.write(au, off, len.toInt())
                off += len.toInt()
                count++
            }
            if (count == 0 || off != au.size) {
                return null
            }
            return out.toByteArray()
        }

        /** 在 Annex-B 里找指定 nal_unit_type 的 NAL（不含起始码，含 1 字节 NAL 头）。 */
        @JvmStatic
        fun findNal(annexB: ByteArray?, type: Int): ByteArray? {
            if (annexB == null) {
                return null
            }
            for (r in nals(annexB)) {
                if ((annexB[r[0]].toInt() and 0x1f) == type) {
                    return annexB.copyOfRange(r[0], r[0] + r[1])
                }
            }
            return null
        }

        /** 去掉防竞争字节（00 00 03 → 00 00）。 */
        @JvmStatic
        fun unescape(b: ByteArray, from: Int, to: Int): ByteArray {
            if (to <= from) {
                return ByteArray(0)
            }
            val out = ByteArray(to - from)
            var n = 0
            var zeros = 0
            for (i in from until to) {
                val v = b[i].toInt() and 0xff
                if (zeros >= 2 && v == 3) {
                    zeros = 0
                    continue
                }
                out[n++] = v.toByte()
                zeros = if (v == 0) zeros + 1 else 0
            }
            return out.copyOf(n)
        }
    }
}
