package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.roundToInt

enum class PaperIssue { BOUNDARY, BLUR, GLARE, OCCLUSION }

data class PaperReport(val frame: PaperFrame?, val issues: Set<PaperIssue>)

/** Upright, tightly packed 8-bit luma. Thresholds are provisional for dark desks. */
object PaperAnalysis {
    fun inspect(luma: ByteArray, width: Int, height: Int): PaperReport =
        inspectSplit(luma, width, height, null)

    /** Only an explicit page split can stand in for one vertical edge. */
    internal fun inspectSplit(luma: ByteArray, width: Int, height: Int, seam: Int?): PaperReport {
        require(width in 32..512 && height in 32..512 && width * height == luma.size)
        fun at(x: Int, y: Int) = luma[y * width + x].toInt() and 255
        val issues = mutableSetOf<PaperIssue>()
        val frame = findFrame(width, height, seam, ::at)
        if (frame == null) issues += PaperIssue.BOUNDARY

        // Measure texture in the central region, excluding the high-contrast desk edge.
        var contrast = 0L
        var curvature = 0L
        var clipped = 0
        var samples = 0
        var brightTile = false
        var darkTile = false
        val left = width / 5
        val top = height / 5
        val dx = (width - 2 * left) / 8
        val dy = (height - 2 * top) / 8
        for (j in 0 until 8) for (i in 0 until 8) {
            var white = 0
            var dark = 0
            for (y in top + j * dy until top + (j + 1) * dy) {
                for (x in left + i * dx until left + (i + 1) * dx) {
                    val v = at(x, y)
                    val l = at(x - 1, y)
                    val r = at(x + 1, y)
                    val u = at(x, y - 1)
                    val d = at(x, y + 1)
                    contrast += abs(l - v) + abs(u - v)
                    curvature += abs(l + r - 2 * v) + abs(u + d - 2 * v)
                    if (v >= 252) white++
                    if (v <= 65) dark++
                }
            }
            val n = dx * dy
            samples += n
            clipped += white
            if (white * 10 >= 9 * n) brightTile = true
            if (dark * 10 >= 8 * n) darkTile = true
        }
        if (brightTile && clipped * 2 < samples) issues += PaperIssue.GLARE
        if (darkTile) issues += PaperIssue.OCCLUSION
        if (contrast > samples * 3L && curvature * 10 < contrast * 9) issues += PaperIssue.BLUR
        return PaperReport(frame, issues)
    }

    /** A spread needs a sustained central valley with brighter paper on BOTH sides. */
    fun spine(luma: ByteArray, width: Int, height: Int): Float? {
        require(width in 32..512 && height in 32..512 && width * height == luma.size)
        val gap = maxOf(2, width / 20)
        var best = 0
        var column = 0
        var runnerUp = 0
        val scores = IntArray(width)
        for (x in width / 3..width * 2 / 3) {
            var hits = 0
            for (y in height / 6 until height - height / 6) {
                val k = y * width + x
                val sides = minOf(luma[k - gap].toInt() and 255, luma[k + gap].toInt() and 255)
                if (sides - (luma[k].toInt() and 255) >= 36) hits++
            }
            scores[x] = hits
            if (hits > best) {
                best = hits
                column = x
            }
        }
        if (best < height / 2) return null
        var last = column
        while (last + 1 < width && scores[last + 1] == best) last++
        for (x in scores.indices) {
            if (x < column - gap || x > last + gap) runnerUp = maxOf(runnerUp, scores[x])
        }
        if (runnerUp * 5 >= best * 4) return null
        return (column + last + 1) / (2f * width)
    }

    private fun findFrame(w: Int, h: Int, seam: Int?, at: (Int, Int) -> Int): PaperFrame? {
        val upper = IntArray(w) { h }
        val lower = IntArray(w) { -1 }
        val scores = DoubleArray(4) { Double.NEGATIVE_INFINITY }
        val corners = Array(4) { PaperPoint(0.0, 0.0) }
        fun consider(i: Int, score: Double, x: Double, y: Double) {
            if (score > scores[i]) {
                scores[i] = score
                corners[i] = PaperPoint(x, y)
            }
        }
        var count = 0
        for (x in 0 until w) {
            for (y in 0 until h) {
                if (at(x, y) < 150) continue
                if (y == 0 || y == h - 1 || ((x == 0 || x == w - 1) && x != seam)) return null
                upper[x] = minOf(upper[x], y)
                lower[x] = y
                count++
            }
            if (lower[x] < 0) continue
            val u = x.toDouble() / (w - 1)
            val t = upper[x].toDouble() / (h - 1)
            val b = lower[x].toDouble() / (h - 1)
            consider(0, -u - t, u, t)
            consider(1, u - t, u, t)
            consider(2, u + b, u, b)
            consider(3, b - u, u, b)
        }
        if (count < w * h / 3) return null
        val (tl, tr, br, bl) = corners
        fun bow(a: PaperPoint, b: PaperPoint, edge: IntArray): Double? {
            if (b.x - a.x < 0.5) return null
            fun delta(i: Int): Double {
                val u = i / 16.0
                val x = ((a.x + u * (b.x - a.x)) * (w - 1)).roundToInt()
                return edge[x].toDouble() / (h - 1) - (a.y + u * (b.y - a.y))
            }
            val mid = (6..10).map { delta(it) }.sorted()[2]
            val good = (1..15).count {
                val u = it / 16.0
                abs(delta(it) - mid * 4 * u * (1 - u)) <= 0.025 + 1.0 / h
            }
            return mid.takeIf { good >= 13 }
        }
        val top = bow(tl, tr, upper) ?: return null
        val bottom = bow(bl, br, lower) ?: return null
        return try {
            val frame = PaperFrame(tl, tr, br, bl, top, bottom)
            PaperWarp(frame) // Validate the inferred grid before offering a correction.
            frame
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
