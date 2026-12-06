use super::*;
use debug_core::{BurstFrames, RttReadSnapshot, WatchFrames};
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct RecordedState {
    words: HashMap<u64, u32>,
    registers: HashMap<String, u64>,
    writes: Vec<(u64, u32)>,
    cleared_bps: Vec<u64>,
    resumes: usize,
    disconnects: usize,
    disconnected: bool,
    can_reopen_rtt: bool,
    reopens: usize,
    drop_connection_at: Option<u64>,
    read_delay: Option<Duration>,
    halted: bool,
    burst: BurstFrames,
    watch_burst: Vec<Vec<Vec<u8>>>,
    reads: Vec<(u64, usize)>,
    short_read_at: Option<u64>,
    fail_write_at: Option<u64>,
    rtt_snapshot: Option<RttReadSnapshot>,
    rtt_ack_pipeline: bool,
    rtt_ack_requests: Vec<Option<u32>>,
    lose_rtt_ack_reply: Option<bool>,
    scope_stops: usize,
}

struct RecordingBackend {
    shared: bool,
    state: Arc<Mutex<RecordedState>>,
}

impl DebugBackend for RecordingBackend {
    fn connect(&mut self) -> Result<(), BackendError> {
        Ok(())
    }
    fn disconnect(&mut self) {
        self.state.lock().unwrap().disconnects += 1;
    }
    fn is_connected(&self) -> bool {
        !self.state.lock().unwrap().disconnected
    }
    fn is_shared(&self) -> bool {
        self.shared
    }
    fn reopen_shared_rtt_transport(&mut self) -> bool {
        let mut state = self.state.lock().unwrap();
        if self.shared && state.can_reopen_rtt {
            state.disconnected = false;
            state.reopens += 1;
            true
        } else {
            false
        }
    }
    fn supports_watch_interleave(&self) -> bool {
        true
    }
    fn scope_stream_stop(&mut self) {
        self.state.lock().unwrap().scope_stops += 1;
    }
    fn read_bytes(&mut self, addr: u64, len: usize) -> Result<Vec<u8>, BackendError> {
        let delay = self.state.lock().unwrap().read_delay;
        if let Some(d) = delay {
            std::thread::sleep(d);
        }
        let mut state = self.state.lock().unwrap();
        if state.disconnected {
            return Err(BackendError::NotConnected);
        }
        if state.drop_connection_at == Some(addr) {
            state.drop_connection_at = None;
            state.disconnected = true;
            return Err(BackendError::ConnectionLost("fake drop during read".into()));
        }
        state.reads.push((addr, len));
        let n = if state.short_read_at == Some(addr) {
            len.saturating_sub(1)
        } else {
            len
        };
        Ok((0..n)
            .map(|i| {
                let address = addr + i as u64;
                let word = state.words.get(&(address & !3)).copied().unwrap_or(0);
                (word >> ((address & 3) * 8)) as u8
            })
            .collect())
    }
    fn read_rtt_snapshot(
        &mut self,
        offsets: u64,
        _buffer: u64,
        _capacity: u32,
        expected_rd: u32,
        _read_limit: usize,
        ack: Option<u32>,
    ) -> Result<Option<RttReadSnapshot>, BackendError> {
        let delay = self.state.lock().unwrap().read_delay;
        if let Some(d) = delay {
            std::thread::sleep(d);
        }
        let mut state = self.state.lock().unwrap();
        if state.disconnected {
            return Err(BackendError::NotConnected);
        }
        if !state.rtt_ack_pipeline {
            return Ok(state.rtt_snapshot.take());
        }
        state.rtt_ack_requests.push(ack);
        let wr_off = state.words[&offsets];
        let mut rd_off = state.words[&(offsets + 4)];
        let mut acknowledged = false;
        if let Some(ack) = ack.filter(|_| rd_off == expected_rd) {
            let lost_reply = state.lose_rtt_ack_reply.take();
            if lost_reply != Some(false) {
                rd_off = ack;
                state.words.insert(offsets + 4, rd_off);
                state.writes.push((offsets + 4, rd_off));
                acknowledged = true;
            }
            if lost_reply.is_some() {
                return Err(BackendError::ConnectionLost("fake Tcl timeout".into()));
            }
        }
        Ok(Some(RttReadSnapshot { wr_off, rd_off, acknowledged, data: Vec::new() }))
    }
    fn can_pipeline_rtt_ack(&self) -> bool {
        self.state.lock().unwrap().rtt_ack_pipeline
    }
    fn write_bytes(&mut self, addr: u64, data: &[u8]) -> Result<(), BackendError> {
        let mut state = self.state.lock().unwrap();
        if state.fail_write_at == Some(addr) {
            return Err(BackendError::Transfer("deliberate write failure".into()));
        }
        put_bytes(&mut state, addr, data);
        let mut first = [0u8; 4];
        let count = data.len().min(4);
        first[..count].copy_from_slice(&data[..count]);
        let value = u32::from_le_bytes(first);
        state.writes.push((addr, value));
        Ok(())
    }
    fn halt(&mut self) -> Result<(), BackendError> {
        self.state.lock().unwrap().halted = true;
        Ok(())
    }
    fn resume(&mut self) -> Result<(), BackendError> {
        let mut state = self.state.lock().unwrap();
        state.halted = false;
        state.resumes += 1;
        Ok(())
    }
    fn step(&mut self) -> Result<(), BackendError> {
        Ok(())
    }
    fn reset(&mut self) -> Result<(), BackendError> {
        Ok(())
    }
    fn reset_and_halt(&mut self) -> Result<(), BackendError> {
        self.halt()
    }
    fn is_halted(&mut self) -> Result<bool, BackendError> {
        Ok(self.state.lock().unwrap().halted)
    }
    fn set_breakpoint(&mut self, _addr: u64) -> Result<(), BackendError> {
        Ok(())
    }
    fn clear_breakpoint(&mut self, addr: u64) -> Result<(), BackendError> {
        self.state.lock().unwrap().cleared_bps.push(addr);
        Ok(())
    }
    fn read_core_register(&mut self, name: &str) -> Result<u64, BackendError> {
        Ok(self.state.lock().unwrap().registers.get(name).copied().unwrap_or(0x08001200))
    }
    fn scope_burst(
        &mut self,
        _blocks: &[(u64, usize)],
        _count: usize,
        _interval: Duration,
    ) -> Result<BurstFrames, BackendError> {
        Ok(self.state.lock().unwrap().burst.clone())
    }
    fn scope_burst_watch(
        &mut self,
        _blocks: &[(u64, usize)],
        _watch_blocks: &[(u64, usize)],
        _watch_every: usize,
        _count: usize,
        _interval: Duration,
    ) -> Result<(BurstFrames, WatchFrames), BackendError> {
        let state = self.state.lock().unwrap();
        Ok((state.burst.clone(), state.watch_burst.clone()))
    }
}

#[test]
fn fault_capture_keeps_status_and_recovers_psp_without_target_writes() {
    let (mut engine, state, events) = engine(true);
    let sp = 0x2000_0200u64;
    {
        let mut state = state.lock().unwrap();
        state.halted = true;
        state.words.extend([(0xe000_ed00, 0x410f_c241), (0xe000_ed28, 0x8200),
            (0xe000_ed2c, 0x4000_0000), (0xe000_ed38, 0x9000_1234)]);
        state.registers.extend([("xpsr".to_string(), 0x0100_0003), ("lr".to_string(), 0xffff_fffd), ("psp".to_string(), sp)]);
        for (idx, word) in [1, 2, 3, 4, 12, 0x0800_2101, 0x0800_2120, 0x0100_0000].into_iter().enumerate() {
            state.words.insert(sp + (idx * 4) as u64, word);
        }
    }
    engine.poll_state();
    let observed = events.try_iter().find_map(|event| match event { Event::Fault { snapshot } => Some(snapshot), _ => None }).unwrap();
    let snapshot = fault::capture(engine.backend.as_mut().unwrap().as_mut()).unwrap().unwrap();
    assert_eq!(observed, snapshot);
    assert_eq!(snapshot.cfsr, Some(0x8200));
    assert_eq!(snapshot.hfsr, Some(0x4000_0000));
    assert_eq!(snapshot.bfar, Some(0x9000_1234));
    assert_eq!(snapshot.mmfar, None);
    assert_eq!(snapshot.frame.unwrap().pc, 0x0800_2120);
    let state = state.lock().unwrap();
    assert!(!state.reads.iter().any(|&(address, _)| address == 0xe000_ed34));
    assert!(state.writes.is_empty());
}

#[test]
fn fault_capture_rejects_running_target_and_preserves_flags_on_bad_stack() {
    let (mut engine, state, _) = engine(false);
    let backend = engine.backend.as_mut().unwrap().as_mut();
    assert!(fault::capture(backend).is_err());
    {
        let mut state = state.lock().unwrap();
        assert!(state.reads.is_empty());
        state.halted = true;
        state.words.extend([(0xe000_ed00, 0x410f_c241), (0xe000_ed2c, 2)]);
        state.registers.extend([("xpsr".to_string(), 0x0100_0003), ("lr".to_string(), 0xffff_fff9), ("msp".to_string(), 0x4000_0000)]);
    }
    let fault = fault::capture(backend).unwrap().unwrap();
    assert_eq!(fault.reasons, ["VECTTBL"]);
    assert!(fault.frame.is_none());
    let state = state.lock().unwrap();
    assert!(!state.reads.iter().any(|&(address, _)| address == 0x4000_0000));
    assert!(state.writes.is_empty());
}

fn engine(shared: bool) -> (Engine, Arc<Mutex<RecordedState>>, Receiver<Event>) {
    let (_, cmd_rx) = unbounded();
    let (event_tx, event_rx) = unbounded();
    let state = Arc::new(Mutex::new(RecordedState::default()));
    let mut engine = Engine::new(
        cmd_rx,
        event_tx,
        std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false)),
    );
    engine.backend = Some(Box::new(RecordingBackend {
        shared,
        state: state.clone(),
    }));
    // mock 芯片声明 4 个 DWT 比较器（NUMCOMP=4）：num_comparators 据此放行武装
    state.lock().unwrap().words.insert(dwt::DWT_CTRL, 4 << 28);
    (engine, state, event_rx)
}

fn set_comparator(state: &mut RecordedState, slot: usize, addr: u64, function: u32) {
    let offset = slot as u64 * 0x10;
    state.words.insert(dwt::DWT_COMP + offset, addr as u32);
    state.words.insert(dwt::DWT_MASK + offset, 2);
    state.words.insert(dwt::DWT_FUNCTION + offset, function);
}

#[test]
fn shared_shutdown_preserves_external_halt_and_all_foreign_comparators() {
    let (mut engine, state, _) = engine(true);
    {
        let mut state = state.lock().unwrap();
        state.halted = true;
        for slot in 0..MAX_WATCHPOINTS {
            set_comparator(
                &mut state,
                slot,
                0x20001000 + slot as u64 * 4,
                dwt::DWT_FN_DATA_RW_4B,
            );
        }
    }
    engine.shutdown = true;
    engine.run();
    let state = state.lock().unwrap();
    assert!(
        state.writes.is_empty(),
        "unconfigured scope monitoring must not write DWT"
    );
    assert!(state.halted);
    assert_eq!(state.resumes, 0);
    assert_eq!(state.disconnects, 1);
}

#[test]
fn disconnect_clears_only_owned_slots_and_breakpoints_without_shared_resume() {
    let (mut engine, state, _) = engine(true);
    {
        let mut state = state.lock().unwrap();
        state.halted = true;
        set_comparator(&mut state, 0, 0x20001000, dwt::DWT_FN_DATA_RW_4B);
    }
    engine.program_watchpoints(&[0x20002000]);
    assert_eq!(engine.owned_watchpoints, vec![(1, 0x20002000)]);
    engine.applied_bps.push(0x08001000);
    engine.temp_bps.push(0x08002000);
    state.lock().unwrap().writes.clear();
    engine.handle_command(Command::Disconnect);
    let state = state.lock().unwrap();
    assert_eq!(state.writes, vec![(dwt::DWT_FUNCTION + 0x10, 0)]);
    assert_eq!(state.words[&dwt::DWT_FUNCTION], dwt::DWT_FN_DATA_RW_4B);
    assert_eq!(state.cleared_bps, vec![0x08001000, 0x08002000]);
    assert_eq!(state.resumes, 0);
    assert!(state.halted);
    assert!(engine.owned_watchpoints.is_empty());
}

#[test]
fn externally_replaced_owned_comparator_is_preserved_when_clearing() {
    let (mut engine, state, _) = engine(true);
    engine.program_watchpoints(&[0x20002000]);
    {
        let mut state = state.lock().unwrap();
        set_comparator(&mut state, 0, 0x20003000, 5);
        state.writes.clear();
    }
    engine.program_watchpoints(&[]);
    let state = state.lock().unwrap();
    assert!(state.writes.is_empty());
    assert_eq!(state.words[&dwt::DWT_COMP], 0x20003000);
    assert_eq!(state.words[&dwt::DWT_FUNCTION], 5);
    assert!(engine.owned_watchpoints.is_empty());
}

