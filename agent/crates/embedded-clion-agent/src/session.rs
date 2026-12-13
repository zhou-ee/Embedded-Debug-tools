//! 客户端会话：读请求 → 分发 → 写响应；引擎事件泵转发到 writer。
//!
//! 所有权模型：引擎 MonitorHandle 由事件泵线程独占持有（事件泵消费
//! event_rx，Drop 时负责引擎收尾）；会话只持有命令通道的 Sender 副本。
//! 一个 agent 进程只服务一个客户端连接；连接断开后进程退出、引擎
//! Shutdown、probe 释放，重启由插件负责。

use crate::elfcache::ElfCache;
use crate::protocol::{event, parse_request, response_err, response_ok, Request};
use crossbeam_channel::{bounded, Receiver, Sender};
use debug_core::probe;
use debug_core::{BackendKind, ConnectParams, TargetState};
use elf_info::ElfIndex;
use monitor::{bandwidth, Command, Event, MemTarget, MmioAccess, MonitorHandle, ScopeTarget};
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

/// 同步读内存的超时与上限（对齐 src-tauri 的 monitor_read_mem）
const READ_MEM_TIMEOUT: Duration = Duration::from_secs(2);
const READ_MEM_MAX: usize = 64 * 1024;
/// 同步写内存超时：正常 <10ms；给满 2s 覆盖引擎忙于示波突发的窗口
const WRITE_MEM_TIMEOUT: Duration = Duration::from_secs(2);
const SCOPE_PERF_TIMEOUT: Duration = Duration::from_secs(2);
/// 单行请求长度上限：超限视为协议错误并断开。elf_load 的变量树下发由
/// agent → 插件方向承载，上行请求（targets 列表等）远小于此值
const MAX_LINE_LEN: usize = 4 * 1024 * 1024;
/// 握手首行读超时：防止本机误连/扫描占住 serve_one 饿死真实客户端
const HANDSHAKE_READ_TIMEOUT: Duration = Duration::from_secs(5);
/// 有界 writer 通道容量及遥测高水位：客户端消费缓慢时丢弃遥测帧、保留 RPC 响应与状态事件容量
const WRITER_CHANNEL_CAPACITY: usize = 4096;
const WRITER_TELEMETRY_HIGH_WATER: usize = 2048;
/// 异步 ELF 查询并发上限：避免客户端高频请求导致线程无界增长
const MAX_ELF_QUERIES: usize = 4;
/// Watch / Scope 目标数量与单目标/总字节上限：阻止巨额目标绕过 MAX_BLOCK_BYTES
const MAX_WATCH_TARGETS: usize = 512;
const MAX_WATCH_TARGET_BYTES: u64 = bandwidth::MAX_BLOCK_BYTES;
const MAX_WATCH_TOTAL_BYTES: u64 = 128 * 1024;
const MAX_SCOPE_TARGETS: usize = 64;
const MAX_SCOPE_TARGET_BYTES: u64 = 64;
const MAX_SCOPE_TOTAL_BYTES: u64 = 4096;
/// 引擎收尾（清 DWT/断点、resume、断开 probe）的等待上限
const ENGINE_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(8);
/// 僵尸泵线程的再等待上限（engine_connect 拉起新引擎前）。8s + 3s = 11s，
/// 仍在插件的 connect 请求超时（12s）之内
const ZOMBIE_REAP_TIMEOUT: Duration = Duration::from_secs(3);

#[derive(Default)]
struct SessionElf {
    request: u64,
    active: Option<Arc<ElfIndex>>,
    active_path: Option<PathBuf>,
    drops_addr: Option<u32>,
    rtt_cb_addr: Option<u32>,
}

impl SessionElf {
    fn send_addresses(&self, tx: &Sender<Command>) {
        let _ = tx.send(Command::SetEdtTargetDropsAddr(self.drops_addr));
        let _ = tx.send(Command::SetEdtRttCbAddr(self.rtt_cb_addr));
    }
}

/// 僵尸泵条目：JoinHandle + 是否拥有探针/独占 COM + 弃养标志（弃养后收尾仅断连）
pub struct ZombiePump {
    pub join: std::thread::JoinHandle<()>,
    pub owns_probe: bool,
    /// 旧引擎可能持有独占 COM 句柄（UART 源以 share mode 0 打开）——
    /// 交接判定与探针所有权同等对待（V1.2.89 审查问题 1）
    pub owns_uart: bool,
    pub abandoned: std::sync::Arc<std::sync::atomic::AtomicBool>,
}

pub struct SharedState {
    /// 引擎世代：engine_connect 递增；旧世代泵线程不得更新状态
    /// （attach-only 共存模式下被分离的楔死引擎会延迟退出，
    ///  其事件曾把新会话从 running 改写成 halted）
    pub generation: std::sync::atomic::AtomicU64,
    /// 最近已知目标状态
    pub target_state: Mutex<TargetState>,
    elf_cache: ElfCache,
    elf: Mutex<SessionElf>,
    // 更新 ELF 与注册引擎均依次持有 elf、cmd_slot，避免发布地址时遗漏新引擎。
    cmd_slot: Mutex<Option<Sender<Command>>>,
}

pub struct Session {
    writer: Sender<String>,
    shared: Arc<SharedState>,
    /// 连接令牌（main 生成、经就绪行交给插件，hello 握手校验）
    token: String,
    /// 引擎事件泵线程句柄：shutdown 时 join，保证引擎硬件收尾执行完再退进程
    pump_join: Mutex<Option<std::thread::JoinHandle<()>>>,
    watch_freq: Mutex<Option<f64>>,
    scope_freq: Mutex<Option<f64>>,
    rtt_read_limit: Mutex<usize>,
    scope_perf_in_flight: Arc<AtomicBool>,
    elf_queries_in_flight: Arc<AtomicUsize>,
    watch_targets: Mutex<Option<Vec<MemTarget>>>,
    scope_targets: Mutex<Option<(Vec<ScopeTarget>, Option<u64>)>>,
    /// 用户武装的 DWT 数据观察点（跨引擎重启持久，engine_connect 重发）
    watchpoints: Mutex<Vec<u64>>,
    /// 示波数据源（0=swd 1=rtt；跨引擎重启持久，engine_connect 重发）
    scope_source: Mutex<u8>,
    /// UART 源的串口与波特率（跨引擎重启持久，engine_connect 重发）
    uart_port: Mutex<String>,
    uart_baud: Mutex<u32>,
    /// 收尾超时未能退出的旧泵线程：句柄 + 是否拥有探针 + 弃养标志。
    /// attach-only 共存模式下分离弃养（旧引擎不拥有探针，收尾降级为
    /// 仅断连）；owned 模式保持拒绝，避免新旧引擎抢占同一 USB probe
    zombie_pumps: Mutex<Vec<ZombiePump>>,
    /// 当前泵的 (是否拥有探针, 弃养标志)——shutdown_engine 超时转入僵尸表用
    pump_meta: Mutex<Option<(bool, bool, std::sync::Arc<std::sync::atomic::AtomicBool>)>>,
    /// 当前引擎生命周期内是否下发过 UART 源命令（保守所有权：运行中切换到
    /// UART 后旧引擎可能持有独占 COM——连接时快照会漏记，审查问题 3）。
    /// 新引擎创建时复位；入僵尸表时随条目保留。
    pump_uart_used: std::sync::atomic::AtomicBool,
}

