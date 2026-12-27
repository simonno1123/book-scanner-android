package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.backend.BorderTidy
import app.bookscanner.backend.FingerRemoval
import app.bookscanner.backend.PageFinish
import app.bookscanner.backend.PageLight
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** V-20/21：展平、裁齐页边、去掉按书的手指和页边杂物的图片读写部分。后台线程调用。 */
internal object PageFinisher {
    private const val STRIP = 32
    /** 偏淡文字超过这个比例就提示核对。 */
    private const val FAINT = 0.12

    /**
     * 返回处理好的页：可能是新图（[page] 已回收），也可能就是 [page]。
     * 哪一步没把握或内存不足就跳过哪一步，不会因此丢页。[page] 须可写。
     */
    fun apply(page: Bitmap, side: PageFinish.Side, whiten: Boolean, cut: Boolean = false, onFaint: () -> Unit = {}): Bitmap {
        val flat = attempt { flatten(page, side) }
        val out = flat ?: page
        if (flat != null) page.recycle()
        attempt { clean(out) { argb, w, h, print -> FingerRemoval.detect(argb, w, h, print) } }
        // 只有裁齐过的页，页边的杂色才能确定不是版面内容
        if (flat != null) attempt { clean(out) { argb, w, h, print -> BorderTidy.detect(argb, w, h, print, inner(side), cut) } }
        if (flat != null && whiten) attempt { if (even(out) > FAINT) onFaint() }
        return out
    }

    private fun inner(side: PageFinish.Side) = when (side) {
        PageFinish.Side.LEFT_PAGE -> FingerRemoval.Side.RIGHT
        PageFinish.Side.RIGHT_PAGE -> FingerRemoval.Side.LEFT
        else -> null
    }

    /** V-22：去掉底色偏色，以及页边由手指、书脊和书页起伏造成的阴影。 */
    private fun even(page: Bitmap): Double {
        val (view, print) = look(page, 7)
        val light = PageLight.estimate(view.argb, view.w, view.h, print, view.luma, view.lw, view.lh,
            PageFinish.print(view.luma, view.lw, view.lh, view.w, view.h)) ?: return 0.0
        val w = page.width
        sharpen(page)
        val rows = IntArray(w * STRIP)
        var y = 0
        while (y < page.height) {
            val n = min(STRIP, page.height - y)
            page.getPixels(rows, 0, w, 0, y, w, n)
            light.apply(rows, w, n, y, page.height)
            page.setPixels(rows, 0, w, 0, y, w, n)
            y += n
        }
        return light.faint
    }

    private inline fun <T> attempt(step: () -> T): T? = try {
        step()
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: RuntimeException) {
        null
    }

    /** 反锐化掩模：补回两次重新采样损失的笔画清晰度。只按亮度调整，不产生彩边。 */
    private fun sharpen(page: Bitmap) {
        val w = page.width
        val h = page.height
        val r = 2
        val rows = IntArray(w * (STRIP + 2 * r))
        val light = IntArray(rows.size)
        val sums = IntArray(w)
        val out = IntArray(w * STRIP)
        // 上一条写回后原像素已变，先留下交界处的原始行
        var kept = IntArray(0)
        var y = 0
        while (y < h) {
            val n = min(STRIP, h - y)
            val top = max(0, y - r)
            val end = min(h, y + n + r)
            page.getPixels(rows, 0, w, 0, top, w, end - top)
            kept.copyInto(rows)
            for (i in 0 until (end - top) * w) light[i] = FingerRemoval.luma(rows[i])
            val next = if (y + n < h) rows.copyOfRange((y + n - r - top) * w, (y + n - top) * w) else kept
            for (j in 0 until n) {
                val a = max(top, y + j - r) - top
                val b = min(end - 1, y + j + r) - top
                sums.fill(0)
                for (k in a..b) for (x in 0 until w) sums[x] += light[k * w + x]
                var s = 0
                for (x in 0 until min(r, w)) s += sums[x]
                for (x in 0 until w) {
                    if (x + r < w) s += sums[x + r]
                    if (x - r - 1 >= 0) s -= sums[x - r - 1]
                    val count = (min(w - 1, x + r) - max(0, x - r) + 1) * (b - a + 1)
                    val i = (y + j - top) * w + x
                    val d = (light[i] - s / count) * 5 / 4
                    val p = rows[i]
                    out[j * w + x] = (255 shl 24) or ((((p ushr 16) and 255) + d).coerceIn(0, 255) shl 16) or
                        ((((p ushr 8) and 255) + d).coerceIn(0, 255) shl 8) or ((p and 255) + d).coerceIn(0, 255)
                }
            }
            page.setPixels(out, 0, w, 0, y, w, n)
            kept = next
            y += n
        }
    }

    private class View(
        val argb: IntArray, val w: Int, val h: Int,
        /** 较大的灰度图：细字缩得太小会显得比实际淡。 */
        val luma: IntArray, val lw: Int, val lh: Int
    )

    /** 分析用小图，以及同样大小的文字区域图。 */
    private fun look(page: Bitmap, dark: Int = 14): Pair<View, IntArray> {
        val small = scaled(page)
        val sw = small.width
        val sh = small.height
        val (aw, ah) = FingerRemoval.analysisSize(sw, sh)
        val argb = IntArray(sw * sh)
        val view = IntArray(aw * ah)
        try {
            small.getPixels(argb, 0, sw, 0, 0, sw, sh)
            val tiny = if (aw == sw && ah == sh) small else Bitmap.createScaledBitmap(small, aw, ah, true)
            tiny.getPixels(view, 0, aw, 0, 0, aw, ah)
            if (tiny !== small) tiny.recycle()
        } finally {
            if (small !== page) small.recycle()
        }
        for (i in argb.indices) argb[i] = FingerRemoval.luma(argb[i])
        return View(view, aw, ah, argb, sw, sh) to PageFinish.print(argb, sw, sh, aw, ah, dark)
    }

