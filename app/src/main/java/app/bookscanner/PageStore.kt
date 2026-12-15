package app.bookscanner

import android.graphics.Bitmap
import app.bookscanner.processing.PageStatus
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
    private val statusFile = File(dir, "status.txt")

    init {
        dir.mkdirs()
    }

    @Synchronized
    fun pages(): List<File> = order().map { File(dir, it) }

    @Synchronized
    fun indexOf(page: File): Int = order().indexOf(page.name)

    /** 每页的处理状态记录（只含 review / failed），见 [PageMarks]。 */
    @Synchronized
    fun marks(): Map<String, PageMarks.Mark> = PageMarks.parse(statusFile.takeIf { it.exists() }?.readText())

    @Synchronized
    fun status(page: File): PageStatus = marks()[page.name]?.status ?: PageStatus.READY

    /** 按页序列出待复核与处理失败的页。 */
    @Synchronized
    fun reviewItems(): List<PageMarks.Item> = PageMarks.reviewItems(order(), marks())

    /** 记录若干页的状态；值为 null 表示 ready（清除记录）。 */
    @Synchronized
    fun mark(updates: Map<String, PageMarks.Mark?>) {
        if (updates.isEmpty()) return
        var m = marks()
        for ((name, mark) in updates) m = PageMarks.set(m, name, mark)
        writeMarks(m)
    }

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
        clearMark(replacement.name)
        return true
    }

    /** 删除重拍备份。 */
    @Synchronized
    fun purgeBackups() {
        dir.listFiles { f -> f.name.startsWith(BAK) }?.forEach { it.delete() }
        // 备份删除后，只属于备份的状态记录也一并清掉
        val m = marks()
        val live = m.filterKeys { File(dir, it).exists() }
        if (live.size != m.size) writeMarks(live)
    }

    @Synchronized
    fun move(from: Int, to: Int) {
        writeOrder(PageOrder.move(order(), from, to))
    }

    @Synchronized
    fun delete(page: File) {
        writeOrder(PageOrder.remove(order(), page.name))
        deleteFiles(page)
        clearMark(page.name)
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
        // 编号可能复用已删除页的文件名，新页不能继承旧页的状态
        clearMark(file.name)
        return file
    }

    private fun clearMark(name: String) {
        val m = marks()
        if (name in m) writeMarks(PageMarks.set(m, name, null))
    }

    private fun writeMarks(marks: Map<String, PageMarks.Mark>) {
        val text = PageMarks.serialize(marks)
        if (text.isEmpty()) {
            statusFile.delete()
            return
        }
        val tmp = File(dir, "status.txt.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(statusFile)) {
            statusFile.delete()
            if (!tmp.renameTo(statusFile)) error("无法保存页面状态")
        }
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
