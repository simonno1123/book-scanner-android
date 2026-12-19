package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.PageCorrections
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
internal fun scanPage(page: Bitmap, options: ProcessOptions, seamLeft: Boolean?): ScannedPage {
    val fallback = PageOutcome.Review("内存不足，已保留未处理整页")
    return try {
        val rt = Runtime.getRuntime()
        val budget = PageCorrections.budget(rt.maxMemory(), rt.totalMemory() - rt.freeMemory())
        if (budget < 1024 * 1024) return ScannedPage(page, fallback)
        val (report, auto) = PageImaging.analyze(page, options.autoCrop, seamLeft.takeIf { options.autoCrop })
        // V-01b：现有裁边没把握时再用书页检测器；检测器的裁边一律标待复核，可用原图重新校正
        val detected = if (options.autoCrop && auto == null) {
            try {
                PageImaging.detect(page, seamLeft)
            } catch (_: RuntimeException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        } else null
        val frame = auto ?: detected
        val quality = if (detected != null) detectedQuality(report) else scanQuality(report, options.autoCrop, frame != null)
        val output = renderScan(page, frame, options.scanMode, budget)
            ?: return ScannedPage(page, fallback)
        ScannedPage(output, quality)
    } catch (_: OutOfMemoryError) {
        ScannedPage(page, fallback)
    } catch (_: RuntimeException) {
        ScannedPage(page, PageOutcome.Review("扫描处理未完成，已保留整页"))
    }
}

/** Manual and automatic paths share exactly the same colour processing.
 * Only write to a fresh image. Budget includes tone scratch even on warped pages.
 */
internal fun renderScan(page: Bitmap, frame: PaperFrame?, mode: ScanMode, budget: Long): Bitmap? {
    if (frame == null && mode == ScanMode.ORIGINAL) return page
    val scratch = if (mode == ScanMode.ORIGINAL) 0L else ScanTone.scratch(page.width, page.height)
    val available = budget - scratch
    val target = if (frame != null) {
        PageImaging.correct(page, frame, available) ?: return null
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
