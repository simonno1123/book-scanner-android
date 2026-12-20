package app.bookscanner.backend

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 去除彩色手写笔迹（V-07）的纯逻辑部分：在已裁好的页面上找蓝、红、绿、紫等彩色笔写的批注、下划线、圈和勾，
 * 给出要用纸色盖掉的范围。
 *
 * 只处理「白纸黑字」上的彩色笔迹，只在有把握时给结果，否则返回 null（页面不改动）：
 * - 颜色按 YCbCr 与该处纸色比较（按明暗折算纸色，泛黄旧纸、阴影里的黑字不会被当成彩色）；
 * - 每处必须是细笔画（不是色块）；贴着黑字边缘的细彩边（手机镜头色差）不算；
 * - 像印章的红色图案（大致方圆、够大）及其内部的红色笔画一律保留，不去除；
 * - 页面以无色的纸和字为主；彩色色块（插图、照片、荧光笔、彩色底纹）超过一点点就整页不处理；
 * - 黑白、灰度页（笔迹已无颜色）无法区分手写与印刷，不处理。
 * 盖色取该处附近的纸色（按小块估计，跟随阴影渐变）。连着笔迹范围外的无色深色像素（印刷文字，包括被笔迹压住的部分）保留。
 * 已知限制：彩色印刷文字（红色标题、蓝色链接）也会被当成笔迹，黑色或铅笔手写不会被找到；
 * 因此不自动执行，由界面先预览（框出每处要去除的笔迹）、确认后才保存，可撤销。
 */
object InkRemoval {

    /** 分析图长边（像素）。 */
    const val SIZE = 1000

