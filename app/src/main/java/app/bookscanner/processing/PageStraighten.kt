package app.bookscanner.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import app.bookscanner.backend.OcrLine
import app.bookscanner.backend.TextStraighten
import java.io.File
import kotlin.math.max

/**
 * 文字行拉直（V-13）的图片读写部分。估计在 [TextStraighten]（纯逻辑）；这里负责解码、旋转、填纸色。
 * 全部在后台线程调用。
 */
object PageStraighten {

    /** 一次估计：angle 为倾斜角（度），preview 为拉直后的小图（界面显示后由调用方回收）。 */
    class Plan(val angle: Double, val width: Int, val height: Int, val paper: Int, val preview: Bitmap?)

    /**
     * 读取页面并估计倾斜。没把握或不需要拉直时返回 null（不改动页面）。
     * @param lines 已保存的识别行（页面像素坐标），没有时为 null
     */
    fun plan(page: File, lines: List<OcrLine>?, previewEdge: Int = 900): Plan? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.absolutePath, bounds)
        val fw = bounds.outWidth
        val fh = bounds.outHeight
        if (fw <= 0 || fh <= 0) return null
        var sample = 1
        while (max(fw, fh) / (sample * 2) >= TextStraighten.SIZE) sample *= 2
        val decoded = BitmapFactory.decodeFile(page.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val (w, h) = TextStraighten.analysisSize(decoded.width, decoded.height)
        val small = if (w == decoded.width && h == decoded.height) decoded else Bitmap.createScaledBitmap(decoded, w, h, true)
        if (small !== decoded) decoded.recycle()
        try {
            val argb = IntArray(w * h)
            small.getPixels(argb, 0, w, 0, 0, w, h)
            val luma = IntArray(w * h) { i ->
                val p = argb[i]
                (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8
            }
            val angle = TextStraighten.estimate(luma, w, h, lines, w.toDouble() / fw) ?: return null
            val paper = TextStraighten.paperColor(argb, w, h)
            val preview = try {
                val s = minOf(1.0, previewEdge.toDouble() / max(w, h))
                val pw = max(1, (w * s).toInt())
                val ph = max(1, (h * s).toInt())
                val src = if (pw == w && ph == h) small else Bitmap.createScaledBitmap(small, pw, ph, true)
                try {
                    rotate(src, angle, paper)
                } finally {
                    if (src !== small) src.recycle()
                }
            } catch (_: OutOfMemoryError) {
                null
            }
            return Plan(angle, fw, fh, paper, preview)
        } finally {
            small.recycle()
        }
    }

    /** 读整页原尺寸并拉直。内存不足时返回 null。 */
    fun render(page: File, plan: Plan): Bitmap? {
        val src = try {
            BitmapFactory.decodeFile(page.absolutePath) ?: return null
        } catch (_: OutOfMemoryError) {
            return null
        }
        return try {
            if (src.width != plan.width || src.height != plan.height) null else rotate(src, plan.angle, plan.paper)
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            src.recycle()
        }
    }

    /** 按 -angle 绕中心旋转，尺寸不变，转出的四角填纸色（与 [TextStraighten.mapPoint] 一致）。 */
    private fun rotate(src: Bitmap, angle: Double, paper: Int): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(paper)
        canvas.rotate((-angle).toFloat(), src.width / 2f, src.height / 2f)
        canvas.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }
}
