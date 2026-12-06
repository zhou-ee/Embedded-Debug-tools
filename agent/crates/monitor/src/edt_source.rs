//! EDT Scope Stream 数据源（docs/protocol-scope-stream.md v1）。
//!
//! RTT 多通道主机轮询器 + 帧解码状态机。经现有 `DebugBackend` 批量读目标
//! RAM——openocd attach 与 probe-rs 直连双后端通用。
//! 优先使用 EDT_SCOPE / EDT_LOG 命名通道，兼容 buffer 0 的混合帧流。
//! 同一个物理通道只有一个读指针和解码器，不能由 scope/log 分别消费。
//! CONFIG 声明通道的目标变量地址，SCOPE 按地址匹配 scope_targets；
//! 界面增删或重排不会改变通道含义。LOG 帧 → Event::Log 直通前端。

use debug_core::DebugBackend;
use std::time::{Duration, Instant};

pub const SYNC0: u8 = 0xA5;
pub const SYNC1: u8 = 0x5A;
pub const TYPE_SCOPE: u8 = 0x01;
pub const TYPE_CONFIG: u8 = 0x02;
pub const TYPE_LOG: u8 = 0x04;
pub const TYPE_SCOPE_INDEXED: u8 = 0x05;
pub const TYPE_SCOPE_RAW: u8 = 0x06;
pub const TYPE_SCOPE_BATCH: u8 = 0x07;
pub const TYPE_SELECT: u8 = 0x10;
pub const TYPE_CONTROL_ERROR: u8 = 0x11;
/// 主机保活心跳（主机→下位机）：RTT 与 UART 下行链路统一语义。
/// 目标侧超过 3 拍无任何下行帧（心跳/SELECT）即判定主机断连，
/// 停止采样并完全静默，收到 SELECT/心跳即恢复。
pub const TYPE_HEARTBEAT: u8 = 0x12;
pub const SCOPE_BATCH_SLOTS: usize = 4;
pub const MAX_PAYLOAD: usize = 1024;
pub const MAX_SAMPLE_RATE_HZ: u32 = 1000;
pub const DEFAULT_RTT_READ_LIMIT_BYTES: usize = 128;

pub fn is_valid_rtt_read_limit(bytes: usize) -> bool {
    (4..=256).contains(&bytes) && bytes.is_multiple_of(4)
}

pub(super) fn clamp_sample_rate_hz(rate_hz: u32) -> u32 {
    rate_hz.clamp(1, MAX_SAMPLE_RATE_HZ)
}

pub(super) fn snap_rtt_sample_rate_hz(rate_hz: f64) -> u32 {
    // 所有档位都整除 1 kHz 的固件时基。等距时 min_by 取较低档。
    [100, 200, 500, 1000]
        .into_iter()
        .min_by(|&a, &b| {
            (rate_hz - f64::from(a))
                .abs()
                .total_cmp(&(rate_hz - f64::from(b)).abs())
        })
        .expect("RTT sample rates are non-empty")
}

/// CONFIG v1 uses byte 5 = 1, byte 6 = 4, and a u32 address per f32 channel.
/// Byte 7 identifies the transport's sample format: one for RTT and zero for UART.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StreamConfig {
    pub channel_count: usize,
    pub rate_hz: u32,
    pub addresses: Option<Vec<u32>>,
    pub sizes: Vec<u32>,
    pub generation: Option<u32>,
    pub batched: bool,
}

impl StreamConfig {
    pub fn parse(payload: &[u8]) -> Result<Self, &'static str> {
        if payload.len() < 5 || payload[0] > 8 {
            return Err("invalid channel count/header");
        }
        let channel_count = usize::from(payload[0]);
        let rate_hz = u32::from_le_bytes(payload[1..5].try_into().unwrap());
        if !(1..=1_000_000).contains(&rate_hz) {
            return Err("invalid sample rate");
        }
        let mut sizes = vec![4; channel_count];
        let mut generation = None;
        let addresses = match payload.get(5).copied().unwrap_or(0) {
            0 if channel_count > 0 && (payload.len() == 5 || payload.len() == 8) => None,
            1 if payload.len() == 8 + 4 * channel_count
                && channel_count > 0
                && payload[6] == 4
                && payload[7] <= 1 =>
            {
                let (entries, _) = payload[8..].as_chunks::<4>();
                Some(entries.iter().copied().map(u32::from_le_bytes).collect())
            }
            2 if payload.len() == 12 + 8 * channel_count && payload[6] == 8 && payload[7] <= 1 => {
                generation = Some(u32::from_le_bytes(payload[8..12].try_into().unwrap()));
                sizes.clear();
                let mut addresses = Vec::with_capacity(channel_count);
                let (entries, _) = payload[12..].as_chunks::<8>();
                for entry in entries {
                    let addr = u32::from_le_bytes(entry[..4].try_into().unwrap());
                    let size = u32::from_le_bytes(entry[4..].try_into().unwrap());
                    if addr == 0
                        || !matches!(size, 1 | 2 | 4 | 8)
                        || addr.checked_add(size).is_none()
                    {
                        return Err("invalid channel address/size");
                    }
                    addresses.push(addr);
                    sizes.push(size);
                }
                Some(addresses)
            }
            _ => return Err("unsupported or incomplete channel address map"),
        };
        let batched = addresses.is_some() && payload[7] == 1;
        Ok(Self {
            channel_count,
            rate_hz,
            addresses,
            sizes,
            generation,
            batched,
        })
    }
}

