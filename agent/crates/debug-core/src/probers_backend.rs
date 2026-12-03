//! probe-rs 后端：进程内直接操作调试探针（替代原版 PyOCD 库调用）。

use probe_rs::{CoreInterface, MemoryInterface, Permissions, Session};
use std::time::{Duration, Instant};

use crate::cmsisdap_pipeline::CmsisDapPipeline;
use crate::{BackendError, BurstFrames, DebugBackend, ScopeStreamPlan, ScopeStreamPump, WatchFrames};

/// `session.core()` 连续失败到该次数才升级为"连接丢失"。
/// 单次失败按瞬时错误处理（该方法每次都会重新 attach 访问端口，失败未必是断线）。
const CORE_FAIL_STREAK_LIMIT: u32 = 5;

/// 校验 [addr, addr+len) 落在可访问范围内（读/写共用）。
/// - 地址不在任何已映射区域/白名单内 → Err（越界访问会把探针留在 FAULT 态）；
/// - 请求跨出区域末尾 → Err（截断会让上层拿到"短了却当完整"的数据）。
fn checked_access_len(core: &probe_rs::Core, addr: u64, len: usize) -> Result<usize, BackendError> {
    let limit = if let Some(r) = core.memory_regions().find(|r| r.contains(addr)) {
        Some(r.address_range().end)
    } else if (PPB_LO..PPB_HI).contains(&addr) {
        // PPB / SCS（调试寄存器区）不在 target 的 memory_regions 里，但必须可访问
        Some(PPB_HI)
    } else if (PERIPH_LO..PERIPH_HI).contains(&addr) {
        // 外设寄存器区（MMIO，SVD 读寄存器）
        Some(PERIPH_HI)
    } else if (EXT_RAM_LO..EXT_RAM_HI).contains(&addr) {
        // 外扩设备 / RAM 区（FMC/FSMC）
        Some(EXT_RAM_HI)
    } else {
        None
    };
    let Some(limit) = limit else {
        return Err(BackendError::Transfer(format!(
            "地址 0x{addr:08x} 不在任何已映射内存区域内，已拒绝下发（越界访问会让探针进故障态）"
        )));
    };
    let avail = (limit - addr) as usize;
    if len > avail {
        return Err(BackendError::Transfer(format!(
            "访问请求 0x{addr:08x}+{len}B 跨出区域末尾（上界 0x{limit:08x}），已拒绝下发"
        )));
    }
    Ok(len)
}

/// PPB / SCS（调试寄存器区）：不在 target 的 memory_regions 里，但必须允许访问
const PPB_LO: u64 = 0xE000_0000;
const PPB_HI: u64 = 0xE010_0000;

/// ARM Cortex-M 外设寄存器区（MMIO，SVD / 硬件外设）：不在 target 的 memory_regions 里，必须允许访问
const PERIPH_LO: u64 = 0x4000_0000;
const PERIPH_HI: u64 = 0x6000_0000;

/// 外部设备与 RAM 区（FMC/FSMC，如外扩 SRAM/NOR/NAND）：
const EXT_RAM_LO: u64 = 0x6000_0000;
const EXT_RAM_HI: u64 = 0xA000_0000;

/// 示波读诊断计数（scope_perf 暴露）
pub static CORE_ACQUIRE_US: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
pub static SCOPE_READ32_RETRIES: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
pub static SCOPE_BLOCKS_DEGRADED: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

pub struct ProbeRsBackend {
    target: String,
    speed_hz: u32,
    /// 按序列号选择探针（多探针系统；None = 第一个可用）
    probe_serial: Option<String>,
    /// 示波全局帧计数（跨突发持续，监视插帧节拍用）
    watch_frame_counter: u64,
    /// CMSIS-DAP v2 采样流水线（必须在 session 之前析构：先停流释放端点，再让 probe-rs detach）
    pipeline: Option<CmsisDapPipeline>,
    /// 流水线连续失败计数（≥2 本会话禁用，回退同步路径）
    pipeline_fail_streak: u32,
    session: Option<Session>,
    /// core() 连续失败计数
    core_fail_streak: u32,
    /// 已通过合法性校验的示波块集（配置不变时跳过每突发的 core() 重附——
    /// 每次重附 ~1.7ms，是突发边界开销的主项）
    validated_blocks: Option<Vec<(u64, usize)>>,
}

