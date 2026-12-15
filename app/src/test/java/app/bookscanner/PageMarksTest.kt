package app.bookscanner

import app.bookscanner.PageMarks.Mark
import app.bookscanner.processing.PageAction
import app.bookscanner.processing.PageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PageMarksTest {

    private val a = "p_00001.jpg"
    private val b = "p_00002.jpg"
    private val c = "p_00003.jpg"

    @Test fun missingFileMeansNoMarks() {
        assertTrue(PageMarks.parse(null).isEmpty())
        assertTrue(PageMarks.parse("").isEmpty())
    }

    @Test fun roundTripUsesLowercaseStatusAndCleansReason() {
        val marks = mapOf(
            a to Mark(PageStatus.FAILED, "处理失败：内存不足\n第二行\t制表"),
            b to Mark(PageStatus.REVIEW, null)
        )
        val text = PageMarks.serialize(marks)
        assertEquals("$a\tfailed\t处理失败：内存不足 第二行 制表\n$b\treview\t\n", text)
        assertEquals(
            mapOf(a to Mark(PageStatus.FAILED, "处理失败：内存不足 第二行 制表"), b to Mark(PageStatus.REVIEW, null)),
            PageMarks.parse(text)
        )
    }

    @Test fun parseSkipsUnknownStatusAndBrokenLinesAndReadyClears() {
        val text = "$a\tfailed\tx\n\n$b\tbogus\ty\nonlyname\n$a\tready\t\n$c\treview\tz\n"
        assertEquals(mapOf(c to Mark(PageStatus.REVIEW, "z")), PageMarks.parse(text))
    }

    @Test fun readyIsNeverStored() {
        val m = PageMarks.set(mapOf(a to Mark(PageStatus.FAILED, "x")), a, Mark(PageStatus.READY, null))
        assertTrue(m.isEmpty())
        assertEquals("", PageMarks.serialize(mapOf(b to Mark(PageStatus.READY, null))))
        assertTrue(PageMarks.set(m, b, null).isEmpty())
    }

    @Test fun reviewItemsFollowPageOrderWithActions() {
        val marks = mapOf(
            a to Mark(PageStatus.FAILED, "处理失败：x"),
            c to Mark(PageStatus.REVIEW, null),
            "p_00009.jpg" to Mark(PageStatus.FAILED, "已删除的页")   // 不在页序中，忽略
        )
        val items = PageMarks.reviewItems(listOf(c, b, a), marks)
        assertEquals(listOf(0, 2), items.map { it.index })
        assertEquals(listOf(c, a), items.map { it.name })
        assertEquals("请检查此页", items[0].reason)
        assertEquals(listOf(PageAction.CHECK, PageAction.RETAKE), items[0].actions)
        assertEquals(listOf(PageAction.RETRY, PageAction.RETAKE), items[1].actions)
    }

    @Test fun queuedAndProcessingAreNotListedForReview() {
        val marks = mapOf(a to Mark(PageStatus.QUEUED, null), b to Mark(PageStatus.PROCESSING, null))
        assertTrue(PageMarks.reviewItems(listOf(a, b), marks).isEmpty())
    }
}
