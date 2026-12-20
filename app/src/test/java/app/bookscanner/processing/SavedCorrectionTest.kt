package app.bookscanner.processing

import app.bookscanner.CaptureGroups
import app.bookscanner.PageStore
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedCorrectionTest {
    @get:Rule val temp = TemporaryFolder()
    private val frame = PaperFrame(
        PaperPoint(0.09123456789123456, 0.08), PaperPoint(0.92, 0.09),
        PaperPoint(0.89, 0.94), PaperPoint(0.10, 0.90), 0.026, -0.04
    )

    @Test fun geometryRoundTripAndRejectedTails() {
        val fields = SavedFrameFields.encode(frame)
        assertEquals(frame, SavedFrameFields.decode(fields))
        assertNull(SavedFrameFields.decode(emptyList()))
        assertNull(SavedFrameFields.decode(fields.dropLast(1)))
        for (bad in listOf("NaN", "-Infinity", "x", "1.5", "")) {
            assertNull(SavedFrameFields.decode(listOf(bad) + fields.drop(1)))
        }
        // Legal corner values and bow magnitudes, but the top curve leaves the source.
        assertNull(SavedFrameFields.decode(fields.toMutableList().apply { this[8] = "-0.12" }))
    }

    /** V-03b：带书脊下沉的边界存十三列并能读回；没有下沉的仍为十列（旧版本可读）。 */
    @Test fun droopRoundTripAndLegacyRecords() {
        val drooped = frame.copy(droopStart = -0.7, topDroop = 0.03, bottomDroop = -0.025)
        val fields = SavedFrameFields.encode(drooped)
        assertEquals(13, fields.size)
        assertEquals(drooped, SavedFrameFields.decode(fields))
        assertEquals(10, SavedFrameFields.encode(frame).size)
        // 前十列（旧版本读到的部分）仍是有效边界，只是没有下沉
        assertEquals(frame, SavedFrameFields.decode(fields.take(10)))
        assertNull(SavedFrameFields.decode(fields.dropLast(1)))
        assertNull(SavedFrameFields.decode(fields.toMutableList().apply { this[10] = "0.1" })) // 起点超出范围
        assertNull(SavedFrameFields.decode(fields.toMutableList().apply { this[10] = "0.0" })) // 有下沉却没有起点

        val records = mapOf(
            "p_00001.jpg" to app.bookscanner.PageCorrections.Record("a", 2, drooped),
            "p_00002.jpg" to app.bookscanner.PageCorrections.Record("b", 3, frame),
            "p_00003.jpg" to app.bookscanner.PageCorrections.Record("c", 1)
        )
        val text = app.bookscanner.PageCorrections.serialize(records)
        assertEquals(records, app.bookscanner.PageCorrections.parse(text))
    }

    @Test fun useSourceRevisionNotLatestAndRecheckBeforeSave() {
        val store = PageStore(temp.root)
        val page = temp.newFile("p_00001.jpg")
        val original = temp.newFile("o_c.jpg")
        val groups = temp.newFile("groups.txt")
        groups.writeText("p_00001.jpg\tc\t7\t2\n")
        val record = temp.newFile("corrections.txt")
        record.writeText("p_00001.jpg\tc\t2\n")
        temp.newFile("originals.txt").writeText(
            "c\t2\to_c.jpg\t1\t1\t2400\t0.38\t1\n" +
                "c\t5\to_c.jpg\t1\t0\t1600\t0.50\t1\n"
        )
        val expected = CaptureGroups.Entry("c", 7, 2)
        fun bind() = OriginalCorrection.openSaved(store, page, expected) { frame }
        assertNull(OriginalCorrection.open(store, page))
        assertNull(OriginalCorrection.openSaved(store, page, expected) { null })
        assertNull(OriginalCorrection.openSaved(store, page, expected.copy(slot = 1)) { frame })
        val saved = requireNotNull(bind())
        assertEquals(2400, saved.maxEdge)
        assertTrue(saved.isCurrent())
        record.writeText("p_00001.jpg\tc\t5\n")
        assertFalse(saved.isCurrent())
        record.writeText("p_00001.jpg\tother\t2\n")
        assertNull(bind())
        record.writeText("p_00001.jpg\tc\t2\n")
        groups.writeText("p_00001.jpg\tc\t8\t2\n")
        assertFalse(saved.isCurrent())
        assertNull(bind())
        groups.writeText("p_00001.jpg\tc\t7\t2\n")
        assertTrue(original.delete())
        assertFalse(saved.isCurrent())
        assertNull(bind())
    }
}
