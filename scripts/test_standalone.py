"""独立启动采样测试（无 CLion 调试、无预启动 openocd）：probe-rs 直连 + openocd 自启。
用法：python scripts/test_standalone.py
"""
import sys, time, json
sys.path.insert(0, "scripts")
import accept_stability as acc

ELF = acc.ELF
BOARD_CFG = r"E:\Software\Develop\Embeded\rust_tools\Embedded_tools-rust\user_configs\stm32g4_daplink.cfg"
OPENOCD_EXE = r"E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe"

def run_case(agent, label, connect_params, sample_secs=5.0):
    r = agent.call("connect", connect_params, timeout=40)
    if not r.get("ok"):
        print(f"[{label}] CONNECT FAIL: {str(r.get('error',''))[:140]}", flush=True)
        return False
    print(f"[{label}] connect ok", flush=True)
    agent.call("elf_load", {"path": ELF}, timeout=60)
    addrs = []
    for expr in ("sin_1hz", "sin_5hz", "sin_20hz"):
        node = agent.call("elf_resolve", {"expr": expr}).get("result") or {}
        addrs.append(node.get("address"))
    assert all(addrs), addrs
    agent.call("set_scope_targets", {"targets": [{"addr": a, "size": 4} for a in addrs]})
    agent.call("set_scope_freq", {"freq": 1000.0})
    time.sleep(1.2)
    agent.take_events()
    ts = acc.collect(agent, sample_secs)
    res = acc.judge(ts, 1.0)
    print(f"[{label}] hz={res['hz']} n={res.get('over2_total','')} max={res['max_ms']}", flush=True)
    agent.call("set_scope_targets", {"targets": []})
    agent.call("disconnect")
    time.sleep(1.5)
    return True

ocd = None
agent = None
try:
    agent = acc.Agent(acc.AGENT)
    # A: probe-rs 独立直连（无 CLion 调试、无 openocd）
    try:
        run_case(agent, "probe-rs独立", {
            "backend": "probe-rs", "target": "STM32G431CBTx", "speedHz": 4000000})
    except Exception as e:
        print(f"[probe-rs独立] EXC {e}", flush=True)
    # B: openocd 自启（attachOnly=false + cfgFile + openocdPath）
    try:
        run_case(agent, "openocd自启", {
            "backend": "openocd", "attachOnly": False, "tclPort": 16666,
            "openocdPath": OPENOCD_EXE, "cfgFile": BOARD_CFG, "speedHz": 4000000})
    except Exception as e:
        print(f"[openocd自启] EXC {e}", flush=True)
finally:
    if agent:
        try:
            agent.sock.close()
        except Exception:
            pass
        time.sleep(1)
        if agent.proc.poll() is None:
            agent.proc.terminate(); time.sleep(1); agent.proc.kill()
    time.sleep(1)
    subprocess_run = __import__("subprocess")
    subprocess_run.run(["taskkill", "/IM", "openocd.exe", "/F"], capture_output=True)
