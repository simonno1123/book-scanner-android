package app.bookscanner.processing

import android.graphics.BitmapFactory
import app.bookscanner.backend.OcrLine
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import java.io.Closeable
import java.io.InputStream

enum class Script(val label: String, val locale: String) {
    ZH("中文和拉丁字母", "zh-CN"), JA("日文", "ja-JP"), KO("韩文", "ko-KR"),
    HI("天城文", "hi-IN"), EN("英文和拉丁字母", "en-US")
}

/** Bundled recognizers include Latin script. Never run on the main thread. */
class OfflineChineseOcr(private val script: Script = Script.ZH) : Closeable {
    private val client = when (script) {
        Script.JA -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        Script.KO -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        Script.HI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    fun text(page: java.io.File): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.path, bounds)
        return page.inputStream().use { input ->
            read(input, bounds.outWidth, bounds.outHeight).joinToString("\n") { it.text }
        }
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
                        if (line.text.isBlank()) return@mapNotNull null
                        val box = checkNotNull(line.boundingBox)
                        OcrLine(line.text, maxOf(0, box.left), maxOf(0, box.top),
                            minOf(width, box.right), minOf(height, box.bottom),
                            line.confidence.takeIf { it in 0f..1f })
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