impl Drop for ProbeRsBackend {
    fn drop(&mut self) {
        self.disconnect();
    }
}

impl ProbeRsBackend {
    pub fn new(target: String, speed_hz: u32) -> Self {
        Self {
            target,
            speed_hz,
            probe_serial: None,
            watch_frame_counter: 0,
            session: None,
            core_fail_streak: 0,
            pipeline: None,
            pipeline_fail_streak: 0,
            validated_blocks: None,
        }
    }

    /// 按序列号选择探针（多探针系统；None = 第一个可用）。
    pub fn with_serial(mut self, serial: Option<String>) -> Self {
        self.probe_serial = serial.filter(|s| !s.trim().is_empty());
        self
    }

    /// 直接接管一个已存在的会话（烧录后复用连接等场景）。
    pub fn with_session(target: String, speed_hz: u32, session: Session) -> Self {
        Self {
            target,
            speed_hz,
            probe_serial: None,
            watch_frame_counter: 0,
            session: Some(session),
            core_fail_streak: 0,
            pipeline: None,
            pipeline_fail_streak: 0,
            validated_blocks: None,
        }
    }

    pub fn session_mut(&mut self) -> Option<&mut Session> {
        self.session.as_mut()
    }

    fn core(&mut self) -> Result<probe_rs::Core<'_>, BackendError> {
        // **咽喉点**：probe-rs 的任何总线访问前必须完整停流——常驻发送线程
        // 持有 OUT 端点、IN 池处于武装态，仅释放句柄会让 sender 继续向已
        // 取消的管道提交、并让下一次 pump 踩空引用（真机实证）。停流 =
        // join 发送线程 + 排空 + 释放（幂等；引擎在后续 sample_scope 重启流）。
        if let Some(p) = self.pipeline.as_mut() {
            p.stop_stream();
        }
        let session = self.session.as_mut().ok_or(BackendError::NotConnected)?;
        // `session.core()` **每次调用都会重新 attach 访问端口**，克隆探针在较高 SWD
        // 速率下偶发失败很常见 —— 这不等于连接丢失。原先一律判 ConnectionLost 会让
        // 引擎 disconnect → 1 秒后重连 → 再失败，陷入无限重连（用户实测日志就是这个
        // 循环：连接 / 停住 / "An ARM specific error" / 断连，往复不断）。
        // 这里改为：按错误文本归类，只有**连续**失败到阈值才升级为连接丢失；
        // 单次失败降级为瞬时错误，交给引擎的轮询周期自然重试。
        let t0 = std::time::Instant::now();
        match session.core(0) {
            Ok(core) => {
                CORE_ACQUIRE_US.fetch_add(t0.elapsed().as_micros() as u64, std::sync::atomic::Ordering::Relaxed);
                self.core_fail_streak = 0;
                Ok(core)
            }
            Err(e) => {
                self.core_fail_streak += 1;
                let mapped = Self::map_err(e);
                if self.core_fail_streak >= CORE_FAIL_STREAK_LIMIT && !mapped.is_fatal() {
                    return Err(BackendError::ConnectionLost(format!(
                        "连续 {} 次无法访问核心（最后一次: {mapped}）",
                        self.core_fail_streak
                    )));
                }
                Err(mapped)
            }
        }
    }

    /// probe-rs 的 `Error::Arm(_)` Display 只有一句 "An ARM specific error occurred."，
    /// 真正原因（AccessPort / CoreNotHalted / Timeout …）藏在 `source()` 链里。
    /// 不展开的话所有 ARM 错误在日志里长得一模一样，根本没法诊断。
    fn describe(e: &probe_rs::Error) -> String {
        use std::error::Error as _;
        let mut out = e.to_string();
        let mut src = e.source();
        while let Some(s) = src {
            out.push_str(" ← ");
            out.push_str(&s.to_string());
            src = s.source();
        }
        out
    }

    /// USB 级错误视为连接丢失，其余视为瞬时传输错误。
    fn map_err(e: probe_rs::Error) -> BackendError {
        let text = Self::describe(&e);
        let lower = text.to_lowercase();
        if lower.contains("usb") || lower.contains("disconnect") || lower.contains("no probe") {
            BackendError::ConnectionLost(text)
        } else {
            BackendError::Transfer(text)
        }
    }
}

