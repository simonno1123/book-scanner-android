package app.bookscanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import app.bookscanner.processing.BookDetector
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.text.InputType
import android.media.MediaActionSound
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import app.bookscanner.databinding.ActivityMainBinding
import app.bookscanner.databinding.DialogSettingsBinding
import app.bookscanner.ui.FrameEditView
import app.bookscanner.backend.PaperFrame
import app.bookscanner.processing.OriginalCorrection
import app.bookscanner.processing.PageAction
import app.bookscanner.processing.PageStatus
import app.bookscanner.processing.ProcessOptions
import app.bookscanner.processing.PageProcessors
import app.bookscanner.processing.ScanMode
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: ScanSettings
    private lateinit var books: BookStore
    private lateinit var book: BookStore.Book
    private val store: PageStore get() = book.pages
    private lateinit var adapter: ThumbAdapter
    private lateinit var detector: PageTurnDetector

    private lateinit var analysisExecutor: ExecutorService
    private lateinit var captureExecutor: ExecutorService

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var torchOn = false
    private var exporting = false
    private var exportSnapshot: List<File> = emptyList()
    private var lowSpaceWarned = false
    private val capturing = AtomicBoolean(false)

    /** 下一张照片的特殊用途：重拍某页或插到某页之前。null 表示正常追加。 */
    private sealed class NextShot {
        abstract val store: PageStore
        /** 重拍 pages（双页成组重拍时为同组两页，按组内逻辑页顺序），新照片的输出依次原位替换。 */
        data class Retake(
            override val store: PageStore,
            val pages: List<File>,
            val number: Int
        ) : NextShot() {
            val page: File get() = pages.first()
            val numbers: String get() = pages.map { store.indexOf(it) + 1 }.filter { it > 0 }.joinToString("、")
        }
        data class Insert(override val store: PageStore, val index: Int) : NextShot()
    }

    /**
     * 最近一次拍摄，用于"撤销"。按 captureId + revision 找当前的页：
     * 还在排队时是占位页，处理完成后是成品页。replaced 为被替换下来（已备份）的原页。
     */
    private data class LastShot(
        val store: PageStore,
        val captureId: String,
        val revision: Long,
        val replaced: List<File>,
        /** 换风格（C-10）等一次替换多组的操作：直接记下新页，不按 captureId 查找。 */
        val files: List<File>? = null
    )

    private var nextShot: NextShot? = null

    /** 正在换风格（C-10）的页，缩略图显示"处理中"。只在内存中记录：中途退出时未换的页保持原样。 */
    private val restyling = mutableSetOf<String>()
    private var restylingStore: PageStore? = null
    private var lastShot: LastShot? = null
    private val shutter = MediaActionSound()

    /** 后台处理结果回调（C-06）；在处理线程调用，切回主线程更新界面。 */
    private val onProcessedListener: (ProcessingQueue.Result) -> Unit = { r ->
        runOnUiThread { if (!isDestroyed) onProcessed(r) }
    }

    private val requestCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            onCameraPermission(granted)
        }

    private fun onCameraPermission(granted: Boolean) {
        if (granted) {
            startCamera()
        } else {
            binding.statusText.text = "需要相机权限才能扫描"
        }
    }

    private val output = OutputDesk(this)
    private val desk by lazy { ReadingDesk(this, settings) }
    private val importPhoto = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importFiles(uris)
    }

    private fun importFiles(uris: List<Uri>) {
        if (exporting || restylingStore != null || nextShot != null || capturing.get()) {
            return toast("请先完成当前操作")
        }
        if (!checkStorage(false) || !capturing.compareAndSet(false,true)) return
        val target = store
        val options = settings.processOptions()
        val auto = settings.detectLayout
        val extra = settings.extraRotation
        val stop = AtomicBoolean()
        val panel = MaterialAlertDialogBuilder(this).setTitle("导入到《${book.name}》")
            .setMessage("正在读取…").setCancelable(false).setNegativeButton("停止",null).show()
        panel.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener { stop.set(true) }
        captureExecutor.execute {
            var job: CaptureQueue.Job? = null
            var count = 0
            var error: String? = null
            fun checkRoom() {
                check(!stop.get() && !isDestroyed) { "已停止" }
                check(StorageGuard.level(filesDir.usableSpace,options.maxEdge,auto || options.splitSpread) !=
                    StorageGuard.Level.FULL) { "空间不足" }
            }
            fun report() {
                count++
                val done = count
                runOnUiThread { if (!isDestroyed) panel.setMessage("已导入 $done 张") }
            }
            try {
                for (uri in uris) {
                    checkRoom()
                    if (contentResolver.getType(uri) == "application/pdf") {
                        val fd = checkNotNull(contentResolver.openFileDescriptor(uri,"r"))
                        fd.use {
                            android.graphics.pdf.PdfRenderer(fd).use { renderer ->
                                for (i in 0 until renderer.pageCount) {
                                    checkRoom()
                                    renderer.openPage(i).use { source ->
                                        val edge = if (options.maxEdge == 0) 3200 else options.maxEdge
                                        val scale = edge.toDouble()/max(source.width,source.height)
                                        val bitmap = Bitmap.createBitmap(max(1,(source.width*scale).roundToInt()),
                                            max(1,(source.height*scale).roundToInt()),Bitmap.Config.ARGB_8888)
                                        try {
                                            bitmap.eraseColor(android.graphics.Color.WHITE)
                                            source.render(bitmap,null,null,android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                            job = saveOriginal(target,bitmap,options.copy(autoCrop=false,splitSpread=false,
                                                scanMode=ScanMode.ORIGINAL),null)
                                            report()
                                        } finally { bitmap.recycle() }
                                    }
                                }
                            }
                        }
                    } else {
                        val upright = importBitmap(uri,extra)
                        try {
                            val selected = if (auto) BookDetector.automatic(upright,options) else options
                            job = saveOriginal(target,upright,selected,null)
                            report()
                        } finally { upright.recycle() }
                    }
                }
            } catch (_: OutOfMemoryError) { error = "图片过大" }
            catch (e: Exception) { error = e.message ?: "无法读取所选文件" }
            runOnUiThread {
                if (!isDestroyed) {
                    panel.dismiss()
                    onCaptureDone(target,null,job,null)
                    refreshPages(true)
                    toast("已导入 $count 张" + (error?.let { "，$it，后续文件未导入" } ?: ""))
                }
            }
        }
    }

    private fun importBitmap(uri: Uri, extra: Int): Bitmap {
        fun stream() = checkNotNull(contentResolver.openInputStream(uri)) { "无法打开所选图片" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        stream().use { BitmapFactory.decodeStream(it,null,bounds) }
        require(bounds.outWidth > 1 && bounds.outHeight > 1) { "无法识别图片" }
        val exif = try {
            stream().use { android.media.ExifInterface(it).getAttributeInt("Orientation",1) }
        } catch (_: java.io.IOException) { 1 }
        val decode = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (bounds.outWidth.toLong()*bounds.outHeight / decode.inSampleSize / decode.inSampleSize > 16000000L ||
            max(bounds.outWidth,bounds.outHeight)/decode.inSampleSize > 6400) decode.inSampleSize *= 2
        val raw = checkNotNull(stream().use { BitmapFactory.decodeStream(it,null,decode) }) { "无法解码图片" }
        var result: Bitmap? = null
        try {
            val matrix = Matrix().apply {
                if (exif in listOf(2,4,5,7)) postScale(-1f,1f)
                val rotation = when (exif) {
                    3,4 -> 180
                    6,7 -> 90
                    5,8 -> 270
                    else -> 0
                }
                postRotate(((rotation+extra)%360).toFloat())
            }
            val upright = Bitmap.createBitmap(raw,0,0,raw.width,raw.height,matrix,true)
            result = upright
            return upright
        } finally { if (!raw.isRecycled && raw !== result) raw.recycle() }
    }

    private val createSearchablePdf =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            if (uri != null) export(uri, pdf = true, searchable = true)
        }

    private val createPdf =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            if (uri != null) export(uri, pdf = true)
        }

    private val createOriginalsZip =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) exportOriginals(uri)
        }

    private val createDiagnostics =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri != null) exportDiagnostics(uri)
        }

    private val createZip =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) export(uri, pdf = false)
        }

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setupEdgeToEdge()

        CrashLog.install(filesDir, deviceLine())
        BookDetector.install(applicationContext)
        settings = ScanSettings(this)
        books = BookStore(this)
        book = books.current()
        analysisExecutor = Executors.newSingleThreadExecutor()
        captureExecutor = Executors.newSingleThreadExecutor()

        detector = PageTurnDetector(
            onLevel = { level, threshold, state -> runOnUiThread { showLevel(level, threshold, state) } },
            onTrigger = { runOnUiThread { capture() } }
        )
        applySettings()

        adapter = ThumbAdapter({ store.thumbFor(it) }) { index, page -> showPage(index, page) }
        binding.thumbs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.thumbs.adapter = adapter

        binding.btnAuto.setOnClickListener { toggleAuto() }
        binding.btnShot.setOnClickListener { capture() }
        binding.btnUndo.setOnClickListener { undoLast() }
        binding.pendingBanner.setOnClickListener {
            setNextShot(null)
            toast("已取消")
        }
        binding.btnExport.setOnClickListener { chooseExport() }
        binding.btnImport.setOnClickListener { pickFiles() }
        binding.btnText.setOnClickListener {
            if (detector.isRunning) setAuto(false)
            desk.menu(book)
        }
        lifecycleScope.launch(Dispatchers.IO) {
            File(cacheDir, "outgoing").listFiles()?.filter {
                System.currentTimeMillis() - it.lastModified() > 24L*60*60*1000
            }?.forEach { it.deleteRecursively() }
        }
        binding.btnMore.setOnClickListener { showMoreMenu() }
        binding.pageCount.setOnClickListener { showBookshelf() }
        binding.btnMode.setOnClickListener { toggleSpreadMode() }
        binding.btnResetSplit.setOnClickListener { resetSplit() }
        binding.splitOverlay.onSplitChanged = { s ->
            settings.splitAt = s
            showSplitToast(s)
        }
        binding.splitOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSplitUi() }
        updateSplitUi()
        setupTapToFocus()

        shutter.load(MediaActionSound.SHUTTER_CLICK)
        ProcessingQueue.listener = onProcessedListener
        offerCrashReport()
        resumeQueue(store)
        refreshPages()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        super.onPause()
        // 离开界面时暂停自动扫描，避免误拍
        if (detector.isRunning) setAuto(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
        if (ProcessingQueue.listener === onProcessedListener) ProcessingQueue.listener = null
        desk.stop()
        shutter.release()
    }

    /** 音量键 / 蓝牙自拍遥控器 = 手动拍一张。 */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) capture()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---------------------------------------------------------------- 相机

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val rotation = binding.previewView.display?.rotation ?: Surface.ROTATION_0

                // 预览与拍照统一 4:3，保证两者视野一致，分割线位置才准确
                val ratio = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
                val preview = Preview.Builder().setResolutionSelector(ratio).build()
                preview.setSurfaceProvider(binding.previewView.surfaceProvider)

                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(ratio)
                    .setTargetRotation(rotation)
                    .build()

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                var nextPreview = 0L
                analysis.setAnalyzer(analysisExecutor) { image ->
                    try {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now >= nextPreview && settings.autoCrop) {
                            nextPreview = now + 250
                            val extra = settings.extraRotation
                            val options = settings.processOptions()
                            val ratio0 = image.width.toFloat()/image.height
                            val aspect = if (image.imageInfo.rotationDegrees % 180 == 0) ratio0 else 1f/ratio0
                            val frames = try {
                                BookDetector.preview(image,extra,options,settings.detectLayout)
                            } catch (_: Exception) { emptyList() }
                              catch (_: LinkageError) { emptyList() }
                              catch (_: OutOfMemoryError) { emptyList() }
                            runOnUiThread {
                                if (!isDestroyed && options == settings.processOptions() && extra == settings.extraRotation) {
                                    binding.splitOverlay.configure(aspect,extra,options.splitAt)
                                    binding.splitOverlay.frames = frames
                                }
                            }
                        }
                    } finally {
                        detector.analyze(image) // owns and closes the proxy
                    }
                }

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis
                )
                imageCapture = capture
                updateStatusIdle()
                updateSplitUi()
            } catch (e: Exception) {
                binding.statusText.text = "相机启动失败：${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        binding.previewView.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val point = binding.previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                v.performClick()
            }
            true
        }
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) {
            toast("这台手机没有闪光灯")
            return
        }
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        toast(if (torchOn) "已打开补光" else "已关闭补光")
    }

    // ---------------------------------------------------------------- 自动扫描

    private fun toggleAuto() = setAuto(!detector.isRunning)

    private fun setAuto(on: Boolean) {
        if (on) {
            if (imageCapture == null) {
                toast("相机还没准备好")
                return
            }
            if (!checkStorage(starting = true)) return
            // 空书：一稳定就先拍当前页；已有页面：等翻页后再拍
            detector.start(captureCurrent = store.pages().isEmpty())
            binding.btnAuto.text = getString(R.string.pause_auto)
        } else {
            detector.stop()
            binding.btnAuto.text = getString(R.string.start_auto)
            updateStatusIdle()
        }
    }

    private fun showLevel(level: Float, threshold: Float, state: PageTurnDetector.State) {
        binding.levelBar.progress = min(100, (level / (threshold * 2f) * 100f).roundToInt())
        if (exporting) return
        binding.statusText.text = when (state) {
            PageTurnDetector.State.IDLE -> when {
                !settings.autoCrop -> "手动取景 · 已关闭自动裁边"
                binding.splitOverlay.frames.isNotEmpty() -> if (binding.splitOverlay.frames.size == 2) "已识别双页" else "已识别单页"
                settings.detectLayout -> "让纸张四角完整入镜"
                settings.splitSpread -> "请让两页完整入镜，书脊朝上或下"
                else -> "请让单页四角完整入镜"
            }
            PageTurnDetector.State.WAIT_TURN -> "请翻页…"
            PageTurnDetector.State.WAIT_STABLE -> "等待画面稳定…（手请移开）"
            PageTurnDetector.State.CAPTURING -> "拍摄中…"
        }
    }

    private fun updateStatusIdle() {
        if (!exporting) binding.statusText.text = "已暂停 · 可手动拍或按音量键"
    }

    // ---------------------------------------------------------------- 拍摄

    private fun capture() {
        if (restylingStore === store) {
            if (detector.isRunning) setAuto(false)
            return toast("请等待换风格完成再拍摄")
        }
        val ic = imageCapture ?: return
        if (!checkStorage(starting = false)) return
        if (!capturing.compareAndSet(false, true)) return

        // 每次拍照前同步一下当前屏幕方向
        binding.previewView.display?.rotation?.let { ic.targetRotation = it }
        flash()
        if (settings.sound) shutter.play(MediaActionSound.SHUTTER_CLICK)

        val extraRotation = settings.extraRotation
        val options = settings.processOptions()
        val autoLayout = settings.detectLayout
        val target = store // 拍摄期间切换书架，照片仍存入拍摄时的那本书
        val action = nextShot?.takeIf { it.store === target }

        ic.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                var job: CaptureQueue.Job? = null
                var error: String? = null
                try {
                    val rotation = (image.imageInfo.rotationDegrees + extraRotation) % 360
                    val raw = image.toBitmap()
                    image.close()
                    val upright = try { rotate(raw, rotation) } catch (t: Throwable) {
                        raw.recycle()
                        throw t
                    }
                    try {
                        val selected = if (autoLayout) BookDetector.automatic(upright,options) else options
                        job = saveOriginal(target, upright, selected, action)
                    } finally {
                        upright.recycle()
                    }
                } catch (t: Throwable) {
                    error = t.message ?: t.javaClass.simpleName
                } finally {
                    image.close() // 重复 close 是安全的
                }
                runOnUiThread { onCaptureDone(target, action, job, error) }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { onCaptureDone(target, action, null, exception.message) }
            }
        })
    }

    /**
     * 拍照线程（C-06）：先把正向原图存为占位页（排队中）并按 action 插入或原位替换，
     * 再交给后台队列处理；拍摄不等处理完成。upright 由调用方回收。
     * 重拍用新的 captureId（BE-02 约定）。
     */
    private fun saveOriginal(
        target: PageStore,
        upright: Bitmap,
        options: ProcessOptions,
        action: NextShot?
    ): CaptureQueue.Job {
        val captureId = UUID.randomUUID().toString()
        val job = when (action) {
            is NextShot.Retake -> target.enqueue(upright, captureId, options, replacing = action.pages)
            is NextShot.Insert -> target.enqueue(upright, captureId, options, insertAt = action.index)
            null -> target.enqueue(upright, captureId, options)
        }
        ProcessingQueue.submit(target, job)
        return job
    }

    /** 打开一本书时，恢复上次退出时未处理完的页（每本书每次启动只恢复一次）。 */
    private fun resumeQueue(target: PageStore) {
        val n = ProcessingQueue.recover(target)
        if (n > 0) toast("继续处理上次未完成的 $n 张照片")
    }

    private fun onCaptureDone(
        target: PageStore,
        action: NextShot?,
        job: CaptureQueue.Job?,
        error: String?
    ) {
        capturing.set(false)
        detector.onCaptureFinished()
        if (error != null) toast("拍摄失败：$error")
        if (job == null) return

        lastShot = LastShot(target, job.captureId, job.revision, (action as? NextShot.Retake)?.pages ?: emptyList())
        if (action != null && nextShot === action) setNextShot(null)
        if (target !== store) return

        val pos = store.indexOf(store.file(job.file))
        refreshPages()
        if (pos >= 0) binding.thumbs.scrollToPosition(pos)
        when (action) {
            is NextShot.Retake -> toast(
                if (action.pages.size > 1) "已整组重拍 ${action.pages.size} 页（第 ${action.number} 页起），正在处理"
                else "已重拍第 ${action.number} 页，正在处理"
            )
            is NextShot.Insert -> toast("已插到第 ${action.index + 1} 页，正在处理")
            null -> Unit
        }
    }

    /** 后台处理完成一张（C-06）：刷新缩略图状态，有问题时提示。 */
    private fun onProcessed(r: ProcessingQueue.Result) {
        if (r.store !== store || r.stale) return
        val job = r.job
        if (job.reprocess && r.files.isNotEmpty()) {
            lastShot = LastShot(r.store, job.captureId, job.revision, listOf(r.store.file(job.file)))
        }
        refreshPages()
        val old = job.replaced.size
        val made = r.files.size
        when {
            r.error != null ->
                toast("处理失败：${r.error}。已保留原图并标为失败页，可在「更多 → 待复核」重新处理或重拍")
            r.skipped && job.reprocess -> toast("重新处理时被判定为不需保存，已标为待复核")
            r.skipped -> toast(if (old > 0) "新照片被判定为不需保存，已恢复原页面" else "这张被判定为不需保存（空白或误拍），已跳过")
            r.flagged > 0 -> toast("有 ${r.flagged} 页需要复核，可在「更多 → 待复核」查看")
            old > 0 && made > old -> toast("重拍的照片输出 $made 页，多出的 ${made - old} 页已插在其后，请检查")
            old > 0 && made < old -> toast("重拍的照片只输出 $made 页，原组另 ${old - made} 页已移除，可撤销恢复")
            job.reprocess -> toast("已重新处理，输出 $made 页")
        }
    }

    /** 复核入口的"重新处理"：用失败页保存的原图，按当前单页/双页设置排队再处理一次，完成后原位替换。 */
    private fun retryPage(index: Int, page: File) {
        if (store.isPending(page)) return toast("此页正在处理，请稍候")
        if (store.isCorrected(page)) return toast("此页已校正，如需重新处理请先撤销校正")
        val target = store
        if (target.originalOf(page)?.derived == true) return startCorrection(index,page)
        val options = settings.processOptions()
        // 重新处理沿用原组 ID、版本取该拍摄用过的最大版本加一（BE-02 约定；不与同组另一页或校正版本冲突）
        val prev = target.groups()[page.name]
        val job = target.requeue(
            page, prev?.captureId ?: UUID.randomUUID().toString(),
            prev?.let { target.nextRevision(it.captureId) } ?: 0L, options
        ) ?: return toast("页面已变化，请重新打开待复核列表")
        ProcessingQueue.submit(target, job)
        refreshPages()
        toast("已排队重新处理第 ${index + 1} 页")
    }

    private fun flash() {
        binding.flashOverlay.animate().cancel()
        binding.flashOverlay.alpha = 0.6f
        binding.flashOverlay.animate().alpha(0f).setDuration(250).start()
    }

    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    // ---------------------------------------------------------------- 存储空间

    /** 空间不够时阻止拍摄并提示；偏少时提醒一次。返回是否允许继续。 */
    private fun checkStorage(starting: Boolean): Boolean {
        val free = filesDir.usableSpace
        val maxEdge = settings.maxEdge
        val spread = settings.splitSpread || settings.detectLayout
        when (StorageGuard.level(free, maxEdge, spread)) {
            StorageGuard.Level.FULL -> {
                if (detector.isRunning) setAuto(false)
                MaterialAlertDialogBuilder(this)
                    .setTitle("手机存储空间不足")
                    .setMessage("剩余空间已不够继续保存页面。请先点「完成」导出，再在「更多 → 书架」中删除已导出的书，或清理手机空间。")
                    .setPositiveButton("知道了", null)
                    .show()
                return false
            }
            StorageGuard.Level.LOW -> if (starting || !lowSpaceWarned) {
                lowSpaceWarned = true
                toast("存储空间偏少，大约还能拍 ${StorageGuard.shotsLeft(free, maxEdge, spread)} 张，请尽快导出")
            }
            StorageGuard.Level.OK -> lowSpaceWarned = false
        }
        return true
    }

    // ---------------------------------------------------------------- 更多菜单

    private fun pickFiles() {
        if (detector.isRunning) setAuto(false)
        importPhoto.launch(arrayOf("image/jpeg","image/png","image/webp","application/pdf"))
    }

    private fun showMoreMenu() {
        val menu = PopupMenu(this, binding.btnMore)
        populateMoreMenu(menu.menu, store.reviewItems().size, torchOn)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> toggleTorch()
                2 -> showBookshelf()
                3 -> showSettings()
                4 -> showReview()
                5 -> chooseBookStyle()
                7 -> pickFiles()
                6 -> createDiagnostics.launch("BookScanner诊断_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date()) + ".txt")
            }
            true
        }
        menu.show()
    }

    // ---------------------------------------------------------------- 拍后换风格（C-10）

    /** 单页换风格：先显示该页四种风格的小样（从原图生成），点选后整组（双页拍摄的两页）一起换。 */
    private fun showStyles(index: Int, page: File) {
        if (store.isPending(page) || (restylingStore === store && page.name in restyling)) {
            return toast("此页正在处理，请稍候")
        }
        val target = store
        val current = target.styleOf(page)
        val corrected = target.isCorrected(page)
        val dp = resources.displayMetrics.density
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val images = HashMap<ScanMode, ImageView>()
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).roundToInt(), (8 * dp).roundToInt(), (16 * dp).roundToInt(), 0)
        }
        ScanSettings.SCAN_MODES.chunked(2).forEach { row ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (mode in row) {
                val image = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0x22000000)
                }
                images[mode] = image
                val label = TextView(this).apply {
                    gravity = android.view.Gravity.CENTER
                    text = Restyle.label(mode) + if (mode == current) "（当前）" else ""
                    setPadding(0, (4 * dp).roundToInt(), 0, (8 * dp).roundToInt())
                }
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((4 * dp).roundToInt(), 0, (4 * dp).roundToInt(), 0)
                    addView(image, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (150 * dp).roundToInt()))
                    addView(label)
                    isClickable = true
                    setOnClickListener {
                        dialog?.dismiss()
                        if (mode == current) toast("此页已是「${Restyle.label(mode)}」")
                        else startRestyle(target, listOf(page), mode)
                    }
                }
                line.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            grid.addView(line)
        }
        val note = if (corrected) "此页已手动校正，按确认的边界从原图重新生成（无小样）。"
        else "从原图重新生成，双页拍摄的两页一起换；可点「撤销」恢复。"
        grid.addView(TextView(this).apply { text = note })
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle("第 ${index + 1} 页 · 选择风格")
            .setView(android.widget.ScrollView(this).apply { addView(grid) })
            .setNeutralButton("应用到全书…") { _, _ -> chooseBookStyle() }
            .setNegativeButton("取消", null)
            .show()
        if (corrected) return
        lifecycleScope.launch {
            val previews = withContext(Dispatchers.Default) { stylePreviews(target, page) }
            if (isDestroyed || dialog?.isShowing != true) return@launch
            if (previews.isEmpty()) {
                toast(if (current == null) "此页没有可用原图（旧版拍摄或处理失败页），不能换风格" else "小样生成失败，仍可直接选择")
            }
            for ((mode, bmp) in previews) images[mode]?.setImageBitmap(bmp)
        }
    }

    /** 从原图缩小后生成四种风格的小样（只用于预览，与成品的裁边可能略有差别）。 */
    private fun stylePreviews(target: PageStore, page: File): Map<ScanMode, Bitmap> {
        val original = target.originalOf(page)?.takeIf { it.derived } ?: return emptyMap()
        val slot = target.groups()[page.name]?.slot ?: return emptyMap()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(original.file.absolutePath, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1200) sample *= 2
        val decoded: Bitmap? = try {
            BitmapFactory.decodeFile(original.file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: OutOfMemoryError) {
            null
        }
        val src = decoded ?: return emptyMap()
        val processor = PageProcessors.create()
        val out = LinkedHashMap<ScanMode, Bitmap>()
        for (mode in ScanSettings.SCAN_MODES) {
            val pages = try {
                processor.process(src, original.options.copy(scanMode = mode, maxEdge = 480))
            } catch (_: Throwable) {
                emptyList()
            }
            pages.forEachIndexed { i, b ->
                if (i == slot - 1) out[mode] = b else if (b !== src) b.recycle()
            }
        }
        if (out.values.none { it === src }) src.recycle()
        return out
    }

    /** 全书换风格：选定后所有可换的页在后台逐组重新生成，并作为之后新拍页的默认风格。 */
    private fun chooseBookStyle() {
        val target = store
        if (target.pages().isEmpty()) return toast("还没有页面")
        val modes = ScanSettings.SCAN_MODES
        val labels = modes.map { m -> Restyle.label(m) + if (m == settings.scanMode) "（新拍默认）" else "" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("《${book.name}》全书换风格")
            .setItems(labels) { _, which ->
                val mode = modes[which]
                settings.scanMode = mode
                startRestyle(target, target.pages(), mode)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startRestyle(target: PageStore, pages: List<File>, mode: ScanMode) {
        if (restylingStore != null) return toast("上一次换风格还在进行，请稍候")
        if (exporting || capturing.get()) return toast("拍摄或导出结束后再换风格")
        if (detector.isRunning) setAuto(false)
        val plan = target.restylePlan(pages, mode)
        val skippedText = Restyle.describe(plan.skipped)
        if (plan.targets.isEmpty()) {
            return toast(if (skippedText.isEmpty()) "没有需要换风格的页" else "没有换风格：$skippedText")
        }
        // 只保留这一次的备份，便于一次撤销
        target.purgeBackups()
        lastShot = null
        restylingStore = target
        restyling += plan.targets.flatMap { it.pages }
        refreshPages()
        val name = Restyle.label(mode)
        toast("正在换为「$name」：${plan.pageCount} 页" + if (skippedText.isEmpty()) "" else "（$skippedText）")
        val olds = mutableListOf<File>()
        val news = mutableListOf<File>()
        var failed = 0
        ProcessingQueue.restyle(target, plan.targets, mode,
            onEach = { r ->
                runOnUiThread {
                    restyling -= r.target.pages.toSet()
                    if (r.files.isEmpty()) failed += r.olds.size
                    else {
                        olds += r.olds
                        news += r.files
                    }
                    if (!isDestroyed && target === store) refreshPages()
                }
            },
            onDone = {
                runOnUiThread {
                    restyling.clear()
                    restylingStore = null
                    if (isDestroyed) return@runOnUiThread
                    if (news.isNotEmpty() && lastShot == null) {
                        lastShot = LastShot(target, "", 0, olds.toList(), news.toList())
                    }
                    if (target === store) refreshPages()
                    toast(
                        "已换为「$name」：${news.size} 页" +
                            (if (failed > 0) "，$failed 页未换（保留原样）" else "") +
                            (if (news.isNotEmpty()) "。不满意可点「撤销」" else "")
                    )
                }
            }
        )
    }

    // ---------------------------------------------------------------- 页面管理

    private fun refreshPages(scrollToEnd: Boolean = false) {
        val pages = store.pages()
        val marks = store.marks()
        val statuses = marks.mapValues { it.value.status }.toMutableMap()
        if (restylingStore === store) restyling.forEach { statuses[it] = PageStatus.PROCESSING }
        adapter.submit(pages, statuses)
        val flagged = pages.count { marks[it.name]?.status.let { s -> s == PageStatus.REVIEW || s == PageStatus.FAILED } }
        val pending = pages.count { statuses[it.name].let { s -> s == PageStatus.QUEUED || s == PageStatus.PROCESSING } }
        binding.pageCount.text = "《${book.name}》${pages.size} 页" +
            (if (pending > 0) " · $pending 页处理中" else "") +
            (if (flagged > 0) " · $flagged 页待复核" else "")
        if (scrollToEnd && pages.isNotEmpty()) binding.thumbs.scrollToPosition(pages.size - 1)
    }

    /** 撤销最近一次拍摄（含重拍、插页、重新处理）。无法确认操作对象时不删除任何页。 */
    private fun undoLast() {
        if (restylingStore != null) return toast("正在换风格，完成后可整批撤销")
        val shot = lastShot?.takeIf { it.store === store } ?: return toast("没有可撤销的操作")
        val files = shot.files ?: store.filesOf(shot.captureId, shot.revision)
        if (files.isEmpty() || files.any { store.indexOf(it) < 0 }) return toast("页面已变化，未删除任何页")
        // 删除占位页会让排队中的任务失效，处理结果不会再写回
        if (shot.replaced.isNotEmpty()) {
            if (!store.undoReplaceGroup(files, shot.replaced)) return toast("备份不完整，保留当前页面")
            lastShot = null
            refreshPages()
            toast("已撤销，恢复原页面")
        } else {
            lastShot = null
            files.forEach { store.delete(it) }
            refreshPages()
            toast("已撤销上一次拍摄（${files.size} 页）")
        }
    }

    private fun setNextShot(action: NextShot?) {
        nextShot = action
        binding.pendingBanner.visibility = if (action == null) View.GONE else View.VISIBLE
        binding.pendingBanner.text = when (action) {
            is NextShot.Retake ->
                if (action.pages.size > 1) "下一张将整组替换第 ${action.numbers} 页 · 翻到该跨页后点 拍一张 或按音量键 · 点此取消"
                else "下一张将替换第 ${action.number} 页 · 翻到该页后点 拍一张 或按音量键 · 点此取消"
            is NextShot.Insert -> "下一张将插到第 ${action.index + 1} 页之前 · 点此取消"
            null -> ""
        }
    }

    private fun pageActions(index: Int, page: File) {
        val count = store.pages().size
        if (detector.isRunning) setAuto(false)
        val items = arrayOf("重拍此页", "在此页之前插入", "前移一页", "后移一页", "移到第…页", "换风格（扫描件 / 灰度 / 黑白 / 原图）", "从原图校正边界", "拉直 / 去手指 / 去笔迹", "文字识别 / 朗读", "发送此页", "另存为 JPG / Word / PDF 等")
        MaterialAlertDialogBuilder(this)
            .setTitle("第 ${index + 1} 页")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseRetake(index, page)
                    5 -> showStyles(index, page)
                    6 -> startCorrection(index, page)
                    7,8,9,10 -> {
                        val target = store
                        if (target.indexOf(page) < 0 || target.status(page) !in setOf(PageStatus.READY,PageStatus.REVIEW) ||
                            restylingStore != null) return@setItems toast("请先完成处理并重新打开此页")
                        when (which) {
                            7 -> Retouch(this,page) { bmp ->
                                val copy = withContext(Dispatchers.IO) {
                                    synchronized(target) {
                                        val pos = target.indexOf(page)
                                        check(pos >= 0)
                                        target.save(bmp,pos+1,95)
                                    }
                                }
                                lastShot = LastShot(target,"",0L,emptyList(),listOf(copy))
                                refreshPages()
                                toast("已在原页后插入副本，可撤销")
                            }.show()
                            8 -> desk.open(book,page)
                            else -> output.choose(target,listOf(page),safeFileName(book.name)+"_${index+1}",settings.script,which == 9)
                        }
                    }
                    1 -> {
                        if (detector.isRunning) setAuto(false)
                        setNextShot(NextShot.Insert(store, index))
                    }
                    2 -> movePage(index, index - 1, count)
                    3 -> movePage(index, index + 1, count)
                    4 -> askName("移到第几页（1–$count）", (index + 1).toString()) { text ->
                        val to = text.toIntOrNull()
                        if (to == null || to !in 1..count) toast("请输入 1 到 $count 之间的数字")
                        else movePage(index, to - 1, count)
                    }
                }
            }
            .show()
    }

    /**
     * 重拍入口（C-05）：该页来自一次双页拍摄、同组另一页仍在时，可选整组重拍；
     * 新照片的两页按逻辑页顺序原位替换整组，组外页序不变。
     */
    private fun chooseRetake(index: Int, page: File) {
        if (store.isPending(page)) return toast("此页正在处理，请稍候")
        if (restylingStore === store) return toast("请等待换风格完成再重拍")
        val group = store.groupOf(page).filter { !store.isPending(it) }
        fun start(pages: List<File>) {
            if (detector.isRunning) setAuto(false)
            val first = pages.map { store.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: index
            setNextShot(NextShot.Retake(store, pages, first + 1))
        }
        if (group.size < 2) return start(listOf(page))
        val numbers = group.map { store.indexOf(it) + 1 }.joinToString("、")
        val hint = if (settings.splitSpread) "" else "\n\n当前为单页模式，整组重拍前请先切换到双页模式。"
        MaterialAlertDialogBuilder(this)
            .setTitle("第 ${index + 1} 页来自一次双页拍摄")
            .setMessage("同组页面：第 $numbers 页。整组重拍会用新照片的两页原位替换这两页。$hint")
            .setPositiveButton("整组重拍") { _, _ ->
                if (!settings.splitSpread) toast("请先切换到双页模式再整组重拍")
                else start(group)
            }
            .setNeutralButton("只重拍此页") { _, _ -> start(listOf(page)) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun movePage(from: Int, to: Int, count: Int) {
        if (to !in 0 until count || to == from) return
        store.move(from, to)
        refreshPages()
        binding.thumbs.scrollToPosition(to)
        toast("已移到第 ${to + 1} 页")
    }

    private fun showPage(index: Int, page: File) {
        if (detector.isRunning) setAuto(false)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.absolutePath, opts)
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / sample > 1600) sample *= 2
        val bmp = try {
            BitmapFactory.decodeFile(page.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: OutOfMemoryError) { null } ?: return toast("预览不可用，请稍后重试")
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            setImageBitmap(bmp)
        }
        val mark = store.marks()[page.name]
        val title = if (mark == null) "第 ${index + 1} 页"
        else "第 ${index + 1} 页 · ${PageMarks.label(mark.status)}：${mark.reason ?: ""}".trimEnd('：')
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(iv)
            .setPositiveButton("关闭", null)
            .setNeutralButton("校正 / 更多") { _, _ -> pageActions(index, page) }
            .setNegativeButton("删除此页") { _, _ -> confirmDeletePage(index, page) }
            .show()
    }

    private fun confirmDeletePage(index: Int, page: File) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除第 ${index + 1} 页？")
            .setPositiveButton("删除") { _, _ ->
                if ((nextShot as? NextShot.Retake)?.pages?.contains(page) == true) setNextShot(null)
                store.delete(page)
                refreshPages()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 复核入口（C-04）

    /** 列出待复核与处理失败的页，显示原因；点选后给出可执行的操作。 */
    private fun showReview() {
        val items = store.reviewItems()
        if (items.isEmpty()) return toast("没有待复核的页")
        val labels = items.map { "第 ${it.index + 1} 页 · ${PageMarks.label(it.status)}\n${it.reason}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("待复核 ${items.size} 页")
            .setItems(labels) { _, which -> reviewActions(items[which]) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun reviewActions(item: PageMarks.Item) {
        val page = store.pages().getOrNull(item.index)?.takeIf { it.name == item.name }
            ?: return toast("页面已变化，请重新打开待复核列表")
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        for (a in item.actions) {
            choices += PageMarks.actionLabel(a) to when (a) {
                PageAction.CHECK -> { -> showPage(item.index, page) }
                PageAction.RETRY -> { -> retryPage(item.index, page) }
                PageAction.RETAKE -> { -> chooseRetake(item.index, page) }
            }
        }
        choices += "校正边界（预览后确认）" to { -> startCorrection(item.index, page) }
        if (item.status == PageStatus.REVIEW) {
            choices += "确认无误，清除标记" to { ->
                store.mark(mapOf(page.name to null))
                refreshPages()
                toast("已确认第 ${item.index + 1} 页")
            }
        }
        choices += "删除此页" to { -> confirmDeletePage(item.index, page) }
        MaterialAlertDialogBuilder(this)
            .setTitle("第 ${item.index + 1} 页 · ${item.reason}")
            .setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
            .setNegativeButton("返回") { _, _ -> showReview() }
            .show()
    }

    // ---------------------------------------------------------------- 确认校正（C-08）

    /** 打开校正预览前准备好的数据；error 不为 null 时不能校正。preview 由界面回收。 */
    private class CorrectionDraft(
        val correction: OriginalCorrection? = null,
        val expected: CaptureGroups.Entry? = null,
        val maxEdge: Int = 0,
        val preview: Bitmap? = null,
        val suggestion: PaperFrame? = null,
        val error: String? = null
    )

    /**
     * 复核页的确认校正：后台绑定该页与原图、解码预览并取建议边界，
     * 用户核对或调整后明确确认，才从原图重新取出该页并校正，原位替换（可撤销）。
     */
    private fun startCorrection(index: Int, page: File) {
        if (restylingStore === store) return toast("请等待换风格完成再校正")
        val target = store
        if (target.isPending(page)) return toast("此页正在处理，请稍候")
        if (target.isCorrected(page)) return toast("此页已校正。如需重新调整，请先点「撤销」恢复校正前的页面")
        lifecycleScope.launch {
            val draft = withContext(Dispatchers.IO) { prepareCorrection(target, page) }
            if (isDestroyed || target !== store) {
                draft.preview?.recycle()
                return@launch
            }
            if (draft.error != null) {
                draft.preview?.recycle()
                toast(draft.error)
                return@launch
            }
            showCorrection(index, page, target, draft)
        }
    }

    private fun prepareCorrection(target: PageStore, page: File): CorrectionDraft {
        val expected = target.groups()[page.name]
        val original = target.originalOf(page)
        if (expected == null || original == null) {
            return CorrectionDraft(error = "此页没有原图（旧版页面或原图已清理），无法恢复裁切前的内容，可以重拍此页")
        }
        val correction = OriginalCorrection.open(target, page)
            ?: return CorrectionDraft(error = "页面已变化或正在处理，请稍后重新打开待复核列表")
        val preview = correction.preview() ?: return CorrectionDraft(error = "无法读取此页图片")
        val suggestion = try {
            correction.suggestion(preview)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
        return CorrectionDraft(correction, expected, original.options.maxEdge, preview, suggestion)
    }

    private fun showCorrection(index: Int, page: File, target: PageStore, draft: CorrectionDraft) {
        val preview = draft.preview ?: return
        val pad = (16 * resources.displayMetrics.density).roundToInt()
        val hint = TextView(this).apply {
            text = if (draft.suggestion != null) "黄框为自动建议的页面边界，请核对。拖动四角对准纸张四角，拖动上下边中点贴合弯曲的页边。确认后才会校正，可撤销。"
            else "未能自动找到页面边界，请拖动四角对准纸张四角，拖动上下边中点贴合弯曲的页边。确认后才会校正，可撤销。"
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val editor = FrameEditView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.55f).roundToInt()
            )
            setPage(preview, draft.suggestion)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            addView(editor)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("校正第 ${index + 1} 页")
            .setView(content)
            .setPositiveButton("确认校正") { _, _ ->
                val frame = editor.frame
                if (frame == null) toast("边界无效（四角交叉或过窄），未校正")
                else applyCorrection(index, page, target, draft, frame)
            }
            .setNegativeButton("取消", null)
            .create()
        // 预览图只在对话框里用：确认时边界已取出，校正从原图重新解码，关闭即可回收
        dialog.setOnDismissListener { preview.recycle() }
        dialog.show()
        val ok = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        ok.isEnabled = editor.frame != null
        editor.onFrameChanged = { f -> ok.isEnabled = f != null }
    }

    private fun applyCorrection(index: Int, page: File, target: PageStore, draft: CorrectionDraft, frame: PaperFrame) {
        val correction = draft.correction ?: return
        val expected = draft.expected ?: return
        toast("正在校正第 ${index + 1} 页…")
        lifecycleScope.launch {
            val result: Pair<File?, String?> = withContext(Dispatchers.IO) {
                val rt = Runtime.getRuntime()
                val budget = PageCorrections.budget(rt.maxMemory(), rt.totalMemory() - rt.freeMemory())
                val out = try {
                    correction.render(frame, budget)
                } catch (e: Exception) {
                    return@withContext null to "校正失败（${e.message ?: e.javaClass.simpleName}），已保留原页待复核"
                } catch (_: OutOfMemoryError) {
                    null
                }
                if (out == null) {
                    return@withContext null to (
                        if (!correction.isCurrent()) "页面在校正期间已变化，结果已丢弃"
                        else "无法校正（内存不足或边界无效），已保留原页待复核，可重拍此页"
                        )
                }
                var scaled: Bitmap = out
                try {
                    val (w, h) = PageCorrections.scaledSize(out.width, out.height, draft.maxEdge)
                    if (w != out.width || h != out.height) scaled = Bitmap.createScaledBitmap(out, w, h, true)
                    val file = target.applyCorrection(page, expected, scaled, { correction.isCurrent() }, frame)
                    file to (if (file == null) "页面在校正期间已变化，结果已丢弃" else null)
                } catch (e: Exception) {
                    null to "保存校正结果失败（${e.message ?: e.javaClass.simpleName}），已保留原页"
                } finally {
                    if (scaled !== out) scaled.recycle()
                    out.recycle()
                }
            }
            if (isDestroyed) return@launch
            val file = result.first
            if (file == null) {
                toast(result.second ?: "未校正")
                return@launch
            }
            val revision = target.groups()[file.name]?.revision
            if (revision != null) lastShot = LastShot(target, expected.captureId, revision, listOf(page))
            if (target === store) {
                refreshPages()
                val pos = store.indexOf(file)
                if (pos >= 0) binding.thumbs.scrollToPosition(pos)
            }
            toast("已校正第 ${index + 1} 页。不满意可点「撤销」恢复原页")
        }
    }

    // ---------------------------------------------------------------- 单页 / 双页与分割线

    private fun toggleSpreadMode() {
        MaterialAlertDialogBuilder(this).setTitle("扫描模式")
            .setItems(arrayOf("自动判断单页或双页", "单页 · 文件与票据", "双页 · 展开的书")) { _, n ->
                settings.detectLayout = n == 0
                settings.splitSpread = n == 2
                if (n == 0) { settings.autoCrop = true; settings.splitAt = 0.5f }
                updateSplitUi()
            }.show()
    }

    private fun resetSplit() {
        settings.splitAt = 0.5f
        updateSplitUi()
        toast(if (settings.autoCrop) "已恢复自动识别书脊" else "分割线已复位到正中")
    }

    private fun updateSplitUi() {
        val spread = settings.splitSpread
        binding.btnMode.text = if (settings.detectLayout) "自动判页" else getString(if (spread) R.string.mode_double else R.string.mode_single)
        binding.btnResetSplit.visibility = if (spread) View.VISIBLE else View.GONE
        binding.splitOverlay.spread = spread
        binding.splitOverlay.frames = emptyList()
        binding.splitOverlay.visibility = if (spread || settings.autoCrop) View.VISIBLE else View.GONE
        binding.splitOverlay.configure(uprightAspect(), settings.extraRotation, settings.splitAt)
    }

    /** 正向原图的宽/高。取自拍照用例的实际分辨率，未就绪时按 4:3 竖拍估计。 */
    private fun uprightAspect(): Float {
        val info = imageCapture?.resolutionInfo ?: return 3f / 4f
        val size = info.resolution
        if (size.width <= 0 || size.height <= 0) return 3f / 4f
        val swap = info.rotationDegrees % 180 != 0
        val w = if (swap) size.height else size.width
        val h = if (swap) size.width else size.height
        return w.toFloat() / h
    }

    private fun showSplitToast(s: Float) {
        val left = (s * 100).roundToInt()
        toast("分割位置：左 $left% · 右 ${100 - left}%")
    }

    // ---------------------------------------------------------------- 书架

    private fun showBookshelf() {
        val all = books.books()
        val labels = all.map { b ->
            val mark = if (b.id == book.id) "● " else ""
            "$mark${b.name}（${b.pages.pages().size} 页）"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("书架")
            .setItems(labels) { _, which -> openBook(all[which]) }
            .setPositiveButton("新建一本") { _, _ -> askName("新建一本书", books.defaultName()) { name -> openBook(books.create(name)) } }
            .setNeutralButton("管理当前书") { _, _ -> manageCurrentBook() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun openBook(target: BookStore.Book) {
        if (detector.isRunning) setAuto(false)
        setNextShot(null)
        book = target
        books.setCurrent(target)
        resumeQueue(target.pages)
        refreshPages(scrollToEnd = true)
    }

    private fun manageCurrentBook() {
        MaterialAlertDialogBuilder(this)
            .setTitle("《${book.name}》")
            .setItems(arrayOf("重命名", "删除这本书")) { _, which ->
                if (which == 0) {
                    askName("重命名", book.name) { name ->
                        book = books.rename(book, name)
                        refreshPages()
                    }
                } else {
                    confirmDeleteBook()
                }
            }
            .show()
    }

    private fun confirmDeleteBook() {
        val n = store.pages().size
        MaterialAlertDialogBuilder(this)
            .setTitle("删除《${book.name}》？")
            .setMessage("将永久删除这本书已扫描的 $n 页。如需保留，请先导出。")
            .setPositiveButton("删除") { _, _ ->
                if (detector.isRunning) setAuto(false)
                setNextShot(null)
                lastShot = null
                books.delete(book)
                book = books.current()
                refreshPages(scrollToEnd = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun askName(title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(initial)
            setSelectAllOnFocus(true)
        }
        val pad = (20 * resources.displayMetrics.density).roundToInt()
        val box = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("确定") { _, _ -> onOk(input.text.toString().trim().ifBlank { initial }) }
            .setNegativeButton("取消", null)
            .show()
        input.requestFocus()
    }

    // ---------------------------------------------------------------- 导出

    /** 点「完成」：先检查页面完整性，有问题先告知用户，再选择导出格式。 */
    private fun chooseExport() {
        if (exporting) return toast("正在导出，请稍候")
        if (restylingStore === store) return toast("请等待换风格完成再导出")
        val pages = store.pages()
        if (pages.isEmpty()) return toast("还没有页面可导出")
        if (detector.isRunning) setAuto(false)
        lifecycleScope.launch {
            val problems = withContext(Dispatchers.IO) {
                val marks = store.marks()
                ExportCheck.problems(pages.map { pageInfo(it, marks[it.name]?.status) })
            }
            if (problems.isEmpty()) {
                pickFormat(pages, skipped = 0)
                return@launch
            }
            val bad = problems.map { it.index }.toSet()
            val rest = pages.filterIndexed { i, _ -> i !in bad }
            val builder = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("有 ${problems.size} 页无法导出")
                .setMessage(ExportCheck.describe(problems) + "。\n\n可以先取消，在「更多 → 待复核」重新处理、重拍或删除这些页；也可以跳过它们导出其余 ${rest.size} 页。")
                .setNegativeButton("取消", null)
            if (rest.isNotEmpty()) {
                builder.setPositiveButton("跳过并导出") { _, _ -> pickFormat(rest, skipped = problems.size) }
            }
            builder.show()
        }
    }

    private fun pageInfo(f: File, status: PageStatus?): ExportCheck.PageInfo {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (f.exists()) BitmapFactory.decodeFile(f.absolutePath, opts)
        return ExportCheck.PageInfo(
            f.exists(), f.length(), opts.outWidth, opts.outHeight,
            failed = status == PageStatus.FAILED,
            pending = status == PageStatus.QUEUED || status == PageStatus.PROCESSING
        )
    }

    private var exportSkipped = 0

    private fun pickFormat(pages: List<File>, skipped: Int) {
        exportSnapshot = pages
        exportSkipped = skipped
        val name = safeFileName(book.name) + "_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        MaterialAlertDialogBuilder(this)
            .setTitle("导出 ${pages.size} 页为")
            .setItems(arrayOf("PDF 文件", "图片压缩包（ZIP）", "可搜索 PDF · ${settings.script.label}", "原始照片 ZIP", "另存为 Word / TXT / 图片等", "分享 / 发送到电脑", "选择页码范围")) { _, which ->
                when (which) {
                    4 -> output.choose(store,pages,name,settings.script,false)
                    5 -> MaterialAlertDialogBuilder(this).setTitle("发送到电脑")
                        .setMessage("选择格式后，可用蓝牙、快速分享、已配置的电脑同步目录或网盘链接。请核对接收端及访问权限。")
                        .setPositiveButton("选择格式") { _, _ -> output.choose(store,pages,name,settings.script,true) }
                        .setNegativeButton("取消",null).show()
                    6 -> askName("可用页序号，例如 1-3,5", "1-${pages.size}") { input ->
                        val selection = runCatching { TextDocument.range(input,pages.size).map { pages[it] } }.getOrNull()
                        if (selection == null) toast("页码范围无效")
                        else MaterialAlertDialogBuilder(this).setTitle("已选 ${selection.size} 页")
                            .setItems(arrayOf("另存为", "分享 / 发送到电脑")) { _, method ->
                                output.choose(store,selection,name,settings.script,method == 1)
                            }.show()
                    }
                    0 -> createPdf.launch("$name.pdf")
                    1 -> createZip.launch("$name.zip")
                    3 -> createOriginalsZip.launch("${name}_原始照片.zip")
                    2 -> MaterialAlertDialogBuilder(this)
                        .setTitle("为本次导出识别文字")
                        .setMessage("使用随包 ML Kit 在本机逐页识别，应用无联网权限。可搜索文字可能有误，请核对原图。识别比普通导出耗时更长。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("继续") { _, _ -> createSearchablePdf.launch("${name}_OCR.pdf") }
                        .show()
                }
            }
            .show()
    }

    /** 导出原始照片：拍摄时保存的正向原图（未裁边、未增强），用于对比效果和排查问题。 */
    private fun exportOriginals(uri: Uri) {
        val pages = exportSnapshot
        val target = store
        if (pages.isEmpty()) return
        exporting = true
        binding.statusText.text = "正在导出原始照片…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val files = target.originalFiles(pages)
                    check(files.isNotEmpty()) { "这些页没有保存原始照片（v1.1.99 之前拍摄的页没有原图）" }
                    val out = contentResolver.openOutputStream(uri) ?: error("无法写入所选位置")
                    out.use { os ->
                        Exporter.writeZip(files, os, { done ->
                            runOnUiThread { binding.statusText.text = "正在导出原始照片 $done/${files.size}" }
                        }, "photo")
                    }
                    files.size
                }.onFailure { runCatching { DocumentsContract.deleteDocument(contentResolver, uri) } }
            }
            exporting = false
            exportSnapshot = emptyList()
            updateStatusIdle()
            result.onSuccess { n -> toast("已导出 $n 张原始照片") }
                .onFailure { toast("导出原始照片失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }

    // ---------------------------------------------------------------- 诊断日志

    private fun deviceLine(): String {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        return "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE}" +
            " (API ${android.os.Build.VERSION.SDK_INT}) / BookScanner $version"
    }

    /** 启动时发现上次以来有新的崩溃记录：提示导出诊断日志。 */
    private fun offerCrashReport() {
        val prefs = getSharedPreferences("crash", MODE_PRIVATE)
        val seen = prefs.getLong("seen", 0L)
        val logs = CrashLog.logs(filesDir)
        val fresh = CrashLog.newerThan(logs, seen)
        if (logs.isNotEmpty()) prefs.edit().putLong("seen", System.currentTimeMillis()).apply()
        if (fresh == 0) return
        MaterialAlertDialogBuilder(this)
            .setTitle("上次 App 意外退出")
            .setMessage("已在本机记录出错位置（共 $fresh 次，不含页面内容）。可以导出诊断日志发给开发者排查；以后也可在「更多 → 导出诊断日志」导出。")
            .setPositiveButton("导出") { _, _ ->
                createDiagnostics.launch("BookScanner诊断_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date()) + ".txt")
            }
            .setNegativeButton("以后再说", null)
            .show()
    }

    private fun exportDiagnostics(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val rt = Runtime.getRuntime()
                    val header = "BookScanner 诊断日志\n设备：${deviceLine()}\n" +
                        "内存：已用 ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB / 上限 ${rt.maxMemory() shr 20} MB\n" +
                        "可用存储：${filesDir.usableSpace shr 20} MB\n" +
                        "设置：扫描效果 ${settings.scanMode}，自动裁边 ${settings.autoCrop}，双页 ${settings.splitSpread}，" +
                        "分辨率上限 ${settings.maxEdge}"
                    val out = contentResolver.openOutputStream(uri) ?: error("无法写入所选位置")
                    out.use { it.write(CrashLog.report(header, CrashLog.logs(filesDir)).toByteArray()) }
                }
            }
            result.onSuccess { toast("诊断日志已导出") }
                .onFailure { toast("导出失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }

    private fun export(uri: Uri, pdf: Boolean, searchable: Boolean = false) {
        var emptyPages = 0
        val pages = exportSnapshot
        if (pages.isEmpty()) return
        val skipped = exportSkipped
        exporting = true
        if (detector.isRunning) setAuto(false)
        binding.statusText.text = "正在导出 0/${pages.size}"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val out = contentResolver.openOutputStream(uri)
                        ?: error("无法写入所选位置")
                    out.use { os ->
                        val progress: (Int) -> Unit = { done ->
                            runOnUiThread { binding.statusText.text = "正在导出 $done/${pages.size}" }
                        }
                        when {
                            searchable -> emptyPages = Exporter.searchable(pages, os, settings.script, progress)
                            pdf -> Exporter.writePdf(pages, os, progress)
                            else -> Exporter.writeZip(pages, os, progress)
                        }
                    }
                }.onFailure {
                    // 中断时删除写了一半的文件，避免留下打不开的 PDF/ZIP；原页面不受影响
                    runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                }
            }
            exporting = false
            exportSnapshot = emptyList()
            updateStatusIdle()
            result.onSuccess {
                val note = if (emptyPages > 0) "，其中 $emptyPages 页未识别出文字" else ""
                val omitted = if (skipped > 0) "（跳过 $skipped 页）" else ""
                toast("导出完成：${pages.size} 页$omitted$note")
            }.onFailure {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("导出失败")
                    .setMessage("${it.message ?: it.javaClass.simpleName}\n\n不完整的导出文件已删除，扫描的页面都还在，可以重新导出。")
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
    }

    // ---------------------------------------------------------------- 设置

    private fun applySettings() {
        detector.motionThreshold = settings.motionThreshold
        detector.stableMillis = settings.stableMillis
    }

    private fun showSettings() {
        val d = DialogSettingsBinding.inflate(layoutInflater)

        fun sensLabel(p: Int) { d.labelSensitivity.text = "翻页灵敏度：${p + 1}（越大越灵敏）" }
        fun stableLabel(p: Int) { d.labelStable.text = "稳定等待时间：${(300 + p * 100) / 1000f} 秒" }
        fun rotLabel(p: Int) { d.labelRotation.text = "输出旋转：${p * 90}°" }
        fun resLabel(p: Int) { d.labelResolution.text = "保存分辨率（长边）：${ScanSettings.resolutionLabel(p)}" }

        d.seekSensitivity.progress = settings.sensitivity - 1
        d.seekStable.progress = ((settings.stableMillis - 300) / 100).toInt()
        d.seekRotation.progress = settings.extraRotation / 90
        d.seekResolution.progress = settings.resolutionIndex
        d.switchDetect.isChecked = settings.detectLayout
        d.switchSplit.isChecked = settings.splitSpread
        d.switchSplit.isEnabled = !d.switchDetect.isChecked
        d.switchAutoCrop.isEnabled = !d.switchDetect.isChecked
        d.switchDetect.setOnCheckedChangeListener { _, enabled ->
            if (enabled) {
                d.switchSplit.isChecked = false
                d.switchAutoCrop.isChecked = true
            }
            d.switchSplit.isEnabled = !enabled
            d.switchAutoCrop.isEnabled = !enabled
        }
        d.switchRightFirst.isChecked = settings.rightFirst
        d.switchSound.isChecked = settings.sound
        d.switchAutoCrop.isChecked = settings.autoCrop
        val modeButtons = listOf(d.radioScanColor, d.radioScanGray, d.radioScanBw, d.radioScanOriginal)
        ScanSettings.SCAN_MODES.forEachIndexed { i, mode -> modeButtons[i].text = ScanSettings.scanModeLabel(mode) }
        modeButtons[ScanSettings.SCAN_MODES.indexOf(settings.scanMode).coerceAtLeast(0)].isChecked = true

        sensLabel(d.seekSensitivity.progress)
        stableLabel(d.seekStable.progress)
        rotLabel(d.seekRotation.progress)
        resLabel(d.seekResolution.progress)

        d.seekSensitivity.onChange(::sensLabel)
        d.seekStable.onChange(::stableLabel)
        d.seekRotation.onChange(::rotLabel)
        d.seekResolution.onChange(::resLabel)

        MaterialAlertDialogBuilder(this)
            .setTitle("扫描设置")
            .setView(d.root)
            .setPositiveButton("保存") { _, _ ->
                settings.sensitivity = d.seekSensitivity.progress + 1
                settings.stableMillis = 300L + d.seekStable.progress * 100L
                settings.extraRotation = d.seekRotation.progress * 90
                settings.resolutionIndex = d.seekResolution.progress
                settings.detectLayout = d.switchDetect.isChecked
                settings.splitSpread = d.switchSplit.isChecked
                settings.rightFirst = d.switchRightFirst.isChecked
                settings.sound = d.switchSound.isChecked
                settings.autoCrop = d.switchAutoCrop.isChecked
                val picked = modeButtons.indexOfFirst { it.isChecked }
                if (picked >= 0) settings.scanMode = ScanSettings.SCAN_MODES[picked]
                applySettings()
                updateSplitUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun SeekBar.onChange(block: (Int) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = block(progress)
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    // ---------------------------------------------------------------- 杂项

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val topPad = binding.topBar.paddingTop
        val bottomPad = binding.bottomPanel.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.updatePadding(top = topPad + bars.top)
            binding.bottomPanel.updatePadding(bottom = bottomPad + bars.bottom)
            insets
        }
    }

    private fun safeFileName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').take(40).ifBlank { "扫描" }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

internal fun populateMoreMenu(menu: android.view.Menu, flagged: Int, torchOn: Boolean) {
    if (flagged > 0) menu.add(0, 4, 0, "待复核（$flagged 页）")
    menu.add(0, 1, 1, if (torchOn) "关闭补光" else "打开补光")
    menu.add(0, 2, 2, "书架")
    menu.add(0, 3, 3, "扫描设置")
    menu.add(0, 5, 4, "全书换风格")
    menu.add(0, 6, 5, "导出诊断日志")
    menu.add(0, 7, 6, "导入图片 / PDF（可多选）")
}
