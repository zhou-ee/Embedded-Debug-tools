//! 监视引擎：独立线程驱动调试后端，双通道采样（Watch 5Hz / Scope 高频），
//! 移植原版 workers/proc_worker.py 的 MonitorProcess（无 GIL、无进程序列化开销）。

pub mod bandwidth;
pub mod conditions;
pub mod dwt;
pub mod edt_source;
pub mod edt_uart;
pub mod fault;
pub mod thumb;

use crossbeam_channel::{bounded, unbounded, Receiver, Sender, TryRecvError};
use debug_core::openocd::OpenOcdBackend;
use debug_core::probers_backend::ProbeRsBackend;
use debug_core::{BackendError, BackendKind, ConnectParams, DebugBackend, TargetState};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::time::{Duration, Instant};

/// Watch 内存目标（由 UI 侧 ELF 解析得出地址）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MemTarget {
    pub id: String,
    pub addr: u64,
    pub size: u32,
    /// 运行中是否自动刷新（5Hz）；false 仅在 halt 时读取
    #[serde(default)]
    pub auto_refresh: bool,
}

/// 示波器目标。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScopeTarget {
    pub addr: u64,
    pub size: u32,
}

/// 断点定义（含条件表达式源码，求值上下文由引擎组装）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BreakpointDef {
    pub addr: u64,
    #[serde(default)]
    pub condition: String,
}

/// 条件断点可引用的符号（名称 → 地址/大小/是否有符号）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SymbolRef {
    pub name: String,
    pub addr: u64,
    pub size: u32,
    #[serde(default)]
    pub signed: bool,
}

#[derive(Debug)]
pub enum Command {
    Connect(ConnectParams),
    Disconnect,
    UpdateWatchTargets(Vec<MemTarget>),
    UpdateScopeTargets(Vec<ScopeTarget>),
    UpdateScopeBindings {
        targets: Vec<ScopeTarget>,
        generation: Option<u64>,
    },
    SetScopeFreq(f64),
    SetRttReadLimit(usize),
    SetWatchFreq(f64),
    SetBreakpoints(Vec<BreakpointDef>),
    SetSymbolRefs(Vec<SymbolRef>),
    Halt,
    Resume,
    Step,
    /// Step Over：优先下一源码行临时断点（frontend 由 ELF 行表计算），
    /// 无行表信息时按 Thumb 调用指令决定（call → 落点临时断点，否则单步）。
    StepOver {
        next_line_addr: Option<u64>,
    },
    /// Step Out：LR 位置临时断点。
    StepOut,
    Reset,
    /// 设置数据观察点（DWT 比较器，读/写访问时停机；最多 4 个）
    SetWatchpoints(Vec<u64>),
    /// 切换示波数据源：0 = SWD 轮询，1 = RTT 推送，2 = UART 串口
    SetScopeSource {
        kind: u8,
        port: String,
        baud: u32,
    },
    SetScopeSourceWithRate {
        kind: u8,
        port: String,
        baud: u32,
        rate_hz: f64,
    },
    /// 读回**硬件里实际武装着**的观察点地址（DWT_COMPn + FUNCTIONn 真值）。
    /// 用于让 UI 状态与硬件对齐 —— UI 自己记的列表可能与硬件脱节
    /// （下发失败、外部改寄存器、会话重建），只看本地状态会出现"取消了却还在停"
    /// 且界面上再也找不到清除入口的死局。
    ReadWatchpoints {
        reply: Sender<Vec<u64>>,
    },
    /// 同步写内存：写入结果必须回传调用方——此前返回值被丢弃，
    /// 探针未连接/地址不可写时插件也收到 ok，用户误以为已改成功
    WriteMemSync {
        addr: u64,
        data: Vec<u8>,
        reply: Sender<Result<(), String>>,
    },
    /// 同步读内存（指针追踪 / STL 展开 / 数组视图）
    ReadMemSync {
        addr: u64,
        size: usize,
        reply: Sender<Result<Vec<u8>, String>>,
    },
    ReadFault {
        reply: Sender<Result<Option<fault::FaultSnapshot>, String>>,
    },
    Mmio {
        addr: u64,
        width: usize,
        access: MmioAccess,
        reply: Sender<Result<Vec<u8>, String>>,
    },
    RequestRegsAndStack,
    /// 示波分段耗时诊断（scope_perf 协议暴露）
    ScopePerf {
        reply: Sender<Result<serde_json::Value, String>>,
    },
    /// 调试会话期间挂起状态轮询（停/走由 CLion 调试会话事件即时感知）
    SetPollSuppression {
        enabled: bool,
    },
    /// 目标侧 edt_scope_dropped_frames 的地址（会话从 ELF 解析后下发）；
    /// 引擎每秒读一次 4 字节，供 perf 面板区分"缓冲溢出丢帧"与"任务速率
    /// 低于配置速率"——两者在主机侧都表现为缺样递增
    SetEdtTargetDropsAddr(Option<u32>),
    /// 目标侧 _SEGGER_RTT 控制块地址（ELF 提供符号时解析，覆盖 >32KB DTCM/RAM_D1 等场景）
    SetEdtRttCbAddr(Option<u32>),
    Shutdown,
}

#[derive(Debug)]
pub enum MmioAccess {
    Read { count: usize },
    Write { value: u64 },
}

#[derive(Debug, Clone, Serialize)]
#[serde(
    rename_all = "camelCase",
    rename_all_fields = "camelCase",
    tag = "kind"
)]
pub enum Event {
    Connected {
        description: String,
    },
    Disconnected {
        reason: String,
    },
    State {
        state: TargetState,
    },
    /// Watch 数据：id → 字节
    WatchData {
        #[serde(serialize_with = "serialize_values_b64")]
        values: HashMap<String, Vec<u8>>,
        halted: bool,
    },
    /// 示波器批量采样：[(秒时间戳, addrHex → 字节)]
    ScopeData {
        samples: Vec<ScopeSample>,
        /// 本批实际配置的采样间隔（µs）——空档判定用数据自带节拍，
        /// 避免旧在途帧被前端按新配置频率误判
        interval_us: u64,
        /// 本批首样本序号（样本按产出顺序连续编号）：seq 连续 + 时间线
        /// 空档 = 引擎缺拍（主机/USB 停顿，样本根本没产生）；seq 跳变 =
        /// 传输丢帧（引擎已产出但 IPC 丢失）——两类空档可分离计数
        seq0: u64,
        /// 目标侧 edt_scope_dropped_frames 最近读值（固件提供符号时有效）
        target_drops: Option<u32>,
        #[serde(skip_serializing_if = "Option::is_none")]
        scope_generation: Option<u64>,
    },
    BreakpointHit {
        pc: u64,
        #[serde(skip_serializing_if = "Option::is_none")]
        condition_error: Option<String>,
    },
    WatchpointHit { address: Option<u64>, pc: Option<u64> },
    Fault { snapshot: fault::FaultSnapshot },
    RegsAndStack {
        regs: HashMap<String, u64>,
        stack_base: u64,
        stack: Vec<u8>,
    },
    Error {
        message: String,
    },
    Log {
        message: String,
    },
}

