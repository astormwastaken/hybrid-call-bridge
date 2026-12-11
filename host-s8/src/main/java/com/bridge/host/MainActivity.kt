package com.bridge.host

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.bridge.shared.transport.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var serviceStatusText: TextView
    private lateinit var transportStatusText: TextView
    private lateinit var callStateText: TextView
    private lateinit var lastEventText: TextView
    private lateinit var permissionStatusText: TextView
    private lateinit var rootAudioSwitch: SwitchCompat
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var uiCollectJob: Job? = null

    private val requiredPermissions = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECORD_AUDIO,
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        updatePermissionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val gap = (12 * dp).toInt()

        serviceStatusText = TextView(this).apply { textSize = 16f }
        transportStatusText = TextView(this).apply { textSize = 18f }
        callStateText = TextView(this).apply { textSize = 15f }
        lastEventText = TextView(this).apply { textSize = 14f }
        permissionStatusText = TextView(this).apply { textSize = 14f }

        rootAudioSwitch = SwitchCompat(this).apply {
            text = "Use Root VOICE_CALL (root only; auto-falls back if unrooted)"
            setOnCheckedChangeListener { _, isChecked ->
                HostService.setUseRootVoiceCallSource(this@MainActivity, isChecked)
            }
        }

        val startButton = Button(this).apply {
            text = "Start Host Service"
            setOnClickListener { startHostService() }
        }

        val stopButton = Button(this).apply {
            text = "Stop Host Service"
            setOnClickListener { stopHostService() }
        }

        val permissionsButton = Button(this).apply {
            text = "Grant Runtime Permissions"
            setOnClickListener { requestMissingPermissions() }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(this@MainActivity).apply {
                text = "S8+ Hybrid Call/SMS Host"
                textSize = 22f
            })
            addView(serviceStatusText, lp(gap))
            addView(transportStatusText, lp(gap))
            addView(callStateText, lp(gap))
            addView(lastEventText, lp(gap))
            addView(permissionStatusText, lp(gap))
            addView(rootAudioSwitch, lp(gap))
            addView(startButton, lp(gap))
            addView(stopButton, lp(gap))
            addView(permissionsButton, lp(gap))
        }

        setContentView(ScrollView(this).apply { addView(container) })

        updatePermissionStatus()
        requestMissingPermissions()
    }

    override fun onStart() {
        super.onStart()
        uiCollectJob = uiScope.launch {
            HostService.uiState.collect { state ->
                serviceStatusText.text =
                    "Service: ${if (state.isRunning) "Running" else "Stopped"}"
                transportStatusText.text = when (state.activeTransport) {
                    TransportType.WIFI_TCP -> "Transport: Wi-Fi TCP"
                    TransportType.BLUETOOTH_RFCOMM -> "Transport: Bluetooth RFCOMM"
                    null -> "Transport: Disconnected"
                }
                callStateText.text = "Call State: ${state.callState}"
                lastEventText.text = "Last Event: ${state.lastStatus}"
                if (rootAudioSwitch.isChecked != state.useRootVoiceCallSource) {
                    rootAudioSwitch.isChecked = state.useRootVoiceCallSource
                }
            }
        }
    }

    override fun onStop() {
        uiCollectJob?.cancel()
        uiCollectJob = null
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun lp(topMargin: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
        this.topMargin = topMargin
    }

    private fun startHostService() {
        val intent = Intent(this, HostService::class.java).apply {
            action = HostService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopHostService() {
        val intent = Intent(this, HostService::class.java).apply {
            action = HostService.ACTION_STOP
        }
        startService(intent)
    }

    private fun requestMissingPermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun updatePermissionStatus() {
        val missingCount = requiredPermissions.count {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        permissionStatusText.text = if (missingCount == 0) {
            "Permissions: All granted"
        } else {
            "Permissions: $missingCount missing"
        }
    }
}
