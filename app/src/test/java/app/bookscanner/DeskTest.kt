package app.bookscanner

import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class DeskTest {
    @Test fun wordXmlEscapesAndPaginates() {
        val out = ByteArrayOutputStream()
        TextDocument.write(out,true,3) { listOf("中文 <&>\t\u0000😀","","尾页")[it] }
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val names = mutableListOf<String>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names.add(entry.name)
                val doc = parser.parse(zip.readBytes().inputStream())
                if (entry.name == "word/document.xml") {
                    assertEquals(2,doc.getElementsByTagName("w:br").length)
                    assertEquals(1,doc.getElementsByTagName("w:tab").length)
                    assertTrue(doc.documentElement.textContent.contains("中文 <&>😀尾页"))
                }
            }
        }
        assertEquals(listOf("[Content_Types].xml","_rels/.rels","word/document.xml"),names)
    }

    @Test fun textPreservesOrderAndBlankPages() {
        val out = ByteArrayOutputStream()
        TextDocument.write(out,false,3) { listOf("甲","","乙")[it] }
        assertEquals("甲\n\u000c\n\n\u000c\n乙",out.toString("UTF-8"))
        assertEquals(listOf(4,0,1,2),TextDocument.range("5，1-3,2",5))
        for (s in listOf("1-0", "0","1,6","", "1-3-5","-1","5-2"))
            assertTrue(runCatching { TextDocument.range(s,5) }.isFailure)
    }

    @Test fun readerSplitsSentencesWithoutBreakingDecimalOrEmoji() {
        val text = "文".repeat(1799)+"😀"
        assertEquals(listOf("第1.5页。","Hello!","再见？"),TextDocument.sentences("第1.5页。 Hello!\n再见？"))
        assertEquals(listOf(text,"甲"),TextDocument.sentences(text+"甲"))
    }

    @Test fun cleanupRestrictsSkinToMarginAndSeparatesInkFromRed() {
        val skin = 0xffe29e79.toInt()
        val p = IntArray(200*200) { i ->
            if (i%200 in 0..20 && i/200 in 80..130 || i%200 in 80..100 && i/200 in 50..90) skin else -1
        }
        val mask = PaperTools.fingerMask(p,200,200)
        assertTrue(mask[200*100+10])
        assertFalse(mask[200*65+90])
        val red = 0xffc42411.toInt()
        assertEquals(red, PaperTools.adjust(red,PaperTools.Filter.INK))
        assertEquals(-1,PaperTools.adjust(red,PaperTools.Filter.RED))
        assertEquals(-1,PaperTools.adjust(0xff1266cc.toInt(),PaperTools.Filter.INK))
        assertEquals(0xff222222.toInt(),PaperTools.adjust(0xff222222.toInt(),PaperTools.Filter.PENCIL))
    }

    @Test fun deskewRejectsBlankAndRecoversSlopedRows() {
        val image = IntArray(400*400) { -1 }
        assertEquals(0f,PaperTools.straighten(image,400,400),0f)
        for (line in 60..330 step 24) for (x in 40..360) for (k in 0..3)
            image[(line+k+(x*tan(Math.toRadians(4.0))).roundToInt())*400+x] = 0xff000000.toInt()
        assertEquals(-4f, PaperTools.straighten(image,400,400),0.25f)
    }
}
