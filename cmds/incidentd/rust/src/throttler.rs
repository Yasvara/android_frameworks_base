// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Byte-budget & refractory-period throttler matching `Throttler.cpp`.

use std::io::Write;
use std::sync::Mutex;

pub const DEFAULT_BYTES_SIZE_LIMIT: usize = 400 * 1024 * 1024; // 400 MiB
pub const DEFAULT_REFRACTORY_PERIOD_MS: i64 = 24 * 60 * 60 * 1000; // 1 Day

#[inline]
pub fn elapsed_realtime_ms() -> i64 {
    let mut ts = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    let rc = unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut ts) };
    if rc != 0 {
        return 0;
    }
    (ts.tv_sec as i64)
        .saturating_mul(1000)
        .saturating_add((ts.tv_nsec as i64) / 1_000_000)
}

struct ThrottlerState {
    size_limit: usize,
    refractory_period_ms: i64,
    accumulated_size: usize,
    last_refractory_ms: i64,
}

pub struct Throttler {
    state: Mutex<ThrottlerState>,
}

impl Throttler {
    pub fn new(size_limit: usize, refractory_period_ms: i64) -> Self {
        Self {
            state: Mutex::new(ThrottlerState {
                size_limit,
                refractory_period_ms,
                accumulated_size: 0,
                last_refractory_ms: elapsed_realtime_ms(),
            }),
        }
    }

    pub fn should_throttle(&self) -> bool {
        let mut s = self.state.lock().unwrap();
        let now = elapsed_realtime_ms();
        if now > s.refractory_period_ms.saturating_add(s.last_refractory_ms) {
            s.last_refractory_ms = now;
            s.accumulated_size = 0;
        }
        s.accumulated_size > s.size_limit
    }

    pub fn add_report_size(&self, bytes: usize) {
        let mut s = self.state.lock().unwrap();
        s.accumulated_size = s.accumulated_size.saturating_add(bytes);
    }

    pub fn dump(&self, out: &mut dyn Write) {
        let s = self.state.lock().unwrap();
        let _ = writeln!(out, "mSizeLimit={}", s.size_limit);
        let _ = writeln!(out, "mAccumulatedSize={}", s.accumulated_size);
        let _ = writeln!(out, "mRefractoryPeriodMs={}", s.refractory_period_ms);
        let _ = writeln!(out, "mLastRefractoryMs={}", s.last_refractory_ms);
    }
}
