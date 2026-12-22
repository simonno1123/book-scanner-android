package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 去除按书的手指（V-04）的纯逻辑部分：在已裁好的页面上找从页边伸进来的肤色凸起，给出要用纸色盖掉的区域。
 *
 * 只在很有把握时给结果，否则返回 null（页面不改动）：
 * - 肤色按 YCbCr 判断，并且必须比纸色明显偏红（泛黄旧纸不会被当成手指）；
 * - 每块必须贴着某一条页边（或压在一个页角上，V-21），贴边长度不超过该边 30%，伸进深度不超过 35%，面积在页面 0.15%–6% 之间，形状较实；
 * - 四周一圈大部分是纸、字或阴影（无色），说明它压在纸上，而不是彩色插图的一部分；
 * - 整页肤色太多（照片页）、不合条件的大块肤色太多（贴边插图、装饰条）或候选超过 4 块时，一律不处理。
 * 盖色取手指四周的纸色。手指边缘外的一圈只盖掉阴影和残留肤色，深色文字保留。
 * 手指下面被挡住的文字无法恢复；结果由界面先预览、确认后才保存，可撤销。
 */
object FingerRemoval {

    /** 分析图长边（像素）。 */
    const val SIZE = 800

    enum class Side { LEFT, RIGHT, TOP, BOTTOM }

    /**
     * 一块要盖掉的区域（分析图坐标）。kind：0 不动；1 手指本身，整块盖掉；2 手指外一圈，只盖阴影与残留肤色、保留深色文字。
     */
    class Region internal constructor(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        internal val kind: ByteArray,
        /** 盖色（不透明 ARGB）。 */
        val fill: Int,
        val side: Side,
        /** 手指本身的像素数（分析图）。 */
        val area: Int
    ) {
        internal val fillLuma = luma(fill)
        internal val fillCb = cb(fill)
        internal val fillCr = cr(fill)

        fun kindAt(x: Int, y: Int): Int {
            val lx = x - left
            val ly = y - top
            if (lx < 0 || ly < 0 || lx >= width || ly >= height) return 0
            return kind[ly * width + lx].toInt()
        }
    }

    class Result internal constructor(val width: Int, val height: Int, val regions: List<Region>) {

        /** 分析图上 (x, y) 是否在要处理的范围内（手指本身或外圈）。 */
        fun covers(x: Int, y: Int): Boolean = regions.any { it.kindAt(x, y) != 0 }

        /** 区域在原尺寸 fw×fh 页面上的外接框 [左, 上, 右, 下)。 */
        fun bounds(r: Region, fw: Int, fh: Int): IntArray {
            val sx = fw.toDouble() / width
            val sy = fh.toDouble() / height
            return intArrayOf(
                max(0, (r.left * sx).toInt() - 1),
                max(0, (r.top * sy).toInt() - 1),
                min(fw, ((r.left + r.width) * sx).toInt() + 2),
                min(fh, ((r.top + r.height) * sy).toInt() + 2)
            )
        }

        /**
         * 就地处理原尺寸 fw×fh 页面的一块像素：block 为左上角 (bx, by)、宽 bw、高 bh 的 ARGB。
         * 返回改动的像素数。
         */
        fun fill(r: Region, block: IntArray, bx: Int, by: Int, bw: Int, bh: Int, fw: Int, fh: Int): Int {
            require(block.size >= bw * bh)
            var changed = 0
            for (j in 0 until bh) {
                val ay = min(height - 1, (((by + j) + 0.5) * height / fh).toInt())
                for (i in 0 until bw) {
                    val ax = min(width - 1, (((bx + i) + 0.5) * width / fw).toInt())
                    val k = r.kindAt(ax, ay)
                    if (k == 0) continue
                    val idx = j * bw + i
                    val p = block[idx]
                    if (k == 2 && isInk(p, r)) continue
                    if (p != r.fill) {
                        block[idx] = r.fill
                        changed++
                    }
                }
            }
            return changed
        }

        /** 便捷版本：整页像素（分析图或任意尺寸）就地处理，返回改动的像素数。 */
        fun fillAll(argb: IntArray, fw: Int, fh: Int): Int {
            var changed = 0
            for (r in regions) {
                val b = bounds(r, fw, fh)
                val bw = b[2] - b[0]
                val bh = b[3] - b[1]
                if (bw <= 0 || bh <= 0) continue
                val block = IntArray(bw * bh)
                for (j in 0 until bh) System.arraycopy(argb, (b[1] + j) * fw + b[0], block, j * bw, bw)
                changed += fill(r, block, b[0], b[1], bw, bh, fw, fh)
                for (j in 0 until bh) System.arraycopy(block, j * bw, argb, (b[1] + j) * fw + b[0], bw)
            }
            return changed
        }
    }

