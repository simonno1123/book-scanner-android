package app.bookscanner.processing

import app.bookscanner.backend.PageRegion
import org.junit.Assert.assertEquals
import org.junit.Test

class PageRegionsTest {
    private val spread = ProcessOptions(splitSpread = true, rightFirst = false, maxEdge = 1600)

    @Test fun singlePageIgnoresStoredSeamAndOrder() {
        val options = spread.copy(splitSpread = false, rightFirst = true, splitAt = 0.3f)
        assertEquals(listOf(PageRegion(0, 0, 2401, 900)), options.pageRegions(2401, 900))
    }

    @Test fun splitUsesOriginalPixelsAndAppliesReadingOrderOnce() {
        val options = spread.copy(splitAt = 0.375f)
        val left = PageRegion(0, 0, 900, 1800)
        val right = PageRegion(900, 0, 2401, 1800)
        assertEquals(listOf(left, right), options.pageRegions(2401, 1800))
        assertEquals(listOf(right, left), options.copy(rightFirst = true).pageRegions(2401, 1800))
    }

    @Test fun invalidPreviewPositionFallsBackToCenter() {
        val centered = listOf(PageRegion(0, 0, 500, 700), PageRegion(500, 0, 1001, 700))
        assertEquals(centered, spread.pageRegions(1001, 700))
        for (seam in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, 0f, 1f, -0.1f, 1.1f)) {
            assertEquals(centered, spread.copy(splitAt = seam).pageRegions(1001, 700))
        }
    }
}
