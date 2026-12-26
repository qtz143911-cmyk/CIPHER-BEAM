package com.example.core.protocol

import com.example.core.crypto.EncryptedFrame
import com.example.core.crypto.SessionCipher
import com.example.core.model.IncomingFileMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Wire protocol CBM1 (CipherBeam Protocol v1).
 *
 * Designed to stay binary-compatible when porting the data plane to Rust or C++:
 * 1. Plaintext Handshake Preamble:
 *    - [4 bytes MAGIC = "CBM1"]
 *    - [1 byte FrameType]
 *    - [4 bytes PayloadLength (big-endian uint32)]
 *    - [UTF-8 JSON payload]
 *
 * 2. Encrypted Session Frames (after ECDH P-256 + HKDF-SHA256):
 *    - [1 byte FrameType]
 *    - [8 bytes Sequence (big-endian int64)]
 *    - [4 bytes CiphertextLength (big-endian uint32, includes 16B AES-GCM tag)]
 *    - [Ciphertext + GCM Tag]
 */
object TransferProtocol {
    val MAGIC: ByteArray = byteArrayOf('C'.code.toByte(), 'B'.code.toByte(), 'M'.code.toByte(), '1'.code.toByte())
    const val SERVICE_TYPE: String = "_cipherbeam._tcp."
    const val PROTOCOL_VERSION: Int = 1

    object FrameType {
        const val CLIENT_HELLO: Byte = 0x01
        const val SERVER_HELLO: Byte = 0x02

        const val TRANSFER_MANIFEST: Byte = 0x10
        const val TRANSFER_ACCEPT: Byte = 0x11
        const val TRANSFER_DECLINE: Byte = 0x12

        const val FILE_HEADER: Byte = 0x20
        const val FILE_CHUNK: Byte = 0x21
        const val FILE_COMPLETE: Byte = 0x22
        const val BATCH_COMPLETE: Byte = 0x23

        const val ERROR: Byte = 0x7E
        const val CANCEL: Byte = 0x7F
    }

    private const val MAX_HANDSHAKE_BYTES = 64 * 1024
    private const val MAX_ENCRYPTED_FRAME_BYTES = 4 * 1024 * 1024

    fun writePlainHandshake(out: DataOutputStream, type: Byte, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        out.write(MAGIC)
        out.writeByte(type.toInt())
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    fun readPlainHandshake(input: DataInputStream): Pair<Byte, JSONObject> {
        val magic = ByteArray(4)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) {
            throw IOException("Unsupported protocol header. Expected CBM1.")
        }
        val type = input.readByte()
        val length = input.readInt()
        if (length < 0 || length > MAX_HANDSHAKE_BYTES) {
            throw IOException("Invalid handshake frame size: $length")
        }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return type to JSONObject(String(bytes, Charsets.UTF_8))
    }

    fun writeEncryptedFrame(
        out: DataOutputStream,
        cipher: SessionCipher,
        type: Byte,
        payload: ByteArray,
        length: Int = payload.size
    ) {
        val encrypted: EncryptedFrame = cipher.encryptFrame(type, payload, length)
        out.writeByte(encrypted.frameType.toInt())
        out.writeLong(encrypted.sequence)
        out.writeInt(encrypted.ciphertext.size)
        out.write(encrypted.ciphertext)
    }

    fun writeEncryptedJson(out: DataOutputStream, cipher: SessionCipher, type: Byte, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        writeEncryptedFrame(out, cipher, type, bytes)
        out.flush()
    }

    fun readEncryptedFrame(input: DataInputStream, cipher: SessionCipher): Pair<Byte, ByteArray> {
        val type = input.readByte()
        val sequence = input.readLong()
        val ciphertextLen = input.readInt()
        if (ciphertextLen < 16 || ciphertextLen > MAX_ENCRYPTED_FRAME_BYTES) {
            throw IOException("Invalid encrypted frame size: $ciphertextLen")
        }
        val ciphertext = ByteArray(ciphertextLen)
        input.readFully(ciphertext)
        val plaintext = cipher.decryptFrame(type, sequence, ciphertext)
        return type to plaintext
    }

    fun readEncryptedJson(input: DataInputStream, cipher: SessionCipher): Pair<Byte, JSONObject> {
        val (type, bytes) = readEncryptedFrame(input, cipher)
        return type to JSONObject(String(bytes, Charsets.UTF_8))
    }

    fun buildManifestJson(
        sessionId: String,
        senderName: String,
        files: List<IncomingFileMetadata>,
        isLoopback: Boolean
    ): JSONObject {
        val array = JSONArray()
        var totalBytes = 0L
        files.forEach { file ->
            totalBytes += file.sizeBytes
            array.put(
                JSONObject()
                    .put("id", file.id)
                    .put("name", file.name)
                    .put("size", file.sizeBytes)
                    .put("mime", file.mimeType)
            )
        }
        return JSONObject()
            .put("sessionId", sessionId)
            .put("senderName", senderName)
            .put("totalBytes", totalBytes)
            .put("loopback", isLoopback)
            .put("files", array)
    }

    fun parseManifestFiles(json: JSONObject): List<IncomingFileMetadata> {
        val array = json.optJSONArray("files") ?: return emptyList()
        val result = mutableListOf<IncomingFileMetadata>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            result.add(
                IncomingFileMetadata(
                    id = obj.optString("id", "file_$i"),
                    name = obj.optString("name", "received_file_$i"),
                    sizeBytes = obj.optLong("size", 0L),
                    mimeType = obj.optString("mime", "application/octet-stream")
                )
            )
        }
        return result
    }
}
