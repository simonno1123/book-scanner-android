package app.bookscanner.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperPoint
import kotlin.math.hypot

/**
 * 复核页的边界预览与调整（C-08）。显示该页成品，叠加四角与上下缘中点共 6 个手柄：
 * 拖四角调整透视，拖上下缘中点调整弯曲。坐标换算见 [FrameGeometry]。
 * 边界无效（交叉、过窄、弯曲过大）时以红色显示，[frame] 为 null，调用方应禁止确认。
 */
class FrameEditView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 边界变化时回调；null 表示当前边界无效。 */
    var onFrameChanged: ((PaperFrame?) -> Unit)? = null

    private var image: Bitmap? = null
    private var corners = FrameGeometry.FULL.toMutableList()
    private var topBow = 0.0
    private var bottomBow = 0.0
    /** 正在拖动的手柄：0..3 四角，4 上缘中点，5 下缘中点，-1 无。 */
    private var active = -1

    private val density = resources.displayMetrics.density
    private val inset = 18f * density
    private val touchRadius = 32f * density
    private val handleRadius = 9f * density

    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1A1A1A.toInt()
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val dst = RectF()

    init {
        contentDescription = "页面边界：拖动四角和上下缘中点，对准纸张边缘"
    }

    /** 设置预览图与初始边界（建议框为 null 时用整页）。bitmap 由调用方持有与回收。 */
    fun setPage(bitmap: Bitmap, suggestion: PaperFrame?) {
        image = bitmap
        if (suggestion != null) {
            corners = mutableListOf(suggestion.tl, suggestion.tr, suggestion.br, suggestion.bl)
            topBow = suggestion.topBow
            bottomBow = suggestion.bottomBow
        } else {
            corners = FrameGeometry.FULL.toMutableList()
            topBow = 0.0
            bottomBow = 0.0
        }
        notifyChanged()
        invalidate()
    }

    /** 当前边界；无效时为 null。 */
    val frame: PaperFrame? get() = FrameGeometry.frameOf(corners, topBow, bottomBow)

    private fun geometry(): FrameGeometry? {
        val bmp = image ?: return null
        if (width <= 0 || height <= 0) return null
        return FrameGeometry(width.toFloat(), height.toFloat(), bmp.width, bmp.height, inset)
    }

    private fun handles(): List<PaperPoint> = corners + listOf(
        FrameGeometry.mid(corners[0], corners[1], topBow),
        FrameGeometry.mid(corners[3], corners[2], bottomBow)
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = image ?: return
        val g = geometry() ?: return
        if (bmp.isRecycled) return
        dst.set(g.left, g.top, g.left + g.width, g.top + g.height)
        canvas.drawBitmap(bmp, null, dst, imagePaint)

        val ok = frame != null
        val color = if (ok) 0xFFF2B134.toInt() else 0xFFE5484D.toInt()
        linePaint.color = color
        handlePaint.color = color
        val h = handles()
        fun vx(p: PaperPoint) = g.toViewX(p.x)
        fun vy(p: PaperPoint) = g.toViewY(p.y)
        path.reset()
        path.moveTo(vx(h[0]), vy(h[0]))
        // 二次曲线经过中点手柄：控制点 = 2 × 中点 − 两端中点
        path.quadTo(2 * vx(h[4]) - (vx(h[0]) + vx(h[1])) / 2, 2 * vy(h[4]) - (vy(h[0]) + vy(h[1])) / 2, vx(h[1]), vy(h[1]))
        path.lineTo(vx(h[2]), vy(h[2]))
        path.quadTo(2 * vx(h[5]) - (vx(h[3]) + vx(h[2])) / 2, 2 * vy(h[5]) - (vy(h[3]) + vy(h[2])) / 2, vx(h[3]), vy(h[3]))
        path.close()
        canvas.drawPath(path, linePaint)
        for (p in h) {
            canvas.drawCircle(vx(p), vy(p), handleRadius, handlePaint)
            canvas.drawCircle(vx(p), vy(p), handleRadius * 0.45f, handleInner)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val g = geometry() ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val h = handles()
                var best = -1
                var bestD = touchRadius
                h.forEachIndexed { i, p ->
                    val d = hypot(g.toViewX(p.x) - event.x, g.toViewY(p.y) - event.y)
                    if (d <= bestD) {
                        best = i
                        bestD = d
                    }
                }
                active = best
                if (active < 0) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (active < 0) return false
                val p = g.toNorm(event.x, event.y)
                when (active) {
                    in 0..3 -> {
                        // 移动角点时保持弯曲量不变
                        corners[active] = p
                    }
                    4 -> topBow = FrameGeometry.bow(corners[0], corners[1], p)
                    5 -> bottomBow = FrameGeometry.bow(corners[3], corners[2], p)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active < 0) return false
                active = -1
                notifyChanged()
                invalidate()
                return true
            }
        }
        return false
    }

    private fun notifyChanged() {
        onFrameChanged?.invoke(frame)
    }
}
