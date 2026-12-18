// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-allocation byte-slice parsers for Linux cgroup v2 memory files
//! (`memory.stat`, `memory.events`, `memory.events.local`, `memory.current`,
//! `memory.swap.current`, `memory.high`, `memory.max`, `memory.swap.max`,
//! and `pid_<N>` cgroup directory names) used by `MemoryLimiter` JNI.

use core::slice;

/// Special sentinel matching `LIMIT_IS_DISABLED` in `com_android_server_am_MemoryLimiter.cpp`.
pub const LIMIT_IS_DISABLED: i64 = -1;

/// Parsed counters from cgroup v2 `memory.events` or `memory.events.local`.
#[repr(C)]
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraMemoryEvents {
    pub low: i64,
    pub high: i64,
    pub max: i64,
    pub oom: i64,
    pub oom_kill: i64,
    pub oom_group_kill: i64,
}

/// Parsed counters from cgroup v2 `memory.stat`.
#[repr(C)]
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraMemoryStat {
    pub anon: i64,
    pub shmem: i64,
    pub file: i64,
    pub kernel: i64,
    pub slab: i64,
    pub inactive_anon: i64,
    pub active_anon: i64,
    pub inactive_file: i64,
    pub active_file: i64,
}

#[inline]
const fn is_ascii_ws(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | b'\r' | 0x0b | 0x0c)
}

#[inline]
fn trim_ascii(mut bytes: &[u8]) -> &[u8] {
    while let Some((&first, rest)) = bytes.split_first() {
        if is_ascii_ws(first) {
            bytes = rest;
        } else {
            break;
        }
    }
    while let Some((&last, rest)) = bytes.split_last() {
        if is_ascii_ws(last) {
            bytes = rest;
        } else {
            break;
        }
    }
    bytes
}

/// Pull the next ASCII-whitespace-delimited token from `cursor`, advancing `cursor`.
#[inline]
fn next_token<'a>(cursor: &mut &'a [u8]) -> Option<&'a [u8]> {
    let bytes = *cursor;
    let mut start = 0;
    while start < bytes.len() && is_ascii_ws(bytes[start]) {
        start += 1;
    }
    if start == bytes.len() {
        *cursor = &bytes[bytes.len()..];
        return None;
    }
    let mut end = start;
    while end < bytes.len() && !is_ascii_ws(bytes[end]) {
        end += 1;
    }
    *cursor = &bytes[end..];
    Some(&bytes[start..end])
}

/// Overflow-checked zero-alloc base-10 `i64` parser.
#[inline]
pub fn parse_i64(bytes: &[u8]) -> Option<i64> {
    if bytes.is_empty() {
        return None;
    }
    let (neg, digits) = match bytes[0] {
        b'-' => (true, &bytes[1..]),
        b'+' => (false, &bytes[1..]),
        _ => (false, bytes),
    };
    if digits.is_empty() {
        return None;
    }
    let mut acc: i64 = 0;
    if neg {
        for &b in digits {
            if !b.is_ascii_digit() {
                return None;
            }
            let d = (b - b'0') as i64;
            acc = acc.checked_mul(10)?.checked_sub(d)?;
        }
    } else {
        for &b in digits {
            if !b.is_ascii_digit() {
                return None;
            }
            let d = (b - b'0') as i64;
            acc = acc.checked_mul(10)?.checked_add(d)?;
        }
    }
    Some(acc)
}

/// Overflow-checked zero-alloc base-10 `i32` parser.
#[inline]
pub fn parse_i32(bytes: &[u8]) -> Option<i32> {
    let v = parse_i64(bytes)?;
    i32::try_from(v).ok()
}

