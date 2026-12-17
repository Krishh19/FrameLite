package com.framelite.recorder.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * Ultra-lightweight draggable floating pill built strictly with native Android Views.
 * Avoids Jetpack Compose / WebView inside WindowManager to save ~25-40 MB of RAM.
 */
class FloatingControlOverlay(
    private val context: Context,
    private val onTogglePause: () -> Unit,
    private val onStop: () -> Unit
) {
    companion object {
        private const val TAG = "FloatingControlOverlay"
        private const val COLOR_PILL_BG = 0xE614161B.toInt()
        private const val COLOR_PILL_STROKE = 0x33FFFFFF
        private const val COLOR_DOT_RECORDING = 0xFFFF3B30.toInt()
        private const val COLOR_DOT_PAUSED = 0xFFFF9F0A.toInt()
        private const val COLOR_TIMER_PAUSED = 0xFFAEB4BE.toInt()
        private const val COLOR_STOP_BUTTON = 0xFFFF453A.toInt()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: LinearLayout? = null
    private var timerText: TextView? = null
    private var statusDotDrawable: GradientDrawable? = null
    private var pauseButton: TextView? = null
    private var stopButton: TextView? = null

    private var isShowing = false
    private var lastDisplayedSeconds = -1L

    private var minX = 0
    private var minY = 0
    private var maxScreenX = 0
    private var maxScreenY = 0

    @SuppressLint("ClickableViewAccessibility")
    fun show(initialCountdownSeconds: Int = 0) {
        if (isShowing || !Settings.canDrawOverlays(context)) return

        refreshScreenBounds()

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(COLOR_PILL_BG)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), COLOR_PILL_STROKE)
            }
        }

        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_DOT_RECORDING)
        }
        statusDotDrawable = dotDrawable

        val recDot = View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = dotDrawable
        }
        pill.addView(recDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
            marginEnd = dp(8)
        })

        val timer = TextView(context).apply {
            text = if (initialCountdownSeconds > 0) {
                String.format(Locale.US, "%ds", initialCountdownSeconds.coerceAtLeast(0))
            } else {
                "00:00"
            }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
        }
        lastDisplayedSeconds = if (initialCountdownSeconds > 0) -1L else 0L
        timerText = timer
        pill.addView(timer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(10) })

        val pauseBtn = TextView(context).apply {
            text = "❚❚"
            contentDescription = "Pause recording"
            visibility = if (initialCountdownSeconds > 0) View.GONE else View.VISIBLE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { onTogglePause() }
        }
        pauseButton = pauseBtn
        pill.addView(pauseBtn)

        val stopBtn = TextView(context).apply {
            text = "■"
            contentDescription = if (initialCountdownSeconds > 0) "Cancel countdown" else "Stop recording"
            setTextColor(COLOR_STOP_BUTTON)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(6), dp(6), dp(6))
            setOnClickListener { onStop() }
        }
        stopButton = stopBtn
        pill.addView(stopBtn)

        if (initialCountdownSeconds > 0) {
            dotDrawable.setColor(COLOR_DOT_PAUSED)
        }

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

        // Smooth drag handling without per-move object allocations
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        pill.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    refreshScreenBounds()
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
                    val deltaX = (event.rawX - initialTouchX).toInt()
                    val signedDeltaX = if (isRtl) -deltaX else deltaX
                    val deltaY = (event.rawY - initialTouchY).toInt()

                    val maxX = (maxScreenX - view.width).coerceAtLeast(minX)
                    val maxY = (maxScreenY - view.height).coerceAtLeast(minY)

                    params.x = (initialX + signedDeltaX).coerceIn(minX, maxX)
                    params.y = (initialY + deltaY).coerceIn(minY, maxY)
                    if (isShowing && view.isAttachedToWindow) {
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: IllegalArgumentException) {
                        } catch (_: WindowManager.BadTokenException) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }

        try {
            windowManager.addView(pill, params)
            rootView = pill
            isShowing = true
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

    fun updateCountdown(remainingSeconds: Int) {
        if (!isShowing) return
        lastDisplayedSeconds = -1L
        val safeRemaining = remainingSeconds.coerceAtLeast(0)
        timerText?.apply {
            text = String.format(Locale.US, "%ds", safeRemaining)
            setTextColor(Color.WHITE)
        }
        statusDotDrawable?.setColor(COLOR_DOT_PAUSED)
        pauseButton?.visibility = View.GONE
        stopButton?.contentDescription = "Cancel countdown"
    }

    fun updateState(elapsedSeconds: Long, isPaused: Boolean) {
        if (!isShowing) return
        if (elapsedSeconds != lastDisplayedSeconds) {
            lastDisplayedSeconds = elapsedSeconds
            val mins = elapsedSeconds / 60
            val secs = elapsedSeconds % 60
            timerText?.text = String.format(Locale.US, "%02d:%02d", mins, secs)
        }
        timerText?.setTextColor(if (isPaused) COLOR_TIMER_PAUSED else Color.WHITE)
        statusDotDrawable?.setColor(if (isPaused) COLOR_DOT_PAUSED else COLOR_DOT_RECORDING)
        pauseButton?.apply {
            visibility = View.VISIBLE
            text = if (isPaused) "▶" else "❚❚"
            contentDescription = if (isPaused) "Resume recording" else "Pause recording"
        }
        stopButton?.contentDescription = "Stop recording"
    }

    fun dismiss() {
        val view = rootView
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

    private fun cleanupViewRefs() {
        rootView = null
        timerText = null
        statusDotDrawable = null
        pauseButton = null
        stopButton = null
        lastDisplayedSeconds = -1L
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
}
