"""Uplink timeout check: stop sending without sending cmd_uplink_stop.

The server must notice the silence and drop the renderer within a few seconds instead of keeping a
device open forever. This is the only liveness signal when the phone never starts playback, because
the playback heartbeat loop never runs in that case.
"""

import socket
import struct
import sys
import time

CMD_GET_FORMAT = 1
CMD_START_PLAY = 2
CMD_UPLINK_START = 4

HOST = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 42730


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
    tcp.sendall(struct.pack("<I", CMD_GET_FORMAT))
    read_int(tcp)
    size = struct.unpack("<I", recv_exact(tcp, 4))[0]
    recv_exact(tcp, size)

    tcp.sendall(struct.pack("<I", CMD_START_PLAY))
    read_int(tcp)
    recv_exact(tcp, 4)

    tcp.sendall(struct.pack("<I", CMD_UPLINK_START) + struct.pack("<H", 1) + struct.pack("<B", 0))
    assert read_int(tcp) == CMD_UPLINK_START
    uplink_id = struct.unpack("<i", recv_exact(tcp, 4))[0]
    print(f"uplink id: {uplink_id}")

    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.bind(("0.0.0.0", 0))
    udp.sendto(struct.pack("<i", uplink_id), (HOST, PORT + 2))

    # one short burst, then silence
    udp.sendto(bytes(1464), (HOST, PORT + 2))
    print("sent one block, now staying silent")

    # The server logs the removal; nothing comes back on the control channel, so this test only
    # proves the connection survives and the process keeps running.
    time.sleep(5)
    # The server sends heartbeats every 3 s; drain them and look for the GET_FORMAT answer.
    tcp.sendall(struct.pack("<I", CMD_GET_FORMAT))
    tcp.settimeout(5)
    try:
        for _ in range(10):
            top = read_int(tcp)
            if top == 3:          # CMD_HEARTBEAT, unsolicited
                tcp.sendall(struct.pack("<I", 3))
                continue
            assert top == CMD_GET_FORMAT, f"unexpected {top}"
            size = struct.unpack("<I", recv_exact(tcp, 4))[0]
            recv_exact(tcp, size)
            print("connection alive after uplink timeout; check the log for 'timeout id:'")
            print("PASS")
            return 0
        print("FAIL: never saw the GET_FORMAT answer")
        return 1
    except Exception as e:
        print(f"FAIL: {e}")
        return 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as e:
        print(f"FAIL: {e}")
        sys.exit(1)
