package com.example.core.crypto

import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption session using ephemeral ECDH (secp256r1 / P-256),
 * HKDF-SHA256 key derivation, and AES-256-GCM authenticated framing.
 *
 * Nonce construction: 4-byte direction-scoped base prefix + 8-byte monotonic
 * frame sequence number (96-bit GCM IV). Zero nonce reuse per session key.
 *
 * Optimized for high-throughput bulk streaming:
 * - Zero-allocation reusable nonce/AAD buffers
 * - In-place Cipher.doFinal(..., outBuffer, outOffset) fast path
 * - Independent HKDF-derived keys per parallel TCP data lane
 */
class EphemeralKeyExchange {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    val publicKeyBytes: ByteArray
        get() = keyPair.public.encoded

    val publicKeyBase64: String
        get() = Base64.encodeToString(publicKeyBytes, Base64.NO_WRAP)

    fun deriveSessionCipher(
        peerPublicKeyBase64: String,
        isInitiator: Boolean,
        sessionSalt: ByteArray
    ): SessionCipher {
        val peerKeyBytes = Base64.decode(peerPublicKeyBase64, Base64.NO_WRAP)
        val keyFactory = KeyFactory.getInstance("EC")
        val peerPublicKey = keyFactory.generatePublic(X509EncodedKeySpec(peerKeyBytes))

        val keyAgreement = KeyAgreement.getInstance("ECDH")
        keyAgreement.init(keyPair.private)
        keyAgreement.doPhase(peerPublicKey, true)
        val sharedSecret = keyAgreement.generateSecret()

        // HKDF-Extract & Expand (RFC 5869) using HMAC-SHA256
        val prk = hkdfExtract(sessionSalt, sharedSecret)
        val initiatorKey = hkdfExpand(prk, "cipherbeam-c2s-key".toByteArray(), 32)
        val responderKey = hkdfExpand(prk, "cipherbeam-s2c-key".toByteArray(), 32)
        val initiatorIvPrefix = hkdfExpand(prk, "cipherbeam-c2s-iv".toByteArray(), 4)
        val responderIvPrefix = hkdfExpand(prk, "cipherbeam-s2c-iv".toByteArray(), 4)

        val encryptKey = if (isInitiator) initiatorKey else responderKey
        val decryptKey = if (isInitiator) responderKey else initiatorKey
        val encryptPrefix = if (isInitiator) initiatorIvPrefix else responderIvPrefix
        val decryptPrefix = if (isInitiator) responderIvPrefix else initiatorIvPrefix

        // Short Authentication String (SAS) computed deterministically from sorted pubkeys + salt
        val sasCode = computeSasCode(publicKeyBytes, peerKeyBytes, sessionSalt)

        return SessionCipher(
            encryptKey = SecretKeySpec(encryptKey, "AES"),
            decryptKey = SecretKeySpec(decryptKey, "AES"),
            encryptIvPrefix = encryptPrefix,
            decryptIvPrefix = decryptPrefix,
            verificationCode = sasCode,
            sessionPrk = prk,
            isInitiator = isInitiator
        )
    }

    private fun computeSasCode(
        localKey: ByteArray,
        remoteKey: ByteArray,
        salt: ByteArray
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val compare = compareLexicographically(localKey, remoteKey)
        digest.update(salt)
        if (compare <= 0) {
            digest.update(localKey)
            digest.update(remoteKey)
        } else {
            digest.update(remoteKey)
            digest.update(localKey)
        }
        val hash = digest.digest()
        val rawInt = ((hash[0].toInt() and 0x7F) shl 24) or
            ((hash[1].toInt() and 0xFF) shl 16) or
            ((hash[2].toInt() and 0xFF) shl 8) or
            (hash[3].toInt() and 0xFF)
        val code = rawInt % 1_000_000
        return code.toString().padStart(6, '0')
    }

