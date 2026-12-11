package com.bridge.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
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

data class HostUiState(
    val isRunning: Boolean = false,
    val activeTransport: TransportType? = null,
    val useRootVoiceCallSource: Boolean = true,
    val callState: String = CallController.STATE_IDLE,
    val lastStatus: String = "Idle",
)

class HostService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var transportServer: HostTransportServer
    private lateinit var callController: CallController
    private lateinit var audioEngine: HostAudioEngine
    private lateinit var coordinator: HostBridgeCoordinator

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Starting host bridge..."))

        audioEngine = HostAudioEngine(this)

        callController = CallController(
            context = this,
            onIncomingCall = { incoming ->
                transportServer.sendControl(incoming)
                _uiState.update {
                    it.copy(lastStatus = "Incoming call: ${incoming.number.ifBlank { "Unknown" }}")
                }
            },
            onCallStateChanged = { stateMsg ->
                transportServer.sendControl(stateMsg)
                coordinator.onCallStateChanged(stateMsg.state)
                _uiState.update {
                    it.copy(
                        callState = stateMsg.state,
                        lastStatus = "Call state: ${stateMsg.state}",
                    )
                }
            },
        )

        coordinator = HostBridgeCoordinator(
            onStartAudio = { useRoot ->
                audioEngine.start(
                    useRoot,
                    onStatusChanged = { status -> _uiState.update { it.copy(lastStatus = status) } },
                    onCapturedFrame = { frame -> transportServer.sendAudio(frame) },
                )
            },
            onStopAudio = {
                audioEngine.stop()
            },
            onAnswerCall = { callController.answerCall() },
            onEndCall = { callController.endCall() },
            onDialNumber = { number -> callController.dialNumber(number) },
            onSendSms = { recipient, body -> SmsReceiver.sendSms(this, recipient, body) },
        ).apply {
            useRootVoiceCallSource = _uiState.value.useRootVoiceCallSource
        }

        transportServer = HostTransportServer(
            context = this,
            scope = serviceScope,
            onControlMessage = { msg ->
                coordinator.handleControlMessage(msg)
                _uiState.update { it.copy(lastStatus = "Control: ${msg::class.simpleName}") }
            },
            onAudioFrame = { frame ->
                audioEngine.enqueuePlaybackFrame(frame)
            },
            onTransportChanged = { transport ->
                _uiState.update { it.copy(activeTransport = transport) }
                updateNotification(transport)
            },
        )

        SmsReceiver.onSmsReceived = { smsMsg ->
            transportServer.sendControl(smsMsg)
            _uiState.update { it.copy(lastStatus = "SMS from ${smsMsg.sender}") }
        }

        transportServer.start()
        callController.start()
        _uiState.update { it.copy(isRunning = true, lastStatus = "Listening (Wi-Fi + BT)") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_AUDIO_SOURCE -> {
                val useRoot = intent.getBooleanExtra(EXTRA_USE_ROOT_VOICE_CALL, false)
                coordinator.useRootVoiceCallSource = useRoot
                _uiState.update { it.copy(useRootVoiceCallSource = useRoot) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        SmsReceiver.onSmsReceived = null
        callController.stop()
        audioEngine.stop()
        transportServer.stop()
        serviceScope.cancel()
        _uiState.update {
            it.copy(
                isRunning = false,
                activeTransport = null,
                callState = CallController.STATE_IDLE,
                lastStatus = "Stopped",
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Hybrid Call Bridge Host",
            NotificationManager.IMPORTANCE_LOW,
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("HybridCallBridge Host")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(transport: TransportType?) {
        val text = when (transport) {
            TransportType.WIFI_TCP -> "Connected via Wi-Fi TCP"
            TransportType.BLUETOOTH_RFCOMM -> "Connected via Bluetooth RFCOMM"
            null -> "Listening (Wi-Fi + BT)"
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "host_bridge_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.bridge.host.ACTION_START"
        const val ACTION_STOP = "com.bridge.host.ACTION_STOP"
        const val ACTION_SET_AUDIO_SOURCE = "com.bridge.host.ACTION_SET_AUDIO_SOURCE"
        const val EXTRA_USE_ROOT_VOICE_CALL = "extra_use_root_voice_call"

        private val _uiState = MutableStateFlow(HostUiState())
        val uiState: StateFlow<HostUiState> = _uiState.asStateFlow()

        fun setUseRootVoiceCallSource(context: Context, useRoot: Boolean) {
            _uiState.update { it.copy(useRootVoiceCallSource = useRoot) }
            if (_uiState.value.isRunning) {
                val intent = Intent(context, HostService::class.java).apply {
                    action = ACTION_SET_AUDIO_SOURCE
                    putExtra(EXTRA_USE_ROOT_VOICE_CALL, useRoot)
                }
                context.startService(intent)
            }
        }
    }
}
