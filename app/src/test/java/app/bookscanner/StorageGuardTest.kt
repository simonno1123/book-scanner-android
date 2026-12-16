package app.bookscanner

import app.bookscanner.StorageGuard.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageGuardTest {

    private val mb = 1024L * 1024

    @Test fun pageEstimateGrowsWithResolution() {
        assertTrue(StorageGuard.estimatePageBytes(1600) < StorageGuard.estimatePageBytes(2400))
        assertEquals(StorageGuard.estimatePageBytes(4000), StorageGuard.estimatePageBytes(0))
    }

    @Test fun plentyOfSpaceIsOk() {
        assertEquals(Level.OK, StorageGuard.level(10_000 * mb, 2400, splitSpread = true))
    }

    @Test fun lowAndFullThresholds() {
        val per = StorageGuard.estimateShotBytes(2400, false)
        val reserve = 50 * mb
        assertEquals(Level.LOW, StorageGuard.level(reserve + per * 50, 2400, false))
        assertEquals(Level.FULL, StorageGuard.level(reserve + per * 5, 2400, false))
        assertEquals(Level.FULL, StorageGuard.level(0, 2400, false))
    }

    @Test fun spreadModeNeedsMoreSpace() {
        val free = 50 * mb + StorageGuard.estimateShotBytes(2400, false) * 11
        assertEquals(Level.LOW, StorageGuard.level(free, 2400, splitSpread = false))
        assertEquals(Level.FULL, StorageGuard.level(free, 2400, splitSpread = true))
    }

    @Test fun shotEstimateIncludesKeptOriginal() {
        val page = StorageGuard.estimatePageBytes(2400)
        assertEquals(page + StorageGuard.estimateOriginalBytes(), StorageGuard.estimateShotBytes(2400, false))
        assertEquals(page * 2 + StorageGuard.estimateOriginalBytes(), StorageGuard.estimateShotBytes(2400, true))
    }

    @Test fun shotsLeftNeverNegative() {
        assertEquals(0L, StorageGuard.shotsLeft(0, 2400, false))
        assertEquals(10L, StorageGuard.shotsLeft(50 * mb + StorageGuard.estimateShotBytes(1600, false) * 10, 1600, false))
    }
}