    private fun clean(page: Bitmap, detect: (IntArray, Int, Int, IntArray) -> FingerRemoval.Result?) {
        val (view, print) = look(page)
        PageFingers.fill(page, detect(view.argb, view.w, view.h, print) ?: return)
    }

    private fun flatten(page: Bitmap, side: PageFinish.Side): Bitmap? {
        val plan = estimate(page, side) ?: return null
        val w = page.width
        val h = page.height
        val x0 = (plan.left * w).roundToInt()
        val y0 = (plan.top * h).roundToInt()
        val ow = w - x0 - (plan.right * w).roundToInt()
        val oh = h - y0 - (plan.bottom * h).roundToInt()
        if (ow < 2 || oh < 2) return null
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        try {
            val mapX = FloatArray(STRIP * oh)
            val mapY = FloatArray(STRIP * oh)
            val target = IntArray(STRIP * oh)
            val at = DoubleArray(2)
            var source = IntArray(0)
            var x = 0
            while (x < ow) {
                val n = min(STRIP, ow - x)
                var lo = Float.MAX_VALUE
                var hi = 0f
                for (y in 0 until oh) for (i in 0 until n) {
                    plan.source((x0 + x + i + 0.5) / w, (y0 + y + 0.5) / h, at)
                    val sx = (at[0] * w - 0.5).coerceIn(0.0, w - 1.0).toFloat()
                    mapX[y * STRIP + i] = sx
                    mapY[y * STRIP + i] = (at[1] * h - 0.5).coerceIn(0.0, h - 1.0).toFloat()
                    if (sx < lo) lo = sx
                    if (sx > hi) hi = sx
                }
                val left = max(0, floor(lo).toInt() - 1)
                val wide = min(w - 1, ceil(hi).toInt() + 2) - left + 1
                if (source.size < wide * h) source = IntArray(wide * h)
                page.getPixels(source, 0, wide, left, 0, wide, h)
                for (y in 0 until oh) for (i in 0 until n) {
                    val k = y * STRIP + i
                    target[k] = sample(source, wide, h, mapX[k] - left, mapY[k])
                }
                out.setPixels(target, 0, STRIP, x, 0, n, oh)
                x += n
            }
            return out
        } catch (error: Throwable) {
            out.recycle()
            throw error
        }
    }

    /** 逐级减半再缩到分析高度，避免一次缩太多产生锯齿。可能就是 [page] 本身。 */
    private fun scaled(page: Bitmap): Bitmap {
        var small = page
        fun shrink(w: Int, h: Int) {
            val next = Bitmap.createScaledBitmap(small, w, h, true)
            if (small !== page && small !== next) small.recycle()
            small = next
        }
        while (small.height >= 2 * PageFinish.EDGE) shrink(max(1, small.width / 2), small.height / 2)
        if (small.height > PageFinish.EDGE) {
            shrink(max(1, (small.width.toDouble() * PageFinish.EDGE / small.height).roundToInt()), PageFinish.EDGE)
        }
        return small
    }

    private fun estimate(page: Bitmap, side: PageFinish.Side): PageFinish.Plan? {
        val small = scaled(page)
        try {
            val w = small.width
            val h = small.height
            val argb = IntArray(w * h)
            small.getPixels(argb, 0, w, 0, 0, w, h)
            return PageFinish.plan(argb, w, h, side)
        } finally {
            if (small !== page) small.recycle()
        }
    }

    /** 三次插值（Catmull-Rom），比线性插值更能保持笔画清晰。横向没有挪动时只算竖向。 */
    private fun sample(a: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val i = x.toInt()
        val j = y.toInt()
        val fx = x - i
        val fy = y - j
        if (fx < 0.004f) return column(a, w, h, min(i, w - 1), j, fy)
        val p = column(a, w, h, max(0, i - 1), j, fy)
        val q = column(a, w, h, min(i, w - 1), j, fy)
        val r = column(a, w, h, min(i + 1, w - 1), j, fy)
        val s = column(a, w, h, min(i + 2, w - 1), j, fy)
        return blend(p, q, r, s, fx)
    }

    private fun column(a: IntArray, w: Int, h: Int, x: Int, j: Int, f: Float): Int {
        if (f < 0.004f) return a[j * w + x]
        return blend(a[max(0, j - 1) * w + x], a[j * w + x], a[min(h - 1, j + 1) * w + x], a[min(h - 1, j + 2) * w + x], f)
    }

    private fun blend(p: Int, q: Int, r: Int, s: Int, t: Float): Int {
        val a = ((-0.5f * t + 1f) * t - 0.5f) * t
        val b = (1.5f * t - 2.5f) * t * t + 1f
        val c = ((-1.5f * t + 2f) * t + 0.5f) * t
        val d = (0.5f * t - 0.5f) * t * t
        var out = 255 shl 24
        var k = 16
        while (k >= 0) {
            val v = a * (p ushr k and 255) + b * (q ushr k and 255) + c * (r ushr k and 255) + d * (s ushr k and 255)
            out = out or ((v + 0.5f).toInt().coerceIn(0, 255) shl k)
            k -= 8
        }
        return out
    }
}
