package app.bookscanner

import app.bookscanner.processing.ProcessOptions

/**
 * 原图保留记录（C-07，纯逻辑，便于单元测试）。
 *
 * 每次拍摄的正向原图在处理完成（或处理失败）后另存为 `o_<captureId>.jpg`，一个 captureId 只有一份原图，
 * 重新处理不会覆盖它。记录存于书目录下的 originals.txt，一行一个版本：
 * `captureId<TAB>revision<TAB>原图文件名<TAB>双页(0/1)<TAB>右页优先(0/1)<TAB>长边上限<TAB>分割比例<TAB>已分割(0/1)<TAB>扫描效果<TAB>自动裁边(0/1)`
 * （最后两列见 [OptionFields]，旧记录没有，按不增强、未裁边解读）
 *
 * - 已分割 = 1：该版本在页序中的页是用这行参数从原图处理出来的，按 [CaptureGroups] 的逻辑页序号
 *   （1 起，按处理器输出顺序；右页优先时 1 是右页）即可从原图还原同一页。
 * - 已分割 = 0：处理失败，页序中的那一页就是未分割的原图本身；参数是当时尝试使用的设置。
 *
 * 只有仍被 groups.txt 引用的 captureId 才保留原图（见 [prune]）：页被删除、重拍备份被清除、
 * 撤销重拍后，不再使用的原图随之删除。旧数据没有原图，查询返回 null。
 */
object CaptureOriginals {

    data class Record(
        val captureId: String,
        val revision: Long,
        val file: String,
        val options: ProcessOptions,
        val derived: Boolean
    ) {
        init {
            require(captureId.isNotBlank() && revision >= 0 && file.isNotBlank())
        }
    }

    const val PREFIX = "o_"

    /** captureId 对应的原图文件名。captureId 中文件名不安全的字符替换为下划线。 */
    fun fileName(captureId: String): String =
        PREFIX + captureId.map { if (it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_') it else '_' }
            .joinToString("") + ".jpg"

    private fun keyOf(captureId: String, revision: Long) = "$captureId\t$revision"

    fun parse(text: String?): Map<String, Record> {
        if (text == null) return emptyMap()
        val out = LinkedHashMap<String, Record>()
        for (line in text.lineSequence()) {
            val p = line.split('\t').map { it.trim() }
            if (p.size < 8 || p[0].isEmpty() || p[2].isEmpty()) continue
            val rev = p[1].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            val maxEdge = p[5].toIntOrNull()?.takeIf { it >= 0 } ?: continue
            val splitAt = p[6].toFloatOrNull()?.takeIf { it > 0f && it < 1f } ?: 0.5f
            val options = OptionFields.decode(
                ProcessOptions(p[3] == "1", p[4] == "1", maxEdge, splitAt), p.getOrNull(8), p.getOrNull(9)
            )
            val r = Record(p[0], rev, p[2], options, p[7] == "1")
            out[keyOf(r.captureId, r.revision)] = r
        }
        return out
    }

    fun serialize(records: Map<String, Record>): String =
        records.values.joinToString("") { r ->
            val o = r.options
            listOf(
                r.captureId, r.revision.toString(), r.file, flag(o.splitSpread), flag(o.rightFirst),
                o.maxEdge.toString(), o.splitAt.toString(), flag(r.derived)
            ).plus(OptionFields.encode(o)).joinToString("\t", postfix = "\n")
        }

    fun put(records: Map<String, Record>, record: Record): Map<String, Record> =
        LinkedHashMap(records).apply { put(keyOf(record.captureId, record.revision), record) }

    fun find(records: Map<String, Record>, captureId: String, revision: Long): Record? =
        records[keyOf(captureId, revision)]

    /** 该拍摄已有的原图文件名（任一版本）；没有时为 null。 */
    fun fileOf(records: Map<String, Record>, captureId: String): String? =
        records.values.firstOrNull { it.captureId == captureId }?.file

    /** 普通拍摄（非重新处理）完成或失败时的记录。processed：成品已从原图处理出来并提交。 */
    fun forCapture(job: CaptureQueue.Job, file: String, processed: Boolean): Record =
        Record(job.captureId, job.revision, file, job.options, processed)

    /**
     * 重新处理（复核入口）结束时，为新版本沿用同一份原图。原图不被改写。
     * - 之前的版本已是从原图分割出来的页：新版本只是对这一页再处理，还原所需参数不变，沿用旧参数；
     * - 之前是处理失败（页就是原图）且这次处理成功（processed）：新版本的页由这次的参数从原图得出；
     * - 其他情况（再次失败、跳过）：原样沿用上一版本。
     * 该拍摄没有原图记录（旧数据或旧版失败页）时返回 null。
     */
    fun forReprocess(records: Map<String, Record>, job: CaptureQueue.Job, processed: Boolean): Record? {
        val base = records.values
            .filter { it.captureId == job.captureId && it.revision < job.revision }
            .maxByOrNull { it.revision } ?: return null
        return if (processed && !base.derived) base.copy(revision = job.revision, options = job.options, derived = true)
        else base.copy(revision = job.revision)
    }

    /** 只保留仍被引用的拍摄（liveCaptureIds 来自 groups.txt）的记录。 */
    fun prune(records: Map<String, Record>, liveCaptureIds: Set<String>): Map<String, Record> =
        records.filterValues { it.captureId in liveCaptureIds }

    /** 目录中不再被任何记录引用的原图文件（应删除）。 */
    fun unreferenced(records: Map<String, Record>, filesOnDisk: Collection<String>): List<String> {
        val used = records.values.map { it.file }.toSet()
        return filesOnDisk.filter { it.startsWith(PREFIX) && it !in used }
    }

    private fun flag(b: Boolean) = if (b) "1" else "0"
}
