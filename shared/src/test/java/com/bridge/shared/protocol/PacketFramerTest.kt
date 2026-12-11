package com.bridge.shared.protocol

import com.bridge.shared.audio.AudioConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class PacketFramerTest {

    @Test
    fun roundTripsAllControlMsgVariants() {
        val messages = listOf(
            ControlMsg.IncomingCall(number = "+15551234567", name = "Alice"),
            ControlMsg.IncomingCall(number = "+15550000000", name = null),
            ControlMsg.CallStateChanged(state = "RINGING"),
            ControlMsg.CommandAnswer(),
            ControlMsg.CommandEnd(),
            ControlMsg.CommandDial(number = "+15559876543"),
            ControlMsg.SmsReceived(sender = "+15551112222", body = "Hello bridge", timestamp = 1700000000000L),
            ControlMsg.CommandSendSms(recipient = "+15551112222", body = "Reply from S26"),
            ControlMsg.Heartbeat(ts = 1700000001234L),
        )

        val pipeIn = PipedInputStream(65536)
        val pipeOut = PipedOutputStream(pipeIn)
        val framer = PacketFramer(pipeIn, pipeOut)

        for (msg in messages) {
            val encoded = ControlMsg.encodeToString(msg).toByteArray(Charsets.UTF_8)
            framer.writePacket(PacketType.CONTROL_JSON, encoded)

            val (type, payload) = framer.readPacket()
            assertEquals(PacketType.CONTROL_JSON, type)
            val decoded = ControlMsg.decodeFromString(payload.toString(Charsets.UTF_8))
            assertEquals(msg, decoded)
        }
    }

    @Test
    fun roundTripsAudioPcmFrame() {
        val pcmFrame = ByteArray(AudioConfig.FRAME_SIZE_BYTES) { index -> (index and 0xFF).toByte() }
        val pipeIn = PipedInputStream(4096)
        val pipeOut = PipedOutputStream(pipeIn)
        val framer = PacketFramer(pipeIn, pipeOut)

        framer.writePacket(PacketType.AUDIO_PCM, pcmFrame)

        val (type, payload) = framer.readPacket()
        assertEquals(PacketType.AUDIO_PCM, type)
        assertEquals(AudioConfig.FRAME_SIZE_BYTES, payload.size)
        assertArrayEquals(pcmFrame, payload)
    }

    @Test
    fun rejectsNegativeAndOversizedPacketLengths() {
        for (badLength in listOf(-1, PacketFramer.MAX_PAYLOAD_BYTES + 1)) {
            val bytes = ByteArrayOutputStream().apply {
                DataOutputStream(this).use { out ->
                    out.writeByte(PacketType.CONTROL_JSON.toInt())
                    out.writeInt(badLength)
                }
            }.toByteArray()

            val framer = PacketFramer(
                DataInputStream(ByteArrayInputStream(bytes)),
                DataOutputStream(ByteArrayOutputStream()),
            )
            assertThrows(IllegalArgumentException::class.java) {
                framer.readPacket()
            }
        }
    }
}
