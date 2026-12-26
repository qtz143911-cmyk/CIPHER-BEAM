package com.example.core.protocol

import com.example.core.crypto.EncryptedFrame
import com.example.core.crypto.SessionCipher
import com.example.core.model.IncomingFileMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Wire protocol CBM1 / CBM2 (CipherBeam Turbo Multi-Lane Protocol).
 *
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
 *
 * 3. Fast Turbo Striped Chunk Payload (inside FILE_CHUNK_STRIPED encrypted frame):
 *    - [8 bytes FileOffset (big-endian int64)]
 *    - [N bytes raw file data]
 *    Allows N parallel TCP data lanes to write directly to FileChannel at exact offsets
 *    with zero reordering memory overhead and full 128-bit GCM authentication per chunk.
 */
object TransferProtocol {
    val MAGIC: ByteArray = byteArrayOf('C'.code.toByte(), 'B'.code.toByte(), 'M'.code.toByte(), '1'.code.toByte())
    const val SERVICE_TYPE: String = "_cipherbeam._tcp."
    const val PROTOCOL_VERSION: Int = 2
    const val FRAME_HEADER_BYTES: Int = 13 // 1B type + 8B seq + 4B len
    const val GCM_TAG_BYTES: Int = 16
    const val STRIPE_OFFSET_BYTES: Int = 8 // 8B big-endian file offset prefix

    object FrameType {
        const val CLIENT_HELLO: Byte = 0x01
        const val SERVER_HELLO: Byte = 0x02
        const val DATA_LANE_HELLO: Byte = 0x03

        const val TRANSFER_MANIFEST: Byte = 0x10
        const val TRANSFER_ACCEPT: Byte = 0x11
        const val TRANSFER_DECLINE: Byte = 0x12

        const val FILE_HEADER: Byte = 0x20
        const val FILE_CHUNK: Byte = 0x21
        const val FILE_COMPLETE: Byte = 0x22
        const val BATCH_COMPLETE: Byte = 0x23
        const val FILE_CHUNK_STRIPED: Byte = 0x24
        const val LANE_COMPLETE: Byte = 0x25

        const val ERROR: Byte = 0x7E
        const val CANCEL: Byte = 0x7F
    }

    private const val MAX_HANDSHAKE_BYTES = 64 * 1024
    const val MAX_ENCRYPTED_FRAME_BYTES = 8 * 1024 * 1024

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

    /**
     * Zero-allocation coalesced frame write: packs the 13-byte header + in-place
     * AES-256-GCM ciphertext into [wireBuf] and issues ONE single socket write call.
     */
    fun writeEncryptedFrameFast(
        out: OutputStream,
        cipher: SessionCipher,
        type: Byte,
        plainBuf: ByteArray,
        plainOffset: Int,
        plainLength: Int,
        wireBuf: ByteArray
    ) {
        val (seq, cipherLen) = cipher.encryptFrameInto(
            frameType = type,
            plaintext = plainBuf,
            plainOffset = plainOffset,
            plainLength = plainLength,
            outBuffer = wireBuf,
            outOffset = FRAME_HEADER_BYTES
        )
        wireBuf[0] = type
        writeLongBE(wireBuf, 1, seq)
        writeIntBE(wireBuf, 9, cipherLen)
        out.write(wireBuf, 0, FRAME_HEADER_BYTES + cipherLen)
    }

    /**
     * Zero-allocation frame read & decrypt directly into caller-owned [wireBuf] and [plainBuf].
     * Returns (frameType, plaintextLength).
     */
    fun readEncryptedFrameFast(
        input: DataInputStream,
        cipher: SessionCipher,
        wireBuf: ByteArray,
        plainBuf: ByteArray
    ): Pair<Byte, Int> {
        val type = input.readByte()
        val sequence = input.readLong()
        val ciphertextLen = input.readInt()
        if (ciphertextLen < GCM_TAG_BYTES || ciphertextLen > MAX_ENCRYPTED_FRAME_BYTES) {
            throw IOException("Invalid encrypted frame size: $ciphertextLen")
        }
        val targetWire = if (ciphertextLen <= wireBuf.size) wireBuf else ByteArray(ciphertextLen)
        input.readFully(targetWire, 0, ciphertextLen)
        val plainLen = cipher.decryptFrameInto(
            frameType = type,
            sequence = sequence,
            ciphertext = targetWire,
            cipherOffset = 0,
            cipherLength = ciphertextLen,
            outBuffer = plainBuf,
            outOffset = 0
        )
        return type to plainLen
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

    fun writeLongBE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value ushr 56).toByte()
        dst[offset + 1] = (value ushr 48).toByte()
        dst[offset + 2] = (value ushr 40).toByte()
        dst[offset + 3] = (value ushr 32).toByte()
        dst[offset + 4] = (value ushr 24).toByte()
        dst[offset + 5] = (value ushr 16).toByte()
        dst[offset + 6] = (value ushr 8).toByte()
        dst[offset + 7] = value.toByte()
    }

    fun readLongBE(src: ByteArray, offset: Int): Long {
        return ((src[offset].toLong() and 0xFFL) shl 56) or
            ((src[offset + 1].toLong() and 0xFFL) shl 48) or
            ((src[offset + 2].toLong() and 0xFFL) shl 40) or
            ((src[offset + 3].toLong() and 0xFFL) shl 32) or
            ((src[offset + 4].toLong() and 0xFFL) shl 24) or
            ((src[offset + 5].toLong() and 0xFFL) shl 16) or
            ((src[offset + 6].toLong() and 0xFFL) shl 8) or
            (src[offset + 7].toLong() and 0xFFL)
    }

    fun writeIntBE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }

    fun buildManifestJson(
        sessionId: String,
        senderName: String,
        files: List<IncomingFileMetadata>,
        isLoopback: Boolean,
        parallelLanes: Int = 1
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
            .put("parallelLanes", parallelLanes)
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
