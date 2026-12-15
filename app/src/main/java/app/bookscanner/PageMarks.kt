package app.bookscanner

import app.bookscanner.processing.CaptureSnapshot
import app.bookscanner.processing.PageAction
import app.bookscanner.processing.PageResult
import app.bookscanner.processing.PageStatus

/**
 * 每页处理状态的持久化与复核列表（纯逻辑，便于单元测试）。
 *
 * 存于书目录下的 status.txt，一行一页：`文件名<TAB>状态<TAB>原因`。
 * 状态取 [PageStatus] 枚举名的小写（与 OFFLINE_SCAN.md BE-02 约定一致）。
 * 只记录非 ready 的页；没有记录的页视为 ready，因此旧数据无需迁移。
 */
object PageMarks {

    data class Mark(val status: PageStatus, val reason: String?)

    /** 复核列表中的一项：页序位置（0 起）、文件名、状态、原因与可执行操作。 */
    data class Item(
        val index: Int,
        val name: String,
        val status: PageStatus,
        val reason: String,
        val actions: List<PageAction>
    )

    fun parse(text: String?): Map<String, Mark> {
        if (text == null) return emptyMap()
        val out = LinkedHashMap<String, Mark>()
        for (line in text.lineSequence()) {
            val parts = line.split('\t')
            val name = parts[0].trim()
            if (name.isEmpty() || parts.size < 2) continue
            val status = PageStatus.values().find { it.name.lowercase() == parts[1].trim() } ?: continue
            if (status == PageStatus.READY) {
                out.remove(name)
                continue
            }
            val reason = parts.getOrNull(2)?.trim()?.ifEmpty { null }
            out[name] = Mark(status, reason)
        }
        return out
    }

    fun serialize(marks: Map<String, Mark>): String =
        marks.entries
            .filter { it.value.status != PageStatus.READY }
            .joinToString("") { (name, m) ->
                "$name\t${m.status.name.lowercase()}\t${clean(m.reason.orEmpty())}\n"
            }

    /** 设置一页的状态；ready 等同于清除记录。 */
    fun set(marks: Map<String, Mark>, name: String, mark: Mark?): Map<String, Mark> {
        val out = LinkedHashMap(marks)
        if (mark == null || mark.status == PageStatus.READY) out.remove(name) else out[name] = mark
        return out
    }

    /** 按页序列出需要复核（review）或处理失败（failed）的页。 */
    fun reviewItems(order: List<String>, marks: Map<String, Mark>): List<Item> =
        order.mapIndexedNotNull { i, name ->
            val m = marks[name] ?: return@mapIndexedNotNull null
            if (m.status != PageStatus.REVIEW && m.status != PageStatus.FAILED) return@mapIndexedNotNull null
            val reason = m.reason ?: defaultReason(m.status)
            Item(i, name, m.status, reason, PageResult(name, m.status, reason).actions)
        }

    /**
     * 把一次拍摄的结果快照映射到已保存的文件：saved 为逻辑页 ID → 文件名。
     * 没有对应文件的逻辑页（例如处理器少输出了一页）不产生记录，但它的失败
     * 已经通过 CaptureResults 让同组已保存的页变为 review。
     */
    fun fromSnapshot(snapshot: CaptureSnapshot, saved: Map<String, String>): Map<String, Mark?> =
        snapshot.pages.mapNotNull { r ->
            val file = saved[r.pageId] ?: return@mapNotNull null
            file to when (r.status) {
                PageStatus.REVIEW, PageStatus.FAILED -> Mark(r.status, r.reason)
                else -> null
            }
        }.toMap()

    fun label(status: PageStatus): String = when (status) {
        PageStatus.QUEUED -> "排队中"
        PageStatus.PROCESSING -> "处理中"
        PageStatus.READY -> "已完成"
        PageStatus.REVIEW -> "待复核"
        PageStatus.FAILED -> "处理失败"
    }

    fun actionLabel(action: PageAction): String = when (action) {
        PageAction.CHECK -> "查看此页"
        PageAction.RETRY -> "重新处理"
        PageAction.RETAKE -> "重拍此页"
    }

    private fun defaultReason(status: PageStatus) =
        if (status == PageStatus.FAILED) "处理失败" else "请检查此页"

    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]+"), " ").trim()
}