#[test]
fn watchpoint_allocation_uses_only_free_slots_and_reports_shortage() {
    let (mut engine, state, events) = engine(true);
    set_comparator(
        &mut state.lock().unwrap(),
        0,
        0x20001000,
        dwt::DWT_FN_DATA_RW_4B,
    );
    engine.program_watchpoints(&[0x20002000, 0x20002004, 0x20002008, 0x2000200c]);
    assert_eq!(
        engine.owned_watchpoints,
        vec![(1, 0x20002000), (2, 0x20002004), (3, 0x20002008)]
    );
    let state = state.lock().unwrap();
    assert_eq!(state.words[&dwt::DWT_COMP], 0x20001000);
    assert!(!state
        .writes
        .iter()
        .any(|(addr, _)| *addr >= dwt::DWT_COMP && *addr <= dwt::DWT_FUNCTION));
    assert!(events.try_iter().any(
        |event| matches!(event, Event::Log { message } if message.contains("1 个数据观察点未设置"))
    ));
}

#[test]
fn halt_hit_uses_allocated_slot_instead_of_list_index() {
    let (mut engine, state, events) = engine(true);
    {
        let mut state = state.lock().unwrap();
        set_comparator(&mut state, 0, 0x20001000, dwt::DWT_FN_DATA_RW_4B);
        set_comparator(&mut state, 1, 0x20001004, dwt::DWT_FN_DATA_RW_4B);
    }
    engine.program_watchpoints(&[0x20002000]);
    assert_eq!(engine.owned_watchpoints, vec![(2, 0x20002000)]);
    let mut functions = vec![0; MAX_WATCHPOINTS];
    functions[2] = dwt::DWT_FN_DATA_RW_4B | (1 << 24);
    engine.pending_dwt = Some((0, functions));
    state.lock().unwrap().writes.clear();
    engine.on_halted();
    assert!(events.try_iter().any(|event| matches!(event, Event::Log { message } if message.contains("数据观察点命中 0x20002000"))));
    assert_eq!(
        state.lock().unwrap().writes,
        vec![
            (dwt::DWT_FUNCTION + 0x20, 0),
            (dwt::DWT_FUNCTION + 0x20, dwt::DWT_FN_DATA_RW_4B)
        ]
    );
}

#[test]
fn exclusive_disconnect_keeps_resume_behavior() {
    let (mut engine, state, _) = engine(false);
    state.lock().unwrap().halted = true;
    engine.handle_command(Command::Disconnect);
    assert_eq!(state.lock().unwrap().resumes, 1);
}

#[test]
fn replacement_connection_cleans_previous_backend_before_connecting() {
    let (mut engine, state, _) = engine(true);
    engine.program_watchpoints(&[0x20002000]);
    state.lock().unwrap().halted = true;
    engine.handle_command(Command::Connect(ConnectParams::default()));
    let state = state.lock().unwrap();
    assert_eq!(state.words[&dwt::DWT_FUNCTION], 0);
    assert_eq!(state.disconnects, 1);
    assert_eq!(state.resumes, 0);
    assert!(engine.backend.as_ref().unwrap().is_connected());
}

#[test]
fn partial_and_total_read_failures_remain_explicit_in_scope_frames() {
    let (mut engine, state, _) = engine(true);
    let targets = vec![
        ScopeTarget {
            addr: 0x20000000,
            size: 4,
        },
        ScopeTarget {
            addr: 0x20001000,
            size: 4,
        },
    ];
    engine.handle_command(Command::UpdateScopeTargets(targets));
    engine.scope_discard_until = None;
    state.lock().unwrap().burst = vec![
        (
            Duration::from_millis(1),
            vec![1.25f32.to_le_bytes().to_vec(), vec![]],
        ),
        (Duration::from_millis(2), vec![vec![], vec![]]),
    ];
    engine.sample_scope();
    assert_eq!(engine.scope_buffer.len(), 2);
    assert_eq!(
        engine.scope_buffer[0].values["0x20000000"],
        1.25f32.to_le_bytes()
    );
    assert!(engine.scope_buffer[0].values["0x20001000"].is_empty());
    assert_eq!(engine.scope_buffer[1].values.len(), 2);
    assert!(engine.scope_buffer[1]
        .values
        .values()
        .all(|bytes| bytes.is_empty()));
}

#[test]
fn totally_failed_burst_keeps_missing_samples_and_backs_off() {
    let (mut engine, state, events) = engine(true);
    engine.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20000000,
        size: 4,
    }]));
    engine.scope_discard_until = None;
    state.lock().unwrap().burst = vec![(Duration::from_millis(1), vec![vec![]])];
    engine.sample_scope();
    assert_eq!(engine.scope_buffer.len(), 1);
    assert!(engine.scope_buffer[0].values["0x20000000"].is_empty());
    // 自适应退避：首次整批失败 2ms 快速重试（固定 50ms 会让瞬时失败白吃 50ms 空档）
    assert!(engine.next_scope >= Instant::now() + Duration::from_millis(1));
    assert!(engine.next_scope < Instant::now() + Duration::from_millis(10));
    // 连续失败指数升级，50ms 封顶
    for _ in 0..8 {
        engine.sample_scope();
    }
    assert!(engine.next_scope >= Instant::now() + Duration::from_millis(40));
    assert!(engine.next_scope < Instant::now() + Duration::from_millis(120));
    assert!(events
        .try_iter()
        .any(|event| matches!(event, Event::Error { message } if message.contains("已记录缺样"))));
}

#[test]
fn fail_backoff_escalates_and_caps_at_50ms() {
    assert_eq!(Engine::fail_backoff(1), Duration::from_millis(2));
    assert_eq!(Engine::fail_backoff(2), Duration::from_millis(4));
    assert_eq!(Engine::fail_backoff(3), Duration::from_millis(8));
    assert_eq!(Engine::fail_backoff(5), Duration::from_millis(32));
    assert_eq!(Engine::fail_backoff(6), Duration::from_millis(50));
    assert_eq!(Engine::fail_backoff(100), Duration::from_millis(50));
}

#[test]
fn drain_commands_budget_caps_per_round_and_reports_pending() {
    let (cmd_tx, cmd_rx) = unbounded();
    let (event_tx, _events) = unbounded();
    let mut eng = Engine::new(
        cmd_rx,
        event_tx,
        std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false)),
    );
    for _ in 0..40 {
        cmd_tx.send(Command::SetSymbolRefs(Vec::new())).unwrap();
    }
    // 首轮预算（32 条）耗尽 → 报告仍有积压；次轮消费剩余 8 条 → 队列已空
    assert!(eng.drain_commands(), "首轮预算耗尽应返回 true（仍有积压）");
    assert!(
        !eng.drain_commands(),
        "次轮消费剩余后应返回 false（队列空）"
    );
    assert!(
        !eng.shutdown,
        "命令应被真实消费（SetSymbolRefs 已生效）且不触发关机"
    );
}

#[test]
fn watch_interleave_emits_latest_watch_data_and_sets_flag() {
    let (mut engine, state, events) = engine(true);
    engine.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20000000,
        size: 4,
    }]));
    engine.handle_command(Command::UpdateWatchTargets(vec![MemTarget {
        id: "live_val".into(),
        addr: 0x20000004,
        size: 4,
        auto_refresh: true,
    }]));
    engine.handle_command(Command::SetScopeFreq(1000.0));
    engine.scope_discard_until = None;
    // 插帧监视数据：块 [0x20000004+4B] 一帧有效一帧失败（空字节）
    *state.lock().unwrap() = RecordedState {
        burst: vec![
            (
                Duration::from_millis(1),
                vec![2.5f32.to_le_bytes().to_vec()],
            ),
            (
                Duration::from_millis(2),
                vec![3.5f32.to_le_bytes().to_vec()],
            ),
        ],
        watch_burst: vec![
            vec![1.0f32.to_le_bytes().to_vec()],
            vec![vec![]],
            vec![2.0f32.to_le_bytes().to_vec()],
        ],
        ..Default::default()
    };
    engine.sample_scope();
    assert!(
        engine.watch_interleave_active,
        "示波 1kHz > 监视 5Hz 应插帧"
    );
    let mut saw_watch = false;
    for event in events.try_iter() {
        if let Event::WatchData { values, halted } = event {
            saw_watch = true;
            assert!(!halted);
            assert_eq!(
                values["live_val"],
                2.0f32.to_le_bytes(),
                "只推最后一帧监视值"
            );
        }
    }
    assert!(saw_watch, "插帧监视读应产生 WatchData");
    // 示波帧正常入缓冲
    assert_eq!(engine.scope_buffer.len(), 2);
}

#[test]
fn repeated_targets_and_frequency_do_not_restart_warmup_or_drop_frames() {
    let (mut engine, _, _) = engine(true);
    let targets = vec![ScopeTarget {
        addr: 0x20000000,
        size: 4,
    }];
    engine.handle_command(Command::UpdateScopeTargets(targets.clone()));
    engine.handle_command(Command::SetScopeFreq(200.0));
    engine.scope_discard_until = None;
    engine.scope_buffer.push(ScopeSample {
        t: 1.0,
        values: HashMap::new(),
    });
    engine.handle_command(Command::UpdateScopeTargets(targets));
    engine.handle_command(Command::SetScopeFreq(200.0));
    assert!(engine.scope_discard_until.is_none());
    assert_eq!(engine.scope_buffer.len(), 1);
}

// RTT transport regressions: bounded ring offsets, wrap and failed ACKs.
fn put_bytes(state: &mut RecordedState, addr: u64, bytes: &[u8]) {
    for (i, byte) in bytes.iter().enumerate() {
        let a = addr + i as u64;
        let shift = (a & 3) * 8;
        let word = state.words.entry(a & !3).or_default();
        *word = (*word & !(0xff << shift)) | (u32::from(*byte) << shift);
    }
}
fn edt_frame(kind: u8, seq: u8, payload: &[u8]) -> Vec<u8> {
    let mut f = vec![
        0xa5,
        0x5a,
        kind,
        seq,
        payload.len() as u8,
        (payload.len() >> 8) as u8,
    ];
    f.extend(payload);
    let crc = edt_source::crc16(&f[2..]);
    f.extend(crc.to_le_bytes());
    f
}
fn rtt_fixture(rd: u32, data: &[u8]) -> (RecordingBackend, Arc<Mutex<RecordedState>>) {
    rtt_fixture_with_capacity(rd, data, 1024)
}

fn rtt_fixture_with_capacity(
    rd: u32,
    data: &[u8],
    capacity: u32,
) -> (RecordingBackend, Arc<Mutex<RecordedState>>) {
    let state = Arc::new(Mutex::new(RecordedState::default()));
    {
        let mut s = state.lock().unwrap();
        put_bytes(&mut s, 0x20000000, b"SEGGER RTT\0\0\0\0\0\0");
        s.words.insert(0x20000010, 3);
        s.words.insert(0x20000014, 2);
        s.words.insert(0x2000001c, 0x20001000);
        s.words.insert(0x20000020, capacity);
        s.words.insert(0x20000024, (rd + data.len() as u32) % capacity);
        s.words.insert(0x20000028, rd);
        for (i, b) in data.iter().enumerate() {
            put_bytes(
                &mut s,
                0x20001000 + (u64::from(rd) + i as u64) % u64::from(capacity),
                &[*b],
            );
        }
    }
    (
        RecordingBackend {
            shared: true,
            state: state.clone(),
        },
        state,
    )
}
#[test]
fn rtt_wrap_preserves_config_scope_and_log_with_one_consumer() {
    let mut data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 254, &[0; 12]);
    data.extend(edt_frame(2, 255, &[3, 0xe8, 3, 0, 0, 0, 0, 0]));
    data.extend(edt_frame(4, 17, b"alive"));
    data.extend(edt_frame(edt_source::TYPE_SCOPE_BATCH, 0, &[0; 12]));
    let (mut b, state) = rtt_fixture(1010, &data);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(
        p.scope.rd_off, 1010,
        "attach must preserve queued bytes"
    );
    let (frames, lines) = p.poll(&mut b).unwrap();
    assert_eq!(
        frames.iter().map(|f| f.kind).collect::<Vec<_>>(),
        vec![7, 2, 7]
    );
    assert_eq!(lines, vec!["alive"]);
    assert_eq!(p.scope.frames_lost, 0, "CONFIG shares the scope sequence");
    assert_eq!(p.bad_frames(), 0);
    assert_eq!(
        state.lock().unwrap().writes,
        vec![
            (0x20000028, 0),
            (0x20000028, (1010 + data.len() as u32) % 1024)
        ]
    );
    assert!(p.poll(&mut b).unwrap().0.is_empty());
    assert_eq!(
        state.lock().unwrap().writes.len(),
        2,
        "mixed buffer has only one consumer"
    );
}
#[test]
fn rtt_multi_chunk_wrap_does_not_skip_bytes() {
    let payload = vec![b'x'; 800];
    let data = edt_frame(4, 1, &payload);
    for (saved_limit, live_limit, expected) in
        [(None, None, 128), (Some(192), None, 192), (None, Some(64), 64)]
    {
        let (mut b, state) = rtt_fixture(900, &data);
        let (mut e, _, _) = engine(true);
        if let Some(bytes) = saved_limit {
            e.handle_command(Command::SetRttReadLimit(bytes));
        }
        e.install_rtt_poller(edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap());
        if let Some(bytes) = live_limit {
            e.handle_command(Command::SetRttReadLimit(bytes));
        }
        let poller = e.rtt_poller.as_mut().unwrap();
        let (_, lines) = poller.poll(&mut b).unwrap();
        assert_eq!(lines, vec!["x".repeat(800)]);
        assert_eq!(poller.bad_frames(), 0);
        let state = state.lock().unwrap();
        let chunks = state.reads.iter()
            .filter(|(addr, _)| (0x2000_1000..0x2000_1400).contains(addr))
            .map(|(_, bytes)| *bytes);
        assert_eq!(chunks.clone().max(), Some(expected));
        assert_eq!(chunks.sum::<usize>(), data.len());
    }
}

