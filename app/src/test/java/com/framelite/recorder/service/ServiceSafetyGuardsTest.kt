package com.framelite.recorder.service

import android.os.BatteryManager
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceSafetyGuardsTest {

    @Test
    fun `shouldThrottleThermalStatus triggers at SEVERE and above`() {
        assertFalse(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_NONE))
        assertFalse(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_LIGHT))
        assertFalse(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_MODERATE))
        assertTrue(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_SEVERE))
        assertTrue(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_CRITICAL))
        assertTrue(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_EMERGENCY))
        assertTrue(ScreenRecordService.shouldThrottleThermalStatus(PowerManager.THERMAL_STATUS_SHUTDOWN))
    }

    @Test
    fun `shouldRestoreThermalStatus allows restore at MODERATE and below`() {
        assertTrue(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_NONE))
        assertTrue(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_LIGHT))
        assertTrue(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_MODERATE))
        assertFalse(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_SEVERE))
        assertFalse(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_CRITICAL))
        assertFalse(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_EMERGENCY))
        assertFalse(ScreenRecordService.shouldRestoreThermalStatus(PowerManager.THERMAL_STATUS_SHUTDOWN))
    }

    @Test
    fun `computeThrottledBitrateBps scales by 70 percent with 2 Mbps floor and base ceiling`() {
        assertEquals(16_800_000, ScreenRecordService.computeThrottledBitrateBps(24_000_000))
        assertEquals(14_000_000, ScreenRecordService.computeThrottledBitrateBps(20_000_000))
        assertEquals(8_400_000, ScreenRecordService.computeThrottledBitrateBps(12_000_000))
        assertEquals(6_300_000, ScreenRecordService.computeThrottledBitrateBps(9_000_000))
        assertEquals(3_500_000, ScreenRecordService.computeThrottledBitrateBps(5_000_000))
        assertEquals(2_625_000, ScreenRecordService.computeThrottledBitrateBps(3_750_000))

        // 70% of 2.5 Mbps is 1.75 Mbps -> clamped up to 2 Mbps floor
        assertEquals(2_000_000, ScreenRecordService.computeThrottledBitrateBps(2_500_000))
        assertEquals(2_000_000, ScreenRecordService.computeThrottledBitrateBps(2_000_000))

        // Base bitrate below 2 Mbps must never increase when throttled
        assertEquals(1_500_000, ScreenRecordService.computeThrottledBitrateBps(1_500_000))
    }

    @Test
    fun `computeBatteryPercent handles normal and invalid readings`() {
        assertEquals(100, ScreenRecordService.computeBatteryPercent(level = 100, scale = 100))
        assertEquals(3, ScreenRecordService.computeBatteryPercent(level = 3, scale = 100))
        assertEquals(0, ScreenRecordService.computeBatteryPercent(level = 0, scale = 100))
        assertEquals(3, ScreenRecordService.computeBatteryPercent(level = 39, scale = 1000))
        assertEquals(4, ScreenRecordService.computeBatteryPercent(level = 40, scale = 1000))

        assertNull(ScreenRecordService.computeBatteryPercent(level = -1, scale = 100))
        assertNull(ScreenRecordService.computeBatteryPercent(level = 50, scale = 0))
        assertNull(ScreenRecordService.computeBatteryPercent(level = 50, scale = -10))
    }

    @Test
    fun `shouldStopForLowBattery triggers only at 3 percent or below when unplugged`() {
        assertTrue(ScreenRecordService.shouldStopForLowBattery(level = 3, scale = 100, plugged = 0))
        assertTrue(ScreenRecordService.shouldStopForLowBattery(level = 2, scale = 100, plugged = 0))
        assertTrue(ScreenRecordService.shouldStopForLowBattery(level = 0, scale = 100, plugged = 0))
        assertTrue(ScreenRecordService.shouldStopForLowBattery(level = 39, scale = 1000, plugged = 0))

        // Above 3% does not trigger
        assertFalse(ScreenRecordService.shouldStopForLowBattery(level = 4, scale = 100, plugged = 0))
        assertFalse(ScreenRecordService.shouldStopForLowBattery(level = 40, scale = 1000, plugged = 0))

        // Any charging / plugged source prevents auto-stop
        assertFalse(
            ScreenRecordService.shouldStopForLowBattery(
                level = 2,
                scale = 100,
                plugged = BatteryManager.BATTERY_PLUGGED_AC
            )
        )
        assertFalse(
            ScreenRecordService.shouldStopForLowBattery(
                level = 2,
                scale = 100,
                plugged = BatteryManager.BATTERY_PLUGGED_USB
            )
        )
        assertFalse(
            ScreenRecordService.shouldStopForLowBattery(
                level = 2,
                scale = 100,
                plugged = BatteryManager.BATTERY_PLUGGED_WIRELESS
            )
        )
        assertFalse(
            ScreenRecordService.shouldStopForLowBattery(
                level = 2,
                scale = 100,
                plugged = BatteryManager.BATTERY_PLUGGED_DOCK
            )
        )

        // Unknown / invalid readings never trigger spurious shutdown
        assertFalse(ScreenRecordService.shouldStopForLowBattery(level = 2, scale = 100, plugged = -1))
        assertFalse(ScreenRecordService.shouldStopForLowBattery(level = -1, scale = 100, plugged = 0))
        assertFalse(ScreenRecordService.shouldStopForLowBattery(level = 1, scale = 0, plugged = 0))
    }

    @Test
    fun `computeStorageCheckIntervalSeconds adapts across 2 GiB and 500 MiB thresholds`() {
        val mib = 1024L * 1024L
        val gib = 1024L * mib

        assertEquals(45L, ScreenRecordService.computeStorageCheckIntervalSeconds(10L * gib))
        assertEquals(45L, ScreenRecordService.computeStorageCheckIntervalSeconds(2L * gib + 1L))

        // Exact 2 GiB falls into [500 MiB, 2 GiB] -> 15s
        assertEquals(15L, ScreenRecordService.computeStorageCheckIntervalSeconds(2L * gib))
        assertEquals(15L, ScreenRecordService.computeStorageCheckIntervalSeconds(1L * gib))
        assertEquals(15L, ScreenRecordService.computeStorageCheckIntervalSeconds(500L * mib))

        // Below 500 MiB polls every 5s
        assertEquals(5L, ScreenRecordService.computeStorageCheckIntervalSeconds(500L * mib - 1L))
        assertEquals(5L, ScreenRecordService.computeStorageCheckIntervalSeconds(150L * mib))
        assertEquals(5L, ScreenRecordService.computeStorageCheckIntervalSeconds(0L))
        assertEquals(5L, ScreenRecordService.computeStorageCheckIntervalSeconds(-1L))
    }

    @Test
    fun `computeElapsedActiveMs and notification chronometer offset track active duration accurately`() {
        assertEquals(
            0L,
            ScreenRecordService.computeElapsedActiveMs(
                accumulatedMs = 12_000L,
                segmentStartElapsedMs = 1_000L,
                isRunning = false,
                isPaused = false,
                nowElapsedMs = 5_000L
            )
        )

        assertEquals(
            16_000L,
            ScreenRecordService.computeElapsedActiveMs(
                accumulatedMs = 12_000L,
                segmentStartElapsedMs = 10_000L,
                isRunning = true,
                isPaused = false,
                nowElapsedMs = 14_000L
            )
        )

        assertEquals(
            12_000L,
            ScreenRecordService.computeElapsedActiveMs(
                accumulatedMs = 12_000L,
                segmentStartElapsedMs = 10_000L,
                isRunning = true,
                isPaused = true,
                nowElapsedMs = 25_000L
            )
        )

        assertEquals(
            988_000L,
            ScreenRecordService.computeNotificationChronometerWhenMs(
                nowWallMs = 1_000_000L,
                elapsedActiveMs = 12_000L
            )
        )
        assertEquals(
            1_000_000L,
            ScreenRecordService.computeNotificationChronometerWhenMs(
                nowWallMs = 1_000_000L,
                elapsedActiveMs = -500L
            )
        )
    }

    @Test
    fun `shakeDetector ignores warmup and normal motion and triggers on two deliberate shakes`() {
        val detector = ScreenRecordService.ShakeDetector()
        detector.reset(startElapsedMs = 10_000L)

        // Ignored during initial 1.5s warmup
        assertFalse(detector.onSample(30f, 0f, 0f, nowElapsedMs = 10_500L))
        assertFalse(detector.onSample(30f, 0f, 0f, nowElapsedMs = 11_000L))

        // 1g resting gravity and gentle tilt are ignored
        assertFalse(detector.onSample(0f, 9.81f, 0f, nowElapsedMs = 12_000L))
        assertFalse(detector.onSample(6f, 8f, 6f, nowElapsedMs = 12_250L))

        // Single shake spike does not trigger stop by itself
        assertFalse(detector.onSample(25f, 0f, 0f, nowElapsedMs = 13_000L))

        // Spike too close (< 120ms) is debounced
        assertFalse(detector.onSample(25f, 0f, 0f, nowElapsedMs = 13_080L))

        // Second spike after > 1200ms starts a new window instead of triggering
        assertFalse(detector.onSample(25f, 0f, 0f, nowElapsedMs = 14_300L))

        // Second shake within 1200ms window triggers stop
        assertTrue(detector.onSample(-25f, 0f, 0f, nowElapsedMs = 14_600L))
    }
}
