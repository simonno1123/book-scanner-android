package app.bookscanner

import org.junit.Assert.assertEquals
import org.junit.Test

class PageOrderTest {

    private val a = "p_00001.jpg"
    private val b = "p_00002.jpg"
    private val c = "p_00003.jpg"
    private val d = "p_00004.jpg"

    @Test fun legacyWithoutManifestSortsByName() {
        assertEquals(listOf(a, b, c), PageOrder.resolve(null, listOf(c, a, b)))
    }

    @Test fun manifestOrderWinsAndMissingFilesAreDropped() {
        val manifest = "$c\n$a\n$d\n"            // d 已不在磁盘上
        assertEquals(listOf(c, a, b), PageOrder.resolve(manifest, listOf(a, b, c)))  // b 未登记，排到末尾
    }

    @Test fun duplicateAndBlankLinesAreIgnored() {
        assertEquals(listOf(b, a), PageOrder.resolve("$b\n\n$b\n $a \n", listOf(a, b)))
    }

    @Test fun serializeRoundTrip() {
        val order = listOf(c, a, b)
        assertEquals(order, PageOrder.resolve(PageOrder.serialize(order), listOf(a, b, c)))
    }

    @Test fun insertAtPositionAndClamp() {
        assertEquals(listOf(a, d, b), PageOrder.insert(listOf(a, b), d, 1))
        assertEquals(listOf(d, a, b), PageOrder.insert(listOf(a, b), d, -5))
        assertEquals(listOf(a, b, d), PageOrder.insert(listOf(a, b), d, 99))
        assertEquals(listOf(a, b, d), PageOrder.insert(listOf(a, b), d, null))
    }

    @Test fun replaceKeepsPosition() {
        assertEquals(listOf(a, d, c), PageOrder.replace(listOf(a, b, c), b, d))
    }

    @Test fun replaceMissingAppends() {
        assertEquals(listOf(a, c, d), PageOrder.replace(listOf(a, c), b, d))
    }

    @Test fun moveForwardAndBackward() {
        assertEquals(listOf(b, c, a), PageOrder.move(listOf(a, b, c), 0, 2))
        assertEquals(listOf(c, a, b), PageOrder.move(listOf(a, b, c), 2, 0))
        assertEquals(listOf(a, b, c), PageOrder.move(listOf(a, b, c), 5, 0))
    }

    @Test fun nextNumberIgnoresOrderAndGaps() {
        assertEquals(1, PageOrder.nextNumber(emptyList()))
        assertEquals(8, PageOrder.nextNumber(listOf("p_00007.jpg", a)))
    }
}
