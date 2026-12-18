import concurrent.futures
import csv
import os
import statistics
import struct
import sys
import tempfile
import threading
import time
import uuid
from contextlib import ExitStack
from pathlib import Path

from recovery_loopback import engine
from xray_loopback import connect, measure, read, serve


def cpu(pid):
    fields = Path(f"/proc/{pid}/stat").read_text().split()
    return (int(fields[13]) + int(fields[14])) * 1000 / os.sysconf("SC_CLK_TCK")


def sample(exe, template, port, profile, connections=8):
    env = os.environ.copy()
    env.pop("GOMAXPROCS", None)
    env.pop("GOMEMLIMIT", None)
    processes, _, memory = profile.partition("/")
    if processes != "auto":
        env["GOMAXPROCS"] = processes
    if memory:
        env["GOMEMLIMIT"] = memory + "MiB"
    ports = dict.fromkeys(("profile", "vpn"), port)
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        start = time.perf_counter_ns()
        pid, paths, clients = stack.enter_context(engine(exe, template, ports, Path(tmp), env))
        startup = (time.perf_counter_ns() - start) / 1e6
        ident = uuid.UUID(clients[0]["id"]).bytes
        header = b"\0" + ident + b"\0\1" + struct.pack(">H", 443) + b"\1\x7f\0\0\1!"
        times = []
        streams = []
        for i in range(connections):
            before = time.perf_counter_ns()
            while True:
                try:
                    stream = stack.enter_context(connect(paths["telegram"]))
                    break
                except ConnectionRefusedError:
                    if i != 0 or time.perf_counter_ns() - before > 500_000_000:
                        raise
                    time.sleep(.001)
            stream.sendall(header)
            if read(stream, 3) != b"\0\0!":
                raise ValueError("Invalid local response")
            times.append((time.perf_counter_ns() - before) / 1e6)
            streams.append(stream)
        initial = measure(pid)[1]
        barrier = threading.Barrier(connections + 1, timeout=4)

        def transfer(i):
            block = bytes([i + 1]) * 32768
            stream = streams[i]
            barrier.wait()
            for _ in range(64):
                stream.sendall(block)
                if read(stream, len(block)) != block:
                    raise ValueError("Changed payload")

        with concurrent.futures.ThreadPoolExecutor(max_workers=connections) as workers:
            pending = [workers.submit(transfer, i) for i in range(connections)]
            first = cpu(pid)
            before = time.perf_counter_ns()
            barrier.wait()
            peak = initial
            while True:
                peak = max(peak, measure(pid)[1])
                if not concurrent.futures.wait(pending, timeout=.007).not_done:
                    break
            for task in pending:
                task.result()
            elapsed = (time.perf_counter_ns() - before) / 1e9
            work = cpu(pid) - first
        for stream in streams:
            stream.close()
        time.sleep(.15)
        tail = measure(pid)[1]
        idle_start = cpu(pid)
        time.sleep(.35)
        return [profile, round(startup, 3), round(statistics.median(times), 3),
                initial, peak, tail, round(2 * connections / elapsed, 2), round(work), round(cpu(pid) - idle_start)]


def main():
    binary, folder, count = sys.argv[1:4]
    modes = sys.argv[4:] or ["auto", "8", "2", "1", "2/24", "2/16"]
    writer = csv.writer(sys.stdout, lineterminator="\n")
    writer.writerow(["procs_limit", "start_ms", "reply_ms", "idle_pss_kib", "peak_pss_kib", "after_pss_kib",
                     "roundtrip_mib_per_sec", "cpu_ms", "idle_cpu_ms"])
    with serve(b"") as server:
        try:
            for n in range(int(count)):
                offset = n % len(modes)
                order = modes[offset:] + modes[:offset]
                for mode in reversed(order) if n % 2 else order:
                    writer.writerow(sample(binary, Path(folder) / "after.json", server.server_address[1], mode))
                    sys.stdout.flush()
        finally:
            server.shutdown()


if __name__ == "__main__":
    main()