#[test]
fn rtt_drains_one_second_of_seven_channel_samples_across_ring_wrap() {
    let mut data = Vec::new();
    for batch in 0..250u16 {
        let mut payload = [0; 4 + 4 * 7 * 4];
        payload[..2].copy_from_slice(&batch.to_le_bytes());
        payload[2..4].copy_from_slice(&[1, 0x0f]);
        data.extend(edt_frame(edt_source::TYPE_SCOPE_BATCH, 150u8.wrapping_add(batch as u8), &payload));
    }
    assert_eq!(data.len(), 31_000);
    let (mut b, state) = rtt_fixture_with_capacity(32_720, &data, 32 * 1024);
    let mut poller = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    state.lock().unwrap().rtt_ack_pipeline = true;
    let (frames, _) = poller.poll(&mut b).unwrap();
    assert_eq!(frames.len(), 250);
    for (batch, frame) in frames.iter().enumerate() {
        assert_eq!(frame.payload[..2], (batch as u16).to_le_bytes());
        assert_eq!(frame.payload[3], 0x0f);
    }
    assert_eq!(poller.scope.frames_lost, 0);
    assert_eq!(poller.bad_frames(), 0);
    assert_eq!(poller.scope.peak_backlog_bytes, 31_000);
    assert!(poller.poll(&mut b).unwrap().0.is_empty());
    assert_eq!(poller.scope.backlog_bytes, 0);
    assert_eq!(poller.scope.peak_backlog_bytes, 31_000);
    assert_eq!(state.lock().unwrap().rtt_ack_requests, [None, None]);
}
#[test]
fn named_scope_survives_log_failure_and_does_not_consume_terminal() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 16]);
    let log = edt_frame(4, 1, b"message");
    let (mut b, state) = rtt_fixture(0, &edt_frame(4, 1, b"terminal"));
    {
        let mut s = state.lock().unwrap();
        for (desc, name, buffer, bytes) in [
            (0x20000030, 0x08000100, 0x20002000, data.as_slice()),
            (0x20000048, 0x08000120, 0x20003000, log.as_slice()),
        ] {
            for (offset, value) in [
                (0, name),
                (4, buffer),
                (8, 1024),
                (12, bytes.len() as u32),
                (16, 0),
            ] {
                s.words.insert(desc + offset, value);
            }
            put_bytes(&mut s, u64::from(buffer), bytes);
        }
        put_bytes(&mut s, 0x08000100, b"EDT_SCOPE\0");
        put_bytes(&mut s, 0x08000120, b"EDT_LOG\0");
    }
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.scope.name, "EDT_SCOPE");
    {
        let mut s = state.lock().unwrap();
        s.reads.clear();
        s.short_read_at = Some(0x20003000);
    }
    let (frames, lines) = p.poll(&mut b).unwrap();
    assert_eq!(
        frames.len(),
        1,
        "ACKed scope frames must survive a separate log failure"
    );
    assert!(lines.is_empty());
    assert!(p.log_error.take().unwrap().contains("short read"));
    let s = state.lock().unwrap();
    assert_eq!(s.writes, vec![(0x20000040, data.len() as u32)]);
    assert!(!s
        .reads
        .iter()
        .any(|(a, _)| *a == 0x20000024 || *a == 0x20001000));
    drop(s);
    state.lock().unwrap().reads.clear();
    assert!(p.poll(&mut b).unwrap().0.is_empty());
    assert_eq!(
        state.lock().unwrap().reads,
        vec![(0x2000003c, 8)],
        "empty log channel must not be polled on every scope tick"
    );
}
#[test]
fn rtt_short_read_and_failed_ack_leave_cursor_uncommitted() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut b, state) = rtt_fixture(0, &data);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    state.lock().unwrap().short_read_at = Some(0x20001000);
    assert!(p.poll(&mut b).unwrap().0.is_empty());
    assert!(p.scope.read_error.take().unwrap().contains("short read"));
    assert_eq!(p.scope.rd_off, 0);
    assert!(state.lock().unwrap().writes.is_empty());
    {
        let mut s = state.lock().unwrap();
        s.short_read_at = None;
        s.fail_write_at = Some(0x20000028);
    }
    assert!(p.poll(&mut b).unwrap().0.is_empty());
    assert!(p.scope.read_error.take().unwrap().contains("ACK failed"));
    assert_eq!(p.scope.rd_off, 0);
    state.lock().unwrap().fail_write_at = None;
    assert_eq!(p.poll(&mut b).unwrap().0.len(), 1);
    assert_eq!(p.bad_frames(), 0);
}

#[test]
fn rtt_prefetch_uses_the_delivered_bytes_and_confirms_only_on_success() {
    let bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut backend, state) = rtt_fixture(0, &bytes);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    let snapshot = || RttReadSnapshot {
        wr_off: bytes.len() as u32,
        rd_off: 0,
        acknowledged: false,
        data: bytes.clone(),
    };
    {
        let mut state = state.lock().unwrap();
        state.reads.clear();
        state.rtt_snapshot = Some(snapshot());
        state.fail_write_at = Some(0x20000028);
    }
    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    assert_eq!(poller.scope.rd_off, 0);
    {
        let mut state = state.lock().unwrap();
        assert!(state.reads.is_empty());
        assert!(state.writes.is_empty());
        state.fail_write_at = None;
        state.rtt_snapshot = Some(snapshot());
    }
    let (frames, _) = poller.poll(&mut backend).unwrap();
    assert_eq!(frames.len(), 1);
    assert_eq!(poller.scope.rd_off, bytes.len() as u32);
    let state = state.lock().unwrap();
    assert!(state.reads.is_empty());
    assert_eq!(state.writes, [(0x20000028, bytes.len() as u32)]);
}

#[test]
fn rtt_pipelined_ack_can_confirm_at_ring_wrap() {
    let bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let rd = 1024 - bytes.len() as u32;
    let (mut backend, state) = rtt_fixture(rd, &bytes);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    state.lock().unwrap().rtt_ack_pipeline = true;

    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    assert_eq!(poller.scope.rd_off, rd);
    assert!(state.lock().unwrap().writes.is_empty());
    let (frames, _) = poller.poll(&mut backend).unwrap();
    assert_eq!(frames.len(), 1);
    assert_eq!(poller.scope.rd_off, 0);
    assert!(!poller.restart);
    let state = state.lock().unwrap();
    assert_eq!(state.rtt_ack_requests, [None, Some(0)]);
    assert_eq!(state.writes, [(0x20000028, 0)]);
}

#[test]
fn rtt_rechecks_target_cursor_after_lost_ack_reply() {
    let bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let next_rd = bytes.len() as u32;
    for ack_reached_target in [true, false] {
        let (mut backend, state) = rtt_fixture(0, &bytes);
        let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
        {
            let mut state = state.lock().unwrap();
            state.rtt_ack_pipeline = true;
            state.lose_rtt_ack_reply = Some(ack_reached_target);
        }
        assert!(poller.poll(&mut backend).unwrap().0.is_empty());
        assert!(poller.poll(&mut backend).unwrap().0.is_empty());
        assert!(poller.scope.read_error.as_deref().unwrap().contains("Tcl timeout"));
        let (mut frames, _) = poller.poll(&mut backend).unwrap();
        assert_eq!(state.lock().unwrap().rtt_ack_requests, [None, Some(next_rd), None]);
        if !ack_reached_target {
            assert!(frames.is_empty());
            frames = poller.poll(&mut backend).unwrap().0;
        }
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].seq, 1);
        assert_eq!(poller.scope.rd_off, next_rd);
        assert!(poller.poll(&mut backend).unwrap().0.is_empty());
        assert_eq!(state.lock().unwrap().writes, [(0x20000028, next_rd)]);
    }
}
#[test]
fn wrapped_partial_frame_survives_a_later_read_failure() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut b, state) = rtt_fixture(1010, &data);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    state.lock().unwrap().short_read_at = Some(0x20001000);
    assert!(p.poll(&mut b).unwrap().0.is_empty());
    assert_eq!(
        p.scope.rd_off, 0,
        "successful prefix must release ring capacity"
    );
    assert!(p.scope.read_error.take().unwrap().contains("short read"));
    assert_eq!(state.lock().unwrap().writes, vec![(0x20000028, 0)]);
    // A failed next snapshot must not use the previous WrOff or release bytes.
    state.lock().unwrap().short_read_at = Some(0x20000024);
    assert!(p.poll(&mut b).unwrap().0.is_empty());
    assert_eq!(state.lock().unwrap().writes, vec![(0x20000028, 0)]);

    state.lock().unwrap().short_read_at = None;
    assert_eq!(
        p.poll(&mut b).unwrap().0.len(),
        1,
        "prefix must remain in decoder after later block fails"
    );
    assert_eq!(p.scope.rd_off, 6);
    assert_eq!(p.bad_frames(), 0);
}
#[test]
fn shared_rtt_socket_reopen_keeps_the_partial_frame_and_cursor() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut backend, state) = rtt_fixture(1010, &data);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    state.lock().unwrap().short_read_at = Some(0x20001000);
    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    assert_eq!(poller.scope.rd_off, 0);
    {
        let mut state = state.lock().unwrap();
        state.short_read_at = None;
        state.can_reopen_rtt = true;
    }
    backend.shared = true;
    let (mut engine, _, events) = engine(true);
    engine.backend = Some(Box::new(backend));
    engine.scope_source_kind = 1;
    engine.scope_targets = vec![ScopeTarget { addr: 0x20000000, size: 4 }];
    engine.rtt_poller = Some(poller);
    engine.on_backend_error(BackendError::ConnectionLost("Tcl RPC timed out".into()));

    let poller = engine.rtt_poller.as_mut().unwrap();
    let (frames, _) = poller.poll(engine.backend.as_deref_mut().unwrap()).unwrap();
    assert_eq!(frames.len(), 1);
    assert_eq!(poller.scope.rd_off, 6);
    assert_eq!(poller.bad_frames(), 0);
    assert_eq!(state.lock().unwrap().disconnects, 0);
    assert!(!events.try_iter().any(|event| matches!(event, Event::Disconnected { .. })));
}

#[test]
fn rtt_invalid_offsets_are_rejected_before_allocating_or_reading_ring() {
    let (mut b, state) = rtt_fixture(0, &[]);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    {
        let mut s = state.lock().unwrap();
        s.words.insert(0x20000024, u32::MAX);
        s.reads.clear();
    }
    assert!(p.poll(&mut b).is_err());
    let s = state.lock().unwrap();
    assert_eq!(s.reads, vec![(0x20000024, 8)], "wr+rd read in one snapshot");
    assert!(s.writes.is_empty());
}
#[test]
fn decoder_preserves_sync_split_and_counts_exact_seq_loss() {
    let frame = edt_frame(edt_source::TYPE_SCOPE_BATCH, 4, &[0; 12]);
    let mut d = edt_source::FrameDecoder::new();
    assert!(d.feed(&[0, 9, 0xa5]).is_empty());
    assert_eq!(d.feed(&frame[1..]).len(), 1);
    let mut bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 254, &[0; 12]);
    bytes.extend(edt_frame(2, 1, &[3, 0xe8, 3, 0, 0, 0, 0, 0])); // missing 255 and 0
    bytes.extend(edt_frame(edt_source::TYPE_SCOPE_BATCH, 2, &[0; 12]));
    let (mut b, _) = rtt_fixture(0, &bytes);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.poll(&mut b).unwrap().0.len(), 3);
    assert_eq!(p.scope.frames_lost, 2);
}
#[test]
fn rtt_signature_can_cross_scan_chunk_boundary() {
    let (mut b, state) = rtt_fixture(0, &[]);
    {
        let mut s = state.lock().unwrap();
        put_bytes(&mut s, 0x20000000, &[0; 16]);
        put_bytes(&mut s, 0x200000fc, b"SEGGER RTT\0\0\0\0\0\0");
    }
    assert_eq!(
        edt_source::find_control_block(&mut b, 0x20000000, 1024),
        Some(0x200000fc)
    );
}
#[test]
fn indexed_samples_expose_target_loss_without_host_delay_gaps_and_use_config_rate() {
    let (mut e, _, events) = engine(true);
    e.scope_source_kind = 2;
    e.scope_freq = 1000.0;
    e.scope_targets = vec![ScopeTarget {
        addr: 0x20002000,
        size: 4,
    }];
    let mut frames = vec![edt_source::Frame {
        kind: 2,
        seq: 0,
        payload: edt_config(200, &[0x20002000]),
    }];
    for (seq, index) in [100u32, 101, 104, 104].iter().enumerate() {
        let mut payload = index.to_le_bytes().to_vec();
        payload.extend(1.25f32.to_le_bytes());
        frames.push(edt_source::Frame {
            kind: 5,
            seq: seq as u8 + 1,
            payload,
        });
    }
    e.ingest_scope_edt(frames);
    assert_eq!(e.scope_buffer.len(), 3);
    assert_eq!(e.rtt_clock.samples_lost, 2);
    assert!(((e.scope_buffer[1].t - e.scope_buffer[0].t) - 0.005).abs() < 1e-9);
    assert!(((e.scope_buffer[2].t - e.scope_buffer[1].t) - 0.015).abs() < 1e-9);
    e.flush_scope();
    assert!(events.try_iter().any(|v| matches!(v, Event::ScopeData { interval_us: 5000, seq0: 0, samples, .. } if samples.len() == 3)));
    let mut c = edt_source::SampleClock::default();
    assert_eq!(c.sample(2.0, 1000.0, Some(u32::MAX)), Some(2.0));
    assert_eq!(c.sample(3.0, 1000.0, Some(0)), Some(2.001));
    assert_eq!(c.samples_lost, 0);
}

