package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 弯曲文字行逐行拉直（V-13b，纯 Kotlin，便于单元测试）。
 *
 * V-13 只能把整页转一个角度；书页弯曲时文字行本身是弧形，整页旋转拉不直。这里估计一个平滑的
 * 「竖直位移场」：中线（页面正中一列）处高度为 y 的文字行，在第 x 列比中线处低 d(x, y) 像素。
 * 拉直时成品 (x, y) 取原图 (x, y + d(x, y))，每列只做上下挪动，文字横向位置不变。
 *
 * 做法：
 *  1. 找出文字笔画像素（与 V-13 相同），把文字范围竖着切成 [STRIPS] 条、横着分成 [WINDOWS] 段；
 *  2. 每段里相邻两条的「每行笔画数」曲线做归一化互相关，得到两条之间文字行上下错开多少（亚像素）；
 *     搜索范围不超过半个行距，不会错到相邻行；
 *  3. 用 d(x, y) = Σ (a_m + b_m·t)·u^m（u 为横向、t 为纵向的归一化坐标，m = 1..4）拟合所有错开量，
 *     去掉明显不合的测量（插图、照片）再拟合一次；
 *  4. 按拟合结果把分析图拉直后再测一次，弯曲必须明显变小才算数。
 *
 * 没把握就返回 null（界面不改动页面）：文字太少（空白页）或太多（照片），找不到行距，
 * 可用的测量太少或大量不合，拟合误差大（各行弯得不一致），弯曲太小（不需要，整页倾斜用 V-13），
 * 位移超过页高 10%，拉直后复测仍明显弯曲。
 */
object TextDewarp {
    /** 分析用图长边上限（像素），与 V-13 相同。 */
    const val SIZE = TextStraighten.SIZE
    const val STRIPS = 16
    const val WINDOWS = 8
    private const val NPAR = 8

    /**
     * 位移场。系数以分析图像素为单位（分析图 [width] × [height]）；因为坐标是归一化的，
     * 换到任意尺寸的同一页时只需按高度比例缩放（见 [shift]）。
     */
    class Model internal constructor(private val c: DoubleArray, val width: Int, val height: Int) {
        init {
            require(c.size == NPAR)
        }

        /** 页面尺寸 pageW × pageH 下，第 y 行的 d(x) = Σ k[m-1]·u^m 的系数（已换算为该尺寸的像素）。 */
        fun row(y: Double, pageW: Int, pageH: Int): DoubleArray {
            val t = (y - pageH / 2.0) / (pageH / 2.0)
            val s = pageH.toDouble() / height
            return DoubleArray(4) { (c[it] + c[it + 4] * t) * s }
        }

        /** 页面尺寸 pageW × pageH 下 (x, y) 处的位移 d（像素）。 */
        fun shift(x: Double, y: Double, pageW: Int, pageH: Int): Double = eval(row(y, pageW, pageH), x, pageW)

        /** 页面尺寸下全页最大的 |d|（按网格取样，略放宽）。 */
        fun maxShift(pageW: Int, pageH: Int): Double {
            var m = 0.0
            for (j in 0..32) for (i in 0..32) {
                m = max(m, abs(shift(pageW * i / 32.0, pageH * j / 32.0, pageW, pageH)))
            }
            return m
        }

        companion object {
            /** d(x) = Σ k[m-1]·u^m，u = (x - w/2) / (w/2)。 */
            fun eval(k: DoubleArray, x: Double, pageW: Int): Double {
                val u = (x - pageW / 2.0) / (pageW / 2.0)
                return u * (k[0] + u * (k[1] + u * (k[2] + u * k[3])))
            }
        }
    }

    /**
     * 估计细节：pitch 行距，measured 有效测量数，kept 拟合保留数，rms 拟合误差，
     * curve 弯曲量（去掉每行的直线部分后最大偏离，像素），maxShift 最大位移，curveAfter 拉直后复测的弯曲量。
     */
    class Estimate(
        val model: Model, val pitch: Int, val measured: Int, val kept: Int, val rms: Double,
        val curve: Double, val maxShift: Double, val curveAfter: Double?
    )

