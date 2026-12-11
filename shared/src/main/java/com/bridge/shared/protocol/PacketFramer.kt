package com.bridge.shared.protocol

import com.bridge.shared.transport.TransportLink
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

object PacketType {
    const val CONTROL_JSON: Byte = 0x01
    const val AUDIO_PCM: Byte = 0x02
}

class PacketFramer(
    private val input: DataInputStream,
    private val output: DataOutputStream,
) {
    constructor(inputStream: InputStream, outputStream: OutputStream) : this(
        DataInputStream(inputStream),
        DataOutputStream(outputStream),
    )

    constructor(link: TransportLink) : this(link.inputStream, link.outputStream)

    @Synchronized
    fun writePacket(type: Byte, payload: ByteArray) {
        output.writeByte(type.toInt())
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    fun readPacket(): Pair<Byte, ByteArray> {
        val type = input.readByte()
        val length = input.readInt()
        require(length in 0..MAX_PAYLOAD_BYTES) { "Invalid packet length: $length" }
        val payload = ByteArray(length)
        input.readFully(payload)
        return type to payload
    }

    companion object {
        const val MAX_PAYLOAD_BYTES = 65536
    }
}
