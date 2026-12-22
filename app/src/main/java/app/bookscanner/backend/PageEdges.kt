package app.bookscanner.backend

import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * V-21：找到一页真正的外缘和上下纸边，让成品裁得整齐（纯逻辑）。
 *
 * 翻开的书外侧会露出下面几页的书边，外缘本身也常是斜的或略弯。这里在文字以外的页边里找最靠内的一条
 * 贯穿全高的长边，上下边则沿纸面与桌面的交界拟合。只在页边空白里挪动像素，文字区域保持不动。
 * 哪一条边没把握，就保持原样。
 */
object PageEdges {
    private const val H = 1000
    private const val INSET = 0.006

    /** [flip] 为右页（外缘在右）。outer = 上端、下端位置与中部弯曲；top、bottom 为二次曲线系数（常数项在前）。 */
    class Shape internal constructor(
        private val flip: Boolean, val outer: DoubleArray?, val top: DoubleArray?, val bottom: DoubleArray?,
        private val textLeft: Double, private val textTop: Double, private val textBottom: Double
    ) {
        private val xl = outer?.let { it[0] + INSET } ?: 0.0
        private val yt = top?.let { curve(it, 0.5) + INSET } ?: 0.0
        private val yb = bottom?.let { curve(it, 0.5) - INSET } ?: 1.0

        /** 四边（左、上、右、下）要裁掉的比例，0 表示这一边没有结果。 */
        fun cuts(): DoubleArray {
            val x = max(0.0, xl)
            return doubleArrayOf(if (flip) 0.0 else x, max(0.0, yt), if (flip) x else 0.0, max(0.0, 1 - yb))
        }

        fun source(p: DoubleArray) {
            var x = if (flip) 1 - p[0] else p[0]
            var y = p[1]
            val v = y
            if (outer != null && x < textLeft && textLeft - xl > 0.01) {
                val e = outer[0] + (outer[1] - outer[0]) * v + 4 * outer[2] * v * (1 - v) + INSET
                x += (e - xl) * min(1.2, (textLeft - x) / (textLeft - xl))
            }
            if (top != null && y < textTop && textTop - yt > 0.01) {
                y += (curve(top, x) + INSET - yt) * min(1.2, (textTop - y) / (textTop - yt))
            } else if (bottom != null && y > textBottom && yb - textBottom > 0.01) {
                y += (curve(bottom, x) - INSET - yb) * min(1.2, (y - textBottom) / (yb - textBottom))
            }
            p[0] = if (flip) 1 - x else x
            p[1] = y
        }
    }

    private fun curve(c: DoubleArray, x: Double) = c[0] + c[1] * x + c[2] * x * x

    /** [text] 为长文字行的左、上、右、下范围（归一化）。 */
    fun find(argb: IntArray, sw: Int, sh: Int, flat: PageFinish.Plan, flip: Boolean, text: DoubleArray): Shape? {
        val h = H
        val w = (sw.toDouble() * H / sh).roundToInt()
        if (w < 200) return null
        val luma = IntArray(w * h)
        val chroma = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val u = ((if (flip) w - 1 - x else x) + 0.5) / w
            val v = (y + 0.5) / h
            val p = sample(argb, sw, sh, u * sw - 0.5, (v + flat.at(u, v)) * sh - 0.5)
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            luma[y * w + x] = (77 * r + 150 * g + 29 * b) shr 8
            chroma[y * w + x] = maxOf(r, g, b) - minOf(r, g, b)
        }
        val centre = ArrayList<Double>()
        for (y in h / 5 until h * 4 / 5 step 4) for (x in w / 5 until w * 4 / 5 step 4) centre += luma[y * w + x].toDouble()
        val paper = PageFinish.percentile(centre.toDoubleArray(), 0.75)
        if (paper < 60) return null
        val glyph = BooleanArray(w * h)
        PageFinish.components(PageFinish.inkMask(luma, w, h, 14, 24), w, h) { pixels, n, _, _, cw, ch ->
            if (ch < h * 0.03 && ch >= 4 && cw < h * 0.05 && n > 8) for (i in 0 until n) glyph[pixels[i]] = true
        }
        // V-22：文字行给出的左边界是按格取的，会漏掉行首（右页为行尾）的一两个字。
        // 从那里逐列往外走，直到连续一段没有笔画，才算空白页边
        var ink = ((if (flip) 1 - text[2] else text[0]) * w).toInt().coerceIn(0, w - 1)
        var blank = 0
        var column = ink
        while (column > 0 && blank < 14) {
            column--
            var n = 0
            for (y in h / 20 until h * 19 / 20) if (glyph[y * w + column]) n++
            if (n >= 4) {
                ink = column
                blank = 0
            } else blank++
        }
        val left = ink.toDouble() / w
        val outer = longEdge(luma, glyph, w, h, paper, left, 0.75, 60)

