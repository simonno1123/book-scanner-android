package app.bookscanner.backend

import org.junit.Assert.*
import org.junit.Test

class BookSpreadTest {
    private fun p(x: Double, y: Double) = PaperPoint(x, y)
    private fun reading(spread: Double, vertical: Boolean, vararg v: Double) = BookSpread.Reading(
        spread, vertical, List(4) { p(v[2 * it], v[2 * it + 1]) }, p(v[8], v[9]), p(v[10], v[11])
    )
    private fun found(confidence: Double, vararg v: Double) =
        PageDetector.Result(PaperFrame(p(v[0], v[1]), p(v[2], v[3]), p(v[4], v[5]), p(v[6], v[7])), confidence)

    /** 与 book-ml 项目自带样例的官方输出核对，确认纯 Kotlin 执行器算得对。 */
    @Test fun modelMatchesTheReferenceOutput() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/bookml/spread.gray")).use { it.readBytes() }
        val luma = IntArray(360 * 480) { bytes[it].toInt() and 255 }
        val start = System.nanoTime()
        val r = BookSpread.read(luma, 360, 480)
        println("V-20 model JVM " + (System.nanoTime() - start) / 1_000_000 + " ms")
        val want = doubleArrayOf(
            0.02406, 0.16373, 0.90615, 0.11998, 0.97339, 0.48774, 0.09747, 0.59391, 0.49998, 0.14743, 0.56962, 0.53357
        )
        val got = (r.outline + r.top + r.bottom).flatMap { listOf(it.x, it.y) }
        assertTrue(r.vertical)
        assertEquals(0.96996 + 0.01013, r.spread, 0.001)
        for (i in want.indices) assertEquals("value $i", want[i], got[i], 0.001)
    }

    /** 坐标取自实拍：整本入画、只拍到一页半两种情况。 */
    @Test fun fullAndPartialSpreadsSplitAtTheFold() {
        val full = BookSpread.plan(
            reading(0.977, true, .201, .333, .810, .315, .834, .645, .191, .642, .508, .327, .506, .650),
            found(.53, .198, .320, .840, .315, .844, .664, .195, .657)
        )!!
        assertEquals(.507f, full.splitAt, .001f)
        val regions = SplitPlanner.plan(3060, 4080, full.splitAt, false)
        val l = BookSpread.half(full, regions[0], 3060, 4080)!!
        val r = BookSpread.half(full, regions[1], 3060, 4080)!!
        assertFalse(l.cut || r.cut)
        assertTrue(l.frame.tr.x > .99 && r.frame.tl.x < .01)
        assertTrue(l.frame.tl.x in .33.. .40 && r.frame.tr.x in .65.. .72)
        assertTrue(l.frame.tl.y < .320 && l.frame.bl.y > .657)

        // 模型的外框在这张上是歪的，必须采用检测器的外框
        val partial = BookSpread.plan(
            reading(0.917, true, .289, .221, .846, .259, .665, .620, .264, .722, .767, .210, .763, .715),
            found(.72, .267, .208, 1.0, .158, 1.0, .754, .254, .727)
        )!!
        assertEquals(.765f, partial.splitAt, .001f)
        assertEquals(.267, partial.book!!.tl.x, 1e-9)
        val parts = SplitPlanner.plan(3060, 4080, partial.splitAt, false).map { BookSpread.half(partial, it, 3060, 4080)!! }
        assertFalse(parts[0].cut)
        assertTrue(parts[1].cut)
    }

    @Test fun disagreementKeepsTheFoldButDropsTheOutline() {
        val r = reading(0.917, true, .289, .221, .846, .259, .665, .620, .264, .722, .767, .210, .763, .715)
        // 检测器只框住了左页，或没找到：不采信歪的模型外框
        for (d in listOf(null, found(.9, .267, .208, .760, .180, .760, .740, .254, .727))) {
            val plan = BookSpread.plan(r, d)!!
            assertNull(plan.book)
            assertNull(BookSpread.half(plan, PageRegion(0, 0, 100, 200), 200, 200))
        }
    }

    @Test fun uncertainOrSidewaysBooksAreLeftToThePreviewLine() {
        val v = doubleArrayOf(.2, .3, .8, .3, .8, .7, .2, .7, .5, .3, .5, .7)
        assertNull(BookSpread.plan(reading(.4, true, *v), null))
        assertNull(BookSpread.plan(reading(.95, false, *v), null))
        assertNotNull(BookSpread.plan(reading(.95, true, *v), null)!!.book)
    }

    /** V-23：手指挡住书脊下端时模型会看偏；两页亮度相同、只有冷暖差别也要找得到。 */
    @Test fun spineIsCorrectedFromThePhotoAndKeepsClearOfText() {
        val w = 750
        val h = 1000
        val a = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val text = y in 300 until 700 && y % 18 < 9 && x % 9 < 4 && (x in 200 until 440 || x in 540 until 700)
            when {
                text -> 0xff606060.toInt()
                x < 487 -> 0xffc8ccd0.toInt()
                else -> 0xffd2ccc0.toInt()
            }
        }
        val skewed = reading(.75, true, .2, .28, .9, .28, .9, .72, .2, .72, .652, .28, .58, .72)
        assertTrue(BookSpread.doubtful(skewed))
        val fixed = BookSpread.refine(skewed, a, w, h)!!
        assertEquals(487.0 / w, fixed.top.x, .01)
        assertEquals(487.0 / w, fixed.bottom.x, .01)
        assertNull(BookSpread.refine(skewed, IntArray(w * h) { -1 }, w, h))
    }

    /** 书旁的白纸把两次检测带偏时，采用与模型吻合的那一次。 */
    @Test fun outlineVotePrefersReadingsThatMatchTheModel() {
        val good = found(.8, .308, .267, 1.0, .283, 1.0, .784, .276, .747)
        val bad = found(.6, .316, .256, 1.0, .284, 1.0, .786, .216, .736)
        val model = listOf(p(.305, .297), p(.66, .364), p(.74, .717), p(.280, .736))
        assertEquals(.276, BookSpread.agree(listOf(bad, good, bad), model)!!.frame.bl.x, 1e-9)
        assertEquals(.216, BookSpread.agree(listOf(bad, good, bad))!!.frame.bl.x, 1e-9)
    }
}
