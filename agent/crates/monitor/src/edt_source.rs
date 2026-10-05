//! EDT Scope Stream 数据源（docs/protocol-scope-stream.md v1）。
//!
//! RTT 多通道主机轮询器 + 帧解码状态机。经现有 `DebugBackend` 批量读目标
//! RAM——openocd attach 与 probe-rs 直连双后端通用。
//! 通道布局（固件 edt_rtt.c）：Up[1]=EDT_SCOPE（示波帧）、Up[2]=EDT_LOG
//! （日志文本帧）、Down[1]=EDT_CMD（保留）；Up[0] 为官方保留 Terminal 缓冲
//! （ConfigUpBuffer 对 index 0 刻意不改名/不换缓冲，业务从 index 1 起）。
//! 解出的 SCOPE 帧按通道顺序映射 scope_targets → 与 SWD 路径相同的
//! ScopeSample 流；LOG 帧 → Event::Log 直通前端。前端零改动。

use debug_core::DebugBackend;

pub const SYNC0: u8 = 0xA5;
pub const SYNC1: u8 = 0x5A;
pub const TYPE_SCOPE: u8 = 0x01;
pub const TYPE_CONFIG: u8 = 0x02;
pub const TYPE_LOG: u8 = 0x04;
pub const MAX_PAYLOAD: usize = 1024;
/// aUp[] 业务通道索引（index 0 = 官方保留 Terminal 缓冲）
pub const UP_SCOPE_IDX: usize = 1;
pub const UP_LOG_IDX: usize = 2;

pub struct Frame {
    pub kind: u8,
    pub seq: u8,
    pub payload: Vec<u8>,
}

fn crc16_ccitt(data: &[u8]) -> u16 {
    let mut c: u16 = 0xFFFF;
    for &b in data {
        c ^= (b as u16) << 8;
        for _ in 0..8 {
            c = if c & 0x8000 != 0 { (c << 1) ^ 0x1021 } else { c << 1 };
        }
    }
    c
}

/// 帧解码状态机：SYNC 扫描 → 定长头 → LEN 校验（防坏帧巨型分配）→ CRC。
#[derive(Default)]
pub struct FrameDecoder {
    buf: Vec<u8>,
    pub bad_frames: u32,
}

impl FrameDecoder {
    pub fn new() -> Self {
        Self { buf: Vec::new(), bad_frames: 0 }
    }

