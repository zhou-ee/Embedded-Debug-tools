# RTT/UART 示波数据源——交接文档

> 移交对象：下一个接手的 AI agent 或开发者
> 日期：2026-10-05
> 版本：V1.2.59（提交 12e57a3）
> 状态：RTT 源端到端已打通（真机 990Hz），但存在空档与 agent 崩溃问题待修复

---

## 1. 项目概况

Embedded Debug Tools 是 CLion 插件（Kotlin）+ Rust agent 的嵌入式调试套件，
包含：实时变量监视、实时示波器、外设寄存器监视、DWT 数据观察点、实时日志。

本交接文档聚焦于**最新开发的 RTT/UART 示波数据源功能**——在传统 SWD 逐帧
轮询之外，增加目标机自主推送帧到 RTT 环形缓冲（或 UART 串口），主机经 DAP
轮询缓冲区取数据的替代采样路径。

## 2. 关键文件索引

### 固件（下位机，非本仓库，位于 E:\Software\Develop\Embeded\Pack\g4_tool_test\）

| 文件 | 作用 |
|---|---|
| `edt/edt_rtt.c/h` | 官方 SEGGER RTT 库薄封装（SEGGER_RTT_Init + Write/Read） |
| `edt/edt_scope.c/h` | 帧编码器：SYNC+TYPE+SEQ+LEN+PAYLOAD+CRC16 |
| `edt/segger/SEGGER_RTT.c/h` | 官方 SEGGER RTT 库（SEGGERMicro/RTT GitHub） |
| `edt/segger/SEGGER_RTT_Conf.h` | EDT 定制配置（MAX_UP=3, MAX_DOWN=2, SIZE_UP=1024） |
| `Core/Src/main.c` | 主循环 1kHz：填充通道 → edt_scope_task → 推帧 |

**注意**：此固件工程不在本 git 仓库中，改动不会随 git 提交。烧录用 openocd
program 命令（**不带 verify**——CCM RAM 段会导致 verify 失败中止）。

### Agent（Rust，本仓库 agent/crates/）

| 文件 | 作用 |
|---|---|
| `crates/monitor/src/edt_source.rs` | RTT 多通道轮询器 + 帧解码状态机 + 环形缓冲读取 |
| `crates/monitor/src/edt_uart.rs` | UART 串口数据源（Win32 COM 零依赖） |
| `crates/monitor/src/lib.rs` | 引擎集成：sample_scope_edt + SetScopeSource 命令 + 计数铺排时间戳 |
| `crates/embedded-clion-agent/src/session.rs` | RPC 层：set_scope_source / read_watchpoints / resume / halt |
| `docs/protocol-scope-stream.md` | 帧协议规格 v1 |

### 前端（Kotlin，本仓库 plugin/src/main/kotlin/）

| 文件 | 作用 |
|---|---|
| `org/embedded/monitor/agent/AgentModels.kt` | ScopeData 事件解析（seq0 + 双格式兼容） |
| `org/embedded/monitor/agent/AgentService.kt` | setScopeSource / logListeners / DWT 观察点 |
| `org/embedded/monitor/scope/ScopePanel.kt` | 数据源下拉 + 显示策略 + 时间轴绑定 UI |
| `org/embedded/monitor/core/SampleSeries.kt` | 分块不可变序列（零拷贝快照） |
| `org/embedded/monitor/log/LogOutputPanel.kt` | 实时日志标签页 |
| `src/main/resources/META-INF/plugin.xml` | 工具窗口注册（EmbeddedLog 标签页） |

### 测试脚本

| 脚本 | 用途 |
|---|---|
| `scripts/accept_stability.py` | 稳定性验收（1kHz 零缺样零空档标准） |
| `scripts/test_standalone.py` | 独立启动采样测试（双后端） |
| `scripts/ocd_cleanup.py` | OpenOCD 优雅关闭（**必须使用，禁止裸 taskkill**） |
| `scripts/verify_frontend_lossless.py` | 前端消费路径零丢帧验证 |
| `scripts/ab_agent_vs_direct.py` | agent vs 裸直连 A/B 对比 |

## 3. RTT 数据流架构

```
固件 1kHz 主循环                          agent 引擎循环 (~1-2ms)
─────────────────                        ──────────────────────
edt_scope_set_channel(0..2, sin)         
edt_scope_task(now_ms)                   sample_scope() 
  ↓ 打包帧                                 ↓ scope_source_kind 分发
  ↓ SYNC|TYPE|SEQ|LEN|PAYLOAD|CRC16       ↓ kind=1/2 → sample_scope_edt()
  ↓ SEGGER_RTT_Write(0, frame)            ↓ RttPoller.poll(backend)
  ↓                                          ↓ 读 WrOff (up_base + idx*24 + 12)
  环形缓冲 (1024B)                          ↓ 读环体新增 (read_bytes ≤512B)
  WrOff += 20                              ↓ FrameDecoder.feed() → 帧
                                           ↓ SCOPE 帧 → ScopeSample
                                           ↓ LOG 帧 → Event::Log("[RTT] ...")
                                           ↓ push scope_buffer
                                      flush_scope() → scopeData 事件 → 前端
```