        var mask = BooleanArray(w * h) { luma[it] > 0.55 * paper && chroma[it] < 45 }
        mask = PageFinish.window(mask, w, h, 15, true, true)
        mask = PageFinish.window(mask, w, h, 15, false, true)
        mask = PageFinish.window(mask, w, h, 15, true, false)
        mask = PageFinish.window(mask, w, h, 15, false, false)
        val from = ((outer?.let { max(it[0], it[1]) } ?: 0.0) * w).toInt() + 6
        val top = paperEdge(mask, w, h, from, (text[1].coerceIn(0.02, 0.4) * h).toInt(), true)
        var bottom = paperEdge(mask, w, h, from, (text[3].coerceIn(0.6, 0.98) * h).toInt(), false)
        // 文字上下的页眉、页码也不能被挤压：可挪动的范围止于最外面的一行字
        var firstInk = text[1]
        var lastInk = text[3]
        val t0 = top?.let { curve(it, 0.5) } ?: 0.0
        val b0 = bottom?.let { curve(it, 0.5) } ?: 1.0
        for (y in 0 until h) {
            var n = 0
            for (x in from + 4 until w - 8) if (glyph[y * w + x]) n++
            val v = y.toDouble() / h
            if (n > 2 && v > t0 + 0.02 && v < firstInk) firstInk = v
            if (n > 2 && v < b0 - 0.02 && v > lastInk) lastInk = v
        }
        // V-22：书的下边也会露出下层书页的边线，同样取文字以下最靠内的长边
        val down = min(h, h * 15 / 100)
        val under = longEdge(
            IntArray(down * w) { luma[(h - 1 - it % down) * w + it / down] },
            BooleanArray(down * w) { glyph[(h - 1 - it % down) * w + it / down] },
            down, w, paper, (1 - lastInk) * h / down, 0.55, 40
        )?.let { e ->
            val k = down.toDouble() / h
            doubleArrayOf(1 - e[0] * k, (e[0] - e[1] - 4 * e[2]) * k, 4 * e[2] * k)
        }
        if (under != null && (bottom == null || curve(under, 0.5) < curve(bottom, 0.5))) bottom = under
        if (outer == null && top == null && bottom == null) return null
        return Shape(flip, outer, top, bottom, left - 0.006, firstInk - 0.012, lastInk + 0.012)
    }

    /** 文字左侧最靠内、不穿过文字的一条长边：至少 [need] 的行上看得到，上下两端相差不超过 [slope] 像素。 */
    private fun longEdge(
        luma: IntArray, glyph: BooleanArray, w: Int, h: Int, paper: Double, textLeft: Double, need: Double, slope: Int
    ): DoubleArray? {
        val limit = min(w - 8, (textLeft * w - 12).toInt())
        if (limit < 12) return null
        val rows = (20 until h - 20 step 10).toList()
        val wide = limit + 6
        val hit = Array(rows.size) { BooleanArray(limit) }
        val ink = Array(rows.size) { BooleanArray(limit) }
        val line = DoubleArray(wide)
        val strength = DoubleArray(limit)
        rows.forEachIndexed { i, y ->
            for (x in 0 until wide) {
                var s = 0
                for (j in -7..7) s += luma[(y + j) * w + x]
                line[x] = s / 15.0
            }
            for (x in 0 until limit) {
                if (x < 3) continue
                val a = line[x - 3]
                val b = line[x + 3]
                strength[x] = max(abs(a - b), 2 * max(0.0, min(a, b) - line[x])) / paper
            }
            for (x in 1 until limit - 1) {
                hit[i][x] = max(strength[x], max(strength[x - 1], strength[x + 1])) > 0.03
                var n = false
                for (j in -4..4) for (k in -2..2) {
                    val q = x + k
                    if (q in 0 until w && glyph[(y + j) * w + q]) n = true
                }
                ink[i][x] = n
            }
        }
        var inner = -1.0
        val found = ArrayList<DoubleArray>()
        for (a in 2 until limit step 2) for (b in max(2, a - slope)..min(limit - 1, a + slope) step 2) for (c in -12..12 step 3) {
            var good = 0
            var crossed = 0
            var sum = 0.0
            var inside = true
            for (i in rows.indices) {
                val t = rows[i] / (h - 1.0)
                val x = a + (b - a) * t + 4 * c * t * (1 - t)
                if (x < 1 || x >= limit - 0.5) {
                    inside = false
                    break
                }
                val k = min(limit - 1, x.roundToInt())
                if (hit[i][k]) good++
                if (ink[i][k]) crossed++
                sum += x
            }
            if (!inside || good < need * rows.size || crossed > 0.03 * rows.size) continue
            val mean = sum / rows.size
            inner = max(inner, mean)
            found += doubleArrayOf(mean, good.toDouble(), a.toDouble(), b.toDouble(), c.toDouble())
        }
        val best = found.filter { it[0] >= inner - 6 }.maxByOrNull { it[1] } ?: return null
        return doubleArrayOf(best[2] / w, best[3] / w, best[4] / w)
    }

    /** 从文字往外走到纸面尽头，拟合二次曲线；手指、桌面杂物造成的离群点不参与。 */
    private fun paperEdge(mask: BooleanArray, w: Int, h: Int, from: Int, start: Int, up: Boolean): DoubleArray? {
        val xs = (from until w - 4 step 4).toList()
        if (xs.size < 30) return null
        val ys = DoubleArray(xs.size) { i ->
            var y = start
            if (up) {
                while (y > 0 && mask[(y - 1) * w + xs[i]]) y--
            } else {
                while (y < h && mask[y * w + xs[i]]) y++
            }
            y.toDouble()
        }
        val us = DoubleArray(xs.size) { xs[it].toDouble() / w }
        fun fit(at: List<Int>): DoubleArray? = PageFinish.leastSquares(
            Array(at.size) { doubleArrayOf(1.0, us[at[it]], us[at[it]] * us[at[it]]) },
            DoubleArray(at.size) { ys[at[it]] }, DoubleArray(at.size) { 1.0 }, DoubleArray(3) { 1e-9 }
        )
        val random = Random(1)
        var best: DoubleArray? = null
        var most = 0
        repeat(300) {
            val pick = List(3) { random.nextInt(xs.size) }
            if (us[pick.max()] - us[pick.min()] < 0.3 || pick.toSet().size < 3) return@repeat
            val c = fit(pick) ?: return@repeat
            if (abs(c[2]) > 0.25 * h) return@repeat
            val n = us.indices.count { abs(curve(c, us[it]) - ys[it]) < 3 }
            if (n > most) {
                most = n
                best = c
            }
        }
        val c = best ?: return null
        if (most < 0.5 * xs.size) return null
        val fine = fit(us.indices.filter { abs(curve(c, us[it]) - ys[it]) < 4 }) ?: return null
        val out = DoubleArray(3) { fine[it] / h }
        // 纸面一直伸到画面外：没有真正的边，不处理
        val mid = curve(out, 0.5)
        return if (if (up) mid < 0.004 else mid > 0.996) null else out
    }

    private fun sample(a: IntArray, w: Int, h: Int, x: Double, y: Double): Int {
        val cx = x.coerceIn(0.0, w - 1.001)
        val cy = y.coerceIn(0.0, h - 1.001)
        val i = cx.toInt()
        val j = cy.toInt()
        val fx = ((cx - i) * 256).toInt()
        val fy = ((cy - j) * 256).toInt()
        val p = a[j * w + i]
        val q = a[j * w + i + 1]
        val r = a[(j + 1) * w + i]
        val s = a[(j + 1) * w + i + 1]
        fun mix(k: Int): Int = (((p ushr k and 255) * (256 - fx) + (q ushr k and 255) * fx) * (256 - fy) +
            ((r ushr k and 255) * (256 - fx) + (s ushr k and 255) * fx) * fy) shr 16
        return (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }
}
