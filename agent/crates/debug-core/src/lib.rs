//! 统一调试后端抽象：probe-rs（进程内）与 OpenOCD（Tcl RPC）共用同一 trait。
//!
//! 设计对照原 Python 版 `core/backend.py`：
//! - `read_bytes` / `write_bytes`：监视与示波器的高频内存访问入口
//! - 断点地址一律清除 Thumb 位（`addr & !1`）
//! - 读失败区分「瞬时传输错误」（返回 Err 但连接保留）与「连接丢失」

use std::time::{Duration, Instant};

/// 示波突发帧：[(自突发开始的耗时, 块数据列表)]
pub type BurstFrames = Vec<(Duration, Vec<Vec<u8>>)>;

/// 监视插帧数据：帧序 → 各监视块字节（块序与 watch_blocks 一致）
pub type WatchFrames = Vec<Vec<Vec<u8>>>;

pub mod cmsisdap_pipeline;
pub mod flash;
pub mod openocd;
pub mod openocd_guardian;
pub mod probe;
pub mod probers_backend;
pub mod sim;
pub mod timing;
pub mod types;

pub use types::*;

/// 调试后端统一接口。实现者：`ProbeRsBackend`、`OpenOcdBackend`（后续阶段加入）。
/// 流式采样计划（probe-rs 流水线路由专用；其他后端走同步突发）。
#[derive(Debug, Clone)]
pub struct ScopeStreamPlan {
    /// 示波读块（合并后，4 对齐）
    pub blocks: Vec<(u64, usize)>,
    /// 监视读块（未合并，逐目标）
    pub watch_blocks: Vec<(u64, usize)>,
    /// 每 watch_every 拍插一次监视读
    pub watch_every: u64,
    /// 节拍间隔（1/scope_freq）
    pub interval: Duration,
}

/// 一次泵取的产出：拼接数据按 blocks/watch_blocks 顺序切分提取。
#[derive(Debug, Default)]
pub struct ScopeStreamPump {
    /// (帧时间戳偏移, 各块拼接数据)
    pub frames: Vec<(Duration, Vec<u8>)>,
    /// (偏移, 监视块拼接数据)
    pub watch: Vec<(Duration, Vec<u8>)>,
    pub submitted: u64,
    pub backpressure: u64,
    pub skipped: u64,
    pub degraded: u64,
}

pub struct RttReadSnapshot {
    pub wr_off: u32,
    pub rd_off: u32,
    pub acknowledged: bool,
    pub data: Vec<u8>,
}

pub trait DebugBackend: Send {
    fn connect(&mut self) -> Result<(), BackendError>;
    fn disconnect(&mut self);
    fn is_connected(&self) -> bool;

    /// 弃养标记（attach-only 共存模式被新会话接替的旧引擎）：disconnect
    /// 只释放自身连接，**不得恢复共享服务器的全局状态**（如 cmsis-dap
    /// quirk——新会话正依赖它，恢复会让新会话的缓冲采样静默失效）。
    fn set_abandoned(&mut self) {}

    /// 是否复用外部调试器的连接；共享会话的暂停状态由外部调试器管理。
    fn is_shared(&self) -> bool {
        false
    }

    fn read_bytes(&mut self, addr: u64, len: usize) -> Result<Vec<u8>, BackendError>;
    fn write_bytes(&mut self, addr: u64, data: &[u8]) -> Result<(), BackendError>;

    /// Optionally read the cursor pair and a contiguous data prefix together.
    /// When requested, advance the matching RdOff after the caller has already
    /// received the previous block, then prefetch the next contiguous prefix.
    fn read_rtt_snapshot(
        &mut self,
        _offsets: u64,
        _buffer: u64,
        _capacity: u32,
        _expected_rd: u32,
        _read_limit: usize,
        _ack: Option<u32>,
    ) -> Result<Option<RttReadSnapshot>, BackendError> {
        Ok(None)
    }

    fn can_pipeline_rtt_ack(&self) -> bool {
        false
    }

    /// Read a non-empty contiguous prefix of RTT ring data. Each hardware
    /// read stays within read_limit. `backlog` is the total unread bytes in
    /// the ring (including across wrap) so burst grouping activates near the
    /// end of the buffer too. The caller publishes RdOff after delivery.
    fn read_rtt_block(
        &mut self,
        addr: u64,
        available: usize,
        _backlog: usize,
        read_limit: usize,
    ) -> Result<Vec<u8>, BackendError> {
        let len = available.min(read_limit);
        let data = self.read_bytes(addr, len)?;
        if data.len() != len {
            return Err(BackendError::Transfer(format!(
                "RTT short read @{addr:#x}: expected {len}, got {}",
                data.len()
            )));
        }
        Ok(data)
    }

