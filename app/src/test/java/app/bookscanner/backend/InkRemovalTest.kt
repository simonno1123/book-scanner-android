package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

/**
 * 去除彩色手写笔迹（V-07）。合成样张由 tools/make_ink_samples.py 生成（程序画的假书页、假笔迹和假印章，
 * 无真实书籍、笔迹或印章）。合成图通过不代表实拍效果，待实拍验收。
 */
class InkRemovalTest {

    private class Sample(val name: String, val ink: Boolean)

    private class Img(val w: Int, val h: Int, val argb: IntArray)

    private val samples: List<Sample> by lazy {
        val text = javaClass.getResourceAsStream("/ink/truth.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.trim().split(Regex("\\s+"))
            Sample(f[0], f[1] == "ink")
        }
    }

    private fun load(path: String): Img? {
        val stream = javaClass.getResourceAsStream(path) ?: return null
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码
        val img = stream.use {
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, it)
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

    private fun page(name: String) = load("/ink/$name.jpg")!!

    private fun mask(name: String, kind: String): BooleanArray? {
        val m = load("/ink/$name.$kind.png") ?: return null
        return BooleanArray(m.w * m.h) { (m.argb[it] and 255) > 127 }
    }

    /** 距离 mask 不超过 r 像素。 */
    private fun dilate(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val out = BooleanArray(m.size)
        for (y in 0 until h) for (x in 0 until w) {
            if (!m[y * w + x]) continue
            for (dy in -r..r) for (dx in -r..r) {
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) out[yy * w + xx] = true
            }
        }
        return out
    }

    /** 明显带色（与整页纸色比较）的像素。 */
    private fun colored(p: Int, paper: Int): Boolean = InkRemoval.deviation(p, paper) >= 22.0

