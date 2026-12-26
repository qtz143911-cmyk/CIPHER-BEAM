package com.example.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.example.core.model.OutgoingFile
import java.io.File
import java.util.UUID

/**
 * Zero-permission file helper relying strictly on Android Photo Picker /
 * Storage Access Framework URIs for outgoing files and app-scoped Downloads
 * directory + FileProvider for received files.
 */
object FileStorageHelper {

    fun resolveOutgoingFiles(context: Context, uris: List<Uri>): List<OutgoingFile> {
        val resolver = context.contentResolver
        return uris.mapNotNull { uri ->
            var displayName = "file_${System.currentTimeMillis()}"
            var sizeBytes = 0L
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                                displayName = cursor.getString(nameIdx)
                            }
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                sizeBytes = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                if (sizeBytes <= 0L) {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length > 0L) sizeBytes = afd.length
                    }
                }
                val mimeType = resolver.getType(uri) ?: "application/octet-stream"
                OutgoingFile(
                    id = UUID.randomUUID().toString(),
                    name = sanitizeFileName(displayName),
                    sizeBytes = sizeBytes,
                    mimeType = mimeType,
                    uri = uri
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    fun getReceiveDirectory(context: Context): File {
        val externalDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        val target = if (externalDownloads != null) {
            File(externalDownloads, "CipherBeam")
        } else {
            File(context.filesDir, "received")
        }
        if (!target.exists()) {
            target.mkdirs()
        }
        return target
    }

    fun createUniqueDestinationFile(directory: File, rawFileName: String): File {
        val safeName = sanitizeFileName(rawFileName)
        var candidate = File(directory, safeName)
        if (!candidate.exists()) return candidate

        val dotIndex = safeName.lastIndexOf('.')
        val base = if (dotIndex > 0) safeName.substring(0, dotIndex) else safeName
        val ext = if (dotIndex > 0) safeName.substring(dotIndex) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(directory, "${base}_($counter)$ext")
            counter++
        }
        return candidate
    }

    fun sanitizeFileName(rawName: String): String {
        val stripped = File(rawName).name
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
        return stripped.ifBlank { "cipherbeam_file" }.take(120)
    }

    fun openFileSafely(context: Context, filePath: String, mimeType: String?): Boolean {
        return try {
            val file = File(filePath)
            if (!file.exists()) return false
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType ?: "application/octet-stream")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, file.name).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            true
        } catch (_: Exception) {
            false
        }
    }
}
