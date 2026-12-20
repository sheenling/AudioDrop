"""Minimal AudioDrop/as-cmd protocol client used as a PC-side smoke test.

Speaks the same handshake the Android app speaks, so a green run proves the
server's capture -> TCP control -> UDP media path end to end without a phone.

    python tools/smoke_client.py 192.168.99.29 42730
"""

import socket
import struct
import sys
import time

CMD_GET_FORMAT = 1
CMD_START_PLAY = 2
CMD_HEARTBEAT = 3


def recv_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("peer closed")
        buf += chunk
    return buf


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 42730
    seconds = float(sys.argv[3]) if len(sys.argv) > 3 else 3.0

    tcp = socket.create_connection((host, port), timeout=5)

    tcp.sendall(struct.pack("<I", CMD_GET_FORMAT))
    cmd, size = struct.unpack("<II", recv_exact(tcp, 8))
    if cmd != CMD_GET_FORMAT:
        raise SystemExit(f"unexpected reply to get_format: {cmd}")
    fmt = recv_exact(tcp, size)
    print(f"format: {size} bytes  {fmt.hex()}")

    tcp.sendall(struct.pack("<I", CMD_START_PLAY))
    cmd, peer_id = struct.unpack("<II", recv_exact(tcp, 8))
    if cmd != CMD_START_PLAY:
        raise SystemExit(f"unexpected reply to start_play: {cmd}")
    print(f"play id: {peer_id}")

    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.settimeout(3)
    udp.sendto(struct.pack("<i", peer_id), (host, port))

    packets = 0
    total = 0
    first = None
    gaps = []
    last_arrival = None
    deadline = time.time() + seconds
    try:
        while time.time() < deadline:
            data, _ = udp.recvfrom(65536)
            if not data:
                continue
            now = time.monotonic()
            if last_arrival is not None:
                gaps.append(now - last_arrival)
            last_arrival = now
            packets += 1
            total += len(data)
            first = data[:32] if first is None else first
            tcp.sendall(struct.pack("<I", CMD_HEARTBEAT))
    except socket.timeout:
        pass

    print(f"received {packets} datagrams, {total} bytes in {seconds:.1f}s")
    if gaps:
        ordered = sorted(gaps)
        p99 = ordered[min(len(ordered) - 1, int(len(ordered) * 0.99))]
        print(
            f"gap ms: mean {sum(gaps) / len(gaps) * 1000:.2f}  "
            f"p99 {p99 * 1000:.2f}  max {ordered[-1] * 1000:.2f}"
        )
    print(f"first payload: {first.hex() if first else 'none'}")
    print("OK" if packets else "NO MEDIA")


if __name__ == "__main__":
    main()
