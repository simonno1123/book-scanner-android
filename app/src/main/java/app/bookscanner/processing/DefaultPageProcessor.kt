package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.backend.PageRegion
import app.bookscanner.backend.SplitPlanner
import kotlin.math.max
import kotlin.math.roundToInt

/** 分页 → 原始画质检测 → 可选裁边和增强 → 限制长边。 */
class DefaultPageProcessor : PageProcessor {

    override fun process(photo: Bitmap, options: ProcessOptions): List<Bitmap> =
        scan(photo, options).map { it.bitmap }

    internal fun scan(photo: Bitmap, options: ProcessOptions): List<ScannedPage> {
        if (options.autoCrop) return scanBook(photo, options)
        val regions = options.pageRegions(photo.width, photo.height)
        val done = mutableListOf<ScannedPage>()
        try {
            for (region in regions) {
                val part = if (regions.size == 1) photo else Bitmap.createBitmap(
                    photo, region.left, region.top,
                    region.right - region.left, region.bottom - region.top
                )
                var owned = part
                try {
                    val seamLeft = if (regions.size == 2) region.left > 0 else null
                    val scanned = scanPage(part, options, seamLeft)
                    owned = scanned.bitmap
                    if (part !== photo && part !== owned) part.recycle()
                    val result = try {
                        scanned.copy(bitmap = limitSize(owned, options.maxEdge))
                    } catch (_: OutOfMemoryError) {
                        scanned.copy(quality = PageOutcome.Review("内存不足，未缩小页面"))
                    }
                    done += result
                    if (result.bitmap !== owned && owned !== photo) owned.recycle()
                } catch (error: Throwable) {
                    if (owned !== photo) owned.recycle()
                    throw error
                }
            }
            return done
        } catch (error: Throwable) {
            done.forEach { if (it.bitmap !== photo) it.bitmap.recycle() }
            throw error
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
