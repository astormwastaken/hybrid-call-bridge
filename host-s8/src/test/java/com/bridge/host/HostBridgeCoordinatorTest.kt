package com.bridge.host

import com.bridge.shared.protocol.ControlMsg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostBridgeCoordinatorTest {

    @Test
    fun callStateLifecycleStartsAudioOnOffhookAndStopsOnIdle() {
        val events = mutableListOf<String>()
        val coordinator = HostBridgeCoordinator(
            onStartAudio = { useRoot -> events.add("start:$useRoot") },
            onStopAudio = { events.add("stop") },
            onAnswerCall = {},
            onEndCall = {},
            onDialNumber = {},
            onSendSms = { _, _ -> },
        )

        coordinator.useRootVoiceCallSource = true
        coordinator.onCallStateChanged(CallController.STATE_RINGING)
        assertEquals(emptyList<String>(), events)
        assertEquals(CallController.STATE_RINGING, coordinator.currentCallState)

        coordinator.onCallStateChanged(CallController.STATE_OFFHOOK)
        assertEquals(listOf("start:true"), events)
        assertEquals(CallController.STATE_OFFHOOK, coordinator.currentCallState)

        coordinator.onCallStateChanged(CallController.STATE_IDLE)
        assertEquals(listOf("start:true", "stop"), events)
        assertEquals(CallController.STATE_IDLE, coordinator.currentCallState)
    }

    @Test
    fun controlMessagesDispatchToExpectedHandlers() {
        var answered = 0
        var ended = 0
        var dialed: String? = null
        var smsSent: Pair<String, String>? = null

        val coordinator = HostBridgeCoordinator(
            onStartAudio = {},
            onStopAudio = {},
            onAnswerCall = { answered++ },
            onEndCall = { ended++ },
            onDialNumber = { dialed = it },
            onSendSms = { recipient, body -> smsSent = recipient to body },
        )

        coordinator.handleControlMessage(ControlMsg.Heartbeat(1234L))
        assertEquals(0, answered)
        assertEquals(0, ended)
        assertNull(dialed)
        assertNull(smsSent)

        coordinator.handleControlMessage(ControlMsg.CommandAnswer())
        coordinator.handleControlMessage(ControlMsg.CommandEnd())
        coordinator.handleControlMessage(ControlMsg.CommandDial("+15551234567"))
        coordinator.handleControlMessage(ControlMsg.CommandSendSms("+15557654321", "Hello!"))

        assertEquals(1, answered)
        assertEquals(1, ended)
        assertEquals("+15551234567", dialed)
        assertEquals("+15557654321" to "Hello!", smsSent)
    }
}
