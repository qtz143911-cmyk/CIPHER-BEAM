package com.example.core.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.core.model.PeerDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Router-less Wi-Fi Direct (WifiP2pManager) manager.
 *
 * Establishes a direct device-to-device 5 GHz Wi-Fi P2P link (typically 192.168.49.1)
 * with zero router dependency and zero internet usage. Once linked, CipherBeam's
 * native C++17 X25519 + ChaCha20-Poly1305 engine and 4x parallel TCP lanes run
 * directly over the P2P interface without a router double-hop.
 */
class WifiDirectManager(
    private val context: Context,
    private val onGroupConnected: (groupOwnerIp: String, isGroupOwner: Boolean) -> Unit
) {
    private val manager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var receiverRegistered = false

    private val _p2pEnabled = MutableStateFlow(false)
    val p2pEnabled: StateFlow<Boolean> = _p2pEnabled.asStateFlow()

    private val _p2pPeers = MutableStateFlow<List<WifiP2pDevice>>(emptyList())
    val p2pPeers: StateFlow<List<WifiP2pDevice>> = _p2pPeers.asStateFlow()

    private val _connectedPeerIp = MutableStateFlow<String?>(null)
    val connectedPeerIp: StateFlow<String?> = _connectedPeerIp.asStateFlow()

    private val _isGroupOwner = MutableStateFlow(false)
    val isGroupOwner: StateFlow<Boolean> = _isGroupOwner.asStateFlow()

    private val _isGroupFormed = MutableStateFlow(false)
    val isGroupFormed: StateFlow<Boolean> = _isGroupFormed.asStateFlow()

    private val _statusText = MutableStateFlow("Tap Scan P2P or Host Group for router-less transfer")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val peerListListener = WifiP2pManager.PeerListListener { peerList ->
        val list = peerList.deviceList.sortedBy { it.deviceName.lowercase() }
        _p2pPeers.value = list
        if (!_isGroupFormed.value) {
            _statusText.value = if (list.isEmpty()) {
                "Scanning Wi-Fi Direct... Open CipherBeam on the second device."
            } else {
                "Found ${list.size} Wi-Fi Direct device(s). Tap Connect."
            }
        }
    }

    private val connectionInfoListener = WifiP2pManager.ConnectionInfoListener { info: WifiP2pInfo? ->
        if (info != null && info.groupFormed) {
            val goIp = info.groupOwnerAddress?.hostAddress
            _isGroupFormed.value = true
            _isGroupOwner.value = info.isGroupOwner
            _connectedPeerIp.value = goIp
            _statusText.value = if (info.isGroupOwner) {
                "Hosting Wi-Fi Direct group (${goIp ?: "192.168.49.1"})"
            } else {
                "Connected directly to host ${goIp ?: "192.168.49.1"}"
            }
            if (!goIp.isNullOrBlank()) {
                onGroupConnected(goIp, info.isGroupOwner)
            }
        } else {
            _isGroupFormed.value = false
            _isGroupOwner.value = false
            _connectedPeerIp.value = null
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    _p2pEnabled.value = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (!_p2pEnabled.value) {
                        _statusText.value = "Turn on Wi-Fi to enable Wi-Fi Direct."
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    requestPeers()
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    manager?.requestConnectionInfo(ch, connectionInfoListener)
                }
            }
        }
    }

    fun start() {
        val mgr = manager ?: run {
            _statusText.value = "Wi-Fi Direct not supported on this device."
            return
        }
        if (channel == null) {
            channel = mgr.initialize(context, Looper.getMainLooper(), null)
        }
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(p2pReceiver, filter)
            }
            receiverRegistered = true
        }
        // Check if already in an active P2P group
        channel?.let { mgr.requestConnectionInfo(it, connectionInfoListener) }
    }

    fun hasRequiredPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermission()) {
            _statusText.value = "Grant Nearby Wi-Fi Devices permission to scan P2P."
            return
        }
        _statusText.value = "Scanning Wi-Fi Direct peers..."
        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    requestPeers()
                }

                override fun onFailure(reason: Int) {
                    _statusText.value = "P2P scan failed (code $reason). Ensure Wi-Fi is ON."
                    Log.w(TAG, "discoverPeers failed: $reason")
                }
            })
        } catch (e: SecurityException) {
            _statusText.value = "Permission needed for Wi-Fi Direct discovery."
            Log.w(TAG, "discoverPeers security exception", e)
        }
    }

    @SuppressLint("MissingPermission")
    fun createGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermission()) {
            _statusText.value = "Grant Nearby Wi-Fi Devices permission to host a group."
            return
        }
        _statusText.value = "Starting Wi-Fi Direct host group..."
        try {
            mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _statusText.value = "Wi-Fi Direct host ready. Other device can connect now."
                    mgr.requestConnectionInfo(ch, connectionInfoListener)
                }

                override fun onFailure(reason: Int) {
                    _statusText.value = "Could not host P2P group (code $reason)."
                    Log.w(TAG, "createGroup failed: $reason")
                }
            })
        } catch (e: SecurityException) {
            _statusText.value = "Permission needed to host Wi-Fi Direct group."
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(deviceAddress: String, deviceName: String) {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermission()) {
            _statusText.value = "Grant Nearby Wi-Fi Devices permission to connect."
            return
        }
        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            wps.setup = WpsInfo.PBC
        }
        _statusText.value = "Connecting directly to $deviceName..."
        try {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _statusText.value = "Pairing initiated with $deviceName..."
                }

                override fun onFailure(reason: Int) {
                    _statusText.value = "Wi-Fi Direct connect failed (code $reason)."
                    Log.w(TAG, "connect failed: $reason")
                }
            })
        } catch (e: SecurityException) {
            _statusText.value = "Permission needed to connect via Wi-Fi Direct."
        }
    }

    fun disconnectGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        try {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    _isGroupFormed.value = false
                    _isGroupOwner.value = false
                    _connectedPeerIp.value = null
                    _statusText.value = "Disconnected Wi-Fi Direct group."
                }

                override fun onFailure(reason: Int) {
                    Log.w(TAG, "removeGroup failed: $reason")
                }
            })
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasRequiredPermission()) return
        try {
            mgr.requestPeers(ch, peerListListener)
        } catch (_: SecurityException) {
        }
    }

    fun buildHostPeerDevice(defaultPort: Int): PeerDevice? {
        val ip = _connectedPeerIp.value ?: return null
        if (_isGroupOwner.value) return null
        return PeerDevice(
            id = "p2p-go-$ip:$defaultPort",
            name = "Wi-Fi Direct Host ($ip)",
            host = ip,
            port = defaultPort,
            protocolVersion = "CBM2",
            isManual = false
        )
    }

    fun shutdown() {
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(p2pReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
    }

    companion object {
        private const val TAG = "WifiDirectManager"
    }
}
