package app.bookscanner

import android.graphics.BitmapFactory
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
        val os = CountingStream(out.buffered(1 shl 16))
        val n = pages.size
        val totalObjects = 2 + 3 * n           // 1=Catalog 2=Pages，每页 3 个对象
        val offsets = LongArray(totalObjects + 1)

        fun ascii(s: String) = os.write(s.toByteArray(Charsets.US_ASCII))

        os.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        os.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

        val kids = StringBuilder()
        pages.forEachIndexed { i, file ->
            val pageObj = 3 + 3 * i
            val imgObj = pageObj + 1
            val cntObj = pageObj + 2

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            val w = opts.outWidth.coerceAtLeast(1)
            val h = opts.outHeight.coerceAtLeast(1)
            val pw = PAGE_WIDTH_PT
            val ph = PAGE_WIDTH_PT * h / w
            val pwS = fmt(pw)
            val phS = fmt(ph)

            // 图片对象
            val len = file.length()
            offsets[imgObj] = os.count
            ascii(
                "$imgObj 0 obj\n<< /Type /XObject /Subtype /Image /Width $w /Height $h " +
                    "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length $len >>\nstream\n"
            )
            file.inputStream().use { it.copyTo(os, 1 shl 16) }
            ascii("\nendstream\nendobj\n")

            // 内容流：把图片铺满整页
            val content = "q\n$pwS 0 0 $phS 0 0 cm\n/Im0 Do\nQ\n"
            offsets[cntObj] = os.count
            ascii("$cntObj 0 obj\n<< /Length ${content.length} >>\nstream\n$content\nendstream\nendobj\n")

            // 页面对象
            offsets[pageObj] = os.count
            ascii(
                "$pageObj 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pwS $phS] " +
                    "/Resources << /XObject << /Im0 $imgObj 0 R >> >> /Contents $cntObj 0 R >>\nendobj\n"
            )
            kids.append(pageObj).append(" 0 R ")
            progress(i + 1)
        }

        offsets[2] = os.count
        ascii("2 0 obj\n<< /Type /Pages /Kids [ $kids] /Count $n >>\nendobj\n")
        offsets[1] = os.count
        ascii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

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
    }

    fun writeZip(pages: List<File>, out: OutputStream, progress: (Int) -> Unit) {
        ZipOutputStream(out.buffered(1 shl 16)).use { zip ->
            pages.forEachIndexed { i, f ->
                zip.putNextEntry(ZipEntry(String.format(Locale.US, "page_%04d.jpg", i + 1)))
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
