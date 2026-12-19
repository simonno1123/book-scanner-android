package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

/**
 * V-01b：检测器结果是否采用、如何留边。样张与 [PageDetectorTest] 相同（程序生成，无真实书籍内容）。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class DetectedCropTest {

    private class Image(val argb: IntArray, val w: Int, val h: Int)

    private fun load(name: String): Image {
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

    /** 取 [x0, x1) 列（模拟双页按分割线拆开后的半页）。 */
    private fun columns(img: Image, x0: Int, x1: Int): Image {
        val w = x1 - x0
        val out = IntArray(w * img.h)
        for (y in 0 until img.h) System.arraycopy(img.argb, y * img.w + x0, out, y * w, w)
        return Image(out, w, img.h)
    }

    private fun truth(name: String): List<Double>? {
        val text = javaClass.getResourceAsStream("/pages/truth.txt")!!.bufferedReader().readText()
        val f = text.lines().first { it.startsWith("$name ") }.trim().split(Regex("\\s+"))
        return if (f.size < 10) null else f.drop(2).map { it.toDouble() }
    }

    /** 点到凸四边形的"内侧距离"：>= 0 表示在框内（或在边上），负数为落在框外的距离。 */
    private fun inside(f: PaperFrame, x: Double, y: Double): Double {
        val p = listOf(f.tl, f.tr, f.br, f.bl)
        var worst = Double.POSITIVE_INFINITY
        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val len = kotlin.math.hypot(b.x - a.x, b.y - a.y)
            // 顺时针（y 向下）时内侧在右手边
            val d = ((b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x)) / len
            worst = minOf(worst, d)
        }
        return worst
    }

    private fun frame(vararg v: Double) = PaperFrame(
        PaperPoint(v[0], v[1]), PaperPoint(v[2], v[3]), PaperPoint(v[4], v[5]), PaperPoint(v[6], v[7])
    )

    @Test fun lowConfidenceOrNullIsRejected() {
        assertNull(DetectedCrop.accept(null, null))
        val f = frame(0.2, 0.2, 0.8, 0.2, 0.8, 0.8, 0.2, 0.8)
        assertNull(DetectedCrop.accept(PageDetector.Result(f, 0.5), null))
        assertNotNull(DetectedCrop.accept(PageDetector.Result(f, 0.9), null))
    }

    @Test fun tinyPageIsRejected() {
        val f = frame(0.3, 0.3, 0.7, 0.3, 0.7, 0.7, 0.3, 0.7) // 面积 0.16
        assertNull(DetectedCrop.accept(PageDetector.Result(f, 0.9), null))
    }

    @Test fun wholeFrameIsLeftAlone() {
        val f = frame(0.005, 0.005, 0.995, 0.005, 0.995, 0.995, 0.005, 0.995)
        assertNull(DetectedCrop.accept(PageDetector.Result(f, 0.95), null))
    }

    @Test fun padsOutwardButStaysInside() {
        val f = frame(0.2, 0.1, 0.8, 0.1, 0.8, 0.9, 0.2, 0.9)
        val p = DetectedCrop.accept(PageDetector.Result(f, 0.9), null)!!
        assertEquals(0.18, p.tl.x, 1e-9)
        assertEquals(0.08, p.tl.y, 1e-9)
        assertEquals(0.82, p.br.x, 1e-9)
        assertEquals(0.92, p.br.y, 1e-9)
        val edge = frame(0.01, 0.1, 0.8, 0.1, 0.8, 0.995, 0.01, 0.995)
        val q = DetectedCrop.accept(PageDetector.Result(edge, 0.9), null)!!
        assertEquals(0.0, q.tl.x, 1e-9)
        assertEquals(1.0, q.br.y, 1e-9)
    }

    @Test fun seamSideIsKeptInFullOrRejected() {
        // 右半页：分割线在左侧。纸面贴着分割线 → 左边放到 0；离分割线太远（深色书沟、斜切）→ 不用
        val near = frame(0.02, 0.1, 0.8, 0.1, 0.8, 0.9, 0.03, 0.9)
        val r = DetectedCrop.accept(PageDetector.Result(near, 0.9), true)!!
        assertEquals(0.0, r.tl.x, 0.0)
        assertEquals(0.0, r.bl.x, 0.0)
        assertEquals(0.82, r.tr.x, 1e-9)
        val far = frame(0.02, 0.1, 0.8, 0.1, 0.8, 0.9, 0.08, 0.9)
        assertNull(DetectedCrop.accept(PageDetector.Result(far, 0.9), true))
        // 左半页：分割线在右侧
        val left = frame(0.2, 0.1, 0.98, 0.1, 0.99, 0.9, 0.2, 0.9)
        val l = DetectedCrop.accept(PageDetector.Result(left, 0.9), false)!!
        assertEquals(1.0, l.tr.x, 0.0)
        assertEquals(1.0, l.br.x, 0.0)
        assertNull(DetectedCrop.accept(PageDetector.Result(left, 0.9), true))
    }

    @Test fun samplesAreCroppedWithoutCuttingThePage() {
        var accepted = 0
        for (name in listOf("single_dark", "single_light", "tilted_dark", "perspective_gray", "shadow_light",
            "finger_dark", "spread_dark", "spread_tilted_light")) {
            val img = load(name)
            val r = PageDetector.detect(img.argb, img.w, img.h)
            val f = DetectedCrop.accept(r, null) ?: continue
            accepted++
            val t = truth(name)!!
            for (k in 0 until 4) {
                val d = inside(f, t[2 * k], t[2 * k + 1])
                assertTrue("$name: 第 ${k + 1} 个角落在裁边框外 ${-d}（置信度 ${r!!.confidence}）", d >= -0.004)
            }
        }
        assertTrue("合成样张中至少大部分应被采用，实际 $accepted", accepted >= 6)
    }

    @Test fun unsureSamplesStayUncropped() {
        for (name in listOf("desk_only", "paper_fills_frame", "white_on_white")) {
            val img = load(name)
            assertNull(name, DetectedCrop.accept(PageDetector.detect(img.argb, img.w, img.h), null))
        }
    }

    @Test fun halfSpreadNeverCutsAtTheSeam() {
        // 双页按正中拆开：书脊一侧要么整段保留到分割线，要么不裁
        for (name in listOf("spread_dark", "spread_tilted_light")) {
            val img = load(name)
            val mid = img.w / 2
            val leftHalf = columns(img, 0, mid)
            val rightHalf = columns(img, mid, img.w)
            DetectedCrop.accept(PageDetector.detect(leftHalf.argb, leftHalf.w, leftHalf.h), false)?.let {
                assertEquals("$name 左页", 1.0, minOf(it.tr.x, it.br.x), 0.0)
            }
            DetectedCrop.accept(PageDetector.detect(rightHalf.argb, rightHalf.w, rightHalf.h), true)?.let {
                assertEquals("$name 右页", 0.0, maxOf(it.tl.x, it.bl.x), 0.0)
            }
        }
    }
}
