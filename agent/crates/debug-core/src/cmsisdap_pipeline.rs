//! CMSIS-DAP v2 bulk 采样流水线：解耦「节拍提交」与「完成消费」的第二句柄通道。
//!
//! 背景（2026-10-02 完成事件/队列实测报告）：WinUSB 完成事件早已置位，用户态
//! 回调/等待线程可迟到数十 ms——同步 `core.read_32` 在此期间既不能提交下一笔
//! 真实读取，也不消费已完成的回复。本模块用独立句柄实现：
//! - **预提交 IN 缓冲池**：设备回复到达即被 DMA 入池内缓冲，不等用户线程；
//! - **有界在途额度（credits + OUT pending 双上限）**：上一笔回复未消费时，
//!   只要额度未尽仍可提交下一帧真实读取（人工暂停接收 6.6ms 实测深度 8
//!   期间继续提交 6-7 次真实 RAM 读取，深度 1 为 0 次）；
//! - **独立节拍发送线程**：按固定网格提交自包含 `DAP_Transfer`（每帧重设
//!   SELECT/CSW/TAR + DRW 读），与接收线程互不阻塞；
//! - **FIFO 回复对应校验**：请求/回复按提交顺序 1:1 配对，count/ACK/长度
//!   逐帧校验，任何不一致整帧记缺样，不产假有效值。
//!
//! 与 probe-rs 共存的安全性（同一探针第二 WinUSB 句柄）：
//! - 时间上严格交替：流水线仅在 `run_burst` 内活动（engine 单线程串行化），
//!   返回前（含错误路径）IN/OUT 全部 cancel+排空，probe-rs 不会读到陈旧回复；
//! - AP 寄存器缓存一致性：CSW/TAR/DRW 均在 APBANKSEL=0（目标地址放 TAR），
//!   probe-rs 的 `current_select` 缓存对内存访问恒为 SelectV1(0)，本模块每帧
//!   写 SELECT=0 与之一致；CSW 值取 (orig & !0x37) | 0x12（与 probe-rs 的
//!   字访问配置等价），突发结束恢复 orig_csw，probe-rs 的 cached_csw 不失配；
//! - TAR 自动递增只在单帧内消费（帧内重设 TAR），无跨帧状态。

use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use nusb::transfer::{Buffer, Bulk, In, Out};
use nusb::Endpoint;

use crate::BackendError;

/// 诊断计数（scope_perf 暴露）。
pub static PIPELINE_SUBMITTED: AtomicU64 = AtomicU64::new(0);
pub static PIPELINE_BACKPRESSURE: AtomicU64 = AtomicU64::new(0);
/// 额度/OUT 在途耗尽被跳过的节拍数（节拍网格照常推进，该帧缺样）。
pub static PIPELINE_SKIPPED: AtomicU64 = AtomicU64::new(0);
/// 协议级失败帧数（count 不符 / ACK 非 OK / 短包 → 整帧缺样）。
pub static PIPELINE_DEGRADED: AtomicU64 = AtomicU64::new(0);
/// OUT 完成回收次数（背压观测：完成消费慢时该值滞后于提交数）。
pub static PIPELINE_OUT_RECYCLED: AtomicU64 = AtomicU64::new(0);

/// 单帧规格：一帧 = 多条 **≤3 项**的自包含 DAP_Transfer 命令。
/// 真机实证（2026-10-02）：probe-rs 会话状态下，Flash Pro 固件对 ≥4 项的
/// DAP_Transfer 从第 4 项起稳定返回 FAULT（probe-rs 自身的批次从不 >2 项
/// ——读即冲刷）。分块后块内 TAR 自增跨越命令仍成立（CSW AddrInc=single）。
#[derive(Clone, Debug)]
pub struct FrameSpec {
    /// 按序提交的命令请求：每条 [0x05, dap_index=0, transfer_count, ops...]。
    /// 当前为单命令（整帧一条 DAP_Transfer）；字段保留以支持未来分块。
    pub requests: Vec<Vec<u8>>,
    /// 每条命令的操作数（响应 count 应等于对应值）。
    pub chunk_ops: Vec<usize>,
    /// 每条命令的读分布：(块序号, 本命令该块读字数)。
    pub chunk_reads: Vec<Vec<(usize, usize)>>,
    /// 各读块总字数（全部命令的读数据按序拼接后按此切分）。
    pub block_words: Vec<usize>,
}

/// 流式采样计划（start_stream 时下发；配置变更重启流）。
#[derive(Clone)]
pub struct StreamPlan {
    /// 示波帧（单命令整帧，无每帧前缀——流启动时做一次恢复/状态前缀）。
    pub frame: FrameSpec,
    /// 监视插帧：每 watch_every 拍读一次监视帧。
    pub watch_every: u64,
    pub watch_frame: Option<FrameSpec>,
    /// 节拍间隔。
    pub interval: Duration,
}

/// 一次泵取的产出（时间戳 = 节拍提交时刻，相对流起点）。
#[derive(Default)]
pub struct PumpedFrames {
    /// (偏移, 各块拼接数据)——引擎按块切分后提取目标值。
    pub frames: Vec<(Duration, Vec<u8>)>,
    /// 监视帧（同样拼接数据，按 watch 块切分）。
    pub watch: Vec<(Duration, Vec<u8>)>,
    pub submitted: u64,
    pub backpressure: u64,
    pub skipped: u64,
    pub degraded: u64,
}

/// 提交顺序队列元素（接收泵按 FIFO 弹出配对回复；单命令帧 = 一个 Order）。
struct Order {
    is_watch: bool,
    /// 帧时间戳 = 节拍提交时刻（相对流起点）
    offset: Duration,
    ops: usize,
    words: usize,
}

/// 常驻发送线程的共享状态。
struct StreamState {
    sender: std::thread::JoinHandle<(Endpoint<Bulk, Out>, Result<(), String>)>,
    stop: Arc<std::sync::atomic::AtomicBool>,
    orders: Arc<Mutex<VecDeque<Order>>>,
    credits: Arc<AtomicUsize>,
    stats: Arc<StreamCounters>,
    /// 连续降级帧计数：达到阈值说明 DP sticky 错误已锁死，重启流重跑 ABORT 前缀
    consec_degraded: u32,
}

#[derive(Default)]
struct StreamCounters {
    submitted: AtomicU64,
    backpressure: AtomicU64,
    skipped: AtomicU64,
    out_recycled: AtomicU64,
}

