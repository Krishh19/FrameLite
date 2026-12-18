package com.framelite.recorder.engine

import com.framelite.recorder.model.FramePacingMode
import com.framelite.recorder.model.QualityPreset
import com.framelite.recorder.model.RecordingConfig
import com.framelite.recorder.service.ScreenRecordService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEncoderPolicyTest {

    @Test
    fun `shouldEnableLowLatency enables KEY_LATENCY 0 only at 60 FPS and above`() {
        assertFalse(VideoEncoderEngine.shouldEnableLowLatency(30))
        assertFalse(VideoEncoderEngine.shouldEnableLowLatency(59))
        assertTrue(VideoEncoderEngine.shouldEnableLowLatency(60))
        assertTrue(VideoEncoderEngine.shouldEnableLowLatency(90))
        assertTrue(VideoEncoderEngine.shouldEnableLowLatency(120))
    }

    @Test
    fun `framePacingMode repeatPreviousFrameAfterUs matches strict CFR vs 100ms VFR`() {
        assertEquals(100_000L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(30))
        assertEquals(16_666L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(60))
        assertEquals(11_111L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(90))
        assertEquals(8_333L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(120))

        assertEquals(33_333L, FramePacingMode.STRICT_CFR.repeatPreviousFrameAfterUs(30))
        assertEquals(16_666L, FramePacingMode.STRICT_CFR.repeatPreviousFrameAfterUs(60))

        assertEquals(100_000L, FramePacingMode.BATTERY_VFR.repeatPreviousFrameAfterUs(30))
        assertEquals(100_000L, FramePacingMode.BATTERY_VFR.repeatPreviousFrameAfterUs(60))
        assertEquals(100_000L, FramePacingMode.BATTERY_VFR.repeatPreviousFrameAfterUs(120))
    }

    @Test
    fun `auto bitrate scales only when HEVC succeeds and AVC fallback stays unscaled`() {
        val autoHevcConfig = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            useHevc = true,
            isAutoBitrate = true
        )
        val hevcInitial = autoHevcConfig.resolveEncoderBitrateBps(isHevcActive = true)
        val avcFallbackInitial = autoHevcConfig.resolveEncoderBitrateBps(isHevcActive = false)
        assertEquals(9_000_000, hevcInitial)
        assertEquals(12_000_000, avcFallbackInitial)

        // Thermal throttling scales from activeInitialBitrateBps (HEVC 9M -> 6.3M, AVC 12M -> 8.4M)
        assertEquals(6_300_000, ScreenRecordService.computeThrottledBitrateBps(hevcInitial))
        assertEquals(8_400_000, ScreenRecordService.computeThrottledBitrateBps(avcFallbackInitial))

        val manualHevcConfig = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            useHevc = true,
            videoBitrateBps = 12_000_000,
            isAutoBitrate = false
        )
        assertEquals(12_000_000, manualHevcConfig.resolveEncoderBitrateBps(isHevcActive = true))
        assertEquals(12_000_000, manualHevcConfig.resolveEncoderBitrateBps(isHevcActive = false))
    }
}
