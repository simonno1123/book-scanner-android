package app.bookscanner

import app.bookscanner.processing.CaptureKey
import app.bookscanner.processing.PageStatus
import app.bookscanner.processing.ProcessOptions

/**
 * 后台处理队列的持久化（C-06，纯逻辑，便于单元测试）。
 *
 * 拍照后先把正向原图存为一页"占位页"（状态 queued）并登记任务，再在后台逐个处理；
 * 处理完成后，成品按逻辑页原位替换占位页。任务存于书目录下的 queue.txt，一行一个：
 * `占位页文件名<TAB>captureId<TAB>revision<TAB>双页(0/1)<TAB>右页优先(0/1)<TAB>长边上限<TAB>分割比例<TAB>重新处理(0/1)<TAB>被替换的页(以 | 分隔)<TAB>扫描效果<TAB>自动裁边(0/1)`
 * （最后两列见 [OptionFields]，旧记录没有）
 *
 * 一个占位页同时只有一个任务。任务是否仍有效（[isCurrent]）以"占位页还在页序中、
 * 且队列里登记的正是这一版本"为准：撤销、删除、重拍或重启恢复后，旧任务的结果一律丢弃。
 */
object CaptureQueue {

    data class Job(
        val file: String,
        val captureId: String,
        val revision: Long,
        val options: ProcessOptions,
        /** 复核入口的"重新处理"：占位页就是原有的那一页，完成后原页改为备份以便撤销。 */
        val reprocess: Boolean = false,
        /** 重拍时被占位页替换下来的页（已改为备份），处理器判定跳过时用于恢复。 */
        val replaced: List<String> = emptyList()
    ) {
        init {
            require(file.isNotBlank() && captureId.isNotBlank() && revision >= 0)
        }

        val key: CaptureKey get() = CaptureFlow.key(captureId, options.splitSpread, revision)
    }

    const val INTERRUPTED = "处理被中断，可重新处理或重拍"

    fun parse(text: String?): Map<String, Job> {
        if (text == null) return emptyMap()
        val out = LinkedHashMap<String, Job>()
        for (line in text.lineSequence()) {
            val p = line.split('\t').map { it.trim() }
            if (p.size < 8 || p[0].isEmpty() || p[1].isEmpty()) continue
            val rev = p[2].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            val maxEdge = p[5].toIntOrNull()?.takeIf { it >= 0 } ?: continue
            val splitAt = p[6].toFloatOrNull()?.takeIf { it > 0f && it < 1f } ?: 0.5f
            val options = OptionFields.decode(
                ProcessOptions(p[3] == "1", p[4] == "1", maxEdge, splitAt), p.getOrNull(9), p.getOrNull(10)
            )
            val replaced = p.getOrNull(8).orEmpty().split('|').map { it.trim() }.filter { it.isNotEmpty() }
            out[p[0]] = Job(p[0], p[1], rev, options, p[7] == "1", replaced)
        }
        return out
    }

    fun serialize(jobs: Map<String, Job>): String =
        jobs.values.joinToString("") { j ->
            val o = j.options
            listOf(
                j.file, j.captureId, j.revision.toString(), flag(o.splitSpread), flag(o.rightFirst),
                o.maxEdge.toString(), o.splitAt.toString(), flag(j.reprocess), j.replaced.joinToString("|")
            ).plus(OptionFields.encode(o)).joinToString("\t", postfix = "\n")
        }

    /** 登记任务；同一占位页的旧任务被替换（旧任务随之失效）。 */
    fun put(jobs: Map<String, Job>, job: Job): Map<String, Job> = LinkedHashMap(jobs).apply { put(job.file, job) }

    fun remove(jobs: Map<String, Job>, names: Collection<String>): Map<String, Job> =
        jobs.filterKeys { it !in names }

    /** 落盘前复核：占位页仍在页序中，且队列里登记的正是这一任务（同一 captureId、同一版本）。 */
    fun isCurrent(jobs: Map<String, Job>, order: List<String>, job: Job): Boolean =
        job.file in order && jobs[job.file] == job

    /**
     * 重启恢复：占位页仍在页序中的任务用更高版本重新排队（BE-02 约定），
     * 占位页已不在页序中的任务丢弃。
     */
    fun recover(jobs: Map<String, Job>, order: List<String>): List<Job> =
        jobs.values.filter { it.file in order }.map { it.copy(revision = it.revision + 1) }

    /**
     * 恢复时找出"状态停在排队 / 处理中、却没有对应任务"的页（例如写队列前被杀），
     * 这些页改标为失败，让用户可以重新处理或重拍，而不是永远显示处理中。
     */
    fun orphaned(marks: Map<String, PageMarks.Mark>, jobs: Collection<Job>): List<String> {
        val queued = jobs.map { it.file }.toSet()
        return marks.filter { (name, m) ->
            name !in queued && (m.status == PageStatus.QUEUED || m.status == PageStatus.PROCESSING)
        }.keys.toList()
    }

    private fun flag(b: Boolean) = if (b) "1" else "0"
}
