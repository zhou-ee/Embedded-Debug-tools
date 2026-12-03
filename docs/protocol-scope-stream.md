# EDT Scope Stream 协议 v1（RTT / UART）

V1.2.60 保留原帧头，并增加带目标采样序号的 `0x05` 帧。Agent 兼容旧 `0x01` 帧；旧格式无法区分目标漏采与主机交付延迟。UART 共用解码器，当前未做 UART 真机验收。

## 帧格式

所有多字节字段均为小端。

| 偏移 | 字节数 | 内容 |
| --- | --- | --- |
| 0 | 2 | SYNC：`A5 5A` |
| 2 | 1 | TYPE |
| 3 | 1 | SEQ：每个物理传输通道独立递增，按 256 回绕 |
| 4 | 2 | LEN：payload 长度，主机上限 1024；示例固件上限 200 |
| 6 | LEN | payload |
| 6+LEN | 2 | CRC-16/CCITT-FALSE，初值 `FFFF`，计算 TYPE 至 payload |

| TYPE | payload |
| --- | --- |
| `01` SCOPE（兼容） | M 个 `f32`，按配置通道顺序排列 |
| `02` CONFIG | M（1 字节，1..8）、采样率 Hz（u32）、保留 3 字节 |
| `04` LOG | UTF-8 文本 |
| `05` SCOPE_INDEXED | 目标采样周期序号（u32）、M 个 `f32` |
| `06` SCOPE_RAW | 目标采样周期序号（u32）、generation（u32）、按配置通道顺序的原始字节 |

EDT_CTRL 下行流激活（CONFIG v2，带地址与 generation）时目标发送 `06`；generation 随帧携带，宿主据此拒绝旧会话样本。无下行流的旧固件发送 `05`（不校验 generation）。

`03` 为上行保留类型（未使用）。SEQ 按尝试发送的帧递增，包括写入失败的帧；同一通道的 CONFIG 也占用 SEQ。示例将 CONFIG/SCOPE 放在 channel 1 `EDT_SCOPE`，LOG 放在 channel 2 `EDT_LOG`。Terminal channel 0 留给普通 RTT 文本。

### `12` HEARTBEAT（主机→下位机，V1.2.84 起统一 RTT/UART 下行）

零载荷帧（SYNC/TYPE=12/SEQ/LEN=0/CRC）。主机每 **2s** 一拍，经各自下行链路发送：RTT 走 EDT_CTRL 下行环，UART 走 COM 口。目标侧超过 **6s**（3 拍+裕量）无任何下行帧（HEARTBEAT/SELECT 均算主机活动）即判定主机断连：停止采样并**完全静默**（SCOPE/CONFIG/LOG 一并停止，配置保持），收到 SELECT/心跳即恢复。这保证引擎崩溃/拔线/断连后目标不会无限空发——与"上位机发指令、下位机才发送"的模型闭环。

**上行链路跟随（V1.2.85）**：目标跟踪主机活动链路（下行帧从 RTT 环来=RTT，从 UART 来=UART），上行帧（SCOPE/CONFIG/LOG）只发当前活动链路（从未收到主机帧前双路发发现帧）。换源/停止后旧链路立即静默；主机断连 6s 后连空闲 CONFIG/LOG 也一并静默；周期 CONFIG 重发仅在采样进行时保留（空闲时选择变更只应答一次）。

## 目标端写入与采样

整帧组装后只调用一次 `SEGGER_RTT_Write`，使用 `SEGGER_RTT_MODE_NO_BLOCK_SKIP`。环形缓冲不足时丢弃整帧，不能分别写头、数据、CRC，否则可能留下半帧。RTT 初始化和额外通道配置只执行一次；再次调用 `SEGGER_RTT_Init` 会清掉额外通道。

CONFIG 首次写入失败则重试；示例每秒重复 CONFIG，方便重新连接的主机取得采样率。周期 CONFIG 不重置目标采样序号。首次成功 CONFIG 建立采样起点；第一个样本在下一采样周期发送。

