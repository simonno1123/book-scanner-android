package app.bookscanner

import android.graphics.Bitmap
import app.bookscanner.backend.PaperFrame
import app.bookscanner.processing.CaptureKey
import app.bookscanner.processing.CaptureSnapshot
import app.bookscanner.processing.PageStatus
import app.bookscanner.processing.ProcessOptions
import app.bookscanner.processing.ScanMode
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.max

/**
 * 一本书的页面存储：p_00001.jpg、p_00002.jpg…… 每页附带缩略图 t_00001.jpg。
 *
 * 页序由 order.txt 显式记录（见 [PageOrder]），因此可以插页、重拍替换、调整顺序。
 * 文件名编号只保证唯一，不代表页序。写入顺序：先写图片，再原子替换清单。
 * 旧版数据没有清单，按文件名排序，与原来的行为一致。
 *
 * 每次拍摄的正向原图在处理后另存为 o_<captureId>.jpg（C-07，见 [CaptureOriginals]），
 * 供确认校正时按拍摄组与版本还原同一页（[original] / [originalOf]）。
 */
class PageStore(private val dir: File) {

    private val manifest = File(dir, "order.txt")
    private val statusFile = File(dir, "status.txt")
    private val groupFile = File(dir, "groups.txt")
    private val queueFile = File(dir, "queue.txt")
    private val originalsFile = File(dir, "originals.txt")
    private val correctionsFile = File(dir, "corrections.txt")

    /** 每页识别出的文字（V-08 / V-09）。 */
    val texts = PageTexts(File(dir, "text"))

    init {
        dir.mkdirs()
    }

    @Synchronized
    fun pages(): List<File> = order().map { File(dir, it) }

    @Synchronized
    fun indexOf(page: File): Int = order().indexOf(page.name)

    /** 每页的处理状态记录（只含 review / failed），见 [PageMarks]。 */
    @Synchronized
    fun marks(): Map<String, PageMarks.Mark> = PageMarks.parse(statusFile.takeIf { it.exists() }?.readText())

    @Synchronized
    fun status(page: File): PageStatus = marks()[page.name]?.status ?: PageStatus.READY

    /** 按页序列出待复核与处理失败的页。 */
    @Synchronized
    fun reviewItems(): List<PageMarks.Item> = PageMarks.reviewItems(order(), marks())

    /** 记录若干页的状态；值为 null 表示 ready（清除记录）。 */
    @Synchronized
    fun mark(updates: Map<String, PageMarks.Mark?>) {
        if (updates.isEmpty()) return
        var m = marks()
        for ((name, mark) in updates) m = PageMarks.set(m, name, mark)
        writeMarks(m)
    }

    fun thumbFor(page: File): File = File(dir, "t_" + page.name.removePrefix("p_"))

    /** 保存一页。insertAt 为 null 时追加到末尾，否则插在该位置。 */
    @Synchronized
    fun save(bmp: Bitmap, insertAt: Int? = null, quality: Int = 90): File {
        val current = order()
        val file = writeImage(bmp, quality)
        writeOrder(PageOrder.insert(current, file.name, insertAt))
        return file
    }

    /**
     * 重拍：新图片占据 old 的位置。old 改名为备份（bak_ 前缀，不出现在页面列表里），
     * 以便 [undoReplace] 撤销；只保留最近一次的备份。old 已不存在时追加到末尾。
     */
    @Synchronized
    fun replace(old: File, bmp: Bitmap, quality: Int = 90): File =
        replaceGroup(listOf(old), listOf(bmp), quality).first()

    /**
     * 成组重拍（C-05）：bmps[i] 原位替换 olds[i]（按组内逻辑页顺序）。
     * 新图多于旧页时多出的插在其后；旧页多于新图时多出的旧页移出页序。
     * 被替换或移出的旧页都改名为备份，可用 [undoReplaceGroup] 一次撤销。
     */
    @Synchronized
    fun replaceGroup(olds: List<File>, bmps: List<Bitmap>, quality: Int = 90): List<File> {
        require(bmps.isNotEmpty())
        purgeBackups()
        val files = bmps.map { writeImage(it, quality) }
        writeOrder(PageOrder.replaceGroup(order(), olds.map { it.name }, files.map { it.name }))
        for (old in olds) {
            if (!old.exists()) continue
            old.renameTo(File(dir, BAK + old.name))
            thumbFor(old).renameTo(File(dir, BAK + thumbFor(old).name))
        }
        return files
    }