/// CMSIS-DAP v2 采样流水线（共享 probe-rs 的 V2 接口；engine 单线程调用）。
pub struct CmsisDapPipeline {
    /// probe-rs 持有的 V2 接口句柄（v2_registry 共享）
    interface: nusb::Interface,
    in_ep_addr: u8,
    out_ep_addr: u8,
    /// **跨突发持久持有的端点句柄**：突发间不 cancel/重挂（每突发的
    /// WinUSB abort+重挂实测引入 ~10ms 级管道恢复停顿）。probe-rs 需要
    /// 总线时经 `release_endpoints()` 释放（core() 咽喉点调用），突发前
    /// `acquire_endpoints()` 重开并重挂 IN 缓冲池
    in_ep: Option<Endpoint<Bulk, In>>,
    out_ep: Option<Endpoint<Bulk, Out>>,
    /// IN 缓冲池是否已预挂
    armed: bool,
    /// 常驻流式采样状态（None = 未在流式采样）
    stream: Option<StreamState>,
    packet_count: usize,
    packet_size: usize,
    /// 在途上限（credits 与 OUT pending 双重约束）。
    depth: usize,
    read_buf_size: usize,
    /// 帧内使用的 CSW（字读 + 单递增），由探针原始 CSW 推导。
    pub(crate) csw: u32,
    /// 探针原始 CSW（突发结束恢复，保持 probe-rs cached_csw 一致）。
    orig_csw: u32,
    /// 目标核心所在 MEM-AP 的 APSEL 高 8 位（从 probe-rs 已有 DP SELECT 提取，兼容多 AP 芯片）。
    ap_sel_bits: u32,
}

impl CmsisDapPipeline {
    /// 打开第二句柄并完成 DAP 会话初始化（probe-rs 已 attach、总线空闲时调用）。
    /// 不做 SWD 链路复位——probe-rs 已 attach，两个句柄共享同一条链路。
    /// 任何一步失败都返回 Err，调用方回退同步路径并置 None。
    /// 从 v2_registry 取 probe-rs 已打开的 V2 接口句柄并做 AP 状态探测。
    /// 共享同一 DAP 会话（probe-rs 已 attach）：不做 DAP_Connect/时钟/传输
    /// 配置——那些是 probe-rs 的会话状态。仅读当前 DP SELECT/CSW 用于
    /// 一致性保护（用毕恢复，见模块注释）。
    pub fn attach(serial: &str) -> Result<Self, String> {
        let ep = probe_rs::probe::cmsisdap::v2_registry::get(serial)
            .ok_or_else(|| format!("探针 {serial} 未登记 CMSIS-DAP v2 接口"))?;
        let mut pipeline = Self {
            interface: ep.interface,
            in_ep_addr: ep.in_ep,
            out_ep_addr: ep.out_ep,
            in_ep: None,
            out_ep: None,
            armed: false,
            stream: None,
            packet_count: 0,
            packet_size: 0,
            depth: 0,
            read_buf_size: 0,
            csw: 0,
            orig_csw: 0,
            ap_sel_bits: 0,
        };

        // **先于 DAP_Info 排空陈旧响应**：probe-rs 最后一条命令的回包可能仍挂在固件侧，
        // 必须在首次 DAP_Info 之前排空，避免首次交互读到陈旧回显（echo 5 vs 0）
        pipeline.acquire_endpoints()?;
        pipeline.drain_stale_responses();
        pipeline.armed = false;

        // 探针能力（DAP_Info 任意时刻可查）
        pipeline.packet_count = pipeline.info_value(0xFE)? as usize;
        pipeline.packet_size = pipeline.info_value(0xFF)? as usize;
        if !(1..=254).contains(&pipeline.packet_count)
            || !(64..=65535).contains(&pipeline.packet_size)
        {
            return Err(format!(
                "探针包参数异常: count={} size={}",
                pipeline.packet_count, pipeline.packet_size
            ));
        }
        let in_mps = pipeline
            .interface
            .descriptor()
            .and_then(|d| d.endpoints().find(|e| e.address() == pipeline.in_ep_addr))
            .map(|e| e.max_packet_size())
            .unwrap_or(512);
        // IN 缓冲按 max_packet_size 整数倍预提交：探针用短包结束传输，
        // 缓冲必须装得下整个 multi-packet 传输。
        pipeline.read_buf_size = pipeline.packet_size.div_ceil(in_mps) * in_mps;
        // 在途上限 = 探针 packet_count（本设备 16，协议允许的最大在途）：
        // 覆盖主机停顿期间的持续采样——53ms 的回调迟到在 1kHz 下需要 53 帧
        // 在途额度，8 的深度只够 8ms（A/B 教训，2026-10-02）
        pipeline.depth = pipeline.packet_count;

        // AP 状态探测与一致性保护：s0 = 当前 DP SELECT（== probe-rs 缓存），
        // 保留高 8 位 APSEL 兼容多 AP 芯片；orig_csw = 当前 AP CSW；用毕恢复。
        let s0 = pipeline.read_dp_select()?;
        pipeline.ap_sel_bits = s0 & 0xFF00_0000;
        let orig_csw = pipeline.read_orig_csw()?;
        pipeline.csw = (orig_csw & !0x37) | 0x12;
        pipeline.orig_csw = orig_csw;
        pipeline.write_dp_select(s0)?;
        crate::log_line(format!(
            "[pipeline] attach: s0={s0:#010x} apsel={} orig_csw={orig_csw:#010x} csw={:#010x} count={} size={}",
            pipeline.ap_sel_bits >> 24,
            pipeline.csw,
            pipeline.packet_count,
            pipeline.packet_size
        ));
        Ok(pipeline)
    }

    pub fn depth(&self) -> usize {
        self.depth
    }

    /// 端点 + IN 缓冲池获取（跨突发持久持有；已持有则幂等返回）。
    fn acquire_endpoints(&mut self) -> Result<(), String> {
        if self.in_ep.is_none() {
            self.in_ep = Some(
                self.interface
                    .endpoint::<Bulk, In>(self.in_ep_addr)
                    .map_err(|e| format!("IN 端点打开失败: {e}"))?,
            );
            self.armed = false;
        }
        if self.out_ep.is_none() {
            self.out_ep = Some(
                self.interface
                    .endpoint::<Bulk, Out>(self.out_ep_addr)
                    .map_err(|e| format!("OUT 端点打开失败: {e}"))?,
            );
        }
        if !self.armed {
            let (n, size) = (self.depth, self.read_buf_size);
            let in_ep = self.in_ep.as_mut().unwrap();
            for _ in 0..n {
                in_ep.submit(Buffer::new(size));
            }
            self.armed = true;
        }
        Ok(())
    }

