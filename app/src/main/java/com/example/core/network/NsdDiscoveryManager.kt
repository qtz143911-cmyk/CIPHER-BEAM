package com.example.core.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.example.core.model.PeerDevice
import com.example.core.protocol.TransferProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Local Wi-Fi peer discovery using Android NsdManager (mDNS / DNS-SD).
 * Broadcasts `_cipherbeam._tcp.` on the active TCP listening port and resolves peers
 * on the same local subnet without requiring cloud servers or location permission.
 */
class NsdDiscoveryManager(private val context: Context) {

    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registeredServiceName: String? = null
    private var isDiscovering = false

    private val resolvedPeers = ConcurrentHashMap<String, PeerDevice>()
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
            // Prefer wlan / ap / eth interfaces over cellular/tun
            val preferred = candidates.firstOrNull { (name, _) ->
                name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("ap")
            } ?: candidates.firstOrNull { (name, _) ->
                name.startsWith("eth") || name.startsWith("rndis")
            } ?: candidates.firstOrNull()
            preferred?.second ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    fun registerService(deviceName: String, port: Int) {
        unregisterService()
        val manager = nsdManager ?: return
        val sanitized = deviceName.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "Android" }
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "CB-$sanitized"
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
            // Safe ignore when already unregistered
        }
    }

    fun startDiscovery() {
        stopDiscovery()
        val manager = nsdManager ?: return
        acquireMulticastLock()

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
                if (serviceInfo.serviceType != TransferProtocol.SERVICE_TYPE) return
                val ownName = registeredServiceName
                if (ownName != null && serviceInfo.serviceName == ownName) return
                resolvePeer(manager, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                resolvedPeers.remove(serviceInfo.serviceName)
                publishPeers()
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

    private fun resolvePeer(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD resolve failed for ${info.serviceName}: $errorCode")
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val hostAddress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                        ?: info.hostAddresses.firstOrNull()?.hostAddress
                } else {
                    @Suppress("DEPRECATION")
                    info.host?.hostAddress
                } ?: return

                val localIp = getLocalIpv4Address()
                if (hostAddress == localIp && info.serviceName == registeredServiceName) return

                val displayName = info.serviceName.removePrefix("CB-").ifBlank { hostAddress }
                val peer = PeerDevice(
                    id = info.serviceName,
                    name = displayName,
                    host = hostAddress,
                    port = info.port
                )
                resolvedPeers[info.serviceName] = peer
                publishPeers()
            }
        }
        try {
            @Suppress("DEPRECATION")
            manager.resolveService(serviceInfo, resolveListener)
        } catch (e: Exception) {
            Log.w(TAG, "Exception while resolving peer", e)
        }
    }

    fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        isDiscovering = false
        if (manager != null && listener != null) {
            try {
                manager.stopServiceDiscovery(listener)
            } catch (_: Exception) {
                // Safe ignore
            }
        }
        releaseMulticastLock()
    }

    fun refresh() {
        resolvedPeers.clear()
        publishPeers()
        startDiscovery()
    }

    private fun publishPeers() {
        _peers.value = resolvedPeers.values.sortedBy { it.name.lowercase() }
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
            // Ignore
        }
    }

    fun shutdown() {
        stopDiscovery()
        unregisterService()
        resolvedPeers.clear()
        publishPeers()
    }

    companion object {
        private const val TAG = "NsdDiscoveryManager"
    }
}
