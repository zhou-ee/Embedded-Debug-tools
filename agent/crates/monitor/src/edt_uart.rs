//! EDT Scope Stream 的 UART 数据源（Windows Win32 COM 文件 API，零新依赖）。
//!
//! 串口帧与 RTT 帧同协议（docs/protocol-scope-stream.md v1），复用
//! FrameDecoder。UART 可能噪声/半帧/断线——CRC 校验 + SYNC 重扫描兜底。
//! 同步打开 + 读超时 1ms：引擎循环驱动的非阻塞语义，与 RTT 源同一
//! 通道映射路径。

#[cfg(windows)]
use crate::edt_source;
use crate::edt_source::Frame;

/// 严格校验并归一化 Windows COM 串口名（仅允许 `COM<数字>`，可带 `\\.\` 前缀）。
/// 拒绝路径遍历、NUL、任意设备名（如 `PhysicalDrive0`）等非法设备路径。
pub(crate) fn normalize_com_port(port: &str) -> Result<String, String> {
    let trimmed = port.trim();
    let bare = trimmed
        .strip_prefix(r"\\.\")
        .unwrap_or(trimmed);
    if bare.len() < 4 || !bare.as_bytes()[..3].eq_ignore_ascii_case(b"COM") {
        return Err(format!("非法串口名 {port:?}（仅支持 COM<数字> 格式）"));
    }
    let num_part = &bare[3..];
    if num_part.len() > 5 || !num_part.bytes().all(|b| b.is_ascii_digit()) {
        return Err(format!("非法串口名 {port:?}（仅支持 COM<数字> 格式）"));
    }
    let num: u32 = num_part
        .parse()
        .map_err(|_| format!("非法串口名 {port:?}（端口号无效）"))?;
    if num == 0 {
        return Err(format!("非法串口名 {port:?}（端口号必须 >= 1）"));
    }
    Ok(format!("COM{num}"))
}

/// 枚举系统串口（注册表 SERIALCOMM：值数据即 DOS 端口名）。
#[cfg(windows)]
pub fn list_serial_ports() -> Vec<String> {
    use winreg::enums::{HKEY_LOCAL_MACHINE, KEY_READ};
    let mut out = Vec::new();
    let path = r"HARDWARE\DEVICEMAP\SERIALCOMM";
    if let Ok(key) = winreg::RegKey::predef(HKEY_LOCAL_MACHINE)
        .open_subkey_with_flags(path, KEY_READ)
    {
        for (_, val) in key.enum_values().flatten() {
            out.push(val.to_string());
        }
    }
    out.sort();
    out
}

#[cfg(not(windows))]
pub fn list_serial_ports() -> Vec<String> {
    Vec::new()
}

#[cfg(windows)]
pub struct UartSource {
    handle: *mut core::ffi::c_void, // HANDLE（同步打开，无 OVERLAPPED）
    pub port: String,
    pub baud: u32,
    decoder: edt_source::FrameDecoder,
    pub frames_lost: u32,
    pub last_seq: Option<u8>,
}

#[cfg(not(windows))]
pub struct UartSource {
    pub port: String,
    pub baud: u32,
    pub frames_lost: u32,
    pub last_seq: Option<u8>,
}

#[cfg(not(windows))]
impl UartSource {
    pub fn open(port: &str, _baud: u32) -> Result<Self, String> {
        if !port.trim().is_empty() {
            let _ = normalize_com_port(port)?;
        }
        Err("当前平台暂不支持 UART 串口数据源".into())
    }

    pub fn send_selection(&mut self, _frame: &[u8]) -> Result<usize, String> {
        Err("当前平台暂不支持 UART 串口数据源".into())
    }

    pub fn poll(&mut self) -> Result<Vec<Frame>, String> {
        Err("当前平台暂不支持 UART 串口数据源".into())
    }
}

#[cfg(windows)]
impl UartSource {
    /// 打开串口并配置波特率（8N1）。失败返回错误描述。
    pub fn open(port: &str, baud: u32) -> Result<Self, String> {
        // 端口未配置（空）时自动取系统唯一/首个串口：单适配器场景开箱即用
        let port = if port.trim().is_empty() {
            let ports = list_serial_ports();
            ports.first().cloned().ok_or("未配置串口号且系统未枚举到串口")?
        } else {
            port.to_string()
        };
        Self::open_exact(&port, baud)
    }

    fn open_exact(port: &str, baud: u32) -> Result<Self, String> {
        use windows_sys::Win32::Devices::Communication::{
            BuildCommDCBW, SetCommState, SetCommTimeouts, COMMTIMEOUTS, DCB,
        };
        use windows_sys::Win32::Storage::FileSystem::{CreateFileW, OPEN_EXISTING};
        const GENERIC_READ: u32 = 0x8000_0000;
        const GENERIC_WRITE: u32 = 0x4000_0000;
        let normalized = normalize_com_port(port)?;
        // COM 口大于 9 需 \\.\ 前缀；经白名单归一化后统一以 UTF-16 编码传递
        let full: Vec<u16> = format!(r"\\.\{normalized}")
            .encode_utf16()
            .chain(std::iter::once(0))
            .collect();
        let handle = unsafe {
            CreateFileW(
                full.as_ptr(),
                GENERIC_READ | GENERIC_WRITE,
                0,
                std::ptr::null(),
                OPEN_EXISTING,
                0, // 同步模式：读行为由 COMMTIMEOUTS 控制，避免 OVERLAPPED 复杂度
                std::ptr::null_mut(),
            )
        };
        if handle.is_null() || handle as usize == usize::MAX {
            return Err(format!("串口 {normalized} 打开失败（被占用或不存在）"));
        }
        // 先取得所有权，配置任一步失败也由 Drop 释放串口。
        let source = Self {
            handle,
            port: normalized,
            baud,
            decoder: edt_source::FrameDecoder::new(),
            frames_lost: 0,
            last_seq: None,
        };
        let dcb_str: Vec<u16> = format!("baud={baud} parity=n data=8 stop=1")
            .encode_utf16()
            .chain(std::iter::once(0))
            .collect();
        unsafe {
            let mut dcb: DCB = std::mem::zeroed();
            dcb.DCBlength = std::mem::size_of::<DCB>() as u32;
            if BuildCommDCBW(dcb_str.as_ptr(), &mut dcb) == 0 {
                return Err("BuildCommDCBW 失败".into());
            }
            // DAPLink CDC 桥需要 DTR 置位才转发 UART（真机实测：DTR 未拉起时
            // 两个方向都静默）。显式置 DTR/RTS ENABLE（bit4-5 / bit12-13），
            // 不依赖 BuildCommDCBW 的默认值。
            dcb._bitfield = (dcb._bitfield & !0x30) | (0x01 << 4); // DTR_CONTROL_ENABLE
            dcb._bitfield = (dcb._bitfield & !0x3000) | (0x01 << 12); // RTS_CONTROL_ENABLE
            if SetCommState(handle, &dcb) == 0 {
                return Err("SetCommState 失败".into());
            }
            let mut to: COMMTIMEOUTS = std::mem::zeroed();
            to.ReadIntervalTimeout = 1;
            to.ReadTotalTimeoutMultiplier = 0;
            to.ReadTotalTimeoutConstant = 1; // 无数据时 ~1ms 返回
            // 写总超时：对端停摆/驱动异常时 WriteFile 不无限阻塞（下行选择帧）
            to.WriteTotalTimeoutConstant = 200;
            to.WriteTotalTimeoutMultiplier = 0;
            if SetCommTimeouts(handle, &to) == 0 {
                return Err("SetCommTimeouts 失败".into());
            }
            // 驱动内部缓冲默认仅 ~4KB：92KB/s 数据流下引擎循环停顿 >40ms
            // （GC/调度/EDT 抖动）即溢出丢字节——扩到 64KB（≈700ms 裕量）。
            // 这也是"跑一段时间后卡死"的贡献因子：溢出→半帧→CRC 失败链。
            use windows_sys::Win32::Devices::Communication::SetupComm;
            let _ = SetupComm(handle, 65536, 65536);
            // 清掉上次会话遗留的错误状态与残留字节（CDC 僵尸态的打开侧兜底）
            use windows_sys::Win32::Devices::Communication::{
                PurgeComm, PURGE_RXABORT, PURGE_RXCLEAR, PURGE_TXABORT, PURGE_TXCLEAR,
            };
            let _ = PurgeComm(
                handle,
                PURGE_TXABORT | PURGE_RXABORT | PURGE_TXCLEAR | PURGE_RXCLEAR,
            );
        }
        Ok(source)
    }

    /// 下行通路：向 COM 口写选择帧（与 RTT EDT_CTRL 同帧格式：SYNC/TYPE/
    /// LEN/payload/CRC）。写有 200ms 总超时保护；目标侧 UART RX 环 +
    /// CRC 校验兜底。返回写入字节数。
    pub fn send_selection(&mut self, frame: &[u8]) -> Result<usize, String> {
        use windows_sys::Win32::Storage::FileSystem::WriteFile;
        let mut written: u32 = 0;
        let ok = unsafe {
            WriteFile(
                self.handle as _,
                frame.as_ptr(),
                frame.len() as u32,
                &mut written,
                std::ptr::null_mut(),
            )
        };
        if ok == 0 || written as usize != frame.len() {
            return Err(format!(
                "下行选择帧写入失败（写了 {written}/{} 字节）",
                frame.len()
            ));
        }
        Ok(written as usize)
    }

    /// 非阻塞读取当前可用的全部字节并解帧（引擎循环驱动）。
    /// 读错误（拔线/驱动复位）必须与"超时无数据"区分返回——否则断线后
    /// 表现为波形静默冻结，用户无从得知。
    pub fn poll(&mut self) -> Result<Vec<Frame>, String> {
        use windows_sys::Win32::Storage::FileSystem::ReadFile;
        let mut buf = [0u8; 4096];
        let mut read: u32 = 0;
        let got = unsafe {
            ReadFile(
                self.handle as _,
                buf.as_mut_ptr(),
                buf.len() as u32,
                &mut read,
                std::ptr::null_mut(),
            )
        };
        if got == 0 {
            return Err(format!(
                "串口读取失败：{}",
                std::io::Error::last_os_error()
            ));
        }
        if read == 0 {
            return Ok(Vec::new());
        }
        let mut frames = self.decoder.feed(&buf[..read as usize]);
        // 丢帧统计只看 scope 序号空间：固件 LOG 用独立 log_seq，混算会把
        // 一条日志插值解释成 255 帧丢失（完整收到 5 帧误报 255 的实测）。
        // 相邻差 >=128 视为目标重启/序号回绕，重置基线不计丢失。
        for f in &frames {
            if f.kind == edt_source::TYPE_LOG {
                continue;
            }
            if let Some(prev) = self.last_seq {
                let delta = f.seq.wrapping_sub(prev.wrapping_add(1));
                if delta < 0x80 {
                    self.frames_lost = self.frames_lost.saturating_add(u32::from(delta));
                }
            }
            self.last_seq = Some(f.seq);
        }
        frames.retain(|f| {
            matches!(
                f.kind,
                edt_source::TYPE_SCOPE
                    | edt_source::TYPE_SCOPE_INDEXED
                    | edt_source::TYPE_SCOPE_RAW
                    | edt_source::TYPE_CONFIG
                    | edt_source::TYPE_LOG
                    | edt_source::TYPE_CONTROL_ERROR
            )
        });
        Ok(frames)
    }
}

#[cfg(windows)]
impl Drop for UartSource {
    fn drop(&mut self) {
        use windows_sys::Win32::Foundation::CloseHandle;
        unsafe { CloseHandle(self.handle as _) };
    }
}

#[cfg(test)]
mod tests {
    use super::normalize_com_port;

    #[test]
    fn com_port_validation_accepts_valid_and_rejects_arbitrary_devices() {
        assert_eq!(normalize_com_port("COM3").unwrap(), "COM3");
        assert_eq!(normalize_com_port("com12").unwrap(), "COM12");
        assert_eq!(normalize_com_port(r"\\.\COM15").unwrap(), "COM15");
        assert_eq!(normalize_com_port("  COM7  ").unwrap(), "COM7");

        for bad in [
            "",
            "COM",
            "COM0",
            "C串口",
            "é端口",
            "PhysicalDrive0",
            r"\\.\PhysicalDrive0",
            r"pipe\foo",
            r"COM3\..\PhysicalDrive0",
            "COM3\0extra",
            "COM999999",
            "/dev/ttyUSB0",
        ] {
            assert!(
                normalize_com_port(bad).is_err(),
                "expected {bad:?} to be rejected"
            );
        }
    }
}
