package app.bookscanner

/**
 * 存储空间判断（纯逻辑，便于单元测试）。
 *
 * 每拍一张最多保存两页（双页拆分）并留存一份原图，按保存分辨率估算大小，留出余量：
 *  - 剩余空间不够拍 [BLOCK_SHOTS] 张：禁止继续拍，避免拍了存不下；
 *  - 不够拍 [WARN_SHOTS] 张：提醒尽快导出或清理。
 */
object StorageGuard {

    enum class Level { OK, LOW, FULL }

    const val WARN_SHOTS = 100
    const val BLOCK_SHOTS = 10
    private const val MIN_RESERVE = 50L * 1024 * 1024 // 始终给系统和导出留 50MB

    /** 按长边像素估计一页 JPEG（质量 90）的大小。0 表示原图，按 4000 像素估。 */
    fun estimatePageBytes(maxEdge: Int): Long {
        val edge = if (maxEdge <= 0) 4000 else maxEdge
        val pixels = edge.toLong() * edge * 3 / 4          // 4:3 画幅
        return pixels * 3 / 10 + 20_000                     // 约 0.3 字节/像素 + 缩略图
    }

    /** 留存的正向原图（C-07）：按 4000 像素、质量 95 估，约 0.45 字节/像素。 */
    fun estimateOriginalBytes(): Long = 4000L * 3000 * 45 / 100

    /** 每拍一张占用的空间：成品页（双页为两页）加一份原图。 */
    fun estimateShotBytes(maxEdge: Int, splitSpread: Boolean): Long =
        estimatePageBytes(maxEdge) * (if (splitSpread) 2 else 1) + estimateOriginalBytes()

    fun level(freeBytes: Long, maxEdge: Int, splitSpread: Boolean): Level {
        val perShot = estimateShotBytes(maxEdge, splitSpread)
        val usable = freeBytes - MIN_RESERVE
        return when {
            usable < perShot * BLOCK_SHOTS -> Level.FULL
            usable < perShot * WARN_SHOTS -> Level.LOW
            else -> Level.OK
        }
    }

    /** 大约还能拍多少张（不小于 0）。 */
    fun shotsLeft(freeBytes: Long, maxEdge: Int, splitSpread: Boolean): Long {
        val perShot = estimateShotBytes(maxEdge, splitSpread)
        return ((freeBytes - MIN_RESERVE) / perShot).coerceAtLeast(0)
    }
}
