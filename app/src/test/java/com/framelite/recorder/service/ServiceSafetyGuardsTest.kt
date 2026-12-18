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
}
