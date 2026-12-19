package app.bookscanner

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.text.InputType
import android.util.TypedValue
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import app.bookscanner.processing.OcrScript
import app.bookscanner.processing.OfflineChineseOcr
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 文字功能（V-08 / V-09 / V-12）：单页识别、查看、编辑、复制；整本识别；导出 TXT 与 Word。
 * 识别全部在本机离线完成，结果存在 [PageStore.texts]。
 */
class TextDesk(
    private val activity: AppCompatActivity,
    private val script: () -> OcrScript,
    private val status: (String?) -> Unit
) {
    @Volatile private var busy = false

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()

    /** 查看 / 编辑一页的文字；还没识别过就先识别。 */
    fun showPage(store: PageStore, page: File, index: Int, speak: ((String) -> Unit)? = null) {
        val saved = store.texts.text(page)
        if (saved != null) return editor(store, page, index, saved, speak)
        if (busy) return toast("正在识别，请稍候")
        busy = true
        status("正在识别第 ${index + 1} 页文字…")
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    OfflineChineseOcr(script()).use { ocr ->
                        val lines = ocr.readFile(page)
                        store.texts.saveRecognition(page, lines)
                        store.texts.text(page).orEmpty()
                    }
                }
            }
            busy = false
            status(null)
            result.onSuccess { editor(store, page, index, it, speak) }
                .onFailure { toast("识别失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }

    private fun editor(store: PageStore, page: File, index: Int, text: String, speak: ((String) -> Unit)?) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isSingleLine = false
            minLines = 6
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setText(text)
            hint = "本页未识别出文字，可以直接输入"
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = FrameLayout(activity).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val edited = if (store.texts.isEdited(page)) "（已编辑）" else ""
        val b = MaterialAlertDialogBuilder(activity)
            .setTitle("第 ${index + 1} 页文字$edited")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val now = input.text.toString()
                if (now != text) {
                    store.texts.saveEdited(page, now)
                    toast("已保存")
                }
            }
            .setNegativeButton("复制全部") { _, _ -> copy(input.text.toString()) }
        if (speak != null) b.setNeutralButton("朗读") { _, _ -> speak(input.text.toString()) }
        else b.setNeutralButton("关闭", null)
        b.show()
    }

    private fun copy(text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("扫描文字", text))
        toast("已复制 ${text.length} 个字")
    }

    /** 整本识别：只识别还没有文字的页，已识别和已编辑的页保留。 */
    fun recognizeBook(store: PageStore, pages: List<File>, onDone: () -> Unit = {}) {
        if (busy) return toast("正在识别，请稍候")
        val todo = pages.filter { !store.texts.hasText(it) }
        if (todo.isEmpty()) return toast("全部 ${pages.size} 页都已识别过")
        busy = true
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    store.texts.prune(store.pages().map { it.name }.toSet())
                    var empty = 0
                    OfflineChineseOcr(script()).use { ocr ->
                        todo.forEachIndexed { i, page ->
                            activity.runOnUiThread { status("正在识别文字 ${i + 1}/${todo.size}") }
                            if (!page.exists()) return@forEachIndexed
                            val lines = ocr.readFile(page)
                            if (lines.isEmpty()) empty++
                            store.texts.saveRecognition(page, lines)
                        }
                    }
                    empty
                }
            }
            busy = false
            status(null)
            result.onSuccess { empty ->
                val note = if (empty > 0) "，其中 $empty 页未识别出文字" else ""
                toast("已识别 ${todo.size} 页$note")
                onDone()
            }.onFailure { toast("识别中断：${it.message ?: it.javaClass.simpleName}（已识别的页已保存）") }
        }
    }

    /** 导出 TXT 或 Word：没识别过的页先识别（并保存），再写文件；失败时删除半成品。 */
    fun export(store: PageStore, pages: List<File>, uri: Uri, docx: Boolean, title: String, onDone: () -> Unit) {
        if (busy) {
            toast("正在识别，请稍候再导出")
            onDone()
            return
        }
        busy = true
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val missing = pages.filter { !store.texts.hasText(it) }
                    if (missing.isNotEmpty()) {
                        OfflineChineseOcr(script()).use { ocr ->
                            missing.forEachIndexed { i, page ->
                                activity.runOnUiThread { status("导出前识别文字 ${i + 1}/${missing.size}") }
                                store.texts.saveRecognition(page, ocr.readFile(page))
                            }
                        }
                    }
                    val texts = pages.map { store.texts.text(it) }
                    val out = activity.contentResolver.openOutputStream(uri) ?: error("无法写入所选位置")
                    out.use { os ->
                        if (docx) DocxWriter.write(texts, os, title)
                        else os.write(PageTextFormat.toTxt(texts).toByteArray(Charsets.UTF_8))
                    }
                    texts.count { it.isNullOrBlank() }
                }.onFailure { runCatching { DocumentsContract.deleteDocument(activity.contentResolver, uri) } }
            }
            busy = false
            status(null)
            onDone()
            result.onSuccess { empty ->
                val note = if (empty > 0) "，其中 $empty 页没有文字" else ""
                toast("已导出 ${pages.size} 页文字$note")
            }.onFailure { toast("导出失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }
}