    /** 撤销一次重拍：恢复 original，删除 replacement。成功返回 true。 */
    @Synchronized
    fun undoReplace(replacement: File, original: File): Boolean =
        undoReplaceGroup(listOf(replacement), listOf(original))

    /** 撤销一次成组重拍：恢复 originals 到原位置，删除 replacements。没有可恢复的备份时返回 false。 */
    @Synchronized
    fun undoReplaceGroup(replacements: List<File>, originals: List<File>): Boolean {
        val restored = originals.filter { orig ->
            val bak = File(dir, BAK + orig.name)
            if (!bak.exists() || orig.exists() || !bak.renameTo(orig)) return@filter false
            File(dir, BAK + thumbFor(orig).name).renameTo(thumbFor(orig))
            true
        }
        if (restored.isEmpty()) return false
        writeOrder(PageOrder.replaceGroup(order(), replacements.map { it.name }, restored.map { it.name }))
        replacements.forEach { deleteFiles(it) }
        clearRecords(replacements.map { it.name })
        pruneOriginals()
        return true
    }

    /** 拍摄组记录（见 [CaptureGroups]）。 */
    @Synchronized
    fun groups(): Map<String, CaptureGroups.Entry> =
        CaptureGroups.parse(groupFile.takeIf { it.exists() }?.readText())

    /** 与 page 同组、仍在页序中的页（按组内逻辑页顺序，含 page 本身）。 */
    @Synchronized
    fun groupOf(page: File): List<File> =
        CaptureGroups.members(groups(), page.name, order()).map { File(dir, it) }

    /** 记录一次拍摄的组键：ids 为逻辑页 ID → 已保存的文件名。 */
    @Synchronized
    fun recordGroup(key: CaptureKey, ids: Map<String, String>) {
        if (ids.isEmpty()) return
        writeGroups(CaptureGroups.record(groups(), key, ids))
    }

    // ------------------------------------------------------------ 原图保留（C-07）

    /**
     * 一次拍摄某一版本的正向原图及还原参数（见 [CaptureOriginals]）。只读：调用方不得改写或删除 [file]。
     * [derived] 为 true 时，该版本的页是用 [options] 从原图处理得到的，页在组内的逻辑页序号见 [groups]；
     * 为 false 时处理失败，页本身就是原图。
     */
    data class Original(
        val file: File,
        val captureId: String,
        val revision: Long,
        val options: ProcessOptions,
        val derived: Boolean
    )

    /** 按拍摄组与版本取回原图；没有原图（旧数据、仍在排队/处理中、已清理）时返回 null。 */
    @Synchronized
    fun original(captureId: String, revision: Long): Original? {
        val r = CaptureOriginals.find(originals(), captureId, revision) ?: return null
        val f = File(dir, r.file)
        if (!f.exists()) return null
        return Original(f, r.captureId, r.revision, r.options, r.derived)
    }

    /**
     * 导出原始照片用：按页序列出这些页的正向原图（同一次拍摄的两页共用一张，只列一次）。
     * 已校正页取校正前的原图；处理失败的页本身就是原图；没有原图的旧页跳过。
     */
    @Synchronized
    fun originalFiles(pages: List<File>): List<File> {
        val c = corrections()
        val m = marks()
        val out = LinkedHashSet<File>()
        for (page in pages) {
            val record = c[page.name]
            val source = when {
                record != null -> original(record.captureId, record.fromRevision)?.file
                m[page.name]?.status == PageStatus.FAILED -> page.takeIf { it.exists() }
                else -> originalOf(page)?.file
            }
            if (source != null) out += source
        }
        return out.toList()
    }

    /** 某一页当前版本的原图（按 groups.txt 中该页的 captureId 与 revision 查找）；没有时返回 null。 */
    @Synchronized
    fun originalOf(page: File): Original? {
        if (page.name !in order()) return null
        val g = groups()[page.name] ?: return null
        return original(g.captureId, g.revision)
    }

    private fun originals(): Map<String, CaptureOriginals.Record> =
        CaptureOriginals.parse(originalsFile.takeIf { it.exists() }?.readText())

