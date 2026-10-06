"""真机复现：调试态卡死（示波器断连、退出不释放）。

场景对准用户报告：
  A. 调试 halt 3s → resume（断点/暂停期间 RTT 轮询继续）
  B. 共享服务器被强杀（模拟 CLion 调试停止杀掉 OpenOCD）后：
     - 引擎是否发 Disconnected
     - scope_perf 是否还能响应（引擎活着吗）
     - agent CPU/线程采样（是否进入旋转）
     - client.close() 后 agent 是否在 12s 内退出（"退出不释放"）
  C. 服务器死亡后同端口起新服务器（模拟调试重启）——agent 能否恢复

全程只用本脚本自己拉起的测试 OpenOCD；不用时以 Tcl shutdown 优雅收尾。
"""
import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from rtt_scope_retest import Client, DEFAULT_ELF, OPENOCD, ROOT, tcl  # noqa: E402

AGENT = ROOT / "agent/target/release/embedded-clion-agent.exe"


def agent_stats(pid: int) -> dict:
    out = subprocess.run(
        ["powershell", "-NoProfile", "-Command",
         f"$p=Get-Process -Id {pid}; $c1=$p.TotalProcessorTime.TotalMilliseconds;"
         "Start-Sleep -Milliseconds 1500; $p.Refresh();"
         "$c2=$p.TotalProcessorTime.TotalMilliseconds;"
         f"Write-Output (\$(\$c2-\$c1).ToString('0') + ' ' + \$p.Threads.Count)"],
        capture_output=True, text=True).stdout.strip()
    cpu, threads = (out.split() + ["?", "?"])[:2]
    return {"cpu_ms_per_1_5s": int(cpu) if cpu.isdigit() else -1, "threads": int(threads) if threads.isdigit() else -1}


