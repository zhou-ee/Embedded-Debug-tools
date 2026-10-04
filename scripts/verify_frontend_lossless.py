"""前端消费路径丢帧闭环验证。

对比引擎 scope_perf 帧计数（引擎真值）与事件流收到帧数（前端所见），
并用与 Kotlin isLongGap 完全一致的逻辑（periodNanos=intervalUs*1000，
gap > 3*period + 1000ns）计算 UI 空档计数器等效增量。

用法：python scripts/verify_frontend_lossless.py [秒数=20]
"""
import json, os, socket, subprocess, sys, threading, time
import sys as _sys, os as _os
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
from ocd_cleanup import graceful_openocd_shutdown

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ELF = r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf"
OPENOCD = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"
TARGET = "STM32G431CBTx"
AGENT = os.path.join(SCRIPT_DIR, "..", "agent", "target", "release",
                     "embedded-clion-agent.exe")
SECS = float(sys.argv[1]) if len(sys.argv) > 1 else 20.0

cfg_dir = os.path.join(SCRIPT_DIR, "..", "tmp", "frontend-verify")
os.makedirs(cfg_dir, exist_ok=True)
cfg = os.path.join(cfg_dir, "swd.cfg")
with open(cfg, "w") as f:
    f.write("adapter driver cmsis-dap\nadapter speed 4000\n"
            "source [find target/stm32g4x.cfg]\n")

ocd = subprocess.Popen(
    [OPENOCD, "-c", "gdb port 0", "-c", "tcl port 16666", "-c", "telnet port 0",
     "-f", cfg],
    stdout=open(os.path.join(cfg_dir, "openocd.log"), "w"), stderr=subprocess.STDOUT)
time.sleep(3)

proc = subprocess.Popen(
    [AGENT, "--host", "127.0.0.1", "--port", "0", "--attach-only"],
    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
ready = proc.stdout.readline().strip()
assert ready.startswith("CLION_AGENT_READY"), ready
fields = dict(kv.split("=", 1) for kv in ready.split()[1:] if "=" in kv)
sock = socket.create_connection(("127.0.0.1", int(fields["port"])), timeout=5)
sock.settimeout(None)

rid = 0
pending = {}
events = []
lock = threading.Lock()

def _reader():
    f = sock.makefile("r", encoding="utf-8")
    for line in f:
        line = line.strip()
        if not line:
            continue
        try:
            m = json.loads(line)
        except Exception:
            continue
        with lock:
            if "event" in m:
                events.append(m)
            elif "id" in m:
                pending[m["id"]] = m

threading.Thread(target=_reader, daemon=True).start()

def call(method, params=None, timeout=30):
    global rid
    rid += 1
    r = rid
    sock.sendall((json.dumps(
        {"id": r, "method": method, "params": params or {}}) + "\n").encode())
    t0 = time.time()
    while r not in pending:
        if time.time() - t0 > timeout:
            raise TimeoutError(method)
        time.sleep(0.01)
    with lock:
        return pending.pop(r)

def take_events():
    global events
    with lock:
        ev, events = events, []  # 重绑定（原地清空会把 ev 一并清掉）
    return ev

try:
    assert call("hello", {"token": fields["token"]}, 3).get("ok")
    r = call("connect", {"backend": "openocd", "attachOnly": True,
                         "tclPort": 16666, "target": TARGET}, timeout=40)
    assert r.get("ok"), r
    call("elf_load", {"path": ELF}, timeout=60)
    addrs = []
    for expr in ("sin_1hz", "sin_5hz", "sin_20hz"):
        node = call("elf_resolve", {"expr": expr}).get("result") or {}
        addrs.append(node.get("address"))
    assert all(addrs), addrs
    call("set_scope_targets", {"targets": [{"addr": a, "size": 4} for a in addrs]})
    call("set_scope_freq", {"freq": 1000.0})
    time.sleep(1)
    take_events()

    perf0 = call("scope_perf").get("result") or {}
    t_end = time.time() + SECS
    samples = []
    interval_us_seen = None
    seq_events = []  # (seq0, count) 按到达序
    while time.time() < t_end:
        time.sleep(0.05)
        for e in take_events():
            d = e.get("data", {})
            if d.get("kind") == "scopeData":
                if d.get("intervalUs"):
                    interval_us_seen = d["intervalUs"]
                seq_events.append((d.get("seq0", -1), len(d.get("samples", []))))
                samples.extend(d.get("samples", []))
    perf1 = call("scope_perf").get("result") or {}

    # seq 连续性：seq 跳变 = 传输丢帧（引擎已产出但 IPC 丢失）
    transport_loss = 0
    expect = None
    for seq0, cnt in seq_events:
        if seq0 < 0:
            transport_loss = -1  # 引擎未带 seq0（旧二进制）
            break
        if expect is not None and seq0 != expect:
            transport_loss += seq0 - expect
        expect = seq0 + cnt

    engine_frames = perf1["frames"] - perf0["frames"]
    ts = sorted(s["t"] for s in samples if isinstance(s.get("t"), (int, float)))

    # 前端 isLongGap 等效逻辑（AgentService.kt + ScopeSamples.kt）
    period_nanos = (interval_us_seen or 1000) * 1000
    gaps_ui = 0
    prev = None
    for t in ts:
        t_nanos = int(round(t * 1e9))
        if prev is not None and t_nanos - prev > period_nanos * 3 + 1_000:
            gaps_ui += 1
        prev = t_nanos

    n = len(ts)
    span = ts[-1] - ts[0] if n >= 2 else 0
    gm = sorted((b - a) * 1000 for a, b in zip(ts, ts[1:]))
    print(json.dumps({
        "engine_frames": engine_frames,
        "received_frames": n,
        "transport_or_frontend_loss": engine_frames - n,
        "lossless": engine_frames == n,
        "seq_transport_loss": transport_loss,
        "interval_us": interval_us_seen,
        "hz": round((n - 1) / span, 1) if span > 0 else 0,
        "p50_ms": round(gm[len(gm) // 2], 3) if gm else 0,
        "p99_ms": round(gm[min(int(len(gm) * 0.99), len(gm) - 1)], 3) if gm else 0,
        "max_ms": round(gm[-1], 3) if gm else 0,
        "ui_gap_counter_increment": gaps_ui,
        "degraded_frames": perf1["framesDegraded"] - perf0["framesDegraded"],
        "burst_wall_us": perf1["burstWallUs"] - perf0["burstWallUs"],
        "extract_us": perf1.get("extractUs", 0) - perf0.get("extractUs", 0),
        "bursts": perf1["bursts"] - perf0["bursts"],
    }, ensure_ascii=False, indent=1))
finally:
    try:
        call("set_scope_targets", {"targets": []})
        sock.close()
    except Exception:
        pass
    time.sleep(1.5)
    if proc.poll() is None:
        proc.terminate()
        time.sleep(1)
        proc.kill()
    graceful_openocd_shutdown(16666, ocd)
