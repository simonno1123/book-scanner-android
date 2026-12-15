package app.bookscanner

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max

/**
 * 一本书的页面存储：p_00001.jpg、p_00002.jpg…… 每页附带缩略图 t_00001.jpg。
 *
 * 页序由 order.txt 显式记录（见 [PageOrder]），因此可以插页、重拍替换、调整顺序。
 * 文件名编号只保证唯一，不代表页序。写入顺序：先写图片，再原子替换清单。
 * 旧版数据没有清单，按文件名排序，与原来的行为一致。
 */
class PageStore(private val dir: File) {

    private val manifest = File(dir, "order.txt")

    init {
        dir.mkdirs()
    }

    @Synchronized
    fun pages(): List<File> = order().map { File(dir, it) }

    @Synchronized
    fun indexOf(page: File): Int = order().indexOf(page.name)

    fun thumbFor(page: File): File = File(dir, "t_" + page.name.removePrefix("p_"))

    /** 保存一页。insertAt 为 null 时追加到末尾，否则插在该位置。 */
    @Synchronized
    fun save(bmp: Bitmap, insertAt: Int? = null, quality: Int = 90): File {
        val current = order()
        val file = writeImage(bmp, quality)
        writeOrder(PageOrder.insert(current, file.name, insertAt))
        return file
    }

    /**
     * 重拍：新图片占据 old 的位置。old 改名为备份（bak_ 前缀，不出现在页面列表里），
     * 以便 [undoReplace] 撤销；只保留最近一次的备份。old 已不存在时追加到末尾。
     */
    @Synchronized
    fun replace(old: File, bmp: Bitmap, quality: Int = 90): File {
        purgeBackups()
        val current = order()
        val file = writeImage(bmp, quality)
        writeOrder(PageOrder.replace(current, old.name, file.name))
        if (old.exists()) {
            old.renameTo(File(dir, BAK + old.name))
            thumbFor(old).renameTo(File(dir, BAK + thumbFor(old).name))
        }
        return file
    }

    /** 撤销一次重拍：恢复 original，删除 replacement。成功返回 true。 */
    @Synchronized
    fun undoReplace(replacement: File, original: File): Boolean {
        val bak = File(dir, BAK + original.name)
        if (!bak.exists() || !bak.renameTo(original)) return false
        File(dir, BAK + thumbFor(original).name).renameTo(thumbFor(original))
        writeOrder(PageOrder.replace(order(), replacement.name, original.name))
        deleteFiles(replacement)
        return true
    }

    /** 删除重拍备份。 */
    @Synchronized
    fun purgeBackups() {
        dir.listFiles { f -> f.name.startsWith(BAK) }?.forEach { it.delete() }
    }

    @Synchronized
    fun move(from: Int, to: Int) {
        writeOrder(PageOrder.move(order(), from, to))
    }

    @Synchronized
    fun delete(page: File) {
        writeOrder(PageOrder.remove(order(), page.name))
        deleteFiles(page)
    }

    @Synchronized
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------

    private fun onDisk(): List<String> =
        dir.list { _, n -> n.startsWith("p_") && n.endsWith(".jpg") }?.toList() ?: emptyList()

    private fun order(): List<String> =
        PageOrder.resolve(manifest.takeIf { it.exists() }?.readText(), onDisk())

    private fun writeImage(bmp: Bitmap, quality: Int): File {
        val n = PageOrder.nextNumber(onDisk())
        val file = File(dir, String.format(Locale.US, "p_%05d.jpg", n))
        val tmp = File(dir, file.name + ".tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("无法保存页面")
        }

        val tw = 160
        val th = max(1, bmp.height * tw / max(1, bmp.width))
        val thumb = Bitmap.createScaledBitmap(bmp, tw, th, true)
        FileOutputStream(thumbFor(file)).use { thumb.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        if (thumb !== bmp) thumb.recycle()
        return file
    }

    /** 先写临时文件再改名，避免写到一半断电留下残缺清单。 */
    private fun writeOrder(order: List<String>) {
        val tmp = File(dir, "order.txt.tmp")
        tmp.writeText(PageOrder.serialize(order))
        if (!tmp.renameTo(manifest)) {
            manifest.delete()
            if (!tmp.renameTo(manifest)) error("无法保存页序")
        }
    }

    private fun deleteFiles(page: File) {
        page.delete()
        thumbFor(page).delete()
    }

    private companion object {
        const val BAK = "bak_"
    }
}
