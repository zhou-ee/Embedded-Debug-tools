//! 诊断：同一进程内 nusb 二次打开 + claim 同一 CMSIS-DAP v2 接口是否被拒。
//! 用法：cargo run -p debug-core --example dual_open --offline（探针空闲时运行）

use nusb::MaybeFuture;

fn main() {
    let info = nusb::list_devices()
        .wait()
        .expect("list")
        .find(|d| {
            d.interfaces().any(|i| {
                i.interface_string().is_some_and(|s| {
                    s.contains("CMSIS-DAP") || s.contains("CMSIS_DAP")
                })
            })
        })
        .expect("未找到 CMSIS-DAP 探针");
    println!(
        "probe: {:04x}:{:04x} serial={:?}",
        info.vendor_id(),
        info.product_id(),
        info.serial_number()
    );

    let iface_num = info
        .interfaces()
        .find(|i| {
            let s = i.interface_string().unwrap_or("");
            (s.contains("CMSIS-DAP") || s.contains("CMSIS_DAP"))
                && (i.class(), i.subclass()) == (0xFF, 0x00)
        })
        .map(|i| i.interface_number())
        .expect("未找到 v2 接口");
    println!("v2 interface: {iface_num}");

    // 轮次 0：打开 + claim + 泄漏句柄（模拟 probe-rs 持有）
    // 轮次 1：再打开 + claim（模拟流水线第二句柄）——关注是否 error 5
    for round in 0..2 {
        let d = match info.open().wait() {
            Ok(d) => d,
            Err(e) => {
                println!("open#{round}: 设备打开失败 {e}");
                continue;
            }
        };
        match d.claim_interface(iface_num).wait() {
            Ok(intf) => {
                println!("open#{round}: claim 成功");
                if round == 0 {
                    std::mem::forget(intf);
                    std::mem::forget(d);
                }
            }
            Err(e) => println!("open#{round}: claim 失败 {e}"),
        }
    }
}
