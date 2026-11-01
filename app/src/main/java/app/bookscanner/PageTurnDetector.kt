package app.bookscanner

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.max

/**
 * 翻页检测器（运行在 CameraX 分析线程）。
 *
 * 原理：把每帧亮度图按网格降采样成 160x120 个点，和上一帧逐点比较求平均差值。
 *   - 差值大 → 画面在动（手伸进来翻页）
 *   - 差值持续很小一段时间 → 画面稳定（翻完了、手已拿开）
 *
 * 状态机：
 *   IDLE        未启用，只上报画面变化程度
 *   WAIT_TURN   已拍完上一页，等待翻页动作
 *   WAIT_STABLE 检测到动作，等待画面稳定 stableMillis 毫秒
 *   CAPTURING   已触发拍照，等待拍照完成
 *
 * 防重复：每次拍完记录一帧"参考画面"。稳定后若当前画面与参考画面几乎一样
 *（例如只是手在镜头前晃了一下、没有真的翻页），就不拍，回到 WAIT_TURN。
 */
class PageTurnDetector(
    private val onLevel: (level: Float, threshold: Float, state: State) -> Unit,
    private val onTrigger: () -> Unit
) : ImageAnalysis.Analyzer {

    enum class State { IDLE, WAIT_TURN, WAIT_STABLE, CAPTURING }

    /** 帧间平均差值超过它即视为"在翻页"。越小越灵敏。 */
    @Volatile var motionThreshold = 10f

    /** 画面需要保持稳定多久才拍。 */
    @Volatile var stableMillis = 800L

    private val lock = Any()
    private var state = State.IDLE
    private var prev: IntArray? = null
    private var ref: IntArray? = null
    private var takeRef = false
    private var stableSince = 0L
    private var lastUi = 0L

    /** 开始自动扫描。captureCurrent=true 时，画面一稳定就先拍当前页。 */
    fun start(captureCurrent: Boolean) {
        synchronized(lock) {
            stableSince = 0L
            ref = null
            takeRef = !captureCurrent
            state = if (captureCurrent) State.WAIT_STABLE else State.WAIT_TURN
        }
    }

    fun stop() {
        synchronized(lock) {
            state = State.IDLE
            stableSince = 0L
        }
    }

    val isRunning: Boolean
        get() = synchronized(lock) { state != State.IDLE }

    /** 每次拍照（自动或手动）结束后调用：以下一帧为新参考，等待下一次翻页。 */
    fun onCaptureFinished() {
        synchronized(lock) {
            if (state != State.IDLE) {
                state = State.WAIT_TURN
                takeRef = true
                stableSince = 0L
            }
        }
    }

    override fun analyze(image: ImageProxy) {
        try {
            val cur = sample(image)
            val now = System.currentTimeMillis()
            var trigger = false
            var frameDiff = 0f
            var mt = 0f
            var st = State.IDLE

            synchronized(lock) {
                mt = motionThreshold
                val stableTh = max(1.5f, mt * 0.3f)
                val p = prev
                frameDiff = if (p == null) 0f else meanDiff(cur, p)
                prev = cur
                if (takeRef) {
                    ref = cur
                    takeRef = false
                }
                val r = ref
                val refDiff = if (r == null) Float.MAX_VALUE else meanDiff(cur, r)

                when (state) {
                    State.IDLE, State.CAPTURING -> Unit

                    State.WAIT_TURN -> {
                        // 帧间剧烈变化（手在翻），或与上次拍摄画面已明显不同（翻得很慢）
                        if (frameDiff > mt || refDiff > mt) {
                            state = State.WAIT_STABLE
                            stableSince = 0L
                        }
                    }

                    State.WAIT_STABLE -> {
                        if (p != null && frameDiff < stableTh) {
                            if (stableSince == 0L) {
                                stableSince = now
                            } else if (now - stableSince >= stableMillis) {
                                stableSince = 0L
                                if (r == null || refDiff > stableTh * 1.2f) {
                                    state = State.CAPTURING
                                    trigger = true
                                } else {
                                    // 稳定后与上一页一样：没翻页，不拍
                                    state = State.WAIT_TURN
                                }
                            }
                        } else {
                            stableSince = 0L
                        }
                    }
                }
                st = state
            }

            if (trigger) onTrigger()
            if (trigger || now - lastUi > 100) {
                lastUi = now
                onLevel(frameDiff, mt, st)
            }
        } finally {
            image.close()
        }
    }

    private fun sample(image: ImageProxy): IntArray {
        val plane = image.planes[0] // Y（亮度）平面
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val out = IntArray(GW * GH)
        var i = 0
        for (gy in 0 until GH) {
            val y = (gy * 2 + 1) * h / (2 * GH)
            val rowOff = y * rowStride
            for (gx in 0 until GW) {
                val x = (gx * 2 + 1) * w / (2 * GW)
                out[i++] = buf.get(rowOff + x * pixelStride).toInt() and 0xFF
            }
        }
        return out
    }

    private fun meanDiff(a: IntArray, b: IntArray): Float {
        var sum = 0L
        for (k in a.indices) sum += abs(a[k] - b[k])
        return sum.toFloat() / a.size
    }

    private companion object {
        const val GW = 160
        const val GH = 120
    }
}