    /** 分析图尺寸：长边不超过 [SIZE]。 */
    fun analysisSize(width: Int, height: Int): Pair<Int, Int> = TextStraighten.analysisSize(width, height)

    /**
     * @param luma 灰度图（0–255），width × height（分析图）
     * @return 有把握且确实弯曲时返回位移场，否则 null
     */
    fun estimate(luma: IntArray, width: Int, height: Int): Model? {
        val e = analyze(luma, width, height) ?: return null
        if (!accepts(e, height)) return null
        val after = verify(luma, width, height, e.model) ?: return null
        return e.model.takeIf { after <= max(1.5, e.curve * 0.3) }
    }

    /** 拟合结果是否满足「有把握且确实弯曲」（不含复测）。 */
    fun accepts(e: Estimate, height: Int): Boolean =
        e.measured >= 40 && e.measured >= 0.45 * (STRIPS - 1) * WINDOWS &&
            e.kept >= 0.7 * e.measured &&
            e.rms <= max(0.6, 0.06 * e.pitch) &&
            e.curve >= max(2.5, 0.25 * e.pitch) &&
            e.maxShift <= 0.1 * height

    /** 只做测量与拟合（不按弯曲大小过滤、不复测），供测试与诊断。无法测量时返回 null。 */
    fun analyze(luma: IntArray, width: Int, height: Int): Estimate? {
        require(width > 0 && height > 0 && luma.size >= width * height)
        if (min(width, height) < 64) return null
        val mask = BooleanArray(width * height)
        val mx = (width * 0.03).roundToInt()
        val my = (height * 0.03).roundToInt()
        for (y in my until height - my) for (x in mx until width - mx) mask[y * width + x] = true
        val area = mask.count { it }
        val pts = TextStraighten.darkPixels(luma, width, height, mask)
        val n = pts.size / 2
        if (n < 400 || n > area * 0.35) return null
        val m = measure(pts, width, height) ?: return null
        val fit = robustFit(m.items, width, height) ?: return null
        val (curve, maxShift) = curvature(fit.model, m.extent, width, height)
        return Estimate(fit.model, m.pitch, m.items.size, fit.kept, fit.rms, curve, maxShift, null)
    }

    /** 按位移场把分析图拉直后复测弯曲量；无法复测时返回 null。 */
    fun verify(luma: IntArray, width: Int, height: Int, model: Model): Double? {
        val flat = remap(luma, width, height, model, fillOf(luma, width, height))
        val again = analyze(flat, width, height) ?: return null
        return again.curve
    }

    /** 拉直灰度图：成品 (x, y) 取原图 (x, y + d)，上下线性插值，超出原图处填 fill。 */
    fun remap(luma: IntArray, width: Int, height: Int, model: Model, fill: Int): IntArray {
        val out = IntArray(width * height)
        for (y in 0 until height) {
            val k = model.row(y.toDouble(), width, height)
            for (x in 0 until width) {
                val sy = y + Model.eval(k, x.toDouble(), width)
                val iy = floor(sy).toInt()
                val f = sy - iy
                out[y * width + x] = when {
                    iy < 0 || iy > height - 1 -> fill
                    iy == height - 1 -> if (f < 1e-6) luma[iy * width + x] and 255 else fill
                    else -> {
                        val a = luma[iy * width + x] and 255
                        val b = luma[(iy + 1) * width + x] and 255
                        (a + (b - a) * f).roundToInt()
                    }
                }
            }
        }
        return out
    }

