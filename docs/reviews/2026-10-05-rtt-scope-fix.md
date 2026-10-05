# RTT 示波修复与真机复测（2026-10-05）

基线 dd5d026 / V1.2.59；修复版本 V1.2.60。环境：STM32G431CB、CMSIS-DAP v2（固件报告 2.2.0、512 字节包、16 个 packet slot）、OpenOCD 0.12.0+dev-02228-ge5888bda3-dirty、三通道目标采样 1 kHz。沿用用户的测试工程 `E:\Software\Develop\Embeded\Pack\g4_tool_test`。

## 当前结论

RTT 空档存在多处独立的代码原因；缓冲区并不会自动消除读游标错误、半帧写入、漏确认、采样时间基准不一致和数据丢弃。修复已落实到 V1.2.60 与真实测试固件。当前工程采用 8 KB 示波缓冲和 OpenOCD HID 兼容接口：最新 180 秒真机采集共 179,680 样本，所有相邻目标采样时间差均为 1 ms，包含一次 300.56 ms 主机暂停；目标丢弃计数、索引缺失计数、坏帧计数增量均为 0，USB 正常，所有 owned 进程正常退出。

兼容模式启用前的 full-v4 运行中发生 USB 读取故障，原始日志显示 `error reading USB data` 先发生，Agent 后续 Tcl 读超时并请求清理；OpenOCD 最终正常退出，没有被强杀。因此“探针锁死全部来自 Agent 退出或强杀”不成立。启用单个在途 SWD 包后，60 秒、300 秒及 180 秒测试曾通过；但最新 final60 在确认 quirk=enabled、USB bulk 的情况下约 23 秒再次出现 USB 读取故障。**quirk 未彻底解决 USB 失效，不能把先前通过的记录作为完全修复的证据。** 精确的探针固件、Windows 驱动或 libusb 根因仍未定位。

恢复探针后，HID 路径分别通过 60 秒和 180 秒测试，后者包含 300 ms 暂停；HID 共享服务器的三轮启停也通过。最后独立检查 USB bulk DAP_INFO/DISCONNECT 均正常，探针没有被锁死。HID 是当前验证可用的规避路径，尚不能保证任意运行时长、其他探针或更高采样率的稳定性。

## 已确认并修复的路径

| 位置 | 原问题及后果 | 修复 |
| --- | --- | --- |
| edt_source.rs / RttChannel::config | 用 WrOff 当初始读游标，跳过已排队的 CONFIG/样本 | 从 RdOff 接续；完整签名与描述符校验 |
| RttChannel::poll | 环末端只读第一段，却按总长度推进游标 | 完整读取快照，按实际成功字节推进 |
| RttPoller::attach | scope/log 同时消费同一 buffer 0，两个游标互相覆盖 | 每个物理通道只有一个读游标；优先命名通道 |
| FrameDecoder | 丢弃跨读取边界的末尾 A5；CONFIG 未传给引擎 | 保留同步头前缀；向引擎传递 CONFIG 和索引帧 |
| RTT 描述符/读确认 | 短读、非法 WrOff/size 未校验；ACK 失败仍提交 | 限制缓冲 2..65536 字节、验证地址/偏移/长度，失败块不提交 |
| RttPoller::poll | 读完示波后日志通道失败，将已 ACK 的示波帧一起丢弃 | 先交付成功示波帧，独立报告日志错误 |
| 大批积压读取 | 等整个快照读完才更新 RdOff；积压期间目标仍无空位 | 每个不超过 256 字节的成功读块立即写 32 位 RdOff；保留跨块半帧 |
| lib.rs / 采样时间轴 | 按收到帧数推进时间，掩盖目标漏采；intervalUs 误用 UI SWD 频率 | 目标 u32 周期序号 + CONFIG 频率；缺失周期如实保留 |
| SetScopeSource | 原 SWD 预提交流水线和旧时间状态未清退 | 停止旧流、清缓冲/插帧状态、重置 EDT 时钟 |
| edt_scope.c | 头/数据/CRC 分别写 RTT；SKIP 模式可留下半帧；CONFIG 失败仍记成功 | 单次写整帧、CONFIG 重试/每秒重发、限制 payload |
| edt_rtt.c | 示波/日志共享 1024 字节 Terminal（约 50 ms），普通文本可混入 | 8192 字节 EDT_SCOPE + 512 字节 EDT_LOG；初始化幂等 |
| main.c | 生成值和发帧时再次读 HAL tick，可能跨毫秒 | 同一次 tick 生成三个波形值并传入 task |
| EDT 采集启动 | 把采集开始前积压的旧样本当成新样本，下一批现时样本索引跳跃 | 启动后 150 ms 排空旧采样，照常解码 CONFIG，之后才开始记录；活动期缺失仍如实保留 |

