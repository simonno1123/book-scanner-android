package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * V-20：裁边后的收尾（纯逻辑）。沿印刷文字行拟合整页的上下位移场，把弯曲和倾斜的文字行拉平，
 * 再把四周残留的桌面裁到纸面为止。
 *
 * 保守规则：长文字行少于 [MIN_LINES] 行、各行弯得不一致、位移过大或会折叠时返回 null，不做任何改动
 * （空白页、照片页、竖排页属于这种情况）。裁边绝不越过文字行所在范围。
 */
object PageFinish {
    const val EDGE = 1400
    const val MIN_LINES = 5
    const val GRID = 65
    private const val MAX_TRIM = 0.10
    private const val MAX_SHIFT = 0.08
    private const val MAX_RESIDUAL = 0.0015
    /** 横向次数取高一些：靠书脊的一小段弯得最急。 */
    private const val KX = 7
    private const val KY = 2

    /** 这一页在书里的位置：决定哪一侧是书页外缘（可能露出下面几页的书边）、哪一侧是书脊。 */
    enum class Side { SINGLE, LEFT_PAGE, RIGHT_PAGE }

    /** 一条文字行：x、y 均为归一化坐标。 */
    internal class Line(val x: DoubleArray, val y: DoubleArray)

    /**
     * [shift]：GRID×GRID 位移场（占页高的比例），成品 (x, y) 取自原图 (x, y + shift)。
     * [left] 等为成品四边再裁掉的比例。
     */
    class Plan(val shift: FloatArray, val left: Double, val top: Double, val right: Double, val bottom: Double,
               val lines: Int, val maxShift: Double, internal val edges: PageEdges.Shape? = null) {
        /** 成品 (u, v) 对应的原图位置，写入 out[0]、out[1]（归一化）。先还原页边拉直，再还原行弯曲。 */
        fun source(u: Double, v: Double, out: DoubleArray) {
            out[0] = u
            out[1] = v
            edges?.source(out)
            out[1] += at(out[0], out[1])
        }

        /** 位移场在 (u, v) 处的值，双线性插值。 */
        fun at(u: Double, v: Double): Double {
            val gx = u.coerceIn(0.0, 1.0) * (GRID - 1)
            val gy = v.coerceIn(0.0, 1.0) * (GRID - 1)
            val i = min(gx.toInt(), GRID - 2)
            val j = min(gy.toInt(), GRID - 2)
            val a = gx - i
            val b = gy - j
            val p = j * GRID + i
            return (shift[p] * (1 - a) + shift[p + 1] * a) * (1 - b) +
                (shift[p + GRID] * (1 - a) + shift[p + GRID + 1] * a) * b
        }
    }

    fun plan(argb: IntArray, w: Int, h: Int, side: Side = Side.SINGLE): Plan? {
        if (h < 600 || w < 300) return null
        val luma = IntArray(w * h) {
            val p = argb[it]
            (77 * (p ushr 16 and 255) + 150 * (p ushr 8 and 255) + 29 * (p and 255)) shr 8
        }
        val lines = findLines(luma, w, h)
        if (lines.size < MIN_LINES) return null
        val x0 = lines.minOf { it.x.first() }
        val x1 = lines.maxOf { it.x.last() }
        if (x1 - x0 < 0.45) return null
        val bend = fit(lines) ?: return null
        if (bend.residual > MAX_RESIDUAL) return null
        val y0 = bend.rows.min()
        val y1 = bend.rows.max()
        if (y1 - y0 < 0.15) return null
        // 文字范围以外不外推
        val shift = FloatArray(GRID * GRID) { k ->
            bend.at((k % GRID / (GRID - 1.0)).coerceIn(x0, x1), (k / GRID / (GRID - 1.0)).coerceIn(y0, y1)).toFloat()
        }
        val most = shift.maxOf { abs(it) }.toDouble()
        if (most > MAX_SHIFT) return null
        for (k in GRID until shift.size) if (shift[k] - shift[k - GRID] < -0.4 / (GRID - 1)) return null
        val bare = Plan(shift, 0.0, 0.0, 0.0, 0.0, lines.size, most)
        val cap = doubleArrayOf(x0, y0, 1 - x1, 1 - y1)
        for (i in 0..3) cap[i] = (cap[i] - 0.025).coerceIn(0.0, MAX_TRIM)
        val edges = if (side == Side.SINGLE) null else
            PageEdges.find(argb, w, h, bare, side == Side.RIGHT_PAGE, doubleArrayOf(x0, y0, x1, y1))
        val shaped = Plan(shift, 0.0, 0.0, 0.0, 0.0, lines.size, most, edges)
        // 已找到页边的一侧直接裁到页边；书脊一侧不裁；其余各侧仍逐格裁到纸面
        val start = edges?.cuts() ?: DoubleArray(4)
        for (i in 0..3) if (start[i] > 0) cap[i] = 0.0
        if (side == Side.LEFT_PAGE) cap[2] = 0.0
        if (side == Side.RIGHT_PAGE) cap[0] = 0.0
        val cut = trim(argb, luma, w, h, shaped, cap, start)
        return Plan(shift, cut[0], cut[1], cut[2], cut[3], lines.size, most, edges)
    }

