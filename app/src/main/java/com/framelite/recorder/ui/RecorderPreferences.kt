package com.framelite.recorder.ui

import android.content.Context
import android.content.SharedPreferences
import com.framelite.recorder.model.AudioCaptureMode
import com.framelite.recorder.model.CaptureOrientation
import com.framelite.recorder.model.FramePacingMode
import com.framelite.recorder.model.QualityPreset
import com.framelite.recorder.model.VideoBitrateOption

/**
 * Snapshot of persisted user preferences in [RecorderPreferences].
 */
data class RecorderSettings(
    val qualityPreset: QualityPreset = QualityPreset.P1080_60,
    val bitrateOption: VideoBitrateOption = VideoBitrateOption.AUTO,
    val useHevc: Boolean = false,
    val orientation: CaptureOrientation = CaptureOrientation.AUTO,
    val audioMode: AudioCaptureMode = AudioCaptureMode.INTERNAL_AND_MIC,
    val micGainPercent: Int = RecorderPreferences.DEFAULT_GAIN_PERCENT,
    val internalGainPercent: Int = RecorderPreferences.DEFAULT_GAIN_PERCENT,
    val countdownSeconds: Int = 0,
    val showFloatingControls: Boolean = true,
    val framePacingMode: FramePacingMode = FramePacingMode.AUTO,
    val shakeToStop: Boolean = false
)

/**
 * Lightweight SharedPreferences persistence for FrameLite user selections.
 */
class RecorderPreferences(
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    companion object {
        const val PREFS_NAME = "framelite_prefs"
        const val MIN_GAIN_PERCENT = 0
        const val MAX_GAIN_PERCENT = 150
        const val DEFAULT_GAIN_PERCENT = 100

        private const val KEY_QUALITY_PRESET = "quality_preset"
        private const val KEY_BITRATE_OPTION = "bitrate_option"
        private const val KEY_USE_HEVC = "use_hevc"
        private const val KEY_ORIENTATION = "orientation"
        private const val KEY_AUDIO_MODE = "audio_mode"
        private const val KEY_MIC_GAIN_PERCENT = "mic_gain_percent"
        private const val KEY_INTERNAL_GAIN_PERCENT = "internal_gain_percent"
        private const val KEY_COUNTDOWN_SECONDS = "countdown_seconds"
        private const val KEY_SHOW_FLOATING_CONTROLS = "show_floating_controls"
        private const val KEY_FRAME_PACING_MODE = "frame_pacing_mode"
        private const val KEY_SHAKE_TO_STOP = "shake_to_stop"

        fun clampGainPercent(percent: Int): Int =
            percent.coerceIn(MIN_GAIN_PERCENT, MAX_GAIN_PERCENT)

        fun sanitizeCountdownSeconds(seconds: Int): Int =
            when (seconds) {
                0, 3, 5, 10 -> seconds
                else -> 0
            }

        fun parseQualityPreset(name: String?): QualityPreset =
            enumValueOrDefault(name, QualityPreset.P1080_60)

        fun parseBitrateOption(name: String?): VideoBitrateOption =
            enumValueOrDefault(name, VideoBitrateOption.AUTO)

        fun parseOrientation(name: String?): CaptureOrientation =
            enumValueOrDefault(name, CaptureOrientation.AUTO)

        fun parseAudioMode(name: String?): AudioCaptureMode =
            enumValueOrDefault(name, AudioCaptureMode.INTERNAL_AND_MIC)

        fun parseFramePacingMode(name: String?): FramePacingMode =
            enumValueOrDefault(name, FramePacingMode.AUTO)

        private inline fun <reified T : Enum<T>> enumValueOrDefault(
            name: String?,
            defaultValue: T
        ): T {
            if (name.isNullOrBlank()) return defaultValue
            return try {
                enumValueOf<T>(name)
            } catch (_: IllegalArgumentException) {
                defaultValue
            }
        }
    }

    fun load(): RecorderSettings = RecorderSettings(
        qualityPreset = parseQualityPreset(prefs.getString(KEY_QUALITY_PRESET, null)),
        bitrateOption = parseBitrateOption(prefs.getString(KEY_BITRATE_OPTION, null)),
        useHevc = prefs.getBoolean(KEY_USE_HEVC, false),
        orientation = parseOrientation(prefs.getString(KEY_ORIENTATION, null)),
        audioMode = parseAudioMode(prefs.getString(KEY_AUDIO_MODE, null)),
        micGainPercent = clampGainPercent(
            prefs.getInt(KEY_MIC_GAIN_PERCENT, DEFAULT_GAIN_PERCENT)
        ),
        internalGainPercent = clampGainPercent(
            prefs.getInt(KEY_INTERNAL_GAIN_PERCENT, DEFAULT_GAIN_PERCENT)
        ),
        countdownSeconds = sanitizeCountdownSeconds(
            prefs.getInt(KEY_COUNTDOWN_SECONDS, 0)
        ),
        showFloatingControls = prefs.getBoolean(KEY_SHOW_FLOATING_CONTROLS, true),
        framePacingMode = parseFramePacingMode(prefs.getString(KEY_FRAME_PACING_MODE, null)),
        shakeToStop = prefs.getBoolean(KEY_SHAKE_TO_STOP, false)
    )

    fun save(settings: RecorderSettings) {
        prefs.edit()
            .putString(KEY_QUALITY_PRESET, settings.qualityPreset.name)
            .putString(KEY_BITRATE_OPTION, settings.bitrateOption.name)
            .putBoolean(KEY_USE_HEVC, settings.useHevc)
            .putString(KEY_ORIENTATION, settings.orientation.name)
            .putString(KEY_AUDIO_MODE, settings.audioMode.name)
            .putInt(KEY_MIC_GAIN_PERCENT, clampGainPercent(settings.micGainPercent))
            .putInt(KEY_INTERNAL_GAIN_PERCENT, clampGainPercent(settings.internalGainPercent))
            .putInt(KEY_COUNTDOWN_SECONDS, sanitizeCountdownSeconds(settings.countdownSeconds))
            .putBoolean(KEY_SHOW_FLOATING_CONTROLS, settings.showFloatingControls)
            .putString(KEY_FRAME_PACING_MODE, settings.framePacingMode.name)
            .putBoolean(KEY_SHAKE_TO_STOP, settings.shakeToStop)
            .apply()
    }
}