    /// 失步自愈：提交试探缓冲短等，把 probe-rs 侧遗留的陈旧响应清掉。
    /// **空池绝不能直接 wait**（nusb 对空队列等待直接 panic），所以用
    /// "先提交再短等"的手法；探测 4 次全空即认定总线干净。
    fn drain_stale_responses(&mut self) {
        let size = if self.read_buf_size == 0 { 4096 } else { self.read_buf_size };
        self.with_endpoints(|in_ep, _out_ep| {
            for _ in 0..4 {
                in_ep.submit(Buffer::new(size));
                match in_ep.wait_next_complete(Duration::from_millis(2)) {
                    Some(c) => {
                        let _ = c.status;
                    }
                    None => break,
                }
            }
            in_ep.cancel_all();
            while in_ep.pending() > 0 {
                if in_ep.wait_next_complete(Duration::from_millis(100)).is_none() {
                    break;
                }
            }
        });
    }

    /// 释放端点（probe-rs 需要总线时调用；drop 触发 nusb cancel——
    /// 已预挂未消费的 IN 缓冲随之取消，总线回到 probe-rs 独占）。
    pub fn release_endpoints(&mut self) {
        self.in_ep = None;
        self.out_ep = None;
        self.armed = false;
    }

    fn with_endpoints<R>(
        &mut self,
        f: impl FnOnce(&mut Endpoint<Bulk, In>, &mut Endpoint<Bulk, Out>) -> R,
    ) -> R {
        let mut i = self.in_ep.take().expect("IN 端点在位");
        let mut o = self.out_ep.take().expect("OUT 端点在位");
        let r = f(&mut i, &mut o);
        self.in_ep = Some(i);
        self.out_ep = Some(o);
        r
    }

    /// DAP_Info 值读取。响应布局：[回显, len, data...]。
    fn info_value(&mut self, id: u8) -> Result<u32, String> {
        let r = self.exchange(&[0x00, id])?;
        if r.len() < 2 {
            return Err(format!("DAP_Info({id:#x}) 响应过短: {r:?}"));
        }
        let len = r[1] as usize;
        match len {
            1 => r.get(2).map(|v| u32::from(*v)).ok_or_else(|| format!("DAP_Info({id:#x}) 缺数据: {r:?}")),
            2 => {
                let lo = *r.get(2).ok_or_else(|| format!("DAP_Info({id:#x}) 缺数据: {r:?}"))?;
                let hi = *r.get(3).unwrap_or(&0);
                Ok(u32::from(u16::from_le_bytes([lo, hi])))
            }
            _ => Err(format!("DAP_Info({id:#x}) 未知长度 {len}: {r:?}")),
        }
    }

    /// DP SELECT 读（DP, RnW=1, A[3:2]=0b10 → 请求字节 0x0A）。
    fn read_dp_select(&mut self) -> Result<u32, String> {
        let r = self.transfer_raw(1, &[0x0A])?;
        if r.len() < 3 + 4 || r[1] != 1 || r[2] & 0x7 != 1 {
            return Err(format!("DP SELECT 读失败: {r:?}"));
        }
        Ok(u32::from_le_bytes(r[3..7].try_into().unwrap()))
    }

    fn write_dp_select(&mut self, value: u32) -> Result<(), String> {
        let mut ops = Vec::with_capacity(5);
        ops.push(0x08u8); // DP write A=0b10 → SELECT
        ops.extend_from_slice(&value.to_le_bytes());
        let r = self.transfer_raw(1, &ops)?;
        if r.len() < 3 || r[1] != 1 || r[2] & 0x7 != 1 {
            return Err(format!("DP SELECT 写失败: {r:?}"));
        }
        Ok(())
    }

    /// 原始 CSW 读：[DP SELECT w(ap_sel_bits), AP CSW r(0x03)]（CSW 在 APBANKSEL=0）。
    fn read_orig_csw(&mut self) -> Result<u32, String> {
        let mut ops = Vec::with_capacity(6);
        ops.push(0x08u8);
        ops.extend_from_slice(&self.ap_sel_bits.to_le_bytes());
        ops.push(0x03u8);
        let r = self.transfer_raw(2, &ops)?;
        if r.len() < 3 + 4 || r[1] != 2 || r[2] & 0x7 != 1 {
            return Err(format!("CSW 读失败: {r:?}"));
        }
        Ok(u32::from_le_bytes(r[3..7].try_into().unwrap()))
    }

    /// 裸 DAP_Transfer：ops 前自动加 [0x05, dap_index=0, transfer_count]。
    /// 注意：协议第 2 字节为**操作条数**（写占 5B、读占 1B），绝非 ops.len() 字节数。
    fn transfer_raw(&mut self, count: u8, ops: &[u8]) -> Result<Vec<u8>, String> {
        if count == 0 {
            return Err("DAP_Transfer 操作数不能为 0".into());
        }
        let mut req = Vec::with_capacity(3 + ops.len());
        req.extend_from_slice(&[0x05, 0x00, count]);
        req.extend_from_slice(ops);
        self.exchange(&req)
    }

    /// 同步交换一条命令（仅初始化/收尾使用；采样节拍路径不走这里）。
    /// 端点按次打开/释放：突发间隙让给 probe-rs 的瞬态 bulk IO。
    /// 两阶段提交：OUT 完成后再提交 IN——nusb 的 wait_next_complete 在
    /// pending==0 时直接 panic（谓词 take_completed_from_queue expect），
    /// 绝不能在空队列端点上等待。
    fn exchange(&mut self, request: &[u8]) -> Result<Vec<u8>, String> {
        self.acquire_endpoints()?;
        // OUT/IN 短暂 take 归还（armed 池在 acquire 时已预挂，消费后补挂）
        let mut r = {
            let mut in_ep = self.in_ep.take().ok_or("IN 端点不在位")?;
            let mut out_ep = self.out_ep.take().ok_or("OUT 端点不在位")?;
            let r = Self::exchange_on(&mut in_ep, &mut out_ep, request, self.read_buf_size);
            self.in_ep = Some(in_ep);
            self.out_ep = Some(out_ep);
            r
        };
        if r.as_ref().is_err_and(|e| e.contains("回显不符")) {
            // DAP 会话失步（probe-rs 侧遗留陈旧响应，真机实证 echo 3 vs 0）：
            // 重开端点 → 试探清陈旧 → 重新武装 → 重试一次
            self.release_endpoints();
            self.acquire_endpoints()?;
            self.drain_stale_responses();
            self.armed = false; // drain 的 cancel 清空了池
            self.acquire_endpoints()?;
            r = {
                let mut in_ep = self.in_ep.take().ok_or("IN 端点不在位")?;
                let mut out_ep = self.out_ep.take().ok_or("OUT 端点不在位")?;
                let r = Self::exchange_on(&mut in_ep, &mut out_ep, request, self.read_buf_size);
                self.in_ep = Some(in_ep);
                self.out_ep = Some(out_ep);
                r
            };
        }
        if r.is_err() {
            // 出错路径：池状态不确定 → 释放端点（drop 即 cancel），
            // 同步回退需要干净总线；下次突发重新获取
            self.release_endpoints();
        } else if self.armed {
            // armed 池消费了一个缓冲：补挂保持池深
            let in_ep = self.in_ep.as_mut().unwrap();
            if in_ep.pending() < self.depth {
                in_ep.submit(Buffer::new(self.read_buf_size));
            }
        }
        r
    }