    /**
     * 检测结果（分析图坐标）。mask：0 不动；1 笔迹及外扩一圈，整块盖成纸色；
     * 3 紧挨印刷文字的部分：与笔迹同样鲜艳的像素、接近纸色的像素盖成纸色，只略带颜色的深色像素只去掉颜色，无色的深色像素（文字）保留；
     * 4 紧挨文字且比笔迹本身明显更暗（文字本身、笔迹压在文字上）：只去掉颜色、保留明暗。
     */
    class Result internal constructor(
        val width: Int,
        val height: Int,
        internal val mask: ByteArray,
        private val grid: IntArray,
        private val gw: Int,
        private val gh: Int,
        private val cell: Int,
        /** 每处要去除的笔迹外接框 [左, 上, 右, 下)（分析图坐标，含外圈）。 */
        val marks: List<IntArray>,
        /** 保留未动的像印章的红色图案个数。 */
        val seals: Int,
        /** 笔迹像素数（分析图，不含外圈）。 */
        val inkPixels: Int,
        /** 笔迹的典型颜色偏差（用来区分笔迹与压缩后略带颜色的文字边缘）。 */
        private val inkDev: Double,
        /** 各处笔迹的色调方向（Cb、Cr 偏差的单位向量，两两一组）。 */
        private val hues: DoubleArray
    ) {
        /** 像素颜色与某处笔迹同色调。 */
        private fun inkHue(p: Int, bg: Int): Boolean {
            val s = min(1.2, luma(p).toDouble() / max(1, luma(bg)))
            val dcb = cb(p) - 128 - (cb(bg) - 128) * s
            val dcr = cr(p) - 128 - (cr(bg) - 128) * s
            val norm = sqrt(dcb * dcb + dcr * dcr)
            if (norm < 1e-6) return false
            var k = 0
            while (k + 1 < hues.size) {
                if ((dcb * hues[k] + dcr * hues[k + 1]) / norm > 0.5) return true
                k += 2
            }
            return false
        }

        /** 分析图上 (x, y) 是否在要处理的范围内（笔迹或外圈）。 */
        fun covers(x: Int, y: Int): Boolean = mask[y * width + x].toInt() != 0

        /** 一处笔迹在原尺寸 fw×fh 页面上的外接框 [左, 上, 右, 下)。 */
        fun bounds(box: IntArray, fw: Int, fh: Int): IntArray {
            val sx = fw.toDouble() / width
            val sy = fh.toDouble() / height
            return intArrayOf(
                max(0, (box[0] * sx).toInt() - 1),
                max(0, (box[1] * sy).toInt() - 1),
                min(fw, (box[2] * sx).toInt() + 2),
                min(fh, (box[3] * sy).toInt() + 2)
            )
        }

        /** 分析图浮点坐标处的纸色（小块纸色双线性插值）。 */
        internal fun paperAt(ax: Double, ay: Double): Int {
            val gx = (ax / cell - 0.5).coerceIn(0.0, (gw - 1).toDouble())
            val gy = (ay / cell - 0.5).coerceIn(0.0, (gh - 1).toDouble())
            val x0 = gx.toInt()
            val y0 = gy.toInt()
            val x1 = min(gw - 1, x0 + 1)
            val y1 = min(gh - 1, y0 + 1)
            val fx = gx - x0
            val fy = gy - y0
            val c00 = grid[y0 * gw + x0]
            val c10 = grid[y0 * gw + x1]
            val c01 = grid[y1 * gw + x0]
            val c11 = grid[y1 * gw + x1]
            var out = 0xFF shl 24
            for (shift in intArrayOf(16, 8, 0)) {
                val a = ((c00 ushr shift) and 255) * (1 - fx) + ((c10 ushr shift) and 255) * fx
                val b = ((c01 ushr shift) and 255) * (1 - fx) + ((c11 ushr shift) and 255) * fx
                val v = (a * (1 - fy) + b * fy).roundToInt().coerceIn(0, 255)
                out = out or (v shl shift)
            }
            return out
        }

        /**
         * 就地处理原尺寸 fw×fh 页面的一块像素：block 为左上角 (bx, by)、宽 bw、高 bh 的 ARGB。
         * 返回改动的像素数。重复处理同一块不会再改动（盖过的像素已是纸色）。
         */
        fun fill(block: IntArray, bx: Int, by: Int, bw: Int, bh: Int, fw: Int, fh: Int): Int {
            require(block.size >= bw * bh)
            var changed = 0
            for (j in 0 until bh) {
                val fy = ((by + j) + 0.5) * height / fh
                val ay = min(height - 1, fy.toInt())
                for (i in 0 until bw) {
                    val fx = ((bx + i) + 0.5) * width / fw
                    val ax = min(width - 1, fx.toInt())
                    val k = mask[ay * width + ax].toInt()
                    if (k == 0) continue
                    val idx = j * bw + i
                    val p = block[idx]
                    val bg = paperAt(fx, fy)
                    val d = deviation(p, bg)
                    val y = luma(p)
                    val bgY = max(1, luma(bg))
                    val v = when {
                        k == 1 -> bg
                        // 文字本身或笔迹压在文字上：只去掉颜色、保留明暗，文字不会被挖空
                        k == 4 -> if (d >= 8.0) neutral(bg, y) else p
                        // 紧挨文字：接近纸色的像素、与笔迹同色调且同样鲜艳的像素盖成纸色；
                        // 其余带色的深色像素（压缩后沾了颜色或偏了色的文字边缘）去掉颜色、保留明暗；无色的文字保留
                        y * 5 >= bgY * 4 -> bg
                        d >= max(8.0, inkDev * 0.5) && inkHue(p, bg) -> bg
                        d >= 8.0 -> neutral(bg, y)
                        else -> p
                    }
                    if (v != p) {
                        block[idx] = v
                        changed++
                    }
                }
            }
            return changed
        }

        /** 便捷版本：整页像素（分析图或任意尺寸）就地处理，返回改动的像素数。 */
        fun fillAll(argb: IntArray, fw: Int, fh: Int): Int {
            var changed = 0
            for (m in marks) {
                val b = bounds(m, fw, fh)
                val bw = b[2] - b[0]
                val bh = b[3] - b[1]
                if (bw <= 0 || bh <= 0) continue
                val block = IntArray(bw * bh)
                for (j in 0 until bh) System.arraycopy(argb, (b[1] + j) * fw + b[0], block, j * bw, bw)
                changed += fill(block, b[0], b[1], bw, bh, fw, fh)
                for (j in 0 until bh) System.arraycopy(block, j * bw, argb, (b[1] + j) * fw + b[0], bw)
            }
            return changed
        }
    }

    fun analysisSize(width: Int, height: Int): Pair<Int, Int> {
        val s = min(1.0, SIZE.toDouble() / max(width, height))
        return max(1, (width * s).roundToInt()) to max(1, (height * s).roundToInt())
    }

