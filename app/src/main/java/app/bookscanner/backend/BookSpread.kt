package app.bookscanner.backend

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * V-20：双页照片「先找整本书和书脊，再分页」。
 *
 * 书脊由随包的离线模型 book_spread 给出（tvpsoft/book-ml，Apache-2.0，见 resources/bookml）；
 * 书的外框由 [PageDetector] 给出，两者独立得到，互相吻合才采用。
 * 实拍中模型找书脊很稳，但书只拍到一页半时它的外框会歪，所以外框不单独采信模型。
 */
object BookSpread {
    /** 模型原始输出，坐标为正向照片归一化。 */
    class Reading(val spread: Double, val vertical: Boolean, val outline: List<PaperPoint>,
                  val top: PaperPoint, val bottom: PaperPoint)

    /** [splitAt] 书脊位置；[book] 整本书外框，没把握时为 null（只用书脊分页）。 */
    class Plan(val splitAt: Float, val top: PaperPoint, val bottom: PaperPoint, val book: PaperFrame?)

    /** 一页在自己那半边照片内的外框；[cut] 表示这一页外侧伸出了照片。 */
    class Half(val frame: PaperFrame, val cut: Boolean)

    private const val SIDE = 256
    const val MIN_SPREAD = 0.6
    const val MIN_CONFIDENCE = 0.45
    const val AGREE = 0.06
    /** 四周余量，展平后再精确裁掉。 */
    const val PAD_Y = 0.04
    const val PAD_X = 0.02

    private val model: TinyLite by lazy {
        val stream = requireNotNull(BookSpread::class.java.getResourceAsStream("/bookml/book_spread.tflite"))
        TinyLite(stream.use { it.readBytes() })
    }

    /** [luma] 为正向灰度图（0–255）。 */
    fun read(luma: IntArray, w: Int, h: Int): Reading {
        val out = synchronized(this) { model.run(stretch(luma, w, h)) }
        fun p(i: Int) = PaperPoint(
            out[4 + 2 * i].toDouble().coerceIn(0.0, 1.0), out[5 + 2 * i].toDouble().coerceIn(0.0, 1.0)
        )
        return Reading((out[2] + out[3]).toDouble(), out[2] >= out[3], List(4) { p(it) }, p(4), p(5))
    }

    /** 面积平均拉伸到模型输入大小。 */
    internal fun stretch(luma: IntArray, w: Int, h: Int): FloatArray {
        val rows = FloatArray(SIDE * h)
        val tx = weights(w)
        for (y in 0 until h) for (x in 0 until SIDE) {
            var s = 0f
            for (k in tx.first[x] until tx.first[x + 1]) s += luma[y * w + tx.second[k]] * tx.third[k]
            rows[y * SIDE + x] = s
        }
        val ty = weights(h)
        val out = FloatArray(SIDE * SIDE)
        for (y in 0 until SIDE) for (k in ty.first[y] until ty.first[y + 1]) {
            val s = ty.second[k] * SIDE
            val f = ty.third[k]
            for (x in 0 until SIDE) out[y * SIDE + x] += rows[s + x] * f
        }
        return out
    }

    private fun weights(n: Int): Triple<IntArray, IntArray, FloatArray> {
        val start = IntArray(SIDE + 1)
        val at = ArrayList<Int>()
        val f = ArrayList<Float>()
        val scale = n.toDouble() / SIDE
        for (i in 0 until SIDE) {
            start[i] = at.size
            val a = i * scale
            val z = min(n.toDouble(), a + scale)
            var k = a.toInt().coerceAtMost(n - 1)
            while (k < z - 1e-9) {
                at += k
                f += ((min(z, k + 1.0) - max(a, k.toDouble())) / (z - a)).toFloat()
                k++
            }
        }
        start[SIDE] = at.size
        return Triple(start, at.toIntArray(), f.toFloatArray())
    }

    /** V-22：几种尺寸各检测一次，四角逐个取中间值；只有一次成功时就用那一次。 */
    fun agree(found: List<PageDetector.Result>): PageDetector.Result? {
        if (found.size < 3) return found.firstOrNull()
        fun mid(of: (PageDetector.Result) -> Double) = found.map(of).sorted()[found.size / 2]
        fun corner(of: (PaperFrame) -> PaperPoint) = PaperPoint(mid { of(it.frame).x }, mid { of(it.frame).y })
        return try {
            PageDetector.Result(PaperFrame(corner { it.tl }, corner { it.tr }, corner { it.br }, corner { it.bl }), mid { it.confidence })
        } catch (_: IllegalArgumentException) {
            found.first()
        }
    }

    fun plan(reading: Reading, found: PageDetector.Result?): Plan? {
        if (reading.spread < MIN_SPREAD || !reading.vertical) return null
        val s = reading.top
        val e = reading.bottom
        if (abs(s.x - e.x) > 0.06 || e.y - s.y < 0.15) return null
        val at = (s.x + e.x) / 2
        if (at !in 0.1..0.9) return null
        val detected = found?.takeIf { it.confidence >= MIN_CONFIDENCE }?.frame
            ?.takeIf { agrees(it, s, e, AGREE) }
        val book = detected ?: outline(reading)?.takeIf { reading.spread >= 0.9 && agrees(it, s, e, 0.03) }
        return Plan(at.toFloat(), s, e, book)
    }

    private fun outline(r: Reading): PaperFrame? = try {
        PaperFrame(r.outline[0], r.outline[1], r.outline[2], r.outline[3])
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun yAt(a: PaperPoint, b: PaperPoint, x: Double) = a.y + (b.y - a.y) * (x - a.x) / (b.x - a.x)

    /** 外框须跨过书脊，且书脊两端落在外框上下边附近。 */
    private fun agrees(f: PaperFrame, s: PaperPoint, e: PaperPoint, slack: Double): Boolean =
        max(f.tl.x, f.bl.x) < min(s.x, e.x) - 0.08 && min(f.tr.x, f.br.x) > max(s.x, e.x) + 0.08 &&
            abs(yAt(f.tl, f.tr, s.x) - s.y) <= slack && abs(yAt(f.bl, f.br, e.x) - e.y) <= slack

    /** 把整本外框在书脊处切开，换算到 [region]（照片 [width]×[height] 中的一半）内的归一化坐标。 */
    fun half(plan: Plan, region: PageRegion, width: Int, height: Int): Half? {
        val f = plan.book ?: return null
        val left = region.left == 0
        val st = PaperPoint(plan.top.x, yAt(f.tl, f.tr, plan.top.x))
        val sb = PaperPoint(plan.bottom.x, yAt(f.bl, f.br, plan.bottom.x))
        val q = if (left) listOf(f.tl, st, sb, f.bl) else listOf(st, f.tr, f.br, sb)
        val padY = PAD_Y * ((q[3].y - q[0].y) + (q[2].y - q[1].y)) / 2
        val padX = PAD_X * ((q[1].x - q[0].x) + (q[2].x - q[3].x)) / 2
        val rw = region.right - region.left
        if (rw < 2 || height < 2) return null
        fun map(i: Int): PaperPoint {
            val outer = if (left) i == 0 || i == 3 else i == 1 || i == 2
            val x = q[i].x + if (!outer) 0.0 else if (left) -padX else padX
            val y = q[i].y + if (i < 2) -padY else padY
            return PaperPoint(
                ((x * (width - 1) - region.left) / (rw - 1)).coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0)
            )
        }
        val cut = if (left) max(f.tl.x, f.bl.x) <= 0.01 else min(f.tr.x, f.br.x) >= 0.99
        return try {
            Half(PaperFrame(map(0), map(1), map(2), map(3)), cut)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
