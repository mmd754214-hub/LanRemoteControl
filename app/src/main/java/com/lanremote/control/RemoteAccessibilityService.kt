package com.lanremote.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

/**
 * AccessibilityService used in Host Mode to inject remote tap, swipe, and global
 * navigation gestures received from an authenticated LAN/Tailscale Controller.
 */
class RemoteAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Window content inspection is intentionally disabled; events are unused.
    }

    override fun onInterrupt() {
        // No ongoing accessibility feedback to interrupt.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Dispatches a single tap (or long-press if durationMs is higher) using normalized
     * screen coordinates in [0.0, 1.0].
     */
    fun performTap(normX: Float, normY: Float, durationMs: Long = 60L) {
        val (width, height) = getRealScreenSize()
        if (width <= 0 || height <= 0) return

        val x = (normX.coerceIn(0f, 1f) * width).coerceIn(0f, (width - 1).toFloat())
        val y = (normY.coerceIn(0f, 1f) * height).coerceIn(0f, (height - 1).toFloat())
        val clampedDuration = durationMs.coerceIn(40L, 2000L)

        mainHandler.post {
            val path = Path().apply {
                moveTo(x, y)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDuration)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            dispatchGesture(gesture, null, null)
        }
    }

    /**
     * Dispatches a straight-line swipe gesture using normalized screen coordinates in [0.0, 1.0].
     */
    fun performSwipe(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        durationMs: Long = 300L
    ) {
        val (width, height) = getRealScreenSize()
        if (width <= 0 || height <= 0) return

        val startX = (normX1.coerceIn(0f, 1f) * width).coerceIn(0f, (width - 1).toFloat())
        val startY = (normY1.coerceIn(0f, 1f) * height).coerceIn(0f, (height - 1).toFloat())
        val endX = (normX2.coerceIn(0f, 1f) * width).coerceIn(0f, (width - 1).toFloat())
        val endY = (normY2.coerceIn(0f, 1f) * height).coerceIn(0f, (height - 1).toFloat())
        val clampedDuration = durationMs.coerceIn(80L, 1500L)

        mainHandler.post {
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDuration)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            dispatchGesture(gesture, null, null)
        }
    }

    /**
     * Executes basic Android navigation actions ("back", "home", "recents").
     */
    fun performGlobalNavAction(action: String) {
        val globalAction = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return
        }
        mainHandler.post {
            performGlobalAction(globalAction)
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    companion object {
        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true

            val expected = ComponentName(context, RemoteAccessibilityService::class.java)
            val expectedFull = expected.flattenToString()
            val expectedShort = expected.flattenToShortString()

            val enabledSetting = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledSetting)
            while (splitter.hasNext()) {
                val entry = splitter.next()
                if (entry.equals(expectedFull, ignoreCase = true) ||
                    entry.equals(expectedShort, ignoreCase = true)
                ) {
                    return true
                }
            }
            return false
        }
    }
}