#[test]
fn switching_scope_source_stops_old_pipeline_and_resets_edt_clock() {
    let (mut e, state, _) = engine(true);
    e.stream_started = true;
    e.watch_interleave_active = true;
    e.rtt_clock.sample(1.0, 200.0, Some(100));
    e.rtt_clock.sample(2.0, 200.0, Some(110));
    e.rtt_rate_hz = 200.0;
    e.scope_buffer.push(ScopeSample {
        t: 3.0,
        values: HashMap::new(),
    });
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 921600,
    });
    assert_eq!(state.lock().unwrap().scope_stops, 1);
    assert!(!e.stream_started);
    assert!(!e.watch_interleave_active);
    assert!(e.stream_dirty);
    assert!(e.scope_buffer.is_empty());
    assert_eq!(e.rtt_clock.samples_lost, 0);
    assert_eq!(e.rtt_rate_hz, 1000.0);
    assert_eq!(e.rtt_clock.sample(5.0, 1000.0, Some(110)), Some(5.0));
}

#[test]
fn edt_startup_drains_stale_samples_but_preserves_config_and_active_loss() {
    let (mut e, _, _) = engine(true);
    e.scope_source_kind = 1;
    e.scope_targets = vec![ScopeTarget {
        addr: 0x20002000,
        size: 4,
    }];
    e.scope_discard_until = Some(Instant::now() + Duration::from_millis(150));
    let sample = |index| rtt_f32_sample(index, &[1.25]);
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: rtt_fixed_config(200, &[0x20002000]),
        },
        sample(10),
    ]);
    assert_eq!(e.rtt_rate_hz, 200.0);
    assert!(e.scope_buffer.is_empty());
    assert!(!e.rtt_clock.is_started());
    e.scope_discard_until = None;
    e.ingest_scope_edt(vec![sample(100001), sample(100004)]);
    assert_eq!(e.scope_buffer.len(), 2);
    assert_eq!(
        e.rtt_clock.samples_lost, 2,
        "warmup must not mask loss after recording starts"
    );
    assert!((e.scope_buffer[1].t - e.scope_buffer[0].t - 0.015).abs() < 1e-9);
}

fn edt_config(rate_hz: u32, addresses: &[u32]) -> Vec<u8> {
    let mut bytes = vec![addresses.len() as u8];
    bytes.extend(rate_hz.to_le_bytes());
    bytes.extend([1, 4, 0]);
    for addr in addresses {
        bytes.extend(addr.to_le_bytes());
    }
    bytes
}

fn edt_sample(index: u32, values: &[f32]) -> edt_source::Frame {
    let mut payload = index.to_le_bytes().to_vec();
    for value in values {
        payload.extend(value.to_le_bytes());
    }
    edt_source::Frame {
        kind: 5,
        seq: 1,
        payload,
    }
}

#[test]
fn edt_four_channels_are_bound_by_address_across_remove_reorder_and_add() {
    let (mut e, _, _) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    let target = |addr| ScopeTarget { addr, size: 4 };
    let addresses = [0x20002000, 0x20002004, 0x20002008, 0x2000200c];
    // Start with the fourth firmware channel first in the UI.
    e.handle_command(Command::UpdateScopeTargets(vec![
        target(addresses[3].into()),
        target(addresses[0].into()),
        target(addresses[1].into()),
        target(addresses[2].into()),
    ]));
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: rtt_fixed_config(1000, &addresses),
        },
        rtt_f32_sample(1, &[1.0, 2.0, 3.0, 4.0]),
    ]);
    let value = |e: &Engine, addr: u32| {
        f32::from_le_bytes(
            e.scope_buffer.last().unwrap().values[&format!("0x{addr:08x}")]
                .as_slice()
                .try_into()
                .unwrap(),
        )
    };
    assert_eq!(value(&e, addresses[3]), 4.0);
    assert_eq!(value(&e, addresses[0]), 1.0);
    e.handle_command(Command::UpdateScopeTargets(vec![
        target(addresses[2].into()),
        target(addresses[3].into()),
    ]));
    e.ingest_scope_edt(vec![rtt_f32_sample(4, &[10.0, 20.0, 30.0, 40.0])]);
    assert_eq!(value(&e, addresses[2]), 30.0);
    assert_eq!(value(&e, addresses[3]), 40.0);
    e.handle_command(Command::UpdateScopeTargets(vec![
        target(addresses[3].into()),
        target(addresses[1].into()),
        target(0x20002010),
    ]));
    e.ingest_scope_edt(vec![rtt_f32_sample(8, &[100.0, 200.0, 300.0, 400.0])]);
    assert_eq!(value(&e, addresses[3]), 400.0);
    assert_eq!(value(&e, addresses[1]), 200.0);
    assert!(e.scope_buffer.last().unwrap().values["0x20002010"].is_empty());
    assert!(e
        .rtt_mapping_warning
        .as_ref()
        .unwrap()
        .contains("0x20002010"));
}

#[test]
fn edt_legacy_or_missing_address_map_cannot_mislabel_other_variables() {
    let (mut e, _, events) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20002000,
        size: 4,
    }]));
    e.ingest_scope_edt(vec![edt_sample(1, &[77.0])]);
    assert!(
        e.scope_buffer.is_empty(),
        "wait for CONFIG rather than assume a mapping"
    );
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: vec![1, 232, 3, 0, 0, 0, 0, 0],
        },
        edt_sample(2, &[77.0]),
    ]);
    assert!(e.scope_buffer.is_empty());
    assert!(e.rtt_config.is_none());
    assert!(events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("RTT 示波需要四样本批量帧"))));
}

#[test]
fn edt_eight_channels_and_config_changes_are_validated() {
    let (mut e, _, _) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    let addresses: Vec<u32> = (0..8).map(|i| 0x20002000 + i * 4).collect();
    e.handle_command(Command::UpdateScopeTargets(
        addresses
            .iter()
            .rev()
            .map(|a| ScopeTarget {
                addr: u64::from(*a),
                size: 4,
            })
            .collect(),
    ));
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: rtt_fixed_config(1000, &addresses),
        },
        rtt_f32_sample(1, &[1., 2., 3., 4., 5., 6., 7., 8.]),
    ]);
    assert_eq!(e.scope_buffer[0].values["0x2000201c"], 8f32.to_le_bytes());
    let before = e.scope_buffer.len();
    e.ingest_scope_edt(vec![rtt_f32_sample(4, &[1., 2., 3.])]);
    assert_eq!(
        e.scope_buffer.len(),
        before,
        "frame channel count must match CONFIG"
    );
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: rtt_fixed_config(200, &[addresses[7]]),
        },
        rtt_f32_sample(8, &[99.]),
    ]);
    assert_eq!(e.scope_buffer[0].values["0x2000201c"], 99f32.to_le_bytes());
    assert!(e.scope_buffer[0].values["0x20002000"].is_empty());
    // A truncated new CONFIG invalidates the previous map.
    let mut bad = rtt_fixed_config(200, &[addresses[0]]);
    bad.pop();
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: bad,
        },
        rtt_f32_sample(12, &[123.]),
    ]);
    assert!(e.rtt_config.is_none());
    assert_eq!(e.scope_buffer.len(), 1);
    for count in [0u8, 9] {
        let mut bytes = rtt_fixed_config(1000, &[addresses[0]]);
        bytes[0] = count;
        assert!(edt_source::StreamConfig::parse(&bytes).is_err());
    }
}

fn control_fixture(wr: u32, rd: u32) -> (RecordingBackend, Arc<Mutex<RecordedState>>) {
    let (b, state) = rtt_fixture(0, &[]);
    {
        let mut s = state.lock().unwrap();
        for (offset, value) in [
            (0, 0x08000180),
            (4, 0x20004000),
            (8, 256),
            (12, wr),
            (16, rd),
        ] {
            s.words.insert(0x20000078 + offset, value);
        }
        put_bytes(&mut s, 0x08000180, b"EDT_CTRL\0");
    }
    (b, state)
}

fn rtt_fixed_config(rate_hz: u32, addresses: &[u32]) -> Vec<u8> {
    let mut payload = edt_config(rate_hz, addresses);
    payload[7] = 1;
    payload
}

fn rtt_batch_config(generation: u32, rate: u32, targets: &[(u32, u32)]) -> edt_source::Frame {
    let mut config = raw_config(generation, rate, targets);
    config.payload[7] = 1;
    config
}

fn rtt_batch_sample(generation: u32, index: u32, data: &[u8]) -> edt_source::Frame {
    let slots = edt_source::SCOPE_BATCH_SLOTS;
    let number = (index / slots as u32) as u16;
    let slot = index as usize % slots;
    let mut payload = vec![0; 4 + slots * data.len()];
    payload[..2].copy_from_slice(&number.to_le_bytes());
    payload[2] = generation as u8;
    payload[3] = 1 << slot;
    let start = 4 + slot * data.len();
    payload[start..start + data.len()].copy_from_slice(data);
    edt_source::Frame { kind: edt_source::TYPE_SCOPE_BATCH, seq: 1, payload }
}

fn rtt_f32_sample(index: u32, values: &[f32]) -> edt_source::Frame {
    let data: Vec<_> = values.iter().flat_map(|value| value.to_le_bytes()).collect();
    rtt_batch_sample(0, index, &data)
}

fn raw_config(generation: u32, rate: u32, targets: &[(u32, u32)]) -> edt_source::Frame {
    let mut payload = vec![targets.len() as u8];
    payload.extend(rate.to_le_bytes());
    payload.extend([2, 8, 0]);
    payload.extend(generation.to_le_bytes());
    for (addr, size) in targets {
        payload.extend(addr.to_le_bytes());
        payload.extend(size.to_le_bytes());
    }
    edt_source::Frame {
        kind: 2,
        seq: 0,
        payload,
    }
}

fn raw_sample(generation: u32, index: u32, data: &[u8]) -> edt_source::Frame {
    let mut payload = index.to_le_bytes().to_vec();
    payload.extend(generation.to_le_bytes());
    payload.extend(data);
    edt_source::Frame {
        kind: edt_source::TYPE_SCOPE_RAW,
        seq: 1,
        payload,
    }
}

#[test]
fn rtt_batches_keep_slot_gaps_and_timestamps_across_batch_wrap() {
    let (mut e, _, _) = engine(true);
    let targets = [(0x20002000, 4)];
    e.scope_source_kind = 1;
    e.scope_targets = vec![ScopeTarget { addr: u64::from(targets[0].0), size: 4 }];
    e.rtt_request_generation = 0x12a;
    let config = rtt_batch_config(e.rtt_request_generation, 1000, &targets);
    let batch = |number: u16, generation, mask| {
        let mut payload = number.to_le_bytes().to_vec();
        payload.extend([generation, mask]);
        for value in [1.0f32, 2.0, 3.0, 4.0] {
            payload.extend(value.to_le_bytes());
        }
        edt_source::Frame { kind: edt_source::TYPE_SCOPE_BATCH, seq: 0, payload }
    };
    let frames = [
        config,
        raw_sample(e.rtt_request_generation, 0, &99f32.to_le_bytes()),
        batch(65535, 0x2a, 0x0b),
        batch(65535, 0x2a, 0x0b),
        batch(0, 0x2b, 0x0f),
        batch(0, 0x2a, 0x0f),
        batch(2, 0x2a, 1),
    ];
    let bytes: Vec<_> = frames.iter().enumerate()
        .flat_map(|(seq, frame)| edt_frame(frame.kind, seq as u8, &frame.payload))
        .collect();
    let (mut backend, _) = rtt_fixture(0, &bytes);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    let (frames, _) = poller.poll(&mut backend).unwrap();
    assert_eq!(frames.len(), 6, "RTT must filter the legacy single-sample frame");
    assert_eq!(poller.bad_frames(), 0);
    assert_eq!(poller.scope.frames_lost, 0);
    e.ingest_scope_edt(frames);
    assert_eq!(e.edt_drop_dup, 1);
    assert_eq!(e.edt_drop_gen, 1);
    assert_eq!(e.rtt_clock.samples_lost, 5);
    let first = e.scope_buffer[0].t;
    let time_ms: Vec<_> = e.scope_buffer.iter().map(|s| ((s.t - first) * 1000.0).round() as u32).collect();
    assert_eq!(time_ms, [0, 1, 3, 4, 5, 6, 7, 12]);
    let values: Vec<_> = e.scope_buffer.iter()
        .map(|sample| f32::from_le_bytes(sample.values["0x20002000"].as_slice().try_into().unwrap()))
        .collect();
    assert_eq!(values, [1.0, 2.0, 4.0, 1.0, 2.0, 3.0, 4.0, 1.0]);

    e.rtt_request_generation += 256;
    e.ingest_scope_edt(vec![batch(3, 0x2a, 0x0f)]);
    assert_eq!(e.edt_drop_gen, 2, "low byte reuse must wait for a full CONFIG");
    assert_eq!(e.scope_buffer.len(), 8);
}

