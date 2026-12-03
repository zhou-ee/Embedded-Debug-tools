//! embedded-clion-agent：CLion 插件 sidecar 进程。
//!
//! 监听本地 TCP，一行一个 JSON 请求，把 monitor 引擎（probe-rs / OpenOCD /
//! Sim 后端）与 elf-info DWARF 索引暴露给插件。进程生命周期由插件管理：
//! 连接断开即整体退出（引擎 Shutdown、probe 释放）。
//!
//! 就绪信号：绑定端口后向 stdout 打印
//! `CLION_AGENT_READY port=<n> pid=<n> proto=<n> token=<hex>`。
//! 协议要求：客户端接入后第一条消息必须是携带 token 的 hello（防本机其它
//! 用户/进程扫到端口后操控硬件）；仅允许绑定回环地址。

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod elfcache;
mod protocol;
mod session;

use std::net::TcpListener;

/// 与插件端 AgentClient.EXPECTED_PROTOCOL 同步递增的行协议版本。
pub const PROTOCOL_VERSION: u32 = 1;

fn main() {
    #[cfg(windows)]
    {
        let mut args = std::env::args_os().skip(1);
        if args.next().as_deref() == Some(std::ffi::OsStr::new("--openocd-guardian")) {
            let code = debug_core::openocd_guardian::run(args).unwrap_or_else(|e| {
                debug_core::log_line(format!("[openocd-guardian] {e}")); 2
            });
            std::process::exit(code);
        }
        if let Ok(exe) = std::env::current_exe() { debug_core::openocd_guardian::register_executable(exe); }
    }
    #[cfg(windows)]
    unsafe {
        windows_sys::Win32::Media::timeBeginPeriod(1);
    }

    let mut host = "127.0.0.1".to_string();
    let mut port: u16 = 0;
    let mut args = std::env::args().skip(1);
    while let Some(a) = args.next() {
        match a.as_str() {
            "--host" => {
                host = args.next().unwrap_or(host);
            }
            "--port" => {
                port = args.next().and_then(|v| v.parse().ok()).unwrap_or(0);
            }
            "--version" => {
                println!("embedded-clion-agent {}", env!("CARGO_PKG_VERSION"));
                return;
            }
            other => {
                debug_core::log_line(format!("[agent] 未知参数 {other}（支持 --host/--port/--version）"));
            }
        }
    }

    // 协议无传输层加密，仅面向本机插件：拒绝绑定非回环地址，
    // 防止调试通道（读/写目标内存、halt/resume）暴露给局域网
    let loopback = host == "localhost"
        || host
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback());
    if !loopback {
        debug_core::log_line(format!(
            "[agent] 拒绝绑定非回环地址 {host}（agent 无鉴权加密，仅允许 127.0.0.1/localhost/::1）"
        ));
        std::process::exit(2);
    }

    let listener = match TcpListener::bind((host.as_str(), port)) {
        Ok(l) => l,
        Err(e) => {
            debug_core::log_line(format!("[agent] 绑定 {host}:{port} 失败: {e}"));
            std::process::exit(2);
        }
    };
    let bound = listener.local_addr().expect("local_addr");
    if !bound.ip().is_loopback() {
        debug_core::log_line(format!(
            "[agent] 解析结果 {bound} 非回环地址，拒绝监听"
        ));
        std::process::exit(2);
    }

    // 一次性连接令牌：本机其它用户的进程即使扫到端口，没有 token 也无法下发命令
    let token = session::generate_token();
    // 就绪信号（stdout 被插件以管道捕获；release 为 windows 子系统，仅在管道下有输出）
    println!(
        "CLION_AGENT_READY port={} pid={} proto={} token={token}",
        bound.port(),
        std::process::id(),
        PROTOCOL_VERSION
    );
    use std::io::Write as _;
    let _ = std::io::stdout().flush();
    debug_core::log_line(format!("[agent] 监听 {bound}，等待插件接入…"));

    session::serve_one(&listener, token);
    debug_core::log_line("[agent] 退出");
}
