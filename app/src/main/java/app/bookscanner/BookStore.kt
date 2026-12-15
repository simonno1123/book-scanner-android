package app.bookscanner

import android.content.Context
import java.io.File

/**
 * 书架：每本书一个目录 filesDir/books/<id>/，书名存在 name.txt，页面由 [PageStore] 管理。
 * 当前打开的是哪本书记在 SharedPreferences 里。
 */
class BookStore(context: Context) {

    /** 同一本书始终对应同一个 [PageStore] 实例（改名后也是），保证加锁与身份比较有效。 */
    data class Book(val id: String, val name: String, val dir: File, val pages: PageStore)

    private val stores = HashMap<String, PageStore>()

    private val root = File(context.filesDir, "books").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("books", Context.MODE_PRIVATE)

    init {
        migrateLegacy(File(context.filesDir, "pages"))
    }

    /** 所有书，最近创建的在前。 */
    @Synchronized
    fun books(): List<Book> =
        root.listFiles { f -> f.isDirectory }
            ?.map { load(it) }
            ?.sortedByDescending { it.id }
            ?: emptyList()

    /** 当前打开的书；没有书时自动建一本。 */
    @Synchronized
    fun current(): Book {
        val id = prefs.getString(KEY_CURRENT, null)
        val dir = id?.let { File(root, it) }
        if (dir != null && dir.isDirectory) return load(dir)
        val latest = books().firstOrNull() ?: create(defaultName())
        setCurrent(latest)
        return latest
    }

    @Synchronized
    fun setCurrent(book: Book) {
        prefs.edit().putString(KEY_CURRENT, book.id).apply()
    }

    @Synchronized
    fun create(name: String): Book {
        var id = System.currentTimeMillis().toString()
        while (File(root, id).exists()) id = (id.toLong() + 1).toString()
        val dir = File(root, id).apply { mkdirs() }
        File(dir, NAME_FILE).writeText(name.ifBlank { defaultName() })
        return load(dir)
    }

    @Synchronized
    fun rename(book: Book, name: String): Book {
        if (name.isNotBlank()) File(book.dir, NAME_FILE).writeText(name.trim())
        return load(book.dir)
    }

    @Synchronized
    fun delete(book: Book) {
        book.dir.deleteRecursively()
        stores.remove(book.id)
        if (prefs.getString(KEY_CURRENT, null) == book.id) prefs.edit().remove(KEY_CURRENT).apply()
    }

    fun defaultName(): String = "未命名书 ${books().size + 1}"

    private fun load(dir: File): Book {
        val name = File(dir, NAME_FILE).takeIf { it.exists() }?.readText()?.trim().orEmpty()
        val pages = stores.getOrPut(dir.name) { PageStore(File(dir, "pages")) }
        return Book(dir.name, name.ifBlank { "未命名书" }, dir, pages)
    }

    /** 1.0 版把页面放在 filesDir/pages，升级时移成第一本书，避免丢页。 */
    private fun migrateLegacy(legacy: File) {
        val files = legacy.listFiles() ?: return
        if (files.isEmpty()) {
            legacy.delete()
            return
        }
        val book = create("我的书")
        val target = File(book.dir, "pages").apply { mkdirs() }
        var ok = true
        for (f in files) {
            if (!f.renameTo(File(target, f.name))) ok = false
        }
        if (ok) legacy.delete()
        prefs.edit().putString(KEY_CURRENT, book.id).apply()
    }

    private companion object {
        const val KEY_CURRENT = "current_book"
        const val NAME_FILE = "name.txt"
    }
}
