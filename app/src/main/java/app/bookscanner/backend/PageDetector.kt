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
 * V-01d（负责人 2026-12-21 实拍照片）：实拍中书页常与旁边的浅色地面、白卡片、键盘按键粘连，左页有人身阴影，
 * 书页侧边叠出参差的轮廓。对此：判定"边是直的"放宽误差；另用较小的填补半径再找一遍（保住书皮窄边这条分界）；
 * 轮廓不够整齐的候选先把四条边各自贴到附近最强的明暗台阶上（[refineQuad]），再用更严的内外明暗检查把关；
 * 新增两道防护——某条边外侧仍大片是无色亮纸面（书脊阴影造成的假边，会切掉半本书）时放弃；
 * 贴画面边缘的那条边，内侧必须整条是无色亮纸面（否则是粘连的桌面、地面被当成了书）。
 *
 * 合成图与 4 张实拍照片（不入库）测试过，待更多实拍验收。
 */
object PageDetector {

    const val SIZE = 400
    const val MIN_FILL = 0.85
    const val MIN_SUPPORT = 0.6
    /** 轮廓不够整齐时，进入贴边精修的最低条件。 */
    private const val REFINE_FILL = 0.75
    private const val REFINE_SUPPORT = 0.35
    /** 贴边精修后，每条（非画面边缘的）边内外明暗台阶点的最低比例。 */
    private const val REFINED_GOOD = 0.65
    private const val SMALL_CLOSE = 2
    /** 无色：最大与最小通道之差低于此值。 */
    private const val PAPER_CHROMA = 30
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
        // 原填补半径 r+1 之外再用 2 找一遍：实拍中书页与旁边浅色物体只隔一圈很窄的书皮，大半径会把它填平
        val radii = if (r + 1 == SMALL_CLOSE) listOf(r + 1) else listOf(r + 1, SMALL_CLOSE)
        for (cr in radii) for (t in thresholds) {
            val raw = BooleanArray(total) { luma[it] > t && chroma[it] < 70 }
            var mask = close(raw, w, h, cr)
            mask = open(mask, w, h, r)
            fillHoles(mask, w, h)
            val labels = IntArray(total)
            val boxes = label(mask, w, h, labels)
            val ids = boxes.indices.filter { boxes[it].area >= 0.02 * total }
                .sortedByDescending { boxes[it].area }.take(4)
            val sets = ArrayList<IntArray>()
            for (i in ids.indices) {
                sets += intArrayOf(ids[i] + 1)
                // 书脊阴影可能很宽，不限制两区域间距；合并后由填充率等条件把关
                for (j in i + 1 until ids.size) sets += intArrayOf(ids[i] + 1, ids[j] + 1)
            }
            for (set in sets) {
                val area = set.sumOf { boxes[it - 1].area }
                if (area < 0.04 * total) continue
                val c = candidate(labels, set, w, h, luma, chroma, area) ?: continue
                if (c.second > bestScore) {
                    bestScore = c.second
                    best = c.first
                }
            }
        }
        return best
    }

    private class Box(var area: Int, var minX: Int, var minY: Int, var maxX: Int, var maxY: Int)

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
        labels: IntArray, set: IntArray, w: Int, h: Int, luma: IntArray, chroma: IntArray, area: Int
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
        var px = DoubleArray(4) { corners[it].first.coerceIn(0.0, (w - 1).toDouble()) }
        var py = DoubleArray(4) { corners[it].second.coerceIn(0.0, (h - 1).toDouble()) }
        val quadArea = polygonArea(px, py)
        if (quadArea < 1) return null
        val fill = min(area.toDouble(), quadArea) / max(area.toDouble(), quadArea)
        val support = (l.third + r.third + t.third + b.third) / 4.0
        val canRefine = fill >= REFINE_FILL && support >= REFINE_SUPPORT
        var refined = false

        fun refine(): Boolean {
            val q = refineQuad(luma, w, h, px, py) ?: return false
            if (q.first.any { it < -2 || it > w + 1 } || q.second.any { it < -2 || it > h + 1 }) return false
            px = DoubleArray(4) { q.first[it].coerceIn(0.0, (w - 1).toDouble()) }
            py = DoubleArray(4) { q.second[it].coerceIn(0.0, (h - 1).toDouble()) }
            refined = true
            return true
        }

        if (fill < MIN_FILL || support < MIN_SUPPORT) {
            // 实拍书页的轮廓常被粘连物与书页侧边弄乱：先贴边再严格检查
            if (!canRefine || !refine()) return null
        }

        // 每条边：内侧应明显比外侧亮；贴画面边缘的边无法判断，最多允许一条
        var check = sides(luma, w, h, px, py) ?: return null
        if (!check.ok) {
            if (refined || !canRefine || !refine()) return null
            check = sides(luma, w, h, px, py) ?: return null
            if (!check.ok) return null
        }
        if (refined && check.perSide.any { (valid, good) -> valid >= 8 && good < REFINED_GOOD * valid }) return null
        val bright = check.bright.sorted()
        val paper = bright[bright.size / 2]
        if (paper < MIN_PAPER_LUMA) return null
        // 书脊阴影形成的假边：这条边外侧仍大片是纸，说明书页还在继续（单页被当成整本会切掉半本）
        if (continuesBeyond(luma, chroma, w, h, px, py, check.perSide, paper)) return null
        // 贴画面边缘的边：内侧必须整条是无色亮纸面，否则是粘连的桌面、地面
        if (check.onBorder == 1 && !borderIsPaper(luma, chroma, w, h, px, py, check.perSide, paper)) return null

        val frame = try {
            PaperFrame(
                PaperPoint(px[0] / (w - 1), py[0] / (h - 1)), PaperPoint(px[1] / (w - 1), py[1] / (h - 1)),
                PaperPoint(px[2] / (w - 1), py[2] / (h - 1)), PaperPoint(px[3] / (w - 1), py[3] / (h - 1))
            )
        } catch (_: IllegalArgumentException) {
            return null
        }
        val confidence = if (!refined) (fill * support).coerceIn(0.0, 1.0) else {
            // 贴边后以各边内外明暗台阶的比例衡量（轮廓支持度已不代表最终四边）
            val ratios = check.perSide.filter { it.first >= 8 }.map { it.second.toDouble() / it.first }
            (fill * ratios.average()).coerceIn(0.0, 1.0)
        }
        // 排序沿用原公式（贴边前的四边形面积与支持度），与离线验证的结果一致
        val score = quadArea * fill * fill * support
        return Result(frame, confidence) to score
    }

    private fun polygonArea(px: DoubleArray, py: DoubleArray): Double {
        var twice = 0.0
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            twice += px[i] * py[j] - px[j] * py[i]
        }
        return abs(twice) / 2
    }

    private class SideCheck(val ok: Boolean, val onBorder: Int, val perSide: List<Pair<Int, Int>>, val bright: List<Int>)

    private fun sides(luma: IntArray, w: Int, h: Int, px: DoubleArray, py: DoubleArray): SideCheck? {
        var good4 = 0
        var onBorder = 0
        val bright = ArrayList<Int>()
        val per = ArrayList<Pair<Int, Int>>()
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val dx = px[j] - px[i]
            val dy = py[j] - py[i]
            val len = hypot(dx, dy)
            if (len < 1e-6) return null
            val (valid, good) = sideContrast(luma, w, h, px[i], py[i], px[j], py[j], -dy / len, dx / len, bright)
            per += valid to good
            if (valid < 8) onBorder++ else if (good >= 0.6 * valid) good4++
        }
        val ok = onBorder <= 1 && good4 + onBorder >= 4 && bright.isNotEmpty()
        return SideCheck(ok, onBorder, per, bright)
    }

    /** 某条（非画面边缘的）边外侧 6%–12% 处，60% 以上的点仍是无色、亮度不低于纸面六成时返回 true。 */
    private fun continuesBeyond(
        luma: IntArray, chroma: IntArray, w: Int, h: Int, px: DoubleArray, py: DoubleArray,
        perSide: List<Pair<Int, Int>>, paper: Int
    ): Boolean {
        val reach = intArrayOf(max(4, (0.06 * min(w, h)).toInt()), max(8, (0.12 * min(w, h)).toInt()))
        for (i in 0 until 4) {
            if (perSide[i].first < 8) continue
            val j = (i + 1) % 4
            val dx = px[j] - px[i]
            val dy = py[j] - py[i]
            val len = hypot(dx, dy)
            val nx = -dy / len
            val ny = dx / len
            var n = 0
            var paperLike = 0
            for (k in 1 until 30) {
                val f = k / 30.0
                val x = px[i] + dx * f
                val y = py[i] + dy * f
                var bl = -1
                var bc = 0
                for (d in reach) {
                    val xo = (x - nx * d).roundToInt()
                    val yo = (y - ny * d).roundToInt()
                    if (xo !in 0 until w || yo !in 0 until h) continue
                    val v = luma[yo * w + xo]
                    if (v > bl) { bl = v; bc = chroma[yo * w + xo] }
                }
                if (bl < 0) continue
                n++
                // 书脊另一侧的页常有阴影，亮度门槛取纸面六成；颜色须无色（木桌、衣服不算）
                if (bl >= 0.6 * paper && bc < PAPER_CHROMA) paperLike++
            }
            if (n >= 8 && paperLike >= 0.6 * n) return true
        }
        return false
    }

    /** 贴画面边缘的那条边：内侧 2–6 像素处 80% 以上是无色、且不暗于纸面六成时才算书页被画面切掉。 */
    private fun borderIsPaper(
        luma: IntArray, chroma: IntArray, w: Int, h: Int, px: DoubleArray, py: DoubleArray,
        perSide: List<Pair<Int, Int>>, paper: Int
    ): Boolean {
        for (i in 0 until 4) {
            if (perSide[i].first >= 8) continue
            val j = (i + 1) % 4
            val dx = px[j] - px[i]
            val dy = py[j] - py[i]
            val len = hypot(dx, dy)
            val nx = -dy / len
            val ny = dx / len
            var n = 0
            var ok = 0
            for (k in 1 until 30) {
                val f = k / 30.0
                val x = px[i] + dx * f
                val y = py[i] + dy * f
                var bl = -1
                var bc = 0
                for (d in 2..6) {
                    val xi = (x + nx * d).roundToInt()
                    val yi = (y + ny * d).roundToInt()
                    if (xi !in 0 until w || yi !in 0 until h) continue
                    val v = luma[yi * w + xi]
                    if (v > bl) { bl = v; bc = chroma[yi * w + xi] }
                }
                if (bl < 0) continue
                n++
                if (bl >= 0.6 * paper && bc < PAPER_CHROMA) ok++
            }
            if (n < 8 || ok < 0.8 * n) return false
        }
        return true
    }

    /**
     * 贴边精修：四条边各自沿法线、两端分别在 ±R 内平移（步长 0.5 像素），选内侧减外侧亮度（只计正值、每点最多 60）
     * 总和最大的位置，再重新求交得到四角。用于轮廓被粘连物弄乱、但大致位置正确的候选。
     */
    private fun refineQuad(luma: IntArray, w: Int, h: Int, px: DoubleArray, py: DoubleArray): Pair<DoubleArray, DoubleArray>? {
        val r = max(3, min(w, h) / 30).toDouble()
        val lines = ArrayList<DoubleArray>(4)
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val dx = px[j] - px[i]
            val dy = py[j] - py[i]
            val len = hypot(dx, dy)
            if (len < 1e-6) return null
            lines += snapSide(luma, w, h, px[i], py[i], px[j], py[j], -dy / len, dx / len, r)
        }
        val xs = DoubleArray(4)
        val ys = DoubleArray(4)
        for (k in 0 until 4) {
            val p = intersect(lines[(k + 3) % 4], lines[k]) ?: return null
            xs[k] = p.first
            ys[k] = p.second
        }
        return xs to ys
    }

    private fun snapSide(
        luma: IntArray, w: Int, h: Int, ax: Double, ay: Double, bx: Double, by: Double,
        nx: Double, ny: Double, r: Double
    ): DoubleArray {
        fun at(x: Double, y: Double): Int {
            val xi = x.roundToInt().coerceIn(0, w - 1)
            val yi = y.roundToInt().coerceIn(0, h - 1)
            return luma[yi * w + xi]
        }
        val steps = ArrayList<Double>()
        var d = -r
        while (d <= r + 1e-9) { steps += d; d += 0.5 }
        var best1 = 0.0
        var best2 = 0.0
        var bestScore = -1.0
        for (d1 in steps) for (d2 in steps) {
            var score = 0.0
            for (k in 0 until 24) {
                val f = 0.08 + (0.92 - 0.08) * k / 23.0
                val x = ax + nx * d1 + (bx - ax + nx * (d2 - d1)) * f
                val y = ay + ny * d1 + (by - ay + ny * (d2 - d1)) * f
                val inner = max(at(x + nx * 2, y + ny * 2), at(x + nx * 3, y + ny * 3))
                val outer = min(at(x - nx * 2, y - ny * 2), at(x - nx * 3, y - ny * 3))
                score += (inner - outer).coerceIn(0, 60)
            }
            if (score > bestScore) { bestScore = score; best1 = d1; best2 = d2 }
        }
        return doubleArrayOf(ax + nx * best1, ay + ny * best1, bx + nx * best2, by + ny * best2)
    }

    /** 过 (x1,y1)-(x2,y2) 与 (x3,y3)-(x4,y4) 两条直线的交点。 */
    private fun intersect(a: DoubleArray, b: DoubleArray): Pair<Double, Double>? {
        val (x1, y1, x2, y2) = a
        val (x3, y3, x4, y4) = b
        val den = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
        if (abs(den) < 1e-9) return null
        val c1 = x1 * y2 - y1 * x2
        val c2 = x3 * y4 - y3 * x4
        return ((c1 * (x3 - x4) - (x1 - x2) * c2) / den) to ((c1 * (y3 - y4) - (y1 - y2) * c2) / den)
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
        // 内点占整条边应有长度的比例。实拍书页边有轻微起伏（书页叠边、轻弯、压缩噪点），
        // 判定支持度时误差放宽到拟合误差的 2 倍；拟合本身仍只用严格内点
        var near = 0
        for (k in idx) if (abs(profile[k] - (a * k + b)) <= 2 * tol) near++
        val span = (idx.last() - idx.first() + 1).toDouble()
        return Triple(a, b, near / span)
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