impl Session {
    pub fn new(writer: Sender<String>, token: String) -> Self {
        Self {
            writer,
            shared: Arc::new(SharedState {
                generation: std::sync::atomic::AtomicU64::new(0),
                target_state: Mutex::new(TargetState::Disconnected),
                elf_cache: ElfCache::default(),
                elf: Mutex::new(SessionElf::default()),
                cmd_slot: Mutex::new(None),
            }),
            token,
            pump_join: Mutex::new(None),
            watch_freq: Mutex::new(None),
            scope_freq: Mutex::new(None),
            rtt_read_limit: Mutex::new(monitor::edt_source::DEFAULT_RTT_READ_LIMIT_BYTES),
            scope_perf_in_flight: Arc::new(AtomicBool::new(false)),
            elf_queries_in_flight: Arc::new(AtomicUsize::new(0)),
            watch_targets: Mutex::new(None),
            scope_targets: Mutex::new(None),
            watchpoints: Mutex::new(Vec::new()),
            scope_source: Mutex::new(0),
            uart_port: Mutex::new(String::new()),
            uart_baud: Mutex::new(921600),
            zombie_pumps: Mutex::new(Vec::new()),
            pump_meta: Mutex::new(None),
            pump_uart_used: std::sync::atomic::AtomicBool::new(false),
        }
    }

    /// connect：关闭旧引擎，重启新引擎并派泵线程（对齐 src-tauri monitor_start 行为）。
    /// Err = 旧引擎尚未退出（被慢操作阻塞）——此时新引擎必然抢不到 probe，
    /// 明确报错由插件侧监督重连稍后重试，绝不带病双开。
    fn engine_connect(&self, params: ConnectParams) -> Result<(), String> {
        // 先等旧引擎完全收尾（shutdown_engine 内 join 泵线程），避免新旧引擎
        // 短暂并存抢占同一 USB probe
        self.shutdown_engine();
        let owns_probe = params.kind == BackendKind::ProbeRs
            || (params.kind == BackendKind::Openocd && !params.attach_only);
        // UART 源以独占模式（share mode 0）打开 COM：旧引擎可能仍持有句柄时
        // 不得放行新引擎（新打开必然 sharing violation 且无人能回收旧句柄）
        let owns_uart = *self.scope_source.lock() == 2
            || self.pump_uart_used.load(std::sync::atomic::Ordering::SeqCst);
        self.reap_zombie_pumps(!(owns_probe || owns_uart))?;
        self.pump_uart_used
            .store(false, std::sync::atomic::Ordering::SeqCst); // 新引擎重新累计
        let gen = self
            .shared
            .generation
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
            + 1;
        let handle = monitor::spawn_engine();
        let abandoned_flag = handle.abandoned.clone();
        let cmd_tx = handle.cmd_tx.clone();
        let writer = self.writer.clone();
        let shared = self.shared.clone();
        let pump = std::thread::Builder::new()
            .name("agent-event-pump".into())
            .spawn(move || {
                pump_loop(handle, &writer, &shared, gen);
            })
            .expect("spawn event pump");
        *self.pump_join.lock() = Some(pump);
        *self.pump_meta.lock() = Some((owns_probe, owns_uart, abandoned_flag));
        if let Some(freq) = *self.watch_freq.lock() {
            let _ = cmd_tx.send(Command::SetWatchFreq(freq));
        }
        if let Some(freq) = *self.scope_freq.lock() {
            let _ = cmd_tx.send(Command::SetScopeFreq(freq));
        }
        let _ = cmd_tx.send(Command::SetRttReadLimit(*self.rtt_read_limit.lock()));
        if let Some(targets) = self.watch_targets.lock().clone() {
            let _ = cmd_tx.send(Command::UpdateWatchTargets(targets));
        }
        if let Some((targets, generation)) = self.scope_targets.lock().clone() {
            let _ = cmd_tx.send(Command::UpdateScopeBindings { targets, generation });
        }
        let wps = self.watchpoints.lock().clone();
        if !wps.is_empty() {
            let _ = cmd_tx.send(Command::SetWatchpoints(wps));
        }
        let src_kind = *self.scope_source.lock();
        if src_kind == 2 {
            // 新引擎创建即以 UART 源启动：同步置位保守标志，确保超时转入僵尸表时保留 owns_uart
            self.pump_uart_used
                .store(true, std::sync::atomic::Ordering::SeqCst);
        }
        if src_kind != 0 {
            let _ = cmd_tx.send(Command::SetScopeSource {
                kind: src_kind,
                port: self.uart_port.lock().clone(),
                baud: *self.uart_baud.lock(),
            });
        }
        let elf = self.shared.elf.lock();
        elf.send_addresses(&cmd_tx);
        let _ = cmd_tx.send(Command::Connect(params));
        *self.shared.cmd_slot.lock() = Some(cmd_tx);
        Ok(())
    }

