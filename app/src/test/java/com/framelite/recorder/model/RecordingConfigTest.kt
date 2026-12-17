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
    fun `videoBitrateOption resolves preset or explicit override and createForPreset clamps bounds`() {
        assertEquals(12_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P1080_60))
        assertEquals(8_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P720_60))
        assertEquals(5_000_000, VideoBitrateOption.AUTO.resolveBitrateBps(QualityPreset.P720_30))
        assertEquals(16_000_000, VideoBitrateOption.MBPS_16.resolveBitrateBps(QualityPreset.P720_30))
        assertEquals(20_000_000, VideoBitrateOption.MBPS_20.resolveBitrateBps(QualityPreset.P1080_60))

        val explicit = RecordingConfig.createForPreset(
            screenWidth = 1080,
            screenHeight = 2400,
            densityDpi = 420,
            preset = QualityPreset.P720_60,
            videoBitrateBps = VideoBitrateOption.MBPS_20.resolveBitrateBps(QualityPreset.P720_60),
            countdownSeconds = 5
        )
        assertEquals(20_000_000, explicit.videoBitrateBps)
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
            preset = QualityPreset.P720_30,
            useHevc = true,
            audioMode = AudioCaptureMode.MIC_ONLY,
            showFloatingControls = false,
            videoBitrateBps = 16_000_000,
            countdownSeconds = 10
        )

        val bytes = ByteArrayOutputStream().use { baos ->
            ObjectOutputStream(baos).use { oos ->
                oos.writeObject(original)
                oos.writeObject(QualityPreset.P720_30)
            }
            baos.toByteArray()
        }

        ObjectInputStream(ByteArrayInputStream(bytes)).use { ois ->
            val restoredConfig = ois.readObject() as RecordingConfig
            val restoredPreset = ois.readObject() as QualityPreset
            assertEquals(original, restoredConfig)
            assertEquals(QualityPreset.P720_30, restoredPreset)
        }
    }
}
