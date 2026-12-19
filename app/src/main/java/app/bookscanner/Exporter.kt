package app.bookscanner

import android.graphics.BitmapFactory
import app.bookscanner.backend.OcrLine
import app.bookscanner.backend.PdfTextLayer
import app.bookscanner.processing.OcrScript
import app.bookscanner.processing.OfflineChineseOcr
import java.io.InputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 导出工具。
 *
 * PDF：自己写一个最小的 PDF 文件，把每页 JPEG 原样嵌入（DCTDecode），
 * 不重新压缩 —— 画质无损、文件小、内存占用恒定，几百页也不会爆内存。
 */
object Exporter {

    /** A4 宽度（pt），高度按图片比例计算。 */
    private const val PAGE_WIDTH_PT = 595f

    fun writePdf(pages: List<File>, out: OutputStream, progress: (Int) -> Unit) {
        writePages(pages, out, progress, ::dimensions, null)
    }

    /**
     * Return the number of image-only pages where recognition found no text.
     * 已识别过的页直接用保存的识别行（V-08），只对没有文字的页现场识别并保存。
     */
    fun writeSearchablePdf(
        pages: List<File>, out: OutputStream, progress: (Int) -> Unit,
        script: OcrScript = OcrScript.CHINESE, texts: PageTexts? = null
    ): Int {
        val reader = try {
            OfflineChineseOcr(script)
        } catch (e: Exception) {
            throw IllegalStateException("无法启动离线识别，请重试或选择普通 PDF", e)
        }
        // writePages 按页序对每页调用一次 recognize，用计数对应到页面文件。
        var index = -1
        return reader.use { ocr ->
            writePages(pages, out, progress, ::dimensions) { input, w, h ->
                index++
                val page = pages[index]
                val saved = texts?.lines(page)?.filter { it.right <= w && it.bottom <= h }
                saved ?: ocr.read(input, w, h).also { texts?.saveRecognition(page, it) }
            }
        }
    }

    private fun dimensions(input: InputStream): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(input, null, opts)
        return opts.outWidth to opts.outHeight
    }

    internal fun writePages(
        pages: List<File>, out: OutputStream, progress: (Int) -> Unit,
        bounds: (InputStream) -> Pair<Int, Int>,
        recognize: ((InputStream, Int, Int) -> List<OcrLine>)?
    ): Int {
        var emptyPages = 0
        val os = CountingStream(out.buffered(1 shl 16))
        val n = pages.size
        val offsets = MutableList(3 + 3 * n) { 0L }

        fun ascii(s: String) = os.write(s.toByteArray(Charsets.US_ASCII))

        os.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        os.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

        val kids = StringBuilder()
        pages.forEachIndexed { i, file ->
            val pageObj = 3 + 3 * i
            val imgObj = pageObj + 1
            val cntObj = pageObj + 2

            // Use one file descriptor for bounds, OCR and JPEG, even after a rename.
            file.inputStream().use { input ->
                val (w, h) = bounds(input)
                check(w > 0 && h > 0) { "第 ${i + 1} 页无法读取" }
                val pwS = fmt(PAGE_WIDTH_PT)
                val phS = fmt(PAGE_WIDTH_PT * h / w)
                val layer = if (recognize == null) null else try {
                    input.channel.position(0)
                    val lines = recognize(input, w, h)
                    if (lines.isEmpty()) emptyPages++
                    PdfTextLayer.build(lines, w, h, pwS.toDouble(), phS.toDouble()) { body ->
                        val id = offsets.size
                        offsets.add(os.count)
                        ascii("$id 0 obj\n$body\nendobj\n")
                        id
                    }
                } catch (e: Exception) {
                    throw IllegalStateException("第 ${i + 1} 页离线识别失败，请重试或选择普通 PDF", e)
                }

                input.channel.position(0)
                val len = input.channel.size()
                offsets[imgObj] = os.count
                ascii(
                    "$imgObj 0 obj\n<< /Type /XObject /Subtype /Image /Width $w /Height $h " +
                        "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length $len >>\nstream\n"
                )
                check(input.copyTo(os, 1 shl 16) == len) { "第 ${i + 1} 页长度变化" }
                ascii("\nendstream\nendobj\n")

                val content = "q\n$pwS 0 0 $phS 0 0 cm\n/Im0 Do\nQ\n" + layer?.commands.orEmpty()
                offsets[cntObj] = os.count
                ascii("$cntObj 0 obj\n<< /Length ${content.length} >>\nstream\n$content\nendstream\nendobj\n")

                offsets[pageObj] = os.count
                ascii(
                    "$pageObj 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pwS $phS] " +
                        "/Resources << /XObject << /Im0 $imgObj 0 R >> ${layer?.resources.orEmpty()} >> " +
                        "/Contents $cntObj 0 R >>\nendobj\n"
                )
            }
            kids.append(pageObj).append(" 0 R ")
            progress(i + 1)
        }

        offsets[2] = os.count
        ascii("2 0 obj\n<< /Type /Pages /Kids [ $kids] /Count $n >>\nendobj\n")
        offsets[1] = os.count
        ascii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        val totalObjects = offsets.lastIndex
        val xref = os.count
        val sb = StringBuilder()
        sb.append("xref\n0 ").append(totalObjects + 1).append('\n')
        sb.append("0000000000 65535 f \n")
        for (k in 1..totalObjects) {
            sb.append(String.format(Locale.US, "%010d 00000 n \n", offsets[k]))
        }
        sb.append("trailer\n<< /Size ").append(totalObjects + 1).append(" /Root 1 0 R >>\n")
        sb.append("startxref\n").append(xref).append("\n%%EOF\n")
        ascii(sb.toString())
        os.flush()
        return emptyPages
    }

    fun writeZip(pages: List<File>, out: OutputStream, progress: (Int) -> Unit, prefix: String = "page") {
        ZipOutputStream(out.buffered(1 shl 16)).use { zip ->
            pages.forEachIndexed { i, f ->
                zip.putNextEntry(ZipEntry(String.format(Locale.US, "%s_%04d.jpg", prefix, i + 1)))
                f.inputStream().use { it.copyTo(zip, 1 shl 16) }
                zip.closeEntry()
                progress(i + 1)
            }
        }
    }

    private fun fmt(v: Float) = String.format(Locale.US, "%.2f", v)

    /** 记录已写字节数，用于 PDF 交叉引用表。 */
    private class CountingStream(out: OutputStream) : FilterOutputStream(out) {
        var count = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }
}
