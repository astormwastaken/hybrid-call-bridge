package com.bridge.client

import android.content.Context
import android.net.Uri
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

class TelecomBridge(context: Context) {
    private val appContext = context.applicationContext
    private val callsManager = CallsManager(appContext)

    @Volatile
    private var registered = false

    @Volatile
    private var activeDisconnectSignal: CompletableDeferred<DisconnectCause>? = null

    @Volatile
    private var activeScope: CallControlScope? = null

    @Volatile
    private var activeDirection: Int = CallAttributesCompat.DIRECTION_INCOMING

    @Volatile
    private var isAnsweredOrActive: Boolean = false

    @Volatile
    private var remoteDisconnectRequested: Boolean = false

    fun registerApp() {
        if (registered) return
        BridgeConnectionService.registerPhoneAccount(appContext)
        runCatching {
            callsManager.registerAppWithTelecom(CallsManager.CAPABILITY_SUPPORTS_CALL_STREAMING)
            registered = true
        }.onFailure {
            Log.e(TAG, "Failed to register app with Telecom", it)
        }
    }

    suspend fun triggerIncomingCall(
        number: String,
        name: String? = null,
        onAnswer: () -> Unit,
        onDisconnect: (isRemote: Boolean) -> Unit,
        onAudioRouteChanged: (route: Int, bluetoothAddress: String?, isMuted: Boolean) -> Unit = { _, _, _ -> },
        onActiveSession: (CallControlScope) -> Unit = {},
    ) {
        registerApp()
        BridgeConnectionService.callbacks = object : BridgeConnectionService.BridgeConnectionCallbacks {
            override fun onAnswer() {
                isAnsweredOrActive = true
                onAnswer()
            }

            override fun onDisconnect(isRemote: Boolean) {
                isAnsweredOrActive = false
                onDisconnect(isRemote)
            }

            override fun onAudioRouteChanged(route: Int, bluetoothAddress: String?, isMuted: Boolean) {
                onAudioRouteChanged(route, bluetoothAddress, isMuted)
            }
        }
        // Try native CallProvider ConnectionService directly first (gives native One UI call screen & Call Logs).
        // Telecom itself validates whether the PhoneAccount is enabled and throws SecurityException if not.
        BridgeConnectionService.isPhoneAccountEnabled(appContext)
        if (BridgeConnectionService.addIncomingCall(appContext, number, name)) {
            Log.i(TAG, "triggerIncomingCall: using BridgeConnectionService (Native One UI)")
            return
        }

        Log.w(TAG, "triggerIncomingCall: BridgeConnectionService unavailable; falling back to Core Telecom")

        val displayName = name?.takeIf { it.isNotBlank() } ?: number
        val attributes = CallAttributesCompat(
            displayName = displayName,
            address = Uri.parse("tel:$number"),
            direction = CallAttributesCompat.DIRECTION_INCOMING,
            callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE or
                CallAttributesCompat.SUPPORTS_STREAM,
        )
        startCallSession(
            attributes = attributes,
            direction = CallAttributesCompat.DIRECTION_INCOMING,
            onAnswer = onAnswer,
            onDisconnect = onDisconnect,
            onActiveSession = onActiveSession,
        )
    }

    suspend fun triggerOutgoingCall(
        number: String,
        onDisconnect: (isRemote: Boolean) -> Unit,
        onAudioRouteChanged: (route: Int, bluetoothAddress: String?, isMuted: Boolean) -> Unit = { _, _, _ -> },
        onActiveSession: (CallControlScope) -> Unit = {},
    ) {
        registerApp()
        BridgeConnectionService.callbacks = object : BridgeConnectionService.BridgeConnectionCallbacks {
            override fun onAnswer() {}

            override fun onDisconnect(isRemote: Boolean) {
                isAnsweredOrActive = false
                onDisconnect(isRemote)
            }

            override fun onAudioRouteChanged(route: Int, bluetoothAddress: String?, isMuted: Boolean) {
                onAudioRouteChanged(route, bluetoothAddress, isMuted)
            }
        }
        if (BridgeConnectionService.placeOutgoingCall(appContext, number)) {
            Log.i(TAG, "triggerOutgoingCall: using BridgeConnectionService (Native One UI)")
            return
        }

        Log.w(TAG, "triggerOutgoingCall: BridgeConnectionService unavailable; falling back to Core Telecom")

        val attributes = CallAttributesCompat(
            displayName = number,
            address = Uri.parse("tel:$number"),
            direction = CallAttributesCompat.DIRECTION_OUTGOING,
            callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            callCapabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE or
                CallAttributesCompat.SUPPORTS_STREAM,
        )
        startCallSession(
            attributes = attributes,
            direction = CallAttributesCompat.DIRECTION_OUTGOING,
            onAnswer = {},
            onDisconnect = onDisconnect,
            onActiveSession = onActiveSession,
        )
    }

    suspend fun markCallActive() {
        if (BridgeConnectionService.hasActiveConnection()) {
            BridgeConnectionService.markActive()
        }
        val scope = activeScope ?: return
        if (activeDirection == CallAttributesCompat.DIRECTION_INCOMING && !isAnsweredOrActive) {
            runCatching { scope.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }
        } else {
            runCatching { scope.setActive() }
        }
        isAnsweredOrActive = true
    }

    fun endActiveCall(cause: DisconnectCause = DisconnectCause(DisconnectCause.REMOTE)) {
        val isRemoteCause = cause.code == DisconnectCause.REMOTE || cause.code == DisconnectCause.MISSED
        if (BridgeConnectionService.hasActiveConnection()) {
            if (isRemoteCause) {
                BridgeConnectionService.disconnectRemote(cause.code)
            } else {
                BridgeConnectionService.disconnectLocal(cause.code)
            }
        }
        remoteDisconnectRequested = isRemoteCause
        activeDisconnectSignal?.complete(cause)
        activeDisconnectSignal = null
    }

    private suspend fun startCallSession(
        attributes: CallAttributesCompat,
        direction: Int,
        onAnswer: () -> Unit,
        onDisconnect: (isRemote: Boolean) -> Unit,
        onActiveSession: (CallControlScope) -> Unit,
    ) {
        registerApp()

        activeDirection = direction
        isAnsweredOrActive = false
        remoteDisconnectRequested = false
        val disconnectSignal = CompletableDeferred<DisconnectCause>()
        activeDisconnectSignal = disconnectSignal

        try {
            callsManager.addCall(
                callAttributes = attributes,
                onAnswer = { _: Int ->
                    isAnsweredOrActive = true
                    onAnswer()
                },
                onDisconnect = { _: DisconnectCause ->
                    val isRemote = remoteDisconnectRequested
                    clearActiveCallState()
                    onDisconnect(isRemote)
                },
                onSetActive = {
                    isAnsweredOrActive = true
                },
                onSetInactive = {},
            ) {
                activeScope = this
                onActiveSession(this)
                launch {
                    val cause = disconnectSignal.await()
                    runCatching { disconnect(cause) }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in Telecom addCall", e)
            val isRemote = remoteDisconnectRequested
            clearActiveCallState()
            onDisconnect(isRemote)
        }
    }

    private fun clearActiveCallState() {
        activeDisconnectSignal = null
        activeScope = null
        activeDirection = CallAttributesCompat.DIRECTION_INCOMING
        isAnsweredOrActive = false
        remoteDisconnectRequested = false
    }

    companion object {
        private const val TAG = "TelecomBridge"
    }
}