#[test]
fn rtt_control_wrap_is_atomic_and_does_not_publish_partial_write() {
    let (mut b, state) = control_fixture(240, 220);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.control.as_ref().unwrap().name, "EDT_CTRL");
    let frame = edt_source::selection_frame(42, 1000, &[(0x20005000, 4); 4]);
    state.lock().unwrap().fail_write_at = Some(0x20004000);
    assert!(p.send_selection(&mut b, &frame).is_err());
    assert_eq!(
        state.lock().unwrap().words[&0x20000084],
        240,
        "WrOff must stay unpublished"
    );
    state.lock().unwrap().fail_write_at = None;
    assert!(p.send_selection(&mut b, &frame).unwrap());
    let mut bytes = b.read_bytes(0x200040f0, 16).unwrap();
    bytes.extend(b.read_bytes(0x20004000, frame.len() - 16).unwrap());
    assert_eq!(bytes, frame);
    assert_eq!(
        state.lock().unwrap().words[&0x20000084],
        (240 + frame.len() as u32) % 256
    );
    let decoded = edt_source::FrameDecoder::new().feed(&bytes);
    assert_eq!(decoded[0].kind, edt_source::TYPE_SELECT);
    assert_eq!(decoded[0].payload[1], 4);
    state
        .lock()
        .unwrap()
        .words
        .insert(0x20000088, (240 + frame.len() as u32 + 1) % 256);
    state.lock().unwrap().writes.clear();
    assert!(!p.send_selection(&mut b, &frame).unwrap());
    assert!(
        state.lock().unwrap().writes.is_empty(),
        "full control ring is retried without overwrite"
    );
}

#[test]
fn rtt_rate_change_sends_only_the_supported_rates() {
    let (mut backend, state) = control_fixture(0, 0);
    let poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    let (mut e, _, _) = engine(true);
    e.backend = Some(Box::new(backend));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    let targets = [(0x20005000, 4)];
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: u64::from(targets[0].0),
        size: targets[0].1,
    }]));
    e.rtt_poller = Some(poller);

    let drain_control_frame = |e: &mut Engine| {
        let (wr, rd) = {
            let mut state = state.lock().unwrap();
            let wr = state.words[&0x20000084];
            let rd = state.words.insert(0x20000088, wr).unwrap();
            (wr, rd)
        };
        let bytes = e
            .backend
            .as_mut()
            .unwrap()
            .read_bytes(0x20004000 + u64::from(rd), (wr - rd) as usize)
            .unwrap();
        let mut frames = edt_source::FrameDecoder::new().feed(&bytes);
        assert_eq!(frames.len(), 1);
        let frame = frames.pop().unwrap();
        assert_eq!(frame.kind, edt_source::TYPE_SELECT);
        let generation = u32::from_le_bytes(frame.payload[4..8].try_into().unwrap());
        let rate_hz = u32::from_le_bytes(frame.payload[8..12].try_into().unwrap());
        (generation, rate_hz)
    };

    let mut last_generation = e.rtt_request_generation;
    for (requested_hz, expected_hz) in [(250.0, 200), (100.0, 100), (750.0, 500), (800.0, 1000)] {
        e.handle_command(Command::SetScopeFreq(requested_hz));
        assert_eq!(e.confirmed_rtt_rate_hz(), None);
        e.service_edt_control();
        let (generation, rate) = drain_control_frame(&mut e);
        assert_ne!(generation, last_generation);
        assert_eq!(rate, expected_hz);
        e.ingest_scope_edt(vec![rtt_batch_config(generation, rate, &targets)]);
        assert!(!e.rtt_selection_dirty);
        assert_eq!(e.rtt_rate_hz, f64::from(expected_hz));
        assert_eq!(e.confirmed_rtt_rate_hz(), Some(expected_hz));
        last_generation = generation;
    }

    e.handle_command(Command::SetScopeFreq(5000.0));
    assert_eq!(e.rtt_request_generation, last_generation);
    assert!(!e.rtt_selection_dirty);
    assert_eq!(e.scope_freq, 5000.0);
}

#[test]
fn switching_sources_applies_the_destination_rate() {
    let (mut e, _, _) = engine(true);
    for (kind, rate_hz, expected_hz) in [(1, 500.0, 500), (2, 250.0, 250), (0, 2500.0, 1000)] {
        e.handle_command(Command::SetScopeSourceWithRate {
            kind,
            port: String::new(),
            baud: 921600,
            rate_hz,
        });
        assert_eq!(e.scope_source_kind, kind);
        assert_eq!(e.scope_freq, rate_hz);
        assert_eq!(e.edt_requested_rate_hz(e.scope_freq), expected_hz);
        assert_eq!(e.confirmed_rtt_rate_hz(), None);
    }
}

#[test]
fn dynamic_edt_selects_fourth_variable_and_rejects_stale_generation() {
    let (mut b, _) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, _) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    let targets = [
        (0x20005000, 4),
        (0x20005004, 4),
        (0x20005008, 4),
        (0x2000500c, 4),
    ];
    e.handle_command(Command::UpdateScopeTargets(
        targets
            .iter()
            .map(|(addr, size)| ScopeTarget {
                addr: u64::from(*addr),
                size: *size,
            })
            .collect(),
    ));
    let generation = e.rtt_request_generation;
    e.ingest_scope_edt(vec![rtt_batch_config(generation.wrapping_sub(1), 1000, &targets)]);
    assert!(e.rtt_config.is_none());
    assert!(e.rtt_selection_dirty);
    e.ingest_scope_edt(vec![rtt_batch_config(generation, 1000, &targets)]);
    assert!(!e.rtt_selection_dirty);
    let mut data = Vec::new();
    for v in [1f32, 2., 3., 4.] {
        data.extend(v.to_le_bytes());
    }
    e.ingest_scope_edt(vec![
        rtt_batch_sample(generation.wrapping_sub(1), 1, &data),
        rtt_batch_sample(generation, 1, &data),
    ]);
    assert_eq!(e.scope_buffer.len(), 1);
    assert_eq!(e.scope_buffer[0].values["0x2000500c"], 4f32.to_le_bytes());
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x2000500c,
        size: 4,
    }]));
    assert!(e.scope_buffer.is_empty());
    e.ingest_scope_edt(vec![rtt_batch_sample(generation, 2, &data)]);
    assert!(
        e.scope_buffer.is_empty(),
        "queued old samples must not become the new selection"
    );
    let newer = e.rtt_request_generation;
    e.ingest_scope_edt(vec![
        rtt_batch_config(newer, 200, &targets[3..]),
        rtt_batch_sample(newer, 1, &9f32.to_le_bytes()),
    ]);
    assert_eq!(e.scope_buffer[0].values["0x2000500c"], 9f32.to_le_bytes());
    assert_eq!(e.rtt_rate_hz, 200.0);
}

#[test]
fn dynamic_edt_preserves_raw_integer_and_float_widths() {
    let (mut e, _, _) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    let targets = [
        (0x20005000, 1),
        (0x20005008, 2),
        (0x20005010, 4),
        (0x20005018, 8),
    ];
    e.handle_command(Command::UpdateScopeTargets(
        targets
            .iter()
            .rev()
            .map(|(addr, size)| ScopeTarget {
                addr: u64::from(*addr),
                size: *size,
            })
            .collect(),
    ));
    let mut data = vec![127u8];
    data.extend((-123i16).to_le_bytes());
    data.extend(2.5f32.to_le_bytes());
    data.extend(0x0123456789abcdefu64.to_le_bytes());
    e.ingest_scope_edt(vec![
        rtt_batch_config(e.rtt_request_generation, 1000, &targets),
        rtt_batch_sample(e.rtt_request_generation, 1, &data),
    ]);
    let sample = &e.scope_buffer[0];
    assert_eq!(sample.values["0x20005000"], vec![127]);
    assert_eq!(sample.values["0x20005008"], (-123i16).to_le_bytes());
    assert_eq!(sample.values["0x20005010"], 2.5f32.to_le_bytes());
    assert_eq!(
        sample.values["0x20005018"],
        0x0123456789abcdefu64.to_le_bytes()
    );
}

// ===== 目标重启检测（RdOff 回退）与停止事务生命周期 =====

#[test]
fn rtt_rdoff_rollback_detects_target_restart_before_touching_ring() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut b, state) = rtt_fixture(600, &data);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.scope.rd_off, 600);
    {
        let mut s = state.lock().unwrap();
        // 目标重启：wr/rd 全部清零，环内 600..620 仍是陈旧帧
        s.words.insert(0x20000024, 0);
        s.words.insert(0x20000028, 0);
        s.reads.clear();
        s.writes.clear();
    }
    let error = p.poll(&mut b).unwrap_err();
    assert!(error.contains("重启"), "restart must be named: {error}");
    assert!(p.restart);
    let s = state.lock().unwrap();
    // 只读了一次描述符快照：陈旧环数据未被读取，RdOff 未被 ACK——
    // 旧 ACK/旧 RAW 没有机会进入解码与交付
    assert_eq!(s.reads, vec![(0x20000024, 8)]);
    assert!(s.writes.is_empty());
}

#[test]
fn rtt_rdoff_advance_by_foreign_consumer_is_followed_without_rebuild() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut b, state) = rtt_fixture(600, &data);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    {
        let mut s = state.lock().unwrap();
        // 另一消费者（如 CLion RTT 控制台）前移了 RdOff
        s.words.insert(0x20000028, 610);
    }
    let (frames, _) = p.poll(&mut b).unwrap();
    assert!(frames.is_empty());
    // 先同步到外部游标 610，再把剩余 10 字节排空到 wr=620
    assert_eq!(p.scope.rd_off, 620);
    assert!(!p.restart);
}

#[test]
fn edt_reset_preserves_timeline_monotonicity_and_loss_counter() {
    let (mut e, _, _) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20002000,
        size: 4,
    }]));
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: rtt_fixed_config(1000, &[0x20002000]),
        },
        rtt_f32_sample(1, &[1.0]),
        rtt_f32_sample(4, &[2.0]),
    ]);
    assert_eq!(e.scope_buffer.len(), 2);
    let lost_before = e.rtt_clock.samples_lost;
    let t_before = e.scope_buffer[1].t;
    e.handle_command(Command::Reset);
    assert!(e.rtt_poller.is_none(), "stale poller must not survive Reset");
    assert!(e.rtt_config.is_none());
    assert!(!e.edt_stop_pending);
    assert!(e.rtt_control_sent_at.is_none());
    assert!(e.rtt_clock.is_started(), "timeline base must be kept");
    // 目标重启后以新基数重新计数：时间戳必须从原时间轴继续。新 CONFIG
    // 会先按既有逻辑 flush 旧批次（推给事件），缓冲里只留新样本。
    e.ingest_scope_edt(vec![
        edt_source::Frame {
            kind: 2,
            seq: 0,
            payload: rtt_fixed_config(1000, &[0x20002000]),
        },
        rtt_f32_sample(1, &[3.0]),
    ]);
    assert_eq!(e.scope_buffer.len(), 1);
    assert!(
        e.scope_buffer[0].t >= t_before,
        "timeline went backwards after Reset: {} < {t_before}",
        e.scope_buffer[0].t
    );
    assert_eq!(e.rtt_clock.samples_lost, lost_before);
}

#[test]
fn edt_stop_is_delivered_and_pending_stays_clear() {
    let (mut b, state) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    e.stop_edt_target();
    assert!(!e.edt_stop_pending);
    assert!(e.edt_stop_ctrl.is_none());
    // 空选择帧（12B payload + 8B 头/尾）已写入下行环并发布 WrOff
    assert_eq!(state.lock().unwrap().words[&0x20000084], 20);
    assert!(!events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("停止命令写入失败"))));
}

#[test]
fn edt_switch_rtt_to_uart_stops_via_original_rtt_link() {
    // 换源一律经"原链路"发停止指令（空选择）：RTT→UART 的停止必须走
    // RTT 下行环（此前 rtt_to_uart 例外完全跳过停止，目标在 RTT 上继续
    // 采样；且停止重试若跟随新源会经 UART 把刚恢复的采样停掉）
    let (mut b, state) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, _) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    let writes_before = state.lock().unwrap().writes.len();
    e.handle_command(Command::SetScopeSource {
        kind: 2,
        port: String::new(),
        baud: 921600,
    });
    assert!(
        state.lock().unwrap().writes.len() > writes_before,
        "stop frame must be written via the original RTT down ring"
    );
    assert!(!e.edt_stop_pending, "stop delivered synchronously via RTT");
}

