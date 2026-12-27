package app.bookscanner.backend

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class PageEdgesTest {
    private val w = 900
    private val h = 1300
    private val paper = 0xffdcdad4.toInt()
    private val dark = 0xff303030.toInt()

    /** 左页：外缘在左且是斜的，外面露出下层书边；上下是木桌面。 */
    private fun edge(y: Int) = 70 + 30.0 * y / h
    private fun leftPage(): IntArray = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        val e = edge(y)
        val row = (y - 160) / 40
        val inside = (y - 160) % 40
        when {
            y < 50 + x / 60 || y >= h - 50 -> 0xffa06030.toInt()
            abs(x - e) < 1.5 -> 0xff8c8a86.toInt()
            x < e && ((e - x).toInt() % 16) < 2 -> 0xffa8a6a2.toInt()
            y >= 160 && row < 24 && inside < 18 && x in 180 until 840 && x % 24 < 19 &&
                (inside % 8 < 3 || x % 24 in 8..10) -> dark
            else -> paper
        }
    }

    private fun mirror(a: IntArray) = IntArray(a.size) { a[it / w * w + w - 1 - it % w] }

    @Test fun slantedOuterEdgeIsStraightenedAndTheStackBelowIsCutOff() {
        for (right in listOf(false, true)) {
            val image = leftPage().let { if (right) mirror(it) else it }
            val side = if (right) PageFinish.Side.RIGHT_PAGE else PageFinish.Side.LEFT_PAGE
            val plan = PageFinish.plan(image, w, h, side)!!
            val cut = if (right) plan.right else plan.left
            assertTrue("cut $cut", cut in 0.06..0.13)
            assertEquals(0.0, if (right) plan.left else plan.right, 0.0)
            val at = DoubleArray(2)
            for (k in 1..9) {
                plan.source(if (right) 1 - cut else cut, k / 10.0, at)
                val x = (if (right) 1 - at[0] else at[0]) * w
                val gap = x - edge((at[1] * h).toInt())
                // 裁线处处贴着外缘内侧，不露出下层书边
                assertTrue("row $k gap $gap", gap in 0.5..13.0)
            }
            // 正文不挪动
            plan.source(0.5, 0.5, at)
            assertEquals(0.5, at[0], 1e-9)
            assertEquals(0.5, at[1], 0.003)
            assertTrue(plan.top in 0.03..0.08 && plan.bottom in 0.03..0.08)
        }
    }

    // ---- 手指与残留 ----

    private val sw = 600
    private val sh = 800
    private fun textPage(paint: (Int, Int) -> Int?): IntArray = IntArray(sw * sh) { i ->
        val x = i % sw
        val y = i / sw
        paint(x, y) ?: if (y in 80 until 740 && y % 26 < 11 && x in 60 until 520 && x % 15 < 11 &&
            (y % 26 % 5 < 2 || x % 15 in 4..6)) dark else paper
    }
    private fun print(a: IntArray): IntArray {
        // 与实际流程一样，文字识别用较大的图
        val bw = sw * 7 / 4
        val bh = sh * 7 / 4
        val big = IntArray(bw * bh) { FingerRemoval.luma(a[it / bw * 4 / 7 * sw + it % bw * 4 / 7]) }
        return PageFinish.print(big, bw, bh, sw, sh)
    }

    @Test fun fingerOnTheCornerIsRemovedAndNearbyPrintIsKept() {
        val skin = 0xffc98f78.toInt()
        val clean = textPage { _, _ -> null }
        val a = textPage { x, y -> if (hypot((x - 580) / 42.0, (y - 790) / 62.0) < 1) skin else null }
        val found = FingerRemoval.detect(a, sw, sh, print(a))
        assertNotNull(found)
        val out = a.clone()
        found!!.fillAll(out, sw, sh)
        for (i in out.indices) assertNotEquals("skin left at ${i % sw},${i / sw}", skin, out[i])
        for (i in out.indices) if (clean[i] == dark && a[i] == dark) assertEquals("print ${i % sw},${i / sw}", dark, out[i])
    }

    @Test fun smallLeftoversAreCleanedButPrintRulesAndPicturesStay() {
        val desk = 0xffa06030.toInt()
        val a = textPage { x, y ->
            when {
                x + y < 30 -> desk
                x == 300 && y < 60 -> dark
                else -> null
            }
        }
        val out = a.clone()
        val found = BorderTidy.detect(a, sw, sh, print(a))
        assertNotNull(found)
        found!!.fillAll(out, sw, sh)
        assertTrue(out.none { it == desk })
        for (i in out.indices) if (a[i] == dark) assertEquals("${i % sw},${i / sw}", dark, out[i])

        val picture = textPage { x, y -> if (x > 380 && y < 300) 0xff3f7a4a.toInt() else null }
        assertNull(BorderTidy.detect(picture, sw, sh, print(picture)))
        assertNull(BorderTidy.detect(textPage { _, _ -> null }, sw, sh, print(textPage { _, _ -> null })))
    }

    /** V-24：书脊处的书签带、页边细线去掉；没拍全的一侧原样保留。 */
    @Test fun ribbonAndEdgeLinesGoButTheCutSideStays() {
        val silk = 0xffd08a40.toInt()
        val a = textPage { x, _ -> if (x < sw * 0.03) silk else if (x >= sw - 2) dark else null }
        val left = FingerRemoval.Side.LEFT
        val out = a.clone()
        BorderTidy.detect(a, sw, sh, print(a), left)!!.fillAll(out, sw, sh)
        assertTrue(out.none { it == silk })
        assertTrue((0 until sh).none { out[it * sw + sw - 1] == dark })

        val cut = a.clone()
        BorderTidy.detect(a, sw, sh, print(a), left, cut = true)!!.fillAll(cut, sw, sh)
        assertTrue(cut.none { it == silk })
        for (y in 0 until sh) assertEquals(a[y * sw + sw - 1], cut[y * sw + sw - 1])
    }
}
