package app.bookscanner

import app.bookscanner.backend.OcrLine
import java.io.File
import java.util.Locale

/**
 * 每页识别出的文字（V-08 / V-09）。存在本书 pages/text/ 下，以页面文件名为键：
 *  - <页>.lines  识别结果：每行一条「左 上 右 下 置信度 文字」（制表符分隔），用于可搜索 PDF 定位；
 *  - <页>.txt    给人看的文字：识别后按行与段落排好；用户编辑后以编辑内容为准；
 *  - <页>.edited 存在表示用户改过文字（可搜索 PDF 仍用识别行定位，不受编辑影响）。
 *
 * 页面重拍、重新处理、换风格都会生成新文件名，旧文字自然失效；[prune] 清掉不再对应页面的记录。
 */
class PageTexts(private val dir: File) {

    private fun file(page: File, ext: String) = File(dir, "${page.name}.$ext")

    @Synchronized
    fun text(page: File): String? = file(page, "txt").takeIf { it.exists() }?.readText()

    @Synchronized
    fun lines(page: File): List<OcrLine>? =
        file(page, "lines").takeIf { it.exists() }?.let { PageTextFormat.parseLines(it.readText()) }

    @Synchronized
    fun hasText(page: File): Boolean = file(page, "txt").exists()

    @Synchronized
    fun isEdited(page: File): Boolean = file(page, "edited").exists()

    /** 保存一次识别结果，覆盖之前的编辑。 */
    @Synchronized
    fun saveRecognition(page: File, lines: List<OcrLine>) {
        dir.mkdirs()
        write(file(page, "lines"), PageTextFormat.serializeLines(lines))
        write(file(page, "txt"), PageTextFormat.toText(lines))
        file(page, "edited").delete()
    }

    /** 保存用户编辑后的文字。 */
    @Synchronized
    fun saveEdited(page: File, text: String) {
        dir.mkdirs()
        write(file(page, "txt"), text)
        write(file(page, "edited"), "")
    }

    /**
     * 页面换成同内容的新图（如 V-13 拉直）时，把文字带到新页：识别行按 [mapLines] 换算位置，
     * 给人看的文字与「已编辑」标记原样复制。原页的记录保留（撤销后仍可用）。
     */
    @Synchronized
    fun carry(from: File, to: File, mapLines: (List<OcrLine>) -> List<OcrLine>) {
        val txt = file(from, "txt").takeIf { it.exists() } ?: return
        dir.mkdirs()
        lines(from)?.let { write(file(to, "lines"), PageTextFormat.serializeLines(mapLines(it))) }
        write(file(to, "txt"), txt.readText())
        if (isEdited(from)) write(file(to, "edited"), "") else file(to, "edited").delete()
    }

    /** 删除不属于 [keep]（页面文件名）的文字记录。 */
    @Synchronized
    fun prune(keep: Set<String>) {
        dir.listFiles()?.forEach { f ->
            val page = f.name.substringBeforeLast('.')
            if (page !in keep) f.delete()
        }
    }

    private fun write(target: File, content: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "无法保存文字" }
        }
    }
}

/** 识别行的存储格式与排版（纯逻辑）。 */
object PageTextFormat {

    fun serializeLines(lines: List<OcrLine>): String = buildString {
        for (l in lines) {
            append(l.left).append('\t').append(l.top).append('\t')
            append(l.right).append('\t').append(l.bottom).append('\t')
            append(l.confidence?.let { String.format(Locale.US, "%.4f", it) } ?: "").append('\t')
            append(l.text).append('\n')
        }
    }

    /** 解析存储的识别行；格式不对的行跳过。 */
    fun parseLines(s: String): List<OcrLine> = s.lineSequence().mapNotNull { row ->
        val p = row.split('\t', limit = 6)
        if (p.size < 6) return@mapNotNull null
        val nums = p.take(4).map { it.toIntOrNull() ?: return@mapNotNull null }
        runCatching {
            OcrLine(p[5], nums[0], nums[1], nums[2], nums[3], p[4].toFloatOrNull())
        }.getOrNull()
    }.toList()

    /**
     * 识别行 → 给人看的文字：保持识别顺序，一行一行；
     * 上下间距明显大于行高（> 1.2 倍中位行高）处空一行，当作分段。
     */
    fun toText(lines: List<OcrLine>): String {
        if (lines.isEmpty()) return ""
        val heights = lines.map { it.bottom - it.top }.sorted()
        val median = heights[heights.size / 2].coerceAtLeast(1)
        val sb = StringBuilder(lines[0].text)
        for (i in 1 until lines.size) {
            val gap = lines[i].top - lines[i - 1].bottom
            sb.append(if (gap > median * 1.2) "\n\n" else "\n")
            sb.append(lines[i].text)
        }
        return sb.toString()
    }

    /** 多页文字 → TXT：每页前加「第 N 页」标题；没有文字的页注明。 */
    fun toTxt(pages: List<String?>): String = buildString {
        pages.forEachIndexed { i, t ->
            if (i > 0) append("\n\n")
            append("【第 ").append(i + 1).append(" 页】\n")
            append(if (t.isNullOrBlank()) "（本页未识别出文字）" else t.trimEnd())
        }
        append('\n')
    }
}