    /**
     * 拉直后识别行的位置：行框中心按位移场反算（中线处的高度），框高减去行在框宽内的弯曲幅度
     * （弯曲的行外接框比行本身高）。超出页面的部分截掉，整行出界时丢弃。
     */
    fun mapLines(lines: List<OcrLine>, model: Model, pageW: Int, pageH: Int): List<OcrLine> = lines.mapNotNull { l ->
        val mx = (l.left + l.right) / 2.0
        val my = (l.top + l.bottom) / 2.0
        // 解 y' + d(mx, y') = my
        var y = my
        repeat(8) { y = my - model.shift(mx, y, pageW, pageH) }
        var lo = Double.MAX_VALUE
        var hi = -Double.MAX_VALUE
        for (i in 0..8) {
            val d = model.shift(l.left + (l.right - l.left) * i / 8.0, y, pageW, pageH)
            lo = min(lo, d)
            hi = max(hi, d)
        }
        val h0 = (l.bottom - l.top).toDouble()
        val h = max(h0 - (hi - lo), min(h0, 4.0))
        val top = max(0, (y - h / 2).roundToInt())
        val bottom = min(pageH, (y + h / 2).roundToInt())
        val left = max(0, l.left)
        val right = min(pageW, l.right)
        if (right <= left || bottom <= top) null else l.copy(left = left, top = top, right = right, bottom = bottom)
    }

    // ------------------------------------------------------------------ 测量

    /** 一次测量：xa、xb 两条的中心，y 段中心，shift 为 xb 处比 xa 处低多少，weight 为互相关峰值。 */
    internal class Item(val xa: Double, val xb: Double, val y: Double, val shift: Double, val weight: Double)

    private class Measured(val pitch: Int, val items: List<Item>, val extent: IntArray)

    private fun measure(pts: IntArray, width: Int, height: Int): Measured? {
        val n = pts.size / 2
        val dark = BooleanArray(width * height)
        val xs = IntArray(n)
        val ys = IntArray(n)
        for (i in 0 until n) {
            xs[i] = pts[2 * i]
            ys[i] = pts[2 * i + 1]
            dark[ys[i] * width + xs[i]] = true
        }
        xs.sort()
        ys.sort()
        val tx0 = xs[(n * 0.01).toInt()]
        val tx1 = xs[(n * 0.99).toInt()]
        val ty0 = ys[(n * 0.01).toInt()]
        val ty1 = ys[(n * 0.99).toInt()]
        if (tx1 - tx0 < width * 0.3 || ty1 - ty0 < height * 0.2) return null

        // 行距：中间三分之一宽度内每行笔画数的自相关，第一个明显的峰
        val third = (tx1 - tx0) / 3.0
        val center = smooth(columnProfile(dark, width, height, (tx0 + third).toInt(), (tx1 - third).toInt()))
        val len = ty1 - ty0 + 1
        val prof = DoubleArray(len) { center[ty0 + it] }
        val mean = prof.average()
        for (i in prof.indices) prof[i] -= mean
        val den = prof.sumOf { it * it }
        if (den <= 0) return null
        val maxLag = len / 4
        val ac = DoubleArray(maxLag + 1)
        for (lag in 1 until maxLag) {
            var s = 0.0
            for (i in 0 until len - lag) s += prof[i] * prof[i + lag]
            ac[lag] = s / den
        }
        var pitch = -1
        for (lag in 3..maxLag - 2) {
            if (ac[lag] > ac[lag - 1] && ac[lag] >= ac[lag + 1] && ac[lag] > 0.2) {
                pitch = lag
                break
            }
        }
        if (pitch < 0) return null

        val step = (tx1 - tx0).toDouble() / STRIPS
        val centers = DoubleArray(STRIPS) { tx0 + step * (it + 0.5) }
        val profiles = Array(STRIPS) { k ->
            val a = max(0, (centers[k] - step).roundToInt())
            val b = min(width, (centers[k] + step).roundToInt())
            smooth(columnProfile(dark, width, height, a, b))
        }
        val r = (pitch * 0.45).roundToInt().coerceIn(2, 25)
        val wh = (ty1 - ty0).toDouble() / WINDOWS
        val items = ArrayList<Item>()
        val scores = DoubleArray(2 * r + 1)
        for (j in 0 until WINDOWS) {
            val y0 = (ty0 + j * wh).toInt()
            val y1 = (ty0 + (j + 1) * wh).toInt()
            val rows = y1 - y0
            if (rows < 2 * pitch) continue
            for (k in 0 until STRIPS - 1) {
                val pa = profiles[k]
                val pb = profiles[k + 1]
                var sa = 0.0
                for (y in y0 until y1) sa += pa[y]
                if (sa < rows * 0.5) continue
                val ma = sa / rows
                var na = 0.0
                for (y in y0 until y1) na += (pa[y] - ma) * (pa[y] - ma)
                na = sqrt(na)
                if (na <= 0) continue
                for (s in -r..r) {
                    val lo = y0 + s
                    val hi = y1 + s
                    if (lo < 0 || hi > height) {
                        scores[s + r] = -1.0
                        continue
                    }
                    var sb = 0.0
                    for (y in lo until hi) sb += pb[y]
                    if (sb < rows * 0.5) {
                        scores[s + r] = -1.0
                        continue
                    }
                    val mb = sb / rows
                    var nb = 0.0
                    var dot = 0.0
                    for (i in 0 until rows) {
                        val b = pb[lo + i] - mb
                        nb += b * b
                        dot += (pa[y0 + i] - ma) * b
                    }
                    scores[s + r] = if (nb > 0) dot / (na * sqrt(nb)) else -1.0
                }
                var bi = 0
                for (i in scores.indices) if (scores[i] > scores[bi]) bi = i
                val peak = scores[bi]
                if (peak < 0.5 || bi == 0 || bi == 2 * r) continue
                val l = scores[bi - 1]
                val c = scores[bi]
                val rr = scores[bi + 1]
                val dd = l - 2 * c + rr
                val sub = if (dd < 0) 0.5 * (l - rr) / dd else 0.0
                items += Item(centers[k], centers[k + 1], (y0 + y1) / 2.0, bi - r + sub, peak)
            }
        }
        return Measured(pitch, items, intArrayOf(tx0, tx1, ty0, ty1))
    }