/// Parse cgroup v2 `memory.events` / `memory.events.local`.
///
/// Requires all 6 kernel keys (`low`, `high`, `max`, `oom`, `oom_kill`,
/// `oom_group_kill`) to be present with valid `i64` values. Additional kernel
/// keys (such as `sock_throttled`) are ignored.
pub fn parse_memory_events(data: &[u8]) -> Option<YasvaraMemoryEvents> {
    const MASK_LOW: u8 = 1 << 0;
    const MASK_HIGH: u8 = 1 << 1;
    const MASK_MAX: u8 = 1 << 2;
    const MASK_OOM: u8 = 1 << 3;
    const MASK_OOM_KILL: u8 = 1 << 4;
    const MASK_OOM_GROUP_KILL: u8 = 1 << 5;
    const ALL_REQUIRED: u8 =
        MASK_LOW | MASK_HIGH | MASK_MAX | MASK_OOM | MASK_OOM_KILL | MASK_OOM_GROUP_KILL;

    let mut out = YasvaraMemoryEvents::default();
    let mut seen: u8 = 0;
    let mut cursor = data;

    while let Some(key) = next_token(&mut cursor) {
        let val_tok = next_token(&mut cursor)?;
        match key {
            b"low" => {
                out.low = parse_i64(val_tok)?;
                seen |= MASK_LOW;
            }
            b"high" => {
                out.high = parse_i64(val_tok)?;
                seen |= MASK_HIGH;
            }
            b"max" => {
                out.max = parse_i64(val_tok)?;
                seen |= MASK_MAX;
            }
            b"oom" => {
                out.oom = parse_i64(val_tok)?;
                seen |= MASK_OOM;
            }
            b"oom_kill" => {
                out.oom_kill = parse_i64(val_tok)?;
                seen |= MASK_OOM_KILL;
            }
            b"oom_group_kill" => {
                out.oom_group_kill = parse_i64(val_tok)?;
                seen |= MASK_OOM_GROUP_KILL;
            }
            _ => {}
        }
    }

    if seen == ALL_REQUIRED {
        Some(out)
    } else {
        None
    }
}

/// Parse cgroup v2 `memory.stat` in a single zero-allocation pass.
///
/// Requires `anon` and `shmem` to be present with valid `i64` values, matching
/// `MemoryStat::scan` semantics. Also populates `file`, `kernel`, `slab`,
/// `inactive_anon`, `active_anon`, `inactive_file`, and `active_file` when
/// present.
pub fn parse_memory_stat(data: &[u8]) -> Option<YasvaraMemoryStat> {
    let mut out = YasvaraMemoryStat::default();
    let mut seen_anon = false;
    let mut seen_shmem = false;

    for raw_line in data.split(|&b| b == b'\n') {
        let mut cursor = trim_ascii(raw_line);
        if cursor.is_empty() {
            continue;
        }
        let Some(key) = next_token(&mut cursor) else {
            continue;
        };
        let Some(val_tok) = next_token(&mut cursor) else {
            continue;
        };
        match key {
            b"anon" => {
                out.anon = parse_i64(val_tok)?;
                seen_anon = true;
            }
            b"shmem" => {
                out.shmem = parse_i64(val_tok)?;
                seen_shmem = true;
            }
            b"file" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.file = v;
                }
            }
            b"kernel" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.kernel = v;
                }
            }
            b"slab" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.slab = v;
                }
            }
            b"inactive_anon" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.inactive_anon = v;
                }
            }
            b"active_anon" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.active_anon = v;
                }
            }
            b"inactive_file" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.inactive_file = v;
                }
            }
            b"active_file" => {
                if let Some(v) = parse_i64(val_tok) {
                    out.active_file = v;
                }
            }
            _ => {}
        }
    }

    if seen_anon && seen_shmem {
        Some(out)
    } else {
        None
    }
}

/// Parse a single-value cgroup v2 file (`memory.current`, `memory.swap.current`,
/// `memory.high`, `memory.max`, `memory.swap.max`).
///
/// Returns `Some((LIMIT_IS_DISABLED, true))` for `"max"`, `Some((val, false))`
/// for a valid base-10 `i64`, or `None` on empty/malformed/overflowing input.
pub fn parse_cgroup_limit(data: &[u8]) -> Option<(i64, bool)> {
    let trimmed = trim_ascii(data);
    if trimmed.is_empty() {
        return None;
    }
    if trimmed == b"max" {
        return Some((LIMIT_IS_DISABLED, true));
    }
    parse_i64(trimmed).map(|v| (v, false))
}

