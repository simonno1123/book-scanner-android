package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * V-03：弯曲书页的上下边估计与展平。样张由 tools/make_page_samples.py 生成（程序画的假书页，
 * 无真实书籍内容），弯曲样张的真值在 pages/curves.txt。合成图通过不代表实拍效果，待实拍验收。
 */
class PageBowTest {

    private class Image(val argb: IntArray, val w: Int, val h: Int)

    private class Curve(val name: String, val corners: List<Double>, val top: Double, val bottom: Double)

    private fun load(name: String): Image {
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码 JPEG
        val img = javaClass.getResourceAsStream("/pages/$name.jpg")!!.use { stream ->
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, stream)
        }!!
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val i = Int::class.javaPrimitiveType
        val argb = cls.getMethod("getRGB", i, i, i, i, IntArray::class.java, i, i)
            .invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return Image(argb, w, h)
    }

    private val curves: List<Curve> by lazy {
        javaClass.getResourceAsStream("/pages/curves.txt")!!.bufferedReader().readText().lines()
            .filter { it.isNotBlank() }.map { line ->
                val f = line.trim().split(Regex("\\s+"))
                val v = f.drop(1).map { it.toDouble() }
                Curve(f[0], v.take(8), v[8], v[9])
            }
    }

    private fun straightPages(): List<String> =
        javaClass.getResourceAsStream("/pages/truth.txt")!!.bufferedReader().readText().lines()
            .filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+")) }
            .filter { it[1] == "page" && !it[0].startsWith("curved") }.map { it[0] }

    private fun frameOf(c: List<Double>) = PaperFrame(
        PaperPoint(c[0], c[1]), PaperPoint(c[2], c[3]), PaperPoint(c[4], c[5]), PaperPoint(c[6], c[7])
    )

    @Test fun samplesCoverRequiredCases() {
        val names = curves.map { it.name }
        for (n in listOf("curved_page_dark", "curved_page_light", "curved_up_dark", "curved_tilted_dark", "curved_shadow_gray")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    /** 从真值四角（直边）出发，估计出的弯曲接近真值。 */
    @Test fun estimatesBowFromTrueCorners() {
        for (c in curves) {
            val img = load(c.name)
            val f = PageBow.refine(img.argb, img.w, img.h, frameOf(c.corners))
            assertEquals("${c.name} 上边", c.top, f.topBow, 0.004)
            assertEquals("${c.name} 下边", c.bottom, f.bottomBow, 0.004)
        }
    }

    /** 检测器（直线拟合）→ 弯曲估计：弯曲接近真值，角点也被修正回来。 */
    @Test fun estimatesBowAfterDetector() {
        for (c in curves) {
            val img = load(c.name)
            val r = PageDetector.detect(img.argb, img.w, img.h)
            assertNotNull("${c.name}: 应找到书页", r)
            val f = PageBow.refine(img.argb, img.w, img.h, r!!.frame)
            assertEquals("${c.name} 上边", c.top, f.topBow, 0.005)
            assertEquals("${c.name} 下边", c.bottom, f.bottomBow, 0.005)
            val got = listOf(f.tl.x, f.tl.y, f.tr.x, f.tr.y, f.br.x, f.br.y, f.bl.x, f.bl.y)
            val err = got.indices.maxOf { abs(got[it] - c.corners[it]) }
            assertTrue("${c.name}: 角点误差 $err", err <= 0.015)
        }
    }

    /** 直边书页：原样返回检测框（与没有展平功能时完全相同）。 */
    @Test fun straightPagesAreUnchanged() {
        for (name in straightPages()) {
            val img = load(name)
            val r = PageDetector.detect(img.argb, img.w, img.h) ?: continue
            assertSame(name, r.frame, PageBow.refine(img.argb, img.w, img.h, r.frame))
        }
    }

    /** 双页按分割线拆开后的半页（直边）：也不应被弯曲。 */
    @Test fun straightSpreadHalvesAreUnchanged() {
        for (name in listOf("spread_dark", "spread_tilted_light")) {
            val img = load(name)
            val mid = img.w / 2
            for ((x0, x1) in listOf(0 to mid, mid to img.w)) {
                val w = x1 - x0
                val argb = IntArray(w * img.h)
                for (y in 0 until img.h) System.arraycopy(img.argb, y * img.w + x0, argb, y * w, w)
                val r = PageDetector.detect(argb, w, img.h) ?: continue
                assertSame("$name [$x0,$x1)", r.frame, PageBow.refine(argb, w, img.h, r.frame))
            }
        }
    }

    /** 没有纸张与桌面的亮度差（均匀画面）时不弯。 */
    @Test fun uniformImageIsUnchanged() {
        val w = 200
        val h = 300
        val f = frameOf(listOf(0.2, 0.2, 0.8, 0.2, 0.8, 0.8, 0.2, 0.8))
        assertSame(f, PageBow.refine(IntArray(w * h) { 0xFFE0E0E0.toInt() }, w, h, f))
        assertSame(f, PageBow.refine(IntArray(w * h) { 0xFF303030.toInt() }, w, h, f))
    }

    /** 弯曲模型的干净样张：程序画出的抛物线边，估计值几乎精确。 */
    @Test fun cleanSyntheticBow() {
        val w = 300
        val h = 400
        val bow = 0.03
        val argb = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val u = (x - 60) / 179.0
            val shift = if (u in 0.0..1.0) bow * (h - 1) * 4 * u * (1 - u) else 0.0
            if (x in 60..239 && y >= 60 + shift && y <= 340 + shift) 0xFFEEEEEE.toInt() else 0xFF3A3020.toInt()
        }
        val start = frameOf(listOf(60.0 / 299, 60.0 / 399, 239.0 / 299, 60.0 / 399, 239.0 / 299, 340.0 / 399, 60.0 / 299, 340.0 / 399))
        val f = PageBow.refine(argb, w, h, start)
        assertEquals(bow, f.topBow, 0.003)
        assertEquals(bow, f.bottomBow, 0.003)
        assertEquals(60.0 / 399, f.tl.y, 0.004)
    }

    /** 一侧被手指之类的东西挡住几处：剔除离群点后仍能拟合。 */
    @Test fun ignoresAFewOutliers() {
        val w = 300
        val h = 400
        val bow = 0.025
        val argb = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val u = (x - 60) / 179.0
            val shift = if (u in 0.0..1.0) bow * (h - 1) * 4 * u * (1 - u) else 0.0
            val blob = x in 150..158 && y in 30..80 // 上边外侧一小块亮东西
            if (blob || (x in 60..239 && y >= 60 + shift && y <= 340 + shift)) 0xFFEEEEEE.toInt() else 0xFF3A3020.toInt()
        }
        val start = frameOf(listOf(60.0 / 299, 60.0 / 399, 239.0 / 299, 60.0 / 399, 239.0 / 299, 340.0 / 399, 60.0 / 299, 340.0 / 399))
        val f = PageBow.refine(argb, w, h, start)
        assertEquals(bow, f.topBow, 0.004)
    }

    /**
     * 展平效果：用 [DetectedCrop] 采用的框渲染后，纸张上下边在左、中、右三处的高度应一致
     * （不展平时中间与两边相差约 2% 页高）。
     */
    @Test fun renderedPaperEdgesAreStraight() {
        for (name in listOf("curved_page_dark", "curved_page_light", "curved_up_dark", "curved_tilted_dark")) {
            val img = load(name)
            val r = PageDetector.detect(img.argb, img.w, img.h)!!
            val bent = r.copy(frame = PageBow.refine(img.argb, img.w, img.h, r.frame))
            val straight = edgeDrift(img, DetectedCrop.accept(r, null)!!)
            val flat = edgeDrift(img, DetectedCrop.accept(bent, null)!!)
            // 展平模型只做竖向位移：倾斜拍摄的页面只能去掉大部分弯曲
            val limit = if ("tilted" in name) 0.012 else 0.006
            assertTrue("$name: 展平后边缘偏差 $flat（展平前 $straight）", flat <= limit && flat < straight / 2)
        }
    }

    /** 渲染后在左、中、右三条竖线上找纸张上边和下边，返回最大高度差（占输出高度）。 */
    private fun edgeDrift(img: Image, frame: PaperFrame): Double {
        val warp = PaperWarp(frame)
        val (ow, oh) = warp.size(img.w, img.h)
        val out = IntArray(ow * oh)
        warp.render(img.argb, img.w, img.h) { y, row -> System.arraycopy(row, 0, out, y * ow, ow) }
        // 纸面：绿色通道很亮（文字、桌面都暗得多）
        fun paper(x: Int, y: Int) = ((out[y * ow + x] ushr 8) and 255) > 215
        var worst = 0
        for (fromTop in listOf(true, false)) {
            val ys = listOf(0.08, 0.5, 0.92).map { u ->
                val x = (u * (ow - 1)).roundToInt()
                val range = if (fromTop) 0 until oh else (oh - 1) downTo 0
                range.first { y -> paper(x, y) }
            }
            worst = maxOf(worst, ys.max() - ys.min())
        }
        return worst.toDouble() / oh
    }
}
