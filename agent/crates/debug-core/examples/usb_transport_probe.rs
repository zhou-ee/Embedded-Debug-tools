//! Target-independent USB diagnosis: DAP_Info and DAP_Disconnect only.
//! --recover resets the two claimed pipes first. No target reset or RAM writes.
use nusb::transfer::{Buffer, Bulk, In, Out};
use nusb::MaybeFuture;
use std::time::{Duration, Instant};
fn main() {
    let info = nusb::list_devices().wait().unwrap().find(|d| d.vendor_id() == 0x0d28 && d.product_id() == 0x0204).expect("expected test probe absent");
    println!("device {:04x}:{:04x} serial={:?}", info.vendor_id(), info.product_id(), info.serial_number());
    let device = info.open().wait().unwrap();
    let interface = device.claim_interface(4).wait().unwrap();
    let config = device.configurations().next().unwrap();
    let alt = config.interfaces().find(|i| i.interface_number() == 4).unwrap().alt_settings().next().unwrap();
    let input = alt.endpoints().find(|ep| ep.address() & 0x80 != 0).unwrap();
    let output = alt.endpoints().find(|ep| ep.address() & 0x80 == 0).unwrap();
    let mut incoming = interface.endpoint::<Bulk, In>(input.address()).unwrap();
    let mut outgoing = interface.endpoint::<Bulk, Out>(output.address()).unwrap();
    println!("OUT={:#x} IN={:#x} max_packet={}", output.address(), input.address(), input.max_packet_size());
    if std::env::args().any(|a| a == "--recover") {
        println!("clear IN halt: {:?}", incoming.clear_halt().wait());
        println!("clear OUT halt: {:?}", outgoing.clear_halt().wait());
    }
    for command in [&[0x00u8, 0xfe][..], &[0x03u8][..]] {
        let mut buf = Buffer::new(command.len()); buf.extend_from_slice(command);
        let start = Instant::now();
        let sent = outgoing.transfer_blocking(buf, Duration::from_secs(2));
        println!("cmd={command:?} OUT status={:?} len={} after={}ms", sent.status, sent.actual_len, start.elapsed().as_millis());
        if sent.status.is_err() { break; }
        let got = incoming.transfer_blocking(Buffer::new(input.max_packet_size()), Duration::from_secs(2));
        println!("IN status={:?} bytes={:?} after={}ms", got.status, &got.buffer[..got.actual_len.min(16)], start.elapsed().as_millis());
        if got.status.is_err() { break; }
    }
}