/// Parse a cgroup v2 per-process directory name `pid_<pid>`.
pub fn parse_pid_dirname(data: &[u8]) -> Option<i32> {
    let rest = data.strip_prefix(b"pid_")?;
    parse_i32(rest)
}

#[inline]
unsafe fn slice_from_raw<'a>(data: *const u8, len: usize) -> Option<&'a [u8]> {
    if len == 0 {
        return Some(&[]);
    }
    if data.is_null() {
        return None;
    }
    // SAFETY: Caller guarantees `data` is valid for `len` bytes when `len > 0`.
    Some(unsafe { slice::from_raw_parts(data, len) })
}

/// C FFI entry point for `memory.events` / `memory.events.local` parsing.
#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_memory_events(
    data: *const u8,
    len: usize,
    out: *mut YasvaraMemoryEvents,
) -> bool {
    if out.is_null() {
        return false;
    }
    let Some(bytes) = (unsafe { slice_from_raw(data, len) }) else {
        return false;
    };
    match parse_memory_events(bytes) {
        Some(parsed) => {
            // SAFETY: `out` is non-null and properly aligned per C ABI contract.
            unsafe { *out = parsed };
            true
        }
        None => false,
    }
}

/// C FFI entry point for `memory.stat` parsing.
#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_memory_stat(
    data: *const u8,
    len: usize,
    out: *mut YasvaraMemoryStat,
) -> bool {
    if out.is_null() {
        return false;
    }
    let Some(bytes) = (unsafe { slice_from_raw(data, len) }) else {
        return false;
    };
    match parse_memory_stat(bytes) {
        Some(parsed) => {
            // SAFETY: `out` is non-null and properly aligned per C ABI contract.
            unsafe { *out = parsed };
            true
        }
        None => false,
    }
}

/// C FFI entry point for single-integer or `"max"` cgroup v2 files.
#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_cgroup_limit(
    data: *const u8,
    len: usize,
    out_value: *mut i64,
    out_is_max: *mut bool,
) -> bool {
    if out_value.is_null() {
        return false;
    }
    let Some(bytes) = (unsafe { slice_from_raw(data, len) }) else {
        unsafe { *out_value = 0 };
        if !out_is_max.is_null() {
            unsafe { *out_is_max = false };
        }
        return false;
    };
    match parse_cgroup_limit(bytes) {
        Some((val, is_max)) => {
            unsafe { *out_value = val };
            if !out_is_max.is_null() {
                unsafe { *out_is_max = is_max };
            }
            true
        }
        None => {
            unsafe { *out_value = 0 };
            if !out_is_max.is_null() {
                unsafe { *out_is_max = false };
            }
            false
        }
    }
}

