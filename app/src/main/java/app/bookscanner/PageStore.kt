package app.bookscanner

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max

/**
 * 当前这本书的页面存储：app 私有目录下 p_00001.jpg、p_00002.jpg……
 * 每页附带一张 t_00001.jpg 缩略图，供底部列表快速显示。
 */
class PageStore(private val dir: File) {

    init {
        dir.mkdirs()
    }

    @Synchronized
    fun pages(): List<File> =
        dir.listFiles { f -> f.name.startsWith("p_") && f.name.endsWith(".jpg") }
            ?.sortedBy { it.name }
            ?: emptyList()

    fun thumbFor(page: File): File = File(dir, "t_" + page.name.removePrefix("p_"))

    @Synchronized
    fun save(bmp: Bitmap, quality: Int = 90): File {
        val last = pages().lastOrNull()?.name?.substring(2, 7)?.toIntOrNull() ?: 0
        val file = File(dir, String.format(Locale.US, "p_%05d.jpg", last + 1))
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }

        val tw = 160
        val th = max(1, bmp.height * tw / max(1, bmp.width))
        val thumb = Bitmap.createScaledBitmap(bmp, tw, th, true)
        FileOutputStream(thumbFor(file)).use { thumb.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        if (thumb !== bmp) thumb.recycle()
        return file
    }

    @Synchronized
    fun delete(page: File) {
        page.delete()
        thumbFor(page).delete()
    }

    @Synchronized
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }
}
