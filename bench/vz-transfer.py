#!/usr/bin/env python3
"""Measure bulk transfers through the Mac's tunnel to the VM, a part at a time (#3173, #3198).

Two halves, one file, Python 3.9 and the standard library alone (the Mac's /usr/bin/python3 is
3.9; the guest's is whatever the container has):

  serve   in an Incus container inside the VM: a sink and source on a vsock port, which isx-vm
          relays from a socket on the Mac (`isx-vm --vsock <port>=<path>`). Or on a Unix socket,
          behind the appliance's forwarder (its --listen-unix mode), or to try this file anywhere.
  client  on the Mac: sends or reads --size bytes through one or more targets, in rounds whose
          order rotates, and prints each cell's median and range.

A target is one of:

  raw:<socket>                      the sink and source above, through the relay at <socket>
  incus:<socket>:<instance>:<path>  POST and GET of /1.0/instances/<instance>/files?path=<path>
                                    through Incus's socket (vm.incus.sock), as isx pushes a file

The sink and source speak one line, `up <bytes>` or `down <bytes>`, then the bytes, and answer
with one JSON line once it has read or written them all: the guest's per-CPU busy time over the
transfer (from /proc/stat), its kernel share (system, irq and softirq) apart from its user share,
and the vsock buffer size the connection had. So a row says whether a guest vCPU was saturated
(#3198 item 3), and whether by the kernel, where the vsock receive work runs, or by this server's
own copy; a run with --vsock-buffer says what a larger credit window gives (item 1). In an Incus
container /proc/stat may be lxcfs's view; the table gives how many CPUs it read.

With --launcher-pid the client also reads isx-vm's CPU time (`ps -o time=`, 10 ms steps) around
each transfer and reports it per GiB, as the #3173 tables do.

  python3 bench/vz-transfer.py serve --vsock 9999 [--vsock-buffer 1048576]
  python3 bench/vz-transfer.py client --size 1073741824 --rounds 5 --transfers 4 \\
      [--sndbuf 65536] [--launcher-pid $(pgrep -x isx-vm)] [--direction both] \\
      raw:/tmp/vz9999.sock incus:$HOME/.local/state/incus-spawn/vm.incus.sock:bench:/root/f

Each cell drops the first transfer of every round as a warm-up, as #3173 did. Output: one JSON
line per transfer on stderr with --verbose, and a table on stdout.
"""

import argparse
import http.client
import json
import os
import socket
import statistics
import subprocess
import sys
import threading
import time
import urllib.parse

CHUNK = 65536
AF_VSOCK = getattr(socket, "AF_VSOCK", 40)
# include/uapi/linux/vm_sockets.h: options at level AF_VSOCK.
SO_VM_SOCKETS_BUFFER_SIZE = 0
SO_VM_SOCKETS_BUFFER_MAX_SIZE = 2


# ---- serve ----------------------------------------------------------------------------------

def cpu_times():
    """Per-CPU (user, kernel, total) jiffies from /proc/stat, or {} where there is none (macOS).

    User is user and nice; kernel is system, irq and softirq. Idle, iowait and steal (time the
    host ran something else while the vCPU wanted to run) are neither."""
    times = {}
    try:
        with open("/proc/stat") as stat:
            for line in stat:
                fields = line.split()
                if not fields or not fields[0].startswith("cpu") or fields[0] == "cpu":
                    continue
                values = [int(v) for v in fields[1:9]]
                user = values[0] + values[1]
                kernel = values[2] + values[5] + values[6]
                times[fields[0]] = (user, kernel, sum(values))
    except OSError:
        pass
    return times


def busy_share(before, after):
    """Each CPU's user and kernel shares of the interval, each 0 to 1."""
    shares = {}
    for cpu, (user, kernel, total) in after.items():
        if cpu not in before:
            continue
        # A CPU whose counters did not move in a short interval counts, as idle.
        span = max(total - before[cpu][2], 1)
        shares[cpu] = {"user": round((user - before[cpu][0]) / span, 3),
                       "kernel": round((kernel - before[cpu][1]) / span, 3)}
    return shares


def vsock_buffer(sock):
    if sock.family != AF_VSOCK:
        return None
    try:
        return int.from_bytes(sock.getsockopt(AF_VSOCK, SO_VM_SOCKETS_BUFFER_SIZE, 8), sys.byteorder)
    except OSError:
        return None


def read_line(sock):
    line = b""
    while not line.endswith(b"\n"):
        byte = sock.recv(1)
        if not byte:
            raise ConnectionError("closed before a whole line")
        line += byte
        if len(line) > 64:
            raise ValueError("request line too long")
    return line.decode().strip()


def handle(conn):
    with conn:
        verb, size = read_line(conn).split()
        size = int(size)
        before, started = cpu_times(), time.monotonic()
        if verb == "up":
            left = size
            buffer = bytearray(CHUNK)
            view = memoryview(buffer)
            while left > 0:
                got = conn.recv_into(view, min(CHUNK, left))
                if got == 0:
                    raise ConnectionError("upload ended %d bytes short" % left)
                left -= got
        elif verb == "down":
            block = bytes(CHUNK)
            left = size
            while left > 0:
                conn.sendall(block[:min(CHUNK, left)])
                left -= min(CHUNK, left)
        else:
            raise ValueError("unknown verb %r" % verb)
        report = {
            "seconds": round(time.monotonic() - started, 4),
            "cpu_busy": busy_share(before, cpu_times()),
            "vsock_buffer": vsock_buffer(conn),
        }
        conn.sendall((json.dumps(report) + "\n").encode())


