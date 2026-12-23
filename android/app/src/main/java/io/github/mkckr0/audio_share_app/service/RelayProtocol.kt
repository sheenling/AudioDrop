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

import java.util.Random

/**
 * Pure wire helpers for AudioDrop Relay v1 (ARP/1), see protos/relay.proto.
 *
 * Frame: `u32le len | u8 type | body[len-1]` with `1 <= len <= 16384` (MEDIA `<= 1500`).
 * Control bodies are protobuf messages; MEDIA bodies are raw binary
 * (`u16le stream_id | 14-byte AudioDrop v2 header | Opus payload`).
 * Nothing in this file touches Android so it is covered by plain JVM unit tests.
 */
object RelayFrame {
    const val TYPE_AUTH = 0x01
    const val TYPE_WELCOME = 0x02
    const val TYPE_PUBLISH_REQ = 0x03
    const val TYPE_PUBLISH_RESULT = 0x04
    const val TYPE_SUBSCRIBE = 0x05
    const val TYPE_STREAM_EVENT = 0x06
    const val TYPE_PING = 0x07
    const val TYPE_PONG = 0x08
    const val TYPE_ERROR = 0x09
    const val TYPE_UNPUBLISH = 0x0A
    const val TYPE_MEDIA = 0x10

    /** Largest accepted `u32le len` value for any frame. */
    const val MAX_LEN = 16384

    /** Largest accepted `u32le len` value for a MEDIA frame (type byte included). */
    const val MAX_MEDIA_LEN = 1500

    /** Bytes of the `u32le len` prefix. */
    const val PREFIX_SIZE = 4

    /** Value written into the length field: one type byte plus [bodyLen] body bytes. */
    fun frameLength(bodyLen: Int): Int = 1 + bodyLen

    /**
     * Builds a complete frame (`u32le len | type | body`).
     * @throws IllegalArgumentException when the frame would exceed [MAX_LEN].
     */
    fun encode(type: Int, body: ByteArray, off: Int = 0, len: Int = body.size): ByteArray {
        require(off >= 0 && len >= 0 && off + len <= body.size) { "invalid body window" }
        val flen = frameLength(len)
        require(flen in 1..MAX_LEN) { "relay frame too large: $flen" }
        val out = ByteArray(PREFIX_SIZE + flen)
        putU32LE(out, 0, flen)
        out[PREFIX_SIZE] = (type and 0xFF).toByte()
        System.arraycopy(body, off, out, PREFIX_SIZE + 1, len)
        return out
    }

    fun putU32LE(out: ByteArray, off: Int, value: Int) {
        out[off] = (value and 0xFF).toByte()
        out[off + 1] = ((value shr 8) and 0xFF).toByte()
        out[off + 2] = ((value shr 16) and 0xFF).toByte()
        out[off + 3] = ((value shr 24) and 0xFF).toByte()
    }

    fun getU32LE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)
}

/** One complete relay frame as read from the stream. [body] is a fresh copy. */
class RelayWireFrame(val type: Int, val body: ByteArray)

/** Thrown when the peer violates the framing rules (e.g. an out-of-range length field). */
class RelayProtocolException(message: String) : Exception(message)

/**
 * Incremental frame parser. Bytes may arrive in arbitrary chunks (TLS records, partial reads);
 * [next] returns complete frames only and keeps the remainder buffered.
 */
class RelayFrameDecoder {
    private var buf = ByteArray(4096)
    private var len = 0

    fun append(data: ByteArray, off: Int, n: Int) {
        if (n <= 0) return
        ensure(len + n)
        System.arraycopy(data, off, buf, len, n)
        len += n
    }

    /** Number of buffered but not yet consumed bytes (diagnostics / tests). */
    fun buffered(): Int = len

