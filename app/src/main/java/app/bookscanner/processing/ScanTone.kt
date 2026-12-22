package app.bookscanner.processing

/** Two scanline passes. Estimate local paper white from the upper luminance
 * percentile, then interpolate between tile centres so no tile seams are printed.
 * Input and output may alias: all statistics are collected before the first write.
 */
internal object ScanTone {
    private const val STEP = 32
    private fun tiles(n: Int) = (n - 1) / STEP + 1

    fun scratch(w: Int, h: Int) =
        4L * (w + 256L + tiles(w) * 256L + tiles(w).toLong() * tiles(h))

    fun apply(w: Int, h: Int, mode: ScanMode,
              read: (Int, IntArray) -> Unit, write: (Int, IntArray) -> Unit) {
        require(w > 0 && h > 0 && mode != ScanMode.ORIGINAL)
        val row = IntArray(w)
        val nx = tiles(w)
        val ny = tiles(h)
        val white = IntArray(nx * ny)
        val bins = IntArray(nx * 256)
        for (j in 0 until ny) {
            bins.fill(0)
            val rows = minOf(STEP, h - j * STEP)
            for (y in 0 until rows) {
                read(j * STEP + y, row)
                for (x in row.indices) bins[(x / STEP) * 256 + luma(row[x])]++
            }
            for (i in 0 until nx) {
                var remaining = maxOf(1, minOf(STEP, w - i * STEP) * rows / 5)
                var value = 255
                // Limit the gain on large dark graphics and the desk.
                while (value > 128) {
                    remaining -= bins[i * 256 + value]
                    if (remaining <= 0) break
                    value--
                }
                white[j * nx + i] = value
            }
        }

        for (y in 0 until h) {
            read(y, row)
            val v = (y - STEP / 2).coerceAtLeast(0)
            val a = v / STEP * nx
            val b = minOf(a + nx, (ny - 1) * nx)
            val t = v % STEP
            for (x in row.indices) {
                val u = (x - STEP / 2).coerceAtLeast(0)
                val i = u / STEP
                val k = minOf(i + 1, nx - 1)
                val s = u % STEP
                val left = white[a + i] * (STEP - t) + white[b + i] * t
                val right = white[a + k] * (STEP - t) + white[b + k] * t
                val paper = (left * (STEP - s) + right * s + 512) / 1024
                val rgb = row[x]
                val light = luma(rgb)
                row[x] = when (mode) {
                    ScanMode.BW -> if (light < paper - paper / 10) BLACK else -1
                    ScanMode.GRAY -> BLACK or (tone(light, paper) * 0x010101)
                    ScanMode.COLOR -> color(rgb, paper)
                    ScanMode.ORIGINAL -> rgb
                }
            }
            write(y, row)
        }
    }

    // Keep the brightest channel of coloured ink as the gain limit. Otherwise
    // three independently clipped channels could turn a pale red seal white.
    private fun color(rgb: Int, paper: Int): Int {
        val r = rgb ushr 16 and 255
        val g = rgb ushr 8 and 255
        val b = rgb and 255
        val peak = maxOf(r, g, b)
        val spread = peak - minOf(r, g, b)
        val white = if (spread >= 16) maxOf(paper, peak) else paper
        // 浅色印章、彩笔：不按 92% 提白，颜色不丢
        if (spread >= 24) return BLACK or (tint(r, white) shl 16) or (tint(g, white) shl 8) or tint(b, white)
        return BLACK or (tone(r, white) shl 16) or (tone(g, white) shl 8) or tone(b, white)
    }

    private const val BLACK = -16777216

    // V-22：纸面亮度的 92% 以上提成纯白（背面透字、纸纹），34% 以下为纯黑。按实拍与同类成品对比定
    private fun tint(value: Int, paper: Int) =
        minOf(tone(value, paper), ((value * 310 + paper / 2) / paper - 55).coerceIn(0, 255))

    private fun tone(value: Int, paper: Int) =
        ((value * 440 + paper / 2) / paper - 150).coerceIn(0, 255)

    private fun luma(rgb: Int) = (77 * (rgb ushr 16 and 255) +
        150 * (rgb ushr 8 and 255) + 29 * (rgb and 255)) ushr 8
}