    /// 两阶段交换：OUT 完成 → IN 响应。armed 池已预挂缓冲时响应落在池内
    /// 缓冲（消费后补挂保持池深）；未挂时单挂一帧（nusb 要求 IN 请求长度
    /// 为 max_packet_size 非零倍数，未探明 packet_size 前用 4096）。
    fn exchange_on(
        in_ep: &mut Endpoint<Bulk, In>,
        out_ep: &mut Endpoint<Bulk, Out>,
        request: &[u8],
        pool_buf_size: usize,
    ) -> Result<Vec<u8>, String> {
        // 1) OUT：提交命令并等待发送完成
        let mut out_buf = Buffer::new(request.len());
        out_buf.extend_from_slice(request);
        out_ep.submit(out_buf);
        let out_done = out_ep
            .wait_next_complete(Duration::from_secs(2))
            .ok_or("命令发送超时")?;
        out_done.status.map_err(|e| format!("USB 发送失败: {e}"))?;
        // 2) IN：等待响应。**等待前必须保证池非空**（nusb 对空队列等待直接
        // panic）；attach 首次交换时 depth 尚为 0、池未武装，这里兜底挂一个
        // （packet_size 未探明时用 4096，兼容常见 mps 64/512/1024）
        if in_ep.pending() == 0 {
            let sz = if pool_buf_size == 0 { 4096 } else { pool_buf_size };
            in_ep.submit(Buffer::new(sz));
        }
        let completion = match in_ep.wait_next_complete(Duration::from_secs(2)) {
            Some(c) => c,
            None => {
                // 超时：取消并 reap，防止迟到的响应污染 probe-rs 的会话
                in_ep.cancel_all();
                while in_ep.pending() > 0 {
                    if in_ep.wait_next_complete(Duration::from_millis(100)).is_none() {
                        break;
                    }
                }
                return Err("响应超时".into());
            }
        };
        if let Err(e) = completion.status {
            // 提交/接收失败：设备可能仍会回包，排空一次
            in_ep.cancel_all();
            while in_ep.pending() > 0 {
                if in_ep.wait_next_complete(Duration::from_millis(100)).is_none() {
                    break;
                }
            }
            return Err(format!("USB 接收失败: {e}"));
        }
        let bytes = &completion.buffer[..completion.actual_len];
        if bytes.first() != request.first() {
            return Err(format!(
                "命令回显不符: {:?} vs {:?}",
                bytes.first(),
                request.first()
            ));
        }
        Ok(bytes.to_vec())
    }

    /// 构建一帧自包含请求：每块 [SELECT w(0), CSW w, TAR w(addr), N× DRW 读]。
    /// 块必须 4 对齐（引擎 merge_blocks 已保证）；返回 None 表示帧超限。
    pub fn build_frame(&self, blocks: &[(u64, usize)]) -> Option<FrameSpec> {
        compose_frame(self.csw, self.packet_size, blocks)
    }

    /// build_frame 的前缀开关变体（配合每突发一次的 compose_prefix）。
    pub fn build_frame_ex(
        &self,
        blocks: &[(u64, usize)],
        include_prefix: bool,
    ) -> Option<FrameSpec> {
        compose_frame_ex(self.csw, self.packet_size, blocks, include_prefix)
    }

    /// 流式采样是否在跑。
    pub fn stream_active(&self) -> bool {
        self.stream.is_some()
    }

