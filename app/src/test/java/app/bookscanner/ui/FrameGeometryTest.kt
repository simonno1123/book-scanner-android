package app.bookscanner.ui

import app.bookscanner.backend.PaperPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FrameGeometryTest {

    @Test fun portraitPageIsCenteredWithoutCountingLetterbox() {
        // 1000×1000 控件放 600×800 的页：缩放 1.25，左右各留白 125
        val g = FrameGeometry(1000f, 1000f, 600, 800)
        assertEquals(125f, g.left, 1e-3f)
        assertEquals(0f, g.top, 1e-3f)
        assertEquals(750f, g.width, 1e-3f)
        assertEquals(1000f, g.height, 1e-3f)
        assertEquals(125f, g.toViewX(0.0), 1e-3f)
        assertEquals(875f, g.toViewX(1.0), 1e-3f)
        val p = g.toNorm(500f, 250f)
        assertEquals(0.5, p.x, 1e-6)
        assertEquals(0.25, p.y, 1e-6)
        // 留白里的触点夹到页面边缘
        assertEquals(PaperPoint(0.0, 1.0), g.toNorm(10f, 2000f))
    }

    @Test fun insetKeepsHandlesInsideTheView() {
        val g = FrameGeometry(400f, 300f, 400, 300, inset = 20f)
        assertEquals(20f, g.top, 1e-3f)
        assertEquals(260f, g.height, 1e-3f)
        assertEquals(200f, g.toViewX(0.5), 1e-3f)
    }

    @Test fun bowIsMeasuredFromTheChordAndClamped() {
        val a = PaperPoint(0.1, 0.1)
        val b = PaperPoint(0.9, 0.2)
        assertEquals(0.05, FrameGeometry.bow(a, b, PaperPoint(0.5, 0.2)), 1e-9)
        assertEquals(FrameGeometry.MAX_BOW, FrameGeometry.bow(a, b, PaperPoint(0.5, 0.9)), 1e-9)
        assertEquals(-FrameGeometry.MAX_BOW, FrameGeometry.bow(a, b, PaperPoint(0.5, 0.0)), 1e-9)
        val m = FrameGeometry.mid(a, b, 0.05)
        assertEquals(0.5, m.x, 1e-9)
        assertEquals(0.2, m.y, 1e-9)
    }

    @Test fun invalidFramesCannotBeConfirmed() {
        assertNotNull(FrameGeometry.frameOf(FrameGeometry.FULL, 0.0, 0.0))
        assertNotNull(FrameGeometry.frameOf(FrameGeometry.FULL, 0.05, -0.05))
        // 四角交叉
        val crossed = listOf(PaperPoint(0.0, 0.0), PaperPoint(1.0, 1.0), PaperPoint(1.0, 0.0), PaperPoint(0.0, 1.0))
        assertNull(FrameGeometry.frameOf(crossed, 0.0, 0.0))
        // 过窄
        val thin = listOf(PaperPoint(0.4, 0.0), PaperPoint(0.45, 0.0), PaperPoint(0.45, 1.0), PaperPoint(0.4, 1.0))
        assertNull(FrameGeometry.frameOf(thin, 0.0, 0.0))
        assertNull(FrameGeometry.frameOf(FrameGeometry.FULL, 0.2, 0.0))
        assertNull(FrameGeometry.frameOf(FrameGeometry.FULL.take(3), 0.0, 0.0))
    }

    /** V-03b：边界上下缘的位置含书脊下沉，带下沉的边界可以确认。 */
    @Test fun edgePointIncludesDroop() {
        val a = PaperPoint(0.1, 0.2)
        val b = PaperPoint(0.9, 0.2)
        val mid = FrameGeometry.edgePoint(a, b, 0.02, 0.6, 0.04, 0.5)
        assertEquals(0.5, mid.x, 1e-9)
        assertEquals(0.22, mid.y, 1e-9) // 中点只受抛物线弯曲影响
        assertEquals(0.24, FrameGeometry.edgePoint(a, b, 0.02, 0.6, 0.04, 1.0).y, 1e-9)
        assertEquals(0.2, FrameGeometry.edgePoint(a, b, 0.0, -0.6, 0.04, 1.0).y, 1e-9)
        val corners = listOf(PaperPoint(0.1, 0.1), PaperPoint(0.9, 0.1), PaperPoint(0.9, 0.9), PaperPoint(0.1, 0.9))
        assertNotNull(FrameGeometry.frameOf(corners, 0.0, 0.0, 0.6, 0.03, -0.02))
        assertNull(FrameGeometry.frameOf(corners, 0.0, 0.0, 0.0, 0.03, 0.0))
    }
}
