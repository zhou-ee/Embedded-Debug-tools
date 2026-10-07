"""真机端到端：UART 数据源（示波 + Watch + 日志 + 下行选择）。

流程：agent → connect(sim) → set_scope_source uart(COM5) → 目标/监视
→ 观测 20s（ScopeData/WatchData/Log 三路）→ set_scope_freq 500 验证
UART 下行选择通路（目标 CONFIG 速率应变为 500）。
"""
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from rtt_scope_retest import Client, DEFAULT_ELF, ROOT  # noqa: E402

AGENT = ROOT / "agent/target/release/embedded-clion-agent.exe"
COM = "COM5"


def main() -> int:
    output = ROOT / "tmp/repro-uart-e2e"
    output.mkdir(parents=True, exist_ok=True)
    directory = output / "session"
    directory.mkdir(exist_ok=True)
    client = Client(AGENT, directory)
    report = {}
    try:
        client.call("connect", {"backend": "sim"})
        client.call("set_scope_source", {"kind": "uart", "port": COM, "baud": 921600})
        client.call("elf_load", {"path": str(DEFAULT_ELF)})
        addrs = [client.call("elf_resolve", {"expr": n})["address"]
                 for n in ["sin_1hz", "sin_5hz", "sin_20hz"]]
        client.call("set_scope_freq", {"freq": 1000})
        client.call("set_scope_targets",
                    {"targets": [{"addr": a, "size": 4} for a in addrs]})
        client.call("set_watch_targets", {"targets": [
            {"id": "sin_5hz", "addr": addrs[1], "size": 4, "autoRefresh": True}]})
        print(f"[run] UART source on {COM}, 20s observation ...", flush=True)

        t0 = time.monotonic()
        scope_batches, watch_events, log_lines = 0, 0, 0
        last_scope_seq = None
        samples = 0
        intervals = []
        disconnects = 0
        while time.monotonic() - t0 < 20:
            for _, ev in client.drain():
                d = ev.get("data", {})
                kind = d.get("kind")
                if kind == "scope":
                    scope_batches += 1
                    samples += len(d.get("samples", []))
                    seq = d.get("seq0")
                    if last_scope_seq is not None and seq is not None:
                        intervals.append((seq - last_scope_seq, d.get("intervalUs")))
                    last_scope_seq = (seq or 0) + len(d.get("samples", []))
                elif kind == "watch":
                    watch_events += 1
                    if watch_events <= 3:
                        vals = {k: round(float(int.from_bytes(v, "little").to_bytes(4, "little")
                                                   if False else 0), 3) for k, v in (d.get("values") or {}).items()}
                    if watch_events == 2:
                        print(f"[watch] sample: {json.dumps(d.get('values', {}), default=str)[:140]}", flush=True)
                elif kind == "log" and "edt alive" in str(d.get("message", "")):
                    log_lines += 1
                elif kind == "disconnected":
                    disconnects += 1
                    print(f"[!!] disconnected: {str(d)[:140]}", flush=True)
            time.sleep(0.02)

        report["scope_batches"] = scope_batches
        report["scope_samples"] = samples
        report["watch_events"] = watch_events
        report["log_lines"] = log_lines
        report["disconnects"] = disconnects
        perf = client.call("scope_perf", timeout=5)
        report["perf_rate"] = perf.get("edtRateHz")
        report["perf_lost"] = perf.get("edtSamplesLost")
        report["perf_target_drops"] = perf.get("edtScopeTargetDrops")

        # ---- 下行验证：降频到 500 → 目标 CONFIG 应跟随（interval_us 2000）----
        print("[down] set_scope_freq 500 (UART downlink test)", flush=True)
        client.call("set_scope_freq", {"freq": 500})
        time.sleep(2)
        client.drain()
        seen_interval = None
        t1 = time.monotonic()
        while time.monotonic() - t1 < 5 and seen_interval is None:
            for _, ev in client.drain():
                d = ev.get("data", {})
                if d.get("kind") == "scope" and d.get("intervalUs"):
                    seen_interval = d.get("intervalUs")
            time.sleep(0.05)
        report["downlink_interval_us"] = seen_interval

        print(json.dumps(report, indent=2, ensure_ascii=False), flush=True)
        ok = (samples > 1000 and watch_events > 5 and log_lines > 3
              and disconnects == 0 and report["perf_lost"] == 0
              and seen_interval == 2000)
        print("RESULT:", "PASS" if ok else "CHECK", flush=True)
        return 0 if ok else 1
    finally:
        try:
            client.close()
        except Exception:
            pass


if __name__ == "__main__":
    sys.exit(main())