    private fun compareLexicographically(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val av = a[i].toInt() and 0xFF
            val bv = b[i].toInt() and 0xFF
            if (av != bv) return av - bv
        }
        return a.size - b.size
    }

    companion object {
        fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
            mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
            return mac.doFinal(ikm)
        }

        fun hkdfExpand(prk: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            val out = ByteArray(outputLength)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < outputLength) {
                mac.reset()
                mac.update(t)
                mac.update(info)
                mac.update(counter.toByte())
                t = mac.doFinal()
                val copyLen = minOf(t.size, outputLength - offset)
                System.arraycopy(t, 0, out, offset, copyLen)
                offset += copyLen
                counter++
            }
            return out
        }
    }
}

class SessionCipher(
    private val encryptKey: SecretKeySpec,
    private val decryptKey: SecretKeySpec,
    private val encryptIvPrefix: ByteArray,
    private val decryptIvPrefix: ByteArray,
    val verificationCode: String,
    private val sessionPrk: ByteArray = ByteArray(0),
    private val isInitiator: Boolean = true
) {
    private val encryptCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val decryptCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var txSequence = 0L
    private var rxExpectedSequence = 0L

    // Pre-allocated scratch buffers eliminate per-frame heap allocations on the hot path.
    private val txNonce = ByteArray(12).also { System.arraycopy(encryptIvPrefix, 0, it, 0, 4) }
    private val rxNonce = ByteArray(12).also { System.arraycopy(decryptIvPrefix, 0, it, 0, 4) }
    private val txAad = ByteArray(13)
    private val rxAad = ByteArray(13)

    val cipherSuiteLabel: String = "ECDH P-256 · HKDF-SHA256 · AES-256-GCM"

    /**
     * Derives an independent AES-256-GCM cipher for a parallel TCP data lane.
     * Each lane gets a unique key and IV prefix from the session PRK so lanes run
     * concurrently with zero lock contention and zero nonce reuse.
     */
    fun deriveLaneCipher(laneIndex: Int): SessionCipher {
        require(sessionPrk.isNotEmpty()) { "Session PRK unavailable for lane derivation" }
        val c2sKey = EphemeralKeyExchange.hkdfExpand(sessionPrk, "cbm2-lane-$laneIndex-c2s-key".toByteArray(), 32)
        val s2cKey = EphemeralKeyExchange.hkdfExpand(sessionPrk, "cbm2-lane-$laneIndex-s2c-key".toByteArray(), 32)
        val c2sIv = EphemeralKeyExchange.hkdfExpand(sessionPrk, "cbm2-lane-$laneIndex-c2s-iv".toByteArray(), 4)
        val s2cIv = EphemeralKeyExchange.hkdfExpand(sessionPrk, "cbm2-lane-$laneIndex-s2c-iv".toByteArray(), 4)

        return SessionCipher(
            encryptKey = SecretKeySpec(if (isInitiator) c2sKey else s2cKey, "AES"),
            decryptKey = SecretKeySpec(if (isInitiator) s2cKey else c2sKey, "AES"),
            encryptIvPrefix = if (isInitiator) c2sIv else s2cIv,
            decryptIvPrefix = if (isInitiator) s2cIv else c2sIv,
            verificationCode = verificationCode,
            sessionPrk = sessionPrk,
            isInitiator = isInitiator
        )
    }

    /**
     * Derives a 16-byte authentication token used by parallel TCP data lanes to prove
     * they belong to the authenticated parent session.
     */
    fun deriveLaneAuthTokenHex(): String {
        require(sessionPrk.isNotEmpty()) { "Session PRK unavailable" }
        return EphemeralKeyExchange.hkdfExpand(sessionPrk, "cbm2-lane-auth-token".toByteArray(), 16).toHexString()
    }

    @Synchronized
    fun encryptFrame(frameType: Byte, plaintext: ByteArray, length: Int = plaintext.size): EncryptedFrame {
        val seq = txSequence++
        writeLongBE(txNonce, 4, seq)
        txAad[0] = frameType
        writeLongBE(txAad, 1, seq)
        writeIntBE(txAad, 9, length)

        encryptCipher.init(Cipher.ENCRYPT_MODE, encryptKey, GCMParameterSpec(128, txNonce))
        encryptCipher.updateAAD(txAad)
        val ciphertext = encryptCipher.doFinal(plaintext, 0, length)
        return EncryptedFrame(frameType = frameType, sequence = seq, ciphertext = ciphertext)
    }

    /**
     * Zero-allocation in-place encrypt directly into caller-owned [outBuffer] at [outOffset].
     * Returns (sequenceNumber, ciphertextLengthIncludingTag).
     */
    @Synchronized
    fun encryptFrameInto(
        frameType: Byte,
        plaintext: ByteArray,
        plainOffset: Int,
        plainLength: Int,
        outBuffer: ByteArray,
        outOffset: Int
    ): Pair<Long, Int> {
        val seq = txSequence++
        writeLongBE(txNonce, 4, seq)
        txAad[0] = frameType
        writeLongBE(txAad, 1, seq)
        writeIntBE(txAad, 9, plainLength)

        encryptCipher.init(Cipher.ENCRYPT_MODE, encryptKey, GCMParameterSpec(128, txNonce))
        encryptCipher.updateAAD(txAad)
        val cipherLen = encryptCipher.doFinal(plaintext, plainOffset, plainLength, outBuffer, outOffset)
        return seq to cipherLen
    }

    @Synchronized
    fun decryptFrame(frameType: Byte, sequence: Long, ciphertext: ByteArray): ByteArray {
        if (sequence != rxExpectedSequence) {
            throw SecurityException("Frame sequence mismatch: expected $rxExpectedSequence, got $sequence")
        }
        rxExpectedSequence++
        writeLongBE(rxNonce, 4, sequence)
        val expectedPlainLen = ciphertext.size - 16
        require(expectedPlainLen >= 0) { "Invalid encrypted frame payload size" }
        rxAad[0] = frameType
        writeLongBE(rxAad, 1, sequence)
        writeIntBE(rxAad, 9, expectedPlainLen)

        decryptCipher.init(Cipher.DECRYPT_MODE, decryptKey, GCMParameterSpec(128, rxNonce))
        decryptCipher.updateAAD(rxAad)
        return decryptCipher.doFinal(ciphertext)
    }

    /**
     * Zero-allocation in-place decrypt directly into caller-owned [outBuffer] at [outOffset].
     * Returns plaintext length written to [outBuffer].
     */
    @Synchronized
    fun decryptFrameInto(
        frameType: Byte,
        sequence: Long,
        ciphertext: ByteArray,
        cipherOffset: Int,
        cipherLength: Int,
        outBuffer: ByteArray,
        outOffset: Int
    ): Int {
        if (sequence != rxExpectedSequence) {
            throw SecurityException("Frame sequence mismatch: expected $rxExpectedSequence, got $sequence")
        }
        rxExpectedSequence++
        writeLongBE(rxNonce, 4, sequence)
        val expectedPlainLen = cipherLength - 16
        require(expectedPlainLen >= 0) { "Invalid encrypted frame payload size" }
        rxAad[0] = frameType
        writeLongBE(rxAad, 1, sequence)
        writeIntBE(rxAad, 9, expectedPlainLen)

        decryptCipher.init(Cipher.DECRYPT_MODE, decryptKey, GCMParameterSpec(128, rxNonce))
        decryptCipher.updateAAD(rxAad)
        return decryptCipher.doFinal(ciphertext, cipherOffset, cipherLength, outBuffer, outOffset)
    }

    private fun writeLongBE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value ushr 56).toByte()
        dst[offset + 1] = (value ushr 48).toByte()
        dst[offset + 2] = (value ushr 40).toByte()
        dst[offset + 3] = (value ushr 32).toByte()
        dst[offset + 4] = (value ushr 24).toByte()
        dst[offset + 5] = (value ushr 16).toByte()
        dst[offset + 6] = (value ushr 8).toByte()
        dst[offset + 7] = value.toByte()
    }

    private fun writeIntBE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }
}

data class EncryptedFrame(
    val frameType: Byte,
    val sequence: Long,
    val ciphertext: ByteArray
)

object IntegrityDigest {
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.toHexString()
    }

    fun newSha256(): MessageDigest = MessageDigest.getInstance("SHA-256")
}

fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
