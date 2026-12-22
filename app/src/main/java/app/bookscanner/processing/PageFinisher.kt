package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.backend.PageFinish
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** V-20：[PageFinish] 的图片读写部分。后台线程调用。 */
internal object PageFinisher {
    private const val STRIP = 32

    /** 展平并裁到纸面。返回新图，或没把握、内存不足时返回 null（[page] 不变，仍归调用方）。 */
    fun apply(page: Bitmap): Bitmap? {
        val plan = try {
            estimate(page)
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        val w = page.width
        val h = page.height
        val x0 = (plan.left * w).roundToInt()
        val y0 = (plan.top * h).roundToInt()
        val ow = w - x0 - (plan.right * w).roundToInt()
        val oh = h - y0 - (plan.bottom * h).roundToInt()
        if (ow < 2 || oh < 2) return null
        val out = try {
            Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        try {
            val source = IntArray(STRIP * h)
            val target = IntArray(STRIP * oh)
            var x = 0
            while (x < ow) {
                val n = min(STRIP, ow - x)
                page.getPixels(source, 0, STRIP, x0 + x, 0, n, h)
                for (i in 0 until n) {
                    val u = (x0 + x + i + 0.5) / w
                    for (y in 0 until oh) {
                        val v = (y0 + y + 0.5) / h
                        target[y * STRIP + i] = sample(source, i, h, y0 + y + plan.at(u, v) * h)
                    }
                }
                out.setPixels(target, 0, STRIP, x, 0, n, oh)
                x += n
            }
            return out
        } catch (_: OutOfMemoryError) {
            out.recycle()
            return null
        } catch (error: Throwable) {
            out.recycle()
            throw error
        }
    }

    private fun estimate(page: Bitmap): PageFinish.Plan? {
        // 逐级减半再缩放，避免一次缩太多产生锯齿
        var small = page
        try {
            while (small.height >= 2 * PageFinish.EDGE) small = shrink(page, small, small.width / 2, small.height / 2)
            if (small.height > PageFinish.EDGE) {
                val w = (small.width.toDouble() * PageFinish.EDGE / small.height).roundToInt()
                small = shrink(page, small, max(1, w), PageFinish.EDGE)
            }
            val w = small.width
            val h = small.height
            val argb = IntArray(w * h)
            small.getPixels(argb, 0, w, 0, 0, w, h)
            return PageFinish.plan(argb, w, h)
        } finally {
            if (small !== page) small.recycle()
        }
    }

    private fun shrink(page: Bitmap, from: Bitmap, w: Int, h: Int): Bitmap {
        val next = Bitmap.createScaledBitmap(from, w, h, true)
        if (from !== page && from !== next) from.recycle()
        return next
    }

    /** 竖直方向四点三次插值（Catmull-Rom），比线性插值更能保持笔画清晰。 */
    internal fun sample(column: IntArray, i: Int, h: Int, y: Double): Int {
        val c = y.coerceIn(0.0, h - 1.0)
        val k = min(c.toInt(), h - 1)
        val t = c - k
        if (t < 1e-3) return column[k * STRIP + i]
        val a = column[max(0, k - 1) * STRIP + i]
        val b = column[k * STRIP + i]
        val d = column[min(h - 1, k + 1) * STRIP + i]
        val e = column[min(h - 1, k + 2) * STRIP + i]
        val wa = ((-0.5 * t + 1.0) * t - 0.5) * t
        val wb = (1.5 * t - 2.5) * t * t + 1
        val wd = ((-1.5 * t + 2.0) * t + 0.5) * t
        val we = (0.5 * t - 0.5) * t * t
        var out = 255 shl 24
        var s = 16
        while (s >= 0) {
            val v = wa * (a ushr s and 255) + wb * (b ushr s and 255) + wd * (d ushr s and 255) + we * (e ushr s and 255)
            out = out or (v.roundToInt().coerceIn(0, 255) shl s)
            s -= 8
        }
        return out
    }
}