    /**
     * 把普通拍摄的原图留存为 o_<captureId>.jpg 并登记本版本。source 被移走（move = true）或复制。
     * 同一拍摄已有原图时不覆盖。留存失败只影响确认校正，不影响已提交的页面。
     */
    private fun keepOriginal(job: CaptureQueue.Job, source: File, move: Boolean, processed: Boolean) {
        val records = originals()
        val name = CaptureOriginals.fileOf(records, job.captureId) ?: CaptureOriginals.fileName(job.captureId)
        val target = File(dir, name)
        try {
            if (!target.exists()) {
                if (move) {
                    check(source.renameTo(target))
                } else {
                    val tmp = File(dir, "$name.tmp")
                    source.copyTo(tmp, overwrite = true)
                    check(tmp.renameTo(target))
                }
            }
        } catch (t: Throwable) {
            File(dir, "$name.tmp").delete()
            if (move) source.delete()
            return
        }
        if (move) source.delete()
        writeOriginals(CaptureOriginals.put(records, CaptureOriginals.forCapture(job, name, processed)))
    }

    /** 重新处理结束：新版本沿用同一份原图（不改写原图）。 */
    private fun carryOriginal(job: CaptureQueue.Job, processed: Boolean) {
        val records = originals()
        val r = CaptureOriginals.forReprocess(records, job, processed) ?: return
        writeOriginals(CaptureOriginals.put(records, r))
    }

    /** 清掉不再被任何页（含可撤销的备份页）引用的原图及其记录。 */
    private fun pruneOriginals() {
        val records = originals()
        val live = CaptureOriginals.prune(records, groups().values.map { it.captureId }.toSet())
        if (live.size != records.size) writeOriginals(live)
        val onDisk = dir.list { _, n -> n.startsWith(CaptureOriginals.PREFIX) && n.endsWith(".jpg") }?.toList()
            ?: emptyList()
        CaptureOriginals.unreferenced(live, onDisk).forEach { File(dir, it).delete() }
    }

    private fun writeOriginals(records: Map<String, CaptureOriginals.Record>) {
        val text = CaptureOriginals.serialize(records)
        if (text.isEmpty()) {
            originalsFile.delete()
            return
        }
        val tmp = File(dir, "originals.txt.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(originalsFile)) {
            originalsFile.delete()
            if (!tmp.renameTo(originalsFile)) error("无法保存原图记录")
        }
    }

    // ------------------------------------------------------------ 确认校正（C-08）

    @Synchronized
    fun corrections(): Map<String, PageCorrections.Record> =
        PageCorrections.parse(correctionsFile.takeIf { it.exists() }?.readText())

    /** 该页是否是确认校正后的成品（不能再当作原始坐标预览，需先撤销才能重新校正）。 */
    @Synchronized
    fun isCorrected(page: File): Boolean = page.name in corrections()

    /** 该拍摄下一个不冲突的版本号（重新处理、确认校正用）。 */
    @Synchronized
    fun nextRevision(captureId: String): Long =
        PageCorrections.nextRevision(captureId, groups().values, originals().values, jobs().values)

    /**
     * 保存确认校正的结果：在同一锁内复核该页仍是打开预览时的版本（expected 与 stillValid），
     * 再原位替换该页。原页改为备份，可用 [undoReplaceGroup] 撤销；原图及其记录不变。
     * 过期（页面被重拍、删除、撤销、重新处理或已校正）时不替换，返回 null。
     */
    @Synchronized
    fun applyCorrection(
        page: File,
        expected: CaptureGroups.Entry,
        bmp: Bitmap,
        stillValid: () -> Boolean,
        frame: PaperFrame? = null,
        quality: Int = 90
    ): File? {
        if (!PageCorrections.accepts(
                expected, groups()[page.name], page.name in order(), isPending(page), isCorrected(page)
            ) || !stillValid()
        ) return null
        val revision = nextRevision(expected.captureId)
        purgeBackups()
        val file = writeImage(bmp, quality)
        writeOrder(PageOrder.replaceGroup(order(), listOf(page.name), listOf(file.name)))
        page.renameTo(File(dir, BAK + page.name))
        thumbFor(page).renameTo(File(dir, BAK + thumbFor(page).name))
        // 原页的组键与状态保留（备份可被撤销恢复）；新页沿用拍摄与逻辑页序号，状态为正常
        writeGroups(LinkedHashMap(groups()).apply { put(file.name, PageCorrections.entryFor(expected, revision)) })
        writeCorrections(PageCorrections.put(corrections(), file.name, expected, frame))
        return file
    }