    /**
     * Pops the next complete frame, or null when more bytes are needed.
     * @throws RelayProtocolException when a length prefix outside `1..16384` is seen.
     */
    fun next(): RelayWireFrame? {
        if (len < RelayFrame.PREFIX_SIZE) return null
        val flen = RelayFrame.getU32LE(buf, 0)
        if (flen < 1 || flen > RelayFrame.MAX_LEN) {
            throw RelayProtocolException("invalid relay frame length $flen")
        }
        val total = RelayFrame.PREFIX_SIZE + flen
        if (len < total) return null
        val type = buf[RelayFrame.PREFIX_SIZE].toInt() and 0xFF
        val body = buf.copyOfRange(RelayFrame.PREFIX_SIZE + 1, total)
        val rest = len - total
        if (rest > 0) {
            System.arraycopy(buf, total, buf, 0, rest)
        }
        len = rest
        return RelayWireFrame(type, body)
    }

    fun reset() {
        len = 0
    }

    private fun ensure(capacity: Int) {
        if (capacity <= buf.size) return
        var next = buf.size * 2
        while (next < capacity) next *= 2
        buf = buf.copyOf(next)
    }
}

/** Room stream description as carried by Welcome.streams and StreamEvent.stream. */
data class RelayStreamInfo(
    val streamId: Int,
    val identity: String,
    val label: String,
    val sourceKind: String,
    val channels: Int,
    val frameMs: Int,
    val bitrateBps: Int,
)

/** Parsed relay MEDIA body: `u16le stream_id | 14-byte v2 header | Opus payload`. */
class RelayMediaBody(
    val streamId: Int,
    val header: FrameHeader,
    val payload: ByteArray,
    val payloadOffset: Int,
    val payloadLen: Int,
)

/**
 * MEDIA frame body helpers. The relay only transports Opus frames (`flags` bit 3 set) and never
 * rewrites seq / timestamp / payload; anything else is rejected on build and ignored on parse.
 */
object RelayMedia {
    /** 2-byte stream id + 14-byte AudioDrop v2 header. */
    const val BODY_PREFIX = 2 + FrameCodec.HEADER_SIZE

    /**
     * Builds the raw MEDIA body from a complete 14-byte v2 frame (header + Opus payload).
     * @return null when the stream id is not 1..65535, the v2 header is malformed, the payload
     *   length does not match, or the Opus flag is missing.
     */
    fun buildBody(streamId: Int, frame14: ByteArray, off: Int = 0, len: Int = frame14.size): ByteArray? {
        if (streamId !in 1..0xFFFF) return null
        if (len < FrameCodec.HEADER_SIZE + 1) return null
        val header = FrameCodec.parse(frame14, off, len) ?: return null
        if ((header.flags and FrameCodec.FLAG_OPUS) == 0) return null
        if (header.payloadLen <= 0 || header.payloadLen > FrameCodec.MAX_PAYLOAD) return null
        if (FrameCodec.HEADER_SIZE + header.payloadLen != len) return null
        val body = ByteArray(2 + len)
        FrameCodec.putShortLE(body, 0, streamId)
        System.arraycopy(frame14, off, body, 2, len)
        return body
    }

    /** Builds a complete, framed MEDIA packet (outer length/type included). */
    fun buildFrame(streamId: Int, frame14: ByteArray, off: Int = 0, len: Int = frame14.size): ByteArray? {
        val body = buildBody(streamId, frame14, off, len) ?: return null
        if (RelayFrame.frameLength(body.size) > RelayFrame.MAX_MEDIA_LEN) return null
        return RelayFrame.encode(RelayFrame.TYPE_MEDIA, body)
    }

    /**
     * Parses a MEDIA body. Returns null for anything that is not exactly one Opus v2 frame:
     * wrong size, bad magic/version, payload_len mismatch or missing Opus flag (non-Opus frames
     * are ignored on the relay).
     */
    fun parseBody(body: ByteArray): RelayMediaBody? {
        if (body.size < BODY_PREFIX + 1) return null
        val streamId = FrameCodec.getShortLE(body, 0)
        if (streamId !in 1..0xFFFF) return null
        val frameLen = body.size - 2
        val header = FrameCodec.parse(body, 2, frameLen) ?: return null
        if ((header.flags and FrameCodec.FLAG_OPUS) == 0) return null
        if (header.payloadLen <= 0 || header.payloadLen > FrameCodec.MAX_PAYLOAD) return null
        if (FrameCodec.HEADER_SIZE + header.payloadLen != frameLen) return null
        return RelayMediaBody(
            streamId = streamId,
            header = header,
            payload = body,
            payloadOffset = 2 + FrameCodec.HEADER_SIZE,
            payloadLen = header.payloadLen,
        )
    }
}

