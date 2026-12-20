package app.bookscanner.ui

import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint

/**
 * 复核页边界编辑的坐标换算（C-08，纯逻辑，便于单元测试）。
 *
 * 预览把该页成品按比例居中放进控件（fit-center），四周可能有留白。
 * 边界坐标一律相对页面图像内容归一化到 [0,1]（像素中心，左上为原点），与 PageImaging / PaperFrame 一致，
 * 不含预览留白。控件坐标与归一化坐标的换算都在这里。
 */
class FrameGeometry(viewW: Float, viewH: Float, imageW: Int, imageH: Int, inset: Float = 0f) {
    val left: Float
    val top: Float
    val width: Float
    val height: Float

    init {
        require(imageW > 0 && imageH > 0)
        val aw = (viewW - 2 * inset).coerceAtLeast(1f)
        val ah = (viewH - 2 * inset).coerceAtLeast(1f)
        val scale = minOf(aw / imageW, ah / imageH)
        width = imageW * scale
        height = imageH * scale
        left = (viewW - width) / 2
        top = (viewH - height) / 2
    }

    fun toViewX(nx: Double): Float = left + (nx * width).toFloat()
    fun toViewY(ny: Double): Float = top + (ny * height).toFloat()

    /** 控件坐标 → 归一化坐标，超出图像内容的部分夹到边缘。 */
    fun toNorm(x: Float, y: Float): PaperPoint = PaperPoint(
        ((x - left) / width).toDouble().coerceIn(0.0, 1.0),
        ((y - top) / height).toDouble().coerceIn(0.0, 1.0)
    )

    companion object {
        /** PaperFrame 允许的最大弯曲量。 */
        const val MAX_BOW = 0.12

        /** 没有建议框时的初始边界：整页。 */
        val FULL = listOf(PaperPoint(0.0, 0.0), PaperPoint(1.0, 0.0), PaperPoint(1.0, 1.0), PaperPoint(0.0, 1.0))

        /** 上下缘中点手柄相对两角连线中点的纵向偏移，即弯曲量（夹到允许范围）。 */
        fun bow(a: PaperPoint, b: PaperPoint, mid: PaperPoint): Double =
            (mid.y - (a.y + b.y) / 2).coerceIn(-MAX_BOW, MAX_BOW)

        /** 两角连线中点再加弯曲量，得到中点手柄位置。 */
        fun mid(a: PaperPoint, b: PaperPoint, bow: Double): PaperPoint =
            PaperPoint((a.x + b.x) / 2, ((a.y + b.y) / 2 + bow).coerceIn(0.0, 1.0))

        /**
         * 四角（左上起顺时针）与上下弯曲量组成边界；交叉、过窄或越界时返回 null，不能确认。
         * V-03b：可带书脊一侧下沉（见 [PaperFrame.droopStart]）。
         */
        fun frameOf(
            corners: List<PaperPoint>, topBow: Double, bottomBow: Double,
            droopStart: Double = 0.0, topDroop: Double = 0.0, bottomDroop: Double = 0.0
        ): PaperFrame? {
            if (corners.size != 4) return null
            return try {
                PaperFrame(corners[0], corners[1], corners[2], corners[3], topBow, bottomBow, droopStart, topDroop, bottomDroop)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** 上缘或下缘在 u（0 为左端、1 为右端）处的位置：两角连线 + 抛物线弯曲 + 书脊下沉，用于画出边界。 */
        fun edgePoint(a: PaperPoint, b: PaperPoint, bow: Double, droopStart: Double, droop: Double, u: Double): PaperPoint =
            PaperPoint(
                a.x + (b.x - a.x) * u,
                a.y + (b.y - a.y) * u + 4 * u * (1 - u) * bow + PaperFrame.droopShape(u, droopStart) * droop
            )
    }
}
