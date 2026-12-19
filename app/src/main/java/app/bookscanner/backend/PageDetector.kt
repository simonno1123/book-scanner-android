package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 在整张照片中找出书页（V-01 / IMG-01，纯 Kotlin，不增加安装包，可在电脑上直接跑单元测试）。
 *
 * 做法：缩小到长边 [SIZE] → 用几档亮度阈值（Otsu、上半段 Otsu 及其中值）分别取"亮且接近无彩色"的
 * 像素 → 闭运算把文字并进纸面、开运算切断与桌面的细连接、填平区域内的孔洞 → 取面积最大的几个连通区域，
 * 单个或相邻两个合并（双页摊开时书脊阴影会把两页分开）作为候选 → 对区域四条边的轮廓点分别用 RANSAC
 * 拟合直线（忽略手指、桌面粘连等局部凸起）→ 四线求交得到四角。
 *
 * 只有同时满足以下条件才返回结果，否则返回 null（调用方保留原图、标待复核）：
 * 区域填满四边形（[MIN_FILL]）、四条边大多落在直线上（[MIN_SUPPORT]）、每条边内侧明显比外侧亮
 * （白纸放白桌、只有桌面纹理时都会被拒绝）、最多一条边贴着画面边缘（纸铺满全画面时无法判断边界）、
 * 纸面本身足够亮。双页摊开的书整本作为一个区域返回，由调用方再沿书脊分页。
 *
 * 只用合成图测试过，待实拍验收。
 */
object PageDetector {

    const val SIZE = 400
    const val MIN_FILL = 0.85
    const val MIN_SUPPORT = 0.6
    private const val MIN_CONTRAST = 18
    private const val MIN_PAPER_LUMA = 110

    data class Result(val frame: PaperFrame, val confidence: Double)

    /** [argb] 为整张照片（正向），[size] 为分析用的长边像素数（预览可用更小的值以提速）。 */
    fun detect(argb: IntArray, width: Int, height: Int, size: Int = SIZE): Result? {
        require(width > 0 && height > 0 && argb.size >= width * height && size >= 64)
        val s = min(1.0, size.toDouble() / max(width, height))
        val w = max(8, (width * s).roundToInt())
        val h = max(8, (height * s).roundToInt())
        if (min(w, h) < 48) return null
        val luma = IntArray(w * h)
        val chroma = IntArray(w * h)
        shrink(argb, width, height, w, h, luma, chroma)

        val t0 = otsu(luma, -1, 128)
        val t1 = otsu(luma, t0, t0)
        val thresholds = sortedSetOf(t0, t1, (t0 + t1) / 2)
        val r = max(2, min(w, h) / 80)
        val total = w * h
        var best: Result? = null
        var bestScore = 0.0
        for (t in thresholds) {
            val raw = BooleanArray(total) { luma[it] > t && chroma[it] < 70 }
            var mask = close(raw, w, h, r + 1)
            mask = open(mask, w, h, r)
            fillHoles(mask, w, h)
            val labels = IntArray(total)
            val boxes = label(mask, w, h, labels)
            val ids = boxes.indices.filter { boxes[it].area >= 0.02 * total }
                .sortedByDescending { boxes[it].area }.take(4)
            val sets = ArrayList<IntArray>()
            for (i in ids.indices) {
                sets += intArrayOf(ids[i] + 1)
                for (j in i + 1 until ids.size) {
                    if (near(boxes[ids[i]], boxes[ids[j]], 0.05 * max(w, h))) {
                        sets += intArrayOf(ids[i] + 1, ids[j] + 1)
                    }
                }
            }
            for (set in sets) {
                val area = set.sumOf { boxes[it - 1].area }
                if (area < 0.04 * total) continue
                val c = candidate(labels, set, w, h, raw, luma, area) ?: continue
                if (c.second > bestScore) {
                    bestScore = c.second
                    best = c.first
                }
            }
        }
        return best
    }

    private class Box(var area: Int, var minX: Int, var minY: Int, var maxX: Int, var maxY: Int)

