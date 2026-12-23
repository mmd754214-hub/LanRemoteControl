package com.lanremote.control

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputEditText

/**
 * Entry screen allowing the user to select either:
 * 1. Host Mode: share this device's screen & accept PIN-authenticated remote gestures.
 * 2. Controller Mode: connect to a Host device via IP, Port, and 6-digit PIN.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var modeToggleGroup: MaterialButtonToggleGroup
    private lateinit var hostPanel: LinearLayout
    private lateinit var controllerPanel: LinearLayout

    // Host views
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnOpenAccessibility: MaterialButton
    private lateinit var tvLocalIp: TextView
    private lateinit var tvTailscaleIp: TextView
    private lateinit var etHostPort: TextInputEditText
    private lateinit var btnRefreshIp: MaterialButton
    private lateinit var tvHostPin: TextView
    private lateinit var btnRegeneratePin: MaterialButton
    private lateinit var tvHostStatus: TextView
    private lateinit var btnStartHost: MaterialButton
    private lateinit var btnStopHost: MaterialButton

    // Controller views
    private lateinit var etControllerIp: TextInputEditText
    private lateinit var etControllerPort: TextInputEditText
    private lateinit var etControllerPin: TextInputEditText
    private lateinit var btnConnect: MaterialButton

    private var pendingHostPort: Int = HostScreenService.DEFAULT_PORT

    private val hostStateListener: (HostScreenService.HostState) -> Unit = { state ->
        runOnUiThread {
            renderHostState(state)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed with MediaProjection consent whether granted or denied.
        launchScreenCaptureConsent()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val startIntent = Intent(this, HostScreenService::class.java).apply {
                action = HostScreenService.ACTION_START
                putExtra(HostScreenService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(HostScreenService.EXTRA_RESULT_DATA, data)
                putExtra(HostScreenService.EXTRA_PORT, pendingHostPort)
            }
            ContextCompat.startForegroundService(this, startIntent)
        } else {
            Toast.makeText(this, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Ensure content avoids system bars on Android 15+ edge-to-edge enforcement.
        val contentRoot = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        bindViews()
        setupListeners()
        loadSavedControllerDefaults()
        refreshIpAddresses()
        updateAccessibilityUi()
        renderHostState(HostScreenService.currentState)
    }

    override fun onStart() {
        super.onStart()
        HostScreenService.addStateListener(hostStateListener)
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityUi()
        refreshIpAddresses()
    }

    override fun onStop() {
        HostScreenService.removeStateListener(hostStateListener)
        super.onStop()
    }

    private fun bindViews() {
        modeToggleGroup = findViewById(R.id.modeToggleGroup)
        hostPanel = findViewById(R.id.hostPanel)
        controllerPanel = findViewById(R.id.controllerPanel)

        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        btnOpenAccessibility = findViewById(R.id.btnOpenAccessibility)
        tvLocalIp = findViewById(R.id.tvLocalIp)
        tvTailscaleIp = findViewById(R.id.tvTailscaleIp)
        etHostPort = findViewById(R.id.etHostPort)
        btnRefreshIp = findViewById(R.id.btnRefreshIp)
        tvHostPin = findViewById(R.id.tvHostPin)
        btnRegeneratePin = findViewById(R.id.btnRegeneratePin)
        tvHostStatus = findViewById(R.id.tvHostStatus)
        btnStartHost = findViewById(R.id.btnStartHost)
        btnStopHost = findViewById(R.id.btnStopHost)

        etControllerIp = findViewById(R.id.etControllerIp)
        etControllerPort = findViewById(R.id.etControllerPort)
        etControllerPin = findViewById(R.id.etControllerPin)
        btnConnect = findViewById(R.id.btnConnect)
    }

    private fun setupListeners() {
        modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val showHost = checkedId == R.id.btnModeHost
            hostPanel.visibility = if (showHost) View.VISIBLE else View.GONE
            controllerPanel.visibility = if (showHost) View.GONE else View.VISIBLE
        }

        btnOpenAccessibility.setOnClickListener {
            openAccessibilitySettings()
        }

        btnRefreshIp.setOnClickListener {
            refreshIpAddresses()
        }

        btnStartHost.setOnClickListener {
            onStartHostClicked()
        }

        btnStopHost.setOnClickListener {
            val stopIntent = Intent(this, HostScreenService::class.java).apply {
                action = HostScreenService.ACTION_STOP
            }
            startService(stopIntent)
        }

        btnRegeneratePin.setOnClickListener {
            val regenIntent = Intent(this, HostScreenService::class.java).apply {
                action = HostScreenService.ACTION_REGENERATE_PIN
            }
            startService(regenIntent)
        }

        btnConnect.setOnClickListener {
            onConnectClicked()
        }
    }

    private fun onStartHostClicked() {
        val portText = etHostPort.text?.toString()?.trim().orEmpty()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1024..65535) {
            etHostPort.error = getString(R.string.error_invalid_port)
            return
        }
        etHostPort.error = null
        pendingHostPort = port

        if (!RemoteAccessibilityService.isServiceEnabled(this)) {
            AlertDialog.Builder(this)
                .setTitle("Accessibility Service Disabled")
                .setMessage(
                    "Without the Accessibility Service enabled, the controller can view your screen " +
                        "but cannot tap or swipe.\n\nOpen Accessibility Settings now?"
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    openAccessibilitySettings()
                }
                .setNeutralButton("Start View-Only") { _, _ ->
                    requestNotificationThenScreenCapture()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        requestNotificationThenScreenCapture()
    }

    private fun requestNotificationThenScreenCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        launchScreenCaptureConsent()
    }

    private fun launchScreenCaptureConsent() {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun onConnectClicked() {
        val hostIp = etControllerIp.text?.toString()?.trim().orEmpty()
        if (hostIp.isEmpty()) {
            etControllerIp.error = getString(R.string.error_empty_ip)
            return
        }
        etControllerIp.error = null

        val portText = etControllerPort.text?.toString()?.trim().orEmpty()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535) {
            etControllerPort.error = getString(R.string.error_invalid_controller_port)
            return
        }
        etControllerPort.error = null

        val pin = etControllerPin.text?.toString()?.trim().orEmpty()
        if (pin.length != 6 || !pin.all { it.isDigit() }) {
            etControllerPin.error = getString(R.string.error_invalid_pin)
            return
        }
        etControllerPin.error = null

        // Remember last IP & port locally (never persist the session PIN).
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_HOST_IP, hostIp)
            .putInt(KEY_LAST_HOST_PORT, port)
            .apply()

        val intent = Intent(this, ControllerActivity::class.java).apply {
            putExtra(ControllerActivity.EXTRA_HOST_IP, hostIp)
            putExtra(ControllerActivity.EXTRA_PORT, port)
            putExtra(ControllerActivity.EXTRA_PIN, pin)
        }
        startActivity(intent)
    }

    private fun loadSavedControllerDefaults() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedIp = prefs.getString(KEY_LAST_HOST_IP, "")
        val savedPort = prefs.getInt(KEY_LAST_HOST_PORT, HostScreenService.DEFAULT_PORT)
        if (!savedIp.isNullOrEmpty()) {
            etControllerIp.setText(savedIp)
        }
        etControllerPort.setText(savedPort.toString())
    }

    private fun refreshIpAddresses() {
        val addresses = NetworkUtils.getLocalAddresses()
        tvLocalIp.text = if (addresses.lanIps.isNotEmpty()) {
            addresses.lanIps.joinToString("\n")
        } else {
            getString(R.string.ip_unavailable)
        }
        tvTailscaleIp.text = if (addresses.tailscaleIps.isNotEmpty()) {
            addresses.tailscaleIps.joinToString("\n")
        } else {
            getString(R.string.ip_not_detected)
        }
    }

    private fun updateAccessibilityUi() {
        val enabled = RemoteAccessibilityService.isServiceEnabled(this)
        if (enabled) {
            tvAccessibilityStatus.text = getString(R.string.accessibility_enabled)
            tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.status_success))
            btnOpenAccessibility.text = getString(R.string.btn_manage_accessibility)
        } else {
            tvAccessibilityStatus.text = getString(R.string.accessibility_disabled)
            tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
            btnOpenAccessibility.text = getString(R.string.btn_enable_accessibility)
        }
    }

    private fun renderHostState(state: HostScreenService.HostState) {
        tvHostStatus.text = state.statusText
        if (state.isRunning) {
            tvHostPin.text = state.pin
            btnRegeneratePin.isEnabled = true
            btnStartHost.visibility = View.GONE
            btnStopHost.visibility = View.VISIBLE
            etHostPort.isEnabled = false
        } else {
            tvHostPin.text = getString(R.string.pin_placeholder)
            btnRegeneratePin.isEnabled = false
            btnStartHost.visibility = View.VISIBLE
            btnStopHost.visibility = View.GONE
            etHostPort.isEnabled = true
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open Accessibility Settings", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val PREFS_NAME = "lan_remote_prefs"
        private const val KEY_LAST_HOST_IP = "last_host_ip"
        private const val KEY_LAST_HOST_PORT = "last_host_port"
    }
}
