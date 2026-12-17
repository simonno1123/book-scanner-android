package app.bookscanner

import app.bookscanner.processing.ProcessOptions
import app.bookscanner.processing.ScanMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OptionFieldsTest {

    private val base = ProcessOptions(splitSpread = true, rightFirst = false, maxEdge = 2400, splitAt = 0.45f)

    @Test fun newCapturesDefaultToColorScanWithAutoCrop() {
        assertEquals(ScanMode.COLOR, base.scanMode)
        assertTrue(base.autoCrop)
    }

    @Test fun everyModeRoundTrips() {
        for (mode in ScanMode.values()) for (crop in listOf(true, false)) {
            val o = base.copy(scanMode = mode, autoCrop = crop)
            val (m, c) = OptionFields.encode(o)
            assertEquals(o, OptionFields.decode(base, m, c))
        }
    }

    @Test fun legacyRecordsMeanNoEnhancementAndNoCrop() {
        val legacy = OptionFields.decode(base, null, null)
        assertEquals(ScanMode.ORIGINAL, legacy.scanMode)
        assertFalse(legacy.autoCrop)
        assertEquals(base.splitAt, legacy.splitAt, 0f)
        assertEquals(ScanMode.ORIGINAL, OptionFields.decode(base, "", "1").scanMode)
        assertEquals(ScanMode.ORIGINAL, OptionFields.decode(base, "sepia", "1").scanMode)
    }

    @Test fun queueAndOriginalsKeepScanOptions() {
        val o = base.copy(scanMode = ScanMode.BW, autoCrop = false)
        val job = CaptureQueue.Job("p_1.jpg", "c", 2, o)
        assertEquals(o, CaptureQueue.parse(CaptureQueue.serialize(mapOf(job.file to job))).getValue("p_1.jpg").options)
        val rec = CaptureOriginals.Record("c", 2, "o_c.jpg", o, true)
        val parsed = CaptureOriginals.parse(CaptureOriginals.serialize(mapOf("k" to rec)))
        assertEquals(o, CaptureOriginals.find(parsed, "c", 2)!!.options)
    }

    @Test fun oldQueueLineWithoutNewColumnsStillParses() {
        val line = "p_1.jpg\tc\t0\t1\t0\t2400\t0.5\t0\t\n"
        val job = CaptureQueue.parse(line).getValue("p_1.jpg")
        assertEquals(ScanMode.ORIGINAL, job.options.scanMode)
        assertFalse(job.options.autoCrop)
    }
}
