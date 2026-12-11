package com.bridge.client

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log

class BridgeConnectionService : ConnectionService() {

    interface BridgeConnectionCallbacks {
        fun onAnswer()
        fun onDisconnect(isRemote: Boolean)
        fun onAudioRouteChanged(route: Int, bluetoothAddress: String?, isMuted: Boolean) {}
    }

    inner class BridgeConnection : Connection() {
        @Volatile
        var remoteDisconnect: Boolean = false

        init {
            audioModeIsVoip = true
            connectionCapabilities = CAPABILITY_HOLD or CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE
        }

        override fun onAnswer() {
            Log.i(TAG, "onAnswer")
            setActive()
            callbacks?.onAnswer()
        }

        override fun onReject() {
            Log.i(TAG, "onReject")
            finishConnection(DisconnectCause.REJECTED, isRemote = false)
        }

        override fun onDisconnect() {
            Log.i(TAG, "onDisconnect(state=$state, remoteDisconnect=$remoteDisconnect)")
            val causeCode = when {
                remoteDisconnect && state == STATE_RINGING -> DisconnectCause.MISSED
                remoteDisconnect -> DisconnectCause.REMOTE
                state == STATE_RINGING -> DisconnectCause.REJECTED
                else -> DisconnectCause.LOCAL
            }
            finishConnection(causeCode, isRemote = remoteDisconnect)
        }

        override fun onAbort() {
            finishConnection(DisconnectCause.CANCELED, isRemote = remoteDisconnect)
        }

        override fun onHold() {
            setOnHold()
        }

        override fun onUnhold() {
            setActive()
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun onCallAudioStateChanged(state: CallAudioState?) {
            if (state == null) return
            val btAddress = state.activeBluetoothDevice?.address
            Log.d(TAG, "onCallAudioStateChanged: route=${state.route}, bt=$btAddress, isMuted=${state.isMuted}")
            callbacks?.onAudioRouteChanged(
                route = state.route,
                bluetoothAddress = btAddress,
                isMuted = state.isMuted,
            )
        }

        private fun finishConnection(causeCode: Int, isRemote: Boolean) {
            setDisconnected(DisconnectCause(causeCode))
            destroy()
            if (activeConnection === this) {
                activeConnection = null
            }
            callbacks?.onDisconnect(isRemote)
        }
    }

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        val extras = request?.extras
        val rawNumber = extras?.getString(EXTRA_CALLER_NUMBER)
            ?: request?.address?.schemeSpecificPart
            ?: ""
        val number = rawNumber.ifBlank { "0000000000" }
        val name = extras?.getString(EXTRA_CALLER_NAME)
        val displayName = (name?.takeIf { it.isNotBlank() } ?: rawNumber).ifBlank { "Unknown Caller" }
        Log.i(TAG, "onCreateIncomingConnection: number=$number, displayName=$displayName")

        return BridgeConnection().apply {
            setAddress(Uri.parse("tel:$number"), TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(displayName, TelecomManager.PRESENTATION_ALLOWED)
            setRinging()
            activeConnection = this
        }
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        Log.e(TAG, "onCreateIncomingConnectionFailed: $request")
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        val address = request?.address
        val number = address?.schemeSpecificPart.orEmpty().ifBlank { "0000000000" }
        Log.i(TAG, "onCreateOutgoingConnection: number=$number")
        return BridgeConnection().apply {
            setAddress(address ?: Uri.parse("tel:$number"), TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(number, TelecomManager.PRESENTATION_ALLOWED)
            setDialing()
            activeConnection = this
        }
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        Log.e(TAG, "onCreateOutgoingConnectionFailed: $request")
    }

    companion object {
        const val ACCOUNT_ID = "s8_bridge_provider"
        const val EXTRA_CALLER_NUMBER = "extra_caller_number"
        const val EXTRA_CALLER_NAME = "extra_caller_name"
        private const val TAG = "BridgeConnectionService"

        @Volatile
        var callbacks: BridgeConnectionCallbacks? = null

        @Volatile
        private var activeConnection: BridgeConnection? = null

        fun phoneAccountHandle(context: Context): PhoneAccountHandle {
            return PhoneAccountHandle(
                ComponentName(context, BridgeConnectionService::class.java),
                ACCOUNT_ID,
            )
        }

        fun registerPhoneAccount(context: Context) {
            runCatching {
                val telecomManager = context.getSystemService(TelecomManager::class.java) ?: return
                val handle = phoneAccountHandle(context)
                val account = PhoneAccount.builder(handle, "S8+ Call Bridge")
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                    .addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
                    .build()
                telecomManager.registerPhoneAccount(account)
            }.onFailure {
                Log.w(TAG, "Failed to register PhoneAccount", it)
            }
        }

        fun isPhoneAccountEnabled(context: Context): Boolean {
            val enabled = runCatching {
                val telecomManager = context.getSystemService(TelecomManager::class.java)
                val account = telecomManager?.getPhoneAccount(phoneAccountHandle(context))
                if (account == null) {
                    Log.w(TAG, "getPhoneAccount returned null for $ACCOUNT_ID")
                }
                account?.isEnabled == true
            }.onFailure {
                Log.w(TAG, "getPhoneAccount failed", it)
            }.getOrDefault(false)
            Log.i(TAG, "isPhoneAccountEnabled=$enabled")
            return enabled
        }

        fun hasActiveConnection(): Boolean = activeConnection != null

        fun addIncomingCall(context: Context, number: String, name: String?): Boolean {
            val sanitizedNumber = number.ifBlank { "0000000000" }
            val displayName = name?.takeIf { it.isNotBlank() } ?: number.ifBlank { "Unknown Caller" }
            return try {
                val telecomManager = context.getSystemService(TelecomManager::class.java) ?: return false
                val handle = phoneAccountHandle(context)
                val extras = Bundle().apply {
                    putString(EXTRA_CALLER_NUMBER, sanitizedNumber)
                    putString(EXTRA_CALLER_NAME, displayName)
                    putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.parse("tel:$sanitizedNumber"))
                }
                Log.i(TAG, "addNewIncomingCall(number=$sanitizedNumber, displayName=$displayName)")
                telecomManager.addNewIncomingCall(handle, extras)
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "SecurityException adding incoming call (PhoneAccount disabled or permission denied)", e)
                false
            } catch (e: Exception) {
                Log.w(TAG, "Failed to add incoming call", e)
                false
            }
        }

        @SuppressLint("MissingPermission")
        fun placeOutgoingCall(context: Context, number: String): Boolean {
            val sanitizedNumber = number.trim()
            if (sanitizedNumber.isEmpty()) return false
            return try {
                val telecomManager = context.getSystemService(TelecomManager::class.java) ?: return false
                val handle = phoneAccountHandle(context)
                val extras = Bundle().apply {
                    putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                }
                Log.i(TAG, "placeCall(number=$sanitizedNumber)")
                telecomManager.placeCall(Uri.parse("tel:$sanitizedNumber"), extras)
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "SecurityException placing outgoing call (CALL_PHONE missing or PhoneAccount disabled)", e)
                false
            } catch (e: Exception) {
                Log.w(TAG, "Failed to place outgoing call", e)
                false
            }
        }

        fun markActive() {
            activeConnection?.setActive()
        }

        fun disconnectRemote(causeCode: Int = DisconnectCause.REMOTE) {
            disconnectActive(isRemote = true, requestedCauseCode = causeCode)
        }

        fun disconnectLocal(causeCode: Int = DisconnectCause.LOCAL) {
            disconnectActive(isRemote = false, requestedCauseCode = causeCode)
        }

        private fun disconnectActive(isRemote: Boolean, requestedCauseCode: Int) {
            val connection = activeConnection ?: return
            val finalCause = when {
                isRemote && connection.state == Connection.STATE_RINGING -> DisconnectCause.MISSED
                !isRemote && connection.state == Connection.STATE_RINGING -> DisconnectCause.REJECTED
                else -> requestedCauseCode
            }
            Log.i(TAG, "disconnectActive(isRemote=$isRemote, state=${connection.state}, cause=$finalCause)")
            connection.remoteDisconnect = isRemote
            connection.setDisconnected(DisconnectCause(finalCause))
            connection.destroy()
            activeConnection = null
            callbacks?.onDisconnect(isRemote)
        }
    }
}
