package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * V-21：裁齐以后，把页边残留的一点桌面、封面、衣服和阴影换成纸色（纯逻辑）。
 * 只处理贴着页边、很小（≤1.5% 页面、伸进 ≤6%）且不含文字的块；细线（版面装饰线）和插图不动。
 */
object BorderTidy {
    fun detect(argb: IntArray, w: Int, h: Int, print: IntArray): FingerRemoval.Result? {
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
        for (grow in listOf(false, true)) for (across in listOf(true, false))
            odd = PageFinish.window(odd, w, h, 4, across, grow)
        for (across in listOf(true, false)) odd = PageFinish.window(odd, w, h, 7, across, true)
        for (i in 0 until n) if (print[i] != 0) odd[i] = false

        val e = 6
        val regions = ArrayList<FingerRemoval.Region>()
        var total = 0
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
            if (depth <= 0.06 * h && count <= 0.015 * n) {
                val kind = ByteArray(cw * ch)
                for (i in 0 until count) kind[(pixels[i] / w - top) * cw + pixels[i] % w - left] = 1
                val around = ArrayList<Int>()
                for (y in max(0, top - 8) until min(h, top + ch + 8)) for (x in max(0, left - 8) until min(w, left + cw + 8))
                    if (!odd[y * w + x] && print[y * w + x] == 0) around += argb[y * w + x]
                val fill = FingerRemoval.brightAverage(around)
                if (fill != null) {
                    total += count
                    regions += FingerRemoval.Region(left, top, cw, ch, kind, fill, side, count)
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
