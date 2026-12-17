package com.framelite.recorder.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import com.framelite.recorder.R
import com.framelite.recorder.model.AudioCaptureMode
import com.framelite.recorder.model.RecordingConfig
import com.framelite.recorder.model.RecordingState
import com.framelite.recorder.service.ScreenRecordService

/**
 * Transparent no-UI trampoline Activity launched from the Quick Settings tile so
 * the user stays directly over their game while granting MediaProjection consent.
 */
class QuickStartActivity : AppCompatActivity() {

    companion object {
        private const val KEY_PENDING_CONFIG = "key_pending_config"
        private const val KEY_CONSENT_FLOW_ACTIVE = "key_consent_flow_active"
    }

    private var pendingConfig: RecordingConfig? = null
    private var isConsentFlowActive = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val currentConfig = pendingConfig
        if (currentConfig != null && currentConfig.hasAudio) {
            val recordAudioGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!recordAudioGranted) {
                pendingConfig = currentConfig.copy(audioMode = AudioCaptureMode.NONE)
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
            try {
                val serviceIntent = ScreenRecordService.buildStartIntent(
                    context = this,
                    resultCode = result.resultCode,
                    resultData = data,
                    config = config
                )
                ContextCompat.startForegroundService(this, serviceIntent)
            } catch (_: Exception) {
                Toast.makeText(this, R.string.toast_capture_unavailable, Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, R.string.toast_capture_cancelled, Toast.LENGTH_SHORT).show()
        }
        finishWithoutAnimation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()

        if (savedInstanceState != null) {
            pendingConfig = BundleCompat.getSerializable(
                savedInstanceState,
                KEY_PENDING_CONFIG,
                RecordingConfig::class.java
            )
            isConsentFlowActive = savedInstanceState.getBoolean(KEY_CONSENT_FLOW_ACTIVE, false)
            if (!isConsentFlowActive) {
                finishWithoutAnimation()
            }
            return
        }

        if (isSessionActive()) {
            finishWithoutAnimation()
            return
        }

        startQuickCaptureFlow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isConsentFlowActive) return
        if (isSessionActive()) {
            finishWithoutAnimation()
            return
        }
        startQuickCaptureFlow()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingConfig?.let { outState.putSerializable(KEY_PENDING_CONFIG, it) }
        outState.putBoolean(KEY_CONSENT_FLOW_ACTIVE, isConsentFlowActive)
    }

    private fun isSessionActive(): Boolean {
        val state = ScreenRecordService.state.value
        return state !is RecordingState.Idle && state !is RecordingState.Error
    }

    private fun startQuickCaptureFlow() {
        if (isConsentFlowActive) return

        val settings = RecorderPreferences(this).load()
        val config = CaptureLaunchHelper.buildConfigFromSettings(this, settings)
        pendingConfig = config

        val missingPermissions = CaptureLaunchHelper.collectMissingPermissions(this, config)
        isConsentFlowActive = true
        if (missingPermissions.isNotEmpty()) {
            try {
                permissionLauncher.launch(missingPermissions.toTypedArray())
            } catch (_: Exception) {
                isConsentFlowActive = false
                pendingConfig = null
                finishWithoutAnimation()
            }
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
            finishWithoutAnimation()
        }
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun finishWithoutAnimation() {
        if (!isFinishing) {
            finish()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
