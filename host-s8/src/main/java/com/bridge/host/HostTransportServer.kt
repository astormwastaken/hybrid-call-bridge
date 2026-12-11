package com.bridge.host

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import androidx.core.content.ContextCompat
import com.bridge.shared.protocol.ControlMsg
import com.bridge.shared.protocol.PacketFramer
import com.bridge.shared.protocol.PacketType
import com.bridge.shared.transport.TransportConfig
import com.bridge.shared.transport.TransportLink
import com.bridge.shared.transport.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class WifiTcpTransportLink(
    private val socket: Socket,
) : TransportLink {
    override val type: TransportType = TransportType.WIFI_TCP
    override val inputStream: InputStream = socket.getInputStream()
    override val outputStream: OutputStream = socket.getOutputStream()
    override val isConnected: Boolean
        get() = socket.isConnected && !socket.isClosed

    override fun close() {
        runCatching { socket.close() }
    }
}

class BluetoothRfcommTransportLink(
    private val socket: BluetoothSocket,
) : TransportLink {
    override val type: TransportType = TransportType.BLUETOOTH_RFCOMM
    override val inputStream: InputStream = socket.inputStream
    override val outputStream: OutputStream = socket.outputStream
    override val isConnected: Boolean
        get() = socket.isConnected

    override fun close() {
        runCatching { socket.close() }
    }
}

class HostTransportServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onControlMessage: (ControlMsg) -> Unit,
    private val onAudioFrame: (ByteArray) -> Unit,
    private val onTransportChanged: (TransportType?) -> Unit,
) {
    private val linkLock = Any()
    @Volatile
    private var activeLink: TransportLink? = null
    @Volatile
    private var activeFramer: PacketFramer? = null
    private var activeReadJob: Job? = null
    private var activeHeartbeatJob: Job? = null
    private val lastInboundPacketMs = AtomicLong(0L)

    private var wifiAcceptJob: Job? = null
    private var btAcceptJob: Job? = null
    private var wifiServerSocket: ServerSocket? = null
    private var btServerSocket: BluetoothServerSocket? = null

    private var nsdManager: NsdManager? = null
    private var nsdRegistrationListener: NsdManager.RegistrationListener? = null

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        startWifiLoop()
        startBluetoothLoop()
    }

    fun stop() {
        started = false
        unregisterNsd()
        wifiAcceptJob?.cancel()
        btAcceptJob?.cancel()
        wifiAcceptJob = null
        btAcceptJob = null
        runCatching { wifiServerSocket?.close() }
        runCatching { btServerSocket?.close() }
        wifiServerSocket = null
        btServerSocket = null
        clearActiveLink(expected = null)
    }

    fun sendControl(msg: ControlMsg): Boolean {
        val framer = activeFramer ?: return false
        val link = activeLink ?: return false
        if (!link.isConnected) return false
        return try {
            val payload = ControlMsg.encodeToString(msg).toByteArray(Charsets.UTF_8)
            framer.writePacket(PacketType.CONTROL_JSON, payload)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send control message: ${e.message}")
            clearActiveLink(expected = link)
            false
        }
    }

    fun sendAudio(pcmFrame: ByteArray): Boolean {
        val framer = activeFramer ?: return false
        val link = activeLink ?: return false
        if (!link.isConnected) return false
        return try {
            framer.writePacket(PacketType.AUDIO_PCM, pcmFrame)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send audio frame: ${e.message}")
            clearActiveLink(expected = link)
            false
        }
    }

    private fun startWifiLoop() {
        wifiAcceptJob = scope.launch(Dispatchers.IO) {
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(TransportConfig.WIFI_TCP_PORT))
                }
                wifiServerSocket = server
                registerNsd(TransportConfig.WIFI_TCP_PORT)

                while (isActive && started) {
                    val clientSocket = server.accept()
                    clientSocket.tcpNoDelay = true
                    val link = WifiTcpTransportLink(clientSocket)
                    Log.i(TAG, "Accepted Wi-Fi TCP client from ${clientSocket.remoteSocketAddress}")
                    activateLink(link)
                }
            } catch (e: IOException) {
                if (started) {
                    Log.e(TAG, "Wi-Fi accept loop error: ${e.message}")
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBluetoothLoop() {
        btAcceptJob = scope.launch(Dispatchers.IO) {
            if (!hasBluetoothPermission()) {
                Log.w(TAG, "BLUETOOTH permission not granted; skipping BT RFCOMM server")
                return@launch
            }

            val adapter = getBluetoothAdapter()
            if (adapter == null || !adapter.isEnabled) {
                Log.w(TAG, "Bluetooth adapter unavailable or disabled")
                return@launch
            }

            try {
                val server = adapter.listenUsingRfcommWithServiceRecord(
                    TransportConfig.BT_SERVICE_NAME,
                    UUID.fromString(TransportConfig.BT_SERVICE_UUID),
                )
                btServerSocket = server

                while (isActive && started) {
                    val btSocket = server.accept()
                    val link = BluetoothRfcommTransportLink(btSocket)
                    Log.i(TAG, "Accepted Bluetooth RFCOMM client")
                    activateLink(link)
                }
            } catch (e: IOException) {
                if (started) {
                    Log.e(TAG, "Bluetooth accept loop error: ${e.message}")
                }
            }
        }
    }

    private fun activateLink(newLink: TransportLink) {
        val previousLink: TransportLink?
        synchronized(linkLock) {
            previousLink = activeLink
            activeReadJob?.cancel()
            activeHeartbeatJob?.cancel()
            activeLink = newLink
            activeFramer = PacketFramer(newLink)
            lastInboundPacketMs.set(System.currentTimeMillis())

            activeReadJob = startReadLoop(newLink, activeFramer!!)
            activeHeartbeatJob = startHeartbeatLoop(newLink)
        }
        previousLink?.close()
        onTransportChanged(newLink.type)
    }

    private fun clearActiveLink(expected: TransportLink?) {
        var cleared = false
        val linkToClose: TransportLink?
        synchronized(linkLock) {
            if (expected != null && activeLink !== expected) {
                return
            }
            linkToClose = activeLink
            if (linkToClose != null) {
                cleared = true
            }
            activeReadJob?.cancel()
            activeHeartbeatJob?.cancel()
            activeReadJob = null
            activeHeartbeatJob = null
            activeLink = null
            activeFramer = null
        }
        linkToClose?.close()
        if (cleared) {
            onTransportChanged(null)
        }
    }

    private fun startReadLoop(link: TransportLink, framer: PacketFramer): Job {
        return scope.launch(Dispatchers.IO) {
            try {
                while (isActive && started && activeLink === link) {
                    val (type, payload) = framer.readPacket()
                    lastInboundPacketMs.set(System.currentTimeMillis())
                    when (type) {
                        PacketType.CONTROL_JSON -> {
                            val raw = payload.toString(Charsets.UTF_8)
                            val msg = ControlMsg.decodeFromString(raw)
                            if (msg !is ControlMsg.Heartbeat) {
                                onControlMessage(msg)
                            }
                        }
                        PacketType.AUDIO_PCM -> onAudioFrame(payload)
                        else -> Log.w(TAG, "Unknown packet type: $type")
                    }
                }
            } catch (e: Exception) {
                if (started && activeLink === link) {
                    Log.w(TAG, "Read loop ended on ${link.type}: ${e.message}")
                }
            } finally {
                clearActiveLink(expected = link)
            }
        }
    }

    private fun startHeartbeatLoop(link: TransportLink): Job {
        return scope.launch(Dispatchers.IO) {
            while (isActive && started && activeLink === link) {
                delay(TransportConfig.HEARTBEAT_INTERVAL_MS)
                if (activeLink !== link) break

                val now = System.currentTimeMillis()
                if (now - lastInboundPacketMs.get() > TransportConfig.HEARTBEAT_TIMEOUT_MS) {
                    Log.w(TAG, "Heartbeat timeout on ${link.type}")
                    clearActiveLink(expected = link)
                    break
                }

                if (!sendControl(ControlMsg.Heartbeat(now))) {
                    break
                }
            }
        }
    }

    private fun registerNsd(port: Int) {
        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = TransportConfig.NSD_SERVICE_NAME
            serviceType = TransportConfig.NSD_SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "NSD registered: ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "NSD registration failed: $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "NSD unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: $errorCode")
            }
        }
        nsdRegistrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.e(TAG, "Error registering NSD service: ${it.message}")
        }
    }

    private fun unregisterNsd() {
        val manager = nsdManager
        val listener = nsdRegistrationListener
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
        nsdRegistrationListener = null
    }

    private fun hasBluetoothPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    companion object {
        private const val TAG = "HostTransportServer"
    }
}
