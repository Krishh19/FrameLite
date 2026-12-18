package com.framelite.recorder.model

import java.io.Serializable

enum class AudioCaptureMode : Serializable {
    NONE,
    INTERNAL_ONLY,
    MIC_ONLY,
    INTERNAL_AND_MIC
}

enum class CaptureOrientation : Serializable {
    AUTO,
    PORTRAIT,
    LANDSCAPE
}

enum class FramePacingMode : Serializable {
    AUTO,
    STRICT_CFR,
    BATTERY_VFR;

    fun resolvesToStrictCfr(fps: Int): Boolean = when (this) {
        AUTO -> fps >= 60
        STRICT_CFR -> true
        BATTERY_VFR -> false
    }

    fun repeatPreviousFrameAfterUs(fps: Int): Long =
        if (resolvesToStrictCfr(fps)) 1_000_000L / fps.coerceAtLeast(1) else 100_000L
}

enum class QualityPreset(
    val label: String,
    val shortEdgeTarget: Int,
    val fps: Int,
    val videoBitrateBps: Int
) : Serializable {
    P1080_60("1080p 60 FPS", 1080, 60, 12_000_000),
    P1080_90("1080p 90 FPS", 1080, 90, 16_000_000),
    P1080_120("1080p 120 FPS", 1080, 120, 20_000_000),
    P720_60("720p 60 FPS", 720, 60, 8_000_000),
    P720_30("720p 30 FPS (Battery Saver)", 720, 30, 5_000_000)
}

enum class VideoBitrateOption(
    val label: String,
    val bitrateBps: Int?
) : Serializable {
    AUTO("Auto (Preset)", null),
    MBPS_5("5 Mbps", 5_000_000),
    MBPS_8("8 Mbps", 8_000_000),
    MBPS_12("12 Mbps", 12_000_000),
    MBPS_16("16 Mbps", 16_000_000),
    MBPS_20("20 Mbps", 20_000_000),
    MBPS_24("24 Mbps", 24_000_000);

    fun resolveBitrateBps(preset: QualityPreset): Int = bitrateBps ?: preset.videoBitrateBps
}