    @Test fun samplesCoverRequiredCases() {
        val names = samples.map { it.name }
        for (n in listOf("margin_notes_blue", "red_underline_circle", "strokes_over_text", "green_checks", "pale_thin_blue",
            "yellow_paper_blue", "shadow_purple", "notes_with_seal", "red_lines_with_seal",
            "plain", "yellow_paper", "color_fringe", "color_fringe_mild", "seal_only", "color_figure", "highlighter", "gray_page_with_notes",
            "full_color_photo")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    @Test fun inkIsFoundAndRemoved() {
        for (s in samples.filter { it.ink }) {
            val p = page(s.name)
            val res = InkRemoval.detect(p.argb, p.w, p.h)
            assertNotNull("${s.name} 应找到笔迹", res)
            val m = mask(s.name, "mask")!!
            val out = p.argb.copyOf()
            assertTrue(res!!.fillAll(out, p.w, p.h) > 0)
            // 笔迹处去除后基本不再带色
            val paper = InkRemoval.paperColor(p.argb, p.w, p.h)
            var before = 0
            var after = 0
            for (i in m.indices) if (m[i]) {
                if (colored(p.argb[i], paper)) before++
                if (colored(out[i], paper)) after++
            }
            assertTrue("${s.name} 笔迹带色像素 $before", before > 50)
            assertTrue("${s.name} 去除后残留带色 $after / $before", after <= before * 0.03)
        }
    }

    @Test fun pixelsAwayFromInkAreUntouched() {
        for (s in samples.filter { it.ink }) {
            val p = page(s.name)
            val res = InkRemoval.detect(p.argb, p.w, p.h)!!
            val near = dilate(mask(s.name, "mask")!!, p.w, p.h, 4)
            val out = p.argb.copyOf()
            res.fillAll(out, p.w, p.h)
            var stray = 0
            for (i in out.indices) if (!near[i] && out[i] != p.argb[i]) stray++
            assertTrue("${s.name} 离笔迹较远却被改动的像素 $stray", stray <= p.w * p.h * 0.0005)
        }
    }

    @Test fun printedTextIsKeptEvenUnderInk() {
        // 印刷文字（画笔迹之前的深色像素）在处理范围内也必须保留为深色（压缩造成的偏色可以去掉），被笔迹压住的也一样
        var underTotal = 0
        for (s in samples.filter { it.ink }) {
            val p = page(s.name)
            val res = InkRemoval.detect(p.argb, p.w, p.h)!!
            val out = p.argb.copyOf()
            res.fillAll(out, p.w, p.h)
            val printed = mask(s.name, "print")!!
            val inkTruth = dilate(mask(s.name, "mask")!!, p.w, p.h, 1)
            var free = 0
            var freeKept = 0
            var under = 0
            var underDark = 0
            for (y in 0 until p.h) for (x in 0 until p.w) {
                val i = y * p.w + x
                if (!printed[i] || !res.covers(x, y)) continue
                if (inkTruth[i]) {
                    under++
                    if (InkRemoval.luma(out[i]) < 120) underDark++
                } else if (InkRemoval.luma(p.argb[i]) < 120) {
                    free++
                    if (InkRemoval.luma(out[i]) < 120) freeKept++
                }
            }
            assertTrue("${s.name} 范围内未被压住的文字仍为深色 $freeKept / $free", freeKept >= free * 0.98)
            assertTrue("${s.name} 被笔迹压住的文字仍为深色 $underDark / $under", underDark >= under * 0.95)
            if (s.name == "strokes_over_text") underTotal = under
        }
        assertTrue("穿过正文的笔迹下应有文字像素 $underTotal", underTotal > 300)
    }

    @Test fun noDarkLeftoversInsideStrokes() {
        // 明显带色的笔迹处（离文字较远）去除后不应留下深色残点
        for (s in samples.filter { it.ink }) {
            val p = page(s.name)
            val res = InkRemoval.detect(p.argb, p.w, p.h)!!
            val out = p.argb.copyOf()
            res.fillAll(out, p.w, p.h)
            val printNear = dilate(mask(s.name, "print")!!, p.w, p.h, 3)
            val ink = mask(s.name, "mask")!!
            var total = 0
            var dark = 0
            for (i in ink.indices) if (ink[i] && !printNear[i]) {
                val bg = res.paperAt(i % p.w + 0.5, i / p.w + 0.5)
                // 只看原图上明显带色的笔迹像素（阴影里几乎看不出颜色的笔尖本来就无法与文字区分，保守保留）
                if (InkRemoval.deviation(p.argb[i], bg) < 22.0) continue
                total++
                if (InkRemoval.luma(out[i]) * 5 < InkRemoval.luma(bg) * 3) dark++
            }
            assertTrue("${s.name} 笔迹处残留深色点 $dark / $total", dark <= total * 0.01)
        }
    }

    @Test fun sealsAreKept() {
        for (name in listOf("notes_with_seal", "red_lines_with_seal")) {
            val p = page(name)
            val res = InkRemoval.detect(p.argb, p.w, p.h)!!
            assertEquals("$name 应保留 1 个印章", 1, res.seals)
            val seal = mask(name, "seal")!!
            var total = 0
            var touched = 0
            for (i in seal.indices) if (seal[i]) {
                total++
                if (res.covers(i % p.w, i / p.w)) touched++
            }
            assertTrue("$name 印章像素被处理 $touched / $total", touched == 0)
        }
    }

    @Test fun unsurePagesAreLeftAlone() {
        for (s in samples.filter { !it.ink }) {
            val p = page(s.name)
            assertNull("${s.name} 不应处理", InkRemoval.detect(p.argb, p.w, p.h))
        }
    }

    @Test fun nothingLeftToFindAfterRemoval() {
        for (s in samples.filter { it.ink && !it.name.contains("seal") }) {
            val p = page(s.name)
            val out = p.argb.copyOf()
            InkRemoval.detect(p.argb, p.w, p.h)!!.fillAll(out, p.w, p.h)
            assertNull("${s.name} 去除后不应再找到笔迹", InkRemoval.detect(out, p.w, p.h))
        }
    }

    @Test fun resultScalesToFullSizePage() {
        // 原尺寸为分析图 2 倍：按分析结果处理大图，大图上的笔迹也应盖掉
        val p = page("margin_notes_blue")
        val res = InkRemoval.detect(p.argb, p.w, p.h)!!
        val m = mask("margin_notes_blue", "mask")!!
        val fw = p.w * 2
        val fh = p.h * 2
        val big = IntArray(fw * fh) { i -> p.argb[(i / fw / 2) * p.w + (i % fw) / 2] }
        assertTrue(res.fillAll(big, fw, fh) > 0)
        val paper = InkRemoval.paperColor(p.argb, p.w, p.h)
        var before = 0
        var after = 0
        for (i in big.indices) {
            if (!m[(i / fw / 2) * p.w + (i % fw) / 2]) continue
            val src = p.argb[(i / fw / 2) * p.w + (i % fw) / 2]
            if (colored(src, paper)) before++
            if (colored(big[i], paper)) after++
        }
        assertTrue("大图残留带色 $after / $before", before > 0 && after <= before * 0.03)
        for (b in res.marks) {
            val r = res.bounds(b, fw, fh)
            assertTrue(r[0] >= 0 && r[1] >= 0 && r[2] <= fw && r[3] <= fh && r[2] > r[0] && r[3] > r[1])
        }
    }

    @Test fun tinyOrBlankImagesAreRejected() {
        assertNull(InkRemoval.detect(IntArray(50 * 50) { -1 }, 50, 50))
        assertNull(InkRemoval.detect(IntArray(300 * 400) { 0xFFF0EEEA.toInt() }, 300, 400))
        assertEquals(750 to 1000, InkRemoval.analysisSize(750, 1000))
        assertEquals(750 to 1000, InkRemoval.analysisSize(3000, 4000))
    }
}
