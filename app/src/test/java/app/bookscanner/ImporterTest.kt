package app.bookscanner

import org.junit.Assert.assertEquals
import org.junit.Test

class ImporterTest {

    @Test fun sampleSizeKeepsLongEdgeAtLeastTarget() {
        assertEquals(1, Importer.sampleSize(3000, 4000, 4000))
        assertEquals(1, Importer.sampleSize(4000, 7999, 4000))
        assertEquals(2, Importer.sampleSize(4000, 8000, 4000))
        assertEquals(4, Importer.sampleSize(12000, 16000, 4000))
        assertEquals(1, Importer.sampleSize(100, 100, 4000))
    }

    @Test fun pdfRenderSizeKeepsAspect() {
        assertEquals(1696 to 2400, Importer.renderSize(595, 842, 2400)) // A4 竖版
        assertEquals(2400 to 1696, Importer.renderSize(842, 595, 2400)) // A4 横版
        assertEquals(2400 to 1, Importer.renderSize(10000, 1, 2400))
    }
}
