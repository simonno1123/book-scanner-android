package app.bookscanner

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Page breaks are explicit even on blank pages. Text is never parsed as markup. */
internal object TextDocument {
    const val WORD = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    fun sentences(text: String): List<String> = buildList {
        val part = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            part.append(c)
            if (c in "。！？!?；;\n" || (c == '.' && text.getOrNull(i)?.isWhitespace() == true) ||
                (part.length >= 1800 && !c.isHighSurrogate())) {
                part.toString().trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                part.clear()
            }
        }
        part.toString().trim().takeIf { it.isNotEmpty() }?.let { add(it) }
    }

    fun range(source: String, count: Int): List<Int> {
        val result = linkedSetOf<Int>()
        for (segment in source.replace('，', ',').split(',')) {
            val parts = segment.split('-')
            require(parts.size <= 2)
            val start = parts.first().trim().toInt()
            val end = parts.last().trim().toInt()
            require(start in 1..count && end in start..count)
            for (n in start..end) result.add(n-1)
        }
        return result.toList()
    }

    private fun escape(text: String) = buildString {
        for (ch in text) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '\t' -> append("</w:t><w:tab/><w:t xml:space=\"preserve\">")
            in ' '..'\uFFFD' -> append(ch)
            else -> Unit
        }
    }

    fun write(out: OutputStream, word: Boolean, count: Int, page: (Int) -> String) {
        require(count > 0)
        if (!word) {
            val stream = out.bufferedWriter(Charsets.UTF_8)
            repeat(count) { i ->
                if (i > 0) stream.write("\n\u000c\n")
                stream.write(page(i))
            }
            stream.flush()
            return
        }
        ZipOutputStream(out.buffered()).use { zip ->
            fun emit(s: String) = zip.write(s.toByteArray(Charsets.UTF_8))
            fun entry(path: String, body: String) {
                zip.putNextEntry(ZipEntry(path))
                emit("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
                emit(body)
            }
            entry("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""")
            zip.closeEntry()
            entry("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""")
            zip.closeEntry()
            entry("word/document.xml", """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
            repeat(count) { i ->
                if (i > 0) emit("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
                for (line in page(i).lineSequence()) {
                    emit("""<w:p><w:r><w:t xml:space="preserve">""")
                    emit(escape(line))
                    emit("</w:t></w:r></w:p>")
                }
            }
            emit("</w:body></w:document>")
            zip.closeEntry()
        }
    }
}