def temp_openocd_logs() -> set:
    d = Path(os.environ["TEMP"]) / "embedded-debug-tools"
    return {p.name for p in d.glob("openocd-*.log")} if d.exists() else set()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cmsis-backend", choices=["usb_bulk", "hid"], default="hid")
    parser.add_argument("--output", default=str(ROOT / "tmp/repro-freeze"))
    args = parser.parse_args()
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=True)
    report = {}

    cfg = output / "openocd.cfg"
    cfg.write_text("gdb_port disabled\ntelnet_port disabled\nadapter driver cmsis-dap\n"
        f"cmsis-dap backend {args.cmsis_backend}\ntransport select swd\nsource [find target/stm32g4x.cfg]\n")
    with __import__("socket").socket() as lease:
        lease.bind(("127.0.0.1", 0)); port = lease.getsockname()[1]
    token = f"repro_freeze_{time.time_ns():x}"
    log = (output / "openocd.log").open("wb")
    proc = subprocess.Popen([OPENOCD, "-c", f"set edt_owner_token {token}", "-f", str(cfg),
        "-c", f"tcl_port {port}"], stdout=log, stderr=log, creationflags=0x08000000)
    known_logs = temp_openocd_logs()
    client = None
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
        print(f"[setup] test OpenOCD pid={proc.pid} tcl={port} backend={args.cmsis_backend}", flush=True)

        directory = output / "session"; directory.mkdir(exist_ok=True)
        client = Client(AGENT, directory)
        pid = client.proc.pid
        report["agent_pid"] = pid
        client.call("connect", {"backend": "openocd", "tclPort": port, "attachOnly": True, "speedHz": 4000000})
        dl = time.monotonic() + 15
        while True:
            _, ev = client.events.get(timeout=max(0.1, dl - time.monotonic()))
            kind = ev.get("data", {}).get("kind")
            if kind == "connected": break
            if kind == "error": raise RuntimeError(ev)
        client.call("elf_load", {"path": str(DEFAULT_ELF)})
        names = ["sin_1hz", "sin_5hz", "sin_20hz"]
        addrs = [client.call("elf_resolve", {"expr": n})["address"] for n in names]
        targets = [{"addr": a, "size": 4} for a in addrs]
        client.call("set_scope_source", {"kind": "rtt"})
        client.call("set_scope_targets", {"targets": targets})
        client.call("set_watch_targets", {"targets": [{"addr": addrs[0], "size": 4, "id": names[0], "autoRefresh": True}]})
        print("[run] RTT streaming 5s ...", flush=True)
        time.sleep(5)

        # ---- 场景 A：调试 halt 3s → resume ----
        print("[A] target halt 3s (debug breakpoint simulation)", flush=True)
        tcl(port, "halt", timeout=10)
        time.sleep(3)
        stats_halt = agent_stats(pid)
        tcl(port, "resume", timeout=10)
        print(f"[A] during-halt agent: {stats_halt}", flush=True)
        time.sleep(2)

        # ---- 场景 B：强杀共享服务器（模拟 CLion 调试停止）----
        report["before_kill"] = agent_stats(pid)
        print(f"[B] killing test OpenOCD pid={proc.pid} (debug-stop simulation)", flush=True)
        proc.kill(); proc.wait(timeout=10)
        t0 = time.monotonic()
        events_seen = []
        perf_ok = None
        while time.monotonic() - t0 < 10:
            for _, ev in client.drain():
                kind = ev.get("data", {}).get("kind")
                text = json.dumps(ev.get("data", {}), ensure_ascii=False)[:160]
                if kind in ("disconnected", "error", "state"):
                    events_seen.append(text)
            if perf_ok is None and time.monotonic() - t0 > 3:
                try:
                    client.call("scope_perf", timeout=3)
                    perf_ok = True
                except Exception as e:
                    perf_ok = f"FAIL: {e}"
            time.sleep(0.2)
        report["after_kill_events"] = events_seen[:8]
        report["after_kill_perf"] = perf_ok
        report["after_kill_stats"] = agent_stats(pid)
        new_logs = temp_openocd_logs() - known_logs
        report["owned_openocd_spawned_after_kill"] = sorted(new_logs)
        print(f"[B] events={events_seen[:8]}", flush=True)
        print(f"[B] scope_perf after kill: {perf_ok}", flush=True)
        print(f"[B] agent after kill: {report['after_kill_stats']}", flush=True)
        print(f"[B] owned OpenOCD spawned: {sorted(new_logs)}", flush=True)

        # ---- 场景 C：同端口起新服务器（调试重启）----
        proc2 = subprocess.Popen([OPENOCD, "-c", f"set edt_owner_token {token}2", "-f", str(cfg),
            "-c", f"tcl_port {port}"], stdout=log, stderr=log, creationflags=0x08000000)
        deadline = time.monotonic() + 15
        up = False
        while time.monotonic() < deadline:
            if proc2.poll() is not None: break
            try:
                if tcl(port, "set edt_owner_token", timeout=1) == token + "2":
                    tcl(port, "poll", timeout=10); up = True; break
            except OSError:
                time.sleep(0.1)
        report["new_server_up"] = up
        time.sleep(2)
        try:
            client.call("scope_perf", timeout=3)
            report["recovered_after_new_server"] = "scope_perf ok"
        except Exception as e:
            report["recovered_after_new_server"] = f"FAIL: {e}"
        report["after_new_server_stats"] = agent_stats(pid)
        print(f"[C] new server up={up}, recover={report['recovered_after_new_server']}", flush=True)

        # ---- 退出：client.close 后 agent 是否释放 ----
        t0 = time.monotonic()
        try:
            code = client.close()
            report["agent_exit"] = {"code": code, "seconds": round(time.monotonic() - t0, 2)}
        except subprocess.TimeoutExpired:
            report["agent_exit"] = {"code": "TIMEOUT(>12s) — 卡死复现", "seconds": round(time.monotonic() - t0, 2)}
            report["agent_after_exit_timeout"] = agent_stats(pid)
        client = None
        print(f"[exit] {report['agent_exit']}", flush=True)
    finally:
        if client is not None:
            try: client.close()
            except Exception: pass
        for p in (proc, proc2 if "proc2" in dir() else None):
            if p and p.poll() is None:
                try:
                    tcl(port, f"if {{[set edt_owner_token] ne \"\"}} {{shutdown}}", timeout=5)
                    p.wait(timeout=8)
                except Exception:
                    print("[cleanup] WARNING: graceful shutdown failed", flush=True)
        log.close()
    (output / "summary.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
