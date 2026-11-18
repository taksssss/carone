package com.taksss.carlinkmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.min

/**
 * 底栏 / 列表行图标 —— **手画的 24dp 矢量**。
 *
 * 这个 APK 早年没有 `res/`（见 build.sh），拿不到 `@drawable/ic_*`，也引不进
 * material-icons-extended；系统自带的 `android.R.drawable.*` 还是 Holo 时代的造型，
 * 和 M3 的底栏放在一起像两个年代的东西。所以照 Material Symbols 的**几何**自己画。
 *
 * 规范里跟底栏图标有关的两条：
 * ```
 * R2.3  选中用 filled、未选中用 outlined
 * R6.1  图标本身是装饰性的 —— contentDescription 交给所在 item 的标签文字，
 *       这里设 importantForAccessibility = NO，免得 TalkBack 念一遍「图片」
 * ```
 *
 * 画的时候统一按 **24×24 的网格**布点，再整体缩放到实际尺寸 ——
 * 这样换 20dp / 28dp 不用改任何坐标。
 *
 * 「关注」分组的三个社交图标取自 [Arcticons]（开源 Android 启动器图标集，
 * 一万多枚图标共用一套笔触），而不是复刻各家官方标志 —— 官方标志的造型、配色、
 * 粗细各说各的语言（一枚实心彩色、两枚色块里塞白字），排在一行里像三个不同 App
 * 的截图贴上来。现在三家用的是同一套 48 网格、同一描边粗细、round cap/join：
 * 同一 48 网格、同一描边粗细、round cap/join，颜色全跟行图标走（[tint]），
 * 亮暗自动适配。原路径带圆弧（A/a），[SvgPath] 不认，所以先离线拆成三次
 * 贝塞尔再进源码（build/arcflat.py，径向偏差 &lt; 0.003）。
 */