def serve(args):
    if args.vsock is not None:
        listener = socket.socket(AF_VSOCK, socket.SOCK_STREAM)
        if args.vsock_buffer:
            # Set on the listener: an accepted socket takes its sizes (af_vsock.c, __vsock_create).
            # The maximum first, since the size is clamped to it.
            for option in (SO_VM_SOCKETS_BUFFER_MAX_SIZE, SO_VM_SOCKETS_BUFFER_SIZE):
                listener.setsockopt(AF_VSOCK, option, args.vsock_buffer.to_bytes(8, sys.byteorder))
        listener.bind((socket.VMADDR_CID_ANY, args.vsock))
        where = "vsock port %d" % args.vsock
    else:
        if os.path.exists(args.unix):
            os.unlink(args.unix)
        listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        listener.bind(args.unix)
        where = args.unix
    listener.listen(16)
    print("serving on %s, vsock buffer %s" % (where, vsock_buffer(listener)), flush=True)
    while True:
        conn, _ = listener.accept()
        threading.Thread(target=handle_logged, args=(conn,), daemon=True).start()


def handle_logged(conn):
    try:
        handle(conn)
    except Exception as error:  # one transfer failing ends that connection, not the server
        print("transfer failed: %s" % error, file=sys.stderr, flush=True)


# ---- client ---------------------------------------------------------------------------------

def unix_socket(path, sndbuf):
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    if sndbuf:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, sndbuf)
    sock.connect(path)
    return sock


def raw_transfer(target, direction, size, sndbuf):
    sock = unix_socket(target["socket"], sndbuf)
    with sock:
        sock.sendall(("%s %d\n" % (direction, size)).encode())
        if direction == "up":
            block = bytes(CHUNK)
            left = size
            while left > 0:
                sock.sendall(block[:min(CHUNK, left)])
                left -= min(CHUNK, left)
        else:
            buffer = bytearray(CHUNK)
            view = memoryview(buffer)
            left = size
            while left > 0:
                got = sock.recv_into(view, min(CHUNK, left))
                if got == 0:
                    raise ConnectionError("download ended %d bytes short" % left)
                left -= got
        return json.loads(read_line_long(sock))


def read_line_long(sock):
    data = b""
    while not data.endswith(b"\n"):
        part = sock.recv(4096)
        if not part:
            break
        data += part
    if not data.endswith(b"\n"):
        raise ConnectionError("the server closed without its report; see its stderr")
    return data.decode()


class UnixHTTPConnection(http.client.HTTPConnection):
    def __init__(self, path, sndbuf):
        super().__init__("localhost")
        self.path_, self.sndbuf = path, sndbuf

    def connect(self):
        self.sock = unix_socket(self.path_, self.sndbuf)


def incus_transfer(target, direction, size, sndbuf):
    conn = UnixHTTPConnection(target["socket"], sndbuf)
    url = "/1.0/instances/%s/files?path=%s" % (urllib.parse.quote(target["instance"], safe=""),
                                                urllib.parse.quote(target["path"], safe="/"))
    try:
        if direction == "up":
            conn.putrequest("POST", url)
            conn.putheader("Content-Type", "application/octet-stream")
            conn.putheader("Content-Length", str(size))
            conn.putheader("X-Incus-type", "file")
            conn.putheader("X-Incus-write", "overwrite")
            conn.endheaders()
            block = bytes(CHUNK)
            left = size
            while left > 0:
                conn.send(block[:min(CHUNK, left)])
                left -= min(CHUNK, left)
            response = conn.getresponse()
            body = response.read()
            if response.status != 200:
                raise RuntimeError("upload: %d %s" % (response.status, body[:200]))
        else:
            conn.request("GET", url)
            response = conn.getresponse()
            if response.status != 200:
                raise RuntimeError("download: %d %s" % (response.status, response.read()[:200]))
            got = 0
            while True:
                part = response.read(CHUNK)
                if not part:
                    break
                got += len(part)
            if got != size:
                raise RuntimeError("download: %d bytes, not %d" % (got, size))
    finally:
        conn.close()
    return {}


