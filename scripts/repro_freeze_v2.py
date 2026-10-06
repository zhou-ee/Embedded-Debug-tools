"""真机复现 v2：调试并发下的 RTT 示波稳定性。

模拟用户实测环境：GDB（第二个 Tcl 连接）以断点节奏 halt/读/resume，
同时 agent 的 RTT 示波 + watch 持续轮询同一 OpenOCD。观察：
  1. 是否出现 Tcl 超时 → ConnectionLost → Disconnected（用户症状）
  2. 断连后按插件监督流程（等 2s 重发 connect）能否恢复示波
  3. 全程 agent 是否退出/卡死
"""
import argparse
import json
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from rtt_scope_retest import Client, DEFAULT_ELF, OPENOCD, ROOT, tcl  # noqa: E402

AGENT = ROOT / "agent/target/release/embedded-clion-agent.exe"


def gdb_emulator(port: int, stop: threading.Event, stats: dict) -> None:
    """第二个 Tcl 连接，模拟 GDB 断点节奏：halt → 读寄存器/内存 → resume。"""
    while not stop.is_set():
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=5)
            sock.settimeout(5)
            while not stop.is_set():
                t0 = time.perf_counter()
                sock.sendall(b"halt 2000\x1a")
                r = bytearray()
                while not r.endswith(b"\x1a"):
                    d = sock.recv(4096)
                    if not d: raise OSError("closed")
                    r.extend(d)
                stats["halts"] += 1
                sock.sendall(b"reg pc\x1a")
                r = bytearray()
                while not r.endswith(b"\x1a"):
                    d = sock.recv(4096)
                    if not d: raise OSError("closed")
                    r.extend(d)
                sock.sendall(b"read_memory 0x20000000 32 4\x1a")
                r = bytearray()
                while not r.endswith(b"\x1a"):
                    d = sock.recv(4096)
                    if not d: raise OSError("closed")
                    r.extend(d)
                stats["reads"] += 1
                sock.sendall(b"resume\x1a")
                r = bytearray()
                while not r.endswith(b"\x1a"):
                    d = sock.recv(4096)
                    if not d: raise OSError("closed")
                    r.extend(d)
                stats["resumes"] += 1
                stats["last_cycle_ms"] = int((time.perf_counter() - t0) * 1000)
                stop.wait(0.4)
        except (OSError, socket.timeout) as e:
            stats["errors"] += 1
            stats["last_error"] = f"{type(e).__name__}: {e}"
            stop.wait(0.5)
    try: sock.close()
    except Exception: pass


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cmsis-backend", choices=["usb_bulk", "hid"], default="hid")
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--output", default=str(ROOT / "tmp/repro-freeze-v2"))
    args = parser.parse_args()
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=True)

    cfg = output / "openocd.cfg"
    cfg.write_text("gdb_port disabled\ntelnet_port disabled\nadapter driver cmsis-dap\n"
        f"cmsis-dap backend {args.cmsis_backend}\ntransport select swd\nsource [find target/stm32g4x.cfg]\n")
    with socket.socket() as lease:
        lease.bind(("127.0.0.1", 0)); port = lease.getsockname()[1]
    token = f"repro_freeze_v2_{time.time_ns():x}"
    log = (output / "openocd.log").open("wb")
    proc = subprocess.Popen([OPENOCD, "-c", f"set edt_owner_token {token}", "-f", str(cfg),
        "-c", f"tcl_port {port}"], stdout=log, stderr=log, creationflags=0x08000000)
    client = None
    report = {"disconnections": 0, "reconnects_ok": 0, "reconnects_failed": 0}
    try:
        deadline = time.monotonic() + 15
        while True:
            if proc.poll() is not None:
                raise RuntimeError(f"test OpenOCD startup failed: {proc.returncode}")
            try:
                if tcl(port, "set edt_owner_token", timeout=1) != token:
                    raise RuntimeError("foreign server on test port")
                tcl(port, "poll", timeout=10); break
            except OSError:
                if time.monotonic() > deadline: raise
                time.sleep(0.1)
        print(f"[setup] OpenOCD pid={proc.pid} tcl={port} backend={args.cmsis_backend}", flush=True)

        directory = output / "session"; directory.mkdir(exist_ok=True)
        client = Client(AGENT, directory)
        client.call("connect", {"backend": "openocd", "tclPort": port, "attachOnly": True, "speedHz": 4000000})
        dl = time.monotonic() + 15
        while True:
            _, ev = client.events.get(timeout=max(0.1, dl - time.monotonic()))
            if ev.get("data", {}).get("kind") == "connected": break
            if ev.get("data", {}).get("kind") == "error": raise RuntimeError(ev)
        client.call("elf_load", {"path": str(DEFAULT_ELF)})
        names = ["sin_1hz", "sin_5hz", "sin_20hz"]
        addrs = [client.call("elf_resolve", {"expr": n})["address"] for n in names]
        targets = [{"addr": a, "size": 4} for a in addrs]
        client.call("set_scope_source", {"kind": "rtt"})
        client.call("set_scope_targets", {"targets": targets})
        client.call("set_watch_targets", {"targets": [
            {"addr": addrs[0], "size": 4, "id": names[0], "autoRefresh": True}]})

        stats = {"halts": 0, "reads": 0, "resumes": 0, "errors": 0, "last_cycle_ms": 0, "last_error": ""}
        stop = threading.Event()
        gdb = threading.Thread(target=gdb_emulator, args=(port, stop, stats), daemon=True)
        gdb.start()
        print(f"[run] RTT streaming + GDB emulator for {args.seconds}s ...", flush=True)

        t0 = time.monotonic()
        was_connected = True
        reconnect_at = 0.0
        while time.monotonic() - t0 < args.seconds:
            for _, ev in client.drain():
                kind = ev.get("data", {}).get("kind")
                if kind == "disconnected":
                    report["disconnections"] += 1
                    reason = ev.get("data", {}).get("reason", "")[:120]
                    print(f"[!!] Disconnected @+{time.monotonic()-t0:.1f}s: {reason}", flush=True)
                    was_connected = False
                    reconnect_at = time.monotonic() + 2  # 插件监督：2s 后重连
                elif kind == "connected" and not was_connected:
                    report["reconnects_ok"] += 1
                    was_connected = True
                    print(f"[ok] recovered @+{time.monotonic()-t0:.1f}s", flush=True)
            if not was_connected and reconnect_at and time.monotonic() >= reconnect_at:
                # 插件监督重连：connectEngine = 同 agent 重新 connect
                try:
                    client.call("connect", {"backend": "openocd", "tclPort": port,
                        "attachOnly": True, "speedHz": 4000000}, timeout=15)
                    client.call("set_scope_source", {"kind": "rtt"})
                    client.call("set_scope_targets", {"targets": targets})
                    reconnect_at = 0.0
                    print("[re] connect re-issued", flush=True)
                except Exception as e:
                    report["reconnects_failed"] += 1
                    print(f"[re] connect failed: {str(e)[:120]}", flush=True)
                    reconnect_at = time.monotonic() + 4
            time.sleep(0.1)
        stop.set(); gdb.join(timeout=3)
        report["gdb_stats"] = stats
        try:
            client.call("scope_perf", timeout=3)
            report["final_engine_alive"] = True
        except Exception as e:
            report["final_engine_alive"] = f"FAIL: {e}"
        print(f"[end] gdb_stats={stats} final_alive={report['final_engine_alive']}", flush=True)
    finally:
        if client is not None:
            t0 = time.monotonic()
            try:
                code = client.close()
                print(f"[exit] agent code={code} in {time.monotonic()-t0:.2f}s", flush=True)
            except subprocess.TimeoutExpired:
                print("[exit] agent did NOT exit within 12s — 卡死", flush=True)
        if proc.poll() is None:
            tcl(port, "shutdown", timeout=5)
            proc.wait(timeout=8)
        log.close()
    (output / "summary.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
