package com.bridge.host

import com.bridge.shared.protocol.ControlMsg

/**
 * Pure-Kotlin coordinator for host call/audio lifecycle and control-message dispatch.
 * Kept free of Android framework dependencies so it can be unit-tested on the JVM.
 */
class HostBridgeCoordinator(
    private val onStartAudio: (useRootVoiceCallSource: Boolean) -> Unit,
    private val onStopAudio: () -> Unit,
    private val onAnswerCall: () -> Unit,
    private val onEndCall: () -> Unit,
    private val onDialNumber: (String) -> Unit,
    private val onSendSms: (recipient: String, body: String) -> Unit,
) {
    @Volatile
    var useRootVoiceCallSource: Boolean = false

    @Volatile
    var currentCallState: String = CallController.STATE_IDLE
        private set

    fun onCallStateChanged(state: String) {
        currentCallState = state
        when (state) {
            CallController.STATE_OFFHOOK -> onStartAudio(useRootVoiceCallSource)
            CallController.STATE_IDLE -> onStopAudio()
        }
    }

    fun handleControlMessage(msg: ControlMsg) {
        when (msg) {
            is ControlMsg.CommandAnswer -> onAnswerCall()
            is ControlMsg.CommandEnd -> onEndCall()
            is ControlMsg.CommandDial -> onDialNumber(msg.number)
            is ControlMsg.CommandSendSms -> onSendSms(msg.recipient, msg.body)
            is ControlMsg.Heartbeat,
            is ControlMsg.IncomingCall,
            is ControlMsg.CallStateChanged,
            is ControlMsg.SmsReceived -> Unit
        }
    }
}
