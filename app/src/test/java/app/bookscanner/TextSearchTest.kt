package app.bookscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSearchTest {

    @Test fun ignoresWhitespaceAndCase() {
        val text = "申请 执行人提交\n银行交易明细。Bank Statement"
        val hits = TextSearch.find(text, "执行人提交银行")
        assertEquals(1, hits.size)
        assertEquals("执行人提交\n银行", text.substring(hits[0].start, hits[0].end))
        assertEquals(1, TextSearch.find(text, "bank state").size)
    }

    @Test fun findsAllNonOverlappingHitsUpToLimit() {
        val text = "甲乙甲乙甲乙"
        assertEquals(listOf(0, 2, 4), TextSearch.find(text, "甲乙").map { it.start })
        assertEquals(2, TextSearch.find(text, "甲乙", limit = 2).size)
        assertTrue(TextSearch.find(text, "  ").isEmpty())
        assertTrue(TextSearch.find("", "甲").isEmpty())
    }

    @Test fun snippetCollapsesWhitespaceAndMarksTruncation() {
        val text = "前".repeat(30) + "关键\n词" + "后".repeat(30)
        val hit = TextSearch.find(text, "关键词", context = 3).single()
        assertEquals("…前前前关键 词后后后…", hit.snippet)
    }

    @Test fun readAloudChunksByParagraphAndSentence() {
        val long = "一二三四五。".repeat(5)
        val parts = ReadAloud.chunks("第一段\n续行\n\n$long", max = 12)
        assertEquals("第一段 续行", parts[0])
        assertTrue(parts.drop(1).all { it.length <= 12 })
        assertEquals(long, parts.drop(1).joinToString(""))
        assertTrue(ReadAloud.chunks("  \n\n ").isEmpty())
    }
}
