package app.bookscanner.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * 叠在相机预览上的书页框（V-01c）。只作提示，不影响成品；不处理触摸（点按对焦照常）。
 * 角点为正向画面上的归一化坐标（左上、右上、右下、左下）。
 */
class PageFrameOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var imageAspect = 3f / 4f
    private var corners: DoubleArray? = null
    private val path = Path()
    private val density = resources.displayMetrics.density

    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3DDC84.toInt()
        strokeWidth = 3f * density
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x223DDC84
        style = Paint.Style.FILL
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** [corners] 为 null 时不显示。 */
    fun show(corners: DoubleArray?, imageAspect: Float) {
        this.corners = corners?.copyOf()
        if (imageAspect > 0f && imageAspect.isFinite()) this.imageAspect = imageAspect
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = corners ?: return
        if (width <= 0 || height <= 0) return
        val g = PreviewGeometry(width.toFloat(), height.toFloat(), imageAspect, 0)
        path.reset()
        for (k in 0 until 4) {
            val x = g.viewXFromUpright(c[2 * k].toFloat())
            val y = g.viewYFromUpright(c[2 * k + 1].toFloat())
            if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, edge)
    }
}
