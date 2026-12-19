/*
 *    Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.github.mkckr0.audio_share_app.service

/**
 * Optional Opus wrapper around the NDK libopus JNI library `libaudiodrop_opus.so`.
 *
 * 0.2.0 APKs bundle the library in `jniLibs/<abi>/` (built from Opus 1.6.1 + opus_jni.cpp with the
 * Android NDK, arm64-v8a and armeabi-v7a), so Opus is available on both shipped splits. The
 * library is only loaded when Opus is actually requested/negotiated (isAvailable() is lazy).
 * Default PCM never loads or initialises it. If a custom build omits the .so, every API reports
 * unavailable and the PC falls back to PCM v2 via capability negotiation.
 */
object OpusCodec {
    /**
     * Loads libaudiodrop_opus on first use and caches the outcome. The Context parameter of
     * [isAvailable] is kept for source compatibility but no longer used: the shipped APK sets
     * extractNativeLibs=false, so the .so lives uncompressed inside the APK and never appears in
     * nativeLibraryDir — probing that directory always reported "unavailable".
     */
    private val loaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("audiodrop_opus")
            true
        }.getOrElse { false }
    }

    /**
     * Availability check. Attempts to load the library once (cached) and answers from that result;
     * the no-arg form (used by UplinkSender after negotiation) and the Context form are equivalent.
     */
    @Suppress("UNUSED_PARAMETER")
    fun isAvailable(context: android.content.Context? = null): Boolean = loaded

    class Decoder(sampleRate: Int, channels: Int) : AutoCloseable {
        @Volatile
        private var handle: Long = 0
        private var frameCount = 0

        init {
            require(loaded) { "libaudiodrop_opus unavailable" }
            handle = nativeCreateDecoder(sampleRate, channels)
            require(handle != 0L) { "opus decoder create failed" }
        }

        /** Decodes one Opus packet into interleaved 16-bit PCM; returns samples per channel or < 0. */
        fun decode(packet: ByteArray, offset: Int, length: Int, out: ShortArray, frameSamples: Int): Int {
            if (handle == 0L) return -1
            frameCount = nativeDecode(handle, packet, offset, length, out, frameSamples)
            return frameCount
        }

        /** PLC: generates one concealed frame into out; returns samples per channel or < 0. */
        fun decodePlc(out: ShortArray, frameSamples: Int): Int {
            if (handle == 0L) return -1
            return nativeDecodePlc(handle, out, frameSamples)
        }

        @Synchronized
        override fun close() {
            if (handle != 0L) {
                nativeDestroy(handle)
                handle = 0
            }
        }
    }

    class Encoder(sampleRate: Int, channels: Int, bitrate: Int) : AutoCloseable {
        @Volatile
        private var handle: Long = 0

        init {
            require(loaded) { "libaudiodrop_opus unavailable" }
            handle = nativeCreateEncoder(sampleRate, channels, bitrate)
            require(handle != 0L) { "opus encoder create failed" }
        }

        /** Encodes interleaved 16-bit PCM; returns packet bytes written into out or < 0. */
        fun encode(pcm: ShortArray, frameSamples: Int, out: ByteArray): Int {
            if (handle == 0L) return -1
            return nativeEncode(handle, pcm, frameSamples, out)
        }

        @Synchronized
        override fun close() {
            if (handle != 0L) {
                nativeDestroy(handle)
                handle = 0
            }
        }
    }

    private external fun nativeCreateDecoder(sampleRate: Int, channels: Int): Long
    private external fun nativeDecode(handle: Long, packet: ByteArray, offset: Int, length: Int, out: ShortArray, frameSamples: Int): Int
    private external fun nativeDecodePlc(handle: Long, out: ShortArray, frameSamples: Int): Int
    private external fun nativeCreateEncoder(sampleRate: Int, channels: Int, bitrate: Int): Long
    private external fun nativeEncode(handle: Long, pcm: ShortArray, frameSamples: Int, out: ByteArray): Int
    private external fun nativeDestroy(handle: Long)
}