    /// 等待僵尸泵线程退出；宽限期内仍活着则报错（本次 connect 拒绝执行）。
    /// attach_only=true 时允许共存：旧引擎不拥有探针（共享 OpenOCD），
    /// 楔死也不该永久阻塞新会话——分离后自愈（writer 断开使其退出）或
    /// 随进程退出收尾。
    fn reap_zombie_pumps(&self, allow_overlap: bool) -> Result<(), String> {
        let mut zombies = self.zombie_pumps.lock();
        // 已退出的就地 join 收割（引擎 panic 已被 catch_unwind，join 不会炸）
        let (finished, running): (Vec<_>, Vec<_>) =
            zombies.drain(..).partition(|z| z.join.is_finished());
        for z in finished {
            let _ = z.join.join();
        }
        *zombies = running;
        // 共存前提：没有任何僵尸拥有探针——只看新连接的 attach_only 无法
        // 证明旧引擎不拥有探针
        if allow_overlap && !zombies.iter().any(|z| z.owns_probe || z.owns_uart) {
            if !zombies.is_empty() {
                debug_core::log_line(format!(
                    "[agent] attach-only 模式：{} 个旧引擎尚未退出（均不拥有探针/独占 COM），弃养后继续新会话",
                    zombies.len()
                ));
                for z in zombies.iter() {
                    // 弃养：旧引擎收尾降级为仅断连（不发 RTT 停止、不清
                    // DWT/断点、不 resume），避免干扰接管的新会话
                    z.abandoned.store(true, std::sync::atomic::Ordering::SeqCst);
                }
                zombies.clear();
            }
            return Ok(());
        }
        let deadline = std::time::Instant::now() + ZOMBIE_REAP_TIMEOUT;
        while !zombies.is_empty() {
            // JoinHandle::join 按值消费，用 partition 而非 retain
            let (finished, running): (Vec<_>, Vec<_>) =
                zombies.drain(..).partition(|z| z.join.is_finished());
            for z in finished {
                let _ = z.join.join();
            }
            *zombies = running;
            if zombies.is_empty() {
                break;
            }
            if std::time::Instant::now() >= deadline {
                return Err(
                    "旧监视引擎尚未退出（正被阻塞操作占用，探针未释放），本次连接已取消；请稍后重试"
                        .to_string(),
                );
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        Ok(())
    }

    pub fn shutdown_engine(&self) {
        if let Some(cmd_tx) = self.shared.cmd_slot.lock().take() {
            let _ = cmd_tx.send(Command::Shutdown);
        }
        // 关键：等泵线程退出。泵线程 Drop MonitorHandle 时会 join 引擎线程，
        // 引擎 run() 末尾才会清 DWT 比较器/断点并 resume 目标——若不等它，
        // 进程立即退出会把清理路径整段杀掉，目标板被遗留断点/停机态污染
        let join = self.pump_join.lock().take();
        if let Some(handle) = join {
            let deadline = std::time::Instant::now() + ENGINE_SHUTDOWN_TIMEOUT;
            while !handle.is_finished() && std::time::Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(10));
            }
            if handle.is_finished() {
                let _ = handle.join();
            } else {
                // 超时不丢弃句柄：挂入僵尸表，engine_connect 拉起新引擎前再等一程，
                // 仍不退出则拒绝新连接（探针还在旧引擎手里，新引擎开 probe 必失败）
                debug_core::log_line(format!(
                    "[agent] 引擎收尾等待超时（{:?}），转入僵尸表继续等待（可能遗留 DWT/断点配置）",
                    ENGINE_SHUTDOWN_TIMEOUT
                ));
                let meta = self.pump_meta.lock().take();
                // owns_uart 取本引擎生命周期的保守标志：连接时快照漏记
                // 运行中切换（审查问题 3）
                let owns_uart_zombie =
                    self.pump_uart_used.load(std::sync::atomic::Ordering::SeqCst);
                self.zombie_pumps.lock().push(match meta {
                    Some((owns, owns_u, flag)) => ZombiePump {
                        join: handle,
                        owns_probe: owns,
                        owns_uart: owns_u || owns_uart_zombie,
                        abandoned: flag,
                    },
                    None => ZombiePump {
                        join: handle,
                        owns_probe: false,
                        owns_uart: owns_uart_zombie,
                        abandoned: std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false)),
                    },
                });
            }
        }
    }

    /// 服务一个会话直到断开；返回值 = 握手是否成功（false = 未授权/误连，
    /// 调用方应回到 accept 继续等待真正的客户端而不是退出进程）。
    pub fn run(&self, mut reader: BufReader<TcpStream>) -> bool {
        // 握手：第一条消息必须是携带正确 token 的 hello（防本机其它进程扫端口操控硬件）
        let mut first = String::new();
        match read_line_limited(&mut reader, &mut first) {
            Ok(0) => return false,
            Ok(_) => {}
            Err(e) => {
                debug_core::log_line(format!("[agent] 握手读取失败: {e}"));
                return false;
            }
        }
        let parsed = parse_request(first.trim()).ok();
        let hello_ok = parsed.as_ref().and_then(|req| {
            if req.method != "hello" {
                return None;
            }
            req.params
                .get("token")
                .and_then(Value::as_str)
                .map(|t| t == self.token)
        }) == Some(true);
        if !hello_ok {
            debug_core::log_line("[agent] 握手失败（缺少 hello 或 token 不匹配），断开连接");
            // 回显请求 id，让调用方能把错误关联回 hello
            let id = parsed.as_ref().map(|r| r.id).unwrap_or(0);
            let _ = self.writer.send(response_err(
                id,
                "握手失败：第一条消息必须是携带正确 token 的 hello（插件与 agent 版本需一致）",
            ));
            return false;
        }
        // hello 是请求：回标准响应（含协议版本），供调用方同步确认握手成功
        let _ = self.writer.send(response_ok(
            parsed.as_ref().map(|r| r.id).unwrap_or(0),
            json!({"proto": crate::PROTOCOL_VERSION, "name": "embedded-clion-agent", "version": env!("CARGO_PKG_VERSION")}),
        ));
        // 握手完成，解除仅用于防空连接挂死的读超时
        let _ = reader.get_ref().set_read_timeout(None);

        loop {
            let mut line = String::new();
            match read_line_limited(&mut reader, &mut line) {
                Ok(0) => break,
                Ok(_) => {}
                Err(e) => {
                    debug_core::log_line(format!("[agent] 读取失败（{e}），断开连接"));
                    break;
                }
            }
            let line = line.trim().to_string();
            if line.is_empty() {
                continue;
            }
            let req = match parse_request(&line) {
                Ok(r) => r,
                Err(e) => {
                    // 尽力提取 id，让插件能把错误关联回请求
                    let id = serde_json::from_str::<Value>(&line)
                        .ok()
                        .and_then(|v| v.get("id").and_then(Value::as_u64))
                        .unwrap_or(0);
                    let _ = self.writer.send(response_err(id, e));
                    continue;
                }
            };
            if let Err(e) = self.dispatch(&req) {
                // 同步失败（参数/前置条件）：回错误响应
                let _ = self.writer.send(response_err(req.id, e));
            }
        }
        true
    }

    /// 分发方法；异步查询在后台发送响应。
    fn dispatch(&self, req: &Request) -> Result<(), String> {
        let id = req.id;
        let p = &req.params;
        match req.method.as_str() {
            "ping" => {
                self.send(response_ok(
                    id,
                    json!({"name": "embedded-clion-agent", "version": env!("CARGO_PKG_VERSION")}),
                ));
            }
            "list_probes" => {
                let probes = probe::list_probes();
                self.send(response_ok(
                    id,
                    serde_json::to_value(probes).unwrap_or(Value::Null),
                ));
            }
            "list_targets" => {
                let filter = p.get("filter").and_then(Value::as_str).unwrap_or("");
                let targets = probe::list_targets(filter);
                self.send(response_ok(
                    id,
                    serde_json::to_value(targets).unwrap_or(Value::Null),
                ));
            }
            "connect" => {
                let params = parse_connect_params(p)?;
                let read_limit = p.get("rttReadLimitBytes").map(parse_rtt_read_limit).transpose()?;
                if params.kind == BackendKind::Openocd && params.attach_only {
                    check_openocd_attachable(params.tcl_port)?;
                }
                if let Some(bytes) = read_limit {
                    *self.rtt_read_limit.lock() = bytes;
                }
                self.engine_connect(params)?;
                self.send(response_ok(id, Value::Null));
            }
            "disconnect" => {
                if let Some(cmd_tx) = self.shared.cmd_slot.lock().as_ref() {
                    let _ = cmd_tx.send(Command::Disconnect);
                }
                *self.shared.target_state.lock() = TargetState::Disconnected;
                self.send(response_ok(id, Value::Null));
            }
            "status" => {
                let st =
                    serde_json::to_value(*self.shared.target_state.lock()).unwrap_or(Value::Null);
                self.send(response_ok(id, json!({ "state": st })));
            }
            "set_watch_targets" => {
                let targets: Vec<MemTarget> = serde_json::from_value(
                    p.get("targets").cloned().unwrap_or(Value::Array(vec![])),
                )
                .map_err(|e| format!("targets 解析失败: {e}"))?;
                if targets.len() > MAX_WATCH_TARGETS {
                    return Err(format!("watch 目标数量超上限（最多 {MAX_WATCH_TARGETS} 个）"));
                }
                let mut total_bytes = 0u64;
                for t in &targets {
                    let sz = u64::from(t.size);
                    validate_mem_range(t.addr, sz)?;
                    if sz > MAX_WATCH_TARGET_BYTES {
                        return Err(format!(
                            "单个 watch 目标大小 {sz} 超上限（最大 {MAX_WATCH_TARGET_BYTES} 字节）"
                        ));
                    }
                    total_bytes = total_bytes.saturating_add(sz);
                }
                if total_bytes > MAX_WATCH_TOTAL_BYTES {
                    return Err(format!(
                        "watch 目标总大小 {total_bytes} 超上限（最大 {MAX_WATCH_TOTAL_BYTES} 字节）"
                    ));
                }
                *self.watch_targets.lock() = Some(targets.clone());
                let _ = self.send_cmd(Command::UpdateWatchTargets(targets));
                self.send(response_ok(id, Value::Null));
            }
            "set_scope_targets" => {
                let targets: Vec<ScopeTarget> = serde_json::from_value(
                    p.get("targets").cloned().unwrap_or(Value::Array(vec![])),
                )
                .map_err(|e| format!("targets 解析失败: {e}"))?;
                if targets.len() > MAX_SCOPE_TARGETS {
                    return Err(format!("scope 目标数量超上限（最多 {MAX_SCOPE_TARGETS} 个）"));
                }
                let mut total_bytes = 0u64;
                for t in &targets {
                    let sz = u64::from(t.size);
                    validate_mem_range(t.addr, sz)?;
                    if sz > MAX_SCOPE_TARGET_BYTES {
                        return Err(format!(
                            "单个 scope 目标大小 {sz} 超上限（最大 {MAX_SCOPE_TARGET_BYTES} 字节）"
                        ));
                    }
                    total_bytes = total_bytes.saturating_add(sz);
                }
                if total_bytes > MAX_SCOPE_TOTAL_BYTES {
                    return Err(format!(
                        "scope 目标总大小 {total_bytes} 超上限（最大 {MAX_SCOPE_TOTAL_BYTES} 字节）"
                    ));
                }
                let generation = p.get("generation").and_then(Value::as_u64);
                *self.scope_targets.lock() = Some((targets.clone(), generation));
                let _ = self.send_cmd(Command::UpdateScopeBindings { targets, generation });
                self.send(response_ok(id, Value::Null));
            }
            "set_scope_source" => {
                let kind = p
                    .get("kind")
                    .and_then(Value::as_str)
                    .ok_or("缺少 kind（swd / rtt / uart）")?;
                let k = match kind {
                    "swd" => 0u8,
                    "rtt" => 1u8,
                    "uart" => 2u8,
                    other => return Err(format!("未知数据源: {other}（swd / rtt / uart）")),
                };
                let rate_hz = p.get("freq").map(|v| v.as_f64().ok_or("无效的 freq")).transpose()?;
                *self.scope_source.lock() = k;
                // 保守所有权：UART 命令一旦下发即视为"该引擎可能持有独占
                // COM"，直到引擎退出（无释放确认事件，不回退）
                if k == 2 {
                    self.pump_uart_used
                        .store(true, std::sync::atomic::Ordering::SeqCst);
                }
                // UART 源的 COM 口与波特率必须透传（此前丢弃导致 open("") 永远失败）
                let port = p
                    .get("port")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let baud = p
                    .get("baud")
                    .and_then(Value::as_u64)
                    .map(|v| v as u32)
                    .unwrap_or(921600);
                *self.uart_port.lock() = port.clone();
                *self.uart_baud.lock() = baud;
                if let Some(rate_hz) = rate_hz {
                    *self.scope_freq.lock() = Some(rate_hz);
                    let _ = self.send_cmd(Command::SetScopeSourceWithRate { kind: k, port, baud, rate_hz });
                    self.send(response_ok(id, serde_json::json!({"rateApplied": true})));
                } else {
                    let _ = self.send_cmd(Command::SetScopeSource { kind: k, port, baud });
                    self.send(response_ok(id, Value::Null));
                }
            }
            "set_watchpoints" => {
                let addrs: Vec<u64> =
                    serde_json::from_value(p.get("addrs").cloned().unwrap_or(Value::Array(vec![])))
                        .map_err(|e| format!("addrs 解析失败: {e}"))?;
                if addrs.len() > 8 {
                    return Err("数据观察点最多 8 个（以芯片 DWT 比较器数量为准）".into());
                }
                for a in &addrs {
                    validate_mem_range(*a, 4)?;
                }
                *self.watchpoints.lock() = addrs.clone();
                let _ = self.send_cmd(Command::SetWatchpoints(addrs));
                self.send(response_ok(id, Value::Null));
            }
            "read_watchpoints" => {
                let cmd_tx = self
                    .shared.cmd_slot
                    .lock()
                    .clone()
                    .ok_or("引擎未启动，先调用 connect")?;
                let (reply_tx, reply_rx) = bounded(1);
                let _ = cmd_tx.send(Command::ReadWatchpoints { reply: reply_tx });
                match reply_rx.recv_timeout(std::time::Duration::from_secs(2)) {
                    Ok(v) => self.send(response_ok(
                        id,
                        serde_json::to_value(v).unwrap_or(Value::Null),
                    )),
                    Err(_) => return Err("read_watchpoints 超时".to_string()),
                }
            }
            "resume" => {
                let _ = self.send_cmd(Command::Resume);
                self.send(response_ok(id, Value::Null));
            }
            "halt" => {
                let _ = self.send_cmd(Command::Halt);
                self.send(response_ok(id, Value::Null));
            }
            "set_scope_freq" => {
                let freq = p.get("freq").and_then(Value::as_f64).ok_or("缺少 freq")?;
                *self.scope_freq.lock() = Some(freq);
                let _ = self.send_cmd(Command::SetScopeFreq(freq));
                self.send(response_ok(id, Value::Null));
            }
            "set_rtt_read_limit" => {
                let bytes = parse_rtt_read_limit(&p["rttReadLimitBytes"])?;
                *self.rtt_read_limit.lock() = bytes;
                let _ = self.send_cmd(Command::SetRttReadLimit(bytes));
                self.send(response_ok(id, Value::Null));
            }
            "set_watch_freq" => {
                let freq = p.get("freq").and_then(Value::as_f64).ok_or("缺少 freq")?;
                *self.watch_freq.lock() = Some(freq);
                let _ = self.send_cmd(Command::SetWatchFreq(freq));
                self.send(response_ok(id, Value::Null));
            }
            "read_mem" => {
                let addr = p.get("addr").and_then(Value::as_u64).ok_or("缺少 addr")?;
                let size = p.get("size").and_then(Value::as_u64).ok_or("缺少 size")? as usize;
                if size == 0 || size > READ_MEM_MAX {
                    return Err(format!("size 超出范围 1..{READ_MEM_MAX}"));
                }
                validate_mem_range(addr, size as u64)?;
                self.read_mem_sync(id, addr, size)?;
            }
            "read_fault" => {
                let tx = self.shared.cmd_slot.lock().clone().ok_or("Engine is disconnected")?;
                let (reply, rx) = bounded(1);
                tx.send(Command::ReadFault { reply }).map_err(|_| "Engine is disconnected")?;
                let snapshot = rx.recv_timeout(READ_MEM_TIMEOUT).map_err(|_| "Fault snapshot timed out")??;
                self.send(response_ok(id, snapshot.map_or(Value::Null, |snapshot| fault_payload(&self.shared, &snapshot))));
            }
            "write_mem" => {
                let addr = p.get("addr").and_then(Value::as_u64).ok_or("缺少 addr")?;
                let data: Vec<u8> =
                    serde_json::from_value(p.get("data").cloned().ok_or("缺少 data")?)
                        .map_err(|e| format!("data 解析失败: {e}"))?;
                if data.len() > READ_MEM_MAX {
                    return Err(format!("data 超出上限 {READ_MEM_MAX} 字节"));
                }
                validate_mem_range(addr, data.len() as u64)?;
                // 请求-应答语义：写失败（探针未连接/地址不可写）必须回错误——
                // 此前发完命令立即回 ok，写入结果在引擎侧被丢弃，插件端误报成功
                let cmd_tx = self
                    .shared.cmd_slot
                    .lock()
                    .clone()
                    .ok_or("引擎未启动，先调用 connect")?;
                let (reply_tx, reply_rx) = bounded(1);
                let _ = cmd_tx.send(Command::WriteMemSync {
                    addr,
                    data,
                    reply: reply_tx,
                });
                match reply_rx.recv_timeout(WRITE_MEM_TIMEOUT) {
                    Ok(Ok(())) => self.send(response_ok(id, Value::Null)),
                    Ok(Err(e)) => return Err(e),
                    Err(_) => return Err("写内存超时（引擎忙或未连接）".to_string()),
                }
            }
            "read_mmio" | "write_mmio" => self.mmio(id, req.method == "write_mmio", p)?,
            "scope_perf" => self.scope_perf_async(id)?,
            "set_poll_suppression" => {
                let enabled = p
                    .get("enabled")
                    .and_then(Value::as_bool)
                    .ok_or("缺少 enabled")?;
                let cmd_tx = self
                    .shared.cmd_slot
                    .lock()
                    .clone()
                    .ok_or("引擎未启动，先调用 connect")?;
                let _ = cmd_tx.send(Command::SetPollSuppression { enabled });
                self.send(response_ok(id, Value::Null));
            }
            "list_uart_ports" => {
                let ports = list_serial_ports();
                self.send(response_ok(
                    id,
                    serde_json::json!({ "ports": ports }),
                ));
            }
            "check_bandwidth" => {
                let targets: Vec<(u64, u64)> =
                    serde_json::from_value(p.get("targets").cloned().ok_or("缺少 targets")?)
                        .map_err(|e| format!("targets 解析失败（需 [[addr,size],..]）: {e}"))?;
                for (addr, size) in &targets {
                    validate_mem_range(*addr, *size)?;
                }
                let freq = p.get("freq").and_then(Value::as_f64).ok_or("缺少 freq")?;
                let (fits, bytes_per_second) = bandwidth::check_feasibility(&targets, freq);
                self.send(response_ok(
                    id,
                    json!({ "fits": fits, "bytesPerSecond": bytes_per_second }),
                ));
            }
            "elf_load" => {
                let path = p.get("path").and_then(Value::as_str).ok_or("缺少 path")?;
                self.elf_load_async(id, PathBuf::from(path));
            }
            "elf_clear" => {
                let mut elf = self.shared.elf.lock();
                *elf = SessionElf {
                    request: elf.request + 1,
                    ..SessionElf::default()
                };
                *self.watch_targets.lock() = Some(Vec::new());
                if let Some((targets, _)) = self.scope_targets.lock().as_mut() {
                    targets.clear();
                }
                if let Some(tx) = self.shared.cmd_slot.lock().as_ref() {
                    let _ = tx.send(Command::UpdateWatchTargets(Vec::new()));
                    let _ = tx.send(Command::UpdateScopeTargets(Vec::new()));
                    elf.send_addresses(tx);
                }
                self.send(response_ok(id, Value::Null));
            }
            "elf_resolve_runtime" => {
                let expr = p
                    .get("expr")
                    .and_then(Value::as_str)
                    .ok_or("缺少 expr")?
                    .to_string();
                let index = self.active_elf()?;
                let cmd_tx = self
                    .shared.cmd_slot
                    .lock()
                    .clone()
                    .ok_or("引擎未启动，先调用 connect")?;
                self.elf_query_async(id, index, move |index| {
                    let node = index.resolve_member_chain_runtime(&expr, |addr| {
                        validate_mem_range(addr, 4)?;
                        let (reply_tx, reply_rx) = bounded(1);
                        cmd_tx
                            .send(Command::ReadMemSync {
                                addr,
                                size: 4,
                                reply: reply_tx,
                            })
                            .map_err(|_| "引擎已关闭")?;
                        let bytes = reply_rx
                            .recv_timeout(READ_MEM_TIMEOUT)
                            .map_err(|_| "读取指针超时")??;
                        let bytes: [u8; 4] = bytes.try_into().map_err(|_| "读取指针不足 4 字节")?;
                        Ok(u64::from(u32::from_le_bytes(bytes)))
                    })?;
                    serde_json::to_value(node).map_err(|e| format!("序列化失败: {e}"))
                });
            }
            "elf_resolve" => {
                let expr = p
                    .get("expr")
                    .and_then(Value::as_str)
                    .ok_or("缺少 expr")?
                    .to_string();
                let index = self.active_elf()?;
                self.elf_query_async(id, index, move |index| {
                    let node = index.resolve_member_chain(&expr);
                    serde_json::to_value(node).map_err(|e| format!("序列化失败: {e}"))
                });
            }
            "elf_type_at_addr" => {
                let addr = p.get("addr").and_then(Value::as_u64).ok_or("缺少 addr")?;
                let index = self.active_elf()?;
                self.elf_query_async(id, index, move |index| {
                    let t = index.type_at_addr(addr).map(|(type_name, size, encoding)| {
                        json!({"typeName": type_name, "size": size, "encoding": encoding})
                    });
                    serde_json::to_value(t).map_err(|e| format!("序列化失败: {e}"))
                });
            }
            other => {
                return Err(format!("未知方法: {other}"));
            }
        }
        Ok(())
    }

    fn send(&self, line: String) {
        let _ = self.writer.send(line);
    }

    fn mmio(&self, id: u64, write: bool, params: &Value) -> Result<(), String> {
        let addr = params.get("addr").and_then(Value::as_u64).ok_or("缺少 addr")?;
        let width = params
            .get("width")
            .and_then(Value::as_u64)
            .filter(|width| matches!(width, 1 | 2 | 4 | 8))
            .ok_or("无效的寄存器访问宽度")?;
        if !addr.is_multiple_of(width) {
            return Err("寄存器地址与访问宽度未对齐".into());
        }
        let count = if write {
            1
        } else {
            params
                .get("count")
                .and_then(Value::as_u64)
                .filter(|count| *count > 0 && *count <= 1024 / width)
                .ok_or("无效的寄存器读取数量")?
        };
        validate_mem_range(addr, width * count)?;
        let access = if write {
            let value = params
                .get("value")
                .and_then(Value::as_str)
                .and_then(|value| u64::from_str_radix(value, 16).ok())
                .filter(|value| width == 8 || *value < (1u64 << (width * 8)))
                .ok_or("寄存器写入值超出访问宽度")?;
            MmioAccess::Write { value }
        } else {
            MmioAccess::Read { count: count as usize }
        };
        let (reply_tx, reply_rx) = bounded(1);
        self.send_cmd(Command::Mmio { addr, width: width as usize, access, reply: reply_tx })?;
        let timeout = if write { WRITE_MEM_TIMEOUT } else { READ_MEM_TIMEOUT };
        match reply_rx.recv_timeout(timeout) {
            Ok(Ok(bytes)) => self.send(response_ok(id, if write { Value::Null } else { json!(bytes) })),
            Ok(Err(error)) => return Err(error),
            Err(_) => return Err("寄存器访问超时（引擎忙或未连接）".into()),
        }
        Ok(())
    }

    fn scope_perf_async(&self, id: u64) -> Result<(), String> {
        let cmd_tx = self
            .shared
            .cmd_slot
            .lock()
            .clone()
            .ok_or("引擎未启动，先调用 connect")?;
        if self.scope_perf_in_flight.swap(true, Ordering::AcqRel) {
            return Err("scope_perf 已在查询中".into());
        }
        let (reply_tx, reply_rx) = bounded(1);
        if cmd_tx.send(Command::ScopePerf { reply: reply_tx }).is_err() {
            self.scope_perf_in_flight.store(false, Ordering::Release);
            return Err("引擎已关闭".into());
        }
        let writer = self.writer.clone();
        let in_flight = Arc::clone(&self.scope_perf_in_flight);
        // 诊断等待引擎取样期间，命令读取线程仍可下发暂停和停止。
        let spawn = std::thread::Builder::new()
            .name("agent-scope-perf".into())
            .spawn(move || {
                let response = match reply_rx.recv_timeout(SCOPE_PERF_TIMEOUT) {
                    Ok(Ok(value)) => response_ok(id, value),
                    Ok(Err(error)) => response_err(id, error),
                    Err(crossbeam_channel::RecvTimeoutError::Timeout) => {
                        response_err(id, "scope_perf 超时")
                    }
                    Err(crossbeam_channel::RecvTimeoutError::Disconnected) => {
                        response_err(id, "引擎已关闭")
                    }
                };
                in_flight.store(false, Ordering::Release);
                let _ = writer.send(response);
            });
        if let Err(error) = spawn {
            self.scope_perf_in_flight.store(false, Ordering::Release);
            return Err(format!("无法启动 scope_perf 查询: {error}"));
        }
        Ok(())
    }

    fn send_cmd(&self, cmd: Command) -> Result<(), String> {
        let cmd_tx = self.shared.cmd_slot.lock().clone();
        match cmd_tx {
            Some(tx) => {
                let _ = tx.send(cmd);
                Ok(())
            }
            None => Err("引擎未启动，先调用 connect".into()),
        }
    }

    fn read_mem_sync(&self, id: u64, addr: u64, size: usize) -> Result<(), String> {
        let cmd_tx = self
            .shared.cmd_slot
            .lock()
            .clone()
            .ok_or("引擎未启动，先调用 connect")?;
        let (reply_tx, reply_rx) = bounded(1);
        let _ = cmd_tx.send(Command::ReadMemSync {
            addr,
            size,
            reply: reply_tx,
        });
        match reply_rx.recv_timeout(READ_MEM_TIMEOUT) {
            Ok(Ok(bytes)) => {
                self.send(response_ok(
                    id,
                    serde_json::to_value(bytes).unwrap_or(Value::Null),
                ));
                Ok(())
            }
            Ok(Err(e)) => Err(e),
            Err(_) => Err("读内存超时（引擎忙或未连接）".into()),
        }
    }

    /// ELF 查询（elf_resolve / elf_type_at_addr）异步化：缓存未命中时
    /// ElfIndex::load 需数百毫秒，此前在读循环线程同步执行，期间所有请求
    /// （含 ping / read_mem）无响应，客户端超时误判 agent 死亡。
    fn active_elf(&self) -> Result<Arc<ElfIndex>, String> {
        self.shared.elf.lock().active.clone()
            .ok_or_else(|| "尚未加载 ELF，先调用 elf_load".into())
    }

    fn elf_query_async<F>(&self, id: u64, index: Arc<ElfIndex>, f: F)
    where
        F: FnOnce(&elf_info::ElfIndex) -> Result<Value, String> + Send + 'static,
    {
        let mut cur = self.elf_queries_in_flight.load(Ordering::Acquire);
        loop {
            if cur >= MAX_ELF_QUERIES {
                self.send(response_err(id, "ELF 查询并发数已达上限，请稍后重试"));
                return;
            }
            match self.elf_queries_in_flight.compare_exchange_weak(
                cur,
                cur + 1,
                Ordering::AcqRel,
                Ordering::Acquire,
            ) {
                Ok(_) => break,
                Err(next) => cur = next,
            }
        }
        struct InFlightGuard(Arc<AtomicUsize>);
        impl Drop for InFlightGuard {
            fn drop(&mut self) {
                self.0.fetch_sub(1, Ordering::AcqRel);
            }
        }
        let guard = InFlightGuard(Arc::clone(&self.elf_queries_in_flight));
        let writer = self.writer.clone();
        let spawned = std::thread::Builder::new()
            .name("agent-elf-query".into())
            .spawn(move || {
                let _guard = guard;
                let resp = match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(&index)))
                {
                    Ok(Ok(v)) => response_ok(id, v),
                    Ok(Err(e)) => response_err(id, e),
                    Err(_) => response_err(id, "ELF 查询内部异常"),
                };
                let _ = writer.send(resp);
            });
        if spawned.is_err() {
            self.send(response_err(id, "elf 查询线程创建失败"));
        }
    }

    /// ELF 解析较慢（数百毫秒），放子线程，完成后自行回响应。
    fn elf_load_async(&self, id: u64, path: PathBuf) {
        let writer = self.writer.clone();
        let shared = self.shared.clone();
        let request = {
            let mut elf = shared.elf.lock();
            elf.request += 1;
            elf.request
        };
        let spawned = std::thread::Builder::new()
            .name("agent-elf-load".into())
            .spawn(move || {
                let load_res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    shared.elf_cache.get(&path)
                }));
                let resp = match load_res {
                    Ok(Ok(index)) => {
                        // 目标侧丢弃计数地址：固件提供符号时下发引擎，每秒
                        // 读取供 perf 面板判别缺样来源（缓冲溢出 vs 任务饥饿）
                        let drops_addr = index
                            .resolve_member_chain("edt_scope_dropped_frames")
                            .map(|node| node.address)
                            .filter(|a| *a >= 0x1000 && *a <= 0xFFFF_FFFF)
                            .map(|a| a as u32);
                        let rtt_cb_addr = index
                            .resolve_member_chain("_SEGGER_RTT")
                            .map(|node| node.address)
                            .filter(|a| *a >= 0x1000 && *a <= 0xFFFF_FFFF)
                            .map(|a| a as u32);
                        {
                            let mut elf = shared.elf.lock();
                            if request != elf.request {
                                let _ = writer.send(response_err(id, "ELF 加载已被更新请求取代"));
                                return;
                            }
                            elf.active = Some(Arc::clone(&index));
                            elf.active_path = Some(path.clone());
                            elf.drops_addr = drops_addr;
                            elf.rtt_cb_addr = rtt_cb_addr;
                            if let Some(tx) = shared.cmd_slot.lock().as_ref() {
                                elf.send_addresses(tx);
                            }
                        }
                        response_ok(
                            id,
                            json!({
                                "path": path.display().to_string(),
                                "variableCount": index.variables.len(),
                                "functionCount": index.functions.len(),
                                // 变量树全量下发（含成员），供插件建选择树
                                "variables": index.variables,
                                "staticMembers": index.static_members,
                            }),
                        )
                    }
                    Ok(Err(e)) => response_err(id, e),
                    Err(_) => response_err(
                        id,
                        format!("ELF 解析发生内部异常: {}", path.display()),
                    ),
                };
                let _ = writer.send(resp);
            });
        // spawn 失败回错误响应而非 panic（panic 会沿读循环线程传播致进程退出）
        if spawned.is_err() {
            self.send(response_err(id, "elf 加载线程创建失败"));
        }
    }
}

