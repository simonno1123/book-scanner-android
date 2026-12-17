package app.bookscanner

import android.graphics.BitmapFactory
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
            val outputs = try {
                val active = processor
                if (active is DefaultPageProcessor) {
                    active.scan(src, job.options).map {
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
            val files = store.commit(job, staged, snapshot) ?: return Result(store, job, stale = true)
            val flagged = snapshot.pages.count {
                it.status == PageStatus.REVIEW || it.status == PageStatus.FAILED
            }
            return Result(store, job, files = files, flagged = flagged)
        } catch (t: Throwable) {
            return fail(store, job, "保存失败：" + (t.message ?: t.javaClass.simpleName))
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
