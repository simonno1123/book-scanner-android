package app.bookscanner.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewGeometryTest {

    private val eps = 1e-3f

    // 手机竖屏 1080x2400，正向原图 3:4。高度铺满：显示 1800x2400，左右各裁 360。
    private fun phone(rot: Int) = PreviewGeometry(1080f, 2400f, 3f / 4f, rot)

    @Test fun centreLineIsScreenCentreWhenCropIsSymmetric() {
        assertEquals(540f, phone(0).lineFromSplit(0.5f), eps)
        assertEquals(1200f, phone(90).lineFromSplit(0.5f), eps)
    }

    @Test fun offCentreSeamAccountsForCroppedMargins() {
        // 0.4 在显示宽 1800 中为 720，减去左侧裁掉的 360 → 屏幕 x = 360，而不是 0.4 × 1080 = 432
        assertEquals(360f, phone(0).lineFromSplit(0.4f), eps)
        assertEquals(0.4f, phone(0).splitFromLine(360f), eps)
    }

    @Test fun rotation180MirrorsTheSeam() {
        assertEquals(720f, phone(180).lineFromSplit(0.4f), eps)
        assertEquals(0.4f, phone(180).splitFromLine(720f), eps)
    }

    @Test fun quarterTurnsUseHorizontalLine() {
        assertTrue(phone(0).vertical)
        assertFalse(phone(90).vertical)
        assertFalse(phone(270).vertical)
        // 顺时针 90°：输出图从左到右 = 原图从下到上
        assertEquals(2400f * 0.75f, phone(90).lineFromSplit(0.25f), eps)
        assertEquals(2400f * 0.25f, phone(270).lineFromSplit(0.25f), eps)
    }

    @Test fun roundTripForAllRotations() {
        for (rot in intArrayOf(0, 90, 180, 270, -90, 450)) {
            val g = phone(rot)
            for (s in floatArrayOf(0.31f, 0.5f, 0.66f)) {
                assertEquals("rot=$rot s=$s", s, g.splitFromLine(g.lineFromSplit(s)), eps)
            }
        }
    }

    @Test fun visibleRangeExcludesCroppedColumns() {
        val r = phone(0).visibleSplitRange()
        assertEquals(0.2f, r.start, eps)   // 360 / 1800
        assertEquals(0.8f, r.endInclusive, eps)
        val v = phone(90).visibleSplitRange() // 高度方向未裁切
        assertEquals(0f, v.start, eps)
        assertEquals(1f, v.endInclusive, eps)
    }

    @Test fun letterboxWhenViewIsWiderThanImage() {
        // 宽屏 2000x1000，原图 3:4：宽度铺满，显示 2000x2667，上下各裁 833.3
        val g = PreviewGeometry(2000f, 1000f, 0.75f, 0)
        assertEquals(1000f, g.lineFromSplit(0.5f), eps)
        assertEquals(0.25f, g.splitFromLine(500f), eps)
    }
}