    /// 启动/重启连续流式采样：常驻发送线程按固定网格持续提交真实读取，
    /// 引擎经 `pump` 消费就绪帧。配置变更时由调用方先 `stop_stream`。
    /// 流启动时做一次 [ABORT,SELECT,CSW] 恢复前缀（此后每帧自带 TAR）。
    pub fn start_stream(&mut self, plan: StreamPlan) -> Result<(), BackendError> {
        if self.stream.is_some() {
            return Ok(()); // 已在跑（调用方负责配置变更时先 stop）
        }
        if plan.frame.requests.len() != 1
            || plan
                .watch_frame
                .as_ref()
                .is_some_and(|wf| wf.requests.len() != 1)
        {
            return Err(BackendError::Transfer("流式帧必须为单包请求".into()));
        }
        self.acquire_endpoints()
            .map_err(|e| BackendError::Transfer(format!("流水线端点获取失败: {e}")))?;
        // 恢复/状态前缀：清 sticky 错误 + 建立 SELECT(保留 APSEL)/CSW（此后帧内自带 TAR）
        let mut prefix_req = Vec::with_capacity(18);
        prefix_req.extend_from_slice(&[0x05, 0x00, 3]);
        prefix_req.extend_from_slice(&[0x00, 0x1e, 0, 0, 0]); // ABORT w
        prefix_req.push(0x08); // SELECT w(ap_sel_bits)
        prefix_req.extend_from_slice(&self.ap_sel_bits.to_le_bytes());
        prefix_req.push(0x01); // CSW w
        prefix_req.extend_from_slice(&self.csw.to_le_bytes());
        {
            let in_ep = self.in_ep.as_mut().unwrap();
            let out_ep = self.out_ep.as_mut().unwrap();
            if let Err(e) = Self::exchange_on(in_ep, out_ep, &prefix_req, self.read_buf_size) {
                self.release_endpoints();
                return Err(BackendError::Transfer(format!("流水线前缀失败: {e}")));
            }
            // 前缀 exchange_on 消耗了 1 个预挂 IN 缓冲：必须立即补齐至 depth，
            // 否则 depth==1 的探针 in_ep.pending()==0 直接在 pump() 死锁。
            while in_ep.pending() < self.depth {
                in_ep.submit(Buffer::new(self.read_buf_size));
            }
        }
        let start = Instant::now();
        let depth = self.depth;
        let credits = Arc::new(AtomicUsize::new(0));
        let orders: Arc<Mutex<VecDeque<Order>>> = Arc::new(Mutex::new(VecDeque::new()));
        let stats = Arc::new(StreamCounters::default());
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let out_ep = self.out_ep.take().ok_or_else(|| {
            BackendError::Transfer("流水线 OUT 端点不在位（并发启动？）".into())
        })?;

        let sender_credits = Arc::clone(&credits);
        let sender_orders = Arc::clone(&orders);
        let sender = std::thread::Builder::new()
            .name("scope-stream-sender".into())
            .spawn({
                let stats = Arc::clone(&stats);
                let stop = Arc::clone(&stop);
                let interval = plan.interval;
                let watch_every = plan.watch_every;
                move || -> (Endpoint<Bulk, Out>, Result<(), String>) {
                    let mut out_ep = out_ep;
                    // **多核调度**：发送线程 ABOVE_NORMAL——节拍精度是流式采样
                    // 的命门，而它只做 submit/spin（微秒级），不挤占其他线程
                    #[cfg(windows)]
                    unsafe {
                        use windows_sys::Win32::System::Threading::{
                            GetCurrentThread, SetThreadPriority, THREAD_PRIORITY_ABOVE_NORMAL,
                        };
                        SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_ABOVE_NORMAL);
                    }
                    let mut due = start;
                    let mut beat: u64 = 0;
                    loop {
                        if stop.load(Ordering::Acquire) {
                            break;
                        }
                        // 混合节拍：粗睡到临近 + 末段忙等（同同步路径）
                        let now = Instant::now();
                        if now < due {
                            let remain = due - now;
                            if remain > Duration::from_millis(2) {
                                std::thread::sleep(remain - Duration::from_micros(1500));
                            }
                            while Instant::now() < due {
                                std::hint::spin_loop();
                            }
                        }
                        // 回收已完成的 OUT（不阻塞）
                        while out_ep.pending() > 0 {
                            match out_ep.wait_next_complete(Duration::ZERO) {
                                Some(c) => {
                                    if let Err(e) = c.status {
                                        return (out_ep, Err(format!("OUT 传输失败: {e}")));
                                    }
                                    stats.out_recycled.fetch_add(1, Ordering::Relaxed);
                                    PIPELINE_OUT_RECYCLED.fetch_add(1, Ordering::Relaxed);
                                }
                                None => break,
                            }
                        }
                        let offset = Instant::now().duration_since(start);
                        let watch_due = watch_every > 0 && beat.is_multiple_of(watch_every);
                        let needed = if watch_due { 2 } else { 1 };
                        if out_ep.pending() + needed <= depth
                            && sender_credits.load(Ordering::Acquire) + needed <= depth
                        {
                            // **订单先入队再提交**（响应可能比 push 早到）
                            sender_orders.lock().unwrap().push_back(Order {
                                is_watch: false,
                                offset,
                                ops: plan.frame.chunk_ops[0],
                                words: plan.frame.block_words.iter().sum(),
                            });
                            submit_frame(&mut out_ep, &plan.frame.requests[0]);
                            sender_credits.fetch_add(1, Ordering::AcqRel);
                            stats.submitted.fetch_add(1, Ordering::Relaxed);
                            PIPELINE_SUBMITTED.fetch_add(1, Ordering::Relaxed);
                            if watch_due {
                                if let Some(wf) = &plan.watch_frame {
                                    sender_orders.lock().unwrap().push_back(Order {
                                        is_watch: true,
                                        offset,
                                        ops: wf.chunk_ops[0],
                                        words: wf.block_words.iter().sum(),
                                    });
                                    submit_frame(&mut out_ep, &wf.requests[0]);
                                    sender_credits.fetch_add(1, Ordering::AcqRel);
                                    stats.submitted.fetch_add(1, Ordering::Relaxed);
                                    PIPELINE_SUBMITTED.fetch_add(1, Ordering::Relaxed);
                                }
                            }
                        } else {
                            stats.backpressure.fetch_add(1, Ordering::Relaxed);
                            PIPELINE_BACKPRESSURE.fetch_add(1, Ordering::Relaxed);
                        }
                        beat += 1;
                        // 网格推进：迟到跳过失拍网格点（不追赶）
                        due += interval;
                        let now = Instant::now();
                        if now > due {
                            let late =
                                ((now - due).as_nanos() / interval.as_nanos().max(1) + 1) as u32;
                            due += interval * late;
                            if late > 1 {
                                let skipped = u64::from(late) - 1;
                                stats.skipped.fetch_add(skipped, Ordering::Relaxed);
                                PIPELINE_SKIPPED.fetch_add(skipped, Ordering::Relaxed);
                            }
                        }
                    }
                    // 排空 OUT（2s 上限）
                    let deadline = Instant::now() + Duration::from_secs(2);
                    while out_ep.pending() > 0 {
                        match out_ep.wait_next_complete(Duration::from_millis(100)) {
                            Some(c) => {
                                if let Err(e) = c.status {
                                    return (out_ep, Err(format!("OUT 传输失败: {e}")));
                                }
                                stats.out_recycled.fetch_add(1, Ordering::Relaxed);
                                PIPELINE_OUT_RECYCLED.fetch_add(1, Ordering::Relaxed);
                            }
                            None if Instant::now() > deadline => {
                                return (out_ep, Err("OUT 排空超时".into()));
                            }
                            None => continue,
                        }
                    }
                    (out_ep, Ok(()))
                }
            })
            .map_err(|e| {
                // spawn 失败时 in_ep 仍打开且武装中，必须立即释放防独占端点泄漏
                self.release_endpoints();
                BackendError::Transfer(format!("发送线程启动失败: {e}"))
            })?;
        self.stream = Some(StreamState {
            sender,
            stop,
            orders,
            credits,
            stats,
            consec_degraded: 0,
        });
        Ok(())
    }

    /// 泵式消费：吃掉所有就绪回复（最多等 max_wait），返回完成的帧与监视值。
    /// 引擎每循环调用（~1-2ms 一次），单次调用不阻塞采样流水。
    pub fn pump(&mut self, max_wait: Duration) -> Result<PumpedFrames, BackendError> {
        let mut out = PumpedFrames::default();
        let depth = self.depth;
        let read_buf_size = self.read_buf_size;
        let Some(st) = self.stream.as_mut() else {
            return Err(BackendError::Transfer("流式采样未启动".into()));
        };
        let deadline = Instant::now() + max_wait;
        let mut fatal: Option<String> = None;
        {
            let Some(in_ep) = self.in_ep.as_mut() else {
                return Err(BackendError::Transfer("流水线 IN 端点不在位".into()));
            };
            while in_ep.pending() < depth {
                in_ep.submit(Buffer::new(read_buf_size));
            }
            loop {
                if st.sender.is_finished()
                    && st
                        .orders
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .is_empty()
                {
                    fatal = Some("发送线程已提前退出".into());
                    break;
                }
                if in_ep.pending() == 0 {
                    break;
                }
                let now = Instant::now();
                if now >= deadline {
                    break;
                }
                let wait = deadline
                    .saturating_duration_since(now)
                    .min(Duration::from_millis(2))
                    .max(Duration::from_micros(200));
                let Some(completion) = in_ep.wait_next_complete(wait) else {
                    continue;
                };
                let order = match st
                    .orders
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .pop_front()
                {
                    Some(o) => o,
                    None => {
                        fatal = Some("回复多于请求（FIFO 失配）".into());
                        break;
                    }
                };
                st.credits.fetch_sub(1, Ordering::AcqRel);
                if let Err(e) = completion.status {
                    fatal = Some(format!("IN 传输失败: {e}"));
                    break;
                }
                let bytes = &completion.buffer[..completion.actual_len];
                match parse_transfer_response(bytes, order.ops, order.words) {
                    Ok(data) => {
                        st.consec_degraded = 0;
                        if order.is_watch {
                            out.watch.push((order.offset, data));
                        } else {
                            out.frames.push((order.offset, data));
                        }
                    }
                    Err(reason) => {
                        // 流内无每帧 ABORT 前缀：偶发单帧降级记缺样，连续 ≥3 帧
                        // 说明 DP sticky 错误已锁死，必须停流重跑 [ABORT,SELECT,CSW]
                        out.degraded += 1;
                        PIPELINE_DEGRADED.fetch_add(1, Ordering::Relaxed);
                        st.consec_degraded += 1;
                        let blank = Vec::new();
                        if order.is_watch {
                            out.watch.push((order.offset, blank));
                        } else {
                            out.frames.push((order.offset, Vec::new()));
                        }
                        if st.consec_degraded >= 3 {
                            fatal = Some(format!(
                                "连续 {} 帧 SWD 降级（{}），需要重启流水线清除 sticky 状态",
                                st.consec_degraded, reason
                            ));
                            break;
                        }
                    }
                }
                out.submitted = st.stats.submitted.load(Ordering::Relaxed);
                out.backpressure = st.stats.backpressure.load(Ordering::Relaxed);
                out.skipped = st.stats.skipped.load(Ordering::Relaxed);
                while in_ep.pending() < depth {
                    in_ep.submit(Buffer::new(read_buf_size));
                }
            }
        }
        if let Some(msg) = fatal {
            // 流式路径致命错误：停流 + 释放（调用方重启流或回退同步路径）
            self.stop_stream();
            return Err(BackendError::Transfer(format!("流水线接收失败: {msg}")));
        }
        Ok(out)
    }

    /// 停止流式采样：停发送线程 → 排空在途回复 → 取消空闲池 → 恢复 CSW → 释放端点
    /// （probe-rs 需要总线；幂等）。
    pub fn stop_stream(&mut self) {
        let Some(st) = self.stream.take() else { return };
        st.stop.store(true, Ordering::Release);
        let (out_ep, sender_result) = match st.sender.join() {
            Ok(pair) => pair,
            Err(_) => {
                // 发送线程 panic：端点随线程栈释放，总线状态不确定
                self.release_endpoints();
                crate::log_line("[pipeline] 发送线程 panic（端点已释放，流水线将禁用）");
                return;
            }
        };
        self.out_ep = Some(out_ep);
        if let Err(msg) = sender_result {
            crate::log_line(format!("[pipeline] 发送异常收尾: {msg}"));
        }
        // 先排空发送线程已提交到探针的在途回复，避免陈旧 0x05 回包滞留探针 IN FIFO
        // 导致后续 restore_csw() 或 probe-rs 发生请求/响应错位
        if self.in_ep.is_some() {
            let mut remaining = st
                .orders
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .len();
            let depth = self.depth;
            let read_buf_size = self.read_buf_size;
            if let Some(in_ep) = self.in_ep.as_mut() {
                let drain_deadline = Instant::now() + Duration::from_millis(500);
                while remaining > 0 && Instant::now() < drain_deadline {
                    while in_ep.pending() < remaining.min(depth) {
                        in_ep.submit(Buffer::new(read_buf_size));
                    }
                    if in_ep.pending() == 0 {
                        break;
                    }
                    let wait = drain_deadline
                        .saturating_duration_since(Instant::now())
                        .min(Duration::from_millis(50));
                    match in_ep.wait_next_complete(wait) {
                        Some(_) => remaining -= 1,
                        None => continue,
                    }
                }
            }
            self.with_endpoints(|i, o| {
                let _ = quiesce(i, o, 0);
            });
            // quiesce 已取消并清空全部 IN 缓冲，必须清除 armed 标志，
            // 否则后续 restore_csw() -> exchange() 会误以为池已武装导致 wait_next_complete panic
            self.armed = false;
            if remaining == 0 {
                if let Err(e) = self.restore_csw() {
                    let _ = e;
                }
            } else {
                crate::log_line(format!(
                    "[pipeline] stop_stream 排空超时，仍有 {remaining} 条在途回包未收回"
                ));
            }
        }
        self.release_endpoints();
    }

    fn restore_csw(&mut self) -> Result<(), String> {
        let mut ops = Vec::with_capacity(10);
        ops.push(0x08); // SELECT w(ap_sel_bits)
        ops.extend_from_slice(&self.ap_sel_bits.to_le_bytes());
        ops.push(0x01); // AP CSW w
        ops.extend_from_slice(&self.orig_csw.to_le_bytes());
        let r = self.transfer_raw(2, &ops)?;
        if r.len() < 3 || r[1] != 2 || r[2] & 0x7 != 1 {
            return Err(format!("恢复 CSW 失败: {r:?}"));
        }
        Ok(())
    }
}

