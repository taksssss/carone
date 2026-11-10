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
     * 复合动作（多点触摸）—— `0x68001`，负载 `CarlifeTouchAction { action, x, y }`。
     *
     * 单点消息 `0x68002/3/4` 的负载只有 `{x, y}`，**没有指针概念**，所以第二根手指
     * 在协议上根本无从表达 —— 这就是「双指缩放完全没反应」的根本原因，不是漏发了，
     * 是单点通道发不出去。
     *
     * 复合动作的 `action` 就是原始 `MotionEvent` 的动作码，指针索引按 Android 的约定
     * 放在高字节（`ACTION_POINTER_DOWN | (index shl 8)`）：
     *
     * ```
     * 第一根按下     ACTION_DOWN                      0
     * 第二根按下     ACTION_POINTER_DOWN | 1 << 8   261
     * 移动           ACTION_MOVE                      2
     * 第二根抬起     ACTION_POINTER_UP   | 1 << 8   262
     * 最后一根抬起   ACTION_UP                        1
     * ```
     *
     * 两条通道**各维护一套指针状态，混用会互相覆盖**：一笔手势要么全程单点通道，
     * 要么从第二根手指按下起全程复合通道。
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
     * body = protobuf `{ 1: action, 2: x, 3: y, 4: pointerx, 5: pointery }`。
     *
     * `pointerx/pointery` 是**第二根手指**的坐标 —— 一条消息就能同时表达两个触点。
     * 官方车机端（`Lh8/b.b()`）的做法就是：`pointerCount > 1` 时把 `getX(1)` / `getY(1)`
     * 填进去，其余情况不填。传 `-1` 表示不填（`optional` 字段，缺省即「没有第二根」）。
     *
     * 这一组字段是双指缩放能不能成立的关键：只发 `x,y` 时对端永远只有一个触点，
     * 无论发多少条 MOVE 都只是同一个点在动。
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
