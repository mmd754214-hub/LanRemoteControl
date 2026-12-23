package com.lanremote.control

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service powering Host Mode:
 * - Captures screen frames via MediaProjection + VirtualDisplay + ImageReader.
 * - Scales and JPEG-compresses frames on a background thread.
 * - Streams frames over an embedded WebSocketServerManager protected by a 6-digit PIN.
 * - Provides a persistent notification with an immediate local "Stop Sharing" kill-switch.
 */
class HostScreenService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var serverManager: WebSocketServerManager? = null

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val captureLock = Any()
    private var paddedBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private var cropCanvas: Canvas? = null
    private val jpegOutputStream = ByteArrayOutputStream(64 * 1024)

    @Volatile
    private var lastFrameTimeMs = 0L

    @Volatile
    private var hasCachedInitialFrame = false

    @Volatile
    private var currentCaptureWidth = 0

    @Volatile
    private var currentCaptureHeight = 0

    @Volatile
    private var currentPin: String = ""

    @Volatile
    private var currentPort: Int = DEFAULT_PORT

    private val isStopping = AtomicBoolean(false)
    private val secureRandom = SecureRandom()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopHosting()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopHosting()
                return START_NOT_STICKY
            }

            ACTION_REGENERATE_PIN -> {
                if (currentState.isRunning) {
                    val newPin = generateSixDigitPin()
                    currentPin = newPin
                    serverManager?.updatePin(newPin)
                    updateHostState(
                        currentState.copy(
                            pin = newPin,
                            connectedClientIp = null,
                            statusText = getString(R.string.status_waiting)
                        )
                    )
                    updateNotification()
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startHosting(resultCode, resultData, port)
                return START_NOT_STICKY
            }

            else -> return START_NOT_STICKY
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!currentState.isRunning || isStopping.get()) return
        val handler = captureHandler ?: return
        handler.post {
            val metrics = getScaledCaptureSpec()
            if (metrics.width != currentCaptureWidth || metrics.height != currentCaptureHeight) {
                recreateVirtualDisplay(metrics)
            }
        }
    }

    override fun onDestroy() {
        stopHosting()
        super.onDestroy()
    }

    private fun startHosting(resultCode: Int, resultData: Intent, port: Int) {
        isStopping.set(false)
        currentPort = port
        currentPin = generateSixDigitPin()
        hasCachedInitialFrame = false
        lastFrameTimeMs = 0L

        // API 34+ requires calling startForeground(..., MEDIA_PROJECTION) BEFORE getMediaProjection().
        createNotificationChannel()
        val initialNotification = buildNotification("Starting on port $port…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        // Start background capture thread.
        val thread = HandlerThread("HostCaptureThread").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)

        // Start local WebSocket server.
        val wsManager = WebSocketServerManager(
            port = port,
            initialPin = currentPin,
            listener = object : WebSocketServerManager.Listener {
                override fun onServerStarted(port: Int) {
                    updateHostState(
                        HostState(
                            isRunning = true,
                            pin = currentPin,
                            port = port,
                            connectedClientIp = null,
                            statusText = getString(R.string.status_waiting)
                        )
                    )
                    updateNotification()
                }

                override fun onClientAuthenticated(clientIp: String) {
                    updateHostState(
                        currentState.copy(
                            isRunning = true,
                            connectedClientIp = clientIp,
                            statusText = "Connected: $clientIp"
                        )
                    )
                    updateNotification()
                }

                override fun onClientDisconnected(clientIp: String?) {
                    if (isStopping.get()) return
                    updateHostState(
                        currentState.copy(
                            isRunning = true,
                            connectedClientIp = null,
                            statusText = getString(R.string.status_waiting)
                        )
                    )
                    updateNotification()
                }

                override fun onTapCommand(normX: Float, normY: Float, durationMs: Long) {
                    RemoteAccessibilityService.instance?.performTap(normX, normY, durationMs)
                }

                override fun onSwipeCommand(
                    normX1: Float,
                    normY1: Float,
                    normX2: Float,
                    normY2: Float,
                    durationMs: Long
                ) {
                    RemoteAccessibilityService.instance?.performSwipe(
                        normX1,
                        normY1,
                        normX2,
                        normY2,
                        durationMs
                    )
                }

                override fun onNavAction(action: String) {
                    RemoteAccessibilityService.instance?.performGlobalNavAction(action)
                }

                override fun onServerError(message: String) {
                    updateHostState(
                        HostState(
                            isRunning = false,
                            pin = "",
                            port = port,
                            connectedClientIp = null,
                            statusText = "Server error: $message"
                        )
                    )
                    stopHosting()
                }
            }
        )
        serverManager = wsManager
        wsManager.startServer()

        // Obtain MediaProjection and register callback BEFORE creating VirtualDisplay (API 34+ rule).
        try {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                stopHosting()
                return
            }
            mediaProjection = projection
            projection.registerCallback(projectionCallback, captureHandler)

            val spec = getScaledCaptureSpec()
            recreateVirtualDisplay(spec)
        } catch (ex: Exception) {
            updateHostState(
                HostState(
                    isRunning = false,
                    pin = "",
                    port = port,
                    connectedClientIp = null,
                    statusText = "Capture failed: ${ex.message ?: "unknown error"}"
                )
            )
            stopHosting()
        }
    }

    private fun recreateVirtualDisplay(spec: CaptureSpec) {
        val projection = mediaProjection ?: return
        val handler = captureHandler ?: return

        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null

        currentCaptureWidth = spec.width
        currentCaptureHeight = spec.height

        val reader = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ imgReader ->
            processNextFrame(imgReader)
        }, handler)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "LanRemoteCapture",
            spec.width,
            spec.height,
            spec.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun processNextFrame(reader: ImageReader) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return

            val wsManager = serverManager ?: return
            val hasClient = wsManager.hasAuthenticatedClient()
            if (!hasClient && hasCachedInitialFrame) {
                return
            }

            val now = System.currentTimeMillis()
            if (hasClient && now - lastFrameTimeMs < MIN_FRAME_INTERVAL_MS) {
                return
            }

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val imgWidth = image.width
            val imgHeight = image.height
            val rowPadding = rowStride - pixelStride * imgWidth
            val paddedWidth = imgWidth + rowPadding / pixelStride

            val jpegBytes: ByteArray
            synchronized(captureLock) {
                val pBitmap = ensurePaddedBitmap(paddedWidth, imgHeight)
                buffer.rewind()
                pBitmap.copyPixelsFromBuffer(buffer)

                val outputBitmap = if (paddedWidth == imgWidth) {
                    pBitmap
                } else {
                    val cBitmap = ensureCroppedBitmap(imgWidth, imgHeight)
                    cropCanvas?.drawBitmap(pBitmap, 0f, 0f, null)
                    cBitmap
                }

                jpegOutputStream.reset()
                outputBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegOutputStream)
                jpegBytes = jpegOutputStream.toByteArray()
            }

            lastFrameTimeMs = now
            hasCachedInitialFrame = true
            wsManager.sendFrame(jpegBytes)
        } catch (_: Exception) {
            // Skip malformed or torn frames during rotation/teardown.
        } finally {
            image?.close()
        }
    }

    private fun ensurePaddedBitmap(width: Int, height: Int): Bitmap {
        val existing = paddedBitmap
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            paddedBitmap = it
        }
    }

    private fun ensureCroppedBitmap(width: Int, height: Int): Bitmap {
        val existing = croppedBitmap
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing
        }
        existing?.recycle()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            croppedBitmap = it
            cropCanvas = Canvas(it)
        }
    }

    private fun getScaledCaptureSpec(): CaptureSpec {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val realWidth: Int
        val realHeight: Int
        val densityDpi = resources.configuration.densityDpi

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            realWidth = bounds.width()
            realHeight = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            realWidth = metrics.widthPixels
            realHeight = metrics.heightPixels
        }

        val maxSide = maxOf(realWidth, realHeight).coerceAtLeast(1)
        val scale = if (maxSide > MAX_CAPTURE_DIMENSION_PX) {
            MAX_CAPTURE_DIMENSION_PX.toFloat() / maxSide.toFloat()
        } else {
            1f
        }

        val scaledW = makeEven((realWidth * scale).toInt().coerceAtLeast(2))
        val scaledH = makeEven((realHeight * scale).toInt().coerceAtLeast(2))
        return CaptureSpec(scaledW, scaledH, densityDpi)
    }

    private fun makeEven(value: Int): Int = if (value % 2 == 0) value else value - 1

    private fun stopHosting() {
        if (!isStopping.compareAndSet(false, true)) return

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        mediaProjection?.let { projection ->
            try {
                projection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
        }
        mediaProjection = null

        captureThread?.quitSafely()
        try {
            captureThread?.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        captureThread = null
        captureHandler = null

        serverManager?.stopServer()
        serverManager = null

        synchronized(captureLock) {
            paddedBitmap?.recycle()
            paddedBitmap = null
            croppedBitmap?.recycle()
            croppedBitmap = null
            cropCanvas = null
            jpegOutputStream.reset()
        }

        currentPin = ""
        hasCachedInitialFrame = false

        val previousStatus = currentState.statusText
        val finalStatus = if (previousStatus.startsWith("Server error:") || previousStatus.startsWith("Capture failed:")) {
            previousStatus
        } else {
            getString(R.string.status_stopped)
        }

        updateHostState(
            HostState(
                isRunning = false,
                pin = "",
                port = currentPort,
                connectedClientIp = null,
                statusText = finalStatus
            )
        )

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun generateSixDigitPin(): String {
        return String.format(Locale.US, "%06d", secureRandom.nextInt(1_000_000))
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        if (isStopping.get()) return
        val ip = NetworkUtils.primaryDisplayIp(NetworkUtils.getLocalAddresses())
        val connected = currentState.connectedClientIp
        val detail = if (connected != null) {
            "Controller: $connected | PIN: $currentPin"
        } else {
            "$ip:$currentPort | PIN: $currentPin"
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(detail))
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, HostScreenService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppPendingIntent)
            .addAction(
                R.drawable.ic_stop,
                getString(R.string.btn_stop_sharing),
                stopPendingIntent
            )
            .build()
    }

    private data class CaptureSpec(
        val width: Int,
        val height: Int,
        val densityDpi: Int
    )

    data class HostState(
        val isRunning: Boolean = false,
        val pin: String = "",
        val port: Int = DEFAULT_PORT,
        val connectedClientIp: String? = null,
        val statusText: String = "Stopped"
    )

    companion object {
        const val ACTION_START = "com.lanremote.control.action.START_HOST"
        const val ACTION_STOP = "com.lanremote.control.action.STOP_HOST"
        const val ACTION_REGENERATE_PIN = "com.lanremote.control.action.REGENERATE_PIN"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_PORT = "extra_port"

        const val DEFAULT_PORT = 8765
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "lan_remote_host"

        private const val MAX_CAPTURE_DIMENSION_PX = 720
        private const val JPEG_QUALITY = 55
        private const val MIN_FRAME_INTERVAL_MS = 75L

        private val stateListeners = CopyOnWriteArraySet<(HostState) -> Unit>()

        @Volatile
        var currentState: HostState = HostState()
            private set

        fun addStateListener(listener: (HostState) -> Unit) {
            stateListeners.add(listener)
            listener(currentState)
        }

        fun removeStateListener(listener: (HostState) -> Unit) {
            stateListeners.remove(listener)
        }

        private fun updateHostState(newState: HostState) {
            currentState = newState
            for (listener in stateListeners) {
                listener(newState)
            }
        }
    }
}
