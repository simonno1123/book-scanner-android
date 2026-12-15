package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.backend.PageRegion
import app.bookscanner.backend.SplitPlanner
import kotlin.math.max
import kotlin.math.roundToInt

/** 默认处理：按需拆分左右页，再缩放到设定分辨率。不做裁边、矫正。 */
class DefaultPageProcessor : PageProcessor {

    override fun process(photo: Bitmap, options: ProcessOptions): List<Bitmap> {
        val regions = options.pageRegions(photo.width, photo.height)
        return regions.map { region ->
            val part = if (regions.size == 1) photo else Bitmap.createBitmap(
                photo, region.left, region.top,
                region.right - region.left, region.bottom - region.top
            )
            val scaled = limitSize(part, options.maxEdge)
            if (scaled !== part && part !== photo) part.recycle()
            scaled
        }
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

/** Coordinates are in the upright photo, before any output downscaling. */
internal fun ProcessOptions.pageRegions(width: Int, height: Int): List<PageRegion> {
    // A stale or invalid preview position must not turn a spread into a single page.
    val seam = if (splitSpread) splitAt.takeIf { it > 0f && it < 1f } ?: 0.5f else null
    return SplitPlanner.plan(width, height, seam, rightFirst)
}
