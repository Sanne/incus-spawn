#!/usr/bin/env python3
"""Time 1 GiB file transfers through Incus's routes, on Linux or through the Mac's tunnel (#3199).

Each route moves a file of random bytes into or out of a running container over Incus's Unix
socket, the way a client would:

  post         POST /1.0/instances/<i>/files with Content-Length, the body sent with sendfile,
               the request isx's IncusApi.filePush makes
  post-chunked the same POST with chunked transfer encoding
  get          GET /1.0/instances/<i>/files, read 64 KiB at a time
  sftp-put     /1.0/instances/<i>/sftp, the raw SFTP connection Incus serves, writing PACKET bytes
               per request with WINDOW requests in flight (WINDOW=1 waits for each reply, as incusd
               does when it serves a POST: pkg/sftp's File.ReadFrom without concurrent writes)
  sftp-get     the same connection, reading
  exec-put     `incus exec <i> -- sh -c 'cat > <path>' < file`, a stream on exec's stdin, when
               the incus client is on PATH, pointed at <incus-socket> through INCUS_SOCKET
  exec-get     `incus exec <i> -- cat <path> > /dev/null`

Rounds rotate the order of the routes; each route runs TRANSFERS times a round and the first of
each round is dropped. Prints, per route, the median MiB/s of what was kept and its range.

Usage: incus-transfer.py <incus-socket> <instance> [route[:window[:packet_kib]] ...]
  ROUNDS=5 TRANSFERS=4 SIZE_MIB=1024 DEST=/root/isx-transfer
  DATA=zero sends zeros instead of random bytes, which a compressing filesystem shrinks
  RAW=1 also prints every kept rate, for runs that are combined afterwards
  CPU_CMD='<shell command>' prints a CPU time in milliseconds, read before and after each kept
      transfer; each route then also reports the CPU it cost per GiB. On a Linux host:
      CPU_CMD="bench/incus-transfer.py --cpu-ms incusd" sums incusd's processes, forkfile included
Needs only Python 3.9's standard library, as on macOS.
"""
import os
import shlex
import shutil
import socket
import statistics
import struct
import subprocess
import sys
import tempfile
import time
import urllib.parse

ROUNDS = int(os.environ.get("ROUNDS", "5"))
TRANSFERS = int(os.environ.get("TRANSFERS", "4"))
SIZE = int(os.environ.get("SIZE_MIB", "1024")) * 1024 * 1024
DEST = os.environ.get("DEST", "/root/isx-transfer")
READ = 64 * 1024


def connect(sock_path):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect(sock_path)
    return s


def read_head(s):
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = s.recv(4096)
        if not chunk:
            raise IOError("connection closed in the response head")
        buf += chunk
    head, rest = buf.split(b"\r\n\r\n", 1)
    lines = head.decode("latin-1").split("\r\n")
    status = int(lines[0].split()[1])
    headers = {}
    for line in lines[1:]:
        k, _, v = line.partition(":")
        headers[k.strip().lower()] = v.strip()
    return status, headers, rest


def drain_body(s, headers, rest):
    """Reads the response body to its end and returns its length, without chunk framing."""
    if "chunked" in headers.get("transfer-encoding", "").lower():
        return drain_chunked(s, rest)
    if "content-length" in headers:
        left = int(headers["content-length"]) - len(rest)
        while left > 0:
            n = len(s.recv(min(READ, left)))
            if n == 0:
                raise IOError("connection closed in the body")
            left -= n
        return int(headers["content-length"])
    total = len(rest)
    while True:
        chunk = s.recv(READ)
        if not chunk:
            return total
        total += len(chunk)


def drain_chunked(s, buf):
    total = 0
    while True:
        while b"\r\n" not in buf:
            chunk = s.recv(READ)
            if not chunk:
                raise IOError("connection closed in a chunk header")
            buf += chunk
        line, buf = buf.split(b"\r\n", 1)
        size = int(line.split(b";")[0], 16)
        if size == 0:
            return total
        while len(buf) < size + 2:
            chunk = s.recv(max(READ, size + 2 - len(buf)))
            if not chunk:
                raise IOError("connection closed in the body")
            buf += chunk
        total += size
        buf = buf[size + 2:]


def files_path(instance):
    return "/1.0/instances/%s/files?path=%s" % (instance, urllib.parse.quote(DEST, safe=""))


def post(sock_path, instance, source, chunked):
    s = connect(sock_path)
    head = ("POST %s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
            "Content-Type: application/octet-stream\r\nX-Incus-type: file\r\n"
            "X-Incus-uid: 0\r\nX-Incus-gid: 0\r\nX-Incus-mode: 0644\r\n" % files_path(instance))
    with open(source, "rb") as f:
        if chunked:
            s.sendall((head + "Transfer-Encoding: chunked\r\n\r\n").encode())
            while True:
                data = f.read(READ)
                if not data:
                    break
                s.sendall(b"%x\r\n" % len(data) + data + b"\r\n")
            s.sendall(b"0\r\n\r\n")
        else:
            s.sendall((head + "Content-Length: %d\r\n\r\n" % SIZE).encode())
            s.sendfile(f)
    status, headers, rest = read_head(s)
    drain_body(s, headers, rest)
    s.close()
    if status != 200:
        raise IOError("POST answered %d" % status)


