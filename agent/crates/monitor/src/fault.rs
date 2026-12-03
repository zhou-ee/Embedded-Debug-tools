use debug_core::DebugBackend;
use serde::Serialize;

const CPUID: u64 = 0xE000_ED00;
const CFSR: u64 = 0xE000_ED28;
const HFSR: u64 = 0xE000_ED2C;
const MMFAR: u64 = 0xE000_ED34;
const BFAR: u64 = 0xE000_ED38;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FaultSnapshot {
    pub cpuid: u32,
    pub cfsr: Option<u32>,
    pub hfsr: Option<u32>,
    pub mmfar: Option<u32>,
    pub bfar: Option<u32>,
    pub exception: Option<u32>,
    pub handler_pc: Option<u32>,
    pub exc_return: Option<u32>,
    pub frame: Option<ExceptionFrame>,
    pub reasons: Vec<&'static str>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ExceptionFrame {
    pub stack_pointer: u32,
    pub stack: &'static str,
    pub r0: u32,
    pub r1: u32,
    pub r2: u32,
    pub r3: u32,
    pub r12: u32,
    pub lr: u32,
    pub pc: u32,
    pub xpsr: u32,
}

/// Read-only. The debugger may own the target and expects the sticky flags to remain intact.
pub(crate) fn capture(backend: &mut dyn DebugBackend) -> Result<Option<FaultSnapshot>, String> {
    if !backend.is_halted().map_err(|e| e.to_string())? {
        return Err("Target is not halted".into());
    }
    let cpuid = backend.read_u32(CPUID).map_err(|e| e.to_string())?;
    let part = (cpuid >> 4) & 0xfff;
    let legacy_frame = matches!(part, 0xc20 | 0xc21 | 0xc23 | 0xc24 | 0xc27 | 0xc60);
    let has_status = matches!(
        part,
        0xc23 | 0xc24 | 0xc27 | 0xd21 | 0xd22 | 0xd23 | 0xd24 | 0xd31
    );
    if cpuid >> 24 != 0x41 || !(legacy_frame || has_status || part == 0xd20) {
        return Ok(None);
    }
    let cfsr = has_status.then(|| backend.read_u32(CFSR).ok()).flatten();
    let hfsr = has_status.then(|| backend.read_u32(HFSR).ok()).flatten();
    let register = |backend: &mut dyn DebugBackend, name| {
        backend
            .read_core_register(name)
            .ok()
            .and_then(|n| u32::try_from(n).ok())
    };
    let exception = register(backend, "xpsr")
        .map(|x| x & 0x1ff)
        .filter(|n| (3..=7).contains(n));
    if exception.is_none() && cfsr.unwrap_or_default() == 0 && hfsr.unwrap_or_default() == 0 {
        return Ok(None);
    }
    let status = cfsr.unwrap_or_default();
    let mmfar = (status & (1 << 7) != 0)
        .then(|| backend.read_u32(MMFAR).ok())
        .flatten();
    let bfar = (status & (1 << 15) != 0)
        .then(|| backend.read_u32(BFAR).ok())
        .flatten();
    let handler_pc = register(backend, "pc");
    let exc_return = exception
        .and_then(|_| register(backend, "lr"))
        .filter(|lr| lr & 0xff00_0000 == 0xff00_0000);
    let frame = exc_return
        .filter(|_| legacy_frame && status & 0x3838 == 0)
        .and_then(|lr| {
            let stack = exception_stack(lr)?;
            let sp = register(backend, stack)?;
            // A damaged SP can point at MMIO. Limit speculative reads to the architectural SRAM window.
            if !(0x2000_0000..=0x3fff_ffe0).contains(&sp) || sp & 3 != 0 {
                return None;
            }
            let bytes = backend.read_bytes(u64::from(sp), 32).ok()?;
            // INVSTATE (CFSR bit 17) 故障栈帧的 EPSR.T 位天然为 0，必须放行避免丢弃真实故障现场
            let allow_invalid_t = status & (1 << 17) != 0;
            decode_frame(&bytes, sp, stack, lr, allow_invalid_t)
        });
    if !backend.is_halted().map_err(|e| e.to_string())? {
        return Err("Target resumed during fault capture".into());
    }
    Ok(Some(FaultSnapshot {
        cpuid,
        cfsr,
        hfsr,
        mmfar,
        bfar,
        exception,
        handler_pc,
        exc_return,
        frame,
        reasons: reasons(status, hfsr.unwrap_or_default()),
    }))
}

fn exception_stack(lr: u32) -> Option<&'static str> {
    match lr {
        0xffff_fff1 | 0xffff_fff9 | 0xffff_ffe1 | 0xffff_ffe9 => Some("msp"),
        0xffff_fffd | 0xffff_ffed => Some("psp"),
        _ => None,
    }
}

fn decode_frame(
    bytes: &[u8],
    stack_pointer: u32,
    stack: &'static str,
    exc_return: u32,
    allow_invalid_t: bool,
) -> Option<ExceptionFrame> {
    let word = |i: usize| {
        Some(u32::from_le_bytes(
            bytes.get(i * 4..i * 4 + 4)?.try_into().ok()?,
        ))
    };
    let xpsr = word(7)?;
    let pc = word(6)?;
    let returns_to_thread = exc_return & 8 != 0;
    if (!allow_invalid_t && xpsr & (1 << 24) == 0)
        || (xpsr & 0x1ff == 0) != returns_to_thread
        || pc & 1 != 0
    {
        return None;
    }
    Some(ExceptionFrame {
        stack_pointer,
        stack,
        r0: word(0)?,
        r1: word(1)?,
        r2: word(2)?,
        r3: word(3)?,
        r12: word(4)?,
        lr: word(5)?,
        pc,
        xpsr,
    })
}

fn reasons(cfsr: u32, hfsr: u32) -> Vec<&'static str> {
    let flags = [
        (0, "IACCVIOL"),
        (1, "DACCVIOL"),
        (3, "MUNSTKERR"),
        (4, "MSTKERR"),
        (5, "MLSPERR"),
        (8, "IBUSERR"),
        (9, "PRECISERR"),
        (10, "IMPRECISERR"),
        (11, "UNSTKERR"),
        (12, "STKERR"),
        (13, "LSPERR"),
        (16, "UNDEFINSTR"),
        (17, "INVSTATE"),
        (18, "INVPC"),
        (19, "NOCP"),
        (20, "STKOF"),
        (24, "UNALIGNED"),
        (25, "DIVBYZERO"),
    ];
    flags
        .into_iter()
        .filter_map(|(bit, name)| (cfsr & (1 << bit) != 0).then_some(name))
        .chain(
            [(1, "VECTTBL"), (30, "FORCED"), (31, "DEBUGEVT")]
                .into_iter()
                .filter_map(|(bit, name)| (hfsr & (1 << bit) != 0).then_some(name)),
        )
        .collect()
}