pub fn selection_frame(generation: u32, rate_hz: u32, targets: &[(u32, u32)]) -> Vec<u8> {
    let mut payload = vec![1, targets.len() as u8, 0, 0];
    payload.extend(generation.to_le_bytes());
    payload.extend(clamp_sample_rate_hz(rate_hz).to_le_bytes());
    for (addr, size) in targets {
        payload.extend(addr.to_le_bytes());
        payload.extend(size.to_le_bytes());
    }
    let mut frame = vec![SYNC0, SYNC1, TYPE_SELECT, generation as u8];
    frame.extend((payload.len() as u16).to_le_bytes());
    frame.extend(payload);
    frame.extend(crc16(&frame[2..]).to_le_bytes());
    frame
}

/// 主机保活心跳帧（零载荷）：SYNC/TYPE=0x12/SEQ/LEN=0/CRC。
/// RTT 与 UART 下行同帧同语义（链路行为统一）。
pub fn heartbeat_frame(seq: u8) -> Vec<u8> {
    let mut frame = vec![SYNC0, SYNC1, TYPE_HEARTBEAT, seq];
    frame.extend(0u16.to_le_bytes());
    frame.extend(crc16(&frame[2..]).to_le_bytes());
    frame
}

#[derive(Debug)]
pub struct Frame {
    pub kind: u8,
    pub seq: u8,
    pub payload: Vec<u8>,
}

const CRC16_MCRF4XX_TABLE: [u16; 256] = {
    let mut table = [0u16; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut c = i as u16;
        let mut bit = 0;
        while bit < 8 {
            c = if c & 1 != 0 {
                (c >> 1) ^ 0x8408
            } else {
                c >> 1
            };
            bit += 1;
        }
        table[i] = c;
        i += 1;
    }
    table
};

/// CRC-16/MCRF4XX（初值 0xFFFF，反射多项式 0x8408），与 PYRo `pyro_crc` 完全一致。
pub fn crc16(data: &[u8]) -> u16 {
    let mut c: u16 = 0xFFFF;
    for &b in data {
        let idx = ((c ^ u16::from(b)) & 0x00FF) as usize;
        c = (c >> 8) ^ CRC16_MCRF4XX_TABLE[idx];
    }
    c
}

/// 帧解码状态机：SYNC 扫描 → 定长头 → LEN 校验（防坏帧巨型分配）→ CRC。
#[derive(Default, Clone)]
pub struct FrameDecoder {
    buf: Vec<u8>,
    pub bad_frames: u32,
}

impl FrameDecoder {
    pub fn new() -> Self {
        Self {
            buf: Vec::new(),
            bad_frames: 0,
        }
    }

    pub fn feed(&mut self, data: &[u8]) -> Vec<Frame> {
        self.buf.extend_from_slice(data);
        let mut out = Vec::new();
        loop {
            let sync = match find_sync(&self.buf) {
                Some(i) => i,
                None => {
                    // SYNC 可能被两个 RAM/串口读取拆开；保留尾部的第一个字节。
                    let partial = self.buf.last() == Some(&SYNC0);
                    self.buf.clear();
                    if partial {
                        self.buf.push(SYNC0);
                    }
                    break;
                }
            };
            if sync > 0 {
                self.buf.drain(..sync);
            }
            if self.buf.len() < 6 {
                break; // 头不完整，等更多数据
            }
            let kind = self.buf[2];
            let seq = self.buf[3];
            let len = u16::from_le_bytes([self.buf[4], self.buf[5]]) as usize;
            if len > MAX_PAYLOAD {
                self.bad_frames += 1;
                self.buf.drain(..2); // 坏 LEN：跳过 SYNC 继续扫
                continue;
            }
            let total = 6 + len + 2;
            if self.buf.len() < total {
                break; // 帧未收全
            }
            let crc_expect = u16::from_le_bytes([self.buf[6 + len], self.buf[7 + len]]);
            let crc_actual = crc16(&self.buf[2..6 + len]);
            if crc_expect != crc_actual {
                self.bad_frames += 1;
                self.buf.drain(..2);
                continue;
            }
            out.push(Frame {
                kind,
                seq,
                payload: self.buf[6..6 + len].to_vec(),
            });
            self.buf.drain(..total);
        }
        // 缓冲防失控（极端坏流时丢弃最老数据）
        if self.buf.len() > 64 * 1024 {
            self.buf.drain(..self.buf.len() - 4096);
        }
        out
    }
}