## 4. 已完成的功能

### 4.1 固件（下位机）
- ✅ 官方 SEGGER RTT 库集成（SEGGERMicro/RTT），三缓冲布局
- ✅ 帧编码器（edt_scope.c）：CONFIG + SCOPE + LOG 帧，CRC16-CCITT
- ✅ 1kHz 推送（主循环同步），真机验证 WrOff 持续推进
- ⚠️ **已知问题：aUp[1].pBuffer = 0**——Config 调用已传入非空指针但
  CB 中仍为 0，根因未定位。当前 workaround：改用 buffer 0（Terminal），
  由 _DoInit 自动初始化 pBuffer → **已烧录验证可用**

### 4.2 Agent（Rust）
- ✅ RTT 多通道轮询器（edt_source.rs）：签名扫描 / 双通道 / 环形分段读
- ✅ 帧解码状态机：SYNC 扫描 → LEN≤1024 → CRC16 → SEQ 丢失检测
- ✅ 计数铺排时间戳：首帧锚定 + 每帧 +1/rate（消除轮询抖动空档）
- ✅ catch_unwind 进程崩溃防护（sample_scope_edt 层）
- ✅ UART 源（edt_uart.rs）：Win32 COM 同步模式，零新依赖
- ✅ set_scope_source RPC（swd/rtt/uart + port/baud），跨重连持久
- ✅ scope_perf 暴露 edtFramesLost

### 4.3 前端（Kotlin）
- ✅ 数据源下拉（SWD 轮询 / RTT 推送 / UART 待接入）
- ✅ 实时日志标签页（EmbeddedLog 工具窗口，2000 行环形 + 自动滚动）
- ✅ 缺样/空档/丢帧三路独立计数（seq0 协议）
- ✅ SampleSeries 零拷贝快照（分块不可变 + volatile 尾块）
- ✅ DWT 观察点 UI（右键添加/清除 + 底部计数 + 命中通知）

### 4.4 真机测试结果

| 场景 | 结果 | 备注 |
|---|---|---|
| SWD 基线 1kHz | 999Hz / 0-5 空档 | 稳定达标 |
| SWD 200Hz-1kHz 全区间 | PASS（零缺样零空档） | V1.2.39 全局网格修复后 |
| RTT 源 1kHz | 990Hz / **11 空档** / 0 丢帧 | 接近但不满足零空档标准 |
| RTT 源 >50ms 空档 | 0 | 环形缓冲有效，无数据丢失 |
| 前端消费路径 | loss=0（lossless） | seq0 协议闭环验证 |

## 5. 未解决问题（按优先级）

### P0：RTT 源 agent 进程崩溃
**现象**：agent 在 RTT 轮询启动时进程级死亡（无 panic 输出、连接 10054
重置），导致 openocd Job Object 非正常触发 → 探针 USB 端口锁死需电脑重启。
**已加防护**：catch_unwind（sample_scope_edt 层）+ buf=0 安全跳过。
**仍需定位**：崩溃可能是底层 abort（非 Rust panic），需要
`RUST_BACKTRACE=full` + agent stderr 完整捕获 + 逐步排除法。
**注意**：每次测试崩溃都会锁死探针端口（用户需重启电脑恢复），
**测试前务必确认 catch_unwind 已生效**。

### P1：RTT 源空档（11/10s）
**现象**：RTT 源 1kHz 下偶发 3ms+ 空档（约 1 次/秒）。
**已排除**：环形缓冲溢出（无 >50ms 空档）；SWD 路径残留（已隔离）。
**可能原因**：
- openocd Tcl 读 RTT 环体的偶发延迟（每循环 2 次 Tcl RTT ≈ 1-2ms）
- 引擎循环其他工作（flush 33ms、poll_state 600ms）挤占轮询时机
**修复方向**：增大固件 RTT 缓冲 1024→4096B（容忍更长轮询间隔）；
或将 RTT 轮询移到独立线程（不经引擎循环）。

### P2：固件 aUp[1].pBuffer = 0
**现象**：ConfigUpBuffer(1, "EDT_SCOPE", edt_scope_buf, ...) 传入非空
指针但 CB 中 pBuffer 仍为 0。
**当前 workaround**：使用 buffer 0（Terminal，_DoInit 自动初始化）承载
示波帧。功能可用但通道名为 "Terminal" 而非 "EDT_SCOPE"。
**修复方向**：在 CLion 调试中打断点于 edt_rtt_init 的 ConfigUpBuffer
调用处，确认函数被调用且参数正确；或检查官方 _DoInit 是否在 Config
之后又被触发（INIT 宏的懒初始化时序问题）。

