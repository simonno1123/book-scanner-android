package app.bookscanner.backend

import app.bookscanner.processing.PageOutcome
import app.bookscanner.processing.fitsBudget
import app.bookscanner.processing.outcome
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt
import kotlin.math.sin

class PaperImagingTest {
    private fun image(value: (Int, Int) -> Int) =
        ByteArray(160 * 120) { value(it % 160, it / 160).toByte() }

    private fun paper(value: (Int, Int) -> Int) = PaperAnalysis.inspect(image { x, y ->
        if (x in 16..143 && y in 12..107) value(x, y) else 30
    }, 160, 120)

    private val square = PaperFrame(PaperPoint(0.0, 0.0), PaperPoint(1.0, 0.0),
        PaperPoint(1.0, 1.0), PaperPoint(0.0, 1.0))

    @Test fun brightPageOnDarkDesk() {
        val page = paper { _, _ -> 220 }
        assertSame(PageOutcome.Ready, page.outcome())
        assertEquals(16.0 / 159, page.frame!!.tl.x, 1e-8)
        assertEquals(107.0 / 119, page.frame!!.br.y, 1e-8)
        assertFalse(PaperIssue.GLARE in paper { _, _ -> 255 }.issues)
    }

    @Test fun noBoundaryDoesNotAuthorizeCropping() {
        for (v in listOf(0, 240)) {
            val page = PaperAnalysis.inspect(image { _, _ -> v }, 160, 120)
            assertNull(page.frame)
            assertTrue(page.outcome() is PageOutcome.Review)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PaperAnalysis.inspect(ByteArray(3), 160, 120)
        }
    }

    @Test fun localizedGlareAndDarkObstruction() {
        val report = paper { x, y ->
            when {
                x in 40..70 && y in 40..80 -> 255
                x in 90..120 && y in 40..80 -> 38
                else -> 208
            }
        }
        assertEquals(setOf(PaperIssue.GLARE, PaperIssue.OCCLUSION), report.issues)
        val reason = (report.outcome() as PageOutcome.Review).reason
        assertTrue("反光" in reason && "遮挡" in reason)
    }

    @Test fun distinguishSmoothedAndHardEdges() {
        val soft = paper { x, _ -> (180 + 50 * sin(x * 0.32)).roundToInt() }
        val hard = paper { x, _ -> if (x % 20 < 10) 130 else 230 }
        assertTrue(PaperIssue.BLUR in soft.issues)
        assertFalse(PaperIssue.BLUR in hard.issues)
    }

    @Test fun offsetSpineOrAmbiguousValleys() {
        fun scan(lines: Set<Int>) = PaperAnalysis.spine(
            image { x, _ -> if (x in lines) 40 else 210 }, 160, 120)
        assertNull(scan(emptySet()))
        assertEquals(0.4f, scan(setOf(63, 64))!!, 0.001f)
        assertNull(scan(setOf(64, 97)))
    }

    @Test fun recoverCurvedEdges() {
        val data = image { x, y ->
            val u = (x - 16) / 127.0
            val shift = (32 * u * (1 - u)).roundToInt()
            if (x in 16..143 && y - shift in 12..98) 220 else 20
        }
        val frame = PaperAnalysis.inspect(data, 160, 120).frame!!
        assertEquals(8.0 / 119, frame.topBow, 0.01)
        assertEquals(8.0 / 119, frame.bottomBow, 0.01)
        val warp = PaperWarp(frame)
        assertEquals(20.0 / 119, warp.source(0.5, 0.0).y, 0.01)
        assertEquals(106.0 / 119, warp.source(0.5, 1.0).y, 0.01)
    }

    @Test fun projectiveCentreIsIntersectionOfDiagonals() {
        val frame = square.copy(tl = PaperPoint(0.25, 0.0), tr = PaperPoint(0.75, 0.0))
        val warp = PaperWarp(frame)
        assertEquals(1.0 / 3, warp.source(0.5, 0.5).y, 1e-8)
        assertEquals(0.5, warp.source(0.5, 0.5).x, 1e-8)
        assertEquals(1.0, warp.source(1.0, 1.0).x, 1e-8)
    }

    @Test fun identityPreservesEveryRgbPixelIncludingLastColumn() {
        val rgb = IntArray(17 * 13) { 0xff000000.toInt() or (it * 61237) }
        val out = mutableListOf<Int>()
        PaperWarp(square).render(rgb, 17, 13) { _, row -> out.addAll(row.toList()) }
        assertArrayEquals(rgb, out.toIntArray())
    }

    @Test fun bilinearSamplingOfInsetPage() {
        val warp = PaperWarp(PaperFrame(PaperPoint(0.25, 0.25), PaperPoint(0.75, 0.25),
            PaperPoint(0.75, 0.75), PaperPoint(0.25, 0.75)))
        val rgb = IntArray(16) { 0xff000000.toInt() or (it * 12) }
        val out = mutableListOf<Int>()
        warp.render(rgb, 4, 4) { _, row -> out.addAll(row.map { it and 255 }) }
        assertEquals(listOf(45, 54, 63, 81, 90, 99, 117, 126, 135), out)
    }

    @Test fun rejectUnsafeTransformsAndOversizeBuffers() {
        assertThrows(IllegalArgumentException::class.java) { square.copy(tr = square.tl) }
        assertThrows(IllegalArgumentException::class.java) { square.copy(topBow = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { PaperWarp(square.copy(topBow = -0.05)) }
        assertFalse(fitsBudget(4000, 3000, 4000, 3000, 96_000_000L))
        assertTrue(fitsBudget(4000, 3000, 4000, 3000, 96_016_000L))
        assertFalse(fitsBudget(100000, 100000, 32, 32, Long.MAX_VALUE))
    }
}
