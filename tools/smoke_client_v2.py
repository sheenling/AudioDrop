"""AudioDrop PCM v2 downlink smoke test (PC -> phone direction, no phone needed).

    python tools/smoke_client_v2.py 192.168.99.29 42730 3

Handshake: TCP CMD_GET_FORMAT_V2 -> read v2 AudioFormat -> CMD_CLIENT_CAPS -> final format
-> CMD_START_PLAY -> CMD_PLAY. Then binds UDP, registers with the 4-byte playback id, receives
14-byte-header frames and validates magic/version/payload_len/seq/timestamp.
"""

import socket
import struct
import sys
import time

CMD_GET_FORMAT_V2 = 9
CMD_STATS_REPORT = 10
CMD_CLIENT_CAPS = 11
CMD_START_PLAY = 2
CMD_HEARTBEAT = 3
CMD_PLAY = 7
CMD_ERROR = 6

CAPS = 1 | 2 | 4 | 8 | 16 | 32  # PCM | OPUS_DECODE | OPUS_ENCODE | TCP_DOWNLINK | STATS | FEC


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


def parse_audio_format(data):
    """Minimal proto3 varint parser for AudioFormat fields 1-10."""
    out = {}
    pos = 0
    while pos < len(data):
        key, pos = read_varint(data, pos)
        field = key >> 3
        wire = key & 7
        if wire == 0:
            val, pos = read_varint(data, pos)
            out[field] = val
        elif wire == 2:
            ln, pos = read_varint(data, pos)
            pos += ln
        else:
            break
    names = {
        1: "encoding", 2: "channels", 3: "sample_rate", 4: "proto_version", 5: "codec",
        6: "frame_ms_x10", 7: "opus_bitrate", 8: "capabilities", 9: "downlink_tcp_port", 10: "uplink_port",
    }
    return {names.get(k, str(k)): v for k, v in out.items()}


def read_format(sock):
    size = struct.unpack("<I", recv_exact(sock, 4))[0]
    return parse_audio_format(recv_exact(sock, size))


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 42730
    seconds = float(sys.argv[3]) if len(sys.argv) > 3 else 3.0
    use_tcp = "--tcp" in sys.argv

    tcp = socket.create_connection((host, port), timeout=5)
    tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    write_cmd(tcp, CMD_GET_FORMAT_V2)
    cmd = read_cmd(tcp)
    if cmd == CMD_ERROR:
        reason = struct.unpack("<I", recv_exact(tcp, 4))[0]
        print(f"PC CMD_ERROR reason={reason} (old PC? reason 0 = unknown command)")
        return 1
    assert cmd == CMD_GET_FORMAT_V2, f"expected GET_FORMAT_V2, got {cmd}"
    fmt = read_format(tcp)
    print("v2 format:", fmt)
    assert fmt.get("proto_version") == 2, fmt

    write_cmd(tcp, CMD_CLIENT_CAPS, struct.pack("<I", CAPS))
    cmd = read_cmd(tcp)
    if cmd == CMD_ERROR:
        reason = struct.unpack("<I", recv_exact(tcp, 4))[0]
        print(f"PC refused CLIENT_CAPS reason={reason}")
        return 1
    assert cmd == CMD_CLIENT_CAPS, f"expected CLIENT_CAPS, got {cmd}"
    final = read_format(tcp)
    print("final format:", final)
    codec = final.get("codec", 0)
    frame_ms_x10 = final.get("frame_ms_x10", 75)
    frame_frames = 480 if codec == 1 else (480 if frame_ms_x10 == 100 else 240 if frame_ms_x10 == 50 else 360)
    expected_pcm = frame_frames * 2 * 2

    write_cmd(tcp, CMD_START_PLAY)
    cmd = read_cmd(tcp)
    assert cmd == CMD_START_PLAY, f"expected START_PLAY, got {cmd}"
    play_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    print(f"play id: {play_id}")
    write_cmd(tcp, CMD_PLAY)

    tcp_rx = None
    if use_tcp:
        tcp_rx = socket.create_connection((host, final["downlink_tcp_port"]), timeout=5)
        tcp_rx.sendall(struct.pack("<I", play_id))
        rx_bytes = bytearray()

    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.settimeout(0.2)
    if not use_tcp:
        udp.sendto(struct.pack("<i", play_id), (host, port))

    packets = 0
    malformed = 0
    seq_jumps = 0
    ts_bad = 0
    last_seq = None
    last_ts = None
    lengths = set()
    payloads = 0
    deadline = time.time() + seconds
    last_heartbeat = 0.0
    last_reg = 0.0
    first = None

    while time.time() < deadline:
        now = time.time()
        if now - last_heartbeat >= 1.0:
            write_cmd(tcp, CMD_HEARTBEAT)
            last_heartbeat = now
        if not use_tcp and now - last_reg >= 2.0:
            udp.sendto(struct.pack("<i", play_id), (host, port))
            last_reg = now

        data = None
        if use_tcp:
            try:
                while len(rx_bytes) < 2:
                    chunk = tcp_rx.recv(4096)
                    if not chunk:
                        raise ConnectionError("tcp downlink closed")
                    rx_bytes += chunk
                ln = struct.unpack("<H", rx_bytes[:2])[0]
                while len(rx_bytes) < 2 + ln:
                    chunk = tcp_rx.recv(4096)
                    if not chunk:
                        raise ConnectionError("tcp downlink closed")
                    rx_bytes += chunk
                data = bytes(rx_bytes[2:2 + ln])
                del rx_bytes[:2 + ln]
            except socket.timeout:
                data = None
        else:
            try:
                data, _ = udp.recvfrom(4096)
            except socket.timeout:
                data = None
        if not data:
            continue

        if len(data) < 14:
            malformed += 1
            continue
        magic, version, flags, seq, ts, plen = struct.unpack("<HBBIIH", data[:14])
        if magic != 0x4441 or version != 2 or plen > 1440 or 14 + plen > len(data):
            malformed += 1
            continue
        lengths.add(plen)
        payloads += plen
        packets += 1
        if last_seq is not None:
            if seq != (last_seq + 1) & 0xFFFFFFFF:
                seq_jumps += 1
            if ts != (last_ts + frame_frames) & 0xFFFFFFFF:
                ts_bad += 1
        last_seq, last_ts = seq, ts
        if first is None:
            first = data[:32]
        # Exercise the stats command once mid-stream.
        if packets == 10:
            stats = struct.pack("<6I", 15, 1000, 0, 0, 0, 0)
            write_cmd(tcp, CMD_STATS_REPORT, stats)

    print(
        f"received {packets} frames, {payloads} payload bytes, malformed={malformed}, "
        f"seq_jumps={seq_jumps}, ts_bad={ts_bad}, payload_lengths={sorted(lengths)}"
    )
    if first:
        print("first frame prefix:", first.hex())
    ok = packets > 0 and malformed == 0 and (codec == 1 or expected_pcm in lengths)
    print("OK" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        print(f"FAIL: {e}")
        sys.exit(1)
