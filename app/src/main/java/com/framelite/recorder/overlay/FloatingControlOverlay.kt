package com.framelite.recorder.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * Ultra-lightweight draggable floating pill built strictly with native Android Views.
 * Avoids Jetpack Compose / WebView / Lottie inside WindowManager to save ~25-40 MB of RAM.
 */
class FloatingControlOverlay(
    private val context: Context,
    private val onTogglePause: () -> Unit,
    private val onStop: () -> Unit,
    private val showMicControl: Boolean = false,
    private val onToggleMicMute: () -> Unit = {}
) {
    companion object {
        private const val TAG = "FloatingControlOverlay"
        private const val COLOR_PILL_BG = 0xE614161B.toInt()
        private const val COLOR_PILL_STROKE = 0x33FFFFFF
        private const val COLOR_DOT_RECORDING = 0xFFFF3B30.toInt()
        private const val COLOR_DOT_PAUSED = 0xFFFF9F0A.toInt()
        private const val COLOR_TIMER_PAUSED = 0xFFAEB4BE.toInt()
        private const val COLOR_STOP_BUTTON = 0xFFFF453A.toInt()
        private const val COLOR_MIC_ACTIVE = 0xFF4ADE80.toInt()
        private const val COLOR_MIC_MUTED = 0xFFF87171.toInt()
        private const val COLOR_THERMAL_RING = 0xFFFFD60A.toInt()

        private const val ALPHA_ACTIVE = 1.0f
        private const val ALPHA_DIMMED = 0.45f
        private const val AUTO_DIM_DELAY_MS = 3_000L
        private const val AUTO_DIM_ANIM_MS = 200L
        private const val EDGE_SNAP_ANIM_MS = 180L
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: PillLayout? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var dotContainer: FrameLayout? = null
    private var timerText: TextView? = null
    private var statusDotDrawable: GradientDrawable? = null
    private var pauseButton: TextView? = null
    private var micButton: TextView? = null
    private var stopButton: TextView? = null

    private var edgeSnapAnimator: ValueAnimator? = null
    private val snapInterpolator = DecelerateInterpolator()

    private var isShowing = false
    private var isInCountdown = false
    private var lastPausedState: Boolean? = null
    private var isMinimized = false
    private var isMicMuted = false
    private var isThermalThrottled = false
    private var lastReceivedElapsedSeconds = 0L
    private var lastDisplayedSeconds = -1L
    private var lastCountdownSeconds = 0
    private var lastDisplayedCountdown = -1

    private var lastAppliedTimerColor: Int? = null
    private var lastAppliedDotColor: Int? = null
    private var lastAppliedPauseState: Boolean? = null
    private var lastAppliedStopCountdownMode: Boolean? = null
    private var lastAppliedMicMuted: Boolean? = null
    private var lastAppliedThermalStroke: Boolean? = null
    private var lastAppliedMinimizedVisibility: Boolean? = null
    private var lastAppliedCountdownVisibility: Boolean? = null

    private var minX = 0
    private var minY = 0
    private var maxScreenX = 0
    private var maxScreenY = 0

    private val autoDimRunnable = Runnable {
        val view = rootView ?: return@Runnable
        if (!isShowing || isInCountdown || lastPausedState == true) return@Runnable
        view.animate().cancel()
        view.animate()
            .alpha(ALPHA_DIMMED)
            .setDuration(AUTO_DIM_ANIM_MS)
            .start()
    }

    private val snapAfterToggleRunnable = Runnable {
        snapToNearestEdge(animate = true)
    }

    fun show(initialCountdownSeconds: Int = 0) {
        if (isShowing || !Settings.canDrawOverlays(context)) return

        refreshScreenBounds()
        isInCountdown = initialCountdownSeconds > 0
        lastPausedState = if (isInCountdown) null else false
        isMinimized = false
        isMicMuted = false
        lastReceivedElapsedSeconds = 0L
        lastCountdownSeconds = initialCountdownSeconds.coerceAtLeast(0)

        lastAppliedTimerColor = Color.WHITE
        lastAppliedPauseState = false
        lastAppliedStopCountdownMode = isInCountdown
        lastAppliedMicMuted = false
        lastAppliedThermalStroke = null
        lastAppliedMinimizedVisibility = null
        lastAppliedCountdownVisibility = null

        val pill = PillLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = ALPHA_ACTIVE
            setPadding(dp(6), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(COLOR_PILL_BG)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), COLOR_PILL_STROKE)
            }
        }

        val initialDotColor = if (isInCountdown) COLOR_DOT_PAUSED else COLOR_DOT_RECORDING
        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(initialDotColor)
        }
        lastAppliedDotColor = initialDotColor
        statusDotDrawable = dotDrawable
        updateThermalStrokeIfNeeded()

        val recDot = View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = dotDrawable
        }
        val dotTapContainer = FrameLayout(context).apply {
            contentDescription = "Minimize recording controls"
            addView(
                recDot,
                FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER)
            )
            setOnClickListener { toggleMinimized() }
        }
        dotContainer = dotTapContainer
        pill.addView(
            dotTapContainer,
            LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(2)
            }
        )

        val timer = TextView(context).apply {
            text = if (isInCountdown) {
                String.format(Locale.US, "%ds", lastCountdownSeconds)
            } else {
                "00:00"
            }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
        }
        lastDisplayedSeconds = if (isInCountdown) -1L else 0L
        lastDisplayedCountdown = if (isInCountdown) lastCountdownSeconds else -1
        timerText = timer
        pill.addView(
            timer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) }
        )

        val pauseBtn = TextView(context).apply {
            text = "❚❚"
            contentDescription = "Pause recording"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                restoreFullAlphaOnly()
                onTogglePause()
            }
        }
        pauseButton = pauseBtn
        pill.addView(pauseBtn)

        val micBtn = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                restoreFullAlphaAndScheduleAutoDim()
                onToggleMicMute()
            }
        }
        micButton = micBtn
        applyMicButtonState(micBtn, muted = false)
        pill.addView(micBtn)

        val stopBtn = TextView(context).apply {
            text = "■"
            contentDescription = if (isInCountdown) "Cancel countdown" else "Stop recording"
            setTextColor(COLOR_STOP_BUTTON)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(6), dp(6), dp(6))
            setOnClickListener {
                restoreFullAlphaOnly()
                onStop()
            }
        }
        stopButton = stopBtn
        pill.addView(stopBtn)

        applyMinimizedVisibility()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16).coerceIn(minX, (maxScreenX - dp(120)).coerceAtLeast(minX))
            y = dp(120).coerceIn(minY, (maxScreenY - dp(48)).coerceAtLeast(minY))
        }

        try {
            windowManager.addView(pill, params)
            rootView = pill
            windowParams = params
            isShowing = true
            scheduleAutoDimIfActive()
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "Unable to add overlay window (BadTokenException)", e)
            cleanupViewRefs()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Unable to add overlay window (IllegalStateException)", e)
            cleanupViewRefs()
        } catch (e: SecurityException) {
            Log.w(TAG, "Overlay permission rejected by WindowManager", e)
            cleanupViewRefs()
        }
    }

    fun setThermalThrottled(throttled: Boolean) {
        if (isThermalThrottled == throttled) return
        isThermalThrottled = throttled
        if (!isShowing) return
        updateThermalStrokeIfNeeded()
    }

    fun updateCountdown(remainingSeconds: Int) {
        if (!isShowing) return
        val wasInCountdown = isInCountdown
        isInCountdown = true
        lastPausedState = null
        lastDisplayedSeconds = -1L

        val safeRemaining = remainingSeconds.coerceAtLeast(0)
        lastCountdownSeconds = safeRemaining

        if (isMinimized && wasInCountdown) {
            return
        }

        if (lastAppliedDotColor != COLOR_DOT_PAUSED) {
            lastAppliedDotColor = COLOR_DOT_PAUSED
            statusDotDrawable?.setColor(COLOR_DOT_PAUSED)
        }
        updateThermalStrokeIfNeeded()

        if (!isMinimized) {
            applyCountdownControlsState()
            applyMinimizedVisibility()
        }
        restoreFullAlphaOnly()
    }

    fun updateState(elapsedSeconds: Long, isPaused: Boolean) {
        if (!isShowing) return
        val safeElapsed = elapsedSeconds.coerceAtLeast(0L)
        lastReceivedElapsedSeconds = safeElapsed

        val stateChanged = isInCountdown || lastPausedState != isPaused
        isInCountdown = false
        lastPausedState = isPaused

        // Suppress all View/Drawable invalidations while minimized unless pause/countdown state changed.
        if (isMinimized && !stateChanged) {
            return
        }

        applyStatusDotState(isPaused)

        if (!isMinimized) {
            renderElapsedTimerIfNeeded()
            applyRecordingControlsState(isPaused)
            applyMinimizedVisibility()
        }

        if (stateChanged) {
            if (isPaused) {
                restoreFullAlphaOnly()
            } else {
                restoreFullAlphaAndScheduleAutoDim()
            }
        }
    }

    fun updateMicMuted(muted: Boolean) {
        isMicMuted = muted
        if (!isShowing) return
        if (!isMinimized && showMicControl) {
            syncMicButtonIfNeeded()
        }
        restoreFullAlphaAndScheduleAutoDim()
    }

    fun dismiss() {
        val view = rootView
        cancelPendingAnimationsAndTimers(view)
        if (!isShowing && view == null) return
        try {
            if (view != null) {
                windowManager.removeViewImmediate(view)
            }
        } catch (_: IllegalArgumentException) {
            // Already detached from WindowManager
        } catch (_: WindowManager.BadTokenException) {
        } catch (_: IllegalStateException) {
        } catch (_: Exception) {
        } finally {
            cleanupViewRefs()
        }
    }

    private fun toggleMinimized() {
        if (!isShowing) return
        isMinimized = !isMinimized
        if (!isMinimized) {
            if (isInCountdown) {
                applyCountdownControlsState()
            } else {
                renderElapsedTimerIfNeeded()
                applyRecordingControlsState(isPaused = lastPausedState == true)
                syncMicButtonIfNeeded()
            }
        }
        applyMinimizedVisibility()
        restoreFullAlphaAndScheduleAutoDim()
        rootView?.let { view ->
            view.removeCallbacks(snapAfterToggleRunnable)
            view.post(snapAfterToggleRunnable)
        }
    }

    private fun applyMinimizedVisibility() {
        val minimized = isMinimized
        val inCountdown = isInCountdown
        if (lastAppliedMinimizedVisibility == minimized &&
            lastAppliedCountdownVisibility == inCountdown
        ) {
            return
        }
        lastAppliedMinimizedVisibility = minimized
        lastAppliedCountdownVisibility = inCountdown

        val controlsVisibility = if (minimized) View.GONE else View.VISIBLE
        val pauseVisibility = if (!inCountdown && !minimized) View.VISIBLE else View.GONE
        val micVisibility = if (!inCountdown && !minimized && showMicControl) View.VISIBLE else View.GONE

        timerText?.let { view ->
            if (view.visibility != controlsVisibility) {
                view.visibility = controlsVisibility
            }
        }
        pauseButton?.let { view ->
            if (view.visibility != pauseVisibility) {
                view.visibility = pauseVisibility
            }
        }
        micButton?.let { view ->
            if (view.visibility != micVisibility) {
                view.visibility = micVisibility
            }
        }
        stopButton?.let { view ->
            if (view.visibility != controlsVisibility) {
                view.visibility = controlsVisibility
            }
        }

        val timerLp = timerText?.layoutParams as? LinearLayout.LayoutParams
        if (timerLp != null) {
            val desiredMarginEnd = if (minimized) 0 else dp(10)
            if (timerLp.marginEnd != desiredMarginEnd) {
                timerLp.marginEnd = desiredMarginEnd
                timerText?.layoutParams = timerLp
            }
        }

        val dotLp = dotContainer?.layoutParams as? LinearLayout.LayoutParams
        if (dotLp != null) {
            val desiredDotMarginEnd = if (minimized) 0 else dp(2)
            if (dotLp.marginEnd != desiredDotMarginEnd) {
                dotLp.marginEnd = desiredDotMarginEnd
                dotContainer?.layoutParams = dotLp
            }
        }

        rootView?.let { pill ->
            val desiredPaddingRight = if (minimized) dp(6) else dp(12)
            if (pill.paddingRight != desiredPaddingRight) {
                pill.setPadding(dp(6), dp(6), desiredPaddingRight, dp(6))
            }
        }

        val desiredDotDesc = if (minimized) {
            "Expand recording controls"
        } else {
            "Minimize recording controls"
        }
        dotContainer?.let { dot ->
            if (dot.contentDescription != desiredDotDesc) {
                dot.contentDescription = desiredDotDesc
            }
        }
    }

    private fun applyStatusDotState(isPaused: Boolean) {
        val desiredDotColor = if (isPaused) COLOR_DOT_PAUSED else COLOR_DOT_RECORDING
        if (lastAppliedDotColor != desiredDotColor) {
            lastAppliedDotColor = desiredDotColor
            statusDotDrawable?.setColor(desiredDotColor)
        }
        updateThermalStrokeIfNeeded()
    }

    private fun updateThermalStrokeIfNeeded() {
        val shouldShowStroke = isThermalThrottled && !isInCountdown
        if (lastAppliedThermalStroke == shouldShowStroke) return
        lastAppliedThermalStroke = shouldShowStroke
        val drawable = statusDotDrawable ?: return
        if (shouldShowStroke) {
            drawable.setStroke(dp(2), COLOR_THERMAL_RING)
        } else {
            drawable.setStroke(0, Color.TRANSPARENT)
        }
    }

    private fun renderElapsedTimerIfNeeded() {
        val elapsed = lastReceivedElapsedSeconds
        if (elapsed != lastDisplayedSeconds) {
            lastDisplayedSeconds = elapsed
            lastDisplayedCountdown = -1
            timerText?.text = formatElapsed(elapsed)
        }
    }

    private fun applyRecordingControlsState(isPaused: Boolean) {
        val desiredTimerColor = if (isPaused) COLOR_TIMER_PAUSED else Color.WHITE
        if (lastAppliedTimerColor != desiredTimerColor) {
            lastAppliedTimerColor = desiredTimerColor
            timerText?.setTextColor(desiredTimerColor)
        }
        if (lastAppliedPauseState != isPaused) {
            lastAppliedPauseState = isPaused
            pauseButton?.apply {
                text = if (isPaused) "▶" else "❚❚"
                contentDescription = if (isPaused) "Resume recording" else "Pause recording"
            }
        }
        if (lastAppliedStopCountdownMode != false) {
            lastAppliedStopCountdownMode = false
            stopButton?.contentDescription = "Stop recording"
        }
    }

    private fun applyCountdownControlsState() {
        val safeRemaining = lastCountdownSeconds
        if (lastDisplayedCountdown != safeRemaining) {
            lastDisplayedCountdown = safeRemaining
            lastDisplayedSeconds = -1L
            timerText?.text = String.format(Locale.US, "%ds", safeRemaining)
        }
        if (lastAppliedTimerColor != Color.WHITE) {
            lastAppliedTimerColor = Color.WHITE
            timerText?.setTextColor(Color.WHITE)
        }
        if (lastAppliedStopCountdownMode != true) {
            lastAppliedStopCountdownMode = true
            stopButton?.contentDescription = "Cancel countdown"
        }
    }

    private fun syncMicButtonIfNeeded() {
        if (!showMicControl || lastAppliedMicMuted == isMicMuted) return
        lastAppliedMicMuted = isMicMuted
        micButton?.let { applyMicButtonState(it, isMicMuted) }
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

    private fun applyMicButtonState(button: TextView, muted: Boolean) {
        button.text = "MIC"
        if (muted) {
            button.paintFlags = button.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            button.setTextColor(COLOR_MIC_MUTED)
            button.contentDescription = "Unmute microphone"
        } else {
            button.paintFlags = button.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            button.setTextColor(COLOR_MIC_ACTIVE)
            button.contentDescription = "Mute microphone"
        }
    }

    private fun restoreFullAlphaOnly() {
        mainHandler.removeCallbacks(autoDimRunnable)
        val view = rootView ?: return
        view.animate().cancel()
        if (view.alpha != ALPHA_ACTIVE) {
            view.alpha = ALPHA_ACTIVE
        }
    }

    private fun restoreFullAlphaAndScheduleAutoDim() {
        restoreFullAlphaOnly()
        scheduleAutoDimIfActive()
    }

    private fun scheduleAutoDimIfActive() {
        mainHandler.removeCallbacks(autoDimRunnable)
        if (!isShowing || isInCountdown || lastPausedState == true) return
        mainHandler.postDelayed(autoDimRunnable, AUTO_DIM_DELAY_MS)
    }

    private fun cancelEdgeSnapAnimator() {
        edgeSnapAnimator?.let { anim ->
            anim.removeAllUpdateListeners()
            anim.cancel()
        }
        edgeSnapAnimator = null
    }

    private fun snapToNearestEdge(animate: Boolean) {
        val view = rootView ?: return
        val params = windowParams ?: return
        if (!isShowing || !view.isAttachedToWindow) return

        refreshScreenBounds()
        val viewWidth = view.width
        if (viewWidth <= 0) return

        val maxX = (maxScreenX - viewWidth).coerceAtLeast(minX)
        val maxY = (maxScreenY - view.height).coerceAtLeast(minY)
        params.y = params.y.coerceIn(minY, maxY)

        val currentX = params.x.coerceIn(minX, maxX)
        val distLeft = currentX - minX
        val distRight = maxX - currentX
        val targetX = if (distLeft <= distRight) minX else maxX

        cancelEdgeSnapAnimator()

        if (!animate || currentX == targetX) {
            params.x = targetX
            updateWindowLayoutSafe(view, params)
            return
        }

        edgeSnapAnimator = ValueAnimator.ofInt(currentX, targetX).apply {
            duration = EDGE_SNAP_ANIM_MS
            interpolator = snapInterpolator
            addUpdateListener { animator ->
                val currentView = rootView ?: return@addUpdateListener
                val currentParams = windowParams ?: return@addUpdateListener
                if (!isShowing || !currentView.isAttachedToWindow) {
                    animator.cancel()
                    return@addUpdateListener
                }
                currentParams.x = animator.animatedValue as Int
                updateWindowLayoutSafe(currentView, currentParams)
            }
            start()
        }
    }

    private fun updateWindowLayoutSafe(view: View, params: WindowManager.LayoutParams) {
        if (!isShowing || !view.isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: IllegalArgumentException) {
        } catch (_: WindowManager.BadTokenException) {
        }
    }

    private fun cancelPendingAnimationsAndTimers(view: PillLayout?) {
        mainHandler.removeCallbacks(autoDimRunnable)
        view?.removeCallbacks(snapAfterToggleRunnable)
        view?.animate()?.cancel()
        cancelEdgeSnapAnimator()
    }

    private fun cleanupViewRefs() {
        cancelPendingAnimationsAndTimers(rootView)
        rootView = null
        windowParams = null
        dotContainer = null
        timerText = null
        statusDotDrawable = null
        pauseButton = null
        micButton = null
        stopButton = null
        isInCountdown = false
        lastPausedState = null
        isMinimized = false
        isMicMuted = false
        isThermalThrottled = false
        lastReceivedElapsedSeconds = 0L
        lastDisplayedSeconds = -1L
        lastCountdownSeconds = 0
        lastDisplayedCountdown = -1
        lastAppliedTimerColor = null
        lastAppliedDotColor = null
        lastAppliedPauseState = null
        lastAppliedStopCountdownMode = null
        lastAppliedMicMuted = null
        lastAppliedThermalStroke = null
        lastAppliedMinimizedVisibility = null
        lastAppliedCountdownVisibility = null
        isShowing = false
    }

    private fun refreshScreenBounds() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val bounds = metrics.bounds
            minX = insets.left
            minY = insets.top
            maxScreenX = bounds.width() - insets.right
            maxScreenY = bounds.height() - insets.bottom
        } else {
            val dm = context.resources.displayMetrics
            minX = 0
            minY = 0
            maxScreenX = dm.widthPixels
            maxScreenY = dm.heightPixels
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    private inner class PillLayout(context: Context) : LinearLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var interceptDownX = 0f
        private var interceptDownY = 0f
        private var isDragging = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelEdgeSnapAnimator()
                    restoreFullAlphaOnly()
                    interceptDownX = ev.rawX
                    interceptDownY = ev.rawY
                    isDragging = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(ev.rawX - interceptDownX) > touchSlop ||
                        abs(ev.rawY - interceptDownY) > touchSlop
                    ) {
                        val params = windowParams ?: return false
                        refreshScreenBounds()
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = interceptDownX
                        initialTouchY = interceptDownY
                        isDragging = true
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isDragging) {
                        scheduleAutoDimIfActive()
                    }
                    return false
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val params = windowParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelEdgeSnapAnimator()
                    restoreFullAlphaOnly()
                    refreshScreenBounds()
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
                    val deltaX = (event.rawX - initialTouchX).toInt()
                    val signedDeltaX = if (isRtl) -deltaX else deltaX
                    val deltaY = (event.rawY - initialTouchY).toInt()

                    val maxX = (maxScreenX - width).coerceAtLeast(minX)
                    val maxY = (maxScreenY - height).coerceAtLeast(minY)

                    params.x = (initialX + signedDeltaX).coerceIn(minX, maxX)
                    params.y = (initialY + deltaY).coerceIn(minY, maxY)
                    updateWindowLayoutSafe(this, params)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    snapToNearestEdge(animate = true)
                    scheduleAutoDimIfActive()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
