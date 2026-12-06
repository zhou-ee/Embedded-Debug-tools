//! OpenOCD 后端：子进程管理 + Tcl RPC（端口 6666，Ctrl+Z 帧协议）。
//! 移植原版 core/backend.py 的 OpenOCDClient / OpenOCDBackend。

use std::collections::VecDeque;
use std::fmt::Write as _;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

use crate::{
    BackendError, BurstFrames, DebugBackend, RttReadSnapshot, ScopeStreamPlan, ScopeStreamPump,
    WatchFrames,
};

const TCL_PORT: u16 = 6666;
const FRAME: u8 = 0x1a; // Ctrl+Z
const RTT_BACKLOG_BYTES: usize = 2048;
const RTT_MAX_GROUP_BYTES: usize = 1024;
const RTT_READ_SNAPSHOT: &str = concat!(
    "apply {{offsets buffer size expected block normal burst threshold ack} {",
    "lassign [read_memory $offsets 32 2] wr rd; ",
    "if {$rd != $expected || $rd < 0 || $rd >= $size || $wr < 0 || $wr >= $size} {return [list $wr $rd 0]}; ",
    "set bytes [expr {($wr + $size - $rd) % $size}]; ",
    "set acknowledged 0; if {$ack >= 0} {",
    "set advance [expr {($ack + $size - $rd) % $size}]; ",
    "if {$ack >= $size || $advance == 0 || $advance > $bytes} {return [list $wr $rd 0]}; ",
    "set reply [write_memory [expr {$offsets + 4}] 32 [list $ack]]; ",
    "if {$reply ne {}} {error $reply}; ",
    "set rd $ack; incr bytes [expr {-$advance}]; set acknowledged 1}; ",
    "set result [list $wr $rd $acknowledged]; ",
    "set addr [expr {$buffer + $rd}]; if {$addr & 3} {return $result}; ",
    "set cap $normal; if {$bytes >= $threshold} {set cap $burst}; ",
    "if {$bytes > $size - $rd} {set bytes [expr {$size - $rd}]}; ",
    "if {$bytes > $cap} {set bytes $cap}; set words [expr {$bytes / 4}]; ",
    "while {$words > 0} {set count $block; if {$words < $count} {set count $words}; ",
    "set data [read_memory $addr 32 $count]; ",
    "if {[llength $data] != $count} {error {short RTT prefetch}}; ",
    "lappend result {*}$data; incr addr [expr {$count * 4}]; incr words [expr {-$count}]}; ",
    "return $result}}"
);

pub struct OpenOcdBackend {
    openocd_path: String,
    cfg_file: String,
    scripts_dir: Option<PathBuf>,
    speed_hz: u32,
    attach_only: bool,
    tcl_port: u16,
    child: Option<Child>,
    stream: Option<BufReader<TcpStream>>,
    /// 示波块降级日志限流（1s 一条）
    last_degrade_log: Option<Instant>,
    /// 示波全局帧计数（跨突发持续，监视插帧节拍用）
    watch_frame_counter: u64,
    /// 弃养标记（新会话接替旧引擎）：disconnect 跳过共享 quirk 恢复
    abandoned: bool,
    /// 同步路径全局连续网格的下一截止时刻（跨突发持久化，None = 下一突发
    /// 从当前时刻起锚）——突发边界不再是时间轴断点
    scope_grid_due: Option<Instant>,
    /// F1 有界 Tcl 预提交窗口状态（None = 未在流式采样）
    tcl_stream: Option<OcdStreamState>,
    /// 流式连续失败计数（≥2 本会话熔断回退逐帧同步）
    tcl_stream_fail_streak: u32,
    /// Guardian owns the real USB process; pipe EOF requests graceful cleanup.
    guarded_child: bool,
    owner_token: Option<String>,
    /// Original global CMSIS-DAP setting, preserved for shared OpenOCD users.
    rtt_quirk_original: Option<bool>,
    rtt_quirk_checked: bool,
    rtt_snapshot_supported: bool,
}

impl OpenOcdBackend {
    pub fn new(
        openocd_path: String,
        cfg_file: String,
        scripts_dir: Option<PathBuf>,
        speed_hz: u32,
    ) -> Self {
        Self {
            tcl_stream: None,
            tcl_stream_fail_streak: 0,
            openocd_path,
            cfg_file,
            scripts_dir,
            speed_hz,
            attach_only: false,
            tcl_port: TCL_PORT,
            child: None,
            stream: None,
            watch_frame_counter: 0,
            abandoned: false,
            scope_grid_due: None,
            last_degrade_log: None,
            guarded_child: false,
            owner_token: None,
            rtt_quirk_original: None,
            rtt_quirk_checked: false,
            rtt_snapshot_supported: true,
        }
    }

    pub fn with_attach_only(mut self, attach_only: bool) -> Self {
        self.attach_only = attach_only;
        self
    }

    pub fn with_tcl_port(mut self, tcl_port: u16) -> Self {
        self.tcl_port = tcl_port;
        self
    }

    fn try_connect_tcl(&mut self) -> Result<(), BackendError> {
        let stream = TcpStream::connect_timeout(
            &([127, 0, 0, 1], self.tcl_port).into(),
            Duration::from_millis(200),
        )
        .map_err(|e| BackendError::ConnectionLost(format!("Tcl 连接失败: {e}")))?;
        stream.set_read_timeout(Some(Duration::from_millis(2500))).ok();
        stream.set_write_timeout(Some(Duration::from_millis(2000))).ok();
        stream.set_nodelay(true).ok();
        self.stream = Some(BufReader::new(stream));
        Ok(())
    }

    fn spawn_openocd(&mut self) -> Result<(), BackendError> {
        let mut cmd = Command::new(&self.openocd_path);
        let token = crate::openocd_guardian::owner_token();
        cmd.arg("-c").arg(format!("set edt_owner_token {token}"));
        cmd.arg("-f").arg(&self.cfg_file);
        if let Some(scripts) = &self.scripts_dir {
            if scripts.exists() {
                cmd.arg("-s").arg(scripts);
            }
        }
        // 必须把 tcl_port 下发给子进程：cfg 默认 6666，而等待循环按 self.tcl_port
        // 轮询——不下发时用户改过 tcl_port 就陷入"拉起→轮询超时→杀掉"死循环
        cmd.arg("-c").arg(format!("tcl_port {}", self.tcl_port));
        cmd.stdout(Stdio::null())
            .stderr(Stdio::null())
            .stdin(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x08000000); // CREATE_NO_WINDOW
        }
        #[cfg(unix)]
        {
            // 独立进程组：agent 异常退出后可整组清理（无内核级自动收割）
            use std::os::unix::process::CommandExt;
            let _ = cmd.process_group(0);
        }
        let (child, guarded) = crate::openocd_guardian::spawn(&mut cmd, self.tcl_port, &token)
            .map_err(|e| BackendError::ConnectionLost(format!("启动 OpenOCD 失败: {e}")))?;
        self.child = Some(child);
        self.guarded_child = guarded;
        self.owner_token = Some(token);
        // 等待 Tcl server 就绪（对照原版固定 1.5s，改为轮询更快）。
        // connect_timeout 200ms × 50 次 ≈ 3s 上限：localhost 拒绝连接是瞬时的，
        // 200ms 足够覆盖 openocd 绑定端口的窗口，且引擎无响应窗口小
        for _ in 0..50 {
            std::thread::sleep(Duration::from_millis(60));
            // openocd 若启动即退出（cfg 错误/探针被占），快速失败并清理子进程句柄
            match self.child.as_mut().map(|c| c.try_wait()) {
                Some(Ok(Some(status))) => {
                    self.disconnect();
                    return Err(BackendError::ConnectionLost(format!(
                        "OpenOCD 启动即退出（退出码 {:?}；检查 cfg 与探针是否被占用）",
                        status.code()
                    )));
                }
                // try_wait 本身出错（如 fd 异常）继续空转 50×60ms 毫无意义，清理后直接报错
                Some(Err(e)) => {
                    self.disconnect();
                    return Err(BackendError::ConnectionLost(format!(
                        "OpenOCD 状态查询失败: {e}"
                    )));
                }
                _ => {}
            }
            if self.try_connect_tcl().is_ok() {
                return Ok(());
            }
        }
        self.disconnect();
        Err(BackendError::ConnectionLost(format!(
            "OpenOCD Tcl 端口 ({}) 等待超时",
            self.tcl_port
        )))
    }

    /// 临时放宽读超时执行慢命令：`reset halt` 在复位序列完成后才返回，
    /// 默认 2.5s 读超时对带看门狗/慢时钟的目标会误判连接丢失并拆流重建。
    fn tcl_slow(&mut self, cmd: &str, read_timeout: Duration) -> Result<String, BackendError> {
        if let Some(stream) = self.stream.as_ref() {
            let _ = stream.get_ref().set_read_timeout(Some(read_timeout));
        }
        let r = self.tcl(cmd);
        if let Some(stream) = self.stream.as_ref() {
            let _ = stream.get_ref().set_read_timeout(Some(Duration::from_millis(2500)));
        }
        r
    }

    /// 发送 Tcl 命令并读取响应（Ctrl+Z 结尾帧）。
    ///
    /// 关键：读超时/失败时**必须**放弃这条连接（ConnectionLost）。
    /// 若按瞬时错误处理继续复用，残留在管道里的上一条响应会与后续命令
    /// 错位配对（表现为 read_memory 收到 curstate 文本 → "期望 N 得到 0"）。
    pub fn tcl(&mut self, cmd: &str) -> Result<String, BackendError> {
        let started = Instant::now();
        self.tcl_send(cmd)?;
        let response = self.tcl_recv().map_err(|e| BackendError::ConnectionLost(format!("{e}; command={}", cmd.chars().take(160).collect::<String>())));
        if started.elapsed() >= Duration::from_millis(250) {
            crate::log_line(format!("[openocd] slow Tcl {} ms: {}", started.elapsed().as_millis(), cmd.chars().take(160).collect::<String>()));
        }
        response
    }

    fn tcl_send(&mut self, cmd: &str) -> Result<(), BackendError> {
        let stream = self.stream.as_mut().ok_or(BackendError::NotConnected)?;
        let mut payload = cmd.as_bytes().to_vec();
        payload.push(FRAME);
        if let Err(e) = stream.get_mut().write_all(&payload) {
            self.stream = None;
            return Err(BackendError::ConnectionLost(format!("Tcl 写失败: {e}")));
        }
        Ok(())
    }

    fn tcl_recv(&mut self) -> Result<String, BackendError> {
        let stream = self.stream.as_mut().ok_or(BackendError::NotConnected)?;
        let mut out = Vec::new();
        // take() 封顶读入长度：read_until 本身无界，若帧错位导致数据流持续
        // 不含 0x1a，内存会无界增长到连接关闭；超限即按连接丢失重建
        let mut limited = stream.by_ref().take(4 * 1024 * 1024 + 1);
        match limited.read_until(FRAME, &mut out) {
            Ok(0) => {
                self.stream = None;
                return Err(BackendError::ConnectionLost("Tcl 连接关闭".into()));
            }
            Ok(_) => {
                if out.len() > 4 * 1024 * 1024 {
                    self.stream = None;
                    return Err(BackendError::ConnectionLost("Tcl 响应过大".into()));
                }
                if out.last() != Some(&FRAME) {
                    // EOF 截断：读到底但未见 0x1a——帧同步已破坏，残缺文本交给
                    // 下游（halt/resume 只查关键字）会被误当成功，按断连重建
                    self.stream = None;
                    return Err(BackendError::ConnectionLost(
                        "Tcl 帧未以 0x1a 终止（连接将重建）".into(),
                    ));
                }
                out.pop();
            }
            Err(e) => {
                // 超时或 IO 错误：帧同步已破坏，重建连接
                self.stream = None;
                return Err(BackendError::ConnectionLost(format!(
                    "Tcl 读失败（连接将重建）: {e}"
                )));
            }
        }
        Ok(String::from_utf8_lossy(&out).into_owned())
    }
}