impl DebugBackend for ProbeRsBackend {
    fn connect(&mut self) -> Result<(), BackendError> {
        if self.session.is_some() {
            return Ok(());
        }
        // 复合设备（如 ATK-HS-V3）会枚举出多个实例且首个可能打不开，
        // 必须逐个尝试，不能盲选 probes[0]
        let (mut probe, ident) = crate::probe::open_first_available(self.probe_serial.as_deref())
            .map_err(BackendError::ConnectionLost)?;
        // 亚 kHz 输入整除得 0，set_speed(0) 无效且错误被吞，最终静默用探针默认
        // 速率、与 Connected 事件报告的 "@0kHz" 自相矛盾——钳到 1kHz
        let _ = probe.set_speed((self.speed_hz / 1000).max(1));
        tracing::debug!("使用探针 {ident}");

        // attach（非复位附加，对照原版 connect_mode="attach"）
        let session = if self.target.trim().is_empty() {
            probe.attach(probe_rs::config::TargetSelector::Auto, Permissions::default())
        } else {
            probe.attach(self.target.as_str(), Permissions::default())
        }
        .map_err(|e| BackendError::ConnectionLost(format!("附加目标失败: {e}")))?;

        self.session = Some(session);
        self.core_fail_streak = 0;
        Ok(())
    }

    fn disconnect(&mut self) {
        // 严格先停流并释放流水线端点，再 drop probe-rs Session（否则 CmsisDap::drop 与发送线程竞态）
        self.scope_stream_stop();
        self.pipeline = None;
        self.session = None;
        self.core_fail_streak = 0;
        self.validated_blocks = None;
    }

    fn is_connected(&self) -> bool {
        self.session.is_some()
    }

    fn read_bytes(&mut self, addr: u64, len: usize) -> Result<Vec<u8>, BackendError> {
        let mut core = self.core()?;
        // **地址不在任何区域内时拒绝下发**，请求跨出区域末尾时显式报错。
        //
        // 越界访问不会干净地返回错误：实测 G431 + CMSIS-DAP 克隆，读一次 SRAM 之外
        // 的地址会让目标回 FAULT 响应，**把访问端口留在故障态** —— 之后连
        // `session.core()` 都失败（Arm(Dap(FaultResponse))），引擎遂判"连接丢失"，
        // 断线重连后又触发同样的越界读，形成无限重连。
        // 跨界静默截断同样有害：上层会拿"短了却当完整"的缓冲继续解码（如
        // conditions::decode_scalar 按实际短长度解出错误数值），宁可显式失败。
        let len = checked_access_len(&core, addr, len)?;
        if len == 0 {
            return Ok(Vec::new());
        }
        if addr.is_multiple_of(4) && len % 4 == 0 {
            let mut words = vec![0u32; len / 4];
            if core.read_32(addr, &mut words).is_ok() {
                let mut bytes = Vec::with_capacity(len);
                for w in words {
                    bytes.extend_from_slice(&w.to_le_bytes());
                }
                return Ok(bytes);
            }
        }
        let mut buf = vec![0u8; len];
        core.read_8(addr, &mut buf).map_err(Self::map_err)?;
        Ok(buf)
    }

    fn read_mmio(&mut self, addr: u64, width: usize, count: usize) -> Result<Vec<u8>, BackendError> {
        let mut core = self.core()?;
        let total = width
            .checked_mul(count)
            .ok_or_else(|| BackendError::Transfer("MMIO 读取长度溢出".into()))?;
        checked_access_len(&core, addr, total)?;
        match width {
            1 => {
                let mut data = vec![0; count];
                core.read_8(addr, &mut data).map_err(Self::map_err)?;
                Ok(data)
            }
            2 => {
                let mut data = vec![0u16; count];
                core.read_16(addr, &mut data).map_err(Self::map_err)?;
                Ok(data.into_iter().flat_map(u16::to_le_bytes).collect())
            }
            4 => {
                let mut data = vec![0u32; count];
                core.read_32(addr, &mut data).map_err(Self::map_err)?;
                Ok(data.into_iter().flat_map(u32::to_le_bytes).collect())
            }
            8 if core.supports_native_64bit_access() => {
                let mut data = vec![0u64; count];
                core.read_64(addr, &mut data).map_err(Self::map_err)?;
                Ok(data.into_iter().flat_map(u64::to_le_bytes).collect())
            }
            _ => Err(BackendError::Transfer(format!("探针不支持 {width} 字节的 MMIO 访问"))),
        }
    }

