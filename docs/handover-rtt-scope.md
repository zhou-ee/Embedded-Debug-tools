# RTT 示波交接（V1.2.60，2026-10-05）

> ⚠️ 本文档是 V1.2.60 时点的历史快照。UART/RTT 链路语义此后大幅演进
> （V1.2.77–86：ISR 轻量化、停止/换源/心跳统一、上行链路跟随），当前
> 权威描述见 [protocol-scope-stream.md](protocol-scope-stream.md) 的
> 「交互模型」一节与 [examples/edt-rtt/README.md](../examples/edt-rtt/README.md)；
> 版本明细见仓库根 CHANGELOG.md。

当前工作已修复主机 RTT 读游标/环回绕/多消费者/解码/确认、固件整帧写入与缓冲布局，以及 owned OpenOCD 的退出/重连风险。USB bulk 在 quirk 已启用时仍有运行中故障，精确根因未解决。当前工程已备份并改用 HID 兼容接口：60 秒 / 180 秒测试通过，后者有 179,680 个连续样本，包含 300.56 ms 主机暂停，目标丢弃计数没有增加；共享 HID 的三次启停也通过。区分已修复的 RTT 代码问题、当前可用的 HID 规避方案和仍未定位的 bulk 故障。

详细证据、修改文件、测试结果与限制见 [修复和复测报告](reviews/2026-10-05-rtt-scope-fix.md)。协议见 [EDT Scope Stream](protocol-scope-stream.md)，目标端副本见 [examples/edt-rtt](../examples/edt-rtt/README.md)。

## 接手前必须了解

- 后端 OpenOCD、STM32G431、三通道 1 kHz；固件工程 `E:\Software\Develop\Embeded\Pack\g4_tool_test` 已应用修复并完成烧录/逐字节 FLASH 读回。
- CLion 该工程的 board config 为 `E:\Software\Develop\Embeded\rust_tools\Embedded_tools-rust\user_configs\stm32g4_daplink.cfg`，已加入 `cmsis-dap backend hid`；原文件备份在仓库 `tmp/rtt-fix-20261005/stm32g4_daplink.before.cfg`。支持 HID 接口的该探针已通过测试，其他探针不要盲目套用。
- 原交接把客户端 socket 10054 推断为 Agent abort，并声称 catch_unwind 能兜住底层 abort，这两项均缺乏依据。原日志实际含正常引擎关闭与退出。新的真机 USB 故障发生在 Agent 请求关闭之前，正常 shutdown 后仍需重插探针。
- 旧按收到帧数递增的时间轴会隐藏真实漏采。使用 TYPE 05 目标周期索引和 `edtSamplesLost`，不要通过插值/重铺时间把空档抹掉。
- 最终 RTT 8192 字节缓冲三通道约能承受 340 ms 暂停；此前 4 KB 在 5 分钟长测中仍发生 57 次写入失败。主机必须逐块读取后及时更新 RdOff；等待整批读完再 ACK 在真机仍产生过 59 ms 缺失。
- 不允许全局 taskkill OpenOCD，也不要让 Agent 死亡自动强杀 owned OpenOCD。共享 CLion OpenOCD 只关闭自己的 socket。guardian 会等待 native USB 超时结束后正常 shutdown，重连应等旧 owned 实例退出。

## 主要源码

- `agent/crates/monitor/src/edt_source.rs`：签名、描述符、环读取、逐块 ACK、帧解码与采样索引时钟。
- `agent/crates/monitor/src/lib.rs`：EDT 数据源分发、CONFIG 频率、真实空档、源切换与错误处理。
- `agent/crates/debug-core/src/openocd.rs`：Tcl、致命错误传播、owned/shared 生命周期、清理期间禁重连。
- `agent/crates/debug-core/src/openocd_guardian.rs`：独立进程守护，拥有者 token 校验，父进程死亡/管道 EOF 后正常关闭。
- `plugin/.../agent/AgentClient.kt`：socket EOF + 后台等 Agent 正常退出。
- `examples/edt-rtt/`：四个固件源文件、main.c 同 tick 补丁、producer mock、HID 配置副本。
- `scripts/rtt_scope_retest.py`：真实发布 Agent/OpenOCD 记录，可选择暂停 Agent、读取目标计数、指定 USB bulk/HID 或 `--cfg` 实际工程配置；失败保留部分样本与错误。
- `scripts/test_rtt_shared.py`：真实 shared server 的三次启停/源切换/Agent 退出，支持 `--cmsis-backend hid`。
- `scripts/test_openocd_guardian.py`：四个假进程场景，包含 stderr 读端关闭，不接触真实 USB。
- `agent/crates/debug-core/examples/usb_transport_probe.rs`：只测 DAP_INFO/DISCONNECT，不访问目标内存；当前诊断针对测试探针 interface 4。

## 下一步

先安装 V1.2.60 Standalone 并重新加载 CLion，让正式插件使用新 Agent；本轮没有结束正在运行的旧插件进程。复测可运行 `python scripts/rtt_scope_retest.py --seconds 180 --watch --cmsis-backend hid --pause-ms 300 --output tmp/rtt-fix-20261005/hid-next`。正式 Agent 在 RTT 采集时自动启用 quirk，正常停止/切换/断开时恢复原状态，但它无法消除 bulk 故障。OpenOCD 原始日志在 `%TEMP%\embedded-debug-tools`，逐次启动独立命名；将错误前后上下文与目标帧序一起留存。后续应做 HID 更长运行或取得 USB ETW，勿将三分钟通过写成永久稳定保证。

已验证 300 ms 暂停、UI 200 Hz/目标 1 kHz 的 intervalUs 一致性、bulk/HID 各 3 次共享服务器启停和源切换。实际项目配置的 500 ms 故意暂停产生 166 个缺失周期，目标计数/主机帧序/采样索引一致，坏帧为 0。UART 未接真机，不得宣称验收通过。

所有修改尚未提交 Git。发布包为 release/embedded-debug-plugin-V1.2.60-standalone.zip。Rust 80 项与插件 145 项测试通过；使用新 TYPE 05 帧需要更新固件。