    fun analysisSize(width: Int, height: Int): Pair<Int, Int> {
        val s = min(1.0, SIZE.toDouble() / max(width, height))
        return max(1, (width * s).roundToInt()) to max(1, (height * s).roundToInt())
    }

    /**
     * 在分析图（ARGB，长边约 [SIZE]）上找按书的手指。没把握或没有手指时返回 null。
     * [print] 为 [PageFinish.print] 给出的文字块编号：给出时外圈除文字外全部盖掉（阴影也去掉），否则只按颜色判断。
     */
    fun detect(argb: IntArray, w: Int, h: Int, print: IntArray? = null): Result? {
        if (w < 120 || h < 120 || argb.size < w * h) return null
        val n = w * h
        val minDim = min(w, h)
        val paper = paperColor(argb, w, h)
        val paperCb = cb(paper)
        val paperCr = cr(paper)
        val paperSat = saturation(paper)
        // 纸色本身太暗或太鲜艳（彩色页、牛皮纸、照片）时不处理
        if (luma(paper) < 110 || paperSat > 0.32) return null

        val skin = BooleanArray(n)
        var skinCount = 0
        var neutralCount = 0
        for (i in 0 until n) {
            val p = argb[i]
            if (isSkin(p, paperCb, paperCr, paperSat)) {
                skin[i] = true
                skinCount++
            } else if (abs(cb(p) - paperCb) + abs(cr(p) - paperCr) <= 14) {
                neutralCount++
            }
        }
        if (skinCount < n * 0.0015 || skinCount > n * 0.15) return null
        // 必须是一张以纸为主的页面（纸、字、阴影占大多数）；彩色照片页、插画页不处理
        if (neutralCount < n * 0.7) return null

        // 连通块（4 邻接）：先全部标好，再逐块判断（判断时要看近旁有没有别的肤色块）
        val label = IntArray(n) { -1 }
        val order = IntArray(skinCount)
        val starts = ArrayList<Int>()
        val boxes = ArrayList<IntArray>()
        var tail = 0
        for (start in 0 until n) {
            if (!skin[start] || label[start] >= 0) continue
            val id = starts.size
            val first = tail
            starts += first
            var head = tail
            order[tail++] = start
            label[start] = id
            var l = w
            var t = h
            var r = -1
            var b = -1
            while (head < tail) {
                val p = order[head++]
                val x = p % w
                val y = p / w
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
                if (x > 0 && skin[p - 1] && label[p - 1] < 0) { label[p - 1] = id; order[tail++] = p - 1 }
                if (x < w - 1 && skin[p + 1] && label[p + 1] < 0) { label[p + 1] = id; order[tail++] = p + 1 }
                if (y > 0 && skin[p - w] && label[p - w] < 0) { label[p - w] = id; order[tail++] = p - w }
                if (y < h - 1 && skin[p + w] && label[p + w] < 0) { label[p + w] = id; order[tail++] = p + w }
            }
            boxes += intArrayOf(l, t, r, b, tail - first)
        }
        val edge = max(2, (minDim * 0.015).roundToInt())
        val minArea = (n * 0.0015).toInt()
        val ring = max(3, (minDim * 0.012).roundToInt())
        val band = max(3, (minDim * 0.02).roundToInt())
        val regions = ArrayList<Region>()
        var otherSkin = 0
        for (id in starts.indices) {
            val box = boxes[id]
            val area = box[4]
            if (area < minArea) continue
            val pixels = order.copyOfRange(starts[id], starts[id] + area)
            val region = qualify(argb, w, h, label, id, pixels, area, box[0], box[1], box[2], box[3], edge, ring, band, paperCb, paperCr, paper, print)
            if (region == null) otherSkin += area else regions += region
        }
        if (regions.isEmpty() || regions.size > 4) return null
        // 页面上还有不少不像手指的肤色大块：多半是彩色插图，保守起见整页不处理
        if (otherSkin > n * 0.02) return null
        return Result(w, h, regions)
    }