新固件通过 TYPE 05 帧把目标采样周期序号加入 payload，三通道整帧 24 字节。4 KB 环在 5 分钟联测中仍发生 57 次整帧写入失败，改为 8 KB 后约可承受 340 ms 主机停顿；RAM 使用 15 KB / 32 KB，FLASH 43,896 B / 128 KB。主循环错过周期不补造历史样本。示例基于 HAL 1 ms tick，不能据此宣称支持超过 1 kHz；更高速采样需要硬件定时器或更细的时间基准。HAL tick 自身暂停的物理时间也不能由该索引检出。

原固件 `edt_scope_task` 的补发使用当前值，并不能还原错过周期的历史波形。旧版“零空档”的均匀主机计数时间轴不能单独证明没有丢样。

## OpenOCD / USB 生命周期修复

- AgentClient.close 关闭 socket 后，后台等待 Agent 最多 10 秒正常退出，超时才结束 Agent；UI 线程不等待。OpenOCD 的独立守护不随 Agent 死亡被强杀。
- 删除 OpenOCD Job Object 的 kill-on-close。生产 Agent 启动独立 guardian，监听父进程 HANDLE 和持有管道 EOF，用拥有者 token 验证自有 Tcl server 后发送 shutdown；共享 CLion server 只断开本地连接。
- guardian 在 OpenOCD 忙于 USB 超时时继续等待/重试，保留逐次启动的 native/guardian 日志。引擎等待清理 5 秒后可返回，但旧 owned OpenOCD 未结束前禁止自动启动第二个 USB owner。
- Tcl 读失败保留原命令与错误，32 位读的致命错误不再被 8 位降级读取掩盖。
- 脚本关闭先 socket.shutdown，使 makefile 读线程看到 EOF；移除全局 taskkill 和 owned OpenOCD 的强杀兜底。
- RTT 期间保存原 CMSIS-DAP quirk 状态，临时启用单个在途 SWD 包；停止采集、切回 SWD、断开连接时恢复原状态，支持 shared server。其他驱动或不支持命令的旧服务器跳过设置。共享 OpenOCD 真机连续 3 次启停/源切换/Agent 退出后仍存活且恢复 disabled，最终由测试拥有者正常 shutdown。
- guardian 不使用可能因 stderr 管道关闭而 panic 的 eprintln；即使父进程输出读端已关闭仍继续清理，另有假进程测试覆盖该路径。

