package app.bookscanner.ui

import kotlin.math.max

/**
 * 预览画面 ↔ 输出图片 的坐标换算（纯计算，便于单元测试）。
 *
 * 前提：
 *  - PreviewView 支持 FIT_CENTER（fit=true）或 FILL_CENTER：画面等比放大铺满控件，超出部分两侧对称裁掉。
 *  - 预览与拍照使用相同宽高比，视野一致。
 *  - [imageAspect] 为"正向原图"（已按传感器方向转正、未加用户旋转）的 宽/高。
 *  - [extraRotation] 为设置里的输出旋转（顺时针 0/90/180/270），作用在正向原图上得到输出图。
 *
 * 分割比例 splitAt 指输出图上从左往右的比例（与 SplitPlanner 的约定一致）。
 * 旋转 0/180 时分割线在预览上是竖线；90/270 时是横线。
 */
class PreviewGeometry(
    private val viewWidth: Float,
    private val viewHeight: Float,
    imageAspect: Float,
    extraRotation: Int,
    fit: Boolean = false
) {
    private val rotation = ((extraRotation % 360) + 360) % 360

    /** 分割线在预览上是否为竖线。 */
    val vertical: Boolean get() = rotation == 0 || rotation == 180

    // 正向原图在控件里的显示尺寸及左上角偏移（可能为负，表示被裁掉）
    private val displayW: Float
    private val displayH: Float
    private val offsetX: Float
    private val offsetY: Float

    init {
        require(viewWidth > 0f && viewHeight > 0f) { "View size must be positive" }
        require(imageAspect > 0f && imageAspect.isFinite()) { "Aspect must be positive" }
        val scale = if (fit) minOf(viewWidth / imageAspect, viewHeight) else max(viewWidth / imageAspect, viewHeight) // 以图片高为 1 的缩放
        displayW = imageAspect * scale
        displayH = scale
        offsetX = (viewWidth - displayW) / 2f
        offsetY = (viewHeight - displayH) / 2f
    }

    fun project(p: app.bookscanner.backend.PaperPoint): Pair<Float,Float> {
        val q = app.bookscanner.backend.BookLayout.inverse(p.x,p.y,rotation)
        return (offsetX + q.x.toFloat()*displayW) to (offsetY + q.y.toFloat()*displayH)
    }

    /** 输出图分割比例 → 预览上分割线的位置（竖线为 x，横线为 y，单位像素）。 */
    fun lineFromSplit(splitAt: Float): Float = when (rotation) {
        0 -> offsetX + splitAt * displayW
        180 -> offsetX + (1f - splitAt) * displayW
        90 -> offsetY + (1f - splitAt) * displayH
        else -> offsetY + splitAt * displayH // 270
    }

    /** 预览上分割线位置 → 输出图分割比例（未限制范围）。 */
    fun splitFromLine(pos: Float): Float = when (rotation) {
        0 -> (pos - offsetX) / displayW
        180 -> 1f - (pos - offsetX) / displayW
        90 -> 1f - (pos - offsetY) / displayH
        else -> (pos - offsetY) / displayH
    }

    /** 预览上可见的分割比例范围（被裁掉的部分不能拖到）。 */
    fun visibleSplitRange(): ClosedFloatingPointRange<Float> {
        val a = splitFromLine(0f)
        val b = splitFromLine(if (vertical) viewWidth else viewHeight)
        return minOf(a, b)..maxOf(a, b)
    }
}
