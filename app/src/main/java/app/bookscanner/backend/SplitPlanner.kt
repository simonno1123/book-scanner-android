package app.bookscanner.backend

/** Pixel bounds of an upright page. Right and bottom are exclusive. */
data class PageRegion(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Pure geometry. Camera rotation and preview transforms belong to the caller. */
object SplitPlanner {
    fun plan(width: Int, height: Int, splitAt: Float?, rightFirst: Boolean): List<PageRegion> {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        if (splitAt == null) return listOf(PageRegion(0, 0, width, height))

        require(width >= 2) { "A spread needs at least two columns" }
        require(splitAt > 0f && splitAt < 1f) { "Split must be inside the image" }

        // Preserve integer division for odd widths and use one shared seam.
        val seam = if (splitAt == 0.5f) width / 2
            else (width * splitAt).toInt().coerceIn(1, width - 1)
        val left = PageRegion(0, 0, seam, height)
        val right = PageRegion(seam, 0, width, height)
        return if (rightFirst) listOf(right, left) else listOf(left, right)
    }
}
