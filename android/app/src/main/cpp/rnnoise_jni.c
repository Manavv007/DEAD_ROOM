/*
 * JNI bridge to RNNoise.
 *
 * Called from LocalAudioTrack.setAudioBufferCallback, i.e. on raw microphone
 * PCM straight out of AudioRecord, before WebRTC's APM and before Opus
 * encoding. That hook hands us a direct ByteBuffer and publishes whatever we
 * leave in it, so all processing here is done in place with no copies.
 *
 * RNNoise contract (see include/rnnoise.h and examples/rnnoise_demo.c):
 *   - exactly rnnoise_get_frame_size() samples per call (480 = 10 ms @ 48 kHz)
 *   - samples are float but in int16 RANGE, not normalised to [-1, 1]
 *   - in-place is supported: rnnoise_process_frame(st, x, x)
 */

#include <jni.h>
#include <stdint.h>
#include <math.h>
#include <android/log.h>

#include "rnnoise.h"

#define LOG_TAG "RnnoiseJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define JNI_EXPORT __attribute__((visibility("default")))

JNI_EXPORT JNIEXPORT jint JNICALL
Java_com_onlyme_call_audio_RnnoiseNative_nativeFrameSize(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    return rnnoise_get_frame_size();
}

JNI_EXPORT JNIEXPORT jlong JNICALL
Java_com_onlyme_call_audio_RnnoiseNative_nativeCreate(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    DenoiseState *st = rnnoise_create(NULL);
    if (st == NULL) {
        LOGE("rnnoise_create failed");
        return 0;
    }
    LOGI("rnnoise created, frame size %d", rnnoise_get_frame_size());
    return (jlong) (intptr_t) st;
}

JNI_EXPORT JNIEXPORT void JNICALL
Java_com_onlyme_call_audio_RnnoiseNative_nativeDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    if (handle != 0) {
        rnnoise_destroy((DenoiseState *) (intptr_t) handle);
    }
}

/*
 * Denoises numSamples of 16-bit mono PCM in place.
 *
 * numSamples must be a whole number of RNNoise frames; the caller checks this.
 * Returns the number of frames processed, or -1 if the buffer was unusable.
 */
JNI_EXPORT JNIEXPORT jint JNICALL
Java_com_onlyme_call_audio_RnnoiseNative_nativeProcess(JNIEnv *env,
                                                      jobject thiz,
                                                      jlong handle,
                                                      jobject directBuffer,
                                                      jint byteOffset,
                                                      jint numSamples) {
    (void) thiz;

    DenoiseState *st = (DenoiseState *) (intptr_t) handle;
    if (st == NULL) {
        return -1;
    }

    uint8_t *base = (uint8_t *) (*env)->GetDirectBufferAddress(env, directBuffer);
    if (base == NULL) {
        /* Not a direct buffer - we cannot process without a copy, so bail and
         * let the caller pass the audio through untouched. */
        return -1;
    }

    const int frame = rnnoise_get_frame_size();
    if (frame <= 0 || numSamples <= 0 || (numSamples % frame) != 0) {
        return -1;
    }

    int16_t *pcm = (int16_t *) (base + byteOffset);
    float scratch[480];
    if (frame > (int) (sizeof(scratch) / sizeof(scratch[0]))) {
        return -1;
    }

    int frames = 0;
    for (int offset = 0; offset < numSamples; offset += frame) {
        for (int i = 0; i < frame; i++) {
            scratch[i] = (float) pcm[offset + i];
        }

        rnnoise_process_frame(st, scratch, scratch);

        for (int i = 0; i < frame; i++) {
            float v = scratch[i];
            if (v > 32767.0f) {
                v = 32767.0f;
            } else if (v < -32768.0f) {
                v = -32768.0f;
            }
            pcm[offset + i] = (int16_t) lrintf(v);
        }
        frames++;
    }

    return frames;
}
