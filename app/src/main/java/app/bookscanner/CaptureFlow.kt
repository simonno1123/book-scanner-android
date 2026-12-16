package app.bookscanner

import app.bookscanner.processing.CaptureKey
import app.bookscanner.processing.CaptureResults
import app.bookscanner.processing.CaptureSnapshot
import app.bookscanner.processing.PageOutcome

/**
 * 一次拍摄（或重新处理）的结果归并（纯逻辑，便于单元测试）。
 *
 * 处理在后台队列中进行（C-06，见 [ProcessingQueue]），这里只负责按 BE-02 的
 * [CaptureResults] 规则得出每个逻辑页的最终状态：
 *  - 处理器抛错：本组所有逻辑页为 failed，原图另存为一页供重新处理或重拍；
 *  - 双页只输出了一页：缺的那页 failed，已保存的那页随之转为 review。
 */
object CaptureFlow {

    /** 逻辑页 ID 按处理器输出顺序编号：`<captureId>#1`、`<captureId>#2`。 */
    fun key(captureId: String, spread: Boolean, revision: Long = 0): CaptureKey =
        CaptureKey(captureId, revision, "$captureId#1", if (spread) "$captureId#2" else null)

    /**
     * @param outputs 处理器实际输出并已保存的页数（不得为 0：空列表表示跳过，不走这里）
     * @param error 处理器异常信息；非 null 表示处理失败
     */
    fun settle(
        key: CaptureKey, outputs: Int, error: String?,
        quality: List<PageOutcome> = emptyList()
    ): CaptureSnapshot {
        val results = CaptureResults(key)
        var snap = checkNotNull(results.start(key)) { "拍摄组状态异常" }
        key.pageIds.forEachIndexed { i, id ->
            val outcome = when {
                error != null -> PageOutcome.Failed("处理失败：$error")
                i < outputs -> quality.getOrNull(i) ?: PageOutcome.Ready
                else -> PageOutcome.Failed("处理器少输出了一页，请重拍")
            }
            snap = results.finish(key, id, outcome) ?: snap
        }
        return snap
    }
}
