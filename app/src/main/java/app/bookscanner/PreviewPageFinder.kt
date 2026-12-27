package app.bookscanner

import androidx.camera.core.ImageProxy
import app.bookscanner.backend.LivePages
import app.bookscanner.ui.FrameTracker
import app.bookscanner.ui.PreviewSampler
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 拍摄预览实时找书页（V-01c）。在相机分析线程上每隔 [INTERVAL_MS] 取一帧缩小成正向小图，
 * 交给 [worker] 线程用 [LivePages] 识别书脊和左右两页（V-24，与成品处理同一套方法；上一次没算完就跳过，不拖慢翻页检测）。
 * 结果经 [FrameTracker] 平滑后回调：识别结果（正向画面归一化坐标）或 null，以及该帧的正向宽高比。
 *
 * 只作预览提示，不参与拍摄和处理，成品不受影响。
 */
class PreviewPageFinder(
    private val worker: ExecutorService,
    private val onFrame: (found: LivePages.Found?, uprightAspect: Float) -> Unit
) {
    @Volatile var enabled = true
        set(v) {
            field = v
            if (!v) {
                synchronized(tracker) { tracker.reset() }
                onFrame(null, 0f)
            }
        }

    /** 双页模式且按检测到的书脊分页时为 true。 */
    @Volatile var double = false
        set(v) {
            if (field != v) synchronized(tracker) { tracker.reset() }
            field = v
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
                    val two = double
                    val r = try {
                        LivePages.find(argb, w, h, two)
                    } catch (e: Exception) {
                        null
                    } catch (e: OutOfMemoryError) {
                        null
                    }
                    if (two != double) return@execute
                    val shown = synchronized(tracker) { tracker.update(r?.let(LivePages::pack)) }?.let(LivePages::unpack)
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
        const val INTERVAL_MS = 400L
        /** 取样长边：相机分析画面通常就是 640×480，不再缩小。 */
        const val SAMPLE_EDGE = 640
    }
}
