package app.bookscanner.processing

import android.graphics.BitmapFactory
import app.bookscanner.backend.OcrLine
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.Closeable
import java.io.InputStream

/** 离线识别的文字体系（V-08）。模型均随安装包提供，应用无联网权限。 */
enum class OcrScript(val label: String) {
    CHINESE("中文（含英文、数字）"),
    LATIN("英文及拉丁字母语言"),
    JAPANESE("日文"),
    KOREAN("韩文"),
    DEVANAGARI("印地文等天城文");

    companion object {
        fun of(stored: String?): OcrScript = values().find { it.name == stored } ?: CHINESE
    }
}

/** One bundled recognizer per job. Never run on the main thread. */
class OfflineChineseOcr(script: OcrScript = OcrScript.CHINESE) : Closeable {
    private val client: TextRecognizer = TextRecognition.getClient(
        when (script) {
            OcrScript.CHINESE -> ChineseTextRecognizerOptions.Builder().build()
            OcrScript.LATIN -> TextRecognizerOptions.Builder().build()
            OcrScript.JAPANESE -> JapaneseTextRecognizerOptions.Builder().build()
            OcrScript.KOREAN -> KoreanTextRecognizerOptions.Builder().build()
            OcrScript.DEVANAGARI -> DevanagariTextRecognizerOptions.Builder().build()
        }
    )

    /** 识别一个页面文件。 */
    fun readFile(file: java.io.File): List<OcrLine> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        check(opts.outWidth > 0 && opts.outHeight > 0) { "无法读取页面" }
        return file.inputStream().use { read(it, opts.outWidth, opts.outHeight) }
    }

    fun read(source: InputStream, width: Int, height: Int): List<OcrLine> {
        val bitmap = BitmapFactory.decodeStream(source) ?: error("无法解码页面")
        var recycleOnReturn = true
        try {
            check(bitmap.width == width && bitmap.height == height)
            val task = client.process(InputImage.fromBitmap(bitmap, 0))
            // The asynchronous recognizer owns the pixel lifetime until completion,
            // including when the thread waiting for it is interrupted.
            return try {
                val result = Tasks.await(task)
                result.textBlocks.flatMap { block ->
                    block.lines.mapNotNull { line ->
                        val text = line.text.filterNot { it.isISOControl() }
                        if (text.isBlank()) return@mapNotNull null
                        val box = line.boundingBox ?: return@mapNotNull null
                        val l = maxOf(0, box.left)
                        val t = maxOf(0, box.top)
                        val r = minOf(width, box.right)
                        val b = minOf(height, box.bottom)
                        if (r <= l || b <= t) return@mapNotNull null
                        OcrLine(text, l, t, r, b, line.confidence.takeIf { it in 0f..1f })
                    }
                }
            } catch (e: InterruptedException) {
                recycleOnReturn = false
                task.addOnCompleteListener { bitmap.recycle() }
                Thread.currentThread().interrupt()
                throw e
            }
        } finally {
            if (recycleOnReturn) bitmap.recycle()
        }
    }

    override fun close() = client.close()
}
