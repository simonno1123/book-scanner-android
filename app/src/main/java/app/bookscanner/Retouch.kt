package app.bookscanner

import android.graphics.*
import android.view.MotionEvent
import android.widget.*
import androidx.lifecycle.lifecycleScope
import app.bookscanner.PaperTools.Filter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.*

/** The same normalized strokes and mask are used at preview and export scale. */
internal class Retouch(private val host: MainActivity, private val page: File, private val saved: suspend (Bitmap) -> Unit) {
    private val strokes = mutableListOf<Path>()
    private var filter = Filter.NONE
    private var degrees = 0f
    private var turns = 0
    private lateinit var sample: Bitmap
    private lateinit var pixels: IntArray
    private val mask by lazy { PaperTools.fingerMask(pixels,sample.width,sample.height) }

    private fun decode(edge: Int): Bitmap {
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.path,opt)
        opt.inJustDecodeBounds = false
        opt.inMutable = true
        opt.inSampleSize = 1
        while (max(opt.outWidth,opt.outHeight) / opt.inSampleSize > edge) opt.inSampleSize *= 2
        return checkNotNull(BitmapFactory.decodeFile(page.path,opt))
    }

    private fun erase(canvas: Canvas,w: Int,h: Int) {
        canvas.save()
        canvas.scale(w.toFloat(),h.toFloat())
        val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 0.022f
        }
        strokes.forEach { canvas.drawPath(it,brush) }
        canvas.restore()
    }

    private fun filterBitmap(b: Bitmap) {
        if (filter == Filter.NONE) return
        val w = b.width
        val h = b.height
        val row = IntArray(w)
        val fingers = if (filter == Filter.FINGERS) mask else null
        for (y in 0 until h) {
            b.getPixels(row,0,w,0,y,w,1)
            for (x in row.indices) {
                row[x] = if (fingers != null && fingers[(y*sample.height/h)*sample.width+x*sample.width/w])
                    Color.WHITE else PaperTools.adjust(row[x], filter)
            }
            b.setPixels(row,0,w,0,y,w,1)
        }
    }

    private fun transform(w: Int,h: Int): Pair<Matrix, RectF> {
        val matrix = Matrix().apply { setRotate(degrees + 90*turns) }
        val box = RectF(0f,0f,w.toFloat(),h.toFloat())
        matrix.mapRect(box)
        matrix.postTranslate(-box.left,-box.top)
        return matrix to box
    }

    private fun render(): Bitmap {
        val b = decode(6400)
        try {
            filterBitmap(b)
            erase(Canvas(b),b.width,b.height)
            if (degrees == 0f && turns == 0) return b
            val (matrix, rect) = transform(b.width,b.height)
            val output = Bitmap.createBitmap(ceil(rect.width()).toInt(),ceil(rect.height()).toInt(),Bitmap.Config.ARGB_8888)
            Canvas(output).apply {
                drawColor(Color.WHITE)
                drawBitmap(b,matrix,Paint(Paint.FILTER_BITMAP_FLAG))
            }
            b.recycle()
            return output
        } catch (t: Throwable) { b.recycle(); throw t }
    }

    fun show() {
        val box = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        val view = ImageView(host).apply { scaleType = ImageView.ScaleType.MATRIX }
        val label = TextView(host).apply { gravity = android.view.Gravity.CENTER }
        val seek = SeekBar(host).apply { max = 120; progress = 60 }
        val spinner = Spinner(host)
        val sw = (host.resources.displayMetrics.heightPixels*0.36f).toInt()
        box.addView(view,LinearLayout.LayoutParams(-1,sw))
        box.addView(spinner)
        box.addView(label)
        box.addView(seek)
        val row = LinearLayout(host)
        box.addView(row)
        try {
            sample = decode(840)
            pixels = IntArray(sample.width*sample.height)
            sample.getPixels(pixels,0,sample.width,0,0,sample.width,sample.height)
        } catch (_: Throwable) { return message("无法读取页面") }
        val preview = sample.copy(Bitmap.Config.ARGB_8888,true) ?: return message("无法创建预览")
        view.setImageBitmap(preview)
        fun pose() {
            val (matrix, bounds) = transform(preview.width,preview.height)
            val scale = min(view.width / bounds.width(),view.height / bounds.height())
            matrix.postScale(scale,scale)
            matrix.postTranslate((view.width-bounds.width()*scale)/2,(view.height-bounds.height()*scale)/2)
            view.imageMatrix = matrix
            label.text = "倾斜 $degrees°  ·  直接涂抹可擦除"
        }
        fun refresh() {
            Canvas(preview).drawBitmap(sample,0f,0f,null)
            filterBitmap(preview)
            erase(Canvas(preview),preview.width,preview.height)
            view.invalidate()
        }
        view.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> pose() }
        spinner.adapter = ArrayAdapter(host,android.R.layout.simple_spinner_dropdown_item, Filter.entries.map { it.label })
        spinner.onItemSelectedListener = object: AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, index: Int, id: Long) {
                filter = Filter.entries[index]
                refresh()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        seek.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, p: Int, user: Boolean) { degrees = (p-60)/4f; pose() }
            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {}
        })
        view.setOnTouchListener { v, event ->
            val point = floatArrayOf(event.x,event.y)
            Matrix().apply { view.imageMatrix.invert(this); mapPoints(point) }
            val x = point[0]/preview.width
            val y = point[1]/preview.height
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    strokes += Path().apply { moveTo(x,y); rLineTo(0.0001f,0f) }
                }
                MotionEvent.ACTION_MOVE -> strokes.lastOrNull()?.lineTo(x,y)
                else -> v.parent.requestDisallowInterceptTouchEvent(false)
            }
            erase(Canvas(preview),preview.width,preview.height)
            view.invalidate()
            true
        }
        fun button(title: String, action: () -> Unit) {
            row.addView(Button(host).apply {
                text = title; setPadding(3,0,3,0)
                setOnClickListener { action() }
            },LinearLayout.LayoutParams(0,-2,1f))
        }
        button("拉直") {
            val angle = PaperTools.straighten(pixels,sample.width,sample.height)
            seek.progress = 60+(angle*4).roundToInt()
            if (angle == 0f) message("未发现明显倾斜，可手动微调")
        }
        button("转 90°") { turns = (turns+1)%4; pose() }
        button("撤一笔") { strokes.removeLastOrNull(); refresh() }
        MaterialAlertDialogBuilder(host).setTitle("清理副本 · 保留原页")
            .setView(ScrollView(host).apply { addView(box) })
            .setMessage("请核对印章、插图与正文。清理不会恢复遮挡的文字。")
            .setNegativeButton("取消",null)
            .setPositiveButton("插入副本") { _, _ ->
                val wait = MaterialAlertDialogBuilder(host).setMessage("正在生成副本…").setCancelable(false).show()
                host.lifecycleScope.launch {
                    try {
                        val b = withContext(Dispatchers.Default) { render() }
                        try { saved(b) } finally { b.recycle() }
                    } catch (_: Throwable) { message("生成失败，原页已保留") }
                    finally { wait.dismiss() }
                }
            }.show()
    }
    private fun message(text: String) = Toast.makeText(host,text,Toast.LENGTH_LONG).show()
}
