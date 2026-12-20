package app.bookscanner.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import app.bookscanner.backend.InkRemoval
import java.io.File
import kotlin.math.max

/**
 * 去除彩色手写笔迹（V-07）的图片读写部分。检测在 [InkRemoval]（纯逻辑）；这里负责解码、生成预览、在原尺寸页面上盖纸色。
 * 全部在后台线程调用。
 */
object PageInk {

    /** 一次检测：result 为分析图上的笔迹范围，preview 为去除后的小图并框出每处去除的位置（界面显示后由调用方回收）。 */
    class Plan(val result: InkRemoval.Result, val width: Int, val height: Int, val preview: Bitmap?) {
        val count: Int get() = result.marks.size
        val seals: Int get() = result.seals
    }

    /** 读取页面并找彩色手写笔迹。没有或没把握时返回 null（不改动页面）。 */
    fun plan(page: File, previewEdge: Int = 1000): Plan? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.absolutePath, bounds)
        val fw = bounds.outWidth
        val fh = bounds.outHeight
        if (fw <= 0 || fh <= 0) return null
        var sample = 1
        while (max(fw, fh) / (sample * 2) >= InkRemoval.SIZE) sample *= 2
        val decoded = BitmapFactory.decodeFile(page.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val (w, h) = InkRemoval.analysisSize(fw, fh)
        val small = if (w == decoded.width && h == decoded.height) decoded else Bitmap.createScaledBitmap(decoded, w, h, true)
        if (small !== decoded) decoded.recycle()
        try {
            val argb = IntArray(w * h)
            small.getPixels(argb, 0, w, 0, 0, w, h)
            val result = InkRemoval.detect(argb, w, h) ?: return null
            val preview = try {
                result.fillAll(argb, w, h)
                val base = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
                val shown = base.copy(Bitmap.Config.ARGB_8888, true)
                base.recycle()
                // 框出每处去除的位置，方便看清有没有误删印刷的彩色字或图
                val paint = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = max(2f, max(w, h) / 400f)
                    color = 0xFFE91E63.toInt()
                    isAntiAlias = true
                }
                val canvas = Canvas(shown)
                val pad = paint.strokeWidth * 2
                for (m in result.marks) {
                    canvas.drawRect(m[0] - pad, m[1] - pad, m[2] + pad, m[3] + pad, paint)
                }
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

    /** 读整页原尺寸并盖掉笔迹。内存不足或页面尺寸已变时返回 null。 */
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
            for (m in res.marks) {
                val b = res.bounds(m, out.width, out.height)
                val bw = b[2] - b[0]
                val bh = b[3] - b[1]
                if (bw <= 0 || bh <= 0) continue
                val block = IntArray(bw * bh)
                out.getPixels(block, 0, bw, b[0], b[1], bw, bh)
                res.fill(block, b[0], b[1], bw, bh, out.width, out.height)
                out.setPixels(block, 0, bw, b[0], b[1], bw, bh)
            }
            out
        } catch (_: OutOfMemoryError) {
            out.recycle()
            null
        }
    }
}
