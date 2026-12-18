import json
import statistics
import struct
import subprocess
import sys
import tempfile
import time
import uuid
from contextlib import contextmanager, ExitStack
from pathlib import Path
from xray_loopback import connect, measure, read, serve


@contextmanager
def engine(binary, template, ports, directory, environment=None):
    config = json.loads(template.read_text())
    paths = {}
    clients = []
    for entry in config["inbounds"]:
        tag = entry["tag"]
        path = str(directory / (template.stem + "-" + tag))
        paths[tag] = entry["listen"] = path
        if tag == "telegram":
            clients = entry["settings"]["clients"]
        else:
            entry["settings"].update(address="127.0.0.1", port=443)
    for entry in config["outbounds"]:
        key = "recovery" if template.stem == "probe" else entry["tag"]
        entry.update(protocol="socks", settings=dict(servers=[dict(address="127.0.0.1", port=ports[key])]))
    with subprocess.Popen([binary, "run", "-format", "json", "-config", "stdin:"],
                          stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, env=environment) as child:
        try:
            child.stdin.write(json.dumps(config).encode())
            child.stdin.close()
            deadline = time.monotonic() + 4
            while not all(Path(path).exists() for path in paths.values()):
                if child.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError(f"Xray launch failed for {template}")
                time.sleep(.0005)
            yield child.pid, paths, clients
        finally:
            child.terminate()
            try:
                child.wait(timeout=2)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


def trial(binary, templates, ports, shared):
    file = templates / ("recovery.json" if shared else "after.json")
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        folder = Path(tmp)
        pid, paths, clients = stack.enter_context(engine(binary, file, ports, folder))
        streams = []
        for marker, user in zip([b"P", b"V"], clients, strict=True):
            stream = stack.enter_context(connect(paths["telegram"]))
            stream.sendall(b"\0" + uuid.UUID(user["id"]).bytes + b"\0\1" +
                           struct.pack(">H", 443) + b"\1\x7f\0\0\1x")
            assert read(stream, 4) == b"\0\0" + marker + b"x"
            streams.append((marker, stream))
        with connect(paths["health-local"]) as health:
            health.sendall(b"h")
            assert read(health, 2) == b"Ph"
        time.sleep(.12)
        idle = measure(pid)[1]
        elapsed, totals = [], []
        for attempt in range(3):
            with ExitStack() as check:
                start = time.perf_counter_ns()
                pids = [pid]
                if shared:
                    endpoint = paths["recovery-local"]
                else:
                    distinct = folder / str(attempt)
                    distinct.mkdir()
                    other, secondary, _ = check.enter_context(engine(binary, templates / "probe.json", ports, distinct))
                    pids.append(other)
                    endpoint = secondary["health-local"]
                while True:
                    try:
                        probe = connect(endpoint)
                        break
                    except ConnectionRefusedError:
                        if shared or time.perf_counter_ns() - start > 4e9:
                            raise
                        time.sleep(.001)
                with probe:
                    probe.sendall(b"r")
                    assert read(probe, 2) == b"Rr"
                    elapsed.append((time.perf_counter_ns() - start) / 1e6)
                    totals.append(sum(measure(p)[1] for p in pids))
                    for marker, stream in streams:
                        stream.sendall(b"q")
                        assert read(stream, 2) == marker + b"q"
        time.sleep(.12)
        return idle, statistics.median(totals), measure(pid)[1], round(statistics.median(elapsed), 3)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Enable assertions for route validation")
    binary, count, source = sys.argv[1:]
    with ExitStack() as stack:
        ports = {tag: stack.enter_context(serve(marker)).server_address[1]
                 for tag, marker in zip(["profile", "vpn", "recovery"], [b"P", b"V", b"R"])}
        print("mode,idle_pss_KiB,probe_pss_KiB,after_pss_KiB,reply_ms")
        for i in range(int(count)):
            for shared in (bool(i % 2), not bool(i % 2)):
                print("shared" if shared else "separate", *trial(binary, Path(source), ports, shared), sep=",", flush=True)
