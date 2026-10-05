"""稳定性验收：新标准（2026-10-04 用户指令）。

标准：示波不追求极致频率，追求稳定性——目标频率下 30s 内超过 2 拍的
漏采样 ≤10 次，"几乎无空档、无坑洼"。500Hz 不达标则降 200Hz（下限）。

判定口径：gap > 2×周期 + 1µs（与前端 isLongGap 容差一致），
按每 30s 段计数，全部段 ≤10 才算 PASS。

用法：python scripts/accept_stability.py [agent.exe] [输出前缀]
退出码：0 = 至少一档 PASS；1 = 全部 FAIL；2 = 连接/硬件失败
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
PREFIX = sys.argv[2] if len(sys.argv) > 2 else os.path.join(
    SCRIPT_DIR, "..", "tmp", "accept-stability", "run")
os.makedirs(os.path.dirname(PREFIX), exist_ok=True)
BAR = 10  # 每 30s 段超过 2 拍的漏采样上限


def start_openocd():
    cfg = os.path.join(os.path.dirname(PREFIX), "swd.cfg")
    with open(cfg, "w") as f:
        f.write("adapter driver cmsis-dap\nadapter speed 4000\n"
                "source [find target/stm32g4x.cfg]\n")
    proc = subprocess.Popen(
        [OPENOCD, "-c", "gdb port 0", "-c", "tcl port 16666", "-c", "telnet port 0",
         "-f", cfg],
        stdout=open(os.path.join(os.path.dirname(PREFIX), "openocd.log"), "w"),
        stderr=subprocess.STDOUT)
    time.sleep(3)
    return proc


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

    def close(self):
        # makefile() in the reader retains the descriptor after sock.close().
        # shutdown sends EOF now, so the Agent can join its engine normally.
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
        self.proc.wait(timeout=12)


def collect(agent, seconds):
    ts = []
    end = time.time() + seconds
    while time.time() < end:
        time.sleep(0.05)
        for e in agent.take_events():
            d = e.get("data", {})
            if d.get("kind") == "scopeData":
                ts.extend(s["t"] for s in d.get("samples", [])
                          if isinstance(s.get("t"), (int, float)))
    ts.sort()
    return ts


def judge(ts, period_ms):
    thr = period_ms * 2 + 0.001
    gaps = [(b - a) * 1000 for a, b in zip(ts, ts[1:])]
    span = ts[-1] - ts[0] if len(ts) >= 2 else 0
    hz = (len(ts) - 1) / span if span > 0 else 0
    segs = []
    s, t0 = ts[0], ts[-1]
    while s + 30.0 <= t0 + span:
        import bisect
        i0 = bisect.bisect_left(ts, s)
        i1 = bisect.bisect_left(ts, s + 30.0)
        seg = ts[i0:i1]
        if len(seg) >= 2:
            segs.append(sum(1 for a, b in zip(seg, seg[1:])
                            if (b - a) * 1000 > thr))
        s += 30.0
    if not segs:
        segs = [sum(1 for g in gaps if g > thr)]
    gm = sorted(gaps)
    return {"hz": round(hz, 1), "period_ms": period_ms,
            "over2_total": sum(1 for g in gaps if g > thr),
            "per_30s": segs, "worst_30s": max(segs),
            "p50_ms": round(statistics.median(gm), 3) if gm else 0,
            "max_ms": round(gm[-1], 3) if gm else 0,
            "pass": max(segs) <= BAR}


def main():
    ocd = start_openocd()
    agent = None
    results = {}
    try:
        agent = Agent(AGENT)
        r = agent.call("connect", {"backend": "openocd", "attachOnly": True,
                                   "tclPort": 16666, "target": TARGET}, timeout=40)
        if not r.get("ok"):
            print("CONNECT_FAIL:", str(r.get("error", ""))[:120])
            return 2
        agent.call("elf_load", {"path": ELF}, timeout=60)
        addrs = []
        for expr in ("sin_1hz", "sin_5hz", "sin_20hz"):
            node = agent.call("elf_resolve", {"expr": expr}).get("result") or {}
            addrs.append(node.get("address"))
        assert all(addrs), addrs
        agent.call("set_scope_targets",
                   {"targets": [{"addr": a, "size": 4} for a in addrs]})

        for hz, period_ms, secs in ((500.0, 2.0, 35.0), (200.0, 5.0, 35.0)):
            agent.call("set_scope_freq", {"freq": hz})
            time.sleep(1.2)
            agent.take_events()
            ts = collect(agent, secs)
            res = judge(ts, period_ms)
            results[str(int(hz))] = res
            with open(f"{PREFIX}-{int(hz)}hz.csv", "w") as f:
                f.write("t\n")
                for v in ts:
                    f.write(f"{v:.9f}\n")
            print(f"[{int(hz)}Hz] {json.dumps(res)}", flush=True)

        passed = [k for k, v in results.items() if v["pass"]]
        with open(f"{PREFIX}-summary.json", "w") as f:
            json.dump({"agent": AGENT, "bar": BAR, "results": results,
                       "passed": passed}, f, ensure_ascii=False, indent=1)
        print(f"PASS at: {passed or 'NONE'}  (bar: {BAR}/30s, gap>2*period)")
        return 0 if passed else 1
    finally:
        if agent is not None:
            try:
                agent.call("set_scope_targets", {"targets": []})
            except Exception:
                pass
            agent.close()
        graceful_openocd_shutdown(16666, ocd)


if __name__ == "__main__":
    sys.exit(main())
