package app.bookscanner.processing

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class BookDeviceTest {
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
        val empty = Bitmap.createBitmap(360,480,Bitmap.Config.ARGB_8888)
        assertTrue(runCatching { processor.process(empty,options.copy(scanMode=ScanMode.BW)) }.isFailure)
        empty.recycle()
        photo.recycle()
    }
}
