package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * V-21：裁齐以后，把页边残留的一点桌面、封面、衣服和阴影换成纸色（纯逻辑）。
 * 只处理贴着页边、很小（≤1.5% 页面、伸进 ≤6%）且不含文字的块；细线（版面装饰线）和插图不动。
 */
object BorderTidy {
    /** [spine] 书脊在哪一侧：那一侧贯穿上下的窄条（书签带、对页露出的一线）也去掉。[cut] 这一页外侧没拍全：切口处是残字，不动。 */
    fun detect(argb: IntArray, w: Int, h: Int, print: IntArray, spine: FingerRemoval.Side? = null, cut: Boolean = false): FingerRemoval.Result? {
        if (w < 120 || h < 120) return null
        val n = w * h
        val luma = IntArray(n) { FingerRemoval.luma(argb[it]) }
        val cb = IntArray(n) { FingerRemoval.cb(argb[it]) }
        val cr = IntArray(n) { FingerRemoval.cr(argb[it]) }
        val midCb = PageFinish.percentile(DoubleArray(n / 7) { cb[it * 7].toDouble() }, 0.5)
        val midCr = PageFinish.percentile(DoubleArray(n / 7) { cr[it * 7].toDouble() }, 0.5)
        val white = background(luma, w, h)
        var odd = BooleanArray(n) {
            luma[it] < 0.82 * white(it % w, it / w) || abs(cb[it] - midCb) + abs(cr[it] - midCr) > 16
        }
        val thin = odd.copyOf()
        for (grow in listOf(false, true)) for (across in listOf(true, false))
            odd = PageFinish.window(odd, w, h, 4, across, grow)
        for (across in listOf(true, false)) odd = PageFinish.window(odd, w, h, 7, across, true)
        for (i in 0 until n) if (print[i] != 0) odd[i] = false

        val e = 6
        val regions = ArrayList<FingerRemoval.Region>()
        var total = 0
        val keep = if (!cut) null else if (spine == FingerRemoval.Side.LEFT) FingerRemoval.Side.RIGHT else
            if (spine == FingerRemoval.Side.RIGHT) FingerRemoval.Side.LEFT else null
        PageFinish.components(odd, w, h) { pixels, count, left, top, cw, ch ->
            var depth = Int.MAX_VALUE
            var side = FingerRemoval.Side.LEFT
            fun touch(yes: Boolean, d: Int, s: FingerRemoval.Side) {
                if (yes && d < depth) {
                    depth = d
                    side = s
                }
            }
            touch(left < e, left + cw, FingerRemoval.Side.LEFT)
            touch(top < e, top + ch, FingerRemoval.Side.TOP)
            touch(left + cw > w - e, w - left, FingerRemoval.Side.RIGHT)
            touch(top + ch > h - e, h - top, FingerRemoval.Side.BOTTOM)
            // V-24：夹在书脊处的书签带
            val ribbon = side == spine && ch >= 0.5 * h && depth <= 0.06 * w && count <= 0.05 * n
            if (side != keep && (ribbon || depth <= 0.06 * h && count <= 0.015 * n)) {
                val kind = ByteArray(cw * ch)
                for (i in 0 until count) kind[(pixels[i] / w - top) * cw + pixels[i] % w - left] = 1
                val around = ArrayList<Int>()
                for (y in max(0, top - 8) until min(h, top + ch + 8)) for (x in max(0, left - 8) until min(w, left + cw + 8))
                    if (!odd[y * w + x] && print[y * w + x] == 0) around += argb[y * w + x]
                val fill = FingerRemoval.brightAverage(around)
                if (fill != null) {
                    if (!ribbon) total += count
                    regions += FingerRemoval.Region(left, top, cw, ch, kind, fill, side, count)
                }
            }
        }
        // V-24：贴着页边的细线、小点（下层书页的边、封面的一线）。附近有文字或线条往里伸得长的不动
        val found = BooleanArray(n)
        for (r in regions) for (y in 0 until r.height) for (x in 0 until r.width)
            if (r.kind[y * r.width + x].toInt() != 0) found[(r.top + y) * w + r.left + x] = true
        for (i in 0 until n) if (found[i]) thin[i] = false
        val deep = max(6, (0.014 * w).toInt())
        PageFinish.components(thin, w, h) { _, count, left, top, cw, ch ->
            val hit = when {
                left < 4 && left + cw <= deep -> FingerRemoval.Side.LEFT
                left + cw > w - 4 && w - left <= deep -> FingerRemoval.Side.RIGHT
                top < 4 && top + ch <= deep -> FingerRemoval.Side.TOP
                top + ch > h - 4 && h - top <= deep -> FingerRemoval.Side.BOTTOM
                else -> null
            }
            if (hit != null && hit != keep) {
                val near = max(8, (0.015 * w).toInt())
                val x0 = max(0, left - near)
                val x1 = min(w, left + cw + near)
                val y0 = max(0, top - near)
                val y1 = min(h, top + ch + near)
                var text = false
                val around = ArrayList<Int>()
                for (y in y0 until y1) for (x in x0 until x1) {
                    val i = y * w + x
                    if (print[i] != 0) text = true else if (!thin[i] && !found[i]) around += argb[i]
                }
                val fill = if (text) null else FingerRemoval.brightAverage(around)
                if (fill != null) {
                    // 连同边上的过渡像素一起补
                    val l = max(0, left - 2)
                    val t = max(0, top - 2)
                    val rw = min(w, left + cw + 2) - l
                    val rh = min(h, top + ch + 2) - t
                    total += count
                    regions += FingerRemoval.Region(l, t, rw, rh, ByteArray(rw * rh) { 1 }, fill, hit, rw * rh)
                }
            }
        }
        // 四周大片不是纸：多半是插图或照片页
        if (regions.isEmpty() || total > 0.03 * n) return null
        return FingerRemoval.Result(w, h, regions)
    }

    /** 各处的纸面亮度：大窗口取中位数，小块深色不影响。 */
    private fun background(luma: IntArray, w: Int, h: Int): (Int, Int) -> Int {
        val step = 16
        val gw = (w - 1) / step + 1
        val gh = (h - 1) / step + 1
        val reach = 80
        val values = IntArray(gw * gh) { k ->
            val cx = k % gw * step + step / 2
            val cy = k / gw * step + step / 2
            val hist = IntArray(256)
            var n = 0
            for (y in max(0, cy - reach) until min(h, cy + reach) step 5) for (x in max(0, cx - reach) until min(w, cx + reach) step 5) {
                hist[luma[y * w + x]]++
                n++
            }
            var v = 255
            var left = n * 2 / 5
            while (v > 0) {
                left -= hist[v]
                if (left <= 0) break
                v--
            }
            v
        }
        return { x, y -> values[y / step * gw + x / step] }
    }
}
