package com.example.core.storage

import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.util.BitSet

/**
 * Lightweight sidecar checkpoint (`.<filename>.cbmmeta`) for crash-safe
 * resume-from-offset transfers on multi-GB files.
 *
 * Uses a BitSet over fixed-size chunks (only ~1.4 KB for an 11.5 GB file with 1 MB chunks)
 * and computes the exact contiguous byte offset verified from byte 0 so interrupted
 * transfers automatically resume right where they stopped when re-sent.
 */
class ResumeCheckpoint(
    val metaFile: File,
    val partFile: File,
    val fileName: String,
    val fileSize: Long,
    val chunkSize: Int,
    private val completedChunks: BitSet = BitSet()
) {
    private val totalChunks: Int = if (fileSize <= 0L || chunkSize <= 0) {
        0
    } else {
        ((fileSize + chunkSize - 1L) / chunkSize).toInt()
    }

    @Synchronized
    fun markChunkCompleted(fileOffset: Long, dataLen: Int) {
        if (chunkSize <= 0 || dataLen <= 0) return
        val chunkIndex = (fileOffset / chunkSize).toInt()
        if (chunkIndex in 0 until totalChunks) {
            completedChunks.set(chunkIndex)
        }
    }

    @Synchronized
    fun contiguousResumeOffset(): Long {
        if (totalChunks == 0 || !partFile.exists()) return 0L
        val firstMissing = completedChunks.nextClearBit(0)
        val rawOffset = firstMissing.toLong() * chunkSize.toLong()
        return minOf(rawOffset, fileSize).coerceAtMost(partFile.length())
    }

    @Synchronized
    fun save() {
        try {
            val encodedBits = Base64.encodeToString(completedChunks.toByteArray(), Base64.NO_WRAP)
            val json = JSONObject()
                .put("name", fileName)
                .put("size", fileSize)
                .put("chunkSize", chunkSize)
                .put("bits", encodedBits)
            metaFile.writeText(json.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
            // Non-fatal: worst case next retry restarts from last flushed checkpoint
        }
    }

    fun delete() {
        try {
            if (metaFile.exists()) metaFile.delete()
        } catch (_: Exception) {
        }
    }

    companion object {
        fun keyFor(fileName: String, fileSize: Long): String = "${FileStorageHelper.sanitizeFileName(fileName)}::$fileSize"

        fun findResumePartFile(receiveDir: File, fileName: String, fileSize: Long): Pair<File, File>? {
            val safe = FileStorageHelper.sanitizeFileName(fileName)
            val part = File(receiveDir, ".$safe.part")
            val meta = File(receiveDir, ".$safe.cbmmeta")
            return if (part.exists() && meta.exists() && fileSize > 0L) part to meta else null
        }

        fun loadIfMatching(receiveDir: File, fileName: String, fileSize: Long, expectedChunkSize: Int): ResumeCheckpoint? {
            val pair = findResumePartFile(receiveDir, fileName, fileSize) ?: return null
            val (part, meta) = pair
            return try {
                val json = JSONObject(meta.readText(Charsets.UTF_8))
                if (json.optString("name") != fileName) return null
                if (json.optLong("size", -1L) != fileSize) return null
                val storedChunkSize = json.optInt("chunkSize", expectedChunkSize)
                if (storedChunkSize != expectedChunkSize) return null
                val rawBits = Base64.decode(json.optString("bits", ""), Base64.NO_WRAP)
                ResumeCheckpoint(
                    metaFile = meta,
                    partFile = part,
                    fileName = fileName,
                    fileSize = fileSize,
                    chunkSize = storedChunkSize,
                    completedChunks = BitSet.valueOf(rawBits)
                )
            } catch (_: Exception) {
                null
            }
        }

        fun createFresh(receiveDir: File, fileName: String, fileSize: Long, chunkSize: Int): ResumeCheckpoint {
            val safe = FileStorageHelper.sanitizeFileName(fileName)
            return ResumeCheckpoint(
                metaFile = File(receiveDir, ".$safe.cbmmeta"),
                partFile = File(receiveDir, ".$safe.part"),
                fileName = fileName,
                fileSize = fileSize,
                chunkSize = chunkSize
            )
        }
    }
}
