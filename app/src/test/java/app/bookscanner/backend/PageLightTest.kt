package app.bookscanner.backend

import org.junit.Assert.*
import org.junit.Test

class PageLightTest {
    private val w = 400
    private val h = 600

    private fun luma(p: Int) = FingerRemoval.luma(p)

    @Test fun shadowsAndTintGoButInkAndPaleSealsStay() {
        val print = IntArray(w * h)
        val a = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            // 偏青的纸，底部页边有平滑阴影
            val shade = if (y > 480) 1.0 - (y - 480) / 300.0 else 1.0
            fun c(v: Int) = (v * shade).toInt()
            val text = x in 60 until 340 && y in 60 until 400 && y % 24 < 10
            if (x in 58 until 342 && y in 58 until 402 && y % 24 < 14) print[i] = 1 + y / 24
            when {
                text && x % 10 < 3 -> 0xff808684.toInt()
                x in 200..240 && y in 520..530 -> (c(226) shl 16) or (c(180) shl 8) or c(182)
                else -> (c(208) shl 16) or (c(218) shl 8) or c(214)
            } or (255 shl 24)
        }
        val out = a.clone()
        PageLight.estimate(a, w, h, print, IntArray(w * h) { luma(a[it]) }, w, h, print)!!.apply(out, w, h, 0, h)
        for ((x, y) in listOf(30 to 300, 200 to 450, 100 to 560, 300 to 590)) {
            val p = out[y * w + x]
            assertTrue("paper $x,$y ${luma(p)}", luma(p) >= 235)
            assertTrue((p ushr 16 and 255) >= (p ushr 8 and 255) - 6)
        }
        assertTrue("ink ${luma(out[196 * w + 121])}", luma(out[196 * w + 121]) < luma(a[196 * w + 121]) + 10)
        val seal = out[525 * w + 220]
        assertTrue("seal", (seal ushr 16 and 255) - (seal and 255) >= 30)
    }

    @Test fun outlineUsesTheMiddleOfSeveralReadings() {
        fun r(x: Double) = PageDetector.Result(
            PaperFrame(PaperPoint(x, .35), PaperPoint(.82, .35), PaperPoint(.83, .68), PaperPoint(.196, .67)), .9
        )
        // 三次里有一次左上角跑偏
        assertEquals(.212, BookSpread.agree(listOf(r(.212), r(.26), r(.209)))!!.frame.tl.x, 1e-9)
        assertNull(BookSpread.agree(emptyList()))
    }

    /** V-23：暗光、反光处只比纸暗一成的字也要能看清，并计入「偏淡」；远处没有正文的透字不加深。 */
    @Test fun faintTextIsDarkenedAndReported() {
        val strong = IntArray(w * h)
        val weak = IntArray(w * h)
        val a = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val row = y in 60 until 300 && y % 24 < 10
            val ghost = y in 500 until 510 && x in 100 until 200
            // 每行右半清楚，左半淡
            if (row && x in 200 until 340) strong[i] = 1
            if (row && x in 60 until 340 || ghost) weak[i] = 1
            val v = if (row && x in 60 until 340 && x % 10 < 3) { if (x < 200) 188 else 110 }
                else if (ghost && x % 10 < 5) 196 else 214
            (255 shl 24) or v * 0x010101
        }
        val gray = IntArray(w * h) { luma(a[it]) }
        val light = PageLight.estimate(a, w, h, weak, gray, w, h, strong)!!
        val out = a.clone()
        light.apply(out, w, h, 0, h)
        assertTrue("faint ${luma(out[64 * w + 121])}".plus(luma(out[76 * w + 121])), luma(out[76 * w + 121]) < 150)
        assertTrue(luma(out[80 * w + 125]) >= 235)
        assertTrue("ghost ${luma(out[505 * w + 152])}", luma(out[505 * w + 152]) >= 205)
        // 全部明确文字都淡时须报告
        val pale = PageLight.estimate(a, w, h, weak, gray, w, h, weak)!!
        assertTrue("share ${pale.faint}", pale.faint > 0.12)
        assertTrue(light.faint < 0.12)
    }

    /** 盖在正文上的印章，字大小的红色笔画不能被当成黑字加深。 */
    @Test fun redStrokesInsideTextKeepTheirColour() {
        val mask = IntArray(w * h) { if (it / w in 60 until 300 && it % w in 60 until 340) 1 else 0 }
        val a = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (mask[i] == 0 || y % 24 >= 10) 0xffd6d6d6.toInt()
            else if (x in 150 until 250) { if (x % 10 < 4) 0xffc85a5a.toInt() else 0xffd6d6d6.toInt() }
            else if (x % 10 < 3) 0xff969696.toInt() else 0xffd6d6d6.toInt()
        }
        val out = a.clone()
        PageLight.estimate(a, w, h, mask, IntArray(w * h) { luma(a[it]) }, w, h, mask)!!.apply(out, w, h, 0, h)
        val p = out[100 * w + 201]
        assertTrue("red ${p ushr 16 and 255}", (p ushr 16 and 255) > 200)
        assertTrue((p ushr 16 and 255) - (p and 255) > 90)
    }
}