impl Drop for CmsisDapPipeline {
    fn drop(&mut self) {
        self.stop_stream();
        self.release_endpoints();
    }
}

/// 提交一条 DAP_Transfer 请求（OUT）。
fn submit_frame(out_ep: &mut Endpoint<Bulk, Out>, request: &[u8]) {
    let mut buf = Buffer::new(request.len());
    buf.extend_from_slice(request);
    out_ep.submit(buf);
}

/// 组装自包含帧（自由函数便于单元测试）：每块 [SELECT w(0), CSW w, TAR w(addr),
/// N× DRW 读]；块须 4 对齐非空；ops ≤ 255 且响应 ≤ packet_size。
pub fn compose_frame(csw: u32, packet_size: usize, blocks: &[(u64, usize)]) -> Option<FrameSpec> {
    compose_frame_ex(csw, packet_size, blocks, true)
}

/// include_prefix=false 时省略每帧的 [ABORT,SELECT,CSW] 前缀（配合
/// `compose_prefix` 每突发一次——突发内无其他总线访问者，状态持续有效，
/// 省去每帧 1 条命令的开销）。
pub fn compose_frame_ex(
    csw: u32,
    packet_size: usize,
    blocks: &[(u64, usize)],
    include_prefix: bool,
) -> Option<FrameSpec> {
    // 单条 DAP_Transfer 的最大转移数（协议 1 字节 count 上限 255；流式按单包提交）。
    const MAX_ITEMS: usize = 255;
    // ARM ADIv5 MEM-AP TAR 自增仅保证 1 KB 页内不回绕，跨页必须重设 TAR。
    const TAR_PAGE: u64 = 0x400;

    #[derive(Clone, Copy)]
    enum Op {
        /// DP/AP 寄存器写：请求字节 + 4 数据字节
        Write(u8, u32),
        /// AP DRW 读（携带归属的原始块下标）
        ReadDsw(usize),
    }

    let mut ops: Vec<Op> = Vec::new();
    let mut block_words = Vec::with_capacity(blocks.len());
    for (block_idx, (addr, len)) in blocks.iter().enumerate() {
        if !addr.is_multiple_of(4) || !len.is_multiple_of(4) || *len == 0 {
            return None;
        }
        let end = addr.checked_add(*len as u64)?;
        if end > 0x1_0000_0000 {
            return None;
        }
        let words = len / 4;
        if include_prefix {
            // DP ABORT 写（清 sticky 错误）
            ops.push(Op::Write(0x00, 0x1e));
            // DP SELECT 写（值 0 = APSEL0 / APBANKSEL0 / DPBANKSEL0）
            ops.push(Op::Write(0x08, 0));
            // AP CSW 写（A=0b00 → 请求字节 0x01）
            ops.push(Op::Write(0x01, csw));
        }
        let mut cursor = *addr;
        while cursor < end {
            let page_end = ((cursor & !(TAR_PAGE - 1)) + TAR_PAGE).min(end);
            let sub_words = ((page_end - cursor) / 4) as usize;
            // AP TAR 写（A=0b01 → 请求字节 0x05）
            ops.push(Op::Write(0x05, cursor as u32));
            // AP DRW 读 × sub_words（A=0b11 → 请求字节 0x0F；页内 TAR 单递增成立）
            for _ in 0..sub_words {
                ops.push(Op::ReadDsw(block_idx));
            }
            cursor = page_end;
        }
        block_words.push(words);
    }
    let total_words: usize = block_words.iter().sum();
    if ops.is_empty()
        || ops.len() > MAX_ITEMS
        || total_words.checked_mul(4)?.checked_add(3)? > packet_size
    {
        return None;
    }

    let mut bytes: Vec<u8> = Vec::new();
    let mut cur_reads: Vec<(usize, usize)> = Vec::new();
    for op in &ops {
        match op {
            Op::Write(req, val) => {
                bytes.push(*req);
                bytes.extend_from_slice(&val.to_le_bytes());
            }
            Op::ReadDsw(block_idx) => {
                bytes.push(0x0F);
                match cur_reads.last_mut() {
                    Some((idx, words)) if *idx == *block_idx => *words += 1,
                    _ => cur_reads.push((*block_idx, 1)),
                }
            }
        }
    }
    let request = build_request(ops.len(), &bytes);
    if request.len() > packet_size {
        return None;
    }
    Some(FrameSpec {
        requests: vec![request],
        chunk_ops: vec![ops.len()],
        chunk_reads: vec![cur_reads],
        block_words,
    })
}

