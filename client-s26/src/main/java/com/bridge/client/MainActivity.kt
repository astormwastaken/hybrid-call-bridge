package com.bridge.client

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.bridge.client.ui.MainScreen
import com.bridge.client.ui.PairedBluetoothDevice
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private var serviceState by mutableStateOf<ClientService?>(null)
    private var pairedDevicesState by mutableStateOf<List<PairedBluetoothDevice>>(emptyList())
    private var hasBtPermissionState by mutableStateOf(false)
    private var isBound = false

    private val emptyTransportFlow = MutableStateFlow(null)
    private val emptyCallStateFlow = MutableStateFlow("IDLE")
    private val emptyIncomingFlow = MutableStateFlow<String?>(null)
    private val emptySpeakerphoneFlow = MutableStateFlow(false)
    private val emptySmsFlow = MutableStateFlow(emptyList<com.bridge.shared.protocol.ControlMsg.SmsReceived>())
    private val emptySelectedDeviceFlow = MutableStateFlow<String?>(null)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? ClientService.LocalBinder ?: return
            serviceState = localBinder.getService()
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceState = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshBluetoothDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRequiredPermissions()
        refreshBluetoothDevices()

        val serviceIntent = Intent(this, ClientService::class.java)
        startForegroundService(serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        setContent {
            MaterialTheme {
                val service = serviceState
                val transportType by (service?.transportType ?: emptyTransportFlow).collectAsState()
                val callState by (service?.callState ?: emptyCallStateFlow).collectAsState()
                val incomingNumber by (service?.incomingNumber ?: emptyIncomingFlow).collectAsState()
                val speakerphoneOn by (service?.speakerphoneOn ?: emptySpeakerphoneFlow).collectAsState()
                val smsMessages by (service?.smsMessages ?: emptySmsFlow).collectAsState()
                val selectedDeviceAddress by (service?.selectedDeviceAddress ?: emptySelectedDeviceFlow)
                    .collectAsState()

                MainScreen(
                    transportType = transportType,
                    callState = callState,
                    incomingNumber = incomingNumber,
                    speakerphoneOn = speakerphoneOn,
                    smsMessages = smsMessages,
                    pairedDevices = pairedDevicesState,
                    selectedDeviceAddress = selectedDeviceAddress,
                    hasBluetoothPermission = hasBtPermissionState,
                    onSelectDevice = { address -> service?.selectBluetoothDevice(address) },
                    onRefreshDevices = { refreshBluetoothDevices() },
                    onDial = { number -> service?.dial(number) },
                    onAnswerCall = { service?.answerCall() },
                    onEndCall = { service?.endCall() },
                    onToggleSpeakerphone = { service?.toggleSpeakerphone() },
                    onSendSms = { recipient, body -> service?.sendSms(recipient, body) },
                )
            }
        }
    }

    override fun onDestroy() {
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onDestroy()
    }

    private fun requestRequiredPermissions() {
        val permissions = arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.CALL_PHONE,
        )
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBluetoothDevices() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
        hasBtPermissionState = granted
        if (!granted) {
            pairedDevicesState = emptyList()
            return
        }
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        pairedDevicesState = adapter?.bondedDevices
            ?.map { device ->
                PairedBluetoothDevice(
                    name = device.name ?: "Unknown Device",
                    address = device.address,
                )
            }
            ?.sortedBy { it.name }
            ?: emptyList()
    }
}
