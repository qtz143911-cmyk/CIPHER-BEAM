package com.example.core.engine

import com.example.core.model.ActiveTransferState
import com.example.core.model.EnginePreferences
import com.example.core.model.IncomingTransferRequest
import com.example.core.model.OutgoingFile
import com.example.core.model.PeerDevice
import kotlinx.coroutines.flow.StateFlow

/**
 * Modular transfer engine contract.
 *
 * The current prototype implements this contract using pure Kotlin sockets +
 * Android JCA crypto ([KotlinLanTransferEngine]).
 *
 * To integrate your existing Rust (cargo-ndk / uniffi) or C++ (NDK / JNI) core:
 * 1. Implement this interface in a `NativeTransferEngine` class wrapping [NativeBridgeStub].
 * 2. Keep the exact same StateFlows so all Compose screens, speed readouts,
 *    ETA timers, progress bars, and history logs continue working with zero UI changes.
 */
interface TransferEngine {
    val activeTransfer: StateFlow<ActiveTransferState>
    val discoveredPeers: StateFlow<List<PeerDevice>>
    val incomingRequest: StateFlow<IncomingTransferRequest?>
    val isListening: StateFlow<Boolean>
    val localIpAddress: StateFlow<String>
    val activePort: StateFlow<Int>

    fun start(preferences: EnginePreferences)
    fun updatePreferences(preferences: EnginePreferences)
    fun startReceiver()
    fun stopReceiver()
    fun refreshDiscovery()

    fun resolveIncomingRequest(accepted: Boolean)
    fun sendFiles(peer: PeerDevice, files: List<OutgoingFile>)
    fun runLoopbackSelfTest(payloadMegabytes: Int = 8)
    fun cancelCurrentTransfer()
    fun dismissTerminalState()
    fun shutdown()
}