    /**
     * 保存文字行拉直（V-13 整页倾斜、V-13b 弯曲文字行）、去除手指（V-04）与去除彩色手写笔迹（V-07）的结果：在同一锁内复核该页仍在页序中、不在处理中且 stillValid，再原位替换。
     * 原页改为备份，可用 [undoReplaceGroup] 撤销。新页沿用原页的拍摄组、校正记录与复核状态；
     * 已识别的文字随页带过来（行位置按 mapLines 换算，编辑过的文字原样保留）。过期时返回 null。
     */
    @Synchronized
    fun applyStraighten(
        page: File,
        bmp: Bitmap,
        stillValid: () -> Boolean,
        mapLines: (List<app.bookscanner.backend.OcrLine>) -> List<app.bookscanner.backend.OcrLine>,
        quality: Int = 90
    ): File? {
        if (page.name !in order() || isPending(page) || !page.exists() || !stillValid()) return null
        purgeBackups()
        val file = writeImage(bmp, quality)
        texts.carry(page, file, mapLines)
        writeOrder(PageOrder.replaceGroup(order(), listOf(page.name), listOf(file.name)))
        page.renameTo(File(dir, BAK + page.name))
        thumbFor(page).renameTo(File(dir, BAK + thumbFor(page).name))
        groups()[page.name]?.let { e -> writeGroups(LinkedHashMap(groups()).apply { put(file.name, e) }) }
        corrections()[page.name]?.let { c -> writeCorrections(LinkedHashMap(corrections()).apply { put(file.name, c) }) }
        marks()[page.name]?.let { m -> writeMarks(PageMarks.set(marks(), file.name, m)) }
        return file
    }

    // ------------------------------------------------------------ 拍后换风格（C-10）

    /** 规划一次换风格：wanted 为选中的页（单页或整本书），见 [Restyle.plan]。 */
    @Synchronized
    fun restylePlan(wanted: Collection<File>, mode: ScanMode): Restyle.Plan {
        val records = originals()
        return Restyle.plan(
            order(), wanted.map { it.name }, groups(), corrections(), jobs().keys, mode
        ) { e ->
            CaptureOriginals.find(records, e.captureId, e.revision)
                ?.takeIf { it.derived && File(dir, it.file).exists() }?.options?.scanMode
        }
    }

    /** 未校正页的当前风格（来自该版本原图记录）；已校正页、旧页返回 null。 */
    @Synchronized
    fun styleOf(page: File): ScanMode? {
        if (isCorrected(page)) return null
        return originalOf(page)?.takeIf { it.derived }?.options?.scanMode
    }

    /**
     * 提交一次换风格：在同一锁内复核各页仍在页序中、组记录未变、不在排队处理中，且 stillValid（原图或
     * 校正记录未变）；任一不符时丢弃暂存的成品并返回 null。通过后新页原位替换旧页（旧页改为备份，可用
     * [undoReplaceGroup] 撤销），沿用 captureId 与逻辑页序号、版本取该拍摄下一个可用版本；页面状态与
     * 校正记录（含 fromRevision 与边界，BE-06 约定）随之带到新页；未校正页另登记新版本的原图记录（同一份原图、新风格）。
     */
    @Synchronized
    fun commitRestyle(
        target: Restyle.Target,
        staged: List<Staged>,
        mode: ScanMode,
        stillValid: () -> Boolean
    ): List<File>? {
        val current = order()
        val g = groups()
        val q = jobs()
        val valid = staged.size == target.pages.size &&
            target.pages.withIndex().all { (i, n) -> n in current && g[n] == target.expected[i] && n !in q } &&
            stillValid()
        if (!valid) {
            staged.forEach { discard(it) }
            return null
        }
        val first = target.expected.first()
        val revision = nextRevision(first.captureId)
        val files = staged.map { s ->
            val f = nextFile()
            check(s.image.renameTo(f)) { "无法保存页面" }
            s.thumb.renameTo(thumbFor(f))
            f
        }
        writeOrder(PageOrder.replaceGroup(current, target.pages, files.map { it.name }))
        for (name in target.pages) {
            val old = File(dir, name)
            old.renameTo(File(dir, BAK + name))
            thumbFor(old).renameTo(File(dir, BAK + thumbFor(old).name))
        }
        val newGroups = LinkedHashMap(g)
        var m = marks()
        val c = corrections()
        val newCorrections = LinkedHashMap(c)
        target.pages.forEachIndexed { i, old ->
            val name = files[i].name
            val e = target.expected[i]
            newGroups[name] = CaptureGroups.Entry(e.captureId, revision, e.slot)
            m[old]?.let { m = PageMarks.set(m, name, it) }
            c[old]?.let { newCorrections[name] = it }
        }
        writeGroups(newGroups)
        writeMarks(m)
        if (newCorrections.size != c.size) writeCorrections(newCorrections)
        if (!target.corrected) {
            val records = originals()
            CaptureOriginals.find(records, first.captureId, first.revision)?.let { r ->
                writeOriginals(
                    CaptureOriginals.put(records, r.copy(revision = revision, options = r.options.copy(scanMode = mode)))
                )
            }
        }
        return files
    }