/// C FFI entry point for `pid_<pid>` directory names.
#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_pid_dirname(
    data: *const u8,
    len: usize,
    out_pid: *mut i32,
) -> bool {
    if out_pid.is_null() {
        return false;
    }
    let Some(bytes) = (unsafe { slice_from_raw(data, len) }) else {
        return false;
    };
    match parse_pid_dirname(bytes) {
        Some(pid) => {
            unsafe { *out_pid = pid };
            true
        }
        None => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Authentic Linux 6.12 cgroup v2 `memory.stat` fixture (56+ entries).
    const KERNEL_MEMORY_STAT_FIXTURE: &[u8] = b"\
anon 48234496
file 131072000
kernel 5242880
kernel_stack 131072
pagetables 655360
sec_pagetables 0
percpu 32768
sock 16384
vmalloc 0
shmem 8388608
zswap 2097152
zswapped 6291456
file_mapped 41943040
file_dirty 16384
file_writeback 0
swapcached 4096
anon_thp 2097152
file_thp 0
shmem_thp 0
inactive_anon 31457280
active_anon 25165824
inactive_file 94371840
active_file 36700160
unevictable 0
slab_reclaimable 1572864
slab_unreclaimable 2621440
slab 4194304
workingset_refault_anon 128
workingset_refault_file 512
workingset_activate_anon 64
workingset_activate_file 256
workingset_restore_anon 0
workingset_restore_file 12
workingset_nodereclaim 0
pgscan 4096
pgsteal 2048
pgscan_kswapd 1024
pgscan_direct 3072
pgscan_khugepaged 0
pgsteal_kswapd 512
pgsteal_direct 1536
pgsteal_khugepaged 0
pgfault 98765
pgmajfault 42
pgrefill 1234
pgactivate 567
pgdeactivate 890
pglazyfree 0
pglazyfreed 0
zswpin 10
zswpout 20
zswpwb 0
thp_fault_alloc 1
thp_collapse_alloc 0
thp_swpout 0
thp_swpout_fallback 0
";

    const KERNEL_MEMORY_EVENTS_FIXTURE: &[u8] = b"\
low 3
high 17
max 2
oom 1
oom_kill 1
oom_group_kill 0
";

    #[test]
    fn test_real_kernel_memory_stat() {
        let stat = parse_memory_stat(KERNEL_MEMORY_STAT_FIXTURE).expect("valid memory.stat");
        assert_eq!(stat.anon, 48_234_496);
        assert_eq!(stat.shmem, 8_388_608);
        assert_eq!(stat.file, 131_072_000);
        assert_eq!(stat.kernel, 5_242_880);
        assert_eq!(stat.slab, 4_194_304);
        assert_eq!(stat.inactive_anon, 31_457_280);
        assert_eq!(stat.active_anon, 25_165_824);
        assert_eq!(stat.inactive_file, 94_371_840);
        assert_eq!(stat.active_file, 36_700_160);
    }

    #[test]
    fn test_minimal_memory_stat_without_trailing_newline() {
        let stat = parse_memory_stat(b"  anon 1024\nshmem 2048").expect("minimal valid stat");
        assert_eq!(stat.anon, 1024);
        assert_eq!(stat.shmem, 2048);
        assert_eq!(stat.file, 0);
    }

    #[test]
    fn test_memory_stat_missing_required_fields() {
        assert_eq!(parse_memory_stat(b"anon 1024\nfile 4096\n"), None);
        assert_eq!(parse_memory_stat(b"file 4096\nshmem 2048\n"), None);
        assert_eq!(parse_memory_stat(b"anon 1024\nshmem_thp 2048\n"), None);
        assert_eq!(parse_memory_stat(b"anon abc\nshmem 2048\n"), None);
        assert_eq!(parse_memory_stat(b"anon 1024\nshmem xyz\n"), None);
        assert_eq!(parse_memory_stat(b""), None);
    }

    #[test]
    fn test_real_kernel_memory_events() {
        let ev = parse_memory_events(KERNEL_MEMORY_EVENTS_FIXTURE).expect("valid memory.events");
        assert_eq!(
            ev,
            YasvaraMemoryEvents {
                low: 3,
                high: 17,
                max: 2,
                oom: 1,
                oom_kill: 1,
                oom_group_kill: 0,
            }
        );
    }

    #[test]
    fn test_memory_events_with_extra_future_keys_and_single_line() {
        let with_extra = b"low 0\nhigh 5\nmax 0\noom 0\noom_kill 0\noom_group_kill 0\nsock_throttled 9\n";
        let ev = parse_memory_events(with_extra).expect("extra key ignored");
        assert_eq!(ev.high, 5);

        let single_line = b"low 1 high 2 max 3 oom 4 oom_kill 5 oom_group_kill 6";
        let ev2 = parse_memory_events(single_line).expect("single line events");
        assert_eq!(ev2.low, 1);
        assert_eq!(ev2.oom_group_kill, 6);
    }

    #[test]
    fn test_memory_events_invalid() {
        assert_eq!(parse_memory_events(b"low 1\nhigh 2\nmax 3\noom 4\noom_kill 5\n"), None);
        assert_eq!(
            parse_memory_events(b"low 1\nhigh nope\nmax 3\noom 4\noom_kill 5\noom_group_kill 6\n"),
            None
        );
        assert_eq!(parse_memory_events(b""), None);
    }

    #[test]
    fn test_cgroup_limit_and_current_values() {
        assert_eq!(parse_cgroup_limit(b"max\n"), Some((LIMIT_IS_DISABLED, true)));
        assert_eq!(parse_cgroup_limit(b"  max \r\n"), Some((LIMIT_IS_DISABLED, true)));
        assert_eq!(parse_cgroup_limit(b"0\n"), Some((0, false)));
        assert_eq!(parse_cgroup_limit(b"104857600\n"), Some((104_857_600, false)));
        assert_eq!(parse_cgroup_limit(b"9223372036854775807\n"), Some((i64::MAX, false)));
        assert_eq!(parse_cgroup_limit(b"-9223372036854775808\n"), Some((i64::MIN, false)));
        // Overflow and invalid inputs
        assert_eq!(parse_cgroup_limit(b"9223372036854775808\n"), None);
        assert_eq!(parse_cgroup_limit(b"123abc\n"), None);
        assert_eq!(parse_cgroup_limit(b"max1\n"), None);
        assert_eq!(parse_cgroup_limit(b"   \n"), None);
    }

    #[test]
    fn test_pid_dirname() {
        assert_eq!(parse_pid_dirname(b"pid_12345"), Some(12345));
        assert_eq!(parse_pid_dirname(b"pid_0"), Some(0));
        assert_eq!(parse_pid_dirname(b"uid_10123"), None);
        assert_eq!(parse_pid_dirname(b"pid_"), None);
        assert_eq!(parse_pid_dirname(b"pid_12x"), None);
        assert_eq!(parse_pid_dirname(b"pid_999999999999"), None);
    }

    #[test]
    fn test_ffi_roundtrip_and_null_safety() {
        let mut ev = YasvaraMemoryEvents::default();
        let ok = unsafe {
            yasvara_parse_memory_events(
                KERNEL_MEMORY_EVENTS_FIXTURE.as_ptr(),
                KERNEL_MEMORY_EVENTS_FIXTURE.len(),
                &mut ev,
            )
        };
        assert!(ok);
        assert_eq!(ev.high, 17);

        let mut stat = YasvaraMemoryStat::default();
        let ok = unsafe {
            yasvara_parse_memory_stat(
                KERNEL_MEMORY_STAT_FIXTURE.as_ptr(),
                KERNEL_MEMORY_STAT_FIXTURE.len(),
                &mut stat,
            )
        };
        assert!(ok);
        assert_eq!(stat.anon + stat.shmem, 48_234_496 + 8_388_608);

        let mut val: i64 = 0;
        let mut is_max = false;
        let max_bytes = b"max\n";
        let ok = unsafe {
            yasvara_parse_cgroup_limit(max_bytes.as_ptr(), max_bytes.len(), &mut val, &mut is_max)
        };
        assert!(ok);
        assert!(is_max);
        assert_eq!(val, LIMIT_IS_DISABLED);

        let mut pid: i32 = 0;
        let dname = b"pid_4242";
        let ok = unsafe { yasvara_parse_pid_dirname(dname.as_ptr(), dname.len(), &mut pid) };
        assert!(ok);
        assert_eq!(pid, 4242);

        // Null pointer safety
        assert!(unsafe { !yasvara_parse_memory_events(core::ptr::null(), 10, &mut ev) });
        assert!(unsafe { !yasvara_parse_memory_events(b"low 0".as_ptr(), 5, core::ptr::null_mut()) });
        assert!(unsafe { !yasvara_parse_memory_stat(core::ptr::null(), 10, &mut stat) });
        assert!(unsafe { !yasvara_parse_cgroup_limit(core::ptr::null(), 10, &mut val, &mut is_max) });
        assert_eq!(val, 0);
        assert!(!is_max);
        assert!(unsafe { !yasvara_parse_pid_dirname(core::ptr::null(), 5, &mut pid) });
    }
}
