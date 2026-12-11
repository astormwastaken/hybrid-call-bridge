package com.bridge.client

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class WifiEndpoint(val host: String, val port: Int)

fun shouldUpgradeToWifi(
    currentType: TransportType?,
    callState: String,
    wifiEndpoint: WifiEndpoint?,
): Boolean {
    return currentType == TransportType.BLUETOOTH_RFCOMM &&
        callState == "IDLE" &&
        wifiEndpoint != null
}

class WifiTcpTransportLink(
    private val socket: Socket,
) : TransportLink {
    override val type: TransportType = TransportType.WIFI_TCP
    override val inputStream: InputStream = socket.getInputStream()
    override val outputStream: OutputStream = socket.getOutputStream()
    override val isConnected: Boolean
        get() = !socket.isClosed && socket.isConnected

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

class HybridTransportClient(
    private val context: Context,
    private val onControlMessage: (ControlMsg) -> Unit,
    private val onAudioFrame: (ByteArray) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val bluetoothAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val _transportType = MutableStateFlow<TransportType?>(null)
    val transportType: StateFlow<TransportType?> = _transportType.asStateFlow()

    @Volatile
    private var wifiEndpoint: WifiEndpoint? = null

    @Volatile
    private var selectedBtAddress: String? = null

    @Volatile
    private var currentCallState: String = "IDLE"

    @Volatile
    private var activeLink: TransportLink? = null

    @Volatile
    private var activeFramer: PacketFramer? = null

    private val lastRxTimestamp = AtomicLong(0L)

    @Volatile
    private var isStarted = false

    @Volatile
    private var isDiscovering = false

    private var connectionLoopJob: Job? = null
    private var sessionJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "Wi-Fi network available, starting NSD discovery")
            startNsdDiscovery()
        }

        override fun onLost(network: Network) {
            Log.d(TAG, "Wi-Fi network lost")
            wifiEndpoint = null
            stopNsdDiscovery()
        }
    }

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (isStarted) return
        isStarted = true

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { connectivityManager.registerNetworkCallback(request, networkCallback) }
            .onFailure { Log.w(TAG, "Failed to register network callback", it) }

        startNsdDiscovery()

        connectionLoopJob = scope.launch {
            while (isActive && isStarted) {
                if (activeLink?.isConnected != true) {
                    connectBestAvailable()
                }
                delay(RECONNECT_DELAY_MS)
            }
        }
    }

    fun stop() {
        isStarted = false
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        stopNsdDiscovery()
        connectionLoopJob?.cancel()
        sessionJob?.cancel()
        closeActiveLink()
        scope.cancel()
    }

    fun setBluetoothDeviceAddress(address: String?) {
        val changed = selectedBtAddress != address
        selectedBtAddress = address
        if (changed && activeLink?.type == TransportType.BLUETOOTH_RFCOMM) {
            closeActiveLink()
        }
    }

    fun setCallState(state: String) {
        currentCallState = state
        if (shouldUpgradeToWifi(_transportType.value, currentCallState, wifiEndpoint)) {
            scope.launch { attemptWifiUpgrade() }
        }
    }

    fun triggerReconnect() {
        scope.launch {
            if (activeLink?.isConnected != true) {
                connectBestAvailable()
            }
        }
    }

    fun sendControl(msg: ControlMsg) {
        val framer = activeFramer ?: return
        scope.launch {
            try {
                val bytes = ControlMsg.encodeToString(msg).toByteArray(Charsets.UTF_8)
                framer.writePacket(PacketType.CONTROL_JSON, bytes)
            } catch (e: Exception) {
                Log.w(TAG, "sendControl failed, triggering failover", e)
                handleLinkFailure()
            }
        }
    }

    fun sendAudio(pcm: ByteArray) {
        val framer = activeFramer ?: return
        try {
            framer.writePacket(PacketType.AUDIO_PCM, pcm)
        } catch (e: Exception) {
            Log.w(TAG, "sendAudio failed, triggering failover", e)
            handleLinkFailure()
        }
    }

    private suspend fun connectBestAvailable() = connectMutex.withLock {
        if (!isStarted || activeLink?.isConnected == true) return@withLock

        val endpoint = wifiEndpoint
        if (endpoint != null) {
            val wifiLink = tryConnectWifi(endpoint)
            if (wifiLink != null) {
                activateLink(wifiLink)
                return@withLock
            }
        }

        val btAddress = selectedBtAddress
        if (btAddress != null) {
            val btLink = tryConnectBluetooth(btAddress)
            if (btLink != null) {
                activateLink(btLink)
            }
        }
    }

    private suspend fun attemptWifiUpgrade() = connectMutex.withLock {
        val endpoint = wifiEndpoint ?: return@withLock
        if (!shouldUpgradeToWifi(_transportType.value, currentCallState, endpoint)) {
            return@withLock
        }
        Log.i(TAG, "Upgrading transport from Bluetooth to Wi-Fi TCP (${endpoint.host}:${endpoint.port})")
        val wifiLink = tryConnectWifi(endpoint) ?: return@withLock
        activateLink(wifiLink)
    }

    private fun tryConnectWifi(endpoint: WifiEndpoint): WifiTcpTransportLink? {
        return try {
            val socket = Socket().apply {
                tcpNoDelay = true
                soTimeout = 0
                connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            }
            Log.i(TAG, "Connected via Wi-Fi TCP to ${endpoint.host}:${endpoint.port}")
            WifiTcpTransportLink(socket)
        } catch (e: Exception) {
            Log.w(TAG, "Wi-Fi TCP connect failed: ${e.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryConnectBluetooth(address: String): BluetoothRfcommTransportLink? {
        val adapter = bluetoothAdapter ?: return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Missing BLUETOOTH_CONNECT permission")
            return null
        }
        return try {
            val device = adapter.getRemoteDevice(address)
            val uuid = UUID.fromString(TransportConfig.BT_SERVICE_UUID)
            val socket = device.createRfcommSocketToServiceRecord(uuid)
            socket.connect()
            Log.i(TAG, "Connected via Bluetooth RFCOMM to $address")
            BluetoothRfcommTransportLink(socket)
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth RFCOMM connect failed: ${e.message}")
            null
        }
    }

    private fun activateLink(newLink: TransportLink) {
        val oldLink = activeLink
        sessionJob?.cancel()

        val framer = PacketFramer(newLink)
        activeLink = newLink
        activeFramer = framer
        _transportType.value = newLink.type
        lastRxTimestamp.set(System.currentTimeMillis())

        oldLink?.close()

        sessionJob = scope.launch {
            val readJob = launch { runReadLoop(newLink, framer) }
            val heartbeatJob = launch { runHeartbeatLoop(newLink, framer) }
            readJob.join()
            heartbeatJob.cancel()
        }
    }

    private fun runReadLoop(link: TransportLink, framer: PacketFramer) {
        try {
            while (scope.isActive && activeLink === link && link.isConnected) {
                val (type, payload) = framer.readPacket()
                lastRxTimestamp.set(System.currentTimeMillis())
                when (type) {
                    PacketType.CONTROL_JSON -> {
                        val raw = String(payload, Charsets.UTF_8)
                        val msg = runCatching { ControlMsg.decodeFromString(raw) }.getOrNull()
                        if (msg != null && msg !is ControlMsg.Heartbeat) {
                            onControlMessage(msg)
                        }
                    }

                    PacketType.AUDIO_PCM -> {
                        onAudioFrame(payload)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (activeLink === link) {
                Log.w(TAG, "Read loop error on ${link.type}: ${e.message}")
                handleLinkFailure(link)
            }
        }
    }

    private suspend fun runHeartbeatLoop(link: TransportLink, framer: PacketFramer) {
        try {
            while (scope.isActive && activeLink === link && link.isConnected) {
                delay(TransportConfig.HEARTBEAT_INTERVAL_MS)
                val now = System.currentTimeMillis()
                if (now - lastRxTimestamp.get() > TransportConfig.HEARTBEAT_TIMEOUT_MS) {
                    Log.w(TAG, "Heartbeat timeout on ${link.type}, failing over")
                    handleLinkFailure(link)
                    break
                }
                val payload = ControlMsg.encodeToString(ControlMsg.Heartbeat(now))
                    .toByteArray(Charsets.UTF_8)
                framer.writePacket(PacketType.CONTROL_JSON, payload)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (activeLink === link) {
                Log.w(TAG, "Heartbeat write failed on ${link.type}: ${e.message}")
                handleLinkFailure(link)
            }
        }
    }

    private fun handleLinkFailure(failedLink: TransportLink? = activeLink) {
        if (failedLink != null && activeLink !== failedLink) return
        val wasWifi = activeLink?.type == TransportType.WIFI_TCP
        closeActiveLink()
        if (wasWifi && selectedBtAddress != null && isStarted) {
            scope.launch {
                val btAddress = selectedBtAddress ?: return@launch
                connectMutex.withLock {
                    if (activeLink?.isConnected == true) return@withLock
                    val btLink = tryConnectBluetooth(btAddress)
                    if (btLink != null) {
                        activateLink(btLink)
                    }
                }
            }
        }
    }

    private fun closeActiveLink() {
        val link = activeLink
        activeLink = null
        activeFramer = null
        _transportType.value = null
        link?.close()
    }

    private fun startNsdDiscovery() {
        if (isDiscovering || !isStarted) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                isDiscovering = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("_callbridge")) {
                    resolveNsdService(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName.contains(TransportConfig.NSD_SERVICE_NAME, ignoreCase = true)) {
                    wifiEndpoint = null
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
            }
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(
                TransportConfig.NSD_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
        }.onFailure {
            Log.w(TAG, "Failed to start NSD discovery", it)
            isDiscovering = false
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNsdService(serviceInfo: NsdServiceInfo) {
        nsdManager.resolveService(
            serviceInfo,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD resolve failed: $errorCode")
                }

                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                    val host = resolvedInfo.host?.hostAddress ?: return
                    val port = resolvedInfo.port
                    Log.i(TAG, "Resolved NSD host $host:$port")
                    val endpoint = WifiEndpoint(host, port)
                    wifiEndpoint = endpoint

                    if (activeLink == null) {
                        triggerReconnect()
                    } else if (shouldUpgradeToWifi(_transportType.value, currentCallState, endpoint)) {
                        scope.launch { attemptWifiUpgrade() }
                    }
                }
            },
        )
    }

    private fun stopNsdDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        isDiscovering = false
        runCatching { nsdManager.stopServiceDiscovery(listener) }
    }

    companion object {
        private const val TAG = "HybridTransportClient"
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val RECONNECT_DELAY_MS = 2500L
    }
}
