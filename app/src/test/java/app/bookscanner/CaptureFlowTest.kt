package app.bookscanner

import app.bookscanner.PageMarks.Mark
import app.bookscanner.processing.PageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureFlowTest {

    @Test fun keyNumbersLogicalPagesInOutputOrder() {
        assertEquals(listOf("c#1"), CaptureFlow.key("c", spread = false).pageIds)
        assertEquals(listOf("c#1", "c#2"), CaptureFlow.key("c", spread = true).pageIds)
    }

    @Test fun normalSpreadIsAllReadyAndLeavesNoMarks() {
        val key = CaptureFlow.key("c", spread = true)
        val snap = CaptureFlow.settle(key, outputs = 2, error = null)
        assertTrue(snap.allReady)
        val marks = PageMarks.fromSnapshot(snap, mapOf("c#1" to "p_1.jpg", "c#2" to "p_2.jpg"))
        assertEquals(mapOf<String, Mark?>("p_1.jpg" to null, "p_2.jpg" to null), marks)
    }

    @Test fun processorErrorFailsWholeGroupAndMarksRawPhoto() {
        val key = CaptureFlow.key("c", spread = true)
        val snap = CaptureFlow.settle(key, outputs = 0, error = "内存不足")
        assertTrue(snap.pages.all { it.status == PageStatus.FAILED })
        val marks = PageMarks.fromSnapshot(snap, mapOf("c#1" to "p_7.jpg"))  // 原图只存为一页
        assertEquals(mapOf<String, Mark?>("p_7.jpg" to Mark(PageStatus.FAILED, "处理失败：内存不足")), marks)
    }

    @Test fun missingHalfFailsAndSavedHalfNeedsReview() {
        val key = CaptureFlow.key("c", spread = true)
        val snap = CaptureFlow.settle(key, outputs = 1, error = null)
        assertTrue(snap.needsReview)
        assertFalse(snap.allReady)
        assertEquals(PageStatus.REVIEW, snap.pages[0].status)
        assertEquals(PageStatus.FAILED, snap.pages[1].status)
        val marks = PageMarks.fromSnapshot(snap, mapOf("c#1" to "p_3.jpg"))
        assertEquals(PageStatus.REVIEW, marks["p_3.jpg"]?.status)
        assertEquals(1, marks.size)
    }

    @Test fun singlePageSuccess() {
        val snap = CaptureFlow.settle(CaptureFlow.key("s", spread = false), outputs = 1, error = null)
        assertTrue(snap.allReady)
        assertNull(PageMarks.fromSnapshot(snap, mapOf("s#1" to "p_1.jpg"))["p_1.jpg"])
    }

    @Test fun extraOutputsBeyondKeyStayReady() {
        // 单页模式下处理器输出了两页：多出的页没有逻辑 ID，不产生记录
        val snap = CaptureFlow.settle(CaptureFlow.key("s", spread = false), outputs = 2, error = null)
        assertTrue(snap.allReady)
    }
}
