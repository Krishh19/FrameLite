package com.framelite.recorder.ui

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.framelite.recorder.R
import com.framelite.recorder.databinding.ActivityMainBinding
import com.framelite.recorder.databinding.DialogTrimRecordingBinding
import com.framelite.recorder.databinding.ItemRecordingBinding
import com.framelite.recorder.engine.VideoEncoderEngine
import com.framelite.recorder.model.AudioCaptureMode
import com.framelite.recorder.model.CaptureOrientation
import com.framelite.recorder.model.QualityPreset
import com.framelite.recorder.model.RecordingConfig
import com.framelite.recorder.model.RecordingState
import com.framelite.recorder.model.SavedRecording
import com.framelite.recorder.model.VideoBitrateOption
import com.framelite.recorder.service.ScreenRecordService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val KEY_PENDING_CONFIG = "key_pending_config"
        private const val KEY_CONSENT_FLOW_ACTIVE = "key_consent_flow_active"
        private const val KEY_PENDING_DELETE_URI = "key_pending_delete_uri"
        private const val KEY_PENDING_DELETE_NAME = "key_pending_delete_name"
        private const val KEY_RETRY_DELETE_AFTER_SENDER = "key_retry_delete_after_sender"

        private const val MIN_TRIM_SOURCE_DURATION_MS = 2_000L
        private const val REFRESH_RATE_TOLERANCE_HZ = 0.5f

        private const val COLOR_STATUS_MUTED = 0xFF9AA4B2.toInt()
        private const val COLOR_STATUS_GREEN = 0xFF4ADE80.toInt()
        private const val COLOR_STATUS_AMBER = 0xFFFBBF24.toInt()
        private const val COLOR_STATUS_RED = 0xFFF87171.toInt()
        private const val COLOR_BTN_RECORD = 0xFFFF3B30.toInt()
        private const val COLOR_BTN_STOP = 0xFF334155.toInt()
        private const val COLOR_OVERLAY_BTN_TEXT = 0xFFCBD5E1.toInt()
    }

    private data class ScreenMetrics(
        val width: Int,
        val height: Int,
        val densityDpi: Int
    )

    private lateinit var binding: ActivityMainBinding
    private lateinit var recorderPreferences: RecorderPreferences

    private var pendingConfig: RecordingConfig? = null
    private var isConsentFlowActive = false
    private var isRestoringPreferences = false
    private var is90FpsSupported = false
    private var is120FpsSupported = false

    private var pendingDeleteUri: Uri? = null
    private var pendingDeleteDisplayName: String? = null
    private var retryDeleteAfterIntentSender = false
    private var activeDeleteDialog: AlertDialog? = null
    private var activeTrimDialog: AlertDialog? = null
    private var activeTrimJob: Job? = null
    private var recordingsLoadJob: Job? = null
    private var lastObservedState: RecordingState? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val currentConfig = pendingConfig
        if (currentConfig != null && currentConfig.hasAudio) {
            // AudioPlaybackCapture (INTERNAL_ONLY), MIC_ONLY, and INTERNAL_AND_MIC all require RECORD_AUDIO.
            val recordAudioGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!recordAudioGranted) {
                pendingConfig = currentConfig.copy(audioMode = AudioCaptureMode.NONE)
                binding.radioNoAudio.isChecked = true
                Toast.makeText(
                    this,
                    R.string.toast_audio_permission_denied,
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            results[Manifest.permission.POST_NOTIFICATIONS] == false
        ) {
            Toast.makeText(
                this,
                R.string.toast_notifications_permission_denied,
                Toast.LENGTH_SHORT
            ).show()
        }

        launchScreenCaptureConsent()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        isConsentFlowActive = false
        val data = result.data
        val config = pendingConfig
        pendingConfig = null
        if (result.resultCode == Activity.RESULT_OK && data != null && config != null) {
            val serviceIntent = ScreenRecordService.buildStartIntent(
                context = this,
                resultCode = result.resultCode,
                resultData = data,
                config = config
            )
            ContextCompat.startForegroundService(this, serviceIntent)
            // Finish immediately so Android reclaims Activity memory during capture (PRD NFR-05).
            finish()
        } else {
            Toast.makeText(this, R.string.toast_capture_cancelled, Toast.LENGTH_SHORT).show()
        }
    }

    private val deletePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val targetUri = pendingDeleteUri
        val displayName = pendingDeleteDisplayName
        val shouldRetryDelete = retryDeleteAfterIntentSender
        pendingDeleteUri = null
        pendingDeleteDisplayName = null
        retryDeleteAfterIntentSender = false

        if (result.resultCode == Activity.RESULT_OK && targetUri != null) {
            if (shouldRetryDelete) {
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) {
                        try {
                            contentResolver.delete(targetUri, null, null) > 0
                        } catch (_: Exception) {
                            false
                        }
                    }
                    if (deleted) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_recording_deleted, displayName.orEmpty()),
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshRecordingsList()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.toast_recording_delete_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.toast_recording_deleted, displayName.orEmpty()),
                    Toast.LENGTH_SHORT
                ).show()
                refreshRecordingsList()
            }
        } else {
            Toast.makeText(this, R.string.toast_recording_delete_cancelled, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pendingConfig = BundleCompat.getSerializable(
                savedInstanceState,
                KEY_PENDING_CONFIG,
                RecordingConfig::class.java
            )
            isConsentFlowActive = savedInstanceState.getBoolean(KEY_CONSENT_FLOW_ACTIVE, false)
            pendingDeleteUri = savedInstanceState.getString(KEY_PENDING_DELETE_URI)?.toUri()
            pendingDeleteDisplayName = savedInstanceState.getString(KEY_PENDING_DELETE_NAME)
            retryDeleteAfterIntentSender =
                savedInstanceState.getBoolean(KEY_RETRY_DELETE_AFTER_SENDER, false)
        }

        recorderPreferences = RecorderPreferences(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        restorePreferences()
        setupControlListeners()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ScreenRecordService.state.collect { state ->
                    val previous = lastObservedState
                    lastObservedState = state
                    renderState(state)
                    if (previous != null &&
                        previous != state &&
                        (state is RecordingState.Idle || state is RecordingState.Error)
                    ) {
                        refreshRecordingsList()
                    }
                }
            }
        }

        if (savedInstanceState == null) {
            handleQuickStartIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleQuickStartIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshHighRefreshRatePresetSupport()
        refreshOverlayUi()
        refreshRecordingsList()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingConfig?.let { outState.putSerializable(KEY_PENDING_CONFIG, it) }
        outState.putBoolean(KEY_CONSENT_FLOW_ACTIVE, isConsentFlowActive)
        pendingDeleteUri?.let { outState.putString(KEY_PENDING_DELETE_URI, it.toString()) }
        pendingDeleteDisplayName?.let { outState.putString(KEY_PENDING_DELETE_NAME, it) }
        outState.putBoolean(KEY_RETRY_DELETE_AFTER_SENDER, retryDeleteAfterIntentSender)
    }

    override fun onDestroy() {
        activeTrimJob?.cancel()
        activeTrimJob = null
        activeTrimDialog?.dismiss()
        activeTrimDialog = null
        activeDeleteDialog?.dismiss()
        activeDeleteDialog = null
        super.onDestroy()
    }

    private fun setupControlListeners() {
        binding.qualityPresetGroup.setOnCheckedChangeListener { _, _ ->
            persistPreferences()
            refreshIdleStatusIfNeeded()
        }
        binding.bitrateChipGroup.setOnCheckedStateChangeListener { _, _ ->
            persistPreferences()
            refreshIdleStatusIfNeeded()
        }
        binding.codecGroup.setOnCheckedChangeListener { _, _ ->
            refreshHighRefreshRatePresetSupport()
            persistPreferences()
            refreshIdleStatusIfNeeded()
        }
        binding.orientationGroup.setOnCheckedChangeListener { _, _ ->
            refreshHighRefreshRatePresetSupport()
            persistPreferences()
            refreshIdleStatusIfNeeded()
        }
        binding.countdownGroup.setOnCheckedChangeListener { _, _ ->
            persistPreferences()
            refreshIdleStatusIfNeeded()
        }
        binding.audioModeGroup.setOnCheckedChangeListener { _, _ ->
            refreshAudioGainControlsEnabled(isConfigEditableState(ScreenRecordService.state.value))
            persistPreferences()
            refreshIdleStatusIfNeeded()
        }
        binding.seekMicGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvMicGainValue.text = getString(R.string.audio_gain_percent_format, progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                persistPreferences()
            }
        })
        binding.seekInternalGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvInternalGainValue.text =
                    getString(R.string.audio_gain_percent_format, progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                persistPreferences()
            }
        })
        binding.switchFloatingControls.setOnCheckedChangeListener { _, _ ->
            persistPreferences()
            refreshOverlayUi()
        }

        binding.btnToggleRecord.setOnClickListener {
            when (ScreenRecordService.state.value) {
                is RecordingState.Idle,
                is RecordingState.Error -> initiateRecordingFlow()
                is RecordingState.Countdown,
                is RecordingState.Recording,
                is RecordingState.Paused -> sendStopAction()
                is RecordingState.Stopping -> Unit
            }
        }

        binding.btnGrantOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    "package:$packageName".toUri()
                )
                try {
                    startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(
                        this,
                        R.string.toast_overlay_settings_unavailable,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                Toast.makeText(
                    this,
                    R.string.toast_overlay_already_granted,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun restorePreferences() {
        val saved = recorderPreferences.load()
        var presetNeedsFallbackPersist = false

        isRestoringPreferences = true
        try {
            if (saved.useHevc) {
                binding.radioCodecHevc.isChecked = true
            } else {
                binding.radioCodecAvc.isChecked = true
            }

            val bitrateChipId = when (saved.bitrateOption) {
                VideoBitrateOption.AUTO -> R.id.chipBitrateAuto
                VideoBitrateOption.MBPS_5 -> R.id.chipBitrate5
                VideoBitrateOption.MBPS_8 -> R.id.chipBitrate8
                VideoBitrateOption.MBPS_12 -> R.id.chipBitrate12
                VideoBitrateOption.MBPS_16 -> R.id.chipBitrate16
                VideoBitrateOption.MBPS_20 -> R.id.chipBitrate20
                VideoBitrateOption.MBPS_24 -> R.id.chipBitrate24
            }
            binding.bitrateChipGroup.check(bitrateChipId)

            val orientationRadioId = when (saved.orientation) {
                CaptureOrientation.AUTO -> R.id.radioOrientationAuto
                CaptureOrientation.PORTRAIT -> R.id.radioOrientationPortrait
                CaptureOrientation.LANDSCAPE -> R.id.radioOrientationLandscape
            }
            binding.orientationGroup.check(orientationRadioId)

            val countdownRadioId = when (saved.countdownSeconds) {
                3 -> R.id.radioCountdown3s
                5 -> R.id.radioCountdown5s
                10 -> R.id.radioCountdown10s
                else -> R.id.radioCountdownOff
            }
            binding.countdownGroup.check(countdownRadioId)

            val audioRadioId = when (saved.audioMode) {
                AudioCaptureMode.INTERNAL_AND_MIC -> R.id.radioDualAudio
                AudioCaptureMode.INTERNAL_ONLY -> R.id.radioInternalOnly
                AudioCaptureMode.MIC_ONLY -> R.id.radioMicOnly
                AudioCaptureMode.NONE -> R.id.radioNoAudio
            }
            binding.audioModeGroup.check(audioRadioId)

            binding.seekMicGain.progress = saved.micGainPercent
            binding.tvMicGainValue.text =
                getString(R.string.audio_gain_percent_format, saved.micGainPercent)
            binding.seekInternalGain.progress = saved.internalGainPercent
            binding.tvInternalGainValue.text =
                getString(R.string.audio_gain_percent_format, saved.internalGainPercent)

            binding.switchFloatingControls.isChecked = saved.showFloatingControls

            refreshHighRefreshRatePresetSupport()

            val targetPresetId = when (saved.qualityPreset) {
                QualityPreset.P1080_120 -> when {
                    is120FpsSupported -> R.id.radioPreset1080p120
                    is90FpsSupported -> {
                        presetNeedsFallbackPersist = true
                        R.id.radioPreset1080p90
                    }
                    else -> {
                        presetNeedsFallbackPersist = true
                        R.id.radioPreset1080p60
                    }
                }
                QualityPreset.P1080_90 -> if (is90FpsSupported) {
                    R.id.radioPreset1080p90
                } else {
                    presetNeedsFallbackPersist = true
                    R.id.radioPreset1080p60
                }
                QualityPreset.P720_60 -> R.id.radioPreset720p60
                QualityPreset.P720_30 -> R.id.radioPreset720p30
                QualityPreset.P1080_60 -> R.id.radioPreset1080p60
            }
            binding.qualityPresetGroup.check(targetPresetId)
            refreshAudioGainControlsEnabled(isConfigEditableState(ScreenRecordService.state.value))
        } finally {
            isRestoringPreferences = false
        }

        if (presetNeedsFallbackPersist) {
            persistPreferences()
        }
    }

    private fun persistPreferences() {
        if (isRestoringPreferences) return
        recorderPreferences.save(
            RecorderSettings(
                qualityPreset = selectedQualityPreset(),
                bitrateOption = selectedBitrateOption(),
                useHevc = selectedUseHevc(),
                orientation = selectedOrientation(),
                audioMode = selectedAudioMode(),
                micGainPercent = binding.seekMicGain.progress,
                internalGainPercent = binding.seekInternalGain.progress,
                countdownSeconds = selectedCountdownSeconds(),
                showFloatingControls = binding.switchFloatingControls.isChecked
            )
        )
    }

    private fun handleQuickStartIntent(launchIntent: Intent?) {
        if (launchIntent?.getBooleanExtra(ScreenRecordService.EXTRA_QUICK_START, false) == true) {
            launchIntent.removeExtra(ScreenRecordService.EXTRA_QUICK_START)
            if (ScreenRecordService.state.value is RecordingState.Idle && !isConsentFlowActive) {
                initiateRecordingFlow()
            }
        }
    }

    private fun refreshHighRefreshRatePresetSupport() {
        val metrics = getScreenMetrics()
        val maxDisplayHz = getMaxDisplayRefreshRateHz()
        val useHevc = selectedUseHevc()
        val orientation = selectedOrientation()

        is90FpsSupported = isHighRefreshPresetSupported(
            preset = QualityPreset.P1080_90,
            metrics = metrics,
            useHevc = useHevc,
            orientation = orientation,
            maxDisplayHz = maxDisplayHz
        )
        is120FpsSupported = isHighRefreshPresetSupported(
            preset = QualityPreset.P1080_120,
            metrics = metrics,
            useHevc = useHevc,
            orientation = orientation,
            maxDisplayHz = maxDisplayHz
        )

        val label90 = getString(R.string.preset_1080p90)
        binding.radioPreset1080p90.text = if (is90FpsSupported) {
            label90
        } else {
            getString(R.string.preset_unsupported_format, label90)
        }

        val label120 = getString(R.string.preset_1080p120)
        binding.radioPreset1080p120.text = if (is120FpsSupported) {
            label120
        } else {
            getString(R.string.preset_unsupported_format, label120)
        }

        if (binding.radioPreset1080p120.isChecked && !is120FpsSupported) {
            binding.qualityPresetGroup.check(
                if (is90FpsSupported) R.id.radioPreset1080p90 else R.id.radioPreset1080p60
            )
        } else if (binding.radioPreset1080p90.isChecked && !is90FpsSupported) {
            binding.qualityPresetGroup.check(R.id.radioPreset1080p60)
        }

        applyPresetControlsEnabled(isConfigEditableState(ScreenRecordService.state.value))
    }

    private fun isHighRefreshPresetSupported(
        preset: QualityPreset,
        metrics: ScreenMetrics,
        useHevc: Boolean,
        orientation: CaptureOrientation,
        maxDisplayHz: Float
    ): Boolean {
        if (maxDisplayHz + REFRESH_RATE_TOLERANCE_HZ < preset.fps.toFloat()) {
            return false
        }
        val probeConfig = RecordingConfig.createForPreset(
            screenWidth = metrics.width,
            screenHeight = metrics.height,
            densityDpi = metrics.densityDpi,
            preset = preset,
            useHevc = useHevc,
            orientation = orientation
        )
        return VideoEncoderEngine.isFrameRateSupported(
            width = probeConfig.alignedWidth,
            height = probeConfig.alignedHeight,
            fps = preset.fps,
            useHevc = useHevc
        )
    }

    private fun getMaxDisplayRefreshRateHz(): Float {
        val activeDisplay = getCurrentDisplay() ?: return 60f
        val modeMaxHz = activeDisplay.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
        return maxOf(modeMaxHz, activeDisplay.refreshRate, 60f)
    }

    private fun getCurrentDisplay(): Display? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.let { return it }
        }
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: readLegacyDefaultDisplay()
    }

    @Suppress("DEPRECATION")
    private fun readLegacyDefaultDisplay(): Display? = windowManager.defaultDisplay

    private fun refreshIdleStatusIfNeeded() {
        if (ScreenRecordService.state.value is RecordingState.Idle) {
            renderState(RecordingState.Idle)
        }
    }

    private fun initiateRecordingFlow() {
        if (isConsentFlowActive) return

        persistPreferences()
        val config = buildSelectedConfig()
        pendingConfig = config

        val neededPermissions = mutableListOf<String>()
        if (config.hasAudio &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        isConsentFlowActive = true
        if (neededPermissions.isNotEmpty()) {
            permissionLauncher.launch(neededPermissions.toTypedArray())
        } else {
            launchScreenCaptureConsent()
        }
    }

    private fun launchScreenCaptureConsent() {
        try {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
        } catch (_: Exception) {
            isConsentFlowActive = false
            pendingConfig = null
            Toast.makeText(this, R.string.toast_capture_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendStopAction() {
        startService(
            Intent(this, ScreenRecordService::class.java).apply {
                action = ScreenRecordService.ACTION_STOP
            }
        )
    }

    private fun buildSelectedConfig(): RecordingConfig {
        val metrics = getScreenMetrics()
        val preset = selectedQualityPreset()
        val resolvedBitrateBps = selectedBitrateOption().resolveBitrateBps(preset)
        return RecordingConfig.createForPreset(
            screenWidth = metrics.width,
            screenHeight = metrics.height,
            densityDpi = metrics.densityDpi,
            preset = preset,
            useHevc = selectedUseHevc(),
            audioMode = selectedAudioMode(),
            showFloatingControls = binding.switchFloatingControls.isChecked,
            videoBitrateBps = resolvedBitrateBps,
            countdownSeconds = selectedCountdownSeconds(),
            orientation = selectedOrientation(),
            micGainQ8 = RecordingConfig.gainPercentToQ8(binding.seekMicGain.progress),
            internalAudioGainQ8 = RecordingConfig.gainPercentToQ8(binding.seekInternalGain.progress)
        )
    }

    private fun selectedQualityPreset(): QualityPreset =
        when (binding.qualityPresetGroup.checkedRadioButtonId) {
            R.id.radioPreset1080p90 -> if (is90FpsSupported) QualityPreset.P1080_90 else QualityPreset.P1080_60
            R.id.radioPreset1080p120 -> when {
                is120FpsSupported -> QualityPreset.P1080_120
                is90FpsSupported -> QualityPreset.P1080_90
                else -> QualityPreset.P1080_60
            }
            R.id.radioPreset720p60 -> QualityPreset.P720_60
            R.id.radioPreset720p30 -> QualityPreset.P720_30
            else -> QualityPreset.P1080_60
        }

    private fun selectedBitrateOption(): VideoBitrateOption =
        when (binding.bitrateChipGroup.checkedChipId) {
            R.id.chipBitrate5 -> VideoBitrateOption.MBPS_5
            R.id.chipBitrate8 -> VideoBitrateOption.MBPS_8
            R.id.chipBitrate12 -> VideoBitrateOption.MBPS_12
            R.id.chipBitrate16 -> VideoBitrateOption.MBPS_16
            R.id.chipBitrate20 -> VideoBitrateOption.MBPS_20
            R.id.chipBitrate24 -> VideoBitrateOption.MBPS_24
            else -> VideoBitrateOption.AUTO
        }

    private fun selectedOrientation(): CaptureOrientation =
        when (binding.orientationGroup.checkedRadioButtonId) {
            R.id.radioOrientationPortrait -> CaptureOrientation.PORTRAIT
            R.id.radioOrientationLandscape -> CaptureOrientation.LANDSCAPE
            else -> CaptureOrientation.AUTO
        }

    private fun selectedCountdownSeconds(): Int =
        when (binding.countdownGroup.checkedRadioButtonId) {
            R.id.radioCountdown3s -> 3
            R.id.radioCountdown5s -> 5
            R.id.radioCountdown10s -> 10
            else -> 0
        }

    private fun selectedUseHevc(): Boolean =
        binding.codecGroup.checkedRadioButtonId == R.id.radioCodecHevc

    private fun selectedAudioMode(): AudioCaptureMode =
        when (binding.audioModeGroup.checkedRadioButtonId) {
            R.id.radioDualAudio -> AudioCaptureMode.INTERNAL_AND_MIC
            R.id.radioInternalOnly -> AudioCaptureMode.INTERNAL_ONLY
            R.id.radioMicOnly -> AudioCaptureMode.MIC_ONLY
            else -> AudioCaptureMode.NONE
        }

    private fun getScreenMetrics(): ScreenMetrics {
        val fallbackMetrics = resources.displayMetrics
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            ScreenMetrics(
                width = bounds.width(),
                height = bounds.height(),
                densityDpi = fallbackMetrics.densityDpi
            )
        } else {
            val realMetrics = DisplayMetrics()
            readLegacyDisplayMetrics(realMetrics)
            ScreenMetrics(
                width = if (realMetrics.widthPixels > 0) realMetrics.widthPixels else fallbackMetrics.widthPixels,
                height = if (realMetrics.heightPixels > 0) realMetrics.heightPixels else fallbackMetrics.heightPixels,
                densityDpi = if (realMetrics.densityDpi > 0) realMetrics.densityDpi else fallbackMetrics.densityDpi
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun readLegacyDisplayMetrics(outMetrics: DisplayMetrics) {
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: windowManager.defaultDisplay
        display?.getRealMetrics(outMetrics)
    }

    private fun refreshOverlayUi() {
        val canDrawOverlays = Settings.canDrawOverlays(this)
        val bubbleEnabled = binding.switchFloatingControls.isChecked

        if (canDrawOverlays) {
            binding.btnGrantOverlay.text = getString(R.string.btn_overlay_granted)
            binding.btnGrantOverlay.setTextColor(COLOR_STATUS_GREEN)
        } else {
            binding.btnGrantOverlay.text = getString(R.string.btn_grant_overlay)
            binding.btnGrantOverlay.setTextColor(COLOR_OVERLAY_BTN_TEXT)
        }

        when {
            !bubbleEnabled -> {
                binding.tvOverlayStatus.text = getString(R.string.overlay_status_disabled)
                binding.tvOverlayStatus.setTextColor(COLOR_STATUS_MUTED)
            }
            canDrawOverlays -> {
                binding.tvOverlayStatus.text = getString(R.string.overlay_status_granted)
                binding.tvOverlayStatus.setTextColor(COLOR_STATUS_GREEN)
            }
            else -> {
                binding.tvOverlayStatus.text = getString(R.string.overlay_status_missing)
                binding.tvOverlayStatus.setTextColor(COLOR_STATUS_AMBER)
            }
        }
    }

    private fun refreshRecordingsList() {
        recordingsLoadJob?.cancel()
        recordingsLoadJob = lifecycleScope.launch {
            val recordings = MediaStoreRecordingsLoader.loadRecordings(contentResolver)
            renderRecordings(recordings)
        }
    }

    private fun renderRecordings(recordings: List<SavedRecording>) {
        val container = binding.recordingsListContainer
        container.removeAllViews()

        if (recordings.isEmpty()) {
            binding.tvRecordingsEmpty.visibility = View.VISIBLE
            container.visibility = View.GONE
            return
        }

        binding.tvRecordingsEmpty.visibility = View.GONE
        container.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(this)

        for (recording in recordings) {
            val itemBinding = ItemRecordingBinding.inflate(inflater, container, false)
            itemBinding.tvRecordingName.text = recording.displayName

            val metaParts = listOf(
                recording.formattedResolution(),
                recording.formattedDuration(),
                recording.formattedSize()
            ).filter { it.isNotEmpty() }
            itemBinding.tvRecordingMeta.text = metaParts.joinToString(separator = " • ")

            val canTrim = recording.durationMs >= MIN_TRIM_SOURCE_DURATION_MS
            itemBinding.btnTrimRecording.isEnabled = canTrim
            itemBinding.btnTrimRecording.alpha = if (canTrim) 1f else 0.45f

            itemBinding.btnPlayRecording.setOnClickListener { playRecording(recording) }
            itemBinding.btnTrimRecording.setOnClickListener { showTrimDialog(recording) }
            itemBinding.btnShareRecording.setOnClickListener { shareRecording(recording) }
            itemBinding.btnDeleteRecording.setOnClickListener { confirmDeleteRecording(recording) }
            container.addView(itemBinding.root)
        }
    }

    private fun showTrimDialog(recording: SavedRecording) {
        if (recording.durationMs < MIN_TRIM_SOURCE_DURATION_MS) return

        activeTrimJob?.cancel()
        activeTrimJob = null
        activeTrimDialog?.dismiss()

        val dialogBinding = DialogTrimRecordingBinding.inflate(layoutInflater)
        val totalDurationMs = recording.durationMs.coerceAtLeast(MIN_TRIM_SOURCE_DURATION_MS)
        val maxStep = (totalDurationMs / 1_000L).toInt().coerceAtLeast(2)

        fun stepToMs(step: Int): Long =
            if (step >= maxStep) totalDurationMs else step.toLong() * 1_000L

        fun updateTrimLabels() {
            val startMs = stepToMs(dialogBinding.seekTrimStart.progress)
            val endMs = stepToMs(dialogBinding.seekTrimEnd.progress)
            val spanMs = (endMs - startMs).coerceAtLeast(0L)
            val startText = formatElapsed(startMs / 1_000L)
            val endText = formatElapsed(endMs / 1_000L)
            val spanText = formatElapsed(spanMs / 1_000L)
            dialogBinding.tvTrimStartValue.text = startText
            dialogBinding.tvTrimEndValue.text = endText
            dialogBinding.tvTrimRangeSummary.text = getString(
                R.string.dialog_trim_range_summary,
                startText,
                endText,
                spanText
            )
        }

        dialogBinding.tvTrimFileName.text = recording.displayName
        dialogBinding.seekTrimStart.max = maxStep
        dialogBinding.seekTrimEnd.max = maxStep
        dialogBinding.seekTrimStart.progress = 0
        dialogBinding.seekTrimEnd.progress = maxStep
        updateTrimLabels()

        dialogBinding.seekTrimStart.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val clampedStart = progress.coerceAtMost(maxStep - 1)
                if (dialogBinding.seekTrimStart.progress != clampedStart) {
                    dialogBinding.seekTrimStart.progress = clampedStart
                }
                if (dialogBinding.seekTrimEnd.progress <= clampedStart) {
                    dialogBinding.seekTrimEnd.progress = (clampedStart + 1).coerceAtMost(maxStep)
                }
                updateTrimLabels()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        dialogBinding.seekTrimEnd.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val clampedEnd = progress.coerceAtLeast(1)
                if (dialogBinding.seekTrimEnd.progress != clampedEnd) {
                    dialogBinding.seekTrimEnd.progress = clampedEnd
                }
                if (dialogBinding.seekTrimStart.progress >= clampedEnd) {
                    dialogBinding.seekTrimStart.progress = (clampedEnd - 1).coerceAtLeast(0)
                }
                updateTrimLabels()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_trim_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_trim_confirm, null)
            .create()

        dialog.setOnDismissListener {
            activeTrimJob?.cancel()
            activeTrimJob = null
            if (activeTrimDialog === dialog) {
                activeTrimDialog = null
            }
        }

        activeTrimDialog = dialog
        dialog.show()

        val positiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positiveButton.setOnClickListener {
            val startMs = stepToMs(dialogBinding.seekTrimStart.progress)
            val endMs = stepToMs(dialogBinding.seekTrimEnd.progress)

            dialogBinding.seekTrimStart.isEnabled = false
            dialogBinding.seekTrimEnd.isEnabled = false
            positiveButton.isEnabled = false
            dialogBinding.trimProgressContainer.visibility = View.VISIBLE

            activeTrimJob?.cancel()
            activeTrimJob = lifecycleScope.launch {
                val result = LosslessVideoTrimmer.trim(
                    contentResolver = contentResolver,
                    sourceUri = recording.contentUriString.toUri(),
                    sourceDisplayName = recording.displayName,
                    startMs = startMs,
                    endMs = endMs,
                    totalDurationMs = totalDurationMs
                )

                when (result) {
                    is LosslessVideoTrimmer.TrimResult.Success -> {
                        dialog.dismiss()
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_trim_success, result.outputDisplayName),
                            Toast.LENGTH_SHORT
                        ).show()
                        refreshRecordingsList()
                    }
                    is LosslessVideoTrimmer.TrimResult.Failure -> {
                        dialogBinding.seekTrimStart.isEnabled = true
                        dialogBinding.seekTrimEnd.isEnabled = true
                        positiveButton.isEnabled = true
                        dialogBinding.trimProgressContainer.visibility = View.GONE
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.toast_trim_failed, result.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun playRecording(recording: SavedRecording) {
        val uri = recording.contentUriString.toUri()
        val playIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(playIntent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_no_video_player, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareRecording(recording: SavedRecording) {
        val uri = recording.contentUriString.toUri()
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, recording.displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.chooser_share_video)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.toast_no_share_target, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteRecording(recording: SavedRecording) {
        activeDeleteDialog?.dismiss()
        activeDeleteDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_delete_title)
            .setMessage(getString(R.string.dialog_delete_message, recording.displayName))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.recordings_action_delete) { _, _ ->
                deleteRecording(recording)
            }
            .show()
    }

    private fun deleteRecording(recording: SavedRecording) {
        val uri = recording.contentUriString.toUri()
        lifecycleScope.launch {
            try {
                val deletedRows = withContext(Dispatchers.IO) {
                    contentResolver.delete(uri, null, null)
                }
                if (deletedRows > 0) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_recording_deleted, recording.displayName),
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshRecordingsList()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        R.string.toast_recording_delete_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (recoverable: RecoverableSecurityException) {
                pendingDeleteUri = uri
                pendingDeleteDisplayName = recording.displayName
                retryDeleteAfterIntentSender = true
                val request =
                    IntentSenderRequest.Builder(recoverable.userAction.actionIntent.intentSender).build()
                deletePermissionLauncher.launch(request)
            } catch (_: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pendingDeleteUri = uri
                    pendingDeleteDisplayName = recording.displayName
                    retryDeleteAfterIntentSender = false
                    val deletePendingIntent = MediaStore.createDeleteRequest(contentResolver, listOf(uri))
                    val request = IntentSenderRequest.Builder(deletePendingIntent.intentSender).build()
                    deletePermissionLauncher.launch(request)
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        R.string.toast_recording_delete_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun renderState(state: RecordingState) {
        when (state) {
            is RecordingState.Idle -> {
                val preset = selectedQualityPreset()
                val bitrateMbps = selectedBitrateOption().resolveBitrateBps(preset) / 1_000_000
                val bitrateLabel = getString(R.string.bitrate_mbps_format, bitrateMbps)
                val codecLabel = getString(
                    if (selectedUseHevc()) R.string.codec_hevc_short else R.string.codec_avc_short
                )
                val countdownSeconds = selectedCountdownSeconds()
                binding.tvStatus.text = if (countdownSeconds > 0) {
                    getString(
                        R.string.status_ready_with_countdown,
                        preset.label,
                        bitrateLabel,
                        codecLabel,
                        countdownSeconds
                    )
                } else {
                    getString(
                        R.string.status_ready,
                        preset.label,
                        bitrateLabel,
                        codecLabel
                    )
                }
                binding.tvStatus.setTextColor(COLOR_STATUS_MUTED)
                binding.btnToggleRecord.isEnabled = true
                binding.btnToggleRecord.text = getString(R.string.btn_start_recording)
                binding.btnToggleRecord.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_RECORD)
                setConfigControlsEnabled(true)
            }
            is RecordingState.Countdown -> {
                binding.tvStatus.text = getString(R.string.status_countdown, state.remainingSeconds)
                binding.tvStatus.setTextColor(COLOR_STATUS_AMBER)
                binding.btnToggleRecord.isEnabled = true
                binding.btnToggleRecord.text = getString(R.string.btn_cancel_countdown)
                binding.btnToggleRecord.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_STOP)
                setConfigControlsEnabled(false)
            }
            is RecordingState.Recording -> {
                binding.tvStatus.text = getString(
                    R.string.status_recording,
                    formatElapsed(state.elapsedSeconds)
                )
                binding.tvStatus.setTextColor(COLOR_STATUS_RED)
                binding.btnToggleRecord.isEnabled = true
                binding.btnToggleRecord.text = getString(R.string.btn_stop_recording)
                binding.btnToggleRecord.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_STOP)
                setConfigControlsEnabled(false)
            }
            is RecordingState.Paused -> {
                binding.tvStatus.text = getString(
                    R.string.status_paused,
                    formatElapsed(state.elapsedSeconds)
                )
                binding.tvStatus.setTextColor(COLOR_STATUS_AMBER)
                binding.btnToggleRecord.isEnabled = true
                binding.btnToggleRecord.text = getString(R.string.btn_stop_recording)
                binding.btnToggleRecord.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_STOP)
                setConfigControlsEnabled(false)
            }
            is RecordingState.Stopping -> {
                binding.tvStatus.text = getString(R.string.status_stopping)
                binding.tvStatus.setTextColor(COLOR_STATUS_MUTED)
                binding.btnToggleRecord.isEnabled = false
                binding.btnToggleRecord.text = getString(R.string.btn_stopping)
                binding.btnToggleRecord.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_STOP)
                setConfigControlsEnabled(false)
            }
            is RecordingState.Error -> {
                binding.tvStatus.text = getString(R.string.status_error, state.message)
                binding.tvStatus.setTextColor(COLOR_STATUS_RED)
                binding.btnToggleRecord.isEnabled = true
                binding.btnToggleRecord.text = getString(R.string.btn_retry_recording)
                binding.btnToggleRecord.backgroundTintList = ColorStateList.valueOf(COLOR_BTN_RECORD)
                setConfigControlsEnabled(true)
            }
        }
    }

    private fun isConfigEditableState(state: RecordingState): Boolean =
        state is RecordingState.Idle || state is RecordingState.Error

    private fun setConfigControlsEnabled(enabled: Boolean) {
        applyPresetControlsEnabled(enabled)
        setViewGroupChildrenEnabled(binding.bitrateChipGroup, enabled)
        binding.bitrateContainer.alpha = if (enabled) 1f else 0.55f
        setViewGroupChildrenEnabled(binding.codecGroup, enabled)
        setViewGroupChildrenEnabled(binding.orientationGroup, enabled)
        binding.orientationContainer.alpha = if (enabled) 1f else 0.55f
        setViewGroupChildrenEnabled(binding.countdownGroup, enabled)
        binding.countdownContainer.alpha = if (enabled) 1f else 0.55f
        setViewGroupChildrenEnabled(binding.audioModeGroup, enabled)
        binding.audioContainer.alpha = if (enabled) 1f else 0.55f
        refreshAudioGainControlsEnabled(enabled)
        binding.switchFloatingControls.isEnabled = enabled
        binding.floatingControlsContainer.alpha = if (enabled) 1f else 0.55f
    }

    private fun applyPresetControlsEnabled(enabled: Boolean) {
        binding.qualityPresetGroup.isEnabled = enabled
        binding.qualityPresetGroup.alpha = if (enabled) 1f else 0.55f
        binding.radioPreset1080p60.isEnabled = enabled
        binding.radioPreset720p60.isEnabled = enabled
        binding.radioPreset720p30.isEnabled = enabled
        binding.radioPreset1080p90.isEnabled = enabled && is90FpsSupported
        binding.radioPreset1080p90.alpha = if (is90FpsSupported) 1f else 0.55f
        binding.radioPreset1080p120.isEnabled = enabled && is120FpsSupported
        binding.radioPreset1080p120.alpha = if (is120FpsSupported) 1f else 0.55f
    }

    private fun refreshAudioGainControlsEnabled(controlsEnabled: Boolean) {
        val audioMode = selectedAudioMode()
        val micEnabled = controlsEnabled &&
            (audioMode == AudioCaptureMode.MIC_ONLY || audioMode == AudioCaptureMode.INTERNAL_AND_MIC)
        val internalEnabled = controlsEnabled &&
            (audioMode == AudioCaptureMode.INTERNAL_ONLY || audioMode == AudioCaptureMode.INTERNAL_AND_MIC)

        binding.seekMicGain.isEnabled = micEnabled
        binding.micGainContainer.alpha = if (micEnabled) 1f else 0.45f

        binding.seekInternalGain.isEnabled = internalEnabled
        binding.internalGainContainer.alpha = if (internalEnabled) 1f else 0.45f
    }

    private fun setViewGroupChildrenEnabled(group: ViewGroup, enabled: Boolean) {
        group.isEnabled = enabled
        group.alpha = if (enabled) 1f else 0.55f
        for (i in 0 until group.childCount) {
            group.getChildAt(i).isEnabled = enabled
        }
    }

    private fun formatElapsed(elapsedSeconds: Long): String {
        val safeSeconds = elapsedSeconds.coerceAtLeast(0L)
        val hours = safeSeconds / 3600L
        val minutes = (safeSeconds % 3600L) / 60L
        val seconds = safeSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
