package com.example.core.engine

import android.content.Context
import android.util.Log
import com.example.core.crypto.EphemeralKeyExchange
import com.example.core.crypto.IntegrityDigest
import com.example.core.crypto.SessionCipher
import com.example.core.crypto.toHexString
import com.example.core.model.ActiveTransferState
import com.example.core.model.EnginePreferences
import com.example.core.model.IncomingFileMetadata
import com.example.core.model.IncomingTransferRequest
import com.example.core.model.OutgoingFile
import com.example.core.model.PeerDevice
import com.example.core.model.TransferDirection
import com.example.core.model.TransferStatus
import com.example.core.network.NsdDiscoveryManager
import com.example.core.protocol.TransferProtocol
import com.example.core.storage.FileStorageHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class CompletedTransferRecord(
    val sessionId: String,
    val direction: TransferDirection,
    val peerName: String,
    val peerEndpoint: String,
    val fileName: String,
    val fileCount: Int,
    val totalBytes: Long,
    val averageBytesPerSecond: Double,
    val elapsedMillis: Long,
    val status: TransferStatus,
    val cipherSuite: String,
    val verificationCode: String,
    val sha256Prefix: String,
    val sha256Verified: Boolean,
    val savedFilePath: String?,
    val mimeType: String?
)

/**
 * Real working Kotlin prototype of the CipherBeam E2EE Wi-Fi LAN transfer engine.
 * Uses ECDH P-256 + HKDF-SHA256 + AES-256-GCM over high-buffer TCP sockets.
 */
