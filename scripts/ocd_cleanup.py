"""OpenOCD 优雅关闭辅助（所有测试脚本统一使用）。

**为什么必须优雅关闭**：`taskkill /F`、`Popen.terminate()/kill()` 都是
TerminateProcess——openocd 没有机会执行 adapter 反初始化，探针固件保持
"已连接"态（LED 常亮）、SWD 线状态残留，极端情况留下 SWJ NoAck 死局
（需物理重插拔）。插件/agent 的正规路径（debug-core/src/openocd.rs
第 350 行起）是发 Tcl `shutdown` 让 openocd 自己清理——测试脚本必须
与其保持一致。

用法：
    from ocd_cleanup import graceful_openocd_shutdown
    graceful_openocd_shutdown(16666, ocd_proc)   # Tcl shutdown → 等退出 → 兜底强杀

注意：attach 模式下 openocd 属于 CLion/外部，**绝不能**发 shutdown
（会关掉调试器的 OpenOCD）——本函数只用于脚本自己启动的 openocd。
"""
import socket, time


def graceful_openocd_shutdown(tcl_port: int = 16666, proc=None, wait_secs: float = 3.0):
    """Tcl shutdown 优雅关闭自启的 openocd；超时后兜底 terminate/kill。"""
    try:
        s = socket.create_connection(("127.0.0.1", tcl_port), timeout=1)
        s.sendall(b"shutdown\n\x1a")
        time.sleep(0.3)
        s.close()
    except Exception:
        pass
    if proc is not None:
        try:
            proc.wait(timeout=wait_secs)
            return
        except Exception:
            pass
        try:
            proc.terminate()
            try:
                proc.wait(timeout=1)
            except Exception:
                proc.kill()
        except Exception:
            pass
