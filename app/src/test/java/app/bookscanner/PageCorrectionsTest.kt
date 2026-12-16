package app.bookscanner

import app.bookscanner.CaptureGroups.Entry
import app.bookscanner.CaptureOriginals.Record
import app.bookscanner.backend.PageRegion
import app.bookscanner.processing.ProcessOptions
import app.bookscanner.processing.canRender
import app.bookscanner.processing.originalRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageCorrectionsTest {

    private val spreadRight = ProcessOptions(splitSpread = true, rightFirst = true, maxEdge = 2400, splitAt = 0.4f)

    @Test fun staleOrChangedPagesAreNeverReplaced() {
        val e = Entry("c1", 2, 1)
        assertTrue(PageCorrections.accepts(e, e, inOrder = true, pending = false, corrected = false))
        // 预览期间重新处理（版本变了）、被重拍或删除（不在页序）、仍在处理、已校正：都丢弃结果
        assertFalse(PageCorrections.accepts(e, e.copy(revision = 3), true, false, false))
        assertFalse(PageCorrections.accepts(e, null, true, false, false))
        assertFalse(PageCorrections.accepts(e, e, inOrder = false, pending = false, corrected = false))
        assertFalse(PageCorrections.accepts(e, e, inOrder = true, pending = true, corrected = false))
        assertFalse(PageCorrections.accepts(e, e, inOrder = true, pending = false, corrected = true))
        assertFalse(PageCorrections.accepts(e, e.copy(captureId = "c2"), true, false, false))
    }

    @Test fun rightFirstPageKeepsItsLogicalSlotAndOriginalRegion() {
        val before = Entry("c1", 0, 1)               // 右页优先：逻辑页 1 是右页
        val after = PageCorrections.entryFor(before, 1)
        assertEquals("c1", after.captureId)
        assertEquals(1, after.slot)
        assertEquals(1L, after.revision)
        // 校正取的区域就是该页在原图中的右半部分（按手动分割线 0.4），不会换到左页
        assertEquals(PageRegion(400, 0, 1000, 700), originalRegion(spreadRight, true, after.slot, 1000, 700))
        assertEquals(PageRegion(0, 0, 400, 700), originalRegion(spreadRight, true, 2, 1000, 700))
    }

    @Test(expected = IllegalArgumentException::class)
    fun correctionMustRaiseTheRevision() {
        PageCorrections.entryFor(Entry("c1", 3, 1), 3)
    }

    @Test fun nextRevisionAvoidsOtherHalfJobsAndOriginals() {
        val groups = listOf(Entry("c1", 0, 1), Entry("c1", 2, 2), Entry("other", 9, 1))
        val originals = listOf(Record("c1", 3, "o_c1.jpg", spreadRight, true))
        val jobs = listOf(CaptureQueue.Job("p_00009.jpg", "c1", 5, spreadRight, reprocess = true))
        assertEquals(6L, PageCorrections.nextRevision("c1", groups, originals, jobs))
        assertEquals(4L, PageCorrections.nextRevision("c1", groups, originals, emptyList()))
        assertEquals(10L, PageCorrections.nextRevision("other", groups, originals, jobs))
        assertEquals(0L, PageCorrections.nextRevision("new", groups, originals, jobs))
    }

    @Test fun lowMemoryBudgetMeansNoReplacement() {
        val mb = 1024L * 1024
        assertEquals(0L, PageCorrections.budget(maxHeap = 256 * mb, usedHeap = 240 * mb))
        assertEquals(256 * mb - 100 * mb - PageCorrections.RESERVE,
            PageCorrections.budget(256 * mb, 100 * mb))
        // 预算为 0 或不够解码加校正时后端拒绝渲染，调用方据此保留原页
        assertFalse(canRender(2000, 3000, 0L))
        assertFalse(canRender(2000, 3000, PageCorrections.budget(256 * mb, 200 * mb)))
        assertTrue(canRender(2000, 3000, PageCorrections.budget(512 * mb, 100 * mb)))
    }

    @Test fun scaledToTheSameLongEdgeLimitAsTheCapture() {
        assertEquals(1200 to 1600, PageCorrections.scaledSize(2400, 3200, 1600))
        assertEquals(2400 to 3200, PageCorrections.scaledSize(2400, 3200, 0))
        assertEquals(800 to 600, PageCorrections.scaledSize(800, 600, 1600))
        assertEquals(1 to 1600, PageCorrections.scaledSize(1, 5000, 1600))
    }

    @Test fun recordsRoundTripAndSkipBrokenLines() {
        val e = Entry("c1", 4, 2)
        val records = PageCorrections.put(PageCorrections.put(emptyMap(), "p_00007.jpg", e), "p_00008.jpg", Entry("c2", 0, 1))
        val parsed = PageCorrections.parse(PageCorrections.serialize(records) + "broken\nx\t\t1\np_1.jpg\tc\t-1\n")
        assertEquals(records, parsed)
        assertEquals(PageCorrections.Record("c1", 4), parsed["p_00007.jpg"])
        assertTrue(PageCorrections.parse(null).isEmpty())
    }

    /** 按 PageStore.applyCorrection / undoReplaceGroup 的步骤模拟一次校正再撤销。 */
    @Test fun undoRestoresPageOrderGroupsAndOriginal() {
        val order = listOf("p_00001.jpg", "p_00002.jpg", "p_00003.jpg", "p_00004.jpg")
        val groups = mapOf(
            "p_00002.jpg" to Entry("c1", 0, 1),
            "p_00003.jpg" to Entry("c1", 0, 2),
            "p_00004.jpg" to Entry("c2", 0, 1)
        )
        var originals = CaptureOriginals.put(emptyMap(), Record("c1", 0, "o_c1.jpg", spreadRight, true))
        originals = CaptureOriginals.put(originals, Record("c2", 0, "o_c2.jpg", spreadRight, false))

        // 校正第 2 页（c1 的右页）
        val expected = groups.getValue("p_00002.jpg")
        val rev = PageCorrections.nextRevision("c1", groups.values, originals.values, emptyList())
        val newPage = "p_00005.jpg"
        val orderAfter = PageOrder.replaceGroup(order, listOf("p_00002.jpg"), listOf(newPage))
        val groupsAfter = LinkedHashMap(groups).apply { put(newPage, PageCorrections.entryFor(expected, rev)) }
        val corrections = PageCorrections.put(emptyMap(), newPage, expected)
        assertEquals(listOf("p_00001.jpg", newPage, "p_00003.jpg", "p_00004.jpg"), orderAfter)
        assertEquals(1L, rev)
        // 同组另一页不被当作同一版本（撤销时不会被一并删除）
        assertEquals(listOf(newPage), CaptureGroups.members(groupsAfter, newPage, orderAfter))
        // 新版本没有原图记录：已校正的成品不能再当作原始坐标
        assertEquals(null, CaptureOriginals.find(originals, "c1", rev))
        assertTrue(newPage in corrections)

        // 撤销：原页回到原位，新页记录清除，原图仍可按原版本取回
        val orderUndo = PageOrder.replaceGroup(orderAfter, listOf(newPage), listOf("p_00002.jpg"))
        val groupsUndo = CaptureGroups.remove(groupsAfter, listOf(newPage))
        val originalsUndo = CaptureOriginals.prune(originals, groupsUndo.values.map { it.captureId }.toSet())
        assertEquals(order, orderUndo)
        assertEquals(groups, groupsUndo)
        assertEquals(originals, originalsUndo)
        assertNotNull(CaptureOriginals.find(originalsUndo, "c1", 0))
        assertEquals(listOf("p_00002.jpg", "p_00003.jpg"), CaptureGroups.members(groupsUndo, "p_00002.jpg", orderUndo))
    }
}
