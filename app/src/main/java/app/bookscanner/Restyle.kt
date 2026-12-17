package app.bookscanner

import app.bookscanner.processing.ScanMode

/**
 * 拍后换风格（C-10，纯逻辑，便于单元测试）：决定哪些页能换、按什么单位换。
 *
 * - 未手动校正的页从 C-07 原图重新处理，一次处理会同时得到同一拍摄的两页，
 *   所以按拍摄组（同 captureId + revision）整组换，组内两页保持同一版本、仍可整组重拍；
 * - 已手动校正（C-08）的页单独换，用校正记录里保存的边界（BE-06 `OriginalCorrection.openSaved`）；
 * - 排队 / 处理中的页、没有原图的旧页或失败页、旧校正记录缺边界的页跳过并计数；
 * - 已是目标风格的未校正页不重复处理。
 */
object Restyle {

    /** 一次换风格的单位：pages 按组内逻辑页序号排列，expected 为各页提交前须仍保持的组记录。 */
    data class Target(
        val pages: List<String>,
        val expected: List<CaptureGroups.Entry>,
        val corrected: Boolean
    ) {
        init {
            require(pages.isNotEmpty() && pages.size == expected.size)
        }
    }

    enum class Skip { PENDING, NO_ORIGINAL, NO_FRAME, SAME_STYLE }

    data class Plan(val targets: List<Target>, val skipped: Map<Skip, Int>) {
        val pageCount: Int get() = targets.sumOf { it.pages.size }
    }

    /**
     * @param wanted 用户选中的页（单页或整本书），按页序处理
     * @param originalMode 该组记录对应版本的原图当时使用的风格；没有可用原图（旧数据、失败页）时为 null
     */
    fun plan(
        order: List<String>,
        wanted: Collection<String>,
        groups: Map<String, CaptureGroups.Entry>,
        corrections: Map<String, PageCorrections.Record>,
        pending: Set<String>,
        mode: ScanMode,
        originalMode: (CaptureGroups.Entry) -> ScanMode?
    ): Plan {
        val wantedSet = wanted.toSet()
        val handled = HashSet<String>()
        val targets = mutableListOf<Target>()
        val skipped = LinkedHashMap<Skip, Int>()
        fun skip(why: Skip, n: Int = 1) {
            skipped[why] = (skipped[why] ?: 0) + n
        }

        for (name in order) {
            if (name !in wantedSet || !handled.add(name)) continue
            if (name in pending) {
                skip(Skip.PENDING)
                continue
            }
            val entry = groups[name]
            val correction = corrections[name]
            if (correction != null) {
                if (correction.frame == null || entry == null) skip(Skip.NO_FRAME)
                else targets += Target(listOf(name), listOf(entry), corrected = true)
                continue
            }
            if (entry == null) {
                skip(Skip.NO_ORIGINAL)
                continue
            }
            // 同一次拍摄、同一版本、未单独校正的页一起换
            val members = order.filter { n ->
                n !in corrections && groups[n]?.let { it.captureId == entry.captureId && it.revision == entry.revision } == true
            }.sortedBy { groups.getValue(it).slot }
            handled += members
            val counted = members.count { it in wantedSet }
            if (members.any { it in pending }) {
                skip(Skip.PENDING, counted)
                continue
            }
            val current = originalMode(entry)
            when (current) {
                null -> skip(Skip.NO_ORIGINAL, counted)
                mode -> skip(Skip.SAME_STYLE, counted)
                else -> targets += Target(members, members.map { groups.getValue(it) }, corrected = false)
            }
        }
        return Plan(targets, skipped)
    }

    /** 给用户看的跳过说明，例如"2 页正在处理、1 页没有原图"；没有跳过时为空。 */
    fun describe(skipped: Map<Skip, Int>): String =
        skipped.filterValues { it > 0 }.entries.joinToString("、") { (why, n) ->
            when (why) {
                Skip.PENDING -> "$n 页正在处理"
                Skip.NO_ORIGINAL -> "$n 页没有可用原图（旧版拍摄或处理失败页）"
                Skip.NO_FRAME -> "$n 页是旧版校正、缺少边界记录（撤销校正后可换）"
                Skip.SAME_STYLE -> "$n 页已是该风格"
            }
        }

    fun label(mode: ScanMode): String = when (mode) {
        ScanMode.COLOR -> "扫描件"
        ScanMode.GRAY -> "灰度"
        ScanMode.BW -> "黑白"
        ScanMode.ORIGINAL -> "原图"
    }
}
