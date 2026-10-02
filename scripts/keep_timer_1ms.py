"""保持 1ms 计时器分辨率的辅助进程（判别 openocd poll 量化假说）。
用法：python scripts/keep_timer_1ms.py [秒数]
"""
import ctypes, sys, time
winmm = ctypes.WinDLL("winmm")
r = winmm.timeBeginPeriod(1)
print(f"timeBeginPeriod(1) -> {r}", flush=True)
time.sleep(float(sys.argv[1]) if len(sys.argv) > 1 else 60)
winmm.timeEndPeriod(1)