class KotlinLanTransferEngine(
    private val context: Context,
    private val onRecordCompleted: (CompletedTransferRecord) -> Unit
) : TransferEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discoveryManager = NsdDiscoveryManager(context)
    private val secureRandom = SecureRandom()

    private var preferences = EnginePreferences()
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var activeTransferJob: Job? = null
    private var activeSocket: Socket? = null
    private var pendingApprovalDeferred: CompletableDeferred<Boolean>? = null
    private val cancelRequested = AtomicBoolean(false)

    private val _activeTransfer = MutableStateFlow(ActiveTransferState())
    override val activeTransfer: StateFlow<ActiveTransferState> = _activeTransfer.asStateFlow()

    override val discoveredPeers: StateFlow<List<PeerDevice>> = discoveryManager.peers

    private val _incomingRequest = MutableStateFlow<IncomingTransferRequest?>(null)
    override val incomingRequest: StateFlow<IncomingTransferRequest?> = _incomingRequest.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _localIpAddress = MutableStateFlow("127.0.0.1")
    override val localIpAddress: StateFlow<String> = _localIpAddress.asStateFlow()

    private val _activePort = MutableStateFlow(preferences.listenPort)
    override val activePort: StateFlow<Int> = _activePort.asStateFlow()

    override fun start(preferences: EnginePreferences) {
        this.preferences = preferences
        _localIpAddress.value = discoveryManager.getLocalIpv4Address()
        startReceiver()
        discoveryManager.startDiscovery()
    }

    override fun updatePreferences(preferences: EnginePreferences) {
        val portChanged = this.preferences.listenPort != preferences.listenPort
        val nameChanged = this.preferences.deviceName != preferences.deviceName
        this.preferences = preferences
        if (_isListening.value && (portChanged || nameChanged)) {
            startReceiver()
        }
    }

    override fun startReceiver() {
        stopReceiver()
        _localIpAddress.value = discoveryManager.getLocalIpv4Address()

        serverJob = scope.launch {
            var boundPort = preferences.listenPort
            val ss = try {
                ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = preferences.socketBufferKb * 1024
                    bind(InetSocketAddress(boundPort))
                }
            } catch (_: IOException) {
                // Fallback to any available ephemeral port if preferred port is busy
                ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = preferences.socketBufferKb * 1024
                    bind(InetSocketAddress(0))
                }.also { boundPort = it.localPort }
            }

            serverSocket = ss
            _activePort.value = boundPort
            _isListening.value = true
            discoveryManager.registerService(preferences.deviceName, boundPort)

            try {
                while (!ss.isClosed) {
                    val client = ss.accept()
                    scope.launch {
                        handleIncomingSocket(client)
                    }
                }
            } catch (_: IOException) {
                // Socket closed normally during stopReceiver()
            } finally {
                _isListening.value = false
            }
        }
    }

    override fun stopReceiver() {
        discoveryManager.unregisterService()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
            // Ignore
        }
        serverSocket = null
        serverJob?.cancel()
        serverJob = null
        _isListening.value = false
    }

    override fun refreshDiscovery() {
        _localIpAddress.value = discoveryManager.getLocalIpv4Address()
        discoveryManager.refresh()
    }

    override fun resolveIncomingRequest(accepted: Boolean) {
        pendingApprovalDeferred?.complete(accepted)
        pendingApprovalDeferred = null
        _incomingRequest.value = null
    }

    override fun sendFiles(peer: PeerDevice, files: List<OutgoingFile>) {
        if (files.isEmpty()) return
        if (_activeTransfer.value.isActive) return

        cancelRequested.set(false)
        activeTransferJob = scope.launch {
            performSendSession(
                peer = peer,
                files = files,
                isLoopback = false
            )
        }
    }

    /**
     * Runs a real end-to-end encrypted transfer over TCP loopback (127.0.0.1)
     * using this device's live ServerSocket, ECDH P-256 handshake, HKDF-SHA256,
     * AES-256-GCM frame encryption, and SHA-256 verification.
     */
    override fun runLoopbackSelfTest(payloadMegabytes: Int) {
        if (_activeTransfer.value.isActive) return
        if (!_isListening.value) {
            startReceiver()
        }

        cancelRequested.set(false)
        activeTransferJob = scope.launch {
            var retries = 0
            while (!_isListening.value && retries < 20) {
                delay(50)
                retries++
            }
            val port = _activePort.value
            val totalBytes = payloadMegabytes.coerceIn(2, 64) * 1024L * 1024L
            val testFile = OutgoingFile(
                id = UUID.randomUUID().toString(),
                name = "cipherbeam_loopback_${payloadMegabytes}MB.bin",
                sizeBytes = totalBytes,
                mimeType = "application/octet-stream",
                syntheticBytes = totalBytes
            )
            val selfPeer = PeerDevice(
                id = "loopback-self",
                name = "${preferences.deviceName} (Loopback)",
                host = "127.0.0.1",
                port = port,
                isManual = true
            )
            performSendSession(
                peer = selfPeer,
                files = listOf(testFile),
                isLoopback = true
            )
        }
    }

    override fun cancelCurrentTransfer() {
        cancelRequested.set(true)
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null
        _incomingRequest.value = null
        try {
            activeSocket?.close()
        } catch (_: Exception) {
            // Ignore
        }
        activeTransferJob?.cancel()
        _activeTransfer.update { current ->
            if (current.isActive) {
                current.copy(
                    status = TransferStatus.CANCELLED,
                    bytesPerSecond = 0.0,
                    etaSeconds = null,
                    statusMessage = "Transfer cancelled"
                )
            } else current
        }
    }

    override fun dismissTerminalState() {
        if (_activeTransfer.value.isTerminal) {
            _activeTransfer.value = ActiveTransferState()
        }
    }

    override fun shutdown() {
        cancelCurrentTransfer()
        stopReceiver()
        discoveryManager.shutdown()
        scope.cancel()
    }

    private suspend fun performSendSession(
        peer: PeerDevice,
        files: List<OutgoingFile>,
        isLoopback: Boolean
    ) {
        val sessionId = UUID.randomUUID().toString().take(8)
        val grandTotalBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val direction = if (isLoopback) TransferDirection.LOOPBACK else TransferDirection.SENT
        val startTime = System.currentTimeMillis()
        var emaBps = 0.0
        var peakBps = 0.0
        var lastUiTick = 0L
        var totalSent = 0L
        var verificationCode = ""
        var cipherSuite = "ECDH P-256 · HKDF-SHA256 · AES-256-GCM"
        var lastShaPrefix = ""
        val speedSamples = ArrayDeque<Float>()

        _activeTransfer.value = ActiveTransferState(
            sessionId = sessionId,
            status = TransferStatus.CONNECTING,
            direction = direction,
            peerName = peer.name,
            peerEndpoint = peer.endpoint,
            currentFileName = files.first().name,
            currentFileIndex = 1,
            totalFiles = files.size,
            grandTotalBytes = grandTotalBytes,
            isLoopback = isLoopback,
            statusMessage = "Connecting to ${peer.endpoint}..."
        )

        var socket: Socket? = null
        try {
            socket = Socket()
            activeSocket = socket
            socket.tcpNoDelay = true
            socket.sendBufferSize = preferences.socketBufferKb * 1024
            socket.receiveBufferSize = preferences.socketBufferKb * 1024
            socket.connect(InetSocketAddress(peer.host, peer.port), 10_000)
            socket.soTimeout = 60_000

            val bufferBytes = (preferences.socketBufferKb * 1024).coerceIn(64 * 1024, 1024 * 1024)
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), bufferBytes))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), bufferBytes))

            // 1. Ephemeral ECDH P-256 Key Exchange
            _activeTransfer.update {
                it.copy(
                    status = TransferStatus.HANDSHAKING,
                    statusMessage = "Negotiating ECDH P-256 keys..."
                )
            }
            val keyExchange = EphemeralKeyExchange()
            val salt = ByteArray(32).also { secureRandom.nextBytes(it) }
            val clientHello = JSONObject()
                .put("version", TransferProtocol.PROTOCOL_VERSION)
                .put("deviceName", preferences.deviceName)
                .put("pubKey", keyExchange.publicKeyBase64)
                .put("salt", android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP))
                .put("loopback", isLoopback)
            TransferProtocol.writePlainHandshake(output, TransferProtocol.FrameType.CLIENT_HELLO, clientHello)

            val (helloType, serverHello) = TransferProtocol.readPlainHandshake(input)
            if (helloType != TransferProtocol.FrameType.SERVER_HELLO) {
                throw IOException("Unexpected handshake response from peer.")
            }
            val serverPubKey = serverHello.getString("pubKey")
            val serverDeviceName = serverHello.optString("deviceName", peer.name)
            val cipher: SessionCipher = keyExchange.deriveSessionCipher(
                peerPublicKeyBase64 = serverPubKey,
                isInitiator = true,
                sessionSalt = salt
            )
            verificationCode = cipher.verificationCode
            cipherSuite = cipher.cipherSuiteLabel

            // 2. Send encrypted manifest & wait for peer approval
            val metaList = files.map {
                IncomingFileMetadata(it.id, it.name, it.sizeBytes, it.mimeType)
            }
            val manifestJson = TransferProtocol.buildManifestJson(
                sessionId = sessionId,
                senderName = preferences.deviceName,
                files = metaList,
                isLoopback = isLoopback
            )
            TransferProtocol.writeEncryptedJson(output, cipher, TransferProtocol.FrameType.TRANSFER_MANIFEST, manifestJson)

            _activeTransfer.update {
                it.copy(
                    peerName = if (isLoopback) peer.name else serverDeviceName,
                    status = TransferStatus.AWAITING_APPROVAL,
                    verificationCode = verificationCode,
                    cipherSuite = cipherSuite,
                    statusMessage = "Waiting for peer to accept (SAS $verificationCode)..."
                )
            }

            val (decisionType, decisionJson) = TransferProtocol.readEncryptedJson(input, cipher)
            if (decisionType != TransferProtocol.FrameType.TRANSFER_ACCEPT) {
                val reason = decisionJson.optString("reason", "Transfer declined by peer.")
                throw IOException(reason)
            }

            // 3. Stream encrypted file chunks
            val chunkSize = (preferences.chunkSizeKb * 1024).coerceIn(32 * 1024, 512 * 1024)
            val readBuffer = ByteArray(chunkSize)
            val transferStart = System.currentTimeMillis()
            var lastSampleBytes = 0L
            var lastSampleTime = transferStart

            files.forEachIndexed { index, outgoingFile ->
                if (cancelRequested.get()) throw CancellationException("Cancelled")

                val headerJson = JSONObject()
                    .put("id", outgoingFile.id)
                    .put("name", outgoingFile.name)
                    .put("size", outgoingFile.sizeBytes)
                    .put("mime", outgoingFile.mimeType)
                TransferProtocol.writeEncryptedJson(output, cipher, TransferProtocol.FrameType.FILE_HEADER, headerJson)

                _activeTransfer.update {
                    it.copy(
                        status = TransferStatus.TRANSFERRING,
                        currentFileIndex = index + 1,
                        currentFileName = outgoingFile.name,
                        fileBytesTransferred = 0L,
                        fileTotalBytes = outgoingFile.sizeBytes,
                        statusMessage = "Encrypting & beaming ${outgoingFile.name}..."
                    )
                }

                val digest = IntegrityDigest.newSha256()
                var fileSent = 0L

                if (outgoingFile.syntheticBytes != null) {
                    // Deterministic high-entropy pattern for real loopback encrypted socket test
                    val pattern = ByteArray(chunkSize)
                    secureRandom.nextBytes(pattern)
                    var remaining = outgoingFile.syntheticBytes
                    while (remaining > 0L) {
                        if (cancelRequested.get()) throw CancellationException("Cancelled")
                        val toSend = minOf(chunkSize.toLong(), remaining).toInt()
                        TransferProtocol.writeEncryptedFrame(
                            output,
                            cipher,
                            TransferProtocol.FrameType.FILE_CHUNK,
                            pattern,
                            toSend
                        )
                        digest.update(pattern, 0, toSend)
                        remaining -= toSend
                        fileSent += toSend
                        totalSent += toSend

                        val now = System.currentTimeMillis()
                        if (now - lastUiTick >= 90L || remaining == 0L) {
                            val dtSec = ((now - lastSampleTime).coerceAtLeast(1L)) / 1000.0
                            val dBytes = totalSent - lastSampleBytes
                            val instantBps = dBytes / dtSec
                            emaBps = if (emaBps <= 0.0) instantBps else (emaBps * 0.65 + instantBps * 0.35)
                            peakBps = maxOf(peakBps, instantBps)
                            lastSampleTime = now
                            lastSampleBytes = totalSent
                            lastUiTick = now

                            if (speedSamples.size >= 32) speedSamples.removeFirst()
                            speedSamples.addLast(emaBps.toFloat())

                            val remainingTotal = (grandTotalBytes - totalSent).coerceAtLeast(0L)
                            val eta = if (emaBps > 1.0) (remainingTotal / emaBps).toLong() else null
                            _activeTransfer.update {
                                it.copy(
                                    fileBytesTransferred = fileSent,
                                    totalBytesTransferred = totalSent,
                                    bytesPerSecond = emaBps,
                                    peakBytesPerSecond = peakBps,
                                    etaSeconds = eta,
                                    elapsedMillis = now - transferStart,
                                    speedSamples = speedSamples.toList()
                                )
                            }
                        }
                    }
                } else {
                    val uri = outgoingFile.uri ?: throw IOException("Missing file URI for ${outgoingFile.name}")
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        while (true) {
                            if (cancelRequested.get()) throw CancellationException("Cancelled")
                            val read = stream.read(readBuffer)
                            if (read <= 0) break
                            TransferProtocol.writeEncryptedFrame(
                                output,
                                cipher,
                                TransferProtocol.FrameType.FILE_CHUNK,
                                readBuffer,
                                read
                            )
                            digest.update(readBuffer, 0, read)
                            fileSent += read
                            totalSent += read

                            val now = System.currentTimeMillis()
                            if (now - lastUiTick >= 90L) {
                                val dtSec = ((now - lastSampleTime).coerceAtLeast(1L)) / 1000.0
                                val dBytes = totalSent - lastSampleBytes
                                val instantBps = dBytes / dtSec
                                emaBps = if (emaBps <= 0.0) instantBps else (emaBps * 0.65 + instantBps * 0.35)
                                peakBps = maxOf(peakBps, instantBps)
                                lastSampleTime = now
                                lastSampleBytes = totalSent
                                lastUiTick = now

                                if (speedSamples.size >= 32) speedSamples.removeFirst()
                                speedSamples.addLast(emaBps.toFloat())

                                val remainingTotal = (grandTotalBytes - totalSent).coerceAtLeast(0L)
                                val eta = if (emaBps > 1.0) (remainingTotal / emaBps).toLong() else null
                                _activeTransfer.update {
                                    it.copy(
                                        fileBytesTransferred = fileSent,
                                        totalBytesTransferred = totalSent,
                                        bytesPerSecond = emaBps,
                                        peakBytesPerSecond = peakBps,
                                        etaSeconds = eta,
                                        elapsedMillis = now - transferStart,
                                        speedSamples = speedSamples.toList()
                                    )
                                }
                            }
                        }
                    } ?: throw IOException("Unable to read ${outgoingFile.name}")
                }

                output.flush()
                val shaHex = digest.digest().toHexString()
                lastShaPrefix = shaHex.take(12).uppercase()
                TransferProtocol.writeEncryptedJson(
                    output,
                    cipher,
                    TransferProtocol.FrameType.FILE_COMPLETE,
                    JSONObject().put("sha256", shaHex)
                )
            }

            _activeTransfer.update {
                it.copy(
                    status = TransferStatus.VERIFYING,
                    statusMessage = "Verifying SHA-256 checksum with peer..."
                )
            }

            val (doneType, doneJson) = TransferProtocol.readEncryptedJson(input, cipher)
            if (doneType != TransferProtocol.FrameType.BATCH_COMPLETE) {
                throw IOException(doneJson.optString("reason", "Integrity check did not confirm."))
            }

            val verified = doneJson.optBoolean("verified", true)
            val totalElapsed = (System.currentTimeMillis() - transferStart).coerceAtLeast(1L)
            val averageBps = totalSent / (totalElapsed / 1000.0)

            _activeTransfer.update {
                it.copy(
                    status = TransferStatus.COMPLETED,
                    totalBytesTransferred = totalSent,
                    grandTotalBytes = maxOf(grandTotalBytes, totalSent),
                    fileBytesTransferred = it.fileTotalBytes,
                    bytesPerSecond = averageBps,
                    peakBytesPerSecond = maxOf(peakBps, averageBps),
                    etaSeconds = 0L,
                    elapsedMillis = totalElapsed,
                    sha256Verified = verified,
                    lastSha256Prefix = lastShaPrefix,
                    statusMessage = if (isLoopback) {
                        "Loopback E2EE test passed · SHA-256 verified"
                    } else {
                        "Encrypted transfer complete · SHA-256 verified"
                    }
                )
            }

            onRecordCompleted(
                CompletedTransferRecord(
                    sessionId = sessionId,
                    direction = direction,
                    peerName = _activeTransfer.value.peerName,
                    peerEndpoint = peer.endpoint,
                    fileName = if (files.size == 1) files.first().name else "${files.first().name} +${files.size - 1} more",
                    fileCount = files.size,
                    totalBytes = totalSent,
                    averageBytesPerSecond = averageBps,
                    elapsedMillis = totalElapsed,
                    status = TransferStatus.COMPLETED,
                    cipherSuite = cipherSuite,
                    verificationCode = verificationCode,
                    sha256Prefix = lastShaPrefix,
                    sha256Verified = verified,
                    savedFilePath = null,
                    mimeType = files.first().mimeType
                )
            )
        } catch (_: CancellationException) {
            onRecordCompleted(
                CompletedTransferRecord(
                    sessionId = sessionId,
                    direction = direction,
                    peerName = peer.name,
                    peerEndpoint = peer.endpoint,
                    fileName = files.first().name,
                    fileCount = files.size,
                    totalBytes = totalSent,
                    averageBytesPerSecond = emaBps,
                    elapsedMillis = (System.currentTimeMillis() - startTime).coerceAtLeast(1L),
                    status = TransferStatus.CANCELLED,
                    cipherSuite = cipherSuite,
                    verificationCode = verificationCode,
                    sha256Prefix = lastShaPrefix,
                    sha256Verified = false,
                    savedFilePath = null,
                    mimeType = files.first().mimeType
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Send transfer failed", e)
            val errorMsg = e.message?.takeIf { it.isNotBlank() } ?: "Connection error while sending."
            _activeTransfer.update {
                it.copy(
                    status = if (cancelRequested.get()) TransferStatus.CANCELLED else TransferStatus.FAILED,
                    bytesPerSecond = 0.0,
                    etaSeconds = null,
                    errorMessage = errorMsg,
                    statusMessage = errorMsg
                )
            }
            onRecordCompleted(
                CompletedTransferRecord(
                    sessionId = sessionId,
                    direction = direction,
                    peerName = peer.name,
                    peerEndpoint = peer.endpoint,
                    fileName = files.first().name,
                    fileCount = files.size,
                    totalBytes = totalSent,
                    averageBytesPerSecond = emaBps,
                    elapsedMillis = (System.currentTimeMillis() - startTime).coerceAtLeast(1L),
                    status = TransferStatus.FAILED,
                    cipherSuite = cipherSuite,
                    verificationCode = verificationCode,
                    sha256Prefix = lastShaPrefix,
                    sha256Verified = false,
                    savedFilePath = null,
                    mimeType = files.first().mimeType
                )
            )
        } finally {
            activeSocket = null
            try {
                socket?.close()
            } catch (_: Exception) {
                // Ignore
            }
        }
    }

    private suspend fun handleIncomingSocket(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        var isLoopbackConnection = false
        val startTime = System.currentTimeMillis()
        var emaBps = 0.0
        var peakBps = 0.0
        var totalReceived = 0L
        var sessionId = UUID.randomUUID().toString().take(8)
        var senderName = remoteIp
        var firstFileName = "received_file"
        var firstMimeType = "application/octet-stream"
        var fileCount = 0
        var lastSavedPath: String? = null
        var lastShaPrefix = ""
        var verificationCode = ""
        var cipherSuite = "ECDH P-256 · HKDF-SHA256 · AES-256-GCM"
        val speedSamples = ArrayDeque<Float>()
        var tempFile: File? = null

        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 60_000
            val bufferBytes = (preferences.socketBufferKb * 1024).coerceIn(64 * 1024, 1024 * 1024)
            socket.receiveBufferSize = bufferBytes
            socket.sendBufferSize = bufferBytes

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), bufferBytes))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), bufferBytes))

            val (helloType, clientHello) = TransferProtocol.readPlainHandshake(input)
            if (helloType != TransferProtocol.FrameType.CLIENT_HELLO) {
                throw IOException("Invalid client hello.")
            }

            senderName = clientHello.optString("deviceName", remoteIp)
            isLoopbackConnection = clientHello.optBoolean("loopback", false) &&
                (remoteIp == "127.0.0.1" || remoteIp == "::1")
            val clientPubKey = clientHello.getString("pubKey")
            val salt = android.util.Base64.decode(clientHello.getString("salt"), android.util.Base64.NO_WRAP)

            val keyExchange = EphemeralKeyExchange()
            val serverHello = JSONObject()
                .put("version", TransferProtocol.PROTOCOL_VERSION)
                .put("deviceName", preferences.deviceName)
                .put("pubKey", keyExchange.publicKeyBase64)
            TransferProtocol.writePlainHandshake(output, TransferProtocol.FrameType.SERVER_HELLO, serverHello)

            val cipher = keyExchange.deriveSessionCipher(
                peerPublicKeyBase64 = clientPubKey,
                isInitiator = false,
                sessionSalt = salt
            )
            verificationCode = cipher.verificationCode
            cipherSuite = cipher.cipherSuiteLabel

            val (manifestType, manifestJson) = TransferProtocol.readEncryptedJson(input, cipher)
            if (manifestType != TransferProtocol.FrameType.TRANSFER_MANIFEST) {
                throw IOException("Expected encrypted manifest.")
            }

            sessionId = manifestJson.optString("sessionId", sessionId)
            val files = TransferProtocol.parseManifestFiles(manifestJson)
            fileCount = files.size
            val grandTotalBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            firstFileName = files.firstOrNull()?.name ?: "received_file"
            firstMimeType = files.firstOrNull()?.mimeType ?: "application/octet-stream"

            val accepted = if (isLoopbackConnection || preferences.autoAcceptTransfers) {
                true
            } else {
                val deferred = CompletableDeferred<Boolean>()
                pendingApprovalDeferred = deferred
                _incomingRequest.value = IncomingTransferRequest(
                    sessionId = sessionId,
                    senderName = senderName,
                    senderIp = remoteIp,
                    files = files,
                    totalBytes = grandTotalBytes,
                    verificationCode = verificationCode,
                    cipherSuite = cipherSuite
                )
                deferred.await()
            }

            if (!accepted) {
                TransferProtocol.writeEncryptedJson(
                    output,
                    cipher,
                    TransferProtocol.FrameType.TRANSFER_DECLINE,
                    JSONObject().put("reason", "Receiver declined the transfer.")
                )
                return
            }

            TransferProtocol.writeEncryptedJson(
                output,
                cipher,
                TransferProtocol.FrameType.TRANSFER_ACCEPT,
                JSONObject().put("ok", true)
            )

            // For loopback self-test, let the initiator drive UI telemetry so cards don't fight.
            if (!isLoopbackConnection) {
                activeSocket = socket
                _activeTransfer.value = ActiveTransferState(
                    sessionId = sessionId,
                    status = TransferStatus.TRANSFERRING,
                    direction = TransferDirection.RECEIVED,
                    peerName = senderName,
                    peerEndpoint = "$remoteIp:${socket.port}",
                    currentFileName = firstFileName,
                    currentFileIndex = 1,
                    totalFiles = fileCount,
                    grandTotalBytes = grandTotalBytes,
                    verificationCode = verificationCode,
                    cipherSuite = cipherSuite,
                    statusMessage = "Decrypting & saving incoming files..."
                )
            }

            val receiveDir = FileStorageHelper.getReceiveDirectory(context)
            var lastSampleTime = System.currentTimeMillis()
            var lastSampleBytes = 0L
            var lastUiTick = 0L
            var allVerified = true

            for (index in files.indices) {
                val (headerType, headerJson) = TransferProtocol.readEncryptedJson(input, cipher)
                if (headerType != TransferProtocol.FrameType.FILE_HEADER) {
                    throw IOException("Expected encrypted file header.")
                }
                val fileName = headerJson.optString("name", "received_$index")
                val expectedSize = headerJson.optLong("size", 0L)
                val mime = headerJson.optString("mime", "application/octet-stream")
                val digest = IntegrityDigest.newSha256()

                val targetFile = if (!isLoopbackConnection) {
                    FileStorageHelper.createUniqueDestinationFile(receiveDir, fileName)
                } else null
                tempFile = targetFile?.let { File(receiveDir, ".${it.name}.part") }
                val fileOut = tempFile?.let { BufferedOutputStream(FileOutputStream(it), bufferBytes) }

                var fileReceived = 0L
                var expectedShaHex = ""

                try {
                    while (true) {
                        val (frameType, payload) = TransferProtocol.readEncryptedFrame(input, cipher)
                        when (frameType) {
                            TransferProtocol.FrameType.FILE_CHUNK -> {
                                digest.update(payload)
                                fileOut?.write(payload)
                                fileReceived += payload.size
                                totalReceived += payload.size

                                if (!isLoopbackConnection) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastUiTick >= 90L) {
                                        val dtSec = ((now - lastSampleTime).coerceAtLeast(1L)) / 1000.0
                                        val dBytes = totalReceived - lastSampleBytes
                                        val instantBps = dBytes / dtSec
                                        emaBps = if (emaBps <= 0.0) instantBps else (emaBps * 0.65 + instantBps * 0.35)
                                        peakBps = maxOf(peakBps, instantBps)
                                        lastSampleTime = now
                                        lastSampleBytes = totalReceived
                                        lastUiTick = now

                                        if (speedSamples.size >= 32) speedSamples.removeFirst()
                                        speedSamples.addLast(emaBps.toFloat())

                                        val remaining = (grandTotalBytes - totalReceived).coerceAtLeast(0L)
                                        val eta = if (emaBps > 1.0) (remaining / emaBps).toLong() else null
                                        _activeTransfer.update {
                                            it.copy(
                                                currentFileIndex = index + 1,
                                                currentFileName = fileName,
                                                fileBytesTransferred = fileReceived,
                                                fileTotalBytes = expectedSize,
                                                totalBytesTransferred = totalReceived,
                                                bytesPerSecond = emaBps,
                                                peakBytesPerSecond = peakBps,
                                                etaSeconds = eta,
                                                elapsedMillis = now - startTime,
                                                speedSamples = speedSamples.toList()
                                            )
                                        }
                                    }
                                }
                            }
                            TransferProtocol.FrameType.FILE_COMPLETE -> {
                                val json = JSONObject(String(payload, Charsets.UTF_8))
                                expectedShaHex = json.optString("sha256", "")
                                break
                            }
                            TransferProtocol.FrameType.CANCEL -> {
                                throw CancellationException("Sender cancelled transfer")
                            }
                            else -> throw IOException("Unexpected frame type: $frameType")
                        }
                    }
                    fileOut?.flush()
                } finally {
                    fileOut?.close()
                }

                val actualShaHex = digest.digest().toHexString()
                lastShaPrefix = actualShaHex.take(12).uppercase()
                if (expectedShaHex.isNotBlank() && !expectedShaHex.equals(actualShaHex, ignoreCase = true)) {
                    allVerified = false
                    tempFile?.delete()
                    throw SecurityException("SHA-256 integrity verification failed for $fileName")
                }

                if (targetFile != null && tempFile != null) {
                    if (tempFile.renameTo(targetFile)) {
                        lastSavedPath = targetFile.absolutePath
                        firstMimeType = mime
                    } else {
                        lastSavedPath = tempFile.absolutePath
                    }
                    tempFile = null
                }
            }

            TransferProtocol.writeEncryptedJson(
                output,
                cipher,
                TransferProtocol.FrameType.BATCH_COMPLETE,
                JSONObject().put("verified", allVerified)
            )

            if (!isLoopbackConnection) {
                val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
                val avgBps = totalReceived / (elapsed / 1000.0)
                _activeTransfer.update {
                    it.copy(
                        status = TransferStatus.COMPLETED,
                        totalBytesTransferred = totalReceived,
                        grandTotalBytes = maxOf(grandTotalBytes, totalReceived),
                        bytesPerSecond = avgBps,
                        peakBytesPerSecond = maxOf(peakBps, avgBps),
                        etaSeconds = 0L,
                        elapsedMillis = elapsed,
                        sha256Verified = allVerified,
                        lastSha256Prefix = lastShaPrefix,
                        savedFilePath = lastSavedPath,
                        savedFileMimeType = firstMimeType,
                        statusMessage = "Received & SHA-256 verified · Saved to CipherBeam"
                    )
                }

                onRecordCompleted(
                    CompletedTransferRecord(
                        sessionId = sessionId,
                        direction = TransferDirection.RECEIVED,
                        peerName = senderName,
                        peerEndpoint = "$remoteIp:${socket.port}",
                        fileName = if (fileCount == 1) firstFileName else "$firstFileName +${fileCount - 1} more",
                        fileCount = fileCount,
                        totalBytes = totalReceived,
                        averageBytesPerSecond = avgBps,
                        elapsedMillis = elapsed,
                        status = TransferStatus.COMPLETED,
                        cipherSuite = cipherSuite,
                        verificationCode = verificationCode,
                        sha256Prefix = lastShaPrefix,
                        sha256Verified = allVerified,
                        savedFilePath = lastSavedPath,
                        mimeType = firstMimeType
                    )
                )
            }
        } catch (e: Exception) {
            tempFile?.delete()
            if (!isLoopbackConnection) {
                Log.w(TAG, "Incoming transfer failed", e)
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "Incoming transfer interrupted."
                _activeTransfer.update {
                    it.copy(
                        status = TransferStatus.FAILED,
                        bytesPerSecond = 0.0,
                        etaSeconds = null,
                        errorMessage = msg,
                        statusMessage = msg
                    )
                }
            }
        } finally {
            if (!isLoopbackConnection) {
                activeSocket = null
                _incomingRequest.value = null
            }
            try {
                socket.close()
            } catch (_: Exception) {
                // Ignore
            }
        }
    }

    companion object {
        private const val TAG = "KotlinLanTransferEngine"
    }
}