/// 通道字节用 base64 字符串序列化：旧格式（JSON 数字数组）每字节 2-4 字符
/// 且 Gson 解析需逐元素装箱，12B 通道解析成本 ~5 倍于 base64——前端
/// （EngineEventParser.bytesOf）双向兼容两种格式。
fn serialize_values_b64<S: serde::Serializer>(
    values: &HashMap<String, Vec<u8>>,
    s: S,
) -> Result<S::Ok, S::Error> {
    use base64::Engine as _;
    let mapped: HashMap<&str, String> = values
        .iter()
        .map(|(k, v)| {
            (
                k.as_str(),
                base64::engine::general_purpose::STANDARD.encode(v),
            )
        })
        .collect();
    serde::Serialize::serialize(&mapped, s)
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ScopeSample {
    pub t: f64,
    #[serde(serialize_with = "serialize_values_b64")]
    pub values: HashMap<String, Vec<u8>>,
}

pub struct MonitorHandle {
    pub cmd_tx: Sender<Command>,
    pub event_rx: Receiver<Event>,
    /// 弃养标志（与会话/引擎共享）：attach-only 共存模式下被分离的旧引擎
    /// 收尾时跳过所有触碰目标的清理（RTT 停止帧、quirk 恢复、DWT/断点
    /// 清除、resume）——这些操作会干扰接管的新会话（曾复现：新配置之后
    /// 发送 RTT 停止指令）。旧引擎不拥有探针，只释放自己的连接。
    pub abandoned: std::sync::Arc<std::sync::atomic::AtomicBool>,
    join: Option<std::thread::JoinHandle<()>>,
}

impl MonitorHandle {
    pub fn abandon(&self) {
        self.abandoned
            .store(true, std::sync::atomic::Ordering::SeqCst);
    }
    pub fn shutdown(&mut self) {
        let _ = self.cmd_tx.send(Command::Shutdown);
        if let Some(handle) = self.join.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for MonitorHandle {
    fn drop(&mut self) {
        self.shutdown();
    }
}

/// 有界事件通道容量：防止客户端读取缓慢时 1kHz 示波样本无限积压导致 OOM。
/// 遥测事件（ScopeData/WatchData）在高水位以上主动丢弃，为控制/状态/故障事件保留半壁容量。
const EVENT_CHANNEL_CAPACITY: usize = 4096;
const EVENT_TELEMETRY_HIGH_WATER: usize = 2048;

pub fn spawn_engine() -> MonitorHandle {
    let abandoned = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    let (cmd_tx, cmd_rx) = unbounded::<Command>();
    let (event_tx, event_rx) = bounded::<Event>(EVENT_CHANNEL_CAPACITY);
    let join = std::thread::Builder::new()
        .name("monitor-engine".into())
        .spawn({
            let abandoned = abandoned.clone();
            move || {
            // panic 隔离：引擎线程若因后端库 panic 而死，此前所有 send 静默失败、
            // 事件通道无任何告知，UI 表现为"连接还在但永远无响应"。捕获后至少
            // 发一条 Error 事件让用户看到，且 unwind 过程中 Engine 字段正常 drop
            // （probe-rs Session 析构会释放探针）。
            let panic_tx = event_tx.clone();
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || {
                let mut engine = Engine::new(cmd_rx, event_tx, abandoned);
                engine.run();
            }));
            if let Err(payload) = result {
                let msg = if let Some(s) = payload.downcast_ref::<&str>() {
                    (*s).to_string()
                } else if let Some(s) = payload.downcast_ref::<String>() {
                    s.clone()
                } else {
                    "未知 panic".to_string()
                };
                let _ = panic_tx.try_send(Event::Error {
                    message: format!("监视引擎线程异常退出（panic）: {msg}；请重新连接"),
                });
            }
            }
        })
        .expect("spawn monitor engine");
    MonitorHandle {
        cmd_tx,
        event_rx,
        abandoned,
        join: Some(join),
    }
}

// Cortex-M 调试寄存器（内存映射，**必须 32 位访问**——字节访问会被硬件静默
// 忽略，真机实测 G431：经 write_8 写 DWT_COMP0 0xDEADBEEF 只落地最高字节。
// 故一律经 `DebugBackend::read_u32`/`write_u32`，不要用 read_bytes/write_bytes）
/// 槽位扫描上限（M7 最多 8 个）；实际可用数量运行时读 NUMCOMP。
const MAX_WATCHPOINTS: usize = 8;
pub const DEFAULT_WATCH_FREQ: f64 = 5.0;
#[allow(dead_code)]
pub const WATCH_INTERVAL: Duration = Duration::from_millis(200); // 5 Hz (默认)
const STATE_POLL_INTERVAL: Duration = Duration::from_millis(150);
/// 示波激活期的状态轮询间隔：降频减少 DAP 争抢（见主循环注释）
const SCOPE_ACTIVE_POLL_INTERVAL: Duration = Duration::from_millis(600);
/// 流式采样期的状态轮询间隔：每次轮询都伴随停流/重启窗口，进一步降频
const STREAMING_POLL_INTERVAL: Duration = Duration::from_secs(5);
const SCOPE_BATCH_INTERVAL: Duration = Duration::from_millis(33);
const RECONNECT_INTERVAL: Duration = Duration::from_secs(1);
/// 栈读取门槛（对照原版 sp > 0x10000000）
const STACK_MIN_SP: u64 = 0x1000_0000;
const STACK_BYTES: usize = 512;

struct Engine {
    cmd_rx: Receiver<Command>,
    event_tx: Sender<Event>,
    backend: Option<Box<dyn DebugBackend>>,
    params: Option<ConnectParams>,
    watch_targets: Vec<MemTarget>,
    watch_freq: f64,
    scope_targets: Vec<ScopeTarget>,
    scope_generation: Option<u64>,
    scope_freq: f64,
    breakpoints: Vec<BreakpointDef>,
    symbol_refs: Vec<SymbolRef>,
    /// 已写入目标的断点地址
    applied_bps: Vec<u64>,
    /// 硬件断点配额（已用, 总数）；连接后查询一次
    bp_quota: Option<(usize, usize)>,
    /// DWT 数据观察点地址（最多 4 个）
    watchpoints: Vec<u64>,
    /// 本会话成功写入的 DWT 比较器（槽位、地址）；不接管外部调试器的比较器。
    owned_watchpoints: Vec<(usize, u64)>,
    /// 上次回报给用户的"硬件实际武装列表"，避免重复刷同一条日志
    last_watchpoints_reported: Vec<u64>,
    /// 停住瞬间取样的 DWT 匹配状态 `(dwt::DFSR, FUNCTION0..3)`。
    ///
    /// **必须在 `poll_state` 入口、任何其他 PPB 访问之前取样**：真机实测（2026-09-16）
    /// 这两个标志会被随后的 PPB 访问清掉 —— 进 `poll_state` 时 `dwt::DFSR` 还是 `0x5`，
    /// 读完 DHCSR（`is_halted()`）就变成 0；`MATCHED` 更早，在武装期的读回之后就没了。
    /// 结果就是"武装后立刻命中"的那次停住拿不到归属（只报 `已停住 @ …`）。
    /// 详见 `docs/HANDOFF-20260915.md` §11.5。
    pending_dwt: Option<(u32, Vec<u32>)>,
    /// 上一次停住时刻：短时间反复停住 = 热点，用来判定是否给出解释性告警
    last_halt_at: Option<Instant>,
    /// 热点告警每次武装只提示一次，避免刷屏
    hot_warned: bool,
    /// 观察点语义说明（地址匹配 / 非精确停止位置）每个会话只提示一次
    watch_hint_shown: bool,
    last_state: Option<bool>, // Some(halted)
    epoch: Instant,
    last_watch_sample: Option<Instant>,
    next_watch: Instant,
    next_scope: Instant,
    next_state_poll: Instant,
    next_reconnect: Instant,
    scope_buffer: Vec<ScopeSample>,
    /// 已发出样本的连续序号计数器（下一 push 用 seq）——传输丢帧检测用
    scope_seq: u64,
    /// 示波数据源：0 = SWD 轮询（默认），1 = RTT 推送，2 = UART 串口
    scope_source_kind: u8,
    rtt_poller: Option<edt_source::RttPoller>,
    rtt_read_limit: usize,
    uart_source: Option<edt_uart::UartSource>,
    uart_port: String,
    uart_baud: u32,
    /// CONFIG 帧声明的标称采样率（默认 1kHz），用于 RTT 批内时间戳铺排
    rtt_rate_hz: f64,
    rtt_config: Option<edt_source::StreamConfig>,
    /// 与 scope_targets 平行；未由目标固件推送的变量没有通道。
    rtt_target_channels: Vec<Option<usize>>,
    rtt_mapping_warning: Option<String>,
    rtt_request_generation: u32,
    rtt_selection_dirty: bool,
    rtt_control_sent_at: Option<Instant>,
    rtt_scan_fail_streak: u32,
    rtt_hint_retry_at: Instant,
    /// UART 读失败重开计数（独立于 RTT 扫描失败；真实收到帧才复位）
    uart_fail_streak: u32,
    /// 连续读中止（995）计数：达到阈值升级为句柄重建
    uart_995_streak: u32,
    /// 连续写失败计数（SELECT/心跳）：达到阈值丢弃句柄走重开
    uart_write_fail_streak: u32,
    /// EDT 帧摄取丢弃原因计数（冻结取证：区分"没帧到"与"帧到了被丢"）
    edt_drop_noconfig: u32,
    edt_drop_gen: u32,
    edt_drop_size: u32,
    edt_drop_dup: u32,
    /// 最近一次收到任意 EDT 帧的时刻（冻结检测：3s 无帧即快照上报）
    last_edt_frame_at: Option<Instant>,
    /// 主机保活心跳下一拍（RTT/UART 下行 2s 一拍；目标 6s 无下行即自停）
    next_host_hb: Instant,
    /// 心跳序号（递增，便于目标侧/抓包区分拍）
    host_hb_seq: u8,
    /// 上次冻结快照上报时刻（限频 5s 一条）
    last_freeze_report_at: Option<Instant>,
    edt_stop_pending: bool,
    /// 切换数据源会销毁 poller，但目标端仍在采样；把控制通道描述符留下，
    /// 停止帧可经同一后端继续投递，不必让目标采样到缓冲溢出。
    edt_stop_ctrl: Option<edt_source::RttChannel>,
    /// 停止指令归属的原链路（2=UART/1=RTT）：换源后重试必须仍走原链路——
    /// 否则重试会经新链路把刚恢复的采样停掉
    edt_stop_link: u8,
    edt_stop_attempts: u32,
    edt_stop_next_try: Option<Instant>,
    /// 目标侧丢弃计数器地址/最近读值（RTT 源 + 固件提供符号时有效）
    edt_target_drops_addr: Option<u32>,
    /// 目标侧 `_SEGGER_RTT` 控制块地址（ELF 提供符号时解析；优先用于 O(1) 定位）
    edt_rtt_cb_addr: Option<u32>,
    /// UART 源的 Watch 派生节流（与 watch_freq 一致，可选）
    edt_target_drops: Option<u32>,
    next_edt_drops_poll: Instant,
    /// 目标采样计数驱动时间轴；主机轮询延迟与真实缺样分别统计。
    rtt_clock: edt_source::SampleClock,
    next_scope_flush: Instant,
    /// 示波读块缓存（targets/freq 变化时重建，避免每次采样重算合并）
    scope_blocks: Vec<bandwidth::MemBlock>,
    /// 示波目标键预计算（"0x%08x"，与 scope_targets 平行）——免去每样本
    /// format! 的解析/格式化开销；rebuild_scope_blocks 时重建
    scope_keys: Vec<String>,
    /// 帧提取累计耗时（µs）——scope_perf 暴露，为"提取移出突发路径"
    /// 提供测量依据（提取耗时被网格等待吸收则无需重构）
    perf_extract_us: u64,
    /// 示波分段耗时统计（µs 累计，诊断用；Instant 开销每突发仅数次）
    perf_bursts: u64,
    perf_frames: u64,
    perf_frames_degraded: u64,
    perf_burst_wall_us: u64,
    /// 重建后的预热丢弃窗：目标/频率变更后该时刻之前的帧整体丢弃。探针 Core
    /// 初始化 + 首次访问处于预热期——真机实测预热垃圾可持续超出单个突发
    /// （第二帧仍异常：不同地址返回相同值/符号位翻转假值），按时间窗丢弃
    /// 与采样率无关
    scope_discard_until: Option<Instant>,
    /// 调试会话期间挂起状态轮询（set_poll_suppression 设置）
    poll_suppressed: bool,
    /// 监视读插帧激活（watch 目标非空且后端支持）：批间监视采样跳过
    watch_interleave_active: bool,
    /// 示波连续整批失败次数（自适应退避：2ms 起指数升至 50ms 封顶，
    /// 成功即清零——固定 50ms 让瞬时 USB 忙也吃满 50ms 空档）
    scope_fail_streak: u32,
    /// 命中停住后挂起的断点地址（防重复上报）
    held_break_addr: Option<u64>,
    /// 连续流式采样状态（probe-rs 流水线路由）
    stream_started: bool,
    stream_dirty: bool,
    stream_t0: f64,
    stream_start_instant: Option<Instant>,
    stream_watch: Vec<MemTarget>,
    /// 流式采样合并并 4 字节对齐后的监视块（与 ScopeStreamPlan.watch_blocks 平行）
    stream_watch_blocks: Vec<bandwidth::MemBlock>,
    next_pump: Instant,
    /// 步进用临时断点（停住后清除）
    temp_bps: Vec<u64>,
    /// 非致命错误限流（同文本 1 秒内只上报一条）
    last_error_text: String,
    last_error_at: Instant,
    /// 用户显式发送过 Command::Disconnect；在再次 Connect 前禁止 UART 源自动重开 COM
    user_disconnected: bool,
    shutdown: bool,
    /// 弃养标志（与会话共享）：被分离的旧引擎收尾时跳过触碰目标的清理
    abandoned: std::sync::Arc<std::sync::atomic::AtomicBool>,
}

impl Engine {
    fn new(
        cmd_rx: Receiver<Command>,
        event_tx: Sender<Event>,
        abandoned: std::sync::Arc<std::sync::atomic::AtomicBool>,
    ) -> Self {
        let now = Instant::now();
        Self {
            cmd_rx,
            event_tx,
            abandoned,
            backend: None,
            params: None,
            watch_targets: Vec::new(),
            watch_freq: 5.0,
            scope_targets: Vec::new(),
            scope_generation: None,
            scope_freq: 50.0,
            breakpoints: Vec::new(),
            symbol_refs: Vec::new(),
            applied_bps: Vec::new(),
            bp_quota: None,
            watchpoints: Vec::new(),
            owned_watchpoints: Vec::new(),
            last_watchpoints_reported: Vec::new(),
            pending_dwt: None,
            last_halt_at: None,
            hot_warned: false,
            watch_hint_shown: false,
            last_state: None,
            epoch: now,
            last_watch_sample: None,
            next_watch: now,
            next_scope: now,
            next_state_poll: now,
            next_reconnect: now,
            scope_buffer: Vec::new(),
            scope_seq: 0,
            scope_source_kind: 0,
            rtt_poller: None,
            rtt_read_limit: edt_source::DEFAULT_RTT_READ_LIMIT_BYTES,
            uart_source: None,
            uart_port: String::new(),
            uart_baud: 921600,
            rtt_rate_hz: 1000.0,
            rtt_config: None,
            rtt_target_channels: Vec::new(),
            rtt_mapping_warning: None,
            rtt_request_generation: std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos() as u32,
            rtt_selection_dirty: true,
            rtt_control_sent_at: None,
            rtt_scan_fail_streak: 0,
            rtt_hint_retry_at: Instant::now(),
            uart_fail_streak: 0,
            uart_995_streak: 0,
            uart_write_fail_streak: 0,
            edt_drop_noconfig: 0,
            edt_drop_gen: 0,
            edt_drop_size: 0,
            edt_drop_dup: 0,
            last_edt_frame_at: None,
            next_host_hb: Instant::now(),
            host_hb_seq: 0,
            last_freeze_report_at: None,
            edt_stop_pending: false,
            edt_stop_ctrl: None,
            edt_stop_link: 0,
            edt_stop_attempts: 0,
            edt_stop_next_try: None,
            edt_target_drops_addr: None,
            edt_rtt_cb_addr: None,
            edt_target_drops: None,
            next_edt_drops_poll: Instant::now(),
            rtt_clock: edt_source::SampleClock::default(),
            next_scope_flush: now,
            scope_blocks: Vec::new(),
            scope_keys: Vec::new(),
            perf_extract_us: 0,
            scope_discard_until: None,
            poll_suppressed: false,
            watch_interleave_active: false,
            scope_fail_streak: 0,
            perf_bursts: 0,
            perf_frames: 0,
            perf_frames_degraded: 0,
            perf_burst_wall_us: 0,
            held_break_addr: None,
            stream_started: false,
            stream_dirty: false,
            stream_t0: 0.0,
            stream_start_instant: None,
            stream_watch: Vec::new(),
            stream_watch_blocks: Vec::new(),
            next_pump: now,
            temp_bps: Vec::new(),
            // 空文本与任何错误都不同，首条错误必然放行
            last_error_text: String::new(),
            last_error_at: now,
            user_disconnected: false,
            shutdown: false,
        }
    }

    fn emit(&self, ev: Event) {
        if matches!(ev, Event::ScopeData { .. } | Event::WatchData { .. }) {
            if self.event_tx.len() >= EVENT_TELEMETRY_HIGH_WATER {
                return;
            }
            let _ = self.event_tx.try_send(ev);
            return;
        }
        // 非遥测事件（连接/状态/错误/断点/日志）保留高水位以上缓冲，并设有界超时防止对端卡死阻塞 Shutdown
        let _ = self.event_tx.send_timeout(ev, Duration::from_millis(50));
    }

    fn run(&mut self) {
        // Windows 默认定时器粒度 ~15.6ms，高频采样必须提高到 1ms
        #[cfg(windows)]
        unsafe {
            windows_sys::Win32::Media::timeBeginPeriod(1);
        }
        // F6：引擎线程（OpenOCD 路径的 Tcl 收发就在本线程）提优先级，
        // 降低 spin/收包段被抢占的频率（同 cmsisdap 发送线程手法）
        #[cfg(windows)]
        unsafe {
            use windows_sys::Win32::System::Threading::{
                GetCurrentThread, SetThreadPriority, THREAD_PRIORITY_ABOVE_NORMAL,
            };
            SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_ABOVE_NORMAL);
        }

        while !self.shutdown {
            // 预算耗尽（true）＝队列仍有积压：本轮等待上限压到 2ms，命令分批
            // 与采样交错推进——既不命令独占线程，也不让积压等满整个等待窗
            let commands_pending = self.drain_commands();
            if self.shutdown {
                break;
            }

            if self.backend.is_none() && self.params.is_some() {
                self.try_reconnect();
            }
            if self.scope_targets.is_empty() {
                self.service_edt_control();
            }
            // 停止重试独立于数据源与变量列表：切走 RTT 只销毁主机读取，
            // 目标端仍在采样。用切换前保存的控制通道描述符经同一后端继续
            // 投递（250ms 节流），有界次数后放弃并如实告警。
            if self.edt_stop_pending
                && self
                    .edt_stop_next_try
                    .is_none_or(|t| Instant::now() >= t)
            {
                self.retry_edt_stop();
            }

            self.poll_edt_target_drops();

            let mut next_due: Option<Instant> = None;
            let track = |t: Instant, cond: bool, due: &mut Option<Instant>| {
                if cond {
                    *due = Some(due.map_or(t, |d: Instant| d.min(t)));
                }
            };

            let stream_running = self.stream_started
                && !self.scope_targets.is_empty()
                && self
                    .backend
                    .as_ref()
                    .is_some_and(|b| b.scope_stream_active());
            // UART 源生命周期独立于 DebugBackend：OpenOCD 致命错误移除
            // backend 后，健康的 COM 仍须继续读取/保活/下发（否则"不服务
            // 却独占 COM"）；句柄被故障丢弃后，**重开入口也必须保持调度**
            // ——用"用户请求的 UART 会话"驱动恢复，而非"当前是否持有句柄"
            //（审查问题 2/3）
            let uart_session = self.scope_source_kind == 2 && !self.user_disconnected;
            if self.backend.is_some() || uart_session {
                // UART 会话内空目标也算"活跃"：CONFIG ACK/日志摄取依赖轮询
                let scope_active = !self.scope_targets.is_empty() || uart_session;

                // 1. 变量监视（2/5/10/15Hz）：单次读取开销极小（~1-2ms），优先按时执行，
                //    避免被 20~40ms 的示波突发阻塞窗口抢先占用导致监视节拍被强制推迟数十毫秒。
                let now = Instant::now();
                let watch_interval =
                    Duration::from_secs_f64(1.0 / self.watch_freq.clamp(1.0, 50.0));
                let cooldown_margin = (watch_interval / 5).max(Duration::from_millis(5));
                let min_cooldown = watch_interval.saturating_sub(cooldown_margin);
                let cooled_down = match self.last_watch_sample {
                    Some(last) => now.duration_since(last) >= min_cooldown,
                    None => true,
                };
                // 插帧激活时监视读已在示波突发帧间完成，独立采样跳过（避免同
                // 一总线双份监视读）；突发失败/后端不支持时回落独立采样。
                // 流水线路由且本迭代示波即将突发时也跳过：让突发先建立插帧
                // 接管——真机实证（2026-10-02）probe-rs 读与流水线首帧命令
                // 紧邻时 AP 会 FAULT，插帧接管后独立采样不再与流水线交错
                let stream_covers_watch = scope_active
                    && self.scope_source_kind == 0
                    && self
                        .backend
                        .as_ref()
                        .is_some_and(|b| b.uses_sampling_pipeline());
                if !self.watch_targets.is_empty()
                    && !self.watch_interleave_active
                    && !stream_covers_watch
                    && now >= self.next_watch
                    && cooled_down
                {
                    self.last_watch_sample = Some(now);
                    self.next_watch = if now > self.next_watch + watch_interval {
                        now + watch_interval
                    } else {
                        self.next_watch + watch_interval
                    };
                    self.sample_watch();
                }

                // 2. 状态轮询：DHCSR/PPB 访问与采样争抢同一 DAP（150ms 轮询
                //    空档 125 个/30s vs 关闭 19 个，真机复测）。分级降频：
                //    示波同步突发 600ms；流式采样 5s——每次轮询都要停流/重启
                //    （~4ms 窗口，真机实测 100 个 3-5ms 空档/60s 即源于此），
                //    5s 把该空档频次降 8 倍。halt 边沿：RPC Halt/Resume 后立即
                //    poll 兜底，调试会话另有 set_poll_suppression 完全挂起
                let now = Instant::now();
                if now >= self.next_state_poll {
                    self.next_state_poll = now
                        + if stream_running {
                            STREAMING_POLL_INTERVAL
                        } else if scope_active {
                            SCOPE_ACTIVE_POLL_INTERVAL
                        } else {
                            STATE_POLL_INTERVAL
                        };
                    if !self.poll_suppressed {
                        self.poll_state();
                    }
                }

                // 3. 示波采样：流式路径每循环泵式消费（~2ms）；同步路径按
                //    next_scope 突发连读
                let now = Instant::now();
                let stream_running = scope_active
                    && self.stream_started
                    && self
                        .backend
                        .as_ref()
                        .is_some_and(|b| b.scope_stream_active());
                if scope_active && (stream_running || now >= self.next_scope) {
                    self.sample_scope();
                }
                if stream_running {
                    self.next_pump = now + Duration::from_millis(2); // 泵节拍：预提交窗口 16 帧覆盖间隙
                }

                // 3.4 UART 下行服务常挂调度：选择重发/空选择停止不得依赖
                // 采样目标非空（清空全部变量后采样入口早退，空 SELECT 将
                // 永远发不出去，目标继续采样）
                if self.scope_source_kind == 2 {
                    self.service_uart_control();
                }

                // 3.5 主机保活心跳（RTT/UART 下行 2s 一拍）：目标 6s 无下行
                // 即自停静默——引擎崩溃/拔线后目标不再空发
                self.service_host_heartbeat(now);

                // 4. 批量推送（33ms）——仅在示波激活或缓冲区存在未推送样本时调度，杜绝空转打断监视节拍
                let scope_flush_active = scope_active || !self.scope_buffer.is_empty();
                let now = Instant::now();
                if scope_flush_active && now >= self.next_scope_flush {
                    self.next_scope_flush = now + SCOPE_BATCH_INTERVAL;
                    self.flush_scope();
                }

                // 4.5 冻结取证快照：示波激活、源活着，却 >3s 无任何 EDT 帧——
                // 区分三层：读失败重开中（uart_fail_streak>0=CDC 驱动僵死）、
                // 链路静默（无错误也无帧=DAPLink USB 端点停转）、配置态问题
                // （rtt_config None/失配=目标重启等，自愈路径单独上报）
                if self.scope_source_kind == 2
                    && scope_active
                    && self.uart_source.is_some()
                    && now >= self.next_scope
                {
                    let silent = self
                        .last_edt_frame_at
                        .map(|t| now.duration_since(t) >= Duration::from_secs(3))
                        .unwrap_or(true);
                    let should_report = silent
                        && self
                            .last_freeze_report_at
                            .map(|t| now.duration_since(t) >= Duration::from_secs(5))
                            .unwrap_or(true);
                    if should_report {
                        self.last_freeze_report_at = Some(now);
                        let uart_lost = self.uart_source.as_ref().map(|u| u.frames_lost);
                        self.emit(Event::Log {
                            message: format!(
                                "EDT Scope Stream：示波激活但 {} 无帧——读失败重开 {} 次，已收 {} 帧（丢弃：无配置 {}/代际 {}/尺寸 {}/重复 {}，UART 帧缺失 {:?}），当前配置通道 {}",
                                self.last_edt_frame_at
                                    .map(|t| format!("{:?}", now.duration_since(t)))
                                    .unwrap_or_else(|| "启动以来".into()),
                                self.uart_fail_streak,
                                self.perf_frames,
                                self.edt_drop_noconfig,
                                self.edt_drop_gen,
                                self.edt_drop_size,
                                self.edt_drop_dup,
                                uart_lost,
                                self.rtt_config.as_ref().map(|c| c.channel_count).unwrap_or(0),
                            ),
                        });
                    }
                }

                track(
                    self.next_scope,
                    scope_active && !stream_running,
                    &mut next_due,
                );
                track(self.next_pump, stream_running, &mut next_due);
                track(self.next_scope_flush, scope_flush_active, &mut next_due);
                track(self.next_state_poll, true, &mut next_due);
                // 插帧激活或流式覆盖监视时 next_watch 不再推进（监视读在突发/流内完成），
                // 不纳入调度——否则过期截止让 next_due 永远在过去，
                // 主循环等待分支整体失效 → 满速空转（2026-10-02 复测实锤：
                // 48s 烧穿 40 万条事件缓冲）。同时把冷却下界纳入 watch_due，
                // 避免 WriteMemSync 提前置 next_watch=now 时冷却期内 100% 忙等。
                let stream_covers_watch_after = scope_active
                    && self.scope_source_kind == 0
                    && self
                        .backend
                        .as_ref()
                        .is_some_and(|b| b.uses_sampling_pipeline());
                let watch_due = self
                    .last_watch_sample
                    .map_or(self.next_watch, |last| self.next_watch.max(last + min_cooldown));
                track(
                    watch_due,
                    !self.watch_targets.is_empty()
                        && !self.watch_interleave_active
                        && !stream_covers_watch_after,
                    &mut next_due,
                );
            }
            // 停止重试的节流截止也要参与唤醒调度：空闲引擎下否则最长
            // 要等下一次状态轮询才到期
            track(
                self.edt_stop_next_try.unwrap_or_else(Instant::now),
                self.edt_stop_pending,
                &mut next_due,
            );

            // 4. 自适应等待：粗睡到临近，活跃采样（示波或变量监视）忙等收尾保证采样精度
            let active_sampling = !self.scope_targets.is_empty() || !self.watch_targets.is_empty();
            let wait_cap = if active_sampling {
                Duration::from_millis(100)
            } else {
                Duration::from_millis(20)
            };
            match next_due {
                Some(due) => {
                    let now = Instant::now();
                    if due > now {
                        let cap = if commands_pending {
                            Duration::from_millis(2)
                        } else {
                            wait_cap
                        };
                        let remain = (due - now).min(cap);
                        if self.scope_source_kind != 0 && !self.scope_targets.is_empty() {
                            // RTT/UART samples are produced on the target. A
                            // short host sleep is covered by the target buffer.
                            std::thread::sleep(remain);
                        } else if remain > Duration::from_micros(2500) {
                            std::thread::sleep(remain - Duration::from_micros(1800));
                        } else if active_sampling || commands_pending || stream_running {
                            // 等到**截断后的截止**（now + remain），不是原始 due——
                            // 旧实现 remain 被截到 2ms 却忙等到 due，命令积压时
                            // 一次空转可达整个等待窗（100ms）。
                            // 2ms 分片高分辨率等待：保留 shutdown 即时响应，
                            // 等待期从持续自旋改为定时器睡眠（CPU 大头）
                            let deadline = now + remain;
                            while Instant::now() < deadline && !self.shutdown {
                                let now3 = Instant::now();
                                if deadline - now3 > Duration::from_millis(2) {
                                    debug_core::timing::wait_until(now3 + Duration::from_millis(2));
                                } else {
                                    std::hint::spin_loop();
                                }
                            }
                        } else {
                            std::thread::sleep(remain);
                        }
                    }
                }
                None => std::thread::sleep(Duration::from_millis(5)),
            }
        }

        self.disconnect_backend();
        #[cfg(windows)]
        unsafe {
            windows_sys::Win32::Media::timeEndPeriod(1);
        }
    }

    /// 显式断开、换连接和退出共用清理路径，只清理本会话拥有的资源。
    fn disconnect_backend(&mut self) {
        // 弃养的旧引擎（attach-only 共存模式被分离）：跳过所有触碰目标的
        // 清理（RTT 停止帧/quirk 恢复/观察点/断点/resume）——旧引擎不拥有
        // 探针，这些操作会干扰接管的新会话（曾复现：新配置之后发 RTT 停止）
        let abandoned = self.abandoned.load(std::sync::atomic::Ordering::SeqCst);
        // 最后一次经仍存活的后端投递停止帧；结果在清理后如实记录
        let stop_outcome = if abandoned {
            Ok(())
        } else {
            self.edt_stop_link = self.scope_source_kind;
            self.send_edt_stop().map(|_| ())
        };
        // 停流式采样（幂等；probe-rs detach 前必须释放共享端点）
        if !abandoned {
            if let Some(b) = self.backend.as_mut() {
                b.scope_stream_stop();
                let _ = b.configure_buffered_scope(false);
            }
        }
        self.stream_started = false;
        self.watch_interleave_active = false;
        self.stream_watch.clear();
        self.stream_watch_blocks.clear();
        self.rtt_poller = None;
        self.uart_source = None;
        self.rtt_clock = edt_source::SampleClock::default();
        self.rtt_rate_hz = 1000.0;
        self.rtt_config = None;
        self.rtt_target_channels.clear();
        self.rtt_mapping_warning = None;
        self.mark_edt_selection_changed();
        self.rtt_scan_fail_streak = 0;
        // 断开后没有传输通道可继续投递停止帧，pending 不跨会话存活——
        // 否则重连后残留的停止意图会打断新会话的首次配置
        if let Err(reason) = stop_outcome {
            self.emit(Event::Log {
                message: format!(
                    "EDT Scope Stream：断开前停止命令未送达（{reason}），目标可能继续采样至缓冲溢出；重连后会自动重新配置"
                ),
            });
        }
        self.clear_edt_stop_state();
        if !abandoned {
            self.clear_owned_watchpoints();
        }
        let leftover_bps: Vec<u64> = self
            .applied_bps
            .iter()
            .chain(self.temp_bps.iter())
            .copied()
            .collect();
        if let Some(b) = self.backend.as_mut() {
            if !abandoned {
                for addr in &leftover_bps {
                    let _ = b.clear_breakpoint(*addr);
                }
                if !b.is_shared() && b.is_halted().unwrap_or(false) {
                    let _ = b.resume();
                }
            }
        }
        self.applied_bps.clear();
        self.temp_bps.clear();
        self.owned_watchpoints.clear();
        self.last_watchpoints_reported.clear();
        self.pending_dwt = None;
        self.bp_quota = None;
        self.last_state = None;
        self.scope_buffer.clear();
        if let Some(mut b) = self.backend.take() {
            if abandoned {
                // 弃养引擎只释放自身连接——不得恢复共享服务器的全局状态
                //（quirk 等，新会话正依赖）
                b.set_abandoned();
            }
            b.disconnect();
        }
    }

    /// 每轮命令处理预算：32 条**且** 8ms 墙钟（先到者生效）——命令计数挡不住
    /// 慢调用（ReadMemSync 单条最长 2s），墙钟预算在命令间隙让路给到期采样；
    /// 单条慢调用本身无法中断（同一探针访问必须串行）。预算内没处理完的留在
    /// 队列，返回 true 让主循环把等待上限压到 2ms 立即再来一轮（命令与采样
    /// 交错推进，而非命令独占线程）。
    fn drain_commands(&mut self) -> bool {
        const COMMAND_BUDGET: usize = 32;
        const COMMAND_WALL_BUDGET: Duration = Duration::from_millis(8);
        let round_start = Instant::now();
        let mut processed = 0usize;
        while processed < COMMAND_BUDGET {
            match self.cmd_rx.try_recv() {
                Ok(cmd) => {
                    self.handle_command(cmd);
                    processed += 1;
                    if round_start.elapsed() >= COMMAND_WALL_BUDGET {
                        return true;
                    }
                }
                Err(TryRecvError::Empty) => return false,
                Err(TryRecvError::Disconnected) => {
                    self.shutdown = true;
                    return false;
                }
            }
        }
        true
    }

    fn handle_command(&mut self, cmd: Command) {
        match cmd {
            Command::Connect(params) => {
                self.user_disconnected = false;
                self.disconnect_backend();
                self.params = Some(params);
                self.next_reconnect = Instant::now();
                self.try_reconnect();
            }
            Command::Disconnect => {
                self.user_disconnected = true;
                self.disconnect_backend();
                self.params = None;
                self.last_state = None;
                self.emit(Event::Disconnected {
                    reason: "用户断开".into(),
                });
            }
            Command::UpdateWatchTargets(targets) => {
                self.stream_dirty = true;
                let was_empty = self.watch_targets.is_empty();
                self.watch_targets = targets;
                if was_empty && !self.watch_targets.is_empty() {
                    self.next_watch = Instant::now();
                }
            }
            Command::UpdateScopeTargets(targets) => self.update_scope_targets(targets, None),
            Command::UpdateScopeBindings { targets, generation } => {
                self.update_scope_targets(targets, generation);
            }
            Command::SetScopeFreq(freq) => {
                self.stream_dirty = true;
                // 对齐 SetWatchFreq：非有限值回落引擎默认，防库直调注入 NaN
                let clamped = if freq.is_finite() {
                    freq.clamp(1.0, 5000.0)
                } else {
                    50.0
                };
                if self.scope_freq != clamped {
                    if self.edt_requested_rate_hz(self.scope_freq)
                        != self.edt_requested_rate_hz(clamped)
                    {
                        self.mark_edt_selection_changed();
                    }
                    self.scope_freq = clamped;
                    self.rebuild_scope_blocks();
                    self.next_scope = Instant::now();
                }
            }
            Command::SetRttReadLimit(bytes) => {
                if edt_source::is_valid_rtt_read_limit(bytes) {
                    self.rtt_read_limit = bytes;
                    if let Some(poller) = self.rtt_poller.as_mut() {
                        poller.set_read_limit(bytes);
                    }
                }
            }
            Command::SetWatchFreq(freq) => {
                self.stream_dirty = true;
                // clamp 对 NaN 返回 NaN → Duration::from_secs_f64 panic（库直调可达，
                // 引擎线程死亡且上层静默）；非有限值一律回落默认频率
                let clamped = if freq.is_finite() {
                    freq.clamp(1.0, 50.0)
                } else {
                    DEFAULT_WATCH_FREQ
                };
                self.watch_freq = clamped;
                let watch_interval = Duration::from_secs_f64(1.0 / clamped);
                let now = Instant::now();
                if let Some(last) = self.last_watch_sample {
                    let next_allowed = last + watch_interval;
                    self.next_watch = if next_allowed > now {
                        next_allowed
                    } else {
                        now
                    };
                } else {
                    self.next_watch = now;
                }
            }
            Command::SetBreakpoints(bps) => {
                self.breakpoints = bps;
                self.apply_breakpoints();
            }
            Command::SetScopeSourceWithRate { kind, port, baud, rate_hz } => {
                // Stop the old source first. No sampling or control dispatch runs between these steps.
                self.handle_command(Command::SetScopeSource { kind, port, baud });
                self.handle_command(Command::SetScopeFreq(rate_hz));
            }
            Command::SetScopeSource { kind, port, baud } => {
                // 幂等守卫：同源同参且 UART 链路健康 = 无操作。插件在
                // Connected/监督重连时会重发同源设置——此前会发停止、清
                // 配置、推 generation 并关闭健康 COM（审查问题 6）。需要
                // 重新确认选择时走 mark 路径，不经此处。
                if kind == 2
                    && self.scope_source_kind == 2
                    && port == self.uart_port
                    && baud == self.uart_baud
                    && self.uart_source.is_some()
                {
                    return;
                }
                // 换源一律先经"原链路"发停止指令（空选择）——包括 RTT→UART
                //（旧例外基于"UART 无下行/双路镜像"，均已过时：UART 有下行、
                // 镜像已废）。原链路停止后，新链路的首条 SELECT 重新启动采样
                //（目标侧 host_link 随下行帧来源翻转）。
                self.stop_edt_target();
                if let Some(b) = self.backend.as_mut() {
                    b.scope_stream_stop();
                    let _ = b.configure_buffered_scope(false);
                }
                self.stream_started = false;
                self.stream_dirty = true;
                self.watch_interleave_active = false;
                self.scope_buffer.clear();
                self.rtt_clock = edt_source::SampleClock::default();
                self.rtt_rate_hz = 1000.0;
                self.rtt_config = None;
                self.rtt_target_channels.clear();
                self.rtt_mapping_warning = None;
                self.mark_edt_selection_changed();
                self.scope_source_kind = kind;
                self.rtt_poller = None;
                self.uart_source = None;
                self.uart_port = port;
                self.uart_baud = baud;
                self.rtt_scan_fail_streak = 0;
                self.uart_fail_streak = 0;
                self.uart_995_streak = 0;
                self.uart_write_fail_streak = 0;
                self.edt_drop_noconfig = 0;
                self.edt_drop_gen = 0;
                self.edt_drop_size = 0;
                self.edt_drop_dup = 0;
                self.rebuild_edt_channel_map();
                self.next_scope = Instant::now();
            }
            Command::SetWatchpoints(addrs) => {
                self.program_watchpoints(&addrs);
                // 回报硬件**实际**状态（可能因比较器不可用而少于请求）：
                // 让"我点了清除"与"硬件里还剩什么"在控制台里一目了然
                let armed = self.read_watchpoints();
                if armed != self.last_watchpoints_reported {
                    self.last_watchpoints_reported = armed.clone();
                    self.emit(Event::Log {
                        message: if armed.is_empty() {
                            "数据观察点：已清除".to_string()
                        } else {
                            format!(
                                "数据观察点：已武装 [{}]",
                                armed
                                    .iter()
                                    .map(|a| format!("0x{a:08x}"))
                                    .collect::<Vec<_>>()
                                    .join(", ")
                            )
                        },
                    });
                }
            }
            Command::ReadWatchpoints { reply } => {
                let _ = reply.send(self.read_watchpoints());
            }
            Command::SetSymbolRefs(refs) => {
                self.symbol_refs = refs;
            }
            Command::Halt => {
                self.with_backend(|b| b.halt());
                self.poll_state();
            }
            Command::Resume => {
                self.held_break_addr = None;
                // 只有 resume 实际成功才置 running 边沿：Transfer 失败时
                // 目标仍停着，发假 Running 会让下次 poll 出假边沿重报同一次停住
                if self.resume_over_breakpoint() {
                    self.mark_running();
                }
                self.poll_state();
            }
            Command::Step => {
                self.step_over_breakpoint();
                // 单步落点恰为另一断点时（断点行只剩一条指令常见），
                // halted→halted 无边沿会漏报命中：与 step_over/step_out 一致，
                // 强制置 running 边沿让 poll_state 走完整上报。
                // 注意 landed_on_breakpoint 必须在 poll_state 之前调用（置边沿），
                // 两条路径都要 poll_state，差别只在是否补发快照。
                let landed = self.landed_on_breakpoint(None);
                self.poll_state();
                if !landed {
                    self.send_regs_and_stack();
                }
            }
            Command::StepOver { next_line_addr } => {
                self.step_over(next_line_addr);
            }
            Command::StepOut => {
                self.step_out();
            }
            Command::Reset => {
                self.rtt_request_generation =
                    self.rtt_request_generation.wrapping_add(1).max(1);
                self.rtt_config = None;
                // 只清索引基准，保留时间轴与丢样计数：目标复位后索引从新
                // 基数计数，整体清零会让首个样本时间戳从时间轴当前位置倒回
                self.rtt_clock.reset_index_base();
                self.rtt_selection_dirty = true;
                self.rtt_control_sent_at = None;
                // 复位重启目标：旧 poller 的游标/解码器/计数全部失效，
                // 直接丢弃走重建路径（RdOff 回退检测是漏网时的兜底）；
                // 旧会话的停止意图随目标复位一并作废
                self.rtt_poller = None;
                self.clear_edt_stop_state();
                self.held_break_addr = None;
                self.clear_temp_bps();
                // 标准调试器复位流程：reset halt → 已知停住状态下重下断点
                // （系统复位清空 FPB，且复位进行中写 FPB 会竞态丢失）→ 恢复运行
                self.with_backend(|b| b.reset_and_halt());
                self.applied_bps.clear();
                self.apply_breakpoints();
                if self.backend.is_some() && self.with_backend(|b| b.resume()).is_some() {
                    self.mark_running();
                }
                self.poll_state();
            }
            Command::WriteMemSync { addr, data, reply } => {
                let result = match self.with_backend(|b| b.write_bytes(addr, &data)) {
                    Some(()) => Ok(()),
                    // None = 未连接，或写入出错（on_backend_error 已限流上报）
                    None => Err("写内存失败（目标未连接或写入报错，详见引擎错误日志）".to_string()),
                };
                // 写入后刷新一次 watch（写的是被监视变量时立刻反映）
                self.next_watch = Instant::now();
                let _ = reply.send(result);
            }
            Command::ReadMemSync { addr, size, reply } => {
                // 这是"请求-应答"语义：错误应当交回**调用方**判断 —— 调用栈回溯把
                // 越界读当作"到达栈顶"从而就地停止扫描，属于预期内的正常终止。
                // 因此不要再走 on_backend_error 发全局错误事件，否则每次回溯都会往
                // 控制台刷一条"已拒绝下发"，用户会以为出故障了。
                // 只有致命错误（连接丢失）仍需上报并处理。
                // 未连接：直接回错给调用方，不经 on_backend_error——断开后插件的
                // 指针回溯等仍会发 read_mem，此前每次都连发 State+Disconnected 事件
                let result = match self.backend.as_mut() {
                    None => Err("引擎未连接".to_string()),
                    Some(b) => match b.read_bytes(addr, size) {
                        Ok(v) => Ok(v),
                        Err(e) if e.is_fatal() => {
                            let msg = e.to_string();
                            self.on_backend_error(e);
                            Err(msg)
                        }
                        Err(e) => Err(e.to_string()),
                    },
                };
                let _ = reply.send(result);
            }
            Command::ReadFault { reply } => {
                let result = match self.backend.as_mut() {
                    Some(backend) => fault::capture(backend.as_mut()),
                    None => Err("Engine is disconnected".into()),
                };
                let _ = reply.send(result);
            }
            Command::Mmio { addr, width, access, reply } => {
                let result = match self.backend.as_mut() {
                    None => Err("引擎未连接".to_string()),
                    Some(backend) => {
                        let result = match access {
                            MmioAccess::Read { count } => backend.read_mmio(addr, width, count),
                            MmioAccess::Write { value } => {
                                backend.write_mmio(addr, width, value).map(|()| Vec::new())
                            }
                        };
                        result.map_err(|error| {
                            let message = error.to_string();
                            if error.is_fatal() {
                                self.on_backend_error(error);
                            }
                            message
                        })
                    }
                };
                let _ = reply.send(result);
            }
            Command::RequestRegsAndStack => {
                self.send_regs_and_stack();
            }
            Command::SetEdtTargetDropsAddr(addr) => {
                self.edt_target_drops_addr = addr;
                // 地址撤销/变更即清缓存计数：旧固件的计数不得留在
                // scope_perf 里误导故障判断
                self.edt_target_drops = None;
                self.next_edt_drops_poll = Instant::now();
            }
            Command::SetEdtRttCbAddr(addr) => {
                if self.edt_rtt_cb_addr != addr {
                    self.edt_rtt_cb_addr = addr;
                    self.rtt_scan_fail_streak = 0;
                    self.rtt_hint_retry_at = Instant::now();
                    self.next_scope = self.rtt_hint_retry_at;
                    if addr.is_none() && self.rtt_poller.take().is_some() {
                        self.reset_rtt_attachment();
                    }
                }
            }
            Command::SetPollSuppression { enabled } => {
                self.poll_suppressed = enabled;
            }
            Command::ScopePerf { reply } => {
                let rtt_ring = self.rtt_poller.as_ref().map(|p| serde_json::json!({
                    "backlogBytes": p.scope.backlog_bytes,
                    "peakBacklogBytes": p.scope.peak_backlog_bytes,
                    "capacityBytes": p.scope.buf_size,
                    "maxDrainUs": p.scope.max_drain_us,
                }));
                let v = serde_json::json!({
                    "bursts": self.perf_bursts,
                    "frames": self.perf_frames,
                    "burstWallUs": self.perf_burst_wall_us,
                    "framesDegraded": self.perf_frames_degraded,
                    "edtRttReadLimitBytes": self.rtt_read_limit,
                    "edtFramesLost": self
                        .rtt_poller
                        .as_ref()
                        .map(|p| p.scope.frames_lost)
                        .unwrap_or(0),
                    "edtSamplesLost": self.rtt_clock.samples_lost,
                    "edtBadFrames": self.rtt_poller.as_ref().map(|p| p.bad_frames()).unwrap_or(0),
                    "edtScopeBadFrames": self.rtt_poller.as_ref().map(|p| p.scope.bad_frames()),
                    "edtScopeSlowDrains": self.rtt_poller.as_ref().map(|p| p.scope.slow_drains),
                    "edtScopeRttRing": rtt_ring,
                    "edtSlowDrains": self.rtt_poller.as_ref().map(|p| {
                        p.scope.slow_drains
                            + p.log.as_ref().map(|c| c.slow_drains).unwrap_or(0)
                    }).unwrap_or(0),
                    "edtStopPending": self.edt_stop_pending,
                    "edtScopeTargetDrops": self.edt_target_drops,
                    "edtRateHz": self.rtt_rate_hz,
                    "edtConfirmedRateHz": self.confirmed_rtt_rate_hz(),
                    "edtRequestedRateHz": (self.scope_source_kind == 1).then(|| self.edt_requested_rate_hz(self.scope_freq)),
                    "scopeSourceKind": self.scope_source_kind,
                    "scopeBindingGeneration": self.scope_generation,
                    "edtChannelCount": self.rtt_config.as_ref().map(|c| c.channel_count),
                    "edtChannelAddresses": self.rtt_config.as_ref().and_then(|c| c.addresses.as_ref()),
                    "edtChannelSizes": self.rtt_config.as_ref().map(|c| &c.sizes),
                    "edtGeneration": self.rtt_config.as_ref().and_then(|c| c.generation),
                    "edtRequestedGeneration": self.rtt_request_generation,
                    "edtControlPending": self.rtt_selection_dirty,
                    "edtDropNoConfig": self.edt_drop_noconfig,
                    "edtUartFramesLost": self.uart_source.as_ref().map(|u| u.frames_lost),
                    "edtDropGen": self.edt_drop_gen,
                    "edtDropSize": self.edt_drop_size,
                    "edtDropDup": self.edt_drop_dup,
                    "edtUnmappedTargets": self.scope_targets.iter().zip(&self.rtt_target_channels)
                        .filter_map(|(target, channel)| channel.is_none().then_some(target.addr)).collect::<Vec<_>>(),
                    "extractUs": self.perf_extract_us,
                    "probeRead32Retries": debug_core::probers_backend::SCOPE_READ32_RETRIES.load(std::sync::atomic::Ordering::Relaxed),
                    "probeBlocksDegraded": debug_core::probers_backend::SCOPE_BLOCKS_DEGRADED.load(std::sync::atomic::Ordering::Relaxed),
                    "probeCoreAcquireUs": debug_core::probers_backend::CORE_ACQUIRE_US.load(std::sync::atomic::Ordering::Relaxed),
                    "pipelineSubmitted": debug_core::cmsisdap_pipeline::PIPELINE_SUBMITTED.load(std::sync::atomic::Ordering::Relaxed),
                    "pipelineBackpressure": debug_core::cmsisdap_pipeline::PIPELINE_BACKPRESSURE.load(std::sync::atomic::Ordering::Relaxed),
                    "pipelineSkipped": debug_core::cmsisdap_pipeline::PIPELINE_SKIPPED.load(std::sync::atomic::Ordering::Relaxed),
                    "pipelineDegraded": debug_core::cmsisdap_pipeline::PIPELINE_DEGRADED.load(std::sync::atomic::Ordering::Relaxed),
                    "pipelineOutRecycled": debug_core::cmsisdap_pipeline::PIPELINE_OUT_RECYCLED.load(std::sync::atomic::Ordering::Relaxed),
                });
                let _ = reply.send(Ok(v));
            }
            Command::Shutdown => {
                self.shutdown = true;
            }
        }
    }

    fn try_reconnect(&mut self) {
        let now = Instant::now();
        if now < self.next_reconnect {
            return;
        }
        self.next_reconnect = now + RECONNECT_INTERVAL;
        let Some(params) = self.params.clone() else {
            return;
        };

        let mut backend: Box<dyn DebugBackend> = match params.kind {
            BackendKind::ProbeRs => Box::new(
                ProbeRsBackend::new(params.target.clone().unwrap_or_default(), params.speed_hz)
                    .with_serial(params.probe_serial.clone()),
            ),
            BackendKind::Openocd => {
                let openocd = params
                    .openocd_path
                    .clone()
                    .unwrap_or_else(|| "openocd".into());
                let cfg = params.cfg_file.clone().unwrap_or_default();
                let scripts = params.scripts_dir.clone().map(std::path::PathBuf::from);
                Box::new(
                    OpenOcdBackend::new(openocd, cfg, scripts, params.speed_hz)
                        .with_attach_only(params.attach_only)
                        .with_tcl_port(params.tcl_port),
                )
            }
            BackendKind::Sim => Box::new(debug_core::sim::SimBackend::new()),
        };

        match backend.connect() {
            Ok(()) => {
                self.backend = Some(backend);
                self.last_state = None;
                self.scope_buffer.clear();
                self.rebuild_scope_blocks();
                self.emit(Event::Connected {
                    description: match params.kind {
                        // 带上实际生效的 SWD 时钟：用户改了速度配置后能在此核对
                        BackendKind::ProbeRs => format!(
                            "probe-rs 已连接 {} @{}kHz",
                            params.target.as_deref().unwrap_or("auto"),
                            params.speed_hz / 1000
                        ),
                        BackendKind::Openocd => {
                            format!(
                                "OpenOCD 已连接 (Tcl {}) @{}kHz",
                                params.tcl_port,
                                params.speed_hz / 1000
                            )
                        }
                        BackendKind::Sim
                            if self.scope_source_kind == 2 || params.carrier_uart =>
                        {
                            format!(
                                "UART 数据源已连接（{} @{}）——无调试会话，数据经串口",
                                self.uart_port, self.uart_baud
                            )
                        }
                        BackendKind::Sim => "仿真后端已连接（信号区 0x20000000-0x200000FF）".into(),
                    },
                });
                self.apply_breakpoints();
                // 重连后一并把已配置的数据观察点重新编程（与断点同等待遇，
                // 否则探针掉线重连后 UI 显示观察点仍在、硬件里其实已丢）
                let wps = self.watchpoints.clone();
                if !wps.is_empty() {
                    self.program_watchpoints(&wps);
                }
            }
            Err(e) => {
                if params.attach_only {
                    // attach-only 不自动重试（探针可能被调试器占用），但必须发事件：
                    // 此前静默清空 params，UI 永远等不到 Disconnected，只能靠超时猜
                    self.emit(Event::Disconnected {
                        reason: format!("连接失败（attach-only 模式不自动重试）: {e}"),
                    });
                    self.params = None;
                } else {
                    self.emit(Event::Log {
                        message: format!("连接失败，1 秒后重试: {e}"),
                    });
                }
            }
        }
    }

    /// 目标侧丢弃计数：每秒读 4 字节（best-effort），供 perf 面板判别
    /// 缺样来源——缓冲溢出（目标丢弃计数同步增长）vs 任务速率低于
    /// 配置速率（目标丢弃计数不动而缺样增长）
    fn poll_edt_target_drops(&mut self) {
        if self.scope_source_kind == 1
            && self.edt_target_drops_addr.is_some()
            && Instant::now() >= self.next_edt_drops_poll
        {
            self.next_edt_drops_poll = Instant::now() + Duration::from_secs(1);
            let read_res = match (self.edt_target_drops_addr, self.backend.as_mut()) {
                (Some(addr), Some(b)) => Some(b.read_bytes(u64::from(addr), 4)),
                _ => None,
            };
            match read_res {
                Some(Ok(bytes)) if bytes.len() == 4 => {
                    self.edt_target_drops = Some(u32::from_le_bytes(bytes.try_into().unwrap()));
                }
                Some(Err(err)) if err.is_fatal() => {
                    self.on_backend_error(err);
                }
                _ => {}
            }
        }
    }

    fn on_backend_error(&mut self, err: BackendError) {
        if err.is_fatal() {
            if self.scope_source_kind == 1
                && !self.scope_targets.is_empty()
                && self.rtt_poller.is_some()
                && Instant::now() >= self.next_reconnect
                && self.backend.as_mut().is_some_and(|b| b.reopen_shared_rtt_transport())
            {
                let now = Instant::now();
                self.next_reconnect = now + RECONNECT_INTERVAL;
                self.next_scope = now;
                self.emit(Event::Log {
                    message: format!("EDT RTT：已恢复现有调试会话的 Tcl 连接（{err}）"),
                });
                return;
            }
            if let Some(mut b) = self.backend.take() {
                b.disconnect();
            }
            self.stream_started = false;
            self.watch_interleave_active = false;
            self.stream_watch.clear();
            self.stream_watch_blocks.clear();
            self.rtt_poller = None;
            if self.scope_source_kind != 2 {
                self.rtt_config = None;
                self.rtt_target_channels.clear();
                self.rtt_mapping_warning = None;
                self.clear_edt_stop_state();
            }
            self.applied_bps.clear();
            self.temp_bps.clear();
            self.owned_watchpoints.clear();
            self.last_watchpoints_reported.clear();
            self.pending_dwt = None;
            self.bp_quota = None;
            self.held_break_addr = None;
            self.scope_buffer.clear();
            self.last_state = None;
            if self.params.as_ref().is_some_and(|p| p.attach_only) {
                self.params = None;
            }
            self.emit(Event::State {
                state: TargetState::Disconnected,
            });
            self.emit(Event::Disconnected {
                reason: err.to_string(),
            });
        } else {
            // 同文本限流：坏地址的采样目标会以采样频率（最高 1kHz）持续失败，
            // 不限流会刷爆事件通道和前端控制台渲染
            let message = err.to_string();
            let now = Instant::now();
            if message != self.last_error_text || now >= self.last_error_at + Duration::from_secs(1)
            {
                self.last_error_text = message.clone();
                self.last_error_at = now;
                self.emit(Event::Error { message });
            }
        }
    }

    fn with_backend<T>(
        &mut self,
        f: impl FnOnce(&mut Box<dyn DebugBackend>) -> Result<T, BackendError>,
    ) -> Option<T> {
        match f(self.backend.as_mut()?) {
            Ok(v) => Some(v),
            Err(e) => {
                self.on_backend_error(e);
                None
            }
        }
    }

    fn apply_breakpoints(&mut self) {
        if self.backend.is_none() {
            return;
        }
        // 硬件断点配额（每会话查询一次；probe-rs 可查，OpenOCD 无法可靠查询）
        if self.bp_quota.is_none() {
            self.bp_quota = self.backend.as_mut().and_then(|b| b.hw_breakpoint_quota());
        }
        let desired: Vec<u64> = self.breakpoints.iter().map(|b| b.addr & !1).collect();
        let applied = self.applied_bps.clone();
        for addr in &applied {
            if !desired.contains(addr) {
                self.with_backend(|b| b.clear_breakpoint(*addr));
            }
        }
        // 只把实际写入成功的地址记入 applied_bps：
        // 失败项留在账外等下次重试；fatal 断线时 on_backend_error 已清空
        // applied_bps，此处直接返回避免用旧列表覆写（否则重连后断点静默丢失）
        let mut next_applied: Vec<u64> = Vec::with_capacity(desired.len());
        for addr in &desired {
            if self.backend.is_none() {
                return;
            }
            if applied.contains(addr) {
                next_applied.push(*addr);
                continue;
            }
            // 配额已用尽：后续断点必然失败，提示并停止尝试
            if let Some((used, total)) = self.bp_quota {
                if next_applied.len() >= total {
                    self.emit(Event::Log {
                        message: format!(
                            "硬件断点配额用尽（{used}/{total}）：0x{addr:08x} 未设置，已停用"
                        ),
                    });
                    break;
                }
            }
            if self.with_backend(|b| b.set_breakpoint(*addr)).is_some() {
                next_applied.push(*addr);
            } else {
                let note = self
                    .bp_quota
                    .map(|(used, total)| format!("（硬件断点已用 {used}/{total}）"))
                    .unwrap_or_default();
                self.emit(Event::Log {
                    message: format!("设置断点 0x{addr:08x} 失败{note}"),
                });
            }
        }
        if self.backend.is_none() {
            return;
        }
        self.applied_bps = next_applied;
    }

    fn poll_state(&mut self) {
        // DWT 匹配状态取样：**必须在 is_halted() 之前**（见 pending_dwt 字段注释）——
        // 读 DHCSR / 重新 attach 访问端口会把标志清掉。
        // 只在武装了观察点时取样，避免给普通会话增加 PPB 访问。
        if self.owned_watchpoints.is_empty() {
            self.pending_dwt = None;
        } else {
            let fresh = self.sample_dwt();
            // 仅当"新取样也有命中信号"或"手上还没有取样"时覆盖：武装期（更早）那次取样
            // 若已经看到标志，它的价值高于这里可能已被清干净的读数。
            if Self::dwt_looks_hit(fresh.0, &fresh.1) || self.pending_dwt.is_none() {
                self.pending_dwt = Some(fresh);
            }
        }
        let Some(halted) = self.with_backend(|b| b.is_halted()) else {
            return;
        };
        let changed = self.last_state != Some(halted);
        if changed {
            self.last_state = Some(halted);
            self.emit(Event::State {
                state: if halted {
                    TargetState::Halted
                } else {
                    TargetState::Running
                },
            });
            if halted {
                self.clear_temp_bps();
                self.on_halted();
            } else {
                self.held_break_addr = None;
            }
        }
    }

    /// 停住时的断点命中判定 + 条件求值（对照 _service_breakpoint_state）。
    fn on_halted(&mut self) {
        // 热点观察点提醒：同一次武装期间"短时间内反复停住"说明被观察的地址每圈都会被
        // 访问，点「继续」会在毫秒级内再次命中 —— 用户极易误以为"观察点取消了却还在停"。
        // 判定**不能只靠 FUNCTION.MATCHED**：实测部分停机不带该位，会漏报（踩过）。
        let now = Instant::now();
        if !self.owned_watchpoints.is_empty() && !self.hot_warned {
            if let Some(prev) = self.last_halt_at {
                if now.duration_since(prev) < Duration::from_millis(1500) {
                    self.hot_warned = true;
                    let list = self
                        .owned_watchpoints
                        .iter()
                        .map(|(_, a)| format!("0x{a:08x}"))
                        .collect::<Vec<_>>()
                        .join(", ");
                    self.emit(Event::Log {
                        message: format!(
                            "⚠ {list} 每圈都会被访问：点「继续」会立刻再停。\
                             要恢复自由运行请先清除观察点（右键「清除数据观察点」，\
                             或点监视面板标题上的观察点计数）"
                        ),
                    });
                }
            }
        }
        self.last_halt_at = Some(now);

        // 数据观察点命中检测。**两个信号必须都看**（实测 G431，0b0110）：
        //   · 写访问命中 → dwt::DFSR.DWTTRAP=1，但 FUNCTION.MATCHED 常为 0
        //   · 读访问命中 → FUNCTION.MATCHED=1，但 dwt::DFSR.DWTTRAP 为 0
        // 只看 MATCHED 会把"写命中"误报成"未命中"（用户就踩到这个），
        // 只看 dwt::DFSR 又会漏掉读命中。MATCHED 的额外价值是能定位**是哪个比较器**命中；
        // MATCHED 的时效性靠"命中后关→开比较器"维持（写 0 到 FUNCTION 清除该位）。
        // 这里只**记录**命中描述，日志统一在拿到 PC 之后发一行。
        let watchpoints = self.owned_watchpoints.clone();
        let mut watch_hit: Option<String> = None;
        let mut watch_address = None;
        if !watchpoints.is_empty() {
            // 优先用 `poll_state` 入口取样的原值（最早时刻，标志还没被 PPB 访问清掉）；
            // 取样里看不出命中时，回退就地面读一次 —— 覆盖"取样时还在跑、之后才停住"
            // 的场景，与修复前行为一致，不引入回归。
            let (dfsr, fns) = match self.pending_dwt.take() {
                Some((d, f)) if Self::dwt_looks_hit(d, &f) => (d, f),
                _ => self.sample_dwt(),
            };
            let dwt_trap = dfsr & (1 << 2) != 0;
            for &(n, addr) in &watchpoints {
                let func = dwt::DWT_FUNCTION + 0x10 * n as u64;
                if fns.get(n).is_some_and(|fv| fv & (1 << 24) != 0)
                    && self.with_backend(|b| Self::watchpoint_is_ours(b.as_mut(), n, addr))
                        == Some(true)
                {
                    watch_hit = Some(format!("{addr:#010x}"));
                    watch_address = Some(addr);
                    self.with_backend(|b| b.write_u32(func, 0));
                    self.with_backend(|b| {
                        let fn_val = if dwt::is_armv8m(b.as_mut()) {
                            dwt::DWT_V2_FN_DATA_RW_4B
                        } else {
                            dwt::DWT_FN_DATA_RW_4B
                        };
                        b.write_u32(func, fn_val)
                    });
                }
            }
            // MATCHED 没能定位时，用 dwt::DFSR 兜底（写命中走这条路）
            if watch_hit.is_none() && dwt_trap {
                watch_hit = Some(if watchpoints.len() == 1 {
                    watch_address = Some(watchpoints[0].1);
                    format!("{:#010x}", watchpoints[0].1)
                } else {
                    format!("（已武装 {} 个之一）", watchpoints.len())
                });
            }
            // 写 1 清除调试事件标志：共享调试会话中仅清除本引擎处理的 DWTTRAP 位，避免误清外部 GDB 的 BKPT 等标志
            if dwt_trap {
                let clear_mask = if self.backend.as_ref().is_some_and(|b| b.is_shared()) {
                    1 << 2
                } else {
                    dfsr
                };
                self.with_backend(|b| b.write_u32(dwt::DFSR, clear_mask));
            }
        }
        if let Some(Ok(Some(snapshot))) = self.backend.as_mut().map(|b| fault::capture(b.as_mut())) {
            self.emit(Event::Fault { snapshot });
        }
        let pc = self.with_backend(|b| b.read_core_register("pc")).map(|pc| pc & !1);
        if watch_hit.is_some() {
            self.emit(Event::WatchpointHit { address: watch_address, pc });
        }
        let Some(pc) = pc else {
            self.send_regs_and_stack();
            return;
        };

        // 若本次停住由 DWT 数据观察点触发，不得被邻近条件断点的假条件自动 resume 吞掉
        if let Some(desc) = watch_hit {
            self.emit(Event::Log {
                message: format!("数据观察点命中 {desc} → 停住 @ 0x{pc:08x}"),
            });
            // 观察点语义说明只在**每个会话提示一次**：地址匹配（值不变也停）+
            // Cortex-M 非精确事件（停止位置在访问之后）。长期说明留在
            // Watch 面板的提示与 docs，不逐次刷屏。
            if !self.watch_hint_shown {
                self.watch_hint_shown = true;
                self.emit(Event::Log {
                    message:
                        "说明：数据观察点按地址匹配（值不变也会停），且停止位置会落在触发访问之后\
                              若干条指令（Cortex-M 非精确调试事件）—— 本条仅提示一次"
                            .to_string(),
                });
            }
            self.send_regs_and_stack();
            return;
        }

        // 匹配断点：PC、PC-2、PC-4（硬件断点偏移）
        let hit = self
            .breakpoints
            .iter()
            .find(|bp| {
                let a = bp.addr & !1;
                a == pc || a == pc.wrapping_sub(2) || a == pc.wrapping_sub(4)
            })
            .cloned();

        let Some(bp) = hit else {
            // 非用户断点触发。控制台保持**每次停住一行**（观察点命中已在上方提前处理）。
            self.emit(Event::Log {
                message: format!("已停住 @ 0x{pc:08x}"),
            });
            self.send_regs_and_stack();
            return;
        };

        if self.held_break_addr == Some(bp.addr & !1) {
            return; // 已上报过
        }

        // 条件求值
        let mut condition_error = None;
        if !bp.condition.trim().is_empty() {
            match self.eval_condition(&bp.condition) {
                Ok(true) => {}
                Ok(false) => {
                    // 条件为假：跳过断点继续跑。
                    // step_past 落点恰为另一断点时不得 resume——OpenOCD 会摘掉
                    // 落点断点跑过去而静默丢命中（与 resume_over_breakpoint/
                    // step_over/step_out 三处防护对齐）；landed_on_breakpoint 已置
                    // 停机边沿，下一轮 poll 在新 PC 上正常上报命中
                    self.step_past_breakpoint(bp.addr & !1);
                    if !self.landed_on_breakpoint(None) {
                        // 与 Resume/Reset 路径对齐：只有 resume 实际成功才置
                        // running 边沿——Transfer 失败时目标仍停着，发假 Running
                        // 会让下次 poll 出假边沿重报同一次停住
                        if self.with_backend(|b| b.resume()).is_some() {
                            self.mark_running();
                        }
                    }
                    return;
                }
                Err(e) => {
                    // 条件出错：按命中处理并附带错误（偏安全）
                    condition_error = Some(e);
                }
            }
        }

        self.held_break_addr = Some(bp.addr & !1);
        self.emit(Event::BreakpointHit {
            pc,
            condition_error,
        });
        self.send_regs_and_stack();
    }

    fn eval_condition(&mut self, source: &str) -> Result<bool, String> {
        let mut ctx: HashMap<String, f64> = HashMap::new();
        // 寄存器上下文
        for reg in [
            "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "r10", "r11", "r12", "sp",
            "lr", "pc", "xpsr",
        ] {
            if let Some(v) = self.with_backend(|b| b.read_core_register(reg)) {
                ctx.insert(reg.to_string(), v as f64);
                ctx.insert(reg.to_uppercase(), v as f64);
            }
        }
        // 符号上下文
        let refs = self.symbol_refs.clone();
        for sym in refs {
            if let Some(bytes) = self.with_backend(|b| b.read_bytes(sym.addr, sym.size as usize)) {
                let value = conditions::decode_scalar(&bytes, sym.signed);
                ctx.insert(sym.name.clone(), value);
            }
        }
        conditions::evaluate(source, &ctx)
    }

    /// 跳过当前地址的断点单步（remove → step → re-set）。
    fn step_past_breakpoint(&mut self, addr: u64) {
        self.with_backend(|b| b.clear_breakpoint(addr));
        self.with_backend(|b| b.step());
        self.with_backend(|b| b.set_breakpoint(addr));
    }

    fn clear_temp_bps(&mut self) {
        let bps = std::mem::take(&mut self.temp_bps);
        for addr in bps {
            // 与用户断点重合的不清（apply_breakpoints 维护）
            if !self.applied_bps.contains(&addr) {
                self.with_backend(|b| b.clear_breakpoint(addr));
            }
        }
    }

    /// Step Over：临时断点在下一源码行（或调用指令落点），resume 后停住。
    fn step_over(&mut self, next_line_addr: Option<u64>) {
        let Some(pc) = self.with_backend(|b| b.read_core_register("pc")) else {
            return;
        };
        let pc = pc & !1;

        // 目标临时断点地址
        let target = next_line_addr.map(|a| a & !1).or_else(|| {
            // 无行表：读指令判断是否 call
            let bytes = self.with_backend(|b| b.read_bytes(pc, 4))?;
            thumb::call_instruction_len(&bytes).map(|len| pc + len as u64)
        });

        match target {
            Some(addr) if addr != pc => {
                // 若停在用户/临时断点上先跳过一步再继续
                if self.applied_bps.contains(&pc) || self.temp_bps.contains(&pc) {
                    self.step_past_breakpoint(pc);
                    // 单步落点可能恰是目标行/其它断点（断点行只剩一条指令时常见）。
                    // 此时不能 resume：OpenOCD 会把 resume_pc 上的断点摘掉跑过去
                    // （步进静默变自由跑）→ 按"已到达"处理，置边沿走完整上报
                    if self.landed_on_breakpoint(Some(addr)) {
                        self.held_break_addr = None;
                        self.poll_state();
                        return;
                    }
                }
                if !self.applied_bps.contains(&addr) && !self.temp_bps.contains(&addr) {
                    if self.with_backend(|b| b.set_breakpoint(addr)).is_none() {
                        // 临时断点写入失败（例如硬件比较器耗尽）：严禁 resume 导致芯片跑飞
                        self.emit(Event::Log {
                            message: format!("Step Over 失败：无法在 0x{addr:08x} 设置临时断点，已保持暂停"),
                        });
                        self.poll_state();
                        return;
                    }
                    self.temp_bps.push(addr);
                }
                self.held_break_addr = None;
                if self.with_backend(|b| b.resume()).is_some() {
                    self.mark_running();
                }
                self.poll_state();
            }
            _ => {
                // 非调用指令：普通单步
                self.step_over_breakpoint();
                self.poll_state();
                self.send_regs_and_stack();
            }
        }
    }

    /// Step Out：LR 临时断点后 resume。
    fn step_out(&mut self) {
        let Some(lr) = self.with_backend(|b| b.read_core_register("lr")) else {
            return;
        };
        let lr = lr & !1;
        if lr < 0x100 {
            self.emit(Event::Log {
                message: "LR 无效，无法 Step Out".into(),
            });
            return;
        }
        if let Some(pc) = self.with_backend(|b| b.read_core_register("pc")) {
            let pc = pc & !1;
            if self.applied_bps.contains(&pc) || self.temp_bps.contains(&pc) {
                self.step_past_breakpoint(pc);
                // 断点指令是函数末条时，单步落点恰为 LR → 已到达，不能 resume
                if self.landed_on_breakpoint(Some(lr)) {
                    self.held_break_addr = None;
                    self.poll_state();
                    return;
                }
            }
        }
        if !self.applied_bps.contains(&lr) && !self.temp_bps.contains(&lr) {
            if self.with_backend(|b| b.set_breakpoint(lr)).is_none() {
                self.emit(Event::Log {
                    message: format!("Step Out 失败：无法在 LR 0x{lr:08x} 设置临时断点，已保持暂停"),
                });
                self.poll_state();
                return;
            }
            self.temp_bps.push(lr);
        }
        self.held_break_addr = None;
        if self.with_backend(|b| b.resume()).is_some() {
            self.mark_running();
        }
        self.poll_state();
    }

    /// resume 发出后强制记为 running 并发事件。
    /// 目标可能在下一次 poll 之前就再次停住（临时断点几微秒内命中），
    /// 若不强制置边沿，poll_state 会看到 halted→halted 而漏掉整个停住流程
    /// （不发 State/RegsAndStack、不清临时断点 → 步进"卡死"）。
    fn mark_running(&mut self) {
        if self.backend.is_none() {
            return; // resume 失败已断线，不发假 Running
        }
        self.last_state = Some(false);
        self.held_break_addr = None;
        self.emit(Event::State {
            state: TargetState::Running,
        });
    }

    /// step_past 后检查落点是否已在断点上（`extra` 额外视为目标地址）。
    /// 是则置 running 边沿并返回 true——调用方应直接 poll_state 完成上报，
    /// 不得再 resume（OpenOCD 的 resume 会摘掉 resume_pc 上的断点跑过去，
    /// 静默吞掉本次命中，步进会变成自由跑）。
    fn landed_on_breakpoint(&mut self, extra: Option<u64>) -> bool {
        let Some(pc) = self.with_backend(|b| b.read_core_register("pc")) else {
            return false;
        };
        let pc = pc & !1;
        let on_bp =
            extra == Some(pc) || self.applied_bps.contains(&pc) || self.temp_bps.contains(&pc);
        if on_bp {
            self.last_state = Some(false);
        }
        on_bp
    }

    /// 返回 true 表示已成功发出 resume；false 表示未 resume
    /// （resume 失败，或 step_past 后落点即另一断点——此时已置边沿待上报）。
    fn resume_over_breakpoint(&mut self) -> bool {
        // 若当前 PC 停在用户/临时断点上，需要先跳过再 resume
        if let Some(pc) = self.with_backend(|b| b.read_core_register("pc")) {
            let pc = pc & !1;
            let on_bp = self.applied_bps.contains(&pc) || self.temp_bps.contains(&pc);
            if on_bp {
                self.step_past_breakpoint(pc);
                if self.landed_on_breakpoint(None) {
                    return false;
                }
            }
        }
        self.with_backend(|b| b.resume()).is_some()
    }

    fn step_over_breakpoint(&mut self) {
        if let Some(pc) = self.with_backend(|b| b.read_core_register("pc")) {
            let pc = pc & !1;
            if self.applied_bps.contains(&pc) || self.temp_bps.contains(&pc) {
                self.step_past_breakpoint(pc);
                return;
            }
        }
        self.with_backend(|b| b.step());
    }

    fn sample_watch(&mut self) {
        // sim 承载（UART 数据源的引擎载体）：sim 信号区是假值，绝不能喂给
        // 用户造成"监视在刷新"的误判。UART 源不承载监视链路（监视值仅
        // SWD/RTT 插帧来源），此门禁防止承载中误入其它源的静默假值。
        // 显式选择 sim 后端的会话（carrier_uart=false）不受影响。
        if self.params.as_ref().is_some_and(|p| {
            p.kind == BackendKind::Sim && (p.carrier_uart || self.scope_source_kind == 2)
        }) {
            return;
        }
        let halted = self.last_state.unwrap_or(false);
        let targets: Vec<MemTarget> = self
            .watch_targets
            .iter()
            .filter(|t| halted || t.auto_refresh)
            .cloned()
            .collect();
        if targets.is_empty() {
            return;
        }
        let pairs: Vec<(u64, u64)> = targets.iter().map(|t| (t.addr, t.size as u64)).collect();
        let blocks = bandwidth::merge_blocks(&pairs, self.watch_freq);

        let mut block_data: Vec<(u64, Vec<u8>)> = Vec::new();
        for block in &blocks {
            if self.backend.is_none() {
                return;
            }
            match self.with_backend(|b| b.read_bytes(block.start, block.size as usize)) {
                Some(bytes) => block_data.push((block.start, bytes)),
                None => continue, // 单块失败（如非法指针展开目标）不阻断其他有效块的采样与推送
            }
        }

        let mut values = HashMap::new();
        for t in &targets {
            if let Some(bytes) = extract_from_blocks(&block_data, t.addr, t.size as usize) {
                values.insert(t.id.clone(), bytes);
            }
        }
        if !values.is_empty() {
            self.emit(Event::WatchData { values, halted });
        }
    }

    fn rebuild_scope_blocks(&mut self) {
        // SWD restarts its host sampling pipeline. RTT configuration changes
        // use generation-tagged frames and must not discard 150 ms of live data.
        if self.scope_source_kind == 0 {
            self.scope_discard_until = Some(Instant::now() + Duration::from_millis(150));
        }

        let pairs: Vec<(u64, u64)> = self
            .scope_targets
            .iter()
            .map(|t| (t.addr, t.size as u64))
            .collect();
        self.scope_blocks = bandwidth::merge_blocks(&pairs, self.scope_freq);
        self.scope_keys = self
            .scope_targets
            .iter()
            .map(|t| format!("0x{:08x}", t.addr))
            .collect();
    }

    /// 连续流式采样：配置脏 → 重启流；每循环泵式消费就绪帧，
    /// 按节拍提交时刻入缓冲；监视帧就地转 WatchData。
    fn sample_scope_stream(&mut self) {
        // 配置脏 / 未启动 / 流被 chokepoint 暂停（poll/RPC 的 core() 调用）
        // → 无缝重启（不产生错误事件）
        let stream_paused = !self
            .backend
            .as_ref()
            .is_some_and(|b| b.scope_stream_active());
        if self.stream_dirty || !self.stream_started || stream_paused {
            self.backend.as_mut().unwrap().scope_stream_stop();
            let blocks: Vec<(u64, usize)> = self
                .scope_blocks
                .iter()
                .map(|b| (b.start, b.size as usize))
                .collect();
            let halted = self.last_state.unwrap_or(false);
            let watch: Vec<MemTarget> = self
                .watch_targets
                .iter()
                .filter(|t| halted || t.auto_refresh)
                .cloned()
                .collect();
            // 与同步突发路径一致：按 watch_freq 合并并 4 字节对齐监视块，
            // 避免 u8/u16 或非对齐 Watch 目标导致流式 compose_frame_ex 失败熔断流水线
            let watch_pairs: Vec<(u64, u64)> = watch
                .iter()
                .map(|t| (t.addr, t.size as u64))
                .collect();
            let watch_mem_blocks = bandwidth::merge_blocks(&watch_pairs, self.watch_freq);
            let watch_blocks: Vec<(u64, usize)> = watch_mem_blocks
                .iter()
                .map(|b| (b.start, b.size as usize))
                .collect();
            let watch_every = (self.scope_freq / self.watch_freq).round().max(1.0) as u64;
            let plan = debug_core::ScopeStreamPlan {
                blocks,
                watch_blocks,
                watch_every,
                interval: Duration::from_secs_f64(1.0 / self.scope_freq.max(1.0)),
            };
            match self.backend.as_mut().unwrap().scope_stream_start(&plan) {
                Ok(()) => {
                    self.stream_started = true;
                    self.stream_dirty = false;
                    self.stream_t0 = self.epoch.elapsed().as_secs_f64();
                    self.stream_start_instant = Some(Instant::now());
                    self.stream_watch = watch;
                    self.stream_watch_blocks = watch_mem_blocks;
                    self.perf_bursts += 1; // 流（重）启动计一次
                }
                Err(e) => {
                    // 失败计分在 backend 内部；本迭代回落同步路径
                    self.on_backend_error(e);
                    return;
                }
            }
        }
        // 泵式消费
        let pump = match self
            .backend
            .as_mut()
            .unwrap()
            .scope_stream_pump(Duration::from_millis(2))
        {
            Ok(p) => p,
            Err(e) => {
                // 致命错误：pump 内部已停流；回落同步路径（streak 累计禁用）
                self.stream_started = false;
                self.on_backend_error(e);
                return;
            }
        };
        let start_instant = self.stream_start_instant.unwrap_or_else(Instant::now);
        let blocks: Vec<(u64, usize)> = self
            .scope_blocks
            .iter()
            .map(|b| (b.start, b.size as usize))
            .collect();
        let expected_frame_bytes: usize = blocks
            .iter()
            .fold(0usize, |acc, (_, sz)| acc.saturating_add(*sz));
        for (offset, data) in &pump.frames {
            self.perf_frames += 1;
            if data.len() < expected_frame_bytes {
                self.perf_frames_degraded += 1;
            }
            let t = self.stream_t0 + offset.as_secs_f64();
            // 预热丢弃窗：帧实际时刻 < discard_until → 丢弃
            if let Some(until) = self.scope_discard_until {
                if start_instant + *offset < until {
                    continue;
                }
            }
            // 按块切分拼接数据 + 值提取：降级空帧或短帧须钳位边界，禁止多块切片 panic
            let extract_start = Instant::now();
            let mut off = 0usize;
            let block_data: Vec<(u64, Vec<u8>)> = blocks
                .iter()
                .map(|(addr, size)| {
                    let start = off.min(data.len());
                    let end = off.saturating_add(*size).min(data.len());
                    let slice = data[start..end].to_vec();
                    off = off.saturating_add(*size);
                    (*addr, slice)
                })
                .collect();
            let mut values = HashMap::with_capacity(self.scope_targets.len());
            for (i, target) in self.scope_targets.iter().enumerate() {
                let bytes = extract_from_blocks(&block_data, target.addr, target.size as usize)
                    .unwrap_or_default();
                values.insert(self.scope_keys[i].clone(), bytes);
            }
            self.scope_seq += 1;
            self.scope_buffer.push(ScopeSample { t, values });
            self.perf_extract_us += extract_start.elapsed().as_micros() as u64;
        }
        // 监视帧 → WatchData（只推最新一帧，按合并块边界安全切片）
        if let Some((w_offset, w_data)) = pump.watch.last() {
            let mut off = 0usize;
            let block_data: Vec<(u64, Vec<u8>)> = self
                .stream_watch_blocks
                .iter()
                .map(|b| {
                    let sz = b.size as usize;
                    let start = off.min(w_data.len());
                    let end = off.saturating_add(sz).min(w_data.len());
                    let slice = w_data[start..end].to_vec();
                    off = off.saturating_add(sz);
                    (b.start, slice)
                })
                .collect();
            let mut values = HashMap::new();
            for target in &self.stream_watch {
                if let Some(bytes) =
                    extract_from_blocks(&block_data, target.addr, target.size as usize)
                {
                    values.insert(target.id.clone(), bytes);
                }
            }
            if !values.is_empty() {
                let halted = self.last_state.unwrap_or(false);
                self.emit(Event::WatchData { values, halted });
            }
            let _ = w_offset;
        }
        self.perf_burst_wall_us += 0; // 流式无突发墙钟概念，占位保持字段
        let _ = &pump.submitted; // submitted/backpressure/skipped 由 scope_perf 直接读原子计数
    }

    /// EDT Scope Stream 推送源采样：轮询 RTT 控制块 → 解帧 → SCOPE 帧
    /// 按通道顺序映射到 scope_targets，转为与 SWD 路径相同的 ScopeSample 流。
    /// 时间戳按目标采样计数与 CONFIG 采样率铺排。
    fn sample_scope_edt(&mut self) {
        // 空目标同样进入内层：CONFIG ACK/日志/错误帧摄取依赖轮询（空选择
        // 的停止确认），内层的 SCOPE 帧分支已按目标列表门禁样本转换。
        // 此前在此早退既读不到 ACK，又不推进 next_scope——主循环把过期
        // 截止时间反复纳入 next_due 造成 ~93% CPU 空转（隔离实测）。
        // 仅捕获 unwinding panic；abort/OOM/进程被强杀不会执行这里。
        // 通道描述符校验限制分配规模，进程退出由 OpenOCD guardian 清理。
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            self.sample_scope_edt_inner();
        }));
        if result.is_err() {
            self.rtt_poller = None;
            self.rtt_scan_fail_streak += 1;
            if self.rtt_scan_fail_streak <= 2 {
                self.emit(Event::Log {
                    message: "EDT Scope Stream：内部异常已捕获，将重试".into(),
                });
            }
            self.next_scope = Instant::now() + Self::fail_backoff(self.rtt_scan_fail_streak.min(6));
        }
    }

    fn sample_scope_edt_inner(&mut self) {
        // 空目标继续轮询（摄取 CONFIG ACK/日志/错误帧）；样本转换在
        // SCOPE 帧分支按目标列表门禁
        if self.scope_source_kind == 1 {
            if let Some(backend) = self.backend.as_mut() {
                if let Err(error) = backend.configure_buffered_scope(true) {
                    self.on_backend_error(error);
                    if !self.backend.as_ref().is_some_and(|b| b.is_connected()) {
                        self.next_scope = Instant::now() + Duration::from_millis(50);
                    }
                    return;
                }
            }
        }
        if self.scope_source_kind == 2 && self.uart_source.is_none() {
            match edt_uart::UartSource::open(&self.uart_port, self.uart_baud) {
                Ok(u) => {
                    self.emit(Event::Log {
                        message: format!("EDT Scope Stream：UART {} @{} 已打开", u.port, u.baud),
                    });
                    self.uart_source = Some(u);
                    // 新句柄 = 新传输会话：旧句柄上的 CONFIG 确认不作数
                    //（失败期间目标可能重启、开机 CONFIG 可能被打开清缓冲
                    // 冲掉）——无条件重发当前选择并等待新确认
                    if !self.scope_targets.is_empty() {
                        self.mark_edt_selection_changed();
                    }
                }
                Err(e) => {
                    if self.rtt_scan_fail_streak == 0 {
                        self.emit(Event::Log {
                            message: format!("EDT Scope Stream：串口打开失败——{e}（持续重试）"),
                        });
                    }
                    // 设备整体消失（重插拔后未回来）时同样要有阶段性提示，
                    // 否则面板表现为静默冻结
                    if self.rtt_scan_fail_streak == 20 || self.rtt_scan_fail_streak.is_multiple_of(100) {
                        self.emit(Event::Log {
                            message: format!(
                                "EDT Scope Stream：串口持续打开失败（{} 次）——设备未枚举，请检查 USB 连接",
                                self.rtt_scan_fail_streak
                            ),
                        });
                    }
                    self.rtt_scan_fail_streak += 1;
                    self.next_scope = Instant::now()
                        + Duration::from_millis(
                            (2u64 << self.rtt_scan_fail_streak.min(10)).min(2000),
                        );
                    return;
                }
            }
        }
        if self.scope_source_kind == 1 {
            self.try_switch_rtt_hint();
        }
        if self.scope_source_kind == 1 && self.rtt_poller.is_none() {
            // 无附着时优先验证 ELF 地址，否则扫描默认 SRAM。
            let result = match self.backend.as_mut() {
                None => {
                    self.rtt_scan_fail_streak += 1;
                    // 无后端时必须与扫描失败同级退避：这里 early return 不经过
                    // 下方统一的 next_scope 赋值，缺了它主循环会满速空转
                    self.next_scope =
                        Instant::now() + Self::fail_backoff(self.rtt_scan_fail_streak.min(6));
                    return;
                }
                Some(b) => match edt_source::find_control_block_with_hint(
                    b.as_mut(),
                    self.edt_rtt_cb_addr,
                ) {
                    Some(a) => edt_source::RttPoller::attach(b.as_mut(), a).map(Some),
                    None => Ok(None),
                },
            };
            match result {
                Ok(Some(p)) => self.install_rtt_poller(p),
                ok_failed => {
                    let e = match &ok_failed {
                        Err(e) => e.clone(),
                        _ => "签名未找到".to_string(),
                    };
                    self.rtt_scan_fail_streak += 1;
                    if self.rtt_scan_fail_streak == 3 {
                        self.emit(Event::Log {
                            message: format!(
                                "EDT Scope Stream：RTT 控制块定位失败——{e}（持续重试）"
                            ),
                        });
                    }
                    self.next_scope =
                        Instant::now() + Self::fail_backoff(self.rtt_scan_fail_streak.min(6));
                    return;
                }
            }
        }
        self.service_edt_control();
        let poll_started = Instant::now();
        let poll_out = if self.scope_source_kind == 2 {
            match self.uart_source.as_mut() {
                Some(u) => match u.poll() {
                    Ok(frames) => {
                        let lines = frames
                            .iter()
                            .filter(|f| f.kind == edt_source::TYPE_LOG)
                            .map(|f| String::from_utf8_lossy(&f.payload).into_owned())
                            .collect();
                        Ok((frames, lines))
                    }
                    Err(error) => Err(error),
                },
                // 打开失败的重试由下方 Err 分支统一退避（含重新 open）
                None => Ok((Vec::new(), Vec::new())),
            }
        } else {
            match (self.backend.as_mut(), self.rtt_poller.as_mut()) {
                (Some(backend), Some(poller)) => poller.poll(backend.as_mut()),
                _ => return,
            }
        };
        self.perf_bursts += 1;
        self.perf_burst_wall_us += poll_started.elapsed().as_micros() as u64;
        let (mut frames, lines) = match poll_out {
            Ok(out) => {
                self.rtt_scan_fail_streak = 0;
                // UART 恢复计数只在**真实收到帧**时清零：异常驱动交替返回
                // 错误/空读时，空读清零会让退避永远停在首档（重开风暴）
                if !out.0.is_empty() || !out.1.is_empty() {
                    self.uart_fail_streak = 0;
                    // 健康接收同样复位 995 连击：否则零散错误跨会话累计，
                    // 第 20 个孤立错误会误关一个已恢复的链路（审查问题 5）
                    self.uart_995_streak = 0;
                    self.last_edt_frame_at = Some(Instant::now());
                }
                out
            }
        Err(e) => {
            // 重启检测路径：旧会话的索引基准一并作废——否则新会话早期
            // 索引与旧基准相同（如都从 1 开始）会被 delta==0 当重复丢弃
            if self
                .rtt_poller
                .as_ref()
                .is_some_and(|p| p.restart)
            {
                self.rtt_clock.reset_index_base();
            }
            // UART 读中止（os error 995，USB 串口驱动偶发）：句柄通常仍有效，
            // 保留源短退避重试——丢弃会触发重开+选择重发的振荡。
            // 但持续 995 需要有界升级：连续 20 次（约数秒）仍失败，丢弃句柄
            // 走重开路径（重开重设 DTR/RTS 并 Purge，常能恢复僵死 CDC）
            if self.scope_source_kind == 2
                && self.uart_source.is_some()
                && e.contains("995")
            {
                self.uart_995_streak = self.uart_995_streak.saturating_add(1);
                if self.uart_995_streak >= 20 {
                    self.emit(Event::Log {
                        message: format!(
                            "EDT Scope Stream：连续 {} 次读中止（995），重建串口句柄",
                            self.uart_995_streak
                        ),
                    });
                    self.uart_995_streak = 0;
                    self.uart_source = None;
                    self.uart_fail_streak = self.uart_fail_streak.saturating_add(1);
                    self.next_scope = Instant::now()
                        + Duration::from_millis(
                            (2u64 << self.uart_fail_streak.min(10)).min(2000),
                        );
                    return;
                }
                self.rtt_scan_fail_streak += 1;
                self.next_scope =
                    Instant::now() + Self::fail_backoff(self.rtt_scan_fail_streak.min(6));
                return;
            }
            // 先于清空 rtt_poller 检查后端断连：共享 OpenOCD Tcl 断连（如
            // down_session_evidence 读超时）时，on_backend_error 需要 rtt_poller
            // 仍在位才能原地重开 socket 并保留游标/半帧；若未能恢复，
            // on_backend_error 自身会完整清理 rtt_poller 与会话状态。
            if self.scope_source_kind == 1
                && self.backend.as_ref().is_some_and(|b| !b.is_connected())
            {
                self.on_backend_error(BackendError::ConnectionLost(e));
                return;
            }
            self.rtt_poller = None;
            // 死掉的串口句柄必须丢弃才能重新 open（RTT 路径此字段本为 None）
            self.uart_source = None;
            // UART 专用退避：CDC 驱动僵死（error 22/31，设备在但管道死）时
            // 50ms 重开风暴只会让它更僵——指数退避到 2s 给驱动恢复窗口
            if self.scope_source_kind == 2 {
                self.uart_fail_streak = self.uart_fail_streak.saturating_add(1);
                if self.uart_fail_streak == 20 || self.uart_fail_streak.is_multiple_of(100) {
                    self.emit(Event::Log {
                        message: format!(
                            "EDT Scope Stream：串口读取持续失败（已重开 {} 次；累计摄取 {} 帧，丢弃：无配置 {}/代际 {}/尺寸 {}/重复 {}）——USB 适配器可能已掉线，恢复后自动重连",
                            self.uart_fail_streak,
                            self.perf_frames,
                            self.edt_drop_noconfig,
                            self.edt_drop_gen,
                            self.edt_drop_size,
                            self.edt_drop_dup
                        ),
                    });
                }
                self.next_scope = Instant::now()
                    + Duration::from_millis((2u64 << self.uart_fail_streak.min(10)).min(2000));
                return;
            }
            if self.rtt_scan_fail_streak == 0 {
                self.emit(Event::Log {
                    message: format!("EDT Scope Stream 轮询失败，将重建：{e}"),
                });
            }
            self.rtt_scan_fail_streak = self.rtt_scan_fail_streak.saturating_add(1);
            self.next_scope =
                Instant::now() + Self::fail_backoff(self.rtt_scan_fail_streak.min(6));
            return;
        }
        };
        let had_frames = !frames.is_empty() || !lines.is_empty();
        for line in lines {
            if !line.is_empty() {
                self.emit(Event::Log {
                    message: format!("[EDT] {line}"),
                });
            }
        }
        if self
            .scope_discard_until
            .is_some_and(|until| poll_started < until)
        {
            frames.retain(|f| f.kind == edt_source::TYPE_CONFIG);
        }
        self.ingest_scope_edt(frames);
        // 日志通道在示波数据确认后发现重启：本轮帧已交付，重建并作废
        // 旧索引基准（不丢已 ACK 的示波帧）
        if self.rtt_poller.as_ref().is_some_and(|p| p.restart) {
            self.rtt_clock.reset_index_base();
            self.rtt_poller = None;
            self.emit(Event::Log {
                message: "EDT Scope Stream：目标已重启（日志通道会话证据），将重建".into(),
            });
            self.next_scope = Instant::now() + Duration::from_millis(20);
            return;
        }
        if let Some(error) = self
            .rtt_poller
            .as_mut()
            .and_then(|p| p.scope.read_error.take().or_else(|| p.log_error.take()))
        {
            self.emit(Event::Log {
                message: format!("EDT RTT 读取失败，将重试：{error}"),
            });
            if self.backend.as_ref().is_some_and(|b| !b.is_connected()) {
                self.flush_scope();
                self.on_backend_error(BackendError::ConnectionLost(error));
                return;
            }
        }
        let interval = Duration::from_millis(2);
        self.next_scope = if self.scope_source_kind == 1 {
            let now = Instant::now();
            // 仅在本轮确有数据或积压时按 poll_started 紧跟；空环/低频空闲态按
            // now + 2ms 留出喘息间隙，避免单次 Tcl >= 2ms 时 0ms 休眠满载
            // 抢占共享 OpenOCD 单线程事件循环。
            let rtt_busy = had_frames
                || self
                    .rtt_poller
                    .as_ref()
                    .is_some_and(|p| p.scope.backlog_bytes > 0);
            if rtt_busy {
                let shared = self.backend.as_ref().is_some_and(|b| b.is_shared());
                let floor = if shared {
                    now + Duration::from_micros(500)
                } else {
                    now
                };
                (poll_started + interval).max(floor)
            } else {
                now + interval
            }
        } else {
            Instant::now() + interval
        };
    }

    fn try_switch_rtt_hint(&mut self) {
        let Some(addr) = self.edt_rtt_cb_addr.map(u64::from) else { return };
        if !self.rtt_poller.as_ref().is_some_and(|p| p.cb_addr != addr)
            || Instant::now() < self.rtt_hint_retry_at
        {
            return;
        }
        // 固件可能尚在复位或初始化 RTT。保留已验证的通道，并限频探测新地址。
        self.rtt_hint_retry_at = Instant::now() + Duration::from_millis(250);
        let Some(backend) = self.backend.as_deref_mut() else { return };
        if let Ok(poller) = edt_source::RttPoller::attach(backend, addr) {
            self.reset_rtt_attachment();
            self.install_rtt_poller(poller);
        }
    }

    fn reset_rtt_attachment(&mut self) {
        self.scope_buffer.clear();
        self.rtt_clock.reset_index_base();
        self.rtt_rate_hz = 1000.0;
        self.rtt_config = None;
        self.edt_stop_ctrl = None;
        self.mark_edt_selection_changed();
        self.rebuild_edt_channel_map();
        self.scope_discard_until = Some(Instant::now() + Duration::from_millis(150));
    }

    fn install_rtt_poller(&mut self, mut poller: edt_source::RttPoller) {
        poller.set_read_limit(self.rtt_read_limit);
        self.emit(Event::Log {
            message: format!(
                "EDT Scope Stream：RTT 控制块已定位 @0x{:08x}（通道 {}）",
                poller.cb_addr, poller.scope.name
            ),
        });
        if self.edt_stop_pending && self.edt_stop_link == 1 {
            self.edt_stop_ctrl = poller.control.clone();
        }
        self.rtt_poller = Some(poller);
        // A new attachment must receive its own CONFIG and selection acknowledgement.
        self.rtt_config = None;
        self.rtt_selection_dirty = true;
        self.rtt_control_sent_at = None;
        self.rebuild_edt_channel_map();
        if !self.rtt_clock.is_started() {
            self.scope_discard_until = Some(Instant::now() + Duration::from_millis(150));
        }
        self.rtt_scan_fail_streak = 0;
    }

    fn mark_edt_selection_changed(&mut self) {
        self.rtt_request_generation = self.rtt_request_generation.wrapping_add(1).max(1);
        self.rtt_selection_dirty = true;
        self.rtt_control_sent_at = None;
    }

    fn edt_requested_rate_hz(&self, freq: f64) -> u32 {
        if self.scope_source_kind == 1 {
            edt_source::snap_rtt_sample_rate_hz(freq)
        } else {
            edt_source::clamp_sample_rate_hz(freq.round() as u32)
        }
    }

    fn confirmed_rtt_rate_hz(&self) -> Option<u32> {
        let config = self.rtt_config.as_ref()?;
        let poller = self.rtt_poller.as_ref()?;
        let confirmed = poller.control.is_none()
            || (!self.rtt_selection_dirty && config.generation == Some(self.rtt_request_generation));
        (self.scope_source_kind == 1 && !self.scope_targets.is_empty() && config.channel_count > 0 && confirmed)
            .then_some(config.rate_hz)
    }

    fn edt_requested_targets(&self) -> Vec<(u32, u32)> {
        self.scope_targets
            .iter()
            .filter_map(|target| {
                let addr = u32::try_from(target.addr).ok()?;
                (addr >= 0x1000
                    && matches!(target.size, 1 | 2 | 4 | 8)
                    && addr.checked_add(target.size).is_some())
                .then_some((addr, target.size))
            })
            .take(8)
            .collect()
    }

    /// UART 下行选择目标列表：仅示波目标（V1.2.81 起监视链路不走 UART；
    /// 按 addr+size 去重，cap 8，8 通道上限全部留给示波变量）。
    /// 纯函数版：不重建通道映射——CONFIG 失配比对用，避免在借用 config
    /// 时触发 &mut 自身。
    fn edt_uart_selection_list(&self) -> Vec<(u32, u32)> {
        let mut out: Vec<(u32, u32)> = Vec::new();
        let push = |addr: u64, size: u32, out: &mut Vec<(u32, u32)>| {
            let Ok(addr) = u32::try_from(addr) else { return };
            if !(addr >= 0x1000 && matches!(size, 1 | 2 | 4 | 8)) {
                return;
            }
            if addr.checked_add(size).is_none() {
                return;
            }
            if !out.contains(&(addr, size)) && out.len() < 8 {
                out.push((addr, size));
            }
        };
        for t in &self.scope_targets {
            push(t.addr, t.size, &mut out);
        }
        out
    }

    /// UART 下行选择目标列表（仅下发清单，不提前覆写 `rtt_target_channels`——
    /// 通道映射严格以目标端回传的已确认 `CONFIG` 为准，避免改配间隙旧帧越界 panic）。
    fn edt_uart_requested_targets(&self) -> Vec<(u32, u32)> {
        self.edt_uart_selection_list()
    }

    /// UART 下行服务：脏选择经 COM 口下发。**确认制**（对齐 RTT 语义）：
    /// Windows 写成功只代表主机驱动接受字节，不代表目标已接收/通过 CRC/
    /// 应用选择——dirty 保持到收到匹配 generation 的 CONFIG 才清除，
    /// 未确认前按 250ms 节流重发（首条 SELECT 丢失不再永久停采）。
    fn service_uart_control(&mut self) {
        if self.scope_source_kind != 2
            || !self.rtt_selection_dirty
            || self.uart_source.is_none()
        {
            return;
        }
        if let Some(sent_at) = self.rtt_control_sent_at {
            if sent_at.elapsed() < Duration::from_millis(250) {
                return;
            }
        }
        let targets = self.edt_uart_requested_targets();
        let frame = edt_source::selection_frame(
            self.rtt_request_generation,
            self.edt_requested_rate_hz(self.scope_freq),
            &targets,
        );
        self.rtt_control_sent_at = Some(Instant::now());
        match self
            .uart_source
            .as_mut()
            .expect("uart_source checked")
            .send_selection(&frame)
        {
            Ok(_) => {
                // 写入成功 ≠ 目标已应用：保持 dirty 等待匹配 generation 的
                // CONFIG 确认（ingest CONFIG 分支），未确认前节流重发。
                // 但选择已发出即撤销旧链路的在途停止意图（迟到的旧停止
                // 重试不得停掉新选择）
                self.clear_edt_stop_state();
                self.uart_write_fail_streak = 0;
                self.rtt_control_sent_at = Some(Instant::now());
            }
            Err(error) => {
                // 持续写失败需有界升级：连续 8 次（~2s）丢弃句柄走重开
                //（重开重设 DTR/RTS 并 Purge）——原句柄永久保留会让目标
                // 失去心跳进入静默而主机毫无恢复动作
                self.uart_write_fail_streak = self.uart_write_fail_streak.saturating_add(1);
                if self.uart_write_fail_streak >= 8 {
                    self.emit(Event::Log {
                        message: format!(
                            "EDT Scope Stream：连续 {} 次下行写入失败，重建串口句柄",
                            self.uart_write_fail_streak
                        ),
                    });
                    self.uart_write_fail_streak = 0;
                    self.uart_source = None;
                    self.uart_fail_streak = self.uart_fail_streak.saturating_add(1);
                    self.next_scope = Instant::now()
                        + Duration::from_millis(
                            (2u64 << self.uart_fail_streak.min(10)).min(2000),
                        );
                    return;
                }
                let now = Instant::now();
                if self.last_error_text != error
                    || now >= self.last_error_at + Duration::from_secs(1)
                {
                    self.last_error_text = error.clone();
                    self.last_error_at = now;
                    self.emit(Event::Log {
                        message: format!("EDT Scope Stream：UART 下行配置失败，将重试：{error}"),
                    });
                }
            }
        }
    }

    /// UART 源的 Watch 派生：从帧流的通道值按 watch 目标地址匹配，
    /// 以 watch_freq 节流发 WatchData（无 SWD 时监视的唯一来源）。
    /// 经下行控制通道发送停止帧（空选择）。poller 在位时顺带保存其控制
    /// 通道描述符，供数据源切换/poller 重建后继续重试。
    /// 返回 Ok(true) = 已写入；Ok(false) = 无 EDT_CTRL 通道（旧固件），
    /// 无从停止也不该反复告警，按无事发生处理。
    fn send_edt_stop(&mut self) -> Result<bool, String> {
        // 停止指令固定走"归属原链路"（edt_stop_link 在发起停止时盖章）：
        // 换源后 kind 已变，重试若跟随当前源会把刚恢复的采样停掉。
        // UART：停止指令（空选择）与数据同链路经 COM 口下发——此前停止帧
        // 只走 RTT EDT_CTRL 通道，UART 源点"停止采样"后目标从未被告知
        // （真机行为核对发现的缺口）。发送成功即视为已应用（无 ACK 通路）。
        match self.edt_stop_link {
            2 => {
                if let Some(u) = self.uart_source.as_mut() {
                    let stop_gen = self.rtt_request_generation.wrapping_add(1).max(1);
                    self.rtt_request_generation = stop_gen;
                    let frame = edt_source::selection_frame(stop_gen, 1000, &[]);
                    return u.send_selection(&frame).map(|_| true);
                }
                // UART 源已不在（引擎早前已断）：无从停止，按"无事发生"
                // 处理（目标保持空转直到断电/下次选择/心跳超时自停）
                return Ok(false);
            }
            1 => {}
            _ => return Ok(false),
        }
        if self.edt_stop_ctrl.is_none() {
            if let Some(ctrl) = self.rtt_poller.as_ref().and_then(|p| p.control.clone()) {
                self.edt_stop_ctrl = Some(ctrl);
            }
        }
        let Some(ctrl) = self.edt_stop_ctrl.as_mut() else {
            return Ok(false);
        };
        let Some(b) = self.backend.as_mut() else {
            return Err("后端不可用".into());
        };
        let stop_gen = self.rtt_request_generation.wrapping_add(1).max(1);
        self.rtt_request_generation = stop_gen;
        let frame = edt_source::selection_frame(stop_gen, 1000, &[]);
        match ctrl.send_down(b.as_mut(), &frame) {
            Ok(Some(published)) => {
                self.edt_stop_ctrl = None;
                // 脱离副本送达的停止帧也要同步活 poller 的下行基线——否则
                // 下一次 RdOff 归零裁决会把外部回绕误判为目标重启
                if let Some(p) = self.rtt_poller.as_mut() {
                    p.control_last_wr = Some(published);
                }
                Ok(true)
            }
            Ok(None) => Err("下行缓冲满（目标未消费）".into()),
            Err(error) => Err(error),
        }
    }

    /// 主机保活心跳（RTT 与 UART 下行统一语义）：每 2s 一拍，零载荷
    /// HEARTBEAT 帧。目标侧 6s 无任何下行帧（心跳/SELECT）即判定主机
    /// 断连：停止采样并完全静默——引擎崩溃/拔线后目标不再空发。
    /// 连接期间尽力而为（失败不重试，下一拍再发）。
    fn service_host_heartbeat(&mut self, now: Instant) {
        if now < self.next_host_hb {
            return;
        }
        self.next_host_hb = now + Duration::from_secs(2);
        // 停止命令仍在途时不得继续续命心跳，避免不断重置目标 6s 看门狗阻止其自停
        if self.edt_stop_pending {
            return;
        }
        // 引擎未连接且无健康 UART 链路时无保活对象：静默跳过本拍
        //（attach-only 致命错误会清 params，但健康 UART 仍须保活——问题 3）
        if self.params.is_none() && self.uart_source.is_none() {
            return;
        }
        let frame = edt_source::heartbeat_frame(self.host_hb_seq);
        self.host_hb_seq = self.host_hb_seq.wrapping_add(1);
        match self.scope_source_kind {
            2 => {
                if let Some(u) = self.uart_source.as_mut() {
                    match u.send_selection(&frame) {
                        Ok(_) => self.uart_write_fail_streak = 0,
                        Err(_) => {
                            // 心跳写失败不静默吞：连续 8 次（~16s）直接重建
                            // 句柄（与下行重试同一升级阈值）
                            self.uart_write_fail_streak =
                                self.uart_write_fail_streak.saturating_add(1);
                            if self.uart_write_fail_streak >= 8 {
                                self.emit(Event::Log {
                                    message: "EDT Scope Stream：心跳连续写入失败，重建串口句柄"
                                        .into(),
                                });
                                self.uart_write_fail_streak = 0;
                                self.uart_source = None;
                                self.uart_fail_streak =
                                    self.uart_fail_streak.saturating_add(1);
                                self.next_scope = Instant::now()
                                    + Duration::from_millis(
                                        (2u64 << self.uart_fail_streak.min(10)).min(2000),
                                    );
                            }
                        }
                    }
                }
            }
            1 => {
                let ctrl = self
                    .rtt_poller
                    .as_ref()
                    .and_then(|p| p.control.clone())
                    .or_else(|| self.edt_stop_ctrl.clone());
                if let Some(mut ctrl) = ctrl {
                    let res = self
                        .backend
                        .as_mut()
                        .map(|b| ctrl.send_down(b.as_mut(), &frame));
                    match res {
                        Some(Ok(Some(published))) => {
                            if let Some(p) = self.rtt_poller.as_mut() {
                                p.control_last_wr = Some(published);
                            }
                        }
                        Some(Err(error))
                            if self.backend.as_ref().is_some_and(|b| !b.is_connected()) =>
                        {
                            self.on_backend_error(BackendError::ConnectionLost(error));
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }

    /// 停止目标采样：立即尝试一次，失败则置位 pending 交引擎循环有界重试。
    /// 停止指令归属当前（原）链路——换源后重试仍经原链路送达。
    fn stop_edt_target(&mut self) {
        let prior_link = self.edt_stop_link;
        self.edt_stop_link = self.scope_source_kind;
        match self.send_edt_stop() {
            Ok(true) => self.clear_edt_stop_state(),
            Ok(false) => {
                // 本链路无从停止（无控制通道/源不在）：若已有其它链路的
                // 停止事务在途必须保留——no-op 不得撤销它，也不得覆盖其
                // 原链路归属（否则重试退化为 no-op，原停止永远无法送达）
                if self.edt_stop_pending {
                    self.edt_stop_link = prior_link;
                } else {
                    self.clear_edt_stop_state();
                }
            }
            Err(reason) => {
                let first = !self.edt_stop_pending;
                self.edt_stop_pending = true;
                self.edt_stop_next_try = Some(Instant::now() + Duration::from_millis(250));
                if first {
                    self.emit(Event::Log {
                        message: format!(
                            "EDT Scope Stream：停止命令写入失败（{reason}），将有界重试"
                        ),
                    });
                }
            }
        }
    }

    /// 引擎循环的有界停止重试：250ms 节流，超过次数上限后放弃并告警——
    /// 目标会继续采样到缓冲溢出，重连/重新选择变量时会自动重新配置。
    fn retry_edt_stop(&mut self) {
        const EDT_STOP_MAX_ATTEMPTS: u32 = 8;
        match self.send_edt_stop() {
            Ok(_) => self.clear_edt_stop_state(),
            Err(_) => {
                self.edt_stop_attempts += 1;
                self.edt_stop_next_try = Some(Instant::now() + Duration::from_millis(250));
                if self.edt_stop_attempts >= EDT_STOP_MAX_ATTEMPTS {
                    self.clear_edt_stop_state();
                    self.emit(Event::Log {
                        message: "EDT Scope Stream：停止命令多次重试未送达，目标可能仍在采样；重新连接或选择变量后会自动重新配置".into(),
                    });
                }
            }
        }
    }

    fn clear_edt_stop_state(&mut self) {
        self.edt_stop_pending = false;
        self.edt_stop_attempts = 0;
        self.edt_stop_next_try = None;
        self.edt_stop_ctrl = None;
        self.edt_stop_link = 0;
    }

    fn service_edt_control(&mut self) {
        if self.scope_source_kind != 1
            || !self.rtt_selection_dirty
            || !self
                .rtt_poller
                .as_ref()
                .is_some_and(|p| p.control.is_some())
            || self
                .rtt_control_sent_at
                .is_some_and(|last| last.elapsed() < Duration::from_millis(250))
        {
            return;
        }
        let frame = edt_source::selection_frame(
            self.rtt_request_generation,
            self.edt_requested_rate_hz(self.scope_freq),
            &self.edt_requested_targets(),
        );
        self.rtt_control_sent_at = Some(Instant::now());
        let send_res = match (&mut self.rtt_poller, &mut self.backend) {
            (Some(p), Some(b)) => Some(p.send_selection(b.as_mut(), &frame)),
            _ => None,
        };
        match send_res {
            Some(Ok(true)) => {
                if self.scope_targets.is_empty() {
                    self.rtt_selection_dirty = false;
                }
                // 已送达的选择（无论空/非空）取代旧的停止意图——下行环
                // 后写的帧生效。否则切回 RTT、新配置确认后，残留重试仍
                // 会再发一次空选择把恢复的采样停掉。
                self.clear_edt_stop_state();
            }
            Some(Ok(false)) | None => {}
            Some(Err(error)) => {
                self.emit(Event::Log {
                    message: format!("EDT Scope Stream：下行配置写入失败，将重试：{error}"),
                });
                if self.backend.as_ref().is_some_and(|b| !b.is_connected()) {
                    self.on_backend_error(BackendError::ConnectionLost(error));
                }
            }
        }
    }

    fn rebuild_edt_channel_map(&mut self) {
        self.rtt_target_channels = self
            .scope_targets
            .iter()
            .map(|target| {
                let config = self.rtt_config.as_ref()?;
                config
                    .addresses
                    .as_ref()?
                    .iter()
                    .enumerate()
                    .position(|(ci, addr)| {
                        *addr != 0
                            && u64::from(*addr) == target.addr
                            && config.sizes.get(ci) == Some(&target.size)
                    })
            })
            .collect();
        let warning = if self.scope_source_kind == 0 || self.scope_targets.is_empty() {
            None
        } else if let Some(config) = &self.rtt_config {
            if config.addresses.is_none() {
                Some(format!("EDT Scope Stream：固件推送 {} 个通道，但 CONFIG 未声明变量地址；请升级通用 RTT 固件以接收 Agent 的地址配置。", config.channel_count))
            } else {
                let missing = self
                    .scope_targets
                    .iter()
                    .zip(&self.rtt_target_channels)
                    .filter(|(_, channel)| channel.is_none())
                    .map(|(target, _)| format!("0x{:08x}", target.addr))
                    .collect::<Vec<_>>();
                (!missing.is_empty()).then(|| format!("EDT Scope Stream：以下变量尚未匹配目标配置：{}；动态示波支持最多 8 个变量，单个大小为 1/2/4/8 字节。", missing.join(", ")))
            }
        } else {
            Some(
                if self
                    .rtt_poller
                    .as_ref()
                    .is_some_and(|p| p.control.is_none())
                {
                    "EDT Scope Stream：固件未提供 EDT_CTRL 下行通道；请升级通用 RTT 采样模块。"
                } else {
                    "EDT Scope Stream：等待固件确认 Agent 下发的变量地址配置。"
                }
                .to_string(),
            )
        };
        if warning != self.rtt_mapping_warning {
            if let Some(message) = &warning {
                self.emit(Event::Log {
                    message: message.clone(),
                });
            }
            self.rtt_mapping_warning = warning;
        }
    }

    fn ingest_scope_edt(&mut self, frames: Vec<edt_source::Frame>) {
        let now_epoch = self.epoch.elapsed().as_secs_f64();
        for f in frames {
            match f.kind {
                edt_source::TYPE_CONFIG => {
                    let config = match edt_source::StreamConfig::parse(&f.payload) {
                        Ok(config) => config,
                        Err(error) => {
                            self.rtt_config = None;
                            self.rebuild_edt_channel_map();
                            self.emit(Event::Log {
                                message: format!("EDT Scope Stream：无效 CONFIG：{error}"),
                            });
                            continue;
                        }
                    };
                    if self.scope_source_kind == 1 && !config.batched {
                        if self.rtt_config.take().is_some() {
                            self.rtt_target_channels.fill(None);
                            self.rtt_clock.reset_index_base();
                        }
                        if !self.scope_targets.is_empty() {
                            self.rtt_selection_dirty = true;
                            let warning = "EDT Scope Stream：RTT 示波需要四样本批量帧，请烧录支持该协议的固件。";
                            if self.rtt_mapping_warning.as_deref() != Some(warning) {
                                self.rtt_mapping_warning = Some(warning.into());
                                self.emit(Event::Log { message: warning.into() });
                            }
                        }
                        continue;
                    }
                    if self.scope_source_kind == 2 && config.batched {
                        continue;
                    }
                    if self.scope_source_kind == 1
                        && self
                            .rtt_poller
                            .as_ref()
                            .is_some_and(|p| p.control.is_some())
                    {
                        if config.generation != Some(self.rtt_request_generation) {
                            // 目标重启或配置不匹配 → 需重发（不递增 generation——
                            // 递增只用于显式 Reset 使旧 ACK 失效）
                            if config.generation == Some(0) {
                                // gen 0 只能来自开机后从未收到选择的目标（宿主
                                // 永不下发 0）。重启若发生在游标恰为 0 时检测
                                // 不到回退，以此兜底作废旧索引基准
                                self.rtt_clock.reset_index_base();
                            }
                            self.rtt_selection_dirty = true;
                            continue;
                        }
                        // 带 EDT_CTRL 却推送无地址映射的 CONFIG：无法安全绑定，
                        // 视同未确认继续重发（不 panic——catch_unwind 只能兜底）
                        let Some(addresses) = config.addresses.as_ref() else {
                            self.rtt_selection_dirty = true;
                            continue;
                        };
                        let selected: Vec<_> = addresses
                            .iter()
                            .copied()
                            .zip(config.sizes.iter().copied())
                            .collect();
                        if selected != self.edt_requested_targets() {
                            continue;
                        }
                        self.rtt_selection_dirty = false;
                    }
                    if self.rtt_config.as_ref() != Some(&config) {
                        // Keep old batches under their original rate/layout.
                        self.flush_scope();
                        self.rtt_rate_hz = f64::from(config.rate_hz);
                        if self
                            .rtt_config
                            .as_ref()
                            .is_some_and(|old| old.generation != config.generation || old.batched != config.batched)
                        {
                            self.rtt_clock.reconfigure(now_epoch);
                        }
                        self.emit(Event::Log {
                            message: format!(
                                "EDT Scope Stream：CONFIG 通道数={} 采样率={}Hz 地址映射={}",
                                config.channel_count,
                                config.rate_hz,
                                config.addresses.is_some()
                            ),
                        });
                        let mismatched = config.addresses.as_ref().is_none_or(|addresses| {
                            let selected: Vec<_> = addresses
                                .iter()
                                .copied()
                                .zip(config.sizes.iter().copied())
                                .collect();
                            selected != self.edt_uart_selection_list()
                        });
                        // UART 选择确认制：目标 CONFIG 的 generation 与请求一致
                        // = 选择已被应用 → 撤销重发（写成功不算数）
                        if self.scope_source_kind == 2
                            && config.generation == Some(self.rtt_request_generation)
                        {
                            self.rtt_selection_dirty = false;
                        }
                        self.rtt_config = Some(config);
                        self.rebuild_edt_channel_map();
                        // UART 源目标重启/配置失配自愈（对齐 RTT 路径的 ack 比对）：
                        // 目标重启后固件回到空配置（ch_count=0、无地址映射），主机
                        // 若不重发选择，目标永远停在空配置——示波冻结而主循环日志
                        // 照常（真机实测：tick 继续走、波形停摆，停止/重启采样才
                        // 恢复）。失配即重发（generation 由 mark 递增，幂等收敛）。
                        if self.scope_source_kind == 2
                            && !self.scope_targets.is_empty()
                            && mismatched
                        {
                            self.mark_edt_selection_changed();
                        }
                    }
                }
                edt_source::TYPE_SCOPE
                | edt_source::TYPE_SCOPE_INDEXED
                | edt_source::TYPE_SCOPE_RAW
                | edt_source::TYPE_SCOPE_BATCH
                    if (self.scope_source_kind == 1 && f.kind == edt_source::TYPE_SCOPE_BATCH)
                        || (self.scope_source_kind == 2 && f.kind != edt_source::TYPE_SCOPE_BATCH) =>
                {
                    if self
                        .scope_discard_until
                        .is_some_and(|until| Instant::now() < until)
                    {
                        continue;
                    }
                    if self.scope_targets.is_empty() {
                        // 空选择后目标停采，此帧多为切换间隙的尾巴：无需转换
                        continue;
                    }
                    let Some(config) = &self.rtt_config else {
                        self.edt_drop_noconfig = self.edt_drop_noconfig.saturating_add(1);
                        continue;
                    };
                    let sample_size = config.sizes.iter().sum::<u32>() as usize;
                    if f.kind == edt_source::TYPE_SCOPE_BATCH {
                        if config.generation.is_some_and(|gen| gen != self.rtt_request_generation) {
                            self.edt_drop_gen = self.edt_drop_gen.saturating_add(1);
                            continue;
                        }
                        if sample_size == 0 || f.payload.len() != 4 + edt_source::SCOPE_BATCH_SLOTS * sample_size {
                            self.edt_drop_size = self.edt_drop_size.saturating_add(1);
                            continue;
                        }
                        if f.payload[2] != config.generation.unwrap_or(0) as u8 {
                            self.edt_drop_gen = self.edt_drop_gen.saturating_add(1);
                            continue;
                        }
                        let batch = u16::from_le_bytes([f.payload[0], f.payload[1]]);
                        let mask = f.payload[3];
                        if !(1..=0x0f).contains(&mask) {
                            self.edt_drop_size = self.edt_drop_size.saturating_add(1);
                            continue;
                        }
                        if self.rtt_clock.is_duplicate_batch(batch) {
                            self.edt_drop_dup = self.edt_drop_dup.saturating_add(1);
                            continue;
                        }
                        for (slot, data) in f.payload[4..].chunks_exact(sample_size).enumerate() {
                            if mask & (1 << slot) != 0 {
                                let index = u32::from(batch) * edt_source::SCOPE_BATCH_SLOTS as u32 + slot as u32;
                                let t = self.rtt_clock.batch_sample(now_epoch, self.rtt_rate_hz, index);
                                self.push_edt_sample(t, data);
                            }
                        }
                        continue;
                    }
                    let (index, data) = if f.kind == edt_source::TYPE_SCOPE_RAW {
                        if f.payload.len() < 9 {
                            continue;
                        }
                        let generation = u32::from_le_bytes(f.payload[4..8].try_into().unwrap());
                        if config.generation != Some(generation) || generation != self.rtt_request_generation {
                            self.edt_drop_gen = self.edt_drop_gen.saturating_add(1);
                            continue;
                        }
                        (
                            Some(u32::from_le_bytes(f.payload[..4].try_into().unwrap())),
                            &f.payload[8..],
                        )
                    } else if f.kind == edt_source::TYPE_SCOPE_INDEXED {
                        if f.payload.len() < 8 {
                            continue;
                        }
                        if config.generation.is_some() {
                            continue;
                        }
                        (
                            Some(u32::from_le_bytes(f.payload[..4].try_into().unwrap())),
                            &f.payload[4..],
                        )
                    } else {
                        if config.generation.is_some() {
                            continue;
                        }
                        (None, f.payload.as_slice())
                    };
                    if data.is_empty() || data.len() != sample_size {
                        self.edt_drop_size = self.edt_drop_size.saturating_add(1);
                        continue;
                    }
                    let t = self.rtt_clock.sample(now_epoch, self.rtt_rate_hz, index);
                    self.push_edt_sample(t, data);
                }
                edt_source::TYPE_CONTROL_ERROR if f.payload.len() == 5 => {
                    let generation = u32::from_le_bytes(f.payload[..4].try_into().unwrap());
                    if generation == self.rtt_request_generation {
                        self.rtt_selection_dirty = false;
                        self.rtt_config = None;
                        self.rebuild_edt_channel_map();
                        self.emit(Event::Log { message: format!("EDT Scope Stream：下位机拒绝地址配置（错误码 {}：1=格式，2=内存范围，3=变量大小）", f.payload[4]) });
                    }
                }
                _ => {}
            }
        }
    }

    fn push_edt_sample(&mut self, t: Option<f64>, data: &[u8]) {
        let Some(t) = t else {
            self.edt_drop_dup = self.edt_drop_dup.saturating_add(1);
            return;
        };
        let config = self.rtt_config.as_ref().expect("sample requires an accepted CONFIG");
        let mut values = HashMap::with_capacity(self.scope_targets.len());
        for (target, channel) in self.scope_targets.iter().zip(&self.rtt_target_channels) {
            let value = channel
                .and_then(|ci| {
                    let size = *config.sizes.get(ci)? as usize;
                    let offset = config.sizes.get(..ci)?.iter().sum::<u32>() as usize;
                    data.get(offset..offset + size).map(|s| s.to_vec())
                })
                .unwrap_or_default();
            values.insert(format!("0x{:08x}", target.addr), value);
        }
        self.scope_seq += 1;
        self.perf_frames += 1;
        self.scope_buffer.push(ScopeSample { t, values });
    }

    fn sample_scope(&mut self) {
        // UART 源空目标也轮询：CONFIG ACK/日志/错误帧需要摄取（空选择
        // 的停止确认依赖它），仅样本转换按目标列表门禁
        if self.scope_targets.is_empty() && self.scope_source_kind != 2 {
            return;
        }
        // ===== EDT Scope Stream 推送源（RTT/串口解帧）=====
        // kind: 0 = SWD 轮询（走 SWD/RTT 网格路径），1 = RTT，2 = UART——
        // 监视值仅来自 SWD/RTT 插帧（V1.2.81 起 UART 不承载监视链路）
        if self.scope_source_kind == 1 || self.scope_source_kind == 2 {
            self.sample_scope_edt();
            return;
        }
        // sim 承载上误入 SWD 路径（连接竞态/源切换中间态）：不得用仿真信号
        // 区冒充真实目标数据
        if self.params.as_ref().is_some_and(|p| {
            p.kind == BackendKind::Sim && (p.carrier_uart || self.scope_source_kind == 2)
        }) {
            return;
        }
        // ===== 连续流式路径（probe-rs + CMSIS-DAP v2）=====
        if self
            .backend
            .as_ref()
            .is_some_and(|b| b.uses_sampling_pipeline())
        {
            self.sample_scope_stream();
            return;
        }
        let interval = Duration::from_secs_f64(1.0 / self.scope_freq.max(1.0));
        let blocks: Vec<(u64, usize)> = self
            .scope_blocks
            .iter()
            .map(|b| (b.start, b.size as usize))
            .collect();

        // 突发采样：单次调用连读一批帧，节拍在后端内部精确控制。
        // - probe-rs：Core 仅建一次（重建开销 ~1.7ms 摊薄到一批），单帧 ~895µs
        //   < 1ms 节拍 → 1kHz 达成（实测 993Hz）；
        // - OpenOCD：逐帧走 Tcl（每命令 ~1ms 往返）。真机实测同样可达成
        //   960–1000Hz；早期文档写的"~870Hz 架构上限"出自 bench 推算，
        //   与实测不符，已作废。
        // 时间戳一律取实际读时刻，无时间轴失真。
        // 批量时长 60ms：监视读已在突发内部按帧插帧（scope_burst_watch），
        // 批间切入约束消失——拉长突发摊薄边界开销（core 重获取 ~1.4ms/次），
        // 边界空档频率从 每 40ms 一次 降到 每 60ms 一次
        let burst_target_us = 60_000u64;
        // 帧数上限 48→512：高频（≥2kHz）时 48 帧（16ms@3kHz）批间开销占比过高
        // （3kHz 实测仅 ~911Hz），放大突发长度摊薄批间成本；低频不受影响
        let count =
            (burst_target_us.div_ceil(interval.as_micros().max(1) as u64)).clamp(1, 512) as usize;

        // 监视读插帧参数：仅在示波快于监视且后端真正支持插帧时启用（否则监视
        // 节拍被示波拖慢或断流，不如独立采样）；目标过滤与 sample_watch 一致
        // （halted 时仅 auto_refresh）
        let interleave_capable = self
            .backend
            .as_ref()
            .is_some_and(|b| b.supports_watch_interleave());
        let halted = self.last_state.unwrap_or(false);
        let watch_targets: Vec<MemTarget> = self
            .watch_targets
            .iter()
            .filter(|t| halted || t.auto_refresh)
            .cloned()
            .collect();
        let (watch_blocks, watch_pairs, watch_every) = if watch_targets.is_empty()
            || !interleave_capable
            || self.scope_freq <= self.watch_freq
        {
            (Vec::new(), Vec::new(), 0usize)
        } else {
            let pairs: Vec<(u64, u64)> = watch_targets
                .iter()
                .map(|t| (t.addr, t.size as u64))
                .collect();
            let merged = bandwidth::merge_blocks(&pairs, self.watch_freq);
            let pairs_usize: Vec<(u64, usize)> =
                merged.iter().map(|b| (b.start, b.size as usize)).collect();
            let every = (self.scope_freq / self.watch_freq).round().max(1.0) as usize;
            (merged, pairs_usize, every)
        };
        self.watch_interleave_active = watch_every > 0;

        let burst_start = Instant::now();
        let burst_span = interval * count as u32;
        let t0 = self.epoch.elapsed().as_secs_f64();
        // 预热窗内的帧照常执行（维持总线节拍与 Core 预热），但输出丢弃
        let discard_until = self.scope_discard_until;
        let burst_wall_start = Instant::now();
        let burst_result = self.with_backend(|bk| {
            bk.scope_burst_watch(&blocks, &watch_pairs, watch_every, count, interval)
        });
        self.perf_bursts += 1;
        self.perf_burst_wall_us += burst_wall_start.elapsed().as_micros() as u64;
        match burst_result {
            Some((frames, watch_out)) => {
                // 插帧监视读取每批最后一帧直接推送：监视面板只要最新值，
                // 时间容差大（≥15Hz 需求 vs 毫秒级误差）
                if let Some(last) = watch_out.last() {
                    let mut block_data: Vec<(u64, Vec<u8>)> = Vec::with_capacity(last.len());
                    for (block, data) in watch_blocks.iter().zip(last) {
                        block_data.push((block.start, data.clone()));
                    }
                    let mut values = HashMap::new();
                    for t in &watch_targets {
                        if let Some(bytes) =
                            extract_from_blocks(&block_data, t.addr, t.size as usize)
                        {
                            values.insert(t.id.clone(), bytes);
                        }
                    }
                    if !values.is_empty() {
                        self.emit(Event::WatchData { values, halted });
                    }
                }
                let all_failed = !frames.is_empty()
                    && frames
                        .iter()
                        .all(|(_, frame)| frame.iter().all(Vec::is_empty));
                for (offset, frame) in frames {
                    if let Some(until) = discard_until {
                        if burst_start + offset < until {
                            continue;
                        }
                    }
                    self.perf_frames += 1;
                    if frame.iter().any(Vec::is_empty) {
                        self.perf_frames_degraded += 1;
                    }
                    let t = t0 + offset.as_secs_f64();
                    // 帧 = 与 blocks 同序的各块数据 → 配回块地址供 extract 使用。
                    // 提取耗时计入 perf_extract_us（测量项，同流式路径）
                    let extract_start = Instant::now();
                    let mut block_data: Vec<(u64, Vec<u8>)> = Vec::with_capacity(frame.len());
                    for ((addr, _size), data) in blocks.iter().zip(frame) {
                        block_data.push((*addr, data));
                    }
                    let mut values = HashMap::with_capacity(self.scope_targets.len());
                    for (i, target) in self.scope_targets.iter().enumerate() {
                        let bytes =
                            extract_from_blocks(&block_data, target.addr, target.size as usize)
                                .unwrap_or_default();
                        values.insert(self.scope_keys[i].clone(), bytes);
                    }
                    self.scope_seq += 1;
                    self.scope_buffer.push(ScopeSample { t, values });
                    self.perf_extract_us += extract_start.elapsed().as_micros() as u64;
                }
                // 一批覆盖 count 拍且批内节拍精确：下一批在 burst_span 之后或立即开始
                if all_failed {
                    self.scope_fail_streak = self.scope_fail_streak.saturating_add(1);
                    self.on_backend_error(BackendError::Transfer(
                        "示波突发全部块读取失败，已记录缺样".into(),
                    ));
                    self.next_scope = Instant::now() + Self::fail_backoff(self.scope_fail_streak);
                } else {
                    self.scope_fail_streak = 0;
                    let scheduled = burst_start + burst_span;
                    self.next_scope = if scheduled > Instant::now() {
                        scheduled
                    } else {
                        Instant::now()
                    };
                }
            }
            None => {
                // 突发整体失败：插帧失效回落独立监视采样；自适应退避（瞬时失败
                // 2ms 快速重试，连续失败指数升至 50ms 封顶防空转刷日志）
                self.watch_interleave_active = false;
                self.scope_fail_streak = self.scope_fail_streak.saturating_add(1);
                self.next_scope = Instant::now() + Self::fail_backoff(self.scope_fail_streak);
            }
        }
    }

    /// 整批失败退避：2ms 起，连续失败按 2^n 指数升至 50ms 封顶。
    /// 固定 50ms 会让瞬时 USB 忙也吃满 50ms 空档（1kHz 下 50 帧缺样）。
    fn fail_backoff(streak: u32) -> Duration {
        let ms = 2u64 << (streak.saturating_sub(1)).min(5);
        Duration::from_millis(ms.min(50))
    }

    fn update_scope_targets(&mut self, targets: Vec<ScopeTarget>, generation: Option<u64>) {
        self.stream_dirty = true;
        if self.scope_generation != generation {
            self.scope_generation = generation;
            self.scope_buffer.clear();
        }
        if self.scope_targets == targets {
            return;
        }
        if self.scope_source_kind != 0 && self.scope_targets.is_empty() && !targets.is_empty() {
            self.rtt_clock = edt_source::SampleClock::default();
        }
        self.scope_targets = targets;
        self.mark_edt_selection_changed();
        self.service_edt_control();
        if self.scope_targets.is_empty() {
            self.watch_interleave_active = false;
            self.stream_started = false;
            if let Some(backend) = self.backend.as_mut() {
                backend.scope_stream_stop();
                let _ = backend.configure_buffered_scope(false);
            }
        }
        self.scope_buffer.clear();
        self.rebuild_scope_blocks();
        self.rebuild_edt_channel_map();
        self.next_scope = Instant::now();
    }

    fn flush_scope(&mut self) {
        if self.scope_buffer.is_empty() {
            return;
        }
        let samples = std::mem::take(&mut self.scope_buffer);
        let rate = if self.scope_source_kind == 0 {
            self.scope_freq
        } else {
            self.rtt_rate_hz
        };
        let interval_us = (1e6 / rate.max(1.0)) as u64;
        let seq0 = self.scope_seq - samples.len() as u64;
        self.emit(Event::ScopeData {
            samples,
            interval_us,
            seq0,
            target_drops: self.edt_target_drops,
            scope_generation: self.scope_generation,
        });
    }

    fn send_regs_and_stack(&mut self) {
        if self.backend.is_none() {
            return;
        }
        let mut regs = HashMap::new();
        for reg in [
            "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "r10", "r11", "r12", "sp",
            "lr", "pc", "xpsr",
        ] {
            if let Some(v) = self.with_backend(|b| b.read_core_register(reg)) {
                regs.insert(reg.to_string(), v);
            }
        }
        let sp = regs.get("sp").copied().unwrap_or(0);
        let mut stack = Vec::new();
        let mut stack_base = 0;
        if sp > STACK_MIN_SP {
            // sp 常紧贴 RAM 顶端（如 0x20007ff8，距边界仅 488B）：固定 512 字节
            // 会跨出 SRAM 边界导致读失败——逐级缩短重试。这是**预期内的**投机
            // 读，失败必须静默（with_backend 会限流上报，用户会在每次断点
            // 命中时看到一条 "read_memory: failed to read memory"）；
            // 致命错误（断线）才走 on_backend_error。
            for len in [STACK_BYTES, 256, 128, 64, 32, 16, 8] {
                let r = self.backend.as_mut().map(|b| b.read_bytes(sp, len));
                match r {
                    None => break, // 无后端（断线已处理）
                    Some(Ok(bytes)) => {
                        if !bytes.is_empty() {
                            stack = bytes;
                            stack_base = sp;
                            break;
                        }
                    }
                    Some(Err(e)) => {
                        if e.is_fatal() {
                            self.on_backend_error(e);
                            break;
                        }
                        // 瞬时失败（边界越界）：静默，缩短长度重试
                    }
                }
            }
        }
        if !regs.is_empty() {
            self.emit(Event::RegsAndStack {
                regs,
                stack_base,
                stack,
            });
        }
    }
}

/// 从合并块中切出目标字节。
fn extract_from_blocks(blocks: &[(u64, Vec<u8>)], addr: u64, size: usize) -> Option<Vec<u8>> {
    for (start, bytes) in blocks {
        // checked 算术：入口校验之外再兜底，防止异常 addr 让比较回绕/切片 panic
        let end = start.checked_add(bytes.len() as u64)?;
        let want_end = addr.checked_add(size as u64)?;
        if addr >= *start && want_end <= end {
            let offset = (addr - start) as usize;
            return Some(bytes[offset..offset + size].to_vec());
        }
    }
    None
}

#[cfg(test)]
mod regression_tests;

#[cfg(test)]
mod tests {
    use super::{extract_from_blocks, Event};
    use std::collections::HashMap;

    #[test]
    fn extract_middle() {
        let blocks = vec![(0x100u64, vec![1u8, 2, 3, 4, 5, 6, 7, 8])];
        assert_eq!(extract_from_blocks(&blocks, 0x102, 2), Some(vec![3, 4]));
    }

    #[test]
    fn extract_out_of_range() {
        let blocks = vec![(0x100u64, vec![1u8, 2, 3, 4])];
        assert_eq!(extract_from_blocks(&blocks, 0x103, 4), None);
    }

    /// DWT 数据观察点编码：必须是 ARMv7-M 的 0b0110（数据地址，读或写触发停机）。
    /// 曾用 0b0111 —— 那是保留编码，真机实测只对写触发、读不触发。
    #[test]
    fn dwt_function_encoding_is_data_rw() {
        let f = super::dwt::DWT_FN_DATA_RW_4B;
        assert_eq!(f & 0xF, 0b0110, "FUNCTION 段应为 0b0110（读或写）");
        assert_eq!((f >> 10) & 0b11, 0b10, "DATAVSIZE 应为字（4 字节）");
    }

    /// 前端契约：变体名与字段名都必须是 camelCase（历史上踩过两次坑）。
    #[test]
    fn event_serialization_contract() {
        let hit = serde_json::to_string(&Event::BreakpointHit {
            pc: 0x8000000,
            condition_error: Some("boom".into()),
        })
        .unwrap();
        assert!(hit.contains("\"kind\":\"breakpointHit\""), "{hit}");
        assert!(hit.contains("\"conditionError\""), "{hit}");

        let regs = serde_json::to_string(&Event::RegsAndStack {
            regs: HashMap::new(),
            stack_base: 0x20001000,
            stack: vec![],
        })
        .unwrap();
        assert!(regs.contains("\"kind\":\"regsAndStack\""), "{regs}");
        assert!(regs.contains("\"stackBase\""), "{regs}");
    }
}