fn find_sync(buf: &[u8]) -> Option<usize> {
    if buf.len() < 2 {
        return None;
    }
    buf.windows(2).position(|w| w[0] == SYNC0 && w[1] == SYNC1)
}

const RTT_CB_SIGNATURE: &[u8; 16] = b"SEGGER RTT\0\0\0\0\0\0";

/// 校验已知控制块地址处的 "SEGGER RTT" 签名（O(1) 探测，避免全 RAM 扫描）。
pub fn verify_control_block(backend: &mut dyn DebugBackend, addr: u64) -> Option<u64> {
    let bytes = read_exact(backend, addr, RTT_CB_SIGNATURE.len()).ok()?;
    (bytes.as_slice() == RTT_CB_SIGNATURE).then_some(addr)
}

/// 优先按 ELF 提供的 `_SEGGER_RTT` 地址校验（支持 DTCMRAM/RAM_D1/CCM 等任意 RAM 段且零扫描开销），
/// 未提供或未命中时退化扫描 `0x2000_0000` 起始最多 128 KB SRAM（遇到硬件 RAM 末尾读错即停）。
pub fn find_control_block_with_hint(
    backend: &mut dyn DebugBackend,
    hint: Option<u32>,
) -> Option<u64> {
    if let Some(addr) = hint {
        if let Some(found) = verify_control_block(backend, u64::from(addr)) {
            return Some(found);
        }
    }
    find_control_block(backend, 0x2000_0000, 0x2_0000)
}

/// 在 RAM 中扫描 "SEGGER RTT" 签名（批量读，限制扫描预算）。
pub fn find_control_block(backend: &mut dyn DebugBackend, base: u64, size: u64) -> Option<u64> {
    let sig = RTT_CB_SIGNATURE;
    let chunk = 256usize;
    let mut addr = base;
    let end = base.checked_add(size)?;
    let mut tail = Vec::new();
    while addr < end {
        let n = chunk.min((end - addr) as usize);
        // **批量读**：一条 Tcl 命令读整块（逐字 read_u32 = 2048 次往返/轮，
        // 高频命令洪泛会触发 openocd 断连）
        let bytes = read_exact(backend, addr, n).ok()?;
        let start = addr - tail.len() as u64;
        tail.extend(bytes);
        if let Some(pos) = tail.windows(sig.len()).position(|w| w == sig) {
            return Some(start + pos as u64);
        }
        if tail.len() > sig.len() - 1 {
            tail.drain(..tail.len() - (sig.len() - 1));
        }
        addr += n as u64;
    }
    None
}

#[derive(Clone)]
struct PendingRttAck {
    prev_rd: u32,
    next_rd: u32,
    data: Vec<u8>,
    attempted: bool,
}

/// One physical RTT up channel.
#[derive(Default, Clone)]
pub struct RttChannel {
    pub buf_addr: u32,
    pub buf_size: u32,
    pub rd_off: u32,
    pub name: String,
    pub last_seq: Option<u8>,
    pub frames_lost: u32,
    pub read_error: Option<String>,
    /// 单次排空超过 25ms 的次数（观测背压；不写 stderr——管道关闭会 panic）。
    pub slow_drains: u32,
    pub backlog_bytes: u32,
    pub peak_backlog_bytes: u32,
    pub max_drain_us: u64,
    /// RdOff 归零待裁决（poller 用下行会话证据判定后清除或判重启）。
    pub rd_zero: bool,
    /// 本轮快照的 WrOff（drain 使用）。
    cur_wr: u32,
    prefetched: Vec<u8>,
    pending_ack: Option<PendingRttAck>,
    descriptor: u64,
    decoder: FrameDecoder,
}