/// 事件泵：消费引擎事件 → 更新状态缓存 → 转发到 writer。
/// 引擎线程退出（Shutdown/命令通道关闭）后自然结束；MonitorHandle 在此 Drop。
fn fault_payload(shared: &SharedState, snapshot: &monitor::fault::FaultSnapshot) -> Value {
    let mut payload = serde_json::to_value(snapshot).unwrap_or(Value::Null);
    if let Some(frame) = &snapshot.frame {
        let elf = shared.elf.lock();
        if let (Some(index), Some(path)) = (&elf.active, &elf.active_path) {
            let pc = u64::from(frame.pc);
            if index.code_ranges.iter().any(|&(start, end)| (start..end).contains(&pc)) {
                if let Some((file, line)) = index.line_for_addr(pc) {
                    payload["source"] = json!({"file": file, "line": line, "elfPath": path});
                }
            }
        }
    }
    payload
}

fn pump_loop(
    handle: MonitorHandle,
    writer: &Sender<String>,
    shared: &Arc<SharedState>,
    generation: u64,
) {
    let event_rx: &Receiver<Event> = &handle.event_rx;
    loop {
        match event_rx.recv_timeout(Duration::from_millis(100)) {
            Ok(ev) => {
                // 世代守卫：被分离的旧世代泵不得更新共享状态（其迟到的
                // halted 事件曾把新会话从 running 改写掉）
                let is_current = shared
                    .generation
                    .load(std::sync::atomic::Ordering::SeqCst)
                    == generation;
                match &ev {
                    Event::Connected { .. } => {
                        if is_current {
                            *shared.target_state.lock() = TargetState::Running;
                        }
                    }
                    Event::State { state } => {
                        if is_current {
                            *shared.target_state.lock() = *state;
                        }
                    }
                    Event::Disconnected { .. } if is_current => {
                        *shared.target_state.lock() = TargetState::Disconnected;
                    }
                    _ => {}
                }
                if !is_current {
                    // 旧世代：事件不转发（writer 也已更替），仅消费防积压
                    continue;
                }
                let is_telemetry =
                    matches!(ev, Event::ScopeData { .. } | Event::WatchData { .. });
                if is_telemetry && writer.len() >= WRITER_TELEMETRY_HIGH_WATER {
                    // 客户端读取缓慢时优先丢弃遥测帧，保证 RPC 响应与状态/故障事件不阻塞
                    continue;
                }
                let payload = match &ev {
                    Event::Fault { snapshot } => json!({"kind": "fault", "snapshot": fault_payload(shared, snapshot)}),
                    _ => serde_json::to_value(&ev).unwrap_or(Value::Null),
                };
                let line = event("engine", payload);
                if is_telemetry {
                    match writer.try_send(line) {
                        Ok(()) | Err(crossbeam_channel::TrySendError::Full(_)) => {}
                        Err(crossbeam_channel::TrySendError::Disconnected(_)) => return,
                    }
                } else if writer.send(line).is_err() {
                    return; // 客户端已断开
                }
            }
            Err(crossbeam_channel::RecvTimeoutError::Timeout) => {}
            Err(crossbeam_channel::RecvTimeoutError::Disconnected) => return, // 引擎已关
        }
    }
}

