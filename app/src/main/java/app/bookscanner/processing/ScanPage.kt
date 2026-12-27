package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.PageCorrections
import app.bookscanner.backend.BookSpread
import app.bookscanner.backend.PageFinish
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperIssue
import app.bookscanner.backend.PaperReport

internal data class ScannedPage(val bitmap: Bitmap, val quality: PageOutcome)

internal fun scanQuality(report: PaperReport, autoCrop: Boolean, cropped: Boolean): PageOutcome {
    val initial = report.outcome()
    if (autoCrop && !cropped && initial == PageOutcome.Ready) {
        return PageOutcome.Review("边界把握不足，已保留整页")
    }
    return initial
}

/**
 * V-23：书脊和整本外框互相印证过的双页，只在没拍全、模糊或反光时才标待复核。
 * 「遮挡」是在裁边前的半张照片上量的，书外的手和衣服也会触发，这里不采用。
 */
internal fun spreadQuality(report: PaperReport, cut: Boolean): PageOutcome {
    val notes = ArrayList<String>()
    if (cut) notes += "这一页可能没拍全"
    if (PaperIssue.BLUR in report.issues) notes += "疑似模糊"
    if (PaperIssue.GLARE in report.issues) notes += "疑似反光"
    return if (notes.isEmpty()) PageOutcome.Ready else PageOutcome.Review(notes.joinToString("、"))
}

/** V-23：原图里就很淡的字，加深后仍可能缺笔画。宁可提示核对，不悄悄放过。 */
internal fun withNote(quality: PageOutcome, note: String): PageOutcome = when (quality) {
    PageOutcome.Ready -> PageOutcome.Review(note)
    is PageOutcome.Review -> PageOutcome.Review(quality.reason + "、" + note)
    is PageOutcome.Failed -> quality
}

/** 检测器裁出的页：始终待复核，并保留原有的画质提示。 */
internal fun detectedQuality(report: PaperReport): PageOutcome {
    val extra = report.issues.filter { it != PaperIssue.BOUNDARY }.map {
        when (it) {
            PaperIssue.BLUR -> "疑似模糊"
            PaperIssue.GLARE -> "疑似反光"
            PaperIssue.OCCLUSION -> "疑似遮挡"
            PaperIssue.BOUNDARY -> ""
        }
    }
    return PageOutcome.Review((listOf("已按检测到的书页裁边，请核对边界") + extra).joinToString("、"))
}

/** Run quality checks before whitening: synthetic white is not camera glare. */
internal fun scanPage(page: Bitmap, options: ProcessOptions, seamLeft: Boolean?, half: BookSpread.Half? = null): ScannedPage {
    val fallback = PageOutcome.Review("内存不足，已保留未处理整页")
    return try {
        val rt = Runtime.getRuntime()
        fun left() = PageCorrections.budget(rt.maxMemory(), rt.totalMemory() - rt.freeMemory())
        var budget = left()
        // V-22：已用内存里包含尚未回收的临时数据，直接判断会误以为内存不足而整页不处理
        if (budget < 12L * page.width * page.height) {
            rt.gc()
            budget = left()
        }
        if (budget < 1024 * 1024) return ScannedPage(page, fallback)
        // V-20：双页照片已在整张照片上找到整本书时，直接用切到这一半的外框
        val (report, auto) = PageImaging.analyze(page, options.autoCrop && half == null, seamLeft.takeIf { options.autoCrop })
        // V-01b：现有裁边没把握时再用书页检测器；检测器的裁边一律标待复核，可用原图重新校正
        val detected = if (options.autoCrop && auto == null && half == null) {
            try {
                PageImaging.detect(page, seamLeft)
            } catch (_: RuntimeException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        } else null
        val frame = half?.frame ?: auto ?: detected
        val quality = if (half != null) spreadQuality(report, half.cut)
            else if (detected != null) detectedQuality(report)
            else scanQuality(report, options.autoCrop, frame != null)
        var faint = false
        val output = renderScan(page, frame, options.scanMode, budget, finish = if (half == null && detected == null) null else when (seamLeft) {
            null -> PageFinish.Side.SINGLE
            true -> PageFinish.Side.RIGHT_PAGE
            false -> PageFinish.Side.LEFT_PAGE
        }, cut = half?.cut == true, onFaint = { faint = true })
            ?: return ScannedPage(page, fallback)
        ScannedPage(output, if (faint) withNote(quality, "部分字迹偏淡，请对照原图") else quality)
    } catch (_: OutOfMemoryError) {
        ScannedPage(page, fallback)
    } catch (_: RuntimeException) {
        ScannedPage(page, PageOutcome.Review("扫描处理未完成，已保留整页"))
    }
}

/** Manual and automatic paths share exactly the same colour processing.
 * Only write to a fresh image. Budget includes tone scratch even on warped pages.
 */
internal fun renderScan(page: Bitmap, frame: PaperFrame?, mode: ScanMode, budget: Long, finish: PageFinish.Side? = null,
                        cut: Boolean = false,
                        onFaint: () -> Unit = {}): Bitmap? {
    if (frame == null && mode == ScanMode.ORIGINAL) return page
    val scratch = if (mode == ScanMode.ORIGINAL) 0L else ScanTone.scratch(page.width, page.height)
    val available = budget - scratch
    val target = if (frame != null) {
        val warped = PageImaging.correct(page, frame, available, enlarge = finish != null) ?: return null
        // V-20/21：沿文字行展平、裁齐页边、去掉按书的手指。只用于自动裁边；用户手动确认的边界原样执行
        if (finish != null) PageFinisher.apply(warped, finish, mode != ScanMode.ORIGINAL, cut, onFaint) else warped
    } else {
        if (available < 4L * page.width * page.height) return null
        Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
    }
    try {
        if (mode != ScanMode.ORIGINAL) {
            val source = if (frame == null) page else target
            val w = target.width
            ScanTone.apply(w, target.height, mode,
                { y, row -> source.getPixels(row, 0, w, 0, y, w, 1) },
                { y, row -> target.setPixels(row, 0, w, 0, y, w, 1) })
        }
        return target
    } catch (error: Throwable) {
        target.recycle()
        throw error
    }
}
