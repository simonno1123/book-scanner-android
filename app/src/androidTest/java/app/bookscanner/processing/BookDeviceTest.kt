package app.bookscanner.processing

import android.graphics.Bitmap
import app.bookscanner.Exporter
import app.bookscanner.PageStore
import app.bookscanner.ProcessingQueue
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class BookDeviceTest {
    @Test fun moreMenuKeepsReviewFirstOnlyWhenNeeded() {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.runOnMainSync {
            val context = inst.targetContext
            for (count in listOf(0, 1, 3)) {
                val menu = android.widget.PopupMenu(context, android.view.View(context)).menu
                app.bookscanner.populateMoreMenu(menu, count, false)
                val ids = (0 until menu.size()).map { menu.getItem(it).itemId }
                val normal = listOf(1, 2, 3, 5, 6, 7)
                assertEquals(if (count > 0) listOf(4) + normal else normal, ids)
                if (count > 0) assertEquals("待复核（$count 页）", menu.getItem(0).title.toString())
            }
        }
    }

    @Test fun queueOneHundredPagesAndReadBackPdf() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        BookDetector.install(ctx)
        val bytes = inst.context.assets.open("spread.gray").use { it.readBytes() }
        val pixels = IntArray(360*480) { -0x1000000 or ((bytes[it].toInt() and 255)*0x10101) }
        val photo = Bitmap.createBitmap(pixels,360,480,Bitmap.Config.ARGB_8888)
        val dir = File(ctx.cacheDir,java.util.UUID.randomUUID().toString())
        val store = PageStore(dir)
        val done = LinkedBlockingQueue<ProcessingQueue.Result>()
        ProcessingQueue.listener = { done.offer(it) }
        try {
            repeat(50) { index ->
                val job = store.enqueue(photo,"shot$index",ProcessOptions(true,index%2==1,1600))
                ProcessingQueue.submit(store,job)
            }
            repeat(50) { index ->
                val result = checkNotNull(done.poll(45,TimeUnit.SECONDS))
                assertNull(result.error)
                assertEquals(2,result.files.size)
                assertEquals("shot$index",result.job.captureId)
            }
            val pages = store.pages()
            assertEquals(100,pages.distinct().size)
            val groups = store.groups()
            pages.forEachIndexed { i,page ->
                assertTrue(page.length() > 0)
                assertEquals("shot"+(i/2),groups[page.name]?.captureId)
                assertEquals(i%2+1,groups[page.name]?.slot)
            }
            val pdf = File(dir,"out.pdf")
            pdf.outputStream().use { out -> Exporter.writePdf(pages,out) {} }
            android.os.ParcelFileDescriptor.open(pdf,android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                android.graphics.pdf.PdfRenderer(fd).use { r ->
                    assertEquals(100,r.pageCount)
                    r.openPage(99).use { assertTrue(it.height > 0) }
                }
            }
            val all = store.pages()
            assertFalse(store.undoReplaceGroup(listOf(all.last()),listOf(File(dir,"missing.jpg"))))
            assertEquals(all,store.pages())
        } finally {
            ProcessingQueue.listener = null
            photo.recycle()
            dir.deleteRecursively()
        }
    }

    @Test fun cameraScreenAndReadingMenuOpen() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        inst.uiAutomation.grantRuntimePermission(context.packageName,android.Manifest.permission.CAMERA)
        val intent = android.content.Intent(context,app.bookscanner.MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = inst.startActivitySync(intent)
        try {
            inst.waitForIdleSync()
            inst.runOnMainSync {
                val button = activity.findViewById<android.widget.Button>(app.bookscanner.R.id.btnText)
                assertTrue(button.performClick())
            }
            inst.waitForIdleSync()
            assertFalse(activity.isFinishing)
        } finally { inst.runOnMainSync { activity.finish() }; inst.waitForIdleSync() }
    }

    @Test fun ocrEditsAndPrivateShare() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "outgoing/booktest")
        val store = PageStore(dir)
        val bitmap = Bitmap.createBitmap(1200,500,Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.WHITE)
            android.graphics.Canvas(bitmap).drawText("Book scanner 2026",50f,230f,
                android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = 105f })
            val page = store.save(bitmap)
            val value = OfflineChineseOcr().use { it.text(page) }
            assertTrue(value, "2026" in value)
            store.saveText(page,"校订后的文字")
            val replaced = store.replace(page, bitmap)
            assertNull(store.text(replaced))
            assertTrue(store.undoReplace(replaced,page))
            assertEquals("校订后的文字", store.text(page))
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx,ctx.packageName+".share",page)
            assertEquals(255,ctx.contentResolver.openInputStream(uri)!!.use { it.read() })
            assertTrue(runCatching {
                androidx.core.content.FileProvider.getUriForFile(ctx,ctx.packageName+".share",File(ctx.filesDir,"private.jpg"))
            }.isFailure)
            store.delete(page)
            assertNull(store.text(store.save(bitmap)))
        } finally { bitmap.recycle(); dir.deleteRecursively() }
    }

    @Test fun bundledModelFindsBothEnds() {
        val inst = InstrumentationRegistry.getInstrumentation()
        BookDetector.install(inst.targetContext)
        val bytes = inst.context.assets.open("spread.gray").use { it.readBytes() }
        assertEquals(360*480,bytes.size)
        val pixels = IntArray(360*480) { -0x1000000 or ((bytes[it].toInt() and 255)*0x10101) }
        val photo = Bitmap.createBitmap(pixels,360,480,Bitmap.Config.ARGB_8888)
        val out = BookDetector.predict(photo)
        println("book model: "+out.joinToString())
        assertTrue(out.joinToString(),out[2] > 0.60f)
        assertEquals(0.497f,out[12],0.035f)
        assertEquals(0.574f,out[14],0.035f)
        val processor = DefaultPageProcessor()
        val options = ProcessOptions(true,false,2400)
        assertTrue(BookDetector.automatic(photo, options.copy(splitSpread=false)).splitSpread)
        val folder = java.io.File(inst.targetContext.filesDir,"samples").apply { mkdirs() }
        fun save(b: Bitmap, name: String) {
            java.io.File(folder,name+".png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) }
        }
        save(photo,"input")
        for (mode in ScanMode.values()) {
            val pair = processor.process(photo, options.copy(scanMode=mode))
            assertEquals(2,pair.size)
            pair.forEachIndexed { i,b ->
                assertTrue(b.width in 125..210 && b.height in 140..245)
                save(b,mode.name+i)
                b.recycle()
            }
        }
        val large = Bitmap.createScaledBitmap(photo,3000,4000,true)
        val big = processor.process(large,options.copy(maxEdge=1600,scanMode=ScanMode.BW))
        assertEquals(2,big.size)
        big.forEach {
            assertTrue(maxOf(it.width,it.height) in 1000..1600)
            it.recycle()
        }
        large.recycle()
        val empty = Bitmap.createBitmap(360,480,Bitmap.Config.ARGB_8888)
        assertTrue(runCatching { processor.process(empty,options.copy(scanMode=ScanMode.BW)) }.isFailure)
        empty.recycle()
        photo.recycle()
    }
}
