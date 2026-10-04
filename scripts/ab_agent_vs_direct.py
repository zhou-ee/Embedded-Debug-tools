"""同窗口严格 A/B：裸 Tcl 直连 vs 我们 agent 同步路径，交替 3 轮。

用法：python scripts/ab_agent_vs_direct.py [agent.exe]
"""
import json, os, socket, statistics, subprocess, sys, threading, time
import sys as _sys, os as _os
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
from ocd_cleanup import graceful_openocd_shutdown

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ELF = r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf"
OPENOCD = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"
TARGET = "STM32G431CBTx"
AGENT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    SCRIPT_DIR, "..", "agent", "target", "release", "embedded-clion-agent.exe")
OUT_DIR = os.path.join(SCRIPT_DIR, "..", "tmp", "ab-parity")
os.makedirs(OUT_DIR, exist_ok=True)

def start_openocd():
    cfg = os.path.join(OUT_DIR, "swd.cfg")
    with open(cfg, "w") as f:
        f.write("adapter driver cmsis-dap\nadapter speed 4000\n"
                "source [find target/stm32g4x.cfg]\n")
    proc = subprocess.Popen(
        [OPENOCD, "-c", "gdb port 0", "-c", "tcl port 16666", "-c", "telnet port 0",
         "-f", cfg],
        stdout=open(os.path.join(OUT_DIR, "openocd.log"), "w"), stderr=subprocess.STDOUT)
    time.sleep(3)
    return proc

def stats(ts, req_hz):
    gaps = sorted((b - a) * 1000 for a, b in zip(ts, ts[1:]))
    n = len(ts)
    span = ts[-1] - ts[0]
    return {"n": n, "hz": round((n - 1) / span, 1) if span > 0 else 0,
            "p50": round(statistics.median(gaps), 3),
            "max": round(gaps[-1], 3),
            "over3": sum(1 for g in gaps if g > 3000.0 / req_hz)}

def direct_round(secs):
    s = socket.create_connection(("127.0.0.1", 16666), timeout=5)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    s.settimeout(2.0)
    cmd = b"mdw 0x20000094 3\n\x1a"
    ts = []
    end = time.time() + secs
    buf = b""
    while time.time() < end:
        s.sendall(cmd)
        while True:
            try:
                chunk = s.recv(4096)
            except socket.timeout:
                break
            if not chunk:
                break
            buf += chunk
            if len(buf) > 20:
                break
        buf = b""
        ts.append(time.time())
    s.close()
    return stats(ts, 1000)

class Agent:
    def __init__(self, exe):
        self.proc = subprocess.Popen(
            [exe, "--host", "127.0.0.1", "--port", "0", "--attach-only"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        ready = self.proc.stdout.readline().strip()
        assert ready.startswith("CLION_AGENT_READY"), ready
        fields = dict(kv.split("=", 1) for kv in ready.split()[1:] if "=" in kv)
        self.sock = socket.create_connection(("127.0.0.1", int(fields["port"])), timeout=5)
        self.sock.settimeout(None)
        self.rid = 0
        self.pending = {}
        self.events = []
        self.lock = threading.Lock()
        threading.Thread(target=self._reader, daemon=True).start()
        self.call("hello", {"token": fields["token"]}, timeout=3)

    def _reader(self):
        f = self.sock.makefile("r", encoding="utf-8")
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                m = json.loads(line)
            except Exception:
                continue
            with self.lock:
                if "event" in m:
                    self.events.append(m)
                elif "id" in m:
                    self.pending[m["id"]] = m

    def call(self, method, params=None, timeout=30):
        self.rid += 1
        rid = self.rid
        self.sock.sendall((json.dumps(
            {"id": rid, "method": method, "params": params or {}}) + "\n").encode())
        t0 = time.time()
        while rid not in self.pending:
            if time.time() - t0 > timeout:
                raise TimeoutError(method)
            time.sleep(0.01)
        with self.lock:
            return self.pending.pop(rid)

    def take_events(self):
        with self.lock:
            ev, self.events = self.events, []
        return ev

def agent_round(agent, secs):
    ts = []
    end = time.time() + secs
    while time.time() < end:
        time.sleep(0.05)
        for e in agent.take_events():
            d = e.get("data", {})
            if d.get("kind") == "scopeData":
                ts.extend(s["t"] for s in d.get("samples", [])
                          if isinstance(s.get("t"), (int, float)))
    ts.sort()
    return stats(ts, 1000)

def main():
    ocd = start_openocd()
    agent = None
    try:
        rounds = []
        for i in range(3):
            d = direct_round(15)
            print(f"[round{i}] direct: {json.dumps(d)}", flush=True)
            if agent is None:
                agent = Agent(AGENT)
                t0 = time.time()
                r = agent.call("connect", {"backend": "openocd", "attachOnly": True,
                                           "tclPort": 16666, "target": TARGET}, timeout=40)
                assert r.get("ok"), r
                print(f"agent connect ok in {time.time()-t0:.1f}s", flush=True)
                agent.call("elf_load", {"path": ELF}, timeout=60)
                node = agent.call("elf_resolve", {"expr": "sin_1hz"}).get("result") or {}
                addr = node.get("address")
                assert addr, node
                agent.call("set_scope_targets", {"targets": [{"addr": addr, "size": 4}]})
                agent.call("set_scope_freq", {"freq": 1000.0})
                time.sleep(1)
                agent.take_events()
            a = agent_round(agent, 15)
            print(f"[round{i}] agent : {json.dumps(a)}", flush=True)
            rounds.append({"direct": d, "agent": a})
        with open(os.path.join(OUT_DIR, "ab-summary.json"), "w") as f:
            json.dump(rounds, f, indent=1)
        print("RATIO agent_over3/direct_over3:",
              [r["agent"]["over3"] / max(1, r["direct"]["over3"]) for r in rounds])
    finally:
        if agent is not None:
            try:
                agent.call("set_scope_targets", {"targets": []})
                agent.sock.close()
            except Exception:
                pass
            time.sleep(1.5)
            if agent.proc.poll() is None:
                agent.proc.terminate()
                time.sleep(1)
        graceful_openocd_shutdown(16666, ocd)

if __name__ == "__main__":
    main()