/// 每突发一次的恢复/状态前缀：[ABORT w(0x1e), SELECT w(0), CSW w]（3 项）。
pub fn compose_prefix(csw: u32) -> FrameSpec {
    let mut chunk = Vec::with_capacity(15);
    chunk.extend_from_slice(&[0x00, 0x1e, 0, 0, 0]);
    chunk.extend_from_slice(&[0x08, 0, 0, 0, 0]);
    chunk.push(0x01);
    chunk.extend_from_slice(&csw.to_le_bytes());
    FrameSpec {
        requests: vec![build_request(3, &chunk)],
        chunk_ops: vec![3],
        chunk_reads: vec![vec![]],
        block_words: vec![],
    }
}

/// 组装单条 DAP_Transfer 请求（项数由调用方结构化给出，避免扫字节歧义）。
fn build_request(n_items: usize, chunk: &[u8]) -> Vec<u8> {
    let mut request = Vec::with_capacity(3 + chunk.len());
    request.extend_from_slice(&[0x05, 0x00, n_items as u8]);
    request.extend_from_slice(chunk);
    request
}


/// 解析 DAP_Transfer 响应。v2 wire 布局（probe-rs send_command_inner 剥回显后
/// 同源）：[count, last_ack|flags, 连续读数据...]；wire 上前面还有 1 字节命令回显。
/// count = 实际执行的操作数；中途失败（WAIT 超限/FAULT/协议错误）时 count <
/// 请求数，仅末笔带真实 ACK。按 block_words 切分连续读数据，任何不符 → Err。
pub fn parse_transfer_response(
    bytes: &[u8],
    expected_ops: usize,
    expected_words: usize,
) -> Result<Vec<u8>, String> {
    if bytes.len() < 3 {
        return Err(format!("响应过短: {}B", bytes.len()));
    }
    if bytes[0] != 0x05 {
        return Err(format!("命令回显不符: {:#x}", bytes[0]));
    }
    let executed = bytes[1] as usize;
    let last = bytes[2];
    if last & 0x8 != 0 {
        return Err(format!("协议错误位: last={last:#x} executed={executed}"));
    }
    if last & 0x7 != 1 {
        return Err(format!("末笔 ACK 异常: {:#x} executed={executed}", last & 0x7));
    }
    if executed != expected_ops {
        return Err(format!("执行数不符: {executed} != {expected_ops}"));
    }
    if bytes.len() < 3 + 4 * expected_words {
        return Err(format!(
            "读数据不足: {} < {}",
            bytes.len() - 3,
            4 * expected_words
        ));
    }
    Ok(bytes[3..3 + 4 * expected_words].to_vec())
}

/// cancel + 排空全部 IN/OUT 在途（收尾与错误路径共用；保证 probe-rs 拿到干净总线）。
/// 返回是否完整排空（false = 超时，总线上可能残留——调用方应判连接级失败）。
fn quiesce(in_ep: &mut Endpoint<Bulk, In>, out_ep: &mut Endpoint<Bulk, Out>, _buf: usize) -> bool {
    let deadline = Instant::now() + Duration::from_secs(2);
    in_ep.cancel_all();
    out_ep.cancel_all();
    let mut ok = true;
    while in_ep.pending() > 0 {
        match in_ep.wait_next_complete(Duration::from_millis(100)) {
            Some(_) => continue,
            None if Instant::now() > deadline => {
                ok = false;
                break;
            }
            None => continue,
        }
    }
    while out_ep.pending() > 0 {
        match out_ep.wait_next_complete(Duration::from_millis(100)) {
            Some(_) => continue,
            None if Instant::now() > deadline => {
                ok = false;
                break;
            }
            None => continue,
        }
    }
    ok
}



