package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.max

/**
 * 合成样张由 tools/make_page_samples.py 生成（程序画的假书页，无真实书籍内容）。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class PageDetectorTest {

    private class Sample(val name: String, val kind: String, val corners: List<Double>)

    private val samples: List<Sample> by lazy {
        val text = javaClass.getResourceAsStream("/pages/truth.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.trim().split(Regex("\\s+"))
            Sample(f[0], f[1], f.drop(2).map { it.toDouble() })
        }
    }

    private fun detect(name: String, size: Int = PageDetector.SIZE): PageDetector.Result? {
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码 JPEG
        val img = javaClass.getResourceAsStream("/pages/$name.jpg")!!.use { stream ->
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, stream)
        }!!
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val argb = cls.getMethod(
            "getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return PageDetector.detect(argb, w, h, size)
    }

    private fun error(r: PageDetector.Result, expected: List<Double>): Double {
        val f = r.frame
        val got = listOf(f.tl.x, f.tl.y, f.tr.x, f.tr.y, f.br.x, f.br.y, f.bl.x, f.bl.y)
        return got.indices.maxOf { abs(got[it] - expected[it]) }
    }

    /** 轻弯曲的书页：直线拟合的角点允许稍大偏差（弯曲留给展平处理）。 */
    private fun tolerance(name: String) = if (name.startsWith("curved")) 0.035 else 0.015

    @Test fun samplesCoverRequiredCases() {
        val names = samples.map { it.name }
        for (n in listOf("single_dark", "single_light", "tilted_dark", "perspective_gray", "shadow_light",
            "curved_dark", "finger_dark", "spread_dark", "spread_tilted_light",
            "desk_only", "paper_fills_frame", "white_on_white")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    @Test fun findsPagesWithinTolerance() {
        for (s in samples.filter { it.kind == "page" }) {
            val r = detect(s.name)
            assertNotNull("${s.name}: 应找到书页", r)
            val e = error(r!!, s.corners)
            assertTrue("${s.name}: 角点误差 $e", e <= tolerance(s.name))
            assertTrue("${s.name}: 置信度 ${r.confidence}", r.confidence in 0.5..1.0)
        }
    }

    @Test fun returnsNullWhenUnsure() {
        for (s in samples.filter { it.kind == "none" }) {
            assertNull("${s.name}: 没把握时应返回 null", detect(s.name))
        }
    }

    @Test fun hardCasesMayGiveUpButNeverGuessWrong() {
        for (s in samples.filter { it.kind == "maybe" }) {
            val r = detect(s.name) ?: continue
            val e = error(r, s.corners)
            assertTrue("${s.name}: 给出结果时角点误差 $e", e <= tolerance(s.name))
        }
    }

    @Test fun spreadIsReturnedAsOneWholeBook() {
        val r = detect("spread_dark")!!
        assertTrue(r.frame.tr.x - r.frame.tl.x > 0.8)
    }

    @Test fun smallerPreviewSizeStillFindsPlainPages() {
        // 拍摄预览用较小的分析尺寸
        for (name in listOf("single_dark", "tilted_dark", "spread_dark")) {
            val s = samples.first { it.name == name }
            val r = detect(name, 240)
            assertNotNull("$name @240", r)
            assertTrue("$name @240: 误差 ${error(r!!, s.corners)}", error(r, s.corners) <= 0.025)
        }
        for (s in samples.filter { it.kind == "none" }) assertNull("${s.name} @240", detect(s.name, 240))
    }

    @Test fun deterministic() {
        val a = detect("finger_dark")!!
        val b = detect("finger_dark")!!
        assertEquals(a, b)
    }

    @Test fun uniformOrTinyImagesGiveNull() {
        assertNull(PageDetector.detect(IntArray(200 * 300) { 0xFFF0F0F0.toInt() }, 200, 300))
        assertNull(PageDetector.detect(IntArray(200 * 300) { 0xFF202020.toInt() }, 200, 300))
        assertNull(PageDetector.detect(IntArray(20 * 30), 20, 30))
        assertThrows(IllegalArgumentException::class.java) { PageDetector.detect(IntArray(3), 20, 30) }
    }

    @Test fun cleanRectangleIsExact() {
        val w = 300
        val h = 400
        val argb = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (x in 60..239 && y in 50..349) {
                if (y % 12 < 4 && x in 80..220 && y in 70..330) 0xFF303030.toInt() else 0xFFEEEEEE.toInt()
            } else 0xFF3A3020.toInt()
        }
        val r = PageDetector.detect(argb, w, h)!!
        val tol = 2.0 / max(w, h)
        assertEquals(60.0 / (w - 1), r.frame.tl.x, tol)
        assertEquals(50.0 / (h - 1), r.frame.tl.y, tol)
        assertEquals(239.0 / (w - 1), r.frame.br.x, tol)
        assertEquals(349.0 / (h - 1), r.frame.br.y, tol)
    }
}
