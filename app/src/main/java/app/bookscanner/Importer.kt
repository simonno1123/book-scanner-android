package app.bookscanner

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 导入相册图片与 PDF（V-14）。每张图片 / 每个 PDF 页面转成正向位图交给 [onPage]，
 * 由调用方按拍摄同样的流程排队处理。全部在本机完成。
 */
object Importer {

    /** 导入时位图长边上限：与相机原图同一量级，避免超大图片占满内存。 */
    const val MAX_EDGE = 4000

    /** PDF 页面渲染的长边像素。 */
    const val PDF_EDGE = 2400

    /** 返回导入的页数。onPage 负责回收位图。 */
    fun importUri(resolver: ContentResolver, uri: Uri, onPage: (Bitmap) -> Unit): Int {
        val type = resolver.getType(uri).orEmpty()
        return if (type == "application/pdf" || uri.toString().endsWith(".pdf", ignoreCase = true)) {
            importPdf(resolver, uri, onPage)
        } else {
            onPage(decodeImage(resolver, uri))
            1
        }
    }

    fun decodeImage(resolver: ContentResolver, uri: Uri): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法读取图片" }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_EDGE) }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("无法解码图片")
        val degrees = runCatching {
            resolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        }.getOrDefault(0)
        val scaled = fit(decoded, MAX_EDGE)
        if (degrees % 360 == 0) return scaled
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, m, true)
        if (rotated !== scaled) scaled.recycle()
        return rotated
    }

    private fun importPdf(resolver: ContentResolver, uri: Uri, onPage: (Bitmap) -> Unit): Int {
        val fd = resolver.openFileDescriptor(uri, "r") ?: error("无法打开 PDF")
        return fd.use {
            val renderer = try {
                PdfRenderer(it)
            } catch (e: SecurityException) {
                throw IllegalStateException("PDF 有密码保护，无法导入", e)
            }
            renderer.use { r ->
                for (i in 0 until r.pageCount) {
                    r.openPage(i).use { page ->
                        val (w, h) = renderSize(page.width, page.height, PDF_EDGE)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        onPage(bmp)
                    }
                }
                r.pageCount
            }
        }
    }

    private fun fit(src: Bitmap, maxEdge: Int): Bitmap {
        val long = max(src.width, src.height)
        if (long <= maxEdge) return src
        val s = maxEdge.toFloat() / long
        val out = Bitmap.createScaledBitmap(src, max(1, (src.width * s).roundToInt()), max(1, (src.height * s).roundToInt()), true)
        if (out !== src) src.recycle()
        return out
    }

    /** 2 的幂次降采样：解码后长边不小于 maxEdge（再精确缩放），也不至于过大。 */
    fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var s = 1
        while (max(width, height) / (s * 2) >= maxEdge) s *= 2
        return s
    }

    /** PDF 页面（单位 pt）按长边 edge 像素渲染的尺寸，保持比例，至少 1 像素。 */
    fun renderSize(widthPt: Int, heightPt: Int, edge: Int): Pair<Int, Int> {
        require(widthPt > 0 && heightPt > 0)
        val s = edge.toDouble() / max(widthPt, heightPt)
        return max(1, (widthPt * s).roundToInt()) to max(1, (heightPt * s).roundToInt())
    }
}
