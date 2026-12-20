package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * V-03：估计书页上下边的弯曲，让检测到的书页在裁边时一并展平。
 *
 * 书页检测器（[PageDetector]）用直线拟合四边，弯曲书页的上下边是曲线。这里沿检测框的上下边各取
 * [SAMPLES] 个点，从纸外向纸内找纸张边缘，再用「直线 + 抛物线」（与 [PaperWarp] 的展平模型相同：
 * 边中点相对两角连线的竖向位移）拟合，去掉离群点（手指、桌面杂物）后：
 * - 拟合点不足 [MIN_INLIERS]、纸面与桌面亮度差不足、两端偏移或弯曲大得不合理时，**整体放弃**，返回原框；
 * - 某条边弯曲小于 [MIN_BOW] 时，这条边保持原样（不弯、不动角点）；
 * - 两条边都不弯时原样返回（与没有本功能时完全相同）。
 *
 * V-03b：书脊一侧单边下沉。下沉较缓时上面的模型已能拟合；下沉集中在靠书脊一段时拟合不上（丢点或整体放弃），
 * 这时再试「直线 + 抛物线 + 书脊一端三次下沉」（[PaperFrame.droopShape]，起点 [DROOP_STARTS]，左右两侧），
 * 上下边用同一侧、同一起点。只有同时满足以下条件才采用，否则保持原来的结果：
 * - 原模型没有展平（没拟合上，或拟合上但不弯），或丢了点而新模型多拟合上至少 [MIN_EXTRA_POINTS] 个点；
 * - 上下两条边在书脊一端都下沉至少 [MIN_DROOP]（只一条边有，多半是桌上杂物或手指），且不超过 [MAX_DROOP]；
 * - 上下边不是一起向外张开（上边向上、下边向下：更像两角外的杂物）；
 * - 两端修正、弯曲在原有限制内，网格有效。
 * 原模型已能完整拟合并展平的页面，结果与以前完全相同。
 * 只用合成图测试过，待实拍验收。
 */
object PageBow {
    /** 小于此弯曲（占画面高度）视为直边。 */
    const val MIN_BOW = 0.006
    /** 大于此弯曲视为估计出错。 */
    const val MAX_BOW = 0.08
    /** 角点竖向修正上限（占画面高度），超过说明与检测框不一致。 */
    const val MAX_SHIFT = 0.05
    /** 落在拟合曲线上的取样点比例下限。 */
    const val MIN_INLIERS = 0.85
    const val SAMPLES = 31
    private const val MIN_CONTRAST = 40
    /** V-03b：书脊下沉在书脊一端至少这么多（占画面高度），上下两边都要达到。 */
    const val MIN_DROOP = 0.008
    const val MAX_DROOP = 0.08
    /** V-03b：原模型丢了点时，新模型至少要多拟合上这么多点（上下边合计）。 */
    const val MIN_EXTRA_POINTS = 2
    /** V-03b：下沉起点（从页面中间往书脊方向）。 */
    val DROOP_STARTS = doubleArrayOf(0.5, 0.6, 0.7, 0.8)

    /** [argb] 与 [frame] 为同一张正向图（[frame] 为归一化坐标）。没把握时原样返回 [frame]。 */
    fun refine(argb: IntArray, width: Int, height: Int, frame: PaperFrame): PaperFrame {
        require(width > 0 && height > 0 && argb.size >= width * height)
        if (min(width, height) < 48) return frame
        val w1 = (width - 1).toDouble()
        val h1 = (height - 1).toDouble()

        // 横向 3 像素平均的亮度，减少噪点和 JPEG 块的影响
        fun luma(x: Int, y: Int): Int {
            var s = 0
            for (dx in -1..1) {
                val c = argb[y * width + (x + dx).coerceIn(0, width - 1)]
                s += (77 * ((c ushr 16) and 255) + 150 * ((c ushr 8) and 255) + 29 * (c and 255)) shr 8
            }
            return s / 3
        }
        fun at(p: PaperPoint) = luma((p.x * w1).roundToInt().coerceIn(0, width - 1), (p.y * h1).roundToInt().coerceIn(0, height - 1))
        fun lerp(a: PaperPoint, b: PaperPoint, t: Double) = PaperPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)

