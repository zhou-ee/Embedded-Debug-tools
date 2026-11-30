"""RTT scope end-to-end capture through the production sidecar and OpenOCD.
Owns only its Agent/server; cleanup sends socket EOF and waits, never kills USB.
Single run: python scripts/rtt_scope_retest.py --seconds 60 --output tmp/rtt-baseline
Matrix: pass --symbols with eight scalar ELF expressions in a fixed order,
        then --channel-counts 3 8 --rates 1000 500 200 100.
Each matrix run uses the first N expressions. The matrix writes comparison.csv.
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
import struct
import subprocess
import sys
import threading
import psutil
import time

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_ELF = Path(r"E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf")
OPENOCD = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"
DEFAULT_SYMBOLS = ["sin_1hz", "sin_5hz", "sin_20hz"]
RTT_RATES = (1000, 500, 200, 100)
COUNTERS = ("edt_scope_dropped_frames", "edt_log_dropped_frames", "edt_rtt_init_status")
PERF_COUNTERS = ("edtSamplesLost", "edtFramesLost", "edtScopeBadFrames", "edtScopeSlowDrains")

COMPARISON_COLUMNS = (
    "channels", "channel_bytes", "ui_rate_hz", "confirmed_rate_hz", "confirmed_rate_end_hz", "host_hz", "timeline_hz",
    "p95_delivery_gap_ms", "max_delivery_gap_ms", "max_sample_gap_ms",
    "edtSamplesLost_delta", "edtFramesLost_delta", "edtScopeBadFrames_delta",
    "edtScopeSlowDrains_delta", "target_scope_drops_delta", "transport_seq_lost",
    "backwards_transport_seq", "intervals_us", "missing_values", "nonfinite_values", "n",
    "capture_completed", "error", "output",
)

class Client:
    def __init__(self, agent, output):
        self.proc = self.sock = self.worker = self.all_file = None
        self.err_file = (output / "agent.log").open("w", encoding="utf-8")
        try:
            self.proc = subprocess.Popen([str(agent), "--port", "0"], stdout=subprocess.PIPE, stderr=self.err_file,
                text=True, creationflags=subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0)
            ready = self.proc.stdout.readline().strip()
            if not ready.startswith("CLION_AGENT_READY"):
                raise RuntimeError(f"Agent not ready: {ready}")
            fields = dict(kv.split("=", 1) for kv in ready.split()[1:])
            self.sock = socket.create_connection(("127.0.0.1", int(fields["port"])), timeout=5)
            self.sock.settimeout(None)
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.lock = threading.Lock()
            self.pending = {}
            self.next_id = 0
            self.events = queue.Queue()
            self.all_file = (output / "events.jsonl").open("w", encoding="utf-8")
            self.worker = threading.Thread(target=self._reader, daemon=True)
            self.worker.start()
            self.call("hello", {"token": fields["token"]})
        except BaseException:
            # No connect RPC has been sent, so a fresh Agent owns no target.
            if self.proc is not None and self.proc.poll() is None:
                self.proc.terminate()
            self.close()
            raise
    def _reader(self):
        try:
            with self.sock.makefile("r", encoding="utf-8") as reader:
                for line in reader:
                    arrival = time.perf_counter()
                    message = json.loads(line)
                    if "id" in message:
                        with self.lock: target = self.pending.get(message["id"])
                        if target: target.put(message)
                    else:
                        self.all_file.write(f'{{"arrival":{arrival},"message":{line.rstrip()}}}\n')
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
        if self.sock is not None:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            self.sock.close()
        try:
            return self.proc.wait(timeout=12) if self.proc is not None else None
        finally:
            if self.worker is not None:
                self.worker.join(timeout=2)
            if self.proc is not None:
                self.proc.stdout.close()
            if self.all_file is not None:
                self.all_file.close()
            self.err_file.close()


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


def resolve_channels(client, symbols):
    channels = []
    addresses = set()
    for name in symbols:
        node = client.call("elf_resolve", {"expr": name})
        if not node:
            raise ValueError(f"ELF symbol not found: {name}")
        addr, size, encoding = node["address"], node["size"], node["encoding"]
        is_scalar = (encoding == "float" and size in (4, 8)) or (
            encoding in ("unsigned", "signed", "bool", "pointer") and size in (1, 2, 4, 8)
        )
        if not addr or not is_scalar:
            raise ValueError(f"{name} is not an addressable RTT scalar: {encoding}, {size} bytes")
        if addr in addresses:
            raise ValueError(f"{name} shares an address with another selected channel: {addr:#x}")
        addresses.add(addr)
        channels.append({"name": name, "addr": addr, "size": size, "encoding": encoding})
    return channels


def decode_value(raw, channel):
    data = decode(raw)
    size = channel["size"]
    if len(data) != size:
        return None
    if channel["encoding"] == "float":
        return struct.unpack("<f" if size == 4 else "<d", data)[0]
    return int.from_bytes(data, "little", signed=channel["encoding"] == "signed")


def wait_for_scope_config(client, channels, rate, generation):
    deadline = time.perf_counter() + 12
    expected_layout = {(c["addr"], c["size"]) for c in channels}
    perf = None
    while time.perf_counter() < deadline:
        perf = client.call("scope_perf", timeout=3)
        # Older Agents report edtRateHz once CONFIG is received.
        confirmed = perf.get("edtConfirmedRateHz")
        if "edtConfirmedRateHz" not in perf and not perf.get("edtControlPending"):
            confirmed = perf.get("edtRateHz")
        reported_addresses = perf.get("edtChannelAddresses")
        reported_sizes = perf.get("edtChannelSizes")
        layout_matches = (reported_addresses is None or set(reported_addresses) == {a for a, _ in expected_layout})
        if reported_addresses is not None and reported_sizes is not None:
            layout_matches = set(zip(reported_addresses, reported_sizes)) == expected_layout
        if (confirmed == rate and perf.get("edtChannelCount") == len(channels)
                and perf.get("scopeBindingGeneration", generation) == generation
                and not perf.get("edtUnmappedTargets") and layout_matches):
            return confirmed
        time.sleep(0.2)
    raise TimeoutError(f"RTT CONFIG did not confirm {len(channels)} channels at {rate} Hz: {perf}")


def counter_delta(before, after, name):
    first, last = before.get(name), after.get(name)
    return last - first if first is not None and last is not None and last >= first else None


def capture_metrics(rows, batches, seconds, rate, perf_before, perf_after, target_before, target_after):
    gaps = [(b[0] - a[0]) * 1000 for a, b in zip(rows, rows[1:])]
    delivery = sorted((b["arrival"] - a["arrival"]) * 1000 for a, b in zip(batches, batches[1:]))
    seq_gaps = [b["seq0"] - (a["seq0"] + a["count"]) for a, b in zip(batches, batches[1:])]
    span = rows[-1][0] - rows[0][0] if len(rows) > 1 else 0
    period = 1000 / rate
    metrics = {
        "n": len(rows), "wall_seconds": seconds, "host_hz": len(rows) / seconds,
        "timeline_hz": (len(rows) - 1) / span if span > 0 else None,
        "max_sample_gap_ms": max(gaps, default=None),
        "gaps_over_2_periods": sum(g > 2 * period + 0.001 for g in gaps),
        "ui_gaps_over_3_periods": sum(g > 3 * period + 0.001 for g in gaps),
        "gap_histogram_ms": {str(n): sum(abs(g - n) < 0.01 for g in gaps) for n in range(1, 6)},
        "p95_delivery_gap_ms": delivery[math.ceil(0.95 * len(delivery)) - 1] if delivery else None,
        "max_delivery_gap_ms": delivery[-1] if delivery else None,
        "transport_seq_lost": sum(max(0, n) for n in seq_gaps),
        "backwards_transport_seq": sum(n < 0 for n in seq_gaps),
        "missing_values": sum(value is None for row in rows for value in row[2:]),
        "nonfinite_values": sum(isinstance(value, float) and not math.isfinite(value)
                                for row in rows for value in row[2:]),
        "intervals_us": sorted({b["intervalUs"] for b in batches}),
        "target_scope_drops_delta": counter_delta(target_before, target_after, "edt_scope_dropped_frames"),
        "max_value_steps": [max((abs(b[j] - a[j]) for a, b in zip(rows, rows[1:])
                                 if a[j] is not None and b[j] is not None
                                 and math.isfinite(a[j]) and math.isfinite(b[j])), default=0)
                            for j in range(2, len(rows[0]))] if rows else [],
    }
    metrics.update({f"{key}_delta": counter_delta(perf_before, perf_after, key) for key in PERF_COUNTERS})
    return metrics


def write_samples(path, symbols, rows):
    with path.open("w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["t", "arrival", *symbols])
        writer.writerows(rows)


def run(args, output, rate, symbols, flash):
    output.mkdir(parents=True, exist_ok=True)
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
    result = {"elf": str(Path(args.elf).resolve()), "seconds": args.seconds, "source": "RTT", "channels": len(symbols),
        "symbols": symbols, "ui_rate_hz": rate, "agent_pid": client.proc.pid, "cmsis_backend": args.cmsis_backend,
        "dap_quirk": args.dap_quirk, "attach_only": args.attach_only, "capture_completed": False,
        "board_cfg": str(board_cfg) if board_cfg else None}
    try:
        started = time.perf_counter()
        client.call("connect", {"backend": "openocd", "openocdPath": args.openocd, "cfgFile": str(cfg),
            "tclPort": args.tcl_port, "attachOnly": args.attach_only, "speedHz": 4000000, "target": args.target})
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
        channels = resolve_channels(client, symbols)
        counter_addrs = {}
        for name in COUNTERS:
            node = client.call("elf_resolve", {"expr": name})
            if node and node["address"] and node["size"] == 4:
                counter_addrs[name] = node["address"]

        def counters():
            return {name: int.from_bytes(decode(client.call("read_mem", {"addr": addr, "size": 4})), "little")
                for name, addr in counter_addrs.items()}

        result["addresses"] = [channel["addr"] for channel in channels]
        result["channel_layout"] = channels
        result["channel_bytes"] = sum(channel["size"] for channel in channels)
        if flash:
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
        selected = client.call("set_scope_source", {"kind": "rtt", "freq": rate})
        if not (selected or {}).get("rateApplied"):
            client.call("set_scope_freq", {"freq": rate})
        generation = 1
        client.call("set_scope_targets", {"generation": generation,
            "targets": [{"addr": c["addr"], "size": c["size"]} for c in channels]})
        if args.watch:
            watch = resolve_channels(client, [args.watch_symbol])[0]
            client.call("set_watch_targets", {"targets": [{"id": "tick", "addr": watch["addr"],
                "size": watch["size"], "autoRefresh": True}]})
        confirmed = wait_for_scope_config(client, channels, rate, generation)
        result["confirmed_rate_hz"] = confirmed
        result["target_before"] = counters()
        result["quirk_active"] = tcl(args.tcl_port, "cmsis-dap quirk")
        perf_before = client.call("scope_perf")
        result["perf_before"] = perf_before
        client.drain()
        start = time.perf_counter(); next_report = start + 10
        end = start + args.seconds
        channel_keys = [f"0x{c['addr']:08x}" for c in channels]

        def collect():
            for arrival, message in client.drain():
                if not start <= arrival < end:
                    continue
                data = message.get("data", {})
                if data.get("kind") == "scopeData" and data.get("scopeGeneration", generation) == generation:
                    batch = {"arrival": arrival, "seq0": data["seq0"], "intervalUs": data["intervalUs"], "count": len(data["samples"])}
                    batches.append(batch)
                    for sample in data["samples"]:
                        fields = sample.get("values", {})
                        values = [decode_value(fields.get(key, []), c) for key, c in zip(channel_keys, channels)]
                        rows.append([sample["t"], arrival, *values])
                elif data.get("kind") == "log": logs.append(data.get("message", ""))
                elif data.get("kind") in ("error", "disconnected"): raise RuntimeError(data)

        while time.perf_counter() < end:
            if args.pause_ms and pause is None and time.perf_counter() - start >= 2:
                pause = suspend_owned_sidecar(client.proc, args.pause_ms / 1000)
                print(f"HOST PAUSED {pause}", flush=True)
            collect()
            if time.perf_counter() >= next_report:
                print(f"CAPTURE {time.perf_counter()-start:.1f}s samples={len(rows)}", flush=True); next_report += 10
            time.sleep(0.01)
        perf_after = client.call("scope_perf"); result["perf_after"] = perf_after
        result["confirmed_rate_end_hz"] = perf_after.get("edtConfirmedRateHz", perf_after.get("edtRateHz"))
        collect()
        result["target_after"] = counters()
        client.call("set_scope_targets", {"targets": []})
        client.call("scope_perf")  # FIFO barrier: the engine has processed stop.
        result["quirk_stopped"] = tcl(args.tcl_port, "cmsis-dap quirk")
        result.update(capture_metrics(rows, batches, args.seconds, confirmed, perf_before, perf_after,
            result["target_before"], result["target_after"]))
        result.update({"logs": logs, "pause": pause})
        write_samples(output / "samples.csv", symbols, rows)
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
        try:
            result["agent_exit"] = client.close()
        except Exception as error:
            result["capture_completed"] = False
            result["cleanup_error"] = str(error)
            raise
        finally:
            write_samples(output / "partial-samples.csv", symbols, rows)
            result["owned_processes_remaining"] = [p.pid for p in locals().get("owned", []) if p.is_running()]
            result["partial_sample_count"] = len(rows)
            result["port_closed"] = False
            try:
                with socket.create_connection(("127.0.0.1", args.tcl_port), timeout=0.5):
                    pass
            except OSError:
                result["port_closed"] = True
            (output / "summary.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
            print(f"CLEANUP Agent exit={result.get('agent_exit')} Tcl closed={result['port_closed']}", flush=True)
    return result

def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--agent", default=str(ROOT / "agent/target/release/embedded-clion-agent.exe"))
    p.add_argument("--openocd", default=OPENOCD)
    p.add_argument("--target", default="STM32G431CBTx")
    p.add_argument("--elf", default=str(DEFAULT_ELF)); p.add_argument("--seconds", type=float, default=60)
    p.add_argument("--output", default=str(ROOT / "tmp/rtt-fix-20261005/full"))
    rates = p.add_mutually_exclusive_group()
    rates.add_argument("--ui-rate", type=int, choices=RTT_RATES, default=1000)
    rates.add_argument("--rates", type=int, choices=RTT_RATES, nargs="+")
    p.add_argument("--symbols", nargs="+", default=DEFAULT_SYMBOLS, metavar="EXPR",
        help="ordered scalar ELF expressions; each run selects the first N")
    p.add_argument("--channel-counts", type=int, nargs="+", metavar="N", help="one or more channel counts (1-8)")
    p.add_argument("--cfg", help="test a board configuration through an owned wrapper with GDB/telnet disabled")
    p.add_argument("--tcl-port", type=int, default=16666); p.add_argument("--pause-ms", type=float, default=0)
    p.add_argument("--cmsis-backend", choices=["auto", "usb_bulk", "hid"], default="auto")
    p.add_argument("--dap-quirk", action="store_true", help="OpenOCD CMSIS-DAP quirk mode: one pending SWD packet")
    p.add_argument("--attach-only", action="store_true", help="use an existing OpenOCD; never shut it down")
    p.add_argument("--watch", action="store_true")
    p.add_argument("--watch-symbol", default="new_test")
    p.add_argument("--flash", action="store_true", help="flash the STM32G4 test image on the first run")
    args = p.parse_args()
    counts = list(dict.fromkeys(args.channel_counts or [len(args.symbols)]))
    if any(not 1 <= count <= min(8, len(args.symbols)) for count in counts):
        p.error("each channel count requires between 1 and 8 supplied --symbols")
    if len(set(args.symbols)) != len(args.symbols):
        p.error("--symbols must be distinct")
    if not math.isfinite(args.seconds) or args.seconds <= 0:
        p.error("--seconds must be positive and finite")
    if not math.isfinite(args.pause_ms) or args.pause_ms < 0:
        p.error("--pause-ms must be non-negative and finite")
    cases = [(rate, count) for rate in dict.fromkeys(args.rates or [args.ui_rate]) for count in counts]
    base = Path(args.output).resolve()
    if len(cases) == 1:
        rate, count = cases[0]
        run(args, base, rate, args.symbols[:count], args.flash)
        return 0

    comparison = []
    try:
        for index, (rate, count) in enumerate(cases):
            output = base / f"{count}ch-{rate}hz"
            print(f"RUN {count} channels @ {rate} Hz", flush=True)
            try:
                result = run(args, output, rate, args.symbols[:count], args.flash and index == 0)
            except Exception as error:
                comparison.append({"channels": count, "ui_rate_hz": rate, "capture_completed": False,
                    "error": str(error), "output": str(output)})
                # If shutdown did not finish, leave the next run to the operator.
                if isinstance(error, subprocess.TimeoutExpired) or (args.flash and index == 0):
                    raise
                print(f"RUN FAILED: {error}", file=sys.stderr, flush=True)
            else:
                comparison.append(dict(result, output=str(output)))
    finally:
        with (base / "comparison.csv").open("w", newline="", encoding="utf-8") as file:
            writer = csv.DictWriter(file, COMPARISON_COLUMNS, extrasaction="ignore")
            writer.writeheader()
            writer.writerows(comparison)
    return int(any(not row["capture_completed"] for row in comparison))


if __name__ == "__main__":
    sys.exit(main())