### P3：UART 源未真机验证
固件 UART 发送模块未编写（edt_scope RTT 路径已可用）。agent edt_uart.rs
已实现但未测试（硬件未接）。需要：固件 UART 初始化 + 发送 + 硬件连接。

### P4：前端实时日志标签页初始为空
日志面板订阅 logListeners 但初始化时 agentLogs 可能还没内容。
修复：在 connect 成功后主动推一条测试日志触发面板渲染。

## 6. 关键技术决策记录

| 决策 | 理由 |
|---|---|
| RTT host 侧手写控制块轮询 | probe-rs rtt 模块绑定 Session API（仅 probe-rs 后端）；自写版用 DebugBackend 通用接口，双后端兼容 |
| 官方库 vs 自制 RTT | 选官方全移植：规格正确性官方兜底（自制的 WrOff 无界 bug 已踩过），FLASH 增量由 gc-sections 控制 |
| buffer 0（Terminal）承载示波帧 | 官方 ConfigUpBuffer 对 index 0 刻意不改名/不换缓冲（保护 Terminal 语义）；额外缓冲需传非空 pBuffer 但实测 CB 中仍为 0（根因未明）。buffer 0 由 _DoInit 可靠初始化，规避此问题 |
| 计数铺排时间戳 | 到达时刻铺排受引擎轮询抖动影响产生空档；计数铺排保证时间线均匀（帧丢失由 SEQ 检测分列，不影响时间线连续性） |
| catch_unwind 防护 | RTT 轮询涉及的 openocd Tcl 批量读在异常状态下可能触发底层 abort（用户实测探针 USB 锁死需电脑重启）；catch_unwind 确保引擎线程存活 |

## 7. 环境与工具

- **固件构建**：`cmake --build cmake-build-debug-stm32 -j`（Arm-GCC 在
  `E:\Software\Develop\Embeded\Arm-GCC\bin`）
- **固件烧录**：openocd program 命令（**不带 verify**），或
  `reset halt` → `flash write_image erase` → `reset run`
- **agent 构建**：`cargo build --release --offline -p embedded-clion-agent`
  （CARGO_HOME=`E:\Software\cargo`）
- **插件构建**：`gradlew test`（JAVA_HOME=CLion jbr）+ `python package.py`
  （PKG_GRADLE_OFFLINE=1）
- **ELF 路径**：`E:\Software\Develop\Embeded\Pack\g4_tool_test\cmake-build-debug-stm32\g4_tool_test.elf`
- **OpenOCD**：`E:\Software\Develop\Embeded\OpenOCD\xpack-openocd-0.12.0-7\bin\openocd.exe`
- **测试 cfg**：`adapter driver cmsis-dap` + `adapter speed 4000` +
  `source [find target/stm32g4x.cfg]`，gdb/telnet 端口禁用，tcl 16666

## 8. 探针端口锁死问题——最高优先级纪律

**现象**：agent 或测试脚本非正常退出时，探针 USB 接口残留锁定态，
需电脑重启才能恢复。

**原因**：agent 引擎线程崩溃 → openocd Job Object kill-on-close 触发 →
openocd 被 SIGKILL → 探针固件 SWD 状态机残留。

**预防**：
1. **所有**测试脚本使用 `scripts/ocd_cleanup.py: graceful_openocd_shutdown()`
2. agent 的 catch_unwind 必须生效（已实现）
3. 禁止裸 taskkill openocd
4. 测试前 `tasklist | grep openocd` 清残留

**恢复**：物理重插拔探针，或重启电脑。

---

## 9. 下一步建议（按优先级）

1. **修复固件 aUp[1].pBuffer=0**：在 CLion 调试中打断点于 edt_rtt_init，
   确认 ConfigUpBuffer 被调用且检查执行后的 CB 内存。若确认是 INIT 宏
   懒初始化时序问题，改为在首次 edt_scope_task 中延迟 Config。
2. **RTT 源空档优化**：增大固件环形缓冲 1024→4096B；或将 RTT 轮询
   移到独立线程。
3. **agent 崩溃根因定位**：RUST_BACKTRACE=full + 完整 stderr + 逐步
   排除法（先禁用 scan 只做 poll，逐步启用）。
4. **UART 源联调**：固件 UART 初始化 + 发送 + 硬件连接 + agent 联调。
5. **文档收尾**：CHANGELOG 补 V1.2.52-59 条目、README_CN 更新。
