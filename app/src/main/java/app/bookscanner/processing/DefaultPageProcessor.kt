package app.bookscanner.processing

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.roundToInt

/** 默认处理：按需拆分左右页，再缩放到设定分辨率。不做裁边、矫正。 */
class DefaultPageProcessor : PageProcessor {

    override fun process(photo: Bitmap, options: ProcessOptions): List<Bitmap> {
        val parts = if (options.splitSpread) splitHalves(photo, options.splitAt, options.rightFirst) else listOf(photo)
        return parts.map { part ->
            val scaled = limitSize(part, options.maxEdge)
            if (scaled !== part && part !== photo) part.recycle()
            scaled
        }
    }

    private fun splitHalves(src: Bitmap, splitAt: Float, rightFirst: Boolean): List<Bitmap> {
        val half = if (splitAt == 0.5f || !splitAt.isFinite()) src.width / 2
            else (src.width * splitAt).toInt().coerceIn(1, src.width - 1)
        val left = Bitmap.createBitmap(src, 0, 0, half, src.height)
        val right = Bitmap.createBitmap(src, half, 0, src.width - half, src.height)
        return if (rightFirst) listOf(right, left) else listOf(left, right)
    }

    private fun limitSize(src: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = max(src.width, src.height)
        if (maxEdge <= 0 || longEdge <= maxEdge) return src
        val scale = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            src,
            max(1, (src.width * scale).roundToInt()),
            max(1, (src.height * scale).roundToInt()),
            true
        )
    }
}