impl RttChannel {
    pub fn bad_frames(&self) -> u32 {
        self.decoder.bad_frames
    }

    fn pending_wrap_ack_attempted(&self) -> bool {
        self.pending_ack
            .as_ref()
            .is_some_and(|pending| pending.attempted && pending.next_rd == 0)
    }
}

fn read_exact(backend: &mut dyn DebugBackend, addr: u64, len: usize) -> Result<Vec<u8>, String> {
    let bytes = backend.read_bytes(addr, len).map_err(|e| e.to_string())?;
    if bytes.len() != len {
        return Err(format!(
            "RTT short read @{addr:#x}: expected {len}, got {}",
            bytes.len()
        ));
    }
    Ok(bytes)
}

impl RttChannel {
    fn config(cb: u64, idx: usize, backend: &mut dyn DebugBackend) -> Result<Option<Self>, String> {
        let base = cb
            .checked_add(24 + idx as u64 * 24)
            .ok_or("RTT address overflow")?;
        let desc = read_exact(backend, base, 24)?;
        let word = |off| u32::from_le_bytes(desc[off..off + 4].try_into().unwrap());
        let buf_addr = word(4);
        if buf_addr == 0 {
            return Ok(None);
        }
        let size = word(8);
        let wr = word(12);
        let rd = word(16);
        if !(2..=65536).contains(&size)
            || wr >= size
            || rd >= size
            || buf_addr.checked_add(size).is_none()
        {
            return Err(format!(
                "RTT invalid channel {idx}: buffer={buf_addr:#x} size={size} wr={wr} rd={rd}"
            ));
        }
        let name = if word(0) != 0 {
            let b = read_exact(backend, u64::from(word(0)), 24)?;
            String::from_utf8_lossy(&b[..b.iter().position(|b| *b == 0).unwrap_or(b.len())])
                .into_owned()
        } else {
            String::new()
        };
        Ok(Some(Self {
            buf_addr,
            buf_size: size,
            rd_off: rd,
            name,
            descriptor: base,
            ..Self::default()
        }))
    }

    /// 读快照并做游标一致性检查。RdOff 归零（宿主游标非零）有两种解释：
    /// 目标重启（下行 WrOff 同时被清零）或外部消费者恰好消费到环尾回绕
    /// （下行 WrOff 不受影响）——归零本身不足以裁决，置 rd_zero 交由
    /// poller 用下行通道会话证据判定；期间不读环、不 ACK。
    fn snapshot(
        &mut self,
        backend: &mut dyn DebugBackend,
        prefetch_limit: Option<usize>,
    ) -> Result<(), String> {
        self.read_error = None;
        self.rd_zero = false;
        self.prefetched.clear();
        let offsets_addr = self.descriptor + 12;
        let (ack, pending_marked_attempted) = match self.pending_ack.as_mut() {
            // After an ambiguous reply, observe the real RdOff before deciding
            // whether the previous acknowledgement reached the target. Never
            // mark attempted if no request can be sent on a disconnected link.
            Some(pending)
                if !pending.attempted && prefetch_limit.is_some() && backend.is_connected() =>
            {
                pending.attempted = true;
                (Some(pending.next_rd), true)
            }
            _ => (None, false),
        };
        let prefetched = prefetch_limit.map_or(Ok(None), |limit| {
            backend.read_rtt_snapshot(
                offsets_addr,
                u64::from(self.buf_addr),
                self.buf_size,
                self.rd_off,
                limit,
                ack,
            )
        });
        let offsets = match prefetched {
            Ok(Some(snapshot)) => {
                self.prefetched = snapshot.data;
                Ok((snapshot.wr_off, snapshot.rd_off, snapshot.acknowledged))
            }
            Ok(None) => {
                if pending_marked_attempted {
                    if let Some(pending) = self.pending_ack.as_mut() {
                        pending.attempted = false;
                    }
                }
                read_exact(backend, offsets_addr, 8).map(|data| {
                    (
                        u32::from_le_bytes(data[..4].try_into().unwrap()),
                        u32::from_le_bytes(data[4..].try_into().unwrap()),
                        false,
                    )
                })
            }
            Err(error) => {
                if pending_marked_attempted
                    && matches!(error, debug_core::BackendError::NotConnected)
                {
                    if let Some(pending) = self.pending_ack.as_mut() {
                        pending.attempted = false;
                    }
                }
                Err(error.to_string())
            }
        };
        let (wr, rd, acknowledged) = match offsets {
            Ok(offsets) => offsets,
            Err(error) => {
                // 读不到快照就无法判定会话状态，与块读取同级软失败，下轮重试
                self.read_error = Some(error);
                return Ok(());
            }
        };
        let size = self.buf_size;
        // WrOff/RdOff are bounded offsets, not unbounded counters. Never recover
        // a corrupt offset by modulo: it could turn into a multi-gigabyte read.
        if wr >= size || rd >= size {
            return Err(format!("RTT invalid offsets: wr={wr} rd={rd} size={size}"));
        }
        self.cur_wr = wr;
        if rd != self.rd_off {
            if !acknowledged {
                self.prefetched.clear();
                if rd == 0 {
                    self.rd_zero = true;
                    return Ok(());
                }
            }
            // 前移或外部消费者跨环尾回绕（数值变小但非零）：跟随其游标，
            // 交叠部分交由 CRC 过滤，不做重建。
            self.rd_off = rd;
        }
        Ok(())
    }