def get(sock_path, instance):
    s = connect(sock_path)
    s.sendall(("GET %s HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
               % files_path(instance)).encode())
    status, headers, rest = read_head(s)
    n = drain_body(s, headers, rest)
    s.close()
    if status != 200 or n != SIZE:
        raise IOError("GET answered %d with %d bytes" % (status, n))


class Sftp:
    """The few SFTP v3 requests a transfer needs, with several requests in flight."""

    def __init__(self, sock_path, instance):
        self.s = connect(sock_path)
        self.s.sendall(("GET /1.0/instances/%s/sftp HTTP/1.1\r\nHost: localhost\r\n"
                        "Upgrade: sftp\r\nConnection: Upgrade\r\n\r\n" % instance).encode())
        status, _, self.buf = read_head(self.s)
        if status != 101:
            raise IOError("sftp upgrade answered %d" % status)
        self.next_id = 0
        self.send(1, struct.pack(">I", 3), with_id=False)
        kind, _ = self.recv()
        if kind != 2:
            raise IOError("no SFTP version")

    def send(self, kind, payload, with_id=True):
        rid = self.next_id
        self.next_id += 1
        body = bytes([kind]) + (struct.pack(">I", rid) if with_id else b"") + payload
        self.s.sendall(struct.pack(">I", len(body)) + body)
        return rid

    def take(self, n):
        while len(self.buf) < n:
            chunk = self.s.recv(max(READ, n - len(self.buf)))
            if not chunk:
                raise IOError("SFTP connection closed")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def recv(self):
        length = struct.unpack(">I", self.take(4))[0]
        body = self.take(length)
        return body[0], body[1:]

    @staticmethod
    def string(b):
        return struct.pack(">I", len(b)) + b

    def status_ok(self, kind, payload):
        if kind != 101:
            raise IOError("SFTP answered %d where a status was expected" % kind)
        code = struct.unpack(">I", payload[4:8])[0]
        if code != 0:
            raise IOError("SFTP status %d" % code)

    def open(self, path, flags):
        self.send(3, self.string(path.encode()) + struct.pack(">II", flags, 0))
        kind, payload = self.recv()
        if kind != 102:
            raise IOError("SFTP open failed")
        n = struct.unpack(">I", payload[4:8])[0]
        return payload[8:8 + n]

    def close_handle(self, handle):
        self.send(4, self.string(handle))
        kind, payload = self.recv()
        self.status_ok(kind, payload)
        self.s.close()

    def put(self, source, window, packet):
        handle = self.open(DEST, 0x02 | 0x08 | 0x10)  # write, create, truncate
        inflight = 0
        offset = 0
        with open(source, "rb") as f:
            while True:
                while inflight < window:
                    data = f.read(packet)
                    if not data:
                        break
                    self.send(6, self.string(handle) + struct.pack(">Q", offset) + self.string(data))
                    offset += len(data)
                    inflight += 1
                if inflight == 0:
                    break
                kind, payload = self.recv()
                self.status_ok(kind, payload)
                inflight -= 1
        self.close_handle(handle)

    def get(self, window, packet):
        # The server may answer a read with less than was asked for, up to its own packet size,
        # so the rest of a short read is asked for again.
        handle = self.open(DEST, 0x01)
        pending = {}
        offset = 0
        got = 0
        while True:
            while len(pending) < window and offset < SIZE:
                n = min(packet, SIZE - offset)
                rid = self.send(5, self.string(handle) + struct.pack(">QI", offset, n))
                pending[rid] = (offset, n)
                offset += n
            if not pending:
                break
            kind, payload = self.recv()
            start, n = pending.pop(struct.unpack(">I", payload[:4])[0])
            if kind != 103:
                raise IOError("SFTP read failed at %d" % start)
            k = struct.unpack(">I", payload[4:8])[0]
            if k == 0 or k > n:
                raise IOError("SFTP read returned %d bytes for %d at %d" % (k, n, start))
            got += k
            if k < n:
                rid = self.send(5, self.string(handle) + struct.pack(">QI", start + k, n - k))
                pending[rid] = (start + k, n - k)
        self.close_handle(handle)
        if got != SIZE:
            raise IOError("SFTP read %d bytes" % got)


def exec_route(sock_path, instance, source, put):
    env = dict(os.environ, INCUS_SOCKET=sock_path)
    if put:
        with open(source, "rb") as f:
            subprocess.run(["incus", "exec", instance, "--", "sh", "-c", "cat > " + shlex.quote(DEST)],
                           stdin=f, env=env, check=True)
    else:
        with open(os.devnull, "wb") as null:
            subprocess.run(["incus", "exec", instance, "--", "cat", DEST], stdout=null, env=env,
                           check=True)


SFTP_ROUTES = ("sftp-put", "sftp-get")