data class RecordingConfig(
    val rawWidth: Int,
    val rawHeight: Int,
    val densityDpi: Int,
    val fps: Int = 60,
    val videoBitrateBps: Int = 12_000_000, // 12 Mbps for crisp 1080p60
    val useHevc: Boolean = false,
    val audioMode: AudioCaptureMode = AudioCaptureMode.INTERNAL_AND_MIC,
    val audioSampleRate: Int = 48_000,
    val audioBitrateBps: Int = 128_000,
    val showFloatingControls: Boolean = true,
    val countdownSeconds: Int = 0,
    val orientation: CaptureOrientation = CaptureOrientation.AUTO,
    val micGainQ8: Int = DEFAULT_GAIN_Q8,
    val internalAudioGainQ8: Int = DEFAULT_GAIN_Q8,
    val isAutoBitrate: Boolean = false,
    val framePacingMode: FramePacingMode = FramePacingMode.AUTO,
    val shakeToStop: Boolean = false
) : Serializable {

    /**
     * Hardware video encoders (H.264/HEVC) operate on 16x16 macroblocks.
     * Aligning dimensions to multiples of 16 avoids hidden encoder stride/padding
     * buffer allocations and green border corruption on certain SoCs.
     */
    val alignedWidth: Int
        get() = (rawWidth and 15.inv()).coerceAtLeast(16)

    val alignedHeight: Int
        get() = (rawHeight and 15.inv()).coerceAtLeast(16)

    val hasAudio: Boolean
        get() = audioMode != AudioCaptureMode.NONE

    val usesMicrophone: Boolean
        get() = audioMode == AudioCaptureMode.MIC_ONLY || audioMode == AudioCaptureMode.INTERNAL_AND_MIC

    val usesInternalAudio: Boolean
        get() = audioMode == AudioCaptureMode.INTERNAL_ONLY || audioMode == AudioCaptureMode.INTERNAL_AND_MIC

    fun resolveEncoderBitrateBps(isHevcActive: Boolean): Int =
        resolveEncoderBitrateBps(
            videoBitrateBps = videoBitrateBps,
            isAutoBitrate = isAutoBitrate,
            isHevcActive = isHevcActive
        )

    companion object {
        private const val serialVersionUID: Long = 1L
        const val DEFAULT_GAIN_Q8 = 204
        const val MAX_GAIN_Q8 = 384

        fun resolveEncoderBitrateBps(
            videoBitrateBps: Int,
            isAutoBitrate: Boolean,
            isHevcActive: Boolean
        ): Int = if (isAutoBitrate && isHevcActive) {
            ((videoBitrateBps.toLong() * 3L) / 4L).toInt().coerceAtLeast(1_000_000)
        } else {
            videoBitrateBps.coerceAtLeast(1_000_000)
        }

        fun gainPercentToQ8(percent: Int): Int =
            ((percent.coerceIn(0, 150) * DEFAULT_GAIN_Q8) + 50) / 100

        fun createScaled1080p60(
            screenWidth: Int,
            screenHeight: Int,
            densityDpi: Int,
            audioMode: AudioCaptureMode = AudioCaptureMode.INTERNAL_AND_MIC
        ): RecordingConfig = createForPreset(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            densityDpi = densityDpi,
            preset = QualityPreset.P1080_60,
            audioMode = audioMode
        )

        fun createForPreset(
            screenWidth: Int,
            screenHeight: Int,
            densityDpi: Int,
            preset: QualityPreset,
            useHevc: Boolean = false,
            audioMode: AudioCaptureMode = AudioCaptureMode.INTERNAL_AND_MIC,
            showFloatingControls: Boolean = true,
            videoBitrateBps: Int = preset.videoBitrateBps,
            countdownSeconds: Int = 0,
            orientation: CaptureOrientation = CaptureOrientation.AUTO,
            micGainQ8: Int = DEFAULT_GAIN_Q8,
            internalAudioGainQ8: Int = DEFAULT_GAIN_Q8,
            isAutoBitrate: Boolean = false,
            framePacingMode: FramePacingMode = FramePacingMode.AUTO,
            shakeToStop: Boolean = false
        ): RecordingConfig {
            val safeWidth = screenWidth.coerceAtLeast(16)
            val safeHeight = screenHeight.coerceAtLeast(16)
            val (orientedWidth, orientedHeight) = when {
                orientation == CaptureOrientation.PORTRAIT && safeWidth > safeHeight ->
                    safeHeight to safeWidth
                orientation == CaptureOrientation.LANDSCAPE && safeHeight > safeWidth ->
                    safeHeight to safeWidth
                else -> safeWidth to safeHeight
            }
            val safeDpi = densityDpi.coerceAtLeast(1)
            val safeBitrateBps = videoBitrateBps.coerceAtLeast(1_000_000)
            val safeCountdownSeconds = countdownSeconds.coerceAtLeast(0)
            val safeMicGainQ8 = micGainQ8.coerceIn(0, MAX_GAIN_Q8)
            val safeInternalAudioGainQ8 = internalAudioGainQ8.coerceIn(0, MAX_GAIN_Q8)
            val shortEdge = minOf(orientedWidth, orientedHeight)
            val (targetW, targetH) = if (shortEdge > preset.shortEdgeTarget) {
                val scaledW = ((orientedWidth.toLong() * preset.shortEdgeTarget) / shortEdge)
                    .toInt()
                    .coerceAtLeast(16)
                val scaledH = ((orientedHeight.toLong() * preset.shortEdgeTarget) / shortEdge)
                    .toInt()
                    .coerceAtLeast(16)
                scaledW to scaledH
            } else {
                orientedWidth to orientedHeight
            }
            return RecordingConfig(
                rawWidth = targetW,
                rawHeight = targetH,
                densityDpi = safeDpi,
                fps = preset.fps,
                videoBitrateBps = safeBitrateBps,
                useHevc = useHevc,
                audioMode = audioMode,
                showFloatingControls = showFloatingControls,
                countdownSeconds = safeCountdownSeconds,
                orientation = orientation,
                micGainQ8 = safeMicGainQ8,
                internalAudioGainQ8 = safeInternalAudioGainQ8,
                isAutoBitrate = isAutoBitrate,
                framePacingMode = framePacingMode,
                shakeToStop = shakeToStop
            )
        }
    }
}