    /// 按快照分块排空环形缓冲，逐块确认并解码。
    /// 硬错误已在 snapshot 报出；这里的读/ACK 失败均为软错误（read_error）。
    fn drain(
        &mut self,
        backend: &mut dyn DebugBackend,
        read_limit: usize,
        started: Instant,
        pipeline_ack: bool,
    ) -> Vec<Frame> {
        if self.read_error.is_some() {
            // Without a fresh cursor snapshot, earlier offsets may refer to a
            // previous target state. Leave RdOff alone and retry next poll.
            return Vec::new();
        }
        let wr = self.cur_wr;
        let size = self.buf_size;
        let mut avail = (wr + size - self.rd_off) % size;
        self.backlog_bytes = avail;
        self.peak_backlog_bytes = self.peak_backlog_bytes.max(avail);
        let mut frames = Vec::new();
        let confirmed = self.pending_ack.take().filter(|pending| {
            if pending.next_rd == self.rd_off {
                return true;
            }
            // If a foreign consumer moved RdOff strictly past our already-read
            // [prev_rd..next_rd) block while WrOff stays ahead of RdOff, keep
            // the bytes we already read instead of dropping them silently.
            let advanced = (self.rd_off + size - pending.prev_rd) % size;
            let pending_len = pending.data.len() as u32;
            advanced > pending_len && advanced + avail < size
        });
        let active = avail != 0 || confirmed.is_some();
        if let Some(pending) = confirmed {
            frames.extend(self.decoder.feed(&pending.data));
        }
        let mut prefetched = std::mem::take(&mut self.prefetched);
        while avail > 0 {
            let contiguous = avail.min(size - self.rd_off) as usize;
            let block = if prefetched.is_empty() {
                backend.read_rtt_block(
                    u64::from(self.buf_addr) + u64::from(self.rd_off),
                    contiguous,
                    avail as usize,
                    read_limit,
                )
            } else {
                Ok(std::mem::take(&mut prefetched))
            };
            let data = match block {
                Ok(data) => data,
                Err(error) => {
                    self.read_error = Some(error.to_string());
                    break;
                }
            };
            if data.is_empty() || data.len() > contiguous {
                self.read_error = Some("RTT read crossed the available ring block".into());
                break;
            }
            let seg = data.len() as u32;
            let rd = (self.rd_off + seg) % size;
            // Keep at most the last group pending. Under pressure, release
            // even the final group immediately to maximize free ring space.
            if pipeline_ack && avail == seg && self.backlog_bytes < size / 2 {
                self.pending_ack = Some(PendingRttAck {
                    prev_rd: self.rd_off,
                    next_rd: rd,
                    data,
                    attempted: false,
                });
                break;
            }
            // Release space after each delivered block, including when the
            // backend groups several reads into one delivery.
            if let Err(error) = backend.write_u32(self.descriptor + 16, rd) {
                self.read_error = Some(format!("RTT ACK failed: {error}"));
                break;
            }
            self.rd_off = rd;
            frames.extend(self.decoder.feed(&data));
            avail -= seg;
        }
        // On a later error, previously ACKed frames still reach the engine and
        // a partial frame remains in the decoder for the next successful read.
        if active {
            let elapsed = started.elapsed();
            self.max_drain_us = self.max_drain_us.max(elapsed.as_micros() as u64);
            if elapsed >= Duration::from_millis(25) {
                self.slow_drains = self.slow_drains.saturating_add(1);
            }
        }
        for frame in &frames {
            // CONFIG 与示波数据共用帧序号，只有 LOG 使用独立序号。
            if frame.kind == TYPE_LOG {
                continue;
            }
            if let Some(prev) = self.last_seq {
                let delta = frame.seq.wrapping_sub(prev.wrapping_add(1));
                if delta < 0x80 {
                    self.frames_lost = self.frames_lost.saturating_add(u32::from(delta));
                }
            }
            self.last_seq = Some(frame.seq);
        }
        frames
    }

