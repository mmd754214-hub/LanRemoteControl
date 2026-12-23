package com.lanremote.control

import org.java_websocket.WebSocket
import org.java_websocket.exceptions.WebsocketNotConnectedException
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the embedded local WebSocket server in Host Mode.
 *
 * Security model:
 * - Only one authenticated controller is allowed at a time.
 * - Unauthenticated clients have 10 seconds to send a valid 6-digit PIN.
 * - Constant-time PIN comparison prevents timing side-channels.
 * - After 5 consecutive failed attempts, authentication is locked out for 30 seconds.
 */
class WebSocketServerManager(
    private val port: Int,
    initialPin: String,
    private val listener: Listener
) {

    interface Listener {
        fun onServerStarted(port: Int)
        fun onClientAuthenticated(clientIp: String)
        fun onClientDisconnected(clientIp: String?)
        fun onTapCommand(normX: Float, normY: Float, durationMs: Long)
        fun onSwipeCommand(
            normX1: Float,
            normY1: Float,
            normX2: Float,
            normY2: Float,
            durationMs: Long
        )
        fun onNavAction(action: String)
        fun onServerError(message: String)
    }

    @Volatile
    private var pin: String = initialPin

    @Volatile
    private var authenticatedConn: WebSocket? = null

    @Volatile
    private var lastJpegFrame: ByteArray? = null

    @Volatile
    private var lockoutUntilMs: Long = 0L

    private val failedAttempts = AtomicInteger(0)
    private val pendingAuthTimers = ConcurrentHashMap<WebSocket, ScheduledFuture<*>>()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val authLock = Any()

    private val server = object : WebSocketServer(InetSocketAddress("0.0.0.0", port)) {

        init {
            isReuseAddr = true
        }

        override fun onStart() {
            connectionLostTimeout = 15
            listener.onServerStarted(port)
        }

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            scheduleAuthTimeout(conn)
            safeSendText(conn, JSONObject().put("type", "auth_required").toString())
        }

        override fun onMessage(conn: WebSocket, message: String) {
            val json = try {
                JSONObject(message)
            } catch (_: Exception) {
                if (conn !== authenticatedConn) {
                    closeWithError(conn, 4000, "Malformed JSON")
                }
                return
            }

            val type = json.optString("type", "")
            if (conn !== authenticatedConn) {
                if (type == "auth") {
                    handleAuth(conn, json.optString("pin", ""))
                } else {
                    closeWithError(conn, 4001, "Authentication required")
                }
                return
            }

            handleCommand(type, json)
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            cancelAuthTimeout(conn)
            var wasAuthenticated = false
            var clientIp: String? = null
            synchronized(authLock) {
                if (conn === authenticatedConn) {
                    wasAuthenticated = true
                    clientIp = extractIp(conn)
                    authenticatedConn = null
                }
            }
            if (wasAuthenticated) {
                listener.onClientDisconnected(clientIp)
            }
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            if (conn == null) {
                listener.onServerError(ex.message ?: "WebSocket server error")
            }
        }
    }

    fun startServer() {
        server.start()
    }

    fun stopServer() {
        scheduler.shutdownNow()
        pendingAuthTimers.values.forEach { it.cancel(true) }
        pendingAuthTimers.clear()

        synchronized(authLock) {
            authenticatedConn?.close(1001, "Host stopped sharing")
            authenticatedConn = null
        }

        try {
            server.stop(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // Ignore shutdown errors.
        }
    }

    fun updatePin(newPin: String) {
        pin = newPin
        failedAttempts.set(0)
        lockoutUntilMs = 0L

        val previousClient: WebSocket?
        synchronized(authLock) {
            previousClient = authenticatedConn
            authenticatedConn = null
        }
        if (previousClient != null) {
            val ip = extractIp(previousClient)
            try {
                previousClient.close(4002, "PIN changed by host")
            } catch (_: Exception) {
                // Ignore close failures.
            }
            listener.onClientDisconnected(ip)
        }
    }

    fun hasAuthenticatedClient(): Boolean {
        val client = authenticatedConn ?: return false
        return client.isOpen
    }

    /**
     * Broadcasts a compressed JPEG frame to the authenticated controller.
     * Drops the frame if the socket buffer already has unsent data to prevent latency buildup.
     */
    fun sendFrame(jpegBytes: ByteArray) {
        lastJpegFrame = jpegBytes
        val client = authenticatedConn ?: return
        if (!client.isOpen || client.hasBufferedData()) return

        try {
            client.send(jpegBytes)
        } catch (_: WebsocketNotConnectedException) {
            // Connection closed between check and send; onClose will clean up.
        } catch (_: Exception) {
            // Ignore transient send errors.
        }
    }

    private fun handleAuth(conn: WebSocket, providedPin: String) {
        val now = System.currentTimeMillis()
        if (now < lockoutUntilMs) {
            val waitSeconds = ((lockoutUntilMs - now) / 1000L).coerceAtLeast(1L)
            closeWithError(conn, 4029, "Too many attempts. Wait ${waitSeconds}s.")
            return
        }

        val expectedBytes = pin.toByteArray(Charsets.UTF_8)
        val providedBytes = providedPin.toByteArray(Charsets.UTF_8)
        val pinMatches = MessageDigest.isEqual(expectedBytes, providedBytes)

        if (!pinMatches) {
            val attempts = failedAttempts.incrementAndGet()
            if (attempts >= MAX_FAILED_ATTEMPTS) {
                lockoutUntilMs = System.currentTimeMillis() + LOCKOUT_DURATION_MS
                failedAttempts.set(0)
                closeWithError(conn, 4029, "Too many attempts. Try again in 30s.")
            } else {
                closeWithError(conn, 4001, "Invalid PIN")
            }
            return
        }

        val accepted: Boolean
        synchronized(authLock) {
            val existing = authenticatedConn
            if (existing != null && existing.isOpen && existing !== conn) {
                accepted = false
            } else {
                authenticatedConn = conn
                accepted = true
            }
        }

        if (!accepted) {
            closeWithError(conn, 4009, "Another controller is connected")
            return
        }

        cancelAuthTimeout(conn)
        failedAttempts.set(0)
        lockoutUntilMs = 0L

        safeSendText(conn, JSONObject().put("type", "auth_ok").toString())

        // Immediately send the most recent cached frame so the controller doesn't wait for screen change.
        lastJpegFrame?.let { cached ->
            try {
                if (conn.isOpen) conn.send(cached)
            } catch (_: Exception) {
                // Ignore if client disconnected immediately.
            }
        }

        listener.onClientAuthenticated(extractIp(conn))
    }

    private fun handleCommand(type: String, json: JSONObject) {
        when (type) {
            "tap" -> {
                val x = json.optDouble("x", Double.NaN)
                val y = json.optDouble("y", Double.NaN)
                val duration = json.optLong("duration", 60L)
                if (x.isFinite() && y.isFinite()) {
                    listener.onTapCommand(x.toFloat(), y.toFloat(), duration)
                }
            }

            "swipe" -> {
                val x1 = json.optDouble("x1", Double.NaN)
                val y1 = json.optDouble("y1", Double.NaN)
                val x2 = json.optDouble("x2", Double.NaN)
                val y2 = json.optDouble("y2", Double.NaN)
                val duration = json.optLong("duration", 300L)
                if (x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite()) {
                    listener.onSwipeCommand(
                        x1.toFloat(),
                        y1.toFloat(),
                        x2.toFloat(),
                        y2.toFloat(),
                        duration
                    )
                }
            }

            "action" -> {
                val action = json.optString("action", "")
                if (action.isNotEmpty()) {
                    listener.onNavAction(action)
                }
            }
        }
    }

    private fun scheduleAuthTimeout(conn: WebSocket) {
        if (scheduler.isShutdown) return
        try {
            val future = scheduler.schedule({
                if (conn !== authenticatedConn && conn.isOpen) {
                    closeWithError(conn, 4008, "Authentication timeout")
                }
            }, AUTH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            pendingAuthTimers[conn] = future
        } catch (_: Exception) {
            // Scheduler was shut down while opening.
        }
    }

    private fun cancelAuthTimeout(conn: WebSocket) {
        pendingAuthTimers.remove(conn)?.cancel(false)
    }

    private fun closeWithError(conn: WebSocket, code: Int, reason: String) {
        cancelAuthTimeout(conn)
        safeSendText(
            conn,
            JSONObject()
                .put("type", "auth_error")
                .put("reason", reason)
                .toString()
        )
        try {
            conn.close(code, reason)
        } catch (_: Exception) {
            // Ignore close errors.
        }
    }

    private fun safeSendText(conn: WebSocket, text: String) {
        try {
            if (conn.isOpen) conn.send(text)
        } catch (_: Exception) {
            // Ignore transient send errors.
        }
    }

    private fun extractIp(conn: WebSocket): String {
        return try {
            conn.remoteSocketAddress?.address?.hostAddress ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    companion object {
        private const val AUTH_TIMEOUT_SECONDS = 10L
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val LOCKOUT_DURATION_MS = 30_000L
    }
}
