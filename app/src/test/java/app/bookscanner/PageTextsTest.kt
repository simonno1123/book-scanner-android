package app.bookscanner

import app.bookscanner.backend.OcrLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

class PageTextsTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun line(text: String, top: Int, h: Int = 20, conf: Float? = 0.9f) =
        OcrLine(text, 10, top, 300, top + h, conf)

    @Test fun linesRoundTripIncludingMissingConfidence() {
        val lines = listOf(line("第一行 A&B", 10), line("第二行", 35, conf = null))
        assertEquals(lines.map { it.copy(confidence = it.confidence?.let { c -> Math.round(c * 10000) / 10000f }) },
            PageTextFormat.parseLines(PageTextFormat.serializeLines(lines)))
    }

    @Test fun parseSkipsMalformedRows() {
        val good = PageTextFormat.serializeLines(listOf(line("好", 0)))
        val parsed = PageTextFormat.parseLines("垃圾\n1\t2\t3\n$good\n5\t5\t1\t1\t\t反向框\n")
        assertEquals(listOf("好"), parsed.map { it.text })
    }

    @Test fun textBreaksParagraphsOnLargeGaps() {
        val lines = listOf(line("甲", 0), line("乙", 25), line("丙", 100), line("丁", 125))
        assertEquals("甲\n乙\n\n丙\n丁", PageTextFormat.toText(lines))
        assertEquals("", PageTextFormat.toText(emptyList()))
    }

    @Test fun txtHasPageHeadersAndMarksEmptyPages() {
        val txt = PageTextFormat.toTxt(listOf("第一页内容\n", null, "  "))
        assertTrue(txt.startsWith("【第 1 页】\n第一页内容\n\n【第 2 页】\n（本页未识别出文字）"))
        assertTrue(txt.contains("【第 3 页】\n（本页未识别出文字）"))
    }

    @Test fun storeSavesEditsAndPrunesStalePages() {
        val texts = PageTexts(File(tmp.root, "text"))
        val p1 = File(tmp.root, "p_00001.jpg")
        val p2 = File(tmp.root, "p_00002.jpg")
        assertNull(texts.text(p1))
        texts.saveRecognition(p1, listOf(line("识别", 0)))
        assertEquals("识别", texts.text(p1))
        assertFalse(texts.isEdited(p1))
        texts.saveEdited(p1, "改过的")
        assertEquals("改过的", texts.text(p1))
        assertTrue(texts.isEdited(p1))
        assertEquals(listOf("识别"), texts.lines(p1)!!.map { it.text })
        texts.saveRecognition(p2, listOf(line("二", 0)))
        texts.prune(setOf(p2.name))
        assertNull(texts.text(p1))
        assertFalse(texts.isEdited(p1))
        assertEquals("二", texts.text(p2))
        texts.saveRecognition(p2, listOf(line("重新识别", 0)))
        assertFalse(texts.isEdited(p2))
    }

    @Test fun carryMovesTextToReplacementPageAndKeepsOriginal() {
        val texts = PageTexts(File(tmp.root, "text"))
        val old = File(tmp.root, "p_00001.jpg")
        val new = File(tmp.root, "p_00002.jpg")
        val none = File(tmp.root, "p_00003.jpg")
        texts.saveRecognition(old, listOf(line("甲", 10), line("乙", 40)))
        texts.carry(old, new) { lines -> lines.map { it.copy(top = it.top + 1, bottom = it.bottom + 1) } }
        assertEquals(listOf(11, 41), texts.lines(new)!!.map { it.top })
        assertEquals(texts.text(old), texts.text(new))
        assertFalse(texts.isEdited(new))
        assertEquals(listOf(10, 40), texts.lines(old)!!.map { it.top })

        texts.saveEdited(old, "改过")
        texts.carry(old, new) { it }
        assertEquals("改过", texts.text(new))
        assertTrue(texts.isEdited(new))

        // 原页没有文字：新页也没有
        texts.carry(none, File(tmp.root, "p_00004.jpg")) { it }
        assertNull(texts.text(File(tmp.root, "p_00004.jpg")))
    }

    @Test fun docxIsAZipWithEscapedParagraphsAndPageBreaks() {
        val out = ByteArrayOutputStream()
        DocxWriter.write(listOf("甲 & <乙>\n第二段", null, "第三页"), out, "书名")
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                entries[e.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.keys.containsAll(listOf("[Content_Types].xml", "_rels/.rels", "word/document.xml", "word/styles.xml")))
        val doc = entries.getValue("word/document.xml")
        assertTrue(doc.contains("甲 &amp; &lt;乙&gt;"))
        assertTrue(doc.contains(">第二段<"))
        assertEquals(2, Regex("<w:pageBreakBefore/>").findAll(doc).count())
        assertTrue(entries.getValue("docProps/core.xml").contains("<dc:title>书名</dc:title>"))
    }

    @Test fun escapeDropsControlCharacters() {
        assertEquals("ab c", DocxWriter.escape("a\u0001b\tc"))
    }
}
