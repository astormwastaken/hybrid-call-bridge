package com.bridge.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.util.Log
import com.bridge.shared.protocol.ControlMsg

class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        val smsMsg = combineMessages(messages) ?: return
        Log.i(TAG, "SMS received from ${smsMsg.sender} (${smsMsg.body.length} chars)")
        onSmsReceived?.invoke(smsMsg)
    }

    companion object {
        private const val TAG = "SmsReceiver"

        @Volatile
        var onSmsReceived: ((ControlMsg.SmsReceived) -> Unit)? = null

        fun combineMessages(messages: Array<SmsMessage>?): ControlMsg.SmsReceived? {
            if (messages.isNullOrEmpty()) return null
            val first = messages[0]
            val sender = first.displayOriginatingAddress ?: first.originatingAddress ?: ""
            val body = buildString {
                for (part in messages) {
                    append(part.messageBody ?: "")
                }
            }
            val timestamp = first.timestampMillis
            return ControlMsg.SmsReceived(
                sender = sender,
                body = body,
                timestamp = timestamp,
            )
        }

        @Suppress("DEPRECATION")
        fun sendSms(context: Context, recipient: String, body: String) {
            if (recipient.isBlank()) {
                Log.w(TAG, "Ignoring sendSms with blank recipient")
                return
            }
            val smsManager = SmsManager.getDefault()
            val parts = smsManager.divideMessage(body)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(recipient, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(recipient, null, body, null, null)
            }
            Log.i(TAG, "Sent SMS to $recipient (${parts.size} part(s))")
        }
    }
}