    private fun near(a: Box, b: Box, gap: Double): Boolean {
        val dx = max(0, max(a.minX - b.maxX, b.minX - a.maxX))
        val dy = max(0, max(a.minY - b.maxY, b.minY - a.maxY))
        return dx <= gap && dy <= gap
    }

    /** 4 连通标记；labels 从 1 开始，返回列表下标 = 标号 - 1。 */
    private fun label(mask: BooleanArray, w: Int, h: Int, labels: IntArray): List<Box> {
        val boxes = ArrayList<Box>()
        val queue = IntArray(w * h)
        for (start in 0 until w * h) {
            if (!mask[start] || labels[start] != 0) continue
            val id = boxes.size + 1
            val box = Box(0, w, h, -1, -1)
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = id
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                box.area++
                box.minX = min(box.minX, x); box.maxX = max(box.maxX, x)
                box.minY = min(box.minY, y); box.maxY = max(box.maxY, y)
                if (x > 0) tail = visit(p - 1, mask, labels, id, queue, tail)
                if (x < w - 1) tail = visit(p + 1, mask, labels, id, queue, tail)
                if (y > 0) tail = visit(p - w, mask, labels, id, queue, tail)
                if (y < h - 1) tail = visit(p + w, mask, labels, id, queue, tail)
            }
            boxes += box
        }
        return boxes
    }

    private fun visit(q: Int, mask: BooleanArray, labels: IntArray, id: Int, queue: IntArray, tail: Int): Int {
        if (!mask[q] || labels[q] != 0) return tail
        labels[q] = id
        queue[tail] = q
        return tail + 1
    }

    /** 不与画面边缘相通的空洞（文字、插图）并入纸面。 */
    private fun fillHoles(mask: BooleanArray, w: Int, h: Int) {
        val outside = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var tail = 0
        fun seed(p: Int) {
            if (!mask[p] && !outside[p]) { outside[p] = true; queue[tail++] = p }
        }
        for (x in 0 until w) { seed(x); seed((h - 1) * w + x) }
        for (y in 0 until h) { seed(y * w); seed(y * w + w - 1) }
        var head = 0
        while (head < tail) {
            val p = queue[head++]
            val x = p % w
            val y = p / w
            if (x > 0) seed(p - 1)
            if (x < w - 1) seed(p + 1)
            if (y > 0) seed(p - w)
            if (y < h - 1) seed(p + w)
        }
        for (p in 0 until w * h) if (!outside[p]) mask[p] = true
    }

    /** 一组连通区域 → 四边 RANSAC 拟合的四边形与得分；没有把握时返回 null。 */
    private fun candidate(
        labels: IntArray, set: IntArray, w: Int, h: Int, raw: BooleanArray, luma: IntArray, area: Int
    ): Pair<Result, Double>? {
        val left = DoubleArray(h) { -1.0 }
        val right = DoubleArray(h) { -1.0 }
        val top = DoubleArray(w) { -1.0 }
        val bottom = DoubleArray(w) { -1.0 }
        for (y in 0 until h) for (x in 0 until w) {
            val id = labels[y * w + x]
            if (id == 0 || id !in set) continue
            if (left[y] < 0) left[y] = x.toDouble()
            right[y] = x.toDouble()
            if (top[x] < 0) top[x] = y.toDouble()
            bottom[x] = y.toDouble()
        }
        // x = a*y + b（左右边），y = a*x + b（上下边）
        val l = ransac(left) ?: return null
        val r = ransac(right) ?: return null
        val t = ransac(top) ?: return null
        val b = ransac(bottom) ?: return null
        val raw4 = listOf(cross(l, t), cross(r, t), cross(r, b), cross(l, b))
        if (raw4.any { it == null }) return null
        val corners = raw4.map { it!! }
        // 交点远在画面外说明拟合不可信（或书页被画面切掉）
        if (corners.any { (x, y) -> x < -2 || x > w + 1 || y < -2 || y > h + 1 }) return null
        val px = DoubleArray(4) { corners[it].first.coerceIn(0.0, (w - 1).toDouble()) }
        val py = DoubleArray(4) { corners[it].second.coerceIn(0.0, (h - 1).toDouble()) }
        var twice = 0.0
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            twice += px[i] * py[j] - px[j] * py[i]
        }
        val quadArea = abs(twice) / 2
        if (quadArea < 1) return null
        val fill = min(area.toDouble(), quadArea) / max(area.toDouble(), quadArea)
        val support = (l.third + r.third + t.third + b.third) / 4.0
        if (fill < MIN_FILL || support < MIN_SUPPORT) return null

        // 每条边：内侧应明显比外侧亮；贴画面边缘的边无法判断，最多允许一条
        var sides = 0
        var onBorder = 0
        val bright = ArrayList<Int>()
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val dx = px[j] - px[i]
            val dy = py[j] - py[i]
            val len = hypot(dx, dy)
            if (len < 1e-6) return null
            val (valid, good) = sideContrast(luma, w, h, px[i], py[i], px[j], py[j], -dy / len, dx / len, bright)
            if (valid < 8) onBorder++ else if (good >= 0.6 * valid) sides++
        }
        if (onBorder > 1 || sides + onBorder < 4 || bright.isEmpty()) return null
        bright.sort()
        if (bright[bright.size / 2] < MIN_PAPER_LUMA) return null

        val frame = try {
            PaperFrame(
                PaperPoint(px[0] / (w - 1), py[0] / (h - 1)), PaperPoint(px[1] / (w - 1), py[1] / (h - 1)),
                PaperPoint(px[2] / (w - 1), py[2] / (h - 1)), PaperPoint(px[3] / (w - 1), py[3] / (h - 1))
            )
        } catch (_: IllegalArgumentException) {
            return null
        }
        val confidence = (fill * support).coerceIn(0.0, 1.0)
        return Result(frame, confidence) to quadArea * fill * fill * support
    }

    /**
     * 沿一条边取 29 个点，比较内侧与外侧一小段的最亮值（取最亮可避开文字）。
     * 外侧落到画面外的点不计入；返回 (有效点数, 内侧明显更亮的点数)。
     */
    private fun sideContrast(
        luma: IntArray, w: Int, h: Int, ax: Double, ay: Double, bx: Double, by: Double,
        nx: Double, ny: Double, bright: MutableList<Int>
    ): Pair<Int, Int> {
        val d = max(3, min(w, h) / 60)
        var valid = 0
        var good = 0
        for (i in 1 until 30) {
            val f = i / 30.0
            val x = ax + (bx - ax) * f
            val y = ay + (by - ay) * f
            var inside = -1
            var outside = -1
            var ok = true
            for (k in d..2 * d) {
                val xo = (x - nx * k).roundToInt()
                val yo = (y - ny * k).roundToInt()
                if (xo !in 0 until w || yo !in 0 until h) { ok = false; break }
                outside = max(outside, luma[yo * w + xo])
                val xi = (x + nx * k).roundToInt()
                val yi = (y + ny * k).roundToInt()
                if (xi in 0 until w && yi in 0 until h) inside = max(inside, luma[yi * w + xi])
            }
            if (!ok || inside < 0) continue
            valid++
            bright += inside
            if (inside - outside >= MIN_CONTRAST) good++
        }
        return valid to good
    }

    /** 返回 (斜率, 截距, 内点比例)。profile[i] < 0 表示该行/列不属于区域。 */
    private fun ransac(profile: DoubleArray): Triple<Double, Double, Double>? {
        val idx = profile.indices.filter { profile[it] >= 0 }
        if (idx.size < 8) return null
        val tol = max(1.5, profile.size / 160.0)
        var best: Pair<Double, Double>? = null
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
                        best = a to b0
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

    /** 只统计大于 [above] 的值；无法分开时返回 [fallback]。 */
    private fun otsu(v: IntArray, above: Int, fallback: Int): Int {
        val hist = LongArray(256)
        var count = 0L
        for (x in v) {
            val c = x.coerceIn(0, 255)
            if (c > above) { hist[c]++; count++ }
        }
        if (count < 100) return fallback
        val total = count.toDouble()
        var sum = 0.0
        for (i in 0..255) sum += i * hist[i].toDouble()
        var wb = 0.0; var sb = 0.0; var best = 0.0; var t = fallback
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