/// 解析 connect 参数（camelCase JSON）。
fn parse_connect_params(p: &Value) -> Result<ConnectParams, String> {
    let backend = p
        .get("backend")
        .and_then(Value::as_str)
        .ok_or("缺少 backend")?;
    let kind = match backend {
        "probe-rs" => BackendKind::ProbeRs,
        "openocd" => BackendKind::Openocd,
        "sim" => BackendKind::Sim,
        other => {
            return Err(format!(
                "未知 backend: {other}（可选 probe-rs / openocd / sim）"
            ))
        }
    };
    Ok(ConnectParams {
        kind,
        target: p.get("target").and_then(Value::as_str).map(str::to_string),
        cfg_file: p.get("cfgFile").and_then(Value::as_str).map(str::to_string),
        openocd_path: p
            .get("openocdPath")
            .and_then(Value::as_str)
            .map(str::to_string),
        scripts_dir: p
            .get("scriptsDir")
            .and_then(Value::as_str)
            .map(str::to_string),
        // 静默截断会把 70000kHz 之类参数悄悄变成另一个值，超范围直接报错
        speed_hz: u32::try_from(
            p.get("speedHz")
                .and_then(Value::as_u64)
                .unwrap_or(4_000_000),
        )
        .map_err(|_| "speedHz 超出 u32 范围")?,
        attach_only: p
            .get("attachOnly")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        tcl_port: u16::try_from(p.get("tclPort").and_then(Value::as_u64).unwrap_or(6666))
            .map_err(|_| "tclPort 超出 u16 范围")?,
        probe_serial: p
            .get("probeSerial")
            .and_then(Value::as_str)
            .map(str::to_string),
        carrier_uart: p.get("carrierUart").and_then(Value::as_bool).unwrap_or(false),
    })
}

