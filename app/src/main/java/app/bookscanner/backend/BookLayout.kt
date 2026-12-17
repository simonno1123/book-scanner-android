package app.bookscanner.backend

import kotlin.math.abs

/** All coordinates refer to the entire upright photo, never a pre-split crop. */
object BookLayout {
    fun decode(out: FloatArray, spread: Boolean, split: Float, rightFirst: Boolean): List<PaperFrame> {
        if (out.size != 16 || out.any { !it.isFinite() || it !in 0f..1f }) return emptyList()
        if (abs(out.take(4).sum() - 1f) > 0.02f) return emptyList()
        if (if (spread) out[2] < 0.60f else out[1] < 0.60f) return emptyList()
        fun point(i: Int) = PaperPoint(out[i].toDouble(), out[i + 1].toDouble())
        val a = point(4)
        val b = point(6)
        val c = point(8)
        val d = point(10)
        return try {
            val book = PaperFrame(a, b, c, d)
            if (!spread) return listOf(book)
            // Only an explicitly moved guide overrides the model's fold.
            fun hinge(p: PaperPoint, q: PaperPoint, predicted: PaperPoint): PaperPoint {
                val manual = split != 0.5f && split in 0.1f.. 0.9f
                val x = if (manual) split.toDouble() else predicted.x
                val fraction = (x - p.x) / (q.x - p.x)
                require(fraction in 0.19.. 0.81)
                val y = p.y + fraction * (q.y - p.y)
                require(manual || abs(predicted.y - y) < 0.10)
                return if (manual) PaperPoint(x, y) else predicted
            }
            val t = hinge(a, b, point(12))
            val u = hinge(d, c, point(14))
            val pages = listOf(PaperFrame(a,t,u,d), PaperFrame(t,b,c,u))
            if (rightFirst) pages.reversed() else pages
        } catch (_: IllegalArgumentException) { emptyList() }
    }

    /** Inverse of clockwise rotation, in normalized coordinates. */
    fun inverse(x: Double, y: Double, degrees: Int): PaperPoint = when (degrees) {
        90 -> PaperPoint(y, 1-x)
        180 -> PaperPoint(1-x, 1-y)
        270 -> PaperPoint(1-y, x)
        else -> PaperPoint(x,y)
    }
}
