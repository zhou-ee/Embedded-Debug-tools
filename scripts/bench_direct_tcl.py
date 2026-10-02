"""裸 Tcl 连环读基准（模拟第三方 livewatch 的紧循环）。

连接 openocd Tcl 16666，像第三方一样 send→flush→recv 无限循环，
30s 内统计响应到达间隔：速率 / p50 / p99 / max / >3ms 计数。
用法：python scripts/bench_direct_tcl.py [秒数] [地址]
"""
import socket, sys, time, statistics

SECS = float(sys.argv[1]) if len(sys.argv) > 1 else 30.0
ADDR = sys.argv[2] if len(sys.argv) > 2 else "0x20000094"

s = socket.create_connection(("127.0.0.1", 16666), timeout=5)
s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
s.settimeout(2.0)
# 捕获模式
s.sendall(b"capture \"mdw %s 3\"\n\x1a" % ADDR.encode())
time.sleep(0.1)
try:
    s.recv(65536)
except Exception:
    pass

cmd = ("mdw %s 3\n\x1a" % ADDR).encode()
arrivals = []
t_end = time.time() + SECS
buf = b""
while time.time() < t_end:
    t0 = time.perf_counter()
    s.sendall(cmd)
    # 读到响应（0x1a 结尾或足够字节）
    while True:
        try:
            chunk = s.recv(4096)
        except socket.timeout:
            break
        if not chunk:
            break
        buf += chunk
        if b"\x1a" in chunk and len(buf) > 10:
            break
        if len(buf) > 64:
            break
    buf = b""
    arrivals.append(time.perf_counter() - t0)

n = len(arrivals)
iv = sorted(arrivals[i] * 1000 for i in range(1, n))
span = sum(arrivals)
print(f"direct-tcl: n={n} hz={n/span:.0f} p50={statistics.median(iv):.3f}ms "
      f"p99={iv[min(int(len(iv)*0.99), len(iv)-1)]:.3f}ms max={iv[-1]:.3f}ms "
      f"over3={sum(1 for x in iv if x > 3.0)}")
