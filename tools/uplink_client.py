"""Uplink protocol smoke test (P1 acceptance, no phone needed).

Speaks the same bytes the Android app does:
  1. TCP connect, CMD_GET_FORMAT / CMD_START_PLAY handshake (copied from smoke_client.py)
  2. CMD_UPLINK_START + u16 channels + u8 source  ->  expect CMD_UPLINK_START + i32 id
  3. UDP: 4-byte id registration, then PCM blocks
  4. CMD_UPLINK_STOP + i32 id                     ->  expect CMD_UPLINK_STOP

The audio it sends is a 440 Hz sine, so success is audible on the default device.
`source` is 0 for the phone microphone lane and 1 for the phone's own output lane; pass a
second `source` argument of 1 to exercise the separate playback device selection.
"""

import socket
import struct
import sys
import time
import math

CMD_NONE = 0
CMD_GET_FORMAT = 1
CMD_START_PLAY = 2
CMD_HEARTBEAT = 3
CMD_UPLINK_START = 4
CMD_UPLINK_STOP = 5
CMD_ERROR = 6

HOST = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 42730
CHANNELS = int(sys.argv[3]) if len(sys.argv) > 3 else 1
SECONDS = float(sys.argv[4]) if len(sys.argv) > 4 else 3.0
SOURCE = int(sys.argv[5]) if len(sys.argv) > 5 else 0


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise RuntimeError("connection closed")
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


def main():
    tcp = socket.create_connection((HOST, PORT), timeout=5)
    tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    write_cmd(tcp, CMD_GET_FORMAT)
    cmd = read_reply(tcp)
    assert cmd == CMD_GET_FORMAT, f"expected GET_FORMAT, got {cmd}"
    size = struct.unpack("<I", recv_exact(tcp, 4))[0]
    fmt = recv_exact(tcp, size)
    print(f"format: {size} bytes")

    write_cmd(tcp, CMD_START_PLAY)
    cmd = read_reply(tcp)
    assert cmd == CMD_START_PLAY, f"expected START_PLAY, got {cmd}"
    play_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    print(f"play id: {play_id}")

    # ---- uplink registration
    write_cmd(tcp, CMD_UPLINK_START, struct.pack("<H", CHANNELS) + struct.pack("<B", SOURCE))
    cmd = read_reply(tcp)
    if cmd == CMD_ERROR:
        reason = struct.unpack("<I", recv_exact(tcp, 4))[0]
        print(f"FAIL: PC refused uplink, reason={reason}")
        return 1
    assert cmd == CMD_UPLINK_START, f"expected UPLINK_START, got {cmd}"
    uplink_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    print(f"uplink id: {uplink_id}")
    if uplink_id <= 0:
        print("FAIL: uplink id <= 0")
        return 1

    # ---- media over UDP: registration first, then PCM
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.bind(("0.0.0.0", 0))
    up_port = PORT + 2
    udp.sendto(struct.pack("<i", uplink_id), (HOST, up_port))

    block_align = CHANNELS * 2
    frame_bytes = (1464 // block_align) * block_align
    frames = frame_bytes // block_align
    freq = 440.0
    phase = 0.0
    omega = 2 * math.pi * freq / 48000

    deadline = time.time() + SECONDS
    sent = 0
    while time.time() < deadline:
        buf = bytearray(frame_bytes)
        for i in range(frames):
            v = int(0.2 * 32767 * math.sin(phase))
            phase += omega
            for c in range(CHANNELS):
                struct.pack_into("<h", buf, (i * CHANNELS + c) * 2, v)
        udp.sendto(bytes(buf), (HOST, up_port))
        sent += frame_bytes
        time.sleep(frames / 48000.0)

    print(f"sent {sent} bytes ({SECONDS}s of 440 Hz)")

    # ---- stop
    write_cmd(tcp, CMD_UPLINK_STOP, struct.pack("<i", uplink_id))
    cmd = read_reply(tcp)
    print(f"stop ack: {cmd}")
    tcp.close()
    udp.close()
    if cmd != CMD_UPLINK_STOP:
        print("FAIL")
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        print(f"FAIL: {e}")
        sys.exit(1)
