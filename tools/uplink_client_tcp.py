"""TCP uplink path (adb reverse) + version-compat check.

adb cannot forward UDP, so the uplink falls back to TCP on the same port. This drives that exact
path: the registration is a u32 id written on a second TCP connection, then length-prefixed frames.

Also checks that an unknown command is answered with cmd_error instead of the connection being
dropped — that used to kill playback when a new phone met an old PC.
"""

import socket
import struct
import sys
import time
import math

CMD_GET_FORMAT = 1
CMD_START_PLAY = 2
CMD_UPLINK_START = 4
CMD_UPLINK_STOP = 5
CMD_ERROR = 6

HOST = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 42730
CHANNELS = int(sys.argv[3]) if len(sys.argv) > 3 else 1
SECONDS = float(sys.argv[4]) if len(sys.argv) > 4 else 2.0
SOURCE = int(sys.argv[5]) if len(sys.argv) > 5 else 0


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise RuntimeError("connection closed")
        buf += chunk
    return buf


def read_int(sock):
    return struct.unpack("<I", recv_exact(sock, 4))[0]


def main():
    tcp = socket.create_connection((HOST, PORT), timeout=5)
    tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    tcp.sendall(struct.pack("<I", CMD_GET_FORMAT))
    assert read_int(tcp) == CMD_GET_FORMAT
    size = struct.unpack("<I", recv_exact(tcp, 4))[0]
    recv_exact(tcp, size)

    tcp.sendall(struct.pack("<I", CMD_START_PLAY))
    assert read_int(tcp) == CMD_START_PLAY
    recv_exact(tcp, 4)

    # ---- version compat: an unknown command must answer cmd_error, not hang up
    tcp.settimeout(5)
    tcp.sendall(struct.pack("<I", 99))
    try:
        answer = read_int(tcp)
        if answer != CMD_ERROR:
            print(f"FAIL: unknown cmd got {answer}, expected CMD_ERROR({CMD_ERROR})")
            return 1
        reason = struct.unpack("<I", recv_exact(tcp, 4))[0]
        print(f"unknown cmd -> cmd_error(reason={reason})  [connection alive]")
    except Exception as e:
        print(f"FAIL: connection dropped on unknown cmd: {e}")
        return 1

    # ---- TCP uplink
    tcp.sendall(struct.pack("<I", CMD_UPLINK_START) + struct.pack("<H", CHANNELS) + struct.pack("<B", SOURCE))
    cmd = read_int(tcp)
    if cmd == CMD_ERROR:
        reason = struct.unpack("<I", recv_exact(tcp, 4))[0]
        print(f"FAIL: PC refused uplink, reason={reason}")
        return 1
    assert cmd == CMD_UPLINK_START, f"expected UPLINK_START, got {cmd}"
    uplink_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    print(f"uplink id: {uplink_id}")

    media = socket.create_connection((HOST, PORT + 2), timeout=5)
    media.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    media.sendall(struct.pack("<I", uplink_id))

    block_align = CHANNELS * 2
    frames = 1464 // block_align
    frame_bytes = frames * block_align
    phase = 0.0
    omega = 2 * math.pi * 440.0 / 48000

    deadline = time.time() + SECONDS
    sent = 0
    while time.time() < deadline:
        buf = bytearray(frame_bytes)
        for i in range(frames):
            v = int(0.2 * 32767 * math.sin(phase))
            phase += omega
            for c in range(CHANNELS):
                struct.pack_into("<h", buf, (i * CHANNELS + c) * 2, v)
        media.sendall(struct.pack("<H", frame_bytes) + bytes(buf))
        sent += frame_bytes
        time.sleep(frames / 48000.0)

    print(f"sent {sent} bytes over TCP")
    media.close()

    tcp.sendall(struct.pack("<I", CMD_UPLINK_STOP) + struct.pack("<i", uplink_id))
    cmd = read_int(tcp)
    print(f"stop ack: {cmd}")
    tcp.close()
    print("PASS")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        print(f"FAIL: {e}")
        sys.exit(1)
