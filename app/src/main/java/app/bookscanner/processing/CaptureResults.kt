package app.bookscanner.processing

/** Logical page IDs follow processor output order, independent of later reordering. */
data class CaptureKey(
    val captureId: String,
    val revision: Long,
    val firstPageId: String,
    val secondPageId: String? = null
) {
    init {
        require(captureId.isNotBlank() && revision >= 0)
        require(firstPageId.isNotBlank())
        require(secondPageId == null || (secondPageId.isNotBlank() && secondPageId != firstPageId))
    }

    val pageIds: List<String> get() = listOfNotNull(firstPageId, secondPageId)
}

enum class PageStatus { QUEUED, PROCESSING, READY, REVIEW, FAILED }
enum class PageAction { CHECK, RETRY, RETAKE }

sealed class PageOutcome {
    object Ready : PageOutcome()
    data class Review(val reason: String) : PageOutcome() {
        init { require(reason.isNotBlank()) }
    }
    data class Failed(val reason: String) : PageOutcome() {
        init { require(reason.isNotBlank()) }
    }
}

data class PageResult(val pageId: String, val status: PageStatus, val reason: String? = null) {
    val actions: List<PageAction> get() = when (status) {
        PageStatus.REVIEW -> listOf(PageAction.CHECK, PageAction.RETAKE)
        PageStatus.FAILED -> listOf(PageAction.RETRY, PageAction.RETAKE)
        else -> emptyList()
    }
}

data class CaptureSnapshot(val key: CaptureKey, val pages: List<PageResult>) {
    val needsReview: Boolean get() = pages.any {
        it.status == PageStatus.FAILED || it.status == PageStatus.REVIEW
    }
    val allReady: Boolean get() = pages.isNotEmpty() && pages.all { it.status == PageStatus.READY }
}

/**
 * One instance per logical group. Mutations return a detached snapshot or null
 * for a rejected callback. The store must also check the version at file commit.
 */
class CaptureResults(initial: CaptureKey) {
    private var current = initial
    private var pages = queued(initial)

    private fun queued(key: CaptureKey) = key.pageIds.map { PageResult(it, PageStatus.QUEUED) }

    @Synchronized
    fun snapshot() = CaptureSnapshot(current, pages.toList())

    @Synchronized
    fun replace(key: CaptureKey): CaptureSnapshot? {
        if (key.revision <= current.revision || key.pageIds != current.pageIds) return null
        current = key
        pages = queued(key)
        return snapshot()
    }

    @Synchronized
    fun start(key: CaptureKey): CaptureSnapshot? {
        if (key != current || pages.any { it.status != PageStatus.QUEUED }) return null
        pages = pages.map { it.copy(status = PageStatus.PROCESSING) }
        return snapshot()
    }

    @Synchronized
    fun finish(key: CaptureKey, pageId: String, outcome: PageOutcome): CaptureSnapshot? {
        if (key != current) return null
        val page = pages.find { it.pageId == pageId } ?: return null
        if (page.status != PageStatus.PROCESSING) return null

        val result = when (outcome) {
            PageOutcome.Ready -> PageResult(pageId, PageStatus.READY)
            is PageOutcome.Review -> PageResult(pageId, PageStatus.REVIEW, outcome.reason)
            is PageOutcome.Failed -> PageResult(pageId, PageStatus.FAILED, outcome.reason)
        }
        val updated = pages.map { if (it.pageId == pageId) result else it }
        // Handle either completion order. Never overwrite a page's own diagnostic.
        pages = if (updated.any { it.status == PageStatus.FAILED }) {
            updated.map {
                if (it.status == PageStatus.READY) {
                    it.copy(status = PageStatus.REVIEW, reason = "同组另一页处理失败，请复核双页")
                } else it
            }
        } else updated
        return snapshot()
    }
}
