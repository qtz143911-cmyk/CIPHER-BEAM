package com.example.data.repository

import com.example.core.engine.CompletedTransferRecord
import com.example.data.local.TransferHistoryDao
import com.example.data.local.TransferHistoryEntity
import kotlinx.coroutines.flow.Flow

class TransferHistoryRepository(private val dao: TransferHistoryDao) {
    val historyFlow: Flow<List<TransferHistoryEntity>> = dao.observeAll()

    suspend fun saveRecord(record: CompletedTransferRecord) {
        dao.insert(
            TransferHistoryEntity(
                sessionId = record.sessionId,
                direction = record.direction.name,
                peerName = record.peerName,
                peerEndpoint = record.peerEndpoint,
                fileName = record.fileName,
                fileCount = record.fileCount,
                totalBytes = record.totalBytes,
                averageBytesPerSecond = record.averageBytesPerSecond,
                elapsedMillis = record.elapsedMillis,
                status = record.status.name,
                cipherSuite = record.cipherSuite,
                verificationCode = record.verificationCode,
                sha256Prefix = record.sha256Prefix,
                sha256Verified = record.sha256Verified,
                savedFilePath = record.savedFilePath,
                mimeType = record.mimeType
            )
        )
    }

    suspend fun deleteById(id: Long) = dao.deleteById(id)

    suspend fun clearAll() = dao.clearAll()
}