    fn write_mmio(&mut self, addr: u64, width: usize, value: u64) -> Result<(), BackendError> {
        let mut core = self.core()?;
        checked_access_len(&core, addr, width)?;
        match width {
            1 => core.write_word_8(addr, value as u8),
            2 => core.write_word_16(addr, value as u16),
            4 => core.write_word_32(addr, value as u32),
            8 if core.supports_native_64bit_access() => core.write_word_64(addr, value),
            _ => return Err(BackendError::Transfer(format!("探针不支持 {width} 字节的 MMIO 访问"))),
        }
        .map_err(Self::map_err)
    }

    fn write_bytes(&mut self, addr: u64, data: &[u8]) -> Result<(), BackendError> {
        let mut core = self.core()?;
        // 写路径与读路径同源校验：越界写同样会把探针留在 FAULT 态且可能写坏目标
        checked_access_len(&core, addr, data.len())?;
        core.write_8(addr, data).map_err(Self::map_err)?;
        Ok(())
    }

    /// CoreSight 调试寄存器只接受字访问 —— 用 `read_word_32`/`write_word_32`
    /// 而非 `read_8`/`write_8`（真机实测：字节访问写 DWT_COMP0 只落地一个字节）。
    fn read_u32(&mut self, addr: u64) -> Result<u32, BackendError> {
        let mut core = self.core()?;
        core.read_word_32(addr).map_err(Self::map_err)
    }

