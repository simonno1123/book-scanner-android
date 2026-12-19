package app.bookscanner

/**
 * 文字搜索（V-10，纯逻辑）。识别结果里常夹杂多余空格和换行（尤其中文），
 * 所以匹配时忽略空白、不区分大小写；结果给出命中附近的一小段原文。
 */
object TextSearch {

    data class Hit(val start: Int, val end: Int, val snippet: String)

    /** 在 text 中找 query 的所有命中（不重叠），最多 [limit] 个。 */
    fun find(text: String, query: String, limit: Int = 20, context: Int = 18): List<Hit> {
        val q = query.filterNot { it.isWhitespace() }.lowercase()
        if (q.isEmpty() || text.isEmpty()) return emptyList()
        // 去掉空白后的字符 → 原文位置
        val pos = ArrayList<Int>(text.length)
        val compact = StringBuilder(text.length)
        text.forEachIndexed { i, c ->
            if (!c.isWhitespace()) {
                compact.append(c.lowercaseChar())
                pos.add(i)
            }
        }
        val hits = ArrayList<Hit>()
        var from = 0
        while (hits.size < limit) {
            val k = compact.indexOf(q, from)
            if (k < 0) break
            val start = pos[k]
            val end = pos[k + q.length - 1] + 1
            hits.add(Hit(start, end, snippet(text, start, end, context)))
            from = k + q.length
        }
        return hits
    }

    fun snippet(text: String, start: Int, end: Int, context: Int): String {
        val a = (start - context).coerceAtLeast(0)
        val b = (end + context).coerceAtMost(text.length)
        val body = text.substring(a, b).replace(Regex("\\s+"), " ").trim()
        return (if (a > 0) "…" else "") + body + (if (b < text.length) "…" else "")
    }
}
