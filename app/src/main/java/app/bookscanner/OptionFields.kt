package app.bookscanner

import app.bookscanner.processing.ProcessOptions
import app.bookscanner.processing.ScanMode

/**
 * queue.txt、originals.txt 中 BE-05 新增的两列（纯逻辑，便于单元测试）：
 * `扫描效果（original/color/gray/bw）<TAB>自动裁边（0/1）`，追加在原有列之后。
 *
 * 没有这两列的旧记录按"不增强、未自动裁边"解读，因为当时的成品确实是这样处理出来的。
 */
internal object OptionFields {

    fun encode(o: ProcessOptions): List<String> =
        listOf(o.scanMode.name.lowercase(), if (o.autoCrop) "1" else "0")

    /** mode、crop 为对应列的原文；mode 为 null 或空表示旧记录。 */
    fun decode(base: ProcessOptions, mode: String?, crop: String?): ProcessOptions {
        if (mode.isNullOrEmpty()) return base.copy(scanMode = ScanMode.ORIGINAL, autoCrop = false)
        val m = ScanMode.values().find { it.name.lowercase() == mode } ?: ScanMode.ORIGINAL
        return base.copy(scanMode = m, autoCrop = crop == "1")
    }
}