/// F1 有界 Tcl 预提交窗口：一帧 = 一批 `read_memory` 命令（按块顺序一次
/// 写入 socket 并 flush），响应按命令序 FIFO 返回。credits = 已提交未
/// 完成帧数 ≤ W。**自由节拍**（第三方 livewatch 同款）：窗口未满即提交，
/// 采样密度 = 服务端节奏；时间戳 = 回包完成时刻（F3 同口径）。
struct OcdOrder {
    is_watch: bool,
    /// 命令访问位宽（32 或 8）
    width_bits: u8,
    /// 本命令期望的单位数（32-bit 字数或 8-bit 字节数）
    count: usize,
    /// 本命令提交时刻（F4 帧预算检查）
    submitted_at: Instant,
    /// 示波段最后一条命令（提交完成时冲刷 frame_acc）
    scope_end: bool,
    /// 监视段最后一条命令（提交完成时冲刷 watch_acc）
    watch_end: bool,
    /// 整拍最后一条命令（用于精确归还帧级 credits）
    beat_end: bool,
}

struct OcdStreamState {
    orders: VecDeque<OcdOrder>,
    /// 在途拍数（已提交未完成的帧拍数，仅在 beat_end 扣减）
    credits: usize,
    /// 帧组装缓冲（帧内各示波命令响应数据按序拼接）
    frame_acc: Vec<u8>,
    /// 监视帧组装缓冲
    watch_acc: Vec<u8>,
    /// 半包缓冲（字节级读取，超时不丢已读字节）
    partial: Vec<u8>,
    /// 自由节拍计数
    beat: u64,
    /// 流起点（时间戳锚点）
    start: Instant,
    /// 窗口深度 W
    window: usize,
    /// 节流：下一帧最早提交时刻
    next_submit_due: Instant,
    /// 监视节拍（时间制：距上次监视 ≥ watch_interval 即插）
    last_watch: Option<Instant>,
    watch_interval: Duration,
    /// 节流：设定频率的间隔
    scope_interval: Duration,
    /// 示波块（帧内命令序 = 此序）
    frame_blocks: Vec<(u64, usize)>,
    /// 监视块（watch_due 时一并提交）
    watch_blocks: Vec<(u64, usize)>,
    submitted: u64,
    degraded: u64,
}

/// OpenOCD 失败时错误文本就是本帧响应（帧同步完好）。halt/resume/reset 族此前
/// 不校验响应内容，失败被当成功，后续"重下断点→恢复"建立在错误前提上。
fn check_inband_error(resp: &str) -> Result<(), BackendError> {
    let lower = resp.to_lowercase();
    if lower.contains("error")
        || lower.contains("failed")
        || lower.contains("timed out")
        || lower.contains("invalid command")
    {
        Err(BackendError::Transfer(resp.to_string()))
    } else {
        Ok(())
    }
}

fn parse_number_tokens(text: &str) -> Vec<u8> {
    // read_memory 返回如 "0x12 0x34 ..." 或十进制 token
    text.split_whitespace()
        .filter_map(|tok| {
            let tok = tok.trim_matches(|c| c == '{' || c == '}');
            if let Some(hex) = tok.strip_prefix("0x").or_else(|| tok.strip_prefix("0X")) {
                u8::from_str_radix(hex, 16).ok()
            } else {
                tok.parse::<u8>().ok()
            }
        })
        .collect()
}

/// 解析 `read_memory … 32` 返回的 32 位字（形如 "0xdeadbeef"）。
/// 注意不能复用 `parse_number_tokens`：那是按 u8 解析的。
fn parse_u32_tokens(text: &str) -> Vec<u32> {
    text.split_whitespace()
        .filter_map(|tok| {
            let tok = tok.trim_matches(|c| c == '{' || c == '}');
            match tok.strip_prefix("0x").or_else(|| tok.strip_prefix("0X")) {
                Some(hex) => u32::from_str_radix(hex, 16).ok(),
                None => tok.parse::<u32>().ok(),
            }
        })
        .collect()
}

impl DebugBackend for OpenOcdBackend {
    fn connect(&mut self) -> Result<(), BackendError> {
        crate::openocd_guardian::ensure_cleanup_finished()
            .map_err(|e| BackendError::ConnectionLost(e.to_string()))?;
        let spawned_here = if let Err(err) = self.try_connect_tcl() {
            // attach-only 模式严禁自行拉起 openocd 子进程！直接报错返回
            if self.attach_only {
                return Err(BackendError::ConnectionLost(format!(
                    "OpenOCD Tcl 端口 ({}) 不可达（attach-only 模式严禁拉起 OpenOCD 子进程）: {err}",
                    self.tcl_port
                )));
            }
            self.spawn_openocd()?;
            true
        } else {
            false
        };
        let setup_res = (|| -> Result<(), BackendError> {
            // 确认可用：Tcl 监听可能早于探针初始化完成，自启模式放宽超时
            if self.child.is_some() {
                self.tcl_slow("poll", Duration::from_secs(10))?;
            } else {
                self.tcl("poll")?;
            }
            // SWD 时钟与静音保护：忽略非致命 Transfer 拒绝，但不得吞掉 ConnectionLost
            if let Err(e) = self.tcl(&format!("adapter speed {}", (self.speed_hz / 1000).max(1))) {
                if e.is_fatal() {
                    return Err(e);
                }
            }
            let level = if self.child.is_some() { "debug_level 1" } else { "debug_level -3" };
            if let Err(e) = self.tcl(level) {
                if e.is_fatal() {
                    return Err(e);
                }
            }
            Ok(())
        })();
        if let Err(e) = setup_res {
            if spawned_here {
                self.disconnect();
            } else {
                self.stream = None;
            }
            return Err(e);
        }
        Ok(())
    }

    fn set_abandoned(&mut self) {
        self.abandoned = true;
    }

