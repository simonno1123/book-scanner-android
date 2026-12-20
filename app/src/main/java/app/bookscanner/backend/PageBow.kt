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
 * 模型只覆盖「上下边对称弯曲」：靠近书脊一端单侧下沉的页面一般拟合不上，会保持原样（不展平、不变差）。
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

        val top = edge(frame.tl, frame.tr, true, threshold, height, ::luma, w1, h1) ?: return frame
        val bottom = edge(frame.bl, frame.br, false, threshold, height, ::luma, w1, h1) ?: return frame
        for (fit in listOf(top, bottom)) {
            if (abs(fit.bow) > MAX_BOW || abs(fit.start) > MAX_SHIFT || abs(fit.end) > MAX_SHIFT) return frame
        }
        val bendTop = abs(top.bow) >= MIN_BOW
        val bendBottom = abs(bottom.bow) >= MIN_BOW
        if (!bendTop && !bendBottom) return frame

        fun shift(p: PaperPoint, dy: Double) = PaperPoint(p.x, p.y + dy)
        return try {
            val out = PaperFrame(
                if (bendTop) shift(frame.tl, top.start) else frame.tl,
                if (bendTop) shift(frame.tr, top.end) else frame.tr,
                if (bendBottom) shift(frame.br, bottom.end) else frame.br,
                if (bendBottom) shift(frame.bl, bottom.start) else frame.bl,
                if (bendTop) top.bow else 0.0,
                if (bendBottom) bottom.bow else 0.0
            )
            PaperWarp(out) // 网格须有效（不折叠、不出画面）
            out
        } catch (_: IllegalArgumentException) {
            frame
        }
    }

    /** 一条边的拟合结果（均为占画面高度的比例）：两端竖向修正与中点弯曲。 */
    internal class Fit(val start: Double, val end: Double, val bow: Double)

    /**
     * 沿 [a]→[b] 取样，从纸外往纸内找第一个连续 3 像素达到 [threshold] 的位置。
     * [fromAbove]：上边从上往下找；下边从下往上找。拟合不上返回 null。
     */
    private fun edge(
        a: PaperPoint, b: PaperPoint, fromAbove: Boolean, threshold: Int, height: Int,
        luma: (Int, Int) -> Int, w1: Double, h1: Double
    ): Fit? {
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
        val need = (MIN_INLIERS * SAMPLES).toInt() + 1
        if (n < need) return null
        val keep = BooleanArray(n) { true }
        var kept = n
        val tol = max(1.5, h1 / 250)
        while (true) {
            val c = solve(us, ds, keep, n) ?: return null
            var worst = -1
            var worstRes = tol
            for (i in 0 until n) {
                if (!keep[i]) continue
                val q = 4 * us[i] * (1 - us[i])
                val res = abs(ds[i] - (c[0] + c[1] * us[i] + c[2] * q))
                if (res > worstRes) { worstRes = res; worst = i }
            }
            if (worst < 0) return Fit(c[0] / h1, (c[0] + c[1]) / h1, c[2] / h1)
            keep[worst] = false
            kept--
            if (kept < need) return null
        }
    }

    /** 最小二乘拟合 d = c0 + c1*u + c2*4u(1-u)。 */
    private fun solve(us: DoubleArray, ds: DoubleArray, keep: BooleanArray, n: Int): DoubleArray? {
        val m = Array(3) { DoubleArray(4) }
        for (i in 0 until n) {
            if (!keep[i]) continue
            val f = doubleArrayOf(1.0, us[i], 4 * us[i] * (1 - us[i]))
            for (r in 0 until 3) {
                for (c in 0 until 3) m[r][c] += f[r] * f[c]
                m[r][3] += f[r] * ds[i]
            }
        }
        // 高斯消元（列主元）
        for (col in 0 until 3) {
            var pivot = col
            for (r in col + 1 until 3) if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
            if (abs(m[pivot][col]) < 1e-9) return null
            val tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp
            for (r in 0 until 3) {
                if (r == col) continue
                val k = m[r][col] / m[col][col]
                for (c in col..3) m[r][c] -= k * m[col][c]
            }
        }
        return DoubleArray(3) { m[it][3] / m[it][it] }
    }
}
