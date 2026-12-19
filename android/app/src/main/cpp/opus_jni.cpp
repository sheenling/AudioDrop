/*
 * JNI bridge for the optional Opus codec (libaudiodrop_opus.so).
 *
 * Built with the Android NDK when available (arm64-v8a / armeabi-v7a, static libopus with
 * -Wl,-z,max-page-size=16384). If the NDK / libopus is not present, the app never loads this
 * library and the PC falls back to PCM v2 through capability negotiation.
 */

#include <jni.h>
#include <opus.h>
#include <cstdint>

namespace {

struct TaggedHandle {
    void* ptr;
    int kind; // 0 = decoder, 1 = encoder
    int channels;
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_io_github_mkckr0_audio_1share_1app_service_OpusCodec_nativeCreateDecoder(JNIEnv*, jobject, jint sampleRate, jint channels)
{
    int err = 0;
    OpusDecoder* dec = opus_decoder_create(sampleRate, channels, &err);
    if (err != OPUS_OK || !dec) {
        return 0;
    }
    auto* h = new TaggedHandle{ dec, 0, channels };
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT jint JNICALL
Java_io_github_mkckr0_audio_1share_1app_service_OpusCodec_nativeDecode(
    JNIEnv* env, jobject, jlong handle, jbyteArray packet, jint offset, jint length, jshortArray out, jint frameSamples)
{
    auto* h = reinterpret_cast<TaggedHandle*>(handle);
    if (!h || !h->ptr || !out) {
        return -1;
    }
    if (frameSamples <= 0 || env->GetArrayLength(out) < frameSamples) {
        return -1;
    }
    // Validate the packet window before touching native memory: a negative offset/length or a
    // window past the end of the Java array would read out of bounds in opus_decode.
    if (offset < 0 || length < 0) {
        return -1;
    }
    if (length > 0) {
        if (!packet) {
            return -1;
        }
        jsize pktLen = env->GetArrayLength(packet);
        if (length > pktLen || offset > pktLen - length) {
            return -1;
        }
    }
    jbyte* pktPtr = length > 0 ? env->GetByteArrayElements(packet, nullptr) : nullptr;
    if (length > 0 && !pktPtr) {
        return -1;
    }
    jshort* outPtr = env->GetShortArrayElements(out, nullptr);
    if (!outPtr) {
        if (pktPtr) {
            env->ReleaseByteArrayElements(packet, pktPtr, JNI_ABORT);
        }
        return -1;
    }
    int n = opus_decode(reinterpret_cast<OpusDecoder*>(h->ptr),
                        pktPtr ? reinterpret_cast<const unsigned char*>(pktPtr) + offset : nullptr,
                        length > 0 ? length : 0, outPtr, frameSamples, 0);
    env->ReleaseShortArrayElements(out, outPtr, 0);
    if (pktPtr) {
        env->ReleaseByteArrayElements(packet, pktPtr, JNI_ABORT);
    }
    return n;
}

JNIEXPORT jint JNICALL
Java_io_github_mkckr0_audio_1share_1app_service_OpusCodec_nativeDecodePlc(
    JNIEnv* env, jobject, jlong handle, jshortArray out, jint frameSamples)
{
    auto* h = reinterpret_cast<TaggedHandle*>(handle);
    if (!h || !h->ptr || !out) {
        return -1;
    }
    if (frameSamples <= 0 || env->GetArrayLength(out) < frameSamples) {
        return -1;
    }
    jshort* outPtr = env->GetShortArrayElements(out, nullptr);
    if (!outPtr) {
        return -1;
    }
    int n = opus_decode(reinterpret_cast<OpusDecoder*>(h->ptr), nullptr, 0, outPtr, frameSamples, 0);
    env->ReleaseShortArrayElements(out, outPtr, 0);
    return n;
}

JNIEXPORT jlong JNICALL
Java_io_github_mkckr0_audio_1share_1app_service_OpusCodec_nativeCreateEncoder(
    JNIEnv*, jobject, jint sampleRate, jint channels, jint bitrate)
{
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(sampleRate, channels, OPUS_APPLICATION_AUDIO, &err);
    if (err != OPUS_OK || !enc) {
        return 0;
    }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(10));
    opus_encoder_ctl(enc, OPUS_SET_LSB_DEPTH(16));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
    auto* h = new TaggedHandle{ enc, 1, channels };
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT jint JNICALL
Java_io_github_mkckr0_audio_1share_1app_service_OpusCodec_nativeEncode(
    JNIEnv* env, jobject, jlong handle, jshortArray pcm, jint frameSamples, jbyteArray out)
{
    auto* h = reinterpret_cast<TaggedHandle*>(handle);
    if (!h || !h->ptr || !pcm || !out) {
        return -1;
    }
    if (frameSamples <= 0 || h->channels <= 0) {
        return -1;
    }
    // opus_encode reads frameSamples * channels interleaved samples: refuse a shorter buffer.
    jlong need = static_cast<jlong>(frameSamples) * static_cast<jlong>(h->channels);
    if (static_cast<jlong>(env->GetArrayLength(pcm)) < need) {
        return -1;
    }
    jsize outCap = env->GetArrayLength(out);
    if (outCap <= 0) {
        return -1;
    }
    jshort* pcmPtr = env->GetShortArrayElements(pcm, nullptr);
    if (!pcmPtr) {
        return -1;
    }
    jbyte* outPtr = env->GetByteArrayElements(out, nullptr);
    if (!outPtr) {
        env->ReleaseShortArrayElements(pcm, pcmPtr, JNI_ABORT);
        return -1;
    }
    int n = opus_encode(reinterpret_cast<OpusEncoder*>(h->ptr), pcmPtr, frameSamples,
                        reinterpret_cast<unsigned char*>(outPtr), outCap);
    env->ReleaseByteArrayElements(out, outPtr, 0);
    env->ReleaseShortArrayElements(pcm, pcmPtr, JNI_ABORT);
    return n;
}

JNIEXPORT void JNICALL
Java_io_github_mkckr0_audio_1share_1app_service_OpusCodec_nativeDestroy(JNIEnv*, jobject, jlong handle)
{
    if (!handle) {
        return;
    }
    auto* h = reinterpret_cast<TaggedHandle*>(handle);
    if (h->ptr) {
        if (h->kind == 1) {
            opus_encoder_destroy(reinterpret_cast<OpusEncoder*>(h->ptr));
        } else {
            opus_decoder_destroy(reinterpret_cast<OpusDecoder*>(h->ptr));
        }
    }
    delete h;
}

} // extern "C"
