package com.example

import com.example.core.crypto.EphemeralKeyExchange
import com.example.core.model.SpeedUnit
import com.example.core.model.TransferTelemetryFormatter
import com.example.core.protocol.TransferProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.SecureRandom
import javax.crypto.AEADBadTagException

@RunWith(RobolectricTestRunner::class)
class CryptoAndTelemetryTest {

    @Test
    fun ecdhHandshake_derivesMatchingSasAndEncryptsBidirectionally() {
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val initiator = EphemeralKeyExchange()
        val responder = EphemeralKeyExchange()

        val txCipher = initiator.deriveSessionCipher(
            peerPublicKeyBase64 = responder.publicKeyBase64,
            isInitiator = true,
            sessionSalt = salt
        )
        val rxCipher = responder.deriveSessionCipher(
            peerPublicKeyBase64 = initiator.publicKeyBase64,
            isInitiator = false,
            sessionSalt = salt
        )

        assertEquals(txCipher.verificationCode, rxCipher.verificationCode)
        assertEquals(6, txCipher.verificationCode.length)

        val payload = "CipherBeam E2EE payload test 12345!".toByteArray(Charsets.UTF_8)
        val encrypted = txCipher.encryptFrame(TransferProtocol.FrameType.FILE_CHUNK, payload)
        val decrypted = rxCipher.decryptFrame(encrypted.frameType, encrypted.sequence, encrypted.ciphertext)
        assertArrayEquals(payload, decrypted)

        // Reverse direction check
        val ack = "ok".toByteArray(Charsets.UTF_8)
        val encAck = rxCipher.encryptFrame(TransferProtocol.FrameType.TRANSFER_ACCEPT, ack)
        val decAck = txCipher.decryptFrame(encAck.frameType, encAck.sequence, encAck.ciphertext)
        assertArrayEquals(ack, decAck)
    }

    @Test(expected = AEADBadTagException::class)
    fun gcmFrame_rejectsTamperedCiphertext() {
        val salt = ByteArray(32)
        val initiator = EphemeralKeyExchange()
        val responder = EphemeralKeyExchange()
        val tx = initiator.deriveSessionCipher(responder.publicKeyBase64, true, salt)
        val rx = responder.deriveSessionCipher(initiator.publicKeyBase64, false, salt)

        val encrypted = tx.encryptFrame(TransferProtocol.FrameType.FILE_CHUNK, "secret".toByteArray())
        val tampered = encrypted.ciphertext.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()
        rx.decryptFrame(encrypted.frameType, encrypted.sequence, tampered)
    }

    @Test(expected = SecurityException::class)
    fun gcmFrame_rejectsOutOfOrderSequence() {
        val salt = ByteArray(32)
        val initiator = EphemeralKeyExchange()
        val responder = EphemeralKeyExchange()
        val tx = initiator.deriveSessionCipher(responder.publicKeyBase64, true, salt)
        val rx = responder.deriveSessionCipher(initiator.publicKeyBase64, false, salt)

        val frame0 = tx.encryptFrame(TransferProtocol.FrameType.FILE_CHUNK, "first".toByteArray())
        val frame1 = tx.encryptFrame(TransferProtocol.FrameType.FILE_CHUNK, "second".toByteArray())
        assertTrue(frame1.sequence > frame0.sequence)
        rx.decryptFrame(frame1.frameType, frame1.sequence, frame1.ciphertext)
    }

    @Test
    fun telemetryFormatter_formatsBytesAndBitsAndEta() {
        val bytesPerSecond = 1_048_576.0 // 1 MiB/s
        assertEquals("1,024 KB/s", TransferTelemetryFormatter.formatSpeedCompact(bytesPerSecond, SpeedUnit.KB_PER_SEC))
        assertEquals("1.00 MB/s", TransferTelemetryFormatter.formatSpeedCompact(bytesPerSecond, SpeedUnit.MB_PER_SEC))
        assertEquals("8.39 Mbps", TransferTelemetryFormatter.formatSpeedCompact(bytesPerSecond, SpeedUnit.MEGABITS_PER_SEC))
        assertEquals("01:05", TransferTelemetryFormatter.formatEta(65L))
        assertEquals("12s", TransferTelemetryFormatter.formatEta(12L))
    }

    @Test
    fun zeroAllocAndLaneCipher_roundTripWorksAcrossIndependentLanes() {
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val initiator = EphemeralKeyExchange()
        val responder = EphemeralKeyExchange()
        val txParent = initiator.deriveSessionCipher(responder.publicKeyBase64, true, salt)
        val rxParent = responder.deriveSessionCipher(initiator.publicKeyBase64, false, salt)

        assertEquals(txParent.deriveLaneAuthTokenHex(), rxParent.deriveLaneAuthTokenHex())

        val payload = ByteArray(64 * 1024).also { SecureRandom().nextBytes(it) }
        val wireBuf = ByteArray(TransferProtocol.FRAME_HEADER_BYTES + payload.size + TransferProtocol.GCM_TAG_BYTES)
        val plainOut = ByteArray(payload.size)

        for (lane in 0 until 4) {
            val txLane = txParent.deriveLaneCipher(lane)
            val rxLane = rxParent.deriveLaneCipher(lane)
            val (seq, cipherLen) = txLane.encryptFrameInto(
                frameType = TransferProtocol.FrameType.FILE_CHUNK_STRIPED,
                plaintext = payload,
                plainOffset = 0,
                plainLength = payload.size,
                outBuffer = wireBuf,
                outOffset = TransferProtocol.FRAME_HEADER_BYTES
            )
            val plainLen = rxLane.decryptFrameInto(
                frameType = TransferProtocol.FrameType.FILE_CHUNK_STRIPED,
                sequence = seq,
                ciphertext = wireBuf,
                cipherOffset = TransferProtocol.FRAME_HEADER_BYTES,
                cipherLength = cipherLen,
                outBuffer = plainOut,
                outOffset = 0
            )
            assertEquals(payload.size, plainLen)
            assertArrayEquals(payload, plainOut)
        }
    }
}
