package com.taksss.carlinkmonitor

/**
 * SPS 解析：只为拿到**真实的编码分辨率**。
 *
 * 触摸回写要的是「视频像素坐标」，而 CarLife 的 0x10008 只说 1920×1080 之类的协商值，
 * 实际 SPS 里可能是 1256×2620；按错的尺寸换算，点在屏幕上就会整体偏移。
 * 所以从码流里自己的 SPS 读，最准。
 *
 * 只实现到「宽高 + 裁剪」为止（到 pic_height_in_map_units 那一段），
 * 后面的 vui / timing 之类一律不碰 —— 解析越深越容易在奇怪码流上抛异常。
 */
object H264Sps {

    /** 需要额外字段的 High 系列 profile。 */
    private fun isHighProfile(p: Int): Boolean = when (p) {
        100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135 -> true
        else -> false
    }

    /**
     * 从一段 Annex-B 里找第一个 SPS 并解析。
     *
     * @return [宽, 高]；拿不到返回 null
     */
    @JvmStatic
    fun findInAnnexB(annexB: ByteArray?): IntArray? {
        val nal = AvcStream.findNal(annexB, 7) ?: return null
        return parse(nal)
    }

    /**
     * @param nal 含 1 字节 NAL 头的 SPS（典型首字节 0x67）
     * @return [宽, 高]；不是 SPS 或解析失败返回 null
     */
    @JvmStatic
    fun parse(nal: ByteArray?): IntArray? {
        if (nal == null || nal.size < 8 || (nal[0].toInt() and 0x1f) != 7) {
            return null
        }
        return try {
            Reader(AvcStream.unescape(nal, 1, nal.size)).read()
        } catch (t: Throwable) {
            null
        }
    }

    private class Reader(private val rbsp: ByteArray) {

        private var pos = 0

        fun read(): IntArray? {
            val profile = u(8)
            u(8)                     // constraint_set flags + reserved
            u(8)                     // level_idc
            ue()                     // seq_parameter_set_id

            var chromaFormatIdc = 1
            if (isHighProfile(profile)) {
                chromaFormatIdc = ue()
                if (chromaFormatIdc == 3) {
                    u(1)             // separate_colour_plane_flag
                }
                ue()                 // bit_depth_luma_minus8
                ue()                 // bit_depth_chroma_minus8
                u(1)                 // qpprime_y_zero_transform_bypass_flag
                if (u(1) == 1) {     // seq_scaling_matrix_present_flag
                    val lists = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until lists) {
                        if (u(1) == 1) {
                            skipScalingList(if (i < 6) 16 else 64)
                        }
                    }
                }
            }

            ue()                     // log2_max_frame_num_minus4
            val pocType = ue()       // pic_order_cnt_type
            if (pocType == 0) {
                ue()                 // log2_max_pic_order_cnt_lsb_minus4
            } else if (pocType == 1) {
                u(1)                 // delta_pic_order_always_zero_flag
                se()                 // offset_for_non_ref_pic
                se()                 // offset_for_top_to_bottom_field
                val cycle = ue()
                for (i in 0 until cycle.coerceAtMost(256)) {
                    se()
                }
            }
            ue()                     // max_num_ref_frames
            u(1)                     // gaps_in_frame_num_value_allowed_flag

            val wMbs = ue() + 1      // pic_width_in_mbs_minus1
            val hMapUnits = ue() + 1 // pic_height_in_map_units_minus1
            val frameMbsOnly = u(1)
            if (frameMbsOnly == 0) {
                u(1)                 // mb_adaptive_frame_field_flag
            }
            u(1)                     // direct_8x8_inference_flag

            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (u(1) == 1) {         // frame_cropping_flag
                cropLeft = ue()
                cropRight = ue()
                cropTop = ue()
                cropBottom = ue()
            }

            var width = wMbs * 16
            var height = (2 - frameMbsOnly) * hMapUnits * 16

            var unitX = 1
            var unitY = 2 - frameMbsOnly
            if (chromaFormatIdc == 1) {
                unitX = 2
                unitY = 2 * (2 - frameMbsOnly)
            } else if (chromaFormatIdc == 2) {
                unitX = 2
                unitY = 2 - frameMbsOnly
            }
            width -= unitX * (cropLeft + cropRight)
            height -= unitY * (cropTop + cropBottom)

            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
                return null
            }
            return intArrayOf(width, height)
        }

        private fun skipScalingList(size: Int) {
            var last = 8
            var next = 8
            for (j in 0 until size) {
                if (next != 0) {
                    val delta = se()
                    next = (last + delta + 256) % 256
                }
                last = if (next == 0) last else next
            }
        }

        // ------------------------------------------------------------ 位读取

        private fun u(n: Int): Int {
            var v = 0
            for (i in 0 until n) {
                v = (v shl 1) or bit()
            }
            return v
        }

        private fun bit(): Int {
            if (pos >= rbsp.size * 8) {
                throw IllegalStateException("SPS read past the end")
            }
            val b = (rbsp[pos shr 3].toInt() shr (7 - (pos and 7))) and 1
            pos++
            return b
        }

        /** 无符号指数哥伦布。 */
        private fun ue(): Int {
            var lz = 0
            while (bit() == 0) {
                lz++
                if (lz > 31) {
                    throw IllegalStateException("ue() value too long")
                }
            }
            return ((1L shl lz) - 1 + u(lz)).toInt()
        }

        /** 有符号指数哥伦布。 */
        private fun se(): Int {
            val k = ue()
            return if ((k and 1) == 1) (k + 1) shr 1 else -(k shr 1)
        }
    }
}
