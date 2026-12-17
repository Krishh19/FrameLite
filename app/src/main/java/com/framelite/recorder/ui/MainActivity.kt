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
import com.framelite.recorder.databinding.ItemRecordingBinding
import com.framelite.recorder.model.AudioCaptureMode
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
    private var pendingConfig: RecordingConfig? = null
    private var isConsentFlowActive = false

    private var pendingDeleteUri: Uri? = null
    private var pendingDeleteDisplayName: String? = null
    private var retryDeleteAfterIntentSender = false
    private var activeDeleteDialog: AlertDialog? = null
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

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }

        binding.qualityPresetGroup.setOnCheckedChangeListener { _, _ -> refreshIdleStatusIfNeeded() }
        binding.bitrateChipGroup.setOnCheckedStateChangeListener { _, _ -> refreshIdleStatusIfNeeded() }
        binding.codecGroup.setOnCheckedChangeListener { _, _ -> refreshIdleStatusIfNeeded() }
        binding.countdownGroup.setOnCheckedChangeListener { _, _ -> refreshIdleStatusIfNeeded() }
        binding.switchFloatingControls.setOnCheckedChangeListener { _, _ -> refreshOverlayUi() }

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
    }

    override fun onResume() {
        super.onResume()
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
        activeDeleteDialog?.dismiss()
        activeDeleteDialog = null
        super.onDestroy()
    }

    private fun refreshIdleStatusIfNeeded() {
        if (ScreenRecordService.state.value is RecordingState.Idle) {
            renderState(RecordingState.Idle)
        }
    }

    private fun initiateRecordingFlow() {
        if (isConsentFlowActive) return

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
            countdownSeconds = selectedCountdownSeconds()
        )
    }

    private fun selectedQualityPreset(): QualityPreset =
        when (binding.qualityPresetGroup.checkedRadioButtonId) {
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
            else -> VideoBitrateOption.AUTO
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

            itemBinding.btnPlayRecording.setOnClickListener { playRecording(recording) }
            itemBinding.btnShareRecording.setOnClickListener { shareRecording(recording) }
            itemBinding.btnDeleteRecording.setOnClickListener { confirmDeleteRecording(recording) }
            container.addView(itemBinding.root)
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

    private fun setConfigControlsEnabled(enabled: Boolean) {
        setViewGroupChildrenEnabled(binding.qualityPresetGroup, enabled)
        setViewGroupChildrenEnabled(binding.bitrateChipGroup, enabled)
        binding.bitrateContainer.alpha = if (enabled) 1f else 0.55f
        setViewGroupChildrenEnabled(binding.codecGroup, enabled)
        setViewGroupChildrenEnabled(binding.countdownGroup, enabled)
        binding.countdownContainer.alpha = if (enabled) 1f else 0.55f
        setViewGroupChildrenEnabled(binding.audioModeGroup, enabled)
        binding.switchFloatingControls.isEnabled = enabled
        binding.floatingControlsContainer.alpha = if (enabled) 1f else 0.55f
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
