package app.bookscanner.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import app.bookscanner.CaptureGroups
import app.bookscanner.PageCorrections
import app.bookscanner.PageStore
import app.bookscanner.backend.PageRegion
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint
import java.io.File
import java.io.IOException

/** Bind the preview to one stored page BEFORE asking for confirmation. */
class OriginalCorrection private constructor(
    private val store: PageStore,
    private val page: File,
    private val group: CaptureGroups.Entry,
    private val original: PageStore.Original,
    private val saved: PageCorrections.Record? = null
) {
    companion object {
        fun open(store: PageStore, page: File): OriginalCorrection? = synchronized(store) {
            if (store.file(page.name) != page || store.isPending(page)) return null
            val group = store.groups()[page.name] ?: return null
            val source = store.originalOf(page) ?: return null
            if (source.captureId != group.captureId || source.revision != group.revision) return null
            OriginalCorrection(store, page, group, source)
        }

        /** C-10 supplies the persisted frame from the record read under this lock.
         * A corrected page has no original registered at its CURRENT revision.
         */
        fun openSaved(
            store: PageStore,
            page: File,
            expected: CaptureGroups.Entry,
            frameOf: (PageCorrections.Record) -> PaperFrame?
        ): Saved? = synchronized(store) {
            if (store.file(page.name) != page || store.isPending(page) ||
                store.indexOf(page) < 0 || store.groups()[page.name] != expected) return null
            val record = store.corrections()[page.name] ?: return null
            if (record.captureId != expected.captureId || record.fromRevision >= expected.revision) return null
            val original = store.original(record.captureId, record.fromRevision) ?: return null
            val slots = if (original.derived && original.options.splitSpread) 2 else 1
            if (expected.slot !in 1..slots) return null
            val frame = frameOf(record) ?: return null
            Saved(OriginalCorrection(store, page, expected, original, record), frame)
        }
    }

    /** Reapply only the confirmed warp and the requested tone. No automatic
     * crop, no reading the previous output. Caller scales as in C-08, then
     * checks isCurrent and the style job key under the store lock before saving.
     */
    class Saved internal constructor(
        private val binding: OriginalCorrection,
        private val frame: PaperFrame
    ) {
        val maxEdge: Int get() = binding.original.options.maxEdge
        fun render(mode: ScanMode, budgetBytes: Long): Bitmap? =
            binding.decode(frame, budgetBytes, mode)
        fun isCurrent(): Boolean = binding.isCurrent()
    }

    /** Check again under the store lock when committing. Never overwrite the original. */
    fun isCurrent(): Boolean = synchronized(store) {
        if (store.isPending(page) || store.groups()[page.name] != group) return false
        if (saved == null) return store.originalOf(page) == original
        store.indexOf(page) >= 0 && store.corrections()[page.name] == saved &&
            store.original(saved.captureId, saved.fromRevision) == original
    }

    /** Both operations decode the untrimmed split from the same original.
     * Off UI thread. Caller owns the result. Null means leave the current page alone.
     */
    fun suggestion(preview: Bitmap): PaperFrame? {
        if (!original.derived) return null
        val options = original.options
        if (options.autoCrop) {
            val detected = try {
                BookDetector.frames(preview,options).getOrNull(group.slot-1)
            } catch (_: Exception) { null } catch (_: LinkageError) { null }
            if (detected != null) return detected
        }
        if (!options.splitSpread) return PageImaging.inspect(preview).frame
        val left = (group.slot == 1) != options.rightFirst
        val x = options.splitAt.toDouble().coerceIn(0.1,0.9)
        val a = if (left) 0.0 else x
        val b = if (left) x else 1.0
        return PaperFrame(PaperPoint(a,0.0),PaperPoint(b,0.0),PaperPoint(b,1.0),PaperPoint(a,1.0))
    }

    fun preview(): Bitmap? = decode(null, 0L)

    fun render(confirmed: PaperFrame, budgetBytes: Long): Bitmap? = decode(confirmed, budgetBytes)

    @Suppress("DEPRECATION")
    private fun decode(
        confirmed: PaperFrame?,
        budgetBytes: Long,
        mode: ScanMode = original.options.scanMode
    ): Bitmap? {
        if (!isCurrent()) return null
        val result = try {
            val decoder = BitmapRegionDecoder.newInstance(original.file.path, false) ?: return null
            try {
                // Pre-IMG-01 saved corners were relative to a fixed half.
                val bounds = if (saved == null || saved.full) PageRegion(0,0,decoder.width,decoder.height)
                    else originalRegion(original.options, original.derived, group.slot,
                        decoder.width, decoder.height) ?: return null
                val w = bounds.right - bounds.left
                val h = bounds.bottom - bounds.top
                if (confirmed != null && 4L*w*h > budgetBytes) return null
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
                    renderBook(part,original.options.copy(scanMode=mode),listOf(confirmed)).single().bitmap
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
