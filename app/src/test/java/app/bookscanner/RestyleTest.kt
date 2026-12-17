package app.bookscanner

import app.bookscanner.CaptureGroups.Entry
import app.bookscanner.Restyle.Skip
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint
import app.bookscanner.processing.ScanMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RestyleTest {

    private val frame = PaperFrame(
        PaperPoint(0.1, 0.1), PaperPoint(0.9, 0.1), PaperPoint(0.9, 0.9), PaperPoint(0.1, 0.9)
    )

    // p1、p2 为一次双页拍摄（a，版本 0）；p3 为单页拍摄 b；p4 为已校正页；p5 为旧版校正；p6 无组记录（旧数据）
    private val order = listOf("p1", "p2", "p3", "p4", "p5", "p6")
    private val groups = mapOf(
        "p1" to Entry("a", 0, 1), "p2" to Entry("a", 0, 2),
        "p3" to Entry("b", 0, 1),
        "p4" to Entry("c", 2, 1), "p5" to Entry("d", 1, 1)
    )
    private val corrections = mapOf(
        "p4" to PageCorrections.Record("c", 0, frame),
        "p5" to PageCorrections.Record("d", 0)
    )
    private val modes = mapOf("a" to ScanMode.COLOR, "b" to ScanMode.BW)
    private fun originalMode(e: Entry) = modes[e.captureId]

    private fun plan(wanted: Collection<String>, mode: ScanMode, pending: Set<String> = emptySet()) =
        Restyle.plan(order, wanted, groups, corrections, pending, mode, ::originalMode)

    @Test fun wholeBookGroupsSpreadAndSkipsWithReasons() {
        val p = plan(order, ScanMode.BW)
        assertEquals(
            listOf(
                Restyle.Target(listOf("p1", "p2"), listOf(Entry("a", 0, 1), Entry("a", 0, 2)), false),
                Restyle.Target(listOf("p4"), listOf(Entry("c", 2, 1)), true)
            ),
            p.targets
        )
        assertEquals(mapOf(Skip.SAME_STYLE to 1, Skip.NO_FRAME to 1, Skip.NO_ORIGINAL to 1), p.skipped)
        assertEquals(3, p.pageCount)
    }

    @Test fun singlePageOfSpreadBringsItsPartnerInSlotOrder() {
        val p = plan(listOf("p2"), ScanMode.GRAY)
        assertEquals(listOf(listOf("p1", "p2")), p.targets.map { it.pages })
        assertTrue(p.skipped.isEmpty())
    }

    @Test fun pendingPartnerBlocksTheGroup() {
        val p = plan(listOf("p1"), ScanMode.GRAY, pending = setOf("p2"))
        assertTrue(p.targets.isEmpty())
        assertEquals(mapOf(Skip.PENDING to 1), p.skipped)
    }

    @Test fun correctedPageIsAlwaysRestyledAloneWithItsFrame() {
        val p = plan(listOf("p4"), ScanMode.COLOR)
        assertEquals(listOf(Restyle.Target(listOf("p4"), listOf(Entry("c", 2, 1)), true)), p.targets)
    }

    @Test fun describeListsOnlyNonZeroReasons() {
        assertEquals("", Restyle.describe(emptyMap()))
        val text = Restyle.describe(mapOf(Skip.PENDING to 2, Skip.SAME_STYLE to 0, Skip.NO_ORIGINAL to 1))
        assertTrue(text.startsWith("2 页正在处理"))
        assertTrue("已是" !in text)
    }

    @Test fun correctionFrameRoundTripsAndOldRecordsStayCorrected() {
        val records = mapOf("p_1.jpg" to PageCorrections.Record("c", 3, frame), "p_2.jpg" to PageCorrections.Record("d", 0))
        val parsed = PageCorrections.parse(PageCorrections.serialize(records))
        assertEquals(records, parsed)
        // 旧版三列记录：仍算已校正，没有边界
        assertEquals(PageCorrections.Record("d", 0), PageCorrections.parse("p_2.jpg\td\t0\n")["p_2.jpg"])
        // 边界列损坏：不猜框
        val broken = PageCorrections.parse("p_3.jpg\tc\t1\t0.1\tx\t0.9\t0.1\t0.9\t0.9\t0.1\t0.9\t0\t0\n")
        assertEquals(PageCorrections.Record("c", 1), broken["p_3.jpg"])
    }
}
