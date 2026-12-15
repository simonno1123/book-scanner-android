package app.bookscanner.processing

import org.junit.Assert.*
import org.junit.Test

class CaptureResultsTest {
    private val key = CaptureKey("photo", 0, "right", "left")
    private val results = CaptureResults(key)

    @Test fun singlePageAndExplicitReview() {
        val single = key.copy(secondPageId = null)
        val channel = CaptureResults(single)
        val before = channel.snapshot()
        assertFalse(before.allReady)
        assertEquals(PageStatus.PROCESSING, channel.start(single)!!.pages.single().status)
        val review = channel.finish(single, "right", PageOutcome.Review("模糊"))!!
        assertTrue(review.needsReview)
        assertFalse(review.allReady)
        assertEquals("模糊", review.pages.single().reason)
        assertTrue(PageAction.CHECK in review.pages.single().actions)
        assertEquals(PageStatus.QUEUED, before.pages.single().status)
        val retry = single.copy(revision = 1)
        channel.replace(retry)
        channel.start(retry)
        assertTrue(channel.finish(retry, "right", PageOutcome.Ready)!!.allReady)
    }

    @Test fun spreadKeepsOutputOrderAndRejectsInvalidTransitions() {
        assertNull(results.finish(key, "left", PageOutcome.Ready))
        results.start(key)
        assertNull(results.start(key))
        assertNull(results.finish(key, "other", PageOutcome.Ready))
        val half = results.finish(key, "left", PageOutcome.Ready)!!
        assertFalse(half.allReady)
        assertNull(results.finish(key, "left", PageOutcome.Failed("late")))
        val done = results.finish(key, "right", PageOutcome.Ready)!!
        assertEquals(listOf("right", "left"), done.pages.map { it.pageId })
        assertTrue(done.allReady)
        assertFalse(done.needsReview)
        assertEquals(PageStatus.PROCESSING, half.pages.first().status)
    }

    @Test fun failureRequiresGroupReviewInBothOrders() {
        for (failedFirst in listOf(true, false)) {
            val group = CaptureResults(key)
            group.start(key)
            fun failPage() = group.finish(key, "right", PageOutcome.Failed("写入失败"))!!
            fun savePage() = group.finish(key, "left", PageOutcome.Ready)!!
            if (failedFirst) {
                assertTrue(failPage().needsReview)
                savePage()
            } else {
                savePage()
                failPage()
            }
            val end = group.snapshot()
            assertTrue(end.needsReview)
            assertFalse(end.allReady)
            val (right, left) = end.pages
            assertEquals(PageStatus.FAILED, right.status)
            assertEquals("写入失败", right.reason)
            assertTrue(PageAction.RETRY in right.actions)
            assertEquals(PageStatus.REVIEW, left.status)
            assertTrue(PageAction.RETAKE in left.actions)
        }
    }

    @Test fun preserveIndividualDiagnostics() {
        results.start(key)
        results.finish(key, "left", PageOutcome.Review("反光"))
        val end = results.finish(key, "right", PageOutcome.Failed("失败"))!!
        assertEquals("反光", end.pages.last().reason)
    }

    @Test fun retakeRejectsOldCallbacksEvenWhileProcessing() {
        results.start(key)
        results.finish(key, "left", PageOutcome.Failed("old"))
        val next = key.copy(captureId = "new", revision = 1)
        assertNull(results.replace(next.copy(firstPageId = "other")))
        assertNull(results.replace(next.copy(revision = 0)))
        val reset = results.replace(next)!!
        assertTrue(reset.pages.all { it.status == PageStatus.QUEUED && it.reason == null })
        assertNull(results.start(key))
        val active = results.start(next)!!
        assertNull(results.replace(key))
        assertNull(results.finish(key, "right", PageOutcome.Ready))
        assertNull(results.finish(next.copy(revision = 0), "right", PageOutcome.Ready))
        assertNull(results.finish(key.copy(revision = 1), "right", PageOutcome.Ready))
        assertEquals(active, results.snapshot())
    }

    @Test fun validateIdentifiersAndReasons() {
        assertThrows(IllegalArgumentException::class.java) { key.copy(firstPageId = "left") }
        assertThrows(IllegalArgumentException::class.java) { key.copy(secondPageId = " ") }
        assertThrows(IllegalArgumentException::class.java) { key.copy(captureId = "") }
        assertThrows(IllegalArgumentException::class.java) { key.copy(revision = -1) }
        assertThrows(IllegalArgumentException::class.java) { PageOutcome.Failed(" ") }
        assertThrows(IllegalArgumentException::class.java) { PageOutcome.Review("") }
    }
}
