"""RTT scope end-to-end capture through the production sidecar and OpenOCD.
Owns only its Agent/server; cleanup sends socket EOF and waits, never kills USB.
Usage: python scripts/rtt_scope_retest.py --seconds 60 --output tmp/rtt-fix-20261005/full
Optional --pause-ms 100 suspends only this test's sidecar after 2 s.
"""
import argparse
import base64
import csv
import ctypes
import json
import math
from pathlib import Path
import queue
import re
import socket
import statistics
import struct
import subprocess
import sys
import threading
import psutil
import time

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_ELF = Path(r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf")
OPENOCD = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"

class Client:
    def __init__(self, agent, output):
        self.err_file = (output / "agent.log").open("w", encoding="utf-8")
        self.proc = subprocess.Popen([str(agent), "--port", "0"], stdout=subprocess.PIPE, stderr=self.err_file,
            text=True, creationflags=0x08000000)
        ready = self.proc.stdout.readline().strip()
        if not ready.startswith("CLION_AGENT_READY"): raise RuntimeError(f"Agent not ready: {ready}")
        fields = dict(kv.split("=", 1) for kv in ready.split()[1:])
        self.sock = socket.create_connection(("127.0.0.1", int(fields["port"])), timeout=5)
        self.sock.settimeout(None); self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.lock = threading.Lock(); self.pending = {}; self.next_id = 0
        self.events = queue.Queue(); self.all_file = (output / "events.jsonl").open("w", encoding="utf-8")
        self.worker = threading.Thread(target=self._reader, daemon=True); self.worker.start()
        self.call("hello", {"token": fields["token"]})
    def _reader(self):
        try:
            with self.sock.makefile("r", encoding="utf-8") as reader:
                for line in reader:
                    message = json.loads(line); arrival = time.perf_counter()
                    if "id" in message:
                        with self.lock: target = self.pending.get(message["id"])
                        if target: target.put(message)
                    else:
                        self.all_file.write(json.dumps({"arrival": arrival, "message": message}) + "\n")
                        self.events.put((arrival, message))
        except OSError:
            pass
    def call(self, method, params=None, timeout=30):
        with self.lock:
            self.next_id += 1; rid = self.next_id; target = queue.Queue(); self.pending[rid] = target
        try:
            self.sock.sendall((json.dumps({"id": rid, "method": method, "params": params or {}}) + "\n").encode())
            reply = target.get(timeout=timeout)
            if not reply.get("ok"): raise RuntimeError(f"{method}: {reply}")
            return reply.get("result")
        finally:
            with self.lock: self.pending.pop(rid, None)
    def drain(self):
        events = []
        while True:
            try: events.append(self.events.get_nowait())
            except queue.Empty: return events
    def close(self):
        try: self.sock.shutdown(socket.SHUT_RDWR)
        except OSError: pass
        self.sock.close(); code = self.proc.wait(timeout=12); self.worker.join(timeout=2)
        self.all_file.close(); self.err_file.close()
        return code


def tcl(port, command, timeout=20):
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as sock:
        sock.settimeout(timeout); sock.sendall(command.encode() + b"\x1a")
        response = bytearray()
        while b"\x1a" not in response:
            data = sock.recv(65536)
            if not data: break
            response.extend(data)
        return response.rstrip(b"\x1a").decode(errors="replace").strip()


def suspend_owned_sidecar(proc, seconds):
    """Suspend/resume only the fresh test-owned Agent, including its engine.
    OpenOCD and its guardian keep running, and the MCU keeps producing samples.
    """
    import psutil
    dll = ctypes.WinDLL("kernel32", use_last_error=True)
    dll.OpenThread.argtypes = [ctypes.c_uint32, ctypes.c_int, ctypes.c_uint32]; dll.OpenThread.restype = ctypes.c_void_p
    dll.SuspendThread.argtypes = [ctypes.c_void_p]; dll.SuspendThread.restype = ctypes.c_uint32
    dll.ResumeThread.argtypes = [ctypes.c_void_p]; dll.ResumeThread.restype = ctypes.c_uint32
    dll.CloseHandle.argtypes = [ctypes.c_void_p]
    handles = []
    try:
        for thread in psutil.Process(proc.pid).threads():
            handle = dll.OpenThread(2, 0, thread.id)
            if not handle: raise ctypes.WinError(ctypes.get_last_error())
            if dll.SuspendThread(handle) == 0xffffffff:
                dll.CloseHandle(handle); raise ctypes.WinError(ctypes.get_last_error())
            handles.append(handle)
        start = time.perf_counter(); time.sleep(seconds)
        return {"requested_ms": seconds * 1000, "elapsed_ms": (time.perf_counter() - start) * 1000,
            "agent_pid": proc.pid, "threads": len(handles)}
    finally:
        for handle in reversed(handles): dll.ResumeThread(handle); dll.CloseHandle(handle)


def decode(raw):
    return base64.b64decode(raw) if isinstance(raw, str) else bytes(raw)

def run(args):
    output = Path(args.output).resolve(); output.mkdir(parents=True, exist_ok=True)
    cfg = output / "openocd.cfg"
    board_cfg = Path(args.cfg).resolve() if args.cfg else None
    if board_cfg and not board_cfg.is_file(): raise FileNotFoundError(board_cfg)
    config = (f"source {{{board_cfg.as_posix()}}}\n" if board_cfg else
        "adapter driver cmsis-dap\nadapter speed 4000\ntransport select swd\nsource [find target/stm32g4x.cfg]\n")
    config += (f"cmsis-dap backend {args.cmsis_backend}\n" if args.cmsis_backend != "auto" else "")
    config += "cmsis-dap quirk enable\n" if args.dap_quirk else ""
    cfg.write_text(config + "gdb_port disabled\ntelnet_port disabled\n")
    client = Client(Path(args.agent).resolve(), output)
    rows = []; batches = []; logs = []; pause = None; initial_state = None
    result = {"elf": str(Path(args.elf).resolve()), "seconds": args.seconds, "source": "RTT", "channels": 3,
        "ui_rate_hz": args.ui_rate, "agent_pid": client.proc.pid, "cmsis_backend": args.cmsis_backend,
        "dap_quirk": args.dap_quirk, "attach_only": args.attach_only, "capture_completed": False,
        "board_cfg": str(board_cfg) if board_cfg else None}
    try:
        started = time.perf_counter()
        client.call("connect", {"backend": "openocd", "openocdPath": OPENOCD, "cfgFile": str(cfg),
            "tclPort": args.tcl_port, "attachOnly": args.attach_only, "speedHz": 4000000, "target": "STM32G431CBTx"})
        # connect() is asynchronous: wait for a Connected event, not just RPC OK.
        deadline = time.perf_counter() + 15
        while True:
            if time.perf_counter() > deadline: raise TimeoutError("OpenOCD Connected event missing")
            arrival, message = client.events.get(timeout=15)
            data = message.get("data", {})
            if data.get("kind") == "error": raise RuntimeError(data)
            if data.get("kind") == "connected": break
        initial_state = tcl(args.tcl_port, "[target current] curstate")
        result["quirk_before"] = tcl(args.tcl_port, "cmsis-dap quirk")
        result["initial_state"] = initial_state
        owned = psutil.Process(client.proc.pid).children(recursive=True)
        result["owned_processes"] = [{"pid": p.pid, "name": p.name(), "created": p.create_time()} for p in owned]
        result["connect_ms"] = (time.perf_counter() - started) * 1000
        print(f"CONNECTED initial_state={initial_state}", flush=True)
        if initial_state == "halted":
            tcl(args.tcl_port, "resume")
        client.call("elf_load", {"path": str(Path(args.elf).resolve())}, timeout=60)
        addrs = [client.call("elf_resolve", {"expr": name})["address"] for name in ["sin_1hz", "sin_5hz", "sin_20hz"]]
        counter_addrs = {name: client.call("elf_resolve", {"expr": name})["address"] for name in
            ["edt_scope_dropped_frames", "edt_log_dropped_frames", "edt_rtt_init_status"]}
        def counters():
            return {name: int.from_bytes(decode(client.call("read_mem", {"addr": addr, "size": 4})), "little")
                for name, addr in counter_addrs.items()}
        result["addresses"] = addrs
        if args.flash:
            # ELF contains a CCM RAM segment. Flash a flash-only binary and verify it.
            binary = output / "firmware-flash.bin"
            subprocess.run([r"E:\Software\Develop\Embeded\Arm-GCC\bin\arm-none-eabi-objcopy.exe",
                "-O", "binary", "--remove-section=.ccmram", str(Path(args.elf).resolve()), str(binary)], check=True)
            if not 0 < binary.stat().st_size <= 128 * 1024: raise RuntimeError("invalid flash binary length")
            quoted = "{" + str(binary).replace("\\", "/") + "}"
            response = tcl(args.tcl_port, f"list [catch {{program {quoted} verify reset 0x08000000}} result] $result", timeout=60)
            (output / "flash.txt").write_text(response)
            if not response.startswith("0 "): raise RuntimeError(f"flash failed: {response}")
            image = binary.read_bytes()
            for off in range(0, len(image), 1024):
                size = min(1024, len(image) - off)
                text = tcl(args.tcl_port, f"read_memory {0x08000000+off} 8 {size}")
                data = bytes(int(v, 16) for v in re.findall(r"0x([0-9a-fA-F]+)", text))
                if data != image[off:off+size]: raise RuntimeError(f"flash readback mismatch at {off:#x}")
            result["flash_verified_bytes"] = len(image)
            print("FLASH VERIFIED", flush=True)
        client.call("set_scope_source", {"kind": "rtt"})
        client.call("set_scope_freq", {"freq": args.ui_rate})
        client.call("set_scope_targets", {"targets": [{"addr": a, "size": 4} for a in addrs]})
        if args.watch:
            client.call("set_watch_targets", {"targets": [{"id": "tick", "addr": client.call("elf_resolve", {"expr": "new_test"})["address"], "size": 4, "autoRefresh": True}]})
        time.sleep(1.2); client.drain()
        perf_before = client.call("scope_perf"); result["perf_before"] = perf_before; client.drain()
        result["target_before"] = counters(); client.drain()
        result["quirk_active"] = tcl(args.tcl_port, "cmsis-dap quirk")
        start = time.perf_counter(); next_report = start + 10
        while time.perf_counter() - start < args.seconds:
            elapsed = time.perf_counter() - start
            if args.pause_ms and pause is None and elapsed >= 2:
                pause = suspend_owned_sidecar(client.proc, args.pause_ms / 1000)
                print(f"HOST PAUSED {pause}", flush=True)
            for arrival, message in client.drain():
                data = message.get("data", {})
                if data.get("kind") == "scopeData":
                    batch = {"arrival": arrival, "seq0": data["seq0"], "intervalUs": data["intervalUs"], "count": len(data["samples"])}
                    batches.append(batch)
                    for sample in data["samples"]:
                        vals = [decode(sample.get("values", {}).get(f"0x{a:08x}", [])) for a in addrs]
                        values = [struct.unpack("<f", v)[0] if len(v) == 4 else float("nan") for v in vals]
                        rows.append([sample["t"], arrival, *values])
                elif data.get("kind") == "log": logs.append(data.get("message", ""))
                elif data.get("kind") in ("error", "disconnected"): raise RuntimeError(data)
            if time.perf_counter() >= next_report:
                print(f"CAPTURE {time.perf_counter()-start:.1f}s samples={len(rows)}", flush=True); next_report += 10
            time.sleep(0.01)
        wall_seconds = time.perf_counter() - start
        perf_after = client.call("scope_perf"); result["perf_after"] = perf_after
        result["target_after"] = counters()
        client.call("set_scope_targets", {"targets": []})
        client.call("scope_perf")  # FIFO barrier: the engine has processed stop.
        result["quirk_stopped"] = tcl(args.tcl_port, "cmsis-dap quirk")
        gaps = [(rows[i][0] - rows[i-1][0]) * 1000 for i in range(1, len(rows))]
        arrivals = [(batches[i]["arrival"] - batches[i-1]["arrival"]) * 1000 for i in range(1, len(batches))]
        expected = [(batches[i]["seq0"] - (batches[i-1]["seq0"] + batches[i-1]["count"])) for i in range(1, len(batches))]
        period = 1000 / perf_after["edtRateHz"]
        result.update({"n": len(rows), "wall_seconds": wall_seconds, "host_hz": len(rows) / wall_seconds,
            "timeline_hz": (len(rows)-1) / (rows[-1][0]-rows[0][0]) if len(rows)>1 else None,
            "max_sample_gap_ms": max(gaps) if gaps else None, "gaps_over_2_periods": sum(g>2*period+0.001 for g in gaps),
            "ui_gaps_over_3_periods": sum(g>3*period+0.001 for g in gaps), "gap_histogram_ms": {str(n):sum(abs(g-n)<0.01 for g in gaps) for n in [1,2,3,4,5]},
            "max_delivery_gap_ms": max(arrivals) if arrivals else None, "transport_seq_lost": sum(max(0,x) for x in expected),
            "backwards_transport_seq": sum(x<0 for x in expected), "nonfinite_values": sum(not math.isfinite(v) for r in rows for v in r[2:]),
            "logs": logs, "perf_before": perf_before, "perf_after": perf_after, "pause": pause,
            "intervals_us": sorted(set(b["intervalUs"] for b in batches)),
            "max_value_steps": [max((abs(rows[i][j]-rows[i-1][j]) for i in range(1,len(rows))), default=0) for j in [2,3,4]]})
        with (output / "samples.csv").open("w", newline="") as f:
            writer = csv.writer(f); writer.writerow(["t", "arrival", "sin_1hz", "sin_5hz", "sin_20hz"]); writer.writerows(rows)
        (output / "batches.json").write_text(json.dumps(batches, indent=2))
        result["capture_completed"] = True
        print(json.dumps({k:v for k,v in result.items() if k not in ("logs", "perf_before", "perf_after")}, indent=2), flush=True)
    except Exception as error:
        result["error"] = str(error)
        raise
    finally:
        if initial_state == "halted":
            try: client.call("set_scope_targets", {"targets": []}); tcl(args.tcl_port, "halt")
            except Exception: pass
        with (output / "partial-samples.csv").open("w", newline="") as f:
            w = csv.writer(f); w.writerow(["t", "arrival", "sin_1hz", "sin_5hz", "sin_20hz"]); w.writerows(rows)
        result["agent_exit"] = client.close()
        result["owned_processes_remaining"] = [p.pid for p in locals().get("owned", []) if p.is_running()]
        result["partial_sample_count"] = len(rows)
        result["port_closed"] = False
        try:
            with socket.create_connection(("127.0.0.1", args.tcl_port), timeout=0.5): pass
        except OSError: result["port_closed"] = True
        (output / "summary.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"CLEANUP Agent exit={result['agent_exit']} Tcl closed={result['port_closed']}", flush=True)
    return result

if __name__ == "__main__":
    p = argparse.ArgumentParser(); p.add_argument("--agent", default=str(ROOT / "agent/target/release/embedded-clion-agent.exe"))
    p.add_argument("--elf", default=str(DEFAULT_ELF)); p.add_argument("--seconds", type=float, default=60)
    p.add_argument("--output", default=str(ROOT / "tmp/rtt-fix-20261005/full")); p.add_argument("--ui-rate", type=float, default=1000)
    p.add_argument("--cfg", help="test a board configuration through an owned wrapper with GDB/telnet disabled")
    p.add_argument("--tcl-port", type=int, default=16666); p.add_argument("--pause-ms", type=float, default=0)
    p.add_argument("--cmsis-backend", choices=["auto", "usb_bulk", "hid"], default="auto")
    p.add_argument("--dap-quirk", action="store_true", help="OpenOCD CMSIS-DAP quirk mode: one pending SWD packet")
    p.add_argument("--attach-only", action="store_true", help="use an existing OpenOCD; never shut it down")
    p.add_argument("--watch", action="store_true"); p.add_argument("--flash", action="store_true")
    run(p.parse_args())
