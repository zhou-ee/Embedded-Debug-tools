# RTT 示波目标端示例（V1.2.60）

这四个 `edt_*.cpp/h` 是已应用到 `E:\Software\Develop\Embeded\Pack\g4_tool_test\edt` 的 C++17 封装副本（保留 `extern "C"` 兼容入口）。这里不另行复制 SEGGER 官方库。帧协议见 `docs/protocol-scope-stream.md`。

## 集成

1. 使用 SEGGER RTT 官方库，配置 `SEGGER_RTT_MAX_NUM_UP_BUFFERS >= 3`。
2. 将本目录的四个 `edt_*.cpp/h` 加入固件工程，包含路径中加入 SEGGER RTT 头文件目录。
3. 启动时调用一次 `edt_rtt_init()`，随后调用 `edt_scope_init(1000, 3)`。不要在后续日志初始化中再次调用 `SEGGER_RTT_Init()`。
4. 每个采样周期填入三通道，并传入与数据生成对应的同一个 tick：

```c
const uint32_t sample_ms = HAL_GetTick();
const float t = (float)sample_ms * 0.001f;
edt_scope_set_channel(0, 100.0f * sinf(2.0f * M_PI_F * t));
edt_scope_set_channel(1, 50.0f * sinf(2.0f * M_PI_F * 5.0f * t));
edt_scope_set_channel(2, 20.0f * sinf(2.0f * M_PI_F * 20.0f * t));
edt_scope_task(sample_ms);
```

实际信号应在采样完成时填入值。此示例基于 HAL 1 ms tick，只支持 1..1000 Hz，且主循环漏掉的周期会如实显示为空档。更高频或严格定时需要定时器/DMA采样，并用相应硬件时间基准生成采样序号。

`g4-main-sampling.patch` 保存了此次测试工程 main.c 的同 tick 修改。这里的 API 面向主循环单一写线程；如果从多个 ISR/线程写同一个通道，需要另外序列化，不能直接照搬。

## 缓冲和诊断

channel 1 `EDT_SCOPE` 为 8192 字节，channel 2 `EDT_LOG` 为 512 字节，channel 0 为 Terminal。三通道批量帧为 60 字节，示波缓冲在 1 kHz 下约可承受 540 ms 主机停顿。主机逐读块确认已消费字节。集成到其他目标时应按 RAM 预算与采样率调整容量。

RTT 的固定通道和动态选择都使用四样本批量帧。三路 4 字节变量每帧 60 字节，1 kHz 下波形帧约占 15 KB/s。动态选择由 Agent 直接发送 SELECT，使用新 Agent 时须烧录支持批量帧的固件。

`edt_rtt_init_status == 0` 表示额外缓冲配置成功。`edt_scope_dropped_frames` 和 `edt_log_dropped_frames` 分别记录写入失败的整帧；包含 CONFIG 写入失败。上位机的 `edtSamplesLost` 还会统计主循环错过的采样周期，两者含义不同。

## UART 链路（g4_tool_test 已启用；V1.2.85 起上行跟随主机活动链路）

`edt_uart.cpp/h` 基于 `PYRo/Peripheral/UART/pyro_uart_drv.{h,cpp}`（G4 裸机适配版，
架构复用自 PYRo-wl：静态映射 ISR 路由 + 多协议 RX 回调链 + IDLE 不定长接收；
原版为 H7+FreeRTOS+DMA 双缓冲）。**关键坑：ReceiveToIdle_IT 只挂外设中断，
NVIC 的 `USART1_IRQn` 使能必须由驱动自查完成——缺失时 RX 字节滞留 RDR 并
ORE 溢出，下行通路全断且无任何报错**（真机实测复现过）。`edt_uart.c`（C 版）
已由 `edt_uart.cpp` 取代。

