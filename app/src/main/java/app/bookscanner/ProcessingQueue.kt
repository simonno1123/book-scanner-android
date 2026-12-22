package app.bookscanner

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.bookscanner.processing.OriginalCorrection
import app.bookscanner.processing.ScanMode
import app.bookscanner.processing.DefaultPageProcessor
import app.bookscanner.processing.PageImaging
import app.bookscanner.processing.PageOutcome
import app.bookscanner.processing.outcome
import app.bookscanner.processing.PageProcessor
import app.bookscanner.processing.PageProcessors
import app.bookscanner.processing.PageStatus
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executors

/**
 * 后台处理队列（C-06）：拍照回调只保存原图并登记任务，处理在这里串行进行，
 * 拍摄不必等处理完成。进程内只有一个实例，界面重建（如旋转屏幕）时任务继续执行。
 *
 * 每个任务：复核仍有效 → 标为 processing → 解码占位页原图 → [PageProcessor.process]
 * → 成品先暂存 → 提交时再复核 key（过期则丢弃暂存文件）→ 写入页序和每页状态。
 * 处理器抛错时保留原图并标为失败；返回空列表按跳过处理。
 */
object ProcessingQueue {

    data class Result(
        val store: PageStore,
        val job: CaptureQueue.Job,
        /** 提交后的成品页（stale、失败或跳过时为空）。 */
        val files: List<File> = emptyList(),
        /** 被标为待复核或失败的页数。 */
        val flagged: Int = 0,
        /** 处理失败的原因；非 null 时原图已保留为失败页。 */
        val error: String? = null,
        /** 处理器判定不保存这张。 */
        val skipped: Boolean = false,
        /** 任务已过期（被撤销、删除或重新排队），结果已丢弃。 */
        val stale: Boolean = false
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "page-processing").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val processor: PageProcessor by lazy { PageProcessors.create() }
    private val recovered: MutableSet<PageStore> = Collections.newSetFromMap(IdentityHashMap<PageStore, Boolean>())

    /** 界面监听处理结果（在后台线程回调，界面需自行切回主线程）。 */
    @Volatile
    var listener: ((Result) -> Unit)? = null

    fun submit(store: PageStore, job: CaptureQueue.Job) {
        executor.execute {
            val result = run(store, job)
            listener?.invoke(result)
        }
    }

    /** 每本书在本进程内只恢复一次：上次退出时未完成的任务用更高版本重新排队。返回重新排队的页数。 */
    fun recover(store: PageStore): Int {
        synchronized(recovered) {
            if (!recovered.add(store)) return 0
        }
        val jobs = store.recover()
        jobs.forEach { submit(store, it) }
        return jobs.size
    }