    /// Reopen the command socket of an existing shared debug session.
    fn reopen_shared_rtt_transport(&mut self) -> bool {
        false
    }

    /// Width-specific MMIO. Hardware backends must not retry at a different width.
    fn read_mmio(&mut self, addr: u64, width: usize, count: usize) -> Result<Vec<u8>, BackendError> {
        self.read_bytes(addr, width * count)
    }

    fn write_mmio(&mut self, addr: u64, width: usize, value: u64) -> Result<(), BackendError> {
        self.write_bytes(addr, &value.to_le_bytes()[..width])
    }

    /// 读取一个 32 位调试寄存器（DEMCR / DWT_* / DFSR / CFSR / HFSR / BFAR）。
    ///
    /// **必须**走 32 位访问：ARMv7-M 的 CoreSight 调试寄存器只接受字访问，
    /// 字节访问会被静默忽略（真机实测 G431：经 `write_8` 写 DWT_COMP0
    /// 0xDEADBEEF 只落地最高字节，读回 0xDE000000；改 32 位后读回正确）。
    /// 默认实现基于 `read_bytes`，后端应覆盖为真正的字访问。
    fn read_u32(&mut self, addr: u64) -> Result<u32, BackendError> {
        let b = self.read_bytes(addr, 4)?;
        if b.len() != 4 {
            return Err(BackendError::Transfer(format!(
                "读取 0x{addr:08x} 期望 4 字节，得到 {}",
                b.len()
            )));
        }
        Ok(u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
    }

    /// 写入一个 32 位调试寄存器（理由同 `read_u32`）。
    fn write_u32(&mut self, addr: u64, value: u32) -> Result<(), BackendError> {
        self.write_bytes(addr, &value.to_le_bytes())
    }

    fn halt(&mut self) -> Result<(), BackendError>;
    fn resume(&mut self) -> Result<(), BackendError>;
    fn step(&mut self) -> Result<(), BackendError>;
    fn reset(&mut self) -> Result<(), BackendError>;
    /// 复位并停在复位向量：供"重下断点 → 恢复运行"的安全复位流程。
    /// 直接 reset(run) 后立即写 FPB 会与复位完成竞态，断点会被打丢。
    fn reset_and_halt(&mut self) -> Result<(), BackendError>;
    fn is_halted(&mut self) -> Result<bool, BackendError>;

    fn set_breakpoint(&mut self, addr: u64) -> Result<(), BackendError>;
    fn clear_breakpoint(&mut self, addr: u64) -> Result<(), BackendError>;

    /// 硬件断点配额（已用, 总数）。未知（如 OpenOCD 无法可靠查询）返回 None。
    fn hw_breakpoint_quota(&mut self) -> Option<(usize, usize)> {
        None
    }

    fn read_core_register(&mut self, name: &str) -> Result<u64, BackendError>;

    /// 示波采样是否走流水线路由（probe-rs + CMSIS-DAP v2）：engine 据此在
    /// 突发即将执行的本迭代跳过独立监视采样（probe-rs 读与流水线首帧命令
    /// 紧邻会让 AP FAULT，真机实证）。非流水线路由（sim/openocd）恒 false。
    fn uses_sampling_pipeline(&self) -> bool {
        false
    }

    /// 启动连续流式采样（常驻发送线程按固定网格持续提交真实读取）。
    /// 配置变更由调用方先 `scope_stream_stop` 再重新 start。
    fn scope_stream_start(&mut self, _plan: &ScopeStreamPlan) -> Result<(), BackendError> {
        Err(BackendError::Transfer("本后端不支持流式采样".into()))
    }

    /// 泵式消费就绪帧（最多等 max_wait；引擎每循环调用，单次 ≤2ms）。
    fn scope_stream_pump(&mut self, _max_wait: Duration) -> Result<ScopeStreamPump, BackendError> {
        Err(BackendError::Transfer("本后端不支持流式采样".into()))
    }

    /// 停止流式采样并释放端点（probe-rs 需要总线时由引擎/咽喉点调用；幂等）。
    fn scope_stream_stop(&mut self) {}

    /// Configure transport compatibility while target-buffered RTT sampling is
    /// active. Backends must restore any temporary server setting on stop.
    fn configure_buffered_scope(&mut self, _active: bool) -> Result<(), BackendError> {
        Ok(())
    }

    /// 流式采样是否在跑。
    fn scope_stream_active(&self) -> bool {
        false
    }

    /// 是否真正实现了监视读插帧（engine 据此决定跳过独立监视采样）。
    /// 默认 false：默认 scope_burst_watch 只是委托 scope_burst 并丢弃监视数据，
    /// 不加探测会让 sim 等后端在插帧激活期监视数据断流。
    fn supports_watch_interleave(&self) -> bool {
        false
    }

    /// 示波突发 + 监视读插帧：在帧间节拍窗内按 watch_every 帧间隔插入监视块读
    /// （监视节拍要求低、时间容差大，塞进示波帧间空闲窗避免独立占用总线造成空档）。
    /// 返回 (示波帧, 监视帧数据[帧序 → 各监视块字节])。默认不插帧（Sim 等回退）。
    fn scope_burst_watch(
        &mut self,
        blocks: &[(u64, usize)],
        _watch_blocks: &[(u64, usize)],
        _watch_every: usize,
        count: usize,
        interval: Duration,
    ) -> Result<(BurstFrames, WatchFrames), BackendError> {
        let frames = self.scope_burst(blocks, count, interval)?;
        Ok((frames, Vec::new()))
    }

    /// 示波突发采样：以 interval 为节拍连读 count 帧（节拍由实现内部精确
    /// 控制，probe-rs 覆盖后单帧的 Core 重建开销被摊薄）。返回每帧相对突发
    /// 起始时刻的偏移与数据（块顺序与 blocks 一致）。
    /// 默认实现：同步逐块读 + 节拍等待（Sim/无专门优化的后端可用）。
    /// 读失败（TransferError）会中断整批并返回 Err，由引擎限流上报。
    fn scope_burst(
        &mut self,
        blocks: &[(u64, usize)],
        count: usize,
        interval: Duration,
    ) -> Result<BurstFrames, BackendError> {
        let start = Instant::now();
        let mut out = Vec::with_capacity(count);
        for i in 0..count {
            let due = start + interval * (i as u32 + 1);
            let mut frame = Vec::with_capacity(blocks.len());
            for (addr, len) in blocks {
                frame.push(self.read_bytes(*addr, *len)?);
            }
            out.push((start.elapsed(), frame));
            let now = Instant::now();
            if now < due {
                std::thread::sleep(due - now);
            }
        }
        Ok(out)
    }
}

#[derive(Debug, thiserror::Error)]
pub enum BackendError {
    /// 瞬时错误：本次操作失败但会话仍可用（对应 pyocd TransferError 分支）。
    #[error("transfer error: {0}")]
    Transfer(String),
    /// 连接已丢失，需要重建会话。
    #[error("connection lost: {0}")]
    ConnectionLost(String),
    #[error("not connected")]
    NotConnected,
    #[error("unsupported operation: {0}")]
    Unsupported(String),
    #[error("{0}")]
    Other(String),
}

impl BackendError {
    pub fn is_fatal(&self) -> bool {
        matches!(self, BackendError::ConnectionLost(_) | BackendError::NotConnected)
    }
}

/// 永不阻塞的进程级 stderr 日志：stderr 是插件侧的管道，消费方停摆时
/// 同步写会永久阻塞调用线程（会话读循环、引擎线程都因此被楔死过）——
/// 有界队列 + 后台排水线程，写满即丢弃，绝不反压调用方。
pub fn log_line(message: impl AsRef<str>) {
    static CHANNEL: std::sync::OnceLock<std::sync::mpsc::SyncSender<String>> = std::sync::OnceLock::new();
    let sender = CHANNEL.get_or_init(|| {
        let (tx, rx) = std::sync::mpsc::sync_channel::<String>(256);
        std::thread::Builder::new()
            .name("syslog-drain".into())
            .spawn(move || {
                for line in rx {
                    let _ = std::io::Write::write_all(&mut std::io::stderr(), line.as_bytes());
                }
            })
            .ok();
        tx
    });
    let mut line = message.as_ref().to_string();
    line.push('\n');
    let _ = sender.try_send(line);
}

#[cfg(test)]
mod log_line_tests {
    /// 回归：stderr 管道塞满时 log_line 必须丢弃而不是阻塞调用线程——
    /// 曾因此楔死会话读循环与引擎线程（调试界面"概率卡死"的根因）。
    #[test]
    fn log_line_never_blocks_or_panics() {
        let t0 = std::time::Instant::now();
        for i in 0..50_000 {
            super::log_line(format!("spam {i} 楔死回归测试"));
        }
        assert!(
            t0.elapsed() < std::time::Duration::from_secs(5),
            "log_line must drop on full queue instead of blocking"
        );
    }
}