    private fun writeCorrections(records: Map<String, PageCorrections.Record>) {
        val text = PageCorrections.serialize(records)
        if (text.isEmpty()) {
            correctionsFile.delete()
            return
        }
        val tmp = File(dir, "corrections.txt.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(correctionsFile)) {
            correctionsFile.delete()
            if (!tmp.renameTo(correctionsFile)) error("无法保存校正记录")
        }
    }

    // ------------------------------------------------------------ 后台处理队列（C-06）

    /** 已暂存、尚未提交的成品（不在页序中）。 */
    class Staged(val image: File, val thumb: File)

    fun file(name: String): File = File(dir, name)

    /** 待处理的任务（键为占位页文件名），见 [CaptureQueue]。 */
    @Synchronized
    fun jobs(): Map<String, CaptureQueue.Job> = CaptureQueue.parse(queueFile.takeIf { it.exists() }?.readText())

    /** 该页是否仍在排队或处理中（这时不能重拍或重新处理）。 */
    @Synchronized
    fun isPending(page: File): Boolean = page.name in jobs()

    /** 某次拍摄（captureId + revision）目前在页序中的页：占位页或处理后的成品。 */
    @Synchronized
    fun filesOf(captureId: String, revision: Long): List<File> {
        val g = groups()
        return order().filter { n -> g[n]?.let { it.captureId == captureId && it.revision == revision } == true }
            .map { File(dir, it) }
    }

    /**
     * 拍照后先保存原图：bmp 存为占位页（queued），按 insertAt 插入或原位替换 replacing
     * （被替换的页改为备份，可撤销），并登记后台任务。返回任务，交给后台处理。
     */
    @Synchronized
    fun enqueue(
        bmp: Bitmap,
        captureId: String,
        options: ProcessOptions,
        insertAt: Int? = null,
        replacing: List<File> = emptyList(),
        quality: Int = 95
    ): CaptureQueue.Job {
        val current = order()
        if (replacing.isNotEmpty()) purgeBackups()
        val file = writeImage(bmp, quality)
        val job = CaptureQueue.Job(file.name, captureId, 0, options, replaced = replacing.map { it.name })
        // 先登记任务和状态，再提交页序：页序里出现的占位页一定能被恢复
        writeJobs(CaptureQueue.put(jobs(), job))
        writeMarks(PageMarks.set(marks(), file.name, PageMarks.Mark(PageStatus.QUEUED, null)))
        writeGroups(CaptureGroups.record(groups(), job.key, mapOf(job.key.firstPageId to file.name)))
        writeOrder(
            if (replacing.isEmpty()) PageOrder.insert(current, file.name, insertAt)
            else PageOrder.replaceGroup(current, replacing.map { it.name }, listOf(file.name))
        )
        for (old in replacing) {
            if (!old.exists()) continue
            old.renameTo(File(dir, BAK + old.name))
            thumbFor(old).renameTo(File(dir, BAK + thumbFor(old).name))
        }
        return job
    }