#[cfg(test)]
mod tests {
    use super::*;

    const CSW: u32 = 0x2300_0052;

    #[test]
    fn compose_frame_layout_matches_dap_transfer_spec() {
        let spec = compose_frame(CSW, 512, &[(0x2000_0094, 12), (0x2000_0240, 4)]).unwrap();
        // 单命令整帧：12 项（每块 ABORT/SELECT/CSW/TAR 4 写 + w 读）
        assert_eq!(spec.chunk_ops, vec![12]);
        assert_eq!(spec.block_words, vec![3, 1]);
        assert_eq!(spec.chunk_reads, vec![vec![(0, 3), (1, 1)]]);
        let ops = &spec.requests[0][3..];
        assert_eq!(&spec.requests[0][..3], &[0x05, 0x00, 0x0C]);
        // 块 0：ABORT w(0x1e)
        assert_eq!(&ops[0..5], &[0x00, 0x1e, 0, 0, 0]);
        // 块 0：SELECT w(0)
        assert_eq!(&ops[5..10], &[0x08, 0, 0, 0, 0]);
        // 块 0：CSW w
        assert_eq!(ops[10], 0x01);
        assert_eq!(&ops[11..15], &CSW.to_le_bytes());
        // 块 0：TAR w(0x20000094)
        assert_eq!(ops[15], 0x05);
        assert_eq!(&ops[16..20], &0x2000_0094u32.to_le_bytes());
        // 块 0：DRW 读 ×3
        assert_eq!(&ops[20..23], &[0x0F, 0x0F, 0x0F]);
        // 块 1：ABORT/SELECT/CSW/TAR(0x20000240)/DRW
        assert_eq!(&ops[23..28], &[0x00, 0x1e, 0, 0, 0]);
        assert_eq!(&ops[28..33], &[0x08, 0, 0, 0, 0]);
        assert_eq!(ops[33], 0x01);
        assert_eq!(ops[38], 0x05);
        assert_eq!(&ops[39..43], &0x2000_0240u32.to_le_bytes());
        assert_eq!(ops[43], 0x0F);
        assert_eq!(spec.requests[0].len(), 47);
    }

    #[test]
    fn compose_frame_rejects_unaligned_and_empty_and_oversize() {
        assert!(compose_frame(CSW, 512, &[]).is_none(), "空块列表");
        assert!(compose_frame(CSW, 512, &[(0x2000_0095, 4)]).is_none(), "地址非 4 对齐");
        assert!(compose_frame(CSW, 512, &[(0x2000_0094, 2)]).is_none(), "长度非 4 对齐");
        assert!(compose_frame(CSW, 512, &[(0x2000_0094, 0)]).is_none(), "零长度");
        // 64B 包下 256 字读超限（响应 3+1024 > 64）
        assert!(compose_frame(CSW, 64, &[(0x2000_0000, 1024)]).is_none(), "响应超包大小");
        // 64B 包下 12 个单字块：响应 51B <= 64B，但请求 3 + 12*6 = 75B > 64B
        let twelve: Vec<(u64, usize)> = (0..12).map(|i| (0x2000_0000 + i * 8, 4)).collect();
        assert!(compose_frame_ex(CSW, 64, &twelve, false).is_none(), "请求超包大小");
        // 1024B 包下 1020B（255 字 + 1 TAR = 256 ops > 255）：单包超限
        assert!(compose_frame_ex(CSW, 1024, &[(0x2000_0000, 1020)], false).is_none(), "超 255 项单包上限");
    }

    #[test]
    fn compose_frame_splits_tar_across_1kb_boundary() {
        let spec = compose_frame_ex(CSW, 512, &[(0x2000_03FC, 8)], false).unwrap();
        // 跨 0x400 页边界拆为两段：TAR(0x200003FC) + DRW + TAR(0x20000400) + DRW = 4 ops
        assert_eq!(spec.chunk_ops, vec![4]);
        assert_eq!(spec.block_words, vec![2]);
        assert_eq!(spec.chunk_reads, vec![vec![(0, 2)]]);
        let ops = &spec.requests[0][3..];
        assert_eq!(ops[0], 0x05);
        assert_eq!(&ops[1..5], &0x2000_03FCu32.to_le_bytes());
        assert_eq!(ops[5], 0x0F);
        assert_eq!(ops[6], 0x05);
        assert_eq!(&ops[7..11], &0x2000_0400u32.to_le_bytes());
        assert_eq!(ops[11], 0x0F);
    }

    fn response(ops: usize, words: usize, ack: u8, protocol_error: bool) -> Vec<u8> {
        let mut b = vec![0x05, ops as u8, ack | if protocol_error { 0x08 } else { 0 }];
        for i in 0..words {
            b.extend_from_slice(&(0x1000 + i as u32).to_le_bytes());
        }
        b
    }

    #[test]
    fn parse_response_ok_returns_read_data() {
        let bytes = response(2, 4, 1, false);
        let data = parse_transfer_response(&bytes, 2, 4).unwrap();
        assert_eq!(data.len(), 16);
        assert_eq!(&data[0..4], &0x1000u32.to_le_bytes());
        assert_eq!(&data[12..16], &0x1003u32.to_le_bytes());
    }

    #[test]
    fn parse_response_rejects_all_failure_modes() {
        let bytes = response(2, 4, 1, false);
        // 执行数不符（中途 WAIT/FAULT 中止 → count < 请求）
        assert!(parse_transfer_response(&bytes, 3, 4).is_err());
        // WAIT
        assert!(parse_transfer_response(&response(2, 4, 2, false), 2, 4).is_err());
        // FAULT
        assert!(parse_transfer_response(&response(2, 4, 4, false), 2, 4).is_err());
        // 协议错误位
        assert!(parse_transfer_response(&response(2, 4, 1, true), 2, 4).is_err());
        // 回显不符
        let mut bad = response(2, 4, 1, false);
        bad[0] = 0x06;
        assert!(parse_transfer_response(&bad, 2, 4).is_err());
        // 数据不足（短包）
        let short = response(2, 4, 1, false);
        assert!(parse_transfer_response(&short[..short.len() - 3], 2, 4).is_err());
    }
}
