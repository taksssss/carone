package com.taksss.carlinkmonitor

import java.io.ByteArrayOutputStream

/**
 * H.264 码流拼帧 —— 给本机解码器（Surface 显示）用的版本。
 *
 * **为什么不能「见到第二个 VCL 就收口」**：CarLife 一帧是**切成好几块**发过来的，
 * 日志里三块同一个秒级时间戳：
 * ```
 *   RX: VIDEO id=0x20001 len=8256 ts=1792480110 …
 *   RX: VIDEO id=0x20001 len=5152 ts=1792480110 …
 *   RX: VIDEO id=0x20001 len=4960 ts=1792480110 …
 * ```
 * 按块收口等于把一帧拆成三帧交给解码器 —— 缺片的帧只会花屏。
 *
 * ### 分帧方式：不看块边界，只看码流本身
 *
 * 若「拿这一块去猜它是不是新图的开始」，猜错就把两块接进同一个 AU、之后**边界永远错位**：
 * 解码器收到的是「上一张图的尾巴 + 这一张图的头」，它不会报错，只是**一声不响地一帧都不吐**。
 * 真机上表现为「切出去再回来一整块黑屏，日志里什么异常都没有」，而且自己永远好不了。
 *
 * 现在的做法是把收到的字节攒起来，然后**在缓冲区里找图起点**：
 * 每看到第二个（及以后的）图起点，就把前一张图整段吐出去，尾巴留在缓冲里等下一块。
 * 于是分帧结果与「一块切在哪个字节」彻底无关，块怎么切都不会错位。
 *
 * 时间戳不能用来分帧：它是秒（1792480110 就是 Unix 秒），一秒内的三十帧全是同一个值。
 * 真正可靠的边界是 slice 头里的 **first_mb_in_slice** —— 等于 0 表示这是「一张新图的第一个宏块」。
 *
 * 归一化：块可能是 Annex-B、AVCC，也可能因为「只是切片的一段」而没有起始码。
 * 三条依次试，都不成就原样交给解码器 —— 屏幕上有画面比日志干净重要。
 */
class AvcStream(private val sink: Sink?) {

    fun interface Sink {
        fun onAccessUnit(annexB: ByteArray, ts: Long, chunks: Int)
    }

    private val buf = ByteArrayOutputStream(256 * 1024)

    /** 每个块的结束位置（相对 buf 的绝对偏移，buf 前面被丢掉时同步减去）。 */
    private val chunkEnds = ArrayList<Int>()

    private var curTs = 0L
    private var absBase = 0L

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    /**
     * 最近一个 IDR 的完整 AU（含 SPS/PPS 前缀）。
     *
     * 只用来「叫醒」新建的解码器：解码器只认关键帧起步，而切引擎、切后台回来都会
     * 重建解码器 —— 没有它就只能等对端下一个 IDR，用户看到的就是黑屏。
     * 重放一帧旧画面，好过黑着。
     */
    @Volatile
    private var lastIdr: ByteArray? = null

    /**
     * 只放行「以关键帧开头」的 AU —— 换 Surface / 换引擎之后必须打开。
     *
     * 硬解只认 IDR 起步。以前换解码器之后是把队列里剩下的 P 帧接着往里灌，
     * 硬解收到一张**参考帧不存在的 P 图**不会报错，只会从此安静地一帧都不吐
     * （真机上就是「切回来黑屏，换解码器、换 Surface、换引擎全都救不回来」）。
     * 现在换解码器时打开这个闸门，P 帧直接丢掉，只等对端下一个 IDR
     * （CarLife 大约 1~2 秒一个，比永久黑屏划算得多）。
     */
    @Volatile
    private var awaitKey = false
    private var keysWaited = 0

    /** 累计收口帧数 / 字节数：读线程写、界面线程读，必须 volatile（否则 HUD 可能一直显示 0）。 */
    @Volatile
    private var units = 0L

    @Volatile
    private var bytes = 0L

    /** 请求丢尾巴（任何线程都可以设，真正执行在喂帧线程里）。 */
    @Volatile
    private var resync = false

    private var prefixNoted = 0
    private var avccNoted = 0
    private var rawNoted = 0
    private var forceNoted = 0
    private var leadNoted = 0
    private var splitNoted = 0

    /**
     * 送给下游的 AU 要不要自带 SPS/PPS。
     *
     * 本地 MediaCodec 必须带（喂裸 type 5 它一帧都不吐，见 [emitOne] 里那段）；
     * 浏览器那条路**不能带** —— 参数集在 init segment 的 avcC 里，样本里再来一份
     * 等于让解码器每个 IDR 重新解析一次参数集。
     */
    @Volatile
    var sinkWantsParams = true

