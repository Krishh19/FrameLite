package com.framelite.recorder.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.content.ContextCompat
import com.framelite.recorder.engine.VideoEncoderEngine
import com.framelite.recorder.model.CaptureOrientation
import com.framelite.recorder.model.QualityPreset
import com.framelite.recorder.model.RecordingConfig
import com.framelite.recorder.model.VideoBitrateOption
import kotlin.math.abs
import kotlin.math.roundToInt

data class ScreenMetrics(
    val width: Int,
    val height: Int,
    val densityDpi: Int
)

data class FittedCaptureSize(
    val width: Int,
    val height: Int
)

/**
 * Shared display metrics, preset capability probing, config construction, and
 * runtime permission checks used by both [MainActivity] and [QuickStartActivity].
 */
object CaptureLaunchHelper {

    private const val REFRESH_RATE_TOLERANCE_HZ = 0.5f

    /**
     * Scales [contentWidth] x [contentHeight] proportionally to fit within
     * [maxEncoderWidth] x [maxEncoderHeight] and enforces 16-pixel macroblock alignment
     * clamped within [16, maxEncoderWidth] and [16, maxEncoderHeight].
     */
    fun computeAspectFittedBounds(
        contentWidth: Int,
        contentHeight: Int,
        maxEncoderWidth: Int,
        maxEncoderHeight: Int
    ): FittedCaptureSize {
        val safeMaxW = maxEncoderWidth.coerceAtLeast(16)
        val safeMaxH = maxEncoderHeight.coerceAtLeast(16)
        val alignedMaxW = (safeMaxW and 15.inv()).coerceAtLeast(16)
        val alignedMaxH = (safeMaxH and 15.inv()).coerceAtLeast(16)

        if (contentWidth <= 0 || contentHeight <= 0) {
            return FittedCaptureSize(alignedMaxW, alignedMaxH)
        }

        val cw = contentWidth.toLong()
        val ch = contentHeight.toLong()
        val mw = alignedMaxW.toLong()
        val mh = alignedMaxH.toLong()

        val scaledW: Int
        val scaledH: Int
        if (mw * ch <= mh * cw) {
            scaledW = alignedMaxW
            scaledH = (((ch * mw) + (cw / 2L)) / cw).toInt()
        } else {
            scaledW = (((cw * mh) + (ch / 2L)) / ch).toInt()
            scaledH = alignedMaxH
        }

        val alignedW = (scaledW and 15.inv()).coerceIn(16, alignedMaxW)
        val alignedH = (scaledH and 15.inv()).coerceIn(16, alignedMaxH)
        return FittedCaptureSize(alignedW, alignedH)
    }

    /**
     * Resolves the VirtualDisplay target size when content or display bounds change.
     * Preserves an exact 1:1 match with the encoder's 16px-aligned dimensions whenever
     * the content matches the initial capture orientation and aspect ratio, preventing
     * macroblock rounding from shrinking VirtualDisplay relative to MediaCodec.
     */
    fun resolveVirtualDisplayResizeBounds(
        contentWidth: Int,
        contentHeight: Int,
        initialContentWidth: Int,
        initialContentHeight: Int,
        maxEncoderWidth: Int,
        maxEncoderHeight: Int
    ): FittedCaptureSize {
        val safeMaxW = maxEncoderWidth.coerceAtLeast(16)
        val safeMaxH = maxEncoderHeight.coerceAtLeast(16)
        val alignedMaxW = (safeMaxW and 15.inv()).coerceAtLeast(16)
        val alignedMaxH = (safeMaxH and 15.inv()).coerceAtLeast(16)

        if (contentWidth <= 0 || contentHeight <= 0) {
            return FittedCaptureSize(alignedMaxW, alignedMaxH)
        }

        if (initialContentWidth > 0 && initialContentHeight > 0) {
            val contentOrientation = contentWidth.compareTo(contentHeight)
            val encoderOrientation = alignedMaxW.compareTo(alignedMaxH)
            if (contentOrientation == encoderOrientation) {
                val crossDiff = abs(
                    contentWidth.toLong() * initialContentHeight.toLong() -
                        contentHeight.toLong() * initialContentWidth.toLong()
                )
                val tolerance = maxOf(contentWidth.toLong(), contentHeight.toLong()) * 2L
                if (crossDiff <= tolerance) {
                    return FittedCaptureSize(alignedMaxW, alignedMaxH)
                }
            }
        }

        return computeAspectFittedBounds(
            contentWidth = contentWidth,
            contentHeight = contentHeight,
            maxEncoderWidth = alignedMaxW,
            maxEncoderHeight = alignedMaxH
        )
    }