#[test]
fn edt_stop_without_control_channel_is_silent_noop() {
    let (mut e, _, events) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    // 旧固件（无 EDT_CTRL）或控制块未定位：无从停止，不得置位 pending
    // 也不得在引擎循环里每轮刷日志
    e.stop_edt_target();
    assert!(!e.edt_stop_pending);
    assert!(e.edt_stop_ctrl.is_none());
    assert!(!events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("停止"))));
}

#[test]
fn edt_stop_write_failure_survives_source_switch_and_is_bounded() {
    let (mut b, state) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    // 下行缓冲写入失败：模拟传输故障
    state.lock().unwrap().fail_write_at = Some(0x20004000);
    e.stop_edt_target();
    assert!(e.edt_stop_pending);
    assert!(
        e.edt_stop_ctrl.is_some(),
        "control descriptor must be saved for retry"
    );
    // 切走数据源：poller 销毁，但停止事务不得被丢弃——目标仍在采样
    e.handle_command(Command::SetScopeSource {
        kind: 0,
        port: String::new(),
        baud: 0,
    });
    assert!(e.rtt_poller.is_none());
    assert!(e.edt_stop_pending, "switching source must not abandon the stop");
    // 有界重试：8 次失败后放弃并如实告警
    for _ in 0..8 {
        assert!(e.edt_stop_pending);
        e.retry_edt_stop();
    }
    assert!(!e.edt_stop_pending, "retries must be bounded");
    assert!(e.edt_stop_ctrl.is_none());
    assert!(events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("仍在采样"))));
}

#[test]
fn edt_stop_pending_does_not_survive_disconnect() {
    let (mut b, state) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    state.lock().unwrap().fail_write_at = Some(0x20004000);
    e.stop_edt_target();
    assert!(e.edt_stop_pending);
    e.handle_command(Command::Disconnect);
    assert!(
        !e.edt_stop_pending,
        "stop intent must not leak into the next session"
    );
    assert!(e.edt_stop_ctrl.is_none());
    assert!(e.backend.is_none());
    assert!(events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("断开前停止命令未送达"))));
}

#[test]
fn edt_confirmed_selection_revokes_pending_stop() {
    let (mut b, state) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, _) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    // 直接设置目标（不经 UpdateScopeTargets 命令——那会先成功发送一次
    // 选择帧，把下行环 wr 推过 fail_write_at 的地址）
    e.scope_targets = vec![ScopeTarget {
        addr: 0x20005000,
        size: 4,
    }];
    e.mark_edt_selection_changed();
    // 停止帧写入失败 → pending + 保存控制通道
    state.lock().unwrap().fail_write_at = Some(0x20004000);
    e.stop_edt_target();
    assert!(e.edt_stop_pending);
    // 切走再切回：poller 销毁，但停止事务保留（写入故障未解除仍失败）
    e.handle_command(Command::SetScopeSource {
        kind: 0,
        port: String::new(),
        baud: 0,
    });
    assert!(e.edt_stop_pending);
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    assert!(e.edt_stop_pending);
    // 故障解除 + 新 poller：确认送达非空选择后，旧停止事务必须被撤销——
    // 否则残留重试会在新采样恢复后再发一次空选择
    state.lock().unwrap().fail_write_at = None;
    e.rtt_poller = Some(
        edt_source::RttPoller::attach(e.backend.as_mut().unwrap().as_mut(), 0x20000000).unwrap(),
    );
    e.rtt_selection_dirty = true;
    e.rtt_control_sent_at = None;
    e.service_edt_control();
    assert!(
        !e.edt_stop_pending && e.edt_stop_ctrl.is_none(),
        "confirmed selection must revoke the stale stop"
    );
    // Only the 28-byte one-target SELECT is published.
    assert_eq!(state.lock().unwrap().words[&0x20000084], 28);
}

#[test]
fn edt_restart_via_poll_path_resets_index_base() {
    let (b, state) = control_fixture(0, 0);
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20005000,
        size: 4,
    }]));
    let gen = e.rtt_request_generation;
    let serialize = |frames: &[edt_source::Frame]| -> Vec<u8> {
        let mut bytes = Vec::new();
        for f in frames {
            bytes.extend(edt_frame(f.kind, f.seq, &f.payload));
        }
        bytes
    };
    // 旧会话：CONFIG(gen) + 样本 index=1，经真实 poll 路径消费
    let old = serialize(&[
        rtt_batch_config(gen, 1000, &[(0x20005000, 4)]),
        rtt_batch_sample(gen, 1, &1f32.to_le_bytes()),
    ]);
    {
        let mut s = state.lock().unwrap();
        put_bytes(&mut s, 0x20001000, &old);
        s.words.insert(0x20000024, old.len() as u32);
    }
    e.rtt_poller =
        Some(edt_source::RttPoller::attach(e.backend.as_mut().unwrap().as_mut(), 0x20000000).unwrap());
    e.next_scope = Instant::now();
    e.sample_scope();
    assert_eq!(e.scope_buffer.len(), 1);
    // 目标重启：wr/rd 清零，新会话帧与旧基准同索引（index=1）
    let fresh = serialize(&[
        rtt_batch_config(gen, 1000, &[(0x20005000, 4)]),
        rtt_batch_sample(gen, 1, &2f32.to_le_bytes()),
    ]);
    {
        let mut s = state.lock().unwrap();
        // 目标重启：上行 RdOff/WrOff 与下行 WrOff 全部清零（真实重启行为）
        s.words.insert(0x20000024, 0);
        s.words.insert(0x20000028, 0);
        s.words.insert(0x20000084, 0);
        put_bytes(&mut s, 0x20001000, &fresh);
        s.words.insert(0x20000024, fresh.len() as u32);
    }
    e.next_scope = Instant::now();
    e.sample_scope(); // poll 报重启 → poller 丢弃 + 索引基准作废
    assert!(e.rtt_poller.is_none());
    e.next_scope = Instant::now();
    e.sample_scope(); // 重建 attach → 消费新会话帧
    // 新 CONFIG 触发既有的"CONFIG 变更先 flush 旧批次"：旧样本经事件交付
    assert!(
        events.try_iter().any(|v| matches!(
            v,
            Event::ScopeData { samples, .. }
            if samples.len() == 1 && samples[0].values["0x20005000"] == 1f32.to_le_bytes()
        )),
        "old session's last sample must be delivered before the rebuild"
    );
    assert_eq!(e.scope_buffer.len(), 1);
    assert_eq!(
        e.scope_buffer[0].values["0x20005000"],
        2f32.to_le_bytes(),
        "new session's index-1 sample must not be dropped as a duplicate"
    );
}

#[test]
fn edt_gen0_config_as_restart_evidence_resets_index_base() {
    let (mut b, _) = control_fixture(0, 0);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, _) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20005000,
        size: 4,
    }]));
    let gen = e.rtt_request_generation;
    // 旧基准 last_index=1（经 ingest 建立游标仍为 0——重启检测盲区）
    e.ingest_scope_edt(vec![
        rtt_batch_config(gen, 1000, &[(0x20005000, 4)]),
        rtt_batch_sample(gen, 1, &1f32.to_le_bytes()),
    ]);
    assert_eq!(e.scope_buffer.len(), 1);
    // 重启但游标恰为 0：gen=0 CONFIG（宿主永不下发 0）→ 重发确认 → 新样本 index=1
    e.ingest_scope_edt(vec![
        rtt_batch_config(0, 1000, &[]),
        rtt_batch_config(gen, 1000, &[(0x20005000, 4)]),
        rtt_batch_sample(gen, 1, &2f32.to_le_bytes()),
    ]);
    assert_eq!(
        e.scope_buffer.len(),
        2,
        "gen-0 CONFIG must invalidate the stale index base"
    );
    assert_eq!(e.scope_buffer[1].values["0x20005000"], 2f32.to_le_bytes());
}

#[test]
fn rtt_foreign_consumer_wrapping_past_ring_end_is_not_a_restart() {
    let data = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let (mut b, state) = rtt_fixture(1000, &data);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.scope.rd_off, 1000);
    {
        let mut s = state.lock().unwrap();
        // 外部消费者从 1000 消费到环尾回绕到 20；目标写到 30
        s.words.insert(0x20000028, 20);
        s.words.insert(0x20000024, 30);
    }
    let (frames, _) = p.poll(&mut b).unwrap();
    assert!(!p.restart, "foreign wrap must not look like a restart");
    assert_eq!(
        p.scope.rd_off, 30,
        "followed the foreign cursor then drained to wr"
    );
    assert!(frames.is_empty(), "20..30 holds no complete frame");
}

#[test]
fn edt_target_drops_counter_flows_to_scope_perf() {
    // 目标侧丢弃计数：地址下发 → 引擎每秒读 → scope_perf 暴露，
    // 供用户区分"缓冲溢出丢帧"与"任务速率低于配置速率"
    let (mut e, state, _) = engine(true);
    e.scope_source_kind = 1;
    e.handle_command(Command::SetEdtTargetDropsAddr(Some(0x20003000)));
    put_bytes(&mut state.lock().unwrap(), 0x20003000, &[0x40, 0xe2, 0x01, 0x00]); // 123456
    e.next_edt_drops_poll = Instant::now() - Duration::from_millis(10);
    e.poll_edt_target_drops();
    let (reply_tx, reply_rx) = crossbeam_channel::bounded(1);
    e.handle_command(Command::ScopePerf { reply: reply_tx });
    let perf = reply_rx.recv().unwrap().unwrap();
    assert_eq!(perf.get("edtScopeTargetDrops"), Some(&serde_json::json!(123456)));
}

/// UART 源单元测试脚手架：COM 口用真实句柄不可行，以
/// `UartSource` 之外的路径驱动——这里直接测引擎逻辑（串口侧由
/// repro_uart_source.py 真机验证）。
#[test]
fn edt_uart_selection_is_scope_only_watch_link_removed() {
    // V1.2.81：UART 链路只承载示波（+日志镜像）——监视链路已删除，
    // 选择帧只含 scope 目标（watch 不再参与/不占用通道）
    let (mut e, _, _) = engine(true);
    e.scope_source_kind = 2;
    // 用 None 后端：UART 源不走 DebugBackend
    e.backend = None;
    e.handle_command(Command::SetScopeSource {
        kind: 2,
        port: String::new(),
        baud: 921600,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20005000,
        size: 4,
    }]));
    e.handle_command(Command::UpdateWatchTargets(vec![MemTarget {
        id: "w1".into(),
        addr: 0x20005004,
        size: 4,
        auto_refresh: true,
    }]));
    let targets = e.edt_uart_requested_targets();
    assert_eq!(
        targets,
        vec![(0x20005000, 4)],
        "selection must contain scope targets only (watch link removed)"
    );
    // 未收到目标 CONFIG 确认前不得提前覆写通道映射，避免改配间隙旧帧越界 panic
    assert_eq!(
        e.rtt_target_channels,
        vec![None],
        "channel map must remain unconfirmed until target CONFIG arrives"
    );
    let gen = e.rtt_request_generation;
    e.ingest_scope_edt(vec![raw_config(gen, 1000, &[(0x20005000, 4)])]);
    assert_eq!(
        e.rtt_target_channels,
        vec![Some(0)],
        "scope var maps to channel 0 after target CONFIG confirmation"
    );
}

#[test]
fn edt_heartbeat_frame_structure() {
    // 主机保活心跳（RTT/UART 下行统一）：零载荷 0x12 帧，CRC 覆盖 TYPE..LEN
    let f = edt_source::heartbeat_frame(0xAB);
    assert_eq!(&f[..2], &[edt_source::SYNC0, edt_source::SYNC1]);
    assert_eq!(f[2], edt_source::TYPE_HEARTBEAT);
    assert_eq!(f[3], 0xAB);
    assert_eq!(u16::from_le_bytes([f[4], f[5]]), 0, "zero payload");
    assert_eq!(f.len(), 8, "6 header + 2 crc");
    let crc = u16::from_le_bytes([f[6], f[7]]);
    assert_eq!(crc, edt_source::crc16(&f[2..6]), "crc over TYPE..LEN");
    assert_eq!(
        edt_source::crc16(b"123456789"),
        0x6F91,
        "CRC-16/MCRF4XX check value matching pyro_crc"
    );
}

#[test]
fn edt_poll_without_backend_backs_off_instead_of_spinning() {
    // 断连后（backend=None）且示波目标仍在：early return 必须带退避，
    // 否则引擎主循环 next_scope 永远在过去，满速空转
    let (mut e, _, _) = engine(true);
    e.backend = None;
    e.scope_source_kind = 1;
    e.scope_targets = vec![ScopeTarget {
        addr: 0x20002000,
        size: 4,
    }];
    e.next_scope = Instant::now() - Duration::from_millis(10);
    e.sample_scope();
    assert!(e.rtt_scan_fail_streak >= 1);
    assert!(
        e.next_scope > Instant::now(),
        "no-backend poll must schedule a backoff instead of spinning"
    );
}

