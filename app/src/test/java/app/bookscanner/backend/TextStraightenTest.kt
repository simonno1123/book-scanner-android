package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 文字行拉直（V-13）。合成样张由 tools/make_straighten_samples.py 生成（程序画的假书页，无真实书籍内容）。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class TextStraightenTest {

    private class Sample(val name: String, val angle: Double?)

    private class Page(val w: Int, val h: Int, val argb: IntArray) {
        val luma: IntArray get() = IntArray(argb.size) { i ->
            val p = argb[i]
            (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8
        }
    }

    private val samples: List<Sample> by lazy {
        val text = javaClass.getResourceAsStream("/straighten/truth.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.trim().split(Regex("\\s+"))
            Sample(f[0], f[1].takeIf { it != "none" }?.toDouble())
        }
    }

    private fun load(name: String): Page {
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码 JPEG
        val img = javaClass.getResourceAsStream("/straighten/$name.jpg")!!.use { stream ->
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, stream)
        }!!
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val argb = cls.getMethod(
            "getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return Page(w, h, argb)
    }

    private fun boxes(name: String): List<OcrLine> =
        javaClass.getResourceAsStream("/straighten/$name.boxes")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() }
            .map { row -> row.trim().split(" ").map { it.toInt() }.let { OcrLine("字", it[0], it[1], it[2], it[3]) } }

    /** 按 mapPoint 的反向取样把页面拉直（与界面里 Canvas.rotate(-angle) 相同的几何）。 */
    private fun straighten(p: Page, angle: Double): Page {
        val out = IntArray(p.w * p.h)
        val paper = TextStraighten.paperColor(p.argb, p.w, p.h)
        for (y in 0 until p.h) for (x in 0 until p.w) {
            val (sx, sy) = TextStraighten.mapPoint(x.toDouble(), y.toDouble(), -angle, p.w, p.h)
            val ix = sx.roundToInt()
            val iy = sy.roundToInt()
            out[y * p.w + x] = if (ix in 0 until p.w && iy in 0 until p.h) p.argb[iy * p.w + ix] else paper
        }
        return Page(p.w, p.h, out)
    }

    @Test fun samplesCoverRequiredCases() {
        val names = samples.map { it.name }
        for (n in listOf("tilt_p1_5", "tilt_m2_5", "tilt_p4", "tilt_m0_8", "tilt_p2_dense", "tilt_m3_large",
            "figure_p3", "columns_m1_8", "shadow_p2_2", "flat_0", "tiny_0_15", "curved_lines", "mixed_columns",
            "blank", "photo")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    @Test fun tiltedPagesAreMeasuredWithinAFifthOfADegree() {
        for (s in samples.filter { it.angle != null }) {
            val p = load(s.name)
            for (lines in listOf(null, boxes(s.name))) {
                val a = TextStraighten.estimate(p.luma, p.w, p.h, lines)
                assertNotNull("${s.name}（${if (lines == null) "整页" else "按识别行"}）应检测到倾斜", a)
                assertEquals("${s.name} 角度", s.angle!!, a!!, 0.2)
            }
        }
    }

    @Test fun unsurePagesAreLeftAlone() {
        for (s in samples.filter { it.angle == null }) {
            val p = load(s.name)
            assertNull("${s.name}（整页）不应拉直", TextStraighten.estimate(p.luma, p.w, p.h))
            assertNull("${s.name}（按识别行）不应拉直", TextStraighten.estimate(p.luma, p.w, p.h, boxes(s.name)))
        }
    }

    @Test fun straightenedPageNeedsNoFurtherStraightening() {
        for (name in listOf("tilt_p4", "tilt_m2_5", "figure_p3")) {
            val p = load(name)
            val a = TextStraighten.estimate(p.luma, p.w, p.h)!!
            val q = straighten(p, a)
            val again = TextStraighten.analyze(q.luma, q.w, q.h)
            assertNotNull("$name 拉直后仍应是成行的文字", again)
            assertTrue("$name 拉直后剩余 ${again!!.angle}°", abs(again.angle) < TextStraighten.MIN_DEGREES)
        }
    }

    @Test fun boxesInHalfScaleCoordinatesStillWork() {
        val p = load("figure_p3")
        // 识别行坐标是原页的两倍（例如分析图比页面小一半）
        val doubled = boxes("figure_p3").map { it.copy(left = it.left * 2, top = it.top * 2, right = it.right * 2, bottom = it.bottom * 2) }
        val a = TextStraighten.estimate(p.luma, p.w, p.h, doubled, 0.5)
        assertEquals(3.0, a!!, 0.2)
    }

    @Test fun mappedLinesBecomeThinHorizontalBoxes() {
        val p = load("tilt_p4")
        val before = boxes("tilt_p4")
        val after = TextStraighten.mapLines(before, 4.0, p.w, p.h)
        assertEquals(before.size, after.size)
        val tallBefore = before.map { it.bottom - it.top }.average()
        val tallAfter = after.map { it.bottom - it.top }.average()
        assertTrue("拉直前框高 $tallBefore", tallBefore > 20)
        assertTrue("拉直后框高 $tallAfter 应接近字高 8", tallAfter in 5.0..12.0)
        for (l in after) assertTrue(l.left >= 0 && l.top >= 0 && l.right <= p.w && l.bottom <= p.h)
        // 中心点随页面旋转
        val (cx, cy) = TextStraighten.mapPoint(p.w / 2.0, p.h / 2.0, 4.0, p.w, p.h)
        assertEquals(p.w / 2.0, cx, 1e-9)
        assertEquals(p.h / 2.0, cy, 1e-9)
    }

    @Test fun mapPointRoundTrips() {
        val (x, y) = TextStraighten.mapPoint(100.0, 50.0, 3.0, 600, 800)
        val (bx, by) = TextStraighten.mapPoint(x, y, -3.0, 600, 800)
        assertEquals(100.0, bx, 1e-6)
        assertEquals(50.0, by, 1e-6)
    }

    @Test fun paperColorIgnoresDarkEdges() {
        val w = 200
        val h = 300
        val paper = (0xFF shl 24) or (230 shl 16) or (236 shl 8) or 240
        val argb = IntArray(w * h) { paper }
        // 左边一条深色桌面残留
        for (y in 0 until h) for (x in 0 until 3) argb[y * w + x] = (0xFF shl 24) or (40 shl 16) or (50 shl 8) or 60
        val c = TextStraighten.paperColor(argb, w, h)
        assertEquals(230, (c ushr 16) and 255)
        assertEquals(236, (c ushr 8) and 255)
        assertEquals(240, c and 255)
    }
}
