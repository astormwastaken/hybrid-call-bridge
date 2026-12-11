package com.bridge.host

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.bridge.shared.protocol.ControlMsg

class CallController(
    private val context: Context,
    private val onIncomingCall: (ControlMsg.IncomingCall) -> Unit,
    private val onCallStateChanged: (ControlMsg.CallStateChanged) -> Unit,
) {
    private val telephonyManager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val telecomManager =
        context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

    private var isListening = false

    @Suppress("DEPRECATION")
    private val phoneStateListener = object : PhoneStateListener() {
        @Deprecated("Deprecated in Java")
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            val stateName = when (state) {
                TelephonyManager.CALL_STATE_RINGING -> {
                    Log.i(TAG, "Incoming call ringing, number=${phoneNumber?.ifBlank { "<empty>" } ?: "<null>"}")
                    val number = phoneNumber?.takeIf { it.isNotBlank() } ?: "Unknown"
                    onIncomingCall(ControlMsg.IncomingCall(number = number, name = null))
                    STATE_RINGING
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> STATE_OFFHOOK
                else -> STATE_IDLE
            }
            Log.i(TAG, "Call state changed: $stateName")
            onCallStateChanged(ControlMsg.CallStateChanged(state = stateName))
        }
    }

    @Suppress("DEPRECATION")
    fun start() {
        if (isListening) return
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            Log.w(TAG, "READ_PHONE_STATE permission not granted")
            return
        }
        telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
        isListening = true
    }

    @Suppress("DEPRECATION")
    fun stop() {
        if (!isListening) return
        telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
        isListening = false
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun answerCall() {
        if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
            Log.w(TAG, "ANSWER_PHONE_CALLS permission not granted")
            return
        }
        runCatching {
            telecomManager?.acceptRingingCall()
        }.onFailure {
            Log.e(TAG, "Failed to accept ringing call: ${it.message}")
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun endCall() {
        if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
            Log.w(TAG, "ANSWER_PHONE_CALLS permission not granted")
            return
        }
        runCatching {
            telecomManager?.endCall()
        }.onFailure {
            Log.e(TAG, "Failed to end call: ${it.message}")
        }
    }

    fun dialNumber(number: String) {
        if (number.isBlank()) return
        if (!hasPermission(Manifest.permission.CALL_PHONE)) {
            Log.w(TAG, "CALL_PHONE permission not granted")
            return
        }
        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$number")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            Log.e(TAG, "Failed to dial $number: ${it.message}")
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "CallController"
        const val STATE_IDLE = "IDLE"
        const val STATE_RINGING = "RINGING"
        const val STATE_OFFHOOK = "OFFHOOK"
    }
}
