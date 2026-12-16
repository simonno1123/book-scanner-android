package app.bookscanner.processing

import android.graphics.BitmapFactory
import app.bookscanner.backend.OcrLine
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.Closeable
import java.io.InputStream

/** One bundled recognizer per explicit export. Never run on the main thread. */
class OfflineChineseOcr : Closeable {
    private val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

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
