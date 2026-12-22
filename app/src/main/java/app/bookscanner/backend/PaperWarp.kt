package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Pixel centres normalised to [0,1], clockwise from the top left. */
data class PaperPoint(val x: Double, val y: Double)

data class PaperFrame(
    val tl: PaperPoint, val tr: PaperPoint, val br: PaperPoint, val bl: PaperPoint,
    /** Vertical displacement at the midpoint of the upper and lower edges. */
    val topBow: Double = 0.0, val bottomBow: Double = 0.0,
    /**
     * V-03b：书脊一侧单边下沉。0 表示没有；正值 s 表示书脊在右，从 u = s 起向右下沉；
     * 负值 -s 表示书脊在左，从 u = 1 - s 起向左下沉（s 在 [MIN_DROOP_START, MAX_DROOP_START]）。
     * 下沉形状为 [droopShape]，到书脊一端为 1。
     */
    val droopStart: Double = 0.0,
    /** 上、下边在书脊一端的额外竖向位移（占画面高度，向下为正），中间各行线性过渡。 */
    val topDroop: Double = 0.0, val bottomDroop: Double = 0.0
) {
    init {
        val p = listOf(tl, tr, br, bl)
        require(p.all { it.x in 0.0..1.0 && it.y in 0.0..1.0 })
        require(abs(topBow) <= 0.12 && abs(bottomBow) <= 0.12)
        require(abs(topDroop) <= 0.12 && abs(bottomDroop) <= 0.12)
        require(
            if (droopStart == 0.0) topDroop == 0.0 && bottomDroop == 0.0
            else abs(droopStart) in MIN_DROOP_START..MAX_DROOP_START
        )
        // Reject folds, near-degenerate quads and implausible orientations.
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            val c = p[(i + 2) % 4]
            require((b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) > 0.08)
        }
        require(tr.x > tl.x && br.x > bl.x && bl.y > tl.y && br.y > tr.y)
    }

    /** 是否有任何弯曲（抛物线或书脊下沉）。 */
    val curved: Boolean get() = topBow != 0.0 || bottomBow != 0.0 || droopStart != 0.0

    companion object {
        const val MIN_DROOP_START = 0.3
        const val MAX_DROOP_START = 0.95

        /** 书脊下沉形状：起点以外为 0，向书脊一端按三次方增长到 1（一阶导数连续）。 */
        fun droopShape(u: Double, start: Double): Double {
            if (start == 0.0) return 0.0
            val s = abs(start)
            val t = if (start > 0) (u - s) / (1 - s) else ((1 - u) - s) / (1 - s)
            if (t <= 0) return 0.0
            val c = if (t > 1) 1.0 else t
            return c * c * c
        }
    }
}

/** Inverse mapping from the output square into the original image. */
class PaperWarp(private val frame: PaperFrame) {
    private val a = frame.tl
    private val b = frame.tr
    private val c = frame.br
    private val d = frame.bl
    private val sx = a.x - b.x + c.x - d.x
    private val sy = a.y - b.y + c.y - d.y
    private val det = (b.x - c.x) * (d.y - c.y) - (d.x - c.x) * (b.y - c.y)
    private val g = (sx * (d.y - c.y) - sy * (d.x - c.x)) / det
    private val h = (sy * (b.x - c.x) - sx * (b.y - c.y)) / det

    fun source(u: Double, v: Double): PaperPoint {
        require(u in 0.0..1.0 && v in 0.0..1.0)
        val w = 1 + g * u + h * v
        val x = (a.x + (b.x * (1 + g) - a.x) * u + (d.x * (1 + h) - a.x) * v) / w
        val y = (a.y + (b.y * (1 + g) - a.y) * u + (d.y * (1 + h) - a.y) * v) / w
        val bow = (1 - v) * frame.topBow + v * frame.bottomBow
        val droop = (1 - v) * frame.topDroop + v * frame.bottomDroop
        return PaperPoint(x, y + 4 * u * (1 - u) * bow + PaperFrame.droopShape(u, frame.droopStart) * droop)
    }

    // Interpolate a 32 x 32 grid. Check both triangles of every cell before rendering.
    private val grid = Array(33) { j -> Array(33) { i -> source(i / 32.0, j / 32.0) } }

    init {
        fun area(p: PaperPoint, q: PaperPoint, r: PaperPoint) =
            (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
        for (j in 0..32) for (i in 0..32) {
            val p = grid[j][i]
            require(p.x in -1e-9..1.000000001 && p.y in -1e-9..1.000000001)
            if (i == 0 || j == 0) continue
            val q = grid[j - 1][i - 1]
            val r = grid[j - 1][i]
            val s = grid[j][i - 1]
            require(area(q, r, p) > 0 && area(q, p, s) > 0 &&
                area(q, r, s) > 0 && area(r, p, s) > 0)
        }
    }

    /** V-22：[enlarge]>1 时按比例放大输出，书在照片里占得小时保住笔画。 */
    fun size(width: Int, height: Int, enlarge: Double): Pair<Int, Int> {
        val (w, h) = size(width, height)
        return (w * enlarge).roundToInt() to (h * enlarge).roundToInt()
    }

    fun size(width: Int, height: Int): Pair<Int, Int> {
        require(width >= 2 && height >= 2)
        fun length(p: PaperPoint, q: PaperPoint) =
            hypot((p.x - q.x) * (width - 1), (p.y - q.y) * (height - 1))
        return (1 + maxOf(length(a, b), length(d, c)).roundToInt()).coerceIn(2, width) to
            (1 + maxOf(length(a, d), length(b, c)).roundToInt()).coerceIn(2, height)
    }

    /** Opaque camera RGB. Reuses one scanline, consumed synchronously by writeRow. */
    fun render(pixels: IntArray, width: Int, height: Int, enlarge: Double = 1.0, writeRow: (Int, IntArray) -> Unit) {
        require(width.toLong() * height == pixels.size.toLong())
        val (outW, outH) = size(width, height, enlarge)
        val row = IntArray(outW)
        for (y in 0 until outH) {
            val v = y * 32.0 / (outH - 1)
            val j = v.toInt().coerceAtMost(31)
            val t = v - j
            for (x in row.indices) {
                val u = x * 32.0 / (outW - 1)
                val i = u.toInt().coerceAtMost(31)
                val s = u - i
                val p = grid[j][i]
                val q = grid[j][i + 1]
                val r = grid[j + 1][i]
                val z = grid[j + 1][i + 1]
                val px = mix(p.x, q.x, r.x, z.x, s, t).coerceIn(0.0, 1.0) * (width - 1)
                val py = mix(p.y, q.y, r.y, z.y, s, t).coerceIn(0.0, 1.0) * (height - 1)
                val ix = px.toInt().coerceAtMost(width - 2)
                val iy = py.toInt().coerceAtMost(height - 2)
                val k = iy * width + ix
                var color = 0xff000000.toInt()
                for (shift in 0..16 step 8) {
                    val value = mix(channel(pixels[k], shift), channel(pixels[k + 1], shift),
                        channel(pixels[k + width], shift), channel(pixels[k + width + 1], shift),
                        px - ix, py - iy)
                    color = color or (value.roundToInt() shl shift)
                }
                row[x] = color
            }
            writeRow(y, row)
        }
    }

    private fun channel(rgb: Int, shift: Int) = ((rgb ushr shift) and 255).toDouble()
    private fun mix(a: Double, b: Double, c: Double, d: Double, s: Double, t: Double) =
        (a + (b - a) * s) * (1 - t) + (c + (d - c) * s) * t
}
