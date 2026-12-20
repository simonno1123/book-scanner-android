package app.bookscanner.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.bookscanner.backend.TextDewarp
import app.bookscanner.backend.TextStraighten
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 弯曲文字行逐行拉直（V-13b）的图片读写部分。估计在 [TextDewarp]（纯逻辑）；这里负责解码、按位移场重排像素、填纸色。
 * 全部在后台线程调用。
 */
object PageDewarp {

    /** 一次估计：model 为位移场，preview 为拉直后的小图（界面显示后由调用方回收）。 */
    class Plan(val model: TextDewarp.Model, val width: Int, val height: Int, val paper: Int, val preview: Bitmap?)

    /** 读取页面并估计文字行弯曲。没把握或不需要时返回 null（不改动页面）。 */
    fun plan(page: File, previewEdge: Int = 900): Plan? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.absolutePath, bounds)
        val fw = bounds.outWidth
        val fh = bounds.outHeight
        if (fw <= 0 || fh <= 0) return null
        var sample = 1
        while (max(fw, fh) / (sample * 2) >= TextDewarp.SIZE) sample *= 2
        val decoded = BitmapFactory.decodeFile(page.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val (w, h) = TextDewarp.analysisSize(decoded.width, decoded.height)
        val small = if (w == decoded.width && h == decoded.height) decoded else Bitmap.createScaledBitmap(decoded, w, h, true)
        if (small !== decoded) decoded.recycle()
        try {
            val argb = IntArray(w * h)
            small.getPixels(argb, 0, w, 0, 0, w, h)
            val luma = IntArray(w * h) { i ->
                val p = argb[i]
                (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8
            }
            val model = TextDewarp.estimate(luma, w, h) ?: return null
            val paper = TextStraighten.paperColor(argb, w, h)
            val preview = try {
                val s = minOf(1.0, previewEdge.toDouble() / max(w, h))
                val pw = max(1, (w * s).toInt())
                val ph = max(1, (h * s).toInt())
                val src = if (pw == w && ph == h) small else Bitmap.createScaledBitmap(small, pw, ph, true)
                try {
                    remap(src, model, paper)
                } finally {
                    if (src !== small) src.recycle()
                }
            } catch (_: OutOfMemoryError) {
                null
            }
            return Plan(model, fw, fh, paper, preview)
        } finally {
            small.recycle()
        }
    }

    /** 读整页原尺寸并拉直。内存不足或页面尺寸已变时返回 null。 */
    fun render(page: File, plan: Plan): Bitmap? {
        val src = try {
            BitmapFactory.decodeFile(page.absolutePath) ?: return null
        } catch (_: OutOfMemoryError) {
            return null
        }
        return try {
            if (src.width != plan.width || src.height != plan.height) null else remap(src, plan.model, plan.paper)
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            src.recycle()
        }
    }

    /**
     * 成品 (x, y) 取原图 (x, y + d(x, y))，上下两行线性插值，超出原图处填纸色。
     * 分段处理（每段 64 行），只取这段需要的原图行，避免整页像素数组占内存。
     */
    private fun remap(src: Bitmap, model: TextDewarp.Model, paper: Int): Bitmap {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val reach = ceil(model.maxShift(w, h)).toInt() + 2
        val band = 64
        val dst = IntArray(w * band)
        var y0 = 0
        while (y0 < h) {
            val y1 = min(h, y0 + band)
            val s0 = max(0, y0 - reach)
            val s1 = min(h, y1 + reach)
            val buf = IntArray(w * (s1 - s0))
            src.getPixels(buf, 0, w, 0, s0, w, s1 - s0)
            for (y in y0 until y1) {
                val k = model.row(y.toDouble(), w, h)
                val base = (y - y0) * w
                for (x in 0 until w) {
                    val sy = y + TextDewarp.Model.eval(k, x.toDouble(), w)
                    val iy = floor(sy).toInt()
                    val f = sy - iy
                    dst[base + x] = when {
                        iy < s0 || iy >= s1 -> paper
                        iy + 1 >= s1 -> if (f < 1e-6) buf[(iy - s0) * w + x] else paper
                        else -> blend(buf[(iy - s0) * w + x], buf[(iy + 1 - s0) * w + x], f)
                    }
                }
            }
            out.setPixels(dst, 0, w, 0, y0, w, y1 - y0)
            y0 = y1
        }
        return out
    }

    private fun blend(a: Int, b: Int, f: Double): Int {
        val g = (f * 256).toInt().coerceIn(0, 256)
        val ig = 256 - g
        val r = (((a ushr 16) and 255) * ig + ((b ushr 16) and 255) * g) shr 8
        val gg = (((a ushr 8) and 255) * ig + ((b ushr 8) and 255) * g) shr 8
        val bb = ((a and 255) * ig + (b and 255) * g) shr 8
        return (0xFF shl 24) or (r shl 16) or (gg shl 8) or bb
    }
}