    // ---------------------------------------------------------------- 文字行

    internal fun findLines(luma: IntArray, w: Int, h: Int): List<Line> {
        val ink = inkMask(luma, w, h, 20, 14)
        // 去掉大块（插图、阴影边）和噪点，只留字大小的笔画
        val glyph = BooleanArray(w * h)
        components(ink, w, h) { pixels, n, _, _, cw, ch ->
            if (ch < h * 0.028 && cw < h * 0.05 && n > 6) for (i in 0 until n) glyph[pixels[i]] = true
        }
        val gap = max(3, (h * 0.022).toInt())
        val run = max(4, (h * 0.03).toInt())
        var m = window(glyph, w, h, gap, true, true)
        m = window(m, w, h, gap, true, false)
        m = window(m, w, h, run, true, false)
        m = window(m, w, h, 4, false, false)
        m = window(m, w, h, run, true, true)
        m = window(m, w, h, 4, false, true)

        val out = mutableListOf<Line>()
        val step = max(6, (h * 0.02).toInt())
        components(m, w, h) { pixels, n, left, _, cw, ch ->
            if (cw >= 0.22 * w && ch <= h * 0.06) {
                val bins = max(0, (cw - 1) / step)
                val lo = IntArray(bins) { Int.MAX_VALUE }
                val hi = IntArray(bins) { -1 }
                for (i in 0 until n) {
                    val p = pixels[i]
                    if (!glyph[p]) continue
                    val q = (p % w - left) / step
                    if (q >= bins) continue
                    val y = p / w
                    if (y < lo[q]) lo[q] = y
                    if (y > hi[q]) hi[q] = y
                }
                val used = (0 until bins).filter { hi[it] >= 0 && hi[it] - lo[it] >= h * 0.006 }
                if (used.size >= 8) {
                    val xs = DoubleArray(used.size) { (left + used[it] * step + step / 2.0) / w }
                    val ys = DoubleArray(used.size) { (lo[used[it]] + hi[used[it]]) / 2.0 / h }
                    clean(xs, ys)?.let { out += it }
                }
            }
        }
        return out
    }

    /**
     * 印刷文字所占的区域（包括页码、短标题），用来保证清理页边时不伤到字。
     * [dark] 越小越灵敏：提白时用较小的值，宁可多认，也不能把淡字当成空白抹掉。
     * 返回分析图 [aw]×[ah] 上每个像素所属文字块的编号（从 1 起），0 表示不是文字。
     */
    fun print(luma: IntArray, w: Int, h: Int, aw: Int, ah: Int, dark: Int = 14): IntArray {
        val glyph = BooleanArray(w * h)
        components(inkMask(luma, w, h, 20, dark), w, h) { pixels, n, _, _, cw, ch ->
            if (ch < h * 0.028 && cw < h * 0.05 && n > 6) for (i in 0 until n) glyph[pixels[i]] = true
        }
        val gap = max(3, (h * 0.022).toInt())
        var m = window(glyph, w, h, gap, true, true)
        m = window(m, w, h, 3, false, true)
        m = window(m, w, h, gap, true, false)
        m = window(m, w, h, 3, false, false)
        val out = IntArray(aw * ah)
        val pad = max(2, (ah * 0.0045).roundToInt())
        var id = 0
        components(m, w, h) { pixels, n, left, top, cw, ch ->
            // 贴着画面边缘的多半是桌面、衣服，不当成文字
            if (cw >= 0.008 * h && ch >= 0.006 * h && ch <= 0.045 * h &&
                left > 2 && top > 2 && left + cw < w - 2 && top + ch < h - 2) {
                id++
                var last = -1
                for (i in 0 until n) {
                    val ax = min(aw - 1, (pixels[i] % w) * aw / w)
                    val ay = min(ah - 1, (pixels[i] / w) * ah / h)
                    if (ay * aw + ax == last) continue
                    last = ay * aw + ax
                    for (y in max(0, ay - pad)..min(ah - 1, ay + pad)) for (x in max(0, ax - pad)..min(aw - 1, ax + pad))
                        out[y * aw + x] = id
                }
            }
        }
        return out
    }

