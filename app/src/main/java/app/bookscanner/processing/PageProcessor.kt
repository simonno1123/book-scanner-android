package app.bookscanner.processing

import android.graphics.Bitmap

/**
 * 页面处理接口 —— App 与后端（图像处理 / 云端服务）之间的接入点。
 *
 * 调用时机：每拍一张照片，App 先把照片旋转成正向，然后在后台线程调用 [process]，
 * 把返回的每一张图依次保存为一页。界面代码只依赖这个接口，不关心具体实现。
 *
 * 约定：
 *  - 在后台线程调用，可以做耗时操作（裁边、矫正、OCR、上传等），但不要操作界面。
 *  - [photo] 由调用方负责回收；返回的位图由调用方保存后回收。
 *    实现方如需保留原图，请自行 copy；返回的列表里可以直接包含 [photo] 本身。
 *  - 返回空列表表示"这张不保存"（例如判定为空白页或误拍）。
 *  - 抛出异常时，App 会提示"拍摄失败"，不会保存任何页面。
 *
 * 替换实现：修改 [PageProcessors.create]，返回新的实现即可。
 */
interface PageProcessor {
    fun process(photo: Bitmap, options: ProcessOptions): List<Bitmap>
}

/** 用户在"设置"里选的、与处理相关的选项。 */
data class ProcessOptions(
    /** 一张照片拍的是左右两页，需要拆分。 */
    val splitSpread: Boolean,
    /** 拆分时右页在先（竖排古籍）。 */
    val rightFirst: Boolean,
    /** 保存时长边上限（像素），0 表示不缩放。 */
    val maxEdge: Int,
    /** 双页分割位置：输出图从左往右的比例，(0,1)，默认 0.5 为正中。仅 splitSpread 时有效。 */
    val splitAt: Float = 0.5f,
    /** 扫描效果（BE-05）：成品的颜色增强方式。默认彩色增强（保留红色印章）。 */
    val scanMode: ScanMode = ScanMode.COLOR,
    /** 自动裁边（BE-05）：有把握时裁掉纸张以外的内容并拉正；没把握时保留整幅并标为待复核。负责人要求默认开启。 */
    val autoCrop: Boolean = true
)

/**
 * 成品的扫描效果（BE-05）。只调颜色与亮度，不裁切内容。
 * ORIGINAL 为不增强：BE-05 接入前的成品、旧数据记录都按 ORIGINAL 解读。
 */
enum class ScanMode {
    /** 不增强，保持照片原色。 */
    ORIGINAL,
    /** 彩色增强：去阴影、纸张提白、文字加深，保留印章等彩色内容。 */
    COLOR,
    /** 灰度增强。 */
    GRAY,
    /** 黑白（二值化），最接近传统扫描件，文件最小。 */
    BW
}

object PageProcessors {
    /** App 使用的处理器。后端实现接入后在这里替换。 */
    fun create(): PageProcessor = DefaultPageProcessor()
}