    /// Write the complete control frame before publishing WrOff. Partial or
    /// failed writes stay invisible to the target; the next retry overwrites
    /// them. Usable with a detached channel copy (source switched away, poller
    /// destroyed): the descriptor is re-read on every attempt, so a live target
    /// consuming the ring concurrently stays consistent.
    /// 返回 Some(发布后的 WrOff) = 已写入；None = 下行缓冲放不下。
    pub fn send_down(
        &mut self,
        backend: &mut dyn DebugBackend,
        frame: &[u8],
    ) -> Result<Option<u32>, String> {
        let offsets = read_exact(backend, self.descriptor + 12, 8)?;
        let wr = u32::from_le_bytes(offsets[..4].try_into().unwrap());
        let rd = u32::from_le_bytes(offsets[4..].try_into().unwrap());
        if wr >= self.buf_size || rd >= self.buf_size {
            return Err("RTT control offsets invalid".into());
        }
        let available = (rd + self.buf_size - wr - 1) % self.buf_size;
        if frame.len() > available as usize {
            return Ok(None);
        }
        let first = frame.len().min((self.buf_size - wr) as usize);
        backend
            .write_bytes(u64::from(self.buf_addr + wr), &frame[..first])
            .map_err(|e| e.to_string())?;
        if first < frame.len() {
            backend
                .write_bytes(u64::from(self.buf_addr), &frame[first..])
                .map_err(|e| e.to_string())?;
        }
        let published = (wr + frame.len() as u32) % self.buf_size;
        backend
            .write_u32(self.descriptor + 12, published)
            .map_err(|e| e.to_string())?;
        Ok(Some(published))
    }
}

pub struct RttPoller {
    pub cb_addr: u64,
    pub scope: RttChannel,
    pub log: Option<RttChannel>,
    pub control: Option<RttChannel>,
    /// 下行 EDT_CTRL WrOff 基线。下行通道由宿主独占写入，等于免费的
    /// 会话代次计数器：目标重启清零它，外部消费者（只读上行）不影响它。
    /// RdOff 归零时以此裁决"重启 vs 外部消费者回绕"。
    pub control_last_wr: Option<u32>,
    /// 裁决确认目标重启。scope 通道路径直接返回 Err 前置位；日志通道
    /// 路径在示波数据已确认后置位——引擎交付完本轮帧再重建，不丢帧。
    pub restart: bool,
    next_log_poll: Instant,
    pub log_error: Option<String>,
    read_limit: usize,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SessionEvidence {
    Intact,
    Reset,
    Inconclusive,
}

/// 下行通道 WrOff 会话证据裁决：
/// - `Intact`：下行 WrOff 与非零会话基线一致（目标未重启，属外部回绕或本端确认）
/// - `Reset`：下行 WrOff 与非零会话基线不符（确认目标已重启）
/// - `Inconclusive`：无下行通道，或基线缺失/恰回绕至 0，不足以单凭下行通道判定
fn down_session_evidence(
    control: Option<&RttChannel>,
    expected: Option<u32>,
    backend: &mut dyn DebugBackend,
) -> Result<SessionEvidence, String> {
    let Some(control) = control else {
        return Ok(SessionEvidence::Inconclusive);
    };
    let Some(expected) = expected.filter(|&w| w != 0) else {
        return Ok(SessionEvidence::Inconclusive);
    };
    let offsets = read_exact(backend, control.descriptor + 12, 8)?;
    let wr = u32::from_le_bytes(offsets[..4].try_into().unwrap());
    if wr >= control.buf_size {
        return Err("RTT control offsets invalid".into());
    }
    Ok(if wr == expected {
        SessionEvidence::Intact
    } else {
        SessionEvidence::Reset
    })
}

impl RttPoller {
    pub fn bad_frames(&self) -> u32 {
        self.scope
            .decoder
            .bad_frames
            .saturating_add(self.log.as_ref().map(|c| c.decoder.bad_frames).unwrap_or(0))
    }
    pub fn attach(backend: &mut dyn DebugBackend, cb_addr: u64) -> Result<Self, String> {
        let head = read_exact(backend, cb_addr, 24)?;
        if &head[..16] != b"SEGGER RTT\0\0\0\0\0\0" {
            return Err("RTT signature invalid".into());
        }
        let max_up = u32::from_le_bytes(head[16..20].try_into().unwrap()) as usize;
        let max_down = u32::from_le_bytes(head[20..24].try_into().unwrap());
        if !(1..=16).contains(&max_up) || max_down > 16 {
            return Err("RTT channel counts invalid".into());
        }
        let mut channels = Vec::new();
        for idx in 0..max_up {
            if let Some(ch) = RttChannel::config(cb_addr, idx, backend)? {
                channels.push((idx, ch));
            }
        }
        let scope_pos = channels
            .iter()
            .position(|(_, ch)| ch.name == "EDT_SCOPE")
            .or_else(|| channels.iter().position(|(idx, _)| *idx == 0))
            .ok_or("RTT scope channel unavailable")?;
        let (_, scope) = channels.remove(scope_pos);
        let log = channels
            .into_iter()
            .find(|(_, ch)| ch.name == "EDT_LOG")
            .map(|(_, ch)| ch);
        let mut control = None;
        for idx in 0..max_down as usize {
            if let Some(ch) = RttChannel::config(cb_addr + max_up as u64 * 24, idx, backend)? {
                if ch.name == "EDT_CTRL" {
                    control = Some(ch);
                    break;
                }
            }
        }
        // 下行 WrOff 基线：目标此前若收到过选择（跨宿主重连的会话），该值
        // 非零；重启清零后与本基线不一致即判重启
        let mut control_last_wr = None;
        if let Some(ctrl) = &control {
            if let Ok(offsets) = read_exact(backend, ctrl.descriptor + 12, 8) {
                let wr = u32::from_le_bytes(offsets[..4].try_into().unwrap());
                if wr < ctrl.buf_size {
                    control_last_wr = Some(wr);
                }
            }
        }
        Ok(Self {
            cb_addr,
            scope,
            log,
            control,
            control_last_wr,
            restart: false,
            next_log_poll: Instant::now(),
            log_error: None,
            read_limit: DEFAULT_RTT_READ_LIMIT_BYTES,
        })
    }

