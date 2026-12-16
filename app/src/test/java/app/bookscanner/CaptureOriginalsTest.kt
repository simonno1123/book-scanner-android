package app.bookscanner

import app.bookscanner.CaptureOriginals.Record
import app.bookscanner.CaptureQueue.Job
import app.bookscanner.processing.ProcessOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureOriginalsTest {

    private val spreadRight = ProcessOptions(splitSpread = true, rightFirst = true, maxEdge = 2400, splitAt = 0.4375f)
    private val spreadLeft = ProcessOptions(splitSpread = true, rightFirst = false, maxEdge = 0, splitAt = 0.6f)
    private val single = ProcessOptions(splitSpread = false, rightFirst = false, maxEdge = 1600)

    private fun recordsOf(vararg r: Record): Map<String, Record> =
        r.fold(emptyMap<String, Record>()) { acc, x -> CaptureOriginals.put(acc, x) }

    @Test fun fileNameIsSafeAndStable() {
        val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
        assertEquals("o_$id.jpg", CaptureOriginals.fileName(id))
        assertEquals("o_a_b_c.jpg", CaptureOriginals.fileName("a/b\tc"))
        assertFalse(CaptureOriginals.fileName(id).startsWith("p_"))   // 不会混进页序
    }

    @Test fun roundTripKeepsSplitParametersAndPageOrder() {
        val records = recordsOf(
            Record("c1", 0, "o_c1.jpg", spreadRight, derived = true),
            Record("c2", 3, "o_c2.jpg", spreadLeft, derived = false),
            Record("c3", 1, "o_c3.jpg", single, derived = true)
        )
        val parsed = CaptureOriginals.parse(CaptureOriginals.serialize(records))
        assertEquals(records, parsed)
        val c1 = CaptureOriginals.find(parsed, "c1", 0)!!
        assertTrue(c1.options.rightFirst)            // 右页优先：逻辑页 1 是右页
        assertEquals(0.4375f, c1.options.splitAt, 0f)
        assertFalse(CaptureOriginals.find(parsed, "c2", 3)!!.options.rightFirst)
    }

    @Test fun parseSkipsBrokenLinesAndFallsBackToCenterSplit() {
        val text = "c1\t0\to_c1.jpg\t1\t0\t0\tNaN\t1\n" +   // 比例无效 → 0.5
            "c2\t-1\to_c2.jpg\t1\t0\t0\t0.5\t1\n" +          // 版本无效
            "c3\t0\t\t1\t0\t0\t0.5\t1\n" +                   // 缺文件名
            "c4\t0\to_c4.jpg\t1\n" +                         // 字段不全
            "\n"
        val parsed = CaptureOriginals.parse(text)
        assertEquals(1, parsed.size)
        assertEquals(0.5f, CaptureOriginals.find(parsed, "c1", 0)!!.options.splitAt, 0f)
        assertTrue(CaptureOriginals.parse(null).isEmpty())
    }

    @Test fun captureRecordUsesJobOptionsAndRevision() {
        val job = Job("p_00003.jpg", "c1", 0, spreadRight)
        val ok = CaptureOriginals.forCapture(job, "o_c1.jpg", processed = true)
        assertEquals(Record("c1", 0, "o_c1.jpg", spreadRight, true), ok)
        val failed = CaptureOriginals.forCapture(job, "o_c1.jpg", processed = false)
        assertFalse(failed.derived)                  // 失败：页本身就是原图
    }

    @Test fun reprocessKeepsTheSameOriginalAndItsSplitParameters() {
        val base = Record("c1", 0, "o_c1.jpg", spreadRight, derived = true)
        val records = recordsOf(base)
        // 对已分割的一页重新处理，用的是当前设置（单页），但还原参数仍是原来的分割参数
        val job = Job("p_00004.jpg", "c1", 1, single, reprocess = true)
        val carried = CaptureOriginals.forReprocess(records, job, processed = true)!!
        assertEquals(Record("c1", 1, "o_c1.jpg", spreadRight, true), carried)
        val after = CaptureOriginals.put(records, carried)
        assertEquals(base, CaptureOriginals.find(after, "c1", 0))       // 旧版本记录不被覆盖
        assertEquals(CaptureOriginals.fileOf(after, "c1"), "o_c1.jpg")
    }

    @Test fun reprocessOfFailedOriginalRecordsNewParameters() {
        val records = recordsOf(Record("c1", 0, "o_c1.jpg", spreadRight, derived = false))
        val job = Job("p_00002.jpg", "c1", 1, spreadLeft, reprocess = true)
        assertEquals(
            Record("c1", 1, "o_c1.jpg", spreadLeft, true),
            CaptureOriginals.forReprocess(records, job, processed = true)
        )
        // 再次失败或被跳过：沿用上一版本，仍标为未分割
        assertEquals(
            Record("c1", 1, "o_c1.jpg", spreadRight, false),
            CaptureOriginals.forReprocess(records, job, processed = false)
        )
    }

    @Test fun reprocessUsesLatestEarlierRevision() {
        val records = recordsOf(
            Record("c1", 0, "o_c1.jpg", spreadRight, derived = false),
            Record("c1", 2, "o_c1.jpg", spreadLeft, derived = true)
        )
        val job = Job("p_1.jpg", "c1", 3, single, reprocess = true)
        assertEquals(spreadLeft, CaptureOriginals.forReprocess(records, job, processed = true)!!.options)
    }

    @Test fun oldPagesWithoutOriginalReturnNull() {
        val job = Job("p_00001.jpg", "new-uuid", 0, single, reprocess = true)
        assertNull(CaptureOriginals.forReprocess(emptyMap(), job, processed = true))
        assertNull(CaptureOriginals.find(emptyMap(), "c1", 0))
        assertNull(CaptureOriginals.fileOf(emptyMap(), "c1"))
    }

    @Test fun restartRecoveryRecordsTheBumpedRevision() {
        val queued = Job("p_00005.jpg", "c1", 0, spreadRight)
        val recovered = CaptureQueue.recover(mapOf(queued.file to queued), listOf("p_00005.jpg")).single()
        val records = recordsOf(CaptureOriginals.forCapture(recovered, "o_c1.jpg", processed = true))
        assertNull(CaptureOriginals.find(records, "c1", 0))             // 中断的旧版本没有提交
        assertEquals(spreadRight, CaptureOriginals.find(records, "c1", 1)!!.options)
    }

    @Test fun staleCaptureLeavesNoRecordAndItsFileIsCleanedUp() {
        val records = recordsOf(Record("c1", 0, "o_c1.jpg", single, derived = true))
        // 过期任务不登记；若留下了没有记录的原图文件（如中途断电），清理时删除
        val onDisk = listOf("o_c1.jpg", "o_stale.jpg", "p_00001.jpg")
        assertEquals(listOf("o_stale.jpg"), CaptureOriginals.unreferenced(records, onDisk))
    }

    @Test fun pruneKeepsOriginalsStillReferencedByPagesOrBackups() {
        // 重拍：c1 的两页改为备份（组键仍在），新拍摄 c2 占位；撤销前 c1 原图必须保留
        val records = recordsOf(
            Record("c1", 0, "o_c1.jpg", spreadRight, derived = true),
            Record("c2", 0, "o_c2.jpg", single, derived = true),
            Record("c3", 0, "o_c3.jpg", single, derived = true)
        )
        val live = CaptureOriginals.prune(records, setOf("c1", "c2"))
        assertEquals(setOf("c1", "c2"), live.values.map { it.captureId }.toSet())
        assertEquals(listOf("o_c3.jpg"), CaptureOriginals.unreferenced(live, listOf("o_c1.jpg", "o_c2.jpg", "o_c3.jpg")))

        // 撤销重拍：c2 的页被删、组键清除 → c2 原图删除，c1 恢复后仍能取回
        val afterUndo = CaptureOriginals.prune(live, setOf("c1"))
        assertEquals("o_c1.jpg", CaptureOriginals.find(afterUndo, "c1", 0)!!.file)
        assertNull(CaptureOriginals.find(afterUndo, "c2", 0))
    }

    @Test fun groupsOfBothSpreadPagesKeepOneSharedOriginal() {
        // 双页拍摄两页共用一份原图；删掉其中一页，另一页仍引用该 captureId
        val key = CaptureFlow.key("c1", spread = true)
        val groups = CaptureGroups.record(emptyMap(), key, mapOf("c1#1" to "p_00001.jpg", "c1#2" to "p_00002.jpg"))
        assertEquals(1, groups.getValue("p_00001.jpg").slot)       // 处理器输出顺序：右页优先时为右页
        assertEquals(2, groups.getValue("p_00002.jpg").slot)
        val afterDelete = CaptureGroups.remove(groups, listOf("p_00001.jpg"))
        val records = recordsOf(Record("c1", 0, "o_c1.jpg", spreadRight, derived = true))
        val live = CaptureOriginals.prune(records, afterDelete.values.map { it.captureId }.toSet())
        assertEquals(records, live)
    }
}
