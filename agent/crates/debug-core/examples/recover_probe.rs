//! 诊断/恢复：raw CMSIS-DAP 命令逐条探测卡死的探针（进程强杀后管道卡死时用）。
//! 用法：cargo run -p debug-core --example recover_probe --offline

use nusb::transfer::{Buffer, Bulk, In, Out};
use nusb::{Endpoint, MaybeFuture};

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
    println!("probe: {:04x}:{:04x}", info.vendor_id(), info.product_id());
    let device = info.open().wait().expect("open");
    // SET_CONFIGURATION(1)（同值）：USB 级端点重初始化，多数 DAP 固件随之复位
    // DAP 状态机——比 WinUSB 端口复位（本设备不支持）更彻底
    match device.set_configuration(1).wait() {
        Ok(()) => println!("SET_CONFIGURATION(1) 完成"),
        Err(e) => println!("SET_CONFIGURATION 失败: {e}"),
    }
    std::thread::sleep(std::time::Duration::from_millis(300));
    let iface_num = 4; // Flash Pro 的 CMSIS-DAP v2 接口
    let interface = device.claim_interface(iface_num).wait().expect("claim");
    let config = device.configurations().next().expect("config");
    let eps: Vec<_> = config
        .interfaces()
        .find(|x| x.interface_number() == iface_num)
        .and_then(|x| x.alt_settings().next())
        .map(|a| a.endpoints().collect::<Vec<_>>())
        .expect("eps");
    let (out_addr, in_addr) = (eps[0].address(), eps[1].address());
    let mps = eps[1].max_packet_size();
    let mut in_ep: Endpoint<Bulk, In> = interface.endpoint(in_addr).expect("in ep");
    let mut out_ep: Endpoint<Bulk, Out> = interface.endpoint(out_addr).expect("out ep");

    fn exchange(
        in_ep: &mut Endpoint<Bulk, In>,
        out_ep: &mut Endpoint<Bulk, Out>,
        cmd: &[u8],
        mps: usize,
    ) -> Vec<u8> {
        let mut ob = Buffer::new(cmd.len());
        ob.extend_from_slice(cmd);
        out_ep.submit(ob);
        if let Some(c) = out_ep.wait_next_complete(std::time::Duration::from_secs(2)) {
            if let Err(e) = c.status {
                println!("  OUT err: {e}");
                return Vec::new();
            }
        } else {
            println!("  OUT 超时");
            out_ep.cancel_all();
            return Vec::new();
        }
        in_ep.submit(Buffer::new(mps.div_ceil(64) * 64));
        match in_ep.wait_next_complete(std::time::Duration::from_secs(2)) {
            Some(c) => match c.status {
                Ok(()) => c.buffer[..c.actual_len].to_vec(),
                Err(e) => {
                    println!("  IN err: {e}");
                    Vec::new()
                }
            },
            None => {
                println!("  IN 超时");
                in_ep.cancel_all();
                Vec::new()
            }
        }
    }

    // 1) DAP_Info(PACKET_COUNT) —— 固件活性探针
    let r = exchange(&mut in_ep, &mut out_ep, &[0x00, 0xFE], mps);
    println!("DAP_Info(PACKET_COUNT): {r:?}");
    if r.is_empty() {
        println!("固件无响应——探针卡死，需要重新插拔或 Windows 设备重启");
        return;
    }
    // 2) DAP_Disconnect → DAP_Connect：复位 DAP 会话状态
    let r = exchange(&mut in_ep, &mut out_ep, &[0x03], mps);
    println!("DAP_Disconnect: {r:?}");
    let r = exchange(&mut in_ep, &mut out_ep, &[0x02, 0x01], mps);
    println!("DAP_Connect(SWD): {r:?}");
    // 3) DAP_SWJ_Clock 4MHz
    let r = exchange(&mut in_ep, &mut out_ep, &[0x11, 0x80, 0x3d, 0x00, 0x00], mps);
    println!("DAP_SWJ_Clock: {r:?}");
    // 4) TransferConfigure
    let r = exchange(&mut in_ep, &mut out_ep, &[0x04, 0, 0, 0xff, 0xff, 0, 0], mps);
    println!("DAP_TransferConfigure: {r:?}");
    // 5) SWD 行复位 + DPIDR（JTAG-to-SWD + 51 位 1 + 8 位 0）
    let seq_cmd = {
        let mut c = vec![0x12u8, 0, 0]; // DAP_SWJ_Sequence, count u16 LE 占位
        // 51 bits 1 + 16 bits 0xE79E + 51 bits 1 + 8 bits 0 = 126 bits
        let ones = std::iter::repeat_n(true, 51);
        let swd_magic = (0..16).map(|b| (0xe79e >> b) & 1 == 1);
        let zeros = std::iter::repeat_n(false, 8);
        let bits: Vec<bool> = ones.chain(swd_magic).chain(std::iter::repeat_n(true, 51)).chain(zeros).collect();
        let count = bits.len();
        c[1] = (count & 0xff) as u8;
        c[2] = (count >> 8) as u8;
        let mut bytes = vec![0u8; count.div_ceil(8)];
        for (i, b) in bits.iter().enumerate() {
            if *b { bytes[i / 8] |= 1 << (i % 8); }
        }
        c.extend_from_slice(&bytes);
        c
    };
    let r = exchange(&mut in_ep, &mut out_ep, &seq_cmd, mps);
    println!("DAP_SWJ_Sequence: {r:?}");
    // 6) nRESET 脉冲（DAP_SWJ_Pins：bit7=nRESET）—— 目标级复位，清 DP 卡死
    // 拉低 20ms（values=0x00, mask=0x80, wait=20000µs）再释放
    let r = exchange(&mut in_ep, &mut out_ep, &[0x10, 0x00, 0x80, 0x20, 0x4e, 0x00, 0x00], mps);
    println!("nRESET 拉低: {r:?}");
    let r = exchange(&mut in_ep, &mut out_ep, &[0x10, 0x80, 0x80, 0x00, 0x00, 0x00, 0x00], mps);
    println!("nRESET 释放: {r:?}");
    std::thread::sleep(std::time::Duration::from_millis(100));
    // 7) 行复位 + DPIDR
    let r = exchange(&mut in_ep, &mut out_ep, &seq_cmd, mps);
    println!("DAP_SWJ_Sequence(2): {r:?}");
    let r = exchange(&mut in_ep, &mut out_ep, &[0x05, 0, 1, 0x02], mps);
    println!("DPIDR 读(2): {r:?}");
    println!("恢复序列完成——重新连接验证");
}
