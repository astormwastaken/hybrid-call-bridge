package com.bridge.shared.transport

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

enum class TransportType {
    WIFI_TCP,
    BLUETOOTH_RFCOMM,
}

interface TransportLink : Closeable {
    val type: TransportType
    val inputStream: InputStream
    val outputStream: OutputStream
    val isConnected: Boolean
}
