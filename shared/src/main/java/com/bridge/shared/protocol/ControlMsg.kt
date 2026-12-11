package com.bridge.shared.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
sealed class ControlMsg {
    @Serializable
    data class IncomingCall(val number: String, val name: String?) : ControlMsg()

    @Serializable
    data class CallStateChanged(val state: String) : ControlMsg()

    @Serializable
    data class CommandAnswer(val dummy: Boolean = true) : ControlMsg()

    @Serializable
    data class CommandEnd(val dummy: Boolean = true) : ControlMsg()

    @Serializable
    data class CommandDial(val number: String) : ControlMsg()

    @Serializable
    data class SmsReceived(val sender: String, val body: String, val timestamp: Long) : ControlMsg()

    @Serializable
    data class CommandSendSms(val recipient: String, val body: String) : ControlMsg()

    @Serializable
    data class Heartbeat(val ts: Long) : ControlMsg()

    companion object {
        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun encodeToString(msg: ControlMsg): String = json.encodeToString(serializer(), msg)

        fun decodeFromString(raw: String): ControlMsg = json.decodeFromString(serializer(), raw)
    }
}