    fn disconnect(&mut self) {
        // 弃养引擎：跳过 quirk 恢复——共享服务器上的全局状态现由新会话
        // 依赖（旧会话恢复"原始值"会把新会话的缓冲采样静默打回 disabled）
        if !self.abandoned {
            let _ = self.configure_buffered_scope(false);
        }
        // Close only our Tcl session. A shared CLion server must keep running.
        self.tcl_stream = None;
        if let Some(reader) = self.stream.take() {
            let _ = reader.get_ref().shutdown(std::net::Shutdown::Both);
        }
        if let Some(mut child) = self.child.take() {
            if self.guarded_child {
                // The guardian remains alive if the Agent is killed while waiting.
                // EOF also releases an owned server after failed Tcl startup.
                drop(child.stdin.take());
            } else if let Some(token) = self.owner_token.as_deref() {
                let _ = crate::openocd_guardian::request_shutdown(self.tcl_port, token);
            }
            let deadline = Instant::now() + Duration::from_secs(5);
            let mut retain = false;
            loop {
                match child.try_wait() {
                    Ok(Some(_)) => break,
                    Err(e) => { crate::log_line(format!("[openocd] 查询清理状态失败: {e}")); retain = true; break; }
                    Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(50)),
                    _ => {
                        crate::log_line(format!("[openocd] 正常关闭仍在等待（pid={}，guardian={}）；保留守护清理，禁止强杀 USB owner", child.id(), self.guarded_child));
                        retain = true;
                        break;
                    }
                }
            }
            if retain { crate::openocd_guardian::retain_cleanup(child); }
        }
        self.guarded_child = false;
        self.owner_token = None;
    }

    fn is_connected(&self) -> bool {
        self.stream.is_some()
    }

    fn is_shared(&self) -> bool {
        // attach_only=false 也可能复用了已运行的 OpenOCD，按实际进程归属判断。
        self.child.is_none()
    }

    fn configure_buffered_scope(&mut self, active: bool) -> Result<(), BackendError> {
        if active {
            if self.rtt_quirk_checked { return Ok(()); }
            // Query under catch: older servers and other adapter drivers can
            // lack this command. Do not alter their configuration.
            let state = self.tcl("if {[catch {cmsis-dap quirk} edt_q]} {set edt_q unsupported}; set edt_q")?;
            let original = match state.trim() {
                "enabled" => true,
                "disabled" => false,
                _ => { self.rtt_quirk_checked = true; return Ok(()); }
            };
            if !original {
                check_inband_error(&self.tcl("cmsis-dap quirk enable")?)?;
                crate::log_line("[openocd] RTT: CMSIS-DAP quirk enabled (one pending SWD packet)");
            }
            self.rtt_quirk_original = Some(original);
            self.rtt_quirk_checked = true;
        } else {
            self.rtt_quirk_checked = false;
            if let Some(original) = self.rtt_quirk_original.take() {
                if !original && self.stream.is_some() {
                    check_inband_error(&self.tcl("cmsis-dap quirk disable")?)?;
                    crate::log_line("[openocd] RTT stopped: restored CMSIS-DAP quirk disabled");
                }
            }
        }
        Ok(())
    }

    /// 注意：**本实现不做 probe-rs 那样的 `memory_regions()` 越界预检** ——
    /// OpenOCD 侧拿不到 target 的内存映射，且读越界只会回一条带内错误文本
    /// （不会像 probe-rs 那样把访问端口留在 FAULT 态），故由目标自行报错即可。
    /// 这是两后端**有意保留的差异**，不是漏改；改动前请先确认越界不再有风险。
    fn read_bytes(&mut self, addr: u64, len: usize) -> Result<Vec<u8>, BackendError> {
        if len == 0 {
            return Ok(Vec::new());
        }
        if addr.is_multiple_of(4) && len.is_multiple_of(4) {
            let words = len / 4;
            let response = self.tcl(&format!("read_memory 0x{addr:x} 32 {words}"));
            if let Err(e) = &response {
                if e.is_fatal() { return Err(response.unwrap_err()); }
            }
            if let Ok(resp) = response {
                let lower = resp.to_lowercase();
                if !lower.contains("error") && !lower.contains("failed") && !lower.contains("invalid command") {
                    let u32s = parse_u32_tokens(&resp);
                    if u32s.len() == words {
                        let mut bytes = Vec::with_capacity(len);
                        for w in u32s {
                            bytes.extend_from_slice(&w.to_le_bytes());
                        }
                        return Ok(bytes);
                    }
                }
            }
        }
        let resp = self.tcl(&format!("read_memory 0x{addr:x} 8 {len}"))?;
        let lower = resp.to_lowercase();
        if lower.contains("invalid command name") {
            // OpenOCD < 0.12 不支持 read_memory
            self.stream = None;
            return Err(BackendError::ConnectionLost(
                "OpenOCD 版本过旧：需要 0.12+（read_memory 命令不可用）".into(),
            ));
        }
        // 带内错误（如 "read_memory: failed to read memory"）：命令失败但
        // 帧同步完好（错误文本就是本条命令的完整响应），按瞬时错误处理，
        // 不能拆连接——否则一个非法地址就会让会话陷入永久断线重连循环
        if lower.contains("error") || lower.contains("failed") {
            return Err(BackendError::Transfer(resp));
        }
        let bytes = parse_number_tokens(&resp);
        if bytes.len() != len {
            // 帧可能已错位（响应与命令不匹配）：重建连接以恢复同步
            self.stream = None;
            let preview: String = resp.chars().take(120).collect();
            return Err(BackendError::ConnectionLost(format!(
                "读取长度不符: 期望 {len} 得到 {}（响应片段: {preview:?}），连接将重建",
                bytes.len()
            )));
        }
        Ok(bytes)
    }

    fn read_rtt_snapshot(
        &mut self,
        offsets: u64,
        buffer: u64,
        capacity: u32,
        expected_rd: u32,
        read_limit: usize,
        ack: Option<u32>,
    ) -> Result<Option<RttReadSnapshot>, BackendError> {
        if !self.rtt_snapshot_supported {
            return Ok(None);
        }
        let word_limit = read_limit & !3;
        let normal = (4 * word_limit).min(RTT_MAX_GROUP_BYTES);
        let burst = (8 * word_limit).min(RTT_MAX_GROUP_BYTES);
        let block = word_limit / 4;
        let requested_ack = ack.map_or(-1, i64::from);
        let response = self.tcl(&format!(
            "{RTT_READ_SNAPSHOT} 0x{offsets:x} 0x{buffer:x} {capacity} {expected_rd} {block} {normal} {burst} {RTT_BACKLOG_BYTES} {requested_ack}"
        ))?;
        if response.contains("invalid command name")
            && (response.contains("apply") || response.contains("lassign"))
        {
            self.rtt_snapshot_supported = false;
            return Ok(None);
        }
        check_inband_error(&response)?;
        let words = parse_u32_tokens(&response);
        let [wr_off, rd_off, ack_status, data @ ..] = words.as_slice() else {
            return Err(BackendError::Transfer(format!("RTT snapshot: {response}")));
        };
        if words.len() != response.split_whitespace().count() {
            return Err(BackendError::Transfer("Invalid RTT snapshot data".into()));
        }
        let acknowledged = match ack_status {
            0 => false,
            1 if ack == Some(*rd_off) => true,
            _ => return Err(BackendError::Transfer("Invalid RTT ACK status".into())),
        };
        let mut expected_words = 0;
        if (acknowledged || (ack.is_none() && *rd_off == expected_rd))
            && *rd_off < capacity && *wr_off < capacity
            && (buffer + u64::from(*rd_off)).is_multiple_of(4)
        {
            let total_available = ((*wr_off + capacity - *rd_off) % capacity) as usize;
            let cap = if total_available >= RTT_BACKLOG_BYTES { burst } else { normal };
            let contiguous = total_available.min((capacity - *rd_off) as usize);
            expected_words = contiguous.min(cap) / 4;
        }
        if data.len() != expected_words {
            return Err(BackendError::Transfer(format!(
                "RTT short prefetch: expected {} bytes, got {}",
                expected_words * 4,
                data.len() * 4
            )));
        }
        Ok(Some(RttReadSnapshot {
            wr_off: *wr_off,
            rd_off: *rd_off,
            acknowledged,
            data: data.iter().flat_map(|word| word.to_le_bytes()).collect(),
        }))
    }

    fn can_pipeline_rtt_ack(&self) -> bool {
        self.rtt_snapshot_supported
    }

    fn read_rtt_block(
        &mut self,
        addr: u64,
        available: usize,
        backlog: usize,
        read_limit: usize,
    ) -> Result<Vec<u8>, BackendError> {
        if !addr.is_multiple_of(4) {
            // An odd-length frame can leave RdOff unaligned. Read its short
            // prefix separately so subsequent payload reads use word access.
            let prefix = 4 - (addr % 4) as usize;
            return self.read_mmio(addr, 1, available.min(read_limit).min(prefix));
        }
        let word_limit = read_limit & !3;
        // When the target has a backlog (evaluated across ring wrap), amortize
        // the Tcl round trip over more reads. Keep requests bounded to 1 KiB.
        let group_limit = if backlog.max(available) >= RTT_BACKLOG_BYTES { 8 } else { 4 };
        let word_bytes = (available & !3).min((group_limit * word_limit).min(RTT_MAX_GROUP_BYTES));
        if word_bytes == 0 {
            return self.read_mmio(addr, 1, available.min(read_limit));
        }
        if word_bytes <= word_limit {
            return self.read_mmio(addr, 4, word_bytes / 4);
        }

        // Keep every SWD read within the user's limit. Flatten the bounded
        // reads into one Tcl reply and acknowledge the copied bytes together.
        let mut command = String::from("list");
        for offset in (0..word_bytes).step_by(word_limit) {
            let words = (word_bytes - offset).min(word_limit) / 4;
            let block_addr = addr + offset as u64;
            write!(command, " {{*}}[read_memory 0x{block_addr:x} 32 {words}]").unwrap();
        }
        let response = self.tcl(&command)?;
        check_inband_error(&response)?;
        let words = parse_u32_tokens(&response);
        if words.len() != response.split_whitespace().count() {
            return Err(BackendError::Transfer(format!(
                "Invalid RTT block data @{addr:#x}"
            )));
        }
        if words.len() != word_bytes / 4 {
            return Err(BackendError::Transfer(format!(
                "RTT short read @{addr:#x}: expected {word_bytes}, got {}",
                words.len() * 4
            )));
        }
        Ok(words.into_iter().flat_map(u32::to_le_bytes).collect())
    }

    fn reopen_shared_rtt_transport(&mut self) -> bool {
        if !self.is_shared() || self.abandoned || self.is_connected() {
            return false;
        }
        if self.try_connect_tcl().is_err()
            || !self.tcl("version").is_ok_and(|reply| reply.contains("Open On-Chip Debugger"))
        {
            self.stream = None;
            return false;
        }
        // Re-apply silent debug level and quirk setting in case the shared
        // OpenOCD server restarted on the same port, while preserving
        // rtt_quirk_original so disconnect still restores the user's baseline.
        if let Err(e) = self.tcl("debug_level -3") {
            if e.is_fatal() {
                self.stream = None;
                return false;
            }
        }
        if self.rtt_quirk_original == Some(false)
            && self
                .tcl("cmsis-dap quirk enable")
                .and_then(|reply| check_inband_error(&reply))
                .is_err()
        {
            self.stream = None;
            return false;
        }
        true
    }

    fn read_mmio(&mut self, addr: u64, width: usize, count: usize) -> Result<Vec<u8>, BackendError> {
        if !matches!(width, 1 | 2 | 4 | 8) {
            return Err(BackendError::Transfer(format!(
                "无效的 MMIO 访问宽度: {width}（仅支持 1/2/4/8 字节）"
            )));
        }
        if count == 0 {
            return Ok(Vec::new());
        }
        let Some(total) = width.checked_mul(count) else {
            return Err(BackendError::Transfer("MMIO 读取长度溢出".into()));
        };
        if total > 64 * 1024 {
            return Err(BackendError::Transfer(format!(
                "MMIO 读取总长度 {total} 超出单次上限"
            )));
        }
        let bits = width * 8;
        let response = self.tcl(&format!("read_memory 0x{addr:x} {bits} {count}"))?;
        let values: Option<Vec<u64>> = response
            .trim()
            .trim_matches(|c| c == '{' || c == '}')
            .split_whitespace()
            .map(|token| match token.strip_prefix("0x").or_else(|| token.strip_prefix("0X")) {
                Some(hex) => u64::from_str_radix(hex, 16).ok(),
                None => token.parse().ok(),
            })
            .collect();
        match values {
            Some(values)
                if values.len() == count && values.iter().all(|value| width == 8 || *value < (1u64 << bits)) => Ok(values
                .into_iter()
                .flat_map(|value| value.to_le_bytes().into_iter().take(width))
                .collect()),
            _ => Err(BackendError::Transfer(response)),
        }
    }

    fn write_mmio(&mut self, addr: u64, width: usize, value: u64) -> Result<(), BackendError> {
        if !matches!(width, 1 | 2 | 4 | 8) {
            return Err(BackendError::Transfer(format!(
                "无效的 MMIO 写入宽度: {width}（仅支持 1/2/4/8 字节）"
            )));
        }
        let bits = width * 8;
        if width < 8 && value >= (1u64 << bits) {
            return Err(BackendError::Transfer(format!(
                "MMIO 写入值 0x{value:x} 超出 {bits} 位宽度范围"
            )));
        }
        let response = self.tcl(&format!("write_memory 0x{addr:x} {bits} {{0x{value:x}}}"))?;
        if response.trim().is_empty() {
            Ok(())
        } else {
            Err(BackendError::Transfer(response))
        }
    }

    fn write_bytes(&mut self, addr: u64, data: &[u8]) -> Result<(), BackendError> {
        if data.is_empty() {
            return Ok(());
        }
        let list = data
            .iter()
            .map(|b| format!("0x{b:02x}"))
            .collect::<Vec<_>>()
            .join(" ");
        let resp = self.tcl(&format!("write_memory 0x{addr:x} 8 {{{list}}}"))?;
        let lower = resp.to_lowercase();
        // OpenOCD 0.12 写失败文本为 "write_memory: failed to write memory"（无 "error"）
        if lower.contains("error") || lower.contains("failed") {
            return Err(BackendError::Transfer(resp));
        }
        Ok(())
    }

    /// 调试寄存器必须按字（32 位）访问 —— `read_memory <addr> 8 4` 是字节访问，
    /// 会被 CoreSight 调试寄存器静默忽略（见 trait 上的 `read_u32` 说明）。
    fn read_u32(&mut self, addr: u64) -> Result<u32, BackendError> {
        let resp = self.tcl(&format!("read_memory 0x{addr:x} 32 1"))?;
        let lower = resp.to_lowercase();
        if lower.contains("invalid command name") {
            self.stream = None;
            return Err(BackendError::ConnectionLost(
                "OpenOCD 版本过旧：需要 0.12+（read_memory 命令不可用）".into(),
            ));
        }
        if lower.contains("error") || lower.contains("failed") {
            return Err(BackendError::Transfer(resp));
        }
        match parse_u32_tokens(&resp).first() {
            Some(v) => Ok(*v),
            None => {
                self.stream = None;
                let preview: String = resp.chars().take(120).collect();
                Err(BackendError::ConnectionLost(format!(
                    "读取 0x{addr:08x} 无法解析 32 位字（响应片段: {preview:?}）"
                )))
            }
        }
    }

    fn write_u32(&mut self, addr: u64, value: u32) -> Result<(), BackendError> {
        let resp = self.tcl(&format!("write_memory 0x{addr:x} 32 {{0x{value:08x}}}"))?;
        let lower = resp.to_lowercase();
        if lower.contains("error") || lower.contains("failed") {
            return Err(BackendError::Transfer(resp));
        }
        Ok(())
    }

    fn halt(&mut self) -> Result<(), BackendError> {
        let resp = self.tcl("halt")?;
        check_inband_error(&resp)
    }

    fn resume(&mut self) -> Result<(), BackendError> {
        let resp = self.tcl("resume")?;
        check_inband_error(&resp)
    }

    fn step(&mut self) -> Result<(), BackendError> {
        let resp = self.tcl("step")?;
        check_inband_error(&resp)
    }

    fn reset(&mut self) -> Result<(), BackendError> {
        let resp = self.tcl_slow("reset run", Duration::from_secs(10))?;
        check_inband_error(&resp)
    }

    fn reset_and_halt(&mut self) -> Result<(), BackendError> {
        let resp = self.tcl_slow("reset halt", Duration::from_secs(10))?;
        check_inband_error(&resp)
    }

    fn is_halted(&mut self) -> Result<bool, BackendError> {
        let resp = self.tcl("set s [[target current] curstate]; set s")?;
        let lower = resp.to_lowercase();
        if lower.contains("halted") {
            return Ok(true);
        }
        if lower.contains("running") || lower.contains("reset") {
            return Ok(false);
        }
        // 备用：poll 文本
        let poll = self.tcl("poll")?.to_lowercase();
        Ok(poll.contains("halted"))
    }

    fn set_breakpoint(&mut self, addr: u64) -> Result<(), BackendError> {
        let addr = addr & !1;
        // 幂等：先清同地址残留断点（复用外部守护进程时可能已存在；
        // 0.12 对重复地址只走 LOG_ERROR，Tcl 结果里拿不到 "already" 文本，
        // 不先清会永远失败且无法自愈）。rbp 对不存在的断点无害。
        let _ = self.tcl(&format!("rbp 0x{addr:x}"))?;
        let resp = self.tcl(&format!("bp 0x{addr:x} 2 hw"))?;
        // 成功时 OpenOCD 输出 "breakpoint set at 0x…"（0.11/0.12/master 逐字一致）；
        // 失败（比较器用尽等）只回传错误 retval，不一定含 "error" 文本 → 以成功文本为准
        if resp.to_lowercase().contains("breakpoint set at") {
            return Ok(());
        }
        Err(BackendError::Transfer(format!("设置断点失败: {resp}")))
    }

    fn clear_breakpoint(&mut self, addr: u64) -> Result<(), BackendError> {
        let addr = addr & !1;
        let _ = self.tcl(&format!("rbp 0x{addr:x}"))?;
        Ok(())
    }

    fn read_core_register(&mut self, name: &str) -> Result<u64, BackendError> {
        match self.read_reg_parse(name) {
            Ok(v) => Ok(v),
            Err(e) => {
                // OpenOCD 寄存器名区分大小写：Cortex-M 的 PSR 注册为 "xPSR"，
                // 引擎统一用小写 "xpsr" 查询 → 解析失败时改用大写变体重试
                let alt = match name.to_lowercase().as_str() {
                    "xpsr" | "psr" => Some("xPSR"),
                    _ => None,
                };
                match alt {
                    Some(alt) if alt != name => self.read_reg_parse(alt),
                    _ => Err(e),
                }
            }
        }
    }

    /// 示波突发（OpenOCD 实现）：逐帧同步读 —— Tcl RPC 每命令有 ~1ms 往返
    /// （服务器主循环节拍），批量排队无法突破（实测深度 2/4/8 吞吐不变）。
    /// **真机实测该路径可达成 960–1000Hz**；早期文档写的"~870Hz 架构上限"
    /// 出自 bench 推算，与实测不符，已作废。时间戳取实际读时刻、无失真。
    fn scope_burst(
        &mut self,
        blocks: &[(u64, usize)],
        count: usize,
        interval: Duration,
    ) -> Result<BurstFrames, BackendError> {
        self.scope_burst_watch(blocks, &[], 0, count, interval)
            .map(|(frames, _)| frames)
    }

    fn supports_watch_interleave(&self) -> bool {
        true
    }

    /// 监视读插帧版本（openocd 路径）：帧 push 后若到达监视帧序，在帧间节拍窗
    /// 以 Tcl 命令读监视块；读失败仅丢该次监视值（空字节 → 前端缺样标记）。
    fn scope_burst_watch(
        &mut self,
        blocks: &[(u64, usize)],
        watch_blocks: &[(u64, usize)],
        watch_every: usize,
        count: usize,
        interval: Duration,
    ) -> Result<(BurstFrames, WatchFrames), BackendError> {
        let start = Instant::now();
        let mut out = Vec::with_capacity(count);
        let mut watch_out: Vec<Vec<Vec<u8>>> = Vec::new();
        let mut total_blocks = 0usize;
        let mut degraded = 0usize;
        // 帧节拍：全局连续网格——截止时刻跨突发持久化，上一突发末帧的读耗时
        // 与引擎批间开销由本突发首帧的网格等待吸收，突发边界不再是时间轴断点。
        // 长暂停（halt/退避）后 due 落在过去超过一拍时，首帧立即执行并重锚到
        // 下一未来网格点（自愈，无追赶连读）。
        let mut due = self.scope_grid_due.take().unwrap_or(start);
        for _i in 0..count {
            // 混合节拍（同引擎外层循环）：粗睡到临近 + 末段忙等——
            // Windows thread::sleep 粒度 ~1-2ms，纯 sleep 无法覆盖亚毫秒间隔
            // （3kHz=333µs/帧在纯 sleep 下退化为 ~1ms → 只有 ~900Hz）
            // 高分辨率等待：定时器睡到截止前 ~200µs + 短自旋尾，网格精度
            // 不变（真机 p50 1.0ms 级），核占用从持续自旋降为间歇睡眠
            crate::timing::wait_until(due);
            // 帧时间戳 = 本帧读取开始时刻（位于读循环之前，避免 Tcl 延迟/重试抖动污染节拍）
            let frame_ts = start.elapsed();
            // 帧耗时预算 = 一个采样周期：恢复重试一旦越界立即降级（同 probe-rs 后端）
            let frame_deadline = Instant::now() + interval;
            let mut frame = Vec::with_capacity(blocks.len());
            for (addr, len) in blocks {
                total_blocks += 1;
                let addr = *addr;
                let len = *len;
                if addr % 4 == 0 && len % 4 == 0 && len > 0 {
                    let words = len / 4;
                    // 32-bit 字读在总线层面原子（无撕裂）；带内失败多为瞬态
                    // （目标忙/GDB 抢占/复位过渡），重试一次（帧预算内）。
                    // **不回退 read_memory 8**：逐字节访问非原子，固件在字节间写入
                    // 会产生撕裂值（真机实测 sin_20hz 坑洼：符号位翻转的假值）。
                    let mut ok = false;
                    let mut resp = String::new();
                    let mut attempts = 0usize;
                    loop {
                        attempts += 1;
                        if let Ok(r) = self.tcl(&format!("read_memory 0x{addr:x} 32 {words}")) {
                            let lower = r.to_lowercase();
                            let bad = lower.contains("error") || lower.contains("failed")
                                || lower.contains("invalid command");
                            let u32s = parse_u32_tokens(&r);
                            if !bad && u32s.len() == words {
                                let mut bytes = Vec::with_capacity(len);
                                for w in u32s {
                                    bytes.extend_from_slice(&w.to_le_bytes());
                                }
                                frame.push(bytes);
                                ok = true;
                                break;
                            }
                            resp = r;
                        } else {
                            // 传输级错误（连接破坏/帧失步）：中止整个突发走重建
                            return Err(BackendError::ConnectionLost(
                                "Tcl 传输失败（连接将重建）".into(),
                            ));
                        }
                        // 重试上界：最多 2 次，且不得越帧预算 → 越界即降级为空
                        if attempts >= 2 || Instant::now() >= frame_deadline {
                            break;
                        }
                    }
                    if !ok {
                        // 两次 32-bit 均失败：本块降级为空（该块目标本帧缺值，
                        // 其它块与后续帧不受影响），避免 50ms 全通道空档台阶
                        degraded += 1;
                        let _ = resp;
                        frame.push(Vec::new());
                    }
                    continue;
                }
                // 非 4 对齐块（理论不出现，示波块按 4 对齐合并）：保留 8-bit 读取
                let resp = self.tcl(&format!("read_memory 0x{addr:x} 8 {len}"))?;
                if check_inband_error(&resp).is_err() {
                    degraded += 1;
                    frame.push(Vec::new());
                    continue;
                }
                let bytes = parse_number_tokens(&resp);
                if bytes.len() != len {
                    degraded += 1;
                    frame.push(Vec::new());
                    continue;
                }
                frame.push(bytes);
            }
            out.push((frame_ts, frame));
            // 监视读插帧：全局帧计数到达监视节拍时读监视块（读失败丢该次监视值）
            if watch_every > 0 && (self.watch_frame_counter + 1).is_multiple_of(watch_every as u64) {
                let mut wblocks = Vec::with_capacity(watch_blocks.len());
                for (waddr, wlen) in watch_blocks {
                    if *wlen == 0 {
                        wblocks.push(Vec::new());
                        continue;
                    }
                    let bytes = if waddr.is_multiple_of(4) && wlen.is_multiple_of(4) {
                        let resp = self.tcl(&format!("read_memory 0x{waddr:x} 32 {}", wlen / 4))?;
                        let u32s = parse_u32_tokens(&resp);
                        let mut b = Vec::with_capacity(*wlen);
                        for w in u32s {
                            b.extend_from_slice(&w.to_le_bytes());
                        }
                        b
                    } else {
                        let resp = self.tcl(&format!("read_memory 0x{waddr:x} 8 {wlen}"))?;
                        if check_inband_error(&resp).is_ok() {
                            parse_number_tokens(&resp)
                        } else {
                            Vec::new()
                        }
                    };
                    if bytes.len() == *wlen {
                        wblocks.push(bytes);
                    } else {
                        wblocks.push(Vec::new());
                    }
                }
                watch_out.push(wblocks);
            }
            self.watch_frame_counter += 1;
            // 节拍推进：沿全局网格推进到下一截止，迟到时跳过已失拍网格点
            // （跳步数设上限防长暂停后 Duration 溢出/巨跳——自愈路径由
            // 首帧立即执行兜底）。
            due += interval;
            let now = Instant::now();
            if now > due {
                let late_steps = (((now - due).as_nanos()
                    / interval.as_nanos().max(1))
                    + 1)
                    .min(1000) as u32;
                due += interval * late_steps;
            }
        }
        // 网格截止持久化到下一突发；传输级错误提前 return 的路径不持久化，
        // 连接重建后自然重锚定
        self.scope_grid_due = Some(due);
        // 全部块失败也返回实际采样时刻的空帧；引擎计入缺样后再做 50ms 避让。
        if degraded > 0 {
            let now = Instant::now();
            if self.last_degrade_log.is_none_or(|t| now.duration_since(t) >= Duration::from_secs(1)) {
                self.last_degrade_log = Some(now);
                crate::log_line(format!("[openocd] scope 突发降级：{degraded}/{total_blocks} 块读取失败（该块目标本帧缺值，其它块不受影响）"));
            }
        }
        Ok((out, watch_out))
    }

    /// 流式路由能力：F1 预提交窗口已实现，**默认禁用**（EDT_SCOPE_TCL_FREE=1
    /// 启用）——真机 A/B 显示 Tcl 自由节拍在无节流时产出 150kHz 的无效率，
    /// 需加节流后再默认启用；连续失败 2 次本会话熔断回退逐帧同步。
    fn uses_sampling_pipeline(&self) -> bool {
        std::env::var("EDT_SCOPE_TCL_FREE")
            .map(|v| v == "1")
            .unwrap_or(false)
            && self.tcl_stream_fail_streak < 2
    }

    fn scope_stream_start(&mut self, plan: &ScopeStreamPlan) -> Result<(), BackendError> {
        if self.tcl_stream_fail_streak >= 2 {
            return Err(BackendError::Transfer("Tcl 流式已禁用（连续失败）".into()));
        }
        if self.stream.is_none() {
            return Err(BackendError::ConnectionLost("Tcl 未连接".into()));
        }
        for (addr, len) in &plan.blocks {
            if !addr.is_multiple_of(4) || !len.is_multiple_of(4) || *len == 0 {
                return Err(BackendError::Transfer(
                    "Tcl 流式仅支持 4 对齐块（非对齐走逐帧同步）".into(),
                ));
            }
        }
        if plan.watch_every > 0 && plan.watch_blocks.iter().any(|(_, len)| *len == 0) {
            return Err(BackendError::Transfer("Tcl 流式监视块长度不能为 0".into()));
        }
        let window = std::env::var("EDT_SCOPE_TCL_WINDOW")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .map(|w| w.clamp(1, 64))
            .unwrap_or(16);
        let watch_interval = plan.interval.mul_f64(plan.watch_every as f64);
        // 完整排空陈旧响应（避免截断半帧引发 FIFO 错位；超过 64KB 垃圾直接断连重建）
        let drain_err: Option<BackendError> = {
            let stream = self.stream.as_mut().unwrap();
            let _ = stream.get_ref().set_read_timeout(Some(Duration::from_millis(5)));
            let mut drained = 0usize;
            let mut buf = [0u8; 256];
            let mut err = None;
            loop {
                match stream.read(&mut buf) {
                    Ok(0) => {
                        err = Some(BackendError::ConnectionLost("Tcl 连接关闭".into()));
                        break;
                    }
                    Ok(n) => {
                        drained += n;
                        if drained > 64 * 1024 {
                            err = Some(BackendError::ConnectionLost(
                                "Tcl 流式启动前残留数据过多（连接将重建）".into(),
                            ));
                            break;
                        }
                    }
                    Err(e)
                        if e.kind() == std::io::ErrorKind::WouldBlock
                            || e.kind() == std::io::ErrorKind::TimedOut =>
                    {
                        break;
                    }
                    Err(e) => {
                        err = Some(BackendError::ConnectionLost(format!(
                            "Tcl 排空失败（连接将重建）: {e}"
                        )));
                        break;
                    }
                }
            }
            let _ = stream.get_ref().set_read_timeout(Some(Duration::from_millis(2500)));
            err
        };
        if let Some(e) = drain_err {
            self.stream = None;
            return Err(e);
        }
        self.tcl_stream = Some(OcdStreamState {
            orders: VecDeque::new(),
            credits: 0,
            frame_acc: Vec::new(),
            watch_acc: Vec::new(),
            partial: Vec::new(),
            beat: 0,
            start: Instant::now(),
            window,
            last_watch: None,
            watch_interval,
            scope_interval: plan.interval,
            next_submit_due: Instant::now(),
            frame_blocks: plan.blocks.clone(),
            watch_blocks: if plan.watch_every > 0 {
                plan.watch_blocks.clone()
            } else {
                Vec::new()
            },
            submitted: 0,
            degraded: 0,
        });
        Ok(())
    }

    fn scope_stream_pump(&mut self, max_wait: Duration) -> Result<ScopeStreamPump, BackendError> {
        let mut out = ScopeStreamPump::default();
        // F4 帧预算：按队首在途命令真实提交时刻检查 250ms 预算（避免稳态下永不推进）
        if let Some(st) = self.tcl_stream.as_ref() {
            if let Some(oldest) = st.orders.front().map(|o| o.submitted_at) {
                if oldest.elapsed() > Duration::from_millis(250) {
                    self.stream = None;
                    self.tcl_stream = None;
                    self.tcl_stream_fail_streak += 1;
                    return Err(BackendError::ConnectionLost(
                        "Tcl 流式帧预算超时（连接将重建）".into(),
                    ));
                }
            }
        }
        let Some(st) = self.tcl_stream.as_mut() else {
            return Err(BackendError::Transfer("Tcl 流式未启动".into()));
        };
        let deadline = Instant::now() + max_wait;
        // ===== 提交侧：预提交窗口 =====
        if st.credits < st.window && Instant::now() >= st.next_submit_due {
            let submit_now = Instant::now();
            let watch_due = st
                .last_watch
                .is_none_or(|t| t.elapsed() >= st.watch_interval);
            let mut batch = Vec::new();
            let mut cmds: Vec<OcdOrder> = Vec::new();
            for (addr, len) in &st.frame_blocks {
                let words = len / 4;
                batch.extend_from_slice(
                    format!("read_memory 0x{addr:x} 32 {words}").as_bytes(),
                );
                batch.push(FRAME);
                cmds.push(OcdOrder {
                    is_watch: false,
                    width_bits: 32,
                    count: words,
                    submitted_at: submit_now,
                    scope_end: false,
                    watch_end: false,
                    beat_end: false,
                });
            }
            if let Some(last_scope) = cmds.last_mut() {
                last_scope.scope_end = true;
            }
            if watch_due && !st.watch_blocks.is_empty() {
                for (waddr, wlen) in &st.watch_blocks {
                    let (width_bits, count) = if waddr.is_multiple_of(4) && wlen.is_multiple_of(4) {
                        (32u8, wlen / 4)
                    } else {
                        (8u8, *wlen)
                    };
                    batch.extend_from_slice(
                        format!("read_memory 0x{waddr:x} {width_bits} {count}").as_bytes(),
                    );
                    batch.push(FRAME);
                    cmds.push(OcdOrder {
                        is_watch: true,
                        width_bits,
                        count,
                        submitted_at: submit_now,
                        scope_end: false,
                        watch_end: false,
                        beat_end: false,
                    });
                }
                if let Some(last_watch) = cmds.last_mut() {
                    last_watch.watch_end = true;
                }
            }
            if let Some(last) = cmds.last_mut() {
                last.beat_end = true;
            }
            if !cmds.is_empty() {
                {
                    let stream = self.stream.as_mut().ok_or_else(|| {
                        BackendError::ConnectionLost("Tcl 连接关闭".into())
                    })?;
                    if let Err(e) = stream.get_mut().write_all(&batch) {
                        self.stream = None;
                        self.tcl_stream = None;
                        self.tcl_stream_fail_streak += 1;
                        return Err(BackendError::ConnectionLost(format!(
                            "Tcl 写失败: {e}"
                        )));
                    }
                }
                for c in cmds {
                    st.orders.push_back(c);
                }
                st.credits += 1;
                if watch_due {
                    st.last_watch = Some(submit_now);
                }
                st.beat += 1;
                st.submitted += 1;
                out.submitted = st.submitted;
                st.next_submit_due = Instant::now() + st.scope_interval;
            }
        }
        // ===== 接收侧：按 FIFO 逐命令读响应（2ms 超时，半包保序）=====
        {
            let stream = self.stream.as_mut().ok_or_else(|| {
                BackendError::ConnectionLost("Tcl 连接关闭".into())
            })?;
            let _ = stream.get_ref().set_read_timeout(Some(Duration::from_millis(2)));
        }
        loop {
            if st.orders.is_empty() {
                break;
            }
            let now = Instant::now();
            if now >= deadline {
                break;
            }
            let resp = {
                let Some(in_ep) = self.stream.as_mut() else {
                    self.tcl_stream = None;
                    self.tcl_stream_fail_streak += 1;
                    return Err(BackendError::ConnectionLost("Tcl 连接关闭".into()));
                };
                match Self::stream_read_response_inner(in_ep, Duration::from_millis(2), st) {
                    Ok(Some(r)) => r,
                    Ok(None) => break, // 超时无完整响应
                    Err(e) => {
                        self.stream = None;
                        self.tcl_stream = None;
                        self.tcl_stream_fail_streak += 1;
                        return Err(e);
                    }
                }
            };
            let Some(order) = st.orders.pop_front() else {
                self.stream = None;
                self.tcl_stream = None;
                self.tcl_stream_fail_streak += 1;
                return Err(BackendError::ConnectionLost(
                    "Tcl 流式 FIFO 失配（连接将重建）".into(),
                ));
            };
            let parsed = Self::parse_stream_order_bytes(&resp, order.width_bits, order.count);
            let Some(bytes) = parsed else {
                // FIFO 失配/带内错误：整体清退重连（响应错配不容忍）
                self.stream = None;
                self.tcl_stream = None;
                self.tcl_stream_fail_streak += 1;
                return Err(BackendError::ConnectionLost(
                    "Tcl 流式响应失配（连接将重建）".into(),
                ));
            };
            // scope/watch 数据分开累计，各自按 scope_end / watch_end 独立冲刷
            if order.is_watch {
                st.watch_acc.extend_from_slice(&bytes);
                if order.watch_end {
                    let offset = Instant::now().duration_since(st.start);
                    out.watch.push((offset, std::mem::take(&mut st.watch_acc)));
                }
            } else {
                st.frame_acc.extend_from_slice(&bytes);
                if order.scope_end {
                    let offset = Instant::now().duration_since(st.start);
                    out.frames.push((offset, std::mem::take(&mut st.frame_acc)));
                }
            }
            if order.beat_end {
                st.credits = st.credits.saturating_sub(1);
            }
            out.degraded = st.degraded;
        }
        {
            let stream = self.stream.as_mut().ok_or_else(|| {
                BackendError::ConnectionLost("Tcl 连接关闭".into())
            })?;
            let _ = stream
                .get_ref()
                .set_read_timeout(Some(Duration::from_millis(2500)));
        }
        Ok(out)
    }

    fn scope_stream_stop(&mut self) {
        let Some(mut st) = self.tcl_stream.take() else {
            return;
        };
        // 清退全部在途命令的响应（按 st.orders 逐条消耗，半包或失配则断连重建）
        let mut stream_opt = self.stream.take();
        let mut clean = false;
        if let Some(s) = stream_opt.as_mut() {
            let _ = s.get_ref().set_read_timeout(Some(Duration::from_millis(50)));
            let max_reads = st.orders.len().saturating_add(4);
            let mut guard = 0;
            while !st.orders.is_empty() && guard < max_reads {
                guard += 1;
                match Self::stream_read_response_inner(s, Duration::from_millis(50), &mut st) {
                    Ok(Some(resp)) => {
                        let Some(order) = st.orders.pop_front() else {
                            break;
                        };
                        if Self::parse_stream_order_bytes(&resp, order.width_bits, order.count)
                            .is_none()
                        {
                            // 失配：连接已不可信 → 丢弃连接（引擎走重建）
                            break;
                        }
                        if order.beat_end {
                            st.credits = st.credits.saturating_sub(1);
                        }
                    }
                    Ok(None) => break,
                    Err(_) => break,
                }
            }
            let _ = s.get_ref().set_read_timeout(Some(Duration::from_millis(2500)));
            clean = st.orders.is_empty() && st.partial.is_empty();
        }
        if clean {
            // 干净：归还连接
            self.stream = stream_opt;
        } else {
            // 半包/未清完：帧同步不可信 → 断连（引擎走重建）
            self.stream = None;
        }
    }

    fn scope_stream_active(&self) -> bool {
        self.tcl_stream.is_some()
    }
}