    private fun qualify(
        argb: IntArray, w: Int, h: Int, label: IntArray, id: Int, pixels: IntArray, area: Int,
        l: Int, t: Int, r: Int, b: Int, edge: Int, ring: Int, band: Int, paperCb: Int, paperCr: Int, paper: Int,
        print: IntArray?
    ): Region? {
        val n = w * h
        if (area > n * 0.06) return null
        // 贴着哪条边：边带内像素最多的一边
        var cl = 0
        var cr = 0
        var ct = 0
        var cbm = 0
        for (k in 0 until area) {
            val p = pixels[k]
            val x = p % w
            val y = p / w
            if (x < edge) cl++
            if (x >= w - edge) cr++
            if (y < edge) ct++
            if (y >= h - edge) cbm++
        }
        val best = maxOf(maxOf(cl, cr), maxOf(ct, cbm))
        if (best == 0) return null
        val side = when (best) {
            cl -> Side.LEFT
            cr -> Side.RIGHT
            ct -> Side.TOP
            else -> Side.BOTTOM
        }
        // 只贴一条边，或压在一个页角上（相邻两边）。贴着相对两边的是横贯页面的彩色
        if (cl > 0 && cr > 0 || ct > 0 && cbm > 0) return null
        val corner = (cl > 0 || cr > 0) && (ct > 0 || cbm > 0)
        val horizontal = side == Side.LEFT || side == Side.RIGHT
        val sideLen = if (horizontal) h else w
        val perpLen = if (horizontal) w else h
        // 贴边长度：边带内像素沿边的范围
        var lo = Int.MAX_VALUE
        var hi = -1
        for (k in 0 until area) {
            val p = pixels[k]
            val x = p % w
            val y = p / w
            val inBand = when (side) {
                Side.LEFT -> x < edge
                Side.RIGHT -> x >= w - edge
                Side.TOP -> y < edge
                Side.BOTTOM -> y >= h - edge
            }
            if (!inBand) continue
            val along = if (horizontal) y else x
            if (along < lo) lo = along
            if (along > hi) hi = along
        }
        val contact = hi - lo + 1
        if (contact > sideLen * 0.3 || contact < sideLen * 0.02) return null
        val depth = if (horizontal) r - l + 1 else b - t + 1
        if (depth > perpLen * 0.35 || depth < perpLen * 0.02) return null
        val bw = r - l + 1
        val bh = b - t + 1
        if (area < bw * bh * 0.4) return null
        // 页角上的彩色块可能是装饰：两个方向都限制得更小
        if (corner && (bw > w * 0.3 || bh > h * 0.25)) return null

        // 局部网格：外扩 band + ring
        val pad = (if (print != null) 5 * band else band) + ring + 1
        val gl = max(0, l - pad)
        val gt = max(0, t - pad)
        val gr = min(w - 1, r + pad)
        val gb = min(h - 1, b + pad)
        val gw = gr - gl + 1
        val gh = gb - gt + 1
        val core = BooleanArray(gw * gh)
        for (k in 0 until area) {
            val p = pixels[k]
            core[(p / w - gt) * gw + (p % w - gl)] = true
        }
        fillHoles(core, gw, gh)
        val dist = chebyshev(core, gw, gh)

        // 四周一圈：band 之外再 ring 宽，统计无色（纸、字、阴影）比例并取纸色
        var ringCount = 0
        var neutral = 0
        val rs = ArrayList<Int>()
        for (j in 0 until gh) for (i in 0 until gw) {
            val d = dist[j * gw + i]
            if (d < 1 || d > band + ring) continue
            val x = gl + i
            val y = gt + j
            val p = argb[y * w + x]
            ringCount++
            if (abs(cb(p) - paperCb) + abs(cr(p) - paperCr) <= 14) {
                neutral++
                if (d > band) rs += p
            }
        }
        if (ringCount == 0 || neutral < ringCount * 0.5) return null
        val fill = brightAverage(rs) ?: paper

        // 不能有别的连通块的肤色混在近旁（例如插图被文字切开的几块）
        var foreign = 0
        for (j in 0 until gh) for (i in 0 until gw) {
            val d = dist[j * gw + i]
            if (d < 1 || d > band + ring) continue
            val q = label[(gt + j) * w + gl + i]
            if (q >= 0 && q != id) foreign++
        }
        if (foreign > ringCount * 0.05) return null

        // 指甲边、指纹褶皱也会被当成字：碰到手指本身的文字块不保护
        val marks = HashSet<Int>()
        if (print != null) for (k in dist.indices) {
            if (dist[k] <= 2) marks += print[(gt + k / gw) * w + gl + k % gw]
        }
        val reach = if (print != null) (band * 1.4).roundToInt() else band
        val kind = ByteArray(gw * gh)
        var coreArea = 0
        for (k in 0 until gw * gh) {
            val d = dist[k]
            if (d == 0) {
                kind[k] = 1
                coreArea++
            } else if (d <= reach) {
                if (print == null) kind[k] = 2 else {
                    val id = print[(gt + k / gw) * w + gl + k % gw]
                    if (id == 0 || id in marks) kind[k] = 1
                }
            } else if (print != null && d <= 5 * band) {
                // V-22：手指投下的阴影，比纸暗、平滑、无色，又不是字（插图不符合这些条件）
                val q = (gt + k / gw) * w + gl + k % gw
                val y = luma(argb[q])
                val right = luma(argb[if (q % w + 2 < w) q + 2 else q - 2])
                val below = luma(argb[if (q + 2 * w < w * h) q + 2 * w else q - 2 * w])
                if (print[q] == 0 && y * 100 < luma(fill) * 95 && y * 100 > luma(fill) * 40 &&
                    (d <= 3 * band || abs(y - right) < 14 && abs(y - below) < 14) &&
                    abs(cb(argb[q]) - cb(fill)) + abs(cr(argb[q]) - cr(fill)) <= 14
                ) kind[k] = 1
            }
        }
        return Region(gl, gt, gw, gh, kind, fill, side, coreArea)
    }

