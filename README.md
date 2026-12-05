<div align="center">

# Embedded Debug Tools for CLion

**High-speed, non-intrusive real-time memory monitoring, oscilloscope waveforms, and peripheral register live watch for embedded systems in JetBrains CLion.**

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![CLion](https://img.shields.io/badge/CLion-2026.2%2B-green.svg)](https://www.jetbrains.com/clion/)
[![Rust](https://img.shields.io/badge/Rust-Stable-orange.svg)](https://www.rust-lang.org/)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0%2B-purple.svg)](https://kotlinlang.org/)
[![Platform](https://img.shields.io/badge/Platform-Windows%20%20(Linux%20%7C%20macOS%3A%20build%20agent%20from%20source)-lightgrey.svg)]()
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](CONTRIBUTING.md)

[**中文文档 (简体中文)**](README_CN.md) | [**Release Notes**](CHANGELOG.md) | [**Architecture Guide**](HANDOVER.md)

</div>

---

## 🚀 Key Features

- **⚡ High-Speed Live Variable Watch**:
  - Sample global, static, and nested struct variables in real time at **2Hz, 5Hz, 10Hz, or 15Hz** without halting the target MCU.
  - Seamless support for struct member chains (`motor.state.pos`), array indexing (`data[0].val`), and dynamic pointer dereferencing (`g_ptr->field`).
- **🧠 CLion-Native Expression Evaluation**:
  - Complex C expressions (casts, function calls like `pyro::wl_chassis_t::instance()`) are evaluated **in-process via the IDE's own GDB** (`XDebuggerEvaluator`) while halted at a breakpoint — no extra GDB process, no port conflicts.
  - Pointer results are **auto-promoted to fixed-address live watches**: the evaluated address is continuously sampled at runtime through the normal memory-read path and re-resolved on the next breakpoint hit.
- **📈 Real-Time Software Oscilloscope**:
  - Up to **1,000Hz (1kHz)** high-frequency waveform capture via probe-rs / OpenOCD Tcl RPC.
  - Multiple channels, real-time panning/zooming, dual cursor measurement, and one-click CSV export.
- **🔍 CMSIS-SVD Peripheral Register Live Watch**:
  - Full peripheral tree view powered by a high-performance pure Kotlin SVD parser (<25ms parse time for full STM32 SVDs).
  - Bitfield visualization, automatic chip detection from CubeMX/CMake projects, selective per-register refresh, and inline register writing.
- **🛡️ Zero-Intrusion & Memory Safety**:
  - **Attach-Only OpenOCD mode**: Coexists peacefully with CLion's native GDB debugger without claiming exclusive USB device ownership.
  - 32-bit atomic word aligned memory access with hardware **Torn-Read filter** (eliminates IEEE-754 float glitches during DMA/ISR write contention).
  - Defensive low-address boundary validation (`addr >= 0x1000L`) preventing invalid offset reads.

---

## 🏛️ System Architecture

Embedded Debug Tools adopts a modular **Monorepo architecture** separating the IntelliJ Platform frontend from the high-performance Rust hardware engine:

```
                      +---------------------------------------+
                      |         JetBrains CLion IDE           |
                      |   (Embedded Debug Plugin - Kotlin)    |
                      +---------------------------------------+
                             |                     |
              Live Watch UI  |                     |  Registers & Scope
              Tree View / SVD|                     |  Plotting Engine
                             v                     v
                      +---------------------------------------+
                      |       AgentService (IPC Client)       |
                      +---------------------------------------+
                                         |
                                         | JSON-RPC over TCP
                                         | (localhost, ephemeral port)
                                         v
                      +---------------------------------------+
                      |    embedded-clion-agent (Rust Daemon) |
                      +---------------------------------------+
                             |                     |
               +-------------+                     +-------------+
               |                                                 |
               v                                                 v
  +--------------------------+                      +--------------------------+
  |    elf-info & monitor    |                      |        debug-core        |
  |  - DWARF Index (gimli)   |                      |  - OpenOCD Tcl RPC:6666  |
  |  - 1kHz Cadence Engine   |                      |  - probe-rs Native Driver|
  |  - Torn Read Filter      |                      |  - Sim Test Backend      |
  +--------------------------+                      +--------------------------+
               |                                                 |
               +-----------------------+-------------------------+
                                       |
                                       | SWD / JTAG Bus
                                       v
                      +---------------------------------------+
                      |      Target Microcontroller (MCU)     |
                      |   STM32 / Cortex-M0/M3/M4/M7/M33...   |
                      +---------------------------------------+
```

---

## 📦 Directory Structure

```
Embedded Debug tools/
├── plugin/               # CLion plugin frontend (Kotlin, IntelliJ Platform SDK)
│   ├── src/main/kotlin/  # ToolWindows, Actions, Tree View, SVD Engine, IPC client
│   └── src/test/kotlin/  # Automated test suite (110+ tests)
├── agent/                # High-performance Rust backend workspace
│   └── crates/
│       ├── embedded-clion-agent/ # Standalone JSON-RPC daemon binary
│       ├── monitor/              # High-speed sampling engine (ring buffer, 1kHz scope)
│       ├── elf-info/             # DWARF parser & member chain resolver (gimli/object)
│       ├── debug-core/           # OpenOCD Tcl RPC & probe-rs drivers
│       └── svd-info/             # CMSIS-SVD peripheral model
├── scripts/              # Validation, simulation, and hardware test scripts
├── build.py              # One-click build & test runner
├── package.py            # Standalone plugin distribution packager
├── CONTRIBUTING.md       # Contribution guidelines
├── CHANGELOG.md          # Version history & technical fixes
└── HANDOVER.md           # Deep architecture baseline documentation
```

---

## 🛠️ Quick Installation

### Install and update from CLion (Windows)

In **Settings → Plugins → ⚙ → Manage Plugin Repositories**, add the [GitHub plugin repository URL](https://github.com/zhou-ee/Embedded-Debug-tools/releases/latest/download/updatePlugins.xml). Search for **Embedded Monitor** and install it. CLion can then check this repository for updates to the Windows Standalone package. For an existing installation from disk, select this repository as the plugin's update source if CLion reports that the source is missing.

### Option 1: Install from Prebuilt Standalone Plugin (Recommended)
1. Download the latest `embedded-debug-plugin-<version>-standalone.zip` from [Releases](../../releases).
2. In CLion, navigate to **Settings** (`Ctrl+Alt+S`) -> **Plugins** -> ⚙️ -> **Install Plugin from Disk...**.
3. Select the downloaded `.zip` file and restart CLion.
4. *Note: Standalone package bundles the native `embedded-clion-agent` executable—no external Rust installation needed! The bundled agent binary is currently Windows-only; Linux/macOS users should build the agent from source (Option 2).*

### Option 2: Build from Source
#### Prerequisites
- **JDK 17** or **JDK 21** (or CLion's bundled JBR: `<CLion_Installation>/jbr`)
- **Rust Stable** (latest stable toolchain, `cargo` on PATH)
- **Python 3.8+**

#### One-Click Build & Packaging
```bash
# Clone the repository
git clone https://github.com/embedded-tools/embedded-debug-tools.git
cd "embedded-debug-tools"

# Run full test suite (Rust agent + Kotlin plugin)
python build.py --test

# Build the complete standalone distribution package
python package.py
```
The output zip packages will be generated inside the `release/` folder.

---

## 💡 Usage Guide

### 1. Real-time Variable Watch (Live Watch)
1. Start an OpenOCD debug session in CLion as usual.
2. In the C/C++ editor, right-click on any global or static variable, struct, or pointer and choose:  
   **Embedded Monitor -> Add to Live Variable Watch**.
3. Open the **EmbeddedLiveWatch** tool window on the right tool window bar.
4. Select your preferred refresh rate (**2Hz, 5Hz, 10Hz, or 15Hz**).
5. Expand pointers or structs in real time; values refresh dynamically with color change highlighting.

Use **Tools → Embedded Monitor** in Settings to refresh the list of USB probes and select or enter a serial number for probe-rs. Connection diagnostics is also available in the scope's records menu. It shows the active CLion session and selected run configuration, connected backend, source acknowledged by the Agent, incoming sample rate, and local ELF. The on-device verification state is displayed separately.

Right-click a statically located ELF scalar in Live Watch and choose **固定到调参列表** to pin it to the project tuning list. Open the list from the Live Watch ELF menu to read or write each parameter and see the readback. Parameters resolve against the current ELF by symbol, declaration, and type. Editing a statically located ELF scalar directly in Live Watch also verifies the written bytes.

The same ELF menu opens **构建产物 Flash / RAM 对比**. Choose two ELF files or freeze the current result as a baseline before rebuilding to the same path. The baseline lasts for the current project session. The view reports total and per-section byte differences from load and runtime addresses, ELF section flags, and `NOBITS`. A section loaded in Flash and run in RAM contributes to both totals. Segment padding, memory-region capacities, and runtime peaks are outside these estimates.

### 2. High-Frequency Oscilloscope
1. Right-click any numerical variable or struct field and select:  
   **Embedded Monitor -> Add to Scope**.
2. Open the **EmbeddedScope** tool window at the bottom bar.
3. Choose the sampling rate (up to **1,000Hz**) and click **Start Sampling**.
4. Use mouse drag to pan, scroll wheel to zoom time/voltage scales, place dual measurement cursors, or export data to CSV for offline analysis.

#### Shared time selection

Hold **Shift** and drag on a time-based waveform, or use the toolbar's range menu to choose the viewport or enter exact start and end times. The selection is highlighted across panes and is shared by FFT, diagnostic records, and MCP. A new acquisition stream clears the range.

The CSV menu can export the selection, current time viewport, or all retained samples. Selection and viewport exports use original points from visible channels and preserve nanosecond timestamps, gaps, and unsigned wrap counts. Viewport exports use the interval still retained by all those channels. A selection that has left the buffer must be recreated. The full history export keeps the existing CSV format.

MCP clients can inspect `selection` in `embedded_scope_status` and pass `useSelection=true` to `embedded_scope_read` or `embedded_scope_capture` with the current stream and channels. Capture the selection first to page an immutable interval.

### 3. Peripheral Register Live Watch
1. Open the **EmbeddedRegisters** tool window on the right tool window bar.
2. The plugin will automatically match and locate the corresponding CMSIS-SVD file based on your CMake/CubeMX chip definition.
3. Check the checkbox next to any register to start real-time polling (1Hz ~ 10Hz).
4. Click on a register to inspect individual bitfields and descriptions, or double-click value to write new bitfield values to target memory.

Write verification compares the ordinary readable and writable bits in the SVD mask. Command bits such as write-one-to-clear are omitted from comparison, and registers with read side effects are omitted from readback. The result distinguishes mismatches and unavailable readback. Writes are never retried automatically.

### 4. Analyze waveforms through MCP

Projects allow read-only access by default. Change the project's preference under **Settings → Tools → Embedded Monitor**. Connect your client through CLion's bundled MCP Server, then start sampling in EmbeddedScope. In your client, ask to analyze the last few seconds or to check for changes as samples arrive. The client can send the selected data to its configured model. [CLion MCP Server](https://www.jetbrains.com/help/clion/mcp-server.html)

- `embedded_scope_status` lists channels, retained bounds, cumulative loss counts, and recent background recordings. Pass `recordingId` to retrieve progress, CSV, and interval quality.
- `embedded_scope_read` returns extrema, data quality, and optional paginated raw points. For live analysis, pass `nextAfterNs` as the next request's `afterNs`.
- `embedded_scope_capture` saves history or collects 1–30 seconds synchronously. Set `background=true` and `durationSeconds` (1–300) to stream a local CSV and get a recording ID immediately. Use `cancelRecordingId` to stop the recording. A background recording continues across MCP reconnects while its project and scope stream stay active.
- `embedded_watch_read` returns cached scalar Live Watch values.

Scope queries use the acquisition timeline in nanoseconds. A channel used as the chart X axis remains queryable with its original values and wrap count. Keep acquisition and target controls in the IDE.

#### Threshold captures and paused debugger evidence

1. Start sampling in EmbeddedScope. Arm a threshold capture with `embedded_scope_capture`, `streamId`, `channelIds`, and a `trigger` object such as `{"channelId":"1","threshold":10,"edge":"RISING","beforeMs":1000,"afterMs":1000,"waitSeconds":30}`. Use a channel ID from status. Falling and either-edge triggers are also available. Set `exportCsv=true` to save the waveform locally.
2. Use `embedded_scope_status(recordingId)` to get the resulting `captureId`, timing, and any partial-window reason. Read the waveform with `embedded_scope_read`.
3. Pause the debugger manually and get `debugPause` from live scope status. Call `embedded_scope_capture` with only `collectSnapshot`, for example `{"pauseId":"…","captureId":"…","svdRegisters":["GPIOA.MODER"]}`. This reads the stack, CPU registers, FreeRTOS objects when available, and selected SVD registers. Each section reports its own status. SVD reads use the project's description and skip registers with read side effects. Omit `captureId` to inspect a pause by itself.
4. Use `embedded_scope_status(captureId)` to retrieve the results. The project, scope stream, current debugger pause and loaded ELF hash are checked before association. The offset compares the trigger or capture end with the latest scope sample received at the pause. Use `includeDebuggerCapabilities=true` on live status to inspect which native reads are exposed on the connection.

Use `attachSnapshot` for evidence already returned to the client. Captures bound to a debugger session require the native result's `sessionId`.

#### Fault capture and event timeline

The clock icon opens the scope timeline. Select an event to find its waveform anchor and open its details. Breakpoints, watchpoints, pauses, resumes and faults preserve the host observation time separately from the last received sample used as their anchor. Gap and loss markers indicate sample boundaries. Event details also remain available when a variable is the horizontal axis.

On supported Cortex-M targets the Agent reads fault status while halted and preserves the original `CFSR/HFSR`. It reads `MMFAR/BFAR` only when their valid bits are set. Compatible exception return states and SRAM stack pointers allow recovery of a candidate exception frame. A matching ELF line entry enables source navigation. A sticky status can persist from an earlier fault. For an imprecise bus fault the stacked PC provides execution context. A manually paused MCP snapshot also attempts the native CLion fault tool when available.

Select a fault to save its raw context with up to two seconds of retained pre-fault waveform. Archived records keep the same timeline and event details.

#### Local diagnostic records

The scope toolbar's list icon opens the **Diagnostic Records** menu. It saves the most recent two seconds of visible waveforms or the latest completed MCP capture. Open a record to review waveforms and statistics alongside its firmware identity, quality report and paused evidence. Select two records to compare same-name, same-format channels, call stacks, register fields and uniquely named FreeRTOS objects. Debugger section status is included when a snapshot is incomplete.

Use `embedded_scope_capture(saveRecord={"captureId":"…","title":"…"})` to persist a capture through MCP. Use `embedded_scope_status(listRecords=true)` to find records for the project. Pass `recordId` for details and optionally `compareRecordId` to compare records. The record ID also works as the `viewId` in `embedded_scope_read`. The local ZIP preserves raw sample bits, nanosecond timestamps, gaps, trigger settings, paused evidence and a CSV. Records remain available after reopening the project.

#### MCP statistics and preview

MCP clients can request `includeStatistics=true` for mean, population standard deviation, and linear drift per second. Set `previewBuckets` to return the actual minimum and maximum in each time bucket, with gap flags. Statistics and previews cover the requested range independently of raw point pagination.

Use `lagMaxSamples` with two ordered channels for a correlation-based lag estimate. A positive value means the second channel follows the first. The result includes the contiguous interval used, overlap, and correlation. These statistics use double precision, while raw 64-bit integers and preview extrema retain exact decimal values.

#### FFT spectrum

Click the frequency-bar icon with the **FFT 频谱分析** tooltip in the scope toolbar to analyze the visible time range, or click it in diagnostic replay to analyze the saved samples. When the horizontal axis is a variable, the live spectrum uses the retained samples and their timestamps. Choose a channel, a Hann or rectangular window, and an automatic or explicit FFT size. The chart shows single-sided amplitudes in the channel's original units and lists up to five peaks with their frequencies in Hz. DC is hidden by default.

The reported sample rate and bin spacing come from the analyzed interval. A gap or missing value splits the interval. Small variations in timestamp spacing are corrected by linear resampling within a continuous segment, which can attenuate high-frequency amplitudes. FFT requires at least 32 consecutive samples. Automatic sizing uses the largest supported power of two within the longest eligible segment.

#### MCP debugger permissions

**Settings → Tools → Embedded Monitor** has three independent switches for starting a session, controlling execution and breakpoints, and writing variables or evaluating expressions. They default to off and apply to the native `xdebug_*` tools across projects in the current CLion instance. Client allowlists, approval prompts, and native MCP Server tool restrictions also apply. [CLion agentic debugging](https://www.jetbrains.com/help/clion/agentic-debugging.html)

In CLion 2026.3, attaching to a process uses the session-start permission. Batch breakpoint edits, breakpoint muting, and data-breakpoint changes use the execution and breakpoint permission.

Open **MCP 自检** in Embedded Monitor settings or the scope diagnostics menu for the CLion MCP service status, project data access, debugger permissions, and current session. Call `embedded_mcp_self_check` from a connected client for tool exposure in that direct or router connection. When project data access is disabled, the tool returns configuration and tool states.

The self-check dialog can bring the active CLion Debug view forward. A scope timeline event can open the corresponding debugger tab while its pause is still active. The CLion Debug settings menu provides an action to return to EmbeddedScope.

---

## 🔧 Configuration & Customization

Open **Settings / Preferences -> Tools -> Embedded Monitor**:

| Setting | Description | Default |
|---|---|---|
| **Backend Mode** | Debug connection backend (`OpenOCD` or `probe-rs`) | `OpenOCD` |
| **OpenOCD Tcl Port** | Tcl RPC port (loopback only) | `6666` |
| **Default Watch Rate** | Default live watch sampling frequency (2, 5, 10, 15Hz) | `5 Hz` |
| **Custom Agent Binary** | Path to custom `embedded-clion-agent` (optional) | *Auto-detected* |
| **Custom SVD Directory** | Custom folder containing CMSIS-SVD chip definitions | *Auto-detected* |

---

## ❓ Frequently Asked Questions (FAQ)

<details>
<summary><b>Q: Does this plugin stop or interfere with target CPU execution?</b></summary>
<b>No.</b> Unlike traditional GDB memory reads that halt target execution or inject code breakpoints, this plugin utilizes hardware Debug Access Port (DAP) memory bus reads via OpenOCD Tcl RPC or probe-rs SWD background transfers while the core is running at full speed.
</details>

<details>
<summary><b>Q: Can I use this alongside my normal CLion GDB debugging?</b></summary>
<b>Yes!</b> By default, the plugin connects to OpenOCD's Tcl RPC port (6666) in <i>Attach-Only</i> mode. CLion's native debugger controls GDB while the plugin streams memory in parallel.
</details>

<details>
<summary><b>Q: Why is my live variable showing pointer members with '...'?</b></summary>
Expand the pointer node in the tree view. The plugin dynamically evaluates the runtime physical address of the pointer and registers second-level targets with the underlying agent to sample pointee fields.
</details>

<details>
<summary><b>Q: Which target architectures are supported?</b></summary>
All ARM Cortex-M processors (Cortex-M0, M0+, M3, M4, M7, M23, M33) supported by CMSIS-DAP, ST-Link, J-Link, and OpenOCD.
</details>

---

## 📄 License

This project is licensed under the [Apache License 2.0](LICENSE).

---

<div align="center">
Made with ❤️ for the Embedded Systems and CLion developer community.
</div>