def launcher_cpu_ms(pid):
    """isx-vm's user plus system time, from ps (10 ms steps), or None."""
    if not pid:
        return None
    out = subprocess.run(["ps", "-o", "time=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    if not out:
        raise RuntimeError("no process %d" % pid)
    seconds = 0.0
    days, _, clock = out.rpartition("-")  # Linux prints [dd-]hh:mm:ss, macOS mm:ss.ss
    for part in clock.split(":"):
        seconds = seconds * 60 + float(part)
    return (seconds + int(days or 0) * 86400) * 1000


def parse_target(text):
    kind, _, rest = text.partition(":")
    if kind == "raw" and rest:
        return {"name": text, "kind": "raw", "socket": rest}
    if kind == "incus":
        parts = rest.rsplit(":", 2)
        if len(parts) == 3 and all(parts):
            return {"name": "incus:%s:%s" % (parts[1], parts[2]), "kind": "incus", "socket": parts[0],
                    "instance": parts[1], "path": parts[2]}
    raise argparse.ArgumentTypeError("not raw:<socket> or incus:<socket>:<instance>:<path>: %s" % text)


def summary(values):
    if not values:
        return "n/a"
    ordered = sorted(values)
    if all(isinstance(v, int) for v in ordered):
        fmt = lambda v: "%d" % v if v == int(v) else "%.1f" % v  # counts and sizes
    elif max(ordered) >= 100:
        fmt = lambda v: "%.0f" % v
    else:
        fmt = lambda v: "%.2f" % v
    return "%s (%s-%s)" % (fmt(statistics.median(ordered)), fmt(ordered[0]), fmt(ordered[-1]))


def client(args):
    # Up first: an incus target's download reads the file its upload wrote.
    directions = ["up", "down"] if args.direction == "both" else [args.direction]
    cells = {}
    for round_index in range(args.rounds):
        shift = round_index % len(args.targets)
        order = args.targets[shift:] + args.targets[:shift]
        for target in order:
            for direction in directions:
                for transfer in range(args.transfers):
                    cpu_before = launcher_cpu_ms(args.launcher_pid)
                    started = time.monotonic()
                    run = raw_transfer if target["kind"] == "raw" else incus_transfer
                    report = run(target, direction, args.size, args.sndbuf)
                    seconds = time.monotonic() - started
                    cpu_after = launcher_cpu_ms(args.launcher_pid)
                    record = {"round": round_index, "target": target["name"], "direction": direction,
                              "transfer": transfer, "mib_s": args.size / seconds / 2**20}
                    if cpu_before is not None:
                        record["launcher_ms_per_gib"] = (cpu_after - cpu_before) * 2**30 / args.size
                    if report.get("cpu_busy"):
                        shares = report["cpu_busy"].values()
                        record["guest_busiest_cpu"] = max(c["user"] + c["kernel"] for c in shares)
                        record["guest_busiest_kernel"] = max(c["kernel"] for c in shares)
                        record["guest_cpus_busy"] = sum(c["user"] + c["kernel"] for c in shares)
                        record["guest_cpus"] = len(shares)
                    if report.get("vsock_buffer") is not None:
                        record["vsock_buffer"] = report["vsock_buffer"]
                    if args.verbose:
                        print(json.dumps(record), file=sys.stderr, flush=True)
                    if transfer == 0:
                        continue  # warm-up
                    cell = cells.setdefault((target["name"], direction), {})
                    for key, value in record.items():
                        if isinstance(value, float) or key in ("vsock_buffer", "guest_cpus"):
                            cell.setdefault(key, []).append(value)
    columns = ["mib_s", "launcher_ms_per_gib", "guest_busiest_cpu", "guest_busiest_kernel",
               "guest_cpus_busy", "guest_cpus", "vsock_buffer"]
    print("| target | direction | " + " | ".join(columns) + " |")
    print("|---|---|" + "---|" * len(columns))
    for (name, direction), cell in cells.items():
        print("| %s | %s | %s |" % (name, direction, " | ".join(summary(cell.get(c, [])) for c in columns)))


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)

    s = commands.add_parser("serve", help="the guest's sink and source")
    where = s.add_mutually_exclusive_group(required=True)
    where.add_argument("--vsock", type=int, help="vsock port to listen on")
    where.add_argument("--unix", help="Unix socket to listen on")
    s.add_argument("--vsock-buffer", type=int, default=0,
                   help="SO_VM_SOCKETS_BUFFER_SIZE for each connection, in bytes (the kernel's default is 262144)")

    c = commands.add_parser("client", help="the Mac's side")
    c.add_argument("targets", nargs="+", type=parse_target)
    c.add_argument("--size", type=int, default=2**30)
    c.add_argument("--rounds", type=int, default=5)
    c.add_argument("--transfers", type=int, default=4, help="per cell and round; the first is dropped")
    c.add_argument("--direction", choices=["up", "down", "both"], default="both")
    c.add_argument("--sndbuf", type=int, default=0, help="the client socket's SO_SNDBUF (macOS default: 8 KiB)")
    c.add_argument("--launcher-pid", type=int, default=0)
    c.add_argument("--verbose", action="store_true")

    args = parser.parse_args()
    if args.command == "client" and args.transfers < 2:
        parser.error("--transfers must be at least 2: the first of each round is dropped")
    if args.command == "client" and args.direction == "down" and any(t["kind"] == "incus" for t in args.targets):
        parser.error("an incus: target downloads the file its upload wrote: use --direction both or up")
    if args.command == "serve" and args.vsock_buffer and args.vsock is None:
        parser.error("--vsock-buffer sets a vsock option: it needs --vsock, not --unix")
    serve(args) if args.command == "serve" else client(args)


if __name__ == "__main__":
    main()
