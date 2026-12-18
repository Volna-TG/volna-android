import json
import os
import socket
import socketserver
import statistics
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path

class Echo(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(4)
        if not self.server.marker:
            self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        version, count = read(self.request,2)
        assert version == 5 and 0 in read(self.request,count)
        self.request.sendall(b"\x05\0")
        assert read(self.request,4) == b"\x05\x01\0\x01"
        dest = read(self.request,6)
        self.request.sendall(b"\x05\0\0\x01" + dest)
        while block := self.request.recv(65536):
            self.request.sendall(self.server.marker + block)

def serve(marker):
    listener = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Echo)
    listener.daemon_threads = True
    listener.marker = marker
    threading.Thread(target=listener.serve_forever, daemon=True).start()
    return listener

def connect(path):
    client = socket.socket(socket.AF_UNIX)
    client.settimeout(3)
    try:
        client.connect(str(path))
        return client
    except OSError:
        client.close()
        raise

def read(client, length):
    data = b""
    while len(data) < length:
        block = client.recv(length-len(data))
        if not block:
            raise EOFError("unexpected disconnect")
        data += block
    return data

def measure(pid):
    fields = Path(f"/proc/{pid}/smaps_rollup").read_text().splitlines()
    return [int(next(line for line in fields if line.startswith(name+":")).split()[1]) for name in ("Rss","Pss","Anonymous")]

def trial(exe, mode, directory, ports, switches, template=None):
    old = mode == "before"
    checking = mode == "probe"
    gateway, control, health = [str(directory / name) for name in ("s.sock","r.sock","h.sock")]
    ident, vpn = uuid.uuid4(), uuid.uuid4()
    users = [{"id":str(ident)}] if old else [{"id":str(ident),"email":"profile@volna.invalid"},{"id":str(vpn),"email":"vpn@volna.invalid"}]
    inbound = dict(listen=gateway, protocol="vless",tag="telegram",settings=dict(decryption="none",clients=users))
    check = dict(listen=health,protocol="dokodemo-door",tag="health-local",settings=dict(network="tcp",address="127.0.0.1",port=ports[0]))
    out = [dict(tag=tag,protocol="socks",settings=dict(servers=[dict(address="127.0.0.1",port=port)])) for tag,port in zip(["profile","vpn"],ports)]
    config = dict(log=dict(loglevel="none"),inbounds=[check] if checking else [inbound,check],outbounds=out[:1] if checking else out)
    if old:
        config["api"] = dict(tag="control",listen=control,services=["RoutingService"])
        config["routing"] = dict(balancers=[dict(tag="active",selector=["profile"])],rules=[
            dict(type="field",inboundTag=["health-local"],outboundTag="profile"),
            dict(type="field",inboundTag=["telegram"],balancerTag="active")])
    elif not checking:
        config["routing"] = dict(rules=[dict(type="field",inboundTag=["telegram"],user=["vpn@volna.invalid"],outboundTag="vpn")])
    if template and not old:
        config = json.loads((template / (mode+".json")).read_text())
        config["outbounds"] = out[:1] if checking else out
        for entry in config["inbounds"]:
            if entry["tag"] == "telegram":
                entry["listen"] = gateway
                ident, vpn = [uuid.UUID(x["id"]) for x in entry["settings"]["clients"]]
            else:
                entry["listen"] = health
                entry["settings"].update(address="127.0.0.1", port=ports[0])
    start = time.perf_counter_ns()
    proc = subprocess.Popen([exe,"run","-format","json","-config","stdin:"],stdin=subprocess.PIPE,stdout=subprocess.DEVNULL)
    try:
        proc.stdin.write(json.dumps(config).encode())
        proc.stdin.close()
        paths = [entry["listen"] for entry in config["inbounds"]] + ([control] if old else [])
        while not all(os.path.exists(path) for path in paths):
            if proc.poll() is not None or time.perf_counter_ns()-start>3e9:
                raise RuntimeError(f"startup failed in {mode}")
            time.sleep(.0005)
        startup = (time.perf_counter_ns()-start)/1e6
        time.sleep(.12)
        memory = measure(proc.pid)
        def check_health():
            with connect(health) as client:
                client.sendall(b"h")
                assert read(client,2)==b"Ph"
        check_health()
        elapsed = []
        if not checking:
            def route(index):
                before = time.perf_counter_ns()
                if old and index:
                    subprocess.run([exe,"api","bo","--server=unix://"+control,"--timeout=2","-b","active","vpn" if index%2 else "profile"],check=True,timeout=4,stdout=subprocess.DEVNULL)
                client = connect(gateway)
                key = ident if old or not index%2 else vpn
                client.sendall(b"\0"+key.bytes+b"\0\1"+struct.pack(">H",ports[0])+b"\1\x7f\0\0\1X")
                assert read(client,4) == (b"\0\0VX" if index%2 else b"\0\0PX"), index
                if index: elapsed.append((time.perf_counter_ns()-before)/1e6)
                return client
            with route(0) as kept:
                for i in range(1,switches+1):
                    route(i).close()
                    kept.sendall(b"k")
                    assert read(kept,2)==b"Pk"
                    if i%2: check_health()
        return [mode,round(startup,3),*memory,round(statistics.median(elapsed),3) if elapsed else 0]
    finally:
        proc.terminate()
        proc.wait(timeout=4)

def main():
    servers = [serve(b"P"),serve(b"V")]
    try:
        ports = [s.server_address[1] for s in servers]
        print("mode,start_ms,rss_KiB,pss_KiB,anon_KiB,switch_reply_ms")
        for i in range(int(sys.argv[2])):
            modes = ["before","after","probe"]
            for mode in modes if i%2==0 else reversed(modes):
                with tempfile.TemporaryDirectory() as work:
                    print(*trial(sys.argv[1],mode,Path(work),ports,10,Path(sys.argv[3]) if len(sys.argv)>3 else None),sep=",",flush=True)
    finally:
        for server in servers:
            server.shutdown()
            server.server_close()

if __name__ == "__main__":
    main()
