package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 文字行拉直（V-13，纯 Kotlin，便于单元测试）：估计整页文字行的倾斜角，供界面把页面转正。
 *
 * 做法：找出比周围明显更深的像素（文字笔画），在 ±7° 内逐个角度把它们投影到竖直方向，
 * 文字行对齐时投影最「尖」（各行之间是空白），取最尖的角度。
 * 有已保存的识别行（V-08 的 .lines）时只看识别行框内的像素，避开插图、页边阴影；没有时看整页（去掉四周 3%）。
 *
 * 没把握就返回 null（界面不改动页面）：
 *  - 文字像素太少（空白页）或太多（照片、大面积深色）；
 *  - 最尖的角度不比一般角度明显更尖（没有成行的文字）；
 *  - 左右两半各自估出的角度不一致（文字行弯曲、两栏歪的方向不同）——这类不能靠整页旋转拉直；
 *  - 角度贴近搜索边界（可能更歪，超出本功能范围）。
 * 倾斜小于 [MIN_DEGREES] 时也返回 null（不需要拉直）。
 *
 * 角度单位为度；正值表示文字行向右下倾斜（图像坐标 y 向下），拉直时按 -角度 旋转（见 [mapPoint]）。
 */
object TextStraighten {
    /** 分析用图长边上限（像素）。 */
    const val SIZE = 1000
    const val MIN_DEGREES = 0.3
    const val MAX_DEGREES = 6.0
    private const val SEARCH = 7.0
    private const val MAX_POINTS = 120_000

    /** 估计结果：angle 为倾斜角（度），sharpness 为最尖角度与一般角度的投影尖锐度之比，halves 为左右两半各自的角度。 */
    data class Estimate(val angle: Double, val sharpness: Double, val left: Double, val right: Double)

    /** 分析图尺寸：长边不超过 [SIZE]。 */
    fun analysisSize(width: Int, height: Int): Pair<Int, Int> {
        val s = min(1.0, SIZE.toDouble() / max(width, height))
        return max(1, (width * s).roundToInt()) to max(1, (height * s).roundToInt())
    }

    /**
     * @param luma 灰度图（0–255），width × height
     * @param lines 已保存的识别行（页面像素坐标），没有时为 null 或空
     * @param lineScale 识别行坐标乘以它得到分析图坐标（分析图宽 / 页面宽）
     * @return 倾斜角（度），没把握或不需要拉直时为 null
     */
    fun estimate(luma: IntArray, width: Int, height: Int, lines: List<OcrLine>? = null, lineScale: Double = 1.0): Double? =
        analyze(luma, width, height, lines, lineScale)?.angle?.takeIf { abs(it) >= MIN_DEGREES }

    /** 与 [estimate] 相同，但返回细节（不按 [MIN_DEGREES] 过滤），供测试与诊断。 */
    fun analyze(luma: IntArray, width: Int, height: Int, lines: List<OcrLine>? = null, lineScale: Double = 1.0): Estimate? {
        require(width > 0 && height > 0 && luma.size >= width * height)
        if (min(width, height) < 64) return null
        val (mask, byLines) = mask(width, height, lines, lineScale)
        val dark = darkPixels(luma, width, height, mask)
        val area = mask.count { it }
        val n = dark.size / 2
        // 只看识别行框时框内大半是字，上限放宽；整页时深色过多多半是照片或大面积阴影
        if (n < 400 || n > area * (if (byLines) 0.75 else 0.35)) return null

        var xs = IntArray(n) { dark[2 * it] }
        var ys = IntArray(n) { dark[2 * it + 1] }
        if (n > MAX_POINTS) {
            val step = ceil(n.toDouble() / MAX_POINTS).toInt()
            xs = IntArray((n + step - 1) / step) { xs[it * step] }
            ys = IntArray(xs.size) { ys[it * step] }
        }
        val cx = width / 2.0
        val cy = height / 2.0
        val bins = IntArray(width + height + 4)

        val coarse = DoubleArray(((2 * SEARCH) / 0.25).roundToInt() + 1) { -SEARCH + it * 0.25 }
        val coarseScores = coarse.map { score(xs, ys, xs.indices, cx, cy, it, bins) }
        val typical = coarseScores.sorted()[coarseScores.size / 2]
        if (typical <= 0.0) return null
        val roughIdx = coarseScores.indices.maxByOrNull { coarseScores[it] }!!
        val best = refine(xs, ys, xs.indices, cx, cy, coarse[roughIdx], 0.3, bins)
        val bestScore = score(xs, ys, xs.indices, cx, cy, best, bins)
        val sharpness = bestScore / typical
        if (sharpness < 1.6) return null
        if (abs(best) > MAX_DEGREES) return null

        // 左右两半（按文字像素的中位 x 分）各自估计，弯曲的行或两栏歪向不同时两半不一致
        val order = xs.indices.sortedBy { xs[it] }
        val half = order.size / 2
        if (half < 200) return null
        val leftIdx = order.subList(0, half)
        val rightIdx = order.subList(half, order.size)
        val left = refine(xs, ys, leftIdx, cx, cy, best, 2.0, bins)
        val right = refine(xs, ys, rightIdx, cx, cy, best, 2.0, bins)
        if (abs(left - right) > 0.6 || abs(left - best) > 0.5 || abs(right - best) > 0.5) return null
        return Estimate(best, sharpness, left, right)
    }