示例 `edt_scope_task(now_ms)` 以时间基准计算采样周期序号。主循环错过周期或整帧写入失败后，序号仍按真实时间推进，不补造历史样本。必须用同一次 `now_ms` 生成本次数据并调用 task。裸机示例采用 1 ms HAL tick，支持 1..1000 Hz。通过 `vTaskDelayUntil` 周期唤醒的 FreeRTOS 任务应使用同一个调度 tick，并按其频率换算为毫秒。在 1 kHz 系统节拍下可直接传入 `xTaskGetTickCount()`。独立的 HAL 定时器与 RTOS tick 在调试恢复后可能改变相位，导致重复观察同一毫秒并跳过下一个序号。更高采样频率需要定时器或更精细的时间基准。

三通道索引帧为 24 字节；8192 字节 RTT 缓冲可保存约 341 个样本，即 1 kHz 下约 340 ms（CONFIG 会略减小余量）。缓存能力有限，长时间停止消费仍会丢样。

## 主机读取与时间轴

主机校验完整 16 字节 RTT 签名、通道数、描述符长度、缓冲长度、地址范围和 WrOff/RdOff；WrOff、RdOff 都是 32 位有界偏移。优先匹配命名通道，兼容 channel 0 混合帧流；同一个物理通道只有一个消费游标与解码器。

宿主是 RdOff 的唯一写者，但外部消费者（如 CLion 的 RTT 控制台）也可以移动它，因此 RdOff 变化本身不足以判定会话状态。每次轮询把 WrOff/RdOff 一次读出：RdOff 前移或数值变小但非零（外部消费者跨环尾回绕，如 1000 → 20）均跟随其游标不重建；RdOff 归零（宿主游标非零）需要会话证据裁决——下行 EDT_CTRL 通道的 WrOff 由宿主独占写入，等于免费的会话代次计数器：基线（attach 时读取、每次下发后更新）与当前值不一致即判定目标重启，在读取任何环内数据之前丢弃 poller 走重建，否则一圈陈旧帧会被当作当前样本交付；一致则视为外部消费者恰好消费到环尾回绕，跟随其游标。无下行通道（旧固件）时无证据可查，保守按重启处理。重启后旧索引基准一律作废，避免新会话早期索引与旧基准相同被误判为重复样本；经游标跟随绕过的重启盲区由 generation=0 CONFIG（宿主永不下发 0）兜底。显式 Reset 由 Agent 主动丢弃 poller 与索引基准，不依赖该检测。

从描述符 RdOff 接续读已有数据。每次先快照 WrOff，再以不超过 256 字节的读块读取该快照，包括跨环末端的数据。每块读取成功后立即以一次 32 位写确认 RdOff，给仍在采样的目标释放空间；不能等大批积压数据全部读完才确认。读失败或确认失败不提交失败块的游标和解码器状态；成功的前缀帧仍交付，跨块半帧保留待下一次读取。独立日志读取失败不能丢弃已经确认的示波帧。

示波主机轮询间隔为一次读取完成后约 2 ms；独立日志间隔 50 ms。等待时允许线程睡眠，采样在目标端进行。数据按约 33 ms 批次发送到前端，交付时间与目标采样时间分别统计。

支持该命令的 OpenOCD 在 RTT 采集期间启用 CMSIS-DAP quirk（单个在途 SWD 包），保存原设置并在正常停止采集、切换源或断开时恢复。其他探针/旧版不支持该命令时跳过设置。这是兼容缓解手段，不能保证消除 USB 故障；测试探针的 bulk 路径在 quirk enabled 时仍发生过失效，当前工程使用已通过复测的 HID 兼容接口。缓冲负责吸收主机读取延迟，USB 故障需单独诊断。记录见 `docs/reviews/2026-10-05-rtt-scope-fix.md`。

停止事务与数据源/poller 生命周期解耦：切换数据源只销毁主机读取，目标端仍在采样，因此停止失败时 Agent 保留控制通道描述符，借仍存活的后端以 250ms 节流有界重试（8 次后放弃并告警）。停止意图不跨会话存活：断开、显式 Reset 作废 pending；任何成功送达的选择帧（无论空/非空）同样取代旧的停止意图——下行环后写的帧生效，否则切回数据源、新配置确认后残留重试会把恢复的采样再停一次。断开后没有传输通道，重连后的新选择会重新配置目标。

