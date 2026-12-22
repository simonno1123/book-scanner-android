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
        PageLight.estimate(a, w, h, print)!!.apply(out, w, h, 0, h)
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
}