    pub(super) fn set_read_limit(&mut self, bytes: usize) {
        self.read_limit = bytes;
    }

    /// Write the complete control frame before publishing WrOff. Partial or
    /// failed writes stay invisible to the target; the next retry overwrites them.
    pub fn send_selection(
        &mut self,
        backend: &mut dyn DebugBackend,
        frame: &[u8],
    ) -> Result<bool, String> {
        match self.control.as_mut() {
            Some(ch) => {
                let published = ch.send_down(backend, frame)?;
                if let Some(wr) = published {
                    self.control_last_wr = Some(wr);
                }
                Ok(published.is_some())
            }
            None => Ok(false),
        }
    }

    pub fn poll(
        &mut self,
        backend: &mut dyn DebugBackend,
    ) -> Result<(Vec<Frame>, Vec<String>), String> {
        let scope_started = Instant::now();
        self.scope.snapshot(backend, Some(self.read_limit))?;
        if self.scope.rd_zero {
            let evidence =
                down_session_evidence(self.control.as_ref(), self.control_last_wr, backend)?;
            let session_ok = match evidence {
                SessionEvidence::Intact => true,
                SessionEvidence::Reset => false,
                // 若上一拍刚发出回绕到 RdOff=0 的流水线 ACK 且回执丢失，在缺乏
                // 明确重启反证（无 EDT_CTRL 或下行 WrOff 恰回绕为 0）时按自身 ACK 落地处理；
                // 其余场景（无在途回绕 ACK）继续保守判重启。
                SessionEvidence::Inconclusive => self.scope.pending_wrap_ack_attempted(),
            };
            if !session_ok {
                // 裁决发生在任何环内读取之前，无已确认数据可丢
                self.restart = true;
                return Err("RTT 目标已重启（RdOff 归零且下行会话证据不符），需重建会话".into());
            }
            // 外部消费者恰好回绕到 0 或本端回绕 ACK 已落地：跟随其游标，本轮照常排空
            self.scope.rd_off = 0;
            self.scope.rd_zero = false;
        }
        let pipeline_ack = backend.can_pipeline_rtt_ack();
        let mut frames = self.scope.drain(backend, self.read_limit, scope_started, pipeline_ack);
        if Instant::now() >= self.next_log_poll {
            self.next_log_poll = Instant::now() + Duration::from_millis(50);
            let mut log_frames = Vec::new();
            let mut log_failed = None;
            if let Some(log) = self.log.as_mut() {
                let log_started = Instant::now();
                match log.snapshot(backend, None) {
                    Err(error) => log_failed = Some(error),
                    Ok(()) if log.rd_zero => {
                        // 归零待裁决：本轮不排空（避免读到陈旧区），裁决后
                        // 下一轮日志节拍再取
                    }
                    Ok(()) => {
                        log_frames = log.drain(backend, self.read_limit, log_started, false);
                        if let Some(error) = log.read_error.take() {
                            self.log_error = Some(error);
                            self.next_log_poll = Instant::now() + Duration::from_secs(1);
                        }
                    }
                }
            }
            if let Some(error) = log_failed {
                self.log_error = Some(error);
                self.next_log_poll = Instant::now() + Duration::from_secs(1);
            }
            if let Some(log) = self.log.as_mut() {
                if log.rd_zero {
                    let verdict =
                        down_session_evidence(self.control.as_ref(), self.control_last_wr, backend)
                            .map(|e| e == SessionEvidence::Intact);
                    match verdict {
                        // 证据读取失败：按日志通道软失败处理——本轮已 ACK
                        // 的示波帧必须交付，裁决推迟到下一轮日志节拍
                        Err(error) => {
                            self.log_error = Some(error);
                            self.next_log_poll = Instant::now() + Duration::from_secs(1);
                        }
                        Ok(true) => {
                            log.rd_off = 0;
                            log.rd_zero = false;
                        }
                        Ok(false) => {
                            // 重启确认：示波数据已确认，不能丢——置位
                            // poller 级标志，引擎交付完本轮再重建
                            self.restart = true;
                            log.rd_zero = false;
                        }
                    }
                } else {
                    frames.append(&mut log_frames);
                }
            }
        }
        let lines = frames
            .iter()
            .filter(|f| f.kind == TYPE_LOG)
            .map(|f| String::from_utf8_lossy(&f.payload).into_owned())
            .collect();
        // RTT only delivers batched waveform data. LOG is consumed once here.
        frames.retain(|f| matches!(f.kind, TYPE_SCOPE_BATCH | TYPE_CONFIG | TYPE_CONTROL_ERROR));
        Ok((frames, lines))
    }
}

/// Relative sample clock. Indexed frames expose real missed sampling periods;
/// a delayed host poll by itself cannot create gaps or compress lost samples.
#[derive(Default)]
pub struct SampleClock {
    next: Option<f64>,
    last_index: Option<u32>,
    pub samples_lost: u64,
}
impl SampleClock {
    pub fn reconfigure(&mut self, now: f64) {
        if self.next.is_some() {
            self.next = Some(now.max(self.next.unwrap()));
            self.last_index = None;
        }
    }
    /// 只清除目标索引基准，保留时间轴位置与丢样统计：用于显式 Reset。
    /// 目标重启后索引从新基数重新计数，若整体清零时钟，首个样本的时间戳
    /// 会从时间轴当前位置倒回约 0（离线实测可倒退近 200ms）；清基准后
    /// 首个样本从原时间轴继续，保持单调。
    pub fn reset_index_base(&mut self) {
        self.last_index = None;
    }
    pub fn is_started(&self) -> bool {
        self.next.is_some()
    }
    pub fn sample(&mut self, now: f64, hz: f64, index: Option<u32>) -> Option<f64> {
        self.sample_with_index_mask(now, hz, index, u32::MAX)
    }

