"""Real-hardware shared-server lifecycle test. Owns one test OpenOCD only.
Checks three RTT sessions, source switches, quirk restoration and live server.
Never terminates the hardware process; final shutdown verifies our Tcl token.
"""
import argparse
import json
from pathlib import Path
import socket
import subprocess
import time
from rtt_scope_retest import Client, DEFAULT_ELF, OPENOCD, ROOT, tcl


def run(args):
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=True)
    cfg = output / "openocd.cfg"
    cfg.write_text("gdb_port disabled\ntelnet_port disabled\nadapter driver cmsis-dap\n"
        f"cmsis-dap backend {args.cmsis_backend}\ntransport select swd\nsource [find target/stm32g4x.cfg]\n")
    with socket.socket() as lease:
        lease.bind(("127.0.0.1", 0)); port = lease.getsockname()[1]
    token = f"shared_test_{time.time_ns():x}"
    log = (output / "openocd.log").open("wb")
    proc = subprocess.Popen([OPENOCD, "-c", f"set edt_owner_token {token}", "-f", str(cfg),
        "-c", f"tcl_port {port}"], stdout=log, stderr=log, creationflags=0x08000000)
    cases = []; client = None
    try:
        deadline = time.monotonic() + 15
        while True:
            if proc.poll() is not None: raise RuntimeError(f"owned test OpenOCD startup failed: {proc.returncode}")
            try:
                if tcl(port, "set edt_owner_token", timeout=1) != token: raise RuntimeError("foreign server on test port")
                tcl(port, "poll", timeout=10); break
            except OSError:
                if time.monotonic() > deadline: raise
                time.sleep(0.1)
        assert tcl(port, "cmsis-dap quirk") == "disabled"
        for index in range(3):
            directory = output / f"session{index+1}"; directory.mkdir(exist_ok=True)
            client = Client(ROOT / "agent/target/release/embedded-clion-agent.exe", directory)
            client.call("connect", {"backend": "openocd", "tclPort": port, "attachOnly": True, "speedHz": 4000000})
            deadline = time.monotonic() + 15
            while True:
                _, event = client.events.get(timeout=max(0.1, deadline-time.monotonic()))
                kind = event.get("data", {}).get("kind")
                if kind == "connected": break
                if kind == "error": raise RuntimeError(event)
            client.call("elf_load", {"path": str(DEFAULT_ELF)})
            addrs = [client.call("elf_resolve", {"expr": name})["address"] for name in ["sin_1hz", "sin_5hz", "sin_20hz"]]
            targets = [{"addr": addr, "size": 4} for addr in addrs]
            client.call("set_scope_source", {"kind": "rtt"})
            client.call("set_scope_targets", {"targets": targets})
            time.sleep(1.2)
            assert tcl(port, "cmsis-dap quirk") == "enabled"
            client.call("set_scope_targets", {"targets": []}); client.call("scope_perf")
            assert tcl(port, "cmsis-dap quirk") == "disabled", "stop must restore the debugger setting"
            client.call("set_scope_source", {"kind": "swd"}); client.call("scope_perf")
            assert tcl(port, "cmsis-dap quirk") == "disabled"
            client.call("set_scope_source", {"kind": "rtt"}); client.call("set_scope_targets", {"targets": targets})
            time.sleep(0.3)
            assert tcl(port, "cmsis-dap quirk") == "enabled"
            code = client.close(); client = None
            assert code == 0 and proc.poll() is None
            assert tcl(port, "cmsis-dap quirk") == "disabled", "shared disconnect must restore quirk and preserve server"
            assert tcl(port, "[target current] curstate") == "running"
            case = {"session": index+1, "agent_exit": code, "shared_server_alive": True, "quirk_restored": True}
            cases.append(case); print(json.dumps(case), flush=True)
    finally:
        if client is not None: client.close()
        if proc.poll() is None:
            # Marker and shutdown are in one Tcl transaction, on our test port.
            tcl(port, f"if {{[set edt_owner_token] eq \"{token}\"}} {{shutdown}}", timeout=10)
            proc.wait(timeout=10)
        log.close()
        (output / "summary.json").write_text(json.dumps({"cmsis_backend": args.cmsis_backend,
            "cases": cases, "openocd_exit": proc.returncode}, indent=2))
    assert proc.returncode == 0 and len(cases) == 3


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--cmsis-backend", choices=["auto", "usb_bulk", "hid"], default="usb_bulk")
    parser.add_argument("--output", default=str(ROOT / "tmp/rtt-fix-20261005/shared-cycles"))
    run(parser.parse_args())
