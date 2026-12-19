package app.bookscanner

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import app.bookscanner.processing.OfflineChineseOcr
import app.bookscanner.processing.PageStatus
import app.bookscanner.processing.Script
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import kotlinx.coroutines.*

internal class ReadingDesk(private val host: MainActivity, private val settings: ScanSettings) {
    private var voice: TextToSpeech? = null
    fun stop() { voice?.shutdown(); voice = null }
    private fun dialog() = MaterialAlertDialogBuilder(host)
    private fun toast(s: String) = Toast.makeText(host, s, Toast.LENGTH_LONG).show()
    private fun column() = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (resources.displayMetrics.density * 15).toInt()
        setPadding(pad, 0, pad, 0)
    }
    private fun LinearLayout.buttons(vararg items: Pair<String, () -> Unit>) {
        val row = LinearLayout(host)
        for ((label, action) in items) row.addView(Button(host).apply {
            text = label
            minWidth = 0
            setPadding(3,0,3,0)
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(row)
    }
    fun menu(book: BookStore.Book) {
        val pages = book.pages.pages()
        dialog().setTitle("文字中心").setItems(arrayOf("识别全书 · 跳过已保存的文字", "按页校对、复制和朗读",
            "搜索整个书架", "识别和朗读语言 · " + settings.script.label)) { _, which ->
            when {
                which == 3 -> dialog().setTitle("离线文字识别").setItems(Script.entries.map { it.label }.toTypedArray()) { _, n ->
                    settings.script = Script.entries[n]
                    toast("新识别使用" + settings.script.label + "，已保存文字保持不变")
                }.show()
                which == 2 -> search()
                pages.isEmpty() -> toast("请先拍摄或导入")
                which == 0 -> recognize(book, pages)
                else -> list(book, pages)
            }
        }.show()
    }
    private fun list(book: BookStore.Book, pages: List<File>) {
        dialog().setTitle(book.name).setItems(Array(pages.size) { "第 " + (it+1) + " 页" }) { _, i ->
            open(book, pages[i])
        }.show()
    }
    fun open(book: BookStore.Book, page: File) = recognize(book, listOf(page))

    private fun recognize(book: BookStore.Book, pages: List<File>, refresh: Boolean = false) {
        val script = settings.script
        val progress = dialog().setTitle("离线识别 · " + script.label).setMessage("准备中")
            .setNegativeButton("停止", null).show()
        val job = host.lifecycleScope.launch {
            try {
                var skipped = 0
                val value = withContext(Dispatchers.IO) {
                    val store = book.pages
                    val marks = store.marks()
                    var last = ""
                    OfflineChineseOcr(script).use { ocr ->
                        for ((i, page) in pages.withIndex()) {
                            ensureActive()
                            withContext(Dispatchers.Main) { progress.setMessage("第 ${i+1} / ${pages.size} 页") }
                            if (marks[page.name]?.status in setOf(PageStatus.QUEUED, PageStatus.PROCESSING, PageStatus.FAILED)) {
                                skipped++
                                continue
                            }
                            val saved = if (refresh) null else store.text(page)
                            last = saved ?: ocr.text(page).also {
                                ensureActive()
                                if (!refresh && it.isNotBlank()) store.saveText(page,it)
                            }
                        }
                    }
                    last
                }
                progress.dismiss()
                if (pages.size == 1) {
                    if (skipped > 0) toast("请等待此页处理完成或重新处理")
                    else editor(book, pages.single(), value)
                } else {
                    toast("已处理 ${pages.size-skipped} 页，跳过 $skipped 页。已有校订保留。")
                    list(book,pages)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { toast(e.message ?: "识别失败") }
            catch (_: OutOfMemoryError) { toast("内存不足，请先降低页面分辨率") }
            finally { progress.dismiss() }
        }
        progress.setOnDismissListener { if (job.isActive) job.cancel() }
    }

    private fun editor(book: BookStore.Book, page: File, content: String) {
        val store = book.pages
        val pages = store.pages()
        val index = pages.indexOf(page)
        if (index < 0) return toast("此页已改变")
        val edit = EditText(host).apply {
            setText(content)
            hint = "未识别到文字，可手动输入"
            minLines = 4
            maxLines = 10
            textSize = 16f
            setHorizontallyScrolling(false)
        }
        val box = column()
        box.addView(edit)
        lateinit var panel: AlertDialog
        fun save(): Boolean = runCatching {
            store.saveText(page, edit.text.toString())
        }.onFailure { toast("保存失败，" + it.message) }.isSuccess
        fun move(delta: Int) {
            val target = pages.getOrNull(index+delta) ?: return toast("已经到头了")
            if (save()) { panel.dismiss(); open(book, target) }
        }
        box.buttons("复制" to {
            host.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("页文", edit.text.toString()))
            toast("已复制")
        }, "朗读" to { read(edit.text.toString()) }, "分享" to {
            val value = edit.text.toString()
            if (value.length > 80000) toast("文字过长，请导出 TXT 文件")
            else host.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, value)
            }, "分享本页文字"))
        })
        box.buttons("上一页" to { move(-1) }, "重识别" to {
            dialog().setMessage("重新识别会替换编辑框内容，保存后才覆盖原有校订。")
                .setPositiveButton("继续") { _, _ -> panel.dismiss(); recognize(book, listOf(page), true) }
                .setNegativeButton("取消", null).show()
        }, "下一页" to { move(1) })
        panel = dialog().setTitle("${book.name} · ${index+1}/${pages.size}")
            .setView(ScrollView(host).apply { addView(box) }).setCancelable(false)
            .setPositiveButton("保存",null).setNegativeButton("放弃",null).show()
        panel.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (save()) panel.dismiss() }
    }

    private data class Hit(val book: BookStore.Book, val page: File, val title: String)
    private fun search() {
        val query = EditText(host).apply { hint = "只搜索已识别的页面" }
        dialog().setTitle("搜索书架").setView(query).setNegativeButton("取消",null)
            .setPositiveButton("搜索") { _, _ ->
                val term = query.text.toString().trim()
                if (term.isEmpty()) return@setPositiveButton
                host.lifecycleScope.launch {
                    val hits = withContext(Dispatchers.IO) {
                        buildList {
                            for (book in BookStore(host).books()) {
                                for ((i, page) in book.pages.pages().withIndex()) {
                                    val text = runCatching { book.pages.text(page) }.getOrNull() ?: continue
                                    val pos = text.indexOf(term, ignoreCase = true)
                                    if (pos < 0) continue
                                    val line = text.substring(maxOf(0,pos-10), minOf(pos+30,text.length)).replace('\n',' ')
                                    add(Hit(book,page,"${book.name} · ${i+1} 页\n$line"))
                                }
                            }
                        }
                    }
                    if (hits.isEmpty()) toast("已识别的页面里没有匹配文字")
                    else dialog().setTitle("匹配 ${hits.size} 页").setItems(hits.map { it.title }.toTypedArray()) { _, i ->
                        open(hits[i].book, hits[i].page)
                    }.show()
                }
            }.show()
    }

    private fun read(text: String) {
        val chunks = TextDocument.sentences(text)
        if (chunks.isEmpty()) return toast("没有可朗读的文字")
        stop()
        val box = column()
        val line = TextView(host).apply { textSize = 17f; maxLines = 6 }
        box.addView(line)
        var index = 0
        var serial = 0
        var playing = false
        var ready = false
        var rate = 1f
        var pitch = 1f
        fun display() { line.text = "${index+1} / ${chunks.size}\n${chunks[index]}" }
        fun pause() { playing = false; serial++; voice?.stop() }
        fun play() {
            if (!ready) return toast("请检查系统是否已安装对应的离线语音")
            val engine = voice ?: return
            display()
            playing = true
            engine.setSpeechRate(rate)
            engine.setPitch(pitch)
            val result = engine.speak(chunks[index], TextToSpeech.QUEUE_FLUSH, null, (++serial).toString())
            if (result == TextToSpeech.ERROR) { pause(); toast("朗读失败") }
        }
        fun skip(n: Int) { index = (index+n).coerceIn(chunks.indices); play() }
        box.buttons("上句" to { skip(-1) }, "播放" to { play() }, "暂停" to { pause() }, "下句" to { skip(1) })
        fun slider(label: String, set: (Float)->Unit) {
            val title = TextView(host).apply { this.text = "$label  1.0" }
            box.addView(title)
            box.addView(SeekBar(host).apply {
                max = 15
                progress = 5
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b: SeekBar?, p: Int, user: Boolean) {
                        val v = (p+5)/10f
                        set(v); title.text = "$label  $v"
                    }
                    override fun onStartTrackingTouch(b: SeekBar?) {}
                    override fun onStopTrackingTouch(b: SeekBar?) { if (playing) play() }
                })
            })
        }
        slider("语速") { rate = it }
        slider("音调") { pitch = it }
        display()
        val panel = dialog().setTitle("系统离线朗读").setView(ScrollView(host).apply { addView(box) })
            .setPositiveButton("结束",null).show()
        panel.setOnDismissListener { pause(); stop() }
        voice = TextToSpeech(host.applicationContext) { status ->
            host.runOnUiThread {
                val engine = voice ?: return@runOnUiThread
                if (!panel.isShowing) return@runOnUiThread
                val locale = Locale.forLanguageTag(settings.script.locale)
                val local = if (status != TextToSpeech.SUCCESS) null else engine.voices?.filter {
                    it.locale.language == locale.language && !it.isNetworkConnectionRequired &&
                        "notInstalled" !in it.features.orEmpty()
                }?.maxByOrNull { if (it.locale == locale) 1 else 0 }
                if (local == null || engine.setVoice(local) != TextToSpeech.SUCCESS) {
                    toast("请在系统语音设置中安装对应的离线语音")
                    return@runOnUiThread
                }
                ready = true
                engine.setOnUtteranceProgressListener(object: UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) = host.runOnUiThread {
                        if (playing && id == serial.toString() && panel.isShowing) {
                            if (index < chunks.lastIndex) skip(1) else playing = false
                        }
                    }
                    override fun onError(id: String?) = host.runOnUiThread {
                        if (id == serial.toString() && panel.isShowing) { pause(); toast("本机语音不可用") }
                    }
                })
                play()
            }
        }
    }
}
