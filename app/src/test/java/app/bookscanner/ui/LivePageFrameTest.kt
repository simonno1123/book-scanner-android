package app.bookscanner.ui

import app.bookscanner.backend.PageDetector
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs
import kotlin.random.Random

/**
 * V-01c 拍摄预览框出书页：取样、YUV 转换、框的稳定显示，以及用合成样张走一遍预览检测流程。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class LivePageFrameTest {

    private class Img(val argb: IntArray, val w: Int, val h: Int)

    /** 逆时针转 90°：传感器画面需顺时针转 90° 才正向。 */
    private fun rotateCcw(img: Img): Img {
        val nw = img.h
        val nh = img.w
        val out = IntArray(nw * nh)
        for (y in 0 until nh) for (x in 0 until nw) out[y * nw + x] = img.argb[x * img.w + (img.w - 1 - y)]
        return Img(out, nw, nh)
    }

    /** 构造"需顺时针转 rot 度才正向"的传感器画面。 */
    private fun sensorFor(upright: Img, rot: Int): Img {
        var s = upright
        repeat(rot / 90) { s = rotateCcw(s) }
        return s
    }

    private fun sample(src: Img, rot: Int, edge: Int) =
        PreviewSampler.sampleUpright(src.w, src.h, rot, edge) { x, y -> src.argb[y * src.w + x] }

    @Test fun samplingRestoresUprightImageForEveryRotation() {
        val rnd = Random(7)
        val up = Img(IntArray(6 * 4) { rnd.nextInt() }, 6, 4)
        for (rot in listOf(0, 90, 180, 270)) {
            val (px, w, h) = sample(sensorFor(up, rot), rot, 100)
            assertEquals("rot $rot", 6, w)
            assertEquals("rot $rot", 4, h)
            assertArrayEquals("rot $rot", up.argb, px)
        }
    }

    @Test fun samplingShrinksToLongEdge() {
        val src = Img(IntArray(640 * 480), 640, 480)
        val (px, w, h) = sample(src, 90, 240)
        assertEquals(180, w)
        assertEquals(240, h)
        assertEquals(w * h, px.size)
        assertEquals(640 to 480, sample(src, 0, 1000).let { it.second to it.third })
    }

    @Test fun yuvConversion() {
        assertEquals(0xFF808080.toInt(), PreviewSampler.yuvToArgb(128, 128, 128))
        assertEquals(0xFFFFFFFF.toInt(), PreviewSampler.yuvToArgb(255, 128, 128))
        assertEquals(0xFF000000.toInt(), PreviewSampler.yuvToArgb(0, 128, 128))
        val red = PreviewSampler.yuvToArgb(76, 85, 255)
        assertTrue((red shr 16 and 0xFF) > 240 && (red shr 8 and 0xFF) < 15 && (red and 0xFF) < 15)
    }

    private fun quad(dx: Double = 0.0) = doubleArrayOf(0.2 + dx, 0.2, 0.8 + dx, 0.2, 0.8 + dx, 0.8, 0.2 + dx, 0.8)

    @Test fun trackerNeedsTwoAgreeingDetectionsBeforeShowing() {
        val t = FrameTracker()
        assertNull(t.update(quad()))
        assertNotNull(t.update(quad(0.01)))
    }

    @Test fun trackerHidesAfterRepeatedMissesButToleratesOne() {
        val t = FrameTracker()
        t.update(quad()); t.update(quad())
        assertNotNull("偶尔一帧没检测到不闪烁", t.update(null))
        assertNull(t.update(null))
        assertNull("隐藏后需重新确认", t.update(quad()))
    }

    @Test fun trackerRestartsOnJumpAndSmoothsSmallMoves() {
        val t = FrameTracker()
        t.update(quad()); t.update(quad())
        assertNull("位置突变先隐藏", t.update(quad(0.15)))
        val shown = t.update(quad(0.17))!!
        assertEquals(0.36, shown[0], 1e-9) // 0.35 与 0.37 之间平滑
        assertTrue(shown[0] > 0.35 && shown[0] < 0.37)
    }

    /** V-24：书脊偶尔一帧没找到不闪；连续没找到才撤掉。 */
    @Test fun trackerKeepsTheSpineThroughOneMiss() {
        val t = FrameTracker()
        val spine = quad() + doubleArrayOf(0.5, 0.2, 0.5, 0.8)
        t.update(spine)
        assertEquals(12, t.update(spine)!!.size)
        assertEquals(12, t.update(quad())!!.size)
        assertEquals(8, t.update(quad())!!.size)
        assertEquals(12, t.update(spine)!!.size)
    }

    @Test fun uprightPointsMapThroughFillCentre() {
        // 竖屏 1080x2400，正向 3:4：显示 1800x2400，左右各裁 360
        val g = PreviewGeometry(1080f, 2400f, 3f / 4f, 90)
        assertEquals(-360f, g.viewXFromUpright(0f), 1e-3f)
        assertEquals(540f, g.viewXFromUpright(0.5f), 1e-3f)
        assertEquals(2400f, g.viewYFromUpright(1f), 1e-3f)
    }

    // ---------------------------------------------------------------- 合成样张走预览流程

    private fun load(name: String): Img {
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
        return Img(argb, w, h)
    }

    private val truth: Map<String, Pair<String, List<Double>>> by lazy {
        javaClass.getResourceAsStream("/pages/truth.txt")!!.bufferedReader().readText().lines()
            .filter { it.isNotBlank() }
            .associate { line ->
                val f = line.trim().split(Regex("\\s+"))
                f[0] to (f[1] to f.drop(2).map { it.toDouble() })
            }
    }

    private fun previewDetect(upright: Img, rot: Int): DoubleArray? {
        val (px, w, h) = sample(sensorFor(upright, rot), rot, 480)
        val f = PageDetector.detect(px, w, h, 240)?.frame ?: return null
        return doubleArrayOf(f.tl.x, f.tl.y, f.tr.x, f.tr.y, f.br.x, f.br.y, f.bl.x, f.bl.y)
    }

    @Test fun previewPipelineFindsPlainPagesInAnySensorOrientation() {
        for (name in listOf("single_dark", "tilted_dark", "spread_dark")) {
            val expected = truth.getValue(name).second
            val img = load(name)
            for (rot in listOf(0, 90, 270)) {
                val c = previewDetect(img, rot)
                assertNotNull("$name rot $rot", c)
                val e = expected.indices.maxOf { abs(c!![it] - expected[it]) }
                assertTrue("$name rot $rot: 误差 $e", e <= 0.03)
            }
        }
    }

    @Test fun previewPipelineShowsNothingWhenUnsure() {
        for ((name, t) in truth) if (t.first == "none") assertNull(name, previewDetect(load(name), 90))
    }
}