internal class M3Icon(
    c: Context,
    private var kind: Int,
    private var selected: Boolean,
    private var tint: Int
) : View(c) {

    companion object {
        /** 房子：首页。 */
        const val HOME = 0

        /** 三条滑杆：设置（Material 的 `tune`，比齿轮在 24dp 下更清楚）。 */
        const val TUNE = 1

        /** 圆圈加 i：关于。 */
        const val INFO = 2

        /** 稿纸：日志。 */
        const val LOG = 3

        /**
         * 抖音 —— 关于页「关注」分组。
         *
         * 不用「官方标志复刻」（音符 + 青红残影），统一换成
         * **统一风格图标集**：三家都用 Arcticons（开源 Android 启动器图标集，
         * 15322 枚同一套笔触）里的对应图标 —— 同一 48 网格、同一描边粗细、
         * 同一 round cap/join，排在一行里像一套。
         */
        const val DOUYIN = 4

        /** 小红书 —— 同上，Arcticons `xiaohongshu-rednote`。 */
        const val XIAOHONGSHU = 5

        /** 酷安 —— 同上，Arcticons `coolapk`。 */
        const val COOLAPK = 6

        /**
         * 上下双箭头（Material Symbols 的 `unfold_more`）—— 列表行尾的**选择符**。
         *
         * 和 `›` 是两个意思，别混：
         * ```
         *   ›            点进去是另一页（运行日志、链接……）
         *   上下双箭头    点开就地弹出候选（连接模式、主题、解码方式、分辨率……）
         * ```
         * 参照 ColorOS 的无线设置：「安全性   WPA2-Personal  ⌃⌄」—— 值右边那对箭头
         * 直接把「这一行能上下选」写在脸上，比一个右尖括号准确得多。
         */
        const val UNFOLD = 7

        /**
         * 右箭头（列表行尾的「后面还有一层」）。
         *
         * 以前这一格是文字 `›`：它和旁边的值用不同字号，而 `›` 在字体里的位置
         * **不在行高正中**（字形偏上），两行摆在一起时箭头看着比数字高一截。
         * 自己按 24 网格画，几何中心就是视觉中心。
         */
        const val CHEVRON = 8

        /**
         * 三枚社交图标的 pathData —— 取自 Arcticons（CC BY-SA 4.0），
         * 48 网格离线转成 24 网格、圆弧拆成三次贝塞尔（转换脚本 build/arcflat.py，
         * 径向偏差 < 0.003）。原路径里的 A/a 圆弧解析器不支持，
         * 所以常量里只有 M/L/C/Z。
         */
        private const val SOCIAL_DOUYIN =
            "M 9.3650 11.2000 C 6.4543 11.1973 4.0915 13.5527 4.0851 16.4634 C 4.0787 19.3741 6.4311 " +
                "21.7399 9.3417 21.7500 C 12.2524 21.7601 14.6212 19.4107 14.6350 16.5000 L 14.6350 2.2500 " +
                "C 14.6350 5.1633 16.9967 7.5250 19.9100 7.5250"

        /** 外层是 Arcticons 的圆角方（小红书 App 图标的轮廓），里面是「小红书」字形的线描版。 */
        private const val SOCIAL_XIAOHONGSHU =
            "M4.75,2.75 L19.25,2.75 C20.3546,2.75 21.25,3.6454 21.25,4.75 L21.25,19.25 C21.25,20.3546 20.3546,21.25 19.25,21.25 L4.75,21.25 C3.6454,21.25 2.75,20.3546 2.75,19.25 L2.75,4.75 C2.75,3.6454 3.6454,2.75 4.75,2.75 Z M 16.1270 9.6870 L 16.1270 14.3130 M 13.2365 10.4250 L 13.2365 14.3130 M 12.4750 10.4250 L 13.9985 10.4250 M 11.9795 14.3130 L 14.3810 14.3130 M 15.1805 10.4250 L 17.2455 10.4250 C 17.4905 10.4250 17.6880 10.6230 17.6880 10.8675 L 17.6880 12.2155 M 14.9075 12.2150 L 18.5045 12.2150 C 18.6359 12.2150 18.7618 12.2672 18.8547 12.3602 C 18.9475 12.4531 18.9996 12.5791 18.9995 12.7105 L 18.9995 13.8175 C 18.9995 14.0909 18.7779 14.3125 18.5045 14.3125 L 17.5895 14.3125 M 18.5190 10.6585 L 19.0000 10.2135 M 10.8420 14.3130 L 9.7830 14.3130 M 8.5940 10.9855 L 8.9425 13.5205 M 5.3415 10.9855 L 5.0000 13.6500 M 6.9610 9.6870 L 6.9610 13.6330 C 6.9610 14.0080 6.6565 14.3130 6.2810 14.3130 L 6.1000 14.3130 M 10.8420 9.6870 L 10.1585 11.3135 L 11.0915 11.3135 L 10.4080 12.9395 L 11.3405 12.9395"

        private const val SOCIAL_COOLAPK =
            "M 13.1040 10.2080 C 11.0480 8.5765 9.1315 7.1745 7.0755 7.1745 C 4.4104 7.1745 2.2500 " +
                "9.3349 2.2500 12.0000 C 2.2500 14.6651 4.4104 16.8255 7.0755 16.8255 C 9.9800 16.8255 " +
                "14.9370 11.0180 16.4000 7.4585 L 21.7500 16.8250 C 20.3060 15.7150 17.7525 13.8270 15.3500 " +
                "11.9995"
    }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val p = Path()
    private val hole = Path()

    /** 三枚社交图标（Arcticons）：官方路径只解析一次，之后每帧直接 drawPath。 */
    private val douyinPath: Path by lazy { SvgPath.build(SOCIAL_DOUYIN) }
    private val xhsPath: Path by lazy { SvgPath.build(SOCIAL_XIAOHONGSHU) }
    private val coolapkPath: Path by lazy { SvgPath.build(SOCIAL_COOLAPK) }

    init {
        // 纯装饰：语义由底栏 item 的标签承担
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    /** 换选中态或主题色。颜色没变就不重绘（底栏每次 refresh 都会调到这里）。 */
    fun set(kind: Int, selected: Boolean, tint: Int) {
        if (kind == this.kind && selected == this.selected && tint == this.tint) {
            return
        }
        this.kind = kind
        this.selected = selected
        this.tint = tint
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            return
        }
        val s = min(w, h) / 24f
        canvas.save()
        canvas.translate((w - 24f * s) / 2f, (h - 24f * s) / 2f)
        canvas.scale(s, s)

        stroke.color = tint
        fill.color = tint
        // 选中态整条线粗一档，加上 filled 造型 —— 两条线索一起变，不靠颜色单独区分
        stroke.strokeWidth = if (selected) 2.1f else 1.7f

        when (kind) {
            HOME -> drawHome(canvas)
            TUNE -> drawTune(canvas)
            INFO -> drawInfo(canvas)
            LOG -> drawLog(canvas)
            UNFOLD -> drawUnfold(canvas)
            CHEVRON -> drawChevron(canvas)
            DOUYIN -> drawSocial(canvas, douyinPath)
            XIAOHONGSHU -> drawSocial(canvas, xhsPath)
            COOLAPK -> drawSocial(canvas, coolapkPath)
        }
        canvas.restore()
    }

    /** 房子：选中时实心（门挖空），未选中只描轮廓。 */
    private fun drawHome(canvas: Canvas) {
        p.reset()
        p.moveTo(3.6f, 10.6f)
        p.lineTo(12f, 3.8f)
        p.lineTo(20.4f, 10.6f)
        p.lineTo(20.4f, 20.2f)
        p.lineTo(3.6f, 20.2f)
        p.close()

        // 门：x 10..14，从底边往上 5.6
        hole.reset()
        hole.moveTo(10f, 20.2f)
        hole.lineTo(10f, 14.6f)
        hole.lineTo(14f, 14.6f)
        hole.lineTo(14f, 20.2f)
        hole.close()

        if (selected) {
            val body = Path()
            body.op(p, hole, Path.Op.DIFFERENCE)
            canvas.drawPath(body, fill)
        } else {
            canvas.drawPath(p, stroke)
            canvas.drawPath(hole, stroke)
        }
    }

    /** 三条滑杆 + 三个旋钮 —— Material 的 `tune`。 */
    private fun drawTune(canvas: Canvas) {
        val rows = floatArrayOf(6.6f, 12f, 17.4f)
        // 每行旋钮的横坐标：错开一点，读起来像「三个独立档位」
        val knobs = floatArrayOf(9.2f, 15f, 7.6f)
        for (i in rows.indices) {
            canvas.drawLine(3.4f, rows[i], 20.6f, rows[i], stroke)
            if (selected) {
                canvas.drawCircle(knobs[i], rows[i], 2.5f, fill)
            } else {
                canvas.drawCircle(knobs[i], rows[i], 2.3f, stroke)
            }
        }
    }

    /** 信息：圆环 + i。 */
    private fun drawInfo(canvas: Canvas) {
        canvas.drawCircle(12f, 12f, 8.4f, stroke)
        canvas.drawCircle(12f, 8.4f, if (selected) 1.35f else 1.2f, fill)
        canvas.drawLine(12f, 11.2f, 12f, 16.4f, stroke)
    }

    /** 日志：一张稿纸 + 三行字。 */
    private fun drawLog(canvas: Canvas) {
        p.reset()
        // 圆角矩形（四个角用 quadTo 近似）
        val l = 4.4f
        val t = 3.4f
        val r = 19.6f
        val b = 20.6f
        val k = 2.4f
        p.moveTo(l + k, t)
        p.lineTo(r - k, t)
        p.quadTo(r, t, r, t + k)
        p.lineTo(r, b - k)
        p.quadTo(r, b, r - k, b)
        p.lineTo(l + k, b)
        p.quadTo(l, b, l, b - k)
        p.lineTo(l, t + k)
        p.quadTo(l, t, l + k, t)
        p.close()
        if (selected) {
            // 实心底，再把三条线「减」出来。不能用「画透明线」代替 —— 那只会在实心面上
            // 盖一层不可见的东西，线条根本不会出现（PorterDuff 的 CLEAR 要开图层，
            // 为一个图标不值当）。Path.op 的差集是纯几何运算，换主题色也不用管背景。
            val lines = Path()
            lines.addRect(8f, 8.5f, 16f, 10.1f, Path.Direction.CW)
            lines.addRect(8f, 12.1f, 16f, 13.7f, Path.Direction.CW)
            lines.addRect(8f, 15.7f, 13.4f, 17.3f, Path.Direction.CW)
            val body = Path()
            body.op(p, lines, Path.Op.DIFFERENCE)
            canvas.drawPath(body, fill)
        } else {
            canvas.drawPath(p, stroke)
            canvas.drawLine(8f, 9.4f, 16f, 9.4f, stroke)
            canvas.drawLine(8f, 13f, 16f, 13f, stroke)
            canvas.drawLine(8f, 16.6f, 13.4f, 16.6f, stroke)
        }
    }

    /**
     * 上下双箭头 —— 列表行尾的「点开可上下选」。
     *
     * 造型照 Material Symbols 的 `unfold_more`：两个朝外的 V 形，中间留一道空隙。
     * 只描边不填充 —— 行里的值本来就是细一档的灰字，配一个实心三角会抢戏；
     * ColorOS 那套无线设置里也是细线箭头。
     *
     * 笔宽固定 1.6（不跟 [selected] 走）：选择符不是底栏图标，没有选中态。
     */
    private fun drawUnfold(canvas: Canvas) {
        stroke.strokeWidth = 1.6f
        p.reset()
        p.moveTo(7.4f, 9.8f)
        p.lineTo(12f, 5.4f)
        p.lineTo(16.6f, 9.8f)
        p.moveTo(7.4f, 14.2f)
        p.lineTo(12f, 18.6f)
        p.lineTo(16.6f, 14.2f)
        canvas.drawPath(p, stroke)
    }

    /** 右箭头：一笔折线，纵向严格居中（6.5 与 17.5 关于 12 对称）。 */
    private fun drawChevron(canvas: Canvas) {
        stroke.strokeWidth = 1.6f
        p.reset()
        p.moveTo(9.5f, 6.5f)
        p.lineTo(15f, 12f)
        p.lineTo(9.5f, 17.5f)
        canvas.drawPath(p, stroke)
    }

    // ------------------------------------------------------------ 社交图标（Arcticons 统一集）
    /**
     * 三家社交平台共用的一套线描图标（Arcticons 开源图标集）。
     *
     * 不用「各家官方标志复刻」—— 抖音音符带残影、小红书红方块、酷安绿方块，
     * 三个三种语言。统一取同一套集里的三枚：48 网格、同一描边粗细、
     * round cap/join，颜色直接跟行图标走（[tint]），亮暗都不用额外操心。
     *
     * 描边固定 1.4（24 网格）—— 比底栏三颗（1.7/2.1）细一档：这三枚字形密
     * （小红书里面是「小红书」三个字的线描），照底栏的粗笔画会糊成一片。
     */
    private fun drawSocial(canvas: Canvas, path: Path) {
        stroke.color = tint
        stroke.strokeWidth = 1.4f
        canvas.drawPath(path, stroke)
    }
}