`edt_uart.cpp/h` 提供 UART 链路，使用原有的单点示波帧和独立帧序号。`edt_uart_init(&huart1)` 绑定实例。
**上行跟随主机活动链路**（V1.2.85）：目标跟踪下行帧来源（`host_link`），上行帧（SCOPE/CONFIG/LOG）只发主机当前链路——主机在 RTT 时 UART 静默、反之亦然；未收到任何主机帧前双路发发现帧（旧"双路镜像任选消费"语义已废）。
**下行通路**（V1.2.77）：主机的 SELECT/HEARTBEAT 帧经 PYRo 驱动 ISR 回调只入环形缓冲（多协议回调链运行在中断上下文，必须轻量——在 ISR 里解析/外发会在 1KB 主栈上溢出并冻结目标，且 RTT 写与主循环互锁；真机实测复现），`edt_uart_poll_control()` 由 `edt_scope_task` 在主循环任务态排空并喂控制解析器。`pyro_uart_drv` 的 `poll_rx` 顺带补挂因 HAL 锁被阻塞 TX 占用而失败的接收重启（ISR 内重挂返回 BUSY 时置 pending，绝不让 RX 静默死亡）。`send_frame` 的"发送成功"语义为活动链路接受即可——不能被非活动链路（SKIP）否决 CONFIG 首发与 config_dirty 重试，否则任务在 CONFIG 门停摆、示波帧永不发出（真机实测复现）。g4_tool_test 经 CubeMX 启用 USART1：PA9=TX、PA10=RX，921600 8N1；三通道 f32@1kHz 占用 921600 波特容量的 78%，更多通道需降频或提高波特率。注意：UART 下行仅承载示波链路（SELECT 只含示波目标；V1.2.81 起监视链路不走 UART，监视值需 SWD/RTT 调试通路）。

**停止与换源语义（V1.2.83/86）**：停止采样=主机先经**当前链路**发空选择（generation+1）再断链，目标 `ch_count=0` 停采；换源=先经**原链路**发停止指令（失败有界重试仍走原链路），新链路首条 SELECT 恢复采样。

**主机保活心跳（V1.2.84，RTT/UART 下行统一）**：主机每 2s 发零载荷 `12` HEARTBEAT 帧（RTT 走 EDT_CTRL 环，UART 走 COM）；目标 6s 无任何下行帧（心跳/SELECT）即判定断连——停止采样并完全静默（含 CONFIG/LOG），SELECT 到达即恢复。停止采样=主机先发空选择再断链。

## 地址校验与变量读取

`edt_scope_address_valid` 的 weak 默认实现只放行 STM32G431 的主 SRAM（0x20000000..0x20008000，32KB）与内部 FLASH。换板或使用 CCM SRAM（G4 为 0x10000000 起）时必须按目标内存映射覆写该函数，否则变量会被固件以 CONTROL_ERROR 2（内存范围）拒绝。`edt_scope_read_target` 对对齐的 1/2/4 字节使用原子宽度读取防止撕裂；32 位机不存在无写方配合的原子 64 位读，8 字节变量当前可能读到撕裂值，依赖防撕裂的场合应覆写该函数（如屏蔽中断或双缓冲+序号）。修改本目录源码后建议运行 `python scripts/edt_arm_syntax_check.py` 用真实交叉工具链做语法检查——宿主 gcc 通过不代表目标工具链通过。

## OpenOCD 兼容配置

`openocd-stm32g4-hid.cfg` 是本轮测试探针的 HID 配置副本；已在三通道 1 kHz 下通过 60 秒、180 秒（含 300 ms 主机暂停）测试与三次共享服务器启停。测试工程正在使用的 board config 已加入 `cmsis-dap backend hid`，会在下一次启动 OpenOCD 时生效。该探针的 USB bulk 路径即使启用 quirk 仍会偶发失效，HID 用于规避此路径，精确 bulk 根因尚未定位。此配置要求探针支持 HID 兼容接口；其他设备应使用自身支持的配置。

## 离线测试

在仓库根目录运行（需要 C++17 编译器）：

```powershell
g++ -std=gnu++17 -Wall -Wextra -Werror -I examples/edt-rtt examples/edt-rtt/edt_scope.cpp examples/edt-rtt/tests/scope_stream_test.cpp -o tmp/scope_stream_test.exe
./tmp/scope_stream_test.exe
```

测试用模拟传输检查整帧写入、CONFIG 重试、周期缺样、采样频率、独立帧序号、批量帧有效位与回绕，以及 UART 单点帧。
