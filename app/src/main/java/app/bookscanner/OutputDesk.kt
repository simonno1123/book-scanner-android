package app.bookscanner

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.result.IntentSenderRequest
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import app.bookscanner.processing.OfflineChineseOcr
import app.bookscanner.processing.Script
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.*

internal enum class Format(val label: String, val suffix: String, val mime: String) {
    PDF("PDF · 保持原画质","pdf","application/pdf"),
    SEARCH("可搜索 PDF · 重新识别","pdf","application/pdf"),
    WORD("Word · 可编辑文字","docx",TextDocument.WORD),
    TEXT("TXT · 纯文字","txt","text/plain"),
    JPG("JPG · 单页图片","jpg","image/jpeg"),
    ZIP("ZIP · 按页编号的图片","zip","application/zip")
}

internal class OutputDesk(private val host: MainActivity) {
    private data class Request(val store: PageStore, val pages: List<File>, val name: String,
                               val format: Format, val script: Script, val link: Boolean = false)
    private var pending: Request? = null
    private val destination = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val job = pending
        pending = null
        val uri = result.data?.data
        if (result.resultCode == android.app.Activity.RESULT_OK && uri != null) {
            if (job == null) toast("页面已重新加载，请再次导出")
            else generate(job, uri)
        }
    }
    private fun toast(s: String) = Toast.makeText(host,s,Toast.LENGTH_LONG).show()

    private val prefs get() = host.getSharedPreferences("delivery",android.content.Context.MODE_PRIVATE)
    private val linkResult = host.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val link = result.data?.data
        if (result.resultCode == android.app.Activity.RESULT_OK && link != null &&
            link.scheme in setOf("http","https") && !link.host.isNullOrBlank()) {
            MaterialAlertDialogBuilder(host).setTitle("共享链接").setMessage(link.toString())
                .setPositiveButton("分享") { _, _ ->
                    host.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT,link.toString())
                    },"分享链接"))
                }.setNeutralButton("复制") { _, _ ->
                    host.getSystemService(android.content.ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("共享链接",link.toString()))
                }.setNegativeButton("关闭",null).show()
        } else toast("文件已保存，未收到可分享的链接")
    }

    private fun webLink(document: Uri) {
        if (Build.VERSION.SDK_INT < 26) return toast("文件已保存，分享链接需 Android 8 或更新系统")
        val started = runCatching {
            val sender = DocumentsContract.createWebLinkIntent(host.contentResolver,document,null)
                ?: return@runCatching false
            linkResult.launch(IntentSenderRequest.Builder(sender).build())
            true
        }.getOrDefault(false)
        if (!started) toast("文件已保存。此位置不提供网页链接，可在网盘客户端中分享。")
    }

    private val directory = host.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val request = pending
        pending = null
        if (tree != null && request != null) {
            val old = prefs.getString("tree",null)
            val kept = runCatching {
                host.contentResolver.takePersistableUriPermission(tree,Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                prefs.edit().putString("tree",tree.toString()).apply()
                true
            }.getOrDefault(false)
            if (!kept) toast("无法记住位置，仅本次写入")
            else if (old != null && old != tree.toString()) release(old)
            send(request,tree)
        }
    }

    private fun release(value: String) {
        runCatching {
            host.contentResolver.releasePersistableUriPermission(Uri.parse(value),Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    private fun send(r: Request, tree: Uri) {
        host.lifecycleScope.launch {
            val document = withContext(Dispatchers.IO) {
                runCatching {
                    val root = DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
                    DocumentsContract.createDocument(host.contentResolver,root,r.format.mime,r.name)
                }.getOrNull()
            }
            if (document == null) toast("无法写入，请更换文件夹或重新授权") else generate(r,document)
        }
    }

    private fun save(r: Request) {
        pending = r
        destination.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = r.format.mime
            putExtra(Intent.EXTRA_TITLE, r.name)
        })
    }

    private fun deliver(r: Request) {
        val value = prefs.getString("tree", null)
        val folder = value?.let { Uri.parse(it) }
        val actions = linkedMapOf<String, () -> Unit>()
        actions["系统分享 · 蓝牙 / 快速分享 / 其他应用"] = { generate(r,null) }
        if (folder != null) {
            actions["写入已授权目录 · " + DocumentsContract.getTreeDocumentId(folder)] = { send(r,folder) }
        }
        actions["选择并记住电脑同步目录 · 立即写入"] = { pending = r; directory.launch(null) }
        if (Build.VERSION.SDK_INT >= 26) {
            actions["生成网页链接 · 先保存至支持链接的网盘"] = { save(r.copy(link=true)) }
        }
        if (folder != null) actions["忘记已授权目录"] = { forget(value) }
        MaterialAlertDialogBuilder(host).setTitle("发送 " + r.name)
            .setItems(actions.keys.toTypedArray()) { _, i -> actions.values.elementAt(i).invoke() }.show()
    }

    private fun forget(value: String?) {
        if (value != null) release(value)
        prefs.edit().remove("tree").apply()
        toast("已忘记目录，已发送文件不受影响")
    }

    fun choose(store: PageStore, pages: List<File>, name: String, script: Script, share: Boolean) {
        val formats = Format.entries.filter { pages.size == 1 || it != Format.JPG }
        MaterialAlertDialogBuilder(host).setTitle(if (share) "发送 ${pages.size} 页 · 选择格式" else "保存 ${pages.size} 页")
            .setItems(formats.map { it.label }.toTypedArray()) { _, i ->
                val f = formats[i]
                val request = Request(store,pages,"$name.${f.suffix}",f,script)
                if (share) deliver(request) else save(request)
            }.show()
    }

    private fun generate(r: Request, destinationUri: android.net.Uri?) {
        val progress = MaterialAlertDialogBuilder(host).setTitle(r.format.label)
            .setMessage("准备中").setCancelable(false).setNegativeButton("停止",null).show()
        val task = host.lifecycleScope.launch {
            val cache = File(host.cacheDir, "outgoing")
            val file = File(File(cache,UUID.randomUUID().toString()),r.name)
            var blank = 0
            try {
                withContext(Dispatchers.IO) {
                    val report: (Int) -> Unit = { n ->
                        ensureActive()
                        host.runOnUiThread { progress.setMessage("正在导出 $n / ${r.pages.size} 页") }
                    }
                    val stream: OutputStream = if (destinationUri != null) {
                        checkNotNull(host.contentResolver.openOutputStream(destinationUri,"wt"))
                    } else {
                        check(file.parentFile!!.mkdirs())
                        file.outputStream()
                    }
                    stream.use { out ->
                        when (r.format) {
                            Format.PDF -> Exporter.writePdf(r.pages,out,report)
                            Format.SEARCH -> blank = Exporter.searchable(r.pages,out,r.script,report)
                            Format.ZIP -> Exporter.writeZip(r.pages,out,report)
                            Format.JPG -> r.pages.single().inputStream().use { it.copyTo(out) }
                            Format.TEXT, Format.WORD -> OfflineChineseOcr(r.script).use { reader ->
                                TextDocument.write(out,r.format == Format.WORD,r.pages.size) { i ->
                                    report(i+1)
                                    val page = r.pages[i]
                                    val text = r.store.text(page) ?: reader.text(page).also {
                                        if (it.isNotBlank()) r.store.saveText(page,it)
                                    }
                                    if (text.isBlank()) blank++
                                    text
                                }
                            }
                        }
                    }
                }
                if (blank > 0) toast("其中有 $blank 页未识别出文字")
                if (destinationUri == null) {
                    val uri = FileProvider.getUriForFile(host,host.packageName + ".share",file)
                    host.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = r.format.mime
                        putExtra(Intent.EXTRA_STREAM,uri)
                        clipData = ClipData.newRawUri(r.name,uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "发送到电脑或其他应用"))
                } else if (r.link) webLink(destinationUri) else toast("已写入 ${r.pages.size} 页")
            } catch (e: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (destinationUri == null) file.parentFile?.deleteRecursively()
                    else runCatching { DocumentsContract.deleteDocument(host.contentResolver,destinationUri) }
                }
                if (e is CancellationException) throw e
                toast("导出失败，请检查空间或目标应用。原页仍保留。")
            } finally { progress.dismiss() }
        }
        progress.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
            task.cancel()
            progress.setMessage("正在停止…")
        }
    }
}
