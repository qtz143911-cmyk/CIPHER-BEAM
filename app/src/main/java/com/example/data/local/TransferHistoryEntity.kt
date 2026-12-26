package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "transfer_history")
data class TransferHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: String,
    val direction: String,
    val peerName: String,
    val peerEndpoint: String,
    val fileName: String,
    val fileCount: Int,
    val totalBytes: Long,
    val averageBytesPerSecond: Double,
    val elapsedMillis: Long,
    val status: String,
    val cipherSuite: String,
    val verificationCode: String,
    val sha256Prefix: String,
    val sha256Verified: Boolean,
    val savedFilePath: String?,
    val mimeType: String?,
    val timestampMillis: Long = System.currentTimeMillis()
)