    /** 复核入口的"重新处理"：已有的一页重新排队（沿用 captureId，版本由调用方加一）。页已不在页序中时返回 null。 */
    @Synchronized
    fun requeue(page: File, captureId: String, revision: Long, options: ProcessOptions): CaptureQueue.Job? {
        if (page.name !in order()) return null
        val job = CaptureQueue.Job(page.name, captureId, revision, options, reprocess = true)
        writeJobs(CaptureQueue.put(jobs(), job))
        writeMarks(PageMarks.set(marks(), page.name, PageMarks.Mark(PageStatus.QUEUED, null)))
        writeGroups(CaptureGroups.record(groups(), job.key, mapOf(job.key.firstPageId to page.name)))
        return job
    }

    /**
     * 打开一本书时恢复上次未完成的任务：清掉暂存的半成品，占位页仍在的任务用更高版本重新排队；
     * 停在排队 / 处理中却没有任务的页改标为失败。返回需要重新提交的任务。
     */
    @Synchronized
    fun recover(): List<CaptureQueue.Job> {
        dir.listFiles { f -> f.name.startsWith(STAGE) }?.forEach { it.delete() }
        val jobs = CaptureQueue.recover(jobs(), order())
        writeJobs(jobs.associateBy { it.file })
        var m = marks()
        var g = groups()
        for (j in jobs) {
            m = PageMarks.set(m, j.file, PageMarks.Mark(PageStatus.QUEUED, null))
            g = CaptureGroups.record(g, j.key, mapOf(j.key.firstPageId to j.file))
        }
        for (name in CaptureQueue.orphaned(m, jobs)) {
            m = PageMarks.set(m, name, PageMarks.Mark(PageStatus.FAILED, CaptureQueue.INTERRUPTED))
        }
        writeMarks(m)
        writeGroups(g)
        return jobs
    }

    /** 开始处理：任务仍有效时标为 processing 并返回 true。 */
    @Synchronized
    fun startJob(job: CaptureQueue.Job): Boolean {
        if (!isCurrent(job)) return false
        writeMarks(PageMarks.set(marks(), job.file, PageMarks.Mark(PageStatus.PROCESSING, null)))
        return true
    }

    /** 暂存一张成品（不进页序）。可在锁外调用。 */
    fun stage(bmp: Bitmap, quality: Int = 90): Staged {
        val id = UUID.randomUUID().toString()
        val staged = Staged(File(dir, "$STAGE$id.jpg"), File(dir, "${STAGE}t_$id.jpg"))
        try {
            val ok = FileOutputStream(staged.image).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            check(ok) { "无法保存页面" }
            writeThumb(bmp, staged.thumb)
        } catch (t: Throwable) {
            discard(staged)
            throw t
        }
        return staged
    }

    fun discard(staged: Staged) {
        staged.image.delete()
        staged.thumb.delete()
    }

    /**
     * 提交处理结果：先复核任务仍有效（过期则丢弃暂存的成品并返回 null），
     * 再把成品按逻辑页顺序原位替换占位页，写入每页状态与组键。
     * 普通拍摄的占位页随后删除；重新处理的原页改为备份，可撤销。
     */
    @Synchronized
    fun commit(
        job: CaptureQueue.Job,
        staged: List<Staged>,
        snapshot: CaptureSnapshot,
        /** 实际使用的处理选项（自动找到书脊时分割位置与任务里的不同），随原图保存。 */
        used: ProcessOptions = job.options
    ): List<File>? {
        if (!isCurrent(job)) {
            staged.forEach { discard(it) }
            return null
        }
        val current = order()
        val placeholder = File(dir, job.file)
        val placeholderThumb = thumbFor(placeholder)
        // 先把占位页移出 p_ 命名：中途断电时不会与成品重复出现在页序里
        val prefix = if (job.reprocess) BAK else STAGE
        val parked = File(dir, prefix + placeholder.name)
        val parkedThumb = File(dir, prefix + placeholderThumb.name)
        check(placeholder.renameTo(parked)) { "无法替换占位页" }
        placeholderThumb.renameTo(parkedThumb)
        val files = staged.map { s ->
            val f = nextFile()
            check(s.image.renameTo(f)) { "无法保存页面" }
            s.thumb.renameTo(thumbFor(f))
            f
        }
        val names = files.map { it.name }
        writeOrder(PageOrder.replaceGroup(current, listOf(job.file), names))

        val ids = LinkedHashMap<String, String>()
        names.forEachIndexed { i, n -> job.key.pageIds.getOrNull(i)?.let { ids[it] = n } }
        var m = PageMarks.set(
            marks(), job.file,
            // 重新处理被撤销时恢复出来的仍是未分割的失败页
            if (job.reprocess) PageMarks.Mark(PageStatus.FAILED, "处理失败（已撤销重新处理）") else null
        )
        for ((name, mark) in PageMarks.fromSnapshot(snapshot, ids)) m = PageMarks.set(m, name, mark)
        writeMarks(m)
        // 重新处理的原页改为备份、可被撤销恢复：保留它的组键，恢复后仍能按版本找到原图（C-07）
        val baseGroups = if (job.reprocess) groups() else CaptureGroups.remove(groups(), listOf(job.file))
        writeGroups(CaptureGroups.record(baseGroups, job.key, ids))
        writeJobs(CaptureQueue.remove(jobs(), listOf(job.file)))
        if (job.reprocess) {
            carryOriginal(job.copy(options = used), processed = true)
        } else {
            // 占位页就是正向原图：留存供确认校正（C-07），缩略图不再需要
            parkedThumb.delete()
            keepOriginal(job.copy(options = used), parked, move = true, processed = true)
        }
        return files
    }

