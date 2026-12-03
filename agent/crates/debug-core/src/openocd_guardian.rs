//! Independent owner of an Agent-started OpenOCD. Parent death/pipe EOF requests
//! Tcl shutdown, so adapter cleanup can run even when Rust Drop cannot run.
//! Never use TerminateProcess or a kill-on-close job for the USB owner.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

static EXECUTABLE: OnceLock<PathBuf> = OnceLock::new();
static CLEANUP_PENDING: Mutex<Vec<Child>> = Mutex::new(Vec::new());

pub fn retain_cleanup(child: Child) {
    CLEANUP_PENDING
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .push(child);
}

/// Automatic reconnect must not start another USB owner while the previous
/// owned server is still processing shutdown (possibly a slow USB timeout).
pub fn ensure_cleanup_finished() -> std::io::Result<()> {
    let mut pending = CLEANUP_PENDING.lock().unwrap_or_else(|e| e.into_inner());
    let mut i = 0;
    while i < pending.len() {
        if pending[i].try_wait()?.is_some() {
            let mut proc = pending.swap_remove(i);
            let _ = proc.wait();
        } else {
            i += 1;
        }
    }
    if !pending.is_empty() {
        return Err(std::io::Error::other(
            "previous owned OpenOCD is still shutting down; reconnect deferred",
        ));
    }
    Ok(())
}

/// The sidecar opts in after installing its guardian CLI entry point. Library
/// consumers without that entry point can still launch OpenOCD directly.
pub fn register_executable(path: PathBuf) {
    let _ = EXECUTABLE.set(path);
}

pub fn owner_token() -> String {
    format!(
        "{:x}{:x}",
        std::process::id(),
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos()
    )
}

pub fn spawn(cmd: &mut Command, port: u16, token: &str) -> std::io::Result<(Child, bool)> {
    #[cfg(windows)]
    if let Some(executable) = EXECUTABLE.get() {
        use std::os::windows::process::CommandExt;
        let mut guardian = Command::new(executable);
        guardian
            .arg("--openocd-guardian")
            .arg(std::process::id().to_string())
            .arg(port.to_string())
            .arg(token)
            .arg(cmd.get_program())
            .args(cmd.get_args())
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            // 不继承父进程 stderr，避免父进程管道满引发反压死锁（guardian 自身落盘独立日志文件）
            .stderr(Stdio::null())
            .creation_flags(0x08000000);
        return guardian.spawn().map(|child| (child, true));
    }
    let _ = (port, token);
    cmd.spawn().map(|child| (child, false))
}

/// A per-launch marker prevents cleanup from shutting down a different server
/// that happens to bind the same port. Shared/CLion OpenOCD is never marked.
pub fn request_shutdown(port: u16, token: &str) -> std::io::Result<()> {
    let mut stream =
        TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(250))?;
    stream.set_read_timeout(Some(Duration::from_millis(500)))?;
    stream.set_write_timeout(Some(Duration::from_millis(500)))?;
    stream.set_nodelay(true)?;
    stream.write_all(b"set edt_owner_token\x1a")?;
    let mut reader = BufReader::new(stream);
    let mut response = Vec::new();
    let n = reader.by_ref().take(4096).read_until(0x1a, &mut response)?;
    if n == 0
        || response.last() != Some(&0x1a)
        || String::from_utf8_lossy(&response[..n - 1]).trim() != token
    {
        return Err(std::io::Error::other(
            "OpenOCD owner marker mismatch; shutdown refused",
        ));
    }
    reader.get_mut().write_all(b"shutdown\x1a")?;
    Ok(())
}

