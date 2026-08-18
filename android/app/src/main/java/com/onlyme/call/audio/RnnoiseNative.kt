package com.onlyme.call.audio

import java.nio.ByteBuffer

/**
 * Thin binding to librnnoise_jni.so.
 *
 * Declared as a Kotlin `object`, so these compile to instance methods and the
 * C side receives a jobject (not a jclass) as its second argument.
 */
internal object RnnoiseNative {

    @Volatile
    var available: Boolean = false
        private set

    var loadError: String? = null
        private set

    init {
        available = try {
            System.loadLibrary("rnnoise_jni")
            true
        } catch (e: Throwable) {
            loadError = e.message ?: e.toString()
            false
        }
    }

    external fun nativeFrameSize(): Int

    external fun nativeCreate(): Long

    external fun nativeDestroy(handle: Long)

    /**
     * Denoises [numSamples] of 16-bit mono PCM in place inside [buffer].
     * Returns frames processed, or -1 if the buffer could not be used.
     */
    external fun nativeProcess(
        handle: Long,
        buffer: ByteBuffer,
        byteOffset: Int,
        numSamples: Int,
    ): Int
}
