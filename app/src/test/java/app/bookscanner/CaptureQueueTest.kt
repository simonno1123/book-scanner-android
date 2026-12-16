package app.bookscanner

import app.bookscanner.CaptureQueue.Job
import app.bookscanner.PageMarks.Mark
import app.bookscanner.processing.PageStatus
import app.bookscanner.processing.ProcessOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureQueueTest {

    private val spread = ProcessOptions(splitSpread = true, rightFirst = true, maxEdge = 2400, splitAt = 0.4375f)
    private val single = ProcessOptions(splitSpread = false, rightFirst = false, maxEdge = 0)

    @Test fun roundTripKeepsOptionsRevisionAndReplacedPages() {
        val jobs = listOf(
            Job("p_00003.jpg", "c1", 0, spread, replaced = listOf("p_00001.jpg", "p_00002.jpg")),
            Job("p_00004.jpg", "c2", 7, single, reprocess = true)
        ).associateBy { it.file }
        val parsed = CaptureQueue.parse(CaptureQueue.serialize(jobs))
        assertEquals(jobs, parsed)
        assertEquals(listOf("p_00003.jpg", "p_00004.jpg"), parsed.keys.toList())
    }

    @Test fun keyFollowsSpreadSetting() {
        assertEquals(listOf("c1#1", "c1#2"), Job("p_1.jpg", "c1", 2, spread).key.pageIds)
        assertEquals(2L, Job("p_1.jpg", "c1", 2, spread).key.revision)
        assertEquals(listOf("c1#1"), Job("p_1.jpg", "c1", 0, single).key.pageIds)
    }

    @Test fun parseSkipsBrokenLinesAndFallsBackToCenterSplit() {
        val text = "p_1.jpg\tc\t0\t1\t0\t0\tNaN\t0\t\n" +   // 比例无效 → 0.5
            "p_2.jpg\tc\t-1\t1\t0\t0\t0.5\t0\t\n" +          // 版本无效
            "p_3.jpg\t\t0\t1\t0\t0\t0.5\t0\t\n" +            // 缺 captureId
            "p_4.jpg\tc\t0\t1\n" +                           // 字段不全
            "\n"
        val parsed = CaptureQueue.parse(text)
        assertEquals(listOf("p_1.jpg"), parsed.keys.toList())
        assertEquals(0.5f, parsed.getValue("p_1.jpg").options.splitAt)
        assertTrue(parsed.getValue("p_1.jpg").replaced.isEmpty())
        assertTrue(CaptureQueue.parse(null).isEmpty())
    }

    @Test fun putReplacesOlderJobForSamePlaceholder() {
        val old = Job("p_1.jpg", "c", 0, spread)
        val newer = old.copy(revision = 1)
        val jobs = CaptureQueue.put(CaptureQueue.put(emptyMap(), old), newer)
        assertEquals(mapOf("p_1.jpg" to newer), jobs)
        assertTrue(CaptureQueue.remove(jobs, listOf("p_1.jpg")).isEmpty())
    }

    @Test fun staleJobsAreRejectedAtCommit() {
        val job = Job("p_1.jpg", "c", 0, spread)
        val jobs = mapOf(job.file to job)
        assertTrue(CaptureQueue.isCurrent(jobs, listOf("p_0.jpg", "p_1.jpg"), job))
        // 占位页被撤销或删除
        assertFalse(CaptureQueue.isCurrent(jobs, listOf("p_0.jpg"), job))
        // 任务已被移除
        assertFalse(CaptureQueue.isCurrent(emptyMap(), listOf("p_1.jpg"), job))
        // 重启恢复或重新处理后版本更高，旧任务的结果不得写回
        val requeued = job.copy(revision = 1)
        assertFalse(CaptureQueue.isCurrent(mapOf(job.file to requeued), listOf("p_1.jpg"), job))
        assertTrue(CaptureQueue.isCurrent(mapOf(job.file to requeued), listOf("p_1.jpg"), requeued))
    }

    @Test fun recoverRequeuesLivePlaceholdersWithHigherRevision() {
        val live = Job("p_2.jpg", "a", 3, spread)
        val gone = Job("p_9.jpg", "b", 0, single)
        val out = CaptureQueue.recover(mapOf(live.file to live, gone.file to gone), listOf("p_1.jpg", "p_2.jpg"))
        assertEquals(listOf(live.copy(revision = 4)), out)
        assertFalse(CaptureQueue.isCurrent(out.associateBy { it.file }, listOf("p_2.jpg"), live))
    }

    @Test fun orphanedFindsStuckPagesWithoutJob() {
        val marks = mapOf(
            "p_1.jpg" to Mark(PageStatus.PROCESSING, null),
            "p_2.jpg" to Mark(PageStatus.QUEUED, null),
            "p_3.jpg" to Mark(PageStatus.FAILED, "x"),
            "p_4.jpg" to Mark(PageStatus.REVIEW, "y")
        )
        val jobs = listOf(Job("p_2.jpg", "c", 1, single))
        assertEquals(listOf("p_1.jpg"), CaptureQueue.orphaned(marks, jobs))
    }

    @Test fun queuedAndProcessingMarksPersistButAreNotReviewItems() {
        val marks = PageMarks.parse(
            PageMarks.serialize(
                mapOf("p_1.jpg" to Mark(PageStatus.QUEUED, null), "p_2.jpg" to Mark(PageStatus.PROCESSING, null))
            )
        )
        assertEquals(PageStatus.QUEUED, marks.getValue("p_1.jpg").status)
        assertEquals(PageStatus.PROCESSING, marks.getValue("p_2.jpg").status)
        assertTrue(PageMarks.reviewItems(listOf("p_1.jpg", "p_2.jpg"), marks).isEmpty())
    }

    @Test fun commitOrderReplacesPlaceholderInPlace() {
        // 占位页处理完成后，成品按输出顺序原位替换（与 PageStore.commit 使用的规则一致）
        val order = listOf("p_1.jpg", "p_5.jpg", "p_2.jpg")
        assertEquals(
            listOf("p_1.jpg", "p_6.jpg", "p_7.jpg", "p_2.jpg"),
            PageOrder.replaceGroup(order, listOf("p_5.jpg"), listOf("p_6.jpg", "p_7.jpg"))
        )
        // 编号复用占位页的文件名时也不重复
        assertEquals(
            listOf("p_1.jpg", "p_5.jpg", "p_6.jpg", "p_2.jpg"),
            PageOrder.replaceGroup(order, listOf("p_5.jpg"), listOf("p_5.jpg", "p_6.jpg"))
        )
    }
}
