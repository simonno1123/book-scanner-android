package app.bookscanner

/**
 * 导出前的完整性检查（纯逻辑，便于单元测试）。
 * 调用方读取每页文件的状态后交给 [problems]，得到有问题的页及原因，再决定是否跳过。
 */
object ExportCheck {

    /**
     * 一页文件的状态：是否存在、字节数、解码出的宽高（读不出为 0）；
     * failed 表示处理失败、保存的是未分割的原图（见 [PageMarks]），不应静默混入导出；
     * pending 表示仍在后台排队或处理中（C-06），这时文件还是未分割的原图。
     */
    data class PageInfo(
        val exists: Boolean,
        val bytes: Long,
        val width: Int,
        val height: Int,
        val failed: Boolean = false,
        val pending: Boolean = false
    )

    data class Problem(val index: Int, val reason: String)

    fun problems(pages: List<PageInfo>): List<Problem> =
        pages.mapIndexedNotNull { i, p ->
            when {
                !p.exists -> Problem(i, "文件丢失")
                p.bytes <= 0 -> Problem(i, "文件为空")
                p.width <= 0 || p.height <= 0 -> Problem(i, "图片无法读取")
                p.pending -> Problem(i, "仍在处理中，请稍候")
                p.failed -> Problem(i, "处理失败，尚未分割")
                else -> null
            }
        }

    /** 给用户看的说明，例如"第 3 页（文件丢失）、第 7 页（图片无法读取）"。最多列出 limit 项。 */
    fun describe(problems: List<Problem>, limit: Int = 8): String {
        val shown = problems.take(limit).joinToString("、") { "第 ${it.index + 1} 页（${it.reason}）" }
        val more = problems.size - limit
        return if (more > 0) "$shown 等 ${problems.size} 页" else shown
    }
}
