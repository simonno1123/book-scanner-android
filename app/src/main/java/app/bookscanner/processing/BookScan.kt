package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.PageCorrections
import app.bookscanner.backend.PaperFrame
import app.bookscanner.backend.PaperIssue
import app.bookscanner.backend.PaperWarp

/** Preserve large midtone illustrations in a binary output. Only pixels
 * inside dense dark neighbourhoods are eligible, never isolated text strokes.
 * The source row is still intact at the moment ScanTone supplies its output.
 */
private class Halftone(src: Bitmap) {
    private val width = src.width
    private val height = src.height
    private val row = IntArray(width)
    private val nx = (width+3)/4
    private val ny = (height+3)/4
    private val dark = IntArray((nx+1)*(ny+1))
    private val matrix = intArrayOf(0,8,2,10,12,4,14,6,3,11,1,9,15,7,13,5)
    private fun light(p: Int) = (77*((p ushr 16) and 255)+150*((p ushr 8) and 255)+29*(p and 255)) shr 8
    private fun at(x: Int, y: Int) = dark[y*(nx+1)+x]

    init {
        for (y in 0 until height) {
            src.getPixels(row,0,width,0,y,width,1)
            for (x in row.indices) if (light(row[x]) < 124)
                dark[(1+y/4)*(nx+1)+1+x/4]++
        }
        for (j in 1..ny) for (i in 1..nx)
            dark[j*(nx+1)+i] += at(i-1,j)+at(i,j-1)-at(i-1,j-1)
    }

    fun restore(src: Bitmap,y: Int,binary: IntArray) {
        src.getPixels(row,0,width,0,y,width,1)
        val top = maxOf(0,y/4-1)
        val bottom = minOf(ny,y/4+2)
        for (x in row.indices) {
            if (binary[x] == -1) continue
            val value = light(row[x])
            if (value < 38) continue
            val l = maxOf(0,x/4-1)
            val r = minOf(nx,x/4+2)
            val n = at(r,bottom)-at(l,bottom)-at(r,top)+at(l,top)
            if (n >= 11*(r-l)*(bottom-top) && value-36 > matrix[4*(y%4)+x%4]*7)
                binary[x] = -1
        }
    }
}

/** Suppress a thin, continuous desk line only at the physical rim.
 * Do not trim dimensions or erase disconnected marginal notes. */
private fun clearRim(page: Bitmap) {
    val w = page.width
    val h = page.height
    val row = IntArray(maxOf(w,h))
    fun inspect(x: Int,y: Int,width: Int,height: Int) {
        page.getPixels(row,0,width,x,y,width,height)
        val n = width*height
        var ink = 0
        for (i in 0 until n) if (row[i] != -1) ink++
        if (ink*5 < n*4) return
        row.fill(-1)
        page.setPixels(row,0,width,x,y,width,height)
    }
    for (k in 0 until (minOf(w,h)/400+1).coerceAtMost(4)) {
        inspect(0,k,w,1)
        inspect(0,h-1-k,w,1)
        inspect(k,0,1,h)
        inspect(w-1-k,0,1,h)
    }
}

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
            ?: return listOf(scanPage(photo, options.copy(autoCrop = false), null).copy(
                quality = PageOutcome.Review("未确认边界，已保留整图，请核对")
            ))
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
            val extra = if (options.scanMode == ScanMode.BW) 4L*((w+3)/4+1)*((h+3)/4+1) else 0L
            check(4L*w*h + ScanTone.scratch(w,h) + extra <= available) { "内存不足，请降低保存分辨率" }
            val output = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
            try {
                warp.renderTiled(photo.width,photo.height,w,h,cache::get) { y,row ->
                    output.setPixels(row,0,w,0,y,w,1)
                }
                // A rectified page should no longer have a desk boundary.
                val report = PageImaging.inspect(output)
                val quality = report.copy(frame=frame,issues=report.issues-PaperIssue.BOUNDARY).outcome()
                val illustration = if (options.scanMode == ScanMode.BW) Halftone(output) else null
                if (options.scanMode != ScanMode.ORIGINAL) {
                    ScanTone.apply(w,h,options.scanMode,
                        { y,line -> output.getPixels(line,0,w,0,y,w,1) },
                        { y,line ->
                            illustration?.restore(output,y,line)
                            output.setPixels(line,0,w,0,y,w,1)
                        })
                }
                if (illustration != null) clearRim(output)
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
