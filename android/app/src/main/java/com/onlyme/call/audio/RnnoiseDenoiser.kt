package com.onlyme.call.audio

import android.media.AudioFormat
import android.util.Log
import io.livekit.android.audio.AudioBufferCallback
import java.nio.ByteBuffer

/**
 * Runs RNNoise over the outgoing microphone stream.
 *
 * Registered via LocalAudioTrack.setAudioBufferCallback, which hands us raw
 * AudioRecord PCM before WebRTC's APM and before Opus encoding, and publishes
 * whatever we leave in the buffer. Processing is therefore fully in place.
 *
 * RNNoise is fixed at 48 kHz mono, 480 samples (10 ms) per frame. Anything else
 * is passed through untouched rather than mangled - [bypassReason] records why,
 * so a silent bypass shows up in the UI instead of looking like "the AI does
 * nothing".
 */
class RnnoiseDenoiser : AudioBufferCallback {

    /** A/B switch. Flipped live from the UI during a call. */
    @Volatile
    var enabled: Boolean = true

    @Volatile
    var framesProcessed: Long = 0L
        private set

    /** Non-null when audio is being passed through unprocessed. */
    @Volatile
    var bypassReason: String? = null
        private set

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var released: Boolean = false

    private val frameSize: Int = if (RnnoiseNative.available) {
        runCatching { RnnoiseNative.nativeFrameSize() }.getOrDefault(FALLBACK_FRAME_SIZE)
    } else {
        FALLBACK_FRAME_SIZE
    }

    init {
        if (!RnnoiseNative.available) {
            bypassReason = "native library failed to load: ${RnnoiseNative.loadError}"
            Log.e(TAG, bypassReason!!)
        }
    }

    override fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        // Always return the capture timestamp unchanged; we only mutate samples.
        if (!enabled || released || !RnnoiseNative.available) {
            return captureTimeNs
        }

        val is16Bit = audioFormat == AudioFormat.ENCODING_PCM_16BIT ||
            audioFormat == AudioFormat.ENCODING_DEFAULT
        if (!is16Bit) {
            bypass("unsupported audioFormat=$audioFormat (need PCM 16-bit)")
            return captureTimeNs
        }
        if (sampleRate != REQUIRED_SAMPLE_RATE) {
            bypass("sampleRate=$sampleRate (RNNoise needs $REQUIRED_SAMPLE_RATE)")
            return captureTimeNs
        }
        if (channelCount != 1) {
            bypass("channelCount=$channelCount (need mono)")
            return captureTimeNs
        }

        val byteCount = if (bytesRead > 0) minOf(bytesRead, buffer.remaining()) else buffer.remaining()
        val numSamples = byteCount / BYTES_PER_SAMPLE
        if (numSamples <= 0 || numSamples % frameSize != 0) {
            bypass("got $numSamples samples, not a multiple of $frameSize")
            return captureTimeNs
        }

        if (handle == 0L) {
            handle = RnnoiseNative.nativeCreate()
            if (handle == 0L) {
                bypass("rnnoise_create returned null")
                return captureTimeNs
            }
            Log.i(TAG, "RNNoise ready: ${sampleRate}Hz mono, frame=$frameSize")
        }

        val frames = RnnoiseNative.nativeProcess(handle, buffer, buffer.position(), numSamples)
        if (frames < 0) {
            bypass("nativeProcess rejected the buffer (not direct?)")
        } else {
            framesProcessed += frames
            bypassReason = null
        }
        return captureTimeNs
    }

    /** Frees the native state. Safe to call more than once. */
    fun release() {
        released = true
        val h = handle
        handle = 0L
        if (h != 0L) {
            RnnoiseNative.nativeDestroy(h)
        }
    }

    private fun bypass(reason: String) {
        if (bypassReason != reason) {
            bypassReason = reason
            Log.w(TAG, "passing audio through unprocessed: $reason")
        }
    }

    private companion object {
        const val TAG = "RnnoiseDenoiser"
        const val REQUIRED_SAMPLE_RATE = 48000
        const val BYTES_PER_SAMPLE = 2
        const val FALLBACK_FRAME_SIZE = 480
    }
}
