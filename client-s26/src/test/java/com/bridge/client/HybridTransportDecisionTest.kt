package com.bridge.client

import com.bridge.shared.transport.TransportType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridTransportDecisionTest {

    private val sampleEndpoint = WifiEndpoint(host = "192.168.1.42", port = 45678)

    @Test
    fun `upgrades from Bluetooth to Wi-Fi when call state is IDLE and endpoint exists`() {
        assertTrue(
            shouldUpgradeToWifi(
                currentType = TransportType.BLUETOOTH_RFCOMM,
                callState = "IDLE",
                wifiEndpoint = sampleEndpoint,
            ),
        )
    }

    @Test
    fun `defers upgrade from Bluetooth to Wi-Fi while RINGING`() {
        assertFalse(
            shouldUpgradeToWifi(
                currentType = TransportType.BLUETOOTH_RFCOMM,
                callState = "RINGING",
                wifiEndpoint = sampleEndpoint,
            ),
        )
    }

    @Test
    fun `defers upgrade from Bluetooth to Wi-Fi while OFFHOOK`() {
        assertFalse(
            shouldUpgradeToWifi(
                currentType = TransportType.BLUETOOTH_RFCOMM,
                callState = "OFFHOOK",
                wifiEndpoint = sampleEndpoint,
            ),
        )
    }

    @Test
    fun `does not upgrade when Wi-Fi endpoint is unavailable`() {
        assertFalse(
            shouldUpgradeToWifi(
                currentType = TransportType.BLUETOOTH_RFCOMM,
                callState = "IDLE",
                wifiEndpoint = null,
            ),
        )
    }

    @Test
    fun `does not upgrade when already on Wi-Fi TCP`() {
        assertFalse(
            shouldUpgradeToWifi(
                currentType = TransportType.WIFI_TCP,
                callState = "IDLE",
                wifiEndpoint = sampleEndpoint,
            ),
        )
    }

    @Test
    fun `does not upgrade when disconnected`() {
        assertFalse(
            shouldUpgradeToWifi(
                currentType = null,
                callState = "IDLE",
                wifiEndpoint = sampleEndpoint,
            ),
        )
    }
}
