//! DWT 数据观察点子系统（从 lib.rs 解耦提取）。
//!
//! 职责：DWT 比较器武装/读回/归属判定/命中取样与清除。
//! 命中事件流：poll_state 先取样（pending_dwt，PPB 访问会清标志，
//! 越早越好）→ halt 边沿 on_halted 归因（DFSR.DWTTRAP 与 FUNCTION.MATCHED
//! 两信号必须都看：写命中只有前者、读命中只有后者）→ Log + 重武装。
//! 硬件注意：**FUNCTION 读回不保留 DATAVSIZE（bit11:10 只写）**，
//! 归属判定只比稳定字段（COMP+MASK+bits[3:0]）。

use crate::*;

pub(crate) const DEMCR: u64 = 0xE000_EDFC; // bit24 TRCENA
pub(crate) const DWT_COMP: u64 = 0xE000_1020; // COMP[n] = +0x10*n
pub(crate) const DWT_MASK: u64 = 0xE000_1024;
pub(crate) const DWT_FUNCTION: u64 = 0xE000_1028; // bit24 MATCHED
/// DATAVSIZE=0b10（4 字节），FUNCTION=0b0110（数据地址观察点，读或写触发停机）。
/// 真机实测（G431）：0b0110 读写都停机；原用的 0b0111 只对写触发，且按
/// ARMv7-M 属保留编码；0b0011/0b0100 只置 MATCHED 不停机（ITM 数据追踪语义）；
/// 0b0101 只对写停机。
pub(crate) const DWT_FN_DATA_RW_4B: u32 = (0b10 << 10) | 0b0110;
/// ARMv8-M (DWTv2, M23/M33/M55/M85)：DATAVSIZE=0b10(4B), ACTION=0b01(DebugEvent), MATCH=0b0110(Data R/W)。
pub(crate) const DWT_V2_FN_DATA_RW_4B: u32 = (0b10 << 10) | (0b01 << 4) | 0b0110;
const CPUID: u64 = 0xE000_ED00;

pub(crate) fn is_armv8m(backend: &mut dyn DebugBackend) -> bool {
    let cpuid = backend.read_u32(CPUID).unwrap_or(0);
    let part_no = (cpuid >> 4) & 0xFFF;
    // Cortex-M23(0xD20), M33(0xD21), M55(0xD22), M85(0xD23), M35P(0xD31)
    matches!(part_no, 0xD20..=0xD23 | 0xD31)
}

/// DWT_CTRL（0xE0001000）bits[31:28] = NUMCOMP：比较器实际数量（实现定义，
/// 并非所有 Cortex-M 都是 4 个：M0/M0+ 可能没有 DWT，M7 可达 8）。
pub(crate) const DWT_CTRL: u64 = 0xE000_1000;

/// 该芯片可用的 DWT 比较器数量（0-8）；DWT 不存在时为 0。
pub(crate) fn num_comparators(backend: &mut dyn DebugBackend) -> usize {
    let ctrl = backend.read_u32(DWT_CTRL).unwrap_or(0);
    ((ctrl >> 28) as usize).min(8)
}
pub(crate) const DFSR: u64 = 0xE000_ED30; // bit2 DWTTRAP（写 1 清除）

impl Engine {
    pub(crate) fn program_watchpoints(&mut self, addrs: &[u64]) {
        // 硬件只有 MAX_WATCHPOINTS 个比较器：入口先截断，让**本地列表长度与硬件
        // 实际能力一致**。否则超出部分既不会生效，又会让 on_halted 按 index 映射到
        // `DWT_FUNCTION + 0x10*n` 时去读根本不存在的比较器寄存器。
        // 前端已限制 4 个，此处是防直接调用 IPC 绕过。
        let addrs = if addrs.len() > MAX_WATCHPOINTS {
            let dropped = addrs.len() - MAX_WATCHPOINTS;
            self.emit(Event::Log {
                message: format!(
                    "数据观察点最多 {MAX_WATCHPOINTS} 个（DWT 比较器数量限制），已忽略多余的 {dropped} 个"
                ),
            });
            &addrs[..MAX_WATCHPOINTS]
        } else {
            addrs
        };
        // 列表一变就重置热点判定状态，避免用旧状态误报；取样值同样作废
        // （旧值对应的是改动前的武装，拿来归属会张冠李戴）
        self.hot_warned = false;
        self.last_halt_at = None;
        self.pending_dwt = None;
        self.watchpoints = addrs.to_vec();
        self.clear_owned_watchpoints();
        if addrs.is_empty() || self.backend.is_none() {
            return;
        }
        // 清掉上次命中留下的 DFSR.DWTTRAP（写 1 清除），否则刚武装后的第一次停机
        // 可能被这个陈旧标志误判成"观察点命中"
        if !self.backend.as_ref().is_some_and(|b| b.is_shared()) {
            if let Some(dfsr) = self.with_backend(|b| b.read_u32(DFSR)) {
                if dfsr & (1 << 2) != 0 {
                    self.with_backend(|b| b.write_u32(DFSR, dfsr));
                }
            }
        }
        // TRCENA：DWT 需要 DEMCR.TRCENA 才工作
        if let Some(demcr) = self.with_backend(|b| b.read_u32(DEMCR)) {
            self.with_backend(|b| b.write_u32(DEMCR, demcr | (1 << 24)));
        }
        let (comp_count, fn_value, write_mask) = self.backend.as_mut().map_or((0, DWT_FN_DATA_RW_4B, true), |b| {
            let v8 = is_armv8m(b.as_mut());
            (
                num_comparators(b.as_mut()),
                if v8 { DWT_V2_FN_DATA_RW_4B } else { DWT_FN_DATA_RW_4B },
                !v8,
            )
        });
        let mut requested = addrs.iter();
        for n in 0..comp_count {
            let Some(&addr) = requested.clone().next() else { break };
            let comp = DWT_COMP + 0x10 * n as u64;
            let mask = DWT_MASK + 0x10 * n as u64;
            let func = DWT_FUNCTION + 0x10 * n as u64;
            if self.owned_watchpoints.iter().any(|(slot, _)| *slot == n) {
                continue; // 上次释放失败，不覆盖尚未确认的槽位。
            }
            if self.with_backend(|b| b.read_u32(func)).is_some_and(|f| f & 0xF == 0) {
                let programmed = self.with_backend(|b| {
                    b.write_u32(func, 0)?;
                    b.write_u32(comp, addr as u32)?;
                    if write_mask {
                        // ARMv7-M MASK=2：匹配 4 字节区域（ARMv8-M DWT_MASK 为 RAZ/WI）
                        b.write_u32(mask, 2)?;
                    }
                    // 最后写 FUNCTION 使能（DATAVSIZE=4B，读或写触发停机）
                    b.write_u32(func, fn_value)
                }).is_some();
                if programmed {
                    self.owned_watchpoints.push((n, addr));
                    requested.next();
                }
            }
        }
        let remaining = requested.count();
        if remaining > 0 {
            self.emit(Event::Log {
                message: format!("有 {remaining} 个数据观察点未设置：空闲 DWT 比较器不足或写入失败，已保留外部调试器的配置"),
            });
        }
        // 武装结束立刻取样：**这里比 poll_state 更早**，而且越早越可能还带着匹配标志 ——
        // OpenOCD 走 Tcl，每条 PPB 访问 ~1ms，随后的 `read_watchpoints()`（8 次读）
        // 足以把标志清掉（真机实测：probe-rs 能撑到 poll_state，OpenOCD 撑不到）。
        // 没有武装任何观察点时清空，避免留下无关的取样值。
        self.pending_dwt = if self.owned_watchpoints.is_empty() {
            None
        } else {
            Some(self.sample_dwt())
        };
    }


