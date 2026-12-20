package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

/**
 * 去除按书的手指（V-04）。合成样张由 tools/make_finger_samples.py 生成（程序画的假书页和假手指，无真实书籍或真人照片）。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class FingerRemovalTest {

    private class Sample(val name: String, val finger: Boolean)

    private class Img(val w: Int, val h: Int, val argb: IntArray)

    private val samples: List<Sample> by lazy {
        val text = javaClass.getResourceAsStream("/fingers/truth.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.trim().split(Regex("\\s+"))
            Sample(f[0], f[1] == "finger")
        }
    }

    private fun load(path: String): Img {
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码
        val img = javaClass.getResourceAsStream(path)!!.use { stream ->
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, stream)
        }!!
        val cls = img.javaClass
        val w = cls.getMethod("getWidth").invoke(img) as Int
        val h = cls.getMethod("getHeight").invoke(img) as Int
        val argb = cls.getMethod(
            "getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return Img(w, h, argb)
    }

    private fun page(name: String) = load("/fingers/$name.jpg")

    /** 真值手指范围。 */
    private fun mask(name: String): BooleanArray {
        val m = load("/fingers/$name.mask.png")
        return BooleanArray(m.w * m.h) { (m.argb[it] and 255) > 127 }
    }

    private fun skinLeft(argb: IntArray, w: Int, h: Int, inside: (Int) -> Boolean): Int {
        val paper = FingerRemoval.paperColor(argb, w, h)
        val cb = FingerRemoval.cb(paper)
        val cr = FingerRemoval.cr(paper)
        val sat = FingerRemoval.saturation(paper)
        var n = 0
        for (i in 0 until w * h) if (inside(i) && FingerRemoval.isSkin(argb[i], cb, cr, sat)) n++
        return n
    }

    @Test fun samplesCoverRequiredCases() {
        val names = samples.map { it.name }
        for (n in listOf("thumb_left", "thumb_right", "two_thumbs", "finger_bottom", "dark_skin_left", "deep_over_text",
            "small_tip_left", "two_fingers_left", "shadow_thumb_right", "yellow_paper_thumb",
            "plain", "yellow_paper", "skin_figure_inside", "warm_edge_band", "red_stamp", "warm_photo_bleed", "warm_full_photo")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    @Test fun fingersAreFoundAndFullyCovered() {
        for (s in samples.filter { it.finger }) {
            val p = page(s.name)
            val res = FingerRemoval.detect(p.argb, p.w, p.h)
            assertNotNull("${s.name} 应找到手指", res)
            val m = mask(s.name)
            var total = 0
            var hit = 0
            for (y in 0 until p.h) for (x in 0 until p.w) if (m[y * p.w + x]) {
                total++
                if (res!!.covers(x, y)) hit++
            }
            assertTrue("${s.name} 手指覆盖率 ${hit.toDouble() / total}", hit >= total * 0.99)
        }
    }

    @Test fun coveredAreaStaysNearTheFinger() {
        for (s in samples.filter { it.finger }) {
            val p = page(s.name)
            val res = FingerRemoval.detect(p.argb, p.w, p.h)!!
            val m = mask(s.name)
            // 真值手指外扩 4% 短边之外不应动
            val reach = (minOf(p.w, p.h) * 0.04).toInt()
            var stray = 0
            for (y in 0 until p.h) for (x in 0 until p.w) {
                if (!res.covers(x, y)) continue
                var near = false
                loop@ for (dy in -reach..reach step 2) for (dx in -reach..reach step 2) {
                    val yy = y + dy
                    val xx = x + dx
                    if (yy in 0 until p.h && xx in 0 until p.w && m[yy * p.w + xx]) { near = true; break@loop }
                }
                if (!near) stray++
            }
            assertTrue("${s.name} 离手指较远却被处理的像素 $stray", stray <= p.w * p.h * 0.001)
        }
    }

    @Test fun afterFillNoSkinRemainsAndTextOutsideIsUntouched() {
        for (s in samples.filter { it.finger }) {
            val p = page(s.name)
            val res = FingerRemoval.detect(p.argb, p.w, p.h)!!
            val m = mask(s.name)
            val out = p.argb.copyOf()
            assertTrue(res.fillAll(out, p.w, p.h) > 0)
            val left = skinLeft(out, p.w, p.h) { m[it] }
            assertTrue("${s.name} 手指处残留肤色 $left 像素", left == 0)
            for (y in 0 until p.h) for (x in 0 until p.w) {
                if (!res.covers(x, y)) assertEquals("${s.name} ($x,$y) 不应改动", p.argb[y * p.w + x], out[y * p.w + x])
            }
            assertNull("${s.name} 去除后不应再找到手指", FingerRemoval.detect(out, p.w, p.h))
        }
    }

    @Test fun inkNextToTheFingerIsKept() {
        // 外圈只盖阴影和残留肤色：外圈里原本的深色文字像素必须保留
        val p = page("deep_over_text")
        val res = FingerRemoval.detect(p.argb, p.w, p.h)!!
        val out = p.argb.copyOf()
        res.fillAll(out, p.w, p.h)
        var ink = 0
        var kept = 0
        for (r in res.regions) for (y in r.top until r.top + r.height) for (x in r.left until r.left + r.width) {
            if (r.kindAt(x, y) != 2) continue
            val v = p.argb[y * p.w + x]
            if (FingerRemoval.luma(v) < 90 && FingerRemoval.saturation(v) < 0.2) {
                ink++
                if (out[y * p.w + x] == v) kept++
            }
        }
        assertTrue("外圈应有文字像素", ink > 50)
        assertTrue("外圈文字保留 $kept / $ink", kept >= ink * 0.95)
    }

    @Test fun unsurePagesAreLeftAlone() {
        for (s in samples.filter { !it.finger }) {
            val p = page(s.name)
            assertNull("${s.name} 不应处理", FingerRemoval.detect(p.argb, p.w, p.h))
        }
    }

    @Test fun resultScalesToFullSizePage() {
        // 原尺寸为分析图 2 倍：按分析结果处理大图，大图上的手指也应全部盖掉
        val p = page("thumb_right")
        val res = FingerRemoval.detect(p.argb, p.w, p.h)!!
        val m = mask("thumb_right")
        val fw = p.w * 2
        val fh = p.h * 2
        val big = IntArray(fw * fh) { i -> p.argb[(i / fw / 2) * p.w + (i % fw) / 2] }
        assertTrue(res.fillAll(big, fw, fh) > 0)
        val left = skinLeft(big, fw, fh) { i -> m[(i / fw / 2) * p.w + (i % fw) / 2] }
        assertEquals(0, left)
        for (r in res.regions) {
            val b = res.bounds(r, fw, fh)
            assertTrue(b[0] >= 0 && b[1] >= 0 && b[2] <= fw && b[3] <= fh && b[2] > b[0] && b[3] > b[1])
        }
    }

    @Test fun tinyOrBlankImagesAreRejected() {
        assertNull(FingerRemoval.detect(IntArray(50 * 50) { -1 }, 50, 50))
        assertNull(FingerRemoval.detect(IntArray(300 * 400) { 0xFFF0EEEA.toInt() }, 300, 400))
        assertEquals(600 to 800, FingerRemoval.analysisSize(600, 800))
        assertEquals(600 to 800, FingerRemoval.analysisSize(3000, 4000))
    }
}