    pub fn batch_sample(&mut self, now: f64, hz: f64, index: u32) -> Option<f64> {
        // A 16-bit batch number and two slot bits form an 18-bit sample index.
        self.sample_with_index_mask(now, hz, Some(index), u32::from(u16::MAX) * 4 + 3)
    }

    pub fn is_duplicate_batch(&self, batch: u16) -> bool {
        self.last_index.is_some_and(|index| index / SCOPE_BATCH_SLOTS as u32 == u32::from(batch))
    }

    fn sample_with_index_mask(&mut self, now: f64, hz: f64, index: Option<u32>, index_mask: u32) -> Option<f64> {
        let dt = 1.0 / hz.max(1.0);
        let mut t = self.next.unwrap_or(now);
        if let Some(index) = index {
            if let Some(prev) = self.last_index {
                let delta = index.wrapping_sub(prev) & index_mask;
                if delta == 0 {
                    return None;
                }
                if delta <= index_mask / 2 {
                    self.samples_lost = self.samples_lost.saturating_add(u64::from(delta - 1));
                    t += f64::from(delta - 1) * dt;
                } else {
                    t = now.max(t); // Target restart: keep host timestamps monotonic.
                }
            }
            self.last_index = Some(index);
        }
        self.next = Some(t + dt);
        Some(t)
    }
}
