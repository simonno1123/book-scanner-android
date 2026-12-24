package app.bookscanner.backend

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * V-22：把纸面底色校成中性白，并抹平页边的平滑阴影（纯逻辑）。
 *
 * 全页按大范围的纸色校正；文字以外的页边再按小范围底色校正，手指、书脊留下的灰影因此消失。
 * 只乘增益不改形状：细线、批注这类细笔画仍在。整页本来就是彩色纸时不校色。
 */
class PageLight private constructor(private val w: Int, private val h: Int, private val gain: Array<FloatArray>, private val depth: FloatArray, private val quiet: FloatArray,
    /** 文字里明显偏淡的比例（0–1）：反光、失焦时偏高。 */
    val faint: Double
) {

    /** 就地处理 [rows]：宽 [pw]、共 [n] 行，从全图（高 [ph]）第 [y0] 行开始。 */
    fun apply(rows: IntArray, pw: Int, n: Int, y0: Int, ph: Int) {
        for (j in 0 until n) {
            val v = ((y0 + j + 0.5f) * h / ph - 0.5f).coerceIn(0f, h - 1f)
            val b = min(v.toInt(), h - 2)
            val fy = v - b
            for (x in 0 until pw) {
                val u = ((x + 0.5f) * w / pw - 0.5f).coerceIn(0f, w - 1f)
                val a = min(u.toInt(), w - 2)
                val fx = u - a
                val k = b * w + a
                val p = rows[j * pw + x]
                val deep = (depth[k] * (1 - fx) + depth[k + 1] * fx) * (1 - fy) + (depth[k + w] * (1 - fx) + depth[k + w + 1] * fx) * fy
                // 接近纸色的部分是纸纹和透字，不跟着加深；字越淡门槛越低，免得断笔；没有字的页边放宽一些，抹掉填补手指留下的淡痕
                val r = (p ushr 16 and 255) * gain[0][k]
                val g0 = (p ushr 8 and 255) * gain[1][k]
                val b0 = (p and 255) * gain[2][k]
                // 印章、彩笔有颜色，不当成底纹抹掉
                val vivid = max(r, max(g0, b0)) - min(r, min(g0, b0)) > 22f
                val calm = if (vivid) 0f else quiet[k]
                val floor = if (vivid) 0f else min(16f, 0.13f * WANTED / deep) * min(1f, (deep - 1f) * 3f) + 36f * calm
                var out = 255 shl 24
                for (c in 0..2) {
                    val g = gain[c]
                    val m = (g[k] * (1 - fx) + g[k + 1] * fx) * (1 - fy) + (g[k + w] * (1 - fx) + g[k + w + 1] * fx) * fy
                    val s = 16 - 8 * c
                    // 黑字按灰度加深，免得把色彩噪点一起放大成彩边
                    val even = if (deep > 1.02f && !vivid) (77 * r + 150 * g0 + 29 * b0) / 256 else (p ushr s and 255) * m
                    // 浅字加深：离纸色越远拉得越开，纸面本身不变
                    val off = TARGET - even
                    var ink = if (vivid) off else if (deep > 1f || calm > 0f) max(0f, off - floor) * max(deep, 1f + 0.17f * calm) else off
                    // 细而浅的笔画（「三」的横、「二」的横）按 0.7 次方左右提得更多：宁可留点底纹，也不能丢笔画
                    if (deep > 1.02f && !vivid && ink > 0f && ink < WANTED) {
                        val t = ink / WANTED
                        ink = WANTED * sqrt(t * sqrt(t))
                    }
                    out = out or ((TARGET - ink + 0.5f).toInt().coerceIn(0, 255) shl s)
                }
                rows[j * pw + x] = out
            }
        }
    }

    companion object {
        private const val TARGET = 250f
        private const val CELL = 8

        fun estimate(argb: IntArray, w: Int, h: Int, print: IntArray,
                     luma: IntArray, lw: Int, lh: Int, sure: IntArray): PageLight? {
            if (w < 120 || h < 120) return null
            var x0 = w
            var x1 = 0
            var y0 = h
            var y1 = 0
            for (i in print.indices) if (print[i] != 0) {
                x0 = min(x0, i % w)
                x1 = max(x1, i % w)
                y0 = min(y0, i / w)
                y1 = max(y1, i / w)
            }
            if (x1 <= x0 || y1 <= y0) return null
            val fine = Array(3) { c ->
                val v = IntArray(w * h) { argb[it] ushr (16 - 8 * c) and 255 }
                // 先取大再取小：细笔画消失，阴影保留
                blur(blur(extreme(extreme(v, w, h, 5, true), w, h, 5, false), w, h, 3), w, h, 3)
            }
            val gw = (w + CELL - 1) / CELL
            val gh = (h + CELL - 1) / CELL
            val paper = Array(3) { c ->
                val v = IntArray(gw * gh) { k ->
                    fine[c][min(h - 1, k / gw * CELL + CELL / 2) * w + min(w - 1, k % gw * CELL + CELL / 2)]
                }
                blur(blur(extreme(extreme(v, gw, gh, 5, true), gw, gh, 3, false), gw, gh, 4), gw, gh, 4)
            }
            // 彩色纸：保留颜色，三个通道用同一个增益
            val mean = DoubleArray(3) { c -> paper[c].average() }
            val tinted = mean.max() - mean.min() > 40
            // 权重：正文范围内不是文字的地方（可能有插图）为 0，文字和页边为 1，之间平缓过渡
            var weight = IntArray(w * h) {
                val x = it % w
                val y = it / w
                if (print[it] == 0 && x in x0..x1 && y in y0..y1) 0 else 1000
            }
            weight = blur(blur(extreme(weight, w, h, 4, false), w, h, 3), w, h, 3)
            var blank = IntArray(w * h) {
                if (print[it] == 0 && (it % w !in x0..x1 || it / w !in y0..y1)) 1000 else 0
            }
            blank = blur(extreme(blank, w, h, 5, false), w, h, 3)
            val gain = Array(3) { FloatArray(w * h) }
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                val t = weight[i] / 1000f
                val wide = FloatArray(3) { c -> max(1f, at(paper[c], gw, gh, x, y)) }
                val top = max(wide[0], max(wide[1], wide[2]))
                val near = FloatArray(3) { c -> (wide[c] / max(1f, fine[c][i].toFloat())).coerceIn(1f, 4f) }
                // 阴影三个通道一起变暗；只有某个通道变暗的是印章、彩色块，不能当阴影提亮
                val least = min(near[0], min(near[1], near[2]))
                val hued = max(near[0], max(near[1], near[2])) > least * 1.07f
                for (c in 0..2) {
                    val local = if (hued) least else near[c]
                    gain[c][i] = (TARGET / if (tinted) top else wide[c]).coerceIn(1f, 2.5f) * (1 + (local - 1) * t)
                }
            }
            val seen = DoubleArray(1)
            return PageLight(w, h, gain, depths(argb, w, h, print, gain, luma, lw, lh, sure, seen), FloatArray(w * h) { blank[it] / 1000f }, seen[0])
        }

        /**
         * 每处文字的加深倍数，按附近最深的笔画定（V-23）：暗光、反光处的字可能只比纸暗一成，也要加深到能看清。
         * 对比低于 [FAINT] 的多半是背面透字，不加深。在较大的灰度图上量，否则细字会显得更淡。
         */
        private fun depths(argb: IntArray, w: Int, h: Int, print: IntArray, gain: Array<FloatArray>,
                           luma: IntArray, lw: Int, lh: Int, sure: IntArray, seen: DoubleArray): FloatArray {
            val dark = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (print[i] == 0) continue
                val p = argb[i]
                val r = (p ushr 16 and 255) * gain[0][i]
                val g = (p ushr 8 and 255) * gain[1][i]
                val b = (p and 255) * gain[2][i]
                // 彩色笔迹、印章不加深，免得变色
                if (max(r, max(g, b)) - min(r, min(g, b)) > 40) continue
                var least = 255
                for (b1 in y * lh / h until max(y * lh / h + 1, (y + 1) * lh / h))
                    for (a1 in x * lw / w until max(x * lw / w + 1, (x + 1) * lw / w)) least = min(least, luma[b1 * lw + a1])
                val m = (77 * gain[0][i] + 150 * gain[1][i] + 29 * gain[2][i]) / 256
                dark[i] = (TARGET - least * m).toInt().coerceIn(0, 255)
            }
            val near = extreme(dark, w, h, 5, true)
            // 周围约 4% 页高内最深的字：比它淡很多的是背面透字
            val gw = (w + CELL - 1) / CELL
            val gh = (h + CELL - 1) / CELL
            val coarse = IntArray(gw * gh)
            for (i in dark.indices) {
                val k = i / w / CELL * gw + i % w / CELL
                if (dark[i] > coarse[k]) coarse[k] = dark[i]
            }
            val around = extreme(coarse, gw, gh, 4, true)
            // 全页文字的深浅（较深的四分之一处），用来判断「疑似字」是不是透字
            val hist = IntArray(256)
            var total = 0
            for (i in near.indices step 3) if (sure[i] != 0) {
                hist[near[i]]++
                total++
            }
            var typical = 255
            var left = total / 4
            while (typical > 0 && left >= hist[typical]) left -= hist[typical--]
            var all = 0
            var weak = 0
            for (i in near.indices step 3) if (sure[i] != 0 && near[i] > 0) {
                all++
                if (near[i] < 60) weak++
            }
            seen[0] = if (all < 300) 0.0 else weak.toDouble() / all
            // 与明确的正文在同一行的疑似字也是正文：反光处常常一行里淡掉几个字甚至半行
            val row = PageFinish.window(BooleanArray(w * h) { sure[it] != 0 }, w, h, h / 2, true, true)
            // 先算倍数再平滑：反过来会在字块边缘算出偏大的倍数，出现彩边
            val times = IntArray(w * h) {
                val d = near[it].toFloat()
                val real = if (sure[it] != 0) FAINT - 3 else if (row[it]) max(FAINT - 3, 0.2f * typical) else max(max(FAINT, 0.24f * around[it / w / CELL * gw + it % w / CELL]), 0.33f * typical)
                if (d <= real || print[it] == 0) 1000 else
                    (1000 * (1 + ((WANTED / d).coerceIn(1f, 7f) - 1) * min(1f, (d - real) / 4))).toInt()
            }
            val even = blur(times, w, h, 4)
            return FloatArray(w * h) { even[it] / 1000f }
        }

        private const val FAINT = 16f
        private const val WANTED = 190f

        private fun at(v: IntArray, gw: Int, gh: Int, x: Int, y: Int): Float {
            val u = ((x - CELL / 2f) / CELL).coerceIn(0f, gw - 1f)
            val t = ((y - CELL / 2f) / CELL).coerceIn(0f, gh - 1f)
            val i = min(u.toInt(), gw - 2)
            val j = min(t.toInt(), gh - 2)
            val a = u - i
            val b = t - j
            val k = j * gw + i
            return (v[k] * (1 - a) + v[k + 1] * a) * (1 - b) + (v[k + gw] * (1 - a) + v[k + gw + 1] * a) * b
        }

        /** 边长 2r+1 的方窗内最大（或最小）值。 */
        private fun extreme(v: IntArray, w: Int, h: Int, r: Int, most: Boolean): IntArray {
            val a = IntArray(v.size)
            val b = IntArray(v.size)
            for (i in v.indices) {
                val x = i % w
                var m = v[i]
                for (k in max(0, x - r)..min(w - 1, x + r)) m = if (most) max(m, v[i - x + k]) else min(m, v[i - x + k])
                a[i] = m
            }
            for (i in v.indices) {
                val y = i / w
                var m = a[i]
                for (k in max(0, y - r)..min(h - 1, y + r)) m = if (most) max(m, a[k * w + i % w]) else min(m, a[k * w + i % w])
                b[i] = m
            }
            return b
        }

        /** 方窗平均，边缘按实际覆盖的像素算。 */
        private fun blur(v: IntArray, w: Int, h: Int, r: Int): IntArray {
            val a = IntArray(v.size)
            val b = IntArray(v.size)
            for (y in 0 until h) {
                var s = 0
                var n = 0
                for (x in -r until w) {
                    if (x + r < w) { s += v[y * w + x + r]; n++ }
                    if (x - r - 1 >= 0) { s -= v[y * w + x - r - 1]; n-- }
                    if (x >= 0) a[y * w + x] = (s + n / 2) / n
                }
            }
            for (x in 0 until w) {
                var s = 0
                var n = 0
                for (y in -r until h) {
                    if (y + r < h) { s += a[(y + r) * w + x]; n++ }
                    if (y - r - 1 >= 0) { s -= a[(y - r - 1) * w + x]; n-- }
                    if (y >= 0) b[y * w + x] = (s + n / 2) / n
                }
            }
            return b
        }
    }
}
