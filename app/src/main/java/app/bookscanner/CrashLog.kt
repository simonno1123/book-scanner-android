package app.bookscanner

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本机崩溃记录（离线，不上传）：App 意外退出时把出错位置写进 filesDir/crash/，
 * 下次打开时提示用户导出，交给开发者排查。只记录技术信息（出错的代码位置、机型、内存），
 * 不记录页面内容、书名或文件名以外的任何资料。
 */
object CrashLog {

    private const val DIR = "crash"
    private const val KEEP = 20
    @Volatile private var installed = false

    /** device：机型、系统版本、App 版本等一行说明。 */
    fun install(filesDir: File, device: String) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val rt = Runtime.getRuntime()
                write(filesDir, format(Date(), thread.name, device, rt.maxMemory(), rt.totalMemory() - rt.freeMemory(), error))
            } catch (_: Throwable) {
                // 记录失败也不能影响系统原有的崩溃处理
            }
            previous?.uncaughtException(thread, error)
        }
    }

    fun format(time: Date, thread: String, device: String, maxHeap: Long, usedHeap: Long, error: Throwable): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        return buildString {
            append("时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(time)).append('\n')
            append("线程：").append(thread).append('\n')
            append("设备：").append(device).append('\n')
            append("内存：已用 ").append(usedHeap / MB).append(" MB / 上限 ").append(maxHeap / MB).append(" MB\n")
            append(trace)
        }
    }

    fun write(filesDir: File, text: String) {
        val dir = File(filesDir, DIR).apply { mkdirs() }
        File(dir, "crash_${System.currentTimeMillis()}.txt").writeText(text)
        prune(dir.listFiles()?.toList() ?: emptyList(), KEEP).forEach { it.delete() }
    }

    /** 只保留最近 keep 份（按文件名中的时间），返回应删除的旧记录。 */
    fun prune(files: List<File>, keep: Int): List<File> =
        files.filter { it.name.startsWith("crash_") }.sortedByDescending { it.name.timeKey() }.drop(keep)

    fun logs(filesDir: File): List<File> =
        File(filesDir, DIR).listFiles { f -> f.name.startsWith("crash_") }
            ?.sortedByDescending { it.name.timeKey() } ?: emptyList()

    /** 比 since（毫秒）更新的记录数，用于启动时提示。 */
    fun newerThan(files: List<File>, since: Long): Int = files.count { it.name.timeKey() > since }

    /** 导出给开发者的诊断文本：环境说明在前，崩溃记录按时间倒序。 */
    fun report(header: String, logs: List<File>): String = buildString {
        append(header).append("\n\n")
        if (logs.isEmpty()) append("没有崩溃记录。\n")
        logs.forEachIndexed { i, f ->
            append("===== 崩溃记录 ").append(i + 1).append(" =====\n")
            append(runCatching { f.readText() }.getOrDefault("（无法读取）")).append('\n')
        }
    }

    private fun String.timeKey(): Long = removePrefix("crash_").removeSuffix(".txt").toLongOrNull() ?: 0L

    private const val MB = 1024L * 1024
}
