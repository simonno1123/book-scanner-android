package app.bookscanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import android.widget.ImageView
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: ScanSettings
    private lateinit var store: PageStore
    private lateinit var adapter: ThumbAdapter
    private lateinit var detector: PageTurnDetector

    private lateinit var analysisExecutor: ExecutorService
    private lateinit var captureExecutor: ExecutorService

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var torchOn = false
    private var exporting = false
    private val capturing = AtomicBoolean(false)
    private val shutter = MediaActionSound()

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

    private val createPdf =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            if (uri != null) export(uri, pdf = true)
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

        settings = ScanSettings(this)
        store = PageStore(File(filesDir, "pages"))
        analysisExecutor = Executors.newSingleThreadExecutor()
        captureExecutor = Executors.newSingleThreadExecutor()

        detector = PageTurnDetector(
            onLevel = { level, threshold, state -> runOnUiThread { showLevel(level, threshold, state) } },
            onTrigger = { runOnUiThread { capture() } }
        )
        applySettings()

        adapter = ThumbAdapter(store::thumbFor) { index, page -> showPage(index, page) }
        binding.thumbs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.thumbs.adapter = adapter

        binding.btnAuto.setOnClickListener { toggleAuto() }
        binding.btnShot.setOnClickListener { capture() }
        binding.btnUndo.setOnClickListener { undoLast() }
        binding.btnExport.setOnClickListener { chooseExport() }
        binding.btnSettings.setOnClickListener { showSettings() }
        binding.btnClear.setOnClickListener { confirmClear() }
        binding.btnTorch.setOnClickListener { toggleTorch() }
        setupTapToFocus()

        shutter.load(MediaActionSound.SHUTTER_CLICK)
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

                val preview = Preview.Builder().build()
                preview.setSurfaceProvider(binding.previewView.surfaceProvider)

                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(rotation)
                    .build()

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor, detector)

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis
                )
                imageCapture = capture
                updateStatusIdle()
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
        binding.btnTorch.text = if (torchOn) "关补光" else getString(R.string.torch)
    }

    // ---------------------------------------------------------------- 自动扫描

    private fun toggleAuto() = setAuto(!detector.isRunning)

    private fun setAuto(on: Boolean) {
        if (on) {
            if (imageCapture == null) {
                toast("相机还没准备好")
                return
            }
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
            PageTurnDetector.State.IDLE -> "已暂停 · 可手动拍或按音量键"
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
        val ic = imageCapture ?: return
        if (!capturing.compareAndSet(false, true)) return

        // 每次拍照前同步一下当前屏幕方向
        binding.previewView.display?.rotation?.let { ic.targetRotation = it }
        flash()
        if (settings.sound) shutter.play(MediaActionSound.SHUTTER_CLICK)

        val extraRotation = settings.extraRotation
        val split = settings.splitSpread
        val rightFirst = settings.rightFirst
        val maxEdge = settings.maxEdge

        ic.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                var saved = 0
                var error: String? = null
                try {
                    val rotation = (image.imageInfo.rotationDegrees + extraRotation) % 360
                    val raw = image.toBitmap()
                    image.close()
                    val upright = rotate(raw, rotation)
                    val parts = if (split) splitHalves(upright, rightFirst) else listOf(upright)
                    for (part in parts) {
                        val scaled = limitSize(part, maxEdge)
                        store.save(scaled)
                        if (scaled !== part) scaled.recycle()
                        if (part !== upright) part.recycle()
                        saved++
                    }
                    upright.recycle()
                } catch (t: Throwable) {
                    error = t.message ?: t.javaClass.simpleName
                } finally {
                    image.close() // 重复 close 是安全的
                }
                runOnUiThread { onCaptureDone(saved, error) }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { onCaptureDone(0, exception.message) }
            }
        })
    }

    private fun onCaptureDone(saved: Int, error: String?) {
        capturing.set(false)
        detector.onCaptureFinished()
        if (error != null) toast("拍摄失败：$error")
        if (saved > 0) refreshPages(scrollToEnd = true)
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

    private fun splitHalves(src: Bitmap, rightFirst: Boolean): List<Bitmap> {
        val half = src.width / 2
        val left = Bitmap.createBitmap(src, 0, 0, half, src.height)
        val right = Bitmap.createBitmap(src, half, 0, src.width - half, src.height)
        return if (rightFirst) listOf(right, left) else listOf(left, right)
    }

    private fun limitSize(src: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = max(src.width, src.height)
        if (maxEdge <= 0 || longEdge <= maxEdge) return src
        val scale = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            src, max(1, (src.width * scale).roundToInt()), max(1, (src.height * scale).roundToInt()), true
        )
    }

    // ---------------------------------------------------------------- 页面管理

    private fun refreshPages(scrollToEnd: Boolean = false) {
        val pages = store.pages()
        adapter.submit(pages)
        binding.pageCount.text = "${pages.size} 页"
        if (scrollToEnd && pages.isNotEmpty()) binding.thumbs.scrollToPosition(pages.size - 1)
    }

    private fun undoLast() {
        val last = store.pages().lastOrNull() ?: return toast("还没有页面")
        store.delete(last)
        refreshPages(scrollToEnd = true)
        toast("已删除最后一页")
    }

    private fun showPage(index: Int, page: File) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.absolutePath, opts)
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / sample > 1600) sample *= 2
        val bmp = BitmapFactory.decodeFile(
            page.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }
        )
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            setImageBitmap(bmp)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("第 ${index + 1} 页")
            .setView(iv)
            .setPositiveButton("关闭", null)
            .setNegativeButton("删除此页") { _, _ ->
                store.delete(page)
                refreshPages()
            }
            .show()
    }

    private fun confirmClear() {
        val n = store.pages().size
        if (n == 0) return toast("当前没有页面")
        MaterialAlertDialogBuilder(this)
            .setTitle("开始扫描新书？")
            .setMessage("将删除当前已扫描的 $n 页。如需保留，请先导出。")
            .setPositiveButton("删除并开始") { _, _ ->
                setAuto(false)
                store.clear()
                refreshPages()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------------------------------------------------------- 导出

    private fun chooseExport() {
        if (store.pages().isEmpty()) return toast("还没有页面可导出")
        if (exporting) return toast("正在导出，请稍候")
        val name = "扫描_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        MaterialAlertDialogBuilder(this)
            .setTitle("导出为")
            .setItems(arrayOf("PDF 文件", "图片压缩包（ZIP）")) { _, which ->
                if (which == 0) createPdf.launch("$name.pdf") else createZip.launch("$name.zip")
            }
            .show()
    }

    private fun export(uri: Uri, pdf: Boolean) {
        val pages = store.pages()
        if (pages.isEmpty()) return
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
                        if (pdf) Exporter.writePdf(pages, os, progress)
                        else Exporter.writeZip(pages, os, progress)
                    }
                }
            }
            exporting = false
            updateStatusIdle()
            result.onSuccess { toast("导出完成：${pages.size} 页") }
                .onFailure { toast("导出失败：${it.message}") }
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
        d.switchSplit.isChecked = settings.splitSpread
        d.switchRightFirst.isChecked = settings.rightFirst
        d.switchSound.isChecked = settings.sound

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
                settings.splitSpread = d.switchSplit.isChecked
                settings.rightFirst = d.switchRightFirst.isChecked
                settings.sound = d.switchSound.isChecked
                applySettings()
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

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
