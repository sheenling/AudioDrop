"""AudioDrop PCM v2 uplink smoke test (phone -> PC direction, no phone needed).

    python tools/uplink_client_v2.py <host> <port> <channels> <seconds> [source]

Speaks the v2 handshake, CMD_UPLINK_START with the 9-byte v2 body, sends 14-byte-header PCM
frames to UDP port+2 and stops with CMD_UPLINK_STOP. A 440 Hz sine is sent, so success is audible
on the PC playback device.
"""

import math
import socket
import struct
import sys
import time

CMD_GET_FORMAT_V2 = 9
CMD_CLIENT_CAPS = 11
CMD_START_PLAY = 2
CMD_HEARTBEAT = 3
CMD_PLAY = 7
CMD_UPLINK_START = 4
CMD_UPLINK_STOP = 5
CMD_ERROR = 6

CAPS = 1 | 2 | 4 | 8 | 16 | 32


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("peer closed")
        buf += chunk
    return buf


def read_cmd(sock):
    return struct.unpack("<I", recv_exact(sock, 4))[0]


def read_reply(sock):
    """Reads the next non-heartbeat command; echoes server heartbeats like the phone does."""
    while True:
        cmd = read_cmd(sock)
        if cmd == CMD_HEARTBEAT:
            write_cmd(sock, CMD_HEARTBEAT)
            continue
        return cmd


def write_cmd(sock, cmd, extra=b""):
    sock.sendall(struct.pack("<I", cmd) + extra)


def read_varint(buf, pos):
    shift = 0
    val = 0
    while True:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if b < 0x80:
            return val, pos
        shift += 7


def read_format(sock):
    size = struct.unpack("<I", recv_exact(sock, 4))[0]
    data = recv_exact(sock, size)
    out = {}
    pos = 0
    while pos < len(data):
        key, pos = read_varint(data, pos)
        field, wire = key >> 3, key & 7
        if wire == 0:
            val, pos = read_varint(data, pos)
            if field == 5:
                out["codec"] = val
            elif field == 6:
                out["frame_ms_x10"] = val
            elif field == 4:
                out["proto_version"] = val
        else:
            break
    return out


def handshake(tcp):
    write_cmd(tcp, CMD_GET_FORMAT_V2)
    cmd = read_reply(tcp)
    assert cmd == CMD_GET_FORMAT_V2, f"expected GET_FORMAT_V2, got {cmd}"
    _ = read_format(tcp)
    write_cmd(tcp, CMD_CLIENT_CAPS, struct.pack("<I", CAPS))
    cmd = read_reply(tcp)
    assert cmd == CMD_CLIENT_CAPS, f"expected CLIENT_CAPS, got {cmd}"
    final = read_format(tcp)
    write_cmd(tcp, CMD_START_PLAY)
    cmd = read_reply(tcp)
    assert cmd == CMD_START_PLAY, f"expected START_PLAY, got {cmd}"
    play_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    write_cmd(tcp, CMD_PLAY)
    return final, play_id


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 42730
    channels = int(sys.argv[3]) if len(sys.argv) > 3 else 1
    seconds = float(sys.argv[4]) if len(sys.argv) > 4 else 3.0
    source = int(sys.argv[5]) if len(sys.argv) > 5 else 0

    tcp = socket.create_connection((host, port), timeout=5)
    tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    final, play_id = handshake(tcp)
    print("final format:", final, "play id:", play_id)

    codec = final.get("codec", 0)
    if codec == 1:
        print("PC negotiated Opus; this smoke test sends PCM only")
        return 1
    frame_ms_x10 = 100 if channels == 1 else 75
    frame_frames = 480 if channels == 1 else 360
    block_align = channels * 2
    frame_bytes = frame_frames * block_align

    body = struct.pack("<HBBBBBH", channels, source, 2, 0, frame_ms_x10, 0, 0)
    write_cmd(tcp, CMD_UPLINK_START, body)
    cmd = read_reply(tcp)
    if cmd == CMD_ERROR:
        reason = struct.unpack("<I", recv_exact(tcp, 4))[0]
        print(f"FAIL: PC refused uplink reason={reason}")
        return 1
    assert cmd == CMD_UPLINK_START, f"expected UPLINK_START, got {cmd}"
    uplink_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    print("uplink id:", uplink_id)
    if uplink_id <= 0:
        return 1

    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.bind(("0.0.0.0", 0))
    up_port = port + 2
    udp.sendto(struct.pack("<i", uplink_id), (host, up_port))

    freq = 440.0
    phase = 0.0
    omega = 2 * math.pi * freq / 48000.0
    seq = 0
    ts = 0
    deadline = time.time() + seconds
    last_reg = time.time()
    last_heartbeat = time.time()
    sent = 0
    while time.time() < deadline:
        payload = bytearray(frame_bytes)
        for i in range(frame_frames):
            v = int(0.2 * 32767 * math.sin(phase))
            phase += omega
            for c in range(channels):
                struct.pack_into("<h", payload, (i * channels + c) * 2, v)
        frame = struct.pack("<HBBIIH", 0x4441, 2, 0, seq, ts, frame_bytes) + payload
        udp.sendto(bytes(frame), (host, up_port))
        seq = (seq + 1) & 0xFFFFFFFF
        ts = (ts + frame_frames) & 0xFFFFFFFF
        sent += 1
        now = time.time()
        if now - last_reg >= 2.0:
            udp.sendto(struct.pack("<i", uplink_id), (host, up_port))
            last_reg = now
        if now - last_heartbeat >= 1.0:
            write_cmd(tcp, CMD_HEARTBEAT)
            last_heartbeat = now
        time.sleep(frame_frames / 48000.0)

    print(f"sent {sent} v2 frames ({frame_bytes} B payload, {frame_frames} frames each)")
    write_cmd(tcp, CMD_UPLINK_STOP, struct.pack("<i", uplink_id))
    cmd = read_reply(tcp)
    print("stop ack:", cmd)
    tcp.close()
    udp.close()
    print("PASS" if cmd == CMD_UPLINK_STOP else "FAIL")
    return 0 if cmd == CMD_UPLINK_STOP else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        print(f"FAIL: {e}")
        sys.exit(1)
