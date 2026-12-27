package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * V-24：拍摄画面上实时识别书脊和左右两页的边界（纯逻辑）。与成品处理用同一套识别（[BookSpread]、[PageDetector]），
 * 画面上看到的分页就是成品的分页。上下边沿纸面与桌面的交界逐点描出，书页弯曲时也贴合。
 */
object LivePages {
    /** 上下边各取的点数。 */
    const val POINTS = 33

    /**
     * [corners] 左上、右上、右下、左下；[top]、[bottom] 从左到右各 [POINTS] 个点（x, y 交替）；
     * [spine] 书脊上端、下端，单页或没找到时为 null。均为归一化坐标。
     * [cut]：有一侧伸出画面，那一页拍不全。
     */
    class Found(val corners: DoubleArray, val top: DoubleArray, val bottom: DoubleArray, val spine: DoubleArray?, val cut: Boolean)

    /** 摊成一串数，供平滑：四角、上边、下边、书脊（没有时缺省）。 */
    fun pack(f: Found): DoubleArray = f.corners + f.top + f.bottom + (f.spine ?: DoubleArray(0))

    fun unpack(v: DoubleArray): Found {
        val a = 8 + 2 * POINTS
        val b = a + 2 * POINTS
        require(v.size == b || v.size == b + 4)
        val c = v.copyOf(8)
        return Found(c, v.copyOfRange(8, a), v.copyOfRange(a, b), if (v.size > b) v.copyOfRange(b, b + 4) else null, outside(c))
    }

    private fun outside(c: DoubleArray) = max(c[0], c[6]) <= 0.02 || min(c[2], c[4]) >= 0.98

    /** [double] 为双页模式。书脊没把握时仍可返回外框，由预览上的手动分割线兜底。 */
    fun find(argb: IntArray, w: Int, h: Int, double: Boolean): Found? {
        if (min(w, h) < 120) return null
        val readings = listOfNotNull(
            PageDetector.detect(argb, w, h, 400), PageDetector.detect(argb, w, h, 320), PageDetector.detect(argb, w, h, 240)
        )
        var spine: DoubleArray? = null
        var frame: PaperFrame? = null
        if (double) {
            val luma = IntArray(w * h) { FingerRemoval.luma(argb[it]) }
            val raw = BookSpread.locate(luma, w, h)
            if (raw.spread >= BookSpread.MIN_SPREAD && raw.vertical) {
                val reading = if (!BookSpread.doubtful(raw)) raw else
                    sharper(raw, argb, w, h) ?: raw.takeIf { it.spread >= 0.6 }
                val plan = reading?.let { BookSpread.plan(it, BookSpread.agree(readings, it, BookSpread.paper(argb, w, h, it), 0.03)) }
                if (plan != null) {
                    spine = doubleArrayOf(plan.top.x, plan.top.y, plan.bottom.x, plan.bottom.y)
                    frame = plan.book
                }
            }
        }
        val f = frame ?: BookSpread.agree(readings)?.takeIf { it.confidence >= 0.55 }?.frame ?: return null
        val top = trace(argb, w, h, f.tl, f.tr, true)
        val bottom = trace(argb, w, h, f.bl, f.br, false)
        if (spine != null) {
            // 书脊两端落到描出的上下边上
            spine[1] = at(top, spine[0])
            spine[3] = at(bottom, spine[2])
        }
        val corners = doubleArrayOf(f.tl.x, f.tl.y, f.tr.x, f.tr.y, f.br.x, f.br.y, f.bl.x, f.bl.y)
        return Found(corners, top, bottom, spine, outside(corners))
    }

    /** 复核书脊的步骤按长边 1000 左右调过，预览画面小，先放大一倍。 */
    private fun sharper(r: BookSpread.Reading, argb: IntArray, w: Int, h: Int): BookSpread.Reading? {
        if (max(w, h) > 800) return BookSpread.refine(r, argb, w, h)
        val big = IntArray(4 * w * h) { argb[it / (2 * w) / 2 * w + it % (2 * w) / 2] }
        return BookSpread.refine(r, big, 2 * w, 2 * h)
    }

