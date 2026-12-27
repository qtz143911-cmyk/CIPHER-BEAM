package com.example.core.engine

import android.os.Build
import com.example.core.model.EngineMode
import com.example.core.model.NativeBridgeStatus

/**
 * Native C++17 JNI bridge (libcipherbeam_native.so) providing:
 * - Constant-time RFC 7748 X25519 key exchange
 * - Zero-copy RFC 8439 ChaCha20-Poly1305 AEAD using GetPrimitiveArrayCritical
 *
 * Falls back gracefully to Kotlin ECDH P-256 + AES-256-GCM if the native library
 * is unavailable (e.g. JVM unit tests).
 */
object NativeBridgeStub {
    const val LIBRARY_NAME = "cipherbeam_native"

    val isNativeLibraryLoaded: Boolean = try {
        System.loadLibrary(LIBRARY_NAME)
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    fun inspectStatus(): NativeBridgeStatus {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        return if (isNativeLibraryLoaded) {
            val engineLabel = try {
                nativeGetEngineVersion()
            } catch (_: Throwable) {
                "lib$LIBRARY_NAME.so"
            }
            NativeBridgeStatus(
                libraryLoaded = true,
                libraryName = "lib$LIBRARY_NAME.so",
                abi = abi,
                activeBackend = EngineMode.NATIVE_RUST_CPP_STUB,
                notes = "Active: $engineLabel · Zero-copy JNI data plane loaded on $abi."
            )
        } else {
            NativeBridgeStatus(
                libraryLoaded = false,
                libraryName = "lib$LIBRARY_NAME.so",
                abi = abi,
                activeBackend = EngineMode.KOTLIN_PROTOTYPE,
                notes = "Native library not loaded; using Kotlin E2EE fallback (ECDH P-256 + AES-256-GCM)."
            )
        }
    }

    @JvmStatic
    external fun nativeGetEngineVersion(): String

    @JvmStatic
    external fun nativeX25519PublicKey(privKey: ByteArray): ByteArray

    @JvmStatic
    external fun nativeX25519SharedSecret(privKey: ByteArray, peerPubKey: ByteArray): ByteArray

    /**
     * Encrypts [plainLen] bytes of [plaintext] starting at [plainOffset] into [outBuffer]
     * starting at [outOffset], appending the 16-byte Poly1305 tag.
     * Returns ciphertext length (plainLen + 16), or -1 on error.
     */
    @JvmStatic
    external fun nativeChaCha20Poly1305Seal(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
        plainOffset: Int,
        plainLen: Int,
        outBuffer: ByteArray,
        outOffset: Int
    ): Int

    /**
     * Verifies the 16-byte Poly1305 tag and decrypts [cipherLen] bytes of [ciphertext]
     * starting at [cipherOffset] into [outBuffer] starting at [outOffset].
     * Returns plaintext length (cipherLen - 16), or -1 if authentication fails.
     */
    @JvmStatic
    external fun nativeChaCha20Poly1305Open(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray,
        cipherOffset: Int,
        cipherLen: Int,
        outBuffer: ByteArray,
        outOffset: Int
    ): Int
}
