package app.bookscanner.processing

import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint
import app.bookscanner.backend.PaperWarp

/** Optional tail of a corrections.txt record. Storage owns the first three
 * fields. Use lossless, locale-independent decimals in upright split coordinates.
 */
object SavedFrameFields {
    /** 基本十列；有书脊下沉（V-03b）时再加三列：droopStart topDroop bottomDroop。 */
    const val BASIC = 10
    const val WITH_DROOP = 13

    fun encode(frame: PaperFrame): List<String> = (listOf(
        frame.tl.x, frame.tl.y, frame.tr.x, frame.tr.y,
        frame.br.x, frame.br.y, frame.bl.x, frame.bl.y,
        frame.topBow, frame.bottomBow
    ) + if (frame.droopStart == 0.0) emptyList() else listOf(frame.droopStart, frame.topDroop, frame.bottomDroop))
        .map { it.toString() }

    /** Never substitute full-page bounds for missing, invalid or folded geometry. */
    fun decode(fields: List<String>): PaperFrame? {
        if (fields.size != BASIC && fields.size != WITH_DROOP) return null
        val values = fields.map { it.toDoubleOrNull()?.takeIf { n -> n.isFinite() } ?: return null }
        fun point(i: Int) = PaperPoint(values[i], values[i + 1])
        fun extra(i: Int) = if (values.size == WITH_DROOP) values[i] else 0.0
        return try {
            val frame = PaperFrame(point(0), point(2), point(4), point(6), values[8], values[9],
                extra(10), extra(11), extra(12))
            PaperWarp(frame)
            frame
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
