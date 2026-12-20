package app.bookscanner.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import kotlin.math.abs

/**
 * V-03b：书脊一侧单边下沉的展平。样张由 tools/make_spine_samples.py 生成（程序画的假书页，
 * 无真实书籍内容），真值在 pages/spine.txt（实际纸边在 u = 0, 0.1, …, 1 处的位置）。
 * 合成图通过不代表实拍效果，待实拍验收。
 */
class SpineDroopTest {

    private class Image(val argb: IntArray, val w: Int, val h: Int)

    private class Sample(val name: String, val expect: String, val corners: List<Double>, val top: List<PaperPoint>, val bottom: List<PaperPoint>)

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

    private val samples: List<Sample> by lazy {
        javaClass.getResourceAsStream("/pages/spine.txt")!!.bufferedReader().readText().lines()
            .filter { it.isNotBlank() }.map { line ->
                val f = line.trim().split(Regex("\\s+"))
                val v = f.drop(2).map { it.toDouble() }
                val pts = (0 until 22).map { PaperPoint(v[8 + 2 * it], v[9 + 2 * it]) }
                Sample(f[0], f[1], v.take(8), pts.take(11), pts.drop(11))
            }
    }

    private fun frameOf(c: List<Double>) = PaperFrame(
        PaperPoint(c[0], c[1]), PaperPoint(c[2], c[3]), PaperPoint(c[4], c[5]), PaperPoint(c[6], c[7])
    )

    /**
     * 边界模型的上下边与真实纸边的最大竖向偏差（占画面高度）：对每个真值点，
     * 在模型边上找横坐标相同的点（二分），比较纵坐标。
     */
    private fun curveError(frame: PaperFrame, s: Sample): Double {
        val warp = PaperWarp(frame)
        var worst = 0.0
        for ((v, pts) in listOf(0.0 to s.top, 1.0 to s.bottom)) {
            for (p in pts) {
                val x0 = warp.source(0.0, v).x
                val x1 = warp.source(1.0, v).x
                val u = when {
                    p.x <= x0 -> 0.0
                    p.x >= x1 -> 1.0
                    else -> {
                        var lo = 0.0
                        var hi = 1.0
                        repeat(50) {
                            val mid = (lo + hi) / 2
                            if (warp.source(mid, v).x < p.x) lo = mid else hi = mid
                        }
                        lo
                    }
                }
                worst = maxOf(worst, abs(warp.source(u, v).y - p.y))
            }
        }
        return worst
    }

    @Test fun samplesCoverRequiredCases() {
        val names = samples.map { it.name }
        for (n in listOf(
            "spine_right_dark", "spine_left_light", "spine_steep_dark", "spine_steep_left_light",
            "spine_steep_tilted_dark", "spine_steep_shadow_gray", "spine_cliff_dark", "spine_tiny_dark"
        )) assertTrue("缺少样张 $n", n in names)
    }

    /** 从真值四角（平直）出发：应展平的样张边界贴合真实纸边；其余不变差；下沉很小的保持原样。 */
    @Test fun fitsSpineDroopFromTrueCorners() {
        for (s in samples) {
            val img = load(s.name)
            val start = frameOf(s.corners)
            val f = PageBow.refine(img.argb, img.w, img.h, start)
            val before = curveError(start, s)
            val after = curveError(f, s)
            when (s.expect) {
                "flatten" -> assertTrue("${s.name}: 偏差 $after（平直框 $before）", after <= 0.006 && after < before / 3)
                "better" -> assertTrue("${s.name}: 偏差 $after（平直框 $before）", after <= before + 0.002)
                "keep" -> assertSame(s.name, start, f)
            }
            // 下沉集中在书脊一段的样张必须用上新模型，且书脊在正确的一侧
            if ("steep" in s.name) {
                assertNotEquals("${s.name}: 应识别书脊下沉", 0.0, f.droopStart, 0.0)
                assertEquals("${s.name}: 书脊一侧", if ("left" in s.name) -1.0 else 1.0, Math.signum(f.droopStart), 0.0)
            }
        }
    }

