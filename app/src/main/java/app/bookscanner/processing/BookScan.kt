package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.PageCorrections
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperIssue
import app.bookscanner.backend.PaperWarp

/** Two 64-row tiles per column, including bilinear neighbours across a tile edge.
 * Unlike a full source IntArray this needs about 2 MiB on a 4000 px wide photo.
 */
private class Tiles(private val src: Bitmap) {
    private val ids = IntArray(((src.width+63)/64)*2) { -1 }
    private val blocks = Array(ids.size) { IntArray(4096) }

    fun get(x: Int, y: Int): Int {
        val id = y ushr 6
        val k = (x ushr 6)*2 + (id and 1)
        val block = blocks[k]
        if (ids[k] != id) {
            val left = x and -64
            val top = y and -64
            src.getPixels(block,0,64,left,top,minOf(64,src.width-left),minOf(64,src.height-top))
            ids[k] = id
        }
        return block[(y and 63)*64 + (x and 63)]
    }
}

internal fun scanBook(photo: Bitmap, options: ProcessOptions): List<ScannedPage> {
    val frames = try {
        BookDetector.frames(photo, options)
    } catch (_: LinkageError) {
        error("本机无法加载离线识别组件")
    }
    if (frames.isEmpty()) {
        if (options.splitSpread) error("未确认双页书脊，请核对旋转和双页设置，或关闭自动裁边后手动分割")
        // A sheet of paper is not necessarily classified as a book.
        val sheet = PageImaging.analyze(photo, true).second
            ?: error("未确认纸张边界，请校正边界或重拍")
        return renderBook(photo, options, listOf(sheet))
    }
    return renderBook(photo, options, frames)
}

internal fun renderBook(photo: Bitmap, options: ProcessOptions, frames: List<PaperFrame>): List<ScannedPage> {
    val results = mutableListOf<ScannedPage>()
    val cache = Tiles(photo)
    try {
        for (frame in frames) {
            val warp = PaperWarp(frame)
            val (width,height) = warp.size(photo.width,photo.height)
            val (w,h) = PageCorrections.scaledSize(width,height,options.maxEdge)
            val rt = Runtime.getRuntime()
            val available = PageCorrections.budget(rt.maxMemory(),rt.totalMemory()-rt.freeMemory())
            check(4L*w*h + ScanTone.scratch(w,h) <= available) { "内存不足，请降低保存分辨率" }
            val output = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
            try {
                warp.renderTiled(photo.width,photo.height,w,h,cache::get) { y,row ->
                    output.setPixels(row,0,w,0,y,w,1)
                }
                // A rectified page should no longer have a desk boundary.
                val report = PageImaging.inspect(output)
                val quality = report.copy(frame=frame,issues=report.issues-PaperIssue.BOUNDARY).outcome()
                if (options.scanMode != ScanMode.ORIGINAL) {
                    ScanTone.apply(w,h,options.scanMode,
                        { y,line -> output.getPixels(line,0,w,0,y,w,1) },
                        { y,line -> output.setPixels(line,0,w,0,y,w,1) })
                }
                results += ScannedPage(output,quality)
            } catch (t: Throwable) {
                output.recycle()
                throw t
            }
        }
        return results
    } catch (t: Throwable) {
        results.forEach { it.bitmap.recycle() }
        throw t
    }
}
