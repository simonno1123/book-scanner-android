package app.bookscanner.processing

import android.content.Context
import android.graphics.Bitmap
import androidx.camera.core.ImageProxy
import app.bookscanner.backend.BookLayout
import app.bookscanner.backend.PaperFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.tensorflow.lite.Interpreter

/** One process-wide interpreter. Preview and capture never run it concurrently. */
object BookDetector {
    @Volatile private var context: Context? = null
    fun install(ctx: Context) { context = ctx.applicationContext }
    private var interpreter: Interpreter? = null
    private const val N = 256
    private val input = ByteBuffer.allocateDirect(N*N*4).order(ByteOrder.nativeOrder())

    @Synchronized
    internal fun infer(gray: FloatArray, rotation: Int): FloatArray {
        val engine = interpreter ?: run {
            val bytes = checkNotNull(context).assets.open("book_spread.tflite").use { it.readBytes() }
            val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            buffer.put(bytes)
            buffer.rewind()
            Interpreter(buffer, Interpreter.Options().setNumThreads(2)).also { interpreter = it }
        }
        input.rewind()
        for (y in 0 until N) for (x in 0 until N) {
            val index = when (rotation) {
                90 -> (N-1-x)*N+y
                180 -> N*N-1-y*N-x
                270 -> x*N+N-1-y
                else -> y*N+x
            }
            input.putFloat(gray[index])
        }
        input.rewind()
        val output = Array(1) { FloatArray(16) }
        engine.run(input, output)
        return output[0]
    }

    // Box averaging suppresses moiré from printed text. Read strips, never a full ARGB copy.
    private inline fun sample(w: Int, h: Int, row: (Int) -> Unit, pixel: (Int,Int) -> Int): FloatArray {
        require(w > 0 && h > 0)
        val gray = FloatArray(N*N)
        for (y in 0 until N) {
            val top = y*h/N
            val end = maxOf(top+1,(y+1)*h/N)
            val dy = maxOf(1,(end-top)/5)
            for (j in top until end step dy) {
                row(j)
                for (x in 0 until N) {
                    val left = x*w/N
                    val right = maxOf(left+1,(x+1)*w/N)
                    val dx = maxOf(1,(right-left)/5)
                    var sum = 0
                    for (i in left until right step dx) sum += pixel(i,j)
                    gray[y*N+x] += sum.toFloat() / ((right-left+dx-1)/dx) / ((end-top+dy-1)/dy)
                }
            }
        }
        return gray
    }

    private fun grayPhoto(photo: Bitmap): FloatArray {
        val line = IntArray(photo.width)
        val gray = sample(photo.width, photo.height, { y ->
            photo.getPixels(line,0,line.size,0,y,line.size,1)
        }) { x,_ ->
            val rgb = line[x]
            (77*((rgb ushr 16) and 255)+150*((rgb ushr 8) and 255)+29*(rgb and 255)) shr 8
        }
        return gray
    }

    internal fun predict(photo: Bitmap): FloatArray = infer(grayPhoto(photo),0)

    fun frames(photo: Bitmap, options: ProcessOptions): List<PaperFrame> {
        val gray = grayPhoto(photo)
        return BookLayout.decode(infer(gray,0), options.splitSpread, options.splitAt, options.rightFirst)
            .map { BookLayout.refine(it,gray) }
    }

    fun automatic(photo: Bitmap, options: ProcessOptions): ProcessOptions {
        val split = try {
            BookLayout.decode(predict(photo), true, 0.5f, false).size == 2
        } catch (_: Exception) { false } catch (_: LinkageError) { false }
        return options.copy(splitSpread = split, splitAt = 0.5f, autoCrop = true)
    }

    fun preview(image: ImageProxy, extra: Int, options: ProcessOptions, auto: Boolean = false): List<PaperFrame> {
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val offset = buffer.position()
        val stride = plane.rowStride
        val step = plane.pixelStride
        val gray = sample(image.width, image.height, {}) { x,y ->
            buffer.get(offset + y*stride + x*step).toInt() and 255
        }
        val prediction = infer(gray,(image.imageInfo.rotationDegrees + extra) % 360)
        if (auto) {
            val both = BookLayout.decode(prediction, true, 0.5f, false)
            if (both.isNotEmpty()) return both
            return BookLayout.decode(prediction, false, 0.5f, false)
        }
        return BookLayout.decode(prediction,options.splitSpread,options.splitAt,false)
    }
}