/// 所有来自 JSON 的 addr/size 统一在协议入口校验：Cortex-M 为 32 位地址空间，
/// 超范围请求在下游无 checked 算术处会溢出（debug panic 杀引擎线程 / release
/// 回绕产生巨型读块导致巨量分配 abort）
fn parse_rtt_read_limit(value: &Value) -> Result<usize, String> {
    value
        .as_u64()
        .and_then(|bytes| usize::try_from(bytes).ok())
        .filter(|&bytes| monitor::edt_source::is_valid_rtt_read_limit(bytes))
        .ok_or_else(|| "rttReadLimitBytes 必须为 4 到 256 之间的 4 字节倍数".into())
}

fn validate_mem_range(addr: u64, size: u64) -> Result<(), String> {
    if size == 0 {
        return Err("size 必须为正".into());
    }
    match addr.checked_add(size) {
        Some(end) if end <= 0x1_0000_0000 => Ok(()),
        _ => Err(format!("地址范围 0x{addr:x}+0x{size:x} 超出 32 位地址空间")),
    }
}

/// 连接令牌：RandomState 每实例带 OS 熵种子，双 hasher 拼 128 位，
/// 足以抵御本机其它用户的进程对临时端口的盲扫（无加密需求）
pub fn generate_token() -> String {
    use std::hash::{BuildHasher, Hasher};
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let mut h1 = std::collections::hash_map::RandomState::new().build_hasher();
    let mut h2 = std::collections::hash_map::RandomState::new().build_hasher();
    h1.write_u64(nanos as u64);
    h1.write_u64((nanos >> 64) as u64);
    h1.write_u64(std::process::id() as u64);
    h2.write_u64((nanos as u64).rotate_left(17));
    h2.write_u64((std::process::id() as u64).rotate_left(13));
    format!("{:016x}{:016x}", h1.finish(), h2.finish())
}