    /**
     * 书页检测器（直线拟合）→ 弯曲估计：结果一律不比检测框差；检测框左右边对准纸边时，应展平的样张贴合纸边。
     * 已知：浅色桌面上书脊一侧的深色书沟阴影会让检测器把书沟那一条当成桌面、左右边内缩（V-01 的限制），
     * 这时书脊下沉的部分不在框内，展平无从谈起，只要求不变差。
     */
    @Test fun fitsSpineDroopAfterDetector() {
        var found = 0
        var covered = 0
        val report = StringBuilder()
        var ok = true
        for (s in samples) {
            val img = load(s.name)
            val r = PageDetector.detect(img.argb, img.w, img.h)
            if (r == null) {
                report.append("${s.name}: 未检测到\n")
                continue
            }
            found++
            val f = PageBow.refine(img.argb, img.w, img.h, r.frame)
            val before = curveError(r.frame, s)
            val after = curveError(f, s)
            val fr = r.frame
            val sides = abs(fr.tl.x - s.top[0].x) <= 0.02 && abs(fr.bl.x - s.bottom[0].x) <= 0.02 &&
                abs(fr.tr.x - s.top[10].x) <= 0.02 && abs(fr.br.x - s.bottom[10].x) <= 0.02
            if (sides && s.expect == "flatten") covered++
            val pass = after <= before + 0.002 && (s.expect != "flatten" || !sides || after <= 0.01)
            if (!pass) ok = false
            report.append("${s.name}: 偏差 $after（检测框 $before）droop=${f.droopStart} " +
                "框=${listOf(fr.tl, fr.tr, fr.br, fr.bl)}${if (sides) "" else "（左右边未对准）"} ${if (pass) "" else "✗"}\n")
            // 采用的裁边（含余量）网格有效，书脊下沉随框保留
            val crop = DetectedCrop.accept(r.copy(frame = f), null)
            if (crop != null && f.droopStart != 0.0) {
                assertEquals(s.name, f.droopStart, crop.droopStart, 0.0)
                PaperWarp(crop)
            }
        }
        assertTrue(report.toString(), ok && found >= samples.size - 2 && covered >= 4)
    }

    /** 已有样张（直边、整页对称弯曲、手指、双页）一律不用书脊下沉模型，结果与以前相同。 */
    @Test fun existingSamplesNeverUseDroop() {
        val names = ArrayList<String>()
        for (file in listOf("truth.txt", "curves.txt")) {
            javaClass.getResourceAsStream("/pages/$file")!!.bufferedReader().readText().lines()
                .filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+")) }
                .filter { file == "curves.txt" || it[1] != "none" }.forEach { names += it[0] }
        }
        for (name in names) {
            val img = load(name)
            val r = PageDetector.detect(img.argb, img.w, img.h) ?: continue
            assertEquals(name, 0.0, PageBow.refine(img.argb, img.w, img.h, r.frame).droopStart, 0.0)
        }
    }

    // —— 程序画出的干净样张：纸面 (60..239, 60..340)，书脊一端按 u^8 下沉（上边向下、下边向上收） ——

    private val w = 300
    private val h = 400
    private val start = frameOf(listOf(60.0 / 299, 60.0 / 399, 239.0 / 299, 60.0 / 399, 239.0 / 299, 340.0 / 399, 60.0 / 299, 340.0 / 399))

