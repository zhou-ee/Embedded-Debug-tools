"""V1.2.37 采样流水线真机对照（基线 V1.2.36 vs 流水线 V1.2.37）。

用法：python scripts/test_pipeline_compare.py <agent.exe> <输出前缀>
场景（各 60s）：
  1k-pure ×2      1kHz 三通道（12B 单块），状态轮询保持生产默认
  1k-watch        1kHz + 15Hz watch 插帧
  200-pure ×2     200Hz 三通道
报告：帧数/Hz/p50/p95/p99/max/>3周期空档(1µs容差)/缺帧/scope_perf。
原始样本按接收顺序保存 CSV，不排序不补点。
"""
import json, os, socket, subprocess, sys, time, threading, statistics

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ELF = r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf"
TARGET = "STM32G431CBTx"
AGENT = sys.argv[1]
PREFIX = sys.argv[2]
WINDOW = 60.0

class Client:
    def __init__(self, port, token):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        self.sock.settimeout(None)
        self.events = []
        self.lock = threading.Lock()
        self.pending = {}
        self.rid = 0
        threading.Thread(target=self._reader, daemon=True).start()
        self.call("hello", {"token": token}, timeout=3)

    def _reader(self):
        f = self.sock.makefile("r", encoding="utf-8")
        try:
            for line in f:
                line = line.strip()
                if not line: continue
                m = json.loads(line)
                with self.lock:
                    if "event" in m: self.events.append(m)
                    else: self.pending[m["id"]] = m
        except (OSError, ValueError): pass

    def call(self, method, params=None, timeout=15):
        self.rid += 1
        rid = self.rid
        self.sock.sendall((json.dumps({"id": rid, "method": method, "params": params or {}}) + "\n").encode())
        t0 = time.time()
        while rid not in self.pending:
            if time.time() - t0 > timeout: raise TimeoutError(method)
            time.sleep(0.005)
        with self.lock:
            return self.pending.pop(rid)

    def take(self):
        with self.lock:
            ev, self.events = self.events, []
        return ev

def collect(cli, seconds, req_hz, watch):
    deadline = time.time() + seconds
    samples, watch_n = [], 0
    while time.time() < deadline:
        time.sleep(0.05)
        for e in cli.take():
            d = e.get("data", {})
            if d.get("kind") == "scopeData":
                samples.extend(d.get("samples", []))
            elif d.get("kind") == "watchData" and "live_val" in d.get("values", {}):
                watch_n += 1
    ts = [s["t"] for s in samples if isinstance(s.get("t"), (int, float))]
    gaps = [b - a for a, b in zip(ts, ts[1:])]
    n = len(ts)
    out = {"frames": n, "req_hz": req_hz, "watch": watch, "watchData": watch_n}
    if n >= 2:
        gm = sorted(g * 1000 for g in gaps)
        span = ts[-1] - ts[0]
        thr_ms = 3 * 1000.0 / req_hz + 0.001
        over = [g for g in gm if g > thr_ms]
        out.update({
            "hz": round((n - 1) / span, 3) if span > 0 else 0,
            "p50": round(statistics.median(gm), 3),
            "p95": round(gm[int(len(gm) * 0.95)], 3),
            "p99": round(gm[min(int(len(gm) * 0.99), len(gm) - 1)], 3),
            "max": round(gm[-1], 3),
            "over3": len(over),
            "over3_ms": [round(g, 3) for g in over[:20]],
        })
    return out, samples

def scenario(cli, name, freq, watch, addrs):
    cli.call("set_watch_targets", {"targets": (
        [{"id": "live_val", "addr": addrs["sin_1hz"], "size": 4, "autoRefresh": True}] if watch else [])})
    if watch:
        cli.call("set_watch_freq", {"freq": 15.0})
    cli.call("set_scope_targets", {"targets": [{"addr": a, "size": 4} for a in
        (addrs["sin_1hz"], addrs["sin_5hz"], addrs["sin_20hz"])]})
    cli.call("set_scope_freq", {"freq": float(freq)})
    time.sleep(2.0)  # 预热丢弃窗
    cli.take()
    res, samples = collect(cli, WINDOW, freq, watch)
    perf = cli.call("scope_perf").get("result", {})
    res["perf"] = perf
    csv = f"{PREFIX}-{name}.csv"
    with open(csv, "w", encoding="utf-8") as f:
        f.write("index,t,sin1,sin5,sin20\n")
        import struct
        for i, s in enumerate(samples):
            vals = []
            for key in sorted(s.get("values", {}).keys()):
                b = s["values"][key]
                vals.append(struct.unpack("<f", bytes(b))[0] if len(b) == 4 else "")
            while len(vals) < 3: vals.append("")
            f.write(f"{i},{s['t']:.9f},{vals[0]},{vals[1]},{vals[2]}\n")
    print(f"[{name}] {json.dumps(res, ensure_ascii=False)[:400]}")
    return res

def main():
    os.makedirs(os.path.dirname(PREFIX) or ".", exist_ok=True)
    proc = subprocess.Popen([AGENT, "--host", "127.0.0.1", "--port", "0"],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    ready = proc.stdout.readline().strip()
    fields = dict(kv.split("=", 1) for kv in ready.split()[1:] if "=" in kv)
    cli = Client(int(fields["port"]), fields["token"])

    r = cli.call("list_probes")
    probes = r["result"] if isinstance(r["result"], list) else r["result"].get("probes", [])
    serial = None
    if probes and isinstance(probes[0], dict):
        serial = probes[0].get("serialNumber") or probes[0].get("serial")
    r = cli.call("connect", {"backend": "probe-rs", "target": TARGET, "probeSerial": serial}, timeout=30)
    assert r.get("ok"), f"connect 失败: {r.get('error')}"
    print(f"connected, probeSerial={serial}")

    r = cli.call("elf_load", {"path": ELF}, timeout=60)
    addrs = {}
    for expr in ("sin_1hz", "sin_5hz", "sin_20hz"):
        node = cli.call("elf_resolve", {"expr": expr}).get("result") or {}
        if node.get("address"): addrs[expr] = node["address"]
    assert len(addrs) == 3, addrs
    print("addrs:", {k: hex(v) for k, v in addrs.items()})

    results = {}
    results["1k-pure-a"] = scenario(cli, "1k-pure-a", 1000, False, addrs)
    results["1k-pure-b"] = scenario(cli, "1k-pure-b", 1000, False, addrs)
    results["1k-watch"] = scenario(cli, "1k-watch", 1000, True, addrs)
    results["200-pure-a"] = scenario(cli, "200-pure-a", 200, False, addrs)
    results["200-watch"] = scenario(cli, "200-watch", 200, True, addrs)

    cli.call("set_scope_targets", {"targets": []})
    cli.call("set_watch_targets", {"targets": []})
    cli.sock.shutdown(socket.SHUT_RDWR); cli.sock.close()
    t0 = time.time()
    while proc.poll() is None and time.time() - t0 < 8: time.sleep(0.1)
    results["agent_exit"] = proc.poll()

    with open(f"{PREFIX}-summary.json", "w", encoding="utf-8") as f:
        json.dump({"agent": AGENT, "window_s": WINDOW, "results": results}, f,
                  ensure_ascii=False, indent=1)
    print("SUMMARY:", f"{PREFIX}-summary.json")

if __name__ == "__main__":
    main()