    /** 列 [x0, x1) 内每行的笔画像素数。 */
    private fun columnProfile(dark: BooleanArray, width: Int, height: Int, x0: Int, x1: Int): DoubleArray {
        val p = DoubleArray(height)
        for (y in 0 until height) {
            var c = 0
            val base = y * width
            for (x in max(0, x0) until min(width, x1)) if (dark[base + x]) c++
            p[y] = c.toDouble()
        }
        return p
    }

    /** [1, 2, 1] / 4 平滑，两端不变。 */
    private fun smooth(p: DoubleArray): DoubleArray {
        val q = p.copyOf()
        for (i in 1 until p.size - 1) q[i] = (p[i - 1] + 2 * p[i] + p[i + 1]) / 4.0
        return q
    }

    // ------------------------------------------------------------------ 拟合

    private class Fit(val model: Model, val rms: Double, val kept: Int)

    private fun basis(u: Double, t: Double): DoubleArray {
        val u2 = u * u
        val u3 = u2 * u
        val u4 = u3 * u
        return doubleArrayOf(u, u2, u3, u4, u * t, u2 * t, u3 * t, u4 * t)
    }

    /** 加权最小二乘拟合相邻两条的错开量；去掉明显不合的测量后再拟合，最多两轮。 */
    private fun robustFit(all: List<Item>, width: Int, height: Int): Fit? {
        if (all.size < NPAR * 2) return null
        var items = all
        var (c, rms, res) = fitOnce(items, width, height) ?: return null
        repeat(2) {
            val lim = max(0.8, 2.5 * rms)
            val kept = items.filterIndexed { i, _ -> abs(res[i]) <= lim }
            if (kept.size == items.size || kept.size < NPAR * 2) return@repeat
            items = kept
            val again = fitOnce(items, width, height) ?: return null
            c = again.first
            rms = again.second
            res = again.third
        }
        return Fit(Model(c, width, height), rms, items.size)
    }

