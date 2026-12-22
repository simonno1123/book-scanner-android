package app.bookscanner.backend

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class PageFinishTest {
    private val w = 900
    private val h = 1300

    /** 弯曲的书页：上下露出桌面，文字行随 [curve]（像素）起伏。 */
    private fun page(lines: Int = 24, desk: Int = 50, curve: (Double) -> Double): IntArray {
        val a = IntArray(w * h)
        for (x in 0 until w) {
            val d = curve(x / (w - 1.0))
            for (y in 0 until h) {
                val v = y - d
                var c = if (v < desk || v > h - desk) 0xffa06030.toInt() else 0xffd8d6d0.toInt()
                val row = ((v - 160) / 40).toInt()
                val inside = (v - 160) - row * 40
                // 笔画：每字 20 像素宽，中间留空
                if (v >= 160 && row < lines && inside < 18 && x in 110 until 790 && x % 24 < 19 &&
                    (inside.toInt() % 8 < 3 || x % 24 in 8..10)) c = 0xff303030.toInt()
                a[y * w + x] = c
            }
        }
        return a
    }

    private fun residual(plan: PageFinish.Plan, curve: (Double) -> Double): Double {
        var worst = 0.0
        for (row in 0..5) {
            val y = 0.2 + row * 0.1
            val e = (12..86).map { val u = it / 100.0; (y + plan.at(u, y)) * h - curve(u) }
            worst = maxOf(worst, e.max() - e.min())
        }
        return worst
    }

    @Test fun curvedLinesBecomeStraightAndTheDeskIsTrimmed() {
        val shapes = listOf<(Double) -> Double>(
            { u -> 34 * u * u * u }, { u -> 30 * (1 - u) * (1 - u) }, { u -> 36 * u * (1 - u) }, { u -> 24 * u - 12 }
        )
        for ((i, curve) in shapes.withIndex()) {
            val plan = PageFinish.plan(page(curve = curve), w, h)
            assertNotNull("shape $i", plan)
            val left = residual(plan!!, curve)
            assertTrue("shape $i residual $left", left < 4.0)
            // 桌面约占上下各 3.8%：须裁掉，且不越过文字（首行约在 12%）
            assertTrue("shape $i top ${plan.top}", plan.top in 0.02..0.10)
            assertTrue("shape $i bottom ${plan.bottom}", plan.bottom in 0.02..0.10)
            assertTrue(plan.left < 0.01 && plan.right < 0.01)
        }
    }

    @Test fun pagesWithoutEnoughTextAreLeftAlone() {
        assertNull(PageFinish.plan(page(lines = 0) { 0.0 }, w, h))
        assertNull(PageFinish.plan(page(lines = 3) { 20 * it }, w, h))
        assertNull(PageFinish.plan(IntArray(w * h) { if ((it % w / 90 + it / w / 90) % 2 == 0) -1 else 0xff404040.toInt() }, w, h))
    }

    @Test fun flatPageStaysFlat() {
        val plan = PageFinish.plan(page { 0.0 }, w, h)!!
        assertTrue("shift ${plan.maxShift}", plan.maxShift < 0.002)
        assertTrue(abs(plan.at(0.3, 0.4)) < 0.002)
    }
}