def canonical(route):
    """The route as one name: an SFTP route with its requests in flight and packet KiB spelled
    out, any other route bare, since only SFTP routes take options."""
    name, *opts = route.split(":")
    if name not in SFTP_ROUTES + ("post", "post-chunked", "get", "exec-put", "exec-get"):
        raise SystemExit("unknown route " + name)
    if name not in SFTP_ROUTES:
        if opts:
            raise SystemExit("route %s takes no options" % name)
        if name.startswith("exec-") and shutil.which("incus") is None:
            raise SystemExit("route %s needs the incus client on PATH" % name)
        return name
    if len(opts) > 2:
        raise SystemExit("route %s takes at most requests in flight and packet KiB" % route)
    try:
        window = int(opts[0]) if opts else 1
        packet_kib = int(opts[1]) if len(opts) > 1 else 32
    except ValueError:
        raise SystemExit("route %s needs whole numbers" % route)
    if window < 1 or packet_kib < 1:
        raise SystemExit("route %s needs at least one request in flight and a packet" % route)
    return "%s:%d:%d" % (name, window, packet_kib)


def run(route, sock_path, instance, source):
    name, *opts = route.split(":")
    window = int(opts[0]) if opts else 1
    packet = int(opts[1]) * 1024 if len(opts) > 1 else 32 * 1024
    if name == "post":
        return lambda: post(sock_path, instance, source, False)
    if name == "post-chunked":
        return lambda: post(sock_path, instance, source, True)
    if name == "get":
        return lambda: get(sock_path, instance)
    if name == "sftp-put":
        return lambda: Sftp(sock_path, instance).put(source, window, packet)
    if name == "sftp-get":
        return lambda: Sftp(sock_path, instance).get(window, packet)
    if name == "exec-put":
        return lambda: exec_route(sock_path, instance, source, True)
    if name == "exec-get":
        return lambda: exec_route(sock_path, instance, source, False)
    raise SystemExit("unknown route " + route)


def cpu_ms(name):
    """CPU time of every process named name, with their waited-for children's, in ms."""
    total = 0
    for pid in os.listdir("/proc"):
        try:
            with open("/proc/%s/stat" % pid) as f:
                stat = f.read()
        except (OSError, ValueError):
            continue
        comm = stat[stat.index("(") + 1:stat.rindex(")")]
        if comm == name:
            fields = stat[stat.rindex(")") + 2:].split()
            total += sum(int(x) for x in fields[11:15])
    return total * 1000 // os.sysconf("SC_CLK_TCK")


def read_cpu(cmd):
    return float(subprocess.run(cmd, shell=True, check=True, capture_output=True, text=True).stdout)


def main():
    if len(sys.argv) == 3 and sys.argv[1] == "--cpu-ms":
        print(cpu_ms(sys.argv[2]))
        return
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    sock_path, instance = sys.argv[1], sys.argv[2]
    if TRANSFERS < 2 or ROUNDS < 1:
        raise SystemExit("TRANSFERS must be at least 2, since the first of each round is dropped, "
                         "and ROUNDS at least 1")
    # A route named twice, in any spelling, would run twice a round into the one list of rates.
    routes = list(dict.fromkeys(canonical(r) for r in sys.argv[3:])) or [
        "post", "get", "sftp-put:1:32", "sftp-put:16:32", "sftp-get:1:32", "sftp-get:16:32"]
    fd, source = tempfile.mkstemp(prefix="isx-transfer-")
    try:
        with os.fdopen(fd, "wb") as f:
            left = SIZE
            while left > 0:
                n = min(left, 1 << 20)
                f.write(bytes(n) if os.environ.get("DATA") == "zero" else os.urandom(n))
                left -= n
        # The file the reads fetch exists before any read runs.
        post(sock_path, instance, source, False)
        calls = {r: run(r, sock_path, instance, source) for r in routes}
        rates = {r: [] for r in routes}
        cpu_cmd = os.environ.get("CPU_CMD")
        cpus = {r: [] for r in routes}
        for rnd in range(ROUNDS):
            order = routes[rnd % len(routes):] + routes[:rnd % len(routes)]
            for r in order:
                for t in range(TRANSFERS):
                    cpu0 = read_cpu(cpu_cmd) if cpu_cmd and t > 0 else 0
                    start = time.monotonic()
                    calls[r]()
                    secs = time.monotonic() - start
                    if t > 0:
                        rates[r].append(SIZE / (1024 * 1024) / secs)
                        if cpu_cmd:
                            cpus[r].append((read_cpu(cpu_cmd) - cpu0) * (1 << 30) / SIZE)
            print("round %d done" % (rnd + 1), file=sys.stderr, flush=True)
        for r in routes:
            v = rates[r]
            print("%-16s %6.0f MiB/s (%.0f-%.0f), %d transfers"
                  % (r, statistics.median(v), min(v), max(v), len(v)))
            c = cpus[r]
            if c:
                print("%-16s %6.0f ms CPU per GiB (%.0f-%.0f)" % ("", statistics.median(c), min(c), max(c)))
            if os.environ.get("RAW"):
                print("raw %s %s" % (r, " ".join("%.0f" % x for x in v)))
                if c:
                    print("rawcpu %s %s" % (r, " ".join("%.0f" % x for x in c)))
    finally:
        os.unlink(source)


if __name__ == "__main__":
    main()