    /** 在 center ± span 内细找最尖的角度：先 0.1° 步长，再 0.02°。 */
    private fun refine(
        xs: IntArray, ys: IntArray, idx: Iterable<Int>, cx: Double, cy: Double,
        center: Double, span: Double, bins: IntArray
    ): Double {
        var best = center
        var bestScore = -1.0
        var a = center - span
        while (a <= center + span + 1e-9) {
            val s = score(xs, ys, idx, cx, cy, a, bins)
            if (s > bestScore) {
                bestScore = s
                best = a
            }
            a += 0.1
        }
        val c = best
        a = c - 0.1
        while (a <= c + 0.1 + 1e-9) {
            val s = score(xs, ys, idx, cx, cy, a, bins)
            if (s > bestScore) {
                bestScore = s
                best = a
            }
            a += 0.02
        }
        return best
    }

    /** 投影尖锐度：把点沿倾斜 deg 的方向投到竖轴，按 1 像素分箱，各箱计数平方和 / 点数。 */
    private fun score(
        xs: IntArray, ys: IntArray, idx: Iterable<Int>, cx: Double, cy: Double, deg: Double, bins: IntArray
    ): Double {
        val r = Math.toRadians(deg)
        val c = cos(r)
        val s = sin(r)
        val off = bins.size / 2.0
        bins.fill(0)
        var n = 0
        for (i in idx) {
            // 文字行方向 (cos, sin)；行上各点的 -x·sin + y·cos 相同
            val v = -(xs[i] - cx) * s + (ys[i] - cy) * c + off
            val b = floor(v).toInt()
            if (b in bins.indices) {
                bins[b]++
                n++
            }
        }
        if (n == 0) return 0.0
        var sum = 0.0
        for (b in bins) if (b != 0) sum += b.toDouble() * b
        return sum / n
    }

    /** 参与估计的区域；second 为 true 表示按识别行框取的。 */
    private fun mask(width: Int, height: Int, lines: List<OcrLine>?, lineScale: Double): Pair<BooleanArray, Boolean> {
        val m = BooleanArray(width * height)
        val boxes = lines.orEmpty()
        if (boxes.size >= 3) {
            for (l in boxes) {
                val pad = (l.bottom - l.top) * 0.25
                val x0 = max(0, floor((l.left - pad) * lineScale).toInt())
                val y0 = max(0, floor((l.top - pad) * lineScale).toInt())
                val x1 = min(width, ceil((l.right + pad) * lineScale).toInt())
                val y1 = min(height, ceil((l.bottom + pad) * lineScale).toInt())
                for (y in y0 until y1) for (x in x0 until x1) m[y * width + x] = true
            }
            if (m.count { it } * 20 >= width * height) return m to true
            m.fill(false)
        }
        // 没有识别行（或识别行太少）：整页去掉四周 3%
        val mx = (width * 0.03).roundToInt()
        val my = (height * 0.03).roundToInt()
        for (y in my until height - my) for (x in mx until width - mx) m[y * width + x] = true
        return m to false
    }

