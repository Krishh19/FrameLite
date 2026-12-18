package com.framelite.recorder.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.framelite.recorder.R
import com.framelite.recorder.engine.MuxerSyncController
import com.framelite.recorder.engine.VideoEncoderEngine
import com.framelite.recorder.engine.ZeroAllocAudioMixer
import com.framelite.recorder.model.CaptureOrientation
import com.framelite.recorder.model.RecordingConfig
import com.framelite.recorder.model.RecordingState
import com.framelite.recorder.overlay.FloatingControlOverlay
import com.framelite.recorder.ui.CaptureLaunchHelper
import com.framelite.recorder.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ScreenRecordService : Service() {

    companion object {
        private const val TAG = "ScreenRecordService"
        private const val CHANNEL_ID = "framelite_recording_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002

        const val ACTION_START = "com.framelite.recorder.action.START"
        const val ACTION_PAUSE = "com.framelite.recorder.action.PAUSE"
        const val ACTION_RESUME = "com.framelite.recorder.action.RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.framelite.recorder.action.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_MIC_MUTE = "com.framelite.recorder.action.TOGGLE_MIC_MUTE"
        const val ACTION_STOP = "com.framelite.recorder.action.STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_CONFIG = "extra_config"
        const val EXTRA_QUICK_START = "extra_quick_start"

        private const val LOW_STORAGE_THRESHOLD_BYTES = 150L * 1024L * 1024L
        private const val THERMAL_RESTORE_COOLDOWN_MS = 15_000L
        private const val LOW_BATTERY_THRESHOLD_PERCENT = 3
        private const val MIN_THROTTLED_BITRATE_BPS = 2_000_000

        private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
        val state: StateFlow<RecordingState> = _state.asStateFlow()

        private val _isMicMuted = MutableStateFlow(false)
        val isMicMuted: StateFlow<Boolean> = _isMicMuted.asStateFlow()

        @Volatile
        private var timerAccumulatedMs = 0L
        @Volatile
        private var timerSegmentStartElapsedMs = 0L
        @Volatile
        private var timerIsRunning = false
        @Volatile
        private var timerIsPaused = false

        fun currentActiveElapsedSeconds(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long =
            computeElapsedActiveMs(
                accumulatedMs = timerAccumulatedMs,
                segmentStartElapsedMs = timerSegmentStartElapsedMs,
                isRunning = timerIsRunning,
                isPaused = timerIsPaused,
                nowElapsedMs = nowElapsedMs
            ) / 1_000L

        internal fun computeElapsedActiveMs(
            accumulatedMs: Long,
            segmentStartElapsedMs: Long,
            isRunning: Boolean,
            isPaused: Boolean,
            nowElapsedMs: Long
        ): Long {
            if (!isRunning) return 0L
            val totalMs = if (isPaused) {
                accumulatedMs
            } else {
                accumulatedMs + (nowElapsedMs - segmentStartElapsedMs).coerceAtLeast(0L)
            }
            return totalMs.coerceAtLeast(0L)
        }

        internal fun computeNotificationChronometerWhenMs(
            nowWallMs: Long,
            elapsedActiveMs: Long
        ): Long = nowWallMs - elapsedActiveMs.coerceAtLeast(0L)

        fun shouldThrottleThermalStatus(status: Int): Boolean =
            status >= PowerManager.THERMAL_STATUS_SEVERE

        fun shouldRestoreThermalStatus(status: Int): Boolean =
            status <= PowerManager.THERMAL_STATUS_MODERATE

        fun computeThrottledBitrateBps(baseBitrateBps: Int): Int =
            ((baseBitrateBps.toLong() * 70L) / 100L)
                .toInt()
                .coerceAtLeast(MIN_THROTTLED_BITRATE_BPS)
                .coerceAtMost(baseBitrateBps)

        fun computeBatteryPercent(level: Int, scale: Int): Int? =
            if (level >= 0 && scale > 0) ((level.toLong() * 100L) / scale.toLong()).toInt() else null

        fun shouldStopForLowBattery(level: Int, scale: Int, plugged: Int): Boolean {
            val percent = computeBatteryPercent(level, scale)
            return percent != null && percent <= LOW_BATTERY_THRESHOLD_PERCENT && plugged == 0
        }

        fun computeStorageCheckIntervalSeconds(availableBytes: Long): Long = when {
            availableBytes > 2L * 1024L * 1024L * 1024L -> 45L
            availableBytes >= 500L * 1024L * 1024L -> 15L
            else -> 5L
        }

        fun buildStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            config: RecordingConfig
        ): Intent = Intent(context, ScreenRecordService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_CONFIG, config)
        }
    }

    internal class ShakeDetector {
        companion object {
            private const val GRAVITY_EARTH_MPS2 = 9.80665f
            internal const val SHAKE_G_THRESHOLD = 2.4f
            private const val SHAKE_G_SQUARED_THRESHOLD = SHAKE_G_THRESHOLD * SHAKE_G_THRESHOLD
            internal const val SHAKE_WINDOW_MS = 1_200L
            internal const val SHAKE_MIN_SAMPLE_GAP_MS = 120L
            internal const val SHAKE_WARMUP_MS = 1_500L
            internal const val REQUIRED_SHAKE_COUNT = 2
        }

        private var sessionStartElapsedMs = 0L
        private var lastHitElapsedMs = 0L
        private var shakeCount = 0

        fun reset(startElapsedMs: Long) {
            sessionStartElapsedMs = startElapsedMs
            lastHitElapsedMs = 0L
            shakeCount = 0
        }

        fun onSample(x: Float, y: Float, z: Float, nowElapsedMs: Long): Boolean {
            if (nowElapsedMs - sessionStartElapsedMs < SHAKE_WARMUP_MS) {
                return false
            }
            val gX = x / GRAVITY_EARTH_MPS2
            val gY = y / GRAVITY_EARTH_MPS2
            val gZ = z / GRAVITY_EARTH_MPS2
            val gSquared = (gX * gX) + (gY * gY) + (gZ * gZ)
            if (gSquared < SHAKE_G_SQUARED_THRESHOLD) {
                return false
            }
            if (lastHitElapsedMs > 0L && (nowElapsedMs - lastHitElapsedMs) < SHAKE_MIN_SAMPLE_GAP_MS) {
                return false
            }
            shakeCount = if (lastHitElapsedMs > 0L && (nowElapsedMs - lastHitElapsedMs) <= SHAKE_WINDOW_MS) {
                shakeCount + 1
            } else {
                1
            }
            lastHitElapsedMs = nowElapsedMs
            return shakeCount >= REQUIRED_SHAKE_COUNT
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var muxerSync: MuxerSyncController? = null
    private var videoEngine: VideoEncoderEngine? = null
    private var audioMixer: ZeroAllocAudioMixer? = null
    private var overlay: FloatingControlOverlay? = null

    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null

    private var activeSeconds = 0L
    private var remainingCountdownSeconds = 0
    private var pendingConfig: RecordingConfig? = null
    private var activeConfig: RecordingConfig? = null
    private var activeConfigUsesMic = false
    private var activeConfigFps = 60
    private var activeEncoderWidth = 0
    private var activeEncoderHeight = 0
    private var activeDensityDpi = 0
    private var activeFallbackBitrateBps = 0

    private var lastVirtualDisplayWidth = 0
    private var lastVirtualDisplayHeight = 0
    private var lastObservedDisplayWidth = 0
    private var lastObservedDisplayHeight = 0
    private var lastDisplayRotation = -1
    private var lastDisplayModePhysicalWidth = 0
    private var lastDisplayModePhysicalHeight = 0
    private val legacyDisplayMetrics = DisplayMetrics()

    private var isThermallyThrottled = false
    private var lastThermalThrottleElapsedMs = 0L

    @Volatile
    private var isPaused = false
    @Volatile
    private var hasActiveCapturedContentResize = false
    @Volatile
    private var isCapturedContentVisible = true
    @Volatile
    private var hasCompletedInitialAudioCallbackRegistration = false
    private val isSessionActive = AtomicBoolean(false)
    private val isCaptureActive = AtomicBoolean(false)
    private val isShuttingDown = AtomicBoolean(false)
    private val isScreenOffReceiverRegistered = AtomicBoolean(false)
    private val isBatteryReceiverRegistered = AtomicBoolean(false)
    private val isThermalListenerRegistered = AtomicBoolean(false)
    private val isDisplayListenerRegistered = AtomicBoolean(false)
    private val isAudioDeviceCallbackRegistered = AtomicBoolean(false)
    private val isShakeListenerRegistered = AtomicBoolean(false)
    private val isLowBatteryStopTriggered = AtomicBoolean(false)
    private val hasShownInternalAudioBlockedHint = AtomicBoolean(false)
    private val shakeDetector = ShakeDetector()

    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (!isSessionActive.get() || isShuttingDown.get() || isCaptureActive.get()) return
            remainingCountdownSeconds--
            if (remainingCountdownSeconds > 0) {
                _state.value = RecordingState.Countdown(remainingCountdownSeconds)
                overlay?.updateCountdown(remainingCountdownSeconds)
                postNotificationIfAllowed(buildCountdownNotification(remainingCountdownSeconds))
                mainHandler.postDelayed(this, 1_000L)
            } else {
                val projection = mediaProjection
                val config = pendingConfig
                pendingConfig = null
                if (projection == null || config == null) {
                    stopRecordingAndShutdown(errorMessage = "Recording session cancelled before capture start")
                    return
                }
                try {
                    beginActiveCapture(projection, config)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start capture after countdown", e)
                    stopRecordingAndShutdown(errorMessage = e.message ?: "Failed to start recording")
                }
            }
        }
    }

    private val restoreThermalBitrateRunnable = Runnable {
        restoreThermalBitrate()
    }

    private val markInitialAudioCallbackDoneRunnable = Runnable {
        hasCompletedInitialAudioCallbackRegistration = true
    }

    private val storageCheckRunnable = object : Runnable {
        override fun run() {
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get() || isPaused) {
                return
            }
            val elapsedSeconds = currentActiveElapsedSeconds()
            activeSeconds = elapsedSeconds
            _state.value = RecordingState.Recording(elapsedSeconds)
            val delaySeconds = checkStorageAndResolveDelaySeconds() ?: return
            mainHandler.postDelayed(this, delaySeconds * 1_000L)
        }
    }

    private val shakeSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get() || isPaused) {
                return
            }
            if (shakeDetector.onSample(
                    x = event.values[0],
                    y = event.values[1],
                    z = event.values[2],
                    nowElapsedMs = SystemClock.elapsedRealtime()
                )
            ) {
                Log.i(TAG, "Shake-to-stop detected; stopping and finalizing recording")
                stopRecordingAndShutdown()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val thermalStatusListener = PowerManager.OnThermalStatusChangedListener { status ->
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) {
            return@OnThermalStatusChangedListener
        }
        handleThermalStatus(status)
    }

    private val batteryChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            handleBatteryChanged(intent)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Triggered when user taps Android 15+ status bar chip or system revokes projection
            Log.i(TAG, "System MediaProjection.Callback.onStop() invoked")
            stopRecordingAndShutdown()
        }

        @SuppressLint("NewApi")
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
            if (width <= 0 || height <= 0) return

            hasActiveCapturedContentResize = true
            val config = activeConfig
            val fitted = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
                contentWidth = width,
                contentHeight = height,
                initialContentWidth = config?.rawWidth ?: 0,
                initialContentHeight = config?.rawHeight ?: 0,
                maxEncoderWidth = activeEncoderWidth,
                maxEncoderHeight = activeEncoderHeight
            )
            resizeVirtualDisplayIfNeeded(fitted.width, fitted.height)
        }

        @SuppressLint("NewApi")
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return

            // Keep MonotonicPtsClock unpaused so audio continues uninterrupted while target is hidden.
            val wasVisible = isCapturedContentVisible
            isCapturedContentVisible = isVisible
            Log.d(TAG, "Captured content visibility changed: isVisible=$isVisible")
            if (isVisible && !wasVisible && !isPaused) {
                videoEngine?.requestSyncFrame()
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
            if (hasActiveCapturedContentResize) return
            val config = activeConfig ?: return
            if (config.orientation != CaptureOrientation.AUTO) return

            val bounds = readCurrentDefaultDisplayBounds() ?: return
            val displayWidth = bounds.first
            val displayHeight = bounds.second
            if (displayWidth <= 0 || displayHeight <= 0) return
            if (displayWidth == lastObservedDisplayWidth && displayHeight == lastObservedDisplayHeight) {
                return
            }

            lastObservedDisplayWidth = displayWidth
            lastObservedDisplayHeight = displayHeight
            val fitted = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
                contentWidth = displayWidth,
                contentHeight = displayHeight,
                initialContentWidth = config.rawWidth,
                initialContentHeight = config.rawHeight,
                maxEncoderWidth = activeEncoderWidth,
                maxEncoderHeight = activeEncoderHeight
            )
            resizeVirtualDisplayIfNeeded(fitted.width, fitted.height)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (!hasCompletedInitialAudioCallbackRegistration) return
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
            audioMixer?.onAudioRouteChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
            audioMixer?.onAudioRouteChanged()
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && isSessionActive.get()) {
                Log.i(TAG, "Screen turned off (ACTION_SCREEN_OFF); stopping and finalizing recording")
                stopRecordingAndShutdown()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isSessionActive.get()) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val config: RecordingConfig? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getSerializableExtra(EXTRA_CONFIG, RecordingConfig::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getSerializableExtra(EXTRA_CONFIG) as? RecordingConfig
                }

                if (resultCode == Activity.RESULT_OK && resultData != null && config != null) {
                    startRecordingSession(resultCode, resultData, config)
                } else {
                    stopSelf()
                }
            }
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_MIC_MUTE -> toggleMicMute()
            ACTION_STOP -> stopRecordingAndShutdown()
        }
        return START_NOT_STICKY
    }

    private fun startRecordingSession(
        resultCode: Int,
        resultData: Intent,
        config: RecordingConfig
    ) {
        isShuttingDown.set(false)
        isCaptureActive.set(false)
        isPaused = false
        activeSeconds = 0L
        remainingCountdownSeconds = 0
        pendingConfig = null
        resetSessionCaptureState()
        activeConfigUsesMic = config.usesMicrophone
        activeConfigFps = config.fps
        activeFallbackBitrateBps = 0
        resetActiveElapsedTimer()
        isThermallyThrottled = false
        lastThermalThrottleElapsedMs = 0L
        isLowBatteryStopTriggered.set(false)
        _isMicMuted.value = false
        _state.value = RecordingState.Idle

        try {
            val hasRecordAudioPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            // 1. Promote to typed ForegroundService BEFORE calling getMediaProjection()
            val serviceType = if (
                config.usesMicrophone &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                hasRecordAudioPermission
            ) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }

            val initialCountdown = config.countdownSeconds.coerceAtLeast(0)
            val initialNotification = if (initialCountdown > 0) {
                buildCountdownNotification(initialCountdown)
            } else {
                buildNotification(isPaused = false)
            }

            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                initialNotification,
                serviceType
            )

            if (config.hasAudio && !hasRecordAudioPermission) {
                throw SecurityException("RECORD_AUDIO permission is required for ${config.audioMode}")
            }

            // 2. Obtain single-use MediaProjection & register mandatory Android 14+ callback
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection returned null")
            projection.registerCallback(projectionCallback, mainHandler)
            mediaProjection = projection

            isSessionActive.set(true)
            registerScreenOffReceiver()

            if (initialCountdown > 0) {
                pendingConfig = config
                remainingCountdownSeconds = initialCountdown
                _state.value = RecordingState.Countdown(initialCountdown)
                FrameLiteTileService.requestTileUpdate(this)

                if (config.showFloatingControls && Settings.canDrawOverlays(this)) {
                    overlay = FloatingControlOverlay(
                        context = this,
                        onTogglePause = { togglePause() },
                        onStop = { stopRecordingAndShutdown() },
                        showMicControl = config.usesMicrophone,
                        onToggleMicMute = { toggleMicMute() }
                    ).also { it.show(initialCountdownSeconds = initialCountdown) }
                }

                mainHandler.postDelayed(countdownRunnable, 1_000L)
            } else {
                beginActiveCapture(projection, config)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording session", e)
            stopRecordingAndShutdown(errorMessage = e.message ?: "Failed to start recording")
        }
    }

    private fun beginActiveCapture(
        projection: MediaProjection,
        config: RecordingConfig
    ) {
        // Remove any countdown overlay synchronously before VirtualDisplay creation so
        // SurfaceFlinger never composites the floating pill into captured video frames.
        dismissFloatingOverlay()

        val initialStorageDelaySeconds = checkStorageAndResolveDelaySeconds() ?: return

        // 3. Open Scoped Storage MediaStore FileDescriptor for zero-copy disk writes
        val (uri, pfd) = createPendingVideoFileDescriptor(config)
        outputUri = uri
        outputPfd = pfd

        // 4. Initialize Muxer, Video Surface Encoder & Zero-Alloc Audio Mixer
        val sync = MuxerSyncController(pfd.fileDescriptor, expectAudioTrack = config.hasAudio)
        muxerSync = sync

        val video = VideoEncoderEngine(config, sync) { err ->
            mainHandler.post {
                stopRecordingAndShutdown(errorMessage = err)
            }
        }
        val encoderSurface = video.prepareAndStart()
        videoEngine = video

        if (config.hasAudio) {
            val audio = ZeroAllocAudioMixer(
                config,
                projection,
                sync,
                { err ->
                    mainHandler.post {
                        stopRecordingAndShutdown(errorMessage = err)
                    }
                },
                onInternalAudioPossiblyBlocked = {
                    mainHandler.post {
                        showInternalAudioBlockedHint()
                    }
                }
            )
            audio.prepareAndStart()
            audioMixer = audio
        }

        activeConfig = config
        activeEncoderWidth = config.alignedWidth
        activeEncoderHeight = config.alignedHeight
        activeDensityDpi = config.densityDpi
        hasActiveCapturedContentResize = false
        isCapturedContentVisible = true
        lastVirtualDisplayWidth = config.alignedWidth
        lastVirtualDisplayHeight = config.alignedHeight
        val initialDisplayBounds = if (config.orientation == CaptureOrientation.AUTO) {
            readCurrentDefaultDisplayBounds()
        } else {
            null
        }
        lastObservedDisplayWidth = initialDisplayBounds?.first ?: config.rawWidth
        lastObservedDisplayHeight = initialDisplayBounds?.second ?: config.rawHeight

        // 5. Connect VirtualDisplay directly to MediaCodec Input Surface (Zero-Copy)
        virtualDisplay = projection.createVirtualDisplay(
            "FrameLite60FPS",
            config.alignedWidth,
            config.alignedHeight,
            config.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            encoderSurface,
            null,
            mainHandler
        )

        isPaused = false
        activeSeconds = 0L
        activeFallbackBitrateBps = config.videoBitrateBps
        startActiveElapsedTimer()
        isCaptureActive.set(true)
        _state.value = RecordingState.Recording(0L)
        FrameLiteTileService.requestTileUpdate(this)

        postNotificationIfAllowed(buildNotification(isPaused = false))
        mainHandler.postDelayed(storageCheckRunnable, initialStorageDelaySeconds * 1_000L)

        registerThermalListener()
        registerBatteryChangedReceiver()
        if (config.orientation == CaptureOrientation.AUTO) {
            registerDisplayListener()
        }
        if (config.hasAudio) {
            registerAudioDeviceCallback()
        }
        if (config.shakeToStop) {
            registerShakeListener()
        }
    }

    private fun togglePause() {
        setPaused(!isPaused)
    }

    private fun setPaused(targetPaused: Boolean) {
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
        if (isPaused == targetPaused) return
        isPaused = targetPaused

        if (targetPaused) {
            pauseActiveElapsedTimer()
            activeSeconds = currentActiveElapsedSeconds()
            mainHandler.removeCallbacks(storageCheckRunnable)
            muxerSync?.setPaused(true)
            try {
                virtualDisplay?.setSurface(null)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to detach VirtualDisplay surface on pause", e)
            }
            _state.value = RecordingState.Paused(activeSeconds)
            FrameLiteTileService.requestTileUpdate(this)
        } else {
            resumeActiveElapsedTimer()
            activeSeconds = currentActiveElapsedSeconds()
            muxerSync?.setPaused(false)
            try {
                val surface = videoEngine?.inputSurface
                if (surface != null && surface.isValid) {
                    virtualDisplay?.setSurface(surface)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to re-attach VirtualDisplay surface on resume", e)
            }
            videoEngine?.requestSyncFrame()
            _state.value = RecordingState.Recording(activeSeconds)
            FrameLiteTileService.requestTileUpdate(this)
            val delaySeconds = checkStorageAndResolveDelaySeconds() ?: return
            mainHandler.removeCallbacks(storageCheckRunnable)
            mainHandler.postDelayed(storageCheckRunnable, delaySeconds * 1_000L)
        }

        postNotificationIfAllowed(buildNotification(targetPaused))
    }

    private fun toggleMicMute() {
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
        if (!activeConfigUsesMic) return
        val nextMuted = !_isMicMuted.value
        audioMixer?.setMicMuted(nextMuted)
        _isMicMuted.value = nextMuted
        postNotificationIfAllowed(buildNotification(isPaused))
    }

    private fun stopRecordingAndShutdown(errorMessage: String? = null) {
        if (!isShuttingDown.compareAndSet(false, true)) {
            return
        }

        val wasSessionActive = isSessionActive.getAndSet(false)
        val wasCaptureActive = isCaptureActive.getAndSet(false)
        val isError = errorMessage != null

        if (isError) {
            _state.value = RecordingState.Error(errorMessage!!)
        } else if (wasSessionActive || _state.value !is RecordingState.Idle) {
            _state.value = RecordingState.Stopping
        }

        mainHandler.removeCallbacks(countdownRunnable)
        mainHandler.removeCallbacks(storageCheckRunnable)
        mainHandler.removeCallbacks(restoreThermalBitrateRunnable)
        mainHandler.removeCallbacks(markInitialAudioCallbackDoneRunnable)
        pendingConfig = null
        remainingCountdownSeconds = 0
        isThermallyThrottled = false
        lastThermalThrottleElapsedMs = 0L
        activeFallbackBitrateBps = 0
        resetActiveElapsedTimer()
        isLowBatteryStopTriggered.set(false)
        unregisterShakeListener()
        unregisterDisplayListener()
        unregisterAudioDeviceCallback()
        unregisterThermalListener()
        unregisterBatteryChangedReceiver()
        unregisterScreenOffReceiver()
        resetSessionCaptureState()

        dismissFloatingOverlay()

        try {
            virtualDisplay?.release()
        } catch (_: Exception) { }
        virtualDisplay = null

        audioMixer?.stopAndRelease()
        audioMixer = null

        videoEngine?.stopAndRelease()
        videoEngine = null

        muxerSync?.stopAndRelease()
        muxerSync = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) { }
        mediaProjection = null

        finalizePendingMediaStoreFile(deleteEmptyUnstarted = isError && !wasCaptureActive)

        isPaused = false
        activeSeconds = 0L
        activeConfigUsesMic = false
        activeConfigFps = 60
        _isMicMuted.value = false

        if (!isError) {
            _state.value = RecordingState.Idle
        }
        FrameLiteTileService.requestTileUpdate(this)

        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) { }
        stopSelf()
    }

    private fun queryAvailableStorageBytes(): Long? {
        return try {
            val storageDir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: getExternalFilesDir(null)
                ?: filesDir
            val stat = StatFs(storageDir.absolutePath)
            stat.availableBytes
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query storage free space via StatFs", e)
            null
        }
    }

    private fun checkStorageAndResolveDelaySeconds(): Long? {
        val availableBytes = queryAvailableStorageBytes() ?: return 15L
        if (availableBytes < LOW_STORAGE_THRESHOLD_BYTES) {
            Log.w(TAG, "Low device storage (< 150 MB free); auto-finalizing recording")
            stopRecordingAndShutdown(
                errorMessage = "Stopped: low device storage (< 150 MB free)"
            )
            return null
        }
        return computeStorageCheckIntervalSeconds(availableBytes)
    }

    private fun dismissFloatingOverlay() {
        val currentOverlay = overlay
        overlay = null
        if (currentOverlay != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                currentOverlay.dismiss()
            } else {
                mainHandler.post { currentOverlay.dismiss() }
            }
        }
    }

    private fun startActiveElapsedTimer() {
        timerAccumulatedMs = 0L
        timerSegmentStartElapsedMs = SystemClock.elapsedRealtime()
        timerIsPaused = false
        timerIsRunning = true
    }

    private fun pauseActiveElapsedTimer() {
        if (!timerIsRunning || timerIsPaused) return
        val deltaMs = (SystemClock.elapsedRealtime() - timerSegmentStartElapsedMs).coerceAtLeast(0L)
        timerAccumulatedMs += deltaMs
        timerIsPaused = true
    }

    private fun resumeActiveElapsedTimer() {
        if (!timerIsRunning || !timerIsPaused) return
        timerSegmentStartElapsedMs = SystemClock.elapsedRealtime()
        timerIsPaused = false
    }

    private fun resetActiveElapsedTimer() {
        timerIsRunning = false
        timerIsPaused = false
        timerAccumulatedMs = 0L
        timerSegmentStartElapsedMs = 0L
    }

    private fun computeActiveElapsedMs(): Long =
        computeElapsedActiveMs(
            accumulatedMs = timerAccumulatedMs,
            segmentStartElapsedMs = timerSegmentStartElapsedMs,
            isRunning = timerIsRunning,
            isPaused = timerIsPaused,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )

    private fun registerShakeListener() {
        if (!isShakeListenerRegistered.compareAndSet(false, true)) return
        val sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensorManager == null || accelerometer == null) {
            isShakeListenerRegistered.set(false)
            Log.w(TAG, "Accelerometer unavailable; shake-to-stop disabled")
            return
        }
        shakeDetector.reset(SystemClock.elapsedRealtime())
        try {
            val registered = sensorManager.registerListener(
                shakeSensorListener,
                accelerometer,
                SensorManager.SENSOR_DELAY_NORMAL
            )
            if (!registered) {
                isShakeListenerRegistered.set(false)
                Log.w(TAG, "Unable to register accelerometer listener")
            }
        } catch (e: Exception) {
            isShakeListenerRegistered.set(false)
            Log.w(TAG, "Failed to register shake-to-stop listener", e)
        }
    }

    private fun unregisterShakeListener() {
        if (!isShakeListenerRegistered.compareAndSet(true, false)) return
        try {
            val sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sensorManager?.unregisterListener(shakeSensorListener)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to unregister shake-to-stop listener", e)
        }
    }

    private fun registerThermalListener() {
        if (!isThermalListenerRegistered.compareAndSet(false, true)) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager == null) {
            isThermalListenerRegistered.set(false)
            return
        }
        try {
            powerManager.addThermalStatusListener(
                ContextCompat.getMainExecutor(this),
                thermalStatusListener
            )
        } catch (e: Exception) {
            isThermalListenerRegistered.set(false)
            Log.w(TAG, "Unable to register thermal status listener", e)
            return
        }
        try {
            handleThermalStatus(powerManager.currentThermalStatus)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to inspect current thermal status", e)
        }
    }

    private fun unregisterThermalListener() {
        if (!isThermalListenerRegistered.compareAndSet(true, false)) return
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            powerManager?.removeThermalStatusListener(thermalStatusListener)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to unregister thermal status listener", e)
        }
    }

    private fun handleThermalStatus(status: Int) {
        when {
            shouldThrottleThermalStatus(status) -> {
                mainHandler.removeCallbacks(restoreThermalBitrateRunnable)
                lastThermalThrottleElapsedMs = SystemClock.elapsedRealtime()
                if (!isThermallyThrottled) {
                    isThermallyThrottled = true
                    val baseBitrate = videoEngine?.activeInitialBitrateBps ?: activeFallbackBitrateBps
                    val throttledBitrate = computeThrottledBitrateBps(baseBitrate)
                    videoEngine?.updateBitrate(throttledBitrate)
                    Log.w(TAG, "Thermal status $status >= SEVERE; stepped bitrate to $throttledBitrate bps")
                }
            }
            shouldRestoreThermalStatus(status) && isThermallyThrottled -> {
                mainHandler.removeCallbacks(restoreThermalBitrateRunnable)
                val elapsedMs = (SystemClock.elapsedRealtime() - lastThermalThrottleElapsedMs)
                    .coerceAtLeast(0L)
                if (elapsedMs >= THERMAL_RESTORE_COOLDOWN_MS) {
                    restoreThermalBitrate()
                } else {
                    mainHandler.postDelayed(
                        restoreThermalBitrateRunnable,
                        THERMAL_RESTORE_COOLDOWN_MS - elapsedMs
                    )
                }
            }
        }
    }

    private fun restoreThermalBitrate() {
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
        if (!isThermallyThrottled) return
        isThermallyThrottled = false
        val baseBitrate = videoEngine?.activeInitialBitrateBps ?: activeFallbackBitrateBps
        if (baseBitrate > 0) {
            videoEngine?.updateBitrate(baseBitrate)
        }
        Log.i(TAG, "Thermal cooldown elapsed; restored bitrate to $baseBitrate bps")
    }

    private fun registerBatteryChangedReceiver() {
        if (isBatteryReceiverRegistered.compareAndSet(false, true)) {
            val stickyIntent = try {
                ContextCompat.registerReceiver(
                    this,
                    batteryChangedReceiver,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            } catch (e: Exception) {
                isBatteryReceiverRegistered.set(false)
                Log.w(TAG, "Unable to register battery changed receiver", e)
                null
            }
            if (stickyIntent != null) {
                handleBatteryChanged(stickyIntent)
            }
        }
    }

    private fun unregisterBatteryChangedReceiver() {
        if (isBatteryReceiverRegistered.compareAndSet(true, false)) {
            try {
                unregisterReceiver(batteryChangedReceiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private fun handleBatteryChanged(intent: Intent?) {
        if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        if (!shouldStopForLowBattery(level, scale, plugged)) return
        if (!isLowBatteryStopTriggered.compareAndSet(false, true)) return

        Log.w(TAG, "Low battery ($level/$scale, plugged=$plugged); saving and stopping recording")
        postNotificationIfAllowed(
            buildLowBatteryAlertNotification(),
            notificationId = ALERT_NOTIFICATION_ID
        )
        mainHandler.post {
            Toast.makeText(
                applicationContext,
                "Recording saved: low battery",
                Toast.LENGTH_LONG
            ).show()
        }
        stopRecordingAndShutdown(errorMessage = null)
    }

    private fun registerScreenOffReceiver() {
        if (isScreenOffReceiverRegistered.compareAndSet(false, true)) {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (isScreenOffReceiverRegistered.compareAndSet(true, false)) {
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private fun resetSessionCaptureState() {
        activeConfig = null
        activeEncoderWidth = 0
        activeEncoderHeight = 0
        activeDensityDpi = 0
        hasActiveCapturedContentResize = false
        isCapturedContentVisible = true
        lastVirtualDisplayWidth = 0
        lastVirtualDisplayHeight = 0
        lastObservedDisplayWidth = 0
        lastObservedDisplayHeight = 0
        lastDisplayRotation = -1
        lastDisplayModePhysicalWidth = 0
        lastDisplayModePhysicalHeight = 0
        hasCompletedInitialAudioCallbackRegistration = false
        hasShownInternalAudioBlockedHint.set(false)
    }

    private fun resizeVirtualDisplayIfNeeded(targetWidth: Int, targetHeight: Int) {
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
        val display = virtualDisplay ?: return
        if (targetWidth <= 0 || targetHeight <= 0) return
        if (targetWidth == lastVirtualDisplayWidth && targetHeight == lastVirtualDisplayHeight) {
            return
        }
        val densityDpi = activeDensityDpi.coerceAtLeast(1)
        try {
            display.resize(targetWidth, targetHeight, densityDpi)
            lastVirtualDisplayWidth = targetWidth
            lastVirtualDisplayHeight = targetHeight
            if (!isPaused) {
                videoEngine?.requestSyncFrame()
            }
            Log.d(TAG, "Resized VirtualDisplay to ${targetWidth}x${targetHeight} (${densityDpi} dpi)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resize VirtualDisplay to ${targetWidth}x${targetHeight}", e)
        }
    }

    private fun registerDisplayListener() {
        if (!isDisplayListenerRegistered.compareAndSet(false, true)) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm == null) {
            isDisplayListenerRegistered.set(false)
            return
        }
        try {
            dm.registerDisplayListener(displayListener, mainHandler)
        } catch (e: Exception) {
            isDisplayListenerRegistered.set(false)
            Log.w(TAG, "Unable to register DisplayListener", e)
        }
    }

    private fun unregisterDisplayListener() {
        if (!isDisplayListenerRegistered.compareAndSet(true, false)) return
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.unregisterDisplayListener(displayListener)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to unregister DisplayListener", e)
        }
    }

    private fun readCurrentDefaultDisplayBounds(): Pair<Int, Int>? {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null

        val mode = display.mode
        val rotation = display.rotation
        val physicalW = mode?.physicalWidth ?: 0
        val physicalH = mode?.physicalHeight ?: 0

        // Ignore LTPO refresh-rate / brightness onDisplayChanged churn when mode dimensions and rotation are unchanged
        if (lastObservedDisplayWidth > 0 &&
            lastObservedDisplayHeight > 0 &&
            rotation == lastDisplayRotation &&
            physicalW > 0 &&
            physicalH > 0 &&
            physicalW == lastDisplayModePhysicalWidth &&
            physicalH == lastDisplayModePhysicalHeight
        ) {
            return lastObservedDisplayWidth to lastObservedDisplayHeight
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wmBounds = try {
                val windowContext = createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                (windowContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                    ?.maximumWindowMetrics
                    ?.bounds
            } catch (e: Exception) {
                Log.w(TAG, "Unable to read maximumWindowMetrics from window context", e)
                null
            }
            if (wmBounds != null && wmBounds.width() > 0 && wmBounds.height() > 0) {
                lastDisplayRotation = rotation
                lastDisplayModePhysicalWidth = physicalW
                lastDisplayModePhysicalHeight = physicalH
                return wmBounds.width() to wmBounds.height()
            }
        }

        if (physicalW > 0 && physicalH > 0) {
            lastDisplayRotation = rotation
            lastDisplayModePhysicalWidth = physicalW
            lastDisplayModePhysicalHeight = physicalH
            return if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
                physicalH to physicalW
            } else {
                physicalW to physicalH
            }
        }

        return readLegacyDisplayRealBounds(display)?.also {
            lastDisplayRotation = rotation
        }
    }

    @Suppress("DEPRECATION")
    private fun readLegacyDisplayRealBounds(display: Display): Pair<Int, Int>? {
        display.getRealMetrics(legacyDisplayMetrics)
        val w = legacyDisplayMetrics.widthPixels
        val h = legacyDisplayMetrics.heightPixels
        return if (w > 0 && h > 0) w to h else null
    }

    private fun registerAudioDeviceCallback() {
        if (!isAudioDeviceCallbackRegistered.compareAndSet(false, true)) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager == null) {
            isAudioDeviceCallbackRegistered.set(false)
            return
        }
        hasCompletedInitialAudioCallbackRegistration = false
        try {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            mainHandler.post(markInitialAudioCallbackDoneRunnable)
        } catch (e: Exception) {
            isAudioDeviceCallbackRegistered.set(false)
            hasCompletedInitialAudioCallbackRegistration = false
            Log.w(TAG, "Unable to register AudioDeviceCallback", e)
        }
    }

    private fun unregisterAudioDeviceCallback() {
        mainHandler.removeCallbacks(markInitialAudioCallbackDoneRunnable)
        hasCompletedInitialAudioCallbackRegistration = false
        if (!isAudioDeviceCallbackRegistered.compareAndSet(true, false)) return
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to unregister AudioDeviceCallback", e)
        }
    }

    private fun showInternalAudioBlockedHint() {
        if (!isSessionActive.get() || !isCaptureActive.get() || isShuttingDown.get()) return
        if (!hasShownInternalAudioBlockedHint.compareAndSet(false, true)) return
        Toast.makeText(
            applicationContext,
            R.string.toast_internal_audio_blocked,
            Toast.LENGTH_LONG
        ).show()
    }

    private fun createPendingVideoFileDescriptor(config: RecordingConfig): Pair<Uri, ParcelFileDescriptor> {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "FrameLite_${timestamp}_${config.fps}fps.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/FrameLite")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore entry")
        val pfd = resolver.openFileDescriptor(uri, "w")
            ?: throw IllegalStateException("Failed to open ParcelFileDescriptor")

        return uri to pfd
    }

    private fun finalizePendingMediaStoreFile(deleteEmptyUnstarted: Boolean) {
        try {
            outputPfd?.close()
        } catch (_: Exception) { }
        outputPfd = null

        outputUri?.let { uri ->
            try {
                if (deleteEmptyUnstarted) {
                    contentResolver.delete(uri, null, null)
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    contentResolver.update(uri, values, null, null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to finalize MediaStore video", e)
            }
        }
        outputUri = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active 60 FPS screen recording controls"
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun postNotificationIfAllowed(
        notification: Notification,
        notificationId: Int = NOTIFICATION_ID
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notificationId, notification)
    }

    private fun buildLowBatteryAlertNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Recording saved: low battery")
            .setContentIntent(createOpenMainActivityIntent())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun createOpenMainActivityIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun createServiceActionIntent(requestCode: Int, action: String): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, ScreenRecordService::class.java).apply { this.action = action },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildCountdownNotification(remainingSeconds: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("FrameLite — Starting in ${remainingSeconds}s...")
            .setContentText("Tap Cancel to abort recording")
            .setContentIntent(createOpenMainActivityIntent())
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setShowWhen(false)
            .setUsesChronometer(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0,
                "Cancel",
                createServiceActionIntent(requestCode = 2, action = ACTION_STOP)
            )
            .build()

    private fun buildNotification(isPaused: Boolean): Notification {
        val elapsedMs = computeActiveElapsedMs()
        val chronometerWhenMs = computeNotificationChronometerWhenMs(
            nowWallMs = System.currentTimeMillis(),
            elapsedActiveMs = elapsedMs
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(
                if (isPaused) {
                    "FrameLite — Paused (${formatElapsed(elapsedMs / 1_000L)})"
                } else {
                    "FrameLite — Recording ${activeConfigFps} FPS"
                }
            )
            .setContentText(
                if (isPaused) {
                    "Tap Resume to continue or Stop to save MP4"
                } else {
                    "Tap Pause or Stop to save MP4 to Movies/FrameLite"
                }
            )
            .setContentIntent(createOpenMainActivityIntent())
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setShowWhen(true)
            .setWhen(chronometerWhenMs)
            .setUsesChronometer(!isPaused)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0,
                if (isPaused) "Resume" else "Pause",
                createServiceActionIntent(
                    requestCode = if (isPaused) 4 else 1,
                    action = if (isPaused) ACTION_RESUME else ACTION_PAUSE
                )
            )

        if (activeConfigUsesMic) {
            val isMuted = _isMicMuted.value
            builder.addAction(
                0,
                if (isMuted) "Unmute Mic" else "Mute Mic",
                createServiceActionIntent(requestCode = 3, action = ACTION_TOGGLE_MIC_MUTE)
            )
        }

        builder.addAction(
            0,
            "Stop",
            createServiceActionIntent(requestCode = 2, action = ACTION_STOP)
        )
        return builder.build()
    }

    private fun formatElapsed(elapsedSeconds: Long): String {
        val safeSeconds = elapsedSeconds.coerceAtLeast(0L)
        val hours = safeSeconds / 3_600L
        val minutes = (safeSeconds % 3_600L) / 60L
        val seconds = safeSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(countdownRunnable)
        mainHandler.removeCallbacks(storageCheckRunnable)
        mainHandler.removeCallbacks(restoreThermalBitrateRunnable)
        mainHandler.removeCallbacks(markInitialAudioCallbackDoneRunnable)
        unregisterShakeListener()
        dismissFloatingOverlay()
        unregisterDisplayListener()
        unregisterAudioDeviceCallback()
        unregisterThermalListener()
        unregisterBatteryChangedReceiver()
        unregisterScreenOffReceiver()
        if (isSessionActive.get()) {
            stopRecordingAndShutdown()
        }
        super.onDestroy()
    }
}
