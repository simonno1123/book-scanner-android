package app.bookscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Date

class CrashLogTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun formatIncludesWhereItFailedAndMemory() {
        val text = CrashLog.format(Date(0), "main", "Pixel 8 / Android 15 / 1.1.131", 512L shl 20, 300L shl 20,
            IllegalStateException("boom"))
        assertTrue(text.contains("线程：main"))
        assertTrue(text.contains("已用 300 MB / 上限 512 MB"))
        assertTrue(text.contains("IllegalStateException: boom"))
        assertTrue(text.contains("CrashLogTest"))
    }

    @Test fun writeKeepsOnlyRecentLogsNewestFirst() {
        val dir = tmp.root
        val crash = java.io.File(dir, "crash").apply { mkdirs() }
        for (t in 1..25) java.io.File(crash, "crash_$t.txt").writeText("x$t")
        CrashLog.write(dir, "latest")
        val logs = CrashLog.logs(dir)
        assertEquals(20, logs.size)
        assertEquals("latest", logs.first().readText())
        assertEquals(1, CrashLog.newerThan(logs, 1000L))
    }

    @Test fun reportSaysWhenThereAreNoLogs() {
        assertTrue(CrashLog.report("BookScanner 1.1.131", emptyList()).contains("没有崩溃记录"))
    }
}
