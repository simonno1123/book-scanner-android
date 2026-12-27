package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.backend.AutoCrop
import app.bookscanner.backend.BookSpread
import app.bookscanner.backend.DetectedCrop
import app.bookscanner.backend.FingerRemoval
import app.bookscanner.backend.PageBow
import app.bookscanner.backend.PageDetector
import app.bookscanner.backend.PaperAnalysis
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperIssue
import app.bookscanner.backend.PaperPoint
import app.bookscanner.backend.PaperReport
import app.bookscanner.backend.PaperWarp
import kotlin.math.roundToInt

/** Call off the UI thread with an upright software bitmap. Input remains caller-owned. */
object PageImaging {
    fun inspect(page: Bitmap): PaperReport = analyze(page, false).first

    internal fun analyze(page: Bitmap, autoCrop: Boolean, seamLeft: Boolean? = null): Pair<PaperReport, PaperFrame?> {
        val scale = minOf(1.0, 384.0 / maxOf(page.width, page.height))
        val w = (page.width * scale).roundToInt()
        val h = (page.height * scale).roundToInt()
        if (minOf(w, h) < 32) return PaperReport(null, setOf(PaperIssue.BOUNDARY)) to null
        val preview = Bitmap.createScaledBitmap(page, w, h, true)
        val luma = ByteArray(w * h)
        try {
            val row = IntArray(w)
            for (y in 0 until h) {
                preview.getPixels(row, 0, w, 0, y, w, 1)
                for (x in row.indices) {
                    val rgb = row[x]
                    val r = (rgb ushr 16) and 255
                    val g = (rgb ushr 8) and 255
                    val b = rgb and 255
                    luma[y * w + x] = ((77 * r + 150 * g + 29 * b) shr 8).toByte()
                }
            }
        } finally {
            if (preview !== page) preview.recycle()
        }
        val seam = seamLeft?.let { if (it) 0 else w - 1 }
        val report = PaperAnalysis.inspectSplit(luma, w, h, seam)
        return report to if (autoCrop) AutoCrop.choose(luma, w, h, report, seam) else null
    }

    /**
     * V-01b：现有自动裁边没把握时，再用书页检测器找纸张；V-03：同时估计上下边弯曲以便展平。返回 null 表示仍没把握（保留整页）。
     * 先缩小到长边 800 再取像素，避免整张大图占用内存。坐标与 [analyze] 相同（本区域内归一化）。
     */
    fun detect(page: Bitmap, seamLeft: Boolean?): PaperFrame? {
        val scale = minOf(1.0, 800.0 / maxOf(page.width, page.height))
        val w = (page.width * scale).roundToInt()
        val h = (page.height * scale).roundToInt()
        if (minOf(w, h) < 64) return null
        val small = if (scale < 1.0) Bitmap.createScaledBitmap(page, w, h, true) else page
        val argb = try {
            IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
        } finally {
            if (small !== page) small.recycle()
        }
        // V-03：检测到书页后再估计上下边弯曲，裁边时一并展平（没把握时保持直边）
        val found = PageDetector.detect(argb, w, h)?.let { it.copy(frame = PageBow.refine(argb, w, h, it.frame)) }
        return DetectedCrop.accept(found, seamLeft)
    }

    /** V-20：在整张双页照片上找书脊和整本书。没把握时返回 null，仍按预览分割线拆分。 */
    internal fun spread(photo: Bitmap): BookSpread.Plan? {
        val sizes = intArrayOf(1000, 800, 640)
        val found = ArrayList<PageDetector.Result>()
        var reading: BookSpread.Reading? = null
        var paper: ((Int, PaperPoint) -> Boolean)? = null
        for (size in sizes) {
            val small = shrink(photo, size)
            val w = small.width
            val h = small.height
            if (minOf(w, h) < 64) return null
            val argb = try {
                IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
            } finally {
                if (small !== photo) small.recycle()
            }
            if (size == 1000) {
                val luma = IntArray(w * h) { FingerRemoval.luma(argb[it]) }
                val raw = BookSpread.locate(luma, w, h)
                if (raw.spread < BookSpread.MIN_SPREAD || !raw.vertical) return null
                reading = if (!BookSpread.doubtful(raw)) raw else
                    BookSpread.refine(raw, argb, w, h) ?: if (raw.spread < 0.6) return null else raw
            }
            PageDetector.detect(argb, w, h)?.let { found += it }
            if (size == 1000) paper = BookSpread.paper(argb, w, h, requireNotNull(reading))
        }
        return (reading ?: return null).let { BookSpread.plan(it, BookSpread.agree(found, it, paper)) }
    }

    /**
     * V-22：缩到长边 [size]。先逐级减半再缩放：一步缩小很多倍会漏掉大部分像素，
     * 实拍中曾使外框偏斜。可能返回 [page] 本身。
     */
    internal fun shrink(page: Bitmap, size: Int): Bitmap {
        var small = page
        fun to(w: Int, h: Int) {
            val next = Bitmap.createScaledBitmap(small, maxOf(1, w), maxOf(1, h), true)
            if (small !== page && small !== next) small.recycle()
            small = next
        }
        while (maxOf(small.width, small.height) >= 2 * size) to(small.width / 2, small.height / 2)
        val edge = maxOf(small.width, small.height)
        if (edge > size) to((small.width.toDouble() * size / edge).roundToInt(), (small.height.toDouble() * size / edge).roundToInt())
        return small
    }

    /** Confirmed or conservatively validated geometry. Null means keep the input for review.
     * Budget covers the source copy, output ARGB pixels and line buffer.
     */
    fun correct(page: Bitmap, confirmed: PaperFrame, budgetBytes: Long, enlarge: Boolean = false): Bitmap? {
        val w = page.width
        val h = page.height
        if (minOf(w, h) < 2 || w.toLong() * h > Int.MAX_VALUE) return null
        val warp = try {
            PaperWarp(confirmed)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val want = if (enlarge) (2200.0 / warp.size(w, h).second).coerceIn(1.0, 1.6) else 1.0
        val scale = if (want > 1 && warp.size(w, h, want).let { (a, b) -> fitsBudget(w, h, a, b, budgetBytes) }) want else 1.0
        val (ow, oh) = warp.size(w, h, scale)
        if (!fitsBudget(w, h, ow, oh, budgetBytes)) return null
        val pixels = IntArray(w * h)
        page.getPixels(pixels, 0, w, 0, 0, w, h)
        val result = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        try {
            warp.render(pixels, w, h, scale) { y, row -> result.setPixels(row, 0, ow, 0, y, ow, 1) }
            return result
        } catch (error: Throwable) {
            result.recycle()
            throw error
        }
    }
}

fun PaperReport.outcome(): PageOutcome {
    if (issues.isEmpty() && frame != null) return PageOutcome.Ready
    val flags = if (frame == null) issues + PaperIssue.BOUNDARY else issues
    return PageOutcome.Review(flags.joinToString("、") {
        when (it) {
            PaperIssue.BOUNDARY -> "页面边界不明确"
            PaperIssue.BLUR -> "疑似模糊"
            PaperIssue.GLARE -> "疑似反光"
            PaperIssue.OCCLUSION -> "疑似遮挡"
        }
    })
}

internal fun fitsBudget(w: Int, h: Int, ow: Int, oh: Int, bytes: Long): Boolean {
    val source = w.toLong() * h
    val output = ow.toLong() * oh
    return source in 1L..Int.MAX_VALUE.toLong() && output in 1L..Int.MAX_VALUE.toLong() &&
        4L * (source + output + ow) <= bytes
}