    /** 在分析图（ARGB，长边约 [SIZE]）上找彩色手写笔迹。没有或没把握时返回 null。 */
    fun detect(argb: IntArray, w: Int, h: Int): Result? {
        if (w < 200 || h < 200 || argb.size < w * h) return null
        val n = w * h
        val long = max(w, h)
        val short = min(w, h)
        val paper = paperColor(argb, w, h)
        // 纸色太暗或本身就很鲜艳（彩纸、照片）时不处理
        if (luma(paper) < 110 || chroma(paper) > 45) return null

        val cell = max(8, long / 40)
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        val grid = paperGrid(argb, w, h, cell, gw, gh, paper)
        // 小块纸色明显偏离整页纸色的块太多：页面上有大片彩色（插图、照片、彩色底纹），不处理
        var coloredCells = 0
        for (c in grid) if (deviation(c, paper) >= 18.0) coloredCells++
        if (coloredCells > grid.size * 0.04) return null
        val probe = Result(w, h, ByteArray(0), grid, gw, gh, cell, emptyList(), 0, 0, 0.0, DoubleArray(0))

        // 逐像素：与该处纸色比较的颜色偏差
        val seed = BooleanArray(n)
        val grow = BooleanArray(n)
        val print = BooleanArray(n)
        val printish = BooleanArray(n)
        val devCb = FloatArray(n)
        val devCr = FloatArray(n)
        var neutral = 0
        var seeds = 0
        var farFromPaper = 0
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val p = argb[i]
            val bg = probe.paperAt(x + 0.5, y + 0.5)
            val lum = luma(p)
            val bgY = max(1, luma(bg))
            val sc = min(1.2, lum.toDouble() / bgY)
            val dcb = cb(p) - 128 - (cb(bg) - 128) * sc
            val dcr = cr(p) - 128 - (cr(bg) - 128) * sc
            devCb[i] = dcb.toFloat()
            devCr[i] = dcr.toFloat()
            val d = sqrt(dcb * dcb + dcr * dcr)
            if (deviation(p, paper) >= 20.0) farFromPaper++
            if (d < 14.0) {
                neutral++
                if (d < 12.0 && lum * 5 < bgY * 4) printish[i] = true
                if (d < 12.0 && lum * 5 < bgY * 3) print[i] = true
            } else {
                grow[i] = true
                if (d >= 24.0 && lum * 20 <= bgY * 19 && lum >= 15) {
                    seed[i] = true
                    seeds++
                }
            }
        }
        // 必须是以无色的纸和字为主的页面；彩色照片页、插画页、灰度页（没有彩色）不处理
        if (neutral < n * 0.85 || seeds < 20) return null