impl OpenOcdBackend {
    fn parse_stream_order_bytes(resp: &str, width_bits: u8, count: usize) -> Option<Vec<u8>> {
        if check_inband_error(resp).is_err() {
            return None;
        }
        if width_bits == 32 {
            let u32s = parse_u32_tokens(resp);
            if u32s.len() != count {
                return None;
            }
            let mut out = Vec::with_capacity(count * 4);
            for w in u32s {
                out.extend_from_slice(&w.to_le_bytes());
            }
            Some(out)
        } else {
            let bytes = parse_number_tokens(resp);
            if bytes.len() != count {
                return None;
            }
            Some(bytes)
        }
    }
    fn stream_read_response_inner(
        stream: &mut BufReader<TcpStream>,
        timeout: Duration,
        st: &mut OcdStreamState,
    ) -> Result<Option<String>, BackendError> {
        let _ = stream.get_ref().set_read_timeout(Some(timeout));
        let mut byte = [0u8; 1];
        loop {
            match stream.read(&mut byte) {
                Ok(0) => {
                    return Err(BackendError::ConnectionLost("Tcl 连接关闭".into()));
                }
                Ok(_) => {
                    let b = byte[0];
                    if b == FRAME {
                        let text = String::from_utf8_lossy(&st.partial).into_owned();
                        st.partial.clear();
                        return Ok(Some(text));
                    }
                    st.partial.push(b);
                    if st.partial.len() > 4 * 1024 * 1024 {
                        return Err(BackendError::ConnectionLost(
                            "Tcl 流式响应过大".into(),
                        ));
                    }
                }
                Err(e)
                    if e.kind() == std::io::ErrorKind::WouldBlock
                        || e.kind() == std::io::ErrorKind::TimedOut =>
                {
                    return Ok(None);
                }
                Err(e) => {
                    return Err(BackendError::ConnectionLost(format!(
                        "Tcl 读失败（连接将重建）: {e}"
                    )));
                }
            }
        }
    }

