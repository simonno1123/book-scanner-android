package app.bookscanner

import app.bookscanner.processing.CaptureKey

/**
 * 拍摄组记录（C-05，纯逻辑，便于单元测试）。
 *
 * 存于书目录下的 groups.txt，一行一页：`文件名<TAB>captureId<TAB>revision<TAB>序号`。
 * 序号是该页在 [CaptureKey.pageIds] 中的位置（1 起），按处理器输出顺序绑定
 * （右页优先时 1 就是右页），与之后在书架上的位置无关。
 * 没有记录的页（旧数据、单页拍摄前的版本）按单页处理。
 */
object CaptureGroups {

    data class Entry(val captureId: String, val revision: Long, val slot: Int)

    fun parse(text: String?): Map<String, Entry> {
        if (text == null) return emptyMap()
        val out = LinkedHashMap<String, Entry>()
        for (line in text.lineSequence()) {
            val p = line.split('\t').map { it.trim() }
            if (p.size < 4 || p[0].isEmpty() || p[1].isEmpty()) continue
            val rev = p[2].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            val slot = p[3].toIntOrNull()?.takeIf { it >= 1 } ?: continue
            out[p[0]] = Entry(p[1], rev, slot)
        }
        return out
    }

    fun serialize(groups: Map<String, Entry>): String =
        groups.entries.joinToString("") { (name, e) -> "$name\t${e.captureId}\t${e.revision}\t${e.slot}\n" }

    /**
     * 记录一次拍摄（或重新处理）：ids 为逻辑页 ID → 已保存的文件名。
     * 只记录实际保存了的页；同名旧记录被覆盖。
     */
    fun record(groups: Map<String, Entry>, key: CaptureKey, ids: Map<String, String>): Map<String, Entry> {
        val out = LinkedHashMap(groups)
        key.pageIds.forEachIndexed { i, id ->
            val name = ids[id] ?: return@forEachIndexed
            out[name] = Entry(key.captureId, key.revision, i + 1)
        }
        return out
    }

    fun remove(groups: Map<String, Entry>, names: Collection<String>): Map<String, Entry> =
        groups.filterKeys { it !in names }

    /**
     * 与 name 同组、且仍在页序中的页，按组内序号排列（含 name 本身）。
     * name 没有记录或不在页序中时只返回它自己（如果在页序中）。
     */
    fun members(groups: Map<String, Entry>, name: String, order: List<String>): List<String> {
        if (name !in order) return emptyList()
        val e = groups[name] ?: return listOf(name)
        return order
            .filter { n -> groups[n]?.let { it.captureId == e.captureId && it.revision == e.revision } == true }
            .sortedBy { groups.getValue(it).slot }
    }
}