#[test]
fn rtt_foreign_wrap_to_zero_with_intact_down_session_is_followed() {
    // 下行 wr=28（宿主已发送过选择）→ attach 基线 28
    let (mut b, state) = control_fixture(28, 0);
    {
        let mut s = state.lock().unwrap();
        // 宿主游标在 1000（attach 前置）；外部消费者恰好消费到环尾归零；
        // 目标写到 24；下行 wr 未动（外部消费者只读上行）
        s.words.insert(0x20000028, 1000);
        s.words.insert(0x20000024, 0);
        let fresh = edt_frame(4, 1, b"fresh");
        put_bytes(&mut s, 0x20001000, &fresh);
        s.words.insert(0x20000024, fresh.len() as u32);
    }
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.scope.rd_off, 1000);
    assert_eq!(p.control_last_wr, Some(28));
    let (frames, lines) = p.poll(&mut b).unwrap();
    assert!(
        !p.restart,
        "wrap to 0 with intact down session must not be a restart"
    );
    assert_eq!(p.scope.rd_off, 13, "followed foreign cursor then drained");
    assert_eq!(
        lines,
        vec!["fresh"],
        "fresh frames after the wrap are delivered"
    );
    assert!(frames.is_empty());
}

#[test]
fn rtt_reboot_confirmed_by_down_session_evidence() {
    let (mut b, state) = control_fixture(28, 0);
    {
        let mut s = state.lock().unwrap();
        s.words.insert(0x20000028, 1000);
    }
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.control_last_wr, Some(28));
    {
        let mut s = state.lock().unwrap();
        // 目标重启：上行 RdOff/WrOff 与下行 WrOff 全部清零（宿主独占写者）
        s.words.insert(0x20000028, 0);
        s.words.insert(0x20000024, 0);
        s.words.insert(0x20000084, 0);
        s.reads.clear();
        s.writes.clear();
    }
    let error = p.poll(&mut b).unwrap_err();
    assert!(error.contains("重启"), "restart must be named: {error}");
    assert!(p.restart);
    let s = state.lock().unwrap();
    // 只读上行快照 + 下行证据各一次：环内陈旧数据未读、RdOff 未 ACK
    assert_eq!(s.reads, vec![(0x20000024, 8), (0x20000084, 8)]);
    assert!(s.writes.is_empty());
}

/// ch0 = 示波（未命名回退），ch1 = EDT_LOG，下行 idx1 = EDT_CTRL。
/// scope 环内容在 rd=0；日志游标 log_rd，环内容 log_bytes 写在 1000。
fn log_control_fixture(
    scope_bytes: &[u8],
    log_rd: u32,
    down_wr: u32,
) -> (RecordingBackend, Arc<Mutex<RecordedState>>) {
    let (b, state) = control_fixture(down_wr, 0);
    {
        let mut s = state.lock().unwrap();
        // ch1 = EDT_LOG：描述符 0x20000030（名称/缓冲/大小/wr/rd）
        let log_buf = 0x20006000u32;
        for (offset, value) in [
            (0, 0x08000140u32),
            (4, log_buf),
            (8, 1024),
            (12, log_rd),
            (16, log_rd),
        ] {
            s.words.insert(0x20000030 + offset, value);
        }
        put_bytes(&mut s, 0x08000140, b"EDT_LOG\0");
        put_bytes(&mut s, u64::from(log_buf) + u64::from(log_rd) % 1024, b"log\n");
        // 示波环：rd=0，wr=len
        s.words.insert(0x20000024, scope_bytes.len() as u32);
        s.words.insert(0x20000028, 0);
        put_bytes(&mut s, 0x20001000, scope_bytes);
    }
    (b, state)
}

#[test]
fn rtt_log_evidence_read_failure_keeps_acked_scope_frames() {
    let scope = {
        let mut f = edt_frame(2, 1, &[1, 0xe8, 3, 0, 0, 0, 0, 0]);
        f.extend(edt_frame(edt_source::TYPE_SCOPE_BATCH, 2, &rtt_f32_sample(1, &[1.0]).payload));
        f
    };
    let (mut b, state) = log_control_fixture(&scope, 1000, 28);
    let mut p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    assert_eq!(p.control_last_wr, Some(28));
    {
        let mut s = state.lock().unwrap();
        // 日志游标归零（重启表象），但下行会话证据读取损坏（短读）
        s.words.insert(0x2000003c, 0);
        s.words.insert(0x20000040, 0);
        s.short_read_at = Some(0x20000084);
    }
    let (frames, _) = p.poll(&mut b).unwrap();
    assert_eq!(
        frames.iter().map(|f| f.kind).collect::<Vec<_>>(),
        vec![2, 7],
        "ACKed scope frames must survive a log-evidence read failure"
    );
    assert!(p.log_error.take().unwrap().contains("short read"));
    assert!(!p.restart, "evidence failure is not a restart verdict");
}

#[test]
fn rtt_log_confirmed_restart_delivers_scope_frames_then_rebuilds() {
    let (mut b, state) = log_control_fixture(&[], 1000, 28);
    let p = edt_source::RttPoller::attach(&mut b, 0x20000000).unwrap();
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(b));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.rtt_poller = Some(p);
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x20005000,
        size: 4,
    }]));
    let gen = e.rtt_request_generation;
    let frames = [
        rtt_batch_config(gen, 1000, &[(0x20005000, 4)]),
        rtt_batch_sample(gen, 1, &1f32.to_le_bytes()),
    ];
    let mut scope = Vec::new();
    for f in &frames {
        scope.extend(edt_frame(f.kind, f.seq, &f.payload));
    }
    {
        let mut s = state.lock().unwrap();
        // 示波环在快照时游标一致（rd=0），数据可确认交付
        s.words.insert(0x20000024, scope.len() as u32);
        s.words.insert(0x20000028, 0);
        put_bytes(&mut s, 0x20001000, &scope);
        // 重启发生在本轮示波快照之后、日志快照之前：日志游标与下行
        // WrOff 同时清零
        s.words.insert(0x2000003c, 0);
        s.words.insert(0x20000040, 0);
        s.words.insert(0x20000084, 0);
    }
    e.next_scope = Instant::now();
    e.sample_scope();
    // 本轮 CONFIG+样本已确认并交付，poller 随后重建、索引基准作废
    assert!(e.rtt_poller.is_none());
    assert_eq!(e.scope_buffer.len(), 1);
    assert_eq!(e.scope_buffer[0].values["0x20005000"], 1f32.to_le_bytes());
    assert!(events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("日志通道会话证据"))));
}

#[test]
fn rtt_control_block_above_32kb_located_via_hint_and_extended_scan() {
    let cb_dtcm = 0x2000_e11c_u64;
    let state_dtcm = Arc::new(Mutex::new(RecordedState::default()));
    {
        let mut s = state_dtcm.lock().unwrap();
        put_bytes(&mut s, cb_dtcm, b"SEGGER RTT\0\0\0\0\0\0");
        s.words.insert(cb_dtcm + 16, 2); // MaxNumUpBuffers
        s.words.insert(cb_dtcm + 20, 1); // MaxNumDownBuffers
        // up[1] "EDT_SCOPE"
        put_bytes(&mut s, 0x2000_f000, b"EDT_SCOPE\0");
        s.words.insert(cb_dtcm + 48, 0x2000_f000);
        s.words.insert(cb_dtcm + 52, 0x2001_0000);
        s.words.insert(cb_dtcm + 56, 2048);
    }
    let mut b_dtcm = RecordingBackend {
        shared: false,
        state: state_dtcm.clone(),
    };
    // With ELF hint: single 16-byte probe directly hits 0x2000_e11c without scanning 32KB+.
    assert_eq!(
        edt_source::find_control_block_with_hint(&mut b_dtcm, Some(cb_dtcm as u32)),
        Some(cb_dtcm)
    );
    assert_eq!(state_dtcm.lock().unwrap().reads, vec![(cb_dtcm, 16)]);

    // Without ELF hint: fallback scan reaches >32KB DTCMRAM up to 128KB.
    state_dtcm.lock().unwrap().reads.clear();
    assert_eq!(
        edt_source::find_control_block_with_hint(&mut b_dtcm, None),
        Some(cb_dtcm)
    );

    // RAM_D1 (0x2400_1000) works identically when ELF hint provides _SEGGER_RTT.
    let cb_d1 = 0x2400_1000_u64;
    let state_d1 = Arc::new(Mutex::new(RecordedState::default()));
    put_bytes(&mut state_d1.lock().unwrap(), cb_d1, b"SEGGER RTT\0\0\0\0\0\0");
    let mut b_d1 = RecordingBackend {
        shared: false,
        state: state_d1.clone(),
    };
    assert_eq!(
        edt_source::find_control_block_with_hint(&mut b_d1, Some(cb_d1 as u32)),
        Some(cb_d1)
    );

    // Engine::SetEdtRttCbAddr attaches directly to 0x2000_e11c and clears backoff streak.
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(RecordingBackend {
        shared: false,
        state: state_dtcm.clone(),
    }));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x2000_a8e8,
        size: 4,
    }]));
    e.rtt_scan_fail_streak = 5;
    e.handle_command(Command::SetEdtRttCbAddr(Some(cb_dtcm as u32)));
    assert_eq!(e.rtt_scan_fail_streak, 0);
    e.sample_scope();
    let attached = e.rtt_poller.as_ref().expect("should attach via ELF hint");
    assert_eq!(attached.cb_addr, cb_dtcm);
    assert_eq!(attached.scope.name, "EDT_SCOPE");
    assert!(events
        .try_iter()
        .any(|v| matches!(v, Event::Log { message } if message.contains("0x2000e11c"))));
}

#[test]
fn rtt_rebinds_when_new_firmware_hint_becomes_valid() {
    let (mut e, _, _) = engine(true);
    let old = 0x2000_0000_u64;
    let new = 0x2400_1000_u64;
    let state = Arc::new(Mutex::new(RecordedState::default()));
    let write_cb = |cb: u64| {
        let mut s = state.lock().unwrap();
        put_bytes(&mut s, cb, b"SEGGER RTT\0\0\0\0\0\0");
        s.words.insert(cb + 16, 2);
        s.words.insert(cb + 20, 1);
        put_bytes(&mut s, cb + 0x100, b"EDT_SCOPE\0");
        s.words.insert(cb + 48, (cb + 0x100) as u32);
        s.words.insert(cb + 52, (cb + 0x200) as u32);
        s.words.insert(cb + 56, 256);
    };
    write_cb(old);
    e.backend = Some(Box::new(RecordingBackend {
        shared: false,
        state: state.clone(),
    }));
    e.handle_command(Command::SetScopeSource {
        kind: 1,
        port: String::new(),
        baud: 0,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x2000_5000,
        size: 4,
    }]));
    e.handle_command(Command::SetEdtRttCbAddr(Some(old as u32)));
    e.sample_scope();
    assert_eq!(e.rtt_poller.as_ref().unwrap().cb_addr, old);
    let previous_generation = e.rtt_request_generation;

    e.handle_command(Command::SetEdtRttCbAddr(Some(new as u32)));
    e.sample_scope();
    assert_eq!(e.rtt_poller.as_ref().unwrap().cb_addr, old);

    // The new target initializes RTT after the host receives the ELF.
    write_cb(new);
    e.rtt_hint_retry_at = Instant::now();
    e.sample_scope();
    assert_eq!(e.rtt_poller.as_ref().unwrap().cb_addr, new);
    assert_ne!(e.rtt_request_generation, previous_generation);
    assert!(e.rtt_config.is_none());
}


#[test]
fn scope_binding_generation_drops_buffered_samples_even_when_addresses_are_reused() {
    let (mut e, _, events) = engine(true);
    let targets = vec![ScopeTarget {
        addr: 0x2000_1000,
        size: 4,
    }];
    e.handle_command(Command::UpdateScopeBindings {
        targets: targets.clone(),
        generation: Some(4),
    });
    e.scope_buffer.push(ScopeSample {
        t: 1.0,
        values: Default::default(),
    });
    e.scope_seq = 1;

    e.handle_command(Command::UpdateScopeBindings {
        targets,
        generation: Some(5),
    });
    assert!(e.scope_buffer.is_empty());
    e.scope_buffer.push(ScopeSample {
        t: 2.0,
        values: Default::default(),
    });
    e.scope_seq = 2;
    e.flush_scope();
    let data = events
        .try_iter()
        .find(|event| matches!(event, Event::ScopeData { .. }))
        .unwrap();
    let encoded = serde_json::to_value(data).unwrap();
    assert_eq!(encoded["scopeGeneration"], 5);
    assert_eq!(encoded["samples"][0]["t"], 2.0);
}

struct StreamingMockBackend {
    active: bool,
    last_plan: Arc<Mutex<Option<debug_core::ScopeStreamPlan>>>,
    next_pump: Arc<Mutex<debug_core::ScopeStreamPump>>,
    stops: Arc<Mutex<usize>>,
}

