//! CMSIS-DAP v2 端点共享注册表（Embedded Debug Tools 本地补丁，见 PATCH.md）。
//!
//! Flash Pro 等探针的 WinUSB 驱动为独占打开：同一设备路径第二次 CreateFileW
//! 返回 ERROR_ACCESS_DENIED（真机 dual_open 实验实证）。因此示波采样流水线
//! 无法用第二句柄，必须在 probe-rs 已持有的同一 `nusb::Interface` 上开端点。
//!
//! 本模块在探针打开时登记 V2 接口句柄与端点地址；采样流水线取用同一句柄。
//! nusb 的端点 busy 位按 DeviceState 记账、句柄释放即清除：流水线突发期间
//! 持有端点句柄，probe-rs 的瞬态 read_bulk/write_bulk（每次调用开/关端点，
//! 见 probe/usb_util.rs InterfaceExt）在突发间隙自然互斥，无需额外锁。

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

/// 已登记的 V2 接口（Interface 可 Clone，内部为 Arc）。
#[derive(Clone)]
pub struct V2Endpoint {
    /// probe-rs 持有的 V2 接口句柄（内部 Arc，Clone 共享同一底层状态）
    pub interface: nusb::Interface,
    /// bulk IN 端点地址（DAP 响应）
    pub in_ep: u8,
    /// bulk OUT 端点地址（DAP 命令）
    pub out_ep: u8,
}

fn registry() -> &'static Mutex<HashMap<String, V2Endpoint>> {
    static REG: OnceLock<Mutex<HashMap<String, V2Endpoint>>> = OnceLock::new();
    REG.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 探针打开时登记（序列号为键；无序列号用空串）。
pub fn register(serial: Option<&str>, endpoint: V2Endpoint) {
    let key = serial.unwrap_or_default().to_string();
    registry().lock().unwrap().insert(key, endpoint);
}

/// 按序列号取接口句柄（克隆，登记项保留）。
pub fn get(serial: &str) -> Option<V2Endpoint> {
    // **单次加锁**：旧实现先 lock 取值、再在 or_else 闭包内对同一非重入
    // Mutex 二次 lock——首查未命中（如未配置序列号时 serial=""）即自死锁，
    // 引擎线程在 ensure_pipeline 永久阻塞（独立 probe-rs 采样全静默的真凶）。
    // MutexGuard 是语句级临时值，生命周期贯穿整条调用链，or_else 运行期间
    // 锁仍被持有。
    let map = registry().lock().unwrap();
    map.get(serial)
        .cloned()
        .or_else(|| {
            // 未提供/未匹配序列号时：恰好只有一个登记项则直接使用
            if map.len() == 1 {
                map.values().next().cloned()
            } else {
                None
            }
        })
}

/// 探针关闭时移除登记（Disconnect/Shutdown 调用，防陈旧句柄）。
pub fn unregister(serial: &str) {
    registry().lock().unwrap().remove(serial);
}
