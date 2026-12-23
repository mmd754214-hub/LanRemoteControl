package com.lanremote.control

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot

/**
 * Full-screen Controller Mode activity:
 * - Connects to the Host WebSocket server and authenticates with the 6-digit PIN.
 * - Decodes and renders incoming JPEG frames with latest-frame-wins backpressure.
 * - Converts user taps and swipes into normalized (0.0..1.0) coordinates mapped to the
 *   actual displayed image bounds (accounting for fitCenter letterboxing).
 */
class ControllerActivity : AppCompatActivity() {

    private lateinit var ivRemoteScreen: ImageView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvConnectionBadge: TextView

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private val decodeScheduled = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var isAuthenticated = false

    @Volatile
    private var disconnectMessage: String? = null

    private var hasRenderedFirstFrame = false
    private var touchSlop = 0

    // Active touch gesture tracking
    private var trackingTouch = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downNormX = 0f
    private var downNormY = 0f
    private var downTimeMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_controller)
        enterImmersiveMode()

        ivRemoteScreen = findViewById(R.id.ivRemoteScreen)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvConnectionBadge = findViewById(R.id.tvConnectionBadge)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        val hostIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
        val port = intent.getIntExtra(EXTRA_PORT, HostScreenService.DEFAULT_PORT)
        val pin = intent.getStringExtra(EXTRA_PIN).orEmpty()

        if (hostIp.isEmpty() || pin.length != 6) {
            finish()
            return
        }

        setupControls()
        setupTouchForwarding()
        connectToHost(hostIp, port, pin)
    }

    override fun onDestroy() {
        isAuthenticated = false
        webSocket?.close(1000, "Controller closed")
        webSocket = null
        decodeExecutor.shutdownNow()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        super.onDestroy()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun setupControls() {
        findViewById<Button>(R.id.btnNavBack).setOnClickListener {
            sendNavAction("back")
        }
        findViewById<Button>(R.id.btnNavHome).setOnClickListener {
            sendNavAction("home")
        }
        findViewById<Button>(R.id.btnNavRecents).setOnClickListener {
            sendNavAction("recents")
        }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            webSocket?.close(1000, "User disconnected")
            finish()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchForwarding() {
        ivRemoteScreen.setOnTouchListener { _, event ->
            if (!isAuthenticated) return@setOnTouchListener false

            val imageRect = getDisplayedImageRect(ivRemoteScreen) ?: return@setOnTouchListener false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!imageRect.contains(event.x, event.y)) {
                        trackingTouch = false
                        return@setOnTouchListener false
                    }
                    trackingTouch = true
                    downRawX = event.x
                    downRawY = event.y
                    downNormX = normalize(event.x, imageRect.left, imageRect.width())
                    downNormY = normalize(event.y, imageRect.top, imageRect.height())
                    downTimeMs = event.eventTime
                    true
                }

                MotionEvent.ACTION_MOVE -> trackingTouch

                MotionEvent.ACTION_UP -> {
                    if (!trackingTouch) return@setOnTouchListener false
                    trackingTouch = false

                    val upNormX = normalize(event.x, imageRect.left, imageRect.width())
                    val upNormY = normalize(event.y, imageRect.top, imageRect.height())
                    val distance = hypot((event.x - downRawX).toDouble(), (event.y - downRawY).toDouble())
                    val duration = (event.eventTime - downTimeMs).coerceAtLeast(40L)

                    if (distance < touchSlop) {
                        sendTap(upNormX, upNormY, duration.coerceAtMost(2000L))
                    } else {
                        sendSwipe(downNormX, downNormY, upNormX, upNormY, duration.coerceIn(80L, 1500L))
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    trackingTouch = false
                    false
                }

                else -> false
            }
        }
    }

    private fun connectToHost(hostIp: String, port: Int, pin: String) {
        val formattedHost = if (hostIp.contains(":") && !hostIp.startsWith("[")) {
            "[$hostIp]"
        } else {
            hostIp
        }
        val url = "ws://$formattedHost:$port"
        updateStatus(getString(R.string.status_connecting), showOverlay = true)

        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                runOnUiThread {
                    updateStatus(getString(R.string.status_authenticating), showOverlay = true)
                }
                val authPayload = JSONObject()
                    .put("type", "auth")
                    .put("pin", pin)
                    .toString()
                webSocket.send(authPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                when (json.optString("type")) {
                    "auth_ok" -> {
                        isAuthenticated = true
                        runOnUiThread {
                            tvConnectionBadge.text = getString(R.string.status_connected)
                            if (!hasRenderedFirstFrame) {
                                tvOverlayStatus.text = getString(R.string.status_waiting_frame)
                                tvOverlayStatus.visibility = View.VISIBLE
                            }
                        }
                    }

                    "auth_error" -> {
                        isAuthenticated = false
                        val reason = json.optString("reason", "Authentication failed")
                        disconnectMessage = "Auth failed: $reason"
                        runOnUiThread {
                            updateStatus(disconnectMessage!!, showOverlay = true)
                        }
                        webSocket.close(4001, reason)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Keep only the newest frame so rendering never falls behind over Wi-Fi/Tailscale.
                latestFrame.set(bytes.toByteArray())
                scheduleFrameDecode()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                isAuthenticated = false
                val msg = disconnectMessage ?: if (reason.isNotBlank()) "Disconnected: $reason" else "Disconnected"
                disconnectMessage = msg
                webSocket.close(1000, null)
                runOnUiThread {
                    updateStatus(msg, showOverlay = true)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isAuthenticated = false
                val msg = disconnectMessage ?: if (reason.isNotBlank()) "Disconnected: $reason" else "Disconnected"
                runOnUiThread {
                    updateStatus(msg, showOverlay = true)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isAuthenticated = false
                runOnUiThread {
                    updateStatus(
                        "Connection failed: ${t.message ?: "Host unreachable"}",
                        showOverlay = true
                    )
                }
            }
        })
    }

    private fun scheduleFrameDecode() {
        if (!decodeScheduled.compareAndSet(false, true)) return
        if (decodeExecutor.isShutdown) return

        decodeExecutor.execute {
            try {
                while (true) {
                    val data = latestFrame.getAndSet(null) ?: break
                    val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size) ?: continue
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            ivRemoteScreen.setImageBitmap(bitmap)
                            if (!hasRenderedFirstFrame) {
                                hasRenderedFirstFrame = true
                                tvOverlayStatus.visibility = View.GONE
                            }
                        } else {
                            bitmap.recycle()
                        }
                    }
                }
            } finally {
                decodeScheduled.set(false)
                if (latestFrame.get() != null && !decodeExecutor.isShutdown) {
                    scheduleFrameDecode()
                }
            }
        }
    }

    private fun sendTap(normX: Float, normY: Float, durationMs: Long) {
        val payload = JSONObject()
            .put("type", "tap")
            .put("x", normX.toDouble())
            .put("y", normY.toDouble())
            .put("duration", durationMs)
            .toString()
        webSocket?.send(payload)
    }

    private fun sendSwipe(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        durationMs: Long
    ) {
        val payload = JSONObject()
            .put("type", "swipe")
            .put("x1", normX1.toDouble())
            .put("y1", normY1.toDouble())
            .put("x2", normX2.toDouble())
            .put("y2", normY2.toDouble())
            .put("duration", durationMs)
            .toString()
        webSocket?.send(payload)
    }

    private fun sendNavAction(action: String) {
        if (!isAuthenticated) return
        val payload = JSONObject()
            .put("type", "action")
            .put("action", action)
            .toString()
        webSocket?.send(payload)
    }

    private fun updateStatus(message: String, showOverlay: Boolean) {
        tvConnectionBadge.text = if (isAuthenticated) {
            getString(R.string.status_connected)
        } else {
            message
        }
        tvOverlayStatus.text = message
        tvOverlayStatus.visibility = if (showOverlay) View.VISIBLE else View.GONE
    }

    /**
     * Computes the exact rectangle of the drawn remote bitmap inside the ImageView,
     * accounting for padding and fitCenter scaling/letterboxing.
     */
    private fun getDisplayedImageRect(imageView: ImageView): RectF? {
        val drawable = imageView.drawable ?: return null
        val intrinsicW = drawable.intrinsicWidth
        val intrinsicH = drawable.intrinsicHeight
        if (intrinsicW <= 0 || intrinsicH <= 0) return null

        val rect = RectF(0f, 0f, intrinsicW.toFloat(), intrinsicH.toFloat())
        imageView.imageMatrix.mapRect(rect)
        rect.offset(imageView.paddingLeft.toFloat(), imageView.paddingTop.toFloat())
        return rect
    }

    private fun normalize(value: Float, origin: Float, span: Float): Float {
        if (span <= 0f) return 0f
        return ((value - origin) / span).coerceIn(0f, 1f)
    }

    companion object {
        const val EXTRA_HOST_IP = "extra_host_ip"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PIN = "extra_pin"
    }
}
