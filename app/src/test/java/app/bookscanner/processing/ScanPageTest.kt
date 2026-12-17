package app.bookscanner.processing

import app.bookscanner.backend.AutoCrop
import app.bookscanner.backend.PaperAnalysis
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperWarp
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class ScanPageTest {
    private val w = 240
    private val h = 320

    private fun sheet(desk: Int = 36, skew: Int = 0, bow: Int = 0,
                      finger: Boolean = false): ByteArray = ByteArray(w * h) { i ->
        val x = i % w
        val y = i / w
        val u = (x - 24) / 191.0
        val start = 32 + (skew * u + 4 * bow * u * (1 - u)).roundToInt()
        when {
            finger && x < 55 && y in 140..170 -> 105
            x !in 24..215 || y !in start..287 -> desk
            x in 42..190 && y in 80..240 && y % 12 == 0 -> 48
            else -> 217
        }.toByte()
    }

    private fun crop(data: ByteArray): PaperFrame? =
        AutoCrop.choose(data, w, h, PaperAnalysis.inspect(data, w, h))

    @Test fun darkDeskRetainsMarginsAndStraightensTiltAndBow() {
        for (image in listOf(sheet(), sheet(skew = 18), sheet(bow = 12))) {
            val frame = requireNotNull(crop(image))
            assertTrue(frame.tl.x < 24.0 / (w - 1) && frame.br.x > 215.0 / (w - 1))
            val warp = PaperWarp(frame)
            assertTrue(warp.size(w, h).first < w)
            for (i in 0..100) {
                val t = i / 100.0
                val x = (24 + 191 * t).roundToInt()
                val top = (0 until h).first { (image[it * w + x].toInt() and 255) >= 150 }
                assertTrue(warp.source(t, 0.0).y * (h - 1) < top)
                assertTrue(warp.source(t, 1.0).y * (h - 1) > 287)
            }
        }
    }

    @Test fun ambiguousOrBlockedEdgeNeverCropsAndAlwaysFlagsReview() {
        for (image in listOf(sheet(205), sheet(finger = true), ByteArray(w * h))) {
            val report = PaperAnalysis.inspect(image, w, h)
            assertNull(crop(image))
            assertTrue(scanQuality(report, true, false) is PageOutcome.Review)
        }
        val good = PaperAnalysis.inspect(sheet(), w, h)
        assertEquals(PageOutcome.Ready, scanQuality(good, false, false))
        assertEquals(PageOutcome.Ready, scanQuality(good, true, true))
    }

    @Test fun isolatedMarkOutsideSuggestedCropVetoesIt() {
        val image = sheet()
        val report = PaperAnalysis.inspect(image, w, h)
        assertNotNull(report.frame)
        image[33 * w + 15] = 205.toByte()
        assertNull(AutoCrop.choose(image, w, h, report))
    }

    @Test fun splitEdgeIsPreservedButOtherEdgesStillNeedEvidence() {
        for (seam in listOf(0, w - 1)) {
            val data = sheet()
            for (y in 32..287) for (x in 0..25) {
                data[y * w + (if (seam == 0) x else w - 1 - x)] = 210.toByte()
            }
            assertNull(crop(data))
            val report = PaperAnalysis.inspectSplit(data, w, h, seam)
            val f = requireNotNull(AutoCrop.choose(data, w, h, report, seam))
            if (seam == 0) {
                assertEquals(0.0, f.tl.x, 0.0)
                assertEquals(0.0, f.bl.x, 0.0)
            } else {
                assertEquals(1.0, f.tr.x, 0.0)
                assertEquals(1.0, f.br.x, 0.0)
            }
            data[w / 2] = 215.toByte()
            assertNull(PaperAnalysis.inspectSplit(data, w, h, seam).frame)
        }
    }

    private fun gray(v: Int) = -16777216 or (v * 0x010101)

    private fun enhance(input: IntArray, mode: ScanMode, width: Int = w): IntArray {
        val out = input.clone()
        ScanTone.apply(width, input.size / width, mode,
            { y, row -> out.copyInto(row, 0, y * width, (y + 1) * width) },
            { y, row -> row.copyInto(out, y * width) })
        return out
    }

    @Test fun unevenPaperRedSealAndFinePrint() {
        val image = IntArray(w * h) { gray(160 + (it % w) / 3) }
        for (x in 32..207) image[80 * w + x] = gray(90)
        for (y in 78..83) image[y * w + 33] = gray(90)
        val stamp = 100 * w + 126
        image[stamp] = 0xffc13542.toInt()
        image[stamp + 1] = 0xfffbd4d4.toInt()
        val color = enhance(image, ScanMode.COLOR)
        assertTrue((color[stamp + 1] ushr 16 and 255) - (color[stamp + 1] and 255) >= 35)
        assertTrue((color[stamp] ushr 16 and 255) - (color[stamp] and 255) > 100)
        val mono = enhance(image, ScanMode.GRAY)
        assertEquals(mono[stamp] and 255, mono[stamp] ushr 16 and 255)
        assertTrue((mono[80 * w + 100] and 255) < 90 + 10)
        for (x in 0 until w) assertTrue((mono[x] and 255) >= 240)
        val bw = enhance(image, ScanMode.BW)
        assertTrue(bw.all { it == -1 || it == gray(0) })
        for (x in 32..207) assertEquals(gray(0), bw[80 * w + x])
        for (y in 78..83) assertEquals(gray(0), bw[y * w + 33])
        assertEquals(-1, bw[0])
    }

    @Test fun localThresholdAndScratchBudget() {
        val image = IntArray(w * h) { gray(if (it % w < 96) 160 else 230) }
        image[40] = gray(160)
        image[190] = gray(160)
        val bw = enhance(image, ScanMode.BW)
        assertEquals(-1, bw[40])
        assertEquals(gray(0), bw[190])
        assertTrue(ScanTone.scratch(4000, 3000) < 256 * 1024)
        assertEquals(-1, enhance(intArrayOf(-1), ScanMode.GRAY, 1).single())
    }

    @Test fun repeatFromSourceProducesIdenticalGeometryAndPixelsAcrossStyleChanges() {
        for (source in listOf(sheet(skew = 18, bow = 8), sheet(205), sheet(finger = true))) {
            val immutable = source.clone()
            val pixels = IntArray(source.size) { gray(source[it].toInt() and 255) }
            val first = crop(source)
            fun render(mode: ScanMode): IntArray {
                val next = crop(source)
                assertEquals(first, next)
                val warp = next?.let { PaperWarp(it) }
                val (width, height) = warp?.size(w, h) ?: (w to h)
                val base = if (warp == null) pixels.clone() else IntArray(width * height).also { out ->
                    warp.render(pixels, w, h) { y, row -> row.copyInto(out, y * width) }
                }
                return if (mode == ScanMode.ORIGINAL) base else enhance(base, mode, width)
            }
            val reference = ScanMode.values().associateWith { render(it) }
            assertFalse(reference.getValue(ScanMode.BW).contentEquals(reference.getValue(ScanMode.ORIGINAL)))
            for (mode in ScanMode.values().reversed()) {
                assertArrayEquals(reference.getValue(mode), render(mode))
            }
            assertArrayEquals(immutable, source)
        }
    }

    @Test fun syntheticPageTiming() {
        val pixels = IntArray(1200 * 1600) { gray(if (it / 1200 % 32 == 0) 45 else 202) }
        val startWarp = System.nanoTime()
        val warp = PaperWarp(requireNotNull(crop(sheet(skew = 18, bow = 8))))
        var lines = 0
        warp.render(pixels, 1200, 1600) { _, _ -> lines++ }
        assertEquals(warp.size(1200, 1600).second, lines)
        println("BE-05 JVM 1200x1600 detection+warp " + (System.nanoTime() - startWarp) / 1_000_000.0 + " ms/page")
        for (mode in listOf(ScanMode.COLOR, ScanMode.GRAY, ScanMode.BW)) {
            val start = System.nanoTime()
            val result = enhance(pixels, mode, 1200)
            println("BE-05 JVM 1200x1600 $mode " + (System.nanoTime() - start) / 1_000_000.0 + " ms/page")
            assertTrue(result[0] != result[1200])
        }
    }
}