/// 读一行（\n 结尾）。BufRead::lines()/read_line 会为超长行无上限扩容缓冲，
/// 这里用 take() 封顶，超限返回错误由调用方断开连接。
fn read_line_limited(reader: &mut impl BufRead, out: &mut String) -> std::io::Result<usize> {
    out.clear();
    let mut limited = reader.take((MAX_LINE_LEN + 1) as u64);
    let n = limited.read_line(out)?;
    if out.len() > MAX_LINE_LEN {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "line too long",
        ));
    }
    Ok(n)
}

/// 枚举系统串口（注册表 SERIALCOMM：数据即 DOS 端口名）。
#[cfg(windows)]
fn list_serial_ports() -> Vec<String> {
    use winreg::enums::{HKEY_LOCAL_MACHINE, KEY_READ};
    let mut out = Vec::new();
    if let Ok(key) = winreg::RegKey::predef(HKEY_LOCAL_MACHINE)
        .open_subkey_with_flags(r"HARDWARE\DEVICEMAP\SERIALCOMM", KEY_READ)
    {
        for (_, val) in key.enum_values().flatten() {
            out.push(val.to_string());
        }
    }
    out.sort();
    out
}

#[cfg(not(windows))]
fn list_serial_ports() -> Vec<String> {
    Vec::new()
}

