package com.framelite.recorder.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class RecordingConfigTest {

    @Test
    fun `alignedWidth and alignedHeight round down to multiples of 16`() {
        val config1080 = RecordingConfig(rawWidth = 1080, rawHeight = 2400, densityDpi = 420)
        assertEquals(1072, config1080.alignedWidth)
        assertEquals(2400, config1080.alignedHeight)
        assertEquals(0, config1080.alignedWidth % 16)
        assertEquals(0, config1080.alignedHeight % 16)

        val oddConfig = RecordingConfig(rawWidth = 1085, rawHeight = 2399, densityDpi = 420)
        assertEquals(1072, oddConfig.alignedWidth)
        assertEquals(2384, oddConfig.alignedHeight)
        assertEquals(0, oddConfig.alignedWidth % 16)
        assertEquals(0, oddConfig.alignedHeight % 16)

        val smallOdd = RecordingConfig(rawWidth = 725, rawHeight = 1603, densityDpi = 320)
        assertEquals(720, smallOdd.alignedWidth)
        assertEquals(1600, smallOdd.alignedHeight)

        val belowBoundary = RecordingConfig(rawWidth = 725, rawHeight = 1599, densityDpi = 320)
        assertEquals(720, belowBoundary.alignedWidth)
        assertEquals(1584, belowBoundary.alignedHeight)
    }

    @Test
    fun `alignedWidth and alignedHeight enforce minimum 16px floor`() {
        val tiny = RecordingConfig(rawWidth = 8, rawHeight = 15, densityDpi = 160)
        assertEquals(16, tiny.alignedWidth)
        assertEquals(16, tiny.alignedHeight)
    }

    @Test
    fun `createForPreset P1080_60 configures 60fps 12Mbps and aligns 1080x2400`() {
        val config = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60
        )

        assertEquals(1080, config.rawWidth)
        assertEquals(2400, config.rawHeight)
        assertEquals(1072, config.alignedWidth)
        assertEquals(2400, config.alignedHeight)
        assertEquals(60, config.fps)
        assertEquals(12_000_000, config.videoBitrateBps)
        assertEquals(420, config.densityDpi)
        assertFalse(config.useHevc)
        assertEquals(AudioCaptureMode.INTERNAL_AND_MIC, config.audioMode)
        assertTrue(config.showFloatingControls)
    }

    @Test
    fun `createForPreset P720_60 downscales 1080x2400 to 720x1600 at 60fps 8Mbps`() {
        val config = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P720_60
        )

        assertEquals(720, config.rawWidth)
        assertEquals(1600, config.rawHeight)
        assertEquals(720, config.alignedWidth)
        assertEquals(1600, config.alignedHeight)
        assertEquals(60, config.fps)
        assertEquals(8_000_000, config.videoBitrateBps)
    }

    @Test
    fun `createForPreset P720_30 sets 30fps 5Mbps and aligns scaled odd height`() {
        val config = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2340,
            densityDpi = 440,
            preset = QualityPreset.P720_30
        )

        // 2340 * 720 / 1080 = 1560 -> aligned down to multiple of 16 = 1552
        assertEquals(720, config.rawWidth)
        assertEquals(1560, config.rawHeight)
        assertEquals(720, config.alignedWidth)
        assertEquals(1552, config.alignedHeight)
        assertEquals(0, config.alignedWidth % 16)
        assertEquals(0, config.alignedHeight % 16)
        assertEquals(30, config.fps)
        assertEquals(5_000_000, config.videoBitrateBps)
    }

    @Test
    fun `createForPreset never upscales screens smaller than preset target`() {
        val hd720On1080Preset = RecordingConfig.createForPreset(
            screenWidth = 720,
            screenHeight = 1600,
            densityDpi = 320,
            preset = QualityPreset.P1080_60
        )
        assertEquals(720, hd720On1080Preset.rawWidth)
        assertEquals(1600, hd720On1080Preset.rawHeight)
        assertEquals(720, hd720On1080Preset.alignedWidth)
        assertEquals(1600, hd720On1080Preset.alignedHeight)

        val smallOn720Preset = RecordingConfig.createForPreset(
            screenWidth = 480,
            screenHeight = 800,
            densityDpi = 240,
            preset = QualityPreset.P720_60
        )
        assertEquals(480, smallOn720Preset.rawWidth)
        assertEquals(800, smallOn720Preset.rawHeight)
        assertEquals(480, smallOn720Preset.alignedWidth)
        assertEquals(800, smallOn720Preset.alignedHeight)
    }

    @Test
    fun `createForPreset scales landscape screens using short edge`() {
        val landscape = RecordingConfig.createForPreset(
            screenWidth = 2400,
            screenHeight = 1080,
            densityDpi = 420,
            preset = QualityPreset.P720_60
        )
        assertEquals(1600, landscape.rawWidth)
        assertEquals(720, landscape.rawHeight)
        assertEquals(1600, landscape.alignedWidth)
        assertEquals(720, landscape.alignedHeight)
    }

    @Test
    fun `createForPreset forwards useHevc audioMode and showFloatingControls flags`() {
        val config = RecordingConfig.createForPreset(
            screenWidth = 1440,
            screenHeight = 3200,
            densityDpi = 560,
            preset = QualityPreset.P1080_60,
            useHevc = true,
            audioMode = AudioCaptureMode.INTERNAL_ONLY,
            showFloatingControls = false
        )

        assertEquals(1080, config.rawWidth)
        assertEquals(2400, config.rawHeight)
        assertTrue(config.useHevc)
        assertEquals(AudioCaptureMode.INTERNAL_ONLY, config.audioMode)
        assertFalse(config.showFloatingControls)
    }

    @Test
    fun `createScaled1080p60 matches P1080_60 preset defaults`() {
        val legacy = RecordingConfig.createScaled1080p60(
            screenWidth = 1440,
            screenHeight = 3200,
            densityDpi = 560,
            audioMode = AudioCaptureMode.MIC_ONLY
        )
        val preset = RecordingConfig.createForPreset(
            screenWidth = 1440,
            screenHeight = 3200,
            densityDpi = 560,
            preset = QualityPreset.P1080_60,
            audioMode = AudioCaptureMode.MIC_ONLY
        )
        assertEquals(preset, legacy)
    }

    @Test
    fun `audioMode flags report accurate capture requirements`() {
        val none = RecordingConfig(1080, 1920, 420, audioMode = AudioCaptureMode.NONE)
        assertFalse(none.hasAudio)
        assertFalse(none.usesMicrophone)
        assertFalse(none.usesInternalAudio)

        val internalOnly = RecordingConfig(1080, 1920, 420, audioMode = AudioCaptureMode.INTERNAL_ONLY)
        assertTrue(internalOnly.hasAudio)
        assertFalse(internalOnly.usesMicrophone)
        assertTrue(internalOnly.usesInternalAudio)

        val micOnly = RecordingConfig(1080, 1920, 420, audioMode = AudioCaptureMode.MIC_ONLY)
        assertTrue(micOnly.hasAudio)
        assertTrue(micOnly.usesMicrophone)
        assertFalse(micOnly.usesInternalAudio)

        val dual = RecordingConfig(1080, 1920, 420, audioMode = AudioCaptureMode.INTERNAL_AND_MIC)
        assertTrue(dual.hasAudio)
        assertTrue(dual.usesMicrophone)
        assertTrue(dual.usesInternalAudio)
    }

    @Test
    fun `qualityPreset metadata matches PRD FR-08 specs`() {
        assertEquals("1080p 60 FPS", QualityPreset.P1080_60.label)
        assertEquals(1080, QualityPreset.P1080_60.shortEdgeTarget)
        assertEquals(60, QualityPreset.P1080_60.fps)
        assertEquals(12_000_000, QualityPreset.P1080_60.videoBitrateBps)

        assertEquals("1080p 90 FPS", QualityPreset.P1080_90.label)
        assertEquals(1080, QualityPreset.P1080_90.shortEdgeTarget)
        assertEquals(90, QualityPreset.P1080_90.fps)
        assertEquals(16_000_000, QualityPreset.P1080_90.videoBitrateBps)

        assertEquals("1080p 120 FPS", QualityPreset.P1080_120.label)
        assertEquals(1080, QualityPreset.P1080_120.shortEdgeTarget)
        assertEquals(120, QualityPreset.P1080_120.fps)
        assertEquals(20_000_000, QualityPreset.P1080_120.videoBitrateBps)

        assertEquals("720p 60 FPS", QualityPreset.P720_60.label)
        assertEquals(720, QualityPreset.P720_60.shortEdgeTarget)
        assertEquals(60, QualityPreset.P720_60.fps)
        assertEquals(8_000_000, QualityPreset.P720_60.videoBitrateBps)

        assertEquals("720p 30 FPS (Battery Saver)", QualityPreset.P720_30.label)
        assertEquals(720, QualityPreset.P720_30.shortEdgeTarget)
        assertEquals(30, QualityPreset.P720_30.fps)
        assertEquals(5_000_000, QualityPreset.P720_30.videoBitrateBps)
    }

    @Test
    fun `createForPreset supports P1080_90 and P1080_120 with expected fps bitrates and alignment`() {
        val p90 = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_90
        )
        assertEquals(90, p90.fps)
        assertEquals(16_000_000, p90.videoBitrateBps)
        assertEquals(1072, p90.alignedWidth)
        assertEquals(2400, p90.alignedHeight)

        val p120 = RecordingConfig.createForPreset(
            screenWidth = 1440,
            screenHeight = 3120,
            densityDpi = 560,
            preset = QualityPreset.P1080_120
        )
        assertEquals(120, p120.fps)
        assertEquals(20_000_000, p120.videoBitrateBps)
        assertEquals(1080, p120.rawWidth)
        assertEquals(2340, p120.rawHeight)
        assertEquals(1072, p120.alignedWidth)
        assertEquals(2336, p120.alignedHeight)
        assertEquals(0, p120.alignedWidth % 16)
        assertEquals(0, p120.alignedHeight % 16)
    }

    @Test
    fun `captureOrientation swaps dimensions for PORTRAIT and LANDSCAPE and preserves AUTO`() {
        val autoPortrait = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            orientation = CaptureOrientation.AUTO
        )
        assertEquals(1080, autoPortrait.rawWidth)
        assertEquals(2400, autoPortrait.rawHeight)
        assertEquals(1072, autoPortrait.alignedWidth)
        assertEquals(2400, autoPortrait.alignedHeight)

        val autoLandscape = RecordingConfig.createForPreset(
            screenWidth = 2400,
            screenHeight = 1080,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            orientation = CaptureOrientation.AUTO
        )
        assertEquals(2400, autoLandscape.rawWidth)
        assertEquals(1080, autoLandscape.rawHeight)
        assertEquals(2400, autoLandscape.alignedWidth)
        assertEquals(1072, autoLandscape.alignedHeight)

        // Landscape screen locked to PORTRAIT swaps before scaling and aligns 16px
        val forcedPortrait = RecordingConfig.createForPreset(
            screenWidth = 2340,
            screenHeight = 1080,
            densityDpi = 420,
            preset = QualityPreset.P720_60,
            orientation = CaptureOrientation.PORTRAIT
        )
        assertEquals(CaptureOrientation.PORTRAIT, forcedPortrait.orientation)
        assertEquals(720, forcedPortrait.rawWidth)
        assertEquals(1560, forcedPortrait.rawHeight)
        assertEquals(720, forcedPortrait.alignedWidth)
        assertEquals(1552, forcedPortrait.alignedHeight)

        // Already portrait stays portrait
        val alreadyPortrait = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_90,
            orientation = CaptureOrientation.PORTRAIT
        )
        assertEquals(1080, alreadyPortrait.rawWidth)
        assertEquals(2400, alreadyPortrait.rawHeight)
        assertEquals(1072, alreadyPortrait.alignedWidth)
        assertEquals(2400, alreadyPortrait.alignedHeight)

        // Portrait screen locked to LANDSCAPE swaps before scaling and aligns 16px
        val forcedLandscape = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2340,
            densityDpi = 420,
            preset = QualityPreset.P1080_120,
            orientation = CaptureOrientation.LANDSCAPE
        )
        assertEquals(CaptureOrientation.LANDSCAPE, forcedLandscape.orientation)
        assertEquals(2340, forcedLandscape.rawWidth)
        assertEquals(1080, forcedLandscape.rawHeight)
        assertEquals(2336, forcedLandscape.alignedWidth)
        assertEquals(1072, forcedLandscape.alignedHeight)

        // Already landscape stays landscape
        val alreadyLandscape = RecordingConfig.createForPreset(
            screenWidth = 2400,
            screenHeight = 1080,
            densityDpi = 420,
            preset = QualityPreset.P720_60,
            orientation = CaptureOrientation.LANDSCAPE
        )
        assertEquals(1600, alreadyLandscape.rawWidth)
        assertEquals(720, alreadyLandscape.rawHeight)
        assertEquals(1600, alreadyLandscape.alignedWidth)
        assertEquals(720, alreadyLandscape.alignedHeight)
    }

    @Test
    fun `gainPercentToQ8 scales 0 to 150 percent cleanly and clamps out of range inputs`() {
        assertEquals(204, RecordingConfig.DEFAULT_GAIN_Q8)
        assertEquals(384, RecordingConfig.MAX_GAIN_Q8)

        assertEquals(0, RecordingConfig.gainPercentToQ8(-25))
        assertEquals(0, RecordingConfig.gainPercentToQ8(0))
        assertEquals(102, RecordingConfig.gainPercentToQ8(50))
        assertEquals(204, RecordingConfig.gainPercentToQ8(100))
        assertEquals(255, RecordingConfig.gainPercentToQ8(125))
        assertEquals(306, RecordingConfig.gainPercentToQ8(150))
        assertEquals(306, RecordingConfig.gainPercentToQ8(250))
    }

    @Test
    fun `micGainQ8 and internalAudioGainQ8 are clamped to 0 through 384 in createForPreset`() {
        val defaults = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60
        )
        assertEquals(204, defaults.micGainQ8)
        assertEquals(204, defaults.internalAudioGainQ8)

        val clampedLowAndHigh = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            micGainQ8 = -50,
            internalAudioGainQ8 = 999
        )
        assertEquals(0, clampedLowAndHigh.micGainQ8)
        assertEquals(384, clampedLowAndHigh.internalAudioGainQ8)

        val validBounds = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            micGainQ8 = 0,
            internalAudioGainQ8 = 384
        )
        assertEquals(0, validBounds.micGainQ8)
        assertEquals(384, validBounds.internalAudioGainQ8)
    }

    @Test
    fun `videoBitrateOption resolves preset or explicit override and createForPreset clamps bounds`() {
        assertEquals(12_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P1080_60))
        assertEquals(16_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P1080_90))
        assertEquals(20_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P1080_120))
        assertEquals(8_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P720_60))
        assertEquals(5_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P720_30))
        assertEquals(16_000_000, VideoBitrateOption.MBPS_16.resolveBitrateBps(QualityPreset.P720_30))
        assertEquals(20_000_000, VideoBitrateOption.MBPS_20.resolveBitrateBps(QualityPreset.P1080_60))
        assertEquals(24_000_000, VideoBitrateOption.MBPS_24.resolveBitrateBps(QualityPreset.P1080_120))

        val explicit = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P720_60,
            videoBitrateBps = VideoBitrateOption.MBPS_24.resolveBitrateBps(QualityPreset.P720_60),
            countdownSeconds = 5
        )
        assertEquals(24_000_000, explicit.videoBitrateBps)
        assertEquals(5, explicit.countdownSeconds)

        val clamped = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            videoBitrateBps = 250_000,
            countdownSeconds = -3
        )
        assertEquals(1_000_000, clamped.videoBitrateBps)
        assertEquals(0, clamped.countdownSeconds)
    }

    @Test
    fun `recordingConfig and qualityPreset survive Java serialization round trip`() {
        val original = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_120,
            useHevc = true,
            audioMode = AudioCaptureMode.MIC_ONLY,
            showFloatingControls = false,
            videoBitrateBps = 24_000_000,
            countdownSeconds = 10,
            orientation = CaptureOrientation.LANDSCAPE,
            micGainQ8 = 306,
            internalAudioGainQ8 = 102,
            isAutoBitrate = true,
            framePacingMode = FramePacingMode.BATTERY_VFR,
            shakeToStop = true
        )

        val bytes = ByteArrayOutputStream().use { baos ->
            ObjectOutputStream(baos).use { oos ->
                oos.writeObject(original)
                oos.writeObject(QualityPreset.P1080_120)
                oos.writeObject(CaptureOrientation.LANDSCAPE)
                oos.writeObject(VideoBitrateOption.MBPS_24)
                oos.writeObject(FramePacingMode.STRICT_CFR)
            }
            baos.toByteArray()
        }

        ObjectInputStream(ByteArrayInputStream(bytes)).use { ois ->
            val restoredConfig = ois.readObject() as RecordingConfig
            val restoredPreset = ois.readObject() as QualityPreset
            val restoredOrientation = ois.readObject() as CaptureOrientation
            val restoredBitrate = ois.readObject() as VideoBitrateOption
            val restoredPacing = ois.readObject() as FramePacingMode
            assertEquals(original, restoredConfig)
            assertTrue(restoredConfig.isAutoBitrate)
            assertEquals(FramePacingMode.BATTERY_VFR, restoredConfig.framePacingMode)
            assertTrue(restoredConfig.shakeToStop)
            assertEquals(QualityPreset.P1080_120, restoredPreset)
            assertEquals(CaptureOrientation.LANDSCAPE, restoredOrientation)
            assertEquals(VideoBitrateOption.MBPS_24, restoredBitrate)
            assertEquals(FramePacingMode.STRICT_CFR, restoredPacing)
        }
    }

    @Test
    fun `resolveEncoderBitrateBps applies 25 percent HEVC savings only for Auto bitrate when HEVC active`() {
        val auto1080p60 = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            useHevc = true,
            isAutoBitrate = true,
            framePacingMode = FramePacingMode.STRICT_CFR
        )
        assertTrue(auto1080p60.isAutoBitrate)
        assertEquals(FramePacingMode.STRICT_CFR, auto1080p60.framePacingMode)
        assertEquals(9_000_000, auto1080p60.resolveEncoderBitrateBps(isHevcActive = true))
        assertEquals(12_000_000, auto1080p60.resolveEncoderBitrateBps(isHevcActive = false))

        val defaultConfig = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60
        )
        assertFalse(defaultConfig.isAutoBitrate)
        assertEquals(FramePacingMode.AUTO, defaultConfig.framePacingMode)

        val auto720p30 = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P720_30,
            useHevc = true,
            isAutoBitrate = true
        )
        assertEquals(3_750_000, auto720p30.resolveEncoderBitrateBps(isHevcActive = true))
        assertEquals(5_000_000, auto720p30.resolveEncoderBitrateBps(isHevcActive = false))

        val manualHevc = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P1080_60,
            useHevc = true,
            videoBitrateBps = 20_000_000,
            isAutoBitrate = false
        )
        assertEquals(20_000_000, manualHevc.resolveEncoderBitrateBps(isHevcActive = true))
        assertEquals(20_000_000, manualHevc.resolveEncoderBitrateBps(isHevcActive = false))

        val floorConfig = RecordingConfig(
            rawWidth = 720,
            rawHeight = 1600,
            densityDpi = 320,
            videoBitrateBps = 1_200_000,
            useHevc = true,
            isAutoBitrate = true
        )
        assertEquals(1_000_000, floorConfig.resolveEncoderBitrateBps(isHevcActive = true))
        assertEquals(1_200_000, floorConfig.resolveEncoderBitrateBps(isHevcActive = false))
    }

    @Test
    fun `framePacingMode resolves CFR vs VFR and repeat intervals across presets`() {
        assertFalse(FramePacingMode.AUTO.resolvesToStrictCfr(30))
        assertEquals(100_000L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(30))
        assertTrue(FramePacingMode.AUTO.resolvesToStrictCfr(60))
        assertEquals(16_666L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(60))
        assertTrue(FramePacingMode.AUTO.resolvesToStrictCfr(90))
        assertEquals(11_111L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(90))
        assertTrue(FramePacingMode.AUTO.resolvesToStrictCfr(120))
        assertEquals(8_333L, FramePacingMode.AUTO.repeatPreviousFrameAfterUs(120))

        assertTrue(FramePacingMode.STRICT_CFR.resolvesToStrictCfr(30))
        assertEquals(33_333L, FramePacingMode.STRICT_CFR.repeatPreviousFrameAfterUs(30))
        assertTrue(FramePacingMode.STRICT_CFR.resolvesToStrictCfr(60))
        assertEquals(16_666L, FramePacingMode.STRICT_CFR.repeatPreviousFrameAfterUs(60))
        assertEquals(1_000_000L, FramePacingMode.STRICT_CFR.repeatPreviousFrameAfterUs(0))

        assertFalse(FramePacingMode.BATTERY_VFR.resolvesToStrictCfr(30))
        assertEquals(100_000L, FramePacingMode.BATTERY_VFR.repeatPreviousFrameAfterUs(30))
        assertFalse(FramePacingMode.BATTERY_VFR.resolvesToStrictCfr(60))
        assertEquals(100_000L, FramePacingMode.BATTERY_VFR.repeatPreviousFrameAfterUs(60))
        assertFalse(FramePacingMode.BATTERY_VFR.resolvesToStrictCfr(120))
        assertEquals(100_000L, FramePacingMode.BATTERY_VFR.repeatPreviousFrameAfterUs(120))
    }
}
