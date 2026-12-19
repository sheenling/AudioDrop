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

import io.github.mkckr0.audio_share_app.pb.Client.AudioFormat
import io.github.mkckr0.audio_share_app.service.NetClient.CMD
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.ConnectedDatagramSocket
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.DatagramWriteChannel
import io.ktor.network.sockets.SocketAddress
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.core.build
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readPacket
import io.ktor.utils.io.writePacket
import kotlinx.io.Buffer
import kotlinx.io.readIntLe
import kotlinx.io.writeIntLe
import kotlinx.io.writeShortLe
import java.nio.ByteBuffer

suspend fun ByteWriteChannel.writeCMD(cmd: CMD) {
    writePacket(Buffer().apply {
        writeIntLe(cmd.ordinal)
    }.build())
    flush()
}

/**
 * Little-endian u16, used by the uplink:
 *  - TCP uplink frames carry a length prefix
 */
suspend fun ByteWriteChannel.writeShortLE(value: Int) {
    writePacket(Buffer().apply {
        writeShortLe(value.toShort())
    }.build())
    flush()
}

/**
 * Request body of `cmd_uplink_start`: u16 channels + u8 source (0 = microphone, 1 = phone output).
 *
 * One packet, one flush: the PC reads the fields back to back, so a split write would just make it
 * wait — and the source byte tells it which of its two render devices this lane belongs to.
 */
suspend fun ByteWriteChannel.writeUplinkStartBody(channels: Int, source: Int) {
    writePacket(Buffer().apply {
        writeShortLe(channels.toShort())
        writeByte(source.toByte())
    }.build())
    flush()
}

/**
 * `cmd_uplink_start` + its body in **one** packet.
 *
 * Must be one merged write: the PC reads the command word and then immediately channels + source.
 * If the phone did writeCMD then writeUplinkStartBody (two writes, two flushes), a heartbeat reply
 * or receive-toggle command could slip between them and the PC would read it as channels — the whole
 * control stream desyncs and every later command parses as garbage ("send/receive works randomly").
 */
suspend fun ByteWriteChannel.writeUplinkStart(channels: Int, source: Int) {
    writePacket(Buffer().apply {
        writeIntLe(CMD.CMD_UPLINK_START.ordinal)
        writeShortLe(channels.toShort())
        writeByte(source.toByte())
    }.build())
    flush()
}

/** u16 length prefix followed by the payload, as one write so it cannot be split mid-frame. */
suspend fun ByteWriteChannel.writeShortLEWith(payload: ByteArray) {
    writePacket(Buffer().apply {
        writeShortLe(payload.size.toShort())
        write(payload)
    }.build())
    flush()
}

/** u32 command + u32 value as one packet (also used by CMD_CLIENT_CAPS + caps). */
suspend fun ByteWriteChannel.writeCMDWithInt(cmd: CMD, value: Int) {
    writePacket(Buffer().apply {
        writeIntLe(cmd.ordinal)
        writeIntLe(value)
    }.build())
    flush()
}

/** `cmd_client_caps` + u32 capability bits in one packet. */
suspend fun ByteWriteChannel.writeCMDWithCaps(cmd: CMD, caps: Int) {
    writeCMDWithInt(cmd, caps)
}

/**
 * `cmd_uplink_start` v2 in ONE packet: u16 channels + u8 source + u8 version(2) + u8 flags +
 * u8 frame_ms_x10 + u8 codec + u16 reserved. Only sent after the v2 handshake succeeded.
 */
suspend fun ByteWriteChannel.writeUplinkStartV2(
    channels: Int,
    source: Int,
    protoVersion: Int,
    flags: Int,
    frameMsX10: Int,
    codec: Int,
) {
    writePacket(Buffer().apply {
        writeIntLe(CMD.CMD_UPLINK_START.ordinal)
        writeShortLe(channels.toShort())
        writeByte(source.toByte())
        writeByte(protoVersion.toByte())
        writeByte(flags.toByte())
        writeByte(frameMsX10.toByte())
        writeByte(codec.toByte())
        writeShortLe(0)
    }.build())
    flush()
}

/** `cmd_stats_report` + 6 x u32 little-endian (24-byte fixed body) as one packet. */
suspend fun ByteWriteChannel.writeStatsReport(stats: IntArray) {
    writePacket(Buffer().apply {
        writeIntLe(CMD.CMD_STATS_REPORT.ordinal)
        for (i in 0 until 6) {
            writeIntLe(stats.getOrElse(i) { 0 })
        }
    }.build())
    flush()
}

/** u32 little-endian, used for the TCP uplink's leading channel id. */
suspend fun ByteWriteChannel.writeIntLEPayload(value: Int) {
    writePacket(Buffer().apply {
        writeIntLe(value)
    }.build())
}

suspend fun ByteReadChannel.readByteBuffer(count: Int): ByteBuffer {
    return ByteBuffer.wrap(readByteArray(count))
}

suspend fun ByteReadChannel.readIntLE(): Int {
    return readPacket(Int.SIZE_BYTES).readIntLe()
}

suspend fun ByteReadChannel.readCMD(): CMD? {
    // Never CMD.entries[readIntLE()] directly: a version mismatch or a desynced TCP stream reads an
    // unknown/huge ordinal and IndexOutOfBoundsException gets misread as a "random disconnect".
    // Return null and let the caller decide to disconnect or ignore.
    val ordinal = readIntLE()
    return CMD.entries.getOrNull(ordinal)
}

suspend fun ByteReadChannel.readAudioFormat(): AudioFormat? {
    val size = readIntLE()
    return AudioFormat.parseFrom(readByteBuffer(size))
}

suspend fun ConnectedDatagramSocket.writeIntLE(value: Int) {
    send(Datagram(Buffer().apply {
        this.writeIntLe(value)
    }.build(), remoteAddress))
}

suspend fun DatagramWriteChannel.writeIntLE(value: Int, address: SocketAddress) {
    send(Datagram(Buffer().apply {
        this.writeIntLe(value)
    }.build(), address))
}