/**
 * Result of handing one media frame to the relay client's bounded send queue (tri-state: the
 * difference between "queued, an older frame was dropped" and "not queued because the link or
 * publisher assignment is gone" matters to the publisher).
 */
enum class RelaySendResult {
    /** Queued; the writer thread will send it. */
    QUEUED,

    /** Queued after dropping the oldest queued media frame to make room (≈200 ms queue full). */
    DROPPED,

    /** Not queued: no live connection, not the assigned publisher stream, or invalid frame. */
    CLOSED,
    ;

    /** True when the frame entered the queue (with or without dropping an older one). */
    val accepted: Boolean get() = this != CLOSED
}

/** What to do with a PUBLISH_RESULT (type 0x04) after comparing the sent and wanted configs. */
enum class RelayPublishAction {
    /** The result belongs to the current wish and granted a stream: publish it. */
    ACCEPT_SUCCESS,

    /** The result belongs to the current wish and failed: report the failure. */
    REPORT_FAILURE,

    /** Stale success (config changed / publishing cancelled): UNPUBLISH the grant, retry if wanted. */
    STALE_RELEASE_AND_RETRY,

    /** Stale failure (config changed): retry the config that is wanted now. */
    STALE_RETRY,

    /** Stale failure after cancelling: nothing to release and nothing to retry. */
    STALE_DROP,
}

/**
 * Pure reconciliation rules for PUBLISH_RESULT when the user can change or cancel the publish
 * request while a PUBLISH_REQ is in flight. A result is only for the current wish when the config
 * that was sent with the pending request ([sent]) still equals the currently wanted config
 * ([want]); anything else is stale and must never start a publisher with mismatched metadata.
 */
object RelayPublishPolicy {
    fun onResult(ok: Boolean, sent: PublishConfig?, want: PublishConfig?): RelayPublishAction {
        if (sent == null) return RelayPublishAction.STALE_DROP // no request on record: ignore
        val current = want == sent // non-null sent; equality implies want != null too
        return when {
            current && ok -> RelayPublishAction.ACCEPT_SUCCESS
            current && !ok -> RelayPublishAction.REPORT_FAILURE
            ok -> RelayPublishAction.STALE_RELEASE_AND_RETRY
            want == null -> RelayPublishAction.STALE_DROP
            else -> RelayPublishAction.STALE_RETRY
        }
    }
}

/**
 * Reconnect backoff: 0.5 / 1 / 2 / 4 / 8 s with ±20 % jitter, final delay capped at 8 s.
 * Pure and seeded-Random friendly so the bounds are unit tested.
 */
object RelayBackoff {
    const val BASE_MS = 500L
    const val MAX_MS = 8_000L
    const val JITTER = 0.20

    /** Unjittered delay for [attempt] (0-based): 500, 1000, 2000, 4000, 8000, 8000 … */
    fun baseMs(attempt: Int): Long {
        val shift = attempt.coerceIn(0, 4)
        return (BASE_MS shl shift).coerceAtMost(MAX_MS)
    }

    /** Jittered delay in milliseconds, always within `[0.8*base, min(1.2*base, 8000)]`. */
    fun delayMs(attempt: Int, random: Random): Long {
        val base = baseMs(attempt)
        val factor = 1.0 - JITTER + 2.0 * JITTER * random.nextDouble()
        val delay = (base * factor).toLong()
        return delay.coerceIn(0L, MAX_MS)
    }
}
