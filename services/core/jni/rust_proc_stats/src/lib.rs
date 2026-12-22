// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_proc_stats` — SPEC-0062 pure `#![no_std]` AArch64 NEON `/proc` parser
//! and Zero-GC SoA PID delta engine for Android `system_server`.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod ffi;
pub mod neon;
pub mod store;

#[cfg(test)]
mod tests {
    use super::ffi::yasvara_proc_stats_abi_sizes;
    use super::neon::{
        parse_pid_stat, parse_proc_stat_totals, parse_schedstat_wait_ns, YasvaraPidStat,
        YasvaraProcDelta,
    };
    use super::store::{
        arena_bytes, diff_pid, init_arena, remove_pid, YasvaraProcArenaConfig, STATUS_OK,
    };

    fn alloc_arena64(bytes: usize) -> Vec<u8> {
        vec![0u8; bytes + 64]
    }

    fn aligned_slice(buf: &mut [u8], need: usize) -> &mut [u8] {
        let addr = buf.as_ptr() as usize;
        let rem = addr % 64;
        let off = if rem == 0 { 0 } else { 64 - rem };
        &mut buf[off..off + need]
    }

    #[test]
    fn abi_sizes_match_c_header() {
        let mut out = [0usize; 8];
        // SAFETY: `out` has 8 elements.
        unsafe { yasvara_proc_stats_abi_sizes(out.as_mut_ptr()) };
        assert_eq!(out, [40, 8, 64, 8, 8, 4, 32, 8]);
    }

    #[test]
    fn parse_pid_stat_handles_spaces_and_parens_in_comm() {
        let line = b"19653 (system_server (main) v2) S 1024 1024 0 0 -1 4194560 12345 99 67 11 450 120 0 0 20 0 180\n";
        let st = parse_pid_stat(line).expect("parse_pid_stat");
        assert_eq!(st.ppid, 1024);
        assert_eq!(st.minflt, 12345);
        assert_eq!(st.majflt, 67);
        assert_eq!(st.utime, 450);
        assert_eq!(st.stime, 120);
    }

    #[test]
    fn parse_pid_stat_rejects_malformed() {
        assert!(parse_pid_stat(b"1234 (no_rparen S 1 2").is_none());
        assert!(parse_pid_stat(b"").is_none());
    }

    #[test]
    fn parse_schedstat_extracts_wait_ns() {
        let s = b"1847291044 987654321 4210\n";
        assert_eq!(parse_schedstat_wait_ns(s), Some(987_654_321));
    }

    #[test]
    fn parse_proc_stat_aggregate_cpu() {
        let s = b"cpu  101 22 303 4040 55 6 77 0 0 0\ncpu0 50 10 150 2020 25 3 38\n";
        let t = parse_proc_stat_totals(s).expect("parse_proc_stat");
        assert_eq!(t.user, 101);
        assert_eq!(t.nice, 22);
        assert_eq!(t.system, 303);
        assert_eq!(t.idle, 4040);
        assert_eq!(t.iowait, 55);
        assert_eq!(t.irq, 6);
        assert_eq!(t.softirq, 77);
    }

    #[test]
    fn soa_pid_delta_monotonic_and_recycle() {
        let cfg = YasvaraProcArenaConfig {
            max_pids: 32,
            table_cap: 64,
        };
        let need = arena_bytes(&cfg);
        assert!(need > 0 && need.is_multiple_of(64));
        let mut backing = alloc_arena64(need);
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(init_arena(arena, &cfg), STATUS_OK);

        let mut d = YasvaraProcDelta::default();
        let mut nz = false;
        let s1 = YasvaraPidStat {
            utime: 100,
            stime: 50,
            minflt: 10,
            majflt: 1,
            ppid: 1,
            _pad: 0,
        };
        assert_eq!(diff_pid(arena, 1000, &s1, &mut d, &mut nz), STATUS_OK);
        assert!(nz);
        assert_eq!(d.d_utime, 100);
        assert_eq!(d.d_stime, 50);

        // Regression clamped to 0
        let s2 = YasvaraPidStat {
            utime: 90,
            stime: 70,
            minflt: 10,
            majflt: 1,
            ppid: 1,
            _pad: 0,
        };
        assert_eq!(diff_pid(arena, 1000, &s2, &mut d, &mut nz), STATUS_OK);
        assert!(nz);
        assert_eq!(d.d_utime, 0);
        assert_eq!(d.d_stime, 20);

        // Remove and re-insert triggers tombstone + recycle
        for pid in 2000..2025 {
            assert_eq!(diff_pid(arena, pid, &s1, &mut d, &mut nz), STATUS_OK);
        }
        for pid in 2000..2025 {
            assert_eq!(remove_pid(arena, pid), STATUS_OK);
        }
        assert_eq!(diff_pid(arena, 2000, &s1, &mut d, &mut nz), STATUS_OK);
        assert_eq!(d.d_utime, 100);
    }
}
