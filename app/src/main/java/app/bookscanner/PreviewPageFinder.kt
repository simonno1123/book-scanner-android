package app.bookscanner

import androidx.camera.core.ImageProxy
import app.bookscanner.backend.PageDetector
import app.bookscanner.ui.FrameTracker
import app.bookscanner.ui.PreviewSampler
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 拍摄预览实时找书页（V-01c）。在相机分析线程上每隔 [intervalMillis] 取一帧缩小成正向小图，
 * 交给 [worker] 线程用 [PageDetector] 检测（上一次没算完就跳过，不拖慢翻页检测）。
 * 结果经 [FrameTracker] 平滑后回调：角点（正向画面归一化坐标）或 null，以及该帧的正向宽高比。
 *
 * 只作预览提示，不参与拍摄和处理，成品不受影响。
 */
class PreviewPageFinder(
    private val worker: ExecutorService,
    private val onFrame: (corners: DoubleArray?, uprightAspect: Float) -> Unit
) {
    @Volatile var enabled = true
        set(v) {
            field = v
            if (!v) {
                synchronized(tracker) { tracker.reset() }
                onFrame(null, 0f)
            }
        }

    private val busy = AtomicBoolean(false)
    private val tracker = FrameTracker()
    private var lastStart = 0L

    /** 在分析线程上调用，不关闭 [image]。 */
    fun offer(image: ImageProxy) {
        if (!enabled) return
        val now = System.currentTimeMillis()
        if (now - lastStart < INTERVAL_MS || busy.get()) return
        val sample = try {
            sample(image)
        } catch (e: Exception) {
            return // 某些机型平面格式不同：不显示框，不影响拍摄
        }
        if (!busy.compareAndSet(false, true)) return
        lastStart = now
        val (argb, w, h) = sample
        try {
            worker.execute {
                try {
                    val r = try {
                        PageDetector.detect(argb, w, h, DETECT_SIZE)
                    } catch (e: Exception) {
                        null
                    }
                    val corners = r?.frame?.let {
                        doubleArrayOf(it.tl.x, it.tl.y, it.tr.x, it.tr.y, it.br.x, it.br.y, it.bl.x, it.bl.y)
                    }
                    val shown = synchronized(tracker) { tracker.update(corners) }
                    if (enabled) onFrame(shown, w.toFloat() / h)
                } finally {
                    busy.set(false)
                }
            }
        } catch (e: Exception) {
            busy.set(false) // 线程池已关闭
        }
    }

    private fun sample(image: ImageProxy): Triple<IntArray, Int, Int> {
        val planes = image.planes
        val yp = planes[0]
        val yBuf = yp.buffer
        val yRow = yp.rowStride
        val yPix = yp.pixelStride
        val hasChroma = planes.size >= 3
        val up = if (hasChroma) planes[1] else null
        val vp = if (hasChroma) planes[2] else null
        val uBuf = up?.buffer
        val vBuf = vp?.buffer
        val uRow = up?.rowStride ?: 0
        val uPix = up?.pixelStride ?: 0
        val vRow = vp?.rowStride ?: 0
        val vPix = vp?.pixelStride ?: 0
        return PreviewSampler.sampleUpright(image.width, image.height, image.imageInfo.rotationDegrees, SAMPLE_EDGE) { x, y ->
            val luma = yBuf.get(y * yRow + x * yPix).toInt() and 0xFF
            if (uBuf == null || vBuf == null) {
                PreviewSampler.yuvToArgb(luma, 128, 128)
            } else {
                val cx = x / 2
                val cy = y / 2
                val u = uBuf.get(cy * uRow + cx * uPix).toInt() and 0xFF
                val v = vBuf.get(cy * vRow + cx * vPix).toInt() and 0xFF
                PreviewSampler.yuvToArgb(luma, u, v)
            }
        }
    }

    companion object {
        const val INTERVAL_MS = 300L
        /** 取样长边：比检测尺寸大一倍，由检测器再平均缩小，减少文字造成的噪点。 */
        const val SAMPLE_EDGE = 480
        const val DETECT_SIZE = 240
    }
}