    /** 处理器抛错或无法读取原图：保留占位页（原图）并标为失败，可重新处理或重拍。任务已过期时返回 false。 */
    @Synchronized
    fun failJob(job: CaptureQueue.Job, error: String): Boolean {
        if (!isCurrent(job)) return false
        val snapshot = CaptureFlow.settle(job.key, 0, error)
        var m = marks()
        for ((name, mark) in PageMarks.fromSnapshot(snapshot, mapOf(job.key.firstPageId to job.file))) {
            m = PageMarks.set(m, name, mark)
        }
        writeMarks(m)
        writeJobs(CaptureQueue.remove(jobs(), listOf(job.file)))
        // 失败页本身就是原图；另存一份，以免之后重新处理把它改成备份后被清除
        if (job.reprocess) carryOriginal(job, processed = false)
        else keepOriginal(job, File(dir, job.file), move = false, processed = false)
        return true
    }

    /**
     * 处理器返回空列表（判定不保存）：普通拍摄撤销占位页；重拍时恢复被替换的页；
     * 重新处理时保留原页并标为待复核，由用户确认或删除。任务已过期时返回 false。
     */
    @Synchronized
    fun skipJob(job: CaptureQueue.Job): Boolean {
        if (!isCurrent(job)) return false
        val placeholder = File(dir, job.file)
        when {
            job.reprocess -> {
                writeMarks(
                    PageMarks.set(
                        marks(), job.file,
                        PageMarks.Mark(PageStatus.REVIEW, "重新处理时被判定为不需保存（空白或误拍），请确认或删除")
                    )
                )
                writeJobs(CaptureQueue.remove(jobs(), listOf(job.file)))
                carryOriginal(job, processed = false)
            }
            job.replaced.isNotEmpty() &&
                undoReplaceGroup(listOf(placeholder), job.replaced.map { File(dir, it) }) -> Unit
            else -> delete(placeholder)
        }
        return true
    }

    /** 删除重拍备份。 */
    @Synchronized
    fun purgeBackups() {
        dir.listFiles { f -> f.name.startsWith(BAK) }?.forEach { it.delete() }
        // 备份删除后，只属于备份的状态记录也一并清掉
        val m = marks()
        val live = m.filterKeys { File(dir, it).exists() }
        if (live.size != m.size) writeMarks(live)
        val g = groups()
        val liveGroups = g.filterKeys { File(dir, it).exists() }
        if (liveGroups.size != g.size) writeGroups(liveGroups)
        val c = corrections()
        val liveCorrections = c.filterKeys { File(dir, it).exists() }
        if (liveCorrections.size != c.size) writeCorrections(liveCorrections)
        pruneOriginals()
    }

    @Synchronized
    fun move(from: Int, to: Int) {
        writeOrder(PageOrder.move(order(), from, to))
    }

    @Synchronized
    fun delete(page: File) {
        writeOrder(PageOrder.remove(order(), page.name))
        deleteFiles(page)
        clearRecords(listOf(page.name))
        pruneOriginals()
    }

