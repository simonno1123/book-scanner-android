package app.bookscanner

import app.bookscanner.backend.PaperFrame
import app.bookscanner.processing.SavedFrameFields
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 复核页的确认校正（C-08，纯逻辑，便于单元测试）。
 *
 * 用户在复核页预览边界并明确确认后，后端（processing 包的 OriginalCorrection）从原图重新取出该逻辑页并校正；
 * 由 [PageStore.applyCorrection] 原位替换该页。校正后的页：
 * - 沿用 captureId 与组内逻辑页序号（slot），版本取该拍摄已用过的最大版本加一（[nextRevision]），
 *   不与同组另一页或队列中的任务撞版本；
 * - 原页改为备份（bak_），可撤销；撤销后原页、原图记录与页序都恢复原样；
 * - 新版本不登记原图（原图记录不改写），并记入 corrections.txt：已校正的成品不能再当作原始坐标预览，
 *   如需重新校正请先撤销。
 *
 * corrections.txt 一行一页：`文件名<TAB>captureId<TAB>校正前版本`，C-10 起再追加已确认边界的十列
 * （tl.x tl.y tr.x tr.y br.x br.y bl.x bl.y topBow bottomBow，见 SavedFrameFields；有书脊下沉时再加三列），供拍后换风格（BE-06）
 * 按同一边界从原图重新渲染。旧记录没有这十列：仍算已校正，但不能换风格，绝不猜框。
 */
object PageCorrections {

    data class Record(val captureId: String, val fromRevision: Long, val frame: PaperFrame? = null) {
        init {
            require(captureId.isNotBlank() && fromRevision >= 0)
        }
    }

    fun parse(text: String?): Map<String, Record> {
        if (text == null) return emptyMap()
        val out = LinkedHashMap<String, Record>()
        for (line in text.lineSequence()) {
            val p = line.split('\t').map { it.trim() }
            if (p.size < 3 || p[0].isEmpty() || p[1].isEmpty()) continue
            val rev = p[2].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            // 十列边界，V-03b 起有书脊下沉时为十三列；更早的版本只读前十列（忽略下沉）
            val tail = when {
                p.size >= 3 + SavedFrameFields.WITH_DROOP -> p.subList(3, 3 + SavedFrameFields.WITH_DROOP)
                p.size >= 3 + SavedFrameFields.BASIC -> p.subList(3, 3 + SavedFrameFields.BASIC)
                else -> null
            }
            val frame = tail?.let { SavedFrameFields.decode(it) }
            out[p[0]] = Record(p[1], rev, frame)
        }
        return out
    }

    fun serialize(records: Map<String, Record>): String =
        records.entries.joinToString("") { (name, r) ->
            (listOf(name, r.captureId, r.fromRevision.toString()) +
                (r.frame?.let { SavedFrameFields.encode(it) } ?: emptyList())).joinToString("\t", postfix = "\n")
        }

    /** 该拍摄的下一个可用版本：组记录、原图记录、队列任务中出现过的最大版本加一。 */
    fun nextRevision(
        captureId: String,
        groups: Collection<CaptureGroups.Entry>,
        originals: Collection<CaptureOriginals.Record>,
        jobs: Collection<CaptureQueue.Job>
    ): Long {
        val used = groups.filter { it.captureId == captureId }.map { it.revision } +
            originals.filter { it.captureId == captureId }.map { it.revision } +
            jobs.filter { it.captureId == captureId }.map { it.revision }
        return (used.maxOrNull() ?: -1L) + 1
    }

    /**
     * 提交前复核：该页仍在页序中、不在排队或处理中、未被校正过，且组记录仍是打开预览时的那一版。
     * 任一不符说明预览期间页面被重拍、删除、撤销或重新处理，结果丢弃，不替换页面。
     */
    fun accepts(
        expected: CaptureGroups.Entry,
        current: CaptureGroups.Entry?,
        inOrder: Boolean,
        pending: Boolean,
        corrected: Boolean
    ): Boolean = inOrder && !pending && !corrected && current == expected

    /** 校正后新页的组记录：同一拍摄、同一逻辑页序号，新版本。 */
    fun entryFor(expected: CaptureGroups.Entry, revision: Long): CaptureGroups.Entry {
        require(revision > expected.revision)
        return CaptureGroups.Entry(expected.captureId, revision, expected.slot)
    }

    /** 记录一次校正；frame 为用户确认并实际用于渲染的边界。 */
    fun put(
        records: Map<String, Record>,
        newPage: String,
        expected: CaptureGroups.Entry,
        frame: PaperFrame? = null
    ): Map<String, Record> =
        LinkedHashMap(records).apply { put(newPage, Record(expected.captureId, expected.revision, frame)) }

    /** 按当次处理的长边上限缩小校正结果；maxEdge 为 0 或已不超出时原样返回。 */
    fun scaledSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val edge = max(width, height)
        if (maxEdge <= 0 || edge <= maxEdge) return width to height
        val s = maxEdge.toDouble() / edge
        return max(1, (width * s).roundToInt()) to max(1, (height * s).roundToInt())
    }

    /** 本次校正可用的内存预算：剩余可用堆减去给解码器、预览和系统留的余量，不足时为 0。 */
    fun budget(maxHeap: Long, usedHeap: Long, reserve: Long = RESERVE): Long =
        (maxHeap - usedHeap - reserve).coerceAtLeast(0L)

    const val RESERVE = 24L * 1024 * 1024
}
