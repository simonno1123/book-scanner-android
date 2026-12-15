package app.bookscanner

import app.bookscanner.processing.CaptureKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureGroupsTest {

    private val a = "p_00001.jpg"
    private val b = "p_00002.jpg"
    private val c = "p_00003.jpg"

    @Test fun recordBindsSlotsByProcessorOrder() {
        // 右页优先时处理器先输出右页：#1 是右页，存为 b；#2 是左页，存为 a
        val key = CaptureFlow.key("cap", spread = true)
        val g = CaptureGroups.record(emptyMap(), key, mapOf("cap#1" to b, "cap#2" to a))
        assertEquals(CaptureGroups.Entry("cap", 0, 1), g[b])
        assertEquals(CaptureGroups.Entry("cap", 0, 2), g[a])
        // 成员按组内序号排列，与书架位置无关
        assertEquals(listOf(b, a), CaptureGroups.members(g, a, listOf(a, b, c)))
    }

    @Test fun serializeRoundTripAndBadLinesSkipped() {
        val g = CaptureGroups.record(emptyMap(), CaptureKey("cap", 3, "x", "y"), mapOf("x" to a, "y" to b))
        assertEquals(g, CaptureGroups.parse(CaptureGroups.serialize(g)))
        val text = "$a\tcap\t0\t1\nbroken\n$b\t\t0\t1\n$c\tcap\t-1\t1\n$c\tcap\t0\t0\n"
        assertEquals(setOf(a), CaptureGroups.parse(text).keys)
        assertTrue(CaptureGroups.parse(null).isEmpty())
    }

    @Test fun ungroupedOrDeletedPageIsSingle() {
        val g = CaptureGroups.record(emptyMap(), CaptureFlow.key("cap", true), mapOf("cap#1" to a, "cap#2" to b))
        assertEquals(listOf(c), CaptureGroups.members(g, c, listOf(a, b, c)))
        // 同组另一页已删除（不在页序中）
        assertEquals(listOf(a), CaptureGroups.members(g, a, listOf(a, c)))
        assertEquals(emptyList<String>(), CaptureGroups.members(g, "gone.jpg", listOf(a)))
        assertEquals(listOf(b), CaptureGroups.members(CaptureGroups.remove(g, listOf(a)), b, listOf(a, b)))
    }

    @Test fun onlySameCaptureAndRevisionAreMembers() {
        var g = CaptureGroups.record(emptyMap(), CaptureFlow.key("cap", true), mapOf("cap#1" to a, "cap#2" to b))
        // 只重拍了 b：b 换成新拍摄组，a 单独留下
        g = CaptureGroups.record(g, CaptureFlow.key("new", false), mapOf("new#1" to b))
        assertEquals(listOf(a), CaptureGroups.members(g, a, listOf(a, b)))
        // 重新处理沿用 captureId、版本加一，不与旧版本混成一组
        g = CaptureGroups.record(g, CaptureFlow.key("cap", false, revision = 1), mapOf("cap#1" to c))
        assertEquals(listOf(c), CaptureGroups.members(g, c, listOf(a, b, c)))
    }
}
