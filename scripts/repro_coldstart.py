"""真机复现：冷启动调试的采样质量。

流程对准用户实测：OpenOCD 起来 → agent attachOnly 接入 → RTT 示波开始
→ t=10s 发 reset run（模拟烧录后复位/调试重启）→ 持续观测 60s：
  - 每秒交付样本数（ScopeData 事件）
  - 每秒缺样增量（samplesLost 差分）
  - poller 重建 / 断连 / 慢排空事件
  - reset 前后各 20s 的稳定性对比
"""
import argparse
import json
import socket
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from rtt_scope_retest import Client, DEFAULT_ELF, OPENOCD, ROOT, tcl  # noqa: E402

AGENT = ROOT / "agent/target/release/embedded-clion-agent.exe"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cmsis-backend", choices=["usb_bulk", "hid"], default="hid")
    parser.add_argument("--output", default=str(ROOT / "tmp/repro-coldstart"))
    args = parser.parse_args()
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=True)

    cfg = output / "openocd.cfg"
    cfg.write_text("gdb_port disabled\ntelnet_port disabled\nadapter driver cmsis-dap\n"
        f"cmsis-dap backend {args.cmsis_backend}\ntransport select swd\nsource [find target/stm32g4x.cfg]\n")
    with socket.socket() as lease:
        lease.bind(("127.0.0.1", 0)); port = lease.getsockname()[1]
    token = f"coldstart_{time.time_ns():x}"
    log = (output / "openocd.log").open("wb")
    proc = subprocess.Popen([OPENOCD, "-c", f"set edt_owner_token {token}", "-f", str(cfg),
        "-c", f"tcl_port {port}"], stdout=log, stderr=log, creationflags=0x08000000)
    client = None
    try:
        deadline = time.monotonic() + 15
        while True:
            if proc.poll() is not None:
                raise RuntimeError(f"OpenOCD startup failed: {proc.returncode}")
            try:
                if tcl(port, "set edt_owner_token", timeout=1) != token:
                    raise RuntimeError("foreign server")
                tcl(port, "poll", timeout=10); break
            except OSError:
                if time.monotonic() > deadline: raise
                time.sleep(0.1)
        print(f"[setup] OpenOCD pid={proc.pid} tcl={port}", flush=True)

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
        # 目标侧计数器：区分"缓冲溢出丢帧"与"主循环饥饿"
        drop_addr = client.call("elf_resolve", {"expr": "edt_scope_dropped_frames"})["address"]
        def target_drops():
            try:
                b = client.call("read_mem", {"addr": drop_addr, "size": 4}, timeout=3)
                return int.from_bytes(bytes(b), "little")
            except Exception:
                return -1
        client.call("set_scope_source", {"kind": "rtt"})
        client.call("set_scope_freq", {"freq": 1000})
        client.call("set_scope_targets", {"targets": [{"addr": a, "size": 4} for a in addrs]})
        print("[run] RTT streaming @1kHz; reset run @t=10s; toggle @t=35s; observe 65s（含烧录）", flush=True)

        lost_prev, seq_prev = 0, 0
        t0 = time.monotonic()
        per_sec = []
        resets, rebuilds, disconnects = 0, 0, 0
        did_reset = False
        perf0 = client.call("scope_perf")["result"] if False else None
        while time.monotonic() - t0 < 60:
            for _, ev in client.drain():
                d = ev.get("data", {})
                kind = d.get("kind")
                if kind == "state" and d.get("state") == "halted":
                    pass
                if kind == "log" and "重建" in str(d.get("message", "")):
                    rebuilds += 1
                if kind == "disconnected":
                    disconnects += 1
                    print(f"[!!] disconnected @+{time.monotonic()-t0:.1f}s: {str(d)[:140]}", flush=True)
            now = time.monotonic() - t0
            if not did_reset and now >= 10:
                print("[reset] target reset run (cold-boot simulation)", flush=True)
                try: tcl(port, "reset run", timeout=10)
                except Exception as e: print(f"[reset] {e}", flush=True)
                resets += 1; did_reset = True
            if did_reset and resets == 1 and now >= 35:
                # 模拟冷启动调试的最重负载：烧录+校验（DAP 被长时间占用）
                print("[flash] program elf verify (cold-start heavy DAP load)", flush=True)
                try:
                    tcl(port, f"reset halt", timeout=10)
                    tcl(port, f"flash write_image erase \"{DEFAULT_ELF}\"", timeout=60)
                    tcl(port, f"verify_image \"{DEFAULT_ELF}\"", timeout=60)
                    tcl(port, f"reset run", timeout=10)
                except Exception as e:
                    print(f"[flash] {str(e)[:100]}", flush=True)
                resets += 1
            if did_reset and resets == 2 and now >= 50:
                print("[toggle] source swd -> rtt (user's workaround)", flush=True)
                client.call("set_scope_source", {"kind": "swd"})
                time.sleep(0.5)
                client.call("set_scope_source", {"kind": "rtt"})
                client.call("set_scope_freq", {"freq": 1000})
                client.call("set_scope_targets", {"targets": [{"addr": a, "size": 4} for a in addrs]})
                resets += 1
            if int(now) >= len(per_sec) + (1 if per_sec else 0) or (per_sec and int(now) > len(per_sec)):
                pass
            time.sleep(0.05)
            # 每整秒采样一次 perf
            sec = int(now)
            if not per_sec or sec > per_sec[-1][0]:
                try:
                    perf = client.call("scope_perf", timeout=3)
                    lost = perf.get("edtSamplesLost", 0)
                    frames = perf.get("frames", 0)
                    try:
                        cur = tcl(port, "[target current] curstate", timeout=2)
                    except Exception as e:
                        cur = f"ERR"
                    try:
                        raw = tcl(port, "read_memory 0x20000148 32 2", timeout=2)
                        wr, rd = [int(x, 16) for x in raw.split()[:2]]
                    except Exception:
                        wr = rd = -1
                    per_sec.append((sec, round(now, 1), frames, lost,
                        perf.get("edtSlowDrains", 0), perf.get("edtBadFrames", 0),
                        target_drops(), cur, wr, rd))
                except Exception as e:
                    per_sec.append((sec, round(now, 1), "PERF_FAIL", str(e)[:60], 0, 0, 0))
        # 输出逐秒表
        print("sec | t | frames | samplesLost | slowDrains | badFrames | targetDrops", flush=True)
        prev_f = prev_l = prev_d = 0
        for row in per_sec:
            sec, t, f, l, sd, bf = row[:6]
            td = row[6] if len(row) > 6 else 0
            extra = f" | {row[7]} wr={row[8]} rd={row[9]}" if len(row) > 8 else ""
            if isinstance(f, int):
                df, dl2, dd = f - prev_f, l - prev_l, (td - prev_d if td >= 0 else 0)
                prev_f, prev_l = f, l
                if td >= 0: prev_d = td
                print(f"{sec:3d} | {t:5.1f} | {f:7d} (+{df:4d}) | {l:8d} (+{dl2:5d}) | {sd:3d} | {bf} | {td} (+{dd}){extra}", flush=True)
            else:
                print(f"{sec:3d} | {t:5.1f} | {f}: {l}", flush=True)
        report = {"resets": resets, "rebuild_logs": rebuilds, "disconnects": disconnects,
                  "per_sec": per_sec}
        (output / "summary.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
    finally:
        if client is not None:
            try: client.close()
            except Exception: pass
        if proc.poll() is None:
            tcl(port, "shutdown", timeout=5); proc.wait(timeout=8)
        log.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
