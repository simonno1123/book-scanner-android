package app.bookscanner

import app.bookscanner.processing.ScanMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanSettingsTest {

    @Test fun defaultScanModeIsColor() {
        assertEquals(ScanMode.COLOR, ScanSettings.modeOf(null))
        assertEquals(ScanMode.COLOR, ScanSettings.modeOf("SEPIA"))
    }

    @Test fun storedModesRoundTrip() {
        for (m in ScanMode.values()) assertEquals(m, ScanSettings.modeOf(m.name))
    }

    @Test fun settingsListOffersEveryModeOnceWithColorFirst() {
        assertEquals(ScanMode.COLOR, ScanSettings.SCAN_MODES.first())
        assertEquals(ScanMode.values().toSet(), ScanSettings.SCAN_MODES.toSet())
        assertEquals(ScanMode.values().size, ScanSettings.SCAN_MODES.size)
        assertTrue(ScanSettings.SCAN_MODES.all { ScanSettings.scanModeLabel(it).isNotBlank() })
    }
}
