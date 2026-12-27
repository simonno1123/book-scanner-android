package app.bookscanner.ui

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 拍摄预览实时框出书页（V-01c）的纯计算部分：从相机分析帧取样成正向小图、YUV 转 RGB、
 * 以及让框稳定显示的跟踪器。只用于预览提示，不影响拍出的成品。
 */
object PreviewSampler {

    /**
     * 把传感器方向的画面（[srcW]×[srcH]，需顺时针转 [rotationDegrees] 才正向）取样成长边约 [longEdge]
     * 的正向 ARGB 小图。[pixel] 按传感器坐标返回 ARGB。返回 (像素, 宽, 高)。
     */
    fun sampleUpright(
        srcW: Int, srcH: Int, rotationDegrees: Int, longEdge: Int, pixel: (x: Int, y: Int) -> Int
    ): Triple<IntArray, Int, Int> {
        require(srcW > 0 && srcH > 0 && longEdge > 0)
        val rot = ((rotationDegrees % 360) + 360) % 360
        require(rot % 90 == 0)
        val uprightW = if (rot % 180 == 0) srcW else srcH
        val uprightH = if (rot % 180 == 0) srcH else srcW
        val s = min(1.0, longEdge.toDouble() / max(uprightW, uprightH))
        val w = max(1, (uprightW * s).roundToInt())
        val h = max(1, (uprightH * s).roundToInt())
        val out = IntArray(w * h)
        for (j in 0 until h) {
            val v = (j + 0.5) / h
            for (i in 0 until w) {
                val u = (i + 0.5) / w
                // 正向坐标 (u, v) → 传感器坐标（归一化）
                val sx: Double
                val sy: Double
                when (rot) {
                    0 -> { sx = u; sy = v }
                    90 -> { sx = v; sy = 1 - u }
                    180 -> { sx = 1 - u; sy = 1 - v }
                    else -> { sx = 1 - v; sy = u }
                }
                val x = (sx * srcW).toInt().coerceIn(0, srcW - 1)
                val y = (sy * srcH).toInt().coerceIn(0, srcH - 1)
                out[j * w + i] = pixel(x, y)
            }
        }
        return Triple(out, w, h)
    }

    /** 相机 YUV（全范围 BT.601）→ ARGB。 */
    fun yuvToArgb(y: Int, u: Int, v: Int): Int {
        val d = u - 128
        val e = v - 128
        val r = (y + 1.402 * e).roundToInt().coerceIn(0, 255)
        val g = (y - 0.344136 * d - 0.714136 * e).roundToInt().coerceIn(0, 255)
        val b = (y + 1.772 * d).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/**
 * 让预览上的框稳定、不乱跳：连续 [confirm] 次检测到相近位置才显示；位置做平滑；
 * 连续 [miss] 次没检测到（或位置突变）就先隐藏。角点为正向画面上的归一化坐标
 * （左上、右上、右下、左下的 x, y，共 8 个数），后面可再跟边线和书脊的点（V-24），一起平滑。
 * 只看四角判断是否突变；书脊偶尔一次没找到时先沿用上一次的。
 */
class FrameTracker(
    private val confirm: Int = 2,
    private val miss: Int = 2,
    private val near: Double = 0.04,
    private val smoothing: Double = 0.5
) {
    private var current: DoubleArray? = null
    private var hits = 0
    private var misses = 0
    private var short = 0

    /** 送入一次检测结果（null 表示没把握），返回此刻应显示的框（null 表示不显示）。 */
    fun update(corners: DoubleArray?): DoubleArray? {
        if (corners == null) {
            misses++
            if (misses >= miss) reset()
            return shown()
        }
        require(corners.size >= 8)
        val cur = current
        if (cur == null || distance(cur, corners) > near) {
            // 第一次或位置突变：重新开始确认
            current = corners.copyOf()
            hits = 1
            short = 0
        } else {
            val same = min(cur.size, corners.size)
            for (k in 0 until same) cur[k] += (corners[k] - cur[k]) * smoothing
            short = if (corners.size < cur.size) short + 1 else 0
            if (corners.size > cur.size) current = cur + corners.copyOfRange(same, corners.size)
            else if (short >= miss) {
                current = cur.copyOf(same)
                short = 0
            }
            hits++
        }
        misses = 0
        return shown()
    }

    fun reset() {
        current = null
        hits = 0
        misses = 0
    }

    private fun shown(): DoubleArray? = if (hits >= confirm) current?.copyOf() else null

    private fun distance(a: DoubleArray, b: DoubleArray): Double {
        var m = 0.0
        for (k in 0 until 8) m = max(m, abs(a[k] - b[k]))
        return m
    }
}