    private fun fitOnce(items: List<Item>, width: Int, height: Int): Triple<DoubleArray, Double, DoubleArray>? {
        val cx = width / 2.0
        val cy = height / 2.0
        val m = Array(NPAR) { DoubleArray(NPAR) }
        val v = DoubleArray(NPAR)
        val rows = items.map { item ->
            val t = (item.y - cy) / (height / 2.0)
            val fa = basis((item.xa - cx) / (width / 2.0), t)
            val fb = basis((item.xb - cx) / (width / 2.0), t)
            DoubleArray(NPAR) { i -> fb[i] - fa[i] }
        }
        for ((idx, it) in items.withIndex()) {
            val a = rows[idx]
            for (i in 0 until NPAR) {
                v[i] += it.weight * a[i] * it.shift
                for (j in 0 until NPAR) m[i][j] += it.weight * a[i] * a[j]
            }
        }
        for (i in 0 until NPAR) m[i][i] += 1e-3
        val c = solve(m, v) ?: return null
        val res = DoubleArray(items.size)
        var se = 0.0
        var sw = 0.0
        for ((idx, it) in items.withIndex()) {
            var p = 0.0
            for (i in 0 until NPAR) p += rows[idx][i] * c[i]
            res[idx] = p - it.shift
            se += it.weight * res[idx] * res[idx]
            sw += it.weight
        }
        if (sw <= 0) return null
        return Triple(c, sqrt(se / sw), res)
    }

    /** 高斯消元（部分选主元）。奇异时返回 null。 */
    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { a[it].copyOf() }
        val v = b.copyOf()
        for (col in 0 until n) {
            var p = col
            for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[p][col])) p = r
            if (abs(m[p][col]) < 1e-12) return null
            val tr = m[p]; m[p] = m[col]; m[col] = tr
            val tv = v[p]; v[p] = v[col]; v[col] = tv
            for (r in col + 1 until n) {
                val f = m[r][col] / m[col][col]
                if (f == 0.0) continue
                for (k in col until n) m[r][k] -= f * m[col][k]
                v[r] -= f * v[col]
            }
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = v[r]
            for (k in r + 1 until n) s -= m[r][k] * x[k]
            x[r] = s / m[r][r]
        }
        return x
    }

    /** 文字范围内 9 行 × 17 点：每行去掉最佳直线后的最大偏离（弯曲量）与最大 |d|。 */
    private fun curvature(model: Model, extent: IntArray, width: Int, height: Int): Pair<Double, Double> {
        val (tx0, tx1, ty0, ty1) = extent.toList()
        var worst = 0.0
        var maxD = 0.0
        val xsg = DoubleArray(17) { tx0 + (tx1 - tx0) * it / 16.0 }
        for (j in 0..8) {
            val y = ty0 + (ty1 - ty0) * j / 8.0
            val ds = DoubleArray(17) { model.shift(xsg[it], y, width, height) }
            for (d in ds) maxD = max(maxD, abs(d))
            val mxv = xsg.average()
            val mdv = ds.average()
            var sxy = 0.0
            var sxx = 0.0
            for (i in xsg.indices) {
                sxy += (xsg[i] - mxv) * (ds[i] - mdv)
                sxx += (xsg[i] - mxv) * (xsg[i] - mxv)
            }
            val slope = if (sxx > 0) sxy / sxx else 0.0
            for (i in xsg.indices) worst = max(worst, abs(ds[i] - (mdv + slope * (xsg[i] - mxv))))
        }
        return worst to maxD
    }

    /** 拉直时超出原图处的填充灰度：较亮的四分之一位置（多为纸色）。 */
    private fun fillOf(luma: IntArray, width: Int, height: Int): Int {
        val hist = IntArray(256)
        val step = max(1, (width * height) / 50_000)
        var total = 0
        var i = 0
        while (i < width * height) {
            hist[luma[i] and 255]++
            total++
            i += step
        }
        var acc = 0
        for (v in 255 downTo 0) {
            acc += hist[v]
            if (acc * 4 >= total) return v
        }
        return 255
    }
}
