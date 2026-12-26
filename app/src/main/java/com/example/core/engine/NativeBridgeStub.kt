package com.example.core.engine

import android.os.Build
import com.example.core.model.EngineMode
import com.example.core.model.NativeBridgeStatus

/**
 * Extension bridge prepared for plugging in your existing Rust or C++ transfer engine.
 *
 * How to attach your native library later:
 * 1. Rust path: Build with `cargo-ndk` targeting `arm64-v8a` / `armeabi-v7a` / `x86_64`
 *    into `app/src/main/jniLibs/<abi>/libcipherbeam_native.so` (or bind with UniFFI).
 * 2. C++ path: Add `app/src/main/cpp/CMakeLists.txt` and configure `externalNativeBuild`
 *    inside `app/build.gradle.kts`.
 * 3. Export JNI functions matching the suggested signatures below (e.g., X25519 +
 *    ChaCha20-Poly1305, parallel TCP streams, QUIC, or zero-copy sendfile).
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
            NativeBridgeStatus(
                libraryLoaded = true,
                libraryName = "lib$LIBRARY_NAME.so",
                abi = abi,
                activeBackend = EngineMode.NATIVE_RUST_CPP_STUB,
                notes = "Native Rust/C++ library detected. Implement NativeTransferEngine to route transfers through JNI."
            )
        } else {
            NativeBridgeStatus(
                libraryLoaded = false,
                libraryName = "lib$LIBRARY_NAME.so",
                abi = abi,
                activeBackend = EngineMode.KOTLIN_PROTOTYPE,
                notes = "Running verified Kotlin E2EE prototype (ECDH P-256 + AES-256-GCM). Drop lib$LIBRARY_NAME.so into jniLibs/$abi to enable the Rust/C++ data plane."
            )
        }
    }

    /**
     * Suggested JNI hook signatures for your Rust/C++ engine:
     *
     * external fun nativeGetEngineVersion(): String
     * external fun nativeStartServer(bindPort: Int, socketBufferBytes: Int): Int
     * external fun nativeSendFileEncrypted(
     *     host: String,
     *     port: Int,
     *     fd: Int,
     *     fileName: String,
     *     fileSize: Long,
     *     chunkSizeBytes: Int,
     *     callback: NativeProgressCallback
     * ): Int
     * external fun nativeCancelSession(sessionId: String)
     */
    interface NativeProgressCallback {
        fun onHandshakeVerified(verificationCode: String, cipherSuite: String)
        fun onProgress(bytesTransferred: Long, totalBytes: Long, bytesPerSecond: Double, etaSeconds: Long)
        fun onCompleted(sha256Hex: String)
        fun onError(code: Int, message: String)
    }
}
