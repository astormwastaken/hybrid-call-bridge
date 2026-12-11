package com.bridge.client

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.bridge.shared.protocol.ControlMsg
import com.bridge.shared.transport.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ClientService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ClientService = this@ClientService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var transportClient: HybridTransportClient
    private lateinit var telecomBridge: TelecomBridge
    private lateinit var audioEngine: ClientAudioEngine

    val transportType: StateFlow<TransportType?>
        get() = transportClient.transportType

    private val _callState = MutableStateFlow("IDLE")
    val callState: StateFlow<String> = _callState.asStateFlow()

    private val _incomingNumber = MutableStateFlow<String?>(null)
    val incomingNumber: StateFlow<String?> = _incomingNumber.asStateFlow()

    private val _smsMessages = MutableStateFlow<List<ControlMsg.SmsReceived>>(emptyList())
    val smsMessages: StateFlow<List<ControlMsg.SmsReceived>> = _smsMessages.asStateFlow()

    private val _selectedDeviceAddress = MutableStateFlow<String?>(null)
    val selectedDeviceAddress: StateFlow<String?> = _selectedDeviceAddress.asStateFlow()

    private val _speakerphoneOn = MutableStateFlow(false)
    val speakerphoneOn: StateFlow<Boolean> = _speakerphoneOn.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat()

        telecomBridge = TelecomBridge(this).apply { registerApp() }
        audioEngine = ClientAudioEngine(this)
        transportClient = HybridTransportClient(
            context = this,
            onControlMessage = ::handleControlMessage,
            onAudioFrame = { pcm -> audioEngine.playAudioFrame(pcm) },
        )

        val savedAddress = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_SELECTED_BT_ADDRESS, null)
        if (savedAddress != null) {
            _selectedDeviceAddress.value = savedAddress
            transportClient.setBluetoothDeviceAddress(savedAddress)
        }

        transportClient.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        audioEngine.stop()
        transportClient.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun selectBluetoothDevice(address: String?) {
        _selectedDeviceAddress.value = address
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_BT_ADDRESS, address)
            .apply()
        transportClient.setBluetoothDeviceAddress(address)
        transportClient.triggerReconnect()
    }

    fun dial(number: String) {
        val trimmed = number.trim()
        if (trimmed.isEmpty()) return
        transportClient.sendControl(ControlMsg.CommandDial(trimmed))
        _incomingNumber.value = trimmed
        _callState.value = "DIALING"
        transportClient.setCallState("OFFHOOK")
        serviceScope.launch {
            telecomBridge.triggerOutgoingCall(
                number = trimmed,
                onDisconnect = ::handleTelecomDisconnect,
                onAudioRouteChanged = ::handleAudioRouteChanged,
            )
        }
    }

    fun answerCall() {
        transportClient.sendControl(ControlMsg.CommandAnswer())
        serviceScope.launch {
            telecomBridge.markCallActive()
        }
    }

    fun toggleSpeakerphone() {
        val next = !_speakerphoneOn.value
        _speakerphoneOn.value = next
        audioEngine.setSpeakerphone(next)
    }

    fun endCall() {
        val causeCode = if (_callState.value == "RINGING") {
            DisconnectCause.REJECTED
        } else {
            DisconnectCause.LOCAL
        }
        transportClient.sendControl(ControlMsg.CommandEnd())
        telecomBridge.endActiveCall(DisconnectCause(causeCode))
        audioEngine.stop()
        _speakerphoneOn.value = false
        _callState.value = "IDLE"
        _incomingNumber.value = null
        transportClient.setCallState("IDLE")
    }

    fun sendSms(recipient: String, body: String) {
        val cleanRecipient = recipient.trim()
        val cleanBody = body.trim()
        if (cleanRecipient.isEmpty() || cleanBody.isEmpty()) return
        transportClient.sendControl(ControlMsg.CommandSendSms(cleanRecipient, cleanBody))
    }

    @Suppress("DEPRECATION")
    private fun handleAudioRouteChanged(route: Int, bluetoothAddress: String?, isMuted: Boolean) {
        _speakerphoneOn.value = (route == CallAudioState.ROUTE_SPEAKER)
        audioEngine.setMuted(isMuted)
        audioEngine.applyTelecomAudioRoute(route, bluetoothAddress)
    }

    private fun handleTelecomDisconnect(isRemote: Boolean) {
        if (!isRemote) {
            transportClient.sendControl(ControlMsg.CommandEnd())
        }
        audioEngine.stop()
        _speakerphoneOn.value = false
        _callState.value = "IDLE"
        _incomingNumber.value = null
        transportClient.setCallState("IDLE")
    }

    private fun handleControlMessage(msg: ControlMsg) {
        when (msg) {
            is ControlMsg.IncomingCall -> {
                Log.i(TAG, "handleControlMessage: IncomingCall(number=${msg.number})")
                _incomingNumber.value = msg.number
                _callState.value = "RINGING"
                transportClient.setCallState("RINGING")
                serviceScope.launch {
                    telecomBridge.triggerIncomingCall(
                        number = msg.number,
                        name = msg.name,
                        onAnswer = {
                            transportClient.sendControl(ControlMsg.CommandAnswer())
                        },
                        onDisconnect = ::handleTelecomDisconnect,
                        onAudioRouteChanged = ::handleAudioRouteChanged,
                    )
                }
            }

            is ControlMsg.CallStateChanged -> {
                Log.i(TAG, "handleControlMessage: CallStateChanged(state=${msg.state})")
                val previousState = _callState.value
                _callState.value = msg.state
                transportClient.setCallState(msg.state)
                when (msg.state) {
                    "OFFHOOK" -> {
                        startForegroundCompat(includeMicrophone = true)
                        serviceScope.launch {
                            telecomBridge.markCallActive()
                        }
                        audioEngine.start { pcm -> transportClient.sendAudio(pcm) }
                    }

                    "IDLE" -> {
                        val causeCode = if (previousState == "RINGING") {
                            DisconnectCause.MISSED
                        } else {
                            DisconnectCause.REMOTE
                        }
                        audioEngine.stop()
                        _speakerphoneOn.value = false
                        _incomingNumber.value = null
                        telecomBridge.endActiveCall(DisconnectCause(causeCode))
                    }
                }
            }

            is ControlMsg.SmsReceived -> {
                _smsMessages.update { current -> listOf(msg) + current }
            }

            else -> Unit
        }
    }

    private fun startForegroundCompat(includeMicrophone: Boolean = true) {
        val notification = buildNotification()
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (includeMicrophone && hasMicPermission) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "Starting foreground without microphone type", e)
            }
        }

        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "Starting foreground with connectedDevice only", e)
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Hybrid Call Bridge")
            .setContentText("Client bridge service active")
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Call Bridge Service",
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "ClientService"
        private const val CHANNEL_ID = "hybrid_call_bridge_client"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "client_bridge_prefs"
        private const val KEY_SELECTED_BT_ADDRESS = "selected_bt_address"
    }
}
