package app.bookscanner.processing

import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint
import app.bookscanner.backend.PaperWarp

/** Optional tail of a corrections.txt record. Storage owns the first three
 * fields. Use lossless, locale-independent decimals in upright split coordinates.
 */
object SavedFrameFields {
    fun encode(frame: PaperFrame): List<String> = listOf(
        frame.tl.x, frame.tl.y, frame.tr.x, frame.tr.y,
        frame.br.x, frame.br.y, frame.bl.x, frame.bl.y,
        frame.topBow, frame.bottomBow
    ).map { it.toString() }

    /** Never substitute full-page bounds for missing, invalid or folded geometry. */
    fun decode(fields: List<String>): PaperFrame? {
        if (fields.size != 10) return null
        val values = fields.map { it.toDoubleOrNull()?.takeIf { n -> n.isFinite() } ?: return null }
        fun point(i: Int) = PaperPoint(values[i], values[i + 1])
        return try {
            val frame = PaperFrame(point(0), point(2), point(4), point(6), values[8], values[9])
            PaperWarp(frame)
            frame
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