    pub fn feed(&mut self, data: &[u8]) -> Vec<Frame> {
        self.buf.extend_from_slice(data);
        let mut out = Vec::new();
        loop {
            let sync = match find_sync(&self.buf) {
                Some(i) => i,
                None => {
                    self.buf.clear();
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
            let crc_expect =
                u16::from_le_bytes([self.buf[6 + len], self.buf[7 + len]]);
            let crc_actual = crc16_ccitt(&self.buf[2..6 + len]);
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

/// 在 RAM 中扫描 "SEGGER RTT" 签名（批量读，限制扫描预算）。
pub fn find_control_block(backend: &mut dyn DebugBackend, base: u64, size: u64) -> Option<u64> {
    let sig = b"SEGGER RTT";
    let chunk = 4096usize;
    let mut addr = base;
    let end = base + size;
    while addr < end {
        let n = chunk.min((end - addr) as usize);
        // **批量读**：一条 Tcl 命令读整块（逐字 read_u32 = 2048 次往返/轮，
        // 高频命令洪泛会触发 openocd 断连）
        let bytes = backend.read_bytes(addr, n).ok()?;
        if let Some(pos) = bytes.windows(10).position(|w| w == sig) {
            return Some(addr + pos as u64);
        }
        addr += n as u64;
    }
    None
}

/// 单个上行通道的主机侧状态（RTT 通道描述符镜像 + 解帧器）。
#[derive(Default)]
pub struct RttChannel {
    pub buf_addr: u32,
    pub buf_size: u32,
    pub rd_off: u32,
    pub name: String,
    pub last_seq: Option<u8>,
    pub frames_lost: u32,
    decoder: FrameDecoder,
}

impl RttChannel {
    /// 从控制块读通道描述符（aUp[idx]：name(4) buf(4) size(4) wr(4) rd(4) flags(4)）。
    fn config(&mut self, cb: u64, idx: usize, backend: &mut dyn DebugBackend) -> Result<(), String> {
        let base = cb + 24 + (idx as u64) * 24;
        let desc = backend
            .read_bytes(base, 24)
            .map_err(|e| format!("读 RTT 通道描述符失败: {e:?}"))?;
        let rd32 = |off: usize| -> u32 {
            u32::from_le_bytes([
                desc[off], desc[off + 1], desc[off + 2], desc[off + 3],
            ])
        };
        self.name = if rd32(0) != 0 {
            backend
                .read_bytes(u64::from(rd32(0)), 24)
                .map(|b| String::from_utf8_lossy(&b).trim_end_matches('\0').to_string())
                .unwrap_or_default()
        } else {
            String::new()
        };
        self.buf_addr = rd32(4);
        self.buf_size = rd32(8);
        self.rd_off = rd32(12);
        if self.buf_addr == 0 || self.buf_size == 0 || self.buf_size > 64 * 1024 {
            return Err(format!(
                "RTT 上行缓冲异常 @0x{:08x}: buf=0x{:08x} size={} name={:?}",
                cb, self.buf_addr, self.buf_size, self.name
            ));
        }
        Ok(())
    }

    /// 拉取本通道新数据并解帧（对齐读 → 环形分段；每段 ≤4KB）。
    fn poll(&mut self, backend: &mut dyn DebugBackend, wr_addr: u64) -> Result<Vec<Frame>, String> {
        if self.buf_addr == 0 || self.buf_size == 0 {
            return Ok(Vec::new()); // 缓冲未配置（官方 Config 未传 pBuffer）——不读
        }
        let wr = backend
            .read_u32(wr_addr)
            .map_err(|e| format!("读 WrOff 失败: {e:?}"))?;
        if wr == self.rd_off {
            return Ok(Vec::new());
        }
        // 环形溢出防护：WrOff 落后宿主 rd 超过一整圈时丢弃全部陈旧数据
        let behind = if wr >= self.rd_off { wr - self.rd_off } else { self.buf_size - self.rd_off + wr };
        if behind > self.buf_size - 1 {
            self.rd_off = wr.wrapping_sub(self.buf_size / 2) % self.buf_size;
            self.frames_lost += behind - (self.buf_size / 2);
        }
        let size = self.buf_size;
        let mut avail = if wr >= self.rd_off {
            wr - self.rd_off
        } else {
            size - self.rd_off + wr
        };
        let mut out = Vec::new();
        while avail > 0 {
            let take = avail.min(4096);
            let start = self.rd_off % size;
            let seg = take.min(size - start);
            let bytes = backend
                .read_bytes(
                    u64::from(self.buf_addr) + u64::from(start),
                    seg as usize,
                )
                .map_err(|e| format!("读 RTT 环体失败: {e:?}"))?;
            out.extend(self.decoder.feed(&bytes));
            self.rd_off = (self.rd_off + take) % size;
            avail -= take;
        }
        Ok(out)
    }
}

/// RTT 多通道轮询器。
pub struct RttPoller {
    pub cb_addr: u64,
    /// aUp[] 数组基址（cb + 24）；通道 i 的 WrOff = up_base + i*24 + 12
    pub up_base: u64,
    pub scope: RttChannel, // Up[1]
    pub log: RttChannel,   // Up[2]
}

impl RttPoller {
    /// 从已定位的控制块地址初始化：校验 id、配置 Up[1]=scope / Up[2]=log。
    pub fn attach(backend: &mut dyn DebugBackend, cb_addr: u64) -> Result<Self, String> {
        let head = backend
            .read_bytes(cb_addr, 24)
            .map_err(|e| format!("读 RTT 控制块失败: {e:?}"))?;
        if &head[..10] != b"SEGGER RTT" {
            return Err(format!(
                "控制块签名不符 @0x{cb_addr:08x}: {:02x?}",
                &head[..10]
            ));
        }
        let max_up = u32::from_le_bytes([head[16], head[17], head[18], head[19]]) as usize;
        if max_up < 3 {
            return Err(format!(
                "RTT 上行通道不足（max_up={max_up}，需 ≥3：index 0 为官方 Terminal 保留）"
            ));
        }
        let mut poller = Self {
            cb_addr,
            up_base: cb_addr + 24,
            scope: RttChannel::default(),
            log: RttChannel::default(),
        };
        poller.scope.config(cb_addr, 1, backend)?;
        poller.log.config(cb_addr, 2, backend)?;
        Ok(poller)
    }

    /// 轮询双通道：返回 (示波帧, 日志文本行)。宿主 rd 写回控制块供固件观察进度。
    pub fn poll(
        &mut self,
        backend: &mut dyn DebugBackend,
    ) -> Result<(Vec<Frame>, Vec<String>), String> {
        let mut scope_frames = self.scope.poll(
            backend,
            self.up_base + (UP_SCOPE_IDX as u64) * 24 + 12,
        )?;
        let log_frames = self.log.poll(
            backend,
            self.up_base + (UP_LOG_IDX as u64) * 24 + 12,
        )?;
        // SEQ 连续性：跳变 = 传输/缓冲丢弃（SKIP 语义下目标机主动丢弃）
        for f in &scope_frames {
            match self.scope.last_seq {
                Some(prev) if f.seq != prev.wrapping_add(1) => {
                    self.scope.frames_lost += f.seq.wrapping_sub(prev) as u32;
                }
                _ => {}
            }
            self.scope.last_seq = Some(f.seq);
        }
        scope_frames.retain(|f| f.kind == TYPE_SCOPE);
        let mut log_lines = Vec::new();
        for f in log_frames {
            if f.kind == TYPE_LOG && !f.payload.is_empty() {
                log_lines.push(String::from_utf8_lossy(&f.payload).to_string());
            }
        }
        // 宿主侧 rd 写回（目标机固件可观察主机进度；失败不致命）
        let _ = backend.write_u32(self.up_base + (UP_SCOPE_IDX as u64) * 24 + 16, self.scope.rd_off);
        let _ = backend.write_u32(self.up_base + (UP_LOG_IDX as u64) * 24 + 16, self.log.rd_off);
        Ok((scope_frames, log_lines))
    }
}
