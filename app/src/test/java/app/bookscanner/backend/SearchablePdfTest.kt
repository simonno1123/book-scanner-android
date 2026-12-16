package app.bookscanner.backend

import app.bookscanner.Exporter
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

class SearchablePdfTest {
    @get:Rule val folder = TemporaryFolder()

    private fun jpeg(): File {
        val file = folder.newFile()
        val image = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 400) for (y in 0 until 200) {
            image.setRGB(x, y, if (x < 200) 0xffffcc else 0x112244)
        }
        check(ImageIO.write(image, "jpg", file))
        return file
    }

    private fun line(value: String) = OcrLine(value, 40, 20, 360, 60, 0.91f)

    private fun pdf(lines: List<OcrLine>?): ByteArray {
        val out = ByteArrayOutputStream()
        val file = jpeg()
        val empty = Exporter.writePages(listOf(file), out, {}, { it.read(); 400 to 200 },
            if (lines == null) null else { input, _, _ ->
                assertArrayEquals(file.readBytes(), input.readBytes())
                lines
            })
        assertEquals(if (lines != null && lines.isEmpty()) 1 else 0, empty)
        return out.toByteArray()
    }

    @Test fun extractChineseDatesAmountsAndNonBmpWithoutChangingImage() {
        val label = "王明𠮷2026-12-15金额105,000.00元(模拟)"
        val searchable = pdf(listOf(line(label)))
        PDDocument.load(searchable).use { doc ->
            assertEquals(label, PDFTextStripper().getText(doc).trim())
            val page = PDFRenderer(doc).renderImage(0)
            PDDocument.load(pdf(null)).use { plain ->
                val original = PDFRenderer(plain).renderImage(0)
                fun pixels(img: BufferedImage) =
                    img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
                assertArrayEquals(pixels(original), pixels(page))
                assertTrue(PDFTextStripper().getText(plain).isBlank())
            }
        }
    }

    @Test fun switchFontsWithoutLosingCharacters() {
        val text = (0 until 280).map { (0x4e00 + it).toChar() }.joinToString("")
        PDDocument.load(pdf(listOf(line(text)))).use { doc ->
            assertEquals(text, PDFTextStripper().getText(doc).trim())
        }
    }

    @Test fun flipImageYAxisAndEscapePdfOperators() {
        val objects = mutableListOf<String>()
        val layer = PdfTextLayer.build(listOf(line(")Tj(")), 400, 200, 600.0, 300.0) {
            objects.add(it)
            objects.size
        }
        assertTrue(layer.commands.contains("3 Tr"))
        assertTrue(layer.commands.contains("120.000000 0 0 60.000000 60.000000 222.000000 Tm"))
        assertFalse(layer.commands.contains(")Tj("))
        assertTrue(objects.any { "/ToUnicode" in it })
    }

    @Test fun noTextRetainsImageAndReportsCount() {
        PDDocument.load(pdf(emptyList())).use {
            assertEquals(1, it.numberOfPages)
            assertTrue(PDFTextStripper().getText(it).isBlank())
        }
    }

    @Test fun rejectInvalidResults() {
        assertThrows(IllegalArgumentException::class.java) { line(" ") }
        assertThrows(IllegalArgumentException::class.java) { line("甲").copy(confidence = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) { line("甲").copy(top = 60) }
        assertThrows(IllegalStateException::class.java) { pdf(listOf(line("甲").copy(right = 401))) }
        assertThrows(IllegalStateException::class.java) { pdf(listOf(line("\uD800"))) }
    }

    @Test fun pageLocalMapsStayInOrder() {
        val out = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        val values = listOf("乙页", "甲页")
        Exporter.writePages(listOf(jpeg(), jpeg()), out, { progress.add(it) }, { 400 to 200 }) {
                _, _, _ -> listOf(line(values[progress.size]))
        }
        PDDocument.load(out.toByteArray()).use {
            assertEquals(2, it.numberOfPages)
            assertEquals(values, PDFTextStripper().getText(it).trim().lines())
        }
        assertEquals(listOf(1, 2), progress)
    }

    @Test fun failureDoesNotSilentlySwitchToImagePdf() {
        val done = mutableListOf<Int>()
        val error = assertThrows(IllegalStateException::class.java) {
            Exporter.writePages(listOf(jpeg(), jpeg()), ByteArrayOutputStream(), { done.add(it) },
                { 400 to 200 }) { _, _, _ ->
                if (done.isNotEmpty()) error("model unavailable")
                listOf(line("甲"))
            }
        }
        assertTrue(error.message!!.contains("第 2 页"))
        assertEquals(listOf(1), done)
    }
}
