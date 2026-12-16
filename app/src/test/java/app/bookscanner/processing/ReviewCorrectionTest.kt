package app.bookscanner.processing

import app.bookscanner.CaptureFlow
import app.bookscanner.backend.PageRegion
import app.bookscanner.backend.PaperIssue
import app.bookscanner.backend.PaperReport
import org.junit.Assert.*
import org.junit.Test

class ReviewCorrectionTest {
    private val spread = ProcessOptions(true, true, 100, 0.4f)

    @Test fun originalUsesManualSeamAndLogicalOrderBeforeScaling() {
        assertEquals(PageRegion(400, 0, 1001, 700), originalRegion(spread, true, 1, 1001, 700))
        assertEquals(PageRegion(0, 0, 400, 700), originalRegion(spread, true, 2, 1001, 700))
        assertEquals(PageRegion(0, 0, 500, 700),
            originalRegion(spread.copy(rightFirst = false, splitAt = Float.NaN), true, 1, 1001, 700))
    }

    @Test fun failedCaptureKeepsWholeSpreadAndInvalidSlotsNeverSwitchSides() {
        assertEquals(PageRegion(0, 0, 999, 700), originalRegion(spread, false, 1, 999, 700))
        assertNull(originalRegion(spread, false, 2, 999, 700))
        assertNull(originalRegion(spread.copy(splitSpread = false), true, 2, 999, 700))
        assertNull(originalRegion(spread, true, 0, 999, 700))
        assertNull(originalRegion(spread, true, 1, 1, 700))
    }

    @Test fun budgetIncludesDecodedPageBeforeWarp() {
        assertTrue(canRender(100, 50, 60400L))
        assertFalse(canRender(100, 50, 60399L))
        assertFalse(canRender(1, 50, Long.MAX_VALUE))
        assertFalse(canRender(Int.MAX_VALUE, Int.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test fun qualityReasonsFollowOutputSlots() {
        val report = PaperReport(null, setOf(PaperIssue.GLARE, PaperIssue.BLUR))
        val key = CaptureFlow.key("capture", true, 4)
        val result = CaptureFlow.settle(key, 2, null, listOf(PageOutcome.Ready, report.outcome()))
        assertEquals(PageStatus.READY, result.pages.first().status)
        val second = result.pages.last()
        assertEquals(key.secondPageId, second.pageId)
        assertEquals(PageStatus.REVIEW, second.status)
        assertTrue(second.reason.orEmpty().contains("反光"))
        assertTrue(second.reason.orEmpty().contains("模糊"))
        assertTrue(second.reason.orEmpty().contains("边界"))
    }

    @Test fun failuresTakePriorityOverQuality() {
        val key = CaptureFlow.key("spread", true)
        val quality = listOf(PageOutcome.Review("疑似遮挡"), PageOutcome.Ready)
        val partial = CaptureFlow.settle(key, 1, null, quality)
        assertEquals("疑似遮挡", partial.pages.first().reason)
        assertEquals(PageStatus.FAILED, partial.pages.last().status)
        assertTrue(CaptureFlow.settle(key, 2, "error", quality).pages.all { it.status == PageStatus.FAILED })
    }
}
