"""对 1kHz 采样 CSV 做空档相位分类：突发边界(60ms)/poll(600ms)/flush(33ms)/其他。

用法：python scripts/analyze_gap_phase.py <csv> [req_hz]
"""
import sys, statistics

path = sys.argv[1]
req_hz = float(sys.argv[2]) if len(sys.argv) > 2 else 1000.0
ts = [float(x) for x in open(path).read().split()[1:]]  # 跳过表头 "t"
ts.sort()
gaps = [(b - a, a, i) for i, (a, b) in enumerate(zip(ts, ts[1:]))]
thr = 3.0 / req_hz * 1000.0  # 3 拍，秒
big = [g for g in gaps if g[0] * 1000 > thr]
t0 = ts[0]
n = len(ts)
span = ts[-1] - t0
print(f"frames={n} hz={(n-1)/span:.1f} gaps>3beat={len(big)}")

# 相位桶：gap 结束时刻（即新帧时刻）相对周期网格的相位
def classify(period_ms):
    buckets = {}
    for g, a, i in big:
        ph = ((a - t0) * 1000.0) % period_ms
        key = round(ph / period_ms * 12) % 12  # 12 桶
        buckets[key] = buckets.get(key, 0) + 1
    return buckets

for name, period in (("burst60", 60.0), ("poll600", 600.0), ("flush33", 33.0)):
    b = classify(period)
    top = sorted(b.items(), key=lambda kv: -kv[1])[:4]
    print(f"{name}ms top-buckets(1/12周期): {top}")

sizes = sorted(g[0] * 1000 for g in big)
print("gap sizes ms: p50=%.2f p90=%.2f max=%.2f" % (
    sizes[len(sizes)//2], sizes[int(len(sizes)*0.9)], sizes[-1]))
# 前 12 个最大空档的位置（第几个样本）与大小
for g, a, i in sorted(big, key=lambda x: -x[0])[:12]:
    print(f"  idx={i} t={a - t0:.3f}s gap={g*1000:.2f}ms phase60={(a-t0)*1000%60:.1f}")
