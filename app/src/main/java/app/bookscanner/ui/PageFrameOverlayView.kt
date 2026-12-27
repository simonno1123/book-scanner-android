package app.bookscanner.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import app.bookscanner.backend.LivePages

/**
 * 叠在相机预览上的书页边线和书脊（V-01c、V-24）。只作提示，不影响成品；不处理触摸（点按对焦照常）。
 * 上下边逐点描出，书页弯曲时也贴合；有一侧伸出画面时换成橙色并提示。
 */
class PageFrameOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var imageAspect = 3f / 4f
    private var found: LivePages.Found? = null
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

    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000
        strokeWidth = 5.5f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF2B134.toInt()
        strokeWidth = 3f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 15f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f * density, 0f, 0f, 0xFF000000.toInt())
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** [found] 为 null 时不显示。 */
    fun show(found: LivePages.Found?, imageAspect: Float) {
        this.found = found
        if (imageAspect > 0f && imageAspect.isFinite()) this.imageAspect = imageAspect
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val f = found ?: return
        if (width <= 0 || height <= 0) return
        val g = PreviewGeometry(width.toFloat(), height.toFloat(), imageAspect, 0)
        path.reset()
        fun x(v: Double) = g.viewXFromUpright(v.toFloat())
        fun y(v: Double) = g.viewYFromUpright(v.toFloat())
        val n = f.top.size / 2
        for (k in 0 until n) {
            if (k == 0) path.moveTo(x(f.top[0]), y(f.top[1])) else path.lineTo(x(f.top[2 * k]), y(f.top[2 * k + 1]))
        }
        for (k in n - 1 downTo 0) path.lineTo(x(f.bottom[2 * k]), y(f.bottom[2 * k + 1]))
        path.close()
        edge.color = if (f.cut) 0xFFFF8A3D.toInt() else 0xFF3DDC84.toInt()
        fill.color = if (f.cut) 0x22FF8A3D else 0x223DDC84
        canvas.drawPath(path, fill)
        canvas.drawPath(path, edge)
        f.spine?.let {
            for (p in arrayOf(back, line)) canvas.drawLine(x(it[0]), y(it[1]), x(it[2]), y(it[3]), p)
        }
        if (f.cut) canvas.drawText(
            "书有一侧超出画面，请移动或拿远手机", width / 2f,
            (y(maxOf(f.corners[1], f.corners[3])) + y(minOf(f.corners[5], f.corners[7]))) / 2f, label
        )
    }
}