/**
 * 迷你 SVG 路径解析器 —— 把官方图标收录的 pathData 转成 [Path]。
 *
 * 这个包没有 Gradle / androidx，拿不到 `androidx.core.graphics.PathParser`，
 * 而 [android.util.PathParser] 是隐藏 API。需要的命令集其实很小
 * （M L H V C S Q T Z，绝对 + 相对），自己写一百行不到。
 * **不支持圆弧（A/a）** —— Arcticons 的路径里有弧，但那是拿
 * 离线脚本拆成三次贝塞尔后才进源码的（拆完径向偏差 < 0.003，
 * 将来真要解析带弧的路径，还是抛异常，比默默画错好。
 */
private object SvgPath {

    fun build(d: String): Path {
        val path = Path()
        var i = 0
        var x = 0f
        var y = 0f
        var subX = 0f          // 当前子路径起点（Z 要回到这里）
        var subY = 0f
        var ctrlX = 0f         // 上一条 C/S 的第二控制点（S 反射用）
        var ctrlY = 0f
        var ctrlOk = false     // 上一条是不是 C/S —— 不是的话 S 的首控制点就是当前点
        var qCtrlX = 0f        // 上一条 Q/T 的控制点（T 反射用）
        var qCtrlY = 0f
        var qOk = false        // 上一条是不是 Q/T
        var prev = ' '         // 上一条真实命令（隐式重复时要用）

        fun num(): Float {
            while (i < d.length && (d[i] == ' ' || d[i] == ',' || d[i] == '\n' || d[i] == '\r' || d[i] == '\t')) {
                i++
            }
            val st = i
            if (i < d.length && (d[i] == '-' || d[i] == '+')) i++
            while (i < d.length && d[i] in '0'..'9') i++
            if (i < d.length && d[i] == '.') {
                i++
                while (i < d.length && d[i] in '0'..'9') i++
            }
            if (i < d.length && (d[i] == 'e' || d[i] == 'E')) {
                var j = i + 1
                if (j < d.length && (d[j] == '-' || d[j] == '+')) j++
                if (j < d.length && d[j] in '0'..'9') {
                    i = j
                    while (i < d.length && d[i] in '0'..'9') i++
                }
            }
            val s = d.substring(st, i)
            return if (s.isEmpty() || s == "-" || s == "+") 0f else s.toFloat()
        }

        while (i < d.length) {
            while (i < d.length && (d[i] == ' ' || d[i] == ',' || d[i] == '\n' || d[i] == '\r' || d[i] == '\t')) {
                i++
            }
            if (i >= d.length) break
            val cmd: Char
            val ch = d[i]
            if (ch in 'A'..'Z' || ch in 'a'..'z') {
                cmd = ch
                i++
            } else {
                // 隐式重复：M 后面省略的命令是 L，m 后面是 l，其余重复上一条
                cmd = when (prev) {
                    'M' -> 'L'
                    'm' -> 'l'
                    else -> prev
                }
            }
            val rel = cmd in 'a'..'z'
            when (cmd) {
                'M', 'm' -> {
                    var nx = num()
                    var ny = num()
                    if (rel) {
                        nx += x
                        ny += y
                    }
                    x = nx
                    y = ny
                    subX = x
                    subY = y
                    path.moveTo(x, y)
                    ctrlOk = false
                    qOk = false
                }
                'L', 'l' -> {
                    var nx = num()
                    var ny = num()
                    if (rel) {
                        nx += x
                        ny += y
                    }
                    x = nx
                    y = ny
                    path.lineTo(x, y)
                    ctrlOk = false
                    qOk = false
                }
                'H', 'h' -> {
                    var nx = num()
                    if (rel) nx += x
                    x = nx
                    path.lineTo(x, y)
                    ctrlOk = false
                    qOk = false
                }
                'V', 'v' -> {
                    var ny = num()
                    if (rel) ny += y
                    y = ny
                    path.lineTo(x, y)
                    ctrlOk = false
                    qOk = false
                }
                'C', 'c' -> {
                    var a = num()
                    var b = num()
                    var c2 = num()
                    var d2 = num()
                    var e = num()
                    var f = num()
                    if (rel) {
                        a += x; b += y; c2 += x; d2 += y; e += x; f += y
                    }
                    path.cubicTo(a, b, c2, d2, e, f)
                    ctrlX = c2
                    ctrlY = d2
                    x = e
                    y = f
                    ctrlOk = true
                    qOk = false
                }
                'S', 's' -> {
                    var a = num()
                    var b = num()
                    var e = num()
                    var f = num()
                    if (rel) {
                        a += x; b += y; e += x; f += y
                    }
                    // 首控制点 = 上一条 C/S 的第二控制点关于当前点的反射；
                    // 上一条不是 C/S 时就是当前点。
                    val r1x = if (ctrlOk) 2f * x - ctrlX else x
                    val r1y = if (ctrlOk) 2f * y - ctrlY else y
                    path.cubicTo(r1x, r1y, a, b, e, f)
                    ctrlX = a
                    ctrlY = b
                    x = e
                    y = f
                    ctrlOk = true
                    qOk = false
                }
                'Q', 'q' -> {
                    var a = num()
                    var b = num()
                    var e = num()
                    var f = num()
                    if (rel) {
                        a += x; b += y; e += x; f += y
                    }
                    // 二次贝塞尔升阶成三次（Canvas 有 quadTo，但统一走 cubic
                    // 少一条分支，控制点的反射规则也和三次一致好推）
                    path.cubicTo(
                        x + 2f / 3f * (a - x), y + 2f / 3f * (b - y),
                        e + 2f / 3f * (a - e), f + 2f / 3f * (b - f),
                        e, f
                    )
                    qCtrlX = a
                    qCtrlY = b
                    x = e
                    y = f
                    ctrlOk = false
                    qOk = true
                }
                'T', 't' -> {
                    var e = num()
                    var f = num()
                    if (rel) {
                        e += x; f += y
                    }
                    // 首控制点 = 上一条 Q/T 的控制点关于当前点的反射；
                    // 上一条不是 Q/T 时就是当前点。
                    val r1x = if (qOk) 2f * x - qCtrlX else x
                    val r1y = if (qOk) 2f * y - qCtrlY else y
                    path.cubicTo(
                        x + 2f / 3f * (r1x - x), y + 2f / 3f * (r1y - y),
                        e + 2f / 3f * (r1x - e), f + 2f / 3f * (r1y - f),
                        e, f
                    )
                    qCtrlX = r1x
                    qCtrlY = r1y
                    x = e
                    y = f
                    ctrlOk = false
                    qOk = true
                }
                'Z', 'z' -> {
                    path.close()
                    x = subX
                    y = subY
                    ctrlOk = false
                    qOk = false
                    // Z 之后隐式命令是 L（大写 Z）/ l（小写 z）
                    prev = if (cmd == 'Z') 'L' else 'l'
                    continue
                }
                'A', 'a' -> throw IllegalArgumentException("arc is not supported")
                else -> throw IllegalArgumentException("bad path command: $cmd")
            }
            prev = cmd
        }
        return path
    }
}