    /** 填掉块内的洞（例如颜色较浅的指甲被肤色包住）。 */
    private fun fillHoles(core: BooleanArray, gw: Int, gh: Int) {
        val outside = BooleanArray(gw * gh)
        val queue = IntArray(gw * gh)
        var tail = 0
        fun push(k: Int) {
            if (!core[k] && !outside[k]) {
                outside[k] = true
                queue[tail++] = k
            }
        }
        for (i in 0 until gw) { push(i); push((gh - 1) * gw + i) }
        for (j in 0 until gh) { push(j * gw); push(j * gw + gw - 1) }
        var head = 0
        while (head < tail) {
            val k = queue[head++]
            val x = k % gw
            val y = k / gw
            if (x > 0) push(k - 1)
            if (x < gw - 1) push(k + 1)
            if (y > 0) push(k - gw)
            if (y < gh - 1) push(k + gw)
        }
        for (k in core.indices) if (!outside[k]) core[k] = true
    }

    /** 到块的棋盘距离（块内为 0），两遍扫描。 */
    private fun chebyshev(core: BooleanArray, gw: Int, gh: Int): IntArray {
        val big = gw + gh
        val d = IntArray(gw * gh) { if (core[it]) 0 else big }
        for (y in 0 until gh) for (x in 0 until gw) {
            val k = y * gw + x
            var v = d[k]
            if (x > 0) v = min(v, d[k - 1] + 1)
            if (y > 0) {
                v = min(v, d[k - gw] + 1)
                if (x > 0) v = min(v, d[k - gw - 1] + 1)
                if (x < gw - 1) v = min(v, d[k - gw + 1] + 1)
            }
            d[k] = v
        }
        for (y in gh - 1 downTo 0) for (x in gw - 1 downTo 0) {
            val k = y * gw + x
            var v = d[k]
            if (x < gw - 1) v = min(v, d[k + 1] + 1)
            if (y < gh - 1) {
                v = min(v, d[k + gw] + 1)
                if (x < gw - 1) v = min(v, d[k + gw + 1] + 1)
                if (x > 0) v = min(v, d[k + gw - 1] + 1)
            }
            d[k] = v
        }
        return d
    }

    /** 外圈像素中是深色文字（无色且明显比纸暗）的保留不盖。 */
    private fun isInk(p: Int, r: Region): Boolean =
        abs(cb(p) - r.fillCb) + abs(cr(p) - r.fillCr) <= 14 && luma(p) * 2 < r.fillLuma

    internal fun isSkin(p: Int, paperCb: Int, paperCr: Int, paperSat: Double): Boolean {
        val rr = (p ushr 16) and 255
        val g = (p ushr 8) and 255
        val b = p and 255
        if (rr <= g || g + 5 < b || rr - b < 30) return false
        val y = luma(p)
        if (y < 35 || y > 245) return false
        val cbv = cb(p)
        val crv = cr(p)
        if (crv < 135 || crv > 185 || cbv < 75 || cbv > 128) return false
        // 必须比纸明显偏红，或略偏红且明显更鲜艳：泛黄旧纸、暖色灯光下的纸不算
        val dCr = crv - paperCr
        if (dCr >= 10 && abs(cbv - paperCb) + dCr >= 14) return true
        return dCr >= 5 && saturation(p) - paperSat >= 0.15
    }

    /** 饱和度（最大与最小通道之差 / 最大通道）。 */
    internal fun saturation(p: Int): Double {
        val r = (p ushr 16) and 255
        val g = (p ushr 8) and 255
        val b = p and 255
        val mx = maxOf(r, g, b)
        return if (mx == 0) 0.0 else (mx - minOf(r, g, b)).toDouble() / mx
    }

    /** 纸色：抽样像素中较亮一半的平均色。 */
    internal fun paperColor(argb: IntArray, w: Int, h: Int): Int {
        val step = max(1, (w + h) / 300)
        val samples = ArrayList<Int>()
        for (y in 0 until h step step) for (x in 0 until w step step) samples += argb[y * w + x]
        return brightAverage(samples) ?: (0xFF shl 24 or 0xF0F0F0)
    }

    internal fun brightAverage(samples: List<Int>): Int? {
        if (samples.size < 8) return null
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