impl DebugBackend for StreamingMockBackend {
    fn connect(&mut self) -> Result<(), BackendError> { Ok(()) }
    fn disconnect(&mut self) {}
    fn is_connected(&self) -> bool { true }
    fn read_bytes(&mut self, _addr: u64, len: usize) -> Result<Vec<u8>, BackendError> { Ok(vec![0; len]) }
    fn write_bytes(&mut self, _addr: u64, _data: &[u8]) -> Result<(), BackendError> { Ok(()) }
    fn halt(&mut self) -> Result<(), BackendError> { Ok(()) }
    fn resume(&mut self) -> Result<(), BackendError> { Ok(()) }
    fn step(&mut self) -> Result<(), BackendError> { Ok(()) }
    fn reset(&mut self) -> Result<(), BackendError> { Ok(()) }
    fn reset_and_halt(&mut self) -> Result<(), BackendError> { Ok(()) }
    fn is_halted(&mut self) -> Result<bool, BackendError> { Ok(false) }
    fn set_breakpoint(&mut self, _addr: u64) -> Result<(), BackendError> { Ok(()) }
    fn clear_breakpoint(&mut self, _addr: u64) -> Result<(), BackendError> { Ok(()) }
    fn read_core_register(&mut self, _name: &str) -> Result<u64, BackendError> { Ok(0) }
    fn uses_sampling_pipeline(&self) -> bool { true }
    fn scope_stream_start(&mut self, plan: &debug_core::ScopeStreamPlan) -> Result<(), BackendError> {
        *self.last_plan.lock().unwrap() = Some(plan.clone());
        self.active = true;
        Ok(())
    }
    fn scope_stream_pump(&mut self, _max_wait: Duration) -> Result<debug_core::ScopeStreamPump, BackendError> {
        Ok(std::mem::take(&mut *self.next_pump.lock().unwrap()))
    }
    fn scope_stream_stop(&mut self) {
        self.active = false;
        *self.stops.lock().unwrap() += 1;
    }
    fn scope_stream_active(&self) -> bool { self.active }
}

#[test]
fn stream_degraded_multi_block_frame_does_not_panic_and_aligns_subword_watch() {
    let last_plan = Arc::new(Mutex::new(None));
    let next_pump = Arc::new(Mutex::new(debug_core::ScopeStreamPump {
        // 空字节降级帧 + 2 个分离的示波块：旧实现 off=4 > data.len()=0 会 panic
        frames: vec![(Duration::from_millis(1), Vec::new())],
        // 监视块覆盖 0x2000_0200..0x2000_0204，其中 u8 目标在 0x2000_0201，u16 目标在 0x2000_0202
        watch: vec![(Duration::from_millis(1), vec![0x11, 0x22, 0x33, 0x44])],
        submitted: 1,
        degraded: 1,
        ..Default::default()
    }));
    let stops = Arc::new(Mutex::new(0));
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(StreamingMockBackend {
        active: false,
        last_plan: last_plan.clone(),
        next_pump: next_pump.clone(),
        stops: stops.clone(),
    }));
    e.handle_command(Command::UpdateScopeTargets(vec![
        ScopeTarget { addr: 0x2000_0000, size: 4 },
        ScopeTarget { addr: 0x2000_8000, size: 4 },
    ]));
    e.handle_command(Command::UpdateWatchTargets(vec![
        MemTarget { id: "b".into(), addr: 0x2000_0201, size: 1, auto_refresh: true },
        MemTarget { id: "h".into(), addr: 0x2000_0202, size: 2, auto_refresh: true },
    ]));
    e.scope_discard_until = None;
    e.sample_scope();

    let plan = last_plan.lock().unwrap().clone().expect("stream started");
    assert_eq!(plan.watch_blocks, vec![(0x2000_0200, 4)]);
    assert_eq!(e.scope_buffer.len(), 1);
    assert!(e.scope_buffer[0].values["0x20000000"].is_empty());
    assert!(e.scope_buffer[0].values["0x20008000"].is_empty());

    let watch_ev = events
        .try_iter()
        .find_map(|ev| match ev {
            Event::WatchData { values, .. } => Some(values),
            _ => None,
        })
        .expect("watch data emitted from merged stream watch block");
    assert_eq!(watch_ev["b"], vec![0x22]);
    assert_eq!(watch_ev["h"], vec![0x33, 0x44]);

    // H7：清空示波目标必须停止流式采样并复位 watch_interleave_active
    e.watch_interleave_active = true;
    e.handle_command(Command::UpdateScopeTargets(Vec::new()));
    assert!(!e.watch_interleave_active);
    assert!(!e.stream_started);
    assert!(*stops.lock().unwrap() >= 2);
}

#[test]
fn uart_target_change_with_inflight_old_frame_does_not_panic() {
    let (mut e, _, _) = engine(true);
    e.backend = None;
    e.handle_command(Command::SetScopeSource {
        kind: 2,
        port: "COM9".into(),
        baud: 921600,
    });
    e.handle_command(Command::UpdateScopeTargets(vec![ScopeTarget {
        addr: 0x2000_5000,
        size: 4,
    }]));
    let old_gen = e.rtt_request_generation;
    e.ingest_scope_edt(vec![raw_config(old_gen, 1000, &[(0x2000_5000, 4)])]);
    assert_eq!(e.rtt_target_channels, vec![Some(0)]);

    // 用户新增第二个目标（触发 generation 递增）并准备下发选择；此时旧 gen 的 4 字节在途帧到达
    e.handle_command(Command::UpdateScopeTargets(vec![
        ScopeTarget { addr: 0x2000_5000, size: 4 },
        ScopeTarget { addr: 0x2000_5004, size: 4 },
    ]));
    let _ = e.edt_uart_requested_targets();
    e.ingest_scope_edt(vec![raw_sample(old_gen, 1, &42u32.to_le_bytes())]);
    assert!(e.scope_buffer.is_empty(), "stale generation UART frame must be dropped");
    assert_eq!(e.edt_drop_gen, 1);
}

#[test]
fn disconnect_marks_user_disconnected_for_uart_session() {
    let (mut e, _, _) = engine(true);
    e.handle_command(Command::SetScopeSource {
        kind: 2,
        port: "COM9".into(),
        baud: 921600,
    });
    assert!(!e.user_disconnected);
    e.handle_command(Command::Disconnect);
    assert!(e.user_disconnected);
    assert!(e.uart_source.is_none());
    assert!(e.params.is_none());
}

#[test]
fn rtt_lost_reply_on_pipelined_wrap_ack_recovers_without_false_restart() {
    // 1. Inconclusive down-session evidence (no EDT_CTRL or control_last_wr == Some(0))
    //    must not misclassify our own lost-reply wrap ACK (next_rd == 0) as a target reset.
    let bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 7, &[0; 12]);
    let rd = 1024 - bytes.len() as u32;
    let (mut backend, state) = rtt_fixture(rd, &bytes);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    assert!(poller.control.is_none());
    {
        let mut s = state.lock().unwrap();
        s.rtt_ack_pipeline = true;
        s.lose_rtt_ack_reply = Some(true); // Target writes RdOff=0, reply is lost.
    }
    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    assert!(poller.scope.read_error.is_some());

    let (frames, _) = poller.poll(&mut backend).unwrap();
    assert!(!poller.restart);
    assert_eq!(poller.scope.rd_off, 0);
    assert_eq!(frames.len(), 1);
    assert_eq!(frames[0].seq, 7);

    // 2. Genuine reset during lost-reply wrap ACK (EDT_CTRL WrOff cleared from 28 to 0)
    //    must still be detected via SessionEvidence::Reset.
    let (mut backend2, state2) = rtt_fixture(rd, &bytes);
    {
        let mut s = state2.lock().unwrap();
        let ctrl_desc = 0x20000000 + 24 + 3 * 24; // first down descriptor (max_up=3)
        put_bytes(&mut s, 0x20000200, b"EDT_CTRL\0");
        s.words.insert(ctrl_desc, 0x20000200);
        s.words.insert(ctrl_desc + 4, 0x20002000);
        s.words.insert(ctrl_desc + 8, 256);
        s.words.insert(ctrl_desc + 12, 28); // WrOff = 28 (active session)
        s.words.insert(ctrl_desc + 16, 28);
    }
    let mut poller2 = edt_source::RttPoller::attach(&mut backend2, 0x20000000).unwrap();
    assert_eq!(poller2.control_last_wr, Some(28));
    {
        let mut s = state2.lock().unwrap();
        s.rtt_ack_pipeline = true;
        s.lose_rtt_ack_reply = Some(true);
    }
    assert!(poller2.poll(&mut backend2).unwrap().0.is_empty());
    assert!(poller2.poll(&mut backend2).unwrap().0.is_empty());
    // Target resets: EDT_CTRL WrOff drops to 0.
    state2.lock().unwrap().words.insert(0x20000000 + 24 + 3 * 24 + 12, 0);
    let err = poller2.poll(&mut backend2).unwrap_err();
    assert!(poller2.restart);
    assert!(err.contains("重启"));
}

#[test]
fn rtt_not_connected_error_does_not_burn_pending_ack_attempt() {
    let bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 3, &[0; 12]);
    let next_rd = bytes.len() as u32;
    let (mut backend, state) = rtt_fixture(0, &bytes);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    state.lock().unwrap().rtt_ack_pipeline = true;

    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    // Socket dropped locally before Poll 2: read_rtt_snapshot must not consume attempted=true.
    state.lock().unwrap().disconnected = true;
    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    assert!(poller.scope.read_error.is_some());

    // After socket reopen, the very next poll sends ack=Some(next_rd) immediately.
    state.lock().unwrap().disconnected = false;
    let (frames, _) = poller.poll(&mut backend).unwrap();
    assert_eq!(frames.len(), 1);
    assert_eq!(frames[0].seq, 3);
    assert_eq!(poller.scope.rd_off, next_rd);
    assert_eq!(state.lock().unwrap().rtt_ack_requests, [None, Some(next_rd)]);
}

#[test]
fn rtt_poll_error_with_dropped_shared_socket_reopens_without_destroying_poller() {
    let bytes = edt_frame(edt_source::TYPE_SCOPE_BATCH, 9, &[0; 12]);
    let (mut backend, state) = rtt_fixture(64, &bytes);
    let ctrl_desc = 0x20000000 + 24 + 3 * 24;
    {
        let mut s = state.lock().unwrap();
        put_bytes(&mut s, 0x20000200, b"EDT_CTRL\0");
        s.words.insert(ctrl_desc, 0x20000200);
        s.words.insert(ctrl_desc + 4, 0x20002000);
        s.words.insert(ctrl_desc + 8, 256);
        s.words.insert(ctrl_desc + 12, 28);
        s.words.insert(ctrl_desc + 16, 28);
    }
    let poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    {
        let mut s = state.lock().unwrap();
        // Force scope RdOff=0 so poll() queries down_session_evidence(), and drop
        // the Tcl socket on that exact control-offset read so poll() returns Err.
        s.words.insert(0x20000028, 0);
        s.drop_connection_at = Some(ctrl_desc + 12);
        s.can_reopen_rtt = true;
    }
    backend.shared = true;
    let (mut e, _, events) = engine(true);
    e.backend = Some(Box::new(backend));
    e.scope_source_kind = 1;
    e.scope_targets = vec![ScopeTarget { addr: 0x2000_0000, size: 4 }];
    e.rtt_poller = Some(poller);

    e.sample_scope_edt_inner();
    assert!(e.rtt_poller.is_some(), "shared Tcl reopen must keep rtt_poller intact");
    assert_eq!(state.lock().unwrap().reopens, 1);
    assert_eq!(state.lock().unwrap().disconnects, 0);
    assert!(!events.try_iter().any(|ev| matches!(ev, Event::Disconnected { .. })));
}

#[test]
fn rtt_empty_poll_keeps_two_ms_sleep_even_after_slow_round_trip() {
    let (mut backend, state) = rtt_fixture(0, &[]);
    let poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    backend.shared = true;
    state.lock().unwrap().read_delay = Some(Duration::from_millis(4));

    let (mut e, _, _) = engine(true);
    e.backend = Some(Box::new(backend));
    e.scope_source_kind = 1;
    e.scope_targets = vec![ScopeTarget { addr: 0x2000_0000, size: 4 }];
    e.rtt_poller = Some(poller);

    e.sample_scope_edt_inner();
    let now = Instant::now();
    assert!(
        e.next_scope > now + Duration::from_millis(1),
        "empty RTT poll after >2ms round trip must still sleep ~2ms instead of spinning"
    );
}

#[test]
fn rtt_foreign_consumer_advancing_past_pending_ack_preserves_already_read_frame() {
    let frame1 = edt_frame(edt_source::TYPE_SCOPE_BATCH, 1, &[0; 12]);
    let frame2 = edt_frame(edt_source::TYPE_SCOPE_BATCH, 2, &[0; 12]);
    assert_eq!(frame1.len(), 20);
    let (mut backend, state) = rtt_fixture(0, &frame1);
    let mut poller = edt_source::RttPoller::attach(&mut backend, 0x20000000).unwrap();
    state.lock().unwrap().rtt_ack_pipeline = true;

    // Poll 1 reads frame1 [0..20) and defers ACK to next_rd=20.
    assert!(poller.poll(&mut backend).unwrap().0.is_empty());
    // Target appends frame2 [20..40), while a foreign consumer advances RdOff to 24 (past 20).
    {
        let mut s = state.lock().unwrap();
        put_bytes(&mut s, 0x20001000 + 20, &frame2);
        s.words.insert(0x20000024, 40);
        s.words.insert(0x20000028, 24);
    }
    let (frames, _) = poller.poll(&mut backend).unwrap();
    assert_eq!(frames.len(), 1, "already-read frame1 in pending_ack must be preserved");
    assert_eq!(frames[0].seq, 1);
}