        // 连通块（8 邻接）：从明显带色的像素出发，沿较淡的带色像素长出整笔
        val label = IntArray(n) { -1 }
        val queue = IntArray(n)
        val comps = ArrayList<Comp>()
        for (start in 0 until n) {
            if (!seed[start] || label[start] >= 0) continue
            val id = comps.size
            var head = 0
            var tail = 0
            queue[tail++] = start
            label[start] = id
            val c = Comp(id)
            // 只沿与起点同色调的像素生长：压缩后黑字边缘出现的反色（如蓝笔旁边发黄）不算进笔迹
            val sCb = devCb[start]
            val sCr = devCr[start]
            val sNorm = sqrt(sCb * sCb + sCr * sCr)
            while (head < tail) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                c.add(x, y)
                if (seed[p]) {
                    c.seeds++
                    val bgp = probe.paperAt(x + 0.5, y + 0.5)
                    c.sumRatio += luma(argb[p]).toDouble() / max(1, luma(bgp))
                    c.sumDev += deviation(argb[p], bgp)
                }
                var boundary = false
                var nearPrint = false
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) {
                        if (dx == 0 || dy == 0) boundary = true
                        continue
                    }
                    val q = yy * w + xx
                    if (print[q]) nearPrint = true
                    if (!grow[q]) {
                        if (dx == 0 || dy == 0) boundary = true
                        continue
                    }
                    if (label[q] < 0) {
                        val qn = sqrt(devCb[q] * devCb[q] + devCr[q] * devCr[q])
                        if ((devCb[q] * sCb + devCr[q] * sCr) < 0.3f * qn * sNorm) continue
                        label[q] = id
                        queue[tail++] = q
                    }
                }
                if (boundary) c.boundary++
                if (nearPrint) c.nearPrint++
                val bg = probe.paperAt(x + 0.5, y + 0.5)
                val s = max(0.05, luma(argb[p]).toDouble() / max(1, luma(bg)))
                val dcb = cb(argb[p]) - 128 - (cb(bg) - 128) * s
                val dcr = cr(argb[p]) - 128 - (cr(bg) - 128) * s
                c.sumCb += dcb
                c.sumCr += dcr
            }
            comps += c
        }

        if (comps.size > 6000) return null
        // 镜头色差：黑字两侧各有一道颜色相反的细彩边（如一侧偏红、一侧偏青）。贴字且附近有反色块的都不算笔迹
        val pairReach = (long * 0.05).roundToInt()
        val nearText = comps.filter { it.nearPrint > 0 }
        for (a in nearText) {
            if (a.fringe) continue
            for (b in nearText) {
                if (b === a) continue
                if (b.l > a.r + pairReach || b.r < a.l - pairReach || b.t > a.b + pairReach || b.b < a.t - pairReach) continue
                if (a.cosine(b) < -0.5) {
                    a.fringe = true
                    b.fringe = true
                    break
                }
            }
        }

        // 色差彩边很多：整页颜色不可靠，不处理
        if (comps.count { it.fringe } > 50) return null

        // 逐块判断
        val scale = long / 800.0
        val minArea = max(4, (6 * scale * scale).roundToInt())
        val maxThick = long * 0.012
        val sealMin = short * 0.05
        var solid = 0
        val strokes = ArrayList<Comp>()
        val smalls = ArrayList<Comp>()
        val sealBoxes = ArrayList<IntArray>()
        for (c in comps) {
            if (c.seeds < 2) continue
            // 贴着黑字边缘的细彩边：镜头色差、压缩彩边
            if (c.fringe || c.nearPrint > c.area * 0.7) continue
            val thick = 2.0 * c.area / max(1, c.boundary)
            if (thick > maxThick || (c.area > long * 2 && c.fill() > 0.45 && thick > maxThick * 0.6)) {
                solid += c.area
                continue
            }
            val bw = c.r - c.l + 1
            val bh = c.b - c.t + 1
            if (c.isRed() && min(bw, bh) >= sealMin && max(bw, bh) <= min(bw, bh) * 1.7) {
                sealBoxes += intArrayOf(c.l, c.t, c.r, c.b)
                continue
            }
            if (c.area < minArea) smalls += c else strokes += c
        }
        // 彩色色块（插图、荧光笔、彩色底纹）：整页不处理
        if (solid > n * 0.005) return null
        // 同一印章的圈、星、字分成几块时合并成一个
        var merged = true
        while (merged) {
            merged = false
            loop@ for (i in sealBoxes.indices) for (j in i + 1 until sealBoxes.size) {
                val a = sealBoxes[i]
                val b = sealBoxes[j]
                if (a[0] <= b[2] && b[0] <= a[2] && a[1] <= b[3] && b[1] <= a[3]) {
                    sealBoxes[i] = intArrayOf(min(a[0], b[0]), min(a[1], b[1]), max(a[2], b[2]), max(a[3], b[3]))
                    sealBoxes.removeAt(j)
                    merged = true
                    break@loop
                }
            }
        }
        // 印章范围内的红色笔画保留
        fun inSeal(c: Comp): Boolean {
            if (!c.isRed()) return false
            val cx = (c.l + c.r) / 2
            val cy = (c.t + c.b) / 2
            return sealBoxes.any { s ->
                val mx = (s[2] - s[0]) / 10
                val my = (s[3] - s[1]) / 10
                cx >= s[0] - mx && cx <= s[2] + mx && cy >= s[1] - my && cy <= s[3] + my
            }
        }
        strokes.removeAll { inSeal(it) }
        smalls.removeAll { inSeal(it) }
        if (strokes.isEmpty() || strokes.size > 800) return null
        // 小点（笔迹里的点、断开的短笔）只在靠近已确认的笔画时才去除
        val reach = (long * 0.03).roundToInt()
        val keep = ArrayList<Comp>(strokes)
        for (s in smalls) {
            if (strokes.any { c -> s.r >= c.l - reach && s.l <= c.r + reach && s.b >= c.t - reach && s.t <= c.b + reach }) keep += s
        }
        var inkPixels = 0
        for (c in keep) inkPixels += c.area
        if (inkPixels < max(30, (n * 0.0001).toInt()) || inkPixels > n * 0.08) return null
        // 笔迹以外还有不少与纸色明显不同的像素（淡彩插图、渐变色块）：没把握，不处理
        if (farFromPaper - inkPixels > n * 0.02) return null

        // 范围：笔迹本身 + 外扩一圈（盖掉抗锯齿与压缩造成的淡彩边），先都记为 2
        val mask = ByteArray(n)
        val ids = BooleanArray(comps.size)
        for (c in keep) ids[c.id] = true
        for (i in 0 until n) if (label[i] >= 0 && ids[label[i]]) mask[i] = 1
        val halo = max(1, (scale * 1.5).roundToInt())
        val marks = ArrayList<IntArray>()
        for (c in keep) {
            val l = max(0, c.l - halo)
            val t = max(0, c.t - halo)
            val r = min(w - 1, c.r + halo)
            val b = min(h - 1, c.b + halo)
            for (y in t..b) for (x in l..r) {
                val i = y * w + x
                if (mask[i].toInt() != 0) continue
                var near = false
                loop@ for (dy in -halo..halo) for (dx in -halo..halo) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val q = yy * w + xx
                    if (label[q] == c.id) { near = true; break@loop }
                }
                if (near) mask[i] = 2
            }
            marks += intArrayOf(l, t, r + 1, b + 1)
        }
        val inkRatio = DoubleArray(comps.size)
        var ratioSum = 0.0
        var devSum = 0.0
        var devN = 0
        for (c in keep) {
            devSum += c.sumDev
            devN += c.seeds
            inkRatio[c.id] = c.inkRatio()
            ratioSum += c.inkRatio()
        }
        val ratioAll = ratioSum / keep.size
        // 比笔迹本身明显更暗的像素（文字本身，或笔迹压在文字上）
        fun darker(i: Int): Boolean {
            val id = label[i]
            val ref = if (id >= 0 && ids[id]) inkRatio[id] else ratioAll
            return luma(argb[i]) < 0.6 * ref * luma(probe.paperAt(i % w + 0.5, i / w + 0.5))
        }
        val linkable = BooleanArray(n)
        for (i in 0 until n) {
            if (printish[i]) {
                linkable[i] = true
            } else if (mask[i].toInt() != 0) {
                val id = label[i]
                val inInk = id >= 0 && ids[id]
                // 比笔迹更暗的像素；或不属于笔迹的深色像素（压缩后偏了色的文字边缘）
                if (darker(i) || (!inInk && luma(argb[i]) * 5 < luma(probe.paperAt(i % w + 0.5, i / w + 0.5)) * 3)) linkable[i] = true
            }
        }
        // 范围内无色的深色像素与比笔迹更暗的像素：连着范围外的（印刷文字，包括被笔迹压住的部分）受保护；
        // 整块都在范围内、远离文字的（笔画交叠处、压缩后发灰的笔芯）属于笔迹，一并盖掉
        val protect = BooleanArray(n)
        val seen = BooleanArray(n)
        val members = IntArray(n)
        val under = max(2, halo + 1)
        val starts = ArrayList<Int>()
        for (m in marks) {
            for (y in max(0, m[1] - under - 2) until min(h, m[3] + under + 2)) {
                for (x in max(0, m[0] - under - 2) until min(w, m[2] + under + 2)) {
                    val i = y * w + x
                    if (linkable[i]) starts += i
                }
            }
        }
        val enclosed = ArrayList<IntArray>()
        for (start in starts) {
            if (seen[start]) continue
            var head = 0
            var tail = 0
            members[tail++] = start
            seen[start] = true
            var outside = 0
            while (head < tail) {
                val p = members[head++]
                if (mask[p].toInt() == 0) outside++
                val x = p % w
                val y = p / w
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val q = yy * w + xx
                    if (linkable[q] && !seen[q]) {
                        seen[q] = true
                        members[tail++] = q
                    }
                }
            }
            if (outside >= 1) {
                for (k in 0 until tail) protect[members[k]] = true
            } else {
                enclosed += members.copyOf(tail)
            }
        }
        // 整块在范围内、但紧挨受保护文字的小块：多半是被笔迹切断的文字碎块，也保护（宁可留下一点灰点，不挖掉文字）
        for (blob in enclosed) {
            var byText = false
            loop@ for (p in blob) {
                val x = p % w
                val y = p / w
                for (dy in -2..2) for (dx in -2..2) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    if (protect[yy * w + xx]) { byText = true; break@loop }
                }
            }
            if (byText) for (p in blob) protect[p] = true
        }
        // 最终：紧挨受保护文字、又比笔迹本身明显更暗的像素（文字本身，或笔迹压在文字上）只去颜色（4）；
        // 受保护像素及其紧邻一圈只盖带色或接近纸色的像素（3）；其余整块盖掉（1）
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (mask[i].toInt() == 0) continue
            var dist = Int.MAX_VALUE
            for (dy in -under..under) for (dx in -under..under) {
                val xx = x + dx
                val yy = y + dy
                if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                if (protect[yy * w + xx]) dist = min(dist, max(kotlin.math.abs(dx), kotlin.math.abs(dy)))
            }
            mask[i] = when {
                darker(i) && dist <= under -> 4
                dist <= 1 -> 3
                else -> 1
            }
        }
        val hues = ArrayList<Double>()
        for (c in keep) {
            val a = c.sumCb / max(1, c.area)
            val b = c.sumCr / max(1, c.area)
            val norm = sqrt(a * a + b * b)
            if (norm < 1e-6) continue
            var dup = false
            var k = 0
            while (k + 1 < hues.size) {
                if ((a * hues[k] + b * hues[k + 1]) / norm > 0.97) dup = true
                k += 2
            }
            if (!dup) {
                hues += a / norm
                hues += b / norm
            }
        }
        return Result(w, h, mask, grid, gw, gh, cell, marks, sealBoxes.size, inkPixels, devSum / max(1, devN), hues.toDoubleArray())
    }

    private class Comp(val id: Int) {
        var area = 0
        var seeds = 0
        var boundary = 0
        var nearPrint = 0
        var l = Int.MAX_VALUE
        var t = Int.MAX_VALUE
        var r = -1
        var b = -1
        var sumCb = 0.0
        var sumCr = 0.0
        var fringe = false
        var sumRatio = 0.0
        var sumDev = 0.0

        /** 笔迹本身的典型明暗（相对纸色）。 */
        fun inkRatio(): Double = if (seeds == 0) 1.0 else sumRatio / seeds

        /** 两块平均色偏方向的夹角余弦（相反颜色为负）。 */
        fun cosine(o: Comp): Double {
            val a1 = sumCb / max(1, area)
            val a2 = sumCr / max(1, area)
            val b1 = o.sumCb / max(1, o.area)
            val b2 = o.sumCr / max(1, o.area)
            val na = sqrt(a1 * a1 + a2 * a2)
            val nb = sqrt(b1 * b1 + b2 * b2)
            return if (na < 1e-6 || nb < 1e-6) 0.0 else (a1 * b1 + a2 * b2) / (na * nb)
        }

        fun add(x: Int, y: Int) {
            area++
            if (x < l) l = x
            if (x > r) r = x
            if (y < t) t = y
            if (y > b) b = y
        }

        fun fill(): Double = area.toDouble() / ((r - l + 1).toLong() * (b - t + 1))

        /** 偏红（印章色）：Cr 明显偏高且压过 Cb 的偏差。 */
        fun isRed(): Boolean {
            val mcb = sumCb / max(1, area)
            val mcr = sumCr / max(1, area)
            return mcr >= 15 && mcr > kotlin.math.abs(mcb) * 1.2
        }
    }

    /** 与纸色同色调、亮度为 y 的颜色（把纸色按亮度等比压暗）。 */
    internal fun neutral(bg: Int, y: Int): Int {
        val k = y.toDouble() / max(1, luma(bg))
        val r = (((bg ushr 16) and 255) * k).roundToInt().coerceIn(0, 255)
        val g = (((bg ushr 8) and 255) * k).roundToInt().coerceIn(0, 255)
        val b = ((bg and 255) * k).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** 与纸色 bg 比较的颜色偏差：按像素明暗把纸色的色偏折算后，Cb/Cr 平面上的距离。 */
    internal fun deviation(p: Int, bg: Int): Double {
        val s = min(1.2, luma(p).toDouble() / max(1, luma(bg)))
        val dcb = cb(p) - 128 - (cb(bg) - 128) * s
        val dcr = cr(p) - 128 - (cr(bg) - 128) * s
        return sqrt(dcb * dcb + dcr * dcr)
    }

    /** 小块纸色：每块较亮一半像素中最常见亮度附近的平均色；太暗的块（插图、大片阴影外）取相邻块或整页纸色。 */
    private fun paperGrid(argb: IntArray, w: Int, h: Int, cell: Int, gw: Int, gh: Int, paper: Int): IntArray {
        val grid = IntArray(gw * gh)
        val valid = BooleanArray(gw * gh)
        val hist = IntArray(256)
        val minY = luma(paper) * 0.45
        for (gy in 0 until gh) for (gx in 0 until gw) {
            java.util.Arrays.fill(hist, 0)
            val x0 = gx * cell
            val y0 = gy * cell
            val x1 = min(w, x0 + cell)
            val y1 = min(h, y0 + cell)
            var count = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                hist[luma(argb[y * w + x])]++
                count++
            }
            // 亮度中位数以上的像素里最常见的亮度（纸色），取该亮度附近像素的平均色（不被噪点拉亮）
            var acc = 0
            var med = 255
            for (v in 255 downTo 0) {
                acc += hist[v]
                if (acc * 2 >= count) { med = v; break }
            }
            var mode = med
            var best = -1
            for (v in med..255) {
                var sum = 0
                for (dv in -2..2) {
                    val u = v + dv
                    if (u in 0..255) sum += hist[u]
                }
                if (sum > best) { best = sum; mode = v }
            }
            var r = 0L
            var g = 0L
            var b = 0L
            var k = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                val p = argb[y * w + x]
                if (kotlin.math.abs(luma(p) - mode) <= 4) {
                    r += (p ushr 16) and 255
                    g += (p ushr 8) and 255
                    b += p and 255
                    k++
                }
            }
            if (k == 0) continue
            val c = (0xFF shl 24) or ((r / k).toInt() shl 16) or ((g / k).toInt() shl 8) or (b / k).toInt()
            grid[gy * gw + gx] = c
            valid[gy * gw + gx] = luma(c) >= minY
        }
        // 无效块：反复取相邻有效块的平均，最后仍无的用整页纸色
        var changed = true
        var rounds = 0
        while (changed && rounds < 6) {
            changed = false
            rounds++
            val next = valid.copyOf()
            for (gy in 0 until gh) for (gx in 0 until gw) {
                val i = gy * gw + gx
                if (valid[i]) continue
                var r = 0
                var g = 0
                var b = 0
                var k = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val x = gx + dx
                    val y = gy + dy
                    if (x < 0 || y < 0 || x >= gw || y >= gh || !valid[y * gw + x]) continue
                    val c = grid[y * gw + x]
                    r += (c ushr 16) and 255
                    g += (c ushr 8) and 255
                    b += c and 255
                    k++
                }
                if (k > 0) {
                    grid[i] = (0xFF shl 24) or ((r / k) shl 16) or ((g / k) shl 8) or (b / k)
                    next[i] = true
                    changed = true
                }
            }
            System.arraycopy(next, 0, valid, 0, valid.size)
        }
        for (i in grid.indices) if (!valid[i]) grid[i] = paper
        return grid
    }

    /** 纸色：抽样像素中较亮一半的平均色。 */
    internal fun paperColor(argb: IntArray, w: Int, h: Int): Int {
        val step = max(1, (w + h) / 300)
        val samples = ArrayList<Int>()
        for (y in 0 until h step step) for (x in 0 until w step step) samples += argb[y * w + x]
        if (samples.size < 8) return 0xFF shl 24 or 0xF0F0F0
        val bright = samples.sortedByDescending { luma(it) }.take(max(1, samples.size / 2))
        var r = 0L
        var g = 0L
        var b = 0L
        for (p in bright) {
            r += (p ushr 16) and 255
            g += (p ushr 8) and 255
            b += p and 255
        }
        val k = bright.size
        return (0xFF shl 24) or ((r / k).toInt() shl 16) or ((g / k).toInt() shl 8) or (b / k).toInt()
    }

    /** 颜色本身的鲜艳程度（Cb、Cr 偏离中性的绝对值之和）。 */
    internal fun chroma(p: Int): Int = kotlin.math.abs(cb(p) - 128) + kotlin.math.abs(cr(p) - 128)

    internal fun luma(p: Int): Int =
        (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8

    internal fun cb(p: Int): Int {
        val r = (p ushr 16) and 255
        val g = (p ushr 8) and 255
        val b = p and 255
        return 128 + ((-43 * r - 85 * g + 128 * b) shr 8)
    }

    internal fun cr(p: Int): Int {
        val r = (p ushr 16) and 255
        val g = (p ushr 8) and 255
        val b = p and 255
        return 128 + ((128 * r - 107 * g - 21 * b) shr 8)
    }
}