    pub(crate) fn sample_dwt(&mut self) -> (u32, Vec<u32>) {
        let dfsr = self.with_backend(|b| b.read_u32(DFSR)).unwrap_or(0);
        let mut fns = vec![0; MAX_WATCHPOINTS];
        for (slot, _) in self.owned_watchpoints.clone() {
            fns[slot] = self.with_backend(|b| b.read_u32(DWT_FUNCTION + 0x10 * slot as u64))
                .unwrap_or(0);
        }
        (dfsr, fns)
    }


    pub(crate) fn dwt_looks_hit(dfsr: u32, fns: &[u32]) -> bool {
        dfsr & (1 << 2) != 0 || fns.iter().any(|v| v & (1 << 24) != 0)
    }


    pub(crate) fn read_watchpoints(&mut self) -> Vec<u64> {
        let comp_count = self
            .backend
            .as_mut()
            .map_or(0, |b| num_comparators(b.as_mut()));
        let mut out = Vec::new();
        for n in 0..comp_count {
            let func = self.with_backend(|b| b.read_u32(DWT_FUNCTION + 0x10 * n as u64));
            let comp = self.with_backend(|b| b.read_u32(DWT_COMP + 0x10 * n as u64));
            if let (Some(f), Some(c)) = (func, comp) {
                if f & 0xF != 0 {
                    out.push(c as u64);
                }
            }
        }
        out
    }


    pub(crate) fn watchpoint_is_ours(backend: &mut dyn DebugBackend, slot: usize, addr: u64) -> Result<bool, BackendError> {
        let offset = 0x10 * slot as u64;
        let v8 = is_armv8m(backend);
        let comp = backend.read_u32(DWT_COMP + offset)?;
        let function = backend.read_u32(DWT_FUNCTION + offset)?;
        if v8 {
            return Ok(comp as u64 == addr && (function & 0x3F) == (DWT_V2_FN_DATA_RW_4B & 0x3F));
        }
        let mask = backend.read_u32(DWT_MASK + offset)?;
        // 归属判定只比**读回稳定字段**：COMP 地址 + MASK + FUNCTION bits[3:0]。
        // **硬件 FUNCTION 读回不保留 DATAVSIZE（bit11:10 只写）**——STM32G431
        // 实测：写 0x806 读回 0x06（未命中）/ 0x01000006（命中含 MATCHED）。
        // 旧实现比完整写入值 → is_ours 恒 false → 清除被当"外部调试器槽位"
        // 跳过 → 观察点永久武装无法清除（V1.2.49 实装实测踩中）。
        // MATCHED（bit24）与 LNK1ENA（bit9）为硬件状态位，不参与比较。
        Ok(comp as u64 == addr && mask == 2 &&
            function & 0xF == (DWT_FN_DATA_RW_4B & 0xF))
    }


    pub(crate) fn clear_owned_watchpoints(&mut self) {
        let owned = std::mem::take(&mut self.owned_watchpoints);
        if let Some(backend) = self.backend.as_mut() {
            for (slot, addr) in owned {
                match Self::watchpoint_is_ours(backend.as_mut(), slot, addr) {
                    Ok(true) => {
                        if backend.write_u32(DWT_FUNCTION + 0x10 * slot as u64, 0).is_err() {
                            self.owned_watchpoints.push((slot, addr));
                        }
                    }
                    Ok(false) => {} // 外部调试器已更改该槽位，归属已经转移。
                    Err(_) => self.owned_watchpoints.push((slot, addr)),
                }
            }
        } else {
            self.owned_watchpoints = owned;
        }
    }

}