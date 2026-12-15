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

    private val x = "p_00010.jpg"
    private val y = "p_00011.jpg"

    @Test fun replaceGroupKeepsEachLogicalPagePosition() {
        assertEquals(listOf(a, x, y, d), PageOrder.replaceGroup(listOf(a, b, c, d), listOf(b, c), listOf(x, y)))
        // 组内两页被调过序、不相邻时仍各自原位替换
        assertEquals(listOf(x, a, y), PageOrder.replaceGroup(listOf(b, a, c), listOf(b, c), listOf(x, y)))
    }

    @Test fun replaceGroupWithFewerOutputsRemovesExtraAndUndoRestores() {
        val after = PageOrder.replaceGroup(listOf(a, b, c, d), listOf(b, c), listOf(x))
        assertEquals(listOf(a, x, d), after)
        assertEquals(listOf(a, b, c, d), PageOrder.replaceGroup(after, listOf(x), listOf(b, c)))
    }

    @Test fun replaceGroupWithMoreOutputsInsertsAfterAndUndoRestores() {
        val after = PageOrder.replaceGroup(listOf(a, b, c), listOf(b), listOf(x, y))
        assertEquals(listOf(a, x, y, c), after)
        assertEquals(listOf(a, b, c), PageOrder.replaceGroup(after, listOf(x, y), listOf(b)))
    }

    @Test fun replaceGroupIgnoresUnlistedNewFilesAndMissingOlds() {
        // 新图片已写盘但尚未进清单时，resolve 会把它们排在末尾
        assertEquals(listOf(a, x, y, c), PageOrder.replaceGroup(listOf(a, b, c, x, y), listOf(b), listOf(x, y)))
        assertEquals(listOf(a, c, x), PageOrder.replaceGroup(listOf(a, c), listOf(b), listOf(x)))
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
