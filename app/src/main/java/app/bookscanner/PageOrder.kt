package app.bookscanner

/**
 * 页序清单的纯逻辑（不涉及文件和位图，便于单元测试）。
 *
 * 清单是一行一个页面文件名的文本。磁盘上存在、但清单里没有的页面
 * （例如写清单前 App 被杀）按文件名排在末尾，保证照片不丢；
 * 清单里有、磁盘上已不存在的条目会被忽略。
 */
object PageOrder {

    /** 由清单文本与磁盘上实际存在的文件名，得到显示顺序。manifest 为 null 表示没有清单（旧版数据）。 */
    fun resolve(manifest: String?, onDisk: Collection<String>): List<String> {
        val existing = onDisk.toSet()
        val listed = manifest
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it in existing }
            ?.distinct()
            ?.toList()
            ?: emptyList()
        val seen = listed.toSet()
        return listed + onDisk.filter { it !in seen }.sorted()
    }

    fun serialize(order: List<String>): String = order.joinToString("\n", postfix = "\n")

    /** 在 index 处插入（越界时放到末尾或开头）。 */
    fun insert(order: List<String>, name: String, index: Int?): List<String> {
        val base = order.filter { it != name }
        val at = (index ?: base.size).coerceIn(0, base.size)
        return base.subList(0, at) + name + base.subList(at, base.size)
    }

    /** 用 newName 替换 oldName，位置不变；oldName 不在清单时追加到末尾。 */
    fun replace(order: List<String>, oldName: String, newName: String): List<String> {
        val i = order.indexOf(oldName)
        if (i < 0) return insert(order, newName, null)
        return order.mapIndexed { k, n -> if (k == i) newName else n }.filterIndexed { k, n -> k == i || n != newName }
    }

    /**
     * 成组替换（双页成组重拍及其撤销）：news[i] 原位替换 olds[i]。
     * 新页多于旧页时，多出的新页按顺序插在最后一个被处理的旧页之后；
     * 旧页多于新页时，多出的旧页从清单移除。旧页都不在清单时，新页追加到末尾。
     * 用 (news, olds) 反过来调用即可撤销。
     */
    fun replaceGroup(order: List<String>, olds: List<String>, news: List<String>): List<String> {
        val base = order.filter { it !in news || it in olds }
        val result = mutableListOf<String>()
        val placed = mutableSetOf<Int>()
        var anchor = -1
        for (name in base) {
            val i = olds.indexOf(name)
            if (i < 0) {
                result += name
                continue
            }
            if (i < news.size) {
                result += news[i]
                placed += i
            }
            anchor = result.size
        }
        val extras = news.indices.filter { it !in placed }.map { news[it] }
        val at = if (anchor < 0) result.size else anchor
        result.addAll(at, extras)
        return result.distinct()
    }

    /** 把 from 位置的页移到 to 位置。 */
    fun move(order: List<String>, from: Int, to: Int): List<String> {
        if (from !in order.indices) return order
        val list = order.toMutableList()
        val item = list.removeAt(from)
        list.add(to.coerceIn(0, list.size), item)
        return list
    }

    fun remove(order: List<String>, name: String): List<String> = order.filter { it != name }

    /** 下一个可用的页面编号（取所有已用编号的最大值 + 1）。 */
    fun nextNumber(names: Collection<String>): Int =
        (names.mapNotNull { it.removePrefix("p_").removeSuffix(".jpg").toIntOrNull() }.maxOrNull() ?: 0) + 1
}