    fn write_u32(&mut self, addr: u64, value: u32) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.write_word_32(addr, value).map_err(Self::map_err)
    }

    fn halt(&mut self) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.halt(Duration::from_millis(500))
            .map(|_| ())
            .map_err(Self::map_err)
    }

    fn resume(&mut self) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.run().map_err(Self::map_err)
    }

    fn step(&mut self) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.step().map(|_| ()).map_err(Self::map_err)
    }

    fn reset(&mut self) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.reset().map_err(Self::map_err)
    }

    fn reset_and_halt(&mut self) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.reset_and_halt(Duration::from_millis(500))
            .map(|_| ())
            .map_err(Self::map_err)
    }

    fn is_halted(&mut self) -> Result<bool, BackendError> {
        let mut core = self.core()?;
        core.core_halted().map_err(Self::map_err)
    }

    fn set_breakpoint(&mut self, addr: u64) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.set_hw_breakpoint(addr & !1).map_err(Self::map_err)
    }

    fn clear_breakpoint(&mut self, addr: u64) -> Result<(), BackendError> {
        let mut core = self.core()?;
        core.clear_hw_breakpoint(addr & !1).map_err(Self::map_err)
    }

    /// 示波突发：Core 只创建一次（重建开销 ~1.7ms 摊薄到每帧），节拍由
    /// 本方法内精确控制——单帧读 ~895µs < 1ms，1kHz 可严格达成。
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

    /// 流水线路由（连续流式采样）：默认启用，EDT_SCOPE_PIPELINE=0 可禁用；
    /// 连续失败 2 次后本会话回落同步路径（uses_sampling_pipeline 同步变 false）
    fn uses_sampling_pipeline(&self) -> bool {
        std::env::var("EDT_SCOPE_PIPELINE")
            .map(|v| v != "0")
            .unwrap_or(true)
            && self.pipeline_fail_streak < 2
    }

    fn scope_stream_start(&mut self, plan: &ScopeStreamPlan) -> Result<(), BackendError> {
        if self.pipeline_fail_streak >= 2 {
            return Err(BackendError::Transfer("流水线已禁用（连续失败）".into()));
        }
        match self.stream_start(
            &plan.blocks,
            &plan.watch_blocks,
            plan.watch_every,
            plan.interval,
        ) {
            Ok(()) => {
                self.pipeline_fail_streak = 0;
                Ok(())
            }
            Err(e) => {
                self.pipeline_fail_streak += 1;
                if self.pipeline_fail_streak >= 2 {
                    crate::log_line(format!("[pipeline] 连续失败已禁用，回退同步路径: {e}"));
                    self.pipeline = None;
                } else {
                    crate::log_line(format!("[pipeline] 启动失败: {e}"));
                }
                Err(e)
            }
        }
    }

    fn scope_stream_pump(&mut self, max_wait: Duration) -> Result<ScopeStreamPump, BackendError> {
        let Some(p) = self.pipeline.as_mut() else {
            return Err(BackendError::Transfer("流水线未初始化".into()));
        };
        let out = match p.pump(max_wait) {
            Ok(out) => out,
            Err(e) => {
                self.pipeline_fail_streak += 1;
                if self.pipeline_fail_streak >= 2 {
                    crate::log_line(format!("[pipeline] 连续泵取失败已禁用，回退同步路径: {e}"));
                    self.pipeline = None;
                }
                return Err(e);
            }
        };
        Ok(ScopeStreamPump {
            frames: out.frames,
            watch: out.watch,
            submitted: out.submitted,
            backpressure: out.backpressure,
            skipped: out.skipped,
            degraded: out.degraded,
        })
    }

    fn scope_stream_stop(&mut self) {
        if let Some(p) = self.pipeline.as_mut() {
            p.stop_stream();
        }
    }

    fn scope_stream_active(&self) -> bool {
        self.pipeline.as_ref().is_some_and(|p| p.stream_active())
    }

    /// 监视读插帧版本：帧 push 后若到达监视帧序（全局帧计数对 watch_every 取模），
    /// 在帧间节拍窗读监视块——监视读耗时由超期重锚定自然吸收（只影响该帧间隔），
    /// 读失败仅丢该次监视值（空字节 → 前端缺样标记），不影响示波帧。
    fn scope_burst_watch(
        &mut self,
        blocks: &[(u64, usize)],
        watch_blocks: &[(u64, usize)],
        watch_every: usize,
        count: usize,
        interval: Duration,
    ) -> Result<(BurstFrames, WatchFrames), BackendError> {
        let (out, watch_out, watch_frame_counter) = {
        // 计数器先拷贝为局部：core 借用 self 期间不能触碰 self 字段
        let mut watch_frame_counter = self.watch_frame_counter;
        let start = Instant::now();
        let mut core = self.core()?;
        let mut out = Vec::with_capacity(count);
        let mut watch_out: Vec<Vec<Vec<u8>>> = Vec::new();
        // 帧节拍：读耗时超过间隔时，截止时刻重锚到"当前 + 间隔"，不追赶旧截止——
        // 旧实现超期后沿用旧截止连续快速读取，批内间隔忽快忽慢
        // 区域校验提升到突发级一次预计算：memory_regions() 每次调用会构造区域表，
        // 放在每帧每块里以 ~1ms/块 的开销拖垮采样节拍（真机实测 4 通道仅 443Hz）
        let lens: Vec<usize> = blocks
            .iter()
            .map(|(addr, len)| {
                match core.memory_regions().find(|r| r.contains(*addr)) {
                    Some(r) => {
                        let avail = (r.address_range().end - addr) as usize;
                        if avail < *len {
                            return Err(BackendError::Transfer(format!(
                                "采样范围 0x{addr:08x}+{len}B 越出区域末尾（仅剩 {avail}B），已拒绝下发"
                            )));
                        }
                        Ok(*len)
                    }
                    None if (PPB_LO..PPB_HI).contains(addr)
                        || (PERIPH_LO..PERIPH_HI).contains(addr)
                        || (EXT_RAM_LO..EXT_RAM_HI).contains(addr) =>
                    {
                        let hi = if (PPB_LO..PPB_HI).contains(addr) {
                            PPB_HI
                        } else if (PERIPH_LO..PERIPH_HI).contains(addr) {
                            PERIPH_HI
                        } else {
                            EXT_RAM_HI
                        };
                        let avail = (hi - addr) as usize;
                        if avail < *len {
                            return Err(BackendError::Transfer(format!(
                                "采样范围 0x{addr:08x}+{len}B 越出白名单区末尾（仅剩 {avail}B），已拒绝下发"
                            )));
                        }
                        Ok(*len)
                    }
                    None => Err(BackendError::Transfer(format!(
                        "采样地址 0x{addr:08x} 不在任何已映射内存区域内，已拒绝下发"
                    ))),
                }
            })
            .collect::<Result<Vec<_>, BackendError>>()?;
        // 同步校验监视插帧块地址范围，防止未映射监视地址在突发内触发 AP FAULT
        let watch_valid: Vec<bool> = watch_blocks
            .iter()
            .map(|(waddr, wlen)| {
                if *wlen == 0 {
                    return false;
                }
                if let Some(r) = core.memory_regions().find(|r| r.contains(*waddr)) {
                    (r.address_range().end - *waddr) as usize >= *wlen
                } else if (PPB_LO..PPB_HI).contains(waddr) {
                    (PPB_HI - *waddr) as usize >= *wlen
                } else if (PERIPH_LO..PERIPH_HI).contains(waddr) {
                    (PERIPH_HI - *waddr) as usize >= *wlen
                } else if (EXT_RAM_LO..EXT_RAM_HI).contains(waddr) {
                    (EXT_RAM_HI - *waddr) as usize >= *wlen
                } else {
                    false
                }
            })
            .collect();
        let mut due = start;
        for _i in 0..count {
            // 混合节拍（同引擎外层循环）：粗睡到临近 + 末段忙等——
            // Windows thread::sleep 粒度 ~1-2ms，纯 sleep 无法覆盖亚毫秒间隔
            // （3kHz=333µs/帧在纯 sleep 下退化为 ~1ms → 只有 ~900Hz）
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
            // 帧时间戳 = 本帧读取开始时刻（样本窗口起点）。旧实现取全部块读完
            // 后的时刻，回包等待与调度延迟被混进时间戳（真机实测：Agent 时间戳
            // 间隔与 MCU tick 间隔严重错位 56ms/6ms）。注意：USB 同步收发可被
            // 阻塞数十 ms（2026-10-02 复测：单次 DAP_Transfer 发送 16ms），
            // 真实采样时刻落在 [frame_ts, frame_ts+读取耗时] 区间内。
            let frame_ts = start.elapsed();
            // 帧耗时预算 = 一个采样周期：从帧起点算起，恢复动作（冲刺读/重试/
            // 逐字读）一旦越界立即放弃降级——慢恢复只会把下一帧顶得更迟
            let frame_deadline = Instant::now() + interval;
            let mut frame = Vec::with_capacity(blocks.len());
            for (block_idx, (addr, _len)) in blocks.iter().enumerate() {
                let len = lens[block_idx];
                let addr = *addr;
                // 地址/长度合法性已在突发级预计算（见 lens），帧内直接读取。
                // 32-bit 字读在总线层面原子（无撕裂）。
                if addr.is_multiple_of(4) && len.is_multiple_of(4) && len > 0 {
                    let mut words = vec![0u32; len / 4];
                    let mut ok = core.read_32(addr, &mut words).is_ok();
                    if !ok && Instant::now() < frame_deadline {
                        // 冲刺读消耗 DAP 可能残留的队列结果，再重试一次
                        SCOPE_READ32_RETRIES.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                        let mut dummy = vec![0u32; len / 4];
                        let _ = core.read_32(addr, &mut dummy);
                        ok = core.read_32(addr, &mut words).is_ok();
                        if !ok && len > 4 && Instant::now() < frame_deadline {
                            // 大块读失败 → 降为逐字读（探测 CMSIS-DAP 固件对
                            // BlockTransfer 的大小限制）。**全有或全无**：失败
                            // 批读可能在 words 留下部分/零值，任何一字失败都
                            // 不能把残缺数据当有效值下发 → 整块记空（缺样）
                            words.iter_mut().for_each(|w| *w = 0);
                            let mut failed = false;
                            for (w_idx, slot) in words.iter_mut().enumerate() {
                                let mut w1 = [0u32; 1];
                                if core.read_32(addr + (w_idx * 4) as u64, &mut w1).is_ok() {
                                    *slot = w1[0];
                                } else {
                                    failed = true;
                                }
                            }
                            ok = !failed;
                        }
                    }
                    if ok {
                        let mut buf = Vec::with_capacity(len);
                        for w in words {
                            buf.extend_from_slice(&w.to_le_bytes());
                        }
                        frame.push(buf);
                        continue;
                    }
                    SCOPE_BLOCKS_DEGRADED.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                    frame.push(Vec::new());
                    continue;
                }
                // 非 4 对齐块（理论不出现，merge_blocks 按 4 对齐合并）：保留 8-bit
                let mut buf = vec![0u8; len];
                if len > 0 {
                    core.read_8(addr, &mut buf).map_err(Self::map_err)?;
                }
                frame.push(buf);
            }
            out.push((frame_ts, frame));
            // 监视读插帧：全局帧计数到达监视节拍时，在帧间节拍窗读监视块
            // （读耗时由网格重锚定自然吸收）；失败丢该次监视值（空字节 → 前端缺样）
            if watch_every > 0 && (watch_frame_counter + 1).is_multiple_of(watch_every as u64) {
                let mut wblocks = Vec::with_capacity(watch_blocks.len());
                for (w_idx, (waddr, wlen)) in watch_blocks.iter().enumerate() {
                    if !watch_valid.get(w_idx).copied().unwrap_or(false) {
                        wblocks.push(Vec::new());
                        continue;
                    }
                    // 4 对齐走 read_32（单事务 ~100-200µs；read_8 逐字节 ~900µs
                    // 会顶起下一帧节拍）；失败记空字节＝缺样，不塞零值假数据
                    if waddr.is_multiple_of(4) && wlen.is_multiple_of(4) && *wlen > 0 {
                        let mut words = vec![0u32; wlen / 4];
                        if core.read_32(*waddr, &mut words).is_ok() {
                            let mut buf = Vec::with_capacity(*wlen);
                            for w in words {
                                buf.extend_from_slice(&w.to_le_bytes());
                            }
                            wblocks.push(buf);
                        } else {
                            wblocks.push(Vec::new());
                        }
                    } else {
                        let mut wb = vec![0u8; *wlen];
                        if core.read_8(*waddr, &mut wb).is_ok() {
                            wblocks.push(wb);
                        } else {
                            wblocks.push(Vec::new());
                        }
                    }
                }
                watch_out.push(wblocks);
            }
            watch_frame_counter += 1;
            // 节拍推进：沿 burst 起点固定时间轴推进到下一个未来网格截止。
            // 读取迟到时跳过已失拍的网格点（不追赶连读，附加等待 =
            // 距下一网格点 ≤ interval；旧实现再等一整拍且相位漂移——真机
            // 实测 20.4ms 慢读后点间隔被拉到 21.4ms 且偏离原节拍网格）
            due += interval;
            let now = Instant::now();
            if now > due {
                let late_steps =
                    ((now - due).as_nanos() / interval.as_nanos().max(1) + 1) as u32;
                due += interval * late_steps;
            }
        }
        (out, watch_out, watch_frame_counter)
        };
        self.watch_frame_counter = watch_frame_counter;
        Ok((out, watch_out))
    }

    fn hw_breakpoint_quota(&mut self) -> Option<(usize, usize)> {
        let mut core = self.core().ok()?;
        let total = core.available_breakpoint_units().ok()? as usize;
        let used = core.hw_breakpoints().ok()?.iter().filter(|b| b.is_some()).count();
        Some((used, total))
    }

    fn read_core_register(&mut self, name: &str) -> Result<u64, BackendError> {
        use probe_rs::RegisterRole;
        let mut core = self.core()?;
        let registers = core.registers();
        let lower = name.to_lowercase();

        fn by_role(
            registers: &probe_rs::CoreRegisters,
            role: RegisterRole,
        ) -> Option<&probe_rs::CoreRegister> {
            registers
                .all_registers()
                .find(|r| r.register_has_role(role))
        }
        let reg = registers
            .core_registers()
            .find(|r| r.name().eq_ignore_ascii_case(&lower))
            .or_else(|| match lower.as_str() {
                "pc" => registers.pc(),
                "sp" => {
                    by_role(registers, RegisterRole::StackPointer).or_else(|| registers.msp())
                }
                "lr" => by_role(registers, RegisterRole::ReturnAddress),
                "xpsr" | "psr" => by_role(registers, RegisterRole::ProcessorStatus),
                _ => None,
            })
            .or_else(|| registers.other_by_name(&lower))
            .or_else(|| {
                registers
                    .all_registers()
                    .find(|r| r.name().eq_ignore_ascii_case(&lower))
            });

        let reg = reg.ok_or_else(|| BackendError::Unsupported(format!("未知寄存器 {name}")))?;
        let value: u64 = core
            .read_core_reg(reg.id())
            .map_err(Self::map_err)?;
        Ok(value)
    }
}