    private fun page(droop: Double, left: Boolean = false, blobs: List<IntArray> = emptyList()): IntArray =
        IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val blob = blobs.any { b -> x in b[0]..b[1] && y in b[2]..b[3] }
            val u = (x - 60) / 179.0
            val t = if (left) 1 - u else u
            val s = if (u in 0.0..1.0) droop * (h - 1) * Math.pow(t, 8.0) else 0.0
            if (blob || (x in 60..239 && y >= 60 + s && y <= 340 - 0.8 * s)) 0xFFEEEEEE.toInt() else 0xFF3A3020.toInt()
        }

    @Test fun cleanDroopOnEitherSide() {
        for (left in listOf(false, true)) {
            val f = PageBow.refine(page(0.05, left), w, h, start)
            assertEquals("left=$left", if (left) -1.0 else 1.0, Math.signum(f.droopStart), 0.0)
            assertTrue("left=$left 上边 ${f.topDroop}", f.topDroop > 0.03)
            assertTrue("left=$left 下边 ${f.bottomDroop}", f.bottomDroop < -0.025)
            // 书脊一端的角点跟着纸边走，另一端几乎不动
            val farTop = if (left) f.tr.y else f.tl.y
            assertEquals(60.0 / 399, farTop, 0.006)
        }
    }

    /** 平直纸张：原样返回。 */
    @Test fun straightPageIsUnchanged() {
        assertSame(start, PageBow.refine(page(0.0), w, h, start))
    }

    /** 只有上边一角外有亮东西（不是两条边都下沉）：不当作书脊下沉。 */
    @Test fun objectAtOneCornerIsNotDroop() {
        val f = PageBow.refine(page(0.0, blobs = listOf(intArrayOf(225, 239, 40, 60))), w, h, start)
        assertEquals(0.0, f.droopStart, 0.0)
    }

    /** 上下边在一端一起向外张开（上边向上、下边向下）：更像两角外的杂物，不处理。 */
    @Test fun outwardSpreadIsNotDroop() {
        val f = PageBow.refine(page(-0.05), w, h, start)
        assertEquals(0.0, f.droopStart, 0.0)
    }

    @Test fun frameValidatesDroop() {
        val c = listOf(PaperPoint(0.1, 0.1), PaperPoint(0.9, 0.1), PaperPoint(0.9, 0.9), PaperPoint(0.1, 0.9))
        fun make(start: Double, top: Double, bottom: Double) = PaperFrame(c[0], c[1], c[2], c[3], 0.0, 0.0, start, top, bottom)
        val ok = make(0.6, 0.03, -0.02)
        assertTrue(ok.curved)
        PaperWarp(ok)
        assertThrows(IllegalArgumentException::class.java) { make(0.0, 0.03, 0.0) } // 有下沉却没有起点
        assertThrows(IllegalArgumentException::class.java) { make(0.2, 0.03, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { make(-0.99, 0.03, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { make(Double.NaN, 0.03, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { make(0.6, 0.2, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { make(0.6, Double.NaN, 0.0) }
        // 下沉把上边拉出画面：网格无效
        val edge = PaperFrame(PaperPoint(0.1, 0.0), PaperPoint(0.9, 0.0), c[2], c[3], 0.0, 0.0, -0.6, -0.05, 0.0)
        assertThrows(IllegalArgumentException::class.java) { PaperWarp(edge) }
    }

    @Test fun droopShapeAndWarp() {
        assertEquals(0.0, PaperFrame.droopShape(0.5, 0.0), 0.0)
        assertEquals(0.0, PaperFrame.droopShape(0.6, 0.6), 1e-12)
        assertEquals(0.125, PaperFrame.droopShape(0.8, 0.6), 1e-12)
        assertEquals(1.0, PaperFrame.droopShape(1.0, 0.6), 1e-12)
        assertEquals(1.0, PaperFrame.droopShape(0.0, -0.6), 1e-12)
        assertEquals(0.0, PaperFrame.droopShape(0.5, -0.6), 1e-12)
        val f = PaperFrame(
            PaperPoint(0.1, 0.1), PaperPoint(0.9, 0.1), PaperPoint(0.9, 0.9), PaperPoint(0.1, 0.9),
            0.0, 0.0, 0.6, 0.04, -0.02
        )
        val warp = PaperWarp(f)
        assertEquals(0.1, warp.source(0.5, 0.0).y, 1e-9)
        assertEquals(0.14, warp.source(1.0, 0.0).y, 1e-9)
        assertEquals(0.88, warp.source(1.0, 1.0).y, 1e-9)
        assertEquals(0.5 + 0.01, warp.source(1.0, 0.5).y, 1e-9) // 中间各行线性过渡
    }
}
