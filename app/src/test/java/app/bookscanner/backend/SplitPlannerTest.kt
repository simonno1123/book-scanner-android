package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitPlannerTest {
    @Test fun singlePageKeepsAllPixels() {
        assertEquals(listOf(PageRegion(0, 0, 1, 8)), SplitPlanner.plan(1, 8, null, true))
    }

    @Test fun oddWidthKeepsExtraColumnOnRight() {
        assertEquals(
            listOf(PageRegion(0, 0, 500, 800), PageRegion(500, 0, 1001, 800)),
            SplitPlanner.plan(1001, 800, 0.5f, false)
        )
    }

    @Test fun offsetSplitWithRightPageFirst() {
        assertEquals(
            listOf(PageRegion(400, 0, 1000, 800), PageRegion(0, 0, 400, 800)),
            SplitPlanner.plan(1000, 800, 0.4f, true)
        )
    }

    @Test fun everyColumnBelongsToExactlyOnePage() {
        for (width in 2..513) {
            for (ratio in listOf(Float.MIN_VALUE, 0.1f, 0.333f, 0.5f, 0.99999994f)) {
                val pages = SplitPlanner.plan(width, 13, ratio, false)
                val (left, right) = pages
                assertTrue(left.right in 1 until width)
                assertEquals(PageRegion(0, 0, left.right, 13), left)
                assertEquals(PageRegion(left.right, 0, width, 13), right)
                assertEquals(pages.reversed(), SplitPlanner.plan(width, 13, ratio, true))
            }
        }
    }

    @Test fun rejectInvalidGeometry() {
        for (ratio in listOf(-1f, 0f, 1f, 2f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { SplitPlanner.plan(20, 8, ratio, false) }
        }
        assertThrows(IllegalArgumentException::class.java) { SplitPlanner.plan(1, 8, 0.5f, false) }
        assertThrows(IllegalArgumentException::class.java) { SplitPlanner.plan(0, 8, null, false) }
        assertThrows(IllegalArgumentException::class.java) { SplitPlanner.plan(2, -1, null, false) }
    }
}
