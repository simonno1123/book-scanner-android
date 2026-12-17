package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 在整张照片中找出书页（IMG-01，纯 Kotlin，便于在电脑上用真实照片验证）。
 *
 * 做法：缩小到长边 [SIZE] → 亮且接近无彩色的像素作为"纸"候选（Otsu 自适应阈值）→ 闭运算填平文字、
 * 开运算切断与桌面的细连接 → 取得分最高的连通区域（面积大、像矩形、有文字、靠近画面中央）→
 * 对区域四条边的轮廓点分别用 RANSAC 拟合直线（忽略手指、桌面粘连等局部凸起）→ 四线求交得到四角。
 * 双页摊开的书整本作为一个区域返回，由调用方再沿书脊分页。
 *
 * 返回归一化坐标的 [PaperFrame]；找不到可信的书页时返回 null（调用方保留原图并标待复核）。
 */
object PageDetector {

    const val SIZE = 400

    data class Result(val frame: PaperFrame, val confidence: Double)

    fun detect(argb: IntArray, width: Int, height: Int): Result? {
        require(width > 0 && height > 0 && argb.size >= width * height)
        val s = min(1.0, SIZE.toDouble() / max(width, height))
        val w = max(8, (width * s).roundToInt())
        val h = max(8, (height * s).roundToInt())
        val luma = IntArray(w * h)
        val chroma = IntArray(w * h)
        shrink(argb, width, height, w, h, luma, chroma)

        val t = otsu(luma)
        val raw = BooleanArray(w * h) { luma[it] > t && chroma[it] < 70 }
        var mask = close(raw, w, h, 2)
        mask = open(mask, w, h, max(2, min(w, h) / 80))

        val labels = IntArray(w * h)
        var best: Result? = null
        var bestScore = 0.0
        var next = 0
        val queue = IntArray(w * h)
        for (start in 0 until w * h) {
            if (!mask[start] || labels[start] != 0) continue
            next++
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = next
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                if (x > 0) tail = visit(p - 1, mask, labels, next, queue, tail)
                if (x < w - 1) tail = visit(p + 1, mask, labels, next, queue, tail)
                if (y > 0) tail = visit(p - w, mask, labels, next, queue, tail)
                if (y < h - 1) tail = visit(p + w, mask, labels, next, queue, tail)
            }
            val area = tail
            if (area < 0.04 * w * h) continue
            val r = candidate(labels, next, w, h, raw, area) ?: continue
            if (r.second > bestScore) {
                bestScore = r.second
                best = r.first
            }
        }
        return best
    }

    private fun visit(q: Int, mask: BooleanArray, labels: IntArray, id: Int, queue: IntArray, tail: Int): Int {
        if (!mask[q] || labels[q] != 0) return tail
        labels[q] = id
        queue[tail] = q
        return tail + 1
    }

    /** 一个连通区域 → 四边 RANSAC 拟合的四边形与得分；形状不像书页时返回 null。 */
    private fun candidate(
        labels: IntArray, id: Int, w: Int, h: Int, raw: BooleanArray, area: Int
    ): Pair<Result, Double>? {
        val left = DoubleArray(h) { -1.0 }
        val right = DoubleArray(h) { -1.0 }
        val top = DoubleArray(w) { -1.0 }
        val bottom = DoubleArray(w) { -1.0 }
        var holes = 0
        var minX = w; var maxX = -1; var minY = h; var maxY = -1
        for (y in 0 until h) for (x in 0 until w) {
            if (labels[y * w + x] != id) continue
            if (left[y] < 0) left[y] = x.toDouble()
            right[y] = x.toDouble()
            if (top[x] < 0) top[x] = y.toDouble()
            bottom[x] = y.toDouble()
            if (!raw[y * w + x]) holes++
            minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
        }
        // x = a*y + b（左右边），y = a*x + b（上下边）
        val l = ransac(left, true) ?: return null
        val r = ransac(right, true) ?: return null
        val t = ransac(top, false) ?: return null
        val b = ransac(bottom, false) ?: return null
        val tl = cross(l, t) ?: return null
        val tr = cross(r, t) ?: return null
        val br = cross(r, b) ?: return null
        val bl = cross(l, b) ?: return null
        val pts = listOf(tl, tr, br, bl).map { (x, y) ->
            PaperPoint((x / (w - 1)).coerceIn(0.0, 1.0), (y / (h - 1)).coerceIn(0.0, 1.0))
        }
        val frame = try {
            PaperFrame(pts[0], pts[1], pts[2], pts[3])
        } catch (_: IllegalArgumentException) {
            return null
        }
        val quadArea = polygonArea(pts.map { it.x * (w - 1) to it.y * (h - 1) })
        if (quadArea < 1) return null
        // 四边形内有多少确实是纸：太低说明粘了大片桌面或拟合错了
        val fill = min(area.toDouble(), quadArea) / max(area.toDouble(), quadArea)
        val support = (l.third + r.third + t.third + b.third) / 4.0
        val text = holes.toDouble() / area
        val cx = (minX + maxX) / 2.0 / w - 0.5
        val cy = (minY + maxY) / 2.0 / h - 0.5
        val central = 1.0 - min(0.6, abs(cx) + abs(cy))
        val confidence = (fill * support).coerceIn(0.0, 1.0)
        if (fill < 0.75 || support < 0.45) return null
        val score = quadArea * fill * fill * support * (0.5 + min(text, 0.15) / 0.15) * central
        return Result(frame, confidence) to score
    }

    /** 返回 (斜率, 截距, 内点比例)。profile[i] < 0 表示该行/列不属于区域。 */
    private fun ransac(profile: DoubleArray, vertical: Boolean): Triple<Double, Double, Double>? {
        val idx = profile.indices.filter { profile[it] >= 0 }
        if (idx.size < 8) return null
        val tol = max(1.5, profile.size / 160.0)
        var best: Triple<Double, Double, Double>? = null
        var bestCount = 0
        val n = idx.size
        // 确定性抽样：均匀取点对，保证每次结果一致
        val step = max(1, n / 40)
        var i = 0
        while (i < n) {
            var j = i + max(1, n / 4)
            while (j < n) {
                val p = idx[i]; val q = idx[j]
                val a = (profile[q] - profile[p]) / (q - p)
                if (abs(a) <= 1.0) {
                    val b0 = profile[p] - a * p
                    var count = 0
                    for (k in idx) if (abs(profile[k] - (a * k + b0)) <= tol) count++
                    if (count > bestCount) {
                        bestCount = count
                        best = Triple(a, b0, 0.0)
                    }
                }
                j += step
            }
            i += step
        }
        val fit = best ?: return null
        // 用内点做最小二乘精修
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0; var m = 0
        for (k in idx) {
            if (abs(profile[k] - (fit.first * k + fit.second)) > tol) continue
            sx += k; sy += profile[k]; sxx += k.toDouble() * k; sxy += k * profile[k]; m++
        }
        val den = m * sxx - sx * sx
        val a = if (m >= 2 && abs(den) > 1e-9) (m * sxy - sx * sy) / den else fit.first
        val b = (sy - a * sx) / max(1, m)
        // 内点占整条边应有长度的比例
        val span = (idx.last() - idx.first() + 1).toDouble()
        return Triple(a, b, m / span)
    }

    /** 竖线 x = a1*y + b1 与横线 y = a2*x + b2 的交点。 */
    private fun cross(v: Triple<Double, Double, Double>, hz: Triple<Double, Double, Double>): Pair<Double, Double>? {
        val den = 1 - v.first * hz.first
        if (abs(den) < 1e-6) return null
        val x = (v.first * hz.second + v.second) / den
        val y = hz.first * x + hz.second
        return x to y
    }

    private fun polygonArea(p: List<Pair<Double, Double>>): Double {
        var s = 0.0
        for (i in p.indices) {
            val (x1, y1) = p[i]
            val (x2, y2) = p[(i + 1) % p.size]
            s += x1 * y2 - x2 * y1
        }
        return abs(s) / 2
    }

    private fun shrink(src: IntArray, sw: Int, sh: Int, w: Int, h: Int, luma: IntArray, chroma: IntArray) {
        for (y in 0 until h) {
            val y0 = y * sh / h
            val y1 = max(y0 + 1, (y + 1) * sh / h)
            for (x in 0 until w) {
                val x0 = x * sw / w
                val x1 = max(x0 + 1, (x + 1) * sw / w)
                var r = 0L; var g = 0L; var b = 0L; var n = 0
                // 稀疏采样，避免大图逐像素求和过慢
                val sy = max(1, (y1 - y0) / 3)
                val sx = max(1, (x1 - x0) / 3)
                var yy = y0
                while (yy < y1) {
                    var xx = x0
                    while (xx < x1) {
                        val c = src[yy * sw + xx]
                        r += (c ushr 16) and 255; g += (c ushr 8) and 255; b += c and 255; n++
                        xx += sx
                    }
                    yy += sy
                }
                val rr = (r / n).toInt(); val gg = (g / n).toInt(); val bb = (b / n).toInt()
                luma[y * w + x] = (77 * rr + 150 * gg + 29 * bb) shr 8
                chroma[y * w + x] = max(rr, max(gg, bb)) - min(rr, min(gg, bb))
            }
        }
    }

    private fun otsu(v: IntArray): Int {
        val hist = LongArray(256)
        for (x in v) hist[x.coerceIn(0, 255)]++
        val total = v.size.toDouble()
        var sum = 0.0
        for (i in 0..255) sum += i * hist[i].toDouble()
        var wb = 0.0; var sb = 0.0; var best = 0.0; var t = 128
        for (i in 0..255) {
            wb += hist[i]
            if (wb == 0.0 || wb == total) continue
            sb += i * hist[i].toDouble()
            val mb = sb / wb
            val mf = (sum - sb) / (total - wb)
            val between = wb * (total - wb) * (mb - mf) * (mb - mf)
            if (between > best) { best = between; t = i }
        }
        return t
    }

    private fun morph(m: BooleanArray, w: Int, h: Int, r: Int, dilate: Boolean): BooleanArray {
        // 可分离的方形结构元：先横向再纵向
        val tmp = BooleanArray(w * h)
        for (y in 0 until h) {
            var count = 0
            for (x in -r..min(r, w - 1)) if (x >= 0 && m[y * w + x]) count++
            for (x in 0 until w) {
                val win = min(x + r, w - 1) - max(x - r, 0) + 1
                tmp[y * w + x] = if (dilate) count > 0 else count == win
                val out = x - r
                val inn = x + r + 1
                if (out >= 0 && m[y * w + out]) count--
                if (inn < w && m[y * w + inn]) count++
            }
        }
        val res = BooleanArray(w * h)
        for (x in 0 until w) {
            var count = 0
            for (y in -r..min(r, h - 1)) if (y >= 0 && tmp[y * w + x]) count++
            for (y in 0 until h) {
                val win = min(y + r, h - 1) - max(y - r, 0) + 1
                res[y * w + x] = if (dilate) count > 0 else count == win
                val out = y - r
                val inn = y + r + 1
                if (out >= 0 && tmp[out * w + x]) count--
                if (inn < h && tmp[inn * w + x]) count++
            }
        }
        return res
    }

    private fun close(m: BooleanArray, w: Int, h: Int, r: Int) =
        morph(morph(m, w, h, r, true), w, h, r, false)

    private fun open(m: BooleanArray, w: Int, h: Int, r: Int) =
        morph(morph(m, w, h, r, false), w, h, r, true)
}
