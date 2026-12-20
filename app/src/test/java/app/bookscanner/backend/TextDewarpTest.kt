package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs

/**
 * 弯曲文字行逐行拉直（V-13b）。合成样张由 tools/make_dewarp_samples.py 生成（程序画的假书页，无真实书籍内容）。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class TextDewarpTest {

    private class Sample(val name: String, val curved: Boolean)

    private class Page(val w: Int, val h: Int, val luma: IntArray)

    private val samples: List<Sample> by lazy {
        val text = javaClass.getResourceAsStream("/dewarp/truth.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.trim().split(Regex("\\s+"))
            Sample(f[0], f[1] == "curved")
        }
    }

    private fun load(name: String): Page {
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码 JPEG
        val img = javaClass.getResourceAsStream("/dewarp/$name.jpg")!!.use { stream ->
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, stream)
        }!!
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val argb = cls.getMethod(
            "getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        val luma = IntArray(argb.size) { i ->
            val p = argb[i]
            (77 * ((p ushr 16) and 255) + 150 * ((p ushr 8) and 255) + 29 * (p and 255)) shr 8
        }
        return Page(w, h, luma)
    }

    /** 真值位移场：每行 x y d。 */
    private fun field(name: String): List<DoubleArray> =
        javaClass.getResourceAsStream("/dewarp/$name.field")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() }
            .map { row -> row.trim().split(" ").map { it.toDouble() }.toDoubleArray() }

    private fun boxes(name: String): List<OcrLine> =
        javaClass.getResourceAsStream("/dewarp/$name.boxes")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() }
            .map { row -> row.trim().split(" ").map { it.toInt() }.let { OcrLine("字", it[0], it[1], it[2], it[3]) } }

    @Test fun samplesCoverRequiredCases() {
        val names = samples.map { it.name }
        for (n in listOf("bow_down_26", "bow_up_14", "bow_grows_down", "curl_right", "curl_left", "bow_tilt",
            "bow_figure", "bow_dense", "bow_large", "bow_columns", "bow_shadow",
            "flat_0", "tilt_only_3", "slight_bow", "wavy_lines", "blank", "photo")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    @Test fun curvedPagesAreMeasuredWithinTwoAndAHalfPixels() {
        for (s in samples.filter { it.curved }) {
            val p = load(s.name)
            val model = TextDewarp.estimate(p.luma, p.w, p.h)
            assertNotNull("${s.name} 应检测到弯曲", model)
            val errs = field(s.name).map { (x, y, d) -> abs(model!!.shift(x, y, p.w, p.h) - d) }
            assertTrue("${s.name} 最大误差 ${errs.max()} 像素（页高 ${p.h}）", errs.max() <= 2.5)
            assertTrue("${s.name} 平均误差 ${errs.average()} 像素", errs.average() <= 0.5)
        }
    }

    @Test fun unsurePagesAreLeftAlone() {
        for (s in samples.filter { !it.curved }) {
            val p = load(s.name)
            assertNull("${s.name} 不应拉直", TextDewarp.estimate(p.luma, p.w, p.h))
        }
    }

    @Test fun dewarpedPageHasStraightLines() {
        for (name in listOf("bow_down_26", "curl_right", "bow_tilt", "bow_figure")) {
            val p = load(name)
            val model = TextDewarp.estimate(p.luma, p.w, p.h)!!
            val before = TextDewarp.analyze(p.luma, p.w, p.h)!!.curve
            val flat = TextDewarp.remap(p.luma, p.w, p.h, model, 235)
            val after = TextDewarp.analyze(flat, p.w, p.h)
            assertNotNull("$name 拉直后仍应是成行的文字", after)
            assertTrue("$name 弯曲 $before → ${after!!.curve} 像素", after.curve < 1.5 && after.curve < before * 0.3)
            assertNull("$name 拉直后不需要再拉", TextDewarp.estimate(flat, p.w, p.h))
        }
    }

    @Test fun modelScalesToFullSizePage() {
        val p = load("bow_down_26")
        val model = TextDewarp.estimate(p.luma, p.w, p.h)!!
        // 同一页的 3 倍大图：位移也是 3 倍
        for ((x, y, _) in field("bow_down_26")) {
            assertEquals(model.shift(x, y, p.w, p.h) * 3, model.shift(x * 3, y * 3, p.w * 3, p.h * 3), 1e-6)
        }
        assertTrue(model.maxShift(p.w, p.h) > 5.0)
        assertEquals(model.maxShift(p.w, p.h) * 3, model.maxShift(p.w * 3, p.h * 3), 1e-6)
    }

    @Test fun mappedLinesBecomeThinnerAndStayOnPage() {
        val p = load("bow_down_26")
        val model = TextDewarp.estimate(p.luma, p.w, p.h)!!
        val before = boxes("bow_down_26")
        val after = TextDewarp.mapLines(before, model, p.w, p.h)
        assertEquals(before.size, after.size)
        val tallBefore = before.map { it.bottom - it.top }.average()
        val tallAfter = after.map { it.bottom - it.top }.average()
        assertTrue("弯曲时框高 $tallBefore", tallBefore > 14)
        assertTrue("拉直后框高 $tallAfter 应接近字高 8", tallAfter in 5.0..12.0)
        for (l in after) assertTrue(l.left >= 0 && l.top >= 0 && l.right <= p.w && l.bottom <= p.h)
    }

    @Test fun tinyOrFlatImagesAreRejected() {
        assertNull(TextDewarp.estimate(IntArray(50 * 50) { 230 }, 50, 50))
        assertNull(TextDewarp.estimate(IntArray(300 * 400) { 230 }, 300, 400))
    }
}
