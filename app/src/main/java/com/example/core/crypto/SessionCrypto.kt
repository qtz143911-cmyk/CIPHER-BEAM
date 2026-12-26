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
            verificationCode = sasCode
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

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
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

class SessionCipher(
    private val encryptKey: SecretKeySpec,
    private val decryptKey: SecretKeySpec,
    private val encryptIvPrefix: ByteArray,
    private val decryptIvPrefix: ByteArray,
    val verificationCode: String
) {
    private val encryptCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val decryptCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var txSequence = 0L
    private var rxExpectedSequence = 0L

    val cipherSuiteLabel: String = "ECDH P-256 · HKDF-SHA256 · AES-256-GCM"

    @Synchronized
    fun encryptFrame(frameType: Byte, plaintext: ByteArray, length: Int = plaintext.size): EncryptedFrame {
        val seq = txSequence++
        val nonce = buildNonce(encryptIvPrefix, seq)
        val aad = buildAad(frameType, seq, length)

        encryptCipher.init(Cipher.ENCRYPT_MODE, encryptKey, GCMParameterSpec(128, nonce))
        encryptCipher.updateAAD(aad)
        val ciphertext = encryptCipher.doFinal(plaintext, 0, length)
        return EncryptedFrame(frameType = frameType, sequence = seq, ciphertext = ciphertext)
    }

    @Synchronized
    fun decryptFrame(frameType: Byte, sequence: Long, ciphertext: ByteArray): ByteArray {
        if (sequence != rxExpectedSequence) {
            throw SecurityException("Frame sequence mismatch: expected $rxExpectedSequence, got $sequence")
        }
        rxExpectedSequence++
        val nonce = buildNonce(decryptIvPrefix, sequence)
        // Expected plaintext length equals ciphertext length minus 16-byte GCM authentication tag
        val expectedPlainLen = ciphertext.size - 16
        require(expectedPlainLen >= 0) { "Invalid encrypted frame payload size" }
        val aad = buildAad(frameType, sequence, expectedPlainLen)

        decryptCipher.init(Cipher.DECRYPT_MODE, decryptKey, GCMParameterSpec(128, nonce))
        decryptCipher.updateAAD(aad)
        return decryptCipher.doFinal(ciphertext)
    }

    private fun buildNonce(prefix: ByteArray, sequence: Long): ByteArray {
        val buffer = ByteBuffer.allocate(12)
        buffer.put(prefix, 0, 4)
        buffer.putLong(sequence)
        return buffer.array()
    }

    private fun buildAad(frameType: Byte, sequence: Long, plainLength: Int): ByteArray {
        val buffer = ByteBuffer.allocate(13)
        buffer.put(frameType)
        buffer.putLong(sequence)
        buffer.putInt(plainLength)
        return buffer.array()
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
