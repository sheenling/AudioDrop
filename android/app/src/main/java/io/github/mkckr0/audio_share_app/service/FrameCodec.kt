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

/** 14-byte PCM v2 / Opus frame header (all little-endian). */
data class FrameHeader(
    val seq: Int,
    val ts: Int,
    val flags: Int,
    val payloadLen: Int,
)

object FrameCodec {
    const val HEADER_SIZE = 14
    const val MAGIC0 = 0x41 // 'A'
    const val MAGIC1 = 0x44 // 'D'
    const val VERSION = 2
    const val MAX_DATAGRAM = 1454
    const val MAX_PAYLOAD = 1440

    const val FLAG_RESET = 0x01
    const val FLAG_SILENCE = 0x02
    const val FLAG_FEC = 0x04
    const val FLAG_OPUS = 0x08

    fun putShortLE(out: ByteArray, off: Int, value: Int) {
        out[off] = (value and 0xFF).toByte()
        out[off + 1] = ((value shr 8) and 0xFF).toByte()
    }

    fun putIntLE(out: ByteArray, off: Int, value: Int) {
        out[off] = (value and 0xFF).toByte()
        out[off + 1] = ((value shr 8) and 0xFF).toByte()
        out[off + 2] = ((value shr 16) and 0xFF).toByte()
        out[off + 3] = ((value shr 24) and 0xFF).toByte()
    }

    fun getShortLE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    fun getIntLE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    /** Signed wrap-around difference: `a` newer than `b` when `seqDiff(a, b) > 0`. */
    fun seqDiff(a: Int, b: Int): Int = a - b

    fun writeHeader(out: ByteArray, off: Int, seq: Int, ts: Int, flags: Int, payloadLen: Int) {
        out[off] = MAGIC0.toByte()
        out[off + 1] = MAGIC1.toByte()
        out[off + 2] = VERSION.toByte()
        out[off + 3] = (flags and 0xFF).toByte()
        putIntLE(out, off + 4, seq)
        putIntLE(out, off + 8, ts)
        putShortLE(out, off + 12, payloadLen)
    }

    /** Validates magic/version/length; returns null for malformed or truncated frames. */
    fun parse(buf: ByteArray, off: Int, len: Int): FrameHeader? {
        if (len < HEADER_SIZE || off < 0 || off + len > buf.size) {
            return null
        }
        if ((buf[off].toInt() and 0xFF) != MAGIC0 || (buf[off + 1].toInt() and 0xFF) != MAGIC1) {
            return null
        }
        if ((buf[off + 2].toInt() and 0xFF) != VERSION) {
            return null
        }
        val flags = buf[off + 3].toInt() and 0xFF
        val seq = getIntLE(buf, off + 4)
        val ts = getIntLE(buf, off + 8)
        val payloadLen = getShortLE(buf, off + 12)
        if (payloadLen > MAX_PAYLOAD || HEADER_SIZE + payloadLen > len || HEADER_SIZE + payloadLen > MAX_DATAGRAM) {
            return null
        }
        return FrameHeader(seq, ts, flags, payloadLen)
    }

    /** Builds a complete frame (header + payload bytes from `payload[0..payloadLen)`). */
    fun build(seq: Int, ts: Int, flags: Int, payload: ByteArray, payloadLen: Int = payload.size): ByteArray {
        val out = ByteArray(HEADER_SIZE + payloadLen)
        writeHeader(out, 0, seq, ts, flags, payloadLen)
        System.arraycopy(payload, 0, out, HEADER_SIZE, payloadLen)
        return out
    }
}
