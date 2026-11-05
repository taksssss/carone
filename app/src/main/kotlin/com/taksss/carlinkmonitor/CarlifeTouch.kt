package com.taksss.carlinkmonitor

import java.io.ByteArrayOutputStream

/**
 * CarLife+ TOUCH 通道的报文（反编译依据：`io.carplus.rootless.secured.f6`）。
 *
 * ```
 * f6(int width, int height)      // 画面尺寸，校验 1..0x2000
 * f6.a(f6$a action, int x, int y) → f6$b(msgId, body)
 *   action = a(a) DOWN  → 0x68002
 *            b(b) MOVE  → 0x68004
 *            c(c) UP    → 0x68003
 *   body  = g5$a().c(1, x).c(2, y)      // 两个 int32 字段，x/y 是视频像素
 * ```
 *
 * 还有个状态位：DOWN 之后才允许 MOVE/UP，重复 DOWN 会抛 `duplicate down`。
 * 车机侧这么严，所以本类只管编码，手势状态机放调用方（调试器里就是个 `down` 布尔）。
 */
object CarlifeTouch {

    const val MSG_DOWN = 0x68002
    const val MSG_MOVE = 0x68004
    const val MSG_UP = 0x68003

    /**
     * 硬按键（`0x68008 MSG_CAR_HARD_KEY_CODE`，官方 HU SDK 的 `CarlifeCarHardKeyCode`）。
     *
     * 它和触摸走**同一条 9340 通道、同一套 8B 头**，但引擎侧是另一个入口
     * （`dispatchKeyEvent` 而不是 `dispatchTouchEvent`）。加它是因为 Car+ 自己弹的
     * 「确认修改分辨率」是**模态提示**：触摸注进去被它挡住了（现场：
     * 整块画面点不动，坐标本身是对的），而按键是另一条路 —— 值得一试。
     *
     * keycode 就是 Android 的 `KeyEvent` 码（BACK=4 / HOME=3 / MENU=82）。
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

    /** Android KeyEvent 里我们可能用得上的几个码。 */
    const val KEY_BACK = 4
    const val KEY_HOME = 3

    /** 视频尺寸是否在 f6 允许的范围内（1..0x2000）。 */
    @JvmStatic
    fun validSize(w: Int, h: Int): Boolean =
        w >= 1 && h >= 1 && w <= MAX_DIM && h <= MAX_DIM
}