    fun getScreenMetrics(activity: Activity): ScreenMetrics {
        val fallbackMetrics = activity.resources.displayMetrics
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowMetrics = activity.windowManager.maximumWindowMetrics
            val bounds = windowMetrics.bounds
            val width = bounds.width().takeIf { it > 0 } ?: fallbackMetrics.widthPixels
            val height = bounds.height().takeIf { it > 0 } ?: fallbackMetrics.heightPixels
            val densityDpi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                (windowMetrics.density * DisplayMetrics.DENSITY_DEFAULT)
                    .roundToInt()
                    .takeIf { it > 0 }
                    ?: fallbackMetrics.densityDpi
            } else {
                fallbackMetrics.densityDpi
            }
            ScreenMetrics(
                width = width,
                height = height,
                densityDpi = densityDpi
            )
        } else {
            val realMetrics = DisplayMetrics()
            readLegacyDisplayMetrics(activity, realMetrics)
            ScreenMetrics(
                width = if (realMetrics.widthPixels > 0) realMetrics.widthPixels else fallbackMetrics.widthPixels,
                height = if (realMetrics.heightPixels > 0) realMetrics.heightPixels else fallbackMetrics.heightPixels,
                densityDpi = if (realMetrics.densityDpi > 0) realMetrics.densityDpi else fallbackMetrics.densityDpi
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun readLegacyDisplayMetrics(activity: Activity, outMetrics: DisplayMetrics) {
        val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: activity.windowManager.defaultDisplay
        display?.getRealMetrics(outMetrics)
    }

    fun getMaxDisplayRefreshRateHz(activity: Activity): Float {
        val activeDisplay = getCurrentDisplay(activity) ?: return 60f
        val modeMaxHz = activeDisplay.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
        return maxOf(modeMaxHz, activeDisplay.refreshRate, 60f)
    }

    private fun getCurrentDisplay(activity: Activity): Display? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.let { return it }
        }
        val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: readLegacyDefaultDisplay(activity)
    }

    @Suppress("DEPRECATION")
    private fun readLegacyDefaultDisplay(activity: Activity): Display? =
        activity.windowManager.defaultDisplay

    fun isHighRefreshPresetSupported(
        preset: QualityPreset,
        metrics: ScreenMetrics,
        useHevc: Boolean,
        orientation: CaptureOrientation,
        maxDisplayHz: Float
    ): Boolean {
        if (preset.fps <= 60) return true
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

    fun resolveSupportedPreset(
        requestedPreset: QualityPreset,
        is90FpsSupported: Boolean,
        is120FpsSupported: Boolean
    ): QualityPreset = when (requestedPreset) {
        QualityPreset.P1080_120 -> when {
            is120FpsSupported -> QualityPreset.P1080_120
            is90FpsSupported -> QualityPreset.P1080_90
            else -> QualityPreset.P1080_60
        }
        QualityPreset.P1080_90 -> if (is90FpsSupported) {
            QualityPreset.P1080_90
        } else {
            QualityPreset.P1080_60
        }
        QualityPreset.P720_60,
        QualityPreset.P720_30,
        QualityPreset.P1080_60 -> requestedPreset
    }

    fun resolveSupportedPreset(
        requestedPreset: QualityPreset,
        metrics: ScreenMetrics,
        useHevc: Boolean,
        orientation: CaptureOrientation,
        maxDisplayHz: Float
    ): QualityPreset = when (requestedPreset) {
        QualityPreset.P1080_120 -> {
            val supports120 = isHighRefreshPresetSupported(
                preset = QualityPreset.P1080_120,
                metrics = metrics,
                useHevc = useHevc,
                orientation = orientation,
                maxDisplayHz = maxDisplayHz
            )
            if (supports120) {
                QualityPreset.P1080_120
            } else {
                val supports90 = isHighRefreshPresetSupported(
                    preset = QualityPreset.P1080_90,
                    metrics = metrics,
                    useHevc = useHevc,
                    orientation = orientation,
                    maxDisplayHz = maxDisplayHz
                )
                resolveSupportedPreset(
                    requestedPreset = QualityPreset.P1080_120,
                    is90FpsSupported = supports90,
                    is120FpsSupported = false
                )
            }
        }
        QualityPreset.P1080_90 -> {
            val supports90 = isHighRefreshPresetSupported(
                preset = QualityPreset.P1080_90,
                metrics = metrics,
                useHevc = useHevc,
                orientation = orientation,
                maxDisplayHz = maxDisplayHz
            )
            resolveSupportedPreset(
                requestedPreset = QualityPreset.P1080_90,
                is90FpsSupported = supports90,
                is120FpsSupported = false
            )
        }
        QualityPreset.P720_60,
        QualityPreset.P720_30,
        QualityPreset.P1080_60 -> requestedPreset
    }

    fun buildConfigFromSettings(
        activity: Activity,
        settings: RecorderSettings
    ): RecordingConfig {
        val metrics = getScreenMetrics(activity)
        val preset = if (
            settings.qualityPreset == QualityPreset.P1080_120 ||
            settings.qualityPreset == QualityPreset.P1080_90
        ) {
            resolveSupportedPreset(
                requestedPreset = settings.qualityPreset,
                metrics = metrics,
                useHevc = settings.useHevc,
                orientation = settings.orientation,
                maxDisplayHz = getMaxDisplayRefreshRateHz(activity)
            )
        } else {
            settings.qualityPreset
        }
        val resolvedBitrateBps = settings.bitrateOption.resolveBitrateBps(preset)
        return RecordingConfig.createForPreset(
            screenWidth = metrics.width,
            screenHeight = metrics.height,
            densityDpi = metrics.densityDpi,
            preset = preset,
            useHevc = settings.useHevc,
            audioMode = settings.audioMode,
            showFloatingControls = settings.showFloatingControls,
            videoBitrateBps = resolvedBitrateBps,
            countdownSeconds = settings.countdownSeconds,
            orientation = settings.orientation,
            micGainQ8 = RecordingConfig.gainPercentToQ8(settings.micGainPercent),
            internalAudioGainQ8 = RecordingConfig.gainPercentToQ8(settings.internalGainPercent),
            isAutoBitrate = settings.bitrateOption == VideoBitrateOption.AUTO,
            framePacingMode = settings.framePacingMode,
            shakeToStop = settings.shakeToStop
        )
    }

    fun collectMissingPermissions(
        context: Context,
        config: RecordingConfig
    ): List<String> {
        val neededPermissions = mutableListOf<String>()
        // AudioPlaybackCapture (INTERNAL_ONLY), MIC_ONLY, and INTERNAL_AND_MIC all require RECORD_AUDIO.
        if (config.hasAudio &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            neededPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return neededPermissions
    }
}
