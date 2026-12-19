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

    /** Estimate a shallow paper bow only where most columns agree on a
     * continuous light-to-desk transition near the predicted edge. */
    fun refine(frame: PaperFrame, gray: FloatArray): PaperFrame {
        require(gray.size == 256*256)
        fun bow(a: PaperPoint, b: PaperPoint, inward: Int): Double {
            val offsets = mutableListOf<Double>()
            for (i in 3..17) {
                val u = i/20.0
                val x = ((a.x + u*(b.x-a.x))*255 + 0.5).toInt()
                val y = (a.y + u*(b.y-a.y))*255
                fun light(j: Int) = gray[j*256+x]
                var best = 28f
                var edge = -1
                for (j in maxOf(3,y.toInt()-11)..minOf(252,y.toInt()+11)) {
                    val gain = (light(j+inward)+light(j+2*inward)-light(j-inward)-light(j-2*inward))/2
                    if (gain > best && light(j+3*inward) >= 125f) {
                        best = gain
                        edge = j
                    }
                }
                if (edge >= 0) offsets += (edge-y)/(4*u*(1-u))
            }
            if (offsets.size < 11) return 0.0
            val mid = offsets.sorted()[offsets.size/2]
            if (abs(mid) !in 1.5..11.0 || offsets.count { abs(it-mid) < 3 } < 10) return 0.0
            return mid/255
        }
        val result = frame.copy(topBow=bow(frame.tl,frame.tr,1),bottomBow=bow(frame.bl,frame.br,-1))
        return try { PaperWarp(result); result } catch (_: IllegalArgumentException) { frame }
    }

    /** Inverse of clockwise rotation, in normalized coordinates. */
    fun inverse(x: Double, y: Double, degrees: Int): PaperPoint = when (degrees) {
        90 -> PaperPoint(y, 1-x)
        180 -> PaperPoint(1-x, 1-y)
        270 -> PaperPoint(1-y, x)
        else -> PaperPoint(x,y)
    }
}
