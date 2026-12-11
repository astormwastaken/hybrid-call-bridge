package com.bridge.shared.transport

object TransportConfig {
    const val BT_SERVICE_UUID = "fa87c0d0-afac-11de-8a39-0800200c9a66"
    const val BT_SERVICE_NAME = "HybridCallBridge"
    const val WIFI_TCP_PORT = 45678
    const val NSD_SERVICE_TYPE = "_callbridge._tcp."
    const val NSD_SERVICE_NAME = "S8CallHost"
    const val HEARTBEAT_INTERVAL_MS = 2000L
    const val HEARTBEAT_TIMEOUT_MS = 5000L
}
