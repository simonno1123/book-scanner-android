package app.bookscanner

import app.bookscanner.ExportCheck.PageInfo
import app.bookscanner.ExportCheck.Problem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportCheckTest {

    private val good = PageInfo(true, 1000, 1200, 1600)

    @Test fun allGoodHasNoProblems() {
        assertTrue(ExportCheck.problems(listOf(good, good)).isEmpty())
    }

    @Test fun detectsMissingEmptyAndUnreadable() {
        val result = ExportCheck.problems(
            listOf(good, PageInfo(false, 0, 0, 0), PageInfo(true, 0, 0, 0), PageInfo(true, 500, 0, 0), good)
        )
        assertEquals(
            listOf(Problem(1, "文件丢失"), Problem(2, "文件为空"), Problem(3, "图片无法读取")),
            result
        )
    }

    @Test fun failedProcessingIsReportedSoRawPhotoIsNotExportedSilently() {
        val result = ExportCheck.problems(listOf(good, good.copy(failed = true)))
        assertEquals(listOf(Problem(1, "处理失败，尚未分割")), result)
        // 文件本身有问题时，先报文件问题
        assertEquals("文件丢失", ExportCheck.problems(listOf(PageInfo(false, 0, 0, 0, failed = true)))[0].reason)
    }

    @Test fun pendingPagesAreReportedBeforeExport() {
        val result = ExportCheck.problems(listOf(good.copy(pending = true), good, good.copy(failed = true)))
        assertEquals(listOf(Problem(0, "仍在处理中，请稍候"), Problem(2, "处理失败，尚未分割")), result)
    }

    @Test fun describeUsesOneBasedPageNumbersAndTruncates() {
        val ps = (0 until 10).map { Problem(it, "文件丢失") }
        assertEquals("第 1 页（文件丢失）、第 2 页（文件丢失）", ExportCheck.describe(ps.take(2)))
        assertTrue(ExportCheck.describe(ps, limit = 3).endsWith("等 10 页"))
    }
}
