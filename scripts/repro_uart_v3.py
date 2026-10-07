"""真机端到端 v3：UART 源全场景（含用户复现的"删除变量"路径）。

阶段：
  1. 连接(sim 承载) + UART 源(COM5@921600) + 3 个示波变量 + 1 个 Watch
     变量 → 8s：三路应同时工作（scope 批/watch 事件/日志行）
  2. 删除 2 个示波变量（剩 1 个，Watch 保留）→ 6s：剩余通道应继续刷新
     （UART 下行重发选择，目标重编程为 1 通道）
  3. 降频 500Hz（UART 下行验证）→ 4s：interval_us 应变 2000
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
    output = ROOT / "tmp/repro-uart-v3"
    output.mkdir(parents=True, exist_ok=True)
    directory = output / "session"
    directory.mkdir(exist_ok=True)
    client = Client(AGENT, directory)
    report = {"phases": {}}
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
        print("[P1] 3 vars + watch, 8s", flush=True)

        def observe(seconds: int, tag: str):
            t0 = time.monotonic()
            batches, samples, watch_n, logs = 0, 0, 0, 0
            last_seq = None
            intervals = set()
            while time.monotonic() - t0 < seconds:
                for _, ev in client.drain():
                    d = ev.get("data", {})
                    k = d.get("kind")
                    if k == "scope":
                        batches += 1
                        samples += len(d.get("samples", []))
                        if d.get("intervalUs"):
                            intervals.add(d.get("intervalUs"))
                        seq = d.get("seq0")
                        if seq is not None:
                            last_seq = seq + len(d.get("samples", []))
                    elif k == "watchData":
                        watch_n += 1
                    elif k == "log" and "edt alive" in str(d.get("message", "")):
                        logs += 1
                    elif k == "disconnected":
                        print(f"[!!] disconnected: {str(d)[:120]}", flush=True)
                time.sleep(0.02)
            r = {"batches": batches, "samples": samples, "watch": watch_n,
                 "logs": logs, "intervals": sorted(intervals)}
            report["phases"][tag] = r
            print(f"    {tag}: {r}", flush=True)
            return r

        p1 = observe(8, "P1_3vars")
        # ---- 阶段 2：删除 2 个示波变量（剩 sin_1hz），Watch 保留 ----
        print("[P2] remove 2 scope vars (keep 1 + watch), 6s", flush=True)
        client.call("set_scope_targets",
                    {"targets": [{"addr": addrs[0], "size": 4}]})
        p2 = observe(6, "P2_1var")
        report["phases"]["P2_1var"] = p2
        # ---- 阶段 3：降频 500（UART 下行验证）----
        print("[P3] freq 500 (UART downlink), 4s", flush=True)
        client.call("set_scope_freq", {"freq": 500})
        p3 = observe(4, "P3_500hz")
        report["phases"]["P3_500hz"] = p3

        ok = (p1["samples"] > 3000 and p1["watch"] > 20 and p1["logs"] > 4
              and p2["samples"] > 2000 and p3["intervals"] == [2000]
              and p3["samples"] > 1000)
        print("RESULT:", "PASS" if ok else "CHECK", flush=True)
        (output / "summary.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
        return 0 if ok else 1
    finally:
        try:
            client.close()
        except Exception:
            pass


if __name__ == "__main__":
    sys.exit(main())
