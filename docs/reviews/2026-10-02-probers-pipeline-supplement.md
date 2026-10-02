# probe-rs V1.2.38 流水线补充审查

**适用范围：probe-rs。用户已确认当前偶发空档使用 OpenOCD；以下内容不能直接解释 OpenOCD 空档。** 本轮确认后端前曾按历史上下文实测 probe-rs，保留独立证据，避免两条链路混用。OpenOCD 结论见 `2026-10-02-openocd-residual-gaps.md`。

生产版本为 `0aa3fed`，V1.2.38，安装与生产二进制 SHA256 均为 `E2397073DABA17C752B7D76C71590D074EFF56182E444A6793C63FD1B7BB4E1D`。本轮没有修改生产代码。

## 1. 原始 DAP_Transfer 把操作字节数写入 TransferCount

`agent/crates/debug-core/src/cmsisdap_pipeline.rs:352–360` 将 `ops.len()` 作为 `TransferCount`。此参数应为操作数量；一个写操作附带 4 B 数据，因此操作字节长度不能代替操作数。[CMSIS-DAP DAP_Transfer 官方定义](https://arm-software.github.io/CMSIS-DAP/latest/group__DAP__Transfer.html)还要求解释返回的实际执行数量与状态标志。

诊断记录实际得到：

| 调用 | 真正操作数 | 宣称 count | 返回实际执行数 | flags |
| --- | --- | --- | --- | --- |
| `read_orig_csw` | 2 | 6 | 4 | `0x11` |
| `write_dp_select` | 1 | 5 | 4 | `0x11` |
| `restore_csw` | 2 | 10 | 7 | `0x11` |

`0x11` 含 ACK OK 和 ValueMismatch 标志；当前代码只检查低三位 ACK，忽略实际执行数量及 ValueMismatch。该问题可让原本的状态保存/恢复出现额外操作或错误响应仍被接受，应独立修复及验证，不能因为采样命令自身返回正确便忽略。

证据：`tmp/scope-residual-20261002/diag_on.stages.csv` 等记录中的 `raw_transfer`、`exchange_reply`。专用 trace 保留请求 count、实际 count、flags 和返回长度。

## 2. 停流后的恢复交换重新挂起 IN，再释放端点，存在异步取消交接窗口

`stop_stream`（`:727–752`）先 quiesce，再用 `restore_csw -> exchange` 恢复寄存器。`exchange` 的 `acquire_endpoints` 会重新填充 IN 池，之后 `release_endpoints` 直接丢弃这些新挂起的 IN。nusb 的 Windows 端点取消是异步的，pending transfer 持有 `EndpointInner` 的 Arc；完成回调释放后才解除该端点的 busy 状态。

复制的 vendor 中保留了真实 nusb 错误，本轮复现：

```text
[residual_usb] error=Error { kind: Busy, code: None, message: "endpoint already in use" }
```

- `tls_mem`：每秒读一次 RAM，约第 6 次交接后断连，之后本组未继续采样。
- `tls_same`：每秒发送相同采样频率，多次新建端点 Busy，随后“连续失败已禁用”，回退同步路径。

外层 `probers_backend.rs:174–179` 因错误字符串包含“USB”而将 Busy 映射成 `ConnectionLost`。因此可恢复的交接窗口会升级为断连或永久禁用流水线。建议恢复交换完成后也完整取消并排空，再交出端点；按结构化错误类型分类。[Microsoft CancelIoEx](https://learn.microsoft.com/en-us/windows/win32/api/ioapiset/nf-ioapiset-cancelioex)明确其取消请求不会等待操作完成，这与实际端点生命周期风险一致。

上述复现是主动插入命令的压力测试，不能用其空档次数冒充自然会话的发生频率。

## 3. 不变配置也标记 stream_dirty，常规状态/RAM 查询仍会停流

- `monitor/src/lib.rs:629–661`：同一组 targets 或同一频率仍先置 `stream_dirty=true`，之后才比较是否改变。相同配置 RPC 会重建流。
- `probers_backend.rs:121–128`：`core()` 无条件 `stop_stream`，普通 core/RAM 操作、状态轮询均会介入。
- 常驻流的状态轮询间隔仍为 5 s；历史 `streaming-1k-pure-b` 15 个空档中，12 个聚集在约 5 s 周期位置。它是可控停流来源；对 OpenOCD 不适用。

配置更新应幂等，常规状态检查避免拆掉采样生产者；具体交接仍必须满足独占探针及响应清退要求。

## 4. scope_perf 流水线计数读取了未更新的全局变量

`cmsisdap_pipeline.rs:35–42` 的全局 submitted/backpressure/skipped/out_recycled 原子量没有被发送线程更新；发送线程实际修改的是独立 `StreamCounters`（`:104–109`）。engine `scope_perf`（`monitor/src/lib.rs:805–809`）读取前者，导致全部为零。

因此“pipelineBackpressure=0”本身不能证明没有背压。本轮专用 trace 直接记录发送、credit、pending 与背压分支；在 `tls_off` 窗口内，确实观察到 **0 次背压事件**，这才是排除该组容量不足的有效证据。

## 5. 连续纯采样仍有生产线程停顿；提交时间不等于取值时间

最终诊断使用每线程独立内存日志，没有每帧共享日志锁。`tls_off`，1 kHz、20 B、关闭状态轮询，60 s：59,914 帧，实际时间跨度内 993.25 Hz，最长 **53.0641 ms**，43 个 >3 ms 间隔；没有缺值、协议降级、steady-state 重建或背压。

最长间隔拆分为：上一条 submit 0.0391 ms，submit-end 至下一次 sender_awake **43.9636 ms**，awake 后至下一次 submit **9.0618 ms**。当时队列只有 1 个 credit、1 个 pending OUT，容量没有耗尽；目标 tick 前进 53 ms。

另一次 27.5735 ms 间隔，27.5085 ms 落在 submit_begin/end 之间。这个阶段包含订单锁、缓冲区分配、Windows 提交调用及线程调度，不能称为 27 ms 的物理 USB 时间。没有该窗口的 ReadyThread/CSwitch，尚不能把全部时间精确分到 Ready 等待或系统调用内部。

提交前记录时间戳也会错位：一次主机帧间隔约 4.912 ms 而 MCU tick 差 32 ms，随后主机间隔约 27.574 ms 而 tick 差 0 ms。优化响应处理之外，还须区分提交与实际采样的时刻。

## 数据与范围限制

记录目录同为 `tmp/scope-residual-20261002`。可复核 `tls_off_poll_off_1000hz.csv`、`tls_off.stage-analysis.json`、`tls_mem` 与 `tls_same` 的日志/CSV/metadata，以及 `analyze_stages.py`。此补充中的 >3 ms 计数同样使用三个周期加 1 µs 的保守统计阈值。

`control_on`、`tls_mem` 等组在窗口中途断连，不应把活跃阶段的约 997 Hz 报成整段测试成功。一次 `control_200` 在预热后的 `scope_perf` 请求超时，未留下完整可分析窗口，不能用于评估 200 Hz 稳定性。早期 `diag_off` 使用共享日志锁，仅作初步证据；生产者停顿结论以修正后的 `tls_off` 为准。

完整生产版本、诊断构建 hash 与目标状态核对均在每组 metadata 保存。上述问题已记录，未在本轮实施修复。
