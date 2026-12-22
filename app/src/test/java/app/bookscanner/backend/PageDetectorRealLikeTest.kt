package app.bookscanner.backend

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs

/**
 * V-01d：按负责人 2026-12-21 实拍照片中出现的场景画的合成样张（tools/make_reallike_samples.py，
 * 程序画的假书页，无真实书籍或照片内容）：左页阴影、书下白卡片、旁边与书页一样亮的浅色地面、键盘、
 * 深色衣服、手指、被灯照亮的木桌、书被画面切掉一侧。
 *
 * 要求：page 样张必须找到且四角误差 ≤ 2%；maybe 样张可以放弃，但一旦给出结果必须准确——
 * 尤其不能只框一页（切掉半本书），也不能把粘连到画面边缘的地面当成书。
 */
class PageDetectorRealLikeTest {

    private class Sample(val name: String, val kind: String, val corners: List<Double>)

    private val samples: List<Sample> by lazy {
        val text = javaClass.getResourceAsStream("/pages_real/truth.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() }.map { line ->
            val f = line.trim().split(Regex("\\s+"))
            Sample(f[0], f[1], f.drop(2).map { it.toDouble() })
        }
    }

    private fun detect(name: String, size: Int = PageDetector.SIZE): PageDetector.Result? {
        // 单元测试编译时只有 android.jar（没有 javax.imageio），运行在桌面 JDK 上，故用反射调用 ImageIO 解码 JPEG
        val img = javaClass.getResourceAsStream("/pages_real/$name.jpg")!!.use { stream ->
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

    @Test fun samplesPresent() {
        val names = samples.map { it.name }.toSet()
        for (n in listOf("small_spread_strip", "small_spread_finger", "large_cut_right", "strip_to_edge_lit_wood")) {
            assertTrue("缺少样张 $n", n in names)
        }
    }

    @Test fun findsWholeBookDespiteClutter() {
        for (s in samples.filter { it.kind == "page" }) {
            val r = detect(s.name)
            assertNotNull("${s.name}: 应找到书页", r)
            val e = error(r!!, s.corners)
            assertTrue("${s.name}: 角点误差 $e", e <= 0.02)
        }
    }

    @Test fun neverCropsHalfABookOrTheFloor() {
        for (s in samples.filter { it.kind == "maybe" }) {
            val r = detect(s.name) ?: continue
            val e = error(r, s.corners)
            assertTrue("${s.name}: 给出结果时角点误差 $e（不能只框一页或框进地面）", e <= 0.02)
        }
    }

    @Test fun previewSizeNeverGuessesWrong() {
        for (s in samples) {
            val r = detect(s.name, 240) ?: continue
            val e = error(r, s.corners)
            assertTrue("${s.name} @240: 给出结果时角点误差 $e", e <= 0.03)
        }
    }
}
