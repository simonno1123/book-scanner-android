package app.bookscanner.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import app.bookscanner.CaptureGroups
import app.bookscanner.PageStore
import app.bookscanner.backend.PageRegion
import app.bookscanner.backend.PaperFrame
import java.io.File
import java.io.IOException

/** Bind the preview to one stored page BEFORE asking for confirmation. */
class OriginalCorrection private constructor(
    private val store: PageStore,
    private val page: File,
    private val group: CaptureGroups.Entry,
    private val original: PageStore.Original
) {
    companion object {
        fun open(store: PageStore, page: File): OriginalCorrection? = synchronized(store) {
            if (store.file(page.name) != page || store.isPending(page)) return null
            val group = store.groups()[page.name] ?: return null
            val source = store.originalOf(page) ?: return null
            if (source.captureId != group.captureId || source.revision != group.revision) return null
            OriginalCorrection(store, page, group, source)
        }
    }

    /** Check again under the store lock when committing. Never overwrite the original. */
    fun isCurrent(): Boolean = synchronized(store) {
        !store.isPending(page) && store.groups()[page.name] == group &&
            store.originalOf(page) == original
    }

    /** Both operations decode the untrimmed split from the same original.
     * Off UI thread. Caller owns the result. Null means leave the current page alone.
     */
    fun preview(): Bitmap? = decode(null, 0L)

    fun render(confirmed: PaperFrame, budgetBytes: Long): Bitmap? = decode(confirmed, budgetBytes)

    @Suppress("DEPRECATION")
    private fun decode(confirmed: PaperFrame?, budgetBytes: Long): Bitmap? {
        if (!isCurrent()) return null
        val result = try {
            val decoder = BitmapRegionDecoder.newInstance(original.file.path, false) ?: return null
            try {
                val bounds = originalRegion(original.options, original.derived, group.slot,
                    decoder.width, decoder.height) ?: return null
                val w = bounds.right - bounds.left
                val h = bounds.bottom - bounds.top
                if (confirmed != null && !canRender(w, h, budgetBytes)) return null
                val options = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    if (confirmed == null) {
                        while (maxOf(w, h) > 1600L * inSampleSize) inSampleSize *= 2
                    }
                }
                val part = decoder.decodeRegion(
                    Rect(bounds.left, bounds.top, bounds.right, bounds.bottom), options
                ) ?: return null
                if (confirmed == null) part else try {
                    if (part.width != w || part.height != h) return null
                    renderScan(part, confirmed, original.options.scanMode,
                        budgetBytes - part.allocationByteCount.toLong())
                } finally {
                    part.recycle()
                }
            } finally {
                decoder.recycle()
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        if (isCurrent()) return result
        result.recycle()
        return null
    }
}

internal fun originalRegion(
    options: ProcessOptions, derived: Boolean, slot: Int, width: Int, height: Int
): PageRegion? {
    if (width <= 0 || height <= 0 || slot !in 1..2) return null
    if (!derived) return if (slot == 1) PageRegion(0, 0, width, height) else null
    if (options.splitSpread && width < 2) return null
    return options.pageRegions(width, height).getOrNull(slot - 1)
}

// Decode one ARGB region plus the warp's source copy, worst case output and row.
internal fun canRender(w: Int, h: Int, bytes: Long): Boolean {
    val pixels = w.toLong() * h
    return w >= 2 && h >= 2 && pixels <= Int.MAX_VALUE / 4 &&
        bytes >= 12L * pixels + 4L * w
}
