package com.framelite.recorder.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonotonicPtsClockTest {

    @Test
    fun `first normalized timestamp establishes zero origin and tracks monotonic elapsed time`() {
        val clock = MonotonicPtsClock()

        assertEquals(0L, clock.normalizeTimestampUs(1_000_000L))
        assertEquals(16_666L, clock.normalizeTimestampUs(1_016_666L))
        assertEquals(33_333L, clock.normalizeTimestampUs(1_033_333L))
        assertEquals(0L, clock.totalPausedDurationUs())
    }

    @Test
    fun `pause freezes timestamps and resume subtracts cumulative paused duration`() {
        val clock = MonotonicPtsClock()

        assertEquals(0L, clock.normalizeTimestampUs(1_000_000L))
        assertEquals(50_000L, clock.normalizeTimestampUs(1_050_000L))

        // Pause at t = 1_100_000 us
        clock.setPaused(true, nowUs = 1_100_000L)
        assertTrue(clock.isPaused)

        // While paused, timestamps stay frozen at pauseStartUs - baseTimeUs
        assertEquals(100_000L, clock.normalizeTimestampUs(1_500_000L))
        assertEquals(100_000L, clock.normalizeTimestampUs(2_000_000L))

        // Resume at t = 3_100_000 us (paused for 2_000_000 us)
        clock.setPaused(false, nowUs = 3_100_000L)
        assertFalse(clock.isPaused)
        assertEquals(2_000_000L, clock.totalPausedDurationUs())

        // Subsequent frame at t = 3_116_666 us -> 100_000 + 16_666 = 116_666 us
        assertEquals(116_666L, clock.normalizeTimestampUs(3_116_666L))
    }

    @Test
    fun `multiple pause resume cycles accumulate totalPausedDurationUs accurately`() {
        val clock = MonotonicPtsClock()
        clock.normalizeTimestampUs(500_000L)

        // Pause 1: 1_000_000 -> 1_400_000 (400_000 us)
        clock.setPaused(true, nowUs = 1_000_000L)
        clock.setPaused(true, nowUs = 1_200_000L) // idempotent duplicate pause
        clock.setPaused(false, nowUs = 1_400_000L)
        clock.setPaused(false, nowUs = 1_500_000L) // idempotent duplicate resume

        // Pause 2: 2_000_000 -> 2_600_000 (600_000 us)
        clock.setPaused(true, nowUs = 2_000_000L)
        clock.setPaused(false, nowUs = 2_600_000L)

        assertEquals(1_000_000L, clock.totalPausedDurationUs())
        // 3_000_000 - 500_000 - 1_000_000 = 1_500_000 us
        assertEquals(1_500_000L, clock.normalizeTimestampUs(3_000_000L))
    }

    @Test
    fun `pause at zero microsecond timestamp still accumulates pause duration`() {
        val clock = MonotonicPtsClock()
        assertEquals(0L, clock.normalizeTimestampUs(0L))

        clock.setPaused(true, nowUs = 0L)
        clock.setPaused(false, nowUs = 250_000L)

        assertEquals(250_000L, clock.totalPausedDurationUs())
        assertEquals(50_000L, clock.normalizeTimestampUs(300_000L))
    }

    @Test
    fun `pause before first sample does not shift baseTimeUs`() {
        val clock = MonotonicPtsClock()

        clock.setPaused(true, nowUs = 100_000L)
        assertEquals(0L, clock.normalizeTimestampUs(200_000L))
        clock.setPaused(false, nowUs = 500_000L)

        assertEquals(0L, clock.totalPausedDurationUs())
        assertEquals(0L, clock.normalizeTimestampUs(600_000L))
        assertEquals(20_000L, clock.normalizeTimestampUs(620_000L))
    }
}