        // 纸面亮度：框内网格取样的 75% 分位（文字是暗的，取偏亮的值）
        val inside = ArrayList<Int>()
        for (j in 1..15) for (i in 1..15) {
            val top = lerp(frame.tl, frame.tr, i / 16.0)
            val bottom = lerp(frame.bl, frame.br, i / 16.0)
            inside += at(lerp(top, bottom, j / 16.0))
        }
        inside.sort()
        val paper = inside[inside.size * 3 / 4]
        // 桌面亮度：左右两边外侧（这两边在模型里是直的）
        val outside = ArrayList<Int>()
        val gap = 0.04
        for (j in 1..15) {
            val v = j / 16.0
            val l = lerp(frame.tl, frame.bl, v)
            val r = lerp(frame.tr, frame.br, v)
            if (l.x - gap >= 0) outside += at(PaperPoint(l.x - gap, l.y))
            if (r.x + gap <= 1) outside += at(PaperPoint(r.x + gap, r.y))
        }
        if (outside.size < 8) return frame
        outside.sort()
        val desk = outside[outside.size / 2]
        if (paper - desk < MIN_CONTRAST) return frame
        val threshold = (paper + desk) / 2

        val topPts = edge(frame.tl, frame.tr, true, threshold, height, ::luma, w1, h1)
        val bottomPts = edge(frame.bl, frame.br, false, threshold, height, ::luma, w1, h1)
        val top = fit(topPts, 0.0, h1)
        val bottom = fit(bottomPts, 0.0, h1)
        val old = if (top != null && bottom != null && listOf(top, bottom).all { it.withinLimits() }) {
            bend(frame, top, bottom, 0.0)
        } else null
        val oldBends = old != null && old !== frame
        val oldComplete = top != null && bottom != null && top.kept == topPts.size && bottom.kept == bottomPts.size
        if (oldBends && oldComplete) return old!!
        val fallback = old ?: frame

