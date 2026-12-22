package app.bookscanner.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.bookscanner.backend.FingerRemoval
import java.io.File
import kotlin.math.max

/**
 * 去除按书的手指（V-04）的图片读写部分。检测在 [FingerRemoval]（纯逻辑）；这里负责解码、按检测结果在原尺寸页面上盖纸色。
 * 全部在后台线程调用。
 */
object PageFingers {

    /** 一次检测：result 为分析图上的手指区域，preview 为去除后的小图（界面显示后由调用方回收）。 */
    class Plan(val result: FingerRemoval.Result, val width: Int, val height: Int, val preview: Bitmap?) {
        val count: Int get() = result.regions.size
    }

    /** 读取页面并找按书的手指。没有或没把握时返回 null（不改动页面）。 */
    fun plan(page: File, previewEdge: Int = 900): Plan? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.absolutePath, bounds)
        val fw = bounds.outWidth
        val fh = bounds.outHeight
        if (fw <= 0 || fh <= 0) return null
        var sample = 1
        while (max(fw, fh) / (sample * 2) >= FingerRemoval.SIZE) sample *= 2
        val decoded = BitmapFactory.decodeFile(page.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val (w, h) = FingerRemoval.analysisSize(fw, fh)
        val small = if (w == decoded.width && h == decoded.height) decoded else Bitmap.createScaledBitmap(decoded, w, h, true)
        if (small !== decoded) decoded.recycle()
        try {
            val argb = IntArray(w * h)
            small.getPixels(argb, 0, w, 0, 0, w, h)
            val result = FingerRemoval.detect(argb, w, h) ?: return null
            val preview = try {
                result.fillAll(argb, w, h)
                val shown = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
                val s = minOf(1.0, previewEdge.toDouble() / max(w, h))
                if (s >= 1.0) shown else Bitmap.createScaledBitmap(shown, max(1, (w * s).toInt()), max(1, (h * s).toInt()), true)
                    .also { shown.recycle() }
            } catch (_: OutOfMemoryError) {
                null
            }
            return Plan(result, fw, fh, preview)
        } finally {
            small.recycle()
        }
    }

    /** 在可写的原尺寸页面上就地盖掉 [res] 的区域。 */
    internal fun fill(out: Bitmap, res: FingerRemoval.Result) {
        for (r in res.regions) {
            val b = res.bounds(r, out.width, out.height)
            val bw = b[2] - b[0]
            val bh = b[3] - b[1]
            if (bw <= 0 || bh <= 0) continue
            val block = IntArray(bw * bh)
            out.getPixels(block, 0, bw, b[0], b[1], bw, bh)
            res.fill(r, block, b[0], b[1], bw, bh, out.width, out.height)
            out.setPixels(block, 0, bw, b[0], b[1], bw, bh)
        }
    }

    /** 读整页原尺寸并盖掉手指。内存不足或页面尺寸已变时返回 null。 */
    fun render(page: File, plan: Plan): Bitmap? {
        val src = try {
            BitmapFactory.decodeFile(page.absolutePath, BitmapFactory.Options().apply { inMutable = true }) ?: return null
        } catch (_: OutOfMemoryError) {
            return null
        }
        if (src.width != plan.width || src.height != plan.height) {
            src.recycle()
            return null
        }
        val out: Bitmap
        if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) {
            out = src
        } else {
            val copy: Bitmap? = try {
                src.copy(Bitmap.Config.ARGB_8888, true)
            } catch (_: OutOfMemoryError) {
                null
            }
            src.recycle()
            out = copy ?: return null
        }
        return try {
            val res = plan.result
            fill(out, res)
            out
        } catch (_: OutOfMemoryError) {
            out.recycle()
            null
        }
    }
}