时间轴以首样本主机时刻为相对锚点，按目标序号增量 / CONFIG 采样率推进。主机迟读但缓存完整时不会产生采样空档；目标序号跳跃会保留真实空档。重复序号丢弃，u32 回绕正常展开，目标重启保持时间轴单调。该序号不能检测目标采样时钟自身停止推进的时间，精确物理时间需独立硬件时钟。

采集开始后先用 150 ms 排空采集前积压的旧样本，CONFIG 仍正常解码；随后才锚定本次采集的时间轴。录制期间的真实缺失不会被该启动处理掩盖。

RTT 推送的采样率有 1000、500、200、100 Hz 四档，分别对应 1、2、5、10 ms。旧配置的任意频率归到最近一档，等距时取较低档。UART 仍支持 1–1000 Hz 整数，SWD 支持 1–5000 Hz 的主机轮询频率。

RTT / UART 通过 `SELECT` 下发采样率。改频会下发新配置代次，`scopeData.intervalUs` 使用目标在 `CONFIG` 中回报的生效采样率。没有下行控制的旧固件使用自身的采样率。前端 `seq0` 只统计 Agent 发出的样本，用于检查主机到 UI 的消费完整性。

`scope_perf` 提供 `edtRateHz`、`edtFramesLost`（8 位 SEQ 模 256，跨越整圈时不完整）、`edtSamplesLost`（目标 u32 索引缺失）、`edtBadFrames`（CRC/LEN 错误）、`edtSlowDrains`（单次排空超过 25ms 的次数，观测背压）、`edtStopPending`（停止帧尚未送达）。目标端另有 `edt_scope_dropped_frames`、`edt_log_dropped_frames`、`edt_rtt_init_status` 可通过 ELF 查看。

RTT 面板用 `edtRequestedRateHz` 和 `edtConfirmedRateHz` 区分请求与生效值。当前配置还未确认时，`edtConfirmedRateHz` 为 `null`。`edtScopeBadFrames` 和 `edtScopeSlowDrains` 仅统计示波读取，`scopeBindingGeneration` 用于排除旧绑定的诊断。目标索引缺口、传输帧缺口和无效帧可能重叠，Agent 到插件的 IPC 样本缺口单独统计。

## 交互模型（RTT 与 UART 下行统一，V1.2.82–86 定型）

| 事件 | 主机行为 | 目标行为 |
|---|---|---|
| 上电 | — | 静默（仅双路发现帧：CONFIG/LOG 空闲输出） |
| 开始调试 / 用户显式开始采样 | 连接引擎 → SELECT（变量地址/大小/频率） | 开始采样，只往主机活动链路发送 |
| 保活 | HEARTBEAT 每 2s（当前链路） | 6s 无任何下行帧 → 停采并完全静默 |
| 停止采样 | 空选择（当前链路）→ 断链 | `ch_count=0` 停采；链路 6s 后全静默 |
| 换源 | 经**原链路**发停止指令（重试绑定原链路）→ 新链路首条 SELECT 恢复 | `host_link` 随下行帧来源翻转，旧链路立即静默 |
| 主机崩溃/拔线 | （无法发送） | 6s 心跳超时自停——目标永不无限空发 |

## 示例与验收

实际 API 见 `examples/edt-rtt/edt_scope.h`：`edt_scope_init(rate_hz, count)`、`edt_scope_set_channel(index, value)`、`edt_scope_task(now_ms)`、`edt_log_send(text)`。

`scripts/rtt_scope_retest.py` 使用发布 Agent 与真实 OpenOCD，记录目标时间、批次交付时间、帧序、计数和清理状态。验收应检查采样索引空档及目标丢弃计数，不能仅凭均匀的主机计数时间轴认定零丢样。可用 `--pause-ms 100` 验证缓冲承受主机暂停；用超过缓冲时长的暂停检查真实丢样是否仍被报告。
