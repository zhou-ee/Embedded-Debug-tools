"""poll_state 对空档的贡献 A/B（三明治：开→关→开）。

用法：python scripts/ab_poll_suppression.py [每段秒数=25]
"""
import json, os, socket, statistics, subprocess, sys, threading, time
import sys as _sys, os as _os
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
from ocd_cleanup import graceful_openocd_shutdown

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ELF = r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf"
OPENOCD = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"
TARGET = "STM32G431CBTx"
AGENT = os.path.join(SCRIPT_DIR, "..", "agent", "target", "release",
                     "embedded-clion-agent.exe")
SEGS = float(sys.argv[1]) if len(sys.argv) > 1 else 25.0

cfg_dir = os.path.join(SCRIPT_DIR, "..", "tmp", "poll-ab")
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
        ev, events = events, []
    return ev

def collect(secs):
    ts = []
    end = time.time() + secs
    while time.time() < end:
        time.sleep(0.05)
        for e in take_events():
            d = e.get("data", {})
            if d.get("kind") == "scopeData":
                ts.extend(s["t"] for s in d.get("samples", [])
                          if isinstance(s.get("t"), (int, float)))
    ts.sort()
    gm = sorted((b - a) * 1000 for a, b in zip(ts, ts[1:]))
    span = ts[-1] - ts[0] if len(ts) >= 2 else 0
    return {"hz": round((len(ts) - 1) / span, 1) if span > 0 else 0,
            "over3": sum(1 for g in gm if g > 3.001),
            "p50": round(statistics.median(gm), 3) if gm else 0,
            "max": round(gm[-1], 3) if gm else 0}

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

    for label, suppress in (("pollON ", False), ("pollOFF", True),
                            ("pollON ", False)):
        call("set_poll_suppression", {"enabled": suppress})
        time.sleep(0.5)
        take_events()
        s = collect(SEGS)
        print(f"[{label}] {json.dumps(s)}", flush=True)
finally:
    try:
        call("set_poll_suppression", {"enabled": False})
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
