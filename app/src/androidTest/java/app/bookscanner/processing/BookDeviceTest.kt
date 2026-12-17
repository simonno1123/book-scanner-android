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
        val pixels = IntArray(360*480) { -0x1000000 or ((bytes[it].toInt() and 255)*0x10101) }
        val photo = Bitmap.createBitmap(pixels,360,480,Bitmap.Config.ARGB_8888)
        val out = BookDetector.predict(photo)
        println("book model: "+out.joinToString())
        assertTrue(out[2] > 0.60f)
        assertEquals(0.497f,out[12],0.035f)
        assertEquals(0.574f,out[14],0.035f)
        photo.recycle()
    }
}