    @Synchronized
    fun clear() {
        File(dir, "text").deleteRecursively()
        dir.listFiles()?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------

    private fun onDisk(): List<String> =
        dir.list { _, n -> n.startsWith("p_") && n.endsWith(".jpg") }?.toList() ?: emptyList()

    private fun order(): List<String> =
        PageOrder.resolve(manifest.takeIf { it.exists() }?.readText(), onDisk())

    private fun writeImage(bmp: Bitmap, quality: Int): File {
        val file = nextFile()
        val tmp = File(dir, file.name + ".tmp")
        FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("无法保存页面")
        }

        writeThumb(bmp, thumbFor(file))
        // 编号可能复用已删除页的文件名，新页不能继承旧页的状态和分组
        clearRecords(listOf(file.name))
        return file
    }

    /** 下一个可用的页面文件名。备份文件仍可能被撤销恢复，编号不能与它们重复。 */
    private fun nextFile(): File {
        val backups = dir.list { _, n -> n.startsWith(BAK + "p_") }?.map { it.removePrefix(BAK) } ?: emptyList()
        return File(dir, String.format(Locale.US, "p_%05d.jpg", PageOrder.nextNumber(onDisk() + backups)))
    }

    private fun writeThumb(bmp: Bitmap, target: File) {
        val tw = 160
        val th = max(1, bmp.height * tw / max(1, bmp.width))
        val thumb = Bitmap.createScaledBitmap(bmp, tw, th, true)
        try {
            FileOutputStream(target).use { thumb.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        } finally {
            if (thumb !== bmp) thumb.recycle()
        }
    }

    private fun isCurrent(job: CaptureQueue.Job): Boolean = CaptureQueue.isCurrent(jobs(), order(), job)

    private fun writeJobs(jobs: Map<String, CaptureQueue.Job>) {
        val text = CaptureQueue.serialize(jobs)
        if (text.isEmpty()) {
            queueFile.delete()
            return
        }
        val tmp = File(dir, "queue.txt.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(queueFile)) {
            queueFile.delete()
            if (!tmp.renameTo(queueFile)) error("无法保存处理队列")
        }
    }

    private fun clearRecords(names: List<String>) {
        val q = jobs()
        if (names.any { it in q }) writeJobs(CaptureQueue.remove(q, names))
        var m = marks()
        if (names.any { it in m }) {
            for (n in names) m = PageMarks.set(m, n, null)
            writeMarks(m)
        }
        val g = groups()
        if (names.any { it in g }) writeGroups(CaptureGroups.remove(g, names))
        val c = corrections()
        if (names.any { it in c }) writeCorrections(c.filterKeys { it !in names })
    }

    private fun writeGroups(groups: Map<String, CaptureGroups.Entry>) {
        val text = CaptureGroups.serialize(groups)
        if (text.isEmpty()) {
            groupFile.delete()
            return
        }
        val tmp = File(dir, "groups.txt.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(groupFile)) {
            groupFile.delete()
            if (!tmp.renameTo(groupFile)) error("无法保存拍摄分组")
        }
    }

    private fun writeMarks(marks: Map<String, PageMarks.Mark>) {
        val text = PageMarks.serialize(marks)
        if (text.isEmpty()) {
            statusFile.delete()
            return
        }
        val tmp = File(dir, "status.txt.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(statusFile)) {
            statusFile.delete()
            if (!tmp.renameTo(statusFile)) error("无法保存页面状态")
        }
    }

    /** 先写临时文件再改名，避免写到一半断电留下残缺清单。 */
    private fun writeOrder(order: List<String>) {
        val tmp = File(dir, "order.txt.tmp")
        tmp.writeText(PageOrder.serialize(order))
        if (!tmp.renameTo(manifest)) {
            manifest.delete()
            if (!tmp.renameTo(manifest)) error("无法保存页序")
        }
    }

    private fun deleteFiles(page: File) {
        page.delete()
        thumbFor(page).delete()
    }

    private companion object {
        const val BAK = "bak_"
        /** 后台处理暂存的成品（及处理完成时暂放的占位页），不以 p_ 开头，不会混进页序。 */
        const val STAGE = "stage_"
    }
}