        // V-03b：书脊一侧单边下沉
        var best: Triple<Double, Fit, Fit>? = null
        var bestKept = -1
        var bestRes = Double.MAX_VALUE
        for (side in intArrayOf(1, -1)) for (s in DROOP_STARTS) {
            val start = side * s
            val t = fit(topPts, start, h1) ?: continue
            val b = fit(bottomPts, start, h1) ?: continue
            val kept = t.kept + b.kept
            val res = t.worst + b.worst
            if (kept > bestKept || (kept == bestKept && res < bestRes)) {
                best = Triple(start, t, b)
                bestKept = kept
                bestRes = res
            }
        }
        val (start, t, b) = best ?: return fallback
        if (oldBends && bestKept < top!!.kept + bottom!!.kept + MIN_EXTRA_POINTS) return fallback
        if (abs(t.droop) < MIN_DROOP || abs(b.droop) < MIN_DROOP) return fallback
        if (abs(t.droop) > MAX_DROOP || abs(b.droop) > MAX_DROOP) return fallback
        if (t.droop < 0 && b.droop > 0) return fallback // 上下一起向外张开
        if (!t.withinLimits() || !b.withinLimits()) return fallback
        val out = bend(frame, t, b, start)
        return if (out === frame) fallback else out
    }

    /** 按拟合结果弯曲 [frame]；没有需要弯的边或网格无效时返回 [frame] 本身。 */
    private fun bend(frame: PaperFrame, top: Fit, bottom: Fit, droopStart: Double): PaperFrame {
        val droop = droopStart != 0.0
        val bendTop = droop || abs(top.bow) >= MIN_BOW
        val bendBottom = droop || abs(bottom.bow) >= MIN_BOW
        if (!bendTop && !bendBottom) return frame
        fun shift(p: PaperPoint, dy: Double) = PaperPoint(p.x, p.y + dy)
        return try {
            val out = PaperFrame(
                if (bendTop) shift(frame.tl, top.start) else frame.tl,
                if (bendTop) shift(frame.tr, top.end) else frame.tr,
                if (bendBottom) shift(frame.br, bottom.end) else frame.br,
                if (bendBottom) shift(frame.bl, bottom.start) else frame.bl,
                if (bendTop) top.bow else 0.0,
                if (bendBottom) bottom.bow else 0.0,
                droopStart,
                if (droop) top.droop else 0.0,
                if (droop) bottom.droop else 0.0
            )
            PaperWarp(out) // 网格须有效（不折叠、不出画面）
            out
        } catch (_: IllegalArgumentException) {
            frame
        }
    }

    /**
     * 一条边的拟合结果（均为占画面高度的比例）：两端竖向修正、中点弯曲、书脊一端下沉；
     * [kept] 为落在曲线上的取样点数，[worst] 为其中最大偏差（像素）。
     */
    internal class Fit(val start: Double, val end: Double, val bow: Double, val droop: Double, val kept: Int, val worst: Double) {
        fun withinLimits() = abs(bow) <= MAX_BOW && abs(start) <= MAX_SHIFT && abs(end) <= MAX_SHIFT
    }

    /** 一条边上找到的纸边：u 为沿边位置，d 为相对两角连线的竖向偏移（像素）。 */
    internal class Points(val us: DoubleArray, val ds: DoubleArray, val size: Int)

    /**
     * 沿 [a]→[b] 取样，从纸外往纸内找第一个连续 3 像素达到 [threshold] 的位置。
     * [fromAbove]：上边从上往下找；下边从下往上找。
     */
    private fun edge(
        a: PaperPoint, b: PaperPoint, fromAbove: Boolean, threshold: Int, height: Int,
        luma: (Int, Int) -> Int, w1: Double, h1: Double
    ): Points {
        val reach = ((MAX_BOW + MAX_SHIFT) * h1).roundToInt() + 2
        val us = DoubleArray(SAMPLES)
        val ds = DoubleArray(SAMPLES)
        var n = 0
        for (i in 0 until SAMPLES) {
            val u = 0.05 + 0.9 * i / (SAMPLES - 1)
            val x = ((a.x + (b.x - a.x) * u) * w1).roundToInt()
            val cy = (a.y + (b.y - a.y) * u) * h1
            val step = if (fromAbove) 1 else -1
            var y = (cy - step * reach).roundToInt().coerceIn(0, height - 1)
            val stop = (cy + step * reach).roundToInt().coerceIn(0, height - 1)
            // 起点已经是亮的（另一张纸、画面边缘处的纸）：这一点不可信
            if (luma(x, y) >= threshold) continue
            var found = -1
            while (y != stop) {
                if (luma(x, y) >= threshold) {
                    val y1 = y + step
                    val y2 = y + 2 * step
                    if (y2 in 0 until height && luma(x, y1) >= threshold && luma(x, y2) >= threshold) {
                        found = y
                        break
                    }
                }
                y += step
            }
            if (found < 0) continue
            us[n] = u
            ds[n] = found - cy
            n++
        }
        return Points(us, ds, n)
    }

    /** 模型的基函数：1、u、抛物线 4u(1-u)，[droopStart] 不为 0 时再加书脊下沉。 */
    private fun basis(u: Double, droopStart: Double): DoubleArray =
        if (droopStart == 0.0) doubleArrayOf(1.0, u, 4 * u * (1 - u))
        else doubleArrayOf(1.0, u, 4 * u * (1 - u), PaperFrame.droopShape(u, droopStart))

    /** 逐个去掉最离群的点再拟合，直到全部点都在容差内；剩下的点不足时返回 null。 */
    private fun fit(p: Points, droopStart: Double, h1: Double): Fit? {
        val n = p.size
        val need = (MIN_INLIERS * SAMPLES).toInt() + 1
        if (n < need) return null
        val keep = BooleanArray(n) { true }
        var kept = n
        val tol = max(1.5, h1 / 250)
        while (true) {
            val c = solve(p, keep, droopStart) ?: return null
            var worst = -1
            var worstRes = tol
            var maxRes = 0.0
            for (i in 0 until n) {
                if (!keep[i]) continue
                val f = basis(p.us[i], droopStart)
                var model = 0.0
                for (k in f.indices) model += c[k] * f[k]
                val res = abs(p.ds[i] - model)
                if (res > maxRes) maxRes = res
                if (res > worstRes) { worstRes = res; worst = i }
            }
            if (worst < 0) {
                val droop = if (c.size > 3) c[3] / h1 else 0.0
                return Fit(c[0] / h1, (c[0] + c[1]) / h1, c[2] / h1, droop, kept, maxRes)
            }
            keep[worst] = false
            kept--
            if (kept < need) return null
        }
    }

    /** 最小二乘拟合 d = Σ c_k f_k(u)（见 [basis]）。 */
    private fun solve(p: Points, keep: BooleanArray, droopStart: Double): DoubleArray? {
        val k = if (droopStart == 0.0) 3 else 4
        val m = Array(k) { DoubleArray(k + 1) }
        for (i in 0 until p.size) {
            if (!keep[i]) continue
            val f = basis(p.us[i], droopStart)
            for (r in 0 until k) {
                for (c in 0 until k) m[r][c] += f[r] * f[c]
                m[r][k] += f[r] * p.ds[i]
            }
        }
        // 高斯消元（列主元）
        for (col in 0 until k) {
            var pivot = col
            for (r in col + 1 until k) if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
            if (abs(m[pivot][col]) < 1e-9) return null
            val tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp
            for (r in 0 until k) {
                if (r == col) continue
                val q = m[r][col] / m[col][col]
                for (c in col..k) m[r][c] -= q * m[col][c]
            }
        }
        return DoubleArray(k) { m[it][k] / m[it][it] }
    }
}