/// attach-only 预检：OpenOCD Tcl RPC 端口是否已监听（避免引擎退化为 spawn 抢占 probe）。
fn check_openocd_attachable(tcl_port: u16) -> Result<(), String> {
    let addr = format!("127.0.0.1:{tcl_port}");
    let sa: std::net::SocketAddr = addr.parse().map_err(|_| format!("非法地址 {addr}"))?;
    match TcpStream::connect_timeout(&sa, Duration::from_millis(500)) {
        Ok(_) => Ok(()),
        Err(e) => {
            // 快速探测常用 GDB (3333) 与 Telnet (4444) 端口，判定 OpenOCD 是否已在运行但被 CLion 禁用了 Tcl 端口
            let gdb_addr: std::net::SocketAddr = "127.0.0.1:3333".parse().unwrap();
            let telnet_addr: std::net::SocketAddr = "127.0.0.1:4444".parse().unwrap();
            let gdb_up = TcpStream::connect_timeout(&gdb_addr, Duration::from_millis(150)).is_ok();
            let telnet_up =
                TcpStream::connect_timeout(&telnet_addr, Duration::from_millis(150)).is_ok();
            if gdb_up || telnet_up {
                Err(format!(
                    "OpenOCD 正在运行（GDB 3333 / Telnet 4444 已就绪），但 Tcl RPC 端口 {addr} 未开放（CLion 默认启动参数传入了 'tcl_port disabled'）。\
                     请在您的 OpenOCD 板级配置文件（.cfg）末尾添加一行 'tcl_port 6666' 并重新启动调试。"
                ))
            } else {
                Err(format!(
                    "OpenOCD Tcl RPC 端口 {addr} 不可达（{e}）：请先在 CLion 运行 OpenOCD 下载并运行配置，\
                     或在插件设置中关闭 attach-only。"
                ))
            }
        }
    }
}

/// 服务一个客户端直到断开；成功会话结束后由调用方收尾退出。
/// 握手失败的连接（未授权扫描/误连）回到 accept 继续等待真正的客户端
/// （此时插件的连接已在 backlog 排队，失败会话结束后立刻能被接上），
/// 不再直接退出让插件拿到"已死"的 agent；accept 自身失败重试至多 10s。
pub fn serve_one(listener: &TcpListener, token: String) {
    let io_retry_deadline = std::time::Instant::now() + Duration::from_secs(10);
    loop {
        let (stream, _peer) = match listener.accept() {
            Ok(pair) => pair,
            Err(e) => {
                debug_core::log_line(format!("[agent] accept 失败（{e}），重试中…"));
                if std::time::Instant::now() >= io_retry_deadline {
                    return;
                }
                std::thread::sleep(Duration::from_millis(100));
                continue;
            }
        };
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(HANDSHAKE_READ_TIMEOUT));
        let reader = BufReader::new(match stream.try_clone() {
            Ok(s) => s,
            Err(e) => {
                debug_core::log_line(format!("[agent] try_clone 失败: {e}"));
                continue;
            }
        });
        let (writer_tx, writer_rx) = bounded::<String>(WRITER_CHANNEL_CAPACITY);
        let session = Arc::new(Session::new(writer_tx.clone(), token.clone()));

        // writer 线程：独占 socket 写端
        let wstream = stream;
        let writer_thread = std::thread::Builder::new()
            .name("agent-writer".into())
            .spawn(move || {
                let mut out = std::io::BufWriter::new(wstream);
                for line in writer_rx {
                    if out.write_all(line.as_bytes()).is_err() || out.flush().is_err() {
                        break;
                    }
                }
            })
            .expect("spawn writer");

        debug_core::log_line("[agent] 客户端已接入");
        let handshake_ok = session.run(reader);
        if handshake_ok {
            debug_core::log_line("[agent] 客户端断开，关闭引擎");
            session.shutdown_engine();
        }
        // 关键：给 writer 一个有界冲刷窗口。若不等待，进程退出会杀掉 writer 线程，
        // 排队中的最后一串响应/事件（如握手拒绝错误、Disconnected 事件）可能整体丢失，
        // 插件侧只会看到连接关闭而无错误信息
        drop(session);
        drop(writer_tx);
        let deadline = std::time::Instant::now() + Duration::from_millis(500);
        while !writer_thread.is_finished() && std::time::Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(10));
        }
        if handshake_ok {
            return;
        }
        debug_core::log_line("[agent] 握手失败的连接已断开，继续等待真实客户端");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crossbeam_channel::unbounded;

    #[test]
    fn updates_rtt_read_limit_and_rejects_invalid_values() {
        let (writer, responses) = unbounded();
        let session = Session::new(writer, "test".into());
        let (commands, engine) = unbounded();
        *session.shared.cmd_slot.lock() = Some(commands);
        assert_eq!(*session.rtt_read_limit.lock(), 128);

        let set_limit = |bytes| {
            session.dispatch(&Request {
                id: 1,
                method: "set_rtt_read_limit".into(),
                params: json!({"rttReadLimitBytes": bytes}),
            })
        };
        for bytes in [0, 129, 260] {
            assert!(set_limit(bytes).is_err());
        }
        assert!(engine.is_empty());
        assert_eq!(*session.rtt_read_limit.lock(), 128);

        set_limit(64).unwrap();
        assert!(matches!(engine.try_recv(), Ok(Command::SetRttReadLimit(64))));
        assert_eq!(*session.rtt_read_limit.lock(), 64);
        let response = serde_json::from_str::<Value>(&responses.try_recv().unwrap()).unwrap();
        assert_eq!(response["ok"], true);
    }

    #[test]
    fn slow_scope_perf_does_not_block_halt_or_disconnect() {
        let (writer, responses) = unbounded();
        let session = Session::new(writer, "test".into());
        let (commands, engine) = unbounded();
        *session.shared.cmd_slot.lock() = Some(commands);
        let dispatch = |id, method: &str| {
            session.dispatch(&Request {
                id,
                method: method.into(),
                params: Value::Null,
            })
        };
        let response = || {
            let line = responses.recv_timeout(Duration::from_secs(1)).unwrap();
            serde_json::from_str::<Value>(&line).unwrap()
        };

        dispatch(1, "scope_perf").unwrap();
        let Command::ScopePerf { reply } = engine.try_recv().unwrap() else {
            panic!("expected diagnostic command");
        };
        assert!(dispatch(2, "scope_perf").is_err());

        dispatch(3, "halt").unwrap();
        dispatch(4, "disconnect").unwrap();
        assert!(matches!(engine.try_recv(), Ok(Command::Halt)));
        assert!(matches!(engine.try_recv(), Ok(Command::Disconnect)));
        assert_eq!(response()["id"], 3);
        assert_eq!(response()["id"], 4);

        reply.send(Ok(json!({"scopeGeneration": 17}))).unwrap();
        assert_eq!(
            response(),
            json!({"id": 1, "ok": true, "result": {"scopeGeneration": 17}})
        );
        dispatch(5, "scope_perf").unwrap();
        let Command::ScopePerf { reply } = engine.try_recv().unwrap() else {
            panic!("expected diagnostic command");
        };
        drop(reply);
        let failed = response();
        assert_eq!(failed["id"], 5);
        assert_eq!(failed["ok"], false);
    }

    #[test]
    fn set_targets_rejects_oversized_entries() {
        let (writer, _responses) = unbounded();
        let session = Session::new(writer, "test".into());
        let big_watch = Request {
            id: 1,
            method: "set_watch_targets".into(),
            params: json!({
                "targets": [{"id": "w", "addr": 0x2000_0000u64, "size": 65536u32, "autoRefresh": true}]
            }),
        };
        assert!(session.dispatch(&big_watch).is_err());

        let big_scope = Request {
            id: 2,
            method: "set_scope_targets".into(),
            params: json!({
                "targets": [{"addr": 0x2000_0000u64, "size": 1024u32}]
            }),
        };
        assert!(session.dispatch(&big_scope).is_err());
    }
}