impl ProbeRsBackend {
    /// 地址/长度合法性预检（与同步路径 lens 逻辑同源）：越界访问会把访问端口
    /// 留在 FAULT 态，流水线与同步路径都必须先拒。
    fn check_scope_blocks(
        core: &probe_rs::Core,
        blocks: &[(u64, usize)],
    ) -> Result<(), BackendError> {
        for (addr, len) in blocks {
            let (addr, len) = (*addr, *len);
            match core.memory_regions().find(|r| r.contains(addr)) {
                Some(r) => {
                    let avail = (r.address_range().end - addr) as usize;
                    if avail < len {
                        return Err(BackendError::Transfer(format!(
                            "采样范围 0x{addr:08x}+{len}B 越出区域末尾（仅剩 {avail}B），已拒绝下发"
                        )));
                    }
                }
                None if (PPB_LO..PPB_HI).contains(&addr)
                    || (PERIPH_LO..PERIPH_HI).contains(&addr)
                    || (EXT_RAM_LO..EXT_RAM_HI).contains(&addr) =>
                {
                    let hi = if (PPB_LO..PPB_HI).contains(&addr) {
                        PPB_HI
                    } else if (PERIPH_LO..PERIPH_HI).contains(&addr) {
                        PERIPH_HI
                    } else {
                        EXT_RAM_HI
                    };
                    let avail = (hi - addr) as usize;
                    if avail < len {
                        return Err(BackendError::Transfer(format!(
                            "采样范围 0x{addr:08x}+{len}B 越出白名单区末尾（仅剩 {avail}B），已拒绝下发"
                        )));
                    }
                }
                None => {
                    return Err(BackendError::Transfer(format!(
                        "采样地址 0x{addr:08x} 不在任何已映射内存区域内，已拒绝下发"
                    )));
                }
            }
        }
        Ok(())
    }

