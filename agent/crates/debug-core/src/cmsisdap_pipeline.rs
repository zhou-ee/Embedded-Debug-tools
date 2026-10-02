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

use crate::{BackendError, BurstFrames, WatchFrames};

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
    pub requests: Vec<Vec<u8>>,
    /// 每条命令的操作数（响应 count 应等于对应值）。
    pub chunk_ops: Vec<usize>,
    /// 每条命令的读分布：(块序号, 本命令该块读字数)。一条命令的读至多属于
    /// 一个块（块间由 ≥4 个写操作分隔，3 项分块不会跨界）。
    pub chunk_reads: Vec<Vec<(usize, usize)>>,
    /// 各读块总字数（全部命令的读数据按序拼接后按此切分）。
    pub block_words: Vec<usize>,
}

/// 突发计划：节拍请求序列 + 监视插帧位置。
pub struct BurstPlan {
    /// 每个节拍一条示波帧（长度 = 引擎 count）。
    pub scope: Vec<FrameSpec>,
    /// (节拍序号, 监视帧)——在该示波帧提交后立即提交监视读。
    pub watch: Vec<(usize, FrameSpec)>,
    /// 每突发一次的恢复/状态前缀（首帧命令前提交）。
    pub prefix: Option<FrameSpec>,
    /// 节拍间隔。
    pub interval: Duration,
}

/// 突发结果（时间戳 = 实际提交时刻，相对突发起点）。
pub struct BurstResult {
    pub frames: BurstFrames,
    /// 与 plan.watch 顺序一致的监视块数据。
    pub watch_out: WatchFrames,
    pub backpressure: u64,
    pub skipped: u64,
    pub degraded: u64,
}

/// 提交顺序队列元素（接收线程按 FIFO 弹出配对回复；一个命令 = 一个 Order）。
struct Order {
    /// 所属节拍（同一节拍的多条命令聚合为一帧）；前缀命令用 usize::MAX
    beat: usize,
    is_watch: bool,
    /// 前缀命令：无帧语义，消费即弃
    is_prefix: bool,
    /// 帧时间戳 = 节拍提交时刻（相对突发起点）
    offset: Duration,
    ops: usize,
    /// 本节拍的命令总数（接收侧建聚合器的依据）
    chunks_total: usize,
    /// 本命令的读分布 (块序号, 字数)
    reads: Vec<(usize, usize)>,
}