    /** 比周围（约 1/40 短边的方窗）平均亮度暗得多的像素，返回 [x0, y0, x1, y1, …]。V-13b（[TextDewarp]）共用。 */
    internal fun darkPixels(luma: IntArray, width: Int, height: Int, mask: BooleanArray): IntArray {
        val stride = width + 1
        val integral = LongArray(stride * (height + 1))
        for (y in 0 until height) {
            var row = 0L
            for (x in 0 until width) {
                row += luma[y * width + x] and 255
                integral[(y + 1) * stride + x + 1] = integral[y * stride + x + 1] + row
            }
        }
        val r = max(7, min(width, height) / 40)
        val out = IntArrayList()
        for (y in 0 until height) {
            val y0 = max(0, y - r)
            val y1 = min(height, y + r + 1)
            for (x in 0 until width) {
                if (!mask[y * width + x]) continue
                val x0 = max(0, x - r)
                val x1 = min(width, x + r + 1)
                val sum = integral[y1 * stride + x1] - integral[y0 * stride + x1] - integral[y1 * stride + x0] + integral[y0 * stride + x0]
                val mean = sum.toDouble() / ((x1 - x0) * (y1 - y0))
                val v = luma[y * width + x] and 255
                if (v < mean - max(20.0, mean * 0.2)) {
                    out.add(x)
                    out.add(y)
                }
            }
        }
        return out.toArray()
    }

    /**
     * 页面按 -[degrees] 绕中心旋转（拉直）后，原坐标 (x, y) 的新位置；页面尺寸不变。
     * 与 Android Canvas.rotate(-degrees, w/2, h/2) 一致。
     */
    fun mapPoint(x: Double, y: Double, degrees: Double, width: Int, height: Int): Pair<Double, Double> {
        val r = Math.toRadians(-degrees)
        val c = cos(r)
        val s = sin(r)
        val dx = x - width / 2.0
        val dy = y - height / 2.0
        return (width / 2.0 + dx * c - dy * s) to (height / 2.0 + dx * s + dy * c)
    }

    /**
     * 拉直后识别行的位置：行框中心随页面旋转，框的宽高按「转正后的行」还原
     * （倾斜的行外接框比行本身高，转正后去掉多出的部分）。超出页面的部分截掉，整行出界时丢弃。
     */
    fun mapLines(lines: List<OcrLine>, degrees: Double, width: Int, height: Int): List<OcrLine> {
        val r = Math.toRadians(abs(degrees))
        val c = cos(r)
        val s = sin(r)
        val det = c * c - s * s
        return lines.mapNotNull { l ->
            val bw = (l.right - l.left).toDouble()
            val bh = (l.bottom - l.top).toDouble()
            // 外接框 bw = w·cos + h·sin，bh = w·sin + h·cos，解出行本身的 w、h
            var w = (bw * c - bh * s) / det
            var h = (bh * c - bw * s) / det
            if (w <= 1 || h <= 1) {
                w = bw
                h = bh
            }
            val (mx, my) = mapPoint((l.left + l.right) / 2.0, (l.top + l.bottom) / 2.0, degrees, width, height)
            val left = max(0, (mx - w / 2).roundToInt())
            val top = max(0, (my - h / 2).roundToInt())
            val right = min(width, (mx + w / 2).roundToInt())
            val bottom = min(height, (my + h / 2).roundToInt())
            if (right <= left || bottom <= top) null else l.copy(left = left, top = top, right = right, bottom = bottom)
        }
    }

    /**
     * 拉直后转出页面的四角用什么颜色填：取页面四周一圈（宽 2%）中较亮的一半像素的平均色，
     * 即纸色（页边可能有阴影或桌面残留，取亮的一半）。argb 为整页或缩小后的像素。
     */
    fun paperColor(argb: IntArray, width: Int, height: Int): Int {
        require(width > 0 && height > 0 && argb.size >= width * height)
        val band = max(1, (min(width, height) * 0.02).roundToInt())
        val samples = ArrayList<Int>()
        val step = max(1, (width + height) / 400)
        for (y in 0 until height step step) for (x in 0 until width step step) {
            if (x < band || y < band || x >= width - band || y >= height - band) samples += argb[y * width + x]
        }
        if (samples.isEmpty()) return -1
        fun luma(p: Int) = (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8
        val bright = samples.sortedByDescending { luma(it) }.take(max(1, samples.size / 2))
        var r = 0L
        var g = 0L
        var b = 0L
        for (p in bright) {
            r += (p ushr 16) and 255
            g += (p ushr 8) and 255
            b += p and 255
        }
        val k = bright.size
        return (0xFF shl 24) or ((r / k).toInt() shl 16) or ((g / k).toInt() shl 8) or (b / k).toInt()
    }

    private class IntArrayList {
        private var data = IntArray(4096)
        var size = 0
            private set

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }

        fun toArray(): IntArray = data.copyOf(size)
    }
}