    /** 去掉偏离平滑曲线的点（标点、上下标、短横）；整行都不平滑时丢弃。 */
    private fun clean(xs: DoubleArray, ys: DoubleArray): Line? {
        val n = xs.size
        val rows = Array(n) { i ->
            val z = 2 * xs[i] - 1
            doubleArrayOf(1.0, z, z * z, z * z * z)
        }
        val c = leastSquares(rows, ys, DoubleArray(n) { 1.0 }, DoubleArray(4) { 1e-9 }) ?: return null
        val e = DoubleArray(n) { i -> abs(rows[i].indices.sumOf { rows[i][it] * c[it] } - ys[i]) }
        val mid = percentile(e, 0.5)
        if (mid >= 0.0025) return null
        val limit = max(0.0015, 2.5 * mid)
        val keep = (0 until n).filter { e[it] < limit }
        if (keep.size < 8) return null
        return Line(DoubleArray(keep.size) { xs[keep[it]] }, DoubleArray(keep.size) { ys[keep[it]] })
    }

    /** 局部阈值：3×3 高斯平滑后，比边长 2r+1 邻域均值暗 [dark] 以上的像素。 */
    internal fun inkMask(luma: IntArray, w: Int, h: Int, r: Int, dark: Int): BooleanArray {
        val s = IntArray(w * h)
        for (y in 0 until h) {
            val a = max(0, y - 1) * w
            val b = y * w
            val c = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val l = max(0, x - 1)
                val r = min(w - 1, x + 1)
                s[b + x] = (luma[a + l] + 2 * luma[a + x] + luma[a + r] + 2 * luma[b + l] + 4 * luma[b + x] +
                    2 * luma[b + r] + luma[c + l] + 2 * luma[c + x] + luma[c + r] + 8) shr 4
            }
        }
        val sum = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0L
            for (x in 0 until w) {
                row += s[y * w + x]
                sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
            }
        }
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val t = max(0, y - r) * (w + 1)
            val b = min(h, y + r + 1) * (w + 1)
            for (x in 0 until w) {
                val l = max(0, x - r)
                val q = min(w, x + r + 1)
                val area = (q - l).toLong() * ((b - t) / (w + 1))
                out[y * w + x] = (s[y * w + x] + dark) * area < sum[b + q] - sum[b + l] - sum[t + q] + sum[t + l]
            }
        }
        return out
    }

    /** 8 连通区域逐个回调：像素下标、个数、左、上、宽、高。数组在下一次回调时复用。 */
    internal inline fun components(
        mask: BooleanArray, w: Int, h: Int,
        visit: (pixels: IntArray, n: Int, left: Int, top: Int, width: Int, height: Int) -> Unit
    ) {
        val seen = BooleanArray(w * h)
        val queue = IntArray(w * h)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var n = 1
            var head = 0
            queue[0] = start
            seen[start] = true
            var l = start % w
            var r = l
            val top = start / w
            var bottom = top
            while (head < n) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                if (x < l) l = x
                if (x > r) r = x
                if (y > bottom) bottom = y
                for (j in max(0, y - 1)..min(h - 1, y + 1)) for (i in max(0, x - 1)..min(w - 1, x + 1)) {
                    val q = j * w + i
                    if (mask[q] && !seen[q]) {
                        seen[q] = true
                        queue[n++] = q
                    }
                }
            }
            visit(queue, n, l, top, r - l + 1, bottom - top + 1)
        }
    }

    /** 一维膨胀（窗口内任一为真）或腐蚀（窗口内全为真，画面外不算假）。 */
    internal fun window(m: BooleanArray, w: Int, h: Int, size: Int, across: Boolean, grow: Boolean): BooleanArray {
        val out = BooleanArray(w * h)
        // 膨胀与腐蚀的窗口互为镜像，先后各做一次不会移位
        val before = if (grow) size - 1 - size / 2 else size / 2
        val after = size - 1 - before
        val outer = if (across) h else w
        val n = if (across) w else h
        val acc = IntArray(n + 1)
        for (o in 0 until outer) {
            for (i in 0 until n) acc[i + 1] = acc[i] + if (m[if (across) o * w + i else i * w + o]) 1 else 0
            for (i in 0 until n) {
                val a = max(0, i - before)
                val z = min(n, i + after + 1)
                val c = acc[z] - acc[a]
                out[if (across) o * w + i else i * w + o] = if (grow) c > 0 else c == z - a
            }
        }
        return out
    }

    // ---------------------------------------------------------------- 拟合

    private class Fit(val c: DoubleArray, val rows: DoubleArray, val residual: Double) {
        fun at(x: Double, y: Double): Double {
            val t = terms(x, y)
            var s = 0.0
            for (i in t.indices) s += t[i] * c[i]
            return s
        }
    }

    private fun terms(x: Double, y: Double): DoubleArray {
        val u = 2 * x - 1
        val v = 2 * y - 1
        val out = DoubleArray(KX * (KY + 1))
        var p = 1.0
        var k = 0
        for (i in 1..KX) {
            p *= u
            var q = 1.0
            for (j in 0..KY) {
                out[k++] = p * q
                q *= v
            }
        }
        return out
    }

    /** 每行一个高度 + 全页共用的平滑位移场，迭代降低离群点权重。 */
    private fun fit(lines: List<Line>): Fit? {
        val n = lines.size
        val m = KX * (KY + 1)
        val total = lines.sumOf { it.x.size }
        val xs = DoubleArray(total)
        val ys = DoubleArray(total)
        val id = IntArray(total)
        var k = 0
        lines.forEachIndexed { i, l -> for (j in l.x.indices) { xs[k] = l.x[j]; ys[k] = l.y[j]; id[k++] = i } }
        var level = DoubleArray(n) { lines[it].y.average() }
        val weight = DoubleArray(total) { 1.0 }
        val damp = DoubleArray(n + m) { i ->
            if (i < n) 1e-9 else {
                val a = (i - n) / (KY + 1) + 1
                val b = (i - n) % (KY + 1)
                val r = 0.03 * (1 + a + 2 * b)
                r * r
            }
        }
        var c = DoubleArray(n + m)
        val error = DoubleArray(total)
        repeat(8) {
            val rows = Array(total) { i ->
                DoubleArray(n + m).also { row ->
                    row[id[i]] = 1.0
                    terms(xs[i], level[id[i]]).copyInto(row, n)
                }
            }
            c = leastSquares(rows, ys, weight, damp) ?: return null
            for (i in 0 until total) {
                var s = 0.0
                for (j in 0 until n + m) s += rows[i][j] * c[j]
                error[i] = abs(s - ys[i])
                val q = 1 / max(1.0, error[i] / 0.0015)
                weight[i] = q * q
            }
            level = c.copyOf(n)
        }
        return Fit(c.copyOfRange(n, n + m), level, percentile(error, 0.9))
    }

    /** 带权、带对角阻尼的最小二乘（正规方程 + 选主元消去）。 */
    internal fun leastSquares(rows: Array<DoubleArray>, y: DoubleArray, w: DoubleArray, damp: DoubleArray): DoubleArray? {
        val n = damp.size
        val a = Array(n) { i -> DoubleArray(n + 1).also { it[i] = damp[i] } }
        for (r in rows.indices) {
            val v = rows[r]
            for (i in 0 until n) {
                val f = v[i] * w[r]
                if (f == 0.0) continue
                val ai = a[i]
                for (j in 0 until n) ai[j] += f * v[j]
                ai[n] += f * y[r]
            }
        }
        for (i in 0 until n) {
            var p = i
            for (r in i + 1 until n) if (abs(a[r][i]) > abs(a[p][i])) p = r
            if (abs(a[p][i]) < 1e-14) return null
            val t = a[i]
            a[i] = a[p]
            a[p] = t
            for (r in i + 1 until n) {
                val f = a[r][i] / a[i][i]
                if (f != 0.0) for (j in i..n) a[r][j] -= f * a[i][j]
            }
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var s = a[i][n]
            for (j in i + 1 until n) s -= a[i][j] * x[j]
            x[i] = s / a[i][i]
        }
        return x
    }

    internal fun percentile(v: DoubleArray, p: Double): Double {
        val s = v.sortedArray()
        return s[((s.size - 1) * p).roundToInt()]
    }

    // ---------------------------------------------------------------- 裁边

    /** 每次把最不像纸的一边往里收一格，直到四边都是纸或到达 [cap]（左、上、右、下）。 */
    private fun trim(argb: IntArray, luma: IntArray, w: Int, h: Int, plan: Plan, cap: DoubleArray, start: DoubleArray): DoubleArray {
        val sh = 600
        val sw = max(100, (w * 600.0 / h).roundToInt())
        val light = IntArray(sw * sh)
        val chroma = IntArray(sw * sh)
        val at = DoubleArray(2)
        for (y in 0 until sh) for (x in 0 until sw) {
            val v = (y + 0.5) / sh
            val u = (x + 0.5) / sw
            plan.source(u, v, at)
            val cy = (at[1] * h).toInt()
            val cx = (at[0] * w).toInt()
            var s = 0
            var r = 0
            var g = 0
            var b = 0
            for (j in -1..1) for (i in -1..1) {
                val p = (cy + j).coerceIn(0, h - 1) * w + (cx + i).coerceIn(0, w - 1)
                s += luma[p]
                r += argb[p] ushr 16 and 255
                g += argb[p] ushr 8 and 255
                b += argb[p] and 255
            }
            light[y * sw + x] = s / 9
            chroma[y * sw + x] = (maxOf(r, g, b) - minOf(r, g, b)) / 9
        }
        val centre = ArrayList<Double>()
        for (y in sh / 5 until sh * 4 / 5 step 2) for (x in sw / 5 until sw * 4 / 5 step 2) centre += light[y * sw + x].toDouble()
        val level = percentile(centre.toDoubleArray(), 0.75)
        var paper = BooleanArray(sw * sh) { light[it] > 0.55 * level && chroma[it] < 45 }
        // 闭运算盖掉文字，剩下的非纸面才是桌面、封面或手
        for (across in listOf(true, false)) paper = window(paper, sw, sh, 9, across, true)
        for (across in listOf(true, false)) paper = window(paper, sw, sh, 9, across, false)

        val cut = IntArray(4) { (start[it] * if (it % 2 == 0) sw else sh).roundToInt() }
        val limit = IntArray(4) { (cap[it] * if (it % 2 == 0) sw else sh).toInt() }
        fun share(side: Int): Double {
            val across = side % 2 == 1
            val fixed = when (side) {
                0 -> cut[0]
                1 -> cut[1]
                2 -> sw - 1 - cut[2]
                else -> sh - 1 - cut[3]
            }
            val from = if (across) cut[0] else cut[1]
            val to = if (across) sw - cut[2] else sh - cut[3]
            var good = 0
            for (i in from until to) if (paper[if (across) fixed * sw + i else i * sw + fixed]) good++
            return good.toDouble() / max(1, to - from)
        }
        while (true) {
            var worst = -1
            var least = 0.985
            for (side in 0..3) if (cut[side] < limit[side]) {
                val s = share(side)
                if (s < least) {
                    least = s
                    worst = side
                }
            }
            if (worst < 0) break
            cut[worst]++
        }
        return DoubleArray(4) { if (start[it] > 0) start[it] else cut[it].toDouble() / if (it % 2 == 0) sw else sh }
    }
}
