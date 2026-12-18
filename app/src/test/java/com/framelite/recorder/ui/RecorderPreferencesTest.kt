package com.framelite.recorder.ui

import android.content.SharedPreferences
import com.framelite.recorder.model.AudioCaptureMode
import com.framelite.recorder.model.CaptureOrientation
import com.framelite.recorder.model.FramePacingMode
import com.framelite.recorder.model.QualityPreset
import com.framelite.recorder.model.RecordingConfig
import com.framelite.recorder.model.VideoBitrateOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderPreferencesTest {

    @Test
    fun `pure clampGainPercent and sanitizeCountdownSeconds enforce expected bounds`() {
        assertEquals(0, RecorderPreferences.clampGainPercent(-10))
        assertEquals(0, RecorderPreferences.clampGainPercent(0))
        assertEquals(100, RecorderPreferences.clampGainPercent(100))
        assertEquals(150, RecorderPreferences.clampGainPercent(150))
        assertEquals(150, RecorderPreferences.clampGainPercent(300))

        assertEquals(0, RecorderPreferences.sanitizeCountdownSeconds(0))
        assertEquals(3, RecorderPreferences.sanitizeCountdownSeconds(3))
        assertEquals(5, RecorderPreferences.sanitizeCountdownSeconds(5))
        assertEquals(10, RecorderPreferences.sanitizeCountdownSeconds(10))
        assertEquals(0, RecorderPreferences.sanitizeCountdownSeconds(-5))
        assertEquals(0, RecorderPreferences.sanitizeCountdownSeconds(7))
        assertEquals(0, RecorderPreferences.sanitizeCountdownSeconds(60))
    }

    @Test
    fun `enum parsers return matching values and safe defaults on invalid inputs`() {
        assertEquals(QualityPreset.P1080_120, RecorderPreferences.parseQualityPreset("P1080_120"))
        assertEquals(QualityPreset.P1080_60, RecorderPreferences.parseQualityPreset(null))
        assertEquals(QualityPreset.P1080_60, RecorderPreferences.parseQualityPreset("INVALID_PRESET"))

        assertEquals(VideoBitrateOption.MBPS_24, RecorderPreferences.parseBitrateOption("MBPS_24"))
        assertEquals(VideoBitrateOption.AUTO, RecorderPreferences.parseBitrateOption("  "))
        assertEquals(VideoBitrateOption.AUTO, RecorderPreferences.parseBitrateOption("UNKNOWN"))

        assertEquals(CaptureOrientation.LANDSCAPE, RecorderPreferences.parseOrientation("LANDSCAPE"))
        assertEquals(CaptureOrientation.AUTO, RecorderPreferences.parseOrientation(null))
        assertEquals(CaptureOrientation.AUTO, RecorderPreferences.parseOrientation("SIDEWAYS"))

        assertEquals(AudioCaptureMode.INTERNAL_ONLY, RecorderPreferences.parseAudioMode("INTERNAL_ONLY"))
        assertEquals(AudioCaptureMode.INTERNAL_AND_MIC, RecorderPreferences.parseAudioMode(""))
        assertEquals(AudioCaptureMode.INTERNAL_AND_MIC, RecorderPreferences.parseAudioMode("BAD_MODE"))

        assertEquals(FramePacingMode.STRICT_CFR, RecorderPreferences.parseFramePacingMode("STRICT_CFR"))
        assertEquals(FramePacingMode.BATTERY_VFR, RecorderPreferences.parseFramePacingMode("BATTERY_VFR"))
        assertEquals(FramePacingMode.AUTO, RecorderPreferences.parseFramePacingMode(null))
        assertEquals(FramePacingMode.AUTO, RecorderPreferences.parseFramePacingMode("  "))
        assertEquals(FramePacingMode.AUTO, RecorderPreferences.parseFramePacingMode("UNKNOWN_PACING"))
    }

    @Test
    fun `load returns defaults when empty and save round trips clamped settings`() {
        val fakePrefs = InMemorySharedPreferences()
        val prefs = RecorderPreferences(fakePrefs)

        val initial = prefs.load()
        assertEquals(RecorderSettings(), initial)
        assertEquals(100, initial.micGainPercent)
        assertEquals(100, initial.internalGainPercent)

        prefs.save(
            RecorderSettings(
                qualityPreset = QualityPreset.P1080_90,
                bitrateOption = VideoBitrateOption.MBPS_24,
                useHevc = true,
                orientation = CaptureOrientation.PORTRAIT,
                audioMode = AudioCaptureMode.MIC_ONLY,
                micGainPercent = 220, // should clamp to 150
                internalGainPercent = -15, // should clamp to 0
                countdownSeconds = 7, // should sanitize to 0
                showFloatingControls = false,
                framePacingMode = FramePacingMode.BATTERY_VFR,
                shakeToStop = true
            )
        )

        val loaded = prefs.load()
        assertEquals(QualityPreset.P1080_90, loaded.qualityPreset)
        assertEquals(VideoBitrateOption.MBPS_24, loaded.bitrateOption)
        assertTrue(loaded.useHevc)
        assertEquals(CaptureOrientation.PORTRAIT, loaded.orientation)
        assertEquals(AudioCaptureMode.MIC_ONLY, loaded.audioMode)
        assertEquals(150, loaded.micGainPercent)
        assertEquals(0, loaded.internalGainPercent)
        assertEquals(0, loaded.countdownSeconds)
        assertFalse(loaded.showFloatingControls)
        assertEquals(FramePacingMode.BATTERY_VFR, loaded.framePacingMode)
        assertTrue(loaded.shakeToStop)

        prefs.save(loaded.copy(framePacingMode = FramePacingMode.STRICT_CFR))
        assertEquals(FramePacingMode.STRICT_CFR, prefs.load().framePacingMode)

        // Gain percentage maps cleanly into RecordingConfig Q8 gains
        assertEquals(306, RecordingConfig.gainPercentToQ8(loaded.micGainPercent))
        assertEquals(0, RecordingConfig.gainPercentToQ8(loaded.internalGainPercent))
    }

    @Test
    fun `load clamps and sanitizes corrupted stored preference values`() {
        val fakePrefs = InMemorySharedPreferences().apply {
            edit()
                .putString("quality_preset", "CORRUPT")
                .putString("bitrate_option", "NOPE")
                .putString("orientation", "INVALID")
                .putString("audio_mode", "UNKNOWN")
                .putInt("mic_gain_percent", 999)
                .putInt("internal_gain_percent", -40)
                .putInt("countdown_seconds", 42)
                .putString("frame_pacing_mode", "CORRUPT_PACING")
                .apply()
        }
        val prefs = RecorderPreferences(fakePrefs)

        val loaded = prefs.load()
        assertEquals(QualityPreset.P1080_60, loaded.qualityPreset)
        assertEquals(VideoBitrateOption.AUTO, loaded.bitrateOption)
        assertEquals(CaptureOrientation.AUTO, loaded.orientation)
        assertEquals(AudioCaptureMode.INTERNAL_AND_MIC, loaded.audioMode)
        assertEquals(150, loaded.micGainPercent)
        assertEquals(0, loaded.internalGainPercent)
        assertEquals(0, loaded.countdownSeconds)
        assertEquals(FramePacingMode.AUTO, loaded.framePacingMode)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?) = apply {
                if (key != null) pending[key] = null
            }

            override fun clear() = apply {
                clearRequested = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearRequested) {
                    data.clear()
                }
                for ((k, v) in pending) {
                    if (v == null) {
                        data.remove(k)
                    } else {
                        data[k] = v
                    }
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }
}