    /**
     * 从书页内侧往外走，走到不再像这一列内侧的纸为止。浅色木桌、地板的亮度可能与暗处的纸相同，
     * 所以比的是同一列纸面的亮度和颜色，不用全图统一的门槛。离四边形的边太远就用原来的边。
     */
    private fun trace(argb: IntArray, w: Int, h: Int, a: PaperPoint, b: PaperPoint, up: Boolean): DoubleArray {
        val off = DoubleArray(POINTS)
        val inside = 0.07
        val outside = 0.03
        val y0 = IntArray(3)
        val near = IntArray(21)
        fun colour(x: Int, y: Int, out: IntArray) {
            // 取这一小段里较亮的几点：一行小字不会被当成纸的尽头
            out.fill(0)
            for (i in max(0, x - 10)..min(w - 1, x + 10)) near[i - max(0, x - 10)] =
                FingerRemoval.luma(argb[y * w + i]) shl 16 or i
            val n = min(w - 1, x + 10) - max(0, x - 10) + 1
            near.sort(0, n)
            for (k in n - 7 until n) {
                val p = argb[y * w + (near[k] and 0xffff)]
                out[0] += FingerRemoval.luma(p)
                out[1] += FingerRemoval.cb(p)
                out[2] += FingerRemoval.cr(p)
            }
            for (k in 0..2) out[k] /= 7
        }
        for (i in 0 until POINTS) {
            // 两端略往里取，避开书角
            val t = (i.toDouble() / (POINTS - 1)).coerceIn(0.015, 0.985)
            val x = ((a.x + (b.x - a.x) * t) * w).toInt().coerceIn(0, w - 1)
            val base = a.y + (b.y - a.y) * t
            val dir = if (up) -1 else 1
            val start = ((base - dir * inside) * h).toInt().coerceIn(0, h - 1)
            // 这一列书页内侧的纸色：取较亮的一半，避开文字
            val inner = ArrayList<IntArray>()
            for (k in 0 until (0.05 * h).toInt()) {
                val y = start - dir * k
                if (y in 0 until h) inner += IntArray(3).also { colour(x, y, it) }
            }
            inner.sortByDescending { it[0] }
            val keep = inner.take(max(1, inner.size / 2))
            val ref = DoubleArray(3) { c -> keep.sumOf { it[c].toDouble() } / keep.size }
            var last = start
            var odd = 0
            var y = start
            val limit = ((base + dir * (outside + 0.005)) * h).toInt()
            while (y in 0 until h && (if (up) y >= limit else y <= limit) && odd < 4) {
                colour(x, y, y0)
                val paper = y0[0] > 0.74 * ref[0] && abs(y0[1] - ref[1]) + abs(y0[2] - ref[2]) < 11
                if (paper) {
                    last = y
                    odd = 0
                } else odd++
                y += dir
            }
            val d = last.toDouble() / h - base
            // 起点就不是纸，或一直没走到头：这一点不可信
            off[i] = if (last == start || odd < 4 && last in 1 until h - 1) Double.NaN else d
        }
        val known = off.filter { !it.isNaN() }
        if (known.size < POINTS / 2) off.fill(0.0) else {
            for (i in off.indices) if (off[i].isNaN()) {
                val l = (i downTo 0).firstOrNull { !off[it].isNaN() }
                val r = (i until POINTS).firstOrNull { !off[it].isNaN() }
                off[i] = if (l == null) off[r!!] else if (r == null) off[l] else
                    off[l] + (off[r] - off[l]) * (i - l) / (r - l)
            }
        }
        val out = DoubleArray(POINTS * 2)
        for (i in 0 until POINTS) {
            // 相邻五点取中间值，去掉手指等造成的尖刺
            val near = DoubleArray(5) { off[(i + it - 2).coerceIn(0, POINTS - 1)] }.sortedArray()
            val t = i.toDouble() / (POINTS - 1)
            out[2 * i] = a.x + (b.x - a.x) * t
            out[2 * i + 1] = (a.y + (b.y - a.y) * t + near[2]).coerceIn(0.0, 1.0)
        }
        return out
    }

    private fun at(line: DoubleArray, x: Double): Double {
        for (i in 0 until POINTS - 1) if (x <= line[2 * i + 2] || i == POINTS - 2) {
            val t = ((x - line[2 * i]) / (line[2 * i + 2] - line[2 * i])).coerceIn(0.0, 1.0)
            return line[2 * i + 1] + (line[2 * i + 3] - line[2 * i + 1]) * t
        }
        return line[1]
    }
}
