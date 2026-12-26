package com.example.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.CipherBeamApp
import com.example.core.engine.NativeBridgeStub
import com.example.core.engine.TransferEngine
import com.example.core.model.ActiveTransferState
import com.example.core.model.EnginePreferences
import com.example.core.model.IncomingTransferRequest
import com.example.core.model.NativeBridgeStatus
import com.example.core.model.OutgoingFile
import com.example.core.model.PeerDevice
import com.example.core.model.SpeedUnit
import com.example.core.storage.FileStorageHelper
import com.example.data.local.TransferHistoryEntity
import com.example.data.repository.PreferencesRepository
import com.example.data.repository.TransferHistoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MainDestination {
    TRANSFER,
    HISTORY,
    ENGINE
}

enum class HistoryFilter(val label: String) {
    ALL("All"),
    SENT("Sent"),
    RECEIVED("Received"),
    FAILED("Failed")
}

class MainViewModel(
    private val app: CipherBeamApp,
    private val transferEngine: TransferEngine,
    private val historyRepository: TransferHistoryRepository,
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    val activeTransfer: StateFlow<ActiveTransferState> = transferEngine.activeTransfer
    val discoveredPeers: StateFlow<List<PeerDevice>> = transferEngine.discoveredPeers
    val incomingRequest: StateFlow<IncomingTransferRequest?> = transferEngine.incomingRequest
    val isListening: StateFlow<Boolean> = transferEngine.isListening
    val localIpAddress: StateFlow<String> = transferEngine.localIpAddress
    val activePort: StateFlow<Int> = transferEngine.activePort

    val preferences: StateFlow<EnginePreferences> = preferencesRepository.preferencesFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = EnginePreferences()
        )

    val history: StateFlow<List<TransferHistoryEntity>> = historyRepository.historyFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    private val _selectedDestination = MutableStateFlow(MainDestination.TRANSFER)
    val selectedDestination: StateFlow<MainDestination> = _selectedDestination.asStateFlow()

    private val _queuedFiles = MutableStateFlow<List<OutgoingFile>>(emptyList())
    val queuedFiles: StateFlow<List<OutgoingFile>> = _queuedFiles.asStateFlow()

    private val _historyFilter = MutableStateFlow(HistoryFilter.ALL)
    val historyFilter: StateFlow<HistoryFilter> = _historyFilter.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _nativeBridgeStatus = MutableStateFlow(NativeBridgeStub.inspectStatus())
    val nativeBridgeStatus: StateFlow<NativeBridgeStatus> = _nativeBridgeStatus.asStateFlow()

    private val _manualPeerToSend = MutableStateFlow<PeerDevice?>(null)
    val manualPeerToSend: StateFlow<PeerDevice?> = _manualPeerToSend.asStateFlow()

    private var engineStarted = false

    init {
        viewModelScope.launch {
            preferencesRepository.preferencesFlow.collect { prefs ->
                if (!engineStarted) {
                    engineStarted = true
                    transferEngine.start(prefs)
                } else {
                    transferEngine.updatePreferences(prefs)
                }
            }
        }
    }

    fun selectDestination(destination: MainDestination) {
        _selectedDestination.value = destination
    }

    fun setHistoryFilter(filter: HistoryFilter) {
        _historyFilter.value = filter
    }

    fun toggleReceiver() {
        if (isListening.value) {
            transferEngine.stopReceiver()
            postMessage("Receiver paused")
        } else {
            transferEngine.startReceiver()
            postMessage("Receiver listening on LAN")
        }
    }

    fun refreshDiscovery() {
        transferEngine.refreshDiscovery()
        postMessage("Scanning Wi-Fi subnet...")
    }

    fun enqueueSelectedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                FileStorageHelper.resolveOutgoingFiles(app, uris)
            }
            if (resolved.isNotEmpty()) {
                _queuedFiles.value = (_queuedFiles.value + resolved).distinctBy { it.uri ?: it.id }
                val pendingPeer = _manualPeerToSend.value
                if (pendingPeer != null) {
                    _manualPeerToSend.value = null
                    sendQueuedToPeer(pendingPeer)
                } else {
                    postMessage("${resolved.size} file(s) staged for encrypted send")
                }
            } else {
                postMessage("Could not read selected file metadata")
            }
        }
    }

    fun removeQueuedFile(fileId: String) {
        _queuedFiles.value = _queuedFiles.value.filterNot { it.id == fileId }
    }

    fun clearQueuedFiles() {
        _queuedFiles.value = emptyList()
    }

    fun sendQueuedToPeer(peer: PeerDevice) {
        val files = _queuedFiles.value
        if (files.isEmpty()) {
            _manualPeerToSend.value = peer
            postMessage("Select files to send to ${peer.name}")
            return
        }
        if (activeTransfer.value.isActive) {
            postMessage("A transfer is already in progress")
            return
        }
        transferEngine.sendFiles(peer, files)
        _queuedFiles.value = emptyList()
    }

    fun connectManualIpAndSend(host: String, portText: String) {
        val cleanHost = host.trim()
        val port = portText.trim().toIntOrNull()
        if (cleanHost.isEmpty() || port == null || port !in 1..65535) {
            postMessage("Enter a valid IPv4 address and port (1–65535)")
            return
        }
        val manualPeer = PeerDevice(
            id = "manual-$cleanHost:$port",
            name = cleanHost,
            host = cleanHost,
            port = port,
            isManual = true
        )
        sendQueuedToPeer(manualPeer)
    }

    fun runLoopbackSelfTest(payloadMegabytes: Int = 16) {
        if (activeTransfer.value.isActive) {
            postMessage("Wait for the current transfer to finish")
            return
        }
        transferEngine.runLoopbackSelfTest(payloadMegabytes)
    }

    fun cancelTransfer() {
        transferEngine.cancelCurrentTransfer()
    }

    fun dismissTransferBanner() {
        transferEngine.dismissTerminalState()
    }

    fun acceptIncomingTransfer() {
        transferEngine.resolveIncomingRequest(accepted = true)
    }

    fun declineIncomingTransfer() {
        transferEngine.resolveIncomingRequest(accepted = false)
    }

    fun cycleSpeedUnit() {
        viewModelScope.launch {
            preferencesRepository.updateSpeedUnit(preferences.value.speedUnit.next())
        }
    }

    fun setSpeedUnit(unit: SpeedUnit) {
        viewModelScope.launch {
            preferencesRepository.updateSpeedUnit(unit)
        }
    }

    fun updateDeviceName(name: String) {
        viewModelScope.launch {
            preferencesRepository.updateDeviceName(name)
            postMessage("Device alias updated")
        }
    }

    fun updateListenPort(portText: String) {
        val parsed = portText.trim().toIntOrNull()
        if (parsed == null || parsed !in 1024..65535) {
            postMessage("Port must be between 1024 and 65535")
            return
        }
        viewModelScope.launch {
            preferencesRepository.updateListenPort(parsed)
            postMessage("Listen port set to $parsed")
        }
    }

    fun setChunkSizeKb(kb: Int) {
        viewModelScope.launch {
            preferencesRepository.updateChunkSizeKb(kb)
        }
    }

    fun setSocketBufferKb(kb: Int) {
        viewModelScope.launch {
            preferencesRepository.updateSocketBufferKb(kb)
        }
    }

    fun setAutoAccept(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateAutoAccept(enabled)
        }
    }

    fun setDarkTheme(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateDarkTheme(enabled)
        }
    }

    fun deleteHistoryItem(id: Long) {
        viewModelScope.launch {
            historyRepository.deleteById(id)
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            historyRepository.clearAll()
            postMessage("Transfer history cleared")
        }
    }

    fun openFile(path: String, mimeType: String?) {
        val opened = FileStorageHelper.openFileSafely(app, path, mimeType)
        if (!opened) {
            postMessage("Unable to open file — it may have been moved or removed")
        }
    }

    fun postMessage(message: String) {
        _snackbarMessage.value = message
    }

    fun clearMessage() {
        _snackbarMessage.value = null
    }

    override fun onCleared() {
        transferEngine.cancelCurrentTransfer()
        transferEngine.stopReceiver()
        super.onCleared()
    }

    companion object {
        fun factory(app: CipherBeamApp): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MainViewModel(
                        app = app,
                        transferEngine = app.transferEngine,
                        historyRepository = app.historyRepository,
                        preferencesRepository = app.preferencesRepository
                    ) as T
                }
            }
        }
    }
}
