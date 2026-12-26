package com.example.core.model

import android.net.Uri
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

enum class SpeedUnit(val label: String, val shortLabel: String, val isBits: Boolean) {
    KB_PER_SEC("Kilobytes / s", "KB/s", false),
    MB_PER_SEC("Megabytes / s", "MB/s", false),
    KILOBITS_PER_SEC("Kilobits / s", "kbps", true),
    MEGABITS_PER_SEC("Megabits / s", "Mbps", true);

    fun next(): SpeedUnit {
        val entries = SpeedUnit.entries
        return entries[(ordinal + 1) % entries.size]
    }
}

enum class TransferDirection {
    SENT,
    RECEIVED,
    LOOPBACK
}

enum class TransferStatus {
    IDLE,
    DISCOVERING,
    CONNECTING,
    HANDSHAKING,
    AWAITING_APPROVAL,
    TRANSFERRING,
    VERIFYING,
    COMPLETED,
    FAILED,
    CANCELLED
}

enum class EngineMode(val displayName: String, val cipherSuite: String) {
    KOTLIN_PROTOTYPE(
        displayName = "Kotlin E2EE Prototype",
        cipherSuite = "ECDH P-256 · HKDF-SHA256 · AES-256-GCM"
    ),
    NATIVE_RUST_CPP_STUB(
        displayName = "Rust / C++ Native Bridge (Planned)",
        cipherSuite = "X25519 · ChaCha20-Poly1305 · QUIC/Zero-Copy"
    )
}

data class PeerDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val platform: String = "Android",
    val protocolVersion: String = "CBM1",
    val isManual: Boolean = false
) {
    val endpoint: String get() = "$host:$port"
}

data class OutgoingFile(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String,
    val uri: Uri? = null,
    val syntheticBytes: Long? = null
)

data class IncomingFileMetadata(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String
)

data class IncomingTransferRequest(
    val sessionId: String,
    val senderName: String,
    val senderIp: String,
    val files: List<IncomingFileMetadata>,
    val totalBytes: Long,
    val verificationCode: String,
    val cipherSuite: String
)

data class ActiveTransferState(
    val sessionId: String = "",
    val status: TransferStatus = TransferStatus.IDLE,
    val direction: TransferDirection = TransferDirection.SENT,
    val peerName: String = "",
    val peerEndpoint: String = "",
    val currentFileName: String = "",
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val fileBytesTransferred: Long = 0L,
    val fileTotalBytes: Long = 0L,
    val totalBytesTransferred: Long = 0L,
    val grandTotalBytes: Long = 0L,
    val bytesPerSecond: Double = 0.0,
    val peakBytesPerSecond: Double = 0.0,
    val etaSeconds: Long? = null,
    val elapsedMillis: Long = 0L,
    val speedSamples: List<Float> = emptyList(),
    val verificationCode: String = "",
    val cipherSuite: String = "ECDH P-256 · AES-256-GCM",
    val sha256Verified: Boolean = false,
    val lastSha256Prefix: String = "",
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val isLoopback: Boolean = false,
    val savedFilePath: String? = null,
    val savedFileMimeType: String? = null
) {
    val overallProgress: Float
        get() = if (grandTotalBytes > 0L) {
            (totalBytesTransferred.toFloat() / grandTotalBytes.toFloat()).coerceIn(0f, 1f)
        } else 0f

    val currentFileProgress: Float
        get() = if (fileTotalBytes > 0L) {
            (fileBytesTransferred.toFloat() / fileTotalBytes.toFloat()).coerceIn(0f, 1f)
        } else 0f

    val isActive: Boolean
        get() = status == TransferStatus.CONNECTING ||
            status == TransferStatus.HANDSHAKING ||
            status == TransferStatus.AWAITING_APPROVAL ||
            status == TransferStatus.TRANSFERRING ||
            status == TransferStatus.VERIFYING

    val isTerminal: Boolean
        get() = status == TransferStatus.COMPLETED ||
            status == TransferStatus.FAILED ||
            status == TransferStatus.CANCELLED
}

data class EnginePreferences(
    val deviceName: String = "Android Device",
    val listenPort: Int = 42880,
    val speedUnit: SpeedUnit = SpeedUnit.MB_PER_SEC,
    val chunkSizeKb: Int = 1024,
    val socketBufferKb: Int = 4096,
    val parallelLanes: Int = 4,
    val autoAcceptTransfers: Boolean = false,
    val darkThemeEnabled: Boolean = true
)

data class NativeBridgeStatus(
    val libraryLoaded: Boolean,
    val libraryName: String,
    val abi: String,
    val activeBackend: EngineMode,
    val notes: String
)

object TransferTelemetryFormatter {

    fun formatSpeed(bytesPerSecond: Double, unit: SpeedUnit): Pair<String, String> {
        val safeBps = max(0.0, bytesPerSecond)
        return when (unit) {
            SpeedUnit.KB_PER_SEC -> {
                val value = safeBps / 1024.0
                val formatted = if (value >= 1000.0) {
                    String.format(Locale.US, "%,.0f", value)
                } else if (value >= 100.0) {
                    String.format(Locale.US, "%.0f", value)
                } else {
                    String.format(Locale.US, "%.1f", value)
                }
                formatted to unit.shortLabel
            }
            SpeedUnit.MB_PER_SEC -> {
                val value = safeBps / (1024.0 * 1024.0)
                String.format(Locale.US, "%.2f", value) to unit.shortLabel
            }
            SpeedUnit.KILOBITS_PER_SEC -> {
                val value = (safeBps * 8.0) / 1000.0
                val formatted = if (value >= 1000.0) {
                    String.format(Locale.US, "%,.0f", value)
                } else {
                    String.format(Locale.US, "%.1f", value)
                }
                formatted to unit.shortLabel
            }
            SpeedUnit.MEGABITS_PER_SEC -> {
                val value = (safeBps * 8.0) / 1_000_000.0
                String.format(Locale.US, "%.2f", value) to unit.shortLabel
            }
        }
    }

    fun formatSpeedCompact(bytesPerSecond: Double, unit: SpeedUnit): String {
        val (value, label) = formatSpeed(bytesPerSecond, unit)
        return "$value $label"
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatEta(etaSeconds: Long?): String {
        if (etaSeconds == null || etaSeconds < 0L) return "Calculating..."
        if (etaSeconds == 0L) return "< 1s"
        val hours = etaSeconds / 3600L
        val minutes = (etaSeconds % 3600L) / 60L
        val seconds = etaSeconds % 60L
        return when {
            hours > 0L -> String.format(Locale.US, "%dh %02dm %02ds", hours, minutes, seconds)
            minutes > 0L -> String.format(Locale.US, "%02d:%02d", minutes, seconds)
            else -> String.format(Locale.US, "%ds", seconds)
        }
    }

    fun formatDuration(millis: Long): String {
        if (millis < 1000L) return "${millis}ms"
        val totalSeconds = (millis / 1000.0).roundToLong()
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return if (minutes > 0L) {
            String.format(Locale.US, "%dm %02ds", minutes, seconds)
        } else {
            "${seconds}s"
        }
    }
}
