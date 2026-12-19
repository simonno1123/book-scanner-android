package app.bookscanner

import app.bookscanner.backend.*
import app.bookscanner.ui.PreviewGeometry
import org.junit.Test
import org.junit.Assert.*

class BookLayoutTest {
    private val result = floatArrayOf(0f,0f,1f,0f,0.04f,0.14f,0.85f,0.10f,
        0.91f,0.85f,0.07f,0.92f,0.39f,0.15f,0.44f,0.88f)

    @Test fun offsetAndSkewAreSharedByBothPages() {
        val pages = BookLayout.decode(result,true,0.5f,false)
        assertEquals(2,pages.size)
        assertEquals(0.39,pages.first().tr.x,1e-6)
        assertEquals(0.44,pages.first().br.x,1e-6)
        assertEquals(pages.first().tr,pages.last().tl)
        assertEquals(pages.first().br,pages.last().bl)
        assertEquals(pages.reversed(),BookLayout.decode(result,true,0.5f,true))
        val manual = BookLayout.decode(result,true,0.47f,false)
        assertEquals(0.47,manual.first().tr.x,1e-6)
        assertEquals(manual.first().tr.x,manual.first().br.x,0.0)
    }

    @Test fun rejectInvalidOrWrongMode() {
        for (i in listOf(0,1,3)) {
            val other = result.copyOf().apply { this[2]=0f; this[i]=1f }
            assertTrue(BookLayout.decode(other,true,0.5f,false).isEmpty())
        }
        for (bad in listOf(0.01f,Float.NaN,Float.POSITIVE_INFINITY,0.95f))
            assertTrue(BookLayout.decode(result.copyOf().apply { this[12]=bad },true,0.5f,false).isEmpty())
        assertTrue(BookLayout.decode(result,false,0.5f,false).isEmpty())
    }

    @Test fun refineOnlyConsistentCurves() {
        val page = PaperFrame(PaperPoint(0.1,0.2),PaperPoint(0.9,0.2),PaperPoint(0.9,0.8),PaperPoint(0.1,0.8))
        val gray = FloatArray(256*256) { i ->
            val x = (i%256/255.0-0.1)/0.8
            if (i/256 >= 51-8*4*x*(1-x) && i/256 <= 204) 220f else 45f
        }
        val f = BookLayout.refine(page,gray)
        assertEquals(-8/255.0,f.topBow,0.008)
        assertEquals(0.0,f.bottomBow,0.001)
        assertEquals(page,BookLayout.refine(page,FloatArray(gray.size)))
    }

    @Test fun fitAndRotate() {
        val p = PaperPoint(0.25,0.75)
        for (r in listOf(0,90,180,270)) {
            val g = PreviewGeometry(600f,1200f,0.75f,r,true)
            val (x,y) = g.project(p)
            assertEquals(g.lineFromSplit(0.25f),if (g.vertical) x else y,0.01f)
            assertTrue(y in 200f..1000f)
        }
    }

    @Test fun fullAndLegacyCorrectionsRoundTrip() {
        val f = BookLayout.decode(result,true,0.5f,false)[1]
        val records = mapOf("one" to PageCorrections.Record("a",3,f,true),
            "two" to PageCorrections.Record("b",4,f,false))
        assertEquals(records,PageCorrections.parse(PageCorrections.serialize(records)))
    }

    @Test fun tiledRenderingMatchesOriginal() {
        val w = 201
        val h = 161
        val src = IntArray(w*h) { (it*1297) or -0x1000000 }
        for (page in BookLayout.decode(result,true,0.5f,false)) {
            val warp = PaperWarp(page)
            val (ow,oh) = warp.size(w,h)
            val expected = Array(oh) { IntArray(ow) }
            warp.render(src,w,h) { y,row -> expected[y] = row.copyOf() }
            warp.renderTiled(w,h,ow,oh,{x,y -> src[y*w+x]}) { y,row -> assertArrayEquals(expected[y],row) }
        }
    }
}
