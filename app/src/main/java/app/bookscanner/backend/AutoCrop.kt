package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.roundToInt

/** Accept a suggestion only if the visible outline agrees on all four sides. */
internal object AutoCrop {
    fun choose(y: ByteArray, w: Int, h: Int, report: PaperReport, seam: Int? = null): PaperFrame? {
        val f = report.frame ?: return null
        if (minOf(w, h) < 96 || report.issues.isNotEmpty()) return null
        val warp = PaperWarp(f)
        fun bright(x: Int, row: Int) = (y[row * w + x].toInt() and 255) >= 150

        // Compare the actual silhouette to the projected edges, including between
        // the detector's sparse samples. Reject runs of missing paper (e.g. fingers).
        fun supported(horizontal: Boolean, far: Boolean): Boolean {
            val length = if (horizontal) w else h
            val depth = if (horizontal) h else w
            var misses = 0
            var run = 0
            for (i in 4..96) {
                val t = i / 100.0
                val edge = if (far) 1.0 else 0.0
                val p = if (horizontal) warp.source(t, edge) else warp.source(edge, t)
                val along = ((if (horizontal) p.x else p.y) * (length - 1)).roundToInt()
                val expected = ((if (horizontal) p.y else p.x) * (depth - 1)).roundToInt()
                var k = if (far) depth - 1 else 0
                while (k in 0 until depth && !(if (horizontal) bright(along, k) else bright(k, along))) {
                    k += if (far) -1 else 1
                }
                val delta = if (far) k - expected else expected - k
                if (delta > 2) return false
                if (abs(delta) > 2) {
                    misses++
                    run++
                    if (misses > 4 || run >= 3) return false
                } else run = 0
            }
            return true
        }
        if (!supported(true, false) || !supported(true, true) ||
            !supported(false, false) || !supported(false, true)) return null

        // Allow for preview sampling and ink touching an edge. Never clamp
        // corners independently: that could silently change the projection.
        val dx = maxOf(4.0 / (w - 1), 0.015)
        val dy = maxOf(4.0 / (h - 1), 0.015)
        // The spine is a user-defined limit. Keep it in full, even if the
        // light paper stops short of a dark gutter. Reject a skewed cut there.
        if (seam == 0 && maxOf(f.tl.x, f.bl.x) > 0.04) return null
        if (seam == w - 1 && minOf(f.tr.x, f.br.x) < 0.96) return null
        fun move(p: PaperPoint, x: Int, v: Int): PaperPoint {
            val u = when {
                seam == 0 && x < 0 -> 0.0
                seam == w - 1 && x > 0 -> 1.0
                else -> p.x + x * dx
            }
            return PaperPoint(u, p.y + v * dy)
        }
        return try {
            val padded = PaperFrame(move(f.tl, -1, -1), move(f.tr, 1, -1),
                move(f.br, 1, 1), move(f.bl, -1, 1), f.topBow, f.bottomBow)
            PaperWarp(padded)
            padded
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