这些修复解决的是退出/重连时的已确认风险，不是运行中 USB 故障已经被解决的证据。`catch_unwind` 仅捕获 unwinding panic，不能处理 abort/OOM/强杀。[Rust 官方说明](https://doc.rust-lang.org/std/panic/fn.catch_unwind.html)

交接原日志 `tmp/rtt-err.log` 显示客户端 socket 10054 后 Agent 正常进入引擎关闭并退出；没有记录 abort 退出码，不能据此认定 Agent 原生崩溃，也不能推断 USB 因果关系。

## 真机记录

原始结果均在仓库 `tmp/rtt-fix-20261005/`；这些大体积文件不进入 Git。

| 目录 / 场景 | 结果 | 解释 |
| --- | --- | --- |
| host-only：修复主机 + 旧固件，20 秒 | 19,967 样本；目标帧序缺失增量 13；主机计数时间仍为 1 ms | 证明旧时间轴能掩盖真实丢样 |
| full：新固件首次联测 | 烧录并读回校验成功；随后 Tcl 超时，旧代码又启动第二个 owned OpenOCD | 已修复旧实例未清完即重连的问题 |
| full-v2 | 连接初始化阶段 CMD_INFO failed，尚未执行 RTT/烧录 | 故障状态可独立于 RTT 采样存在 |
| hid-check | HID 诊断启动失败/DP 读取异常，仅约 379 样本/5 秒 | 在探针已失效状态下执行，不构成正常 HID 对照 |
| full-v3：完整快照末尾一次 ACK，60 秒 + 5 Hz 监视 | 59,855 样本；目标周期缺失增量 59；最大采样空档 59 ms；交付最长 144.66 ms；坏帧 0；IPC 缺失 0 | 全快照读取与延迟确认仍可使缓冲溢出，已进一步改为逐块确认 |
| full-v4-pause100：逐块 ACK + 主机暂停 100.68 ms | 故障前 54,367 样本，所有相邻目标时间差 1 ms；随后 USB 读取失败 | 暂停期间的缓冲读取通过；整轮稳定性未通过 |
| quirk60：4 KB + 启动配置 quirk，60 秒 | 59,905 样本；所有丢失/坏帧计数增量 0；交付最长 72.24 ms | USB 正常，采样连续 |
| quirk300-ui200-pause100：4 KB，300 秒 + 100.54 ms 暂停 | 299,443 样本；8 处索引空档，缺失 57 周期，最大 17 ms；目标写入失败增加 57；交付最长 480.82 ms | USB 正常；在约 194 秒的一段主机延迟中出现缓冲背压，促成增至 8 KB |
| final8k-auto180：8 KB + 正式 Agent 自动 quirk，180 秒 + 300.21 ms 暂停 | 179,719 样本；全部相邻索引时间差 1 ms；目标写入失败与三个主机丢失/坏帧计数增量 0；交付最长 302.18 ms | UI 设置 200 Hz、目标 1 kHz，intervalUs 始终 1000；自动启用/恢复兼容模式通过 |
| shared-cycles：真实 shared OpenOCD | 3 次 RTT 启停、切 SWD/RTT 与 Agent 关闭，原 quirk 都恢复 disabled，目标持续 running | Agent 未关闭 shared server，测试拥有者最后正常关闭 |
| final60：最新构建，默认 auto USB 后端，UI 1 kHz | 故障前 22,617 样本全部连续；确认 native 为 CMSIS-DAPv2 bulk、quirk enabled；约 23 秒 USB 读取错误；Agent 正常退出；OpenOCD 清理重试 142 次后正常退出 | 兼容模式仍有 USB 故障，验收未通过；复位管道后独立 DAP_INFO OUT 成功、IN 立即 Stall |
| hid-healthy60：恢复后的探针，HID + 自动 quirk，60 秒 | 59,894 样本；相邻目标时间均 1 ms；所有丢失/坏帧计数与目标写入失败增量 0；交付最长 40.14 ms | USB 和退出正常 |
| hid-healthy180-pause300：HID，180 秒 + 300.56 ms 主机暂停 | 179,680 样本；全部相邻目标时间 1 ms；所有丢失/坏帧计数与目标写入失败增量 0；交付最长 302.14 ms；墙钟约 998.18 Hz | 暂停时显示交付可停顿，但采样完整；USB 和退出正常 |
| project-hid-overflow500：实际项目配置，15 秒 + 500.52 ms 暂停 | 14,813 样本；目标写入失败、帧序缺失和周期缺失都增加 166，坏帧 0、IPC 缺失 0；两处间隔 166 ms / 2 ms；全部进程正常退出 | 超过约 340 ms 缓冲容量，真实缺失被报告；这是故意溢出测试 |
| shared-hid-cycles：真实 shared OpenOCD HID | 3 次 RTT 启停/源切换/Agent 退出，原设置恢复，服务器和目标仍运行；测试拥有者最终正常 shutdown | 共享生命周期通过；最后独立 USB bulk 小命令仍正常 |

full-v3 的连续 1 ms 样本三通道最大步长约 0.632 / 1.581 / 2.523，与生成的 100×1Hz、50×5Hz、20×20Hz 正弦波吻合。间隔跳跃处值也跳跃，不能用插值隐藏来宣称修复。

full-v4 首个卡住的 Agent 命令为 `read_memory 0x20000d74 32 30`（120 字节），Tcl 超时 2503 ms。native 原错误为 `error reading USB data`，之后 DP 重新检查失败。Agent 正常退出码 0，guardian 重试 80 次后 OpenOCD 正常退出码 0；当时 snapshot 剩余 120 字节未被确认。无 force termination。

对应 native 日志：`C:\Users\zhou_\AppData\Local\Temp\embedded-debug-tools\openocd-34828-16666-1791204825264754200.log`；guardian 同前缀 `openocd-guardian-34828-16666-1791204825264754200.log`。

独立 nusb 诊断：管道复位成功，DAP_INFO OUT 两字节完成，IN 在 0 ms 返回 `Stall`。nusb Windows 实现会把 `ERROR_GEN_FAILURE` 映射为这个枚举；它不足以证明设备明确回复了硬件 STALL。可以确定该请求在诊断时已完成为错误，而不是 CPU 迟迟未处理一个成功回调。

final8k-auto180 测试前，烧录/FLASH 校验期间目标已运行且尚无 RTT 消费者，目标丢弃累计值 638；测试开始和结束都为 638，不能把累计值当成稳态测试期间丢样。脚本在预热后开始统计。该轮墙钟交付速率约 998.41 Hz，目标周期时间轴为 1000 Hz；索引连续不代表已经校准物理时钟的绝对频率。

## 限制与后续定位

1. OpenOCD quirk 模式将待处理 SWD 包数限制为 1，运行时命令确实影响队列；它已接入正式 RTT 路径，但 final60 已证明不能消除 USB 失效。[对应版本 OpenOCD 源码](https://raw.githubusercontent.com/openocd-org/openocd/e5888bda3/src/jtag/drivers/cmsis_dap.c) 精确根因需要 USB ETW 与原始传输状态进一步定位。此前 hid-check 在失效状态下执行，不能用于判断正常探针下的 HID 稳定性；恢复后 HID 两轮已通过。
2. 缓冲容量有限，超过约 340 ms 的完全停止消费仍应如实报告丢样，不能插值或压缩时间轴。其他目标应按 RAM 预算、通道数和采样率选择容量。
3. 未升级固件的旧 TYPE 01 帧只能保留兼容接收，不能恢复真实目标漏采周期；新帧需要同时更新 Agent 与固件。UART 未进行真机测试。

## 构建与交付

Rust workspace 80 项测试通过（debug-core 19、ELF 5、monitor 47、模拟集成 8、SVD 1）；插件 145 项测试通过；固件 producer mock 和 4 个 guardian 假服务生命周期场景通过，包含 stderr 读端关闭。独立固件构建与 FLASH 读回校验通过。最终发布包：`release/embedded-debug-plugin-V1.2.60-standalone.zip`，内含本次 Agent；普通 zip 不含 Agent。

Standalone SHA256：`d541e164189a45154f2db4245f7b202d2cfd0657ef4285e8471eadfbc04522da`；8,906,373 字节。包内 Agent 与本轮真机 release Agent 的 SHA256 一致：`c289491f65e5e1eba07845a2771855732b7919a004227798a9d6dc8128f273b4`。

测试工程 CLion 当前引用的 `E:\Software\Develop\Embeded\rust_tools\Embedded_tools-rust\user_configs\stm32g4_daplink.cfg` 已加入 `cmsis-dap backend hid`；原文件备份在 `tmp/rtt-fix-20261005/stm32g4_daplink.before.cfg`。实际配置通过 `--cfg` 的 owned wrapper 进行了 500 ms 故意溢出复测。配置副本保存在 `examples/edt-rtt/openocd-stm32g4-hid.cfg`。这项配置只适用于支持 HID 兼容接口的探针；没有把所有项目或 Agent 的默认 USB 后端强制改为 HID。

固件已在真实测试工程应用，main.c 补丁与 EDT 源码副本保存在 `examples/edt-rtt`。安装插件包仍需 CLion 重新加载，新 Agent 不会替换正在运行的旧 V1.2.59 进程。本轮保留了原有 CLion Agent，不修改其会话。修改尚未提交 Git。