#[cfg(windows)]
pub fn run(mut args: impl Iterator<Item = std::ffi::OsString>) -> Result<i32, String> {
    use std::os::windows::process::CommandExt;
    use windows_sys::Win32::Foundation::CloseHandle;
    use windows_sys::Win32::System::Threading::{
        OpenProcess, WaitForSingleObject, PROCESS_SYNCHRONIZE,
    };

    let parent_pid: u32 = args
        .next()
        .and_then(|s| s.to_str().and_then(|s| s.parse().ok()))
        .ok_or("guardian parent PID missing")?;
    let port: u16 = args
        .next()
        .and_then(|s| s.to_str().and_then(|s| s.parse().ok()))
        .ok_or("guardian Tcl port missing")?;
    let token = args
        .next()
        .and_then(|s| s.into_string().ok())
        .ok_or("guardian owner token missing")?;
    let program = args.next().ok_or("guardian OpenOCD program missing")?;
    // A handle, rather than repeated PID lookups, remains tied to this parent.
    let handle = unsafe { OpenProcess(PROCESS_SYNCHRONIZE, 0, parent_pid) };
    if handle.is_null() {
        return Err(format!(
            "guardian cannot watch parent: {}",
            std::io::Error::last_os_error()
        ));
    }
    struct Parent(windows_sys::Win32::Foundation::HANDLE);
    impl Drop for Parent {
        fn drop(&mut self) {
            unsafe {
                CloseHandle(self.0);
            }
        }
    }
    let parent = Parent(handle);
    let dir = std::env::temp_dir().join("embedded-debug-tools");
    let _ = std::fs::create_dir_all(&dir);
    prune_old_guardian_logs(&dir);
    let launch = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let log_path = dir.join(format!("openocd-guardian-{parent_pid}-{port}-{launch}.log"));
    let mut log = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&log_path)
        .ok();
    let mut record = |message: &str| {
        // The Java Process reader may close its pipe when the Agent exits.
        // eprintln! would panic on BrokenPipe and strand the USB owner.
        let _ = writeln!(std::io::stderr(), "[openocd-guardian] {message}");
        if let Some(log) = log.as_mut() {
            let time = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_millis();
            let _ = writeln!(log, "{time} {message}");
            let _ = log.flush();
        }
    };
    let server_path = dir.join(format!("openocd-{parent_pid}-{port}-{launch}.log"));
    let server_log = std::fs::File::create(&server_path).map_err(|e| e.to_string())?;
    let server_err = server_log.try_clone().map_err(|e| e.to_string())?;
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::from(server_log))
        .stderr(Stdio::from(server_err))
        .creation_flags(0x08000000)
        .spawn()
        .map_err(|e| format!("guardian launch failed: {e}"))?;
    record(&format!(
        "owner={parent_pid} OpenOCD pid={} Tcl={port}; native log={}",
        child.id(),
        server_path.display()
    ));
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let mut buf = [0; 64];
        while matches!(std::io::stdin().read(&mut buf), Ok(n) if n > 0) {}
        let _ = tx.send(()); // Parent releases this backend, even if still alive.
    });
    let mut closing = false;
    let mut attempts: u64 = 0;
    loop {
        if let Some(status) = child.try_wait().map_err(|e| e.to_string())? {
            record(&format!(
                "OpenOCD exited code={:?}; cleanup attempts={attempts}",
                status.code()
            ));
            return Ok(status.code().unwrap_or(1));
        }
        if !closing && (rx.try_recv().is_ok() || unsafe { WaitForSingleObject(parent.0, 0) } != 258)
        {
            closing = true;
            record("owner ended; requesting Tcl shutdown");
        }
        if closing {
            attempts += 1;
            if let Err(e) = request_shutdown(port, &token) {
                if attempts == 1 || attempts.is_multiple_of(30) {
                    record(&format!("shutdown unavailable: {e}; keeping guardian for retry, no force termination"));
                }
                // 若 OpenOCD 启动期未成功绑定 Tcl 端口，连续 120s 无响应后退出守护循环，防止孤儿进程永久驻留
                if attempts >= 120 {
                    record("shutdown retry limit reached (120s); exiting guardian without force termination");
                    return Ok(1);
                }
            }
            // Retain ownership and retry if server is briefly busy. Killing a
            // USB owner here would reproduce the failure this guardian fixes.
            std::thread::sleep(Duration::from_secs(1));
        } else {
            std::thread::sleep(Duration::from_millis(100));
        }
    }
}

#[cfg(windows)]
fn prune_old_guardian_logs(dir: &std::path::Path) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let mut logs: Vec<(std::time::SystemTime, PathBuf)> = entries
        .flatten()
        .filter_map(|e| {
            let path = e.path();
            let name = path.file_name()?.to_str()?;
            if !(name.starts_with("openocd-") && name.ends_with(".log")) {
                return None;
            }
            let modified = e.metadata().ok()?.modified().ok()?;
            Some((modified, path))
        })
        .collect();
    if logs.len() <= 20 {
        return;
    }
    logs.sort_by_key(|b| std::cmp::Reverse(b.0));
    for (_, stale) in logs.into_iter().skip(20) {
        let _ = std::fs::remove_file(stale);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    #[test]
    fn shutdown_refuses_an_unrelated_server_on_the_same_port() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut query = Vec::new();
            reader.read_until(0x1a, &mut query).unwrap();
            assert_eq!(query, b"set edt_owner_token\x1a");
            stream.write_all(b"different_owner\x1a").unwrap();
            let mut rest = Vec::new();
            reader.read_to_end(&mut rest).unwrap();
            assert!(
                rest.is_empty(),
                "must not send shutdown to a foreign server"
            );
        });
        assert!(request_shutdown(port, "our_owner").is_err());
        server.join().unwrap();
    }
}