    private fun run(store: PageStore, job: CaptureQueue.Job): Result {
        try {
            if (!store.startJob(job)) return Result(store, job, stale = true)
            val decoded = try {
                BitmapFactory.decodeFile(store.file(job.file).absolutePath)
            } catch (t: Throwable) {
                null // 包括内存不足
            }
            val src = decoded ?: return fail(store, job, "无法读取原图")

            // Keep each warning attached to its logical page, including right-first spreads.
            val quality = mutableListOf<PageOutcome>()
            var used = job.options
            val outputs = try {
                val active = processor
                if (active is DefaultPageProcessor) {
                    val scan = active.resolve(src, job.options)
                    used = scan.options
                    scan.pages.map {
                        quality += it.quality
                        it.bitmap
                    }
                } else active.process(src, job.options)
            } catch (t: Throwable) {
                src.recycle()
                return fail(store, job, t.message ?: t.javaClass.simpleName)
            }
            if (outputs.isEmpty()) {
                src.recycle()
                val current = store.skipJob(job)
                return Result(store, job, skipped = current, stale = !current)
            }

            val staged = mutableListOf<PageStore.Staged>()
            try {
                for ((index, bmp) in outputs.withIndex()) {
                    staged += store.stage(bmp)
                    if (index < quality.size) continue
                    // A diagnostic failure must not discard a successfully staged page.
                    quality += try {
                        PageImaging.inspect(bmp).outcome()
                    } catch (_: Exception) {
                        PageOutcome.Review("质量检测未完成，请人工复核")
                    } catch (_: OutOfMemoryError) {
                        PageOutcome.Review("内存不足，未检测画质，请人工复核")
                    }
                }
            } catch (t: Throwable) {
                staged.forEach { store.discard(it) }
                throw t
            } finally {
                outputs.forEach { if (it !== src) it.recycle() }
                src.recycle()
            }

            val snapshot = CaptureFlow.settle(job.key, staged.size, null, quality)
            val files = store.commit(job, staged, snapshot, used) ?: return Result(store, job, stale = true)
            val flagged = snapshot.pages.count {
                it.status == PageStatus.REVIEW || it.status == PageStatus.FAILED
            }
            return Result(store, job, files = files, flagged = flagged)
        } catch (t: Throwable) {
            return fail(store, job, "保存失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    // ------------------------------------------------------------ 拍后换风格（C-10）

    /** 一个换风格单位的结果：files 为空表示未替换（原因见 error），olds 为被替换（已备份）的页。 */
    data class RestyleResult(
        val store: PageStore,
        val target: Restyle.Target,
        val olds: List<File>,
        val files: List<File>,
        val error: String? = null
    )

    /**
     * 在处理线程上逐个单位换风格（与拍摄处理共用同一串行线程，不会同时占用两份大图内存）。
     * onEach、onDone 在处理线程回调；onDone 在全部单位之后调用。
     */
    fun restyle(
        store: PageStore,
        targets: List<Restyle.Target>,
        mode: ScanMode,
        onEach: (RestyleResult) -> Unit,
        onDone: () -> Unit
    ) {
        for (t in targets) executor.execute { onEach(runRestyle(store, t, mode)) }
        executor.execute { onDone() }
    }

    private fun runRestyle(store: PageStore, target: Restyle.Target, mode: ScanMode): RestyleResult {
        val olds = target.pages.map { store.file(it) }
        fun none(why: String) = RestyleResult(store, target, olds, emptyList(), why)
        val outputs = mutableListOf<Bitmap>()
        val staged = mutableListOf<PageStore.Staged>()
        try {
            val stillValid: () -> Boolean
            if (target.corrected) {
                // 已校正页：按保存的确认边界从原图重新渲染（BE-06），不再自动裁边
                val saved = OriginalCorrection.openSaved(store, olds[0], target.expected[0]) { it.frame }
                    ?: return none("缺少原图或校正边界")
                val rt = Runtime.getRuntime()
                val budget = PageCorrections.budget(rt.maxMemory(), rt.totalMemory() - rt.freeMemory())
                val out = saved.render(mode, budget) ?: return none("内存不足或页面已变化")
                val (w, h) = PageCorrections.scaledSize(out.width, out.height, saved.maxEdge)
                outputs += if (w != out.width || h != out.height) {
                    Bitmap.createScaledBitmap(out, w, h, true).also { out.recycle() }
                } else out
                stillValid = { saved.isCurrent() }
            } else {
                // 未校正页：用原图按原参数、新风格整组重新处理；自动裁边对同一原图结果确定
                val original = store.originalOf(olds[0])?.takeIf { it.derived } ?: return none("没有可用原图")
                val src = BitmapFactory.decodeFile(original.file.absolutePath) ?: return none("无法读取原图")
                val all = try {
                    processor.process(src, original.options.copy(scanMode = mode))
                } catch (t: Throwable) {
                    src.recycle()
                    return none("处理失败：" + (t.message ?: t.javaClass.simpleName))
                }
                val picked = target.expected.map { all.getOrNull(it.slot - 1) }
                all.forEach { b -> if (b !== src && picked.none { it === b }) b.recycle() }
                if (picked.none { it === src }) src.recycle()
                if (picked.any { it == null }) {
                    picked.forEach { b -> b?.recycle() }
                    return none("处理结果页数与原拍摄不一致")
                }
                picked.forEach { outputs += it!! }
                stillValid = { store.originalOf(olds[0]) == original }
            }
            for (bmp in outputs) staged += store.stage(bmp)
            val files = store.commitRestyle(target, staged.toList(), mode, stillValid)
            staged.clear() // 已提交或已由提交方丢弃
            return if (files == null) none("页面在处理期间已变化") else RestyleResult(store, target, olds, files)
        } catch (_: OutOfMemoryError) {
            return none("内存不足")
        } catch (t: Throwable) {
            return none(t.message ?: t.javaClass.simpleName)
        } finally {
            staged.forEach { store.discard(it) }
            outputs.forEach { it.recycle() }
        }
    }

    private fun fail(store: PageStore, job: CaptureQueue.Job, error: String): Result {
        val current = try {
            store.failJob(job, error)
        } catch (t: Throwable) {
            false
        }
        return if (current) Result(store, job, flagged = 1, error = error) else Result(store, job, stale = true)
    }
}