#[derive(Default)]
struct BurstCounters {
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
    packet_count: usize,
    packet_size: usize,
    /// 在途上限（credits 与 OUT pending 双重约束）。
    depth: usize,
    read_buf_size: usize,
    /// 帧内使用的 CSW（字读 + 单递增），由探针原始 CSW 推导。
    pub(crate) csw: u32,
    /// 探针原始 CSW（突发结束恢复，保持 probe-rs cached_csw 一致）。
    orig_csw: u32,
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
            packet_count: 0,
            packet_size: 0,
            depth: 0,
            read_buf_size: 0,
            csw: 0,
            orig_csw: 0,
        };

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
        pipeline.depth = pipeline.packet_count.min(8);

        // AP 状态探测与一致性保护：s0 = 当前 DP SELECT（== probe-rs 缓存），
        // orig_csw = 当前 AP CSW（== probe-rs cached_csw）；用毕恢复。
        let s0 = pipeline.read_dp_select()?;
        let orig_csw = pipeline.read_orig_csw()?;
        pipeline.csw = (orig_csw & !0x37) | 0x12;
        pipeline.orig_csw = orig_csw;
        pipeline.write_dp_select(s0)?;
        eprintln!(
            "[pipeline] attach: s0={s0:#010x} orig_csw={orig_csw:#010x} csw={:#010x} count={} size={}",
            pipeline.csw, pipeline.packet_count, pipeline.packet_size
        );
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
        let r = self.transfer_raw(&[0x0A])?;
        if r.len() < 3 + 4 || r[2] & 0x7 != 1 {
            return Err(format!("DP SELECT 读失败: {r:?}"));
        }
        Ok(u32::from_le_bytes(r[3..7].try_into().unwrap()))
    }

    fn write_dp_select(&mut self, value: u32) -> Result<(), String> {
        let mut ops = vec![0x08u8]; // DP write A=0b10 → SELECT
        ops.extend_from_slice(&value.to_le_bytes());
        let r = self.transfer_raw(&ops)?;
        if r.len() < 3 || r[2] & 0x7 != 1 {
            return Err(format!("DP SELECT 写失败: {r:?}"));
        }
        Ok(())
    }

    /// 原始 CSW 读：[DP SELECT w(0), AP CSW r(0x03)]（CSW 在 APBANKSEL=0）。
    fn read_orig_csw(&mut self) -> Result<u32, String> {
        let r = self.transfer_raw(&[0x08, 0, 0x00, 0x00, 0x00, 0x03])?;
        if r.len() < 3 + 4 || r[2] & 0x7 != 1 {
            return Err(format!("CSW 读失败: {r:?}"));
        }
        Ok(u32::from_le_bytes(r[3..7].try_into().unwrap()))
    }

    /// 裸 DAP_Transfer：ops 前自动加 [0x05, dap_index=0, count]。
    fn transfer_raw(&mut self, ops: &[u8]) -> Result<Vec<u8>, String> {
        if ops.len() > 255 {
            return Err("DAP_Transfer 操作数超限".into());
        }
        let mut req = Vec::with_capacity(3 + ops.len());
        req.extend_from_slice(&[0x05, 0x00, ops.len() as u8]);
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

    /// 执行一次突发：发送线程按网格提交，本线程消费回复。
    /// 返回前（含错误路径）cancel+排空全部 IN/OUT，probe-rs 拿到干净总线。
    pub fn run_burst(&mut self, plan: BurstPlan) -> Result<BurstResult, BackendError> {
        let start = Instant::now();
        let depth = self.depth;
        let read_buf_size = self.read_buf_size;
        let count = plan.scope.len();
        if count == 0 {
            return Err(BackendError::Transfer("空突发计划".into()));
        }
        // 排空上限：全部节拍提交完 + 深度额度消化 + 余量。
        let wall = plan.interval * count as u32 + Duration::from_millis(500);

        // 端点跨突发持久持有：突发间不 cancel/重挂（每突发的 WinUSB
        // abort+重挂实测引入 ~10ms 级管道恢复停顿）。OUT 短暂移交发送线程，
        // IN 由接收循环持有；probe-rs 需要总线时经 core() 咽喉点释放。
        self.acquire_endpoints()
            .map_err(|e| BackendError::Transfer(format!("流水线端点获取失败: {e}")))?;
        let mut in_ep = self.in_ep.take().ok_or_else(|| {
            BackendError::Transfer("流水线 IN 端点不在位（并发突发？）".into())
        })?;
        let out_ep = self.out_ep.take().ok_or_else(|| {
            BackendError::Transfer("流水线 OUT 端点不在位（并发突发？）".into())
        })?;
        let credits = Arc::new(AtomicUsize::new(0));
        let orders: Arc<Mutex<VecDeque<Order>>> = Arc::new(Mutex::new(VecDeque::new()));
        let stats = Arc::new(BurstCounters::default());
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));

        // —— 发送线程：节拍网格 + 额度约束 + OUT 回收（每条命令一个额度）——
        let sender_credits = Arc::clone(&credits);
        let sender_orders = Arc::clone(&orders);
        let interval = plan.interval;
        let watch_map: std::collections::HashMap<usize, FrameSpec> =
            plan.watch.iter().cloned().collect();
        let sender = std::thread::Builder::new()
            .name("scope-pipeline-sender".into())
            .spawn({
                let stats = Arc::clone(&stats);
                let stop = Arc::clone(&stop);
                move || -> (Endpoint<Bulk, Out>, Result<(), String>) {
                    let mut out_ep = out_ep;
                    let mut due = start;
                    let mut watch_map = watch_map;
                    let mut early_stop = false;
                    // 每突发一次的前缀（恢复/状态建立），首帧命令前提交
                    if let Some(prefix) = plan.prefix {
                        let order = Order {
                            beat: usize::MAX,
                            is_watch: false,
                            is_prefix: true,
                            offset: Duration::ZERO,
                            ops: prefix.chunk_ops[0],
                            chunks_total: 1,
                            reads: Vec::new(),
                        };
                        sender_orders.lock().unwrap().push_back(order);
                        submit_frame(&mut out_ep, &prefix.requests[0]);
                        sender_credits.fetch_add(1, Ordering::AcqRel);
                        stats.submitted.fetch_add(1, Ordering::Relaxed);
                    }
                    'beats: for (beat, frame) in plan.scope.into_iter().enumerate() {
                        if stop.load(Ordering::Acquire) {
                            early_stop = true;
                            break;
                        }
                        // 混合节拍（同同步路径）：粗睡到临近 + 末段忙等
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
                        // 回收已完成的 OUT（不阻塞），释放发送槽位
                        while out_ep.pending() > 0 {
                            match out_ep.wait_next_complete(Duration::ZERO) {
                                Some(c) => {
                                    if let Err(e) = c.status {
                                        return (out_ep, Err(format!("OUT 传输失败: {e}")));
                                    }
                                    stats.out_recycled.fetch_add(1, Ordering::Relaxed);
                                }
                                None => break,
                            }
                        }
                        let beat_offset = Instant::now().duration_since(start);
                        // 示波帧：逐条命令提交（**订单先入队再提交**——响应可能比 push 早到）
                        for (ci, request) in frame.requests.iter().enumerate() {
                            if out_ep.pending() >= depth
                                || sender_credits.load(Ordering::Acquire) >= depth
                            {
                                stats.backpressure.fetch_add(1, Ordering::Relaxed);
                                continue 'beats; // 本帧其余命令放弃 → 该帧整帧缺样
                            }
                            let order = Order {
                                beat,
                                is_watch: false,
                                is_prefix: false,
                                offset: beat_offset,
                                ops: frame.chunk_ops[ci],
                                chunks_total: frame.requests.len(),
                                reads: frame.chunk_reads[ci].clone(),
                            };
                            sender_orders.lock().unwrap().push_back(order);
                            submit_frame(&mut out_ep, request);
                            sender_credits.fetch_add(1, Ordering::AcqRel);
                            stats.submitted.fetch_add(1, Ordering::Relaxed);
                        }
                        // 监视插帧：该节拍有监视帧则紧跟提交（各命令同样逐条占额度）
                        if let Some(wframe) = watch_map.remove(&beat) {
                            for (ci, request) in wframe.requests.iter().enumerate() {
                                if out_ep.pending() >= depth
                                    || sender_credits.load(Ordering::Acquire) >= depth
                                {
                                    stats.backpressure.fetch_add(1, Ordering::Relaxed);
                                    continue 'beats;
                                }
                                let order = Order {
                                    beat,
                                    is_watch: true,
                                    is_prefix: false,
                                    offset: beat_offset,
                                    ops: wframe.chunk_ops[ci],
                                    chunks_total: wframe.requests.len(),
                                    reads: wframe.chunk_reads[ci].clone(),
                                };
                                sender_orders.lock().unwrap().push_back(order);
                                submit_frame(&mut out_ep, request);
                                sender_credits.fetch_add(1, Ordering::AcqRel);
                                stats.submitted.fetch_add(1, Ordering::Relaxed);
                            }
                        }
                        // 网格推进：迟到时跳过失拍网格点（语义同同步路径）
                        due += interval;
                        let now = Instant::now();
                        if now > due {
                            let late =
                                ((now - due).as_nanos() / interval.as_nanos().max(1) + 1) as u32;
                            due += interval * late;
                            if late > 1 {
                                stats.skipped.fetch_add(u64::from(late) - 1, Ordering::Relaxed);
                            }
                        }
                    }
                    // 排空 OUT（等待全部完成，2s 上限；提前停止时取消未完成的）
                    if early_stop {
                        out_ep.cancel_all();
                    }
                    let deadline = Instant::now() + Duration::from_secs(2);
                    while out_ep.pending() > 0 {
                        match out_ep.wait_next_complete(Duration::from_millis(100)) {
                            Some(c) => {
                                if let Err(e) = c.status {
                                    return (out_ep, Err(format!("OUT 传输失败: {e}")));
                                }
                                stats.out_recycled.fetch_add(1, Ordering::Relaxed);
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
            .map_err(|e| BackendError::Transfer(format!("发送线程启动失败: {e}")))?;

        // —— 接收循环（本线程）：FIFO 配对 + 按 beat 聚合分块 + 重挂 IN 缓冲 ——
        let mut frames_out: BurstFrames = Vec::new();
        let mut watch_out: WatchFrames = Vec::new();
        let mut degraded = 0u64;
        let mut fatal: Option<String> = None;
        // beat 聚合：块数据缓冲（按 block_words 预留）、剩余命令数、失败标记
        struct BeatAcc {
            offset: Duration,
            blocks: Vec<(Vec<u8>, usize)>, // (已收字节, 期望总字数)
            chunks_left: usize,
            failed: bool,
        }
        let mut accs: std::collections::HashMap<(usize, bool), BeatAcc> =
            std::collections::HashMap::new();
        loop {
            if sender.is_finished() && credits.load(Ordering::Acquire) == 0 {
                break;
            }
            if Instant::now() > start + wall {
                fatal = Some("回复排空超时".into());
                stop.store(true, Ordering::Release);
                break;
            }
            let Some(completion) = in_ep.wait_next_complete(Duration::from_millis(10)) else {
                continue;
            };
            let order = match orders.lock().unwrap().pop_front() {
                Some(o) => o,
                None => {
                    fatal = Some("回复多于请求（FIFO 失配）".into());
                    stop.store(true, Ordering::Release);
                    break;
                }
            };
            if order.is_prefix {
                // 前缀命令：无帧语义；解析仅校验 ACK，数据丢弃
                let bytes = &completion.buffer[..completion.actual_len];
                if let Err(e) = parse_transfer_response(bytes, order.ops, 0) {
                    eprintln!("[pipeline] 前缀命令异常: {e}");
                }
                credits.fetch_sub(1, Ordering::AcqRel);
                in_ep.submit(Buffer::new(read_buf_size));
                continue;
            }
            let expected_words: usize = order.reads.iter().map(|(_, w)| w).sum();
            let acc = accs
                .entry((order.beat, order.is_watch))
                .or_insert_with(|| BeatAcc {
                    // 帧时间戳 = 节拍提交时刻（来自首条命令的订单）
                    offset: order.offset,
                    blocks: Vec::new(),
                    chunks_left: order.chunks_total,
                    failed: false,
                });
            if acc.blocks.is_empty() {
                acc.blocks = order
                    .reads
                    .iter()
                    .map(|_| (Vec::new(), 0usize))
                    .collect();
            }
            if let Err(e) = completion.status {
                fatal = Some(format!("IN 传输失败: {e}"));
                stop.store(true, Ordering::Release);
                break;
            }
            let bytes = &completion.buffer[..completion.actual_len];
            match parse_transfer_response(bytes, order.ops, expected_words) {
                Ok(data) => {
                    // 本命令的读至多属于一个块 → 整段追加
                    if let Some((block_idx, words)) = order.reads.first().copied() {
                        if let Some((buf, expect)) = acc.blocks.get_mut(block_idx) {
                            buf.extend_from_slice(&data);
                            *expect += words;
                        }
                    }
                }
                Err(reason) => {
                    acc.failed = true;
                    if degraded == 0 {
                        eprintln!(
                            "[pipeline] 本突发首个降级: beat={} watch={} reason={reason}",
                            order.beat, order.is_watch
                        );
                    }
                    degraded += 1;
                    PIPELINE_DEGRADED.fetch_add(1, Ordering::Relaxed);
                }
            }
            acc.chunks_left -= 1;
            credits.fetch_sub(1, Ordering::AcqRel);
            if in_ep.pending() < depth {
                in_ep.submit(Buffer::new(read_buf_size));
            }
            // 该节拍全部命令完成 → 组帧（全有或全无）
            if acc.chunks_left == 0 {
                let entry = accs.remove(&(order.beat, order.is_watch)).unwrap();
                let blocks: Vec<Vec<u8>> = if entry.failed {
                    entry.blocks.iter().map(|_| Vec::new()).collect()
                } else {
                    entry
                        .blocks
                        .iter()
                        .map(|(buf, expect)| {
                            debug_assert_eq!(buf.len(), expect * 4);
                            buf.clone()
                        })
                        .collect()
                };
                if order.is_watch {
                    watch_out.push(blocks);
                } else {
                    frames_out.push((entry.offset, blocks));
                }
            }
        }

        // —— 收尾：join 取回 OUT 端点 + cancel/排空 + 释放 busy 位
        //（**错误路径同样排空**：probe-rs 的下一次访问需要干净总线）——
        let (out_ep, sender_result) = match sender.join() {
            Ok(pair) => pair,
            Err(_) => {
                // 发送线程 panic：OUT 端点无法取回；IN 排空后释放全部端点，
                // fail-streak 会禁用流水线回退同步路径
                in_ep.cancel_all();
                while in_ep.pending() > 0 {
                    if in_ep.wait_next_complete(Duration::from_millis(100)).is_none() {
                        break;
                    }
                }
                drop(in_ep);
                self.release_endpoints();
                return Err(BackendError::Transfer(
                    "流水线发送线程 panic（端点已释放，流水线将禁用）".into(),
                ));
            }
        };
        self.in_ep = Some(in_ep);
        self.out_ep = Some(out_ep);
        let mut bus_drained = true;
        if sender_result.is_err() || fatal.is_some() {
            // 错误路径：总线状态不确定 → 排空 + 释放，同步回退需要干净总线
            bus_drained = self.with_endpoints(|i, o| quiesce(i, o, read_buf_size));
            self.release_endpoints();
        }
        // FAULT 恢复：sticky 错误不清除会毒化后续所有访问（含同步回退与
        // probe-rs 自身）——写 DP ABORT 清 DAPABORT/STKERRCLR/WDERRCLR
        if degraded > 0 {
            // FAULT 恢复：写 DP ABORT 清 sticky 错误，防止毒化同步回退与
            // probe-rs 自身的后续访问
            if let Err(e) = self.exchange(&[0x00, 0x1e, 0x00, 0x00, 0x00]) {
                eprintln!("[pipeline] ABORT 恢复失败: {e}");
            }
        }
        let result = match sender_result {
            Err(msg) => Err(BackendError::Transfer(format!(
                "流水线发送失败: {msg}（总线已排空={bus_drained}）"
            ))),
            Ok(()) => match fatal {
                Some(msg) => Err(BackendError::Transfer(format!(
                    "流水线接收失败: {msg}（总线已排空={bus_drained}）"
                ))),
                None => {
                    // 恢复 CSW（保持 probe-rs cached_csw 一致）；失败不判突发失败——
                    // probe-rs 的下一次访问按自身缓存重写。
                    let _ = self.restore_csw();
                    PIPELINE_BACKPRESSURE.fetch_add(stats.backpressure.load(Ordering::Relaxed), Ordering::Relaxed);
                    PIPELINE_SKIPPED.fetch_add(stats.skipped.load(Ordering::Relaxed), Ordering::Relaxed);
                    PIPELINE_SUBMITTED.fetch_add(stats.submitted.load(Ordering::Relaxed), Ordering::Relaxed);
                    PIPELINE_OUT_RECYCLED.fetch_add(stats.out_recycled.load(Ordering::Relaxed), Ordering::Relaxed);
                    Ok(BurstResult {
                        frames: frames_out,
                        watch_out,
                        backpressure: stats.backpressure.load(Ordering::Relaxed),
                        skipped: stats.skipped.load(Ordering::Relaxed),
                        degraded,
                    })
                }
            },
        };
        result
    }

    fn restore_csw(&mut self) -> Result<(), String> {
        let mut ops = Vec::with_capacity(9);
        ops.extend_from_slice(&[0x08, 0, 0, 0, 0]); // SELECT w(0)
        ops.push(0x01); // AP CSW w
        ops.extend_from_slice(&self.orig_csw.to_le_bytes());
        let r = self.transfer_raw(&ops)?;
        if r.len() < 3 || r[2] & 0x7 != 1 {
            return Err(format!("恢复 CSW 失败: {r:?}"));
        }
        Ok(())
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
    /// 单条 DAP_Transfer 的最大转移数（真机实证 >3 项在 probe-rs 会话状态下
    /// 从第 4 项起 FAULT；probe-rs 自身批次 ≤2 项）
    const MAX_ITEMS: usize = 3;

    #[derive(Clone, Copy)]
    enum Op {
        /// DP/AP 寄存器写：请求字节 + 4 数据字节
        Write(u8, u32),
        /// AP DRW 读
        ReadDsw,
    }

    let mut ops: Vec<Op> = Vec::new();
    let mut block_words = Vec::with_capacity(blocks.len());
    for (addr, len) in blocks {
        if !addr.is_multiple_of(4) || !len.is_multiple_of(4) || *len == 0 {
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
        // AP TAR 写（A=0b01 → 请求字节 0x05）
        ops.push(Op::Write(0x05, *addr as u32));
        // AP DRW 读 × words（A=0b11 → 请求字节 0x0F；TAR 单递增跨命令成立）
        for _ in 0..words {
            ops.push(Op::ReadDsw);
        }
        block_words.push(words);
    }
    if ops.is_empty() || block_words.iter().sum::<usize>() * 4 + 3 > packet_size {
        return None;
    }

    // 按 ≤MAX_ITEMS 项分块（写=1 项，读=1 项；边界对齐到单个 Op），
    // 同步记录每条命令的读分布（块内 TAR 自增跨命令成立）
    let mut requests = Vec::new();
    let mut chunk_ops = Vec::new();
    let mut chunk_reads: Vec<Vec<(usize, usize)>> = Vec::new();
    let mut bytes: Vec<u8> = Vec::new();
    let mut count = 0usize;
    let mut cur_block = 0usize;
    let mut aborts = 0usize;
    let mut tars = 0usize;
    let mut cur_reads: Vec<(usize, usize)> = Vec::new();
    for op in &ops {
        if count == MAX_ITEMS {
            requests.push(build_request(count, &bytes));
            chunk_ops.push(count);
            chunk_reads.push(std::mem::take(&mut cur_reads));
            bytes.clear();
            count = 0;
        }
        match op {
            Op::Write(req, val) => {
                bytes.push(*req);
                bytes.extend_from_slice(&val.to_le_bytes());
            }
            Op::ReadDsw => {
                bytes.push(0x0F);
                match cur_reads.last_mut() {
                    Some((idx, words)) if *idx == cur_block => *words += 1,
                    _ => cur_reads.push((cur_block, 1)),
                }
            }
        }
        count += 1;
        // 块边界 = ABORT 写（有前缀时）：cur_block 切到该 ABORT 所属的块；
        // 读归属当前块。无前缀模式用 TAR 写计数
        if let Op::Write(0x00, 0x1e) = op {
            cur_block = aborts;
            aborts += 1;
        }
        if let Op::Write(0x05, _) = op {
            tars += 1;
            if !include_prefix {
                cur_block = tars - 1;
            }
        }
    }
    let block_marker_count = if include_prefix { aborts } else { tars };
    if block_marker_count != block_words.len() {
        return None;
    }
    if count > 0 {
        requests.push(build_request(count, &bytes));
        chunk_ops.push(count);
        chunk_reads.push(cur_reads);
    }
    Some(FrameSpec {
        requests,
        chunk_ops,
        chunk_reads,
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
        // 每块 4 写 + w 读：共 12 项 → ≤3 项机械分块 = 4 条命令（可跨块边界）
        assert_eq!(spec.chunk_ops, vec![3, 3, 3, 3]);
        assert_eq!(spec.block_words, vec![3, 1]);
        assert_eq!(spec.chunk_reads, vec![vec![], vec![(0, 2)], vec![(0, 1)], vec![(1, 1)]]);
        // c0 = [ABORT w(0x1e), SELECT w(0), CSW w(csw)]
        assert_eq!(&spec.requests[0][..14], &[0x05, 0x00, 0x03, 0x00, 0x1e, 0, 0, 0, 0x08, 0, 0, 0, 0, 0x01]);
        assert_eq!(&spec.requests[0][14..18], &CSW.to_le_bytes());
        // c1 = [TAR w(0x20000094), DRW r, DRW r]
        assert_eq!(&spec.requests[1][..4], &[0x05, 0x00, 0x03, 0x05]);
        assert_eq!(&spec.requests[1][4..8], &0x2000_0094u32.to_le_bytes());
        assert_eq!(&spec.requests[1][8..], &[0x0F, 0x0F]);
        // c2 = [DRW r(b0 尾), ABORT w(b1), SELECT w(b1)] —— 跨块边界
        assert_eq!(&spec.requests[2], &[0x05, 0x00, 0x03, 0x0F, 0x00, 0x1e, 0, 0, 0, 0x08, 0, 0, 0, 0]);
        // c3 = [CSW w(b1), TAR w(0x20000240), DRW r]
        assert_eq!(&spec.requests[3][..4], &[0x05, 0x00, 0x03, 0x01]);
        assert_eq!(&spec.requests[3][4..8], &CSW.to_le_bytes());
        assert_eq!(&spec.requests[3][8], &0x05);
        assert_eq!(&spec.requests[3][9..13], &0x2000_0240u32.to_le_bytes());
        assert_eq!(spec.requests[3][13], 0x0F);
    }

    #[test]
    fn compose_frame_rejects_unaligned_and_empty_and_oversize() {
        assert!(compose_frame(CSW, 512, &[]).is_none(), "空块列表");
        assert!(compose_frame(CSW, 512, &[(0x2000_0095, 4)]).is_none(), "地址非 4 对齐");
        assert!(compose_frame(CSW, 512, &[(0x2000_0094, 2)]).is_none(), "长度非 4 对齐");
        assert!(compose_frame(CSW, 512, &[(0x2000_0094, 0)]).is_none(), "零长度");
        // 64B 包下 256 字读超限（响应 3+1024 > 64）
        assert!(compose_frame(CSW, 64, &[(0x2000_0000, 1024)]).is_none(), "响应超包大小");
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