    /// `reg <name>` 响应中提取寄存器值（形如 "pc (/32): 0x08000c40"）。
    fn read_reg_parse(&mut self, name: &str) -> Result<u64, BackendError> {
        if name.is_empty()
            || name.len() > 32
            || !name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
        {
            return Err(BackendError::Transfer(format!(
                "非法寄存器名称: {name:?}"
            )));
        }
        let resp = self.tcl(&format!("reg {name}"))?;
        for tok in resp.split_whitespace() {
            if let Some(hex) = tok.strip_prefix("0x").or_else(|| tok.strip_prefix("0X")) {
                if let Ok(v) = u64::from_str_radix(hex.trim_end_matches(','), 16) {
                    return Ok(v);
                }
            }
        }
        Err(BackendError::Transfer(format!("无法解析寄存器 {name}: {resp}")))
    }
}

impl Drop for OpenOcdBackend {
    fn drop(&mut self) {
        self.disconnect();
    }
}

#[cfg(test)]
mod tests {
    use super::{parse_number_tokens, parse_u32_tokens};
    use crate::DebugBackend;
    use std::io::{BufRead, BufReader, Write};
    use std::net::{TcpListener, TcpStream};
    use std::time::Duration;

    fn failing_tcl_backend(close_on_read: bool) -> (super::OpenOcdBackend, std::thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            loop {
                let mut request = Vec::new();
                if reader.read_until(super::FRAME, &mut request).unwrap_or(0) == 0 { break; }
                if close_on_read { break; }
                stream.write_all(b"error deliberate read failure\x1a").unwrap();
            }
        });
        let mut backend = super::OpenOcdBackend::new("unused".into(), "".into(), None, 4_000_000);
        let stream = TcpStream::connect(address).unwrap();
        stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        backend.stream = Some(BufReader::new(stream));
        (backend, worker)
    }

    #[test]
    fn totally_failed_scope_burst_returns_timestamped_missing_frames() {
        let (mut backend, worker) = failing_tcl_backend(false);
        assert!(backend.is_shared(), "externally supplied connection is shared even without attach_only");
        let frames = backend.scope_burst(&[(0x20000000, 4)], 2, Duration::from_millis(1)).unwrap();
        assert_eq!(frames.len(), 2);
        assert!(frames[1].0 >= frames[0].0);
        assert!(frames.iter().all(|(_, blocks)| blocks.len() == 1 && blocks[0].is_empty()));
        backend.stream = None;
        worker.join().unwrap();
    }

    #[test]
    fn mmio_preserves_access_width_and_does_not_retry_failed_reads() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            for (request, reply) in [
                ("read_memory 0x40000000 16 2\x1a", "0x1234 0xABCD\x1a"),
                ("read_memory 0x40000008 32 1\x1a", "read_memory: failed\x1a"),
                ("write_memory 0x40000008 32 {0x80000000}\x1a", "\x1a"),
            ] {
                let mut command = Vec::new();
                reader.read_until(super::FRAME, &mut command).unwrap();
                assert_eq!(command, request.as_bytes());
                stream.write_all(reply.as_bytes()).unwrap();
            }
        });
        let mut backend = super::OpenOcdBackend::new("unused".into(), "".into(), None, 4_000_000);
        let stream = TcpStream::connect(address).unwrap();
        stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        backend.stream = Some(BufReader::new(stream));
        assert_eq!(backend.read_mmio(0x40000000, 2, 2).unwrap(), [0x34, 0x12, 0xCD, 0xAB]);
        assert!(backend.read_mmio(0x40000008, 4, 1).is_err());
        backend.write_mmio(0x40000008, 4, 1 << 31).unwrap();
        worker.join().unwrap();
    }

    #[test]
    fn scope_transport_failure_is_fatal_so_engine_reconnects() {
        let (mut backend, worker) = failing_tcl_backend(true);
        let error = backend.scope_burst(&[(0x20000000, 4)], 2, Duration::from_millis(1)).unwrap_err();
        assert!(error.is_fatal());
        assert!(!backend.is_connected());
        worker.join().unwrap();
    }

    #[test]
    fn rtt_snapshot_accepts_only_the_complete_prefix_for_the_expected_cursor() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            for (ack, response) in [
                (-1, "0x8 0x0 0 0x04030201 0x08070605\x1a"),
                (-1, "0xc 0x4 0\x1a"),
                (-1, "0x8 0x0 0 0x04030201\x1a"),
                (4, "0x8 0x4 1 0x08070605\x1a"),
                (12, "0x8 0x0 0\x1a"),
            ] {
                let mut request = Vec::new();
                reader.read_until(super::FRAME, &mut request).unwrap();
                let command = String::from_utf8(request).unwrap();
                assert!(command.starts_with("apply "));
                assert!(command.ends_with(&format!(" 0x2000000c 0x20001000 8192 0 32 512 1024 2048 {ack}\x1a")));
                stream.write_all(response.as_bytes()).unwrap();
            }
        });
        let mut backend = super::OpenOcdBackend::new("unused".into(), String::new(), None, 4_000_000)
            .with_tcl_port(address.port());
        backend.try_connect_tcl().unwrap();
        let mut snapshot = |ack| backend.read_rtt_snapshot(0x2000000c, 0x20001000, 8192, 0, 128, ack);
        let first = snapshot(None).unwrap().unwrap();
        assert_eq!((first.wr_off, first.rd_off), (8, 0));
        assert!(!first.acknowledged);
        assert_eq!(first.data, [1, 2, 3, 4, 5, 6, 7, 8]);
        let moved = snapshot(None).unwrap().unwrap();
        assert_eq!((moved.wr_off, moved.rd_off), (12, 4));
        assert!(moved.data.is_empty());
        assert!(snapshot(None).err().unwrap().to_string().contains("short prefetch"));
        let confirmed = snapshot(Some(4)).unwrap().unwrap();
        assert!(confirmed.acknowledged);
        assert_eq!(confirmed.rd_off, 4);
        assert_eq!(confirmed.data, [5, 6, 7, 8]);
        let rejected = snapshot(Some(12)).unwrap().unwrap();
        assert!(!rejected.acknowledged);
        assert_eq!(rejected.rd_off, 0);
        assert!(rejected.data.is_empty());
        worker.join().unwrap();
    }

    #[test]
    fn rtt_group_keeps_the_per_read_limit_and_aligns_the_ring_prefix() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let words = vec!["0x04030201"; 128].join(" ");
            let grouped = concat!(
                "list {*}[read_memory 0x20000004 32 32] {*}[read_memory 0x20000084 32 32] ",
                "{*}[read_memory 0x20000104 32 32] {*}[read_memory 0x20000184 32 32]\x1a"
            );
            let backlogged = concat!(
                "list {*}[read_memory 0x20000004 32 32] {*}[read_memory 0x20000084 32 32] ",
                "{*}[read_memory 0x20000104 32 32] {*}[read_memory 0x20000184 32 32] ",
                "{*}[read_memory 0x20000204 32 32] {*}[read_memory 0x20000284 32 32] ",
                "{*}[read_memory 0x20000304 32 32] {*}[read_memory 0x20000384 32 32]\x1a"
            );
            for (command, reply) in [
                ("read_memory 0x20000001 8 3\x1a", "0x10 0x20 0x30\x1a".to_string()),
                (grouped, format!("{words}\x1a")),
                (backlogged, format!("{words} {words}\x1a")),
                (grouped, "0x04030201\x1a".to_string()),
            ] {
                let mut request = Vec::new();
                reader.read_until(super::FRAME, &mut request).unwrap();
                assert_eq!(request, command.as_bytes());
                stream.write_all(reply.as_bytes()).unwrap();
            }
        });
        let mut backend = super::OpenOcdBackend::new("unused".into(), String::new(), None, 4_000_000)
            .with_tcl_port(address.port());
        backend.try_connect_tcl().unwrap();
        assert_eq!(backend.read_rtt_block(0x20000001, 999, 999, 128).unwrap(), [0x10, 0x20, 0x30]);
        assert_eq!(backend.read_rtt_block(0x20000004, 999, 999, 128).unwrap(), [1, 2, 3, 4].repeat(128));
        assert_eq!(backend.read_rtt_block(0x20000004, 1024, 2048, 128).unwrap(), [1, 2, 3, 4].repeat(256));
        let short = backend.read_rtt_block(0x20000004, 999, 999, 128).unwrap_err();
        assert!(short.to_string().contains("expected 512, got 4"));
        assert!(backend.is_connected());
        worker.join().unwrap();
    }

    #[test]
    fn rtt_block_rejects_non_numeric_tokens_and_snapshot_caps_normal_and_burst_across_wrap() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let burst_words = vec!["0x04030201"; 256].join(" ");
            let grouped = concat!(
                "list {*}[read_memory 0x20000004 32 32] {*}[read_memory 0x20000084 32 32] ",
                "{*}[read_memory 0x20000104 32 32] {*}[read_memory 0x20000184 32 32]\x1a"
            );
            // 1. Stray non-numeric token alongside 128 words must be rejected.
            {
                let mut request = Vec::new();
                reader.read_until(super::FRAME, &mut request).unwrap();
                assert_eq!(request, grouped.as_bytes());
                let mixed = format!("warn {}\x1a", vec!["0x04030201"; 128].join(" "));
                stream.write_all(mixed.as_bytes()).unwrap();
            }
            // 2. read_limit=512 must cap normal at 1024 (not 2048 > burst=1024).
            {
                let mut request = Vec::new();
                reader.read_until(super::FRAME, &mut request).unwrap();
                let command = String::from_utf8(request).unwrap();
                assert!(command.ends_with(" 0x2000000c 0x20001000 8192 0 128 1024 1024 2048 -1\x1a"));
                stream.write_all("0x0 0x0 0\x1a".as_bytes()).unwrap();
            }
            // 3. Total ring backlog across wrap (7168 >= 2048) triggers 1024B burst
            //    even though contiguous tail to ring end is only 1024B (< 2048).
            {
                let mut request = Vec::new();
                reader.read_until(super::FRAME, &mut request).unwrap();
                let command = String::from_utf8(request).unwrap();
                assert!(command.ends_with(" 0x2000000c 0x20001000 8192 7168 32 512 1024 2048 -1\x1a"));
                stream.write_all(format!("0x1800 0x1c00 0 {burst_words}\x1a").as_bytes()).unwrap();
            }
        });
        let mut backend = super::OpenOcdBackend::new("unused".into(), String::new(), None, 4_000_000)
            .with_tcl_port(address.port());
        backend.try_connect_tcl().unwrap();
        let bad = backend.read_rtt_block(0x20000004, 999, 999, 128).unwrap_err();
        assert!(bad.to_string().contains("Invalid RTT block data"));
        let empty = backend.read_rtt_snapshot(0x2000000c, 0x20001000, 8192, 0, 512, None).unwrap().unwrap();
        assert!(empty.data.is_empty());
        let burst = backend.read_rtt_snapshot(0x2000000c, 0x20001000, 8192, 7168, 128, None).unwrap().unwrap();
        assert_eq!(burst.data.len(), 1024);
        worker.join().unwrap();
    }

    #[test]
    fn shared_rtt_reopens_a_fresh_socket_and_keeps_the_quirk_owner() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            {
                let (stream, _) = listener.accept().unwrap();
                let mut request = Vec::new();
                let mut reader = BufReader::new(stream);
                reader.get_ref().set_read_timeout(Some(Duration::from_secs(2))).unwrap();
                reader.read_until(super::FRAME, &mut request).unwrap();
                assert_eq!(request, b"read_memory 0x20000000 32 1\x1a");
            }
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            for (command, reply) in [
                ("version\x1a", "Open On-Chip Debugger 0.12.0\x1a"),
                ("debug_level -3\x1a", "\x1a"),
                ("cmsis-dap quirk enable\x1a", "\x1a"),
                ("read_memory 0x20000000 32 1\x1a", "0x04030201\x1a"),
                ("cmsis-dap quirk disable\x1a", "\x1a"),
            ] {
                let mut request = Vec::new();
                reader.read_until(super::FRAME, &mut request).unwrap();
                assert_eq!(request, command.as_bytes());
                stream.write_all(reply.as_bytes()).unwrap();
            }
        });
        // Even without attach_only, a session reusing an external OpenOCD (child=None) is shared.
        let mut backend = super::OpenOcdBackend::new("unused".into(), String::new(), None, 4_000_000)
            .with_tcl_port(address.port());
        backend.try_connect_tcl().unwrap();
        backend.rtt_quirk_original = Some(false);
        backend.rtt_quirk_checked = true;
        assert!(backend.read_rtt_block(0x20000000, 4, 4, 128).unwrap_err().is_fatal());
        assert!(backend.reopen_shared_rtt_transport());
        backend.configure_buffered_scope(true).unwrap();
        assert_eq!(backend.read_rtt_block(0x20000000, 4, 4, 128).unwrap(), [1, 2, 3, 4]);
        backend.disconnect();
        worker.join().unwrap();
    }

    #[test]
    fn aligned_read_preserves_the_original_transport_failure() {
        let (mut backend, worker) = failing_tcl_backend(true);
        let error = backend.read_bytes(0x20000000, 256).unwrap_err();
        assert!(error.is_fatal());
        assert!(error.to_string().contains("command=read_memory 0x20000000 32 64"));
        assert!(!backend.is_connected());
        worker.join().unwrap();
    }

    #[test]
    fn shared_disconnect_sends_neither_exit_nor_shutdown() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            use std::io::Read;
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            let mut commands = Vec::new();
            stream.read_to_end(&mut commands).unwrap();
            assert!(commands.is_empty());
        });
        let mut backend = super::OpenOcdBackend::new("unused".into(), "".into(), None, 4_000_000);
        backend.stream = Some(BufReader::new(TcpStream::connect(address).unwrap()));
        backend.disconnect();
        assert!(!backend.is_connected());
        worker.join().unwrap();
    }

    #[test]
    fn rtt_quirk_is_temporary_idempotent_and_preserves_other_adapter_settings() {
        for initial in ["disabled", "enabled", "unsupported"] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let address = listener.local_addr().unwrap();
            let worker = std::thread::spawn(move || {
                let (mut stream, _) = listener.accept().unwrap();
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut commands = Vec::new();
                loop {
                    let mut request = Vec::new();
                    if reader.read_until(super::FRAME, &mut request).unwrap_or(0) == 0 { break; }
                    request.pop();
                    let command = String::from_utf8(request).unwrap();
                    let response = if command.contains("catch {cmsis-dap quirk}") { initial } else { "" };
                    stream.write_all(format!("{response}\x1a").as_bytes()).unwrap();
                    commands.push(command);
                }
                commands
            });
            let mut backend = super::OpenOcdBackend::new("unused".into(), "".into(), None, 4_000_000);
            backend.stream = Some(BufReader::new(TcpStream::connect(address).unwrap()));
            backend.configure_buffered_scope(true).unwrap();
            backend.configure_buffered_scope(true).unwrap();
            backend.configure_buffered_scope(false).unwrap();
            backend.disconnect();
            let commands = worker.join().unwrap();
            assert_eq!(commands.iter().filter(|s| s.contains("catch")).count(), 1);
            if initial == "disabled" {
                assert_eq!(commands.len(), 3);
                assert_eq!(&commands[1..], &["cmsis-dap quirk enable", "cmsis-dap quirk disable"]);
            } else {
                assert_eq!(commands.len(), 1, "originally enabled or other adapter must stay unchanged");
            }
        }
    }

    #[test]
    fn parse_hex_tokens() {
        assert_eq!(parse_number_tokens("0x12 0x34 0xff"), vec![0x12, 0x34, 0xff]);
    }

    #[test]
    fn parse_dec_and_braces() {
        assert_eq!(parse_number_tokens("{18 52 255}"), vec![18, 52, 255]);
    }

    /// 32 位调试寄存器读取：字节解析器会把 0x410fc241 丢掉，必须用 u32 解析
    #[test]
    fn parse_u32_word() {
        assert_eq!(parse_u32_tokens("0x410fc241"), vec![0x410f_c241]);
        assert_eq!(parse_u32_tokens("{0x01000000}"), vec![0x0100_0000]);
        assert_eq!(parse_u32_tokens("0xdeadbeef 0x12345678"), vec![0xdead_beef, 0x1234_5678]);
        assert!(parse_u32_tokens("read_memory: failed").is_empty());
    }

    #[test]
    fn attach_only_does_not_spawn_openocd() {
        use crate::DebugBackend;
        let mut backend = super::OpenOcdBackend::new(
            "nonexistent_openocd_binary_for_test".into(),
            "".into(),
            None,
            4_000_000,
        )
        .with_attach_only(true)
        .with_tcl_port(65534);

        let res = backend.connect();
        assert!(res.is_err());
        let err_str = res.unwrap_err().to_string();
        assert!(err_str.contains("attach-only 模式严禁拉起 OpenOCD 子进程"));
        assert!(backend.child.is_none());
    }

    #[test]
    fn tcl_stream_handles_multi_block_and_subword_watch_cleanly() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let worker = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
            // 启动前发送一段陈旧数据，验证 scope_stream_start 会完整排空
            stream.write_all(b"stale leftover bytes\x1a").unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let expected = [
                ("read_memory 0x20000000 32 1\x1a", "0x11223344\x1a"),
                ("read_memory 0x20000100 32 1\x1a", "0x55667788\x1a"),
                ("read_memory 0x20000201 8 2\x1a", "0xaa 0xbb\x1a"),
                ("read_memory 0x20000000 32 1\x1a", "0xdeadbeef\x1a"),
            ];
            for (req, rep) in expected {
                let mut cmd = Vec::new();
                reader.read_until(super::FRAME, &mut cmd).unwrap();
                assert_eq!(String::from_utf8(cmd).unwrap(), req);
                stream.write_all(rep.as_bytes()).unwrap();
            }
        });

        let mut backend = super::OpenOcdBackend::new("unused".into(), "".into(), None, 4_000_000);
        let stream = TcpStream::connect(address).unwrap();
        stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        backend.stream = Some(BufReader::new(stream));
        // 等陈旧字节到达内核缓冲
        std::thread::sleep(Duration::from_millis(20));

        let plan = crate::ScopeStreamPlan {
            blocks: vec![(0x2000_0000, 4), (0x2000_0100, 4)],
            watch_blocks: vec![(0x2000_0201, 2)],
            watch_every: 10,
            interval: Duration::from_millis(50),
        };
        backend.scope_stream_start(&plan).unwrap();
        assert!(backend.scope_stream_active());

        let mut got_frame = Vec::new();
        let mut got_watch = Vec::new();
        for _ in 0..20 {
            let pump = backend.scope_stream_pump(Duration::from_millis(10)).unwrap();
            if let Some((_, f)) = pump.frames.into_iter().next() {
                got_frame = f;
            }
            if let Some((_, w)) = pump.watch.into_iter().next() {
                got_watch = w;
            }
            if !got_frame.is_empty() && !got_watch.is_empty() {
                break;
            }
        }
        assert_eq!(
            got_frame,
            vec![0x44, 0x33, 0x22, 0x11, 0x88, 0x77, 0x66, 0x55]
        );
        assert_eq!(got_watch, vec![0xaa, 0xbb]);

        backend.scope_stream_stop();
        assert!(!backend.scope_stream_active());
        assert!(backend.is_connected(), "clean stop must preserve TCP connection");
        assert_eq!(backend.read_u32(0x2000_0000).unwrap(), 0xdead_beef);
        backend.stream = None;
        worker.join().unwrap();
    }
}