    /**
     * 丢掉「非参考的 B 图」。
     *
     * **浏览器那条路必须打开。** H.264 的 B 图解码顺序和显示顺序不一样（要靠
     * `ctts` 的交错偏移还原），而我们这套 fMP4 每个样本的 PTS 就等于 DTS ——
     * 于是 B 图会被**按解码顺序显示**：静态画面没有 B 图，一有动作就冒出一堆，
     * 看起来就是「一动就花/画面撕裂」。
     *
     * 非参考 B 图（`nal_ref_idc == 0`）**永远不会被别的图参考**，直接不送出去：
     * 剩下的 I/P 图解码顺序就等于显示顺序，画面干净；代价是这类帧被省掉，
     * 运动稍微不那么顺。
     */
    @Volatile
    var dropNonRefB = false

    /** 被省掉的非参考 B 图数量。 */
    @Volatile
    private var bDropped = 0L

    /**
     * 见过的 B 图数量（**含被参考的那种**）。
     *
     * 和 [bDropped] 一起看：`seen` 涨而 `dropped` 不涨，说明对端用的是「参考 B 图」，
     * 丢不得 —— 那种情况只能靠 `ctts` 还原显示顺序，我们没有。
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
     * 把缓存的关键帧扔掉。
     *
     * 什么时候必须扔：一次「重放旧关键帧 → 解码器一帧都不吐」之后。这时那个缓存的
     * 字节多半已经不是一张干净的图了（拼接边界错过一次就永远是错的），再重放一次
     * 只会把新解码器也带进同一个坑 —— 只换解码器走不出这个循环：换 5 个实例、
     * 换 1 次 media3、换 1 次 SurfaceView，每次都先喂同一段坏字节。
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
     *
     * @param ts 12 字节头里的时间戳（秒）。只作辅助信号 —— 秒级精度分不出帧。
     */
    fun feed(chunk: ByteArray?, ts: Long) {
        if (chunk == null || chunk.isEmpty()) {
            return
        }
        synchronized(this) {
            if (resync) {
                resync = false
                dropPending()
                // **丢掉的那半张图，是后面所有 P 图的参考。**
                // 只把半张图扔掉、接着喂下一张 P 图，等于让它贴在一个不存在的参考上 ——
                // 屏幕上就是花屏，而且会一路传下去直到下一个 IDR。所以顺手关闸：
                // 从下一个关键帧重新起步（画面定格一下，但不花）。
                awaitKey = true
                keysWaited = 0
                AppLog.i("AVC", "Dropped a half frame, resyncing at the next key frame (stream and parameter sets kept)")
            }
            if (buf.size() > 0 && startsNewPicture(chunk)) {
                // 正常情况（CarLife 一块就是一张图）：这一块自己就是新图的开始，
                // 说明缓冲里那张图已经收完了 —— 立刻吐出去。不等「下一块」才收口，
                // 少等一块 = 少 33ms 延迟，这在车联上是能感觉出来的。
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

    /** 把缓冲里所有完整的图逐张吐出去（调用方保证它们都是完整的）。 */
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
     * 丢掉「攒到一半的那一帧」，但**保留** SPS/PPS —— 从下一个图起点重新对齐。
     *
     * **必须走这个，不能直接改内部状态**：切引擎、切后台回来都是在主线程调用的，
     * 而 [feed] 跑在 VIDEO 通道的读线程上。以前直接在调用方线程里
     * `buf.reset() + has=false`，正好撞上读线程写到一半时就会留下「buf 里有数据但
     * has=false」的错位状态 —— 之后每一帧都由「上一张的尾巴 + 这一张的头」拼成，
     * 解码器不报错、只是再也不出画。切引擎后定住就是这个。
     */
    fun requestResync() {
        resync = true
    }

    /** @deprecated 语义同 [requestResync]，保留旧名字免得调用方漏改。 */
    @Deprecated("Use requestResync()")
    fun reset() {
        requestResync()
    }

    // ------------------------------------------------------------ 内部

    private fun dropPending() {
        absBase += buf.size()
        buf.reset()
        chunkEnds.clear()
    }

    /**
     * 在缓冲区里找「图起点」，把完整的图逐张吐出去，尾巴留着。
     *
     * 图起点 = 一个 VCL NAL（type 1/5）且 `first_mb_in_slice == 0`，并且前面已经
     * 出现过 VCL。参数集 / SEI 紧贴在图前面时，起点算在最前面的那个 NAL 上（这样吐出去的
     * AU 自带 SPS/PPS，解码器跨流也能自己认出来）。
     */
    private fun split() {
        val d = buf.toByteArray()
        val pics = pictureStarts(d)
        if (pics.size >= 2) {
            var from = pics[0]
            if (from > 0) {
                // 缓冲区开头是一张图的「尾巴」（换 Surface / 换引擎时正好切在帧中间）：
                // 丢掉它。半张图喂给硬解的后果不是花屏，而是**它一帧都不再吐**。
                //
                // 但**后面紧跟的那张也不能喂**：它参考的正是这张被丢掉的图。
                // 喂进去硬解不报错，只会把残差贴在错的参考上 —— 花屏，而且一路传到
                // 下一个 IDR。所以这里也关闸，等一个关键帧。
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
            // 剩下的块边界是相对旧缓冲区首的 —— 跟着一起平移，否则下一轮会算错块数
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
     * 吐出一段（d[from, to)）作为 AU。
     *
     * 大段会先校验一遍：如果里面其实有**两张以上**的图（图起点识别漏了一次），
     * 就当场拆成一张一个 AU 再发。硬解吃到「多张图拼成的 AU」不报错，只是安静地
     * 一帧都不吐 —— 这类问题在外面看不见，只能在这一层挡住。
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
        // 必须是「第一个 VCL 就是 IDR」才算干净的关键帧。以前用「里面含 IDR」，
        // 于是「P 图的尾巴 + 下一张 IDR」也会被缓存成关键帧，重放时先给解码器一张
        // 没有参考帧的 P 图 —— 它不报错，只是再也不吐帧。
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
            // 每一张 IDR 都补成自带 SPS/PPS —— 不只是「缓存起来供重放的那一份」。
            //
            // 对端只在「视频初始化的第一帧」把参数集塞进流里，之后每个 IDR 都是裸的
            // type 5。实机证据：喂 `7,8,5` 的每一次都立刻出画，喂裸 `5`
            // 的每一次都是「接受输入、一帧不吐、不报错」。两条通路都栽在这上面 ——
            // 本地 MediaCodec 的闸门放行第一帧（02:03:55.010 的确是 `5`）与 media3
            // 的队列首帧（推入 81 出画 0）都是裸的。
            //
            // 所以补在这里：拼帧层是两条通路唯一的共同上游，补一次，下游全是自洽的 AU。
            // 重复一个合法的 SPS/PPS 只多二十几个字节，每个 IDR 才补一次。
            val withParams = prependParams(norm, sps, pps) ?: norm
            rememberKey(withParams)
            // **送给页面的那份不带参数集**（见 [sinkWantsParams]）：
            // 页面侧必须自己把参数集交给解码器 —— MSE 靠 init segment 的 avcC，
            // WebCodecs 靠 configure() 的 description（173 章补的；缺了它裸 IDR 会
            // 「收下 chunk、一帧不吐、还不报错」）。样本里再夹一份 SPS/PPS 会让
            // 解码器在每个 IDR 上重新解析参数集 —— 有的实现会顺手重建解码器，
            // 画面就是「每隔几秒闪一下/花一块」。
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
     * 把这一段存成「叫醒新解码器用的关键帧」，并且**自带 SPS/PPS**。
     *
     * 自带参数集很重要：换引擎之后 media3 那边的 csd 是另一套对象，AU 里不带
     * 参数集就只能靠外部再塞一次，多一条会错的路径。
     */
    private fun rememberKey(au: ByteArray) {
        lastIdr = prependParams(au, sps, pps)
    }

    /** 缓存的关键帧，**保证**带着 SPS/PPS（缓存时参数集可能还没到）。 */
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
        /** 单帧上限：超过 8MB 一定是拼错了，强制收口防止吃光内存。 */
        private const val MAX_AU = 8 * 1024 * 1024

        /**
         * 攒到这么多还没等到第二张图，就按「一张大图」强制收口。
         *
         * 正常一帧 10~200KB（1080p 屏幕内容的关键帧可能到 200KB），1MB 已经远超它；
         * 到这个量说明 either 图起点识别漏了、either 对端塞了非 H.264 的东西 —— 两种都
         * 不该无限攒下去（无限攒 = 永不吐帧 = 黑屏）。
         */
        private const val MAX_PENDING = 1024 * 1024

        /**
         * 「大段」门槛：超过它的 AU 会再校验一遍里面是不是混了多张图。
         *
         * 单张 1080p 屏幕内容的图很少超过这个数（关键帧 20~60KB），一旦超了，
         * 多半是拼接边界漏了一次 —— 那种字节喂给硬解，它不报错、只是再也不吐帧。
         */
        private const val BIG_AU = 48 * 1024

        /**
         * 缓冲区里所有「图起点」的偏移（按出现顺序）。
         *
         * 第一项是第一张图的起点（通常是 0，或紧贴其前的 SPS 起始码）；从第二项起，
         * 每一项都是「可以安全切开的位置」。
         *
         * 图起点 = 一个 VCL NAL（type 1/5）且 `first_mb_in_slice == 0`。参数集 / SEI
         * 紧贴在图前面时，起点算在最前面的那个 NAL 上（这样吐出去的 AU 自带 SPS/PPS，
         * 解码器跨流也能自己认出来）。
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
                        // 缓冲区开头如果是「半张图的后继 slice」，它不算图起点 ——
                        // 一直等到真正的图起点（first_mb=0）才开始吐，前面那截丢掉。
                        if (newPic) {
                            firstPic = at
                            out.add(at)
                        }
                    } else if (newPic && at > firstPic) {
                        out.add(at)
                    }
                    pendingNonVcl = -1
                } else if (pendingNonVcl < 0) {
                    // 参数集 / SEI / AUD：先记着，它可能是下一张图的开头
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
         * 把 SPS/PPS 拼到一段 AU 前面（AU 里已经带参数集就原样返回）。
         *
         * **为什么必须补**：两种情形的日志摆在一起对比得很清楚 ——
         * ```
         *   成功：首个关键帧已进解码器（8287B，7,8,5（3 个 NAL／1 张图））→ 输出格式 → ★ 第一帧
         *   失败：首个关键帧已进解码器（185527B，5（1 个 NAL／1 张图））  → 此后一帧都不吐，也不报错
         *   失败：182181B / 182741B / 203651B / 16039B … 全是「只有 5」的单个 NAL
         * ```
         * 成功的只有一种：AU 自带 SPS+PPS。对端流里只有「视频初始化后的第一帧」带参数集，
         * 之后每个 IDR 都是裸的 type 5 —— 换引擎/换 Surface 之后重放它们，硬解一声不响地
         * 什么都不吐。把参数集补在最前面（Annex-B 里完全合法，多余的 SPS 只会刷新配置）
         * 就把它变成和「成功那一次」同一种字节。
         *
         * @param au   Annex-B 的 AU
         * @param sps  SPS（不含起始码）或 null
         * @param pps  PPS（不含起始码）或 null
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
            // 一定要「SPS 在前、PPS 在后」地整对放在最前面：只补一半的话（比如 AU 里有 SPS
            // 却把 PPS 插到了 SPS 前面）解码器会先看到一个没有 SPS 的 PPS —— 那种流它直接忽略，
            // 等于什么都没补。重复一个 SPS 是合法的，顺序错了不是。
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
         * 「以关键帧开头」—— 第一个 VCL NAL 就是 IDR（type 5），前面只允许参数集 / SEI / AUD。
         *
         * 和 [isIdr] 的区别是这类问题的关键：`isIdr` 只看「里面有没有 IDR」，
         * 于是一段「上一张 P 图的尾巴 + 下一张 IDR」也会被当成关键帧缓存起来；拿它去叫醒
         * 新解码器，解码器最先收到的是一张**没有参考帧的 P 图** —— 硬解不会报错，
         * 只会从此一帧都不吐。「换什么解码器都是黑」就是这个循环。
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
         * 前几个 NAL 的类型 + 里面有几张图，例如 `"7,8,5,... (9 NALs / 3 pictures)"`。
         *
         * 只给日志用：一行就能看出「这是一张干净的图」还是「三张图被拼进了同一个 AU」，
         * 比在几万行 RX 日志里数起始码强得多。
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
            // 单复数分开写：日志里「1 NALs / 1 pictures」很扎眼，而这行是看关键帧健康度的
            // 第一眼依据，别让人觉得是自己数错了。
            sb.append(" (").append(n).append(if (n == 1) " NAL / " else " NALs / ")
            sb.append(pics).append(if (pics == 1) " picture)" else " pictures)")
            return sb.toString()
        }

        /**
         * 粗略判断是否为 IDR（nal_unit_type = 5）。
         *
         * 放在这里而不是 media3 那边：本地解码、media3、以及「缓存最近关键帧」三处都要用，
         * 而这个判断不依赖任何 Android / media3 类型 —— 放在这层，PC 自测也能直接盖。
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
         * 这一块是不是「新的一张图」的开始。
         *
         * 扫块里的 NAL，找到第一个 VCL（type 1 / 5）就读它的 first_mb_in_slice：
         * 等于 0 → 新图。块里没有 VCL（只有 SPS/PPS/SEI）→ 不算，它属于当前这张图。
         *
         * 分帧已经不再依赖它（现在看整段缓冲），但日志和自测还在用这个判据。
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
                // 跳过参数集 / SEI / AUD，继续往后找第一个 VCL
            }
            return false
        }

        /**
         * 这一张图是不是「非参考的 B 图」。
         *
         * 判据：第一个 VCL 是 type 1（非 IDR），`nal_ref_idc == 0`（不被参考），
         * 且 `slice_type % 5 == 1`（B）。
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
                    // IDR（5）或参数集：B 图只可能是 type 1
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
            // len 含 1 字节 NAL 头；后面至少还要 1 字节才读得出两个 ue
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
