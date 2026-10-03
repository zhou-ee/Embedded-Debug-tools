"""对 1kHz 采样 CSV 做滑动窗口切片：找最平静窗口的最优性能估计。

用法：python scripts/best_window_slice.py <csv> <窗口秒=5>
"""
import statistics, sys

path = sys.argv[1]
win_s = float(sys.argv[2]) if len(sys.argv) > 2 else 5.0
ts = [float(x) for x in open(path).read().split()[1:]]
ts.sort()
t0, t_end = ts[0], ts[-1]

best = None
w = win_s
start = t0
while start + w <= t_end:
    # 二分取窗口内样本
    lo, hi = start, start + w
    import bisect
    i0 = bisect.bisect_left(ts, lo)
    i1 = bisect.bisect_left(ts, hi)
    seg = ts[i0:i1]
    if len(seg) >= 2:
        gaps = sorted((b - a) * 1000 for a, b in zip(seg, seg[1:]))
        span = seg[-1] - seg[0]
        hz = (len(seg) - 1) / span if span > 0 else 0
        over3 = sum(1 for g in gaps if g > 3.001)
        rec = {"t": round(start - t0, 1), "n": len(seg), "hz": round(hz, 1),
               "over3": over3, "max_ms": round(gaps[-1], 2),
               "p50_ms": round(statistics.median(gaps), 3)}
        if best is None or (over3, -hz) < (best["over3"], -best["hz"]):
            best = rec
    start += w

total_gaps = 0
gaps_all = sorted((b - a) * 1000 for a, b in zip(ts, ts[1:]))
print(f"整体: frames={len(ts)} hz={(len(ts)-1)/(t_end-t0):.1f} "
      f"over3={sum(1 for g in gaps_all if g > 3.001)}")
print(f"最优 {win_s}s 窗口: {best}")
# 输出全部窗口的 over3 分布
import bisect
vals = []
start = t0
while start + w <= t_end:
    i0 = bisect.bisect_left(ts, start)
    i1 = bisect.bisect_left(ts, start + w)
    seg = ts[i0:i1]
    if len(seg) >= 2:
        over3 = sum(1 for a, b in zip(seg, seg[1:])
                    if (b - a) * 1000 > 3.001)
        vals.append(over3)
    start += w
vals.sort()
print(f"各 {win_s}s 窗口 over3 分布: min={vals[0]} median={vals[len(vals)//2]} "
      f"p90={vals[int(len(vals)*0.9)]} max={vals[-1]} windows={len(vals)}")
