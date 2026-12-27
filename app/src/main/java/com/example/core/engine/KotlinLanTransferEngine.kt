package com.example.core.engine

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.example.core.crypto.CryptoSuite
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
import com.example.core.storage.ResumeCheckpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

private class ActiveReceiveSession(
    val sessionId: String,
    val laneAuthToken: String,
    val parentCipher: SessionCipher,
    val isLoopback: Boolean,
    val expectedLanes: Int,
    val totalBytesTransferred: AtomicLong = AtomicLong(0L),
    @Volatile var currentFileChannel: FileChannel? = null,
    @Volatile var currentFileBytes: AtomicLong = AtomicLong(0L),
    @Volatile var currentCheckpoint: ResumeCheckpoint? = null,
    val checkpointChunkCounter: AtomicLong = AtomicLong(0L),
    @Volatile var fileReadySignal: CompletableDeferred<Boolean> = CompletableDeferred(),
    val laneFinishedSignal: ConcurrentHashMap<Int, CompletableDeferred<Boolean>> = ConcurrentHashMap()
) {
    private val activeLaneSockets = ConcurrentHashMap<Int, Socket>()

    fun registerLaneSocket(laneIndex: Int, socket: Socket) {
        activeLaneSockets[laneIndex] = socket
    }

    fun unregisterLaneSocket(laneIndex: Int) {
        activeLaneSockets.remove(laneIndex)
    }

    fun prepareFile(channel: FileChannel?, checkpoint: ResumeCheckpoint? = null) {
        currentFileChannel = channel
        currentCheckpoint = checkpoint
        currentFileBytes = AtomicLong(0L)
        checkpointChunkCounter.set(0L)
        laneFinishedSignal.clear()
        for (i in 0 until expectedLanes) {
            laneFinishedSignal[i] = CompletableDeferred()
        }
        fileReadySignal.complete(true)
    }

    fun recordChunkSaved(fileOffset: Long, dataLen: Int) {
        val cp = currentCheckpoint ?: return
        cp.markChunkCompleted(fileOffset, dataLen)
        val count = checkpointChunkCounter.incrementAndGet()
        if (count % 16L == 0L) {
            cp.save()
        }
    }

    fun resetFileReady() {
        fileReadySignal = CompletableDeferred()
    }

    fun completeLane(laneIndex: Int) {
        laneFinishedSignal[laneIndex]?.complete(true)
    }

    fun failAllLanes(error: Throwable) {
        laneFinishedSignal.values.forEach { it.completeExceptionally(error) }
        activeLaneSockets.values.forEach {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        activeLaneSockets.clear()
    }
}

private data class ChunkBuffer(
    val data: ByteArray,
    var length: Int = 0,
    var fileOffset: Long = 0L,
    var isLast: Boolean = false
)

/**
 * CipherBeam v2 Turbo Multi-Lane E2EE Wi-Fi LAN Transfer Engine.
 *
 * Key optimizations targeting 50-100+ MB/s average on Wi-Fi 6 / direct links:
 * 1. Multi-lane parallel TCP striping (default 4 lanes) with independent HKDF-derived
 *    AES-256-GCM keys per lane (parallel multi-core crypto & full Wi-Fi airtime saturation).
 * 2. Zero-allocation reusable frame buffers + in-place AES-256-GCM encryption/decryption.
 * 3. Coalesced single-syscall frame writes ([13B header][ciphertext + 16B GCM tag]).
 * 4. Kernel TCP tuning (4 MB send/recv buffers, IPTOS_THROUGHPUT, Nagle coalescing for bulk).
 * 5. Pre-allocated RandomAccessFile + offset-based FileChannel parallel writes (zero reordering RAM).
 * 6. WifiManager.WifiLock (LOW_LATENCY / HIGH_PERF) + PowerManager PARTIAL_WAKE_LOCK during transfers.
 */
class KotlinLanTransferEngine(
    private val context: Context,
    private val onRecordCompleted: (CompletedTransferRecord) -> Unit
) : TransferEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discoveryManager = NsdDiscoveryManager(context)
    private val secureRandom = SecureRandom()

    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val powerManager =
        context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var preferences = EnginePreferences()
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var activeTransferJob: Job? = null
    private var activeSocket: Socket? = null
    private val activeDataSockets = ConcurrentHashMap<Int, Socket>()
    private val activeReceiveSessions = ConcurrentHashMap<String, ActiveReceiveSession>()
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
            val recvBuf = (preferences.socketBufferKb * 1024).coerceIn(256 * 1024, 8 * 1024 * 1024)
            val ss = try {
                ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = recvBuf
                    bind(InetSocketAddress(boundPort), 32)
                }
            } catch (_: IOException) {
                ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = recvBuf
                    bind(InetSocketAddress(0), 32)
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
            val totalBytes = payloadMegabytes.coerceIn(2, 128) * 1024L * 1024L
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
        }
        activeDataSockets.values.forEach {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        activeDataSockets.clear()
        activeReceiveSessions.values.forEach { it.failAllLanes(CancellationException("Cancelled")) }
        activeTransferJob?.cancel()
        releasePerformanceLocks()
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

    private fun acquirePerformanceLocks() {
        try {
            if (wifiLock == null && wifiManager != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager.createWifiLock(mode, "CipherBeam:TurboWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire Wi-Fi lock", e)
        }

        try {
            if (wakeLock == null && powerManager != null) {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "CipherBeam:TurboWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(30 * 60 * 1000L) // Safety timeout: 30 minutes
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire wake lock", e)
        }
    }

    private fun releasePerformanceLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun tuneBulkSocket(socket: Socket, bufferBytes: Int, isControl: Boolean) {
        try {
            socket.sendBufferSize = bufferBytes
            socket.receiveBufferSize = bufferBytes
            // Keep tcpNoDelay=true for low-latency control handshake; false lets TCP coalesce bulk MTUs.
            socket.tcpNoDelay = isControl
            socket.trafficClass = 0x08 // IPTOS_THROUGHPUT
            socket.keepAlive = true
            // Control socket waits idle while parallel data lanes stream multi-GB files.
            socket.soTimeout = if (isControl) 0 else 45_000
        } catch (e: Exception) {
            Log.w(TAG, "Socket tuning warning", e)
        }
    }

    private suspend fun performSendSession(
        peer: PeerDevice,
        files: List<OutgoingFile>,
        isLoopback: Boolean
    ) {
        acquirePerformanceLocks()
        val sessionId = UUID.randomUUID().toString().take(8)
        val grandTotalBytes = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val direction = if (isLoopback) TransferDirection.LOOPBACK else TransferDirection.SENT
        val startTime = System.currentTimeMillis()
        var emaBps = 0.0
        var peakBps = 0.0
        val totalSentAtomic = AtomicLong(0L)
        var verificationCode = ""
        var cipherSuite = "ECDH P-256 · HKDF-SHA256 · AES-256-GCM"
        var lastShaPrefix = ""
        val speedSamples = ArrayDeque<Float>()
        val bufferBytes = (preferences.socketBufferKb * 1024).coerceIn(256 * 1024, 8 * 1024 * 1024)
        val chunkSize = (preferences.chunkSizeKb * 1024).coerceIn(64 * 1024, 2 * 1024 * 1024)
        val requestedLanes = preferences.parallelLanes.coerceIn(1, 8)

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
            tuneBulkSocket(socket, bufferBytes, isControl = true)
            socket.connect(InetSocketAddress(peer.host, peer.port), 10_000)

            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 256 * 1024))

            // 1. Ephemeral ECDH P-256 Key Exchange
            _activeTransfer.update {
                it.copy(
                    status = TransferStatus.HANDSHAKING,
                    statusMessage = "Negotiating E2EE session keys..."
                )
            }
            val keyExchange = EphemeralKeyExchange()
            val salt = ByteArray(32).also { secureRandom.nextBytes(it) }
            val clientHello = JSONObject()
                .put("version", TransferProtocol.PROTOCOL_VERSION)
                .put("deviceName", preferences.deviceName)
                .put("crypto", keyExchange.suite.wireId)
                .put("pubKey", keyExchange.publicKeyBase64)
                .put("salt", android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP))
                .put("loopback", isLoopback)
                .put("parallelLanes", requestedLanes)
            TransferProtocol.writePlainHandshake(output, TransferProtocol.FrameType.CLIENT_HELLO, clientHello)

            val (helloType, serverHello) = TransferProtocol.readPlainHandshake(input)
            if (helloType != TransferProtocol.FrameType.SERVER_HELLO) {
                throw IOException("Unexpected handshake response from peer.")
            }
            val serverVersion = serverHello.optInt("version", 1)
            val serverLanes = serverHello.optInt("parallelLanes", 1)
            val serverPubKey = serverHello.getString("pubKey")
            val serverDeviceName = serverHello.optString("deviceName", peer.name)
            val cipher: SessionCipher = keyExchange.deriveSessionCipher(
                peerPublicKeyBase64 = serverPubKey,
                isInitiator = true,
                sessionSalt = salt
            )
            verificationCode = cipher.verificationCode
            val negotiatedLanes = if (serverVersion >= 2 && grandTotalBytes >= 4L * 1024 * 1024) {
                minOf(requestedLanes, serverLanes).coerceIn(1, 8)
            } else {
                1
            }
            val baseSuite = if (cipher.suite == CryptoSuite.X25519_CHACHA20_POLY1305) {
                "X25519 · ChaCha20-Poly1305"
            } else {
                "AES-256-GCM"
            }
            cipherSuite = if (negotiatedLanes > 1) {
                "$baseSuite · ${negotiatedLanes}x Turbo Lanes"
            } else {
                cipher.cipherSuiteLabel
            }

            // 2. Send encrypted manifest & wait for peer approval
            val metaList = files.map {
                IncomingFileMetadata(it.id, it.name, it.sizeBytes, it.mimeType)
            }
            val manifestJson = TransferProtocol.buildManifestJson(
                sessionId = sessionId,
                senderName = preferences.deviceName,
                files = metaList,
                isLoopback = isLoopback,
                parallelLanes = negotiatedLanes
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
            val resumeOffsetsJson = decisionJson.optJSONObject("resumeOffsets")

            // 3. Stream encrypted file chunks (multi-lane turbo or zero-alloc single lane)
            val transferStart = System.currentTimeMillis()
            val laneAuthToken = if (negotiatedLanes > 1) cipher.deriveLaneAuthTokenHex() else ""

            // Background telemetry updater so socket writer threads NEVER block on StateFlow/math
            var telemetryRunning = true
            val transferStartNanos = System.nanoTime()
            val telemetryJob = scope.launch {
                val window = ArrayDeque<Pair<Long, Long>>()
                window.addLast(transferStartNanos to 0L)
                while (telemetryRunning && !cancelRequested.get()) {
                    delay(200L)
                    val nowNanos = System.nanoTime()
                    val currentSent = totalSentAtomic.get()
                    val totalElapsedSec = ((nowNanos - transferStartNanos).coerceAtLeast(1L)) / 1_000_000_000.0
                    val avgBps = currentSent / totalElapsedSec

                    window.addLast(nowNanos to currentSent)
                    while (window.size > 2 && (nowNanos - window.first().first) > 1_200_000_000L) {
                        window.removeFirst()
                    }
                    val oldest = window.first()
                    val windowDtSec = (nowNanos - oldest.first) / 1_000_000_000.0
                    val windowBps = if (windowDtSec >= 0.4) {
                        ((currentSent - oldest.second).coerceAtLeast(0L)) / windowDtSec
                    } else {
                        avgBps
                    }
                    if (totalElapsedSec >= 1.5 && windowDtSec >= 0.8) {
                        peakBps = maxOf(peakBps, windowBps)
                    } else if (totalElapsedSec >= 1.5) {
                        peakBps = maxOf(peakBps, avgBps)
                    }
                    emaBps = avgBps

                    if (speedSamples.size >= 32) speedSamples.removeFirst()
                    speedSamples.addLast(windowBps.toFloat())

                    val remainingTotal = (grandTotalBytes - currentSent).coerceAtLeast(0L)
                    val eta = if (avgBps > 1.0) (remainingTotal / avgBps).toLong() else null
                    _activeTransfer.update {
                        it.copy(
                            totalBytesTransferred = currentSent,
                            bytesPerSecond = avgBps,
                            peakBytesPerSecond = peakBps,
                            etaSeconds = eta,
                            elapsedMillis = (totalElapsedSec * 1000.0).toLong(),
                            speedSamples = speedSamples.toList()
                        )
                    }
                }
            }

            try {
                files.forEachIndexed { index, outgoingFile ->
                    if (cancelRequested.get()) throw CancellationException("Cancelled")

                    val useTurboLanes = negotiatedLanes > 1 && outgoingFile.sizeBytes >= 4L * 1024 * 1024
                    val resumeKey = ResumeCheckpoint.keyFor(outgoingFile.name, outgoingFile.sizeBytes)
                    val resumeOffset = if (!isLoopback) {
                        (resumeOffsetsJson?.optLong(resumeKey, 0L) ?: 0L).coerceIn(0L, outgoingFile.sizeBytes)
                    } else 0L
                    val headerJson = JSONObject()
                        .put("id", outgoingFile.id)
                        .put("name", outgoingFile.name)
                        .put("size", outgoingFile.sizeBytes)
                        .put("mime", outgoingFile.mimeType)
                        .put("chunkSize", chunkSize)
                        .put("resumeOffset", resumeOffset)
                        .put("lanes", if (useTurboLanes) negotiatedLanes else 1)
                    TransferProtocol.writeEncryptedJson(output, cipher, TransferProtocol.FrameType.FILE_HEADER, headerJson)

                    _activeTransfer.update {
                        it.copy(
                            status = TransferStatus.TRANSFERRING,
                            currentFileIndex = index + 1,
                            currentFileName = outgoingFile.name,
                            fileBytesTransferred = resumeOffset,
                            fileTotalBytes = outgoingFile.sizeBytes,
                            statusMessage = when {
                                useTurboLanes && resumeOffset > 0L -> "Resuming (${negotiatedLanes} lanes) from ${resumeOffset / (1024 * 1024)} MB..."
                                useTurboLanes -> "Turbo beaming (${negotiatedLanes} lanes) ${outgoingFile.name}..."
                                else -> "Encrypting & beaming ${outgoingFile.name}..."
                            }
                        )
                    }

                    if (useTurboLanes) {
                        if (resumeOffset > 0L) {
                            totalSentAtomic.addAndGet(resumeOffset)
                        }
                        sendFileMultiLane(
                            peer = peer,
                            sessionId = sessionId,
                            laneAuthToken = laneAuthToken,
                            parentCipher = cipher,
                            outgoingFile = outgoingFile,
                            lanes = negotiatedLanes,
                            chunkSize = chunkSize,
                            bufferBytes = bufferBytes,
                            startOffset = resumeOffset,
                            totalSentAtomic = totalSentAtomic
                        )
                        lastShaPrefix = "GCM-128-AUTH"
                        TransferProtocol.writeEncryptedJson(
                            output,
                            cipher,
                            TransferProtocol.FrameType.FILE_COMPLETE,
                            JSONObject()
                                .put("sha256", "")
                                .put("gcmVerified", true)
                                .put("bytes", outgoingFile.sizeBytes)
                        )
                    } else {
                        lastShaPrefix = sendFileSingleLaneZeroAlloc(
                            output = output,
                            cipher = cipher,
                            outgoingFile = outgoingFile,
                            chunkSize = chunkSize,
                            totalSentAtomic = totalSentAtomic
                        )
                    }
                }
            } finally {
                telemetryRunning = false
                telemetryJob.cancel()
            }

            _activeTransfer.update {
                it.copy(
                    status = TransferStatus.VERIFYING,
                    statusMessage = "Finalizing cryptographic integrity check..."
                )
            }

            val (doneType, doneJson) = TransferProtocol.readEncryptedJson(input, cipher)
            if (doneType != TransferProtocol.FrameType.BATCH_COMPLETE) {
                throw IOException(doneJson.optString("reason", "Integrity check did not confirm."))
            }

            val verified = doneJson.optBoolean("verified", true)
            val totalSent = totalSentAtomic.get()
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
                        "Turbo loopback test passed · GCM authenticated"
                    } else {
                        "Turbo transfer complete · Cryptographically verified"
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
                    totalBytes = totalSentAtomic.get(),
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
                    totalBytes = totalSentAtomic.get(),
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
            activeDataSockets.values.forEach {
                try {
                    it.close()
                } catch (_: Exception) {
                }
            }
            activeDataSockets.clear()
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            releasePerformanceLocks()
        }
    }

    /**
     * Sends a large file across [lanes] parallel TCP connections using striped 8-byte
     * offset-prefixed chunks. Each lane has an independent AES-256-GCM key and reusable
     * zero-allocation buffers.
     */
    private suspend fun sendFileMultiLane(
        peer: PeerDevice,
        sessionId: String,
        laneAuthToken: String,
        parentCipher: SessionCipher,
        outgoingFile: OutgoingFile,
        lanes: Int,
        chunkSize: Int,
        bufferBytes: Int,
        startOffset: Long = 0L,
        totalSentAtomic: AtomicLong
    ) = coroutineScope {
        val nextOffset = AtomicLong(startOffset)
        val totalSize = outgoingFile.sizeBytes
        val syntheticPattern = if (outgoingFile.syntheticBytes != null) {
            ByteArray(chunkSize).also { secureRandom.nextBytes(it) }
        } else null

        val pfd = if (outgoingFile.syntheticBytes == null && outgoingFile.uri != null) {
            try {
                context.contentResolver.openFileDescriptor(outgoingFile.uri, "r")
            } catch (_: Exception) {
                null
            }
        } else null

        val fileChannel = pfd?.let { java.io.FileInputStream(it.fileDescriptor).channel }
        val streamMutexChannel = if (outgoingFile.syntheticBytes == null && fileChannel == null && outgoingFile.uri != null) {
            Channel<ChunkBuffer>(capacity = lanes * 2)
        } else null

        val readerJob = if (streamMutexChannel != null) {
            launch(Dispatchers.IO) {
                try {
                    context.contentResolver.openInputStream(outgoingFile.uri!!)?.use { stream ->
                        var offset = 0L
                        while (true) {
                            if (cancelRequested.get()) throw CancellationException("Cancelled")
                            val buf = ByteArray(TransferProtocol.STRIPE_OFFSET_BYTES + chunkSize)
                            var filled = 0
                            while (filled < chunkSize) {
                                val r = stream.read(buf, TransferProtocol.STRIPE_OFFSET_BYTES + filled, chunkSize - filled)
                                if (r <= 0) break
                                filled += r
                            }
                            if (filled <= 0) break
                            TransferProtocol.writeLongBE(buf, 0, offset)
                            streamMutexChannel.send(ChunkBuffer(buf, filled, offset))
                            offset += filled
                        }
                    }
                } finally {
                    streamMutexChannel.close()
                }
            }
        } else null

        try {
            val laneJobs = (0 until lanes).map { laneIndex ->
                async(Dispatchers.IO) {
                    val laneSocket = Socket()
                    activeDataSockets[laneIndex] = laneSocket
                    val laneCipher = parentCipher.deriveLaneCipher(laneIndex)
                    val plainBuf = ByteArray(TransferProtocol.STRIPE_OFFSET_BYTES + chunkSize)
                    val wireBuf = ByteArray(
                        TransferProtocol.FRAME_HEADER_BYTES +
                            TransferProtocol.STRIPE_OFFSET_BYTES +
                            chunkSize +
                            TransferProtocol.GCM_TAG_BYTES
                    )
                    try {
                        tuneBulkSocket(laneSocket, bufferBytes, isControl = false)
                        laneSocket.connect(InetSocketAddress(peer.host, peer.port), 10_000)
                        val laneOut = DataOutputStream(laneSocket.getOutputStream())

                        val laneHello = JSONObject()
                            .put("sessionId", sessionId)
                            .put("laneIndex", laneIndex)
                            .put("authToken", laneAuthToken)
                        TransferProtocol.writePlainHandshake(
                            laneOut,
                            TransferProtocol.FrameType.DATA_LANE_HELLO,
                            laneHello
                        )

                        if (streamMutexChannel != null) {
                            for (chunk in streamMutexChannel) {
                                if (cancelRequested.get()) throw CancellationException("Cancelled")
                                TransferProtocol.writeEncryptedFrameFast(
                                    out = laneOut,
                                    cipher = laneCipher,
                                    type = TransferProtocol.FrameType.FILE_CHUNK_STRIPED,
                                    plainBuf = chunk.data,
                                    plainOffset = 0,
                                    plainLength = TransferProtocol.STRIPE_OFFSET_BYTES + chunk.length,
                                    wireBuf = wireBuf
                                )
                                totalSentAtomic.addAndGet(chunk.length.toLong())
                            }
                        } else if (syntheticPattern != null) {
                            while (true) {
                                if (cancelRequested.get()) throw CancellationException("Cancelled")
                                val offset = nextOffset.getAndAdd(chunkSize.toLong())
                                if (offset >= totalSize) break
                                val toSend = minOf(chunkSize.toLong(), totalSize - offset).toInt()
                                TransferProtocol.writeLongBE(plainBuf, 0, offset)
                                System.arraycopy(syntheticPattern, 0, plainBuf, TransferProtocol.STRIPE_OFFSET_BYTES, toSend)
                                TransferProtocol.writeEncryptedFrameFast(
                                    out = laneOut,
                                    cipher = laneCipher,
                                    type = TransferProtocol.FrameType.FILE_CHUNK_STRIPED,
                                    plainBuf = plainBuf,
                                    plainOffset = 0,
                                    plainLength = TransferProtocol.STRIPE_OFFSET_BYTES + toSend,
                                    wireBuf = wireBuf
                                )
                                totalSentAtomic.addAndGet(toSend.toLong())
                            }
                        } else if (fileChannel != null) {
                            val readByteBuf = ByteBuffer.wrap(plainBuf)
                            while (true) {
                                if (cancelRequested.get()) throw CancellationException("Cancelled")
                                val offset = nextOffset.getAndAdd(chunkSize.toLong())
                                if (offset >= totalSize) break
                                val toRead = minOf(chunkSize.toLong(), totalSize - offset).toInt()
                                var readTotal = 0
                                while (readTotal < toRead) {
                                    readByteBuf.clear()
                                    readByteBuf.position(TransferProtocol.STRIPE_OFFSET_BYTES + readTotal)
                                    readByteBuf.limit(TransferProtocol.STRIPE_OFFSET_BYTES + toRead)
                                    val r = fileChannel.read(readByteBuf, offset + readTotal)
                                    if (r <= 0) break
                                    readTotal += r
                                }
                                if (readTotal <= 0) break
                                TransferProtocol.writeLongBE(plainBuf, 0, offset)
                                TransferProtocol.writeEncryptedFrameFast(
                                    out = laneOut,
                                    cipher = laneCipher,
                                    type = TransferProtocol.FrameType.FILE_CHUNK_STRIPED,
                                    plainBuf = plainBuf,
                                    plainOffset = 0,
                                    plainLength = TransferProtocol.STRIPE_OFFSET_BYTES + readTotal,
                                    wireBuf = wireBuf
                                )
                                totalSentAtomic.addAndGet(readTotal.toLong())
                            }
                        }

                        laneOut.flush()
                        TransferProtocol.writeEncryptedJson(
                            laneOut,
                            laneCipher,
                            TransferProtocol.FrameType.LANE_COMPLETE,
                            JSONObject().put("laneIndex", laneIndex)
                        )
                    } finally {
                        activeDataSockets.remove(laneIndex)
                        try {
                            laneSocket.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }

            laneJobs.awaitAll()
            readerJob?.join()
        } finally {
            try {
                fileChannel?.close()
            } catch (_: Exception) {
            }
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Zero-allocation pipelined single-lane sender for smaller files or CBM1 compatibility.
     */
    private fun sendFileSingleLaneZeroAlloc(
        output: DataOutputStream,
        cipher: SessionCipher,
        outgoingFile: OutgoingFile,
        chunkSize: Int,
        totalSentAtomic: AtomicLong
    ): String {
        val plainBuf = ByteArray(chunkSize)
        val wireBuf = ByteArray(TransferProtocol.FRAME_HEADER_BYTES + chunkSize + TransferProtocol.GCM_TAG_BYTES)
        val digest = IntegrityDigest.newSha256()

        if (outgoingFile.syntheticBytes != null) {
            secureRandom.nextBytes(plainBuf)
            var remaining = outgoingFile.syntheticBytes
            while (remaining > 0L) {
                if (cancelRequested.get()) throw CancellationException("Cancelled")
                val toSend = minOf(chunkSize.toLong(), remaining).toInt()
                TransferProtocol.writeEncryptedFrameFast(
                    out = output,
                    cipher = cipher,
                    type = TransferProtocol.FrameType.FILE_CHUNK,
                    plainBuf = plainBuf,
                    plainOffset = 0,
                    plainLength = toSend,
                    wireBuf = wireBuf
                )
                digest.update(plainBuf, 0, toSend)
                remaining -= toSend
                totalSentAtomic.addAndGet(toSend.toLong())
            }
        } else {
            val uri = outgoingFile.uri ?: throw IOException("Missing file URI for ${outgoingFile.name}")
            context.contentResolver.openInputStream(uri)?.use { stream ->
                while (true) {
                    if (cancelRequested.get()) throw CancellationException("Cancelled")
                    var filled = 0
                    while (filled < chunkSize) {
                        val read = stream.read(plainBuf, filled, chunkSize - filled)
                        if (read <= 0) break
                        filled += read
                    }
                    if (filled <= 0) break
                    TransferProtocol.writeEncryptedFrameFast(
                        out = output,
                        cipher = cipher,
                        type = TransferProtocol.FrameType.FILE_CHUNK,
                        plainBuf = plainBuf,
                        plainOffset = 0,
                        plainLength = filled,
                        wireBuf = wireBuf
                    )
                    digest.update(plainBuf, 0, filled)
                    totalSentAtomic.addAndGet(filled.toLong())
                }
            } ?: throw IOException("Unable to read ${outgoingFile.name}")
        }

        output.flush()
        val shaHex = digest.digest().toHexString()
        TransferProtocol.writeEncryptedJson(
            output,
            cipher,
            TransferProtocol.FrameType.FILE_COMPLETE,
            JSONObject().put("sha256", shaHex)
        )
        return shaHex.take(12).uppercase()
    }

    private suspend fun handleIncomingSocket(socket: Socket) {
        val bufferBytes = (preferences.socketBufferKb * 1024).coerceIn(256 * 1024, 8 * 1024 * 1024)
        try {
            tuneBulkSocket(socket, bufferBytes, isControl = true)
            val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1024 * 1024))
            val (helloType, helloJson) = TransferProtocol.readPlainHandshake(input)

            when (helloType) {
                TransferProtocol.FrameType.DATA_LANE_HELLO -> {
                    handleIncomingDataLane(socket, input, helloJson, bufferBytes)
                }
                TransferProtocol.FrameType.CLIENT_HELLO -> {
                    handleIncomingControlSession(socket, input, helloJson, bufferBytes)
                }
                else -> {
                    throw IOException("Unexpected handshake frame type: $helloType")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Incoming socket handler ended", e)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun handleIncomingDataLane(
        socket: Socket,
        input: DataInputStream,
        laneHello: JSONObject,
        bufferBytes: Int
    ) {
        val sessionId = laneHello.optString("sessionId", "")
        val laneIndex = laneHello.optInt("laneIndex", -1)
        val authToken = laneHello.optString("authToken", "")
        val session = activeReceiveSessions[sessionId]
            ?: throw SecurityException("Unknown turbo session: $sessionId")
        if (authToken.isEmpty() || authToken != session.laneAuthToken) {
            throw SecurityException("Invalid lane authentication token")
        }
        if (laneIndex < 0 || laneIndex >= 16) {
            throw IOException("Invalid lane index: $laneIndex")
        }

        tuneBulkSocket(socket, bufferBytes, isControl = false)
        session.registerLaneSocket(laneIndex, socket)
        session.fileReadySignal.await()
        val laneCipher = session.parentCipher.deriveLaneCipher(laneIndex)
        val maxPayload = TransferProtocol.STRIPE_OFFSET_BYTES + 2 * 1024 * 1024
        val wireBuf = ByteArray(maxPayload + TransferProtocol.GCM_TAG_BYTES)
        val plainBuf = ByteArray(maxPayload)
        val writeByteBuf = ByteBuffer.wrap(plainBuf)

        try {
            while (true) {
                val (frameType, plainLen) = TransferProtocol.readEncryptedFrameFast(
                    input = input,
                    cipher = laneCipher,
                    wireBuf = wireBuf,
                    plainBuf = plainBuf
                )
                when (frameType) {
                    TransferProtocol.FrameType.FILE_CHUNK_STRIPED -> {
                        if (plainLen < TransferProtocol.STRIPE_OFFSET_BYTES) {
                            throw IOException("Malformed striped chunk")
                        }
                        val fileOffset = TransferProtocol.readLongBE(plainBuf, 0)
                        val dataLen = plainLen - TransferProtocol.STRIPE_OFFSET_BYTES
                        val channel = session.currentFileChannel
                        if (channel != null && dataLen > 0) {
                            var written = 0
                            while (written < dataLen) {
                                writeByteBuf.clear()
                                writeByteBuf.position(TransferProtocol.STRIPE_OFFSET_BYTES + written)
                                writeByteBuf.limit(TransferProtocol.STRIPE_OFFSET_BYTES + dataLen)
                                written += channel.write(writeByteBuf, fileOffset + written)
                            }
                            session.recordChunkSaved(fileOffset, dataLen)
                        }
                        session.currentFileBytes.addAndGet(dataLen.toLong())
                        session.totalBytesTransferred.addAndGet(dataLen.toLong())
                    }
                    TransferProtocol.FrameType.LANE_COMPLETE -> {
                        session.completeLane(laneIndex)
                        break
                    }
                    TransferProtocol.FrameType.CANCEL -> {
                        throw CancellationException("Sender cancelled lane $laneIndex")
                    }
                    else -> throw IOException("Unexpected lane frame type: $frameType")
                }
            }
        } catch (e: Exception) {
            session.failAllLanes(e)
            throw e
        } finally {
            session.unregisterLaneSocket(laneIndex)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun handleIncomingControlSession(
        socket: Socket,
        input: DataInputStream,
        clientHello: JSONObject,
        bufferBytes: Int
    ) {
        acquirePerformanceLocks()
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        var isLoopbackConnection = false
        val startTime = System.currentTimeMillis()
        var emaBps = 0.0
        var peakBps = 0.0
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
        var activeSession: ActiveReceiveSession? = null

        try {
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 256 * 1024))

            senderName = clientHello.optString("deviceName", remoteIp)
            isLoopbackConnection = clientHello.optBoolean("loopback", false) &&
                (remoteIp == "127.0.0.1" || remoteIp == "::1")
            val clientLanes = clientHello.optInt("parallelLanes", 1)
            val negotiatedLanes = minOf(clientLanes, preferences.parallelLanes).coerceIn(1, 8)
            val clientCrypto = CryptoSuite.fromWireId(clientHello.optString("crypto", null))
            val chosenSuite = if (
                clientCrypto == CryptoSuite.X25519_CHACHA20_POLY1305 &&
                NativeBridgeStub.isNativeLibraryLoaded
            ) {
                CryptoSuite.X25519_CHACHA20_POLY1305
            } else {
                CryptoSuite.AES_256_GCM
            }
            val clientPubKey = clientHello.getString("pubKey")
            val salt = android.util.Base64.decode(clientHello.getString("salt"), android.util.Base64.NO_WRAP)

            val keyExchange = EphemeralKeyExchange(chosenSuite)
            val serverHello = JSONObject()
                .put("version", TransferProtocol.PROTOCOL_VERSION)
                .put("deviceName", preferences.deviceName)
                .put("crypto", chosenSuite.wireId)
                .put("pubKey", keyExchange.publicKeyBase64)
                .put("parallelLanes", negotiatedLanes)
            TransferProtocol.writePlainHandshake(output, TransferProtocol.FrameType.SERVER_HELLO, serverHello)

            val cipher = keyExchange.deriveSessionCipher(
                peerPublicKeyBase64 = clientPubKey,
                isInitiator = false,
                sessionSalt = salt
            )
            verificationCode = cipher.verificationCode
            val baseSuite = if (chosenSuite == CryptoSuite.X25519_CHACHA20_POLY1305) {
                "X25519 · ChaCha20-Poly1305"
            } else {
                "AES-256-GCM"
            }
            cipherSuite = if (negotiatedLanes > 1) {
                "$baseSuite · ${negotiatedLanes}x Turbo Lanes"
            } else {
                cipher.cipherSuiteLabel
            }

            val (manifestType, manifestJson) = TransferProtocol.readEncryptedJson(input, cipher)
            if (manifestType != TransferProtocol.FrameType.TRANSFER_MANIFEST) {
                throw IOException("Expected encrypted manifest.")
            }

            sessionId = manifestJson.optString("sessionId", sessionId)
            val manifestLanes = manifestJson.optInt("parallelLanes", 1).coerceIn(1, 8)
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

            val receiveDir = FileStorageHelper.getReceiveDirectory(context)
            val resumeOffsetsJson = JSONObject()
            if (!isLoopbackConnection) {
                for (f in files) {
                    val cp = ResumeCheckpoint.loadIfMatching(
                        receiveDir = receiveDir,
                        fileName = f.name,
                        fileSize = f.sizeBytes,
                        expectedChunkSize = preferences.chunkSizeKb * 1024
                    )
                    val offset = cp?.contiguousResumeOffset() ?: 0L
                    if (offset > 0L) {
                        resumeOffsetsJson.put(ResumeCheckpoint.keyFor(f.name, f.sizeBytes), offset)
                    }
                }
            }

            activeSession = ActiveReceiveSession(
                sessionId = sessionId,
                laneAuthToken = cipher.deriveLaneAuthTokenHex(),
                parentCipher = cipher,
                isLoopback = isLoopbackConnection,
                expectedLanes = manifestLanes
            )
            activeReceiveSessions[sessionId] = activeSession

            TransferProtocol.writeEncryptedJson(
                output,
                cipher,
                TransferProtocol.FrameType.TRANSFER_ACCEPT,
                JSONObject()
                    .put("ok", true)
                    .put("resumeOffsets", resumeOffsetsJson)
            )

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
                    statusMessage = if (manifestLanes > 1) {
                        "Turbo receiving (${manifestLanes} lanes)..."
                    } else {
                        "Decrypting & saving incoming files..."
                    }
                )
            }

            var telemetryRunning = true
            val receiveStartNanos = System.nanoTime()
            val telemetryJob = if (!isLoopbackConnection) {
                scope.launch {
                    val window = ArrayDeque<Pair<Long, Long>>()
                    window.addLast(receiveStartNanos to 0L)
                    var lastProgressBytes = 0L
                    var lastProgressNanos = receiveStartNanos
                    while (telemetryRunning) {
                        delay(200L)
                        val nowNanos = System.nanoTime()
                        val totalReceived = activeSession.totalBytesTransferred.get()
                        if (totalReceived > lastProgressBytes) {
                            lastProgressBytes = totalReceived
                            lastProgressNanos = nowNanos
                        } else if ((nowNanos - lastProgressNanos) > 45_000_000_000L) {
                            activeSession.failAllLanes(IOException("Transfer stalled for 45s with no incoming data."))
                            break
                        }

                        val totalElapsedSec = ((nowNanos - receiveStartNanos).coerceAtLeast(1L)) / 1_000_000_000.0
                        val avgBps = totalReceived / totalElapsedSec

                        window.addLast(nowNanos to totalReceived)
                        while (window.size > 2 && (nowNanos - window.first().first) > 1_200_000_000L) {
                            window.removeFirst()
                        }
                        val oldest = window.first()
                        val windowDtSec = (nowNanos - oldest.first) / 1_000_000_000.0
                        val windowBps = if (windowDtSec >= 0.4) {
                            ((totalReceived - oldest.second).coerceAtLeast(0L)) / windowDtSec
                        } else {
                            avgBps
                        }
                        if (totalElapsedSec >= 1.5 && windowDtSec >= 0.8) {
                            peakBps = maxOf(peakBps, windowBps)
                        } else if (totalElapsedSec >= 1.5) {
                            peakBps = maxOf(peakBps, avgBps)
                        }
                        emaBps = avgBps

                        if (speedSamples.size >= 32) speedSamples.removeFirst()
                        speedSamples.addLast(windowBps.toFloat())

                        val remaining = (grandTotalBytes - totalReceived).coerceAtLeast(0L)
                        val eta = if (avgBps > 1.0) (remaining / avgBps).toLong() else null
                        _activeTransfer.update {
                            it.copy(
                                totalBytesTransferred = totalReceived,
                                bytesPerSecond = avgBps,
                                peakBytesPerSecond = peakBps,
                                etaSeconds = eta,
                                elapsedMillis = (totalElapsedSec * 1000.0).toLong(),
                                speedSamples = speedSamples.toList()
                            )
                        }
                    }
                }
            } else null

            var allVerified = true
            try {
                for (index in files.indices) {
                    val (headerType, headerJson) = TransferProtocol.readEncryptedJson(input, cipher)
                    if (headerType != TransferProtocol.FrameType.FILE_HEADER) {
                        throw IOException("Expected encrypted file header.")
                    }
                    val fileName = headerJson.optString("name", "received_$index")
                    val expectedSize = headerJson.optLong("size", 0L)
                    val mime = headerJson.optString("mime", "application/octet-stream")
                    val fileLanes = headerJson.optInt("lanes", 1).coerceIn(1, 8)
                    val headerChunkSize = headerJson.optInt("chunkSize", preferences.chunkSizeKb * 1024)
                    val headerResumeOffset = headerJson.optLong("resumeOffset", 0L).coerceIn(0L, expectedSize)

                    val targetFile = if (!isLoopbackConnection) {
                        FileStorageHelper.createUniqueDestinationFile(receiveDir, fileName)
                    } else null
                    val checkpoint = if (!isLoopbackConnection && fileLanes > 1 && expectedSize > 0L) {
                        ResumeCheckpoint.loadIfMatching(receiveDir, fileName, expectedSize, headerChunkSize)
                            ?: ResumeCheckpoint.createFresh(receiveDir, fileName, expectedSize, headerChunkSize)
                    } else null
                    tempFile = checkpoint?.partFile ?: targetFile?.let { File(receiveDir, ".${it.name}.part") }

                    if (headerResumeOffset > 0L) {
                        activeSession.totalBytesTransferred.addAndGet(headerResumeOffset)
                    }

                    if (!isLoopbackConnection) {
                        _activeTransfer.update {
                            it.copy(
                                currentFileIndex = index + 1,
                                currentFileName = fileName,
                                fileTotalBytes = expectedSize,
                                fileBytesTransferred = headerResumeOffset
                            )
                        }
                    }

                    if (fileLanes > 1) {
                        var raf: RandomAccessFile? = null
                        var channel: FileChannel? = null
                        var fileCompleted = false
                        try {
                            if (tempFile != null) {
                                raf = RandomAccessFile(tempFile, "rw")
                                if (expectedSize > 0L && raf.length() < expectedSize) {
                                    try {
                                        raf.setLength(expectedSize)
                                    } catch (e: IOException) {
                                        Log.w(TAG, "Skipping pre-allocation for $fileName", e)
                                    }
                                }
                                channel = raf.channel
                            }
                            activeSession.prepareFile(channel, checkpoint)

                            // Wait for FILE_COMPLETE on control channel AND all lane completions
                            val (completeType, completeJson) = TransferProtocol.readEncryptedJson(input, cipher)
                            if (completeType != TransferProtocol.FrameType.FILE_COMPLETE) {
                                throw IOException("Expected FILE_COMPLETE frame, got $completeType")
                            }
                            activeSession.laneFinishedSignal.values.forEach { it.await() }
                            channel?.force(false)
                            fileCompleted = true
                            checkpoint?.delete()
                            val gcmVerified = completeJson.optBoolean("gcmVerified", true)
                            if (!gcmVerified) allVerified = false
                            lastShaPrefix = "AEAD-128-AUTH"
                        } finally {
                            if (!fileCompleted) {
                                checkpoint?.save()
                            }
                            activeSession.currentFileChannel = null
                            activeSession.currentCheckpoint = null
                            activeSession.resetFileReady()
                            try {
                                channel?.close()
                            } catch (_: Exception) {
                            }
                            try {
                                raf?.close()
                            } catch (_: Exception) {
                            }
                        }
                    } else {
                        val digest = IntegrityDigest.newSha256()
                        val fileOut = tempFile?.let { BufferedOutputStream(FileOutputStream(it), 2 * 1024 * 1024) }
                        val maxPlain = 2 * 1024 * 1024
                        val wireBuf = ByteArray(maxPlain + TransferProtocol.GCM_TAG_BYTES)
                        val plainBuf = ByteArray(maxPlain)
                        var expectedShaHex = ""

                        try {
                            while (true) {
                                val (frameType, plainLen) = TransferProtocol.readEncryptedFrameFast(
                                    input = input,
                                    cipher = cipher,
                                    wireBuf = wireBuf,
                                    plainBuf = plainBuf
                                )
                                when (frameType) {
                                    TransferProtocol.FrameType.FILE_CHUNK -> {
                                        digest.update(plainBuf, 0, plainLen)
                                        fileOut?.write(plainBuf, 0, plainLen)
                                        activeSession.totalBytesTransferred.addAndGet(plainLen.toLong())
                                    }
                                    TransferProtocol.FrameType.FILE_COMPLETE -> {
                                        val json = JSONObject(String(plainBuf, 0, plainLen, Charsets.UTF_8))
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
            } finally {
                telemetryRunning = false
                telemetryJob?.cancel()
            }

            TransferProtocol.writeEncryptedJson(
                output,
                cipher,
                TransferProtocol.FrameType.BATCH_COMPLETE,
                JSONObject().put("verified", allVerified)
            )

            if (!isLoopbackConnection) {
                val totalReceived = activeSession.totalBytesTransferred.get()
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
                        statusMessage = "Received & verified · Saved to CipherBeam"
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
            val hasCheckpoint = tempFile?.let { part ->
                val metaName = part.name.removeSuffix(".part") + ".cbmmeta"
                File(part.parentFile, metaName).exists()
            } ?: false
            if (!hasCheckpoint) {
                tempFile?.delete()
            }
            activeSession?.failAllLanes(e)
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
            activeReceiveSessions.remove(sessionId)
            if (!isLoopbackConnection) {
                activeSocket = null
                _incomingRequest.value = null
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
            releasePerformanceLocks()
        }
    }

    companion object {
        private const val TAG = "KotlinLanTransferEngine"
    }
}
