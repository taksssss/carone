package com.taksssss.carone

import java.io.ByteArrayOutputStream

/**
 * CarLife+ TOUCH 通道报文（f6）：DOWN 0x68002 / MOVE 0x68004 / UP 0x68003，
 * body 为两个 int32 字段（x, y，视频像素）；DOWN 后才允许 MOVE/UP，状态机在调用方。
 */
object CarlifeTouch {

    const val MSG_DOWN = 0x68002
    const val MSG_MOVE = 0x68004
    const val MSG_UP = 0x68003

    /**
     * 复合动作（多点）0x68001，body `{action, x, y, pointerx, pointery}`。
     * 单点 0x68002/3/4 没有指针概念，发不出第二根手指；action 用原始 MotionEvent 码，
     * 指针索引放高字节（index shl 8）。两条通道状态独立，一笔手势不可混用。
     */
    const val MSG_ACTION = 0x68001

    /** 复合动作里用到的几个动作码（与 `MotionEvent` 一致）。 */
    const val ACTION_DOWN = 0
    const val ACTION_UP = 1
    const val ACTION_MOVE = 2
    const val ACTION_POINTER_DOWN = 5
    const val ACTION_POINTER_UP = 6

    /** 把指针索引放进动作码高字节（`ACTION_POINTER_DOWN`/`ACTION_POINTER_UP` 用）。 */
    @JvmStatic
    fun withPointer(action: Int, index: Int): Int = action or (index shl 8)

    /**
     * body = protobuf `{1: action, 2: x, 3: y, 4: pointerx, 5: pointery}`。
     * pointerx/pointery 是第二根手指坐标（`-1` 表示不填）；只发 x,y 时对端永远只有一个触点。
     */
    @JvmStatic
    @JvmOverloads
    fun actionBody(action: Int, x: Int, y: Int, px: Int = -1, py: Int = -1): ByteArray {
        val out = ByteArrayOutputStream(20)
        Pb.writeVarint(out, (1 shl 3) or 0)
        Pb.writeVarint(out, action.coerceAtLeast(0).toLong())
        Pb.writeVarint(out, (2 shl 3) or 0)
        Pb.writeVarint(out, x.coerceAtLeast(0).toLong())
        Pb.writeVarint(out, (3 shl 3) or 0)
        Pb.writeVarint(out, y.coerceAtLeast(0).toLong())
        if (px >= 0) {
            Pb.writeVarint(out, (4 shl 3) or 0)
            Pb.writeVarint(out, px.toLong())
        }
        if (py >= 0) {
            Pb.writeVarint(out, (5 shl 3) or 0)
            Pb.writeVarint(out, py.toLong())
        }
        return out.toByteArray()
    }

    /**
     * 硬按键 0x68008（CarlifeCarHardKeyCode）：与触摸共用 9340 通道和 8B 头。
     * keycode 是 CarLife 协议表 10.6-1 的硬键码（1..34），不是 Android KeyEvent 码；
     * 参考 carlife_pc_tool/protocol/constants.py 与官方接入指南，媒体键尤其不能照抄 KeyEvent。
     */
    const val MSG_HARD_KEY = 0x68008

    /** 坐标上限（f6 构造函数的 0x2000）。 */
    const val MAX_DIM = 0x2000

    /** body = protobuf { 1: x, 2: y }，两个字段都是 int32。 */
    @JvmStatic
    fun body(x: Int, y: Int): ByteArray {
        val out = ByteArrayOutputStream(8)
        Pb.writeVarint(out, (1 shl 3) or 0)
        Pb.writeVarint(out, x.coerceAtLeast(0).toLong())
        Pb.writeVarint(out, (2 shl 3) or 0)
        Pb.writeVarint(out, y.coerceAtLeast(0).toLong())
        return out.toByteArray()
    }

    /** DOWN / MOVE / UP 三个消息号。 */
    @JvmStatic
    fun msgId(action: Int): Int = when (action) {
        0 -> MSG_DOWN
        2 -> MSG_UP
        else -> MSG_MOVE
    }

    /** 硬按键 body = `CarlifeCarHardKeyCode { int32 keycode = 1 }` → `08 <code>`。 */
    @JvmStatic
    fun hardKeyBody(code: Int): ByteArray {
        val out = ByteArrayOutputStream(4)
        Pb.writeVarint(out, (1 shl 3) or 0)
        Pb.writeVarint(out, code.coerceAtLeast(0).toLong())
        return out.toByteArray()
    }

    /** CarLife 硬键码：HOME=1，BACK=14，MEDIA=9（不是 Android KeyEvent 的 3/4/85）。 */
    const val KEY_HOME = 1
    const val KEY_BACK = 14
    const val KEY_MEDIA = 9

    /** 媒体键（方控/网页 mediaSession）：CarLife 表 10.6-1，经 0x68008 转发给手机播放器。 */
    const val KEY_MEDIA_NEXT = 16        // KEYCODE_Seek_Add：下一首
    const val KEY_MEDIA_PREVIOUS = 15    // KEYCODE_Seek_Sub：上一首
    const val KEY_MEDIA_PLAY = 31        // KEYCODE_Media_Start：播放
    const val KEY_MEDIA_PAUSE = 32       // KEYCODE_Media_Stop：暂停
    const val KEY_MEDIA_STOP = 32        // CarLife 没有独立 Stop，暂停与停止共用 32

    /** 视频尺寸是否在 f6 允许的范围内（1..0x2000）。 */
    @JvmStatic
    fun validSize(w: Int, h: Int): Boolean =
        w >= 1 && h >= 1 && w <= MAX_DIM && h <= MAX_DIM
}
