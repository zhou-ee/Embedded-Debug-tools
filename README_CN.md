<div align="center">

# Embedded Debug Tools for CLion

**专为 JetBrains CLion 打造的嵌入式高速无干扰实时变量监视（Live Variable Watch）、实时示波器（Oscilloscope）与外设寄存器实时监视（Register Live Watch）调试套件。**

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![CLion](https://img.shields.io/badge/CLion-2026.2%2B-green.svg)](https://www.jetbrains.com/clion/)
[![Rust](https://img.shields.io/badge/Rust-Stable-orange.svg)](https://www.rust-lang.org/)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0%2B-purple.svg)](https://kotlinlang.org/)
[![Platform](https://img.shields.io/badge/Platform-Windows%20%20(Linux%20%7C%20macOS%EF%BC%9A%E9%9C%80%E8%87%AA%E8%A1%8C%E7%BC%96%E8%AF%91%20Agent)-lightgrey.svg)]()

[**English Documentation**](README.md) | [**版本演进日志 (CHANGELOG)**](CHANGELOG.md) | [**深度架构与交接文档 (HANDOVER)**](HANDOVER.md)

</div>

---

## 🚀 核心特性总览

- **⚡ 高速无干扰实时变量监视（Live Variable Watch）**：
  - 支持在目标 MCU 运行态（无需断点打断）以 **2Hz、5Hz、10Hz、15Hz** 高速采样全局变量与静态变量；
  - 完美支持多层嵌套结构体成员链（如 `g_motor.state.position`）、数组下标（如 `data[0].val`）以及运行态动态指针展开（如 `g_chassis_ptr->speed`）；
  - 数值变动实时高亮展示，支持 HEX/十进制/二进制切换与双击实时修改变量值。
- **📈 实时数字示波器（Oscilloscope）**：
  - 依托底层高速传输通道，采样率最高可达 **1,000Hz (1kHz)**；200Hz–1kHz
    全区间满足稳定性标准（30 秒内超过 2 拍的漏采样 ≤10 次）；
  - 支持多通道波形同屏渲染、视窗水平/垂直无级缩放与拖拽、时间/幅值双光标差值测量；
  - **四种曲线显示策略**（独立下拉随时切换）：连线（缺样维持原值）、
    散点、阶梯（step-after）、平滑（二次中点）；
  - **变量横轴**：可直接使用固件 tick 等变量的原值作为横坐标，无符号变量支持回绕。该变量会从曲线中隐藏；
  - UI 实时显示**缺样 / 空档 / 丢帧**三路独立计数（引擎缺拍与传输丢帧
    可分辨，seq 序号闭环验证）；
  - 支持一键导出 CSV 离线原始数据集，方便 MATLAB、Python 深入分析。
- **🧠 CLion 原生表达式求值（Evaluation Watch）**：
  - 复杂 C 表达式（强转、函数调用如 `pyro::wl_chassis_t::instance()`）在断点期经平台 API **复用 IDE 自带的 GDB** 进程内求值——不新起 GDB、不占用 3333 端口；
  - 指针结果**自动升级为固定地址实时监视**：求值地址在运行态按常规内存读取链路持续采样，下次断点自动重求值刷新地址。
- **🔍 CMSIS-SVD 外设寄存器实时监视（Register Live Watch）**：
  - 高性能纯 Kotlin SVD 解析引擎，实测解析 STM32G4 完整外设定义（~2MB）耗时 < 25ms；
  - 智能外设树展示，支持每个寄存器单独勾选实时采样复选框（节约 SWD 总线带宽）；
  - 寄存器位段（Bitfield）实时切片展示、枚举描述映射，支持寄存器与位段直接写值；
  - 根据工程目录、CubeMX `.ioc` 文件及 CMake 定义智能自动匹配芯片 SVD 文件，开箱即用。
- **🛡️ 零干扰协同与高可靠内存安全**：
  - **OpenOCD 协同架构（Attach-Only）**：通过 OpenOCD Tcl RPC（默认端口 6666）与 CLion 原生 GDB 调试会话和谐共存，不抢占物理硬件探针所有权；
  - **硬件级字节撕裂（Torn Read）防护**：32 位原子字对齐读取，在采集流中自动重构并发写竞争导致的 IEEE-754 浮点毛刺；
  - **底层绝对地址边界校验**：严格拦截低于 `0x1000L` 的非法相对偏移，彻底杜绝野指针崩溃。

---

## 🏛️ 系统架构设计

本项目采用前后端分离的 **Monorepo** 架构：

```
                      ┌───────────────────────────────────────┐
                      │          JetBrains CLion IDE          │
                      │   (Embedded Debug Plugin - Kotlin)    │
                      └───────────────────────────────────────┘
                             │                     │
              实时变量监视 UI│                     │外设寄存器 & 示波器
              树形结构 / SVD │                     │波形渲染引擎
                             ▼                     ▼
                      ┌───────────────────────────────────────┐
                      │       AgentService (IPC Client)       │
                      └───────────────────────────────────────┘
                                         │
                                         │ 本地 TCP JSON-RPC
                                         │ (127.0.0.1, 随机端口)
                                         ▼
                      ┌───────────────────────────────────────┐
                      │    embedded-clion-agent (Rust Daemon) │
                      └───────────────────────────────────────┘
                             │                     │
               ┌─────────────┴┐                   ┌┴────────────┐
               │                                                │
               ▼                                                ▼
  ┌──────────────────────────┐                    ┌──────────────────────────┐
  │    elf-info & monitor    │                    │        debug-core        │
  │  - DWARF 符号表索引(gimli)│                    │  - OpenOCD Tcl RPC:6666  │
  │  - 1kHz 节拍调度采样引擎  │                    │  - probe-rs 底层探针驱动 │
  │  - 字节撕裂毛刺过滤器    │                    │  - Sim 仿真测试后端      │
  └──────────────────────────┘                    └──────────────────────────┘
               │                                                │
               └───────────────────────┬────────────────────────┘
                                       │
                                       │ SWD / JTAG 硬件物理总线
                                       ▼
                      ┌───────────────────────────────────────┐
                      │           目标单片机 (Target MCU)     │
                      │   STM32 / Cortex-M0/M3/M4/M7/M33...   │
                      └───────────────────────────────────────┘
```

---

## 📦 仓库目录组织

```
Embedded Debug tools/
├── plugin/               # 前端 CLion 插件工程 (基于 Kotlin / IntelliJ SDK, V1.2.111)
│   ├── src/main/kotlin/  # 变量监视、示波器、SVD 寄存器 UI、MCP 工具与 IPC 交互实现
│   └── src/test/kotlin/  # 前端自动化测试集 (覆盖 240+ 项单测)
├── agent/                # 后端 Rust Agent 工作空间 (v1.2.111)
│   └── crates/
│       ├── embedded-clion-agent/ # Sidecar TCP JSON-RPC 守护进程
│       ├── monitor/              # 高速采样引擎 (环形缓冲、1kHz 示波、节拍调度)
│       ├── elf-info/             # DWARF 符号与嵌套结构体成员链解析
│       ├── debug-core/           # OpenOCD Tcl 协议与 probe-rs 底层驱动
│       └── svd-info/             # CMSIS-SVD 寄存器模型
├── scripts/              # 硬件测试、仿真与频偏验证脚本
├── build.py              # 一键编译与全套测试脚本
├── package.py            # 官方发布与打包脚本 (产出 Standalone 独立安装包)
├── CONTRIBUTING.md       # 开源贡献规范
├── CHANGELOG.md          # 详细版本更新日志
└── HANDOVER.md           # 架构基线与核心缺陷修复交接文档
```

---

## 🛠️ 安装与快速上手

### 从 CLion 安装和更新（Windows）

在 **设置 → 插件 → 齿轮 → 管理插件仓库** 中添加 [GitHub 插件仓库地址](https://github.com/zhou-ee/Embedded-Debug-tools/releases/latest/download/updatePlugins.xml)，然后搜索并安装 **Embedded Monitor**。CLion 会从该仓库检查 Windows Standalone 安装包的更新。如果此前从磁盘安装，且 CLion 提示缺少更新来源，可将该仓库选为插件的更新来源。

### 方式一：直接安装官方预编译发布包（推荐）
1. 在 GitHub [Releases](../../releases) 页面下载最新发布的 `embedded-debug-plugin-<版本号>-standalone.zip`；
2. 打开 CLion，进入设置 **Settings** (`Ctrl+Alt+S`) -> **Plugins** -> 点击齿轮 ⚙️ -> **Install Plugin from Disk...**；
3. 选择下载好的 `.zip` 文件，安装后重启 CLion；
4. *说明：Standalone 发布包已内置编译好的原生 Rust Agent，使用者无需额外安装任何 Rust 编译环境！当前内置 Agent 二进制仅支持 Windows，Linux/macOS 用户请通过方式二自行编译 Agent。*

### 方式二：从源码编译与打包
#### 依赖准备
- **JDK 17** 或 **JDK 21**（或直接使用 CLion 自带的 `jbr` 目录）；
- **Rust Stable**（最新稳定版工具链，确保 `cargo` 在 PATH 中）；
- **Python 3.8+**。

#### 一键构建命令
```bash
# 克隆仓库
git clone https://github.com/embedded-tools/embedded-debug-tools.git
cd "embedded-debug-tools"

# 运行前后端全套自动化测试
python build.py --test

# 一键编译并打包 Standalone 发布压缩包
python package.py
```
打包成功后，可在 `release/` 目录下找到生成的插件压缩包。

---

## 💡 使用指南

### 1. 实时变量监视（Live Watch）
1. 在 CLion 中如常启动你的 OpenOCD 嵌入式调试会话；
2. 在 C/C++ 代码编辑器中，鼠标选中或右键任意全局/静态变量、结构体或指针：  
   选择 **Embedded Monitor -> 添加到实时变量监视**；
3. 在右侧边栏展开 **EmbeddedLiveWatch** 窗口；
4. 顶部下拉框可随心切换 **2Hz / 5Hz / 10Hz / 15Hz** 刷新率；
5. 在树形视图中自由展开结构体与指针，数值变化时带醒目背景变色提醒。

打开设置的 **工具 → Embedded Monitor** 可刷新 USB 探针，并为 probe-rs 固定序列号或手动指定。连接诊断也可从示波器的诊断记录菜单打开。它显示 CLion 当前调试会话与运行配置、实际连接的后端、Agent 已确认的采样源、采样到达率和本地 ELF。板上固件核验独立显示。

#### 调参列表与写入回读

在实时变量监视中右键选择 **固定到调参列表**。调参列表从监视工具栏的 ELF 菜单打开，支持手动读值、逐项写入并回读和移除。列表按工程保存符号、声明和类型，重新构建后用当前 ELF 解析地址。查不到原声明或类型发生变化时，该项暂停写入。监视窗口直接编辑地址明确的 ELF 标量时，也会比较写入字节与回读字节。

#### 构建产物 Flash / RAM 对比

从实时变量监视工具栏的 ELF 菜单打开 **构建产物 Flash / RAM 对比**。可选择两个本地 ELF，也可在重新构建前冻结当前结果为基线，构建后重读同一个路径。冻结结果在本次工程打开期间有效。窗口显示总字节差和逐节差值。

结果按可装载节的装载地址与运行地址、可写属性和 `NOBITS` 估算静态占用。带独立装载地址的初始化数据及搬到 RAM 执行的代码分别计入两处。段间填充、运行期峰值和分区容量需结合链接脚本或运行数据查看。

### 2. 实时示波器（Oscilloscope）
1. 在代码中右键选中任何数值型变量：选择 **Embedded Monitor -> 添加到示波器**；
2. 展开底部边栏的 **EmbeddedScope** 窗口；
3. 选择通道采样频率（最高支持 **1000Hz**），点击 **开始采样**；
4. 工具栏第二行可切换**曲线显示策略**（连线/散点/阶梯/平滑）；
5. 如需以固件时钟为横轴，先将 tick 变量加入示波目标，然后在「横轴」中选中该通道。横坐标沿用该变量的单位，导出全部保留采样时保留变量横轴；
6. 鼠标滚轮可无级缩放时间轴与幅值，鼠标拖拽可平移波形，支持双光标差值测量与 CSV 数据导出。

#### 共享时间选区

在时间横轴的波形上按住 **Shift** 拖选，或从工具栏的选区图标使用当前视窗、输入起止时间。选区高亮跨所有分区，供 FFT、诊断记录和 MCP 共用。选区跨固件或数据源等采样流切换时清除。

每个通道的实时历史缓冲上限为 **100,000 点**，在连续接收 1000 Hz 采样时约可回看 100 秒。

CSV 导出菜单可选 **时间选区**、**当前时间视窗** 或 **全部保留采样**。选区和视窗导出可见通道的原始点，保留纳秒时间戳、缺样和无符号回绕信息。视窗自动裁到各通道共同保留的区间。选区若已滚出缓冲，请重新选取。导出全部保留采样沿用原 CSV 布局。

MCP 通过 `embedded_scope_status` 查询 `selection`。向 `embedded_scope_read` 或 `embedded_scope_capture` 传 `useSelection=true`，同时提供当前流 ID 与通道。需要分页读取时，可先捕获选区再分页使用返回的抓取 ID。

### 3. 外设寄存器实时监视（Embedded Registers）
1. 展开右侧边栏的 **EmbeddedRegisters** 窗口；
2. 插件将自动匹配工程关联的 CMSIS-SVD 芯片外设文件；
3. 勾选感兴趣的寄存器复选框即可启动实时轮询（1Hz~10Hz）；
4. 单击寄存器可查看下方详细位段（Bitfield）切片与枚举说明，双击可直接修改寄存器值。

寄存器写入按 SVD 掩码校验可读写的普通位。写一清零等命令位跳过比较，有读取副作用的寄存器跳过回读。回读不一致或读不到时单独提示，写入不会自动重试。

### 4. 通过 MCP 分析波形

1. 项目默认允许 MCP 只读访问示波和实时监视数据。可以在 **设置 → 工具 → Embedded Monitor** 关闭此选项，修改按本机项目保存。
2. 在 CLion 启用内置 **MCP Server**，按 [CLion 文档](https://www.jetbrains.com/help/clion/mcp-server.html) 将它连接到 Codex、Claude Code 或其他客户端。客户端可能会把取得的数据发给它配置的模型服务。
3. 在示波器中照常开始采样。在客户端发起请求，例如「抓取当前三个通道接下来的 30 秒，导出原始 CSV 并分析」。客户端查询状态得到通道 ID 后，可以调用一次 `embedded_scope_capture`，传入 `durationSeconds=30` 和 `exportCsv=true`。

| 工具 | 用途 |
| --- | --- |
| `embedded_scope_status` | 查询当前数据流 ID、通道 ID、保留时间范围、累计丢样计数和最近的后台录制。传入 `recordingId` 查看进度、CSV 和质量报告。 |
| `embedded_scope_read` | 查询极值、时间和缺样情况，可附带原始点。实时分析用 `nextAfterNs` 作下一次请求的 `afterNs`。指定了结束时间时，检查 `requestedEndReached` 确认是否已经采到该时间。 |
| `embedded_scope_capture` | 固定历史区间或同步抓取 1–30 秒。设 `background=true` 可录制 1–300 秒并立即返回 `recordingId`，设 `cancelRecordingId` 可取消。后台录制逐批写入 CSV。 |
| `embedded_watch_read` | 读取实时监视中已缓存的标量。暂停、断开或关闭自动刷新时，缓存值可能是旧值。 |

后台录制期间，客户端可以断开并重新连接。只要 CLion 工程和示波数据流仍在运行，录制就会继续。手动取消或数据流中断时，已完整写入的行仍可获取。工程保留最近三个后台任务的状态。同步抓取和历史快照每通道最多 32,000 点。CSV 位于运行 CLion 的计算机的临时目录，保留原始纳秒时间戳、缺口和无符号回绕。

质量报告逐通道给出有效点、缺值、非有限值、实测采样率、最大间隔和前 16 个缺口的位置。录制期间的链路计数按插件观察时刻取差值，计数覆盖整个示波引擎。历史区间可以核对样本质量，链路计数差值仍为空。

#### 波形触发与暂停现场

1. 在示波器中开始采样，然后调用 `embedded_scope_capture`，传入 `streamId`、`channelIds` 和 `trigger`。例如 `"trigger": {"channelId":"1","threshold":10,"edge":"RISING","beforeMs":1000,"afterMs":1000,"waitSeconds":30}`。通道 ID 从状态查询取得。支持上升沿、下降沿和任意方向，设 `exportCsv=true` 可同时导出。
2. 用 `embedded_scope_status(recordingId)` 查询触发和结果。返回的 `captureId` 可用于读取触发前后的波形。若先暂停调试或采集提前结束，任务可返回已采到的区间和中断原因。
3. 手动暂停 CLion 调试后查询 `debugPause`。在 `embedded_scope_capture` 单独传入 `collectSnapshot`，例如 `{"pauseId":"…","captureId":"…","svdRegisters":["GPIOA.MODER"]}`。一次读取调用栈、CPU 寄存器、当前 CLion 支持的 FreeRTOS 对象和选定的 SVD 寄存器。每项返回独立状态。SVD 使用工程已有的描述文件，有读取副作用的寄存器会跳过。省略 `captureId` 可单独读取现场。
4. 用 `embedded_scope_status(captureId)` 查看关联结果。插件复核工程、采样流、暂停和调试会话，已绑定的 ELF 按加载时的 SHA-256 核对。记录的时差是触发点（或普通抓取的结束时间）到暂停时最后收到采样点之间的差。可用 `includeDebuggerCapabilities=true` 查看当前 MCP 连接开放的原生读取工具。

原有 `attachSnapshot` 仍可附加客户端已取得的结果，已绑定调试会话时需提供原生结果中的 `sessionId`。

#### 故障现场与事件时间线

点击示波器工具栏的时钟图标打开事件时间线。选择事件可定位到波形中的采样锚点，并查看详情。断点、DWT 观察点、暂停、恢复和故障的主机观察时间与波形锚点分别记录。采样空档、缺样和传输丢样使用采样时间线的边界。横轴使用变量时仍可查看事件详情。

Agent 在暂停时读取受支持 Cortex-M 的故障状态，保留 `CFSR/HFSR` 原值，仅在有效标志置位时读取 `MMFAR/BFAR`。在兼容的异常返回状态和 SRAM 栈范围内尝试恢复候选异常栈帧。若异常 PC 能在已绑定的 ELF 中定位，现场会提供源码跳转。粘滞状态可能来自之前的故障，候选 PC 对不精确总线错误只提供执行上下文。手动暂停的 MCP 快照也会尝试调用 CLion 当前开放的原生故障读取工具。

在时间线上选中故障，可保存故障前最多两秒的仍保留波形及该故障现场。诊断记录回放也提供事件定位和详情。

#### 本地诊断记录

示波器工具栏的列表图标打开 **诊断记录** 菜单，可保存最近 2 秒波形或最近一次完成的 MCP 抓取。打开记录后可回看波形和统计，在「记录与现场」页查看固件标识、采样质量及暂停快照。选择两条记录可对比同名同类型通道的统计、调用栈、寄存器字段，以及可唯一按名称匹配的 FreeRTOS 对象。快照读取不完整时，对比结果会标明对应部分的状态。

MCP 可用 `embedded_scope_capture(saveRecord={"captureId":"…","title":"…"})` 保存抓取，再用 `embedded_scope_status(listRecords=true)` 列出所在工程的记录。用 `recordId` 查看元数据，搭配 `compareRecordId` 对比两份记录，或将 `recordId` 作为 `embedded_scope_read` 的 `viewId` 读取原始点。每个本地 ZIP 保存原始采样位、纳秒时间戳、缺口、触发条件和关联现场，并附带 CSV。关闭工程或 CLion 后仍可打开。

#### MCP 统计与预览

MCP 客户端可在 `embedded_scope_read` 指定 `includeStatistics=true` 和 `previewBuckets=64`，对所选时间窗计算均值、总体标准差和线性漂移斜率，并返回每桶实际最小和最大点。统计与预览覆盖所选时间窗，原始点分页可单独使用。

两个通道可以用 `lagMaxSamples` 估算相对延迟。结果给出相关系数、实际比较的连续区间和重叠点数，正延迟表示第二个通道滞后。均值、漂移和延迟按双精度计算，原始 64 位整数和预览极值保留精确十进制值。

#### FFT 频谱分析

点击示波器工具栏的频谱柱状图标（悬停提示为 **FFT 频谱分析**）可分析当前可见时间窗，也可在诊断记录回放中分析已保存的采样。横轴设为变量时，实时入口使用保留的采样及其时间戳。可选择通道、Hann 或矩形窗，以及自动或指定 FFT 点数。频谱横轴为 Hz，纵轴为通道原单位的单边幅值，下方列出最多五个峰值。默认隐藏直流分量。

采样率及频率分辨率由实际分析区间计算。缺样和时间断点会分隔采样段，轻微的间隔波动会在段内做线性重采样，可能衰减高频幅值。FFT 至少需要 32 个连续采样点。自动模式在最长有效段内使用支持的最大 2 次幂点数。

#### MCP 调试授权

**设置 → 工具 → Embedded Monitor** 提供启动调试、执行控制和断点、写入变量和求值三个独立开关，默认关闭，适用于同一 CLion 实例中的所有工程。它们过滤相应的 CLion 原生 `xdebug_*` 工具。若客户端也配置了工具白名单或逐次确认，仍会应用客户端的规则。CLion 原生设置可进一步限制工具。 [CLion 原生调试工具](https://www.jetbrains.com/help/clion/agentic-debugging.html)

CLion 2026.3 的进程附加归入启动调试授权，批量断点、断点静音和数据断点的修改归入执行控制和断点授权。

#### MCP 自检与 CLion 调试视图

在设置或示波器诊断记录菜单打开 **MCP 自检**，可查看 CLion MCP 服务运行状态、工程数据访问权限、三个调试授权和当前会话。客户端调用 `embedded_mcp_self_check` 可查看当前直连或路由环境中实际开放、禁用和受过滤的工具。关闭工程数据访问时，自检仅返回配置和工具状态。

自检界面可打开当前 CLion 调试视图。示波器时间线中的暂停事件可以定位仍有效的原生调试会话，CLion 调试窗口的设置菜单也可返回示波器。这些入口只负责界面导航。

---

## 🔧 常见问题 (FAQ)

<details>
<summary><b>Q: 插件读取变量会中断单片机的实时运行吗？</b></summary>
<b>绝对不会。</b> 插件不使用任何断点或暂停注入代码，而是利用 ARM Cortex-M 硬件调试访问端口（DAP）在 CPU 全速运行态下后台访问内存总线（AHB/AXI），对电机控制、通信协议等强实时系统完全无干扰。
</details>

<details>
<summary><b>Q: 插件可以与 CLion 原生 GDB 调试会话同时运行吗？</b></summary>
<b>完全支持。</b> 插件默认采用 <i>Attach-Only</i> 模式连接 OpenOCD 的 Tcl RPC 端口（默认 6666），CLion 原生 GDB 负责单步调试，两者完全独立并行。
</details>

<details>
<summary><b>Q: 支持哪些单片机与调试探针？</b></summary>
支持所有 ARM Cortex-M0/M0+/M3/M4/M7/M23/M33 内核的芯片（如 STM32、GD32、NXP 等），调试探针支持 DAP-Link / CMSIS-DAP、ST-Link、J-Link 等。
</details>

---

## 📄 开源许可证

本项目基于 [Apache License 2.0](LICENSE) 开源。