    /// 惰性打开流水线（枚举 USB + DAP 状态探测，一次性 ~ms 级）。
    fn ensure_pipeline(&mut self) -> Result<(), BackendError> {
        if self.pipeline.is_none() {
            let serial = self.probe_serial.clone().unwrap_or_default();
            let pipeline = CmsisDapPipeline::attach(&serial)
                .map_err(|e| BackendError::Transfer(format!("流水线初始化失败: {e}")))?;
            crate::log_line(format!("[pipeline] 就绪：depth={}", pipeline.depth()));
            self.pipeline = Some(pipeline);
        }
        Ok(())
    }

    /// scope_stream_start 实现：校验（缓存）→ 构建帧 → 启动常驻发送线程。
    fn stream_start(
        &mut self,
        blocks: &[(u64, usize)],
        watch_blocks: &[(u64, usize)],
        watch_every: u64,
        interval: std::time::Duration,
    ) -> Result<(), BackendError> {
        // 合法性预检（配置不变时跳过——core() 重附 ~1.7ms 是边界开销主项）
        let block_set: Vec<(u64, usize)> = blocks.to_vec();
        if self.validated_blocks.as_deref() != Some(block_set.as_slice()) {
            {
                let core = self.core()?;
                Self::check_scope_blocks(&core, blocks)?;
            }
            self.validated_blocks = Some(block_set);
        }
        if watch_every > 0 && !watch_blocks.is_empty() {
            let core = self.core()?;
            Self::check_scope_blocks(&core, watch_blocks)?;
        }
        self.ensure_pipeline()?;
        let pipeline = self.pipeline.as_mut().unwrap();
        let frame = pipeline
            .build_frame_ex(blocks, false)
            .ok_or_else(|| BackendError::Transfer("示波帧超出 DAP 包大小限制".into()))?;
        let watch_frame = if watch_every > 0 && !watch_blocks.is_empty() {
            Some(
                pipeline
                    .build_frame_ex(watch_blocks, false)
                    .ok_or_else(|| BackendError::Transfer("监视帧超出 DAP 包大小限制".into()))?,
            )
        } else {
            None
        };
        pipeline.start_stream(crate::cmsisdap_pipeline::StreamPlan {
            frame,
            watch_every,
            watch_frame,
            interval,
        })
    }
}
