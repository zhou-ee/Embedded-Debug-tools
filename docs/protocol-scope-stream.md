# EDT Scope Stream 协议 v1（UART / RTT 共用帧格式）

状态：**规格定稿，实现中**（agent host 侧 + 下位机固件侧均按此实现）。
目标：示波采样数据除 SWD 轮询外，增加 RTT 与 UART 两种推送式数据源——
目标机主动发送，主机解帧后复用现有 scopeData 事件流（前端 SampleSeries
零改动）。

## 1. 传输层

| 传输 | 特性 | 对帧格式的要求 |
| --- | --- | --- |
| RTT channel 1（名 `EDT_SCOPE`，flags=SKIP_IF_FULL） | 有序、无损坏，主机 DAP 轮询 RAM 环形缓冲可能因停顿丢失整段 | seq 可检测丢段，CRC 可省但保留统一处理 |
| UART（默认 921600 8N1，G4 可到 2M+） | 可能噪声/半帧/断线重连 | 强制 CRC + 同步头扫描 |

## 2. 帧格式（小端）

```
偏移  长度  字段
0     2     SYNC   = 0xA5 0x5A
2     1     TYPE
3     1     SEQ    目标机自增（回绕），主机据此检测丢帧
4     2     LEN    PAYLOAD 字节数（≤ 1024）
6     LEN   PAYLOAD
6+LEN 2     CRC16  CRC-16/CCITT-FALSE，初值 0xFFFF，计算范围 TYPE..PAYLOAD
```

## 3. 帧类型

- `TYPE=0x01 SCOPE`：PAYLOAD = M × f32 LE（M=当前通道数，由 CONFIG 声明；
  通道顺序 = CONFIG 固定顺序；无独立时间戳——主机按收到批次 + CONFIG
  声明的标称采样率推算，下位机时间轴功能沿用 SWD 路径的 tick 通道方案）
- `TYPE=0x02 CONFIG`：PAYLOAD = [M(1B)] [sample_rate_Hz(4B LE)] [保留(3B)]。
  上电后与通道数变更时发送；主机收到后重置通道语义
- `TYPE=0x03 HEARTBEAT`：PAYLOAD 空——固件在无新样本时周期发送（≥1Hz），
  供主机判活与自动波特/连接状态显示

## 4. 主机行为

- 解帧状态机：SYNC 扫描 → 定长头 → LEN 校验（≤1024，防坏帧巨型分配）→
  CRC 校验；任一步失败回到 SYNC 扫描并计数坏帧
- SEQ 丢帧：跳变量 = 目标机 SKIP_IF_FULL 丢弃的段数，记入 scopeTransportLost
- RTT 控制块定位：RAM 扫描 `SEGGER RTT\0\0\0\0\0\0` 签名（对齐 4，
  优先扫描段首 64KB），或用户在 UI 固定地址；读 CB 头校验 cb_name/最大通道
- 主机轮询节奏：RTT 每引擎循环读一次 WrOff（2B）+ 按需读环体——
  停顿容错 = 环大小 / 样本帧大小

## 5. 下位机 API（edt_scope 模块，C11，可移植）

```c
void edt_scope_init(uint8_t transport);          // EDT_SCOPE_RTT / EDT_SCOPE_UART
void edt_scope_set_channels(const float* ch, uint8_t m);  // 每采样周期填充
void edt_scope_task(void);                       // 主循环调用：按 rate 发送
// RTT 路径：edt_rtt_write（最小 RTT host 接口，控制块由链接脚本/运行时放置）
// UART 路径：HAL_UART_Transmit_DMA/阻塞，发送失败即 SKIP（不阻塞控制环）
```

## 6. 验收口径

各源 1kHz 三通道对比 SWD 基线（scripts/accept_stability.py 同标准：
30s 内 >2 拍漏采样 ≤10）；UART 拔线重连 ≤2s 恢复；RTT 人为停顿主机
（调试断点）后 SEQ 丢帧可检测且 UI 分列显示。
