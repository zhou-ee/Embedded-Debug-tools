"""OpenOCD 流式采样真机 A/B 验收（V1.2.39 Tcl 预提交窗口）。

用法：python scripts/test_openocd_stream.py <agent.exe> <输出前缀>
流程：启动自有 OpenOCD（Tcl 16666，GDB/telnet 禁用）→ Agent attach-only →
1kHz 30s + 200Hz 60s 三路 12B 采样 → 报告双口径空档。
对照基线：tmp/scope-residual-20261002（ocd_three 960.4Hz/13-21 gaps，
ocd_three200 199.85Hz/1 gap）。
"""
import json, os, socket, subprocess, sys, time, threading, statistics
import sys as _sys, os as _os
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
from ocd_cleanup import graceful_openocd_shutdown

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ELF = r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf"
OPENOCD = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"
TARGET = "STM32G431CBTx"
AGENT = sys.argv[1]
PREFIX = sys.argv[2]

def start_openocd():
    cfg_dir = os.path.join(os.path.dirname(PREFIX), "ocd-cfg")
    os.makedirs(cfg_dir, exist_ok=True)
    cfg = os.path.join(cfg_dir, "swd.cfg")
    with open(cfg, "w") as f:
        f.write("adapter driver cmsis-dap\nadapter speed 4000\n"
                "source [find target/stm32g4x.cfg]\n")
    # gdb/telnet 端口禁用：gdb_port 0 / tcl_port 16666
    args = [OPENOCD, "-c", "gdb_port 0", "-c", "tcl_port 16666",
            "-c", "telnet_port 0", "-f", cfg]
    proc = subprocess.Popen(args, stdout=open(cfg_dir + "/openocd.log", "w"),
                            stderr=subprocess.STDOUT)
    time.sleep(2.5)
    return proc

class Agent:
    def __init__(self, exe):
        self.proc = subprocess.Popen(
            [exe, "--host", "127.0.0.1", "--port", "0", "--attach-only"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
        ready = self.proc.stdout.readline().strip()
        assert ready.startswith("CLION_AGENT_READY"), ready
        self.fields = dict(kv.split("=", 1) for kv in ready.split()[1:] if "=" in kv)
        self.sock = socket.create_connection(
            ("127.0.0.1", int(self.fields["port"])), timeout=5)
        self.sock.settimeout(None)
        self.rid = 0
        self.pending = {}
        self.events = []
        self.lock = threading.Lock()
        threading.Thread(target=self._reader, daemon=True).start()
        self.call("hello", {"token": self.fields["token"]}, timeout=3)

    def _reader(self):
        f = self.sock.makefile("r", encoding="utf-8")
        for line in f:
            line = line.strip()
            if not line: continue
            try: m = json.loads(line)
            except Exception: continue
            with self.lock:
                if "event" in m: self.events.append(m)
                elif "id" in m: self.pending[m["id"]] = m

    def call(self, method, params=None, timeout=30):
        self.rid += 1
        rid = self.rid
        self.sock.sendall((json.dumps(
            {"id": rid, "method": method, "params": params or {}}) + "\n").encode())
        t0 = time.time()
        while rid not in self.pending:
            if time.time() - t0 > timeout:
                raise TimeoutError(f"{method} after {timeout}s")
            time.sleep(0.01)
        with self.lock: return self.pending.pop(rid)

    def take_events(self):
        with self.lock:
            ev, self.events = self.events, []
        return ev

    def close(self):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
        self.proc.wait(timeout=12)

def collect(agent, seconds, req_hz):
    deadline = time.time() + seconds
    samples = []
    while time.time() < deadline:
        time.sleep(0.05)
        for e in agent.take_events():
            d = e.get("data", {})
            if d.get("kind") == "scopeData":
                samples.extend(d.get("samples", []))
    ts = sorted(s["t"] for s in samples if isinstance(s.get("t"), (int, float)))
    gaps = [b - a for a, b in zip(ts, ts[1:])]
    n = len(ts)
    out = {"frames": n, "req_hz": req_hz}
    if n >= 2:
        gm = sorted(g * 1000 for g in gaps)
        span = ts[-1] - ts[0]
        cons_thr = 3 * 1000.0 / req_hz + 0.001
        strict_thr = 3 * 1000.0 / req_hz
        out.update({
            "hz": round((n - 1) / span, 2) if span > 0 else 0,
            "p50": round(statistics.median(gm), 3),
            "p99": round(gm[min(int(len(gm) * 0.99), len(gm) - 1)], 3),
            "max": round(gm[-1], 3),
            "over3_cons": sum(1 for g in gm if g > cons_thr),
            "over3_strict": sum(1 for g in gm if g > strict_thr),
        })
    return out, samples, ts

def main():
    ocd = start_openocd()
    agent = Agent(AGENT)
    t0 = time.time()
    r = agent.call("connect", {"backend": "openocd", "attachOnly": True,
                               "tclPort": 16666, "target": TARGET}, timeout=40)
    print(f"connect: {r.get('ok')} in {time.time()-t0:.1f}s {str(r.get('error',''))[:80]}")
    if not r.get("ok"):
        agent.close()
        graceful_openocd_shutdown(16666, ocd)
        sys.exit(1)

    r = agent.call("elf_load", {"path": ELF}, timeout=60)
    addrs = {}
    for expr in ("sin_1hz", "sin_5hz", "sin_20hz"):
        node = agent.call("elf_resolve", {"expr": expr}).get("result") or {}
        if node.get("address"): addrs[expr] = node["address"]
    print("addrs:", {k: hex(v) for k, v in addrs.items()})
    assert len(addrs) == 3

    results = {}
    # 1kHz 30s
    agent.call("set_scope_targets", {"targets": [
        {"addr": addrs[k], "size": 4} for k in ("sin_1hz", "sin_5hz", "sin_20hz")]})
    agent.call("set_scope_freq", {"freq": 1000.0})
    time.sleep(1)
    agent.take_events()
    res, samples, ts = collect(agent, 30.0, 1000)
    results["1k"] = res
    with open(f"{PREFIX}-1k.csv", "w") as f:
        f.write("t\n")
        for v in ts: f.write(f"{v:.9f}\n")
    print(f"[1k] {json.dumps(res)}")
    # 200Hz 60s
    agent.call("set_scope_freq", {"freq": 200.0})
    time.sleep(1)
    agent.take_events()
    res, samples, ts = collect(agent, 60.0, 200)
    results["200"] = res
    with open(f"{PREFIX}-200.csv", "w") as f:
        f.write("t\n")
        for v in ts: f.write(f"{v:.9f}\n")
    print(f"[200] {json.dumps(res)}")

    agent.call("set_scope_targets", {"targets": []})
    agent.close()
    graceful_openocd_shutdown(16666, ocd)
    with open(f"{PREFIX}-summary.json", "w") as f:
        json.dump({"agent": AGENT, "results": results}, f, ensure_ascii=False, indent=1)
    print("SUMMARY:", f"{PREFIX}-summary.json")

if __name__ == "__main__":
    main()
