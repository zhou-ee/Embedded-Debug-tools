//! 采样节拍等待：高分辨率定时器 + 短自旋尾巴。
//!
//! 背景：采样网格的帧间隔（1ms 级）远小于 Windows `sleep` 粒度，旧实现
//! 对亚毫秒等待全程 `spin_loop`——1kHz 采样时引擎线程持续烧 ~2/3 核
//! （真机实测），是整机"卡顿感"的主要进程内来源。
//!
//! 方案：`CreateWaitableTimerExW(CREATE_WAITABLE_TIMER_HIGH_RESOLUTION)`
//! （Win10 1803+，~100µs 级唤醒精度，不受 15.6ms 系统粒度限制）等待到
//! 截止前 SPIN_TAIL_US，末段短自旋吸收定时器误差，网格精度不变。
//! 定时器创建失败（旧系统）退化为 1ms 分片 sleep + 自旋尾，不劣于旧实现。

use std::time::{Duration, Instant};

/// 自旋尾长：定时器唤醒误差（~100µs 级）+ 调度余量的兜底
const SPIN_TAIL: Duration = Duration::from_micros(200);

/// 精确等待到 `deadline`（误差 ≤ 自旋尾长）。
pub fn wait_until(deadline: Instant) {
    loop {
        let now = Instant::now();
        if now + SPIN_TAIL >= deadline {
            while Instant::now() < deadline {
                std::hint::spin_loop();
            }
            return;
        }
        hr_sleep_until(deadline - SPIN_TAIL);
    }
}

#[cfg(windows)]
fn hr_sleep_until(target: Instant) {
    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
    use windows_sys::Win32::System::Threading::{
        CreateWaitableTimerExW, SetWaitableTimer, WaitForSingleObject,
        CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
    };

    /// RAII 封装：线程退出时由 thread_local 析构自动 CloseHandle，杜绝内核句柄泄漏。
    struct WaitableTimer(HANDLE);
    impl Drop for WaitableTimer {
        fn drop(&mut self) {
            unsafe {
                CloseHandle(self.0);
            }
        }
    }

    thread_local! {
        /// 每线程一个定时器句柄（None = 创建失败，走 sleep 回退）
        static TIMER: Option<WaitableTimer> = unsafe {
            let h = CreateWaitableTimerExW(
                std::ptr::null(),
                std::ptr::null(),
                CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                0x0010_0002, // SYNCHRONIZE | TIMER_MODIFY_STATE
            );
            (!h.is_null()).then_some(WaitableTimer(h))
        };
    }
    TIMER.with(|t| {
        let Some(timer) = t.as_ref() else {
            // 旧系统回退：1ms 分片 sleep（引擎已设 timeBeginPeriod(1)）
            while let Some(remain) = target.checked_duration_since(Instant::now()) {
                std::thread::sleep(remain.min(Duration::from_millis(1)));
            }
            return;
        };
        let remain = target.saturating_duration_since(Instant::now());
        // 相对到期时间：负值，单位 100ns
        let due_100ns = -((remain.as_nanos().min(i64::MAX as u128) / 100) as i64);
        unsafe {
            if SetWaitableTimer(timer.0, &due_100ns, 0, None, std::ptr::null(), 0) != 0 {
                WaitForSingleObject(timer.0, 0xFFFF_FFFF); // INFINITE：定时器必然触发
            } else {
                // 设置失败（理论上不可达）：回退 sleep
                std::thread::sleep(remain);
            }
        }
    });
}

#[cfg(not(windows))]
fn hr_sleep_until(target: Instant) {
    while let Some(remain) = target.checked_duration_since(Instant::now()) {
        std::thread::sleep(remain.min(Duration::from_millis(1)));
    }
}
