package com.example.core.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.example.core.model.PeerDevice
import com.example.core.protocol.TransferProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-engine local Wi-Fi peer discovery:
 * 1. Android NsdManager (mDNS / DNS-SD) with normalized serviceType and serialized resolve queue.
 * 2. Active UDP LAN beacon + subnet broadcast on port 42881 so peers are discovered within
 *    ~1-2 seconds even on Wi-Fi routers/hotspots that drop or isolate mDNS multicast.
 */
class NsdDiscoveryManager(private val context: Context) {

    private data class TrackedPeer(
        val peer: PeerDevice,
        val lastSeenMillis: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val instanceId: String = UUID.randomUUID().toString().take(8)
    private var localDeviceName: String = Build.MODEL?.takeIf { it.isNotBlank() }?.take(24) ?: "Android"
    private var localListenPort: Int = 42880

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registeredServiceName: String? = null
    private var isDiscovering = false

    // Serialized resolve queue prevents Android NSD FAILURE_ALREADY_ACTIVE (error 3)
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val resolvingNow = AtomicBoolean(false)
    private val api34Callbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

    // UDP beacon state
    private var udpListenJob: Job? = null
    private var udpBeaconJob: Job? = null
    private var udpSocket: DatagramSocket? = null

    private val trackedPeers = ConcurrentHashMap<String, TrackedPeer>()
    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    fun getLocalIpv4Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            val candidates = mutableListOf<Pair<String, String>>()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates.add(iface.name to ip)
                    }
                }
            }
            val preferred = candidates.firstOrNull { (name, _) ->
                name.startsWith("p2p")
            } ?: candidates.firstOrNull { (name, _) ->
                name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("wlan") || name.startsWith("wifi")
            } ?: candidates.firstOrNull { (name, _) ->
                name.startsWith("eth") || name.startsWith("rndis")
            } ?: candidates.firstOrNull()
            preferred?.second ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result.toList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val broadcast = ifaceAddr.broadcast
                    if (broadcast is Inet4Address) {
                        result.add(broadcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.toList()
    }

    fun registerService(deviceName: String, port: Int) {
        localDeviceName = deviceName.trim().ifEmpty { "Android" }
        localListenPort = port
        unregisterService()
        val manager = nsdManager ?: return
        val sanitized = localDeviceName.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "Android" }
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "CB-$sanitized-$instanceId"
            serviceType = TransferProtocol.SERVICE_TYPE
            setPort(port)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredServiceName = info.serviceName
                Log.d(TAG, "Registered NSD service: ${info.serviceName}:$port")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                registeredServiceName = null
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: $errorCode")
            }
        }
        registrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register NSD service", e)
        }
    }

    fun unregisterService() {
        val manager = nsdManager ?: return
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            manager.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    fun startDiscovery() {
        stopDiscovery()
        acquireMulticastLock()
        startUdpDiscovery()
        startNsdDiscovery()
    }

    private fun startNsdDiscovery() {
        val manager = nsdManager ?: return
        val normalizedTarget = normalizeServiceType(TransferProtocol.SERVICE_TYPE)

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
                Log.w(TAG, "NSD discovery start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
            }

            override fun onDiscoveryStarted(serviceType: String) {
                isDiscovering = true
                Log.d(TAG, "NSD discovery started for $serviceType")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering = false
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (normalizeServiceType(serviceInfo.serviceType) != normalizedTarget) return
                val ownName = registeredServiceName
                if (ownName != null && serviceInfo.serviceName == ownName) return
                if (serviceInfo.serviceName.endsWith("-$instanceId")) return
                enqueueResolve(manager, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    api34Callbacks.remove(serviceInfo.serviceName)?.let { cb ->
                        try {
                            manager.unregisterServiceInfoCallback(cb)
                        } catch (_: Exception) {
                        }
                    }
                }
                // Remove only mDNS entries matching this service name; UDP peers self-expire
                val key = trackedPeers.entries.firstOrNull {
                    it.value.peer.id == "nsd-${serviceInfo.serviceName}"
                }?.key
                if (key != null) {
                    trackedPeers.remove(key)
                    publishPeers()
                }
            }
        }
        discoveryListener = listener
        try {
            manager.discoverServices(
                TransferProtocol.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start NSD discovery", e)
        }
    }

    private fun enqueueResolve(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (api34Callbacks.containsKey(serviceInfo.serviceName)) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    api34Callbacks.remove(serviceInfo.serviceName)
                }

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val host = info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                        ?: info.hostAddresses.firstOrNull()?.hostAddress
                        ?: return
                    handleResolvedPeer(info.serviceName, host, info.port)
                }

                override fun onServiceLost() {
                    api34Callbacks.remove(serviceInfo.serviceName)
                }

                override fun onServiceInfoCallbackUnregistered() {
                    api34Callbacks.remove(serviceInfo.serviceName)
                }
            }
            api34Callbacks[serviceInfo.serviceName] = callback
            try {
                manager.registerServiceInfoCallback(
                    serviceInfo,
                    Executor { command -> scope.launch { command.run() } },
                    callback
                )
                return
            } catch (e: Exception) {
                api34Callbacks.remove(serviceInfo.serviceName)
                Log.w(TAG, "ServiceInfoCallback failed, falling back to queue", e)
            }
        }

        resolveQueue.offer(serviceInfo)
        drainResolveQueue(manager)
    }

    private fun drainResolveQueue(manager: NsdManager) {
        if (!resolvingNow.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolvingNow.set(false)
            return
        }
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD resolve failed for ${info.serviceName}: $errorCode")
                resolvingNow.set(false)
                drainResolveQueue(manager)
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                try {
                    val hostAddress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                            ?: info.hostAddresses.firstOrNull()?.hostAddress
                    } else {
                        @Suppress("DEPRECATION")
                        info.host?.hostAddress
                    }
                    if (hostAddress != null) {
                        handleResolvedPeer(info.serviceName, hostAddress, info.port)
                    }
                } finally {
                    resolvingNow.set(false)
                    drainResolveQueue(manager)
                }
            }
        }
        try {
            @Suppress("DEPRECATION")
            manager.resolveService(next, resolveListener)
        } catch (e: Exception) {
            Log.w(TAG, "Exception while resolving peer", e)
            resolvingNow.set(false)
            drainResolveQueue(manager)
        }
    }

    private fun handleResolvedPeer(rawServiceName: String, hostAddress: String, port: Int) {
        if (hostAddress.isBlank() || port <= 0) return
        val localIp = getLocalIpv4Address()
        if (hostAddress == localIp && port == localListenPort) return
        if (hostAddress == "127.0.0.1" && port == localListenPort) return

        val cleaned = rawServiceName
            .removePrefix("CB-")
            .replace(Regex("-[0-9a-f]{8}$"), "")
            .ifBlank { hostAddress }
        upsertPeer(
            PeerDevice(
                id = "$hostAddress:$port",
                name = cleaned,
                host = hostAddress,
                port = port
            )
        )
    }

    private fun startUdpDiscovery() {
        udpListenJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 3_000
                    bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                }
                udpSocket = socket
                val buf = ByteArray(1024)
                while (true) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val json = JSONObject(text)
                        if (json.optString("app") != BEACON_MAGIC) continue
                        val senderId = json.optString("id", "")
                        if (senderId.isNotEmpty() && senderId == instanceId) continue
                        val port = json.optInt("port", 0)
                        val name = json.optString("name", "").ifBlank { packet.address.hostAddress ?: "Peer" }
                        val host = packet.address?.hostAddress ?: continue
                        val localIp = getLocalIpv4Address()
                        if (host == localIp && port == localListenPort) continue
                        if (host == "127.0.0.1" && port == localListenPort) continue
                        if (port in 1024..65535) {
                            upsertPeer(
                                PeerDevice(
                                    id = "$host:$port",
                                    name = name,
                                    host = host,
                                    port = port
                                )
                            )
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        pruneStalePeers()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP discovery listener stopped", e)
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                udpSocket = null
            }
        }

        udpBeaconJob = scope.launch {
            while (true) {
                sendUdpBeacon()
                pruneStalePeers()
                delay(BEACON_INTERVAL_MS)
            }
        }
    }

    private fun sendUdpBeacon() {
        val payload = JSONObject()
            .put("app", BEACON_MAGIC)
            .put("id", instanceId)
            .put("name", localDeviceName)
            .put("port", localListenPort)
            .toString()
            .toByteArray(Charsets.UTF_8)

        var sender: DatagramSocket? = null
        try {
            sender = DatagramSocket().apply { broadcast = true }
            for (addr in getBroadcastAddresses()) {
                try {
                    val packet = DatagramPacket(payload, payload.size, addr, UDP_DISCOVERY_PORT)
                    sender.send(packet)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                sender?.close()
            } catch (_: Exception) {
            }
        }
    }

    fun addDirectPeer(peer: PeerDevice) {
        upsertPeer(peer)
    }

    private fun upsertPeer(peer: PeerDevice) {
        // Key strictly by host:port so NSD + UDP never create duplicate device cards!
        val key = "${peer.host}:${peer.port}"
        trackedPeers[key] = TrackedPeer(peer = peer, lastSeenMillis = System.currentTimeMillis())
        publishPeers()
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        var removed = false
        val iterator = trackedPeers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.lastSeenMillis > PEER_STALE_TIMEOUT_MS) {
                iterator.remove()
                removed = true
            }
        }
        if (removed) publishPeers()
    }

    private fun normalizeServiceType(raw: String?): String {
        return raw?.trim()?.trimEnd('.')?.lowercase().orEmpty()
    }

    fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        isDiscovering = false
        resolveQueue.clear()
        resolvingNow.set(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && manager != null) {
            api34Callbacks.values.toList().forEach { cb ->
                try {
                    manager.unregisterServiceInfoCallback(cb)
                } catch (_: Exception) {
                }
            }
            api34Callbacks.clear()
        }

        if (manager != null && listener != null) {
            try {
                manager.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }

        udpBeaconJob?.cancel()
        udpBeaconJob = null
        udpListenJob?.cancel()
        udpListenJob = null
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null

        releaseMulticastLock()
    }

    fun refresh() {
        trackedPeers.clear()
        publishPeers()
        startDiscovery()
        scope.launch {
            sendUdpBeacon()
        }
    }

    private fun publishPeers() {
        _peers.value = trackedPeers.values
            .map { it.peer }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.host }))
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("CipherBeamMulticastLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire multicast lock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stopDiscovery()
        unregisterService()
        trackedPeers.clear()
        publishPeers()
        scope.cancel()
    }

    companion object {
        private const val TAG = "NsdDiscoveryManager"
        private const val UDP_DISCOVERY_PORT = 42881
        private const val BEACON_MAGIC = "CBM_BEACON_1"
        private const val BEACON_INTERVAL_MS = 2_000L
        private const val PEER_STALE_TIMEOUT_MS = 12_000L
    }
}
