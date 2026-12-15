package app.bookscanner.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * 叠在相机预览上的双页分割线。只在双页模式下显示，可拖动；松手时回调新的分割比例。
 *
 * 位置换算由 [PreviewGeometry] 完成，本控件只负责绘制与拖动。
 * 触摸只在分割线附近被消费，其余位置交给下层（点按对焦）。
 */
class SplitOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 拖动结束时回调输出图上的分割比例。 */
    var onSplitChanged: ((Float) -> Unit)? = null

    private var imageAspect = 3f / 4f
    private var extraRotation = 0
    private var splitAt = 0.5f
    private var dragging = false

    private val density = resources.displayMetrics.density
    private val touchSlop = 28f * density
    private val minSplit = 0.1f
    private val maxSplit = 0.9f

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF2B134.toInt()
        strokeWidth = 2.5f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(12f * density, 8f * density), 0f)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF2B134.toInt()
        style = Paint.Style.FILL
    }
    private val handleInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1A1A1A.toInt()
        style = Paint.Style.FILL
    }

    init {
        contentDescription = "双页分割线，拖动调整书脊位置"
    }

    fun configure(imageAspect: Float, extraRotation: Int, splitAt: Float) {
        this.imageAspect = imageAspect
        this.extraRotation = extraRotation
        this.splitAt = splitAt.coerceIn(minSplit, maxSplit)
        invalidate()
    }

    private fun geometry(): PreviewGeometry? =
        if (width > 0 && height > 0) PreviewGeometry(width.toFloat(), height.toFloat(), imageAspect, extraRotation)
        else null

    /** 可拖动范围：既不出画面，也不过于靠边。 */
    private fun clampSplit(g: PreviewGeometry, s: Float): Float {
        val visible = g.visibleSplitRange()
        val lo = maxOf(minSplit, visible.start + 0.02f)
        val hi = minOf(maxSplit, visible.endInclusive - 0.02f)
        return if (lo < hi) s.coerceIn(lo, hi) else s.coerceIn(minSplit, maxSplit)
    }

    override fun onDraw(canvas: Canvas) {
        val g = geometry() ?: return
        val pos = g.lineFromSplit(splitAt)
        val r = (if (dragging) 16f else 12f) * density
        if (g.vertical) {
            canvas.drawLine(pos, 0f, pos, height.toFloat(), linePaint)
            val cy = height / 2f
            canvas.drawCircle(pos, cy, r, handlePaint)
            canvas.drawCircle(pos, cy, r * 0.35f, handleInner)
        } else {
            canvas.drawLine(0f, pos, width.toFloat(), pos, linePaint)
            val cx = width / 2f
            canvas.drawCircle(cx, pos, r, handlePaint)
            canvas.drawCircle(cx, pos, r * 0.35f, handleInner)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val g = geometry() ?: return false
        val coord = if (g.vertical) event.x else event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (abs(coord - g.lineFromSplit(splitAt)) > touchSlop) return false
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                splitAt = clampSplit(g, g.splitFromLine(coord))
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                invalidate()
                onSplitChanged?.invoke(splitAt)
                return true
            }
        }
        return dragging
    }
}
