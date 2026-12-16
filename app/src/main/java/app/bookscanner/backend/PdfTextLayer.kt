package app.bookscanner.backend

import java.util.Locale

/** Half-open pixel box on the final upright page, before PDF scaling. */
data class OcrLine(
    val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val confidence: Float? = null
) {
    init {
        require(text.isNotBlank() && text.none { it.isISOControl() })
        require(left >= 0 && top >= 0 && right > left && bottom > top)
        require(confidence == null || confidence in 0f..1f)
    }
}

data class TextLayer(val resources: String, val commands: String)

/**
 * Page-local Type 3 fonts with one empty glyph program. No system font, external
 * CMap or licensed font bytes needed. Each character gets its own ToUnicode entry.
 */
object PdfTextLayer {
    private fun hex(value: Int, digits: Int = 2) = value.toString(16).padStart(digits, '0')
    private fun decimal(value: Double) = String.format(Locale.US, "%.6f", value)

    private fun cmap(chars: List<Int>) = buildString {
        append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
        append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n")
        append("/CMapName /BookScanner def\n/CMapType 2 def\n")
        append("1 begincodespacerange\n<01> <ff>\nendcodespacerange\n")
        chars.chunked(100).forEachIndexed { group, block ->
            append("${block.size} beginbfchar\n")
            block.forEachIndexed { i, cp ->
                val utf16 = Character.toChars(cp).joinToString("") { hex(it.code, 4) }
                append("<${hex(group * 100 + i + 1)}> <$utf16>\n")
            }
            append("endbfchar\n")
        }
        append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
    }

    private fun stream(data: String) = "<< /Length ${data.length} >>\nstream\n$data\nendstream"

    /** emit writes one complete PDF object body and returns its indirect object number. */
    fun build(
        lines: List<OcrLine>, width: Int, height: Int, pageWidth: Double, pageHeight: Double,
        emit: (String) -> Int
    ): TextLayer {
        require(width > 0 && height > 0 && pageWidth.isFinite() && pageHeight.isFinite())
        require(pageWidth > 0 && pageHeight > 0)
        if (lines.isEmpty()) return TextLayer("", "")
        val codes = linkedMapOf<Int, Int>()
        for (line in lines) {
            require(line.right <= width && line.bottom <= height)
            var i = 0
            while (i < line.text.length) {
                val cp = line.text.codePointAt(i)
                require(cp !in 0xd800..0xdfff)
                codes.getOrPut(cp) { codes.size }
                i += Character.charCount(cp)
            }
        }
        val glyph = emit(stream("1000 0 0 -200 1000 800 d1\n"))
        val fonts = StringBuilder()
        codes.keys.chunked(255).forEachIndexed { font, chars ->
            val unicode = emit(stream(cmap(chars)))
            val names = (1..chars.size).joinToString(" ") { "/g$it" }
            val procs = (1..chars.size).joinToString(" ") { "/g$it $glyph 0 R" }
            val widths = "1000 ".repeat(chars.size)
            val id = emit("<< /Type /Font /Subtype /Type3 /FontBBox [0 -200 1000 800] " +
                "/FontMatrix [0.001 0 0 0.001 0 0] /CharProcs << $procs >> " +
                "/Encoding << /Type /Encoding /Differences [1 $names] >> " +
                "/FirstChar 1 /LastChar ${chars.size} /Widths [$widths] " +
                "/Resources << >> /ToUnicode $unicode 0 R >>")
            fonts.append("/F$font $id 0 R ")
        }
        val commands = buildString {
            append("BT\n3 Tr\n")
            for (line in lines) {
                val count = line.text.codePointCount(0, line.text.length)
                val advance = pageWidth * (line.right - line.left) / width / count
                val size = pageHeight * (line.bottom - line.top) / height
                val x = pageWidth * line.left / width
                val y = pageHeight * (height - line.bottom) / height + 0.2 * size
                append("${decimal(advance)} 0 0 ${decimal(size)} ${decimal(x)} ${decimal(y)} Tm\n")
                var font = -1
                var i = 0
                while (i < line.text.length) {
                    val cp = line.text.codePointAt(i)
                    val code = codes.getValue(cp)
                    if (font != code / 255) {
                        if (font >= 0) append("> Tj\n")
                        font = code / 255
                        append("/F$font 1 Tf <")
                    }
                    append(hex(code % 255 + 1))
                    i += Character.charCount(cp)
                }
                append("> Tj\n")
            }
            append("ET\n")
        }
        return TextLayer("/Font << $fonts >>", commands)
    }
}
